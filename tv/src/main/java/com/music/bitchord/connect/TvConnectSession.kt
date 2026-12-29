package com.music.bitchord.connect

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.playback.cast.RemoteSpeaker
import com.music.bitchord.ui.tv.player.playTvSongs
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import com.music.bitchord.playback.toggleAutoplay
import com.music.bitchord.playback.toggleShuffle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * BitChord Connect playback session on Android TV, porting
 * `app/src/connect/session.ts` from TeamBitChord/BitChord-PC onto Media3.
 *
 * Two-way parity:
 * - **Phone -> TV**: incoming [Load], [Control], upcoming [Queue] edits,
 *   [Release], [Favorite], and conflict pausing ([servingFor] / [lastLoadFrom]).
 * - **TV -> Phone**: reuses the phone app's [PcSpeaker] untouched so TV can
 *   hand its queue to a paired phone or attach as its remote.
 */
internal class TvConnectSession(
    private val context: Context,
    private val send: (peerId: String, message: ConnectMessage) -> Boolean,
    private val connectedIds: () -> List<String>,
    private val peerName: (id: String) -> String,
    private val deviceOf: (id: String?) -> TvConnectDevice?,
) {
    internal data class LastLoadFrom(
        val id: String,
        val atMs: Long,
        var phoneYielded: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())

    private val _speakerPeer = MutableStateFlow<String?>(null)
    val speakerPeer: StateFlow<String?> = _speakerPeer.asStateFlow()

    private val _speakerVolume = MutableStateFlow<Float?>(null)
    val speakerVolume: StateFlow<Float?> = _speakerVolume.asStateFlow()

    private var speaker: PcSpeaker? = null
    private var servingFor: String? = null
    private var lastLoadFrom: LastLoadFrom? = null
    private val connectedAt = HashMap<String, Long>()
    private val lastPeerPlaying = HashMap<String, Boolean>()

    private var controller: MediaController? = null
    private var connecting = false
    private val waiting = mutableListOf<(MediaController) -> Unit>()
    private var publisher: Job? = null
    private var autoplayWatch: Job? = null
    private var publishQueued = false
    private var lastSent: State? = null
    private var lastSentAt = 0L
    private var lastQueueIds: List<String>? = null
    private var windowStart = 0
    @Volatile private var queueDirty = true
    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    // ---- Speaker (TV driving a phone) ------------------------------------------

    fun createSpeaker(localPlayer: () -> ExoPlayer?, onChanged: () -> Unit): RemoteSpeaker =
        PcSpeaker(
            localPlayer = localPlayer,
            send = send,
            notPortable = { peer ->
                toast("That track can't play on ${peerName(peer)}")
            },
            onChanged = {
                val active = speaker?.takeIf { it.active }
                _speakerPeer.value = active?.peerId
                _speakerVolume.value = active?.let { it.deviceVolume / 100f }
                onChanged()
            },
        ).also { speaker = it }

    fun releaseSpeaker() {
        speaker?.takeIf { it.active }?.stop(resumeHere = false)
        speaker = null
        _speakerPeer.value = null
        _speakerVolume.value = null
    }

    /** Hands what plays on TV to [id] (or attaches as its remote if TV is idle). */
    fun selectPeer(id: String) {
        if (speaker?.peerId == id && speaker?.active == true) return
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        servingFor = null
        lastLoadFrom = null
        val s = speaker
        if (s == null) {
            withController {
                main.post { startOrAttachSpeaker(id) }
            }
            return
        }
        startOrAttachSpeaker(id)
    }

    private fun startOrAttachSpeaker(id: String) {
        val s = speaker ?: return
        s.start(id)
        if (!s.active) {
            val device = deviceOf(id)
            val state = device?.state?.takeIf { it.active }
            if (state != null) {
                s.attach(id, state, device.queue)
            }
        }
    }

    /** Takes playback back from the phone onto this TV. */
    fun leavePeer(resumeHere: Boolean = true) {
        speaker?.takeIf { it.active }?.stop(resumeHere)
    }

    fun setPeerVolume(fraction: Float) {
        speaker?.takeIf { it.active }?.setVolume(fraction)
    }

    fun announceLike(videoId: String, status: LikeStatus) {
        if (!isPortable(videoId)) return
        val message = Favorite(videoId, status == LikeStatus.LIKE)
        connectedIds().forEach { send(it, message) }
    }

    // ---- Peer lifecycle ---------------------------------------------------------

    fun onPeerConnected(id: String) {
        main.post {
            connectedAt[id] = SystemClock.elapsedRealtime()
            lastPeerPlaying.remove(id)
            startPublishing()
            main.postDelayed({ publish(force = true) }, 120)
        }
    }

    fun onPeerDisconnected(id: String) {
        main.post {
            connectedAt.remove(id)
            lastPeerPlaying.remove(id)
            if (servingFor == id) {
                servingFor = null
                lastLoadFrom = null
            }
            if (speaker?.peerId == id && speaker?.active == true) {
                speaker?.onPeerGone()
            }
            if (connectedIds().isEmpty()) stopPublishing()
        }
    }

    // ---- Incoming messages ------------------------------------------------------

    fun onMessage(from: String, message: ConnectMessage) {
        main.post {
            when (message) {
                is State -> onState(from, message)
                is Queue -> onQueue(from, message)
                is Load -> onLoad(from, message)
                is Control -> onControl(message)
                is Release -> onRelease(from)
                is Favorite -> if (isPortable(message.id)) {
                    LikeState.set(
                        message.id,
                        if (message.liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT,
                    )
                }
                AddonsRequest -> send(from, Addons(emptyList()))
                is ConnectError -> speaker?.takeIf { it.peerId == from }?.onError(message)
                else -> Unit
            }
        }
    }

    private fun onState(from: String, state: State) {
        val now = SystemClock.elapsedRealtime()
        val prevPlaying = lastPeerPlaying[from]
        val phonePlayingNow = state.active && state.playing
        lastPeerPlaying[from] = phonePlayingNow

        if (speaker?.peerId == from) {
            speaker?.onState(state)
        }

        val loadMarker = lastLoadFrom
        val staleAfterLoad = if (loadMarker != null && loadMarker.id == from) {
            if (!phonePlayingNow) loadMarker.phoneYielded = true
            isStalePhonePlayingAfterLoad(
                phonePlayingNow = phonePlayingNow,
                phoneYielded = loadMarker.phoneYielded,
                elapsedSinceLoadMs = now - loadMarker.atMs,
            )
        } else {
            false
        }

        if (phonePlayingNow && !staleAfterLoad) {
            if (servingFor == from) {
                servingFor = null
                lastLoadFrom = null
                withController { it.pause() }
            } else if (speaker?.active != true) {
                val c = controller?.takeIf { it.isConnected }
                val localActive = c != null && c.playWhenReady && c.playbackState != Player.STATE_ENDED
                val joinedAt = connectedAt[from] ?: now
                val phoneStartedNow = if (prevPlaying != null) {
                    !prevPlaying
                } else {
                    now - joinedAt > STALE_LOAD_WINDOW_MS
                }
                if (localActive && phoneStartedNow) {
                    c.pause()
                }
            }
        }
    }

    private fun onLoad(from: String, load: Load) {
        val filtered = ArrayList<ConnectTrack>(load.tracks.size)
        var targetIndex = -1
        load.tracks.forEachIndexed { idx, track ->
            if (!isPortable(track.id)) return@forEachIndexed
            if (idx == load.index) targetIndex = filtered.size
            filtered += track
        }
        if (targetIndex < 0) {
            send(from, ConnectError("unplayable"))
            return
        }
        if (speaker?.active == true) speaker?.stop(resumeHere = false)
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)

        servingFor = from
        lastLoadFrom = LastLoadFrom(id = from, atMs = SystemClock.elapsedRealtime(), phoneYielded = false)

        val songs = filtered.map { it.toSong() }
        val name = peerName(from)
        withController { c ->
            scope.launch {
                c.repeatMode = Repeat.toPlayer(load.repeat)
                c.playTvSongs(songs, targetIndex.coerceIn(songs.indices))
                c.seekTo(c.currentMediaItemIndex, load.positionMs.coerceAtLeast(0L))
                if (!load.playing) c.pause()
                publish(force = true)
                toast("Playing here, from $name")
            }
        }
    }

    private fun onControl(control: Control) {
        if (control.action == "volume") {
            control.volume?.let(::setLocalVolume)
            publish(force = true)
            return
        }
        if (control.action == "autoplay") {
            val on = control.autoplay ?: return
            if (AppSettings.autoplay.value != on) withController { it.toggleAutoplay() }
            return
        }
        if (control.action == "sync") {
            publish(force = true)
            return
        }
        withController { c ->
            when (control.action) {
                "play" -> {
                    if (c.playbackState == Player.STATE_IDLE) c.prepare()
                    if (c.playbackState == Player.STATE_ENDED) c.seekTo(0L)
                    c.play()
                }
                "pause", "stop" -> c.pause()
                "seek" -> control.positionMs?.let { c.seekTo(it.coerceAtLeast(0L)) }
                "next" -> c.seekToNextMediaItem()
                "previous" -> c.seekToPrevious()
                "repeat" -> c.repeatMode = Repeat.toPlayer(control.repeat)
                "shuffle" -> control.shuffle?.let { on ->
                    if (QueueShuffle.enabled.value != on) c.toggleShuffle()
                }
                "jump" -> {
                    val wanted = control.index?.let { windowStart + it }
                    val at = when {
                        wanted != null && wanted in 0 until c.mediaItemCount &&
                            c.getMediaItemAt(wanted).mediaId == control.id -> wanted
                        else -> (0 until c.mediaItemCount).firstOrNull {
                            c.getMediaItemAt(it).mediaId == control.id
                        }
                    }
                    if (at != null) {
                        c.seekTo(at, 0L)
                        c.play()
                    }
                }
            }
            main.postDelayed({ publish(force = true) }, 100)
        }
    }

    private fun onQueue(from: String, queue: Queue) {
        if (speaker?.active == true) {
            speaker?.takeIf { it.peerId == from }?.onQueue(queue)
            return
        }
        if (servingFor != from) return
        val currentTrack = queue.tracks.getOrNull(queue.index) ?: return
        withController { c ->
            val current = c.currentMediaItemIndex
            if (current < 0 || current >= c.mediaItemCount) return@withController
            if (c.getMediaItemAt(current).mediaId != currentTrack.id) return@withController
            val theirs = queue.tracks.drop(queue.index + 1).filter { isPortable(it.id) }
            val theirIds = theirs.map { it.id }
            val ourIds = (current + 1 until c.mediaItemCount)
                .map { c.getMediaItemAt(it).mediaId }
                .filter(::isPortable)
            if (!shouldApplyUpcomingQueue(theirIds, ourIds)) return@withController
            c.replaceMediaItems(current + 1, c.mediaItemCount, theirs.map { it.toSong().toMediaItem() })
            publish(force = true)
        }
    }

    private fun onRelease(from: String) {
        if (servingFor == from) {
            servingFor = null
            if (lastLoadFrom?.id == from) lastLoadFrom = null
            withController { it.pause() }
        }
    }

    // ---- Publishing TV playback -------------------------------------------------

    private fun withController(block: (MediaController) -> Unit) {
        controller?.takeIf { it.isConnected }?.let { return block(it) }
        waiting += block
        if (connecting) return
        connecting = true
        scope.launch {
            val c = runCatching {
                MediaController.Builder(
                    context,
                    SessionToken(context, ComponentName(context, PlaybackService::class.java)),
                )
                    .setApplicationLooper(Looper.getMainLooper())
                    .buildAsync()
                    .await()
            }.getOrNull()
            connecting = false
            controller = c
            c?.addListener(playerEvents)
            val pending = waiting.toList()
            waiting.clear()
            if (c != null) pending.forEach { it(c) }
        }
    }

    private val playerEvents = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) = publishSoon()

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            queueDirty = true
            publishSoon()
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            queueDirty = true
            publishSoon()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = publishSoon()
        override fun onPlaybackStateChanged(playbackState: Int) = publishSoon()
    }

    private fun publishSoon() {
        if (publishQueued || connectedIds().isEmpty()) return
        publishQueued = true
        main.postDelayed({
            publishQueued = false
            publish(force = true)
        }, 40)
    }

    private fun startPublishing() {
        if (publisher?.isActive == true) return
        lastSent = null
        lastQueueIds = null
        withController { }
        publisher = scope.launch {
            while (isActive) {
                val c = controller?.takeIf { it.isConnected }
                if (c != null && c.playWhenReady) {
                    publish(force = false, queue = queueDirty)
                }
                delay(PUBLISH_TICK_MS)
            }
        }
        autoplayWatch?.cancel()
        autoplayWatch = scope.launch {
            var first = true
            AppSettings.autoplay.collect { on ->
                if (first) {
                    first = false
                } else {
                    val msg = Control("autoplay", autoplay = on)
                    connectedIds().forEach { send(it, msg) }
                }
            }
        }
    }

    private fun stopPublishing() {
        publisher?.cancel()
        publisher = null
        autoplayWatch?.cancel()
        autoplayWatch = null
        if (speaker?.active != true) {
            controller?.removeListener(playerEvents)
            controller?.release()
            controller = null
        }
    }

    private fun publish(force: Boolean, queue: Boolean = true) {
        val c = controller?.takeIf { it.isConnected } ?: return
        val peers = connectedIds()
        if (peers.isEmpty()) return
        val remote = speaker?.active == true || CastController.state.value.casting
        val item = c.currentMediaItem
        val now = SystemClock.elapsedRealtime()
        val state = State(
            active = !remote && item != null,
            playing = !remote && c.playWhenReady && c.playbackState != Player.STATE_ENDED,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            ended = c.playbackState == Player.STATE_ENDED,
            track = item?.toSong()?.toConnect(),
            positionMs = c.currentPosition.coerceAtLeast(0L),
            durationMs = c.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: 0L,
            volume = localVolume(),
            repeat = Repeat.fromPlayer(c.repeatMode),
            shuffle = QueueShuffle.enabled.value,
            rate = c.playbackParameters.speed,
        )
        val previous = lastSent
        val expected = previous?.let {
            if (it.playing && !it.buffering) {
                it.positionMs + ((now - lastSentAt) * it.rate).toLong()
            } else {
                it.positionMs
            }
        }
        val changed = previous == null ||
            previous.active != state.active ||
            previous.playing != state.playing ||
            previous.buffering != state.buffering ||
            previous.ended != state.ended ||
            previous.track != state.track ||
            previous.volume != state.volume ||
            previous.repeat != state.repeat ||
            previous.shuffle != state.shuffle ||
            previous.rate != state.rate ||
            kotlin.math.abs((expected ?: 0L) - state.positionMs) > DRIFT_MS ||
            previous.durationMs != state.durationMs ||
            now - lastSentAt > KEEPALIVE_MS
        if (force || changed) {
            lastSent = state
            lastSentAt = now
            peers.forEach { send(it, state) }
        }

        if (!queue && !force) return
        queueDirty = false
        val count = c.mediaItemCount
        val current = c.currentMediaItemIndex
        if (count == 0 || current < 0 || remote) {
            if (lastQueueIds != emptyList<String>() && !remote) {
                lastQueueIds = emptyList()
                val empty = Queue(emptyList(), 0)
                peers.forEach { send(it, empty) }
            }
            return
        }
        val start = (current - ConnectProtocol.QUEUE_BEHIND).coerceAtLeast(0)
        val end = (current + ConnectProtocol.QUEUE_AHEAD).coerceAtMost(count - 1)
        val items = (start..end).map { c.getMediaItemAt(it) }
        val ids = items.map { it.mediaId } + "@${current - start}"
        if (ids != lastQueueIds || force) {
            lastQueueIds = ids
            windowStart = start
            val q = Queue(items.map { it.toSong().toConnect() }, current - start)
            peers.forEach { send(it, q) }
        }
    }

    private fun localVolume(): Float {
        val audio = audioManager ?: return 1f
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun setLocalVolume(fraction: Float) {
        val audio = audioManager ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (fraction.coerceIn(0f, 1f) * max).let(Math::round),
            0,
        )
    }

    private fun toast(message: String) {
        main.post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    companion object {
        private const val PUBLISH_TICK_MS = 1_000L
        private const val DRIFT_MS = 250L
        private const val KEEPALIVE_MS = 15_000L
        internal const val STALE_LOAD_WINDOW_MS = 2_000L

        /**
         * Guards against applying an unchanged 150-track truncated window over a
         * longer local queue while still propagating real additions, removals,
         * and reorders.
         */
        internal fun shouldApplyUpcomingQueue(theirIds: List<String>, ourIds: List<String>): Boolean {
            if (theirIds == ourIds) return false
            if (theirIds.size >= ConnectProtocol.QUEUE_AHEAD &&
                ourIds.size > theirIds.size &&
                ourIds.take(theirIds.size) == theirIds
            ) {
                return false
            }
            return true
        }

        /**
         * Right after a phone sends `load`, it may emit one stale `active && playing`
         * frame before yielding locally. Ignore it until it yields or 2 s elapse.
         */
        internal fun isStalePhonePlayingAfterLoad(
            phonePlayingNow: Boolean,
            phoneYielded: Boolean,
            elapsedSinceLoadMs: Long,
        ): Boolean = phonePlayingNow && !phoneYielded && elapsedSinceLoadMs < STALE_LOAD_WINDOW_MS
    }
}

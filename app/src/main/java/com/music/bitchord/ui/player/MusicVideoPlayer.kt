package com.music.bitchord.ui.player

import android.content.Context
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import java.io.File
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.playback.StableSessionPlayer
import com.music.bitchord.playback.smart.TrackAnalyzer
import com.metrolist.innertubex.extraction.StreamResolveException
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ChunkedDataSource
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.VersionChoiceStore
import com.music.bitchord.playback.toSong
import com.music.bitchord.ui.rememberIsForeground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A music video's picture, the way the web player's videoDeck plays one: a
 * second ExoPlayer, video only and silent, held to the main player's clock.
 *
 * The audio is untouched — it stays in [com.music.bitchord.playback.PlaybackService]
 * with everything that runs on it (the cache, the EQ, crossfade, Listen
 * Together) — and stays the clock. The picture follows it: its rate nudged a
 * few percent for small drift, a seek for a large one. It streams only while a
 * surface wants it, so a music video playing with the screen off or the player
 * shut costs no more data than the song.
 *
 * Surfaces take turns holding the one decoder, the last one mounted in front —
 * the full player over the mini player, the landscape player over either — as
 * only one of them is ever on screen at a time.
 */
/**
 * Playback caps for the music-video picture, set once at process start by the
 * TV app (see TvStartup) from the device's decoder capabilities. Left at
 * their defaults on phones, where AUTO_HEIGHT and the stock load control are
 * the tuned behaviour. Mirrors CanvasPlaybackLimits for canvas clips.
 */
object MusicVideoLimits {
    /** Ceiling on Auto's opening height; null means AUTO_HEIGHT. */
    @Volatile var autoHeightCap: Int? = null

    @Volatile var maxVideoWidth: Int? = null
    @Volatile var maxVideoHeight: Int? = null
    @Volatile var maxVideoBitrate: Int? = null
    @Volatile var maxVideoFrameRate: Int? = null
    @Volatile var targetBufferBytes: Int = DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES

    /** Compact buffering, no display frame-rate switching, wider sync drift. */
    @Volatile var useCompactBuffer: Boolean = false

    /** Allow resolve/pre-buffer ahead of a surface claiming the picture. */
    @Volatile var preloadEnabled: Boolean = false

    /** Version swaps land at once instead of waiting out an alignment measure. */
    @Volatile var skipAlignmentMeasure: Boolean = false

    /** How long the usual picture ask gets before visionOS races it. */
    @Volatile var visionOsDelayMs: Long = 2_000L

    /** Preferred video MIME order (e.g. VP9/AV1 first on 4K TV boxes, H.264 on weak boxes). */
    @Volatile var preferredVideoMimeTypes: List<String> = emptyList()

    /** Whether hardware AV1 decoding is available on this device. */
    @Volatile var hwAv1Supported: Boolean = false

    /** Bounded disk cache budget for TV video openings (0 disables). */
    @Volatile var diskCacheBytes: Long = 0L

    /** Read cached head bytes during active streaming without thrashing eMMC with 1080p/4K writes. */
    @Volatile var readOnlyStreamDiskCache: Boolean = false

    /** Load-control priming durations (tuned upward on TV to match OMX decoder pipeline latency). */
    @Volatile var minBufferMs: Int = 4_000
    @Volatile var maxBufferMs: Int = 15_000
    @Volatile var bufferForPlaybackMs: Int = 250
    @Volatile var bufferForPlaybackAfterRebufferMs: Int = 750

    /** Initial/subsequent range chunk sizes for TV video fetching. */
    @Volatile var initialChunkBytes: Long = 1L * 1024 * 1024
    @Volatile var streamChunkBytes: Long = 1L * 1024 * 1024

    /** Larger range chunks for >1080p (2K/4K) streams to avoid frequent HTTP Range opens. */
    @Volatile var highResInitialChunkBytes: Long = 512L * 1024
    @Volatile var highResChunkBytes: Long = 2L * 1024 * 1024

    /** Enable 1-slot async next-chunk read-ahead inside ChunkedDataSource (TV video). */
    @Volatile var prefetchNextChunk: Boolean = false
}

@OptIn(UnstableApi::class)
private object VideoDiskCache {
    @Volatile private var cache: SimpleCache? = null
    @Volatile private var initStarted = false

    fun getIfReady(): SimpleCache? = cache

    fun ensureAsync(context: Context) {
        val bytes = MusicVideoLimits.diskCacheBytes
        if (bytes <= 0L || initStarted || cache != null) return
        synchronized(this) {
            if (initStarted || cache != null) return
            initStarted = true
            val app = context.applicationContext
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    val dir = File(app.cacheDir, "video_cache")
                    SimpleCache(dir, LeastRecentlyUsedCacheEvictor(bytes), StandaloneDatabaseProvider(app))
                }.onSuccess { cache = it }
                    .onFailure { initStarted = false }
            }
        }
    }

    fun wrap(upstream: androidx.media3.datasource.DataSource.Factory): androidx.media3.datasource.DataSource.Factory {
        val active = cache ?: return upstream
        return CacheDataSource.Factory()
            .setCache(active)
            .setUpstreamDataSourceFactory(upstream)
            .apply {
                if (MusicVideoLimits.readOnlyStreamDiskCache) {
                    setCacheWriteDataSinkFactory(null)
                }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}

/**
 * Pure TV video slave sync math extracted from [MusicVideoEngine] so drift
 * deadbands, lead-gate holds, preload seeks, and claim resync decisions are
 * deterministic and unit-testable without an ExoPlayer instance.
 */
internal object TvVideoSyncPolicy {
    const val TV_HARD_SEEK_DRIFT_MS = 700L
    const val TV_SEEK_COOLDOWN_MS = 2_500L
    const val TV_REBUFFER_GUARD_MS = 1_500L
    const val TV_MIN_BUFFERED_FOR_SEEK_MS = 1_000L
    const val TV_FORCE_SEEK_DRIFT_MS = 2_000L
    const val TV_NUDGE_ENTER_MS = 80L
    const val TV_NUDGE_EXIT_MS = 30L
    const val TV_SPEED_UPDATE_COOLDOWN_MS = 400L
    const val TV_MAX_NUDGE_FRACTION = 0.08f
    const val TV_NUDGE_DIVISOR = 1_200f
    const val TV_LEAD_RELEASE_MS = 50L
    const val TV_LEAD_CORRECTION_THRESHOLD_MS = -350L
    const val TV_SEEK_LEAD_CAP_MS = 2_500L
    const val TV_SEEK_TOLERANCE_US = 500_000L
    const val TV_CLAIM_RESYNC_THRESHOLD_MS = 150L
    const val TV_PRELOAD_SEEK_THRESHOLD_MS = 250L
    const val TV_TICK_CONVERGING_MS = 100L
    const val TV_TICK_NORMAL_MS = 250L
    const val TV_TICK_LOCKED_MS = 500L
    const val TV_LOCKED_STREAK = 4

    enum class LeadGateAction { HOLD, RELEASE, ONE_SHOT_SEEK }

    sealed interface SyncDecision {
        data class HardSeek(val targetPosMs: Long) : SyncDecision
        data class AdjustSpeed(val targetSpeed: Float, val nudging: Boolean, val inSync: Boolean) : SyncDecision
        data class KeepState(val nudging: Boolean, val inSync: Boolean) : SyncDecision
    }

    /**
     * Never releases `playWhenReady = true` while ExoPlayer is still
     * [Player.STATE_BUFFERING]. Once [Player.STATE_READY] arrives, triggers at
     * most one corrective seek if audio overtook video by >350ms during buffer.
     */
    fun evaluateLeadGate(
        playbackState: Int,
        leadRemainingMs: Long,
        nowMs: Long,
        awaitingUntilMs: Long,
        leadCorrectionDone: Boolean,
    ): LeadGateAction {
        if (playbackState != Player.STATE_READY) return LeadGateAction.HOLD
        if (leadRemainingMs < TV_LEAD_CORRECTION_THRESHOLD_MS && !leadCorrectionDone) {
            return LeadGateAction.ONE_SHOT_SEEK
        }
        return if (leadRemainingMs <= TV_LEAD_RELEASE_MS || nowMs >= awaitingUntilMs) {
            LeadGateAction.RELEASE
        } else {
            LeadGateAction.HOLD
        }
    }

    fun shouldPreloadSeek(
        loadedId: String?,
        requestedId: String,
        surfacesEmpty: Boolean,
        startPositionMs: Long?,
        currentExoPosMs: Long,
    ): Boolean {
        if (loadedId == null || loadedId != requestedId || !surfacesEmpty || startPositionMs == null) {
            return false
        }
        return abs(currentExoPosMs - startPositionMs.coerceAtLeast(0L)) > TV_PRELOAD_SEEK_THRESHOLD_MS
    }

    fun shouldClaimResync(
        audioPlaying: Boolean,
        exoPosMs: Long,
        audioPosMs: Long,
    ): Boolean = audioPlaying && abs(exoPosMs - audioPosMs) > TV_CLAIM_RESYNC_THRESHOLD_MS

    fun syncTickIntervalMs(
        awaitingLeadSync: Boolean,
        nudgingSync: Boolean,
        inSyncStreak: Int,
    ): Long = when {
        awaitingLeadSync || nudgingSync -> TV_TICK_CONVERGING_MS
        inSyncStreak >= TV_LOCKED_STREAK -> TV_TICK_LOCKED_MS
        else -> TV_TICK_NORMAL_MS
    }

    fun evaluateTvSync(
        driftMs: Long,
        audioPosMs: Long,
        baseSpeed: Float,
        currentSpeed: Float,
        seekLeadMs: Long,
        bufferedAheadMs: Long,
        nowMs: Long,
        lastSeekAtMs: Long,
        lastRebufferEndedAtMs: Long,
        lastSpeedChangeAtMs: Long,
        wasNudging: Boolean,
    ): SyncDecision {
        val absDrift = abs(driftMs)
        val canHardSeek = absDrift > TV_HARD_SEEK_DRIFT_MS &&
            nowMs - lastSeekAtMs > TV_SEEK_COOLDOWN_MS &&
            nowMs - lastRebufferEndedAtMs > TV_REBUFFER_GUARD_MS &&
            (bufferedAheadMs >= TV_MIN_BUFFERED_FOR_SEEK_MS || absDrift > TV_FORCE_SEEK_DRIFT_MS)
        if (canHardSeek) {
            return SyncDecision.HardSeek((audioPosMs + seekLeadMs).coerceAtLeast(0L))
        }

        val nudging = when {
            wasNudging -> absDrift > TV_NUDGE_EXIT_MS
            else -> absDrift > TV_NUDGE_ENTER_MS
        }
        if (!nudging) {
            val inSync = absDrift <= TV_NUDGE_EXIT_MS
            return if (abs(currentSpeed - baseSpeed) > 0.005f && nowMs - lastSpeedChangeAtMs >= TV_SPEED_UPDATE_COOLDOWN_MS) {
                SyncDecision.AdjustSpeed(targetSpeed = baseSpeed, nudging = false, inSync = inSync)
            } else {
                SyncDecision.KeepState(nudging = false, inSync = inSync)
            }
        }

        val nudge = (-driftMs / TV_NUDGE_DIVISOR).coerceIn(-TV_MAX_NUDGE_FRACTION, TV_MAX_NUDGE_FRACTION)
        val targetSpeed = baseSpeed * (1f + nudge)
        return if (nowMs - lastSpeedChangeAtMs >= TV_SPEED_UPDATE_COOLDOWN_MS && abs(currentSpeed - targetSpeed) > 0.005f) {
            SyncDecision.AdjustSpeed(targetSpeed = targetSpeed, nudging = true, inSync = false)
        } else {
            SyncDecision.KeepState(nudging = true, inSync = false)
        }
    }
}

@OptIn(UnstableApi::class)
object MusicVideoEngine {

    private const val TAG = "MusicVideo"

    /** Past this the picture jumps to the audio; under it, its rate is nudged. */
    private const val SEEK_DRIFT_MS = 450L
    private const val IGNORE_DRIFT_MS = 25L
    private const val SYNC_EVERY_MS = 250L

    /** No second seek inside this, while the first is still landing. */
    private const val SEEK_COOLDOWN_MS = 1_500L

    /** How long the picture outlives its last surface: a rotation, a sheet reopened. */
    private const val RELEASE_GRACE_MS = 4_000L

    /** Bounded ranges, for the same reason as the audio — see [ChunkedDataSource]. */
    private const val CHUNK_BYTES = 1L * 1024 * 1024
    private const val PREFETCH_HEAD_BYTES = 512L * 1024
    private const val MAX_CACHED_STREAMS = 16

    /** A googlevideo URL lives about six hours; a resolved stream is reused well inside that. */
    private const val STREAM_TTL_MS = 60 * 60 * 1000L

    private val scope = MainScope()

    private var controller: Player? = null
    private var player: ExoPlayer? = null
    private class SurfaceEntry(val view: View, val priority: Int)

    private val surfaces = ArrayList<SurfaceEntry>()

    /** The surface in front: the highest priority, the latest of equals. */
    private fun top(): View? = surfaces.lastOrNull { s -> surfaces.none { it.priority > s.priority } }?.view

    /** The video loaded (or loading) into [player]. */
    private var loadedId: String? = null
    private var loadJob: Job? = null
    private var syncJob: Job? = null
    private var releaseJob: Job? = null
    private var lastSeekAt = 0L
    private var seekStartedAt = 0L
    private var lastRebufferEndedAt = 0L
    private var lastSpeedChangeAt = 0L
    private var awaitingLeadSync = false
    private var awaitingLeadUntil = 0L
    private var leadCorrectionDone = false
    private var wasBuffering = false
    private var inSyncStreak = 0
    private var nudgingSync = false
    @Volatile private var lastExtractUsedVisionOs = false

    /** How far ahead of the audio a seek is aimed: what the last one took to land. */
    private var seekLeadMs = 250L

    /** Resolved streams keyed by (videoId, heightCap). */
    private val streams = LinkedHashMap<Pair<String, Int>, Pair<InnerTubeXResolver.VideoStream, Long>>()

    /**
     * Tracks with no picture to show, so a track change back to one doesn't ask
     * again — until the session changes, which can open an age gate.
     */
    private val noPicture = HashSet<String>()

    /** Videos the age gate stopped, asked as age-restricted from the start. */
    private val ageGated = HashSet<String>()

    /** Clients whose picture googlevideo refused mid-playback, by video. */
    private val refused = HashMap<String, MutableSet<String>>()

    /** The client that minted the loaded picture, for [refused]. */
    private var loadedProfile: String? = null

    init {
        // Signing in is what opens an age gate, so every "no picture" verdict
        // and every URL minted for the old session is owed a fresh ask.
        scope.launch {
            InnerTubeXResolver.sessionGeneration.drop(1).collect {
                noPicture.clear()
                _unavailableVideoIds.value = emptySet()
                streams.clear()
                refused.clear()
                refresh()
            }
        }
        scope.launch {
            AppSettings.preferMusicOnly.drop(1).collect { refresh() }
        }
        scope.launch {
            // A held video that found no audio version settles as itself
            // without a media item change, so its picture is asked for here.
            MusicOnlyPlayback.pictureChanges.drop(1).collect { refresh() }
        }
    }

    private val _shownVideoId = MutableStateFlow<String?>(null)

    /** The video whose frames are on screen now, once its first one has landed. */
    val shownVideoId: StateFlow<String?> = _shownVideoId.asStateFlow()

    private val _unavailableVideoIds = MutableStateFlow<Set<String>>(emptySet())

    /** Videos confirmed to have no decodable picture in this session (e.g. static covers or failed streams). */
    val unavailableVideoIds: StateFlow<Set<String>> = _unavailableVideoIds.asStateFlow()

    private val _frameOn = MutableStateFlow<View?>(null)

    /** The surface the last frame was drawn to. */
    internal val frameOn: StateFlow<View?> = _frameOn.asStateFlow()

    private val _quality = MutableStateFlow(MusicVideoQualityUi())

    /** The heights the loaded video offers, the held one, and the one on screen. */
    val quality: StateFlow<MusicVideoQualityUi> = _quality.asStateFlow()

    private var prefs: android.content.SharedPreferences? = null

    /** What the loaded stream was asked for, so a failed high one can step down gradually. */
    private var loadedCap = 0

    /** Next lower cap to try when a video fails to decode at a higher height (e.g. 2160 -> 1440 -> 1080 -> 720 -> 480). */
    private val stepDownCap = HashMap<String, Int>()

    /** Loads persisted quality prefs early (called from TvStartup) so Settings changes persist before any video plays. */
    fun init(context: Context) {
        val app = context.applicationContext
        if (prefs == null) {
            prefs = app.getSharedPreferences("music_video", Context.MODE_PRIVATE).also { stored ->
                val held = stored.getInt(KEY_QUALITY, 0).takeIf { it > 0 }
                _quality.value = _quality.value.copy(held = held)
            }
        }
    }

    private val _playing = MutableStateFlow(false)

    /** Whether the audio the picture follows is playing — what keeps the screen awake. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _aspect = MutableStateFlow(16f / 9f)

    /** The picture's width over its height. */
    val aspect: StateFlow<Float> = _aspect.asStateFlow()

    private val controllerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = refresh()
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playing.value = isPlaying
            sync()
        }
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = sync()
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // A seek on the audio: follow it at once rather than on the next tick.
            lastSeekAt = 0L
            lastSpeedChangeAt = 0L
            awaitingLeadSync = false
            leadCorrectionDone = false
            sync()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            val topView = top()
            _frameOn.value = topView
            if (!awaitingLeadSync) {
                _shownVideoId.value = loadedId
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val width = videoSize.width * videoSize.pixelWidthHeightRatio
            if (width > 0f && videoSize.height > 0) {
                _aspect.value = width / videoSize.height
                _quality.value = _quality.value.copy(activeHeight = videoSize.height)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_BUFFERING) {
                wasBuffering = true
            } else if (playbackState == Player.STATE_READY) {
                val now = SystemClock.elapsedRealtime()
                if (wasBuffering) {
                    lastRebufferEndedAt = now
                    wasBuffering = false
                }
                if (seekStartedAt > 0L) {
                    val took = (now - seekStartedAt).coerceAtLeast(0L)
                    val cap = if (MusicVideoLimits.useCompactBuffer) {
                        TvVideoSyncPolicy.TV_SEEK_LEAD_CAP_MS
                    } else {
                        1_500L
                    }
                    seekLeadMs = ((seekLeadMs + took) / 2).coerceIn(0L, cap)
                    seekStartedAt = 0L
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val id = loadedId ?: return
            TrackLog.w(TAG, "video: playback failed at ${loadedCap}p (${error.errorCodeName})", about = id)
            streams.remove(id to loadedCap)
            // googlevideo turned this client's URL away: the next client in
            // InnerTubeX's catalog gets a turn, as the audio's probe does.
            val profile = loadedProfile
            if (profile != null && isRefusal(error)) {
                val skip = refused.getOrPut(id) { HashSet() }
                if (skip.add(profile) && skip.size <= MAX_REFUSED_CLIENTS) {
                    TrackLog.w(TAG, "video: $profile refused; asking the next client", about = id)
                    InnerTubeXResolver.onVideoRefused()
                    load(id)
                    return
                }
            }
            // Gradual step-down on decoder failure (e.g. 2160 -> 1440 -> 1080 -> 720 -> 480)
            // before giving up on the video entirely.
            val nextLower = STEP_DOWN_LADDER.firstOrNull { it < loadedCap }
            if (nextLower != null && (stepDownCap[id] ?: Int.MAX_VALUE) > nextLower) {
                stepDownCap[id] = nextLower
                TrackLog.w(TAG, "video: stepping down from ${loadedCap}p to ${nextLower}p", about = id)
                load(id)
                return
            }
            noPicture += id
            _unavailableVideoIds.value = noPicture.toSet()
            unload()
        }
    }

    /** The app's MediaController, whose position the picture follows. Main thread. */
    fun attach(controller: Player?) {
        if (this.controller === controller) return
        this.controller?.removeListener(controllerListener)
        this.controller = controller
        controller?.addListener(controllerListener)
        _playing.value = controller?.isPlaying == true
        refresh()
    }

    /**
     * Puts the picture on [view] ([SurfaceView] or [TextureView]) until the
     * returned release is called, unless a surface of higher [priority] holds
     * it — the full player's outranks the mini player's. Main thread.
     */
    internal fun claim(view: View, priority: Int): () -> Unit {
        releaseJob?.cancel()
        surfaces.removeAll { it.view === view }
        surfaces += SurfaceEntry(view, priority)
        val app = view.context.applicationContext
        if (MusicVideoLimits.useCompactBuffer) VideoDiskCache.ensureAsync(app)
        init(app)
        val exo = ensurePlayer(app)
        if (top() === view) {
            _frameOn.value = null
            attachSurface(exo, view)
            val audio = controller
            val audioPos = (StableSessionPlayer.running?.currentPosition ?: audio?.currentPosition ?: 0L).coerceAtLeast(0L)
            val sameLoaded = loadedId != null &&
                audio?.currentMediaItem?.mediaId == loadedId &&
                exo.playbackState != Player.STATE_IDLE
            if (sameLoaded && TvVideoSyncPolicy.shouldClaimResync(audio?.isPlaying == true, exo.currentPosition, audioPos)) {
                val cap = if (MusicVideoLimits.useCompactBuffer) TvVideoSyncPolicy.TV_SEEK_LEAD_CAP_MS else 1_500L
                val lead = seekLeadMs.coerceIn(400L, cap)
                val dur = audio?.duration?.takeIf { it > 0L }
                val target = if (dur != null) {
                    (audioPos + lead).coerceAtMost((dur - 500L).coerceAtLeast(audioPos))
                } else {
                    audioPos + lead
                }
                _shownVideoId.value = null
                awaitingLeadSync = true
                leadCorrectionDone = false
                awaitingLeadUntil = SystemClock.elapsedRealtime() + 3_500L
                exo.playWhenReady = false
                exo.seekTo(target)
                lastSeekAt = 0L
                seekStartedAt = SystemClock.elapsedRealtime()
            } else {
                repaint()
            }
        }
        refresh()
        return release@{
            val wasTop = top() === view
            surfaces.removeAll { it.view === view }
            if (!wasTop) return@release
            if (_frameOn.value === view) _frameOn.value = null
            val next = top()
            if (next != null) {
                attachSurface(exo, next)
                repaint()
            } else {
                clearSurface(exo, view)
                releaseJob = scope.launch {
                    delay(RELEASE_GRACE_MS)
                    if (surfaces.isEmpty()) unload()
                }
            }
        }
    }

    private fun attachSurface(exo: ExoPlayer, view: View) {
        when (view) {
            is SurfaceView -> exo.setVideoSurfaceView(view)
            is TextureView -> exo.setVideoTextureView(view)
        }
    }

    private fun clearSurface(exo: ExoPlayer, view: View) {
        when (view) {
            is SurfaceView -> exo.clearVideoSurfaceView(view)
            is TextureView -> exo.clearVideoTextureView(view)
        }
    }

    private fun ensurePlayer(context: Context): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .apply {
            if (MusicVideoLimits.useCompactBuffer) {
                val renderersFactory = DefaultRenderersFactory(context)
                    .setEnableDecoderFallback(true)
                    .setAllowedVideoJoiningTimeMs(2_000L)
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            forceEnableMediaCodecAsynchronousQueueing()
                        }
                    }
                setRenderersFactory(renderersFactory)
                setTrackSelector(
                    DefaultTrackSelector(context).apply {
                        setParameters(
                            buildUponParameters().setExceedRendererCapabilitiesIfNecessary(false),
                        )
                    },
                )
                setSeekParameters(
                    SeekParameters(
                        TvVideoSyncPolicy.TV_SEEK_TOLERANCE_US,
                        TvVideoSyncPolicy.TV_SEEK_TOLERANCE_US,
                    ),
                )
                // Primed for the platform's decoder pipeline latency (TV OMX needs ~650-750ms)
                // with no display mode/frame-rate switch for a picture following audio.
                setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            /* minBufferMs = */ MusicVideoLimits.minBufferMs,
                            /* maxBufferMs = */ MusicVideoLimits.maxBufferMs,
                            /* bufferForPlaybackMs = */ MusicVideoLimits.bufferForPlaybackMs,
                            /* bufferForPlaybackAfterRebufferMs = */ MusicVideoLimits.bufferForPlaybackAfterRebufferMs,
                        )
                        .setBackBuffer(2_000, false)
                        .setTargetBufferBytes(MusicVideoLimits.targetBufferBytes)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build(),
                )
                setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            }
        }
        .build()
        .apply {
            volume = 0f
            applyTrackSelectionLimits(this, MusicVideoLimits.autoHeightCap ?: AUTO_HEIGHT)
            addListener(playerListener)
        }
        .also { player = it }

    /**
     * Applies ExoPlayer track-selector caps matching [targetHeight] so a user's
     * manual 1440p/2160p choice or a 4K TV tier is never blocked by stale limits.
     */
    private fun applyTrackSelectionLimits(exo: ExoPlayer, targetHeight: Int) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .apply {
                val minW = (targetHeight * 21) / 9
                val limitW = MusicVideoLimits.maxVideoWidth
                val limitH = MusicVideoLimits.maxVideoHeight
                if (limitW != null && limitH != null) {
                    setMaxVideoSize(maxOf(limitW, minW), maxOf(limitH, targetHeight))
                } else {
                    clearVideoSizeConstraints()
                }
                val bitrate = if (targetHeight > AUTO_HEIGHT) {
                    Int.MAX_VALUE
                } else {
                    MusicVideoLimits.maxVideoBitrate ?: Int.MAX_VALUE
                }
                setMaxVideoBitrate(bitrate)
                MusicVideoLimits.maxVideoFrameRate?.let(::setMaxVideoFrameRate)
                val preferred = MusicVideoLimits.preferredVideoMimeTypes
                if (preferred.isNotEmpty()) {
                    setPreferredVideoMimeTypes(*preferred.toTypedArray())
                }
            }
            .build()
    }

    /** A paused decoder handed a new surface draws nothing until asked to. */
    private fun repaint() {
        val exo = player ?: return
        if (!exo.playWhenReady && exo.playbackState != Player.STATE_IDLE) {
            exo.seekTo(exo.currentPosition)
        }
    }

    /** The track the picture should be of: the controller's, when it is a music video. */
    private fun wanted(): Song? {
        val song = controller?.currentMediaItem?.toSong() ?: return null
        return song.takeIf {
            it.isVideo && it.videoId !in noPicture && MusicOnlyPlayback.showsPicture(it.videoId)
        }
    }

    private fun refresh() {
        val song = if (surfaces.isEmpty()) null else wanted()
        if (song == null) {
            // Switched to the audio counterpart of the loaded picture: keep
            // the paused decoder prepared so switching back is a seek inside
            // the buffer, not a resolve + prepare from cold. A move to any
            // other track still drops it now.
            val currentId = controller?.currentMediaItem?.mediaId
            val keepForSwitchBack = loadedId != null && currentId != null &&
                VersionChoiceStore.counterpartOf(currentId)?.videoId == loadedId
            if (keepForSwitchBack) {
                syncJob?.cancel()
                syncJob = null
                awaitingLeadSync = false
                leadCorrectionDone = false
                TrackAnalyzer.pausedForVideo = false
                if (MusicVideoLimits.useCompactBuffer) {
                    // Release HW MediaCodec immediately on TV so CanvasArtworkPlayer
                    // never contends for a second decoder; URL cache + ExoPlayer stay warm.
                    player?.stop()
                    player?.clearMediaItems()
                    loadedId = null
                    loadedProfile = null
                    _shownVideoId.value = null
                    _frameOn.value = null
                } else {
                    player?.playWhenReady = false
                }
                return
            }
            // The picture is kept through the grace period after its last
            // surface goes; a track change to one with none drops it now.
            if (surfaces.isNotEmpty() || wanted()?.videoId != loadedId) unload()
            return
        }
        if (song.videoId == loadedId) {
            startSync()
            return
        }
        load(song.videoId)
    }

    /**
     * Holds the picture at [height] from now on, or lets it choose with null —
     * the web player's quality box. The playing video reloads at once, at the
     * moment the audio is at.
     */
    fun setQuality(height: Int?, context: Context? = null) {
        if (context != null) init(context)
        prefs?.edit()?.apply {
            if (height == null) remove(KEY_QUALITY) else putInt(KEY_QUALITY, height)
        }?.apply()
        _quality.value = _quality.value.copy(held = height)
        val id = loadedId ?: return
        streams.entries.removeAll { it.key.first == id }
        stepDownCap.remove(id)
        load(id)
    }

    /**
     * Resolves [videoId]'s stream URL and optionally prefetches its first 512 KB
     * into [VideoDiskCache] when idle — never touching or unloading [player].
     */
    fun warmUrl(videoId: String, context: Context? = null) {
        if (!MusicVideoLimits.preloadEnabled) return
        if (videoId.isBlank() || videoId in noPicture) return
        if (context != null && MusicVideoLimits.useCompactBuffer) {
            VideoDiskCache.ensureAsync(context)
        }
        resolveOnly(videoId)
    }

    /**
     * Resolves [videoId]'s stream URL and, when no picture is on screen and
     * [loadedId] is not the currently playing track, pre-buffers it paused —
     * so a later surface claim seeks inside an already-buffered range instead
     * of starting from a cold resolve. Main thread.
     */
    fun preload(videoId: String, startPositionMs: Long? = null, context: Context? = null) {
        if (!MusicVideoLimits.preloadEnabled) return
        if (videoId.isBlank() || videoId in noPicture) return
        if (videoId == loadedId) {
            val exo = player
            if (exo != null &&
                TvVideoSyncPolicy.shouldPreloadSeek(
                    loadedId = loadedId,
                    requestedId = videoId,
                    surfacesEmpty = surfaces.isEmpty(),
                    startPositionMs = startPositionMs,
                    currentExoPosMs = exo.currentPosition,
                )
            ) {
                exo.playWhenReady = false
                exo.seekTo(startPositionMs!!.coerceAtLeast(0L))
                lastSeekAt = 0L
                leadCorrectionDone = false
            }
            return
        }
        if (context != null && MusicVideoLimits.useCompactBuffer) {
            VideoDiskCache.ensureAsync(context)
        }
        val currentId = controller?.currentMediaItem?.mediaId
        val protectingCurrent = loadedId != null && loadedId == currentId
        if ((_shownVideoId.value != null && surfaces.isNotEmpty()) || protectingCurrent) {
            resolveOnly(videoId)
            return
        }
        // Before the first surface claim there is no player to prepare into;
        // a caller with a context creates it now so pre-buffering is real.
        if (context != null) ensurePlayer(context)
        load(videoId, startPositionMs = startPositionMs, prepareOnly = true)
    }

    private var resolveOnlyJob: Job? = null
    private var resolveOnlyId: String? = null
    private var prefetchJob: Job? = null

    /** URL-only preload (+ optional 512 KB disk cache head when idle), without touching the showing player. */
    private fun resolveOnly(videoId: String) {
        val cap = capFor(videoId)
        val cached = cachedStream(videoId, cap)
        if (cached != null) {
            prefetchHeadIfIdle(videoId, cap, cached)
            return
        }
        if (resolveOnlyJob?.isActive == true && resolveOnlyId == videoId) return
        resolveOnlyId = videoId
        resolveOnlyJob = scope.launch {
            try {
                resolve(videoId, cap)?.also { stream ->
                    putCachedStream(videoId, cap, stream)
                    prefetchHeadIfIdle(videoId, cap, stream)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.d(TAG, "video preload resolve failed: ${e.message}", about = videoId)
            }
        }
    }

    private fun prefetchHeadIfIdle(
        videoId: String,
        cap: Int,
        stream: InnerTubeXResolver.VideoStream,
    ) {
        if (!MusicVideoLimits.useCompactBuffer) return
        val cache = VideoDiskCache.getIfReady() ?: return
        // Avoid competing for bandwidth while a video is actively buffering or building cushion on screen.
        val activeAheadMs = player?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L
        if (surfaces.isNotEmpty() && (player?.playbackState == Player.STATE_BUFFERING || activeAheadMs < 10_000L)) return
        val key = "$videoId:$cap"
        if (cache.getCachedBytes(key, 0L, PREFETCH_HEAD_BYTES) >= PREFETCH_HEAD_BYTES / 2) return
        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val upstream = OkHttpDataSource.Factory(Http.client)
                    .setDefaultRequestProperties(stream.headers)
                val dataSource = CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(
                        ChunkedDataSource.Factory(
                            upstream,
                            MusicVideoLimits.streamChunkBytes,
                            MusicVideoLimits.initialChunkBytes,
                        ),
                    )
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource()
                val spec = DataSpec.Builder()
                    .setUri(Uri.parse(stream.url))
                    .setPosition(0L)
                    .setLength(PREFETCH_HEAD_BYTES)
                    .setKey(key)
                    .build()
                CacheWriter(dataSource, spec, null, null).cache()
            }
        }
    }

    private fun putCachedStream(videoId: String, cap: Int, stream: InnerTubeXResolver.VideoStream) {
        val key = videoId to cap
        streams.remove(key)
        streams[key] = stream to SystemClock.elapsedRealtime()
        while (streams.size > MAX_CACHED_STREAMS) streams.remove(streams.keys.first())
    }

    /** The height asked for: the held one, else what Auto opens at for this device/connection. */
    private fun capFor(videoId: String): Int {
        val metered = AppSettings.meteredConnection.value == true
        val tierCap = MusicVideoLimits.autoHeightCap
        val auto = if (tierCap != null) {
            if (metered) minOf(METERED_HEIGHT, tierCap) else tierCap
        } else {
            if (metered) METERED_HEIGHT else AUTO_HEIGHT
        }
        val base = _quality.value.held ?: auto
        val stepped = stepDownCap[videoId]
        return if (stepped != null) minOf(base, stepped) else base
    }

    /** A refusal from googlevideo itself, as opposed to a decoder or network failure. */
    private fun isRefusal(error: PlaybackException): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .any { it.responseCode in REFUSAL_CODES }

    /**
     * [videoId]'s picture, asked plainly and then — when that found nothing —
     * as age-restricted, which InnerTubeX needs told: see
     * [InnerTubeXResolver.extractVideo]. A video that needed it is asked that
     * way from the start next time.
     */
    private suspend fun resolve(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val refusedHere = refused[videoId].orEmpty()
        return try {
            withVisionOsFallback(videoId, cap, refusedHere - StreamResolver.NEWPIPE_VIDEO_PROFILE)
        } catch (e: StreamResolveException) {
            // Every client InnerTubeX may take a picture from was turned away.
            // NewPipe asks with clients of its own; a video with no picture at
            // all (NO_MUSIC_VIDEO), or one NewPipe's link was already refused
            // for, keeps InnerTubeX's answer.
            if (e.reason !in NEWPIPE_REASONS || StreamResolver.NEWPIPE_VIDEO_PROFILE in refusedHere) throw e
            TrackLog.w(TAG, "video: InnerTubeX found no picture (${e.reason}); asking NewPipe", about = videoId)
            val fallback = try {
                StreamResolver.newPipeVideo(videoId, cap)
            } catch (c: CancellationException) {
                throw c
            } catch (n: Exception) {
                TrackLog.w(TAG, "video: NewPipe found none either: ${n.javaClass.simpleName}: ${n.message}", about = videoId)
                null
            }
            fallback ?: throw e
        }
    }

    /**
     * InnerTubeX's usual ask for the picture, with the visionOS client
     * ([InnerTubeXResolver.VISIONOS_CLIENT]) as its fallback.
     *
     * A fallback that waits for the usual ask to give up starts late: when
     * every video client is refused, InnerTubeX tries them signed in, then
     * signed out, then embedded, and that took 16 seconds in a listener's log.
     * So visionOS starts once the usual ask is [VISIONOS_DELAY_MS] in without a
     * picture, or as soon as it fails, and the first picture either finds is
     * shown. An answer that the video has no picture (a catalogue track's still
     * cover) stands, and visionOS isn't asked again once its link was refused.
     */
    private suspend fun withVisionOsFallback(
        videoId: String,
        cap: Int,
        skip: Set<String>,
    ): InnerTubeXResolver.VideoStream? = coroutineScope {
        val usual = async { attempt { innerTubeXPicture(videoId, cap, skip) } }
        if (skip.any { it.startsWith(InnerTubeXResolver.VISIONOS_CLIENT) }) {
            return@coroutineScope usual.await().getOrThrow()
        }
        val delayMs = when {
            cap > AUTO_HEIGHT -> MusicVideoLimits.visionOsDelayMs
            Innertube.cookie.isNullOrBlank() || lastExtractUsedVisionOs -> 0L
            else -> MusicVideoLimits.visionOsDelayMs
        }
        val early = if (delayMs <= 0L) null else withTimeoutOrNull(delayMs) { usual.await() }
        // Found, or found there is none: either way the usual answer stands.
        if (early?.isSuccess == true) {
            lastExtractUsedVisionOs = false
            return@coroutineScope early.getOrThrow()
        }

        TrackLog.d(
            TAG,
            if (early == null) "video: racing visionOS (delay=${delayMs}ms)"
            else "video: usual clients failed; asking visionOS",
            about = videoId,
        )
        val vision = async {
            attempt {
                withContext(Dispatchers.IO) {
                    InnerTubeXResolver.extractVideo(
                        videoId, cap, skip, client = InnerTubeXResolver.VISIONOS_CLIENT,
                    )
                }
            }
        }
        val usualFirst = early == null && select {
            usual.onAwait { true }
            vision.onAwait { false }
        }
        if (usualFirst) {
            val result = usual.await()
            if (result.isSuccess) {
                vision.cancel()
                lastExtractUsedVisionOs = false
                return@coroutineScope result.getOrThrow()
            }
        }
        // The usual ask failed, or visionOS answered first.
        val found = vision.await().getOrNull()
        if (found != null) {
            // If visionOS won with a lower resolution than requested while the primary
            // ask is still running, give the primary ask a brief grace window for 2K/4K.
            if (early == null && found.height < cap) {
                val better = withTimeoutOrNull(VISIONOS_UPGRADE_GRACE_MS) { usual.await() }
                    ?.getOrNull()
                if (better != null && better.height > found.height) {
                    lastExtractUsedVisionOs = false
                    TrackLog.d(TAG, "video: primary delivered ${better.height}p over visionOS ${found.height}p", about = videoId)
                    return@coroutineScope better
                }
            }
            usual.cancel()
            lastExtractUsedVisionOs = true
            TrackLog.d(TAG, "video: visionOS found the picture (${found.height}p)", about = videoId)
            return@coroutineScope found
        }
        // visionOS had nothing: the usual ask's answer is the one to act on.
        lastExtractUsedVisionOs = false
        usual.await().getOrThrow()
    }

    /** [block]'s outcome, with cancellation still cancelling. */
    private suspend inline fun <T> attempt(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Result.failure(e)
        }

    private suspend fun innerTubeXPicture(
        videoId: String,
        cap: Int,
        skip: Set<String>,
    ): InnerTubeXResolver.VideoStream? {
        if (videoId !in ageGated) {
            val plain = try {
                withContext(Dispatchers.IO) { InnerTubeXResolver.extractVideo(videoId, cap, skip) }
            } catch (e: StreamResolveException) {
                if (e.reason !in ESCALATED_REASONS) throw e
                null
            }
            if (plain != null) return plain
            TrackLog.d(TAG, "video: nothing asked plainly; asking as age-restricted", about = videoId)
        }
        return withContext(Dispatchers.IO) {
            InnerTubeXResolver.extractVideo(videoId, cap, skip, ageRestricted = true)
        }?.also { ageGated += videoId }
    }

    private fun load(videoId: String, startPositionMs: Long? = null, prepareOnly: Boolean = false) {
        // Cancel in-flight jobs without calling player.stop()/clearMediaItems(),
        // so ExoPlayer can reuse its warm MediaCodec when loading the next video.
        loadJob?.cancel()
        loadJob = null
        syncJob?.cancel()
        syncJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        inSyncStreak = 0
        nudgingSync = false
        awaitingLeadSync = false
        leadCorrectionDone = false
        lastSpeedChangeAt = 0L
        if (!prepareOnly) TrackAnalyzer.pausedForVideo = true
        val sameVideo = loadedId == videoId
        loadedId = videoId
        loadedProfile = null
        _shownVideoId.value = null
        _frameOn.value = null
        if (!sameVideo) {
            _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        } else {
            _quality.value = _quality.value.copy(activeHeight = null)
        }
        val cap = capFor(videoId)
        loadedCap = cap
        loadJob = scope.launch {
            val stream = try {
                cachedStream(videoId, cap)
                    ?: resolve(videoId, cap)?.also { putCachedStream(videoId, cap, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamResolveException) {
                TrackLog.w(TAG, "video: no picture (${e.reason}): ${e.message}", about = videoId)
                // InnerTubeX's message is generic; what each client was told is
                // only in its diagnostics, and it's what says why.
                e.diagnostics?.let { d ->
                    d.attempts.forEach { a ->
                        TrackLog.w(TAG, "video: ${a.profileId} (${a.clientName}): ${a.outcome}", about = videoId)
                    }
                    if (d.attempts.isEmpty()) {
                        TrackLog.w(TAG, "video: no client attempts recorded", about = videoId)
                    }
                }
                if (loadedId != videoId) return@launch
                loadedId = null
                // Settled until something changes it: the age gate by a sign-in
                // (which clears [noPicture]), the rest not at all. A network
                // failure is asked again on the next surface or track change.
                if (e.reason != StreamResolveException.Reason.NETWORK) {
                    noPicture += videoId
                    _unavailableVideoIds.value = noPicture.toSet()
                }
                return@launch
            } catch (e: Exception) {
                // Not remembered as pictureless: the next surface or track
                // change asks again.
                TrackLog.w(TAG, "video: couldn't resolve the picture: ${e.message}", about = videoId)
                if (loadedId == videoId) loadedId = null
                return@launch
            }
            if (loadedId != videoId) return@launch
            // A catalogue track's "video" is its cover held still; nothing to show.
            if (stream == null || stream.aspect < MIN_VIDEO_ASPECT) {
                noPicture += videoId
                _unavailableVideoIds.value = noPicture.toSet()
                loadedId = null
                return@launch
            }
            val exo = player ?: return@launch
            applyTrackSelectionLimits(exo, maxOf(cap, stream.height))
            val upstream = OkHttpDataSource.Factory(Http.client)
                .setDefaultRequestProperties(stream.headers)
            val chunked = if (MusicVideoLimits.useCompactBuffer) {
                val isHighRes = cap > AUTO_HEIGHT || stream.height > AUTO_HEIGHT
                val streamChunk = if (isHighRes) MusicVideoLimits.highResChunkBytes else MusicVideoLimits.streamChunkBytes
                val initChunk = if (isHighRes) MusicVideoLimits.highResInitialChunkBytes else MusicVideoLimits.initialChunkBytes
                VideoDiskCache.wrap(
                    ChunkedDataSource.Factory(
                        upstream,
                        streamChunk,
                        initChunk,
                        prefetchUpstreamFactory = upstream.takeIf { MusicVideoLimits.prefetchNextChunk },
                    ),
                )
            } else {
                ChunkedDataSource.Factory(upstream, CHUNK_BYTES)
            }
            val item = MediaItem.Builder()
                .setUri(stream.url)
                .setCustomCacheKey("$videoId:$cap")
                .build()
            val source = ProgressiveMediaSource.Factory(chunked).createMediaSource(item)
            if (stream.aspect > 0f) _aspect.value = stream.aspect
            _quality.value = _quality.value.copy(heights = stream.heights, activeHeight = stream.height)
            loadedProfile = stream.profileId
            // On TV (compact buffer), mid-song starts lead the audio so the 4K
            // decoder finishes buffering and lands its first frame while audio
            // catches up — avoiding a guaranteed post-join hard seek/flush.
            val ctl = controller
            val liveAudioPos = StableSessionPlayer.running?.currentPosition ?: ctl?.currentPosition
            val isMidSongTvStart = !prepareOnly &&
                MusicVideoLimits.useCompactBuffer &&
                ctl?.isPlaying == true &&
                ctl.currentMediaItem?.mediaId == videoId &&
                startPositionMs == null
            val live = (liveAudioPos ?: 0L).coerceAtLeast(0L)
            val start = when {
                startPositionMs != null -> startPositionMs.coerceAtLeast(0L)
                isMidSongTvStart && live > 0L -> {
                    val startLead = if (cap > AUTO_HEIGHT || stream.height > AUTO_HEIGHT) 1_600L else 800L
                    val dur = ctl?.duration?.takeIf { it > 0L }
                    val target = if (dur != null) {
                        (live + startLead).coerceAtMost((dur - 1_500L).coerceAtLeast(live))
                    } else {
                        live + startLead
                    }
                    awaitingLeadSync = target > live + 150L
                    if (awaitingLeadSync) {
                        leadCorrectionDone = false
                        awaitingLeadUntil = SystemClock.elapsedRealtime() + 3_500L
                    }
                    target
                }
                ctl?.currentMediaItem?.mediaId == videoId -> live
                else -> 0L
            }
            exo.setMediaSource(source, start)
            exo.playWhenReady = !prepareOnly && !awaitingLeadSync && ctl?.isPlaying == true &&
                ctl.currentMediaItem?.mediaId == videoId
            exo.prepare()
            val now = SystemClock.elapsedRealtime()
            lastSeekAt = if (prepareOnly) 0L else now
            seekStartedAt = if (prepareOnly) 0L else now
            // A pre-buffered picture has no surface and nobody following its
            // clock yet; the sync loop starts when one claims it (refresh).
            if (!prepareOnly) startSync()
        }
    }

    private fun cachedStream(videoId: String, cap: Int): InnerTubeXResolver.VideoStream? {
        val key = videoId to cap
        val (stream, at) = streams[key] ?: return null
        if (SystemClock.elapsedRealtime() - at > STREAM_TTL_MS) {
            streams.remove(key)
            return null
        }
        return stream
    }

    private fun unload() {
        loadJob?.cancel()
        loadJob = null
        syncJob?.cancel()
        syncJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        inSyncStreak = 0
        nudgingSync = false
        awaitingLeadSync = false
        leadCorrectionDone = false
        lastSpeedChangeAt = 0L
        TrackAnalyzer.pausedForVideo = false
        loadedId = null
        loadedProfile = null
        _shownVideoId.value = null
        _frameOn.value = null
        _quality.value = _quality.value.copy(heights = emptyList(), activeHeight = null)
        player?.let {
            it.stop()
            it.clearMediaItems()
        }
        while (streams.size > MAX_CACHED_STREAMS) streams.remove(streams.keys.first())
    }

    private fun startSync() {
        if (syncJob?.isActive == true) return
        TrackAnalyzer.pausedForVideo = true
        inSyncStreak = 0
        nudgingSync = false
        syncJob = scope.launch {
            while (isActive) {
                sync()
                val interval = if (MusicVideoLimits.useCompactBuffer) {
                    TvVideoSyncPolicy.syncTickIntervalMs(awaitingLeadSync, nudgingSync, inSyncStreak)
                } else {
                    when {
                        awaitingLeadSync -> 50L
                        inSyncStreak >= 4 -> 500L
                        else -> SYNC_EVERY_MS
                    }
                }
                delay(interval)
            }
        }
    }

    /** Holds the picture to the audio: same play state, same rate, the same moment. */
    private fun sync() {
        val audio = controller ?: return
        val exo = player ?: return
        if (loadedId == null || exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) {
            awaitingLeadSync = false
            return
        }
        val speed = audio.playbackParameters.speed
        val audioPos = StableSessionPlayer.running?.currentPosition ?: audio.currentPosition
        val now = SystemClock.elapsedRealtime()
        if (!audio.isPlaying) {
            inSyncStreak = 0
            nudgingSync = false
            awaitingLeadSync = false
            leadCorrectionDone = false
            exo.playWhenReady = false
            setSpeed(exo, speed)
            // Paused: the exact frame, so a scrub shows where it lands.
            if (abs(exo.currentPosition - audioPos) > 40L && now - lastSeekAt > 120L) seek(exo, audioPos)
            if (_frameOn.value === top() && _shownVideoId.value == null) {
                _shownVideoId.value = loadedId
            }
            return
        }
        if (awaitingLeadSync) {
            val leadRemaining = exo.currentPosition - audioPos
            when (
                TvVideoSyncPolicy.evaluateLeadGate(
                    playbackState = exo.playbackState,
                    leadRemainingMs = leadRemaining,
                    nowMs = now,
                    awaitingUntilMs = awaitingLeadUntil,
                    leadCorrectionDone = leadCorrectionDone,
                )
            ) {
                TvVideoSyncPolicy.LeadGateAction.HOLD -> {
                    exo.playWhenReady = false
                    return
                }
                TvVideoSyncPolicy.LeadGateAction.ONE_SHOT_SEEK -> {
                    leadCorrectionDone = true
                    _shownVideoId.value = null
                    val cap = if (MusicVideoLimits.useCompactBuffer) TvVideoSyncPolicy.TV_SEEK_LEAD_CAP_MS else 1_500L
                    val lead = seekLeadMs.coerceIn(400L, cap)
                    awaitingLeadUntil = now + 3_500L
                    exo.playWhenReady = false
                    seek(exo, audioPos + lead)
                    return
                }
                TvVideoSyncPolicy.LeadGateAction.RELEASE -> {
                    awaitingLeadSync = false
                    exo.playWhenReady = true
                    setSpeed(exo, speed)
                    lastSpeedChangeAt = now
                    if (_frameOn.value === top() && _shownVideoId.value == null) {
                        _shownVideoId.value = loadedId
                    }
                }
            }
        }
        exo.playWhenReady = true
        if (exo.playbackState == Player.STATE_BUFFERING) {
            inSyncStreak = 0
            nudgingSync = false
            return
        }
        val drift = exo.currentPosition - audioPos
        if (MusicVideoLimits.useCompactBuffer) {
            val bufferedAheadMs = (exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L)
            when (
                val decision = TvVideoSyncPolicy.evaluateTvSync(
                    driftMs = drift,
                    audioPosMs = audioPos,
                    baseSpeed = speed,
                    currentSpeed = exo.playbackParameters.speed,
                    seekLeadMs = seekLeadMs,
                    bufferedAheadMs = bufferedAheadMs,
                    nowMs = now,
                    lastSeekAtMs = lastSeekAt,
                    lastRebufferEndedAtMs = lastRebufferEndedAt,
                    lastSpeedChangeAtMs = lastSpeedChangeAt,
                    wasNudging = nudgingSync,
                )
            ) {
                is TvVideoSyncPolicy.SyncDecision.HardSeek -> {
                    inSyncStreak = 0
                    nudgingSync = false
                    seek(exo, decision.targetPosMs)
                }
                is TvVideoSyncPolicy.SyncDecision.AdjustSpeed -> {
                    nudgingSync = decision.nudging
                    if (decision.inSync) inSyncStreak++ else inSyncStreak = 0
                    setSpeed(exo, decision.targetSpeed)
                    lastSpeedChangeAt = now
                }
                is TvVideoSyncPolicy.SyncDecision.KeepState -> {
                    nudgingSync = decision.nudging
                    if (decision.inSync) inSyncStreak++ else inSyncStreak = 0
                }
            }
            return
        }
        if (abs(drift) > SEEK_DRIFT_MS) {
            inSyncStreak = 0
            nudgingSync = false
            if (now - lastSeekAt > SEEK_COOLDOWN_MS) seek(exo, audioPos + seekLeadMs)
            return
        }
        if (abs(drift) < 40L) {
            inSyncStreak++
        } else {
            inSyncStreak = 0
        }
        // Catch up (or wait) over about a second, rather than jumping.
        val nudge = if (abs(drift) > IGNORE_DRIFT_MS) (-drift / 1000f).coerceIn(-0.1f, 0.1f) else 0f
        setSpeed(exo, speed * (1f + nudge))
    }

    private fun seek(exo: ExoPlayer, positionMs: Long) {
        lastSeekAt = SystemClock.elapsedRealtime()
        seekStartedAt = lastSeekAt
        exo.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun setSpeed(exo: ExoPlayer, speed: Float) {
        if (abs(exo.playbackParameters.speed - speed) > 0.005f) {
            exo.playbackParameters = PlaybackParameters(speed)
        }
    }

    /** Narrower than this is a cover held still, not a picture worth showing. */
    private const val MIN_VIDEO_ASPECT = 1.2f

    /** Where Auto opens, as on the web player: the top of YouTube's H.264 ladder. */
    private const val AUTO_HEIGHT = 1080
    private const val METERED_HEIGHT = 480
    private const val KEY_QUALITY = "quality"

    /** The same as the audio's: googlevideo's ways of refusing a URL. */
    private val REFUSAL_CODES = setOf(403, 404, 410)

    /** How many refused clients a picture is worth before it's given up — the audio's three. */
    private const val MAX_REFUSED_CLIENTS = 3

    /**
     * What the plain ask fails with when the age gate is why: InnerTubeX names
     * the gate only when no client answered at all, and otherwise reports the
     * clients that answered without a picture as no playable stream.
     */
    private val ESCALATED_REASONS = setOf(
        StreamResolveException.Reason.AGE_RESTRICTED,
        StreamResolveException.Reason.NO_PLAYABLE_STREAM,
    )

    /**
     * What InnerTubeX fails with when its video clients were turned away rather
     * than the video having no picture: worth NewPipe's second opinion. Not the
     * age gate, which NewPipe can't pass signed out, nor a network failure,
     * which would fail NewPipe the same way.
     */
    /** How long the usual picture ask has before visionOS starts beside it. */
    private const val VISIONOS_DELAY_MS = 2_000L

    /** Extra time given to the primary client when visionOS answered first below the requested cap. */
    private const val VISIONOS_UPGRADE_GRACE_MS = 1_500L

    /** Step-down rungs tried when a higher resolution fails to decode on this hardware. */
    private val STEP_DOWN_LADDER = listOf(1440, 1080, 720, 480)

    private val NEWPIPE_REASONS = setOf(
        StreamResolveException.Reason.UNAVAILABLE,
        StreamResolveException.Reason.NO_PLAYABLE_STREAM,
        StreamResolveException.Reason.EXPLICIT_UNSUPPORTED,
        StreamResolveException.Reason.UNKNOWN,
    )
}

/**
 * Where the playing music video shows: [videoId]'s picture, fitted into or
 * cropped to these bounds. Shows nothing until a frame of that video has
 * landed here, so a caller keeps its still artwork underneath and the picture
 * fades in over it. Holds the picture only while the app is on screen.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun AndroidMusicVideo(
    videoId: String,
    fit: Boolean,
    onRenderedChanged: (Boolean) -> Unit,
    modifier: Modifier,
    /** Which surface wins when two are mounted: the full player's, over the mini player's. */
    priority: Int = 1,
    /** Use hardware overlay [SurfaceView] (recommended for fullscreen TV playback). */
    useSurfaceView: Boolean = false,
    /** Reveal first frame immediately with zero fade animation (low-tier TV). */
    instantReveal: Boolean = false,
) {
    val foreground = rememberIsForeground()
    var view by remember(useSurfaceView) { mutableStateOf<View?>(null) }
    DisposableEffect(view, foreground, priority) {
        val target = view
        val release = if (target != null && foreground) MusicVideoEngine.claim(target, priority) else null
        onDispose { release?.invoke() }
    }

    val shown by MusicVideoEngine.shownVideoId.collectAsStateWithLifecycle()
    val frameOn by MusicVideoEngine.frameOn.collectAsStateWithLifecycle()
    val aspect by MusicVideoEngine.aspect.collectAsStateWithLifecycle()
    val rendered = view != null && frameOn === view && shown == videoId

    // SurfaceView fullscreen callers (TV) already manage keepScreenOn at the screen
    // level and never alpha-fade, so skip collecting playing / running animateFloatAsState.
    if (!useSurfaceView) {
        val playing by MusicVideoEngine.playing.collectAsStateWithLifecycle()
        val awake = rendered && playing
        LaunchedEffect(view, awake) { view?.keepScreenOn = awake }
    }

    val report by rememberUpdatedState(onRenderedChanged)
    LaunchedEffect(rendered) { report(rendered) }
    DisposableEffect(Unit) { onDispose { report(false) } }

    val alpha = if (instantReveal || useSurfaceView) {
        if (rendered) 1f else 0f
    } else {
        animateFloatAsState(
            targetValue = if (rendered) 1f else 0f,
            animationSpec = tween(durationMillis = 320),
            label = "musicVideoAlpha",
        ).value
    }

    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                if (useSurfaceView) {
                    SurfaceView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        view = this
                    }
                } else {
                    TextureView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        // Blend rather than punch a hole: the still art stays
                        // visible underneath for the length of the fade.
                        isOpaque = false
                        this.alpha = 0f
                        view = this
                    }
                }
            },
            update = { v ->
                if (v is TextureView) {
                    val opaque = rendered && alpha >= 0.999f
                    if (v.isOpaque != opaque) v.isOpaque = opaque
                    v.alpha = alpha
                }
            },
            onRelease = { if (view === it) view = null },
            // The picture at its own shape: letterboxed into the bounds, or
            // overflowing them and cropped by the clip above.
            modifier = Modifier.layout { measurable, constraints ->
                val width = constraints.maxWidth
                val height = if (constraints.hasBoundedHeight) {
                    constraints.maxHeight
                } else {
                    (width / aspect).roundToInt()
                }
                val boundsAspect = width.toFloat() / height.coerceAtLeast(1)
                val wider = boundsAspect > aspect
                val (w, h) = if (wider == fit) {
                    (height * aspect).roundToInt() to height
                } else {
                    width to (width / aspect).roundToInt()
                }
                val placeable = measurable.measure(Constraints.fixed(w.coerceAtLeast(1), h.coerceAtLeast(1)))
                layout(width, height) {
                    placeable.place((width - w) / 2, (height - h) / 2)
                }
            },
        )
    }
}

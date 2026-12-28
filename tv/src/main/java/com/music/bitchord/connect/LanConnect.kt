package com.music.bitchord.connect

import android.content.Context
import android.os.SystemClock
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.cast.RemoteSpeaker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * TV's override of `LanConnect` (via `tv/build.gradle.kts`'s `replacedByTv`).
 *
 * Keeps the exact public/internal API surface expected by shared `app/src/main/java`
 * callers (`BitChordApplication`, `PlaybackService`, `MainViewModel`,
 * `AndroidPlayerHost`, `MainActivity`, `ConnectSettings`, `PcSpeaker`), while
 * running the official BitChord-PC dialler/client stack underneath instead of a
 * phone server socket.
 */
object LanConnect {

    /** A phone connected right now. */
    data class Peer(
        val id: String,
        val name: String,
        val platform: String,
        val form: String,
        val state: State? = null,
        val stateAt: Long = 0L,
        val queue: Queue? = null,
        val addons: List<ConnectAddon>? = null,
    ) {
        fun positionNow(): Long {
            val s = state ?: return 0L
            if (!s.playing || s.buffering) return s.positionMs
            val ran = ((SystemClock.elapsedRealtime() - stateAt) * s.rate).toLong()
            return (s.positionMs + ran).let {
                if (s.durationMs > 0) it.coerceAtMost(s.durationMs) else it
            }
        }
    }

    /** Kept for binary/source compatibility with shared phone callers; always null on TV. */
    data class PairingRequest(
        val name: String,
        val platform: String,
        val form: String,
        val code: String,
    )

    private val emptyPeers = MutableStateFlow<List<Peer>>(emptyList())
    private val noPairing = MutableStateFlow<PairingRequest?>(null)
    private val emptyPaired = MutableStateFlow<List<PairedDevice>>(emptyList())
    private val disabled = MutableStateFlow(false)
    private val emptyName = MutableStateFlow("")
    private val noSpeakerPeer = MutableStateFlow<String?>(null)
    private val noSpeakerVolume = MutableStateFlow<Float?>(null)
    private val emptyDevices = MutableStateFlow<List<TvConnectDevice>>(emptyList())
    private val noOutboundPairing = MutableStateFlow<TvConnectPairing?>(null)
    private val notScanning = MutableStateFlow(false)
    private val noError = MutableStateFlow<String?>(null)

    private var manager: TvConnectManager? = null
    private var session: TvConnectSession? = null

    val peers: StateFlow<List<Peer>> get() = manager?.peers ?: emptyPeers
    val pairing: StateFlow<PairingRequest?> = noPairing.asStateFlow()
    val paired: StateFlow<List<PairedDevice>> get() = manager?.paired ?: emptyPaired
    val enabled: StateFlow<Boolean> get() = manager?.enabled ?: disabled
    val name: StateFlow<String> get() = manager?.name ?: emptyName
    val speakerPeer: StateFlow<String?> get() = session?.speakerPeer ?: noSpeakerPeer
    val speakerVolume: StateFlow<Float?> get() = session?.speakerVolume ?: noSpeakerVolume

    // ---- TV PC-role APIs --------------------------------------------------------

    val devices: StateFlow<List<TvConnectDevice>> get() = manager?.devices ?: emptyDevices
    val outboundPairing: StateFlow<TvConnectPairing?> get() = manager?.pairing ?: noOutboundPairing
    val scanning: StateFlow<Boolean> get() = manager?.scanning ?: notScanning
    val error: StateFlow<String?> get() = manager?.error ?: noError

    @Synchronized
    fun init(context: Context) {
        if (manager != null) return
        val app = context.applicationContext
        lateinit var mgr: TvConnectManager
        val sess = TvConnectSession(
            context = app,
            send = { peerId, message -> mgr.send(peerId, message) },
            connectedIds = { mgr.connectedIds() },
            peerName = { id -> mgr.peerName(id) },
            deviceOf = { id -> mgr.deviceOf(id) },
        )
        mgr = TvConnectManager(
            context = app,
            onMessage = sess::onMessage,
            onPeerConnected = sess::onPeerConnected,
            onPeerDisconnected = sess::onPeerDisconnected,
        )
        session = sess
        manager = mgr
        mgr.startAsync(initialDelayMs = 3_000L)
    }

    // ---- Settings ---------------------------------------------------------------

    fun setEnabled(on: Boolean) {
        manager?.setEnabled(on)
    }

    fun rename(name: String?) {
        manager?.rename(name)
    }

    fun forget(id: String) {
        manager?.forget(id)
    }

    fun acceptPairing() = Unit

    fun declinePairing() = Unit

    fun rescan() {
        manager?.rescan()
    }

    fun pair(id: String) {
        manager?.pair(id)
    }

    fun cancelPairing() {
        manager?.cancelPairing()
    }

    fun clearPairingResult() {
        manager?.clearPairingResult()
    }

    fun connectManual(host: String) {
        manager?.connectManual(host)
    }

    fun clearError() {
        manager?.clearError()
    }

    // ---- Speaker & two-way handoff ---------------------------------------------

    fun createSpeaker(localPlayer: () -> ExoPlayer?, onChanged: () -> Unit): RemoteSpeaker =
        session?.createSpeaker(localPlayer, onChanged)
            ?: com.music.bitchord.playback.cast.NoSpeaker

    fun releaseSpeaker() {
        session?.releaseSpeaker()
    }

    fun selectPeer(id: String) {
        session?.selectPeer(id)
    }

    fun transferTo(id: String) = selectPeer(id)

    fun leavePeer(resumeHere: Boolean = true) {
        session?.leavePeer(resumeHere)
    }

    fun takeBack() = leavePeer(resumeHere = true)

    fun setPeerVolume(fraction: Float) {
        session?.setPeerVolume(fraction)
    }

    // ---- Likes & Addons ---------------------------------------------------------

    fun announceLike(videoId: String, status: LikeStatus) {
        session?.announceLike(videoId, status)
    }

    fun requestAddons(peerId: String) {
        manager?.send(peerId, AddonsRequest)
    }

    fun hasAddon(url: String): Boolean = false

    fun installAddon(addon: ConnectAddon) = Unit
}

/** What a peer needs to find and show one of this TV's tracks. */
internal fun Song.toConnect() = ConnectTrack(
    id = videoId,
    title = title,
    artist = artist,
    artistId = artistId,
    album = albumName,
    albumId = albumId,
    durationMs = durationText?.let(::parseDurationMs),
    thumbnail = thumbnailUrl,
    explicit = isExplicit == true,
    video = isVideo,
)

internal fun ConnectTrack.toSong() = Song(
    videoId = id,
    title = title,
    artist = artist,
    thumbnailUrl = thumbnail,
    durationText = durationMs?.let(::formatDuration),
    artistId = artistId,
    albumId = albumId,
    albumName = album,
    isVideo = video,
    isExplicit = explicit,
)

/** "3:45" or "1:02:03" to milliseconds. */
internal fun parseDurationMs(text: String): Long? {
    val parts = text.trim().split(':').map { it.toLongOrNull() ?: return null }
    if (parts.isEmpty() || parts.size > 3) return null
    return parts.fold(0L) { acc, n -> acc * 60 + n } * 1000
}

internal fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** A YouTube video id: the only kind of track BitChord Connect can play across devices. */
internal fun isPortable(id: String): Boolean = Regex("^[A-Za-z0-9_-]{11}$").matches(id)

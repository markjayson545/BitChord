package com.music.bitchord.ui.tv.guest

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.playback.QueueCoordinator
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.ui.player.KaraokeStem
import com.music.bitchord.ui.player.KaraokeStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import kotlin.math.abs

/**
 * Ultra-lightweight outbound WebSocket bridge for the companion `bitchord-karaoke-web` server.
 *
 * The TV runs ZERO HTTP hosting, ZERO search scraping, and ZERO lyrics fetching.
 * It opens a single outbound WebSocket (`/ws/tv`), advertises its playback/queue snapshot,
 * and strictly accepts ONLY `queue_add` and `queue_next` commands (karaoke-machine mode).
 */
object TvGuestBridge {
    private const val TAG = "TvGuestBridge"
    const val DEFAULT_PORT = 8766
    private const val MAX_REPORTED_QUEUE = 60
    private const val DRIFT_MS = 450L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }

    private val client: HttpClient by lazy {
        HttpClient(OkHttp) {
            install(WebSockets) {
                pingIntervalMillis = 15_000
            }
        }
    }

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _guestCount = MutableStateFlow(0)
    val guestCount: StateFlow<Int> = _guestCount.asStateFlow()

    private val _qrUrl = MutableStateFlow("")
    val qrUrl: StateFlow<String> = _qrUrl.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _guestToast = MutableStateFlow<String?>(null)
    val guestToast: StateFlow<String?> = _guestToast.asStateFlow()

    @Volatile
    private var controllerRef: MediaController? = null

    @Volatile
    private var latestPlayerState: PlayerState? = null

    @Volatile
    private var sendFrame: ((String) -> Unit)? = null

    private var connectionJob: Job? = null
    private var activeServerUrl: String = ""
    private var lastStateSignature: String = ""
    private var lastSentAtMs: Long = 0L
    private var lastSentMonoMs: Long = 0L
    private var lastSentPosMs: Long = 0L
    private var lastSentPlaying: Boolean = false
    private var lastSentRate: Float = 1f
    private var toastClearRunnable: Runnable? = null

    private var listenedController: MediaController? = null
    private val playerEvents = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            publishState(force = true)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            publishState(force = true)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            publishState(force = true)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            publishState(force = true)
        }
    }

    private fun attachListener(controller: MediaController?) {
        main.post {
            if (listenedController === controller) return@post
            runCatching { listenedController?.removeListener(playerEvents) }
            listenedController = controller
            runCatching { controller?.addListener(playerEvents) }
        }
    }

    private fun isKaraokeAvailable(): Boolean =
        AppSettings.karaokeFeature.value && TvSettings.karaokeServerUrl.value.isNotBlank()

    private fun karaokeStatusWire(status: KaraokeStatus): String = when (status) {
        KaraokeStatus.Off -> "off"
        KaraokeStatus.Preparing -> "preparing"
        KaraokeStatus.Singing -> "singing"
        KaraokeStatus.Failed, KaraokeStatus.NotOnThisOutput -> "failed"
    }

    private val GENERIC_MODEL_REGEX = Regex(
        "(sdk_|emulator|generic|x86|arm64|aosp|gphone|atv64|localhost)",
        RegexOption.IGNORE_CASE,
    )

    /** Returns a friendly consumer-facing TV name, avoiding raw emulator/SDK model IDs. */
    internal fun friendlyDeviceName(nickname: String?, model: String?): String {
        val trimmedNick = nickname?.trim().orEmpty()
        if (trimmedNick.isNotEmpty() && !trimmedNick.equals("Listener", ignoreCase = true)) {
            return trimmedNick
        }
        val trimmedModel = model?.trim().orEmpty()
        if (trimmedModel.isEmpty() || GENERIC_MODEL_REGEX.containsMatchIn(trimmedModel)) {
            return "BitChord TV"
        }
        return trimmedModel
    }

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    private fun hostOf(url: String): String? = runCatching {
        URI(normalizeHttpUrl(url)).host?.lowercase()?.trim('[', ']')
    }.getOrNull()

    private fun isLoopbackOrEmulatorHost(host: String): Boolean =
        host == "localhost" ||
            host == "0.0.0.0" ||
            host == "::1" ||
            host == "10.0.2.2" ||
            host.startsWith("127.")

    private fun isDockerBridgeHost(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val first = parts[0].toIntOrNull() ?: return false
        val second = parts[1].toIntOrNull() ?: return false
        return first == 172 && second in 16..31
    }

    private fun isCustomDomainHost(host: String): Boolean =
        !isLoopbackOrEmulatorHost(host) && !IPV4_REGEX.matches(host) && !host.contains(':')

    /**
     * Chooses the best QR code URL reachable by phones on the same Wi-Fi/LAN.
     * Prevents Docker's internal bridge IP (`172.16–31.x.x`) or `localhost` from
     * overwriting the real LAN address the TV itself connected to.
     */
    internal fun resolveQrUrl(connectedUrl: String, reportedLanUrl: String): String {
        val connected = normalizeHttpUrl(connectedUrl)
        val reported = normalizeHttpUrl(reportedLanUrl)
        val connectedHost = if (connected.isNotBlank()) hostOf(connected) else null
        val reportedHost = if (reported.isNotBlank()) hostOf(reported) else null

        if (reported.isNotBlank() && reportedHost != null && isCustomDomainHost(reportedHost)) {
            return reported
        }
        if (connected.isNotBlank() && connectedHost != null && !isLoopbackOrEmulatorHost(connectedHost)) {
            return connected
        }
        if (reported.isNotBlank() && reportedHost != null &&
            !isLoopbackOrEmulatorHost(reportedHost) && !isDockerBridgeHost(reportedHost)
        ) {
            return reported
        }
        if (reported.isNotBlank() && reportedHost != null && !isLoopbackOrEmulatorHost(reportedHost)) {
            return reported
        }
        return connected.ifBlank { reported }
    }

    /** Derives the default Guest Web URL (`http://<host>:8766`) from a Karaoke server URL if set. */
    fun deriveGuestUrlFromKaraoke(karaokeUrl: String): String {
        val trimmed = karaokeUrl.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val uri = URI(if (trimmed.contains("://")) trimmed else "http://$trimmed")
            val scheme = if (uri.scheme.equals("https", ignoreCase = true)) "https" else "http"
            val host = uri.host ?: return ""
            val port = if (scheme == "https" && uri.port == 443) "" else ":$DEFAULT_PORT"
            "$scheme://$host$port"
        }.getOrDefault("")
    }

    /** Normalizes a user-entered Guest Web server URL. */
    fun normalizeHttpUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return runCatching {
            val uri = URI(withScheme)
            val host = uri.host ?: return ""
            val scheme = uri.scheme.lowercase()
            val port = when {
                uri.port > 0 -> ":${uri.port}"
                scheme == "https" -> ""
                else -> ":$DEFAULT_PORT"
            }
            val path = uri.rawPath?.trimEnd('/').orEmpty()
            "$scheme://$host$port$path"
        }.getOrDefault("")
    }

    /** Converts `http(s)://host:port` to `ws(s)://host:port/ws/tv`. */
    fun toTvWebSocketUrl(httpUrl: String): String? {
        val normalized = normalizeHttpUrl(httpUrl)
        if (normalized.isEmpty()) return null
        val wsBase = when {
            normalized.startsWith("https://") -> "wss://${normalized.removePrefix("https://")}"
            normalized.startsWith("http://") -> "ws://${normalized.removePrefix("http://")}"
            else -> return null
        }
        return "$wsBase/ws/tv"
    }

    sealed interface GuestCommand {
        data class QueueAdd(val requestId: String, val guestName: String, val track: Song) : GuestCommand
        data class QueueNext(val requestId: String, val guestName: String, val track: Song) : GuestCommand
        data class OwnerPlayPause(val requestId: String) : GuestCommand
        data class OwnerRestart(val requestId: String) : GuestCommand
        data class OwnerSkip(val requestId: String) : GuestCommand
        data class OwnerKaraokeToggle(val requestId: String, val enabled: Boolean) : GuestCommand
        data class OwnerVocalLevel(val requestId: String, val level: Float) : GuestCommand
        data class OwnerRemoveQueue(val requestId: String, val videoId: String, val index: Int) : GuestCommand
        data class ServerHello(val lanUrl: String, val guestCount: Int) : GuestCommand
        data class GuestCount(val guestCount: Int) : GuestCommand
    }

    /**
     * Strictly parses allowed guest commands (`queue_add`, `queue_next`, server messages,
     * and server-verified owner-only commands for the song a guest queued).
     * Commands like `previous`, `seek`, `volume`, `clear` are ALWAYS dropped.
     */
    fun parseServerMessage(rawText: String): GuestCommand? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        return when (root["type"]?.jsonPrimitive?.contentOrNull) {
            "server_hello" -> GuestCommand.ServerHello(
                lanUrl = root["lanUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                guestCount = root["guestCount"]?.jsonPrimitive?.intOrNull ?: 0,
            )
            "guest_count" -> GuestCommand.GuestCount(
                guestCount = root["guestCount"]?.jsonPrimitive?.intOrNull ?: 0,
            )
            "owner_play_pause" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                GuestCommand.OwnerPlayPause(requestId)
            }
            "owner_restart" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                GuestCommand.OwnerRestart(requestId)
            }
            "owner_skip" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                GuestCommand.OwnerSkip(requestId)
            }
            "owner_karaoke_toggle" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                val enabled = root["enabled"]?.jsonPrimitive?.booleanOrNull ?: return null
                GuestCommand.OwnerKaraokeToggle(requestId, enabled)
            }
            "owner_vocal_level" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                val level = root["level"]?.jsonPrimitive?.floatOrNull ?: return null
                GuestCommand.OwnerVocalLevel(requestId, level.coerceIn(0f, 1f))
            }
            "owner_remove_queue" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                val videoId = root["videoId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (videoId.isEmpty()) return null
                val index = root["index"]?.jsonPrimitive?.intOrNull ?: -1
                GuestCommand.OwnerRemoveQueue(requestId, videoId, index)
            }
            "queue_add", "queue_next" -> {
                val requestId = root["requestId"]?.jsonPrimitive?.contentOrNull ?: return null
                val guestName = root["guestName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "Guest" }
                val trackObj = root["track"] as? JsonObject ?: return null
                val videoId = trackObj["videoId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val title = trackObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (videoId.isEmpty() || title.isEmpty()) return null
                val song = Song(
                    videoId = videoId,
                    title = title,
                    artist = trackObj["artist"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    albumName = trackObj["album"]?.jsonPrimitive?.contentOrNull,
                    thumbnailUrl = trackObj["thumbnailUrl"]?.jsonPrimitive?.contentOrNull,
                    durationText = trackObj["durationText"]?.jsonPrimitive?.contentOrNull,
                    isVideo = trackObj["isVideo"]?.jsonPrimitive?.booleanOrNull ?: false,
                    isExplicit = trackObj["isExplicit"]?.jsonPrimitive?.booleanOrNull,
                )
                if (root["type"]?.jsonPrimitive?.contentOrNull == "queue_next") {
                    GuestCommand.QueueNext(requestId, guestName, song)
                } else {
                    GuestCommand.QueueAdd(requestId, guestName, song)
                }
            }
            else -> null
        }
    }

    /** Called from TvApp whenever configuration or MediaController updates. */
    fun bind(
        enabled: Boolean,
        serverUrl: String,
        mediaController: MediaController?,
    ) {
        controllerRef = mediaController
        attachListener(if (enabled) mediaController else null)

        val normalized = normalizeHttpUrl(serverUrl)
        if (!enabled || normalized.isEmpty()) {
            disconnect()
            _qrUrl.value = normalized
            return
        }

        if (activeServerUrl != normalized || connectionJob?.isActive != true) {
            if (activeServerUrl != normalized) {
                _qrUrl.value = resolveQrUrl(normalized, "")
            }
            activeServerUrl = normalized
            reconnect(normalized)
        } else {
            publishState(force = false)
        }
    }

    /** Called via SideEffect from TvApp so PlayerState updates never re-run the bind LaunchedEffect. */
    fun updatePlayerState(playerState: PlayerState) {
        val prev = latestPlayerState
        latestPlayerState = playerState
        if (sendFrame == null) return
        if (prev?.song?.videoId != playerState.song?.videoId ||
            prev?.isPlaying != playerState.isPlaying ||
            prev?.queueIndex != playerState.queueIndex ||
            prev?.queue !== playerState.queue
        ) {
            publishState(force = false)
        }
    }

    fun disconnect() {
        activeServerUrl = ""
        connectionJob?.cancel()
        connectionJob = null
        sendFrame = null
        attachListener(null)
        _connected.value = false
        _guestCount.value = 0
        _lastError.value = null
    }

    fun pushSettingsUpdate() {
        publishState(force = true)
    }

    private fun reconnect(httpUrl: String) {
        connectionJob?.cancel()
        val wsUrl = toTvWebSocketUrl(httpUrl) ?: run {
            _lastError.value = "Invalid server URL"
            return
        }
        connectionJob = scope.launch {
            while (isActive && activeServerUrl == httpUrl) {
                try {
                    _lastError.value = null
                    client.webSocket(urlString = wsUrl) {
                        _connected.value = true
                        val sessionScope = this
                        sendFrame = { payload ->
                            sessionScope.launch {
                                runCatching { send(Frame.Text(payload)) }
                            }
                        }
                        val deviceName = friendlyDeviceName(TvSettings.tvNickname.value, Build.MODEL)
                        val helloStatus = karaokeStatusWire(AppSettings.karaokeStatus.value)
                        val helloProgress = RemoteKaraokeClient.progress.value?.coerceIn(0f, 1f)
                        send(
                            Frame.Text(
                                buildJsonObject {
                                    put("type", "tv_hello")
                                    put("deviceName", deviceName)
                                    put("allowPlayNext", TvSettings.guestAllowPlayNext.value)
                                    put("playNextLimit", TvSettings.guestPlayNextLimit.value)
                                    put("preferMusicOnly", AppSettings.preferMusicOnly.value)
                                    put("karaokeAvailable", isKaraokeAvailable())
                                    put("karaokeActive", AppSettings.karaokeEnabled.value)
                                    put("karaokeStatus", helloStatus)
                                    if (helloProgress != null) {
                                        put("karaokeProgress", helloProgress.toDouble())
                                    }
                                    put("vocalLevel", AppSettings.karaokeMix.value.vocals.toDouble())
                                }.toString(),
                            ),
                        )
                        publishState(force = true)

                        val driftWatchJob = launch {
                            while (isActive) {
                                delay(1_000)
                                publishState(force = false)
                            }
                        }
                        val karaokeWatchJob = launch {
                            combine(
                                AppSettings.karaokeEnabled,
                                AppSettings.karaokeMix,
                                AppSettings.karaokeStatus,
                                RemoteKaraokeClient.progress,
                                AppSettings.preferMusicOnly,
                            ) { enabled, mix, status, progress, musicOnly ->
                                val vocalPct = (mix.vocals.coerceIn(0f, 1f) * 100f).toInt()
                                val progressStep = progress?.coerceIn(0f, 1f)?.let { (it * 20f).toInt() } ?: -1
                                "$enabled|$vocalPct|${karaokeStatusWire(status)}|$progressStep|$musicOnly"
                            }
                                .distinctUntilChanged()
                                .collect {
                                    publishState(force = true)
                                }
                        }
                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    handleCommand(frame.readText())
                                }
                            }
                        } finally {
                            driftWatchJob.cancel()
                            karaokeWatchJob.cancel()
                        }
                    }
                } catch (e: Exception) {
                    if (!isActive) break
                    _lastError.value = e.message ?: "Server unreachable"
                    Log.d(TAG, "guest bridge disconnected: ${e.message}")
                } finally {
                    sendFrame = null
                    _connected.value = false
                }
                if (isActive && activeServerUrl == httpUrl) {
                    delay(3_000)
                }
            }
        }
    }

    private fun handleCommand(rawText: String) {
        when (val cmd = parseServerMessage(rawText)) {
            is GuestCommand.ServerHello -> {
                _qrUrl.value = resolveQrUrl(activeServerUrl, cmd.lanUrl)
                _guestCount.value = cmd.guestCount
            }
            is GuestCommand.GuestCount -> _guestCount.value = cmd.guestCount
            is GuestCommand.QueueAdd -> handleEnqueue(cmd.requestId, cmd.guestName, cmd.track, isNext = false)
            is GuestCommand.QueueNext -> {
                if (!TvSettings.guestAllowPlayNext.value) {
                    sendAck(cmd.requestId, ok = false, error = "Play Next is disabled by the host")
                } else {
                    handleEnqueue(cmd.requestId, cmd.guestName, cmd.track, isNext = true)
                }
            }
            is GuestCommand.OwnerPlayPause -> handleOwnerCommand(cmd.requestId) { controller ->
                if (controller.playWhenReady && controller.playbackState != Player.STATE_ENDED) {
                    controller.pause()
                } else {
                    controller.play()
                }
                true
            }
            is GuestCommand.OwnerRestart -> handleOwnerCommand(cmd.requestId) { controller ->
                controller.seekTo(0L)
                controller.play()
                true
            }
            is GuestCommand.OwnerSkip -> handleOwnerCommand(cmd.requestId) { controller ->
                controller.seekToNextMediaItem()
                true
            }
            is GuestCommand.OwnerKaraokeToggle -> {
                main.post {
                    if (!isKaraokeAvailable()) {
                        sendAck(cmd.requestId, ok = false, error = "Karaoke is unavailable on this TV")
                    } else {
                        AppSettings.karaokeEnabled.value = cmd.enabled
                        sendAck(cmd.requestId, ok = true)
                        main.postDelayed({ publishState(force = true) }, 80)
                    }
                }
            }
            is GuestCommand.OwnerVocalLevel -> {
                main.post {
                    if (!isKaraokeAvailable()) {
                        sendAck(cmd.requestId, ok = false, error = "Karaoke is unavailable on this TV")
                    } else {
                        if (!AppSettings.karaokeEnabled.value) {
                            AppSettings.karaokeEnabled.value = true
                        }
                        AppSettings.setKaraokeLevel(KaraokeStem.Vocals, cmd.level.coerceIn(0f, 1f))
                        sendAck(cmd.requestId, ok = true)
                        main.postDelayed({ publishState(force = true) }, 80)
                    }
                }
            }
            is GuestCommand.OwnerRemoveQueue -> handleOwnerCommand(cmd.requestId) { controller ->
                val currentIdx = controller.currentMediaItemIndex.coerceAtLeast(0)
                val targetIndex = when {
                    cmd.index > currentIdx &&
                        cmd.index < controller.mediaItemCount &&
                        controller.getMediaItemAt(cmd.index).mediaId == cmd.videoId -> cmd.index
                    else -> ((currentIdx + 1) until controller.mediaItemCount).firstOrNull { idx ->
                        controller.getMediaItemAt(idx).mediaId == cmd.videoId
                    } ?: -1
                }
                if (targetIndex > currentIdx) {
                    controller.removeMediaItem(targetIndex)
                    true
                } else {
                    false
                }
            }
            null -> Unit // Strictly ignore any non-guest command.
        }
    }

    private fun handleOwnerCommand(requestId: String, block: (MediaController) -> Boolean) {
        main.post {
            val controller = controllerRef
            if (controller == null) {
                sendAck(requestId, ok = false, error = "TV player is not ready")
                return@post
            }
            val result = runCatching { block(controller) }
            result.fold(
                onSuccess = { ok ->
                    sendAck(requestId, ok = ok, error = if (ok) null else "Song is no longer in the queue")
                    main.postDelayed({ publishState(force = true) }, 100)
                },
                onFailure = { err ->
                    sendAck(requestId, ok = false, error = err.message ?: "Action failed")
                },
            )
        }
    }

    private fun handleEnqueue(requestId: String, guestName: String, song: Song, isNext: Boolean) {
        main.post {
            val controller = controllerRef
            if (controller == null) {
                sendAck(requestId, ok = false, error = "TV player is not ready")
                return@post
            }
            runCatching {
                val entry = with(QueueCoordinator) { song.asQueueEntry(QueueTier.USER_QUEUE) }
                if (controller.mediaItemCount == 0) {
                    scope.launch(Dispatchers.Main) {
                        runCatching {
                            controller.playSongs(listOf(entry), 0)
                            sendAck(requestId, ok = true, queueIndex = 0)
                        }.onFailure { err ->
                            sendAck(requestId, ok = false, error = err.message ?: "Failed to start song")
                        }
                    }
                    return@post
                } else {
                    val timelineSongs = latestPlayerState?.queue.orEmpty()
                    val currentIndex = controller.currentMediaItemIndex.coerceAtLeast(0)
                    val insertIndex = if (timelineSongs.size == controller.mediaItemCount) {
                        QueueCoordinator.findUserQueueInsertionIndex(timelineSongs, currentIndex, isNext = isNext)
                    } else {
                        (currentIndex + 1).coerceAtMost(controller.mediaItemCount)
                    }
                    controller.addMediaItem(insertIndex, entry.toMediaItem())
                    sendAck(requestId, ok = true, queueIndex = insertIndex)
                }
                if (TvSettings.guestShowToasts.value) {
                    val verb = if (isNext) "queued next" else "added"
                    showGuestToast("$guestName $verb \"${song.title}\"")
                }
                main.postDelayed({ publishState(force = true) }, 150)
            }.onFailure { err ->
                sendAck(requestId, ok = false, error = err.message ?: "Failed to add song")
            }
        }
    }

    private fun sendAck(requestId: String, ok: Boolean, error: String? = null, queueIndex: Int? = null) {
        val payload = buildJsonObject {
            put("type", "tv_queue_ack")
            put("requestId", requestId)
            put("ok", ok)
            if (error != null) put("error", error)
            if (queueIndex != null) put("queueIndex", queueIndex)
        }.toString()
        sendFrame?.invoke(payload)
    }

    private fun showGuestToast(message: String) {
        toastClearRunnable?.let(main::removeCallbacks)
        _guestToast.value = message
        val clear = Runnable { _guestToast.value = null }
        toastClearRunnable = clear
        main.postDelayed(clear, 3_500)
    }

    private fun publishState(force: Boolean) {
        if (sendFrame == null || latestPlayerState == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            publishStateOnMain(force)
        } else {
            main.post { publishStateOnMain(force) }
        }
    }

    private var publishJob: Job? = null

    private fun publishStateOnMain(force: Boolean) {
        val sender = sendFrame ?: return
        val state = latestPlayerState ?: return
        val controller = controllerRef?.takeIf { it.isConnected }
        // Read lightweight MediaController fields on Main, then build sig & JSON off-main.
        val positionMs = (controller?.currentPosition ?: state.position.positionMs).coerceAtLeast(0L)
        val controllerDur = controller?.duration?.takeIf { it > 0L } ?: 0L
        val durationMs = if (controllerDur > 0L) controllerDur else state.durationMs.coerceAtLeast(0L)
        val playing = if (controller != null) {
            controller.playWhenReady && controller.playbackState != Player.STATE_ENDED
        } else {
            state.isPlaying
        }
        val buffering = if (controller != null) {
            controller.playbackState == Player.STATE_BUFFERING
        } else {
            state.isLoading
        }
        val rate = (controller?.playbackParameters?.speed ?: 1f).coerceIn(0.25f, 4f)
        val karaokeAvail = isKaraokeAvailable()
        val karaokeOn = AppSettings.karaokeEnabled.value
        val karaokeStatus = karaokeStatusWire(AppSettings.karaokeStatus.value)
        val karaokeProgress = RemoteKaraokeClient.progress.value?.coerceIn(0f, 1f)
        val vocalLevel = AppSettings.karaokeMix.value.vocals.coerceIn(0f, 1f)
        val allowPlayNext = TvSettings.guestAllowPlayNext.value
        val playNextLimit = TvSettings.guestPlayNextLimit.value
        val preferMusicOnly = AppSettings.preferMusicOnly.value
        val deviceName = friendlyDeviceName(TvSettings.tvNickname.value, Build.MODEL)
        val song = state.song
        val queue = state.queue
        val queueIndex = state.queueIndex

        publishJob?.cancel()
        publishJob = scope.launch(Dispatchers.Default) {
            val karaokeProgressStep = karaokeProgress?.let { (it * 20f).toInt() } ?: -1
            val vocalPct = (vocalLevel * 100f).toInt()
            val start = (queueIndex - 1).coerceAtLeast(0)
            val end = (queueIndex + MAX_REPORTED_QUEUE).coerceAtMost(queue.size - 1)
            val queueSlice = if (queue.isNotEmpty() && end >= start) queue.subList(start, end + 1) else emptyList()

            val sig = buildString {
                append(song?.videoId).append('|')
                append(playing).append('|')
                append(buffering).append('|')
                append(durationMs).append('|')
                append(queueIndex).append('|')
                append(karaokeAvail).append('|')
                append(karaokeOn).append('|')
                append(karaokeStatus).append('|')
                append(karaokeProgressStep).append('|')
                append(vocalPct).append('|')
                append(allowPlayNext).append('|')
                append(playNextLimit).append('|')
                append(preferMusicOnly).append('|')
                queueSlice.forEach { append(it.videoId).append(',').append(it.queueTier.name).append(';') }
            }
            val nowMono = SystemClock.elapsedRealtime()
            val expectedPos = if (lastSentPlaying) {
                lastSentPosMs + ((nowMono - lastSentMonoMs) * lastSentRate).toLong()
            } else {
                lastSentPosMs
            }
            val drifted = abs(expectedPos - positionMs) > DRIFT_MS
            val now = System.currentTimeMillis()
            if (!force && sig == lastStateSignature && !drifted && now - lastSentAtMs < 5_000) return@launch
            lastStateSignature = sig
            lastSentAtMs = now
            lastSentMonoMs = nowMono
            lastSentPosMs = positionMs
            lastSentPlaying = playing
            lastSentRate = rate

            val jsonPayload = buildJsonObject {
                put("type", "tv_state")
                put("deviceName", deviceName)
                put("playing", playing)
                put("buffering", buffering)
                put("active", song != null)
                put("positionMs", positionMs)
                put("durationMs", durationMs)
                put("rate", rate.toDouble())
                put("karaokeAvailable", karaokeAvail)
                put("karaokeActive", karaokeOn)
                put("karaokeStatus", karaokeStatus)
                if (karaokeProgress != null) {
                    put("karaokeProgress", karaokeProgress.toDouble())
                }
                put("vocalLevel", vocalLevel.toDouble())
                put("allowPlayNext", allowPlayNext)
                put("playNextLimit", playNextLimit)
                put("preferMusicOnly", preferMusicOnly)
                put("currentIndex", queueIndex)
                if (song != null) {
                    put(
                        "nowPlaying",
                        buildJsonObject {
                            put("videoId", song.videoId)
                            put("title", song.title)
                            put("artist", song.artist)
                            song.albumName?.let { put("album", it) }
                            song.thumbnailUrl?.let { put("thumbnailUrl", it) }
                            if (durationMs > 0L) put("durationMs", durationMs)
                            song.durationText?.let { put("durationText", it) }
                            put("isVideo", song.isVideo)
                            song.isExplicit?.let { put("isExplicit", it) }
                        },
                    )
                }
                put(
                    "queue",
                    buildJsonArray {
                        queueSlice.forEachIndexed { offset, item ->
                            val absIndex = start + offset
                            add(
                                buildJsonObject {
                                    put("index", absIndex)
                                    put("videoId", item.videoId)
                                    put("title", item.title)
                                    put("artist", item.artist)
                                    item.albumName?.let { put("album", it) }
                                    item.thumbnailUrl?.let { put("thumbnailUrl", it) }
                                    item.durationText?.let { put("durationText", it) }
                                    put("tier", item.queueTier.name)
                                    put("isCurrent", absIndex == queueIndex)
                                    put("isVideo", item.isVideo)
                                    item.isExplicit?.let { put("isExplicit", it) }
                                },
                            )
                        }
                    },
                )
            }.toString()

            sender(jsonPayload)
        }
    }
}

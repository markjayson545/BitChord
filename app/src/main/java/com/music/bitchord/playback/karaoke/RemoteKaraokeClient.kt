package com.music.bitchord.playback.karaoke

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.music.bitchord.data.Http
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * HTTP client for the companion Dockerized 4-channel dual-stem Karaoke server.
 *
 * Uses [Http.transportClient] (never [Http.client]) so ambient WebDAV credentials
 * cannot leak to a user-configured Karaoke server host.
 */
object RemoteKaraokeClient {

    private const val TAG = "RemoteKaraokeClient"
    const val DEFAULT_PORT = 8765
    private const val POLL_INTERVAL_MS = 400L
    private const val PREPROCESS_POLL_INTERVAL_MS = 1_500L
    private const val MAX_POLL_DURATION_MS = 180_000L
    private const val MAX_TRANSIENT_POLL_ERRORS = 3

    private val json = Json { ignoreUnknownKeys = true }

    private val uploadClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _serverToken = MutableStateFlow("")
    val serverToken: StateFlow<String> = _serverToken.asStateFlow()

    private val _progress = MutableStateFlow<Float?>(null)
    val progress: StateFlow<Float?> = _progress.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _preloadCount = MutableStateFlow(2)
    val preloadCount: StateFlow<Int> = _preloadCount.asStateFlow()

    private val _alwaysWaitForKaraoke = MutableStateFlow(false)
    val alwaysWaitForKaraoke: StateFlow<Boolean> = _alwaysWaitForKaraoke.asStateFlow()

    private val _lastServerAvgSegMs = MutableStateFlow<Float?>(null)
    val lastServerAvgSegMs: StateFlow<Float?> = _lastServerAvgSegMs.asStateFlow()

    /** True while Karaoke or a 4-channel dual-stem stream is active on the current track. */
    private val _stemPlaybackActive = MutableStateFlow(false)
    val stemPlaybackActive: StateFlow<Boolean> = _stemPlaybackActive.asStateFlow()

    /** When true (set by TV builds), local on-device ONNX/FFT Karaoke is completely disabled. */
    @Volatile
    var remoteOnly: Boolean = false

    val isConfigured: Boolean
        get() = _serverUrl.value.isNotBlank()

    data class HealthInfo(
        val status: String,
        val backend: String,
        val format: String?,
        val cachedTracks: Int,
        val version: Int,
        val latencyMs: Long,
        val avgSegMs: Float? = null,
    )

    class AudioUploadSource(
        val contentType: MediaType = "application/octet-stream".toMediaType(),
        val contentLength: Long = -1L,
        private val writer: (BufferedSink) -> Unit,
    ) {
        fun writeTo(sink: BufferedSink) = writer(sink)
    }

    sealed interface PrepareResult {
        data class Ready(
            val streamUrl: String,
            val authHeaders: Map<String, String>,
            val fromCache: Boolean,
            val isHls: Boolean = false,
        ) : PrepareResult

        data class Failed(val reason: String) : PrepareResult
    }

    /** True for either our virtual `bitchord://karaoke` URI or a direct server HLS/stream URL. */
    fun isKaraokeStreamUri(uri: Uri?): Boolean {
        if (uri == null) return false
        if (uri.scheme == "bitchord" && uri.authority == "karaoke") return true
        val base = _serverUrl.value
        if (base.isBlank()) return false
        val raw = uri.toString()
        if (!raw.startsWith(base)) return false
        val path = uri.path.orEmpty()
        return path.startsWith("/v1/hls/") || path.startsWith("/v1/stream/")
    }

    /** Extracts the track videoId from a virtual or direct server Karaoke stream URI. */
    fun videoIdFromKaraokeUri(uri: Uri?): String? {
        if (uri == null) return null
        if (uri.scheme == "bitchord" && uri.authority == "karaoke") {
            return uri.getQueryParameter("v")
        }
        val path = uri.path.orEmpty()
        return when {
            path.startsWith("/v1/hls/") -> path.removePrefix("/v1/hls/").substringBefore('/').ifBlank { null }
            path.startsWith("/v1/stream/") -> path.removePrefix("/v1/stream/").substringBefore('/').ifBlank { null }
            else -> null
        }
    }

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.contains("://")) return trimmed
        val hostPart = trimmed.substringBefore('/')
        return when {
            hostPart.contains(':') -> "http://$trimmed"
            !trimmed.contains('/') -> "http://$trimmed:$DEFAULT_PORT"
            else -> "http://$trimmed"
        }
    }

    fun configure(url: String, token: String) {
        val nextUrl = normalizeUrl(url)
        if (nextUrl != _serverUrl.value) {
            _lastServerAvgSegMs.value = null
        }
        _serverUrl.value = nextUrl
        _serverToken.value = token.trim()
        if (_serverUrl.value.isBlank()) {
            _progress.value = null
            _lastError.value = null
            _lastServerAvgSegMs.value = null
        }
    }

    fun setPreloadCount(count: Int) {
        _preloadCount.value = count.coerceIn(0, 5)
    }

    fun setAlwaysWaitForKaraoke(enabled: Boolean) {
        _alwaysWaitForKaraoke.value = enabled
    }

    fun setStemPlaybackActive(active: Boolean) {
        if (_stemPlaybackActive.value != active) {
            _stemPlaybackActive.value = active
        }
    }

    suspend fun refreshServerMetrics() {
        if (!isConfigured || _lastServerAvgSegMs.value != null) return
        checkHealth()
    }

    fun authHeaders(token: String = _serverToken.value): Map<String, String> =
        if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()

    fun trackMetadataHeaders(title: String?, artist: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>(2)
        title?.trim()?.takeIf { it.isNotEmpty() }?.let {
            headers["X-Track-Title"] = encodeSegment(it.take(120))
        }
        artist?.trim()?.takeIf { it.isNotEmpty() }?.let {
            headers["X-Track-Artist"] = encodeSegment(it.take(120))
        }
        return headers
    }

    fun streamUrlFor(videoId: String, baseUrl: String = _serverUrl.value): String? {
        val cleanBase = normalizeUrl(baseUrl)
        if (cleanBase.isEmpty() || videoId.isBlank()) return null
        return "$cleanBase/v1/stream/${encodeSegment(videoId)}"
    }

    fun clearTransientState() {
        _progress.value = null
        _lastError.value = null
    }

    suspend fun checkHealth(
        url: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = Http.transportClient,
    ): Result<HealthInfo> = withContext(Dispatchers.IO) {
        val base = normalizeUrl(url)
        if (base.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Server URL is empty"))
        }
        runCatching {
            val req = Request.Builder()
                .url("$base/v1/health")
                .applyAuth(token)
                .get()
                .build()
            val start = SystemClock.elapsedRealtime()
            client.newCall(req).execute().use { resp ->
                val latency = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${resp.message.ifBlank { "error" }}")
                }
                val body = resp.body.string()
                val obj = json.parseToJsonElement(body).jsonObject
                val avgSegMs = obj["avg_seg_ms"]?.jsonPrimitive?.floatOrNull
                if (avgSegMs != null && base == _serverUrl.value) {
                    _lastServerAvgSegMs.value = avgSegMs
                }
                HealthInfo(
                    status = obj["status"]?.jsonPrimitive?.content ?: "ok",
                    backend = obj["backend"]?.jsonPrimitive?.content ?: "unknown",
                    format = obj["format"]?.jsonPrimitive?.content,
                    cachedTracks = obj["cached_tracks"]?.jsonPrimitive?.intOrNull ?: 0,
                    version = obj["version"]?.jsonPrimitive?.intOrNull ?: 1,
                    latencyMs = latency,
                    avgSegMs = avgSegMs,
                )
            }
        }
    }

    suspend fun isCached(
        videoId: String,
        baseUrl: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = Http.transportClient,
    ): Boolean = withContext(Dispatchers.IO) {
        val streamUrl = streamUrlFor(videoId, baseUrl) ?: return@withContext false
        runCatching {
            val req = Request.Builder()
                .url(streamUrl)
                .applyAuth(token)
                .head()
                .build()
            client.newCall(req).execute().use { resp -> resp.code == 200 }
        }.getOrDefault(false)
    }

    suspend fun prepareTrack(
        videoId: String,
        openAudioStream: suspend () -> AudioUploadSource?,
        startPositionMs: Long = 0L,
        baseUrl: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = uploadClient,
        trackTitle: String? = null,
        trackArtist: String? = null,
    ): PrepareResult = withContext(Dispatchers.IO) {
        val base = normalizeUrl(baseUrl)
        if (base.isEmpty()) {
            return@withContext fail("Karaoke server URL not configured")
        }
        val encodedId = encodeSegment(videoId)
        val streamUrl = "$base/v1/stream/$encodedId"
        val headers = authHeaders(token)
        val metaHeaders = trackMetadataHeaders(trackTitle, trackArtist)
        _lastError.value = null
        _progress.value = null

        // 1. Probe server cache first (HEAD /v1/stream/{videoId})
        val headResult = runCatching {
            val req = Request.Builder()
                .url(streamUrl)
                .applyAuth(token)
                .applyHeaders(metaHeaders)
                .head()
                .build()
            client.newCall(req).execute().use { it.code }
        }.getOrElse { exc ->
            return@withContext fail("Server unreachable: ${exc.message ?: exc.javaClass.simpleName}")
        }

        when (headResult) {
            200 -> {
                Log.i(TAG, "Cache hit for $videoId")
                return@withContext PrepareResult.Ready(streamUrl, headers, fromCache = true, isHls = false)
            }
            401, 403 -> return@withContext fail("Unauthorized (HTTP $headResult)")
            404 -> Unit // cache miss -> upload & separate incrementally
            else -> return@withContext fail("Server error (HTTP $headResult)")
        }

        // 2. Cache miss: open local/cached audio bytes and stream-upload to /v1/separate/{videoId}
        val source = runCatching { openAudioStream() }.getOrElse { exc ->
            return@withContext fail("Failed to read track audio: ${exc.message ?: exc.javaClass.simpleName}")
        } ?: return@withContext fail("Track audio not available to upload")

        val body = object : RequestBody() {
            override fun contentType(): MediaType = source.contentType
            override fun contentLength(): Long = source.contentLength
            override fun writeTo(sink: BufferedSink) = source.writeTo(sink)
        }

        val startMsClamped = startPositionMs.coerceAtLeast(0L)
        val postCode = runCatching {
            val req = Request.Builder()
                .url("$base/v1/separate/$encodedId?stream=true&start_ms=$startMsClamped")
                .applyAuth(token)
                .applyHeaders(metaHeaders)
                .header("Prefer", "respond-async")
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 200) {
                    val obj = runCatching { json.parseToJsonElement(resp.body.string()).jsonObject }.getOrNull()
                    val resolved = resolveStreamUrl(base, obj?.get("streamUrl")?.jsonPrimitive?.content ?: streamUrl)
                    val isHls = resolved.endsWith(".m3u8")
                    Log.i(TAG, "Separated synchronously for $videoId (hls=$isHls)")
                    return@withContext PrepareResult.Ready(resolved, headers, fromCache = false, isHls = isHls)
                }
                if (resp.code == 202) {
                    return@use 202
                }
                val errBody = runCatching { resp.body.string() }.getOrNull()?.take(180).orEmpty()
                return@withContext fail("Separation failed (HTTP ${resp.code})${if (errBody.isNotBlank()) ": $errBody" else ""}")
            }
        }.getOrElse { exc ->
            return@withContext fail("Upload failed: ${exc.message ?: exc.javaClass.simpleName}")
        }

        if (postCode != 202) {
            return@withContext fail("Unexpected HTTP $postCode from server")
        }

        // 3. Poll /v1/status/{videoId} until first HLS segment is ready ("streaming") or full track is "ready"
        _progress.value = 0f
        var transientErrors = 0
        val deadline = SystemClock.elapsedRealtime() + MAX_POLL_DURATION_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(POLL_INTERVAL_MS)
            val statusResult = runCatching {
                val req = Request.Builder()
                    .url("$base/v1/status/$encodedId")
                    .applyAuth(token)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    json.parseToJsonElement(resp.body.string()).jsonObject
                }
            }.getOrElse { exc ->
                transientErrors++
                if (transientErrors >= MAX_TRANSIENT_POLL_ERRORS) {
                    return@withContext fail("Status check failed: ${exc.message ?: exc.javaClass.simpleName}")
                }
                delay(500L)
                continue
            }
            transientErrors = 0

            val st = statusResult["status"]?.jsonPrimitive?.content.orEmpty()
            val prog = statusResult["progress"]?.jsonPrimitive?.floatOrNull
            if (prog != null) _progress.value = prog.coerceIn(0f, 1f)

            when (st) {
                "streaming" -> {
                    val rawUrl = statusResult["streamUrl"]?.jsonPrimitive?.content ?: "/v1/hls/$encodedId/index.m3u8"
                    val resolved = resolveStreamUrl(base, rawUrl)
                    _progress.value = null
                    Log.i(TAG, "HLS partial streaming ready for $videoId -> $resolved")
                    return@withContext PrepareResult.Ready(resolved, headers, fromCache = false, isHls = true)
                }
                "ready" -> {
                    val rawUrl = statusResult["streamUrl"]?.jsonPrimitive?.content ?: "/v1/stream/$encodedId"
                    val resolved = resolveStreamUrl(base, rawUrl)
                    _progress.value = null
                    Log.i(TAG, "Server separation ready for $videoId")
                    return@withContext PrepareResult.Ready(resolved, headers, fromCache = false, isHls = resolved.endsWith(".m3u8"))
                }
                "failed" -> {
                    val err = statusResult["error"]?.jsonPrimitive?.content ?: "Separation failed"
                    return@withContext fail(err)
                }
                "queued", "processing" -> Unit
                else -> return@withContext fail("Unknown job status: $st")
            }
        }
        fail("Separation timed out on server")
    }

    /**
     * Waits politely until [videoId] finishes separating on the server (or times out / isn't queued)
     * without touching foreground [_progress] or [_lastError] state.
     */
    suspend fun waitUntilTrackCached(
        videoId: String,
        maxWaitMs: Long = 90_000L,
        baseUrl: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = uploadClient,
    ): Boolean = withContext(Dispatchers.IO) {
        val base = normalizeUrl(baseUrl)
        if (base.isEmpty() || videoId.isBlank()) return@withContext false
        val encodedId = encodeSegment(videoId)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs.coerceAtLeast(0L))
        var transientErrors = 0
        while (System.nanoTime() < deadlineNs) {
            if (isCached(videoId, base, token, client)) return@withContext true
            val st = runCatching {
                val req = Request.Builder()
                    .url("$base/v1/status/$encodedId")
                    .applyAuth(token)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    when (resp.code) {
                        404 -> "missing"
                        in 200..299 -> json.parseToJsonElement(resp.body.string())
                            .jsonObject["status"]?.jsonPrimitive?.content.orEmpty()
                        else -> throw IOException("HTTP ${resp.code}")
                    }
                }
            }.getOrElse {
                transientErrors++
                if (transientErrors >= MAX_TRANSIENT_POLL_ERRORS) return@withContext false
                delay(1_000L)
                continue
            }
            transientErrors = 0
            when (st) {
                "ready" -> return@withContext true
                "failed", "missing" -> return@withContext false
                else -> delay(2_000L)
            }
        }
        false
    }

    /**
     * Silently pre-processes an upcoming queued track in background priority mode so it is
     * already cached as a 4-channel Opus `.ogg` when the current song finishes.
     * Never mutates [_progress] or [_lastError].
     */
    suspend fun preprocessTrack(
        videoId: String,
        openAudioStream: suspend () -> AudioUploadSource?,
        baseUrl: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = uploadClient,
        trackTitle: String? = null,
        trackArtist: String? = null,
        keepVideoIds: List<String> = emptyList(),
    ): Boolean = withContext(Dispatchers.IO) {
        val base = normalizeUrl(baseUrl)
        if (base.isEmpty() || videoId.isBlank()) return@withContext false
        val encodedId = encodeSegment(videoId)
        val streamUrl = "$base/v1/stream/$encodedId"
        val metaHeaders = trackMetadataHeaders(trackTitle, trackArtist)

        val headCode = runCatching {
            val req = Request.Builder()
                .url(streamUrl)
                .applyAuth(token)
                .applyHeaders(metaHeaders)
                .head()
                .build()
            client.newCall(req).execute().use { it.code }
        }.getOrElse { return@withContext false }

        when (headCode) {
            200 -> {
                Log.i(TAG, "Preprocess cache hit for $videoId")
                return@withContext true
            }
            404 -> Unit
            else -> return@withContext false
        }

        val source = runCatching { openAudioStream() }.getOrNull() ?: return@withContext false
        val body = object : RequestBody() {
            override fun contentType(): MediaType = source.contentType
            override fun contentLength(): Long = source.contentLength
            override fun writeTo(sink: BufferedSink) = source.writeTo(sink)
        }

        val keepParam = keepVideoIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(10)
            .joinToString(",") { encodeSegment(it) }
            .takeIf { it.isNotEmpty() }
            ?.let { "&keep=$it" }
            .orEmpty()

        val postCode = runCatching {
            val req = Request.Builder()
                .url("$base/v1/separate/$encodedId?priority=background$keepParam")
                .applyAuth(token)
                .applyHeaders(metaHeaders)
                .header("Prefer", "respond-async")
                .post(body)
                .build()
            client.newCall(req).execute().use { it.code }
        }.getOrElse { return@withContext false }

        when (postCode) {
            200 -> return@withContext true
            202 -> Unit
            else -> return@withContext false
        }

        var transientErrors = 0
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_POLL_DURATION_MS)
        while (System.nanoTime() < deadlineNs) {
            delay(PREPROCESS_POLL_INTERVAL_MS)
            val statusResult = runCatching {
                val req = Request.Builder()
                    .url("$base/v1/status/$encodedId")
                    .applyAuth(token)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    json.parseToJsonElement(resp.body.string()).jsonObject
                }
            }.getOrElse {
                transientErrors++
                if (transientErrors >= MAX_TRANSIENT_POLL_ERRORS) return@withContext false
                delay(1_000L)
                continue
            }
            transientErrors = 0
            when (statusResult["status"]?.jsonPrimitive?.content.orEmpty()) {
                "ready" -> {
                    Log.i(TAG, "Preprocess ready for $videoId")
                    return@withContext true
                }
                "failed" -> return@withContext false
                else -> Unit
            }
        }
        false
    }

    suspend fun cancelPreload(
        videoId: String,
        baseUrl: String = _serverUrl.value,
        token: String = _serverToken.value,
        client: OkHttpClient = Http.transportClient,
    ): Boolean = withContext(Dispatchers.IO) {
        val base = normalizeUrl(baseUrl)
        if (base.isEmpty() || videoId.isBlank()) return@withContext false
        runCatching {
            val req = Request.Builder()
                .url("$base/v1/preload/${encodeSegment(videoId)}")
                .applyAuth(token)
                .delete()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun resolveStreamUrl(base: String, raw: String): String =
        if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else "$base/${raw.trimStart('/')}"

    private fun fail(reason: String): PrepareResult.Failed {
        Log.w(TAG, reason)
        _progress.value = null
        _lastError.value = reason
        return PrepareResult.Failed(reason)
    }

    private fun Request.Builder.applyAuth(token: String): Request.Builder =
        if (token.isNotBlank()) header("Authorization", "Bearer $token") else this

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder {
        headers.forEach { (k, v) -> header(k, v) }
        return this
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

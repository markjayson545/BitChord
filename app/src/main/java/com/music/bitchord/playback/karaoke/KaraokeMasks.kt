package com.music.bitchord.playback.karaoke

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.music.bitchord.BuildConfig
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.LocalAudioSource
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.VocalSpectrogram
import com.music.bitchord.playback.smart.VocalTracker
import com.music.bitchord.playback.karaoke.TrackMasks.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * [TrackMasks] for the playing track and the next one, their stems worked out on one
 * background thread while Karaoke is on: by the stem separator, or on a phone too slow
 * for it by open-unmix's vocal mask ([KaraokeDevice.engine], [vocalStems]).
 *
 * Read from the very copy the player is reading: the cached rendition its URI resolves to,
 * or the local file. Automix may measure a lighter sibling rendition, but a mask is only any
 * use lined up sample for sample with the audio it is applied to, and another encode (let
 * alone another cut) is not that. Only bytes already on disk are read; a window the player
 * hasn't downloaded yet waits for it.
 */
class KaraokeMasks(context: Context) {
    data class Item(val id: String, val uri: Uri, val durationSeconds: Double)

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val isLowRamOrTv: Boolean = run {
        val am = appContext.getSystemService(ActivityManager::class.java)
        val uiMode = appContext.getSystemService(UiModeManager::class.java)?.currentModeType
        am?.isLowRamDevice == true ||
            uiMode == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            appContext.packageManager.hasSystemFeature("android.hardware.type.television")
    }
    private val lookaheadWindows = if (isLowRamOrTv) 2 else 3
    private val separator = StemSeparator(
        modelPath = { AutomixModels.path(AutomixModels.STEMS) },
        threads = { KaraokeDevice.stemThreads },
    )
    // One thread: a whole 22 s window ran in ~0.3 s on it, so a 7.8 s one is nothing.
    private val vocals = VocalTracker(
        modelPath = { AutomixModels.path(AutomixModels.VOCALS) },
        inferenceThreads = { 1 },
    )
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var order: List<Pair<String, TrackMasks>> = emptyList()
    private val items = ConcurrentHashMap<String, Item>()
    private var job: Job? = null
    private var idleReleaseJob: Job? = null

    // Sequential decode state, touched only on the single-threaded [scope].
    private var sessionTrackId: String? = null
    private var decodeSession: AudioDecoder.StereoSession? = null
    private var sessionRate: Double = 0.0
    private var lastWindowIndex: Int = -2
    private var lastWindowEndSeconds: Double = 0.0
    private var overlapLeft: FloatArray? = null
    private var overlapRight: FloatArray? = null
    private var overlapStartSeconds: Double = 0.0

    /** True while Karaoke's model is still downloading. */
    @Volatile var awaitingModel = false
        private set

    /** Masks for [current] and [next], current worked first; any other track's are let go. */
    @Synchronized
    fun follow(
        current: Item?,
        next: Item?,
        initialPositionSeconds: Double = 0.0,
    ): Pair<TrackMasks?, TrackMasks?> {
        val held = order.toMap()
        val activeItems = listOfNotNull(current, next).distinctBy { it.id }
        val activeIds = activeItems.map { it.id }.toSet()
        items.keys.filter { it !in activeIds }.forEach(items::remove)
        activeItems.forEach { items[it.id] = it }
        order = activeItems.map { item ->
            val id = item.id
            val existing = held[id]
            id to (existing ?: TrackMasks(lookaheadWindows = lookaheadWindows) { index ->
                window(items[id] ?: item, index)
            }.also {
                if (id == current?.id && initialPositionSeconds > 0.0) {
                    it.playheadAt(initialPositionSeconds)
                }
            })
        }
        if (job?.isActive != true) job = scope.launch {
            while (isActive) {
                val tracks = synchronized(this@KaraokeMasks) { order.map { it.second } }
                if (tracks.isEmpty()) break
                if (tracks.none { it.step() }) delay(IDLE_MS)
            }
        }
        val byId = order.toMap()
        return current?.let { byId[it.id] } to next?.let { byId[it.id] }
    }

    /** Releases the vocal ONNX session and open decoder after a pause on low-RAM or TV devices. */
    @Synchronized
    fun onPlaybackPaused(paused: Boolean) {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        if (paused && isLowRamOrTv) {
            idleReleaseJob = scope.launch {
                delay(IDLE_RELEASE_MS)
                closeDecodeSession()
                vocals.release()
            }
        }
    }

    /** Karaoke is off: stop working and let every mask go, and the model with its memory. */
    @Synchronized
    fun stop() {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        job?.cancel()
        job = null
        order = emptyList()
        items.clear()
        // On the same single thread, so after any segment still running.
        scope.launch {
            closeDecodeSession()
            separator.close()
            vocals.release()
        }
    }

    private fun closeDecodeSession() {
        runCatching { decodeSession?.close() }
        decodeSession = null
        sessionTrackId = null
        sessionRate = 0.0
        lastWindowIndex = -2
        lastWindowEndSeconds = 0.0
        overlapLeft = null
        overlapRight = null
        overlapStartSeconds = 0.0
    }

    private fun window(item: Item, index: Int): Result {
        val start = index * TrackMasks.STEP_SECONDS
        if (item.durationSeconds > 0 && start >= item.durationSeconds) {
            closeDecodeSession()
            return Result.PastEnd
        }
        val engine = KaraokeDevice.engine.value
        if (engine == KaraokeDevice.Engine.Vocals) {
            // Moved off the stems mid-song: their ~0.85 GB goes now, not at stop().
            separator.close()
            if (!VocalSpectrogram.available) {
                KaraokeDevice.markUnsupported()
                return Result.Failed
            }
        }
        val model = if (engine == KaraokeDevice.Engine.Stems) AutomixModels.STEMS else AutomixModels.VOCALS
        if (!AutomixModels.isReady(model)) {
            // Forced, so a recent failure doesn't hold it back.
            awaitingModel = true
            AutomixModels.downloadKaraoke()
            return Result.NotYet
        }
        awaitingModel = false
        val copy = copyOf(item) ?: return Result.NotYet
        val began = System.currentTimeMillis()
        val end = start + WINDOW_SECONDS

        val activeSession = decodeSession
        val canContinue = activeSession != null &&
            !activeSession.hitEof &&
            sessionTrackId == item.id &&
            index == lastWindowIndex + 1 &&
            overlapLeft != null &&
            overlapRight != null &&
            sessionRate > 0.0 &&
            abs(overlapStartSeconds - start) <= 0.35

        val pcm: AudioDecoder.StereoPcm
        val realStart: Double
        if (canContinue) {
            val prevL = overlapLeft!!
            val prevR = overlapRight!!
            val chunk = activeSession.readUntil(lastWindowEndSeconds, end)
            if (chunk == null) {
                closeDecodeSession()
                return if (!copy.complete) Result.NotYet else if (index > 0) Result.PastEnd else Result.Failed
            }
            val (tailPcm, _) = chunk
            pcm = AudioDecoder.StereoPcm(
                left = concat(prevL, tailPcm.left),
                right = concat(prevR, tailPcm.right),
                sampleRate = sessionRate,
            )
            realStart = overlapStartSeconds
        } else {
            closeDecodeSession()
            val source = copy.open() ?: return Result.NotYet
            val fresh = AudioDecoder.StereoSession.open(source, start)
                ?: return if (!copy.complete) Result.NotYet else if (index > 0) Result.PastEnd else Result.Failed
            val decoded = fresh.readUntil(start, end)
            if (decoded == null) {
                fresh.close()
                return if (!copy.complete) Result.NotYet else if (index > 0) Result.PastEnd else Result.Failed
            }
            decodeSession = fresh
            sessionTrackId = item.id
            sessionRate = decoded.first.sampleRate
            pcm = decoded.first
            realStart = decoded.second
        }

        val decodedAt = System.currentTimeMillis()
        val windowDuration = pcm.left.size / pcm.sampleRate
        val wantedDuration = minOf(end, item.durationSeconds.takeIf { it > 0 } ?: end) - realStart
        // Short of what was asked for with more still to download: wait and reopen fresh next tick.
        if (!copy.complete && wantedDuration > 0.1 && windowDuration < wantedDuration * 0.95) {
            closeDecodeSession()
            return Result.NotYet
        }

        // Reject badly misaligned windows that can never match TrackMasks.windowFor().
        if (realStart > start + TrackMasks.EDGE_SECONDS || realStart + windowDuration <= start + 0.1) {
            closeDecodeSession()
            return if (!copy.complete) Result.NotYet else if (index > 0) Result.PastEnd else Result.Failed
        }

        // Save the ~0.55 s overlap tail at native rate for the next sequential window.
        val nextStart = (index + 1) * TrackMasks.STEP_SECONDS
        val overlapOffset = ((nextStart - realStart) * pcm.sampleRate).toInt()
        if (overlapOffset in 0 until pcm.left.size && decodeSession?.hitEof == false) {
            overlapLeft = pcm.left.copyOfRange(overlapOffset, pcm.left.size)
            overlapRight = pcm.right.copyOfRange(overlapOffset, pcm.right.size)
            overlapStartSeconds = realStart + overlapOffset / pcm.sampleRate
            lastWindowEndSeconds = realStart + windowDuration
            lastWindowIndex = index
        } else {
            closeDecodeSession()
        }

        val left = MelSpectrogram.resample(pcm.left, pcm.sampleRate, TrackMasks.MODEL_RATE) ?: return Result.Failed
        val right = MelSpectrogram.resample(pcm.right, pcm.sampleRate, TrackMasks.MODEL_RATE) ?: return Result.Failed
        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "window $index seq=$canContinue decode=${decodedAt - began}ms resample=${System.currentTimeMillis() - decodedAt}ms start=${"%.2f".format(realStart)}s dur=${"%.2f".format(windowDuration)}s sr=${pcm.sampleRate}",
            )
        }
        val samples = minOf(left.size, StemSeparator.SEGMENT_SAMPLES)
        if (samples == 0) return if (index > 0) Result.PastEnd else Result.Failed
        val frames = (samples - 1) / StemSeparator.HOP + 1
        val modelLeft = if (left.size == samples) left else left.copyOf(samples)
        val modelRight = if (right.size == samples) right else right.copyOf(samples)
        if (engine == KaraokeDevice.Engine.Vocals) {
            val mask = vocals.mask(modelLeft, modelRight, TrackMasks.MODEL_RATE)
                ?: return Result.Failed.also { Log.w(TAG, "No vocal mask for ${item.id} window $index") }
            return Result.Ready(TrackMasks.Window(realStart, vocalStems(mask, frames)))
        }
        val prepared = System.currentTimeMillis() - began
        val result = separator.separate(modelLeft, modelRight)
            ?: return Result.Failed.also { Log.w(TAG, "No stems for ${item.id} window $index") }
        // The first full windows decide whether this phone can keep up (KaraokeDevice): each
        // takes the playhead TrackMasks.STEP_SECONDS further, and costs its decode as well as
        // the model, but not the session's one-off opening. One that can't loses the stem
        // model and goes on with the vocals alone; this window's stems still play.
        if (samples >= StemSeparator.SEGMENT_SAMPLES * 0.9 &&
            KaraokeDevice.record(TrackMasks.STEP_SECONDS, prepared + result.millis, result.threads) ==
            KaraokeDevice.Verdict.TooSlow
        ) {
            separator.close()
            AutomixModels.deleteStems()
        }
        return Result.Ready(TrackMasks.Window(realStart, result.stems))
    }

    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(a.size + b.size)
        a.copyInto(out, 0)
        b.copyInto(out, a.size)
        return out
    }

    private class Copy(val complete: Boolean, val open: () -> MediaDataSource?)

    private fun copyOf(item: Item): Copy? {
        val uri = item.uri
        if (LocalAudioSource.isLocal(uri)) return Copy(complete = true) { LocalAudioSource.open(resolver, uri) }
        val savedUri = Downloads.verifiedSavedUri(item.id)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (savedUri != null && LocalAudioSource.isLocal(savedUri)) {
            return Copy(complete = true) { LocalAudioSource.open(resolver, savedUri) }
        }
        val renditions = AudioCache.renditionsOf(uri)
        val key = AudioCache.cacheKeyOf(uri)
        val rendition = renditions.firstOrNull { it.key == key }
            ?: renditions.firstOrNull { !it.key.endsWith("#alt") && it.cachedPrefix > 0L }
            ?: return null
        return Copy(rendition.isComplete) { AudioCache.renditionDataSource(uri, rendition) }
    }

    companion object {
        private const val TAG = "KaraokeMasks"
        private const val IDLE_MS = 250L
        private const val IDLE_RELEASE_MS = 30_000L
        private const val WINDOW_SECONDS = StemSeparator.SEGMENT_SECONDS
    }
}

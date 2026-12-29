package com.music.bitchord.ui.tv.player

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.session.MediaController
import androidx.media3.session.SessionResult
import com.music.bitchord.R
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.data.settings.TvVersionMode
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.VersionChoiceStore
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.replaceQueuedVersion
import com.music.bitchord.playback.smart.VersionAudioAligner
import com.music.bitchord.playback.swapToVersion
import com.music.bitchord.playback.warmVersionAlignment
import com.music.bitchord.ui.player.MusicVideoEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TV-local video quality label (mirrors sharedUi's internal `videoQualityLabel`).
 */
internal fun tvVideoQualityLabel(height: Int): String = when {
    height >= 4320 -> "8K"
    height >= 2160 -> "4K"
    height >= 1440 -> "2K"
    height >= 1080 -> "FullHD"
    height >= 720 -> "HD"
    else -> "${height}p"
}

/** Direction returned by [TvVersionSwitcher.evaluateObservedSong]. */
internal enum class TvAutoSwitchTarget { NONE, TO_VIDEO, TO_MUSIC }

/** Pure helper for computing the aligned video preload start position with lead & EOF clamping. */
internal fun computeMappedVideoStartMs(
    sourceId: String,
    targetId: String,
    rawPosMs: Long,
    isPlaying: Boolean,
    targetDurationMs: Long = 0L,
    alignPosition: (String, String, Long, Long) -> Long = VersionChoiceStore::resolveAlignedPositionMs,
): Long {
    val safeRaw = rawPosMs.coerceAtLeast(0L)
    val mapped = alignPosition(sourceId, targetId, safeRaw, targetDurationMs)
    val lead = if (isPlaying) 1_200L else 0L
    val withLead = (mapped + lead).coerceAtLeast(0L)
    return if (targetDurationMs > 0L) {
        withLead.coerceAtMost((targetDurationMs - 500L).coerceAtLeast(0L))
    } else {
        withLead
    }
}

/**
 * Replaces the TV queue and notifies [switcher] of the user's explicit item choice
 * so clicking a Song (album cover) stays in Music mode and clicking a Video stays
 * in Video mode without triggering an unwanted post-start auto-switch.
 */
suspend fun MediaController.playTvSongs(
    songs: List<Song>,
    startIndex: Int,
    switcher: TvVersionSwitcher? = TvVersionSwitcher.active,
) {
    if (songs.isEmpty()) return
    val selected = songs[startIndex.coerceIn(songs.indices)]
    switcher?.onExplicitPlayIntent(selected)
    playSongs(songs, startIndex)
}

/**
 * Manages Music-Only <-> Video version switching for the currently playing track on BitChord TV.
 *
 * UX rules:
 * - Explicit item clicks (`playTvSongs` / [onExplicitPlayIntent]) align the session mode to match
 *   what the listener clicked (`MUSIC` for album-cover songs, `VIDEO` for music videos).
 * - Queue continuation (auto-advance, Next/Prev, Up Next) preserves the active session mode.
 * - Manual toggle flips the session mode ONLY once a distinct counterpart is confirmed.
 * - Podcasts, local/USB tracks, and Listen Together party sessions never auto-switch or mutate mode.
 */
@Stable
class TvVersionSwitcher(
    private val readVersionMode: () -> TvVersionMode = { TvSettings.tvVersionMode.value },
    private val writeVersionMode: (TvVersionMode) -> Unit = { TvSettings.setTvVersionMode(it) },
    private val isPreferMusicOnly: () -> Boolean = { AppSettings.preferMusicOnly.value },
    private val isInParty: () -> Boolean = { ListenTogether.state.value.inParty },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class PendingExplicitIntent(
        val videoId: String,
        val desiredMode: TvVersionMode,
        val createdAtMs: Long,
    )

    var isSwitching by mutableStateOf(false)
        private set

    /** True while switching toward a video version; false while switching toward music-only. */
    var switchingToVideo by mutableStateOf(false)
        private set

    /**
     * Becomes true only after a short delay while [isSwitching] is active, so fast warm
     * switches never flash a floating status pill.
     */
    var showSwitchingPill by mutableStateOf(false)
        private set

    /** Non-null while an Audio -> Video switch is in flight, so the UI can drop Canvas immediately. */
    var pendingVideoId by mutableStateOf<String?>(null)
        private set

    /**
     * Tracks the target video ID of the most recent Audio -> Video switch until its first video
     * frame lands, so [TvFullscreenVideoStage] keeps a single unified "Switching to video…" label.
     */
    var lastSwitchedToVideoId by mutableStateOf<String?>(null)
        private set

    val versionMode: TvVersionMode
        get() = readVersionMode()

    val stickyVideoMode: Boolean
        get() = readVersionMode() == TvVersionMode.VIDEO

    private var pendingExplicitIntent by mutableStateOf<PendingExplicitIntent?>(null)
    private var switchingTargetId: String? = null
    private var switchTimeoutJob: Job? = null
    private var switchingPillJob: Job? = null
    private var autoSwitchJob: Job? = null
    private var upcomingConvertJob: Job? = null
    private var lastObservedTrackId: String? = null
    private var lastObservedIsVideo: Boolean? = null

    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var convertedFromVideo: Song? by mutableStateOf(null)
    private var convertedAudioId: String? by mutableStateOf(null)

    private var convertedFromAudio: Song? by mutableStateOf(null)
    private var convertedVideoId: String? by mutableStateOf(null)

    private var missingVersions: Set<String> by mutableStateOf(emptySet())

    fun canSwitchVersion(song: Song): Boolean = !song.isPodcast && song.localUri == null

    fun isVideoDisplayed(song: Song): Boolean = song.isVideo && !shouldSuppressVideoPicture(song)

    private fun activePendingIntent(nowMs: Long = clockMs()): PendingExplicitIntent? {
        val pending = pendingExplicitIntent ?: return null
        if (nowMs - pending.createdAtMs >= EXPLICIT_INTENT_TTL_MS) {
            pendingExplicitIntent = null
            return null
        }
        return pending
    }

    /**
     * Called synchronously before `playSongs` when the listener explicitly clicks a Song or Video
     * card/row/button. Defers committing [TvVersionMode] until the clicked track arrives so the
     * outgoing track does not flash or trigger queue conversion while `playSongs` suspends.
     */
    fun onExplicitPlayIntent(song: Song?, nowMs: Long = clockMs()) {
        autoSwitchJob?.cancel()
        autoSwitchJob = null
        upcomingConvertJob?.cancel()
        upcomingConvertJob = null
        clearSwitchingState()
        lastSwitchedToVideoId = null

        if (isPreferMusicOnly() || song == null || !canSwitchVersion(song) || isInParty()) {
            pendingExplicitIntent = null
            return
        }
        val desiredMode = if (song.isVideo) TvVersionMode.VIDEO else TvVersionMode.MUSIC
        if (song.videoId == lastObservedTrackId && song.isVideo == lastObservedIsVideo) {
            pendingExplicitIntent = null
            writeVersionMode(desiredMode)
            return
        }
        pendingExplicitIntent = PendingExplicitIntent(
            videoId = song.videoId,
            desiredMode = desiredMode,
            createdAtMs = nowMs,
        )
    }

    /** Called by [TvNowPlayingScreen] when a video's first decoded frame renders. */
    fun onVideoRendered(videoId: String) {
        if (lastSwitchedToVideoId == videoId) {
            lastSwitchedToVideoId = null
        }
    }

    /**
     * Clears active switching feedback once the controller actually lands on the requested
     * counterpart, and drops stale in-memory fallback pairs when playback moves to an unrelated
     * track (the durable [VersionChoiceStore] still retains known pairs across visits).
     */
    fun onTrackChanged(videoId: String) {
        if (switchingTargetId != null && videoId == switchingTargetId) {
            clearSwitchingState()
        }
        if (lastSwitchedToVideoId != null && videoId != lastSwitchedToVideoId) {
            lastSwitchedToVideoId = null
        }
        if (convertedVideoId != null && videoId != convertedVideoId && videoId != convertedFromAudio?.videoId) {
            convertedFromAudio = null
            convertedVideoId = null
        }
        if (convertedAudioId != null && videoId != convertedAudioId && videoId != convertedFromVideo?.videoId) {
            convertedFromVideo = null
            convertedAudioId = null
        }
    }

    /**
     * Evaluates a newly observed track against pending explicit play intent and the active TV
     * session mode. Returns [TvAutoSwitchTarget.TO_VIDEO] when in VIDEO mode on an audio track,
     * or [TvAutoSwitchTarget.TO_MUSIC] when in MUSIC mode on a video track.
     */
    internal fun evaluateObservedSong(song: Song, nowMs: Long = clockMs()): TvAutoSwitchTarget {
        onTrackChanged(song.videoId)

        val pending = activePendingIntent(nowMs)
        if (pending != null) {
            if (song.videoId == pending.videoId) {
                pendingExplicitIntent = null
                lastObservedTrackId = song.videoId
                lastObservedIsVideo = song.isVideo
                upcomingConvertJob?.cancel()
                upcomingConvertJob = null
                if (!isPreferMusicOnly() && !isInParty() && canSwitchVersion(song)) {
                    writeVersionMode(pending.desiredMode)
                }
                return TvAutoSwitchTarget.NONE
            }
            // Outgoing track frame observed while `playSongs` is still suspending: hold off.
            return TvAutoSwitchTarget.NONE
        }

        if (song.videoId == lastObservedTrackId && song.isVideo == lastObservedIsVideo) {
            return TvAutoSwitchTarget.NONE
        }
        lastObservedTrackId = song.videoId
        lastObservedIsVideo = song.isVideo

        if (!canSwitchVersion(song) || isInParty() || isPreferMusicOnly()) {
            return TvAutoSwitchTarget.NONE
        }
        return when (readVersionMode()) {
            TvVersionMode.VIDEO -> {
                if (!song.isVideo && !isSwitching && song.videoId !in missingVersions) {
                    TvAutoSwitchTarget.TO_VIDEO
                } else {
                    TvAutoSwitchTarget.NONE
                }
            }
            TvVersionMode.MUSIC -> {
                if (song.isVideo && !isSwitching && song.videoId !in missingVersions) {
                    TvAutoSwitchTarget.TO_MUSIC
                } else {
                    TvAutoSwitchTarget.NONE
                }
            }
            TvVersionMode.AUTO -> TvAutoSwitchTarget.NONE
        }
    }

    /**
     * Called from the TV shell whenever the active track changes so the active Video
     * or Music-Only session mode persists across queue continuation until the listener
     * toggles or explicitly clicks a track of the opposite type.
     */
    fun onCurrentSongObserved(
        song: Song,
        controller: MediaController?,
        context: Context,
    ) {
        if (controller == null) {
            onTrackChanged(song.videoId)
            return
        }
        val action = evaluateObservedSong(song)
        autoSwitchJob?.cancel()
        autoSwitchJob = null
        when (action) {
            TvAutoSwitchTarget.NONE -> return
            TvAutoSwitchTarget.TO_VIDEO -> {
                autoSwitchJob = warmScope.launch(Dispatchers.Main) {
                    val stored = VersionChoiceStore.counterpartOf(song.videoId)
                        ?.takeIf { it.isVideo && it.videoId != song.videoId }
                    val video = stored ?: withContext(Dispatchers.IO) {
                        runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull()
                    }
                    val stillValid = controller.currentMediaItem?.mediaId == song.videoId &&
                        activePendingIntent() == null &&
                        readVersionMode() == TvVersionMode.VIDEO &&
                        !isSwitching &&
                        !isInParty() &&
                        !isPreferMusicOnly()
                    if (!stillValid) return@launch
                    if (video == null || video.videoId == song.videoId) {
                        if (YtMusicRepository.isVideoVersionMissing(song.videoId)) {
                            missingVersions = missingVersions + song.videoId
                        }
                        // Deliberately keep TvVersionMode.VIDEO so subsequent queue tracks still auto-switch.
                        return@launch
                    }
                    val target = video.copy(
                        isVideo = true,
                        queueTier = song.queueTier,
                        queueEntryId = song.queueEntryId,
                        radioName = song.radioName,
                        playbackSource = song.playbackSource,
                        playbackSourceType = song.playbackSourceType,
                        playbackSourceId = song.playbackSourceId,
                    )
                    convertedFromAudio = song
                    convertedVideoId = target.videoId
                    convertedFromVideo = null
                    convertedAudioId = null
                    VersionChoiceStore.record(song, target)
                    beginAsyncSwap(target, controller, context, song.videoId)
                }
            }
            TvAutoSwitchTarget.TO_MUSIC -> {
                autoSwitchJob = warmScope.launch(Dispatchers.Main) {
                    val stored = VersionChoiceStore.counterpartOf(song.videoId)
                        ?.takeIf { !it.isVideo && it.videoId != song.videoId }
                    val audio = stored ?: withContext(Dispatchers.IO) {
                        runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
                    }
                    val stillValid = controller.currentMediaItem?.mediaId == song.videoId &&
                        activePendingIntent() == null &&
                        readVersionMode() == TvVersionMode.MUSIC &&
                        !isSwitching &&
                        !isInParty() &&
                        !isPreferMusicOnly()
                    if (!stillValid) return@launch
                    if (audio == null || audio.videoId == song.videoId || audio.isVideo) {
                        if (YtMusicRepository.cachedAudioVersion(song.videoId)?.videoId == song.videoId) {
                            missingVersions = missingVersions + song.videoId
                        }
                        // Deliberately keep TvVersionMode.MUSIC so subsequent queue tracks still auto-switch.
                        return@launch
                    }
                    val target = audio.copy(
                        isVideo = false,
                        isVideoOrigin = true,
                        queueTier = song.queueTier,
                        queueEntryId = song.queueEntryId,
                        radioName = song.radioName,
                        playbackSource = song.playbackSource,
                        playbackSourceType = song.playbackSourceType,
                        playbackSourceId = song.playbackSourceId,
                    )
                    convertedFromVideo = song
                    convertedAudioId = target.videoId
                    convertedFromAudio = null
                    convertedVideoId = null
                    VersionChoiceStore.record(song, target)
                    beginAsyncSwap(target, controller, context, song.videoId)
                }
            }
        }
    }

    /**
     * Evaluates an upcoming queued track against the active TV session mode
     * without mutating [lastObservedTrackId] or [isSwitching].
     */
    internal fun evaluateQueuedSong(song: Song): TvAutoSwitchTarget {
        if (!canSwitchVersion(song) || isInParty() || isPreferMusicOnly()) {
            return TvAutoSwitchTarget.NONE
        }
        if (song.videoId in missingVersions) return TvAutoSwitchTarget.NONE
        return when (readVersionMode()) {
            TvVersionMode.VIDEO -> if (!song.isVideo) TvAutoSwitchTarget.TO_VIDEO else TvAutoSwitchTarget.NONE
            TvVersionMode.MUSIC -> if (song.isVideo) TvAutoSwitchTarget.TO_MUSIC else TvAutoSwitchTarget.NONE
            TvVersionMode.AUTO -> TvAutoSwitchTarget.NONE
        }
    }

    /**
     * Suppresses the video SurfaceView whenever a video track is already queued
     * to switch to Music (including rapid skips past the pre-converted window),
     * while avoiding a black flash on the outgoing video during an explicit play handoff.
     */
    fun shouldSuppressVideoPicture(song: Song): Boolean {
        if (activePendingIntent() != null) return false
        return song.isVideo && (
            (isSwitching && !switchingToVideo) ||
                evaluateQueuedSong(song) == TvAutoSwitchTarget.TO_MUSIC
            )
    }

    /**
     * Proactively resolves and replaces up to [UPCOMING_LOOKAHEAD] upcoming
     * queue entries in ExoPlayer so advancing to the next song already plays
     * in the active session mode with zero visible post-start switch.
     */
    fun prepareUpcomingQueue(
        queue: List<Song>,
        currentIndex: Int,
        controller: MediaController?,
        context: Context,
    ) {
        upcomingConvertJob?.cancel()
        upcomingConvertJob = null
        if (controller == null || currentIndex < 0) return
        if (activePendingIntent() != null) return
        val mode = readVersionMode()
        if (mode == TvVersionMode.AUTO || isInParty() || isPreferMusicOnly()) return
        val start = currentIndex + 1
        if (start > queue.lastIndex) return
        val end = minOf(currentIndex + UPCOMING_LOOKAHEAD, queue.lastIndex)
        val targets = (start..end).mapNotNull { index ->
            queue.getOrNull(index)?.let { index to it }
        }
        if (targets.isEmpty()) return

        upcomingConvertJob = warmScope.launch(Dispatchers.IO) {
            for ((index, song) in targets) {
                if (activePendingIntent() != null) return@launch
                val action = evaluateQueuedSong(song)
                if (action == TvAutoSwitchTarget.NONE) {
                    if (index == currentIndex + 1 && song.isVideo && mode == TvVersionMode.VIDEO) {
                        MusicVideoEngine.warmUrl(song.videoId, context)
                    }
                    continue
                }
                when (action) {
                    TvAutoSwitchTarget.TO_VIDEO -> {
                        val stored = VersionChoiceStore.counterpartOf(song.videoId)
                            ?.takeIf { it.isVideo && it.videoId != song.videoId }
                        val video = stored ?: runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull()
                        if (video == null || video.videoId == song.videoId) {
                            if (YtMusicRepository.isVideoVersionMissing(song.videoId)) {
                                withContext(Dispatchers.Main) {
                                    missingVersions = missingVersions + song.videoId
                                }
                            }
                            continue
                        }
                        if (activePendingIntent() != null || readVersionMode() != TvVersionMode.VIDEO ||
                            isInParty() || isPreferMusicOnly()
                        ) {
                            return@launch
                        }
                        val target = video.copy(
                            isVideo = true,
                            queueTier = song.queueTier,
                            queueEntryId = song.queueEntryId,
                            radioName = song.radioName,
                            playbackSource = song.playbackSource,
                            playbackSourceType = song.playbackSourceType,
                            playbackSourceId = song.playbackSourceId,
                        )
                        withContext(Dispatchers.Main) {
                            controller.replaceQueuedVersion(index, song.videoId, target)
                        }
                        if (index == currentIndex + 1) {
                            MusicVideoEngine.warmUrl(target.videoId, context)
                        }
                    }
                    TvAutoSwitchTarget.TO_MUSIC -> {
                        val stored = VersionChoiceStore.counterpartOf(song.videoId)
                            ?.takeIf { !it.isVideo && it.videoId != song.videoId }
                        val audio = stored ?: runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
                        if (audio == null || audio.videoId == song.videoId || audio.isVideo) {
                            if (YtMusicRepository.cachedAudioVersion(song.videoId)?.videoId == song.videoId) {
                                withContext(Dispatchers.Main) {
                                    missingVersions = missingVersions + song.videoId
                                }
                            }
                            continue
                        }
                        if (activePendingIntent() != null || readVersionMode() != TvVersionMode.MUSIC ||
                            isInParty() || isPreferMusicOnly()
                        ) {
                            return@launch
                        }
                        val target = audio.copy(
                            isVideo = false,
                            isVideoOrigin = true,
                            queueTier = song.queueTier,
                            queueEntryId = song.queueEntryId,
                            radioName = song.radioName,
                            playbackSource = song.playbackSource,
                            playbackSourceType = song.playbackSourceType,
                            playbackSourceId = song.playbackSourceId,
                        )
                        withContext(Dispatchers.Main) {
                            controller.replaceQueuedVersion(index, song.videoId, target)
                        }
                    }
                    TvAutoSwitchTarget.NONE -> Unit
                }
            }
        }
    }

    /**
     * Records an explicit user toggle direction on the TV session mode once the counterpart is
     * confirmed. Under [isPreferMusicOnly], manual single-track video override does not persist
     * global [TvVersionMode.VIDEO].
     */
    internal fun applyManualToggleMode(targetIsVideo: Boolean) {
        autoSwitchJob?.cancel()
        autoSwitchJob = null
        upcomingConvertJob?.cancel()
        upcomingConvertJob = null
        pendingExplicitIntent = null
        if (targetIsVideo) {
            if (!isPreferMusicOnly()) {
                writeVersionMode(TvVersionMode.VIDEO)
            }
        } else {
            writeVersionMode(TvVersionMode.MUSIC)
        }
    }

    private fun startSwitchingPillTimer(expectedId: String? = null) {
        switchingPillJob?.cancel()
        showSwitchingPill = false
        switchingPillJob = warmScope.launch(Dispatchers.Main) {
            delay(SWITCH_PILL_DELAY_MS)
            if (isSwitching && (expectedId == null || switchingTargetId == expectedId)) {
                showSwitchingPill = true
            }
        }
    }

    private fun clearSwitchingState() {
        switchTimeoutJob?.cancel()
        switchTimeoutJob = null
        switchingPillJob?.cancel()
        switchingPillJob = null
        switchingTargetId = null
        pendingVideoId = null
        showSwitchingPill = false
        switchingToVideo = false
        isSwitching = false
    }

    internal fun onSwapResult(expectedId: String, accepted: Boolean) {
        if (!accepted && switchingTargetId == expectedId) {
            lastSwitchedToVideoId = null
            clearSwitchingState()
        }
    }

    internal fun markSwitchingForTest(targetId: String, toVideo: Boolean) {
        isSwitching = true
        switchingToVideo = toVideo
        switchingTargetId = targetId
        pendingVideoId = if (toVideo) targetId else null
        lastSwitchedToVideoId = if (toVideo) targetId else null
    }

    internal fun beginAsyncSwap(
        target: Song,
        controller: MediaController,
        context: Context,
        sourceId: String,
    ) {
        switchTimeoutJob?.cancel()
        isSwitching = true
        switchingToVideo = target.isVideo
        switchingTargetId = target.videoId
        pendingVideoId = if (target.isVideo) target.videoId else null
        lastSwitchedToVideoId = if (target.isVideo) target.videoId else null
        startSwitchingPillTimer(target.videoId)
        if (target.isVideo) {
            MusicVideoEngine.preload(
                target.videoId,
                mappedVideoStartMs(sourceId, target.videoId, controller, target),
                context,
            )
        }
        val expectedId = target.videoId
        val swapFuture = controller.swapToVersion(target)
        switchTimeoutJob = warmScope.launch(Dispatchers.Main) {
            val accepted = runCatching {
                swapFuture.await().resultCode == SessionResult.RESULT_SUCCESS
            }.getOrDefault(false)
            if (!accepted) {
                onSwapResult(expectedId, accepted = false)
                return@launch
            }
            delay(SWITCH_TIMEOUT_MS)
            if (switchingTargetId == expectedId) {
                clearSwitchingState()
            }
        }
    }

    private var preloadInFlightFor: String? = null

    private fun mappedVideoStartMs(
        sourceId: String,
        targetId: String,
        controller: MediaController?,
        targetSong: Song? = null,
    ): Long = computeMappedVideoStartMs(
        sourceId = sourceId,
        targetId = targetId,
        rawPosMs = controller?.currentPosition ?: 0L,
        isPlaying = controller?.isPlaying == true,
        targetDurationMs = targetSong?.durationMillis() ?: 0L,
    )

    internal fun warmCounterpartAudio(
        sourceId: String,
        targetId: String,
        controller: MediaController?,
    ) {
        warmScope.launch {
            runCatching { AudioCache.warmCounterpartHead(targetId) }
        }
        val hasTimeMap = YtMusicRepository.versionTimeMap(sourceId, targetId) != null
        val hasOffset = VersionAudioAligner.getCachedOffsetMs(sourceId, targetId) != null
        if (!hasTimeMap && !hasOffset) {
            controller?.warmVersionAlignment(sourceId, targetId)
        }
    }

    /**
     * Symmetric opportunistic warm shortly after a track starts in Now Playing:
     * resolves the counterpart metadata, warms its audio head + alignment offset,
     * and warms the video URL (never spawning a competing HW video decoder).
     */
    suspend fun warmOpportunisticCounterpart(
        song: Song,
        controller: MediaController?,
        context: Context,
    ) {
        if (!canSwitchVersion(song) || isPreferMusicOnly() || isMissingCounterpart(song)) return
        val stored = VersionChoiceStore.counterpartOf(song.videoId)
            ?.takeIf { it.videoId != song.videoId && it.isVideo != song.isVideo }
        val counterpart = stored ?: withContext(Dispatchers.IO) {
            runCatching {
                if (song.isVideo) YtMusicRepository.resolveAudio(song)
                else YtMusicRepository.resolveVideo(song)
            }.getOrNull()
        }?.takeIf { it.videoId != song.videoId && it.isVideo != song.isVideo } ?: return

        warmCounterpartAudio(song.videoId, counterpart.videoId, controller)
        if (counterpart.isVideo) {
            MusicVideoEngine.warmUrl(counterpart.videoId, context)
        }
    }

    /**
     * Warms the other version ahead of a press: on TV, focus landing on the
     * switch button is the intent signal, and it arrives a beat before
     * Select. Resolves the counterpart song (repository-cached after the
     * first ask), warms its audio head + alignment offset, and pre-buffers its
     * picture (or URL-only when [urlOnly] is true to avoid competing with an
     * active Canvas hardware decoder on low-spec TVs).
     */
    suspend fun preloadCounterpart(
        song: Song,
        controller: MediaController?,
        urlOnly: Boolean = false,
        context: Context? = null,
    ) {
        if (!canSwitchVersion(song) || isMissingCounterpart(song)) return
        if (preloadInFlightFor == song.videoId) return
        preloadInFlightFor = song.videoId
        try {
            val stored = VersionChoiceStore.counterpartOf(song.videoId)
                ?.takeIf { it.videoId != song.videoId && it.isVideo != song.isVideo }
            if (stored != null) {
                warmCounterpartAudio(song.videoId, stored.videoId, controller)
                if (stored.isVideo) {
                    if (urlOnly) {
                        MusicVideoEngine.warmUrl(stored.videoId, context)
                    } else {
                        MusicVideoEngine.preload(
                            stored.videoId,
                            mappedVideoStartMs(song.videoId, stored.videoId, controller, stored),
                            context,
                        )
                    }
                }
                return
            }
            if (song.isVideo) {
                val audio = runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
                if (audio != null && audio.videoId != song.videoId && !audio.isVideo) {
                    warmCounterpartAudio(song.videoId, audio.videoId, controller)
                }
            } else {
                val video = runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull() ?: return
                if (video.videoId == song.videoId) return
                warmCounterpartAudio(song.videoId, video.videoId, controller)
                if (urlOnly) {
                    MusicVideoEngine.warmUrl(video.videoId, context)
                } else {
                    MusicVideoEngine.preload(
                        video.videoId,
                        mappedVideoStartMs(song.videoId, video.videoId, controller, video),
                        context,
                    )
                }
            }
        } finally {
            preloadInFlightFor = null
        }
    }

    fun isAudioVersion(song: Song): Boolean = !isVideoDisplayed(song)

    fun isMissingCounterpart(song: Song): Boolean = song.videoId in missingVersions

    suspend fun toggleVersion(
        song: Song,
        controller: MediaController,
        context: Context,
    ) {
        if (isSwitching) return
        if (!canSwitchVersion(song)) return
        if (controller.currentMediaItem?.mediaId != song.videoId) return
        if (isInParty()) {
            Toast.makeText(context, context.getString(R.string.version_switch_in_party), Toast.LENGTH_SHORT).show()
            return
        }

        // Case 0: Instant switch from the durable choice store. This is the
        // remembered pair surviving player close/reopen, track revisits and
        // process death — the service records every committed manual swap.
        val storedCounterpart = VersionChoiceStore.counterpartOf(song.videoId)
        if (storedCounterpart != null &&
            storedCounterpart.videoId != song.videoId &&
            storedCounterpart.isVideo != song.isVideo
        ) {
            val target = storedCounterpart.copy(
                isVideoOrigin = storedCounterpart.isVideoOrigin ||
                    (!storedCounterpart.isVideo && song.isVideo),
                queueTier = song.queueTier,
                queueEntryId = song.queueEntryId,
                radioName = song.radioName,
                playbackSource = song.playbackSource,
                playbackSourceType = song.playbackSourceType,
                playbackSourceId = song.playbackSourceId,
            )
            applyManualToggleMode(targetIsVideo = target.isVideo)
            if (target.isVideo) {
                convertedFromAudio = song
                convertedVideoId = target.videoId
                convertedFromVideo = null
                convertedAudioId = null
            } else {
                convertedFromVideo = song
                convertedAudioId = target.videoId
                convertedFromAudio = null
                convertedVideoId = null
            }
            VersionChoiceStore.record(song, target)
            beginAsyncSwap(target, controller, context, song.videoId)
            return
        }

        // Case 1: Instant switch-back to remembered original video.
        val originalVideo = convertedFromVideo
        if (originalVideo != null && convertedAudioId == song.videoId) {
            applyManualToggleMode(targetIsVideo = true)
            convertedFromVideo = null
            convertedAudioId = null
            beginAsyncSwap(originalVideo, controller, context, song.videoId)
            return
        }

        // Case 2: Instant switch-back to remembered original audio.
        val originalAudio = convertedFromAudio
        if (originalAudio != null && convertedVideoId == song.videoId) {
            applyManualToggleMode(targetIsVideo = false)
            convertedFromAudio = null
            convertedVideoId = null
            beginAsyncSwap(originalAudio, controller, context, song.videoId)
            return
        }

        // Case 3: Switch from music video to official audio track.
        // Note: session mode is updated ONLY once a distinct counterpart is confirmed.
        if (song.isVideo) {
            switchToMusicOnly(song, controller, context)
        } else {
            // Case 4: Switch from audio track to music video.
            switchToVideo(song, controller, context)
        }
    }

    private suspend fun switchToMusicOnly(
        song: Song,
        controller: MediaController,
        context: Context,
    ) {
        val index = controller.currentMediaItemIndex
        if (index !in 0 until controller.mediaItemCount ||
            controller.currentMediaItem?.mediaId != song.videoId ||
            isSwitching
        ) return

        autoSwitchJob?.cancel()
        autoSwitchJob = null
        isSwitching = true
        switchingToVideo = false
        startSwitchingPillTimer()
        val holdUntilAligned = AppSettings.smartVersionAlignment.value
        if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = true
        try {
            val audio = runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
            val stillCurrent = controller.currentMediaItemIndex == index &&
                controller.currentMediaItem?.mediaId == song.videoId
            if (audio == null || audio.videoId == song.videoId || audio.isVideo) {
                val confirmedMissing = YtMusicRepository.cachedAudioVersion(song.videoId)?.videoId == song.videoId
                if (confirmedMissing) {
                    missingVersions = missingVersions + song.videoId
                }
                if (stillCurrent) {
                    Toast.makeText(context, context.getString(R.string.no_audio_version), Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (!stillCurrent) return

            applyManualToggleMode(targetIsVideo = false)
            convertedFromVideo = song
            convertedAudioId = audio.videoId
            val target = audio.copy(
                isVideoOrigin = true,
                queueTier = song.queueTier,
                queueEntryId = song.queueEntryId,
                radioName = song.radioName,
                playbackSource = song.playbackSource,
                playbackSourceType = song.playbackSourceType,
                playbackSourceId = song.playbackSourceId,
            )
            if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = false
            VersionChoiceStore.record(song, target)
            beginAsyncSwap(target, controller, context, song.videoId)
        } finally {
            if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = false
            if (switchingTargetId == null) {
                clearSwitchingState()
            }
        }
    }

    private suspend fun switchToVideo(
        song: Song,
        controller: MediaController,
        context: Context,
    ) {
        val index = controller.currentMediaItemIndex
        if (index !in 0 until controller.mediaItemCount ||
            controller.currentMediaItem?.mediaId != song.videoId ||
            isSwitching
        ) return

        autoSwitchJob?.cancel()
        autoSwitchJob = null
        isSwitching = true
        switchingToVideo = true
        startSwitchingPillTimer()
        val holdUntilAligned = AppSettings.smartVersionAlignment.value
        if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = true
        try {
            val video = runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull()
            val stillCurrent = controller.currentMediaItemIndex == index &&
                controller.currentMediaItem?.mediaId == song.videoId
            if (video == null || video.videoId == song.videoId) {
                if (YtMusicRepository.isVideoVersionMissing(song.videoId)) {
                    missingVersions = missingVersions + song.videoId
                }
                if (stillCurrent) {
                    Toast.makeText(context, context.getString(R.string.no_video_version), Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (!stillCurrent) return

            applyManualToggleMode(targetIsVideo = true)
            convertedFromAudio = song
            convertedVideoId = video.videoId
            val target = video.copy(
                isVideo = true,
                queueTier = song.queueTier,
                queueEntryId = song.queueEntryId,
                radioName = song.radioName,
                playbackSource = song.playbackSource,
                playbackSourceType = song.playbackSourceType,
                playbackSourceId = song.playbackSourceId,
            )
            if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = false
            VersionChoiceStore.record(song, target)
            beginAsyncSwap(target, controller, context, song.videoId)
        } finally {
            if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = false
            if (switchingTargetId == null) {
                clearSwitchingState()
            }
        }
    }

    companion object {
        @Volatile
        var active: TvVersionSwitcher? = null

        private const val SWITCH_TIMEOUT_MS = 10_000L
        private const val SWITCH_PILL_DELAY_MS = 350L
        internal const val EXPLICIT_INTENT_TTL_MS = 5_000L
        private const val UPCOMING_LOOKAHEAD = 3
    }
}

package com.music.bitchord.ui.tv.player

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.session.MediaController
import com.music.bitchord.R
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.VersionChoiceStore
import com.music.bitchord.playback.swapToVersion
import com.music.bitchord.ui.player.MusicVideoEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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

/**
 * Manages Music-Only <-> Video version switching for the currently playing track on BitChord TV,
 * mirroring the phone app's [com.music.bitchord.MainActivity] version-switch flow.
 */
@Stable
class TvVersionSwitcher {
    var isSwitching by mutableStateOf(false)
        private set

    /** True while switching toward a video version; false while switching toward music-only. */
    var switchingToVideo by mutableStateOf(false)
        private set

    /** Non-null while an Audio -> Video switch is in flight, so the UI can drop Canvas immediately. */
    var pendingVideoId by mutableStateOf<String?>(null)
        private set

    private var switchingTargetId: String? = null
    private var switchTimeoutJob: Job? = null

    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var convertedFromVideo: Song? by mutableStateOf(null)
    private var convertedAudioId: String? by mutableStateOf(null)

    private var convertedFromAudio: Song? by mutableStateOf(null)
    private var convertedVideoId: String? by mutableStateOf(null)

    private var missingVersions: Set<String> by mutableStateOf(emptySet())

    /**
     * Deliberately does not forget pairs on track change any more: the
     * durable [VersionChoiceStore] keys choices by track pair, so A -> B -> A
     * (or a reopened player, or a restarted process) still switches back
     * instantly instead of re-resolving. Clears active switching feedback once
     * the controller actually lands on the requested counterpart.
     */
    fun onTrackChanged(videoId: String) {
        if (switchingTargetId != null && videoId == switchingTargetId) {
            clearSwitchingState()
        }
    }

    private fun clearSwitchingState() {
        switchTimeoutJob?.cancel()
        switchTimeoutJob = null
        switchingTargetId = null
        pendingVideoId = null
        switchingToVideo = false
        isSwitching = false
    }

    private fun beginAsyncSwap(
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
        if (target.isVideo) {
            MusicVideoEngine.preload(
                target.videoId,
                mappedVideoStartMs(sourceId, target.videoId, controller),
                context,
            )
        }
        controller.swapToVersion(target)
        val expectedId = target.videoId
        switchTimeoutJob = warmScope.launch(Dispatchers.Main) {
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
    ): Long {
        val rawPos = controller?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val mapped = YtMusicRepository.versionTimeMap(sourceId, targetId)?.map(rawPos) ?: rawPos
        val lead = if (controller?.isPlaying == true) 1_200L else 0L
        return (mapped + lead).coerceAtLeast(0L)
    }

    private fun warmCounterpartAudio(targetId: String) {
        warmScope.launch { runCatching { StreamResolver.resolve(targetId) } }
    }

    /**
     * Warms the other version ahead of a press: on TV, focus landing on the
     * switch button is the intent signal, and it arrives a beat before
     * Select. Resolves the counterpart song (repository-cached after the
     * first ask), warms its audio URL, and pre-buffers its picture (or
     * URL-only when [urlOnly] is true to avoid competing with an active Canvas
     * hardware decoder on low-spec TVs).
     */
    suspend fun preloadCounterpart(
        song: Song,
        controller: MediaController?,
        urlOnly: Boolean = false,
        context: Context? = null,
    ) {
        if (preloadInFlightFor == song.videoId) return
        preloadInFlightFor = song.videoId
        try {
            val stored = VersionChoiceStore.counterpartOf(song.videoId)
            if (stored != null) {
                warmCounterpartAudio(stored.videoId)
                if (stored.isVideo) {
                    if (urlOnly) {
                        MusicVideoEngine.warmUrl(stored.videoId, context)
                    } else {
                        MusicVideoEngine.preload(
                            stored.videoId,
                            mappedVideoStartMs(song.videoId, stored.videoId, controller),
                            context,
                        )
                    }
                }
                return
            }
            if (song.isVideo) {
                val audio = runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
                if (audio != null && audio.videoId != song.videoId) {
                    warmCounterpartAudio(audio.videoId)
                }
            } else {
                val video = runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull() ?: return
                warmCounterpartAudio(video.videoId)
                if (urlOnly) {
                    MusicVideoEngine.warmUrl(video.videoId, context)
                } else {
                    MusicVideoEngine.preload(
                        video.videoId,
                        mappedVideoStartMs(song.videoId, video.videoId, controller),
                        context,
                    )
                }
            }
        } finally {
            preloadInFlightFor = null
        }
    }

    fun isAudioVersion(song: Song): Boolean = !song.isVideo && convertedVideoId != song.videoId

    fun isMissingCounterpart(song: Song): Boolean = song.videoId in missingVersions

    suspend fun toggleVersion(
        song: Song,
        controller: MediaController,
        context: Context,
    ) {
        if (isSwitching) return
        if (controller.currentMediaItem?.mediaId != song.videoId) return
        if (ListenTogether.state.value.inParty) {
            Toast.makeText(context, context.getString(R.string.version_switch_in_party), Toast.LENGTH_SHORT).show()
            return
        }

        // Case 0: Instant switch from the durable choice store. This is the
        // remembered pair surviving player close/reopen, track revisits and
        // process death — the service records every committed manual swap.
        val storedCounterpart = VersionChoiceStore.counterpartOf(song.videoId)
        if (storedCounterpart != null && storedCounterpart.videoId != song.videoId) {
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
            convertedFromVideo = null
            convertedAudioId = null
            beginAsyncSwap(originalVideo, controller, context, song.videoId)
            return
        }

        // Case 2: Instant switch-back to remembered original audio.
        val originalAudio = convertedFromAudio
        if (originalAudio != null && convertedVideoId == song.videoId) {
            convertedFromAudio = null
            convertedVideoId = null
            beginAsyncSwap(originalAudio, controller, context, song.videoId)
            return
        }

        // Case 3: Switch from music video to official audio track.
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

        isSwitching = true
        switchingToVideo = false
        val holdUntilAligned = AppSettings.smartVersionAlignment.value
        if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = true
        try {
            val audio = runCatching { YtMusicRepository.resolveAudio(song) }.getOrNull()
            val stillCurrent = controller.currentMediaItemIndex == index &&
                controller.currentMediaItem?.mediaId == song.videoId
            if (audio == null || audio.videoId == song.videoId || audio.isVideo) {
                missingVersions = missingVersions + song.videoId
                if (stillCurrent) {
                    Toast.makeText(context, context.getString(R.string.no_audio_version), Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (!stillCurrent) return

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

        isSwitching = true
        switchingToVideo = true
        val holdUntilAligned = AppSettings.smartVersionAlignment.value
        if (holdUntilAligned) AppSettings.versionAlignmentInProgress.value = true
        try {
            val video = runCatching { YtMusicRepository.resolveVideo(song) }.getOrNull()
            val stillCurrent = controller.currentMediaItemIndex == index &&
                controller.currentMediaItem?.mediaId == song.videoId
            if (video == null || video.videoId == song.videoId) {
                missingVersions = missingVersions + song.videoId
                if (stillCurrent) {
                    Toast.makeText(context, context.getString(R.string.no_video_version), Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (!stillCurrent) return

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

    private companion object {
        const val SWITCH_TIMEOUT_MS = 10_000L
    }
}

package com.music.bitchord.ui.tv.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.lyricsLookupKey

/**
 * Key describing a TV lyrics load request.
 *
 * Includes every lyric setting ([syncedLyrics], [lyricsSources],
 * [lyricsSourceOrder], [prioritizeSyllableSync]) alongside the track's identity
 * and playback state so changing "Prefer Word-Synced", reordering providers, or
 * toggling sources immediately reloads the playing track's lyrics on TV — just
 * as the phone's `MainActivity` does.
 */
internal data class TvLyricsLoadKey(
    val lookupKey: List<Any>,
    val durationMs: Long,
    val localUri: String?,
    val showVideo: Boolean,
)

internal fun tvLyricsLoadKey(
    song: Song,
    durationMs: Long,
    showVideo: Boolean,
    syncedLyrics: Boolean,
    lyricsSources: Set<LyricsSource>,
    lyricsSourceOrder: List<LyricsSource>,
    prioritizeSyllableSync: Boolean,
): TvLyricsLoadKey {
    val activeSources = if (syncedLyrics) lyricsSources else emptySet()
    val effectiveDurationMs = durationMs.takeIf { it > 0L } ?: song.durationMillis()
    return TvLyricsLoadKey(
        lookupKey = lyricsLookupKey(
            videoId = song.videoId,
            sources = activeSources,
            order = lyricsSourceOrder,
            prioritizeSyllableSync = prioritizeSyllableSync,
            isVideo = song.isVideo,
        ),
        durationMs = effectiveDurationMs,
        localUri = song.localUri,
        showVideo = showVideo,
    )
}

/**
 * Triggers [MainViewModel.loadLyrics] whenever the playing track or any lyric
 * setting (including [AppSettings.prioritizeSyllableSync]) changes while TV is
 * not showing a full-screen music video.
 */
@Composable
internal fun TvLyricsLoaderEffect(
    viewModel: MainViewModel,
    song: Song?,
    durationMs: Long,
    showVideo: Boolean,
) {
    val syncedLyrics by AppSettings.syncedLyrics.collectAsStateWithLifecycle()
    val lyricsSources by AppSettings.lyricsSources.collectAsStateWithLifecycle()
    val lyricsSourceOrder by AppSettings.lyricsSourceOrder.collectAsStateWithLifecycle()
    val prioritizeSyllableSync by AppSettings.prioritizeSyllableSync.collectAsStateWithLifecycle()

    val key = song?.let {
        tvLyricsLoadKey(
            song = it,
            durationMs = durationMs,
            showVideo = showVideo,
            syncedLyrics = syncedLyrics,
            lyricsSources = lyricsSources,
            lyricsSourceOrder = lyricsSourceOrder,
            prioritizeSyllableSync = prioritizeSyllableSync,
        )
    }

    LaunchedEffect(key) {
        val current = song ?: return@LaunchedEffect
        val activeKey = key ?: return@LaunchedEffect
        if (!activeKey.showVideo) {
            viewModel.loadLyrics(
                videoId = current.videoId,
                title = current.title,
                artist = current.artist,
                durationMs = activeKey.durationMs,
                album = current.albumName,
                localUri = current.localUri,
                isVideo = current.isVideo,
            )
        }
    }
}

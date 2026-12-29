package com.music.bitchord.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.playback.PlaybackPosition

/**
 * [LyricsPanel] for a screen in another module — the Android TV app's — that
 * only holds a [PlaybackPosition]: builds the lyric playhead from it, so the
 * internal playhead type never has to leave this module.
 */
@Composable
fun SyncedLyricsPanel(
    lines: List<LyricLine>,
    trackKey: String,
    position: PlaybackPosition,
    looking: Boolean,
    isPlaying: Boolean,
    onSeekToLine: (Long) -> Unit,
    /** See [LyricsPanel]'s own: the sung line held mid-panel, not at its top. */
    centerFocus: Boolean = false,
    /** Disables per-row RenderEffect blur (e.g. while TV motion artwork is active). */
    suppressBlur: Boolean = false,
    /** Skips offscreen FBO layers and feathered DstIn masks for low-RAM TV GPUs. */
    lightweightMode: Boolean = false,
    /** Uses Apple Music-style spotlight falloff and API 30 shadow-blur fallback for TV layouts. */
    spotlightFalloff: Boolean = false,
    /** Draw-phase 0..1 fraction indicating how much bottom controls overlap the lyrics panel. */
    bottomClearanceFraction: () -> Float = { 0f },
    modifier: Modifier = Modifier,
) {
    LyricsPanel(
        lines = lines,
        trackKey = trackKey,
        playhead = rememberLyricPlayhead(position),
        looking = looking,
        isPlaying = isPlaying,
        onSeekToLine = onSeekToLine,
        controlsOpen = true,
        onRevealControls = {},
        onHideControls = {},
        centerFocus = centerFocus,
        suppressBlur = suppressBlur,
        lightweightMode = lightweightMode,
        spotlightFalloff = spotlightFalloff,
        bottomClearanceFraction = bottomClearanceFraction,
        modifier = modifier,
    )
}

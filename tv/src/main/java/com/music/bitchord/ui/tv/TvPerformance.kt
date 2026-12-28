package com.music.bitchord.ui.tv

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf

@Immutable
data class TvPerformanceConfig(
    val isLowRam: Boolean = false,
    val reduceAnimation: Boolean = false,
    val reduceDynamicBlur: Boolean = false,
    val videoTier: TvVideoTier = TvVideoTier.HIGH,
) {
    val shadowsEnabled: Boolean get() = !reduceDynamicBlur
    val offscreenMasksEnabled: Boolean get() = !reduceDynamicBlur

    /** Weakest video hardware: player transitions and overlays go minimal. */
    val isLowTier: Boolean get() = videoTier == TvVideoTier.LOW

    /** Animations on the open/switch path are skipped only when the user enables Reduce Motion. */
    val minimalPlayerMotion: Boolean get() = reduceAnimation
}

val LocalTvPerformance = compositionLocalOf { TvPerformanceConfig() }
val LocalTvScreenVisible = compositionLocalOf { true }

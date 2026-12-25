package com.music.bitchord.ui.tv

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf

@Immutable
data class TvPerformanceConfig(
    val isLowRam: Boolean = false,
    val reduceAnimation: Boolean = false,
    val reduceDynamicBlur: Boolean = false,
) {
    val shadowsEnabled: Boolean get() = !isLowRam && !reduceDynamicBlur
    val offscreenMasksEnabled: Boolean get() = !isLowRam && !reduceDynamicBlur
}

val LocalTvPerformance = compositionLocalOf { TvPerformanceConfig() }
val LocalTvScreenVisible = compositionLocalOf { true }

package com.music.bitchord.ui.tv.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.bitchord.ui.tv.LocalTvPerformance
import com.music.bitchord.ui.tv.LocalTvScreenVisible
import kotlinx.coroutines.delay

/**
 * Animated mini 3-bar equalizer indicator that displays next to the active playing song title,
 * 1:1 matching Apple Music TV / BitChord player styling.
 */
@Composable
fun TvMiniEqualizer(
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    barColor: Color = Color.White,
    maxHeight: Dp = 10.dp,
    barWidth: Dp = 2.dp,
    barSpacing: Dp = 2.dp,
) {
    val perf = LocalTvPerformance.current
    val animate = isPlaying && LocalTvScreenVisible.current && !perf.reduceAnimation
    val lowPower = perf.isLowRam || perf.isLowTier

    // Single infinite transition on standard TVs; ~15 fps loop on low-RAM/low-tier TVs
    // so idle browse screens do not keep the GPU saturated at 60 Hz.
    val phase: State<Float>? = when {
        !animate -> null
        lowPower -> {
            val state = remember { mutableFloatStateOf(0f) }
            LaunchedEffect(animate) {
                val twoPi = (2.0 * Math.PI).toFloat()
                val step = twoPi * 66f / 900f
                while (true) {
                    delay(66L)
                    state.floatValue = (state.floatValue + step) % twoPi
                }
            }
            state
        }
        else -> {
            val transition = rememberInfiniteTransition(label = "miniEqTransition")
            transition.animateFloat(
                initialValue = 0f,
                targetValue = (2.0 * Math.PI).toFloat(),
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "phase",
            )
        }
    }

    val totalWidth = barWidth * 3 + barSpacing * 2

    Canvas(modifier = modifier.size(width = totalWidth, height = maxHeight)) {
        val bw = barWidth.toPx()
        val bs = barSpacing.toPx()
        val mh = size.height
        val cornerRadius = CornerRadius(1.5.dp.toPx())

        val b1: Float
        val b2: Float
        val b3: Float
        if (phase != null) {
            val p = phase.value
            b1 = 0.65f + 0.30f * kotlin.math.sin(p)
            b2 = 0.55f + 0.30f * kotlin.math.sin(p * 1.25f + 2.1f)
            b3 = 0.70f + 0.30f * kotlin.math.sin(p * 0.9f + 4.2f)
        } else if (isPlaying) {
            b1 = 0.55f; b2 = 0.85f; b3 = 0.65f
        } else {
            b1 = 0.40f; b2 = 0.70f; b3 = 0.40f
        }

        val h1 = mh * b1
        drawRoundRect(
            color = barColor,
            topLeft = Offset(0f, mh - h1),
            size = Size(bw, h1),
            cornerRadius = cornerRadius,
        )

        val h2 = mh * b2
        drawRoundRect(
            color = barColor,
            topLeft = Offset(bw + bs, mh - h2),
            size = Size(bw, h2),
            cornerRadius = cornerRadius,
        )

        val h3 = mh * b3
        drawRoundRect(
            color = barColor,
            topLeft = Offset((bw + bs) * 2f, mh - h3),
            size = Size(bw, h3),
            cornerRadius = cornerRadius,
        )
    }
}

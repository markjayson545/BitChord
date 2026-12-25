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
import androidx.compose.runtime.State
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
    val animate = isPlaying && LocalTvScreenVisible.current && !LocalTvPerformance.current.reduceAnimation

    val bar1: State<Float>
    val bar2: State<Float>
    val bar3: State<Float>
    if (animate) {
        val transition = rememberInfiniteTransition(label = "miniEqTransition")

        bar1 = transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 420, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "bar1",
        )

        bar2 = transition.animateFloat(
            initialValue = 0.85f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 350, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "bar2",
        )

        bar3 = transition.animateFloat(
            initialValue = 0.40f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 480, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "bar3",
        )
    } else {
        bar1 = rememberUpdatedState(if (isPlaying) 0.55f else 0.40f)
        bar2 = rememberUpdatedState(if (isPlaying) 0.85f else 0.70f)
        bar3 = rememberUpdatedState(if (isPlaying) 0.65f else 0.40f)
    }

    val totalWidth = barWidth * 3 + barSpacing * 2

    Canvas(modifier = modifier.size(width = totalWidth, height = maxHeight)) {
        val bw = barWidth.toPx()
        val bs = barSpacing.toPx()
        val mh = size.height
        val cornerRadius = CornerRadius(1.5.dp.toPx())

        val h1 = mh * bar1.value
        drawRoundRect(
            color = barColor,
            topLeft = Offset(0f, mh - h1),
            size = Size(bw, h1),
            cornerRadius = cornerRadius,
        )

        val h2 = mh * bar2.value
        drawRoundRect(
            color = barColor,
            topLeft = Offset(bw + bs, mh - h2),
            size = Size(bw, h2),
            cornerRadius = cornerRadius,
        )

        val h3 = mh * bar3.value
        drawRoundRect(
            color = barColor,
            topLeft = Offset((bw + bs) * 2f, mh - h3),
            size = Size(bw, h3),
            cornerRadius = cornerRadius,
        )
    }
}

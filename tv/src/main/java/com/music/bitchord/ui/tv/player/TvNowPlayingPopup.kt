package com.music.bitchord.ui.tv.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.YouTubeVideoCaptions
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.KaraokeStatus
import com.music.bitchord.ui.player.MusicVideoEngine
import com.music.bitchord.ui.tv.LocalTvPerformance
import com.music.bitchord.ui.tv.components.TvArtwork
import com.music.bitchord.ui.tv.components.TvMiniEqualizer
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Compact floating Now Playing + Live Synced Lyrics popup shown while browsing TV screens.
 *
 * Deliberately non-focusable for D-pad navigation ([focusProperties] `canFocus = false`) so it
 * never steals focus from shelves or grids, while still opening full-screen Now Playing on click.
 */
@Composable
fun TvNowPlayingPopup(
    viewModel: MainViewModel,
    playerState: PlayerState,
    onOpenNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val song = playerState.song ?: return
    val perf = LocalTvPerformance.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val lyrics by viewModel.lyrics.collectAsStateWithLifecycle()
    val syncedLyrics by AppSettings.syncedLyrics.collectAsStateWithLifecycle()
    val karaokeEnabled by AppSettings.karaokeEnabled.collectAsStateWithLifecycle()
    val karaokeMix by AppSettings.karaokeMix.collectAsStateWithLifecycle()
    val karaokeStatus by AppSettings.karaokeStatus.collectAsStateWithLifecycle()
    val unavailableVideoIds by MusicVideoEngine.unavailableVideoIds.collectAsStateWithLifecycle()

    val isPlaying = playerState.isPlaying
    val position = playerState.position
    val durationMs = playerState.durationMs

    val isVideoPlaying = song.isVideo &&
        MusicOnlyPlayback.showsPicture(song.videoId) &&
        song.videoId !in unavailableVideoIds
    var videoCaptions by remember(song.videoId) { mutableStateOf<List<LyricLine>?>(null) }

    LaunchedEffect(song.videoId, isVideoPlaying) {
        if (isVideoPlaying) {
            videoCaptions = YouTubeVideoCaptions.captions(song.videoId)
        }
    }

    // Keep lyrics fresh when audio tracks advance while the user is browsing.
    LaunchedEffect(song.videoId, song.isVideo, durationMs, isVideoPlaying) {
        if (!isVideoPlaying) {
            viewModel.loadLyrics(
                videoId = song.videoId,
                title = song.title,
                artist = song.artist,
                durationMs = durationMs.takeIf { it > 0L } ?: song.durationMillis(),
                album = song.albumName,
                isVideo = song.isVideo,
            )
        }
    }

    val tickIntervalMs = if (perf.isLowRam) 500L else 200L
    // Lifecycle-gated playhead clock that stops completely when paused or backgrounded.
    var livePosMs by remember(song.videoId, position.positionMs) {
        mutableLongStateOf(position.positionMs.coerceAtLeast(0L))
    }
    LaunchedEffect(isPlaying, position, durationMs, lifecycleOwner, tickIntervalMs) {
        if (!isPlaying || !position.advancing || position.sampledAtNanos == 0L) {
            livePosMs = position.positionMs.coerceAtLeast(0L)
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val carried = (System.nanoTime() - position.sampledAtNanos) / 1_000_000L
                val next = (position.positionMs + carried.coerceAtLeast(0L))
                    .let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
                livePosMs = next
                delay(tickIntervalMs)
            }
        }
    }

    val lyricLines = if (syncedLyrics && !isVideoPlaying) lyrics.orEmpty() else emptyList()
    val activeIdx by remember(lyricLines) {
        androidx.compose.runtime.derivedStateOf {
            if (lyricLines.isNotEmpty()) lyricLines.indexOfLast { it.timeMs <= livePosMs } else -1
        }
    }
    val currentText = when {
        isVideoPlaying -> if (syncedLyrics) activeVideoCaptionAt(videoCaptions.orEmpty(), livePosMs) else null
        lyricLines.isEmpty() -> null
        activeIdx < 0 -> lyricLines.firstOrNull { !it.isGap }?.text
        lyricLines[activeIdx].isGap -> "♪ ♪ ♪"
        else -> lyricLines[activeIdx].text
    }
    val nextText = if (!isVideoPlaying && lyricLines.isNotEmpty()) {
        val searchFrom = if (activeIdx < 0) 1 else activeIdx + 1
        var found: String? = null
        for (i in searchFrom until lyricLines.size) {
            val line = lyricLines[i]
            if (!line.isGap) {
                found = line.text
                break
            }
        }
        found
    } else {
        null
    }

    val shape = RoundedCornerShape(16.dp)

    Column(
        modifier = modifier
            .width(368.dp)
            .focusProperties { canFocus = false }
            .clip(shape)
            .background(Color(0xE6141418))
            .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
            .clickable(onClick = onOpenNowPlaying)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TvArtwork(
                url = song.thumbnailUrl,
                px = 160,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.size(44.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = TvType.CardTitle.copy(fontSize = 13.sp, fontWeight = FontWeight.W600),
                    color = TvGlass.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (song.artist.isNotBlank()) {
                    Text(
                        text = song.artist,
                        style = TvType.Caption.copy(fontSize = 11.sp),
                        color = TvGlass.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (karaokeEnabled) {
                val pct = (karaokeMix.vocals.coerceIn(0f, 1f) * 100f).roundToInt()
                val label = when (karaokeStatus) {
                    KaraokeStatus.Preparing -> "…"
                    KaraokeStatus.Failed -> "!"
                    else -> "$pct%"
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Mic,
                        contentDescription = null,
                        tint = TvGlass.TextPrimary,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = label,
                        style = TvType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.W600),
                        color = TvGlass.TextPrimary,
                    )
                }
            }
            TvMiniEqualizer(
                isPlaying = isPlaying,
                barColor = TvGlass.TextPrimary,
                maxHeight = 14.dp,
            )
        }

        Spacer(modifier = Modifier.height(9.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .drawBehind {
                    val progressFraction = if (durationMs > 0L) {
                        (livePosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val radius = CornerRadius(size.height / 2f)
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.18f),
                        size = size,
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.90f),
                        size = Size(size.width * progressFraction, size.height),
                        cornerRadius = radius,
                    )
                },
        )

        Spacer(modifier = Modifier.height(9.dp))

        if (!currentText.isNullOrBlank()) {
            if (perf.reduceAnimation) {
                Text(
                    text = currentText,
                    style = TvType.Body.copy(
                        fontSize = 15.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.W700,
                    ),
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                AnimatedContent(
                    targetState = currentText,
                    transitionSpec = {
                        (fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 4 }) togetherWith
                            (fadeOut(tween(150)) + slideOutVertically(tween(150)) { -it / 4 })
                    },
                    label = "popupLyricLine",
                ) { line ->
                    Text(
                        text = line,
                        style = TvType.Body.copy(
                            fontSize = 15.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.W700,
                        ),
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!nextText.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = nextText,
                    style = TvType.Caption.copy(fontSize = 12.sp, lineHeight = 15.sp),
                    color = Color.White.copy(alpha = 0.52f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Text(
                text = "Hold OK on a song to Play Next or Queue",
                style = TvType.Caption.copy(fontSize = 11.sp),
                color = TvGlass.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

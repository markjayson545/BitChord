package com.music.bitchord.ui.tv.player

import android.view.KeyEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OndemandVideo
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.media3.common.Player
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.canvas.CanvasSource
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.ic_dolby_atmos
import com.music.bitchord.sharedui.resources.ic_player_next
import com.music.bitchord.sharedui.resources.ic_player_pause
import com.music.bitchord.sharedui.resources.ic_player_play
import com.music.bitchord.sharedui.resources.ic_player_previous
import com.music.bitchord.ui.icons.BitChordIcons
import com.music.bitchord.data.settings.TvPlayerStyle
import com.music.bitchord.ui.player.AndroidMusicVideo
import com.music.bitchord.ui.player.ArtworkMeshBackdrop
import com.music.bitchord.ui.player.CanvasArtworkPlayer
import com.music.bitchord.ui.player.KaraokeStatus
import com.music.bitchord.ui.player.SyncedLyricsPanel
import com.music.bitchord.ui.player.rememberArtworkMesh
import com.music.bitchord.ui.tv.LocalTvPerformance
import com.music.bitchord.ui.tv.LocalTvScreenVisible
import com.music.bitchord.ui.tv.auth.TvQrCodeView
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvArtwork
import com.music.bitchord.ui.tv.components.TvButton
import com.music.bitchord.ui.tv.components.TvRow
import com.music.bitchord.ui.tv.components.TvLockup
import com.music.bitchord.ui.tv.components.tvClick
import com.music.bitchord.ui.tv.components.tvInitialFocus
import com.music.bitchord.ui.tv.components.tvLift
import com.music.bitchord.ui.tv.components.tvPlatter
import com.music.bitchord.ui.tv.guest.TvGuestBridge
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvThemeColors
import com.music.bitchord.ui.tv.theme.TvType
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.painterResource
import java.util.Locale
import kotlin.math.roundToInt

// ─────────────────────────────────────────────────────────────────────────────
// Backdrop
// ─────────────────────────────────────────────────────────────────────────────

/**
 * The artwork's colours, smeared into the phone's moving mesh, darkened a touch
 * so white type always reads over it — or plain black under [TvPlayerStyle.AMOLED].
 */
@Composable
fun TvPlayerBackground(
    artworkUrl: String?,
    style: TvPlayerStyle,
    modifier: Modifier = Modifier,
    isPlaying: Boolean = true,
    paused: Boolean = false,
) {
    val perf = LocalTvPerformance.current
    val screenVisible = LocalTvScreenVisible.current
    if (style == TvPlayerStyle.AMOLED) {
        Box(modifier = modifier.fillMaxSize().background(Color.Black))
        return
    }
    val mesh = rememberArtworkMesh(imageUrl = artworkUrl)
    // ArtworkMeshBackdrop uses a pre-blurred 32x32 texture (4 KB VRAM, zero live
    // RenderEffect blur). Keep motion active on TVs (throttled to 30 fps on
    // low-RAM/low-tier boxes, phase-locked to the lyric clock) and fold the
    // darker scrim directly into the backdrop pass.
    ArtworkMeshBackdrop(
        mesh = mesh,
        moving = !perf.reduceAnimation,
        paused = paused || !isPlaying || !screenVisible,
        targetFps = if (perf.isLowRam || perf.isLowTier) 24 else 60,
        darkenScrim = true,
        modifier = modifier.fillMaxSize(),
    )
}

// ─────────────────────────────────────────────────────────────────────────────
// Stage: artwork and lyrics
// ─────────────────────────────────────────────────────────────────────────────

/**
 * The cover, and the lyrics beside it when the song has them. Without lyrics the
 * cover sits centred and a little larger; it glides to the left as lyrics arrive.
 * The move is a single layer transform, so it costs no layout.
 */
@Composable
internal fun TvNowPlayingStage(
    song: Song,
    isPlaying: Boolean,
    position: PlaybackPosition,
    lyrics: List<LyricLine>,
    showLyrics: Boolean,
    lyricsLoading: Boolean,
    controlsVisible: Boolean,
    canvasPaused: Boolean = false,
    suppressCanvas: Boolean = false,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val perf = LocalTvPerformance.current
    // While the transport is up the lyrics fade out above it rather than run under it.
    val underControls by if (perf.reduceAnimation) {
        rememberUpdatedState(if (controlsVisible) 1f else 0f)
    } else {
        animateFloatAsState(if (controlsVisible) 1f else 0f, tween(320), label = "lyricsFade")
    }
    val canvasEnabled by AppSettings.animatedCanvas.collectAsStateWithLifecycle()
    val lyricsCanvasEnabled by TvSettings.tvLyricsCanvasEnabled.collectAsStateWithLifecycle()
    val disableSpotifyCanvas by AppSettings.disableSpotifyCanvas.collectAsStateWithLifecycle()
    val karaokeEnabled by AppSettings.karaokeEnabled.collectAsStateWithLifecycle()
    // TV karaoke runs remotely on the karaoke server, so animated canvas stays available.
    val allowCanvas = canvasEnabled && !perf.reduceAnimation && !suppressCanvas
    val showCanvas = allowCanvas && (!showLyrics || lyricsCanvasEnabled)
    var canvas by remember(song.videoId) { mutableStateOf<CanvasArtwork?>(null) }
    LaunchedEffect(song.videoId, allowCanvas, disableSpotifyCanvas) {
        canvas = null
        canvas = if (allowCanvas) CanvasRepository.canvasFor(song) else null
    }
    val side by if (perf.reduceAnimation) {
        rememberUpdatedState(if (showLyrics) 1f else 0f)
    } else {
        animateFloatAsState(if (showLyrics) 1f else 0f, tween(520), label = "artToSide")
    }
    val activeCanvas = if (showCanvas) {
        canvas?.takeIf { !disableSpotifyCanvas || it.source != CanvasSource.SPOTIFY }
    } else null
    val canvasActive = activeCanvas != null
    val isSliding = side > 0.001f && side < 0.999f
    var canvasCover by remember(song.videoId, activeCanvas?.url) { mutableFloatStateOf(0f) }

    val configuration = LocalConfiguration.current
    val uiScale by TvSettings.tvUiScale.collectAsStateWithLifecycle()
    val safeScale = uiScale.coerceAtLeast(0.5f)
    val maxWidth = (configuration.screenWidthDp / safeScale).dp
    val maxHeight = (configuration.screenHeightDp / safeScale).dp

    Box(modifier = modifier.fillMaxSize()) {
        val centredSize = (maxHeight * 0.62f).coerceAtMost(320.dp)
        val sideSize = (maxHeight * 0.54f).coerceAtMost(272.dp)
        val sideStart = 51.dp
        val lift = 21.dp
        val centredX = (maxWidth - centredSize) / 2
        val centredY = (maxHeight - centredSize) / 2 - lift
        val sideY = (maxHeight - sideSize) / 2 - lift
        val shape = RoundedCornerShape(11.dp)

        // Separate the drop-shadow caster from the TextureView RenderNode so
        // HWUI never recomputes a 29dp shadow on every decoded video frame.
        if (perf.shadowsEnabled) {
            Box(
                modifier = Modifier
                    .offset(x = centredX, y = centredY)
                    .size(centredSize)
                    .graphicsLayer {
                        val scale = lerp(1f, sideSize / centredSize, side)
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = scale
                        scaleY = scale
                        translationX = lerp(0f, (sideStart - centredX).toPx(), side)
                        translationY = lerp(0f, (sideY - centredY).toPx(), side)
                        shadowElevation = 29.dp.toPx()
                        this.shape = shape
                        clip = false
                    }
                    .background(Color(0xFF0A0A0C), shape),
            )
        }

        Box(
            modifier = Modifier
                .offset(x = centredX, y = centredY)
                .size(centredSize)
                .graphicsLayer {
                    val scale = lerp(1f, sideSize / centredSize, side)
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = scale
                    scaleY = scale
                    translationX = lerp(0f, (sideStart - centredX).toPx(), side)
                    translationY = lerp(0f, (sideY - centredY).toPx(), side)
                    shadowElevation = 0f
                    this.shape = shape
                    clip = true
                },
        ) {
            if (!canvasActive || canvasCover < 0.999f) {
                TvArtwork(
                    url = song.thumbnailUrl,
                    px = if (perf.isLowRam) 512 else 720,
                    shape = RectangleShape,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (activeCanvas != null) {
                CanvasArtworkPlayer(
                    canvas = activeCanvas,
                    isPlaying = isPlaying,
                    frameCapturePx = 0,
                    nowPlaying = true,
                    pausedForTransition = !isPlaying || canvasPaused || isSliding,
                    resumeDelayMs = 120L,
                    onCoverChanged = { canvasCover = it },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // With the transport away, the song is named under the cover: the title and
        // artist the transport carries, riding the same glide to the side.
        val captionShown by if (perf.reduceAnimation) {
            rememberUpdatedState(if (controlsVisible) 0f else 1f)
        } else {
            animateFloatAsState(if (controlsVisible) 0f else 1f, tween(320), label = "captionFade")
        }
        if (captionShown > 0f) {
            val captionGap = 14.dp
            val sideCaptionY = sideY + sideSize + captionGap
            Column(
                modifier = Modifier
                    .offset(x = centredX, y = centredY + centredSize + captionGap)
                    .width(centredSize)
                    .graphicsLayer {
                        val scale = lerp(1f, sideSize / centredSize, side)
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = scale
                        scaleY = scale
                        translationX = lerp(0f, (sideStart - centredX).toPx(), side)
                        translationY = lerp(0f, (sideCaptionY - (centredY + centredSize + captionGap)).toPx(), side)
                        alpha = captionShown
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = song.title,
                    style = TvType.Title.copy(fontSize = 19.sp, lineHeight = 24.sp),
                    color = TvGlass.TextPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (song.artist.isNotBlank()) {
                    Text(
                        text = song.artist,
                        style = TvType.Body.copy(fontWeight = FontWeight.W400, fontSize = 14.sp),
                        color = TvGlass.TextSecondary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (showLyrics || side > 0f) {
            val useOffscreenMask = perf.offscreenMasksEnabled && !perf.isLowRam && !karaokeEnabled && !canvasActive && underControls > 0f
            Box(
                modifier = Modifier
                    .padding(start = sideStart + sideSize + 51.dp, end = 38.dp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        alpha = side
                        // Offscreen only while the mask is in use; otherwise the
                        // lyrics draw straight to the screen as usual.
                        compositingStrategy = if (useOffscreenMask) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                    }
                    .drawWithCache {
                        val maskBrush = if (useOffscreenMask) {
                            Brush.verticalGradient(
                                0f to Color.Black,
                                0.56f to Color.Black,
                                0.74f to Color.Black.copy(alpha = 1f - underControls),
                                1f to Color.Black.copy(alpha = 1f - underControls),
                            )
                        } else {
                            null
                        }
                        onDrawWithContent {
                            drawContent()
                            if (maskBrush != null) {
                                drawRect(
                                    brush = maskBrush,
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        }
                    },
            ) {
                // The shared panel's type is sized for a phone held at arm's
                // length. Shrink only the glyphs: density stays whole, so its
                // dp geometry still lands on pixels.
                val density = LocalDensity.current
                val lyricDensity = remember(density) {
                    Density(density = density.density, fontScale = density.fontScale * LYRIC_FONT_SCALE)
                }
                CompositionLocalProvider(LocalDensity provides lyricDensity) {
                    SyncedLyricsPanel(
                        lines = lyrics,
                        trackKey = song.videoId,
                        position = position,
                        looking = lyricsLoading,
                        isPlaying = isPlaying,
                        onSeekToLine = onSeek,
                        centerFocus = true,
                        suppressBlur = perf.reduceDynamicBlur,
                        lightweightMode = perf.isLowRam || perf.isLowTier,
                        spotlightFalloff = true,
                        bottomClearanceFraction = { if (useOffscreenMask) 0f else underControls },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Full-screen video stage & subtitle lyrics overlay
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Full-screen edge-to-edge music video playback for Android TV.
 * Always letterboxes cleanly to the full TV screen (never windowed), showing a
 * spinner on pure black until the first video frame lands.
 */
@Composable
internal fun TvFullscreenVideoStage(
    videoId: String,
    artworkUrl: String?,
    rendered: Boolean,
    onRenderedChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    loadingLabel: String = "Loading video…",
    delayLoadingPill: Boolean = true,
) {
    val perf = LocalTvPerformance.current
    var showPill by remember(videoId, rendered, delayLoadingPill) {
        mutableStateOf(!delayLoadingPill)
    }
    LaunchedEffect(videoId, rendered, delayLoadingPill) {
        if (!rendered && delayLoadingPill) {
            delay(300L)
            showPill = true
        }
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        // Hardware overlay SurfaceView: zero GPU copy per decoded frame on TV.
        AndroidMusicVideo(
            videoId = videoId,
            fit = true,
            useSurfaceView = true,
            instantReveal = perf.minimalPlayerMotion,
            onRenderedChanged = onRenderedChanged,
            modifier = Modifier.fillMaxSize(),
        )
        // Poster sits above the SurfaceView only until the first frame lands,
        // matching the warm cover cache size to avoid a cold 1280px decode.
        if (!rendered) {
            if (artworkUrl != null) {
                TvArtwork(
                    url = artworkUrl,
                    px = if (perf.isLowRam) 512 else 720,
                    shape = RectangleShape,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f)),
            )
            if (showPill) {
                TvLoadingPill(label = loadingLabel)
            }
        }
    }
}

/** Centered dark-glass spinner + status label used during Music ↔ Video switches and video load. */
@Composable
internal fun TvLoadingPill(
    label: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.72f))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(999.dp))
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TvActivityIndicator(
            size = 22.dp,
            color = Color.White,
            animateWhenReducedMotion = true,
        )
        Text(
            text = label,
            style = TvType.Callout.copy(fontWeight = FontWeight.W600),
            color = TvGlass.TextPrimary,
            maxLines = 1,
        )
    }
}

/**
 * Returns the caption text active at [positionMs], or null when no cue has
 * started yet, the cue is an instrumental gap, or its [LyricLine.sungUntilMs]
 * end time has passed (e.g. silent scenes or dialogue breaks in a music video).
 */
internal fun activeVideoCaptionAt(lines: List<LyricLine>, positionMs: Long): String? {
    if (lines.isEmpty()) return null
    val active = lines.lastOrNull { it.timeMs <= positionMs } ?: return null
    if (active.isGap || active.text.isBlank()) return null
    val endMs = active.sungUntilMs
    if (endMs != null && positionMs > endMs) return null
    return active.text
}

/**
 * Computes the extrapolated playhead position for video captions, clamping the carried
 * delta to [MAX_CAPTION_CARRY_MS] (matching [livePosition]) and returning null while a
 * seek/swap discontinuity is still awaiting its post-seek reading so pre-swap timestamps
 * never flash wrong cues across a track swap.
 */
internal fun resolvedCaptionPositionMs(
    positionMs: Long,
    sampledAtNanos: Long,
    nowNanos: Long,
    durationMs: Long,
    isPlaying: Boolean,
    advancing: Boolean,
    seeks: Int,
    sampledSeeks: Int,
): Long? {
    if (sampledSeeks != seeks) return null
    val base = positionMs.coerceAtLeast(0L)
    val carried = if (isPlaying && advancing && sampledAtNanos != 0L) {
        ((nowNanos - sampledAtNanos) / 1_000_000L).coerceIn(0L, MAX_CAPTION_CARRY_MS)
    } else {
        0L
    }
    val extrapolated = base + carried
    return if (durationMs > 0L) extrapolated.coerceAtMost(durationMs) else extrapolated
}

private const val MAX_CAPTION_CARRY_MS = 1_500L

/**
 * Subtitle-style YouTube video captions overlay rendered at the bottom of a
 * full-screen music video. Lifts cleanly above [TvTransport] while controls are
 * visible and hides during silent scenes, intros, and outros.
 */
@Composable
internal fun TvVideoSubtitleLyrics(
    trackKey: String,
    lyrics: List<LyricLine>,
    position: PlaybackPosition,
    durationMs: Long,
    isPlaying: Boolean,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    if (lyrics.isEmpty()) return
    val perf = LocalTvPerformance.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Only write Compose state when the active caption text actually changes,
    // avoiding ~6Hz recompositions over the fullscreen video SurfaceView.
    var currentText by remember(trackKey, lyrics) {
        val initialPos = resolvedCaptionPositionMs(
            positionMs = position.positionMs,
            sampledAtNanos = position.sampledAtNanos,
            nowNanos = System.nanoTime(),
            durationMs = durationMs,
            isPlaying = false,
            advancing = position.advancing,
            seeks = position.seeks,
            sampledSeeks = position.sampledSeeks,
        )
        mutableStateOf(initialPos?.let { activeVideoCaptionAt(lyrics, it) })
    }
    LaunchedEffect(trackKey, lyrics, isPlaying, position, durationMs, lifecycleOwner) {
        // Wait for any in-flight seek/swap discontinuity to publish its new position sample
        // before showing a cue for the new trackKey.
        var settledPos = resolvedCaptionPositionMs(
            positionMs = position.positionMs,
            sampledAtNanos = position.sampledAtNanos,
            nowNanos = System.nanoTime(),
            durationMs = durationMs,
            isPlaying = isPlaying,
            advancing = position.advancing,
            seeks = position.seeks,
            sampledSeeks = position.sampledSeeks,
        )
        if (settledPos == null) {
            repeat(20) {
                delay(50L)
                settledPos = resolvedCaptionPositionMs(
                    positionMs = position.positionMs,
                    sampledAtNanos = position.sampledAtNanos,
                    nowNanos = System.nanoTime(),
                    durationMs = durationMs,
                    isPlaying = isPlaying,
                    advancing = position.advancing,
                    seeks = position.seeks,
                    sampledSeeks = position.sampledSeeks,
                )
                if (settledPos != null) return@repeat
            }
        }
        settledPos?.let { posMs ->
            val initial = activeVideoCaptionAt(lyrics, posMs)
            if (currentText != initial) currentText = initial
        }
        if (!isPlaying || !position.advancing || position.sampledAtNanos == 0L) {
            return@LaunchedEffect
        }
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val posMs = resolvedCaptionPositionMs(
                    positionMs = position.positionMs,
                    sampledAtNanos = position.sampledAtNanos,
                    nowNanos = System.nanoTime(),
                    durationMs = durationMs,
                    isPlaying = true,
                    advancing = position.advancing,
                    seeks = position.seeks,
                    sampledSeeks = position.sampledSeeks,
                )
                if (posMs != null) {
                    val next = activeVideoCaptionAt(lyrics, posMs)
                    if (next != currentText) currentText = next
                }
                delay(200L)
            }
        }
    }

    val bottomPadding by if (perf.reduceAnimation) {
        rememberUpdatedState(if (controlsVisible) 188.dp else 44.dp)
    } else {
        animateDpAsState(
            targetValue = if (controlsVisible) 188.dp else 44.dp,
            animationSpec = tween(260),
            label = "subtitleBottomPad",
        )
    }

    AnimatedVisibility(
        visible = currentText != null,
        enter = if (perf.reduceAnimation) androidx.compose.animation.EnterTransition.None else fadeIn(tween(180)),
        exit = if (perf.reduceAnimation) androidx.compose.animation.ExitTransition.None else fadeOut(tween(220)),
        modifier = modifier
            .padding(horizontal = 48.dp)
            .padding(bottom = bottomPadding),
    ) {
        val textToShow = currentText ?: return@AnimatedVisibility
        Column(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black.copy(alpha = 0.64f))
                .padding(horizontal = 24.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (perf.reduceAnimation) {
                Text(
                    text = textToShow,
                    style = TvType.Title.copy(
                        fontSize = 23.sp,
                        lineHeight = 29.sp,
                        fontWeight = FontWeight.W700,
                    ),
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                AnimatedContent(
                    targetState = textToShow,
                    transitionSpec = {
                        (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 5 }) togetherWith
                            (fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 5 })
                    },
                    label = "videoSubtitleLine",
                ) { line ->
                    Text(
                        text = line,
                        style = TvType.Title.copy(
                            fontSize = 23.sp,
                            lineHeight = 29.sp,
                            fontWeight = FontWeight.W700,
                        ),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Transport
// ─────────────────────────────────────────────────────────────────────────────

private const val LYRIC_FONT_SCALE = 0.8f

private val TransportScrim = Brush.verticalGradient(
    0f to Color.Transparent,
    0.35f to Color.Black.copy(alpha = 0.44f),
    1f to Color.Black.copy(alpha = 0.78f),
)

/**
 * The transport: what's playing and its quality on the left, a decluttered row
 * of primary actions on the right (with a subtle label for the focused button),
 * and the scrubber beneath both. Up Next opens beneath the scrubber.
 */
@Composable
internal fun TvTransport(
    song: Song,
    isPlaying: Boolean,
    isLoading: Boolean,
    position: PlaybackPosition,
    durationMs: Long,
    scrubTarget: Long?,
    isLiked: Boolean,
    lyricsAvailable: Boolean,
    lyricsOn: Boolean,
    isVideoMode: Boolean = false,
    switchingVersion: Boolean = false,
    missingVersion: Boolean = false,
    onToggleVersion: (() -> Unit)? = null,
    onVersionFocus: (() -> Unit)? = null,
    qualityBadge: String? = null,
    karaokeAvailable: Boolean = false,
    karaokeOn: Boolean = false,
    vocalLevel: Float = 0.2f,
    karaokeStatus: KaraokeStatus = KaraokeStatus.Off,
    remoteProgress: Float? = null,
    remoteError: String? = null,
    upNextOpen: Boolean,
    scrubberFocus: FocusRequester,
    karaokeButtonFocus: FocusRequester? = null,
    vocalSliderFocus: FocusRequester? = null,
    onScrub: (Long) -> Unit,
    onSelectOnScrubber: () -> Unit,
    onOpenUpNext: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleKaraoke: () -> Unit = {},
    onToggleUpNext: () -> Unit,
    onMore: () -> Unit,
    upNext: @Composable () -> Unit,
) {
    val showStats by AppSettings.showNerdStats.collectAsStateWithLifecycle()
    val connectPeers by LanConnect.peers.collectAsStateWithLifecycle()
    val connectSpeakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()
    val sideSliderActive = karaokeAvailable && karaokeOn && !upNextOpen && vocalSliderFocus != null
    var focusedActionLabel by remember { mutableStateOf<String?>(null) }
    val setFocusedLabel: (String, Boolean) -> Unit = { label, focused ->
        if (focused) {
            focusedActionLabel = label
        } else if (focusedActionLabel == label) {
            focusedActionLabel = null
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind { drawRect(TransportScrim) }
            .padding(
                start = 45.dp,
                end = 45.dp,
                top = 77.dp,
                bottom = 24.dp,
            ),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = TvType.Title.copy(fontSize = 19.sp, lineHeight = 24.sp),
                    color = TvGlass.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOf(song.artist, song.albumName.orEmpty()).filter { it.isNotBlank() }.joinToString(" — "),
                    style = TvType.Body.copy(fontWeight = FontWeight.W400, fontSize = 14.sp),
                    color = TvGlass.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvQualityLine(showStats = showStats)
                    if (isVideoMode && !qualityBadge.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.White.copy(alpha = 0.16f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = qualityBadge,
                                style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
                                color = TvGlass.TextPrimary.copy(alpha = 0.85f),
                                maxLines = 1,
                            )
                        }
                    }
                    if (connectPeers.isNotEmpty()) {
                        val speaker = connectSpeakerPeer?.let { id -> connectPeers.firstOrNull { it.id == id } }
                        val firstPeer = speaker ?: connectPeers.first()
                        val peerIcon = when (firstPeer.form) {
                            "desktop" -> Icons.Rounded.Computer
                            "phone", "tablet" -> Icons.Rounded.PhoneAndroid
                            else -> Icons.Rounded.Laptop
                        }
                        val label = buildString {
                            append(if (speaker != null) "Playing on · " else "Connected · ")
                            append(firstPeer.name)
                            if (speaker == null && connectPeers.size > 1) append(" +${connectPeers.size - 1}")
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color.White.copy(alpha = 0.14f))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = peerIcon,
                                contentDescription = null,
                                tint = TvGlass.TextPrimary.copy(alpha = 0.9f),
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = label,
                                style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
                                color = TvGlass.TextPrimary.copy(alpha = 0.9f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(modifier = Modifier.height(16.dp), contentAlignment = Alignment.CenterEnd) {
                    val label = focusedActionLabel
                    if (!label.isNullOrBlank()) {
                        Text(
                            text = label,
                            style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
                            color = TvGlass.TextPrimary.copy(alpha = 0.82f),
                            maxLines = 1,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = if (sideSliderActive) {
                        Modifier.focusProperties {
                            up = vocalSliderFocus
                        }
                    } else {
                        Modifier
                    },
                ) {
                    val favLabel = if (isLiked) "Unfavorite" else "Favorite"
                    TvTransportButton(
                        icon = if (isLiked) BitChordIcons.StarFilled else BitChordIcons.Star,
                        contentDescription = favLabel,
                        onClick = onToggleLike,
                        onFocusChanged = { setFocusedLabel(favLabel, it) },
                    )
                    val lyricsLabel = if (isVideoMode) "Captions" else "Lyrics"
                    TvTransportButton(
                        icon = BitChordIcons.LyricsQuote,
                        contentDescription = lyricsLabel,
                        active = lyricsOn,
                        enabled = lyricsAvailable,
                        onClick = onToggleLyrics,
                        onFocusChanged = { setFocusedLabel(lyricsLabel, it) },
                    )
                    if (onToggleVersion != null) {
                        val versionLabel = when {
                            missingVersion && isVideoMode -> "No Audio Version"
                            missingVersion -> "No Video Version"
                            switchingVersion && isVideoMode -> "Switching to Music…"
                            switchingVersion -> "Switching to Video…"
                            isVideoMode -> "Switch to Music"
                            else -> "Switch to Video"
                        }
                        TvVersionModePill(
                            isVideoMode = isVideoMode,
                            switching = switchingVersion,
                            enabled = !missingVersion && !switchingVersion,
                            contentDescription = versionLabel,
                            onClick = onToggleVersion,
                            onFocusChanged = { focused ->
                                setFocusedLabel(versionLabel, focused)
                                // Focus is intent on TV: warm the other version now,
                                // a beat before Select actually asks for it.
                                if (focused && !missingVersion && !switchingVersion) {
                                    onVersionFocus?.invoke()
                                }
                            },
                        )
                    }
                    if (karaokeAvailable) {
                        val karaokeLabel = if (karaokeOn) "Karaoke Off" else "Karaoke On"
                        TvTransportButton(
                            icon = Icons.Rounded.Mic,
                            contentDescription = karaokeLabel,
                            active = karaokeOn,
                            onClick = onToggleKaraoke,
                            onFocusChanged = { setFocusedLabel(karaokeLabel, it) },
                            modifier = if (karaokeButtonFocus != null) {
                                Modifier.focusRequester(karaokeButtonFocus)
                            } else {
                                Modifier
                            },
                        )
                    }
                    TvTransportButton(
                        icon = BitChordIcons.Queue,
                        contentDescription = "Up Next",
                        active = upNextOpen,
                        onClick = onToggleUpNext,
                        onFocusChanged = { setFocusedLabel("Up Next", it) },
                    )
                    TvTransportButton(
                        icon = Icons.Rounded.MoreHoriz,
                        contentDescription = "More",
                        onClick = onMore,
                        onFocusChanged = { setFocusedLabel("More", it) },
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        TvScrubber(
            position = position,
            durationMs = durationMs,
            isPlaying = isPlaying,
            isLoading = isLoading,
            scrubTarget = scrubTarget,
            focusRequester = scrubberFocus,
            onScrub = onScrub,
            onSelect = onSelectOnScrubber,
            onDown = onOpenUpNext,
        )
        if (LocalTvPerformance.current.reduceAnimation) {
            if (upNextOpen) {
                Column {
                    Spacer(modifier = Modifier.height(18.dp))
                    upNext()
                }
            }
        } else {
            AnimatedVisibility(
                visible = upNextOpen,
                enter = expandVertically(tween(300)) + fadeIn(tween(240)),
                exit = shrinkVertically(tween(260)) + fadeOut(tween(180)),
            ) {
                Column {
                    Spacer(modifier = Modifier.height(18.dp))
                    upNext()
                }
            }
        }
    }
}

internal fun tvKaraokeStatusText(
    status: KaraokeStatus,
    remoteProgress: Float? = null,
    remoteError: String? = null,
): String? = when (status) {
    KaraokeStatus.Preparing -> {
        if (remoteProgress != null && remoteProgress > 0f) {
            "Preparing vocals… ${(remoteProgress * 100f).toInt()}%"
        } else {
            "Preparing vocals…"
        }
    }
    KaraokeStatus.Failed -> remoteError ?: "Karaoke server offline"
    KaraokeStatus.NotOnThisOutput -> "Bypassed on bit-perfect output"
    else -> null
}

/**
 * Floating top-right horizontal dark-glass vocal control pill.
 * Overlaid above the stage so the lyrics column never squeezes or reflows.
 * D-pad Left/Right adjust in 10% steps; Select mutes/restores; Down/Back returns focus.
 */
@Composable
internal fun TvVocalOverlayPill(
    vocalLevel: Float,
    focusRequester: FocusRequester,
    onAdjustVocals: (Float) -> Unit,
    onToggleMuteVocals: () -> Unit,
    onReturnFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val perf = LocalTvPerformance.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val clamped = vocalLevel.coerceIn(0f, 1f)
    val percent = (clamped * 100f).roundToInt()
    val muted = percent == 0
    val targetTrackHeight = if (focused) 6.dp else 4.dp
    val targetPillBg = if (focused) Color(0xF022222A) else Color(0xD9141418)
    val targetBorder = if (focused) Color.White.copy(alpha = 0.78f) else Color.White.copy(alpha = 0.16f)
    val targetDiscBg = when {
        muted && focused -> Color(0xFFFA2D48).copy(alpha = 0.28f)
        muted -> Color(0xFFFA2D48).copy(alpha = 0.14f)
        focused -> Color.White.copy(alpha = 0.28f)
        else -> Color.White.copy(alpha = 0.18f)
    }
    val animatedLevel by if (perf.reduceAnimation) {
        rememberUpdatedState(clamped)
    } else {
        animateFloatAsState(
            targetValue = clamped,
            animationSpec = spring(stiffness = 420f, dampingRatio = 0.82f),
            label = "tvOverlayVocalLevel",
        )
    }
    val trackHeightDp by if (perf.reduceAnimation) {
        rememberUpdatedState(targetTrackHeight)
    } else {
        animateDpAsState(
            targetValue = targetTrackHeight,
            animationSpec = tween(160),
            label = "tvOverlayVocalHeight",
        )
    }
    val pillBg by if (perf.reduceAnimation) {
        rememberUpdatedState(targetPillBg)
    } else {
        androidx.compose.animation.animateColorAsState(
            targetValue = targetPillBg,
            animationSpec = tween(160),
            label = "tvOverlayVocalBg",
        )
    }
    val borderColor by if (perf.reduceAnimation) {
        rememberUpdatedState(targetBorder)
    } else {
        androidx.compose.animation.animateColorAsState(
            targetValue = targetBorder,
            animationSpec = tween(160),
            label = "tvOverlayVocalBorder",
        )
    }
    val discBg by if (perf.reduceAnimation) {
        rememberUpdatedState(targetDiscBg)
    } else {
        androidx.compose.animation.animateColorAsState(
            targetValue = targetDiscBg,
            animationSpec = tween(160),
            label = "tvOverlayVocalDisc",
        )
    }
    val shape = RoundedCornerShape(999.dp)

    Row(
        modifier = modifier
            .focusRequester(focusRequester)
            .tvLift(interaction, shape, focusedScale = 1.04f, elevation = 12.dp)
            .background(pillBg, shape)
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = borderColor,
                shape = shape,
            )
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { onAdjustVocals(-0.1f); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { onAdjustVocals(0.1f); true }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK -> { onReturnFocus(); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        onToggleMuteVocals(); true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = interaction)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(discBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                contentDescription = if (muted) "Vocals muted" else "Vocal level $percent percent",
                tint = if (muted) Color(0xFFFA2D48) else Color.White,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = "Vocals",
            style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
            color = if (focused) Color.White else TvGlass.TextSecondary,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .width(136.dp)
                .height(18.dp)
                .drawWithCache {
                    val startX = 6.dp.toPx()
                    val usableWidth = (size.width - 12.dp.toPx()).coerceAtLeast(1f)
                    val activeBrush = Brush.horizontalGradient(
                        colors = listOf(Color.White.copy(alpha = 0.88f), Color.White),
                        startX = startX,
                        endX = startX + usableWidth,
                    )
                    onDrawBehind {
                        val trackHeight = trackHeightDp.toPx()
                        val trackTop = (size.height - trackHeight) / 2f
                        val radius = CornerRadius(trackHeight / 2f)
                        val thumbRadius = if (focused) 6.5.dp.toPx() else 4.5.dp.toPx()
                        val fillWidth = (usableWidth * animatedLevel).coerceIn(0f, usableWidth)
                        val thumbCx = startX + fillWidth
                        val cy = size.height / 2f

                        drawRoundRect(
                            color = Color.White.copy(alpha = if (focused) 0.28f else 0.18f),
                            topLeft = Offset(startX, trackTop),
                            size = Size(usableWidth, trackHeight),
                            cornerRadius = radius,
                        )
                        if (fillWidth > 0.5f) {
                            drawRoundRect(
                                brush = activeBrush,
                                topLeft = Offset(startX, trackTop),
                                size = Size(fillWidth, trackHeight),
                                cornerRadius = radius,
                            )
                        }
                        if (focused) {
                            drawCircle(
                                color = Color.White.copy(alpha = 0.24f),
                                radius = thumbRadius + 4.dp.toPx(),
                                center = Offset(thumbCx, cy),
                            )
                        }
                        drawCircle(
                            color = Color.White,
                            radius = thumbRadius,
                            center = Offset(thumbCx, cy),
                        )
                    }
                },
        )
        Text(
            text = "$percent%",
            style = TvType.Caption.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.W700,
                fontFeatureSettings = "tnum",
            ),
            color = if (focused) Color.White else Color.White.copy(alpha = 0.82f),
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.widthIn(min = 32.dp),
        )
    }
}

/** Non-modal floating Guest Karaoke QR card overlaid at top-right on Now Playing. */
@Composable
internal fun TvGuestQrOverlay(modifier: Modifier = Modifier) {
    val savedUrl by TvSettings.guestWebUrl.collectAsStateWithLifecycle()
    val karaokeUrl by TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val connected by TvGuestBridge.connected.collectAsStateWithLifecycle()
    val guestCount by TvGuestBridge.guestCount.collectAsStateWithLifecycle()
    val qrUrl by TvGuestBridge.qrUrl.collectAsStateWithLifecycle()

    val effectiveUrl = remember(savedUrl, karaokeUrl) {
        savedUrl.ifBlank { TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeUrl) }
    }
    val displayQrUrl = remember(effectiveUrl, qrUrl) {
        TvGuestBridge.resolveQrUrl(effectiveUrl, qrUrl)
    }
    if (displayQrUrl.isBlank()) return

    val statusDotColor = if (connected) Color(0xFF34D399) else Color(0xFFFBBF24)
    val statusText = when {
        connected && guestCount > 0 -> "$guestCount singing"
        connected -> "Ready"
        else -> "Connecting…"
    }

    Column(
        modifier = modifier
            .width(152.dp)
            .focusProperties { canFocus = false }
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xE0141418))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(118.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White)
                .padding(7.dp),
            contentAlignment = Alignment.Center,
        ) {
            TvQrCodeView(content = displayQrUrl, size = 104.dp)
        }
        Text(
            text = "Scan to Queue",
            style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W700),
            color = Color.White,
            maxLines = 1,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(statusDotColor),
            )
            Text(
                text = statusText,
                style = TvType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.W600),
                color = TvGlass.TextSecondary,
                maxLines = 1,
            )
        }
    }
}

/**
 * Compact Music | Video segmented mode pill on the transport bar.
 * Shows the active mode at a glance while keeping a single D-pad focus stop
 * that toggles directly on Select.
 */
@Composable
private fun TvVersionModePill(
    isVideoMode: Boolean,
    switching: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    onFocusChanged: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    if (onFocusChanged != null) {
        LaunchedEffect(focused) { onFocusChanged(focused) }
    }
    val pillShape = RoundedCornerShape(999.dp)
    val activeChipColor = if (focused) Color.Black.copy(alpha = 0.14f) else TvGlass.FillSelected
    val activeTint = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary
    val inactiveTint = if (focused) TvGlass.OnPlatter.copy(alpha = 0.45f) else TvGlass.TextSecondary

    Row(
        modifier = modifier
            .height(37.dp)
            .graphicsLayer { alpha = if (enabled || switching) 1f else 0.4f }
            .tvLift(interaction, pillShape, focusedScale = 1.08f, elevation = 10.dp)
            .tvPlatter(interaction, resting = TvGlass.Fill)
            .tvClick(interaction, enabled = enabled && !switching, onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val musicActive = !isVideoMode
        val videoActive = isVideoMode
        Box(
            modifier = Modifier
                .size(29.dp)
                .clip(CircleShape)
                .background(if (musicActive) activeChipColor else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            if (switching && isVideoMode) {
                TvActivityIndicator(
                    size = 14.dp,
                    color = activeTint,
                    animateWhenReducedMotion = true,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.MusicNote,
                    contentDescription = if (musicActive) contentDescription else null,
                    tint = if (musicActive) activeTint else inactiveTint,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(29.dp)
                .clip(CircleShape)
                .background(if (videoActive) activeChipColor else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            if (switching && !isVideoMode) {
                TvActivityIndicator(
                    size = 14.dp,
                    color = activeTint,
                    animateWhenReducedMotion = true,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.OndemandVideo,
                    contentDescription = if (videoActive) contentDescription else null,
                    tint = if (videoActive) activeTint else inactiveTint,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** A round glyph button on the transport; [active] keeps it lit while focus is elsewhere. */
@Composable
private fun TvTransportButton(
    icon: ImageVector?,
    contentDescription: String,
    onClick: () -> Unit,
    active: Boolean = false,
    enabled: Boolean = true,
    loading: Boolean = false,
    size: androidx.compose.ui.unit.Dp = 37.dp,
    badge: String? = null,
    onFocusChanged: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    if (onFocusChanged != null) {
        LaunchedEffect(focused) { onFocusChanged(focused) }
    }
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer { alpha = if (enabled || loading) 1f else 0.4f }
            .tvLift(interaction, CircleShape, focusedScale = 1.1f, elevation = 10.dp)
            .tvPlatter(interaction, resting = if (active) TvGlass.FillSelected else TvGlass.Fill)
            .tvClick(interaction, enabled = enabled && !loading, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            TvActivityIndicator(
                size = size * 0.44f,
                color = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
                animateWhenReducedMotion = true,
            )
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
                modifier = Modifier.size(size * 0.46f),
            )
        } else if (badge != null) {
            Text(
                text = badge,
                style = TvType.Caption.copy(
                    fontSize = if (badge.length > 2) 9.sp else 12.sp,
                    fontWeight = FontWeight.W700,
                ),
                color = if (focused) TvGlass.OnPlatter else TvGlass.TextPrimary,
                maxLines = 1,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Scrubber
// ─────────────────────────────────────────────────────────────────────────────

/**
 * The playhead. Its bar is drawn straight from [PlaybackPosition] on every frame
 * while playing — carried forward between the player's readings by the time they
 * were taken — so it glides rather than stepping, and redraws only itself.
 * Left and right scrub; the seek happens once the presses stop.
 */
@Composable
private fun TvScrubber(
    position: PlaybackPosition,
    durationMs: Long,
    isPlaying: Boolean,
    isLoading: Boolean,
    scrubTarget: Long?,
    focusRequester: FocusRequester,
    onScrub: (Long) -> Unit,
    onSelect: () -> Unit,
    onDown: () -> Unit,
) {
    val perf = LocalTvPerformance.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val frame = remember { mutableLongStateOf(0L) }
    LaunchedEffect(isPlaying, lifecycleOwner, perf.reduceAnimation, perf.isLowRam, perf.isLowTier) {
        if (!isPlaying) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            when {
                perf.reduceAnimation -> {
                    while (true) {
                        delay(250L)
                        frame.longValue = System.nanoTime()
                    }
                }
                perf.isLowRam || perf.isLowTier -> {
                    while (true) {
                        delay(100L)
                        frame.longValue = System.nanoTime()
                    }
                }
                else -> {
                    while (true) {
                        withFrameNanos { frame.longValue = it }
                    }
                }
            }
        }
    }
    val thickness by if (perf.reduceAnimation) {
        rememberUpdatedState(if (focused) 6.dp else 4.dp)
    } else {
        animateDpAsState(if (focused) 6.dp else 4.dp, tween(160), label = "scrubThickness")
    }

    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp)
                .focusRequester(focusRequester)
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { onScrub(-10_000L); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { onScrub(10_000L); true }
                        KeyEvent.KEYCODE_DPAD_DOWN -> { onDown(); true }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            onSelect(); true
                        }
                        else -> false
                    }
                }
                .focusable(interactionSource = interaction)
                .drawBehind {
                    val now = frame.longValue
                    val shown = scrubTarget ?: livePosition(position, isPlaying, now, durationMs)
                    val fraction = if (durationMs > 0) (shown.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
                    val h = thickness.toPx()
                    val top = (size.height - h) / 2f
                    val radius = CornerRadius(h / 2f)
                    drawRoundRect(
                        color = Color.White.copy(alpha = if (focused) 0.30f else 0.22f),
                        topLeft = Offset(0f, top),
                        size = Size(size.width, h),
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = Color.White.copy(alpha = if (focused) 1f else 0.88f),
                        topLeft = Offset(0f, top),
                        size = Size(size.width * fraction, h),
                        cornerRadius = radius,
                    )
                    if (focused) {
                        val x = (size.width * fraction).coerceIn(h, size.width - h)
                        drawCircle(Color.White, radius = h * 1.15f, center = Offset(x, size.height / 2f))
                    }
                },
        )
        TvScrubTimes(
            position = position,
            durationMs = durationMs,
            scrubTarget = scrubTarget,
            isLoading = isLoading,
        )
    }
}

private fun livePosition(position: PlaybackPosition, isPlaying: Boolean, frameNanos: Long, durationMs: Long): Long {
    val read = position.positionMs
    if (!isPlaying || !position.advancing || position.sampledAtNanos == 0L || frameNanos == 0L) return read
    val carried = (frameNanos - position.sampledAtNanos) / 1_000_000L
    return (read + carried.coerceIn(0L, 1_500L)).coerceAtMost(durationMs.coerceAtLeast(read))
}

/** Elapsed on the left, remaining on the right — recomposed once a second, not once a frame. */
@Composable
private fun TvScrubTimes(
    position: PlaybackPosition,
    durationMs: Long,
    scrubTarget: Long?,
    isLoading: Boolean,
) {
    val second by remember(position) { derivedStateOf { position.positionMs / 1000L } }
    val shownMs = scrubTarget ?: (second * 1000L)
    Box(modifier = Modifier.fillMaxWidth().padding(top = 3.dp)) {
        Text(
            text = formatClock(shownMs),
            style = TvType.Caption,
            color = if (scrubTarget != null) TvGlass.TextPrimary else TvGlass.TextSecondary,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        if (isLoading) {
            TvActivityIndicator(size = 13.dp, modifier = Modifier.align(Alignment.Center))
        }
        Text(
            text = if (durationMs > 0) "-" + formatClock((durationMs - shownMs).coerceAtLeast(0L)) else "",
            style = TvType.Caption,
            color = TvGlass.TextSecondary,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

internal fun formatClock(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

// ─────────────────────────────────────────────────────────────────────────────
// Quality
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Apple Music's quality badge — Dolby Atmos, Hi-Res Lossless or Lossless — read
 * from what's actually decoding, and with Stats for Nerds on, the stream itself.
 */
@Composable
private fun TvQualityLine(showStats: Boolean, modifier: Modifier = Modifier) {
    val snapshot by NerdStats.current.collectAsStateWithLifecycle()
    val stats = snapshot ?: return
    val label = when {
        stats.isDolbyAtmos -> "Dolby Atmos"
        stats.isHiRes -> "Hi-Res Lossless"
        stats.isLossless -> "Lossless"
        else -> null
    }
    val detail = if (showStats) streamDetail(stats) else null
    if (label == null && detail.isNullOrBlank()) return
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (label != null) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.White.copy(alpha = 0.16f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (stats.isDolbyAtmos) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_dolby_atmos),
                        contentDescription = null,
                        tint = TvGlass.TextPrimary.copy(alpha = 0.85f),
                        modifier = Modifier.height(9.dp),
                    )
                }
                Text(
                    text = label,
                    style = TvType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
                    color = TvGlass.TextPrimary.copy(alpha = 0.85f),
                )
            }
        }
        if (!detail.isNullOrBlank()) {
            Text(text = detail, style = TvType.Caption, color = TvGlass.TextTertiary, maxLines = 1)
        }
    }
}

private fun streamDetail(s: NerdStats.Snapshot): String {
    val codec = when (val mime = s.mimeType?.lowercase()) {
        null -> null
        "audio/flac" -> "FLAC"
        "audio/alac" -> "ALAC"
        "audio/mp4a-latm", "audio/aac" -> "AAC"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/mpeg" -> "MP3"
        "audio/eac3", "audio/eac3-joc" -> "Dolby Digital Plus"
        "audio/ac3" -> "Dolby Digital"
        "audio/ac4" -> "Dolby AC-4"
        "audio/raw" -> "PCM"
        else -> mime.substringAfter('/').uppercase()
    }
    val rate = s.sampleRateHz
    val depth = s.bitDepth
    val format = when {
        depth != null && rate != null -> "$depth-bit/${khz(rate)}"
        rate != null -> khz(rate)
        else -> null
    }
    val bitrate = s.bitrateKbps?.takeIf { it > 0 }?.let { "$it kbps" }
    return listOfNotNull(codec, format, bitrate, s.sourceName).joinToString(" · ")
}

private fun khz(hz: Int): String {
    val k = hz / 1000f
    return if (k % 1f == 0f) "${k.toInt()} kHz" else String.format(Locale.US, "%.1f kHz", k)
}

// ─────────────────────────────────────────────────────────────────────────────
// Up Next
// ─────────────────────────────────────────────────────────────────────────────

/** What plays after this song, with the queue's Shuffle, Repeat and Autoplay. */
@Composable
internal fun TvUpNext(
    queue: List<Song>,
    currentIndex: Int,
    shuffle: Boolean,
    repeatMode: Int,
    autoplay: Boolean,
    firstCardFocus: FocusRequester,
    scrubberFocus: FocusRequester? = null,
    onJump: (Int) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleAutoplay: () -> Unit,
) {
    val upcoming = remember(queue, currentIndex) { queue.drop(currentIndex + 1) }
    val shuffleFocus = remember { FocusRequester() }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Up Next",
                style = TvType.Headline,
                color = TvGlass.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.focusProperties {
                    if (scrubberFocus != null) up = scrubberFocus
                    down = firstCardFocus
                },
            ) {
                TvTransportButton(
                    icon = BitChordIcons.Shuffle,
                    contentDescription = "Shuffle",
                    active = shuffle,
                    size = 32.dp,
                    onClick = onToggleShuffle,
                    modifier = Modifier.focusRequester(shuffleFocus),
                )
                TvTransportButton(
                    icon = if (repeatMode == Player.REPEAT_MODE_ONE) null else BitChordIcons.Repeat,
                    contentDescription = when (repeatMode) {
                        Player.REPEAT_MODE_ONE -> "Repeat One"
                        Player.REPEAT_MODE_ALL -> "Repeat All"
                        else -> "Repeat Off"
                    },
                    active = repeatMode != Player.REPEAT_MODE_OFF,
                    badge = if (repeatMode == Player.REPEAT_MODE_ONE) "1" else null,
                    size = 32.dp,
                    onClick = onCycleRepeat,
                )
                TvTransportButton(
                    icon = BitChordIcons.Infinity,
                    contentDescription = "Autoplay",
                    active = autoplay,
                    size = 32.dp,
                    onClick = onToggleAutoplay,
                )
            }
        }
        if (upcoming.isEmpty()) {
            Text(
                text = if (autoplay) "Similar music will play when this song ends." else "Nothing is queued after this song.",
                style = TvType.Callout,
                color = TvGlass.TextSecondary,
                modifier = Modifier
                    .padding(vertical = 21.dp)
                    .focusRequester(firstCardFocus)
                    .focusProperties { up = shuffleFocus }
                    .focusable(),
            )
        } else {
            val indexed = remember(upcoming) { upcoming.withIndex().toList() }
            TvRow(
                items = indexed,
                key = { "${it.value.videoId}#${it.index}" },
                leading = 0.dp,
                trailing = 19.dp,
                spacing = 16.dp,
                top = 13.dp,
                bottom = 5.dp,
            ) { i, entry ->
                TvLockup(
                    title = entry.value.title,
                    subtitle = entry.value.artist,
                    artworkUrl = entry.value.thumbnailUrl,
                    width = 99.dp,
                    onClick = { onJump(currentIndex + 1 + i) },
                    modifier = Modifier
                        .focusProperties { up = shuffleFocus }
                        .then(if (i == 0) Modifier.focusRequester(firstCardFocus) else Modifier),
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Feedback
// ─────────────────────────────────────────────────────────────────────────────

internal enum class TvFlash { Play, Pause, Next, Previous }

/**
 * The glyph that answers a remote press while the transport is hidden — play,
 * pause, next, previous — in the phone's own transport icons. Shows, holds, fades.
 */
@Composable
internal fun TvFlashGlyph(flash: TvFlash?, tick: Int, modifier: Modifier = Modifier) {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(tick) {
        if (tick == 0) return@LaunchedEffect
        alpha.snapTo(1f)
        delay(420)
        alpha.animateTo(0f, tween(360))
    }
    val shown = flash ?: return
    Box(
        modifier = modifier
            .size(94.dp)
            .graphicsLayer {
                this.alpha = alpha.value
                val s = 0.92f + 0.08f * alpha.value
                scaleX = s
                scaleY = s
            }
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.34f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(
                when (shown) {
                    TvFlash.Play -> Res.drawable.ic_player_play
                    TvFlash.Pause -> Res.drawable.ic_player_pause
                    TvFlash.Next -> Res.drawable.ic_player_next
                    TvFlash.Previous -> Res.drawable.ic_player_previous
                },
            ),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(40.dp),
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Nothing playing
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun TvNothingPlaying(onBrowse: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(38.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = BitChordIcons.MusicNote,
            contentDescription = null,
            tint = TvGlass.TextTertiary,
            modifier = Modifier.size(58.dp),
        )
        Spacer(modifier = Modifier.height(19.dp))
        Text(text = "Not Playing", style = TvType.Title, color = TvGlass.TextPrimary)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Choose something from Home, Explore or your Library.",
            style = TvType.Callout,
            color = TvGlass.TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 384.dp),
        )
        Spacer(modifier = Modifier.height(21.dp))
        TvButton(text = "Browse Music", onClick = onBrowse, modifier = Modifier.width(208.dp).tvInitialFocus())
    }
}

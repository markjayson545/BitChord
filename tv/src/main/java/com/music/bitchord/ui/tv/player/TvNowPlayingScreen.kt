package com.music.bitchord.ui.tv.player

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.playback.toggleAutoplay
import com.music.bitchord.playback.toggleShuffle
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.KaraokeStem
import com.music.bitchord.ui.player.KaraokeStatus
import com.music.bitchord.ui.tv.LocalTvPerformance
import com.music.bitchord.ui.tv.dialogs.TvSongActionMenuDialog
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the transport stays up after the last key press. */
private const val ControlsTimeoutMs = 5_000L

/** One D-pad press on the scrubber. */
private const val ScrubStepMs = 10_000L

/** How long the scrubber waits for more presses before it actually seeks. */
private const val ScrubCommitDelayMs = 650L

private enum class PlayerSheet { Menu, Devices, ConnectSettings }

/**
 * Now Playing, as Apple Music has it on Apple TV.
 *
 * The screen is the song: the artwork-coloured backdrop, the cover and — when
 * there are lyrics — the lyrics beside it. The transport (title, buttons and
 * scrubber) rises on any press and steps away after a few idle seconds. Down
 * from the scrubber opens Up Next. Back closes Up Next, then the transport,
 * then the player.
 *
 * The playhead is read only inside [TvScrubber]'s draw pass and its once-a-second
 * time labels, so playback ticks recompose nothing else on this screen.
 */
@Composable
fun TvNowPlayingScreen(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    playerState: PlayerState,
    onBack: () -> Unit,
    onShowGuestQr: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val song = playerState.song
    if (song == null) {
        BackHandler(onBack = onBack)
        TvNothingPlaying(onBrowse = onBack, modifier = modifier)
        return
    }

    val perf = LocalTvPerformance.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isPlaying = playerState.isPlaying

    // Keep the TV awake (no screensaver) while a song plays on this screen.
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(isPlaying) {
        view.keepScreenOn = isPlaying
        onDispose { view.keepScreenOn = false }
    }
    val position = playerState.position
    val durationMs = playerState.durationMs

    val lyrics by viewModel.lyrics.collectAsStateWithLifecycle()
    val lyricsChecked by viewModel.lyricsChecked.collectAsStateWithLifecycle()
    val likeOverrides by LikeState.overrides.collectAsStateWithLifecycle()
    val isLiked = likeOverrides[song.videoId] == LikeStatus.LIKE
    val shuffle by com.music.bitchord.playback.QueueShuffle.enabled.collectAsStateWithLifecycle()
    val autoplay by AppSettings.autoplay.collectAsStateWithLifecycle()
    val playerStyle by TvSettings.tvPlayerStyle.collectAsStateWithLifecycle()
    val karaokeFeature by AppSettings.karaokeFeature.collectAsStateWithLifecycle()
    val karaokeEnabled by AppSettings.karaokeEnabled.collectAsStateWithLifecycle()
    val karaokeMix by AppSettings.karaokeMix.collectAsStateWithLifecycle()
    val karaokeStatus by AppSettings.karaokeStatus.collectAsStateWithLifecycle()
    val karaokeServerUrl by TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val remoteProgress by RemoteKaraokeClient.progress.collectAsStateWithLifecycle()
    val remoteError by RemoteKaraokeClient.lastError.collectAsStateWithLifecycle()
    val hasRemoteKaraoke = karaokeServerUrl.isNotBlank()
    val karaokeAvailable = karaokeFeature && hasRemoteKaraoke
    val guestWebEnabled by TvSettings.guestWebEnabled.collectAsStateWithLifecycle()

    LaunchedEffect(song.videoId, durationMs) {
        viewModel.loadLyrics(
            videoId = song.videoId,
            title = song.title,
            artist = song.artist,
            durationMs = durationMs.coerceAtLeast(0L),
            album = song.albumName,
        )
    }

    var lyricsHidden by rememberSaveable { mutableStateOf(false) }
    val hasLyrics = !lyrics.isNullOrEmpty()
    val showLyrics = hasLyrics && !lyricsHidden
    LaunchedEffect(karaokeEnabled, hasLyrics) {
        if (karaokeEnabled && hasLyrics) lyricsHidden = false
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var upNextOpen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<PlayerSheet?>(null) }
    var lastInput by remember { mutableLongStateOf(0L) }
    var flash by remember { mutableStateOf<TvFlash?>(null) }
    var flashTick by remember { mutableIntStateOf(0) }
    // A scrub in progress: where the playhead will go once the presses stop.
    var scrubTarget by remember { mutableStateOf<Long?>(null) }
    var scrubJob by remember { mutableStateOf<Job?>(null) }

    val stageFocus = remember { FocusRequester() }
    val scrubberFocus = remember { FocusRequester() }
    val upNextFocus = remember { FocusRequester() }
    val karaokeButtonFocus = remember { FocusRequester() }
    val vocalSliderFocus = remember { FocusRequester() }

    val togglePlay: () -> Unit = {
        mediaController?.let { if (it.isPlaying) it.pause() else it.play() }
    }
    val showFlash: (TvFlash) -> Unit = {
        flash = it
        flashTick++
    }
    val skipNext: () -> Unit = {
        mediaController?.seekToNextMediaItem()
        if (!controlsVisible) showFlash(TvFlash.Next)
    }
    val skipPrevious: () -> Unit = {
        mediaController?.seekToPrevious()
        if (!controlsVisible) showFlash(TvFlash.Previous)
    }
    val commitScrub: () -> Unit = {
        scrubJob?.cancel()
        scrubTarget?.let { mediaController?.seekTo(it) }
        scrubTarget = null
    }
    val scrubBy: (Long) -> Unit = { delta ->
        val from = scrubTarget ?: position.positionMs
        scrubTarget = (from + delta).coerceIn(0L, durationMs.coerceAtLeast(0L))
        scrubJob?.cancel()
        scrubJob = scope.launch {
            delay(ScrubCommitDelayMs)
            commitScrub()
        }
    }
    val revealControls: () -> Unit = { controlsVisible = true }
    val hideControls: () -> Unit = {
        upNextOpen = false
        controlsVisible = false
    }
    val toggleKaraoke: () -> Unit = {
        if (karaokeAvailable) {
            val enable = !karaokeEnabled
            if (enable && hasLyrics) {
                lyricsHidden = false
            }
            AppSettings.karaokeEnabled.value = enable
            lastInput = System.nanoTime()
        }
    }
    val adjustVocals: (Float) -> Unit = { delta ->
        val next = ((karaokeMix.vocals + delta) * 10f).roundToInt().coerceIn(0, 10) / 10f
        AppSettings.setKaraokeLevel(KaraokeStem.Vocals, next)
        lastInput = System.nanoTime()
    }
    val toggleMuteVocals: () -> Unit = {
        val next = if (karaokeMix.vocals > 0.05f) 0f else 0.2f
        AppSettings.setKaraokeLevel(KaraokeStem.Vocals, next)
        lastInput = System.nanoTime()
    }

    // The transport steps away after a few idle seconds — never while Up Next
    // or a sheet is open, a scrub is pending, or the music is paused.
    LaunchedEffect(controlsVisible, lastInput, upNextOpen, sheet, isPlaying, scrubTarget) {
        if (controlsVisible && !upNextOpen && sheet == null && isPlaying && scrubTarget == null) {
            delay(ControlsTimeoutMs)
            hideControls()
        }
    }
    // Focus follows what's on screen: the scrubber when the transport rises,
    // the stage (which takes the remote's presses) when it goes.
    LaunchedEffect(controlsVisible) {
        delay(60)
        runCatching { if (controlsVisible) scrubberFocus.requestFocus() else stageFocus.requestFocus() }
    }
    LaunchedEffect(upNextOpen) {
        if (upNextOpen) {
            delay(60)
            runCatching { upNextFocus.requestFocus() }
        } else if (controlsVisible) {
            runCatching { scrubberFocus.requestFocus() }
        }
    }

    BackHandler(enabled = sheet == null) {
        when {
            upNextOpen -> upNextOpen = false
            controlsVisible -> hideControls()
            else -> onBack()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                lastInput = System.nanoTime()
                when (event.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                        togglePlay()
                        if (!controlsVisible) showFlash(if (isPlaying) TvFlash.Pause else TvFlash.Play)
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { mediaController?.play(); true }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> { mediaController?.pause(); true }
                    KeyEvent.KEYCODE_MEDIA_NEXT -> { skipNext(); true }
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { skipPrevious(); true }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { revealControls(); scrubBy(ScrubStepMs); true }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> { revealControls(); scrubBy(-ScrubStepMs); true }
                    else -> false
                }
            },
    ) {
        TvPlayerBackground(artworkUrl = song.thumbnailUrl, style = playerStyle)

        // The stage: takes the remote while the transport is down. Select or a
        // vertical press brings the transport up; left and right change track.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(stageFocus)
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || controlsVisible) return@onKeyEvent false
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { revealControls(); true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> { skipPrevious(); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { skipNext(); true }
                        else -> false
                    }
                }
                .focusable(),
        )

        val dim by if (perf.reduceAnimation) {
            rememberUpdatedState(if (upNextOpen) 0.12f else 1f)
        } else {
            animateFloatAsState(if (upNextOpen) 0.12f else 1f, tween(280), label = "stageDim")
        }
        TvNowPlayingStage(
            song = song,
            isPlaying = isPlaying,
            position = position,
            lyrics = lyrics.orEmpty(),
            showLyrics = showLyrics,
            lyricsLoading = !lyricsChecked && lyrics == null && !lyricsHidden,
            controlsVisible = controlsVisible,
            canvasPaused = upNextOpen || sheet != null,
            onSeek = { mediaController?.seekTo(it) },
            modifier = Modifier.graphicsLayer { alpha = dim },
        )

        AnimatedVisibility(
            visible = controlsVisible,
            enter = if (perf.reduceAnimation) EnterTransition.None else fadeIn(tween(240)) + slideInVertically(tween(320)) { it / 6 },
            exit = if (perf.reduceAnimation) ExitTransition.None else fadeOut(tween(320)) + slideOutVertically(tween(320)) { it / 6 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            TvTransport(
                song = song,
                isPlaying = isPlaying,
                isLoading = playerState.isLoading,
                position = position,
                durationMs = durationMs,
                scrubTarget = scrubTarget,
                isLiked = isLiked,
                lyricsAvailable = hasLyrics,
                lyricsOn = showLyrics,
                karaokeAvailable = karaokeAvailable,
                karaokeOn = karaokeEnabled,
                vocalLevel = karaokeMix.vocals,
                karaokeStatus = karaokeStatus,
                remoteProgress = remoteProgress,
                remoteError = remoteError,
                upNextOpen = upNextOpen,
                scrubberFocus = scrubberFocus,
                karaokeButtonFocus = karaokeButtonFocus,
                vocalSliderFocus = vocalSliderFocus,
                onScrub = scrubBy,
                onSelectOnScrubber = {
                    if (scrubTarget != null) commitScrub() else togglePlay()
                },
                onOpenUpNext = { upNextOpen = true },
                onToggleLike = { viewModel.toggleLike(song.videoId) },
                onToggleLyrics = { lyricsHidden = !lyricsHidden },
                onToggleKaraoke = toggleKaraoke,
                onToggleUpNext = { upNextOpen = !upNextOpen },
                onOpenDevices = { sheet = PlayerSheet.Devices },
                onShowGuestQr = if (guestWebEnabled) onShowGuestQr else null,
                onMore = { sheet = PlayerSheet.Menu },
                upNext = {
                    TvUpNext(
                        queue = playerState.queue,
                        currentIndex = playerState.queueIndex,
                        shuffle = shuffle,
                        repeatMode = playerState.repeatMode,
                        autoplay = autoplay,
                        firstCardFocus = upNextFocus,
                        scrubberFocus = scrubberFocus,
                        onJump = { index ->
                            mediaController?.seekToDefaultPosition(index)
                            mediaController?.play()
                        },
                        onToggleShuffle = { mediaController?.toggleShuffle() },
                        onCycleRepeat = {
                            mediaController?.let {
                                val next = when (it.repeatMode) {
                                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                                    else -> Player.REPEAT_MODE_OFF
                                }
                                AppSettings.setRepeatMode(next)
                                it.repeatMode = next
                            }
                        },
                        onToggleAutoplay = { mediaController?.toggleAutoplay() },
                    )
                },
            )
        }

        AnimatedVisibility(
            visible = karaokeAvailable && karaokeEnabled && controlsVisible && !upNextOpen,
            enter = if (perf.reduceAnimation) EnterTransition.None else fadeIn(tween(180)) + androidx.compose.animation.slideInHorizontally(tween(220)) { it / 2 },
            exit = if (perf.reduceAnimation) ExitTransition.None else fadeOut(tween(160)) + androidx.compose.animation.slideOutHorizontally(tween(180)) { it / 2 },
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 22.dp, bottom = 54.dp),
        ) {
            TvVocalSideSlider(
                vocalLevel = karaokeMix.vocals,
                focusRequester = vocalSliderFocus,
                onAdjustVocals = adjustVocals,
                onToggleMuteVocals = toggleMuteVocals,
                onReturnFocus = {
                    runCatching { karaokeButtonFocus.requestFocus() }
                        .onFailure { runCatching { scrubberFocus.requestFocus() } }
                },
            )
        }

        if (karaokeEnabled) {
            val statusText = tvKaraokeStatusText(
                status = karaokeStatus,
                remoteProgress = remoteProgress,
                remoteError = remoteError,
            )
            if (statusText != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 24.dp, end = 45.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.58f))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "Karaoke · $statusText",
                        style = TvType.Caption,
                        color = TvGlass.TextPrimary,
                    )
                }
            }
        }

        TvFlashGlyph(
            flash = flash,
            tick = flashTick,
            modifier = Modifier.align(Alignment.Center),
        )
    }

    when (sheet) {
        PlayerSheet.Menu -> TvSongActionMenuDialog(
            song = song,
            isLiked = isLiked,
            viewModel = viewModel,
            mediaController = mediaController,
            onToggleLike = { viewModel.toggleLike(song.videoId) },
            onDismiss = { sheet = null },
        )
        PlayerSheet.Devices -> com.music.bitchord.ui.tv.dialogs.TvConnectDevicesDialog(
            onDismiss = { sheet = null },
            onOpenSettings = { sheet = PlayerSheet.ConnectSettings },
        )
        PlayerSheet.ConnectSettings -> com.music.bitchord.ui.tv.dialogs.TvConnectSettingsDialog(
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
}

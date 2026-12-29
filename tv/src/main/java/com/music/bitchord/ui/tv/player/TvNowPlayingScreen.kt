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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.YouTubeVideoCaptions
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.playback.toggleAutoplay
import com.music.bitchord.playback.toggleShuffle
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.KaraokeStem
import com.music.bitchord.ui.player.KaraokeStatus
import com.music.bitchord.ui.player.MusicVideoEngine
import com.music.bitchord.ui.tv.LocalTvPerformance
import com.music.bitchord.ui.tv.LocalTvScreenVisible
import com.music.bitchord.ui.tv.dialogs.TvSongActionMenuDialog
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long the transport stays up after the last key press. */
private const val ControlsTimeoutMs = 5_000L

/** One D-pad press on the scrubber. */
private const val ScrubStepMs = 10_000L

/** How long the scrubber waits for more presses before it actually seeks. */
private const val ScrubCommitDelayMs = 650L

private enum class PlayerSheet { Menu, Quality, Devices, ConnectSettings }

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
    // Hoisted by TvApp so the remembered counterpart pair (and its durable
    // store backing) survives this screen leaving composition.
    versionSwitcher: TvVersionSwitcher = remember { TvVersionSwitcher() },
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
    val hasRemoteKaraoke = karaokeServerUrl.isNotBlank()
    val karaokeAvailable = karaokeFeature && hasRemoteKaraoke
    val guestWebEnabled by TvSettings.guestWebEnabled.collectAsStateWithLifecycle()
    val connectEnabled by LanConnect.enabled.collectAsStateWithLifecycle()
    val connectPeers by LanConnect.peers.collectAsStateWithLifecycle()
    val connectSpeakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()
    val devicesMenuValue = remember(connectEnabled, connectPeers, connectSpeakerPeer) {
        val speaker = connectSpeakerPeer?.let { id -> connectPeers.firstOrNull { it.id == id } }
        when {
            speaker != null -> speaker.name
            connectPeers.isNotEmpty() -> "${connectPeers.size} connected"
            connectEnabled -> "Ready"
            else -> "Off"
        }
    }
    var guestQrOverlayVisible by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(guestWebEnabled) {
        if (!guestWebEnabled) guestQrOverlayVisible = false
    }
    val unavailableVideoIds by MusicVideoEngine.unavailableVideoIds.collectAsStateWithLifecycle()
    val videoQuality by MusicVideoEngine.quality.collectAsStateWithLifecycle()
    val preferMusicOnly by AppSettings.preferMusicOnly.collectAsStateWithLifecycle()
    // (versionSwitcher is a parameter — see the hoist note above.)

    LaunchedEffect(song.videoId) {
        versionSwitcher.onTrackChanged(song.videoId)
    }
    // Opportunistic symmetric counterpart lookup + audio/alignment warm shortly after track start,
    // so Music <-> Video toggles skip cold resolution and alignment measurement when pressed.
    LaunchedEffect(song.videoId, song.isVideo, preferMusicOnly, mediaController) {
        if (!versionSwitcher.canSwitchVersion(song) || preferMusicOnly || versionSwitcher.isMissingCounterpart(song)) {
            return@LaunchedEffect
        }
        delay(1_200L)
        versionSwitcher.warmOpportunisticCounterpart(song, mediaController, context)
    }

    val showVideo = song.isVideo &&
        MusicOnlyPlayback.showsPicture(song.videoId) &&
        song.videoId !in unavailableVideoIds &&
        !versionSwitcher.shouldSuppressVideoPicture(song)
    var videoRendered by remember(song.videoId, showVideo) { mutableStateOf(false) }

    var videoCaptions by remember(song.videoId) { mutableStateOf<List<LyricLine>?>(null) }
    // After the first frame, not beside it: the captions fetch must not
    // compete with the picture resolve/buffer fighting for the same network.
    LaunchedEffect(song.videoId, showVideo, videoRendered) {
        if (showVideo && videoRendered) {
            videoCaptions = YouTubeVideoCaptions.captions(song.videoId)
        }
    }
    TvLyricsLoaderEffect(
        viewModel = viewModel,
        song = song,
        durationMs = durationMs,
        showVideo = showVideo,
    )

    var lyricsHidden by rememberSaveable { mutableStateOf(false) }
    val activeLyrics = if (showVideo) videoCaptions else lyrics
    val hasLyrics = !activeLyrics.isNullOrEmpty()
    val showLyrics = hasLyrics && !lyricsHidden
    LaunchedEffect(karaokeEnabled, hasLyrics) {
        if (karaokeEnabled && hasLyrics) lyricsHidden = false
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var upNextOpen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<PlayerSheet?>(null) }
    // Conflated channel avoids recomposing the entire Now Playing root on every keypress.
    val inputTicks = remember { Channel<Unit>(Channel.CONFLATED) }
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

    val canSwitchVersion = versionSwitcher.canSwitchVersion(song)
    val missingVersion = versionSwitcher.isMissingCounterpart(song)
    val onToggleVersion: (() -> Unit)? = if (canSwitchVersion) {
        {
            mediaController?.let { controller ->
                scope.launch { versionSwitcher.toggleVersion(song, controller, context) }
            }
            inputTicks.trySend(Unit)
        }
    } else {
        null
    }
    val isVideoMode = versionSwitcher.isVideoDisplayed(song)
    val videoQualityBadge = if (isVideoMode) {
        (videoQuality.held ?: videoQuality.activeHeight)?.let(::tvVideoQualityLabel)
            ?.takeIf { it.length <= 4 }
            ?: "Auto"
    } else {
        null
    }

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
            inputTicks.trySend(Unit)
        }
    }
    val adjustVocals: (Float) -> Unit = { delta ->
        val next = ((karaokeMix.vocals + delta) * 10f).roundToInt().coerceIn(0, 10) / 10f
        AppSettings.setKaraokeLevel(KaraokeStem.Vocals, next)
        inputTicks.trySend(Unit)
    }
    val toggleMuteVocals: () -> Unit = {
        val next = if (karaokeMix.vocals > 0.05f) 0f else 0.2f
        AppSettings.setKaraokeLevel(KaraokeStem.Vocals, next)
        inputTicks.trySend(Unit)
    }

    // The transport steps away after a few idle seconds — never while Up Next
    // or a sheet is open, a scrub is pending, a version switch is in flight, or
    // the music is paused.
    LaunchedEffect(controlsVisible, upNextOpen, sheet, isPlaying, scrubTarget, versionSwitcher.isSwitching) {
        if (!controlsVisible || upNextOpen || sheet != null || !isPlaying || scrubTarget != null || versionSwitcher.isSwitching) {
            return@LaunchedEffect
        }
        while (true) {
            val tick = withTimeoutOrNull(ControlsTimeoutMs) { inputTicks.receive() }
            if (tick == null) {
                hideControls()
                return@LaunchedEffect
            }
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
                inputTicks.trySend(Unit)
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
        if (!showVideo) {
            TvPlayerBackground(
                artworkUrl = song.thumbnailUrl,
                style = playerStyle,
                isPlaying = isPlaying,
                paused = upNextOpen || sheet != null || !LocalTvScreenVisible.current,
            )
        }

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

        val dim by if (perf.minimalPlayerMotion) {
            rememberUpdatedState(if (upNextOpen) 0.12f else 1f)
        } else {
            animateFloatAsState(if (upNextOpen) 0.12f else 1f, tween(280), label = "stageDim")
        }
        if (showVideo) {
            val isSwitchingIntoThisVideo = versionSwitcher.switchingToVideo ||
                versionSwitcher.lastSwitchedToVideoId == song.videoId
            // No graphicsLayer on the video: an animated alpha over the
            // fullscreen TextureView forces offscreen compositing of every
            // decoded frame. The Up Next dim is a plain scrim layer instead.
            TvFullscreenVideoStage(
                videoId = song.videoId,
                artworkUrl = song.thumbnailUrl,
                rendered = videoRendered,
                onRenderedChanged = { rendered ->
                    videoRendered = rendered
                    if (rendered) versionSwitcher.onVideoRendered(song.videoId)
                },
                loadingLabel = if (isSwitchingIntoThisVideo) "Switching to video…" else "Loading video…",
                delayLoadingPill = true,
            )
            if (dim < 1f) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 1f - dim)),
                )
            }
            if (showLyrics && !upNextOpen) {
                TvVideoSubtitleLyrics(
                    trackKey = song.videoId,
                    lyrics = videoCaptions.orEmpty(),
                    position = position,
                    durationMs = durationMs,
                    isPlaying = isPlaying,
                    controlsVisible = controlsVisible,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        } else {
            TvNowPlayingStage(
                song = song,
                isPlaying = isPlaying,
                position = position,
                lyrics = lyrics.orEmpty(),
                showLyrics = showLyrics,
                lyricsLoading = !lyricsChecked && lyrics == null && !lyricsHidden,
                controlsVisible = controlsVisible,
                canvasPaused = upNextOpen || sheet != null,
                suppressCanvas = showVideo || versionSwitcher.pendingVideoId != null,
                onSeek = { mediaController?.seekTo(it) },
                modifier = Modifier.graphicsLayer { alpha = dim },
            )
        }

        AnimatedVisibility(
            visible = controlsVisible,
            enter = if (perf.minimalPlayerMotion) EnterTransition.None else fadeIn(tween(240)) + slideInVertically(tween(320)) { it / 6 },
            exit = if (perf.minimalPlayerMotion) ExitTransition.None else fadeOut(tween(320)) + slideOutVertically(tween(320)) { it / 6 },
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
                isVideoMode = isVideoMode,
                switchingVersion = versionSwitcher.isSwitching,
                missingVersion = missingVersion,
                onToggleVersion = onToggleVersion,
                onVersionFocus = {
                    mediaController?.let { controller ->
                        scope.launch {
                            versionSwitcher.preloadCounterpart(
                                song = song,
                                controller = controller,
                                urlOnly = perf.isLowTier || perf.isLowRam,
                                context = context,
                            )
                        }
                    }
                },
                qualityBadge = videoQualityBadge,
                karaokeAvailable = karaokeAvailable,
                karaokeOn = karaokeEnabled,
                vocalLevel = karaokeMix.vocals,
                karaokeStatus = karaokeStatus,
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

        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 24.dp, end = 45.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AnimatedVisibility(
                visible = karaokeAvailable && karaokeEnabled && controlsVisible && !upNextOpen,
                enter = if (perf.reduceAnimation) EnterTransition.None else fadeIn(tween(180)) + slideInVertically(tween(220)) { -it / 2 },
                exit = if (perf.reduceAnimation) ExitTransition.None else fadeOut(tween(160)) + slideOutVertically(tween(180)) { -it / 2 },
            ) {
                TvVocalOverlayPill(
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
                TvKaraokeStatusPill(status = karaokeStatus)
            }
            AnimatedVisibility(
                visible = guestWebEnabled && guestQrOverlayVisible && !upNextOpen,
                enter = if (perf.reduceAnimation) EnterTransition.None else fadeIn(tween(180)),
                exit = if (perf.reduceAnimation) ExitTransition.None else fadeOut(tween(160)),
            ) {
                TvGuestQrOverlay()
            }
        }

        if (versionSwitcher.isSwitching && versionSwitcher.showSwitchingPill && !(showVideo && !videoRendered)) {
            TvLoadingPill(
                label = if (versionSwitcher.switchingToVideo) "Switching to video…" else "Switching to music…",
                modifier = Modifier.align(Alignment.Center),
            )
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
            onToggleVersion = onToggleVersion,
            isVideoVersion = isVideoMode,
            versionMissing = versionSwitcher.isMissingCounterpart(song),
            showVideoQuality = showVideo,
            onOpenDevices = if (connectEnabled || connectSpeakerPeer != null) {
                { sheet = PlayerSheet.Devices }
            } else {
                null
            },
            devicesValue = devicesMenuValue,
            guestQrVisible = guestQrOverlayVisible,
            onToggleGuestQr = if (guestWebEnabled) {
                { guestQrOverlayVisible = !guestQrOverlayVisible }
            } else {
                null
            },
            onDismiss = { sheet = null },
        )
        PlayerSheet.Quality -> com.music.bitchord.ui.tv.dialogs.TvPlayerQualityDialog(
            isVideoMode = showVideo,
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

/** Isolated so [RemoteKaraokeClient.progress] ticks recompose only this pill. */
@Composable
private fun TvKaraokeStatusPill(
    status: KaraokeStatus,
    modifier: Modifier = Modifier,
) {
    val remoteProgress by RemoteKaraokeClient.progress.collectAsStateWithLifecycle()
    val remoteError by RemoteKaraokeClient.lastError.collectAsStateWithLifecycle()
    val statusText = tvKaraokeStatusText(
        status = status,
        remoteProgress = remoteProgress,
        remoteError = remoteError,
    ) ?: return
    Box(
        modifier = modifier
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

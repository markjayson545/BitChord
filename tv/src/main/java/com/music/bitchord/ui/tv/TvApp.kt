package com.music.bitchord.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.media3.session.MediaController
import com.music.bitchord.R
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.tv.components.LocalTvChrome
import com.music.bitchord.ui.tv.components.TvArtwork
import com.music.bitchord.ui.tv.components.TvChrome
import com.music.bitchord.ui.tv.components.TvTabIcon
import com.music.bitchord.ui.tv.components.TvTabPill
import com.music.bitchord.ui.tv.components.rememberDominantCardColor
import com.music.bitchord.ui.tv.components.tvClick
import com.music.bitchord.ui.tv.components.tvLift
import com.music.bitchord.ui.tv.dialogs.TvAccountDialog
import com.music.bitchord.ui.tv.dialogs.TvUpdateDialog
import com.music.bitchord.ui.tv.player.TvNowPlayingPopup
import com.music.bitchord.ui.tv.player.TvNowPlayingScreen
import com.music.bitchord.ui.tv.screens.TvDetailScreen
import com.music.bitchord.ui.tv.screens.TvExploreScreen
import com.music.bitchord.ui.tv.screens.TvHomeScreen
import com.music.bitchord.ui.tv.screens.TvLibraryScreen
import com.music.bitchord.ui.tv.screens.TvSearchScreen
import com.music.bitchord.ui.tv.screens.TvSettingsScreen
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvThemeColors
import kotlinx.coroutines.delay

/** The tabs of the top bar. Now Playing is a tab too, but it opens the player rather than a page. */
enum class TvDestination(val label: String) {
    HOME("Home"),
    EXPLORE("Explore"),
    LIBRARY("Library"),
    SEARCH("Search"),
    SETTINGS("Settings"),
}

/** A pushed album, playlist or artist page. */
data class TvDetailRoute(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val type: BrowseType,
)

typealias TvOpenDetail = (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit

@Composable
fun TvApp(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    playerState: PlayerState,
    modifier: Modifier = Modifier,
) {
    val perf = LocalTvPerformance.current
    val setupVersionCompleted by TvSettings.tvSetupVersionCompleted.collectAsStateWithLifecycle()
    var isRunningSetup by remember(setupVersionCompleted) { mutableStateOf(setupVersionCompleted == 0) }
    var isNowPlayingOpen by remember { mutableStateOf(false) }
    // One switcher for the whole shell, not per Now Playing visit: its
    // remembered pairs (backed by the durable VersionChoiceStore) must
    // survive the player closing and reopening.
    val versionSwitcher = remember { com.music.bitchord.ui.tv.player.TvVersionSwitcher() }
    val appContext = androidx.compose.ui.platform.LocalContext.current

    androidx.compose.runtime.DisposableEffect(versionSwitcher) {
        com.music.bitchord.ui.tv.player.TvVersionSwitcher.active = versionSwitcher
        onDispose {
            if (com.music.bitchord.ui.tv.player.TvVersionSwitcher.active === versionSwitcher) {
                com.music.bitchord.ui.tv.player.TvVersionSwitcher.active = null
            }
        }
    }

    // Observe the active track BEFORE preparing upcoming queue entries so an
    // explicit Song/Video click commits its mode before upcoming items are evaluated.
    val tvVersionMode by TvSettings.tvVersionMode.collectAsStateWithLifecycle()
    val unavailableVideoIds by com.music.bitchord.ui.player.MusicVideoEngine.unavailableVideoIds.collectAsStateWithLifecycle()
    val preloadSong = playerState.song
    val tvShowingVideo = preloadSong != null &&
        preloadSong.isVideo &&
        com.music.bitchord.playback.MusicOnlyPlayback.showsPicture(preloadSong.videoId) &&
        preloadSong.videoId !in unavailableVideoIds &&
        !versionSwitcher.shouldSuppressVideoPicture(preloadSong)
    // Keep lyrics in sync with lyric settings (including Prefer Word-Synced) across
    // all TV screens, even while browsing Settings with Now Playing & Popup closed.
    com.music.bitchord.ui.tv.player.TvLyricsLoaderEffect(
        viewModel = viewModel,
        song = preloadSong,
        durationMs = playerState.durationMs,
        showVideo = tvShowingVideo,
    )
    LaunchedEffect(preloadSong?.videoId, preloadSong?.isVideo, mediaController) {
        val song = preloadSong ?: return@LaunchedEffect
        versionSwitcher.onCurrentSongObserved(song, mediaController, appContext)
    }
    val upcomingWindowKey = remember(playerState.queue, playerState.queueIndex) {
        val start = (playerState.queueIndex + 1).coerceAtLeast(0)
        val end = minOf(start + 3, playerState.queue.size)
        if (start >= end) {
            ""
        } else {
            (start until end).joinToString(",") { i ->
                val s = playerState.queue[i]
                "${s.videoId}:${if (s.isVideo) 1 else 0}"
            }
        }
    }
    LaunchedEffect(playerState.queueIndex, upcomingWindowKey, tvVersionMode, mediaController) {
        versionSwitcher.prepareUpcomingQueue(
            queue = playerState.queue,
            currentIndex = playerState.queueIndex,
            controller = mediaController,
            context = appContext,
        )
    }
    // Warm the picture ahead of the surface: a playing music video is pre-buffered
    // paused while browsing; for audio tracks, warm only the counterpart URL (never
    // spawning a competing hardware video decoder alongside animated Canvas artwork).
    LaunchedEffect(preloadSong?.videoId, preloadSong?.isVideo, tvVersionMode) {
        val song = preloadSong ?: return@LaunchedEffect
        if (song.isVideo) {
            if (!versionSwitcher.shouldSuppressVideoPicture(song)) {
                com.music.bitchord.ui.player.MusicVideoEngine.preload(song.videoId, context = appContext)
            }
        } else if (tvVersionMode != com.music.bitchord.data.settings.TvVersionMode.MUSIC) {
            com.music.bitchord.playback.VersionChoiceStore.counterpartOf(song.videoId)
                ?.takeIf { it.isVideo }
                ?.let {
                    com.music.bitchord.ui.player.MusicVideoEngine.warmUrl(
                        it.videoId,
                        appContext,
                    )
                }
        }
    }
    val googleAccounts by viewModel.googleAccounts.collectAsStateWithLifecycle()
    val activeAccountId by viewModel.activeAccountId.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()

    // Hoisted shell state so low-RAM TV devices can unmount TvMainShell while
    // Now Playing is open without losing tab, detail stack, or scroll state.
    val stateHolder = rememberSaveableStateHolder()
    var destination by remember { mutableStateOf(TvDestination.HOME) }
    val detailStack = remember { mutableStateListOf<TvDetailRoute>() }
    val returnFocus = remember { mutableListOf<FocusRequester?>() }
    val chrome = remember { TvChrome() }
    var focusBeforePlayer by remember { mutableStateOf<FocusRequester?>(null) }

    val initialProfileLocked = remember {
        val profId = viewModel.activeProfileId.value
            ?: viewModel.googleAccounts.value.firstOrNull { it.accountId == viewModel.activeAccountId.value }
                ?.let { acc ->
                    if (acc.profiles.isNotEmpty()) {
                        acc.profiles.firstOrNull { !it.isBrandAccount }?.profileId
                            ?: acc.profiles.firstOrNull()?.profileId
                    } else {
                        "default:${acc.accountId}"
                    }
                }
            ?: viewModel.googleAccounts.value.firstOrNull()?.let { acc ->
                if (acc.profiles.isNotEmpty()) {
                    acc.profiles.firstOrNull { !it.isBrandAccount }?.profileId
                        ?: acc.profiles.firstOrNull()?.profileId
                } else {
                    "default:${acc.accountId}"
                }
            }
        profId != null && TvSettings.isProfileLocked(profId)
    }

    var sessionAuthenticated by remember { mutableStateOf(!initialProfileLocked) }
    var showAccountDialog by remember { mutableStateOf(initialProfileLocked) }

    val currentActiveProfileId = remember(googleAccounts, activeAccountId, activeProfileId) {
        if (activeProfileId != null) {
            activeProfileId
        } else {
            val account = googleAccounts.firstOrNull { it.accountId == activeAccountId }
                ?: googleAccounts.firstOrNull()
            if (account != null) {
                if (account.profiles.isNotEmpty()) {
                    account.profiles.firstOrNull { !it.isBrandAccount }?.profileId
                        ?: account.profiles.firstOrNull()?.profileId
                } else {
                    "default:${account.accountId}"
                }
            } else {
                null
            }
        }
    }
    val isCurrentProfileLocked = currentActiveProfileId != null && TvSettings.isProfileLocked(currentActiveProfileId)

    LaunchedEffect(isCurrentProfileLocked) {
        if (isCurrentProfileLocked && !sessionAuthenticated) {
            showAccountDialog = true
        }
    }

    // Offered once per launch, and not over first-time setup. Settings'
    // "Software Update" row reopens it after it is dismissed.
    val update by viewModel.updateAvailable.collectAsStateWithLifecycle()
    var updateDismissed by remember { mutableStateOf(false) }

    val guestWebEnabled by TvSettings.guestWebEnabled.collectAsStateWithLifecycle()
    val guestWebUrl by TvSettings.guestWebUrl.collectAsStateWithLifecycle()
    val karaokeServerUrl by TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val guestToast by com.music.bitchord.ui.tv.guest.TvGuestBridge.guestToast.collectAsStateWithLifecycle()
    var showGuestQrDialog by remember { mutableStateOf(false) }

    LaunchedEffect(guestWebEnabled, guestWebUrl, karaokeServerUrl) {
        if (guestWebEnabled && guestWebUrl.isBlank()) {
            delay(3_500L)
            val extras = listOfNotNull(
                com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeServerUrl)
                    .takeIf { it.isNotBlank() },
            )
            val found = com.music.bitchord.ui.tv.guest.GuestWebDiscovery.findFirst(
                context = appContext,
                extraCandidateUrls = extras,
            )
            if (found != null) {
                TvSettings.setGuestWebUrl(found.url)
            }
        }
    }

    LaunchedEffect(guestWebEnabled, guestWebUrl, karaokeServerUrl, mediaController) {
        val effective = guestWebUrl.ifBlank {
            com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeServerUrl)
        }
        com.music.bitchord.ui.tv.guest.TvGuestBridge.bind(
            enabled = guestWebEnabled,
            serverUrl = effective,
            mediaController = mediaController,
        )
    }
    androidx.compose.runtime.SideEffect {
        com.music.bitchord.ui.tv.guest.TvGuestBridge.updatePlayerState(playerState)
    }

    val spatialAudio by TvSettings.spatialAudioEnabled.collectAsStateWithLifecycle()
    LaunchedEffect(spatialAudio) {
        com.music.bitchord.ui.tv.audio.TvSpatialAudioEngine.setEnabled(spatialAudio)
    }

    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
    LaunchedEffect(signedIn) {
        if (!signedIn) {
            TvSettings.wipeAllPins()
        }
    }


    Box(
        modifier = modifier
            .fillMaxSize()
            .tvCanvas(playerState.song?.thumbnailUrl, enabled = !isNowPlayingOpen),
    ) {
        AnimatedContent(
            targetState = isRunningSetup,
            transitionSpec = {
                if (perf.reduceAnimation) {
                    EnterTransition.None.togetherWith(ExitTransition.None)
                } else {
                    fadeIn(tween(220)).togetherWith(fadeOut(tween(160)))
                }
            },
            label = "tvAppView",
            modifier = Modifier.fillMaxSize(),
        ) { setup ->
            if (setup) {
                com.music.bitchord.ui.tv.onboarding.TvSetupScreen(
                    viewModel = viewModel,
                    onComplete = { isRunningSetup = false },
                )
            } else {
                Box(modifier = Modifier.fillMaxSize()) {
                    // The pages stay alive under the player on standard TVs so closing
                    // it comes back immediately. On low-end TVs (low RAM or the
                    // weakest video tier) we unmount the shell while Now Playing
                    // is open so its shelves/compositing stop competing with the
                    // video decoder; hoisted state restores it on return.
                    if (!((perf.isLowRam || perf.isLowTier) && isNowPlayingOpen)) {
                        TvMainShell(
                            viewModel = viewModel,
                            mediaController = mediaController,
                            playerState = playerState,
                            covered = isNowPlayingOpen,
                            stateHolder = stateHolder,
                            destination = destination,
                            onDestinationChange = { destination = it },
                            detailStack = detailStack,
                            returnFocus = returnFocus,
                            chrome = chrome,
                            focusBeforePlayer = focusBeforePlayer,
                            onFocusBeforePlayerChange = { focusBeforePlayer = it },
                            onOpenNowPlaying = { isNowPlayingOpen = true },
                            onOpenAccount = {
                                sessionAuthenticated = false
                                showAccountDialog = true
                            },
                            onRunSetupAgain = { isRunningSetup = true },
                            suppressPopupVideo = playerState.song?.let { versionSwitcher.shouldSuppressVideoPicture(it) } == true,
                        )
                    }
                    val noScalePlayer = perf.isLowRam || perf.isLowTier || playerState.song?.isVideo == true
                    AnimatedVisibility(
                        visible = isNowPlayingOpen,
                        enter = when {
                            perf.minimalPlayerMotion -> EnterTransition.None
                            noScalePlayer -> fadeIn(tween(180))
                            else -> scaleIn(initialScale = 0.94f, animationSpec = tween(260)) + fadeIn(tween(220))
                        },
                        exit = when {
                            perf.minimalPlayerMotion -> ExitTransition.None
                            noScalePlayer -> fadeOut(tween(150))
                            else -> fadeOut(tween(180)) + scaleOut(targetScale = 0.97f, animationSpec = tween(180))
                        },
                    ) {
                        // The player places its own focus (scrubber or stage).
                        Box(modifier = Modifier.fillMaxSize().focusGroup()) {
                            TvNowPlayingScreen(
                                viewModel = viewModel,
                                mediaController = mediaController,
                                playerState = playerState,
                                onBack = { isNowPlayingOpen = false },
                                onShowGuestQr = { showGuestQrDialog = true },
                                versionSwitcher = versionSwitcher,
                            )
                        }
                    }
                }
            }
        }

        if (showAccountDialog && !isRunningSetup) {
            TvAccountDialog(
                viewModel = viewModel,
                onDismiss = {
                    sessionAuthenticated = true
                    showAccountDialog = false
                },
                allowPhoneSignIn = false,
            )
        }

        val pendingUpdate = update
        if (pendingUpdate != null && !updateDismissed && !isRunningSetup && !showAccountDialog) {
            TvUpdateDialog(update = pendingUpdate, onDismiss = { updateDismissed = true })
        }

        if (showGuestQrDialog && !isRunningSetup) {
            com.music.bitchord.ui.tv.dialogs.TvGuestQrPopupDialog(
                onDismiss = { showGuestQrDialog = false },
            )
        }

        val currentGuestToast = guestToast
        if (currentGuestToast != null && !isRunningSetup) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(999.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                androidx.compose.material3.Text(
                    text = currentGuestToast,
                    style = com.music.bitchord.ui.tv.theme.TvType.Callout,
                    color = TvGlass.TextPrimary,
                )
            }
        }
    }
}

/**
 * The screen-filling background: a soft top-to-bottom gradient with a wash of the
 * playing song's artwork colour across the top, as Apple Music tints its canvas.
 * Drawn behind everything in one pass; the tint animates in the draw phase.
 */
@Composable
private fun Modifier.tvCanvas(artworkUrl: String?, enabled: Boolean = true): Modifier {
    if (!enabled) return this
    val palette = TvThemeColors.current
    val perf = LocalTvPerformance.current
    val flat = perf.reduceDynamicBlur
    val shouldTint = palette.tintsCanvas && !flat
    val tintSource = rememberDominantCardColor(
        artworkUrl = if (shouldTint) artworkUrl else null,
        defaultColor = palette.canvasTop,
        artworkPx = 160,
    )
    val tint = if (perf.reduceAnimation) {
        rememberUpdatedState(tintSource)
    } else {
        animateColorAsState(tintSource, tween(900), label = "canvasTint")
    }
    val top = palette.canvasTop
    val bottom = palette.canvasBottom
    return drawWithCache {
        if (flat) {
            onDrawBehind {
                drawRect(bottom)
            }
        } else {
            val verticalBrush = Brush.verticalGradient(listOf(top, bottom))
            val radialBrush = if (shouldTint) {
                Brush.radialGradient(
                    colors = listOf(tint.value.copy(alpha = 0.55f), Color.Transparent),
                    center = Offset(size.width * 0.5f, -size.height * 0.15f),
                    radius = size.width * 0.75f,
                )
            } else {
                null
            }
            onDrawBehind {
                drawRect(verticalBrush)
                if (radialBrush != null) {
                    drawRect(radialBrush)
                }
            }
        }
    }
}

@Composable
private fun TvMainShell(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    playerState: PlayerState,
    covered: Boolean,
    stateHolder: SaveableStateHolder,
    destination: TvDestination,
    onDestinationChange: (TvDestination) -> Unit,
    detailStack: SnapshotStateList<TvDetailRoute>,
    returnFocus: MutableList<FocusRequester?>,
    chrome: TvChrome,
    focusBeforePlayer: FocusRequester?,
    onFocusBeforePlayerChange: (FocusRequester?) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenAccount: () -> Unit,
    onRunSetupAgain: () -> Unit,
    suppressPopupVideo: Boolean = false,
) {
    val perf = LocalTvPerformance.current
    // What had focus when the player opened over this shell; it gets it back on close.
    val openNowPlaying: () -> Unit = {
        onFocusBeforePlayerChange(chrome.lastFocused)
        onOpenNowPlaying()
    }
    val tabFocus = remember { FocusRequester() }
    var barHasFocus by remember { mutableStateOf(false) }

    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    LaunchedEffect(signedIn, activeProfileId) {
        if (!signedIn) {
            if (detailStack.isNotEmpty()) {
                detailStack.clear()
                returnFocus.clear()
                viewModel.clearDetail()
            }
            chrome.contentScrolled = false
            onDestinationChange(TvDestination.HOME)
        } else if (detailStack.isNotEmpty()) {
            detailStack.clear()
            returnFocus.clear()
            viewModel.clearDetail()
        }
    }

    val select: (TvDestination) -> Unit = { next ->
        if (detailStack.isNotEmpty()) {
            detailStack.clear()
            returnFocus.clear()
            viewModel.clearDetail()
        }
        if (next != destination) {
            chrome.contentScrolled = false
            onDestinationChange(next)
        }
    }
    val openDetail: TvOpenDetail = { browseId, title, subtitle, thumb, type ->
        returnFocus.add(chrome.lastFocused)
        detailStack.add(TvDetailRoute(browseId, title, subtitle, thumb, type))
    }
    val activeDetail = detailStack.lastOrNull()
    val contentFocus = remember { FocusRequester() }
    val detailFocus = remember { FocusRequester() }
    var pendingReturn by remember { mutableStateOf<FocusRequester?>(null) }
    val popDetail: () -> Unit = {
        detailStack.removeAt(detailStack.lastIndex)
        pendingReturn = returnFocus.removeLastOrNull()
        chrome.epoch++
        viewModel.closeDetail()
    }
    // Leaving the last pushed page: put focus back on the card that opened it.
    var hadDetail by remember { mutableStateOf(false) }
    LaunchedEffect(activeDetail == null) {
        if (activeDetail != null) {
            hadDetail = true
            barHasFocus = false
        } else if (hadDetail) {
            hadDetail = false
            delay(16)
            val back = pendingReturn
            pendingReturn = null
            if (back == null || !runCatching { back.requestFocus() }.getOrDefault(false)) {
                runCatching { contentFocus.requestFocus() }
            }
        }
    }

    // tvOS Back: pop a pushed page; otherwise go back up to the tab bar; from
    // there, back to Home; from Home's tab, leave the app.
    BackHandler(enabled = !covered && (activeDetail != null || !barHasFocus || destination != TvDestination.HOME)) {
        when {
            activeDetail != null -> popDetail()
            !barHasFocus -> {
                chrome.scrollToTopRequests++
                runCatching { tabFocus.requestFocus() }
            }
            else -> select(TvDestination.HOME)
        }
    }

    LaunchedEffect(Unit) {
        delay(60)
        val back = focusBeforePlayer
        if (back != null) {
            onFocusBeforePlayerChange(null)
            if (runCatching { back.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
        runCatching { tabFocus.requestFocus() }
    }
    // The tab bar only ever sits over a page at its top: taking focus sends the
    // page home, rather than leaving the bar floating over scrolled content.
    LaunchedEffect(barHasFocus) {
        if (barHasFocus) chrome.scrollToTopRequests++
    }
    var wasCovered by remember { mutableStateOf(false) }
    LaunchedEffect(covered) {
        if (covered) {
            wasCovered = true
        } else if (wasCovered) {
            wasCovered = false
            delay(40)
            val back = focusBeforePlayer
            onFocusBeforePlayerChange(null)
            if (back == null || !runCatching { back.requestFocus() }.getOrDefault(false)) {
                runCatching { tabFocus.requestFocus() }
            }
        }
    }

    // The bar floats over pushed pages too, stepping aside as they scroll.
    val nowPlayingPopupEnabled by TvSettings.tvNowPlayingPopupEnabled.collectAsStateWithLifecycle()
    val barVisible = !chrome.contentScrolled || barHasFocus
    val barProgress by if (perf.reduceAnimation) {
        rememberUpdatedState(if (barVisible) 1f else 0f)
    } else {
        animateFloatAsState(if (barVisible) 1f else 0f, tween(260), label = "barProgress")
    }

    CompositionLocalProvider(LocalTvChrome provides chrome) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (covered) 0f else 1f }
                .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                .focusGroup(),
        ) {
            // The tab's page stays composed under a pushed page on standard TVs
            // so Back lands immediately. On low-RAM TVs, skip composing the
            // hidden tab behind Detail/Artist to halve active bitmap/UI memory.
            if (!(perf.isLowRam && activeDetail != null)) {
                CompositionLocalProvider(LocalTvScreenVisible provides (!covered && activeDetail == null)) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = if (activeDetail == null) 1f else 0f }
                            .focusProperties { onEnter = { if (detailStack.isNotEmpty()) cancelFocusChange() } }
                            .focusGroup(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                // Down from the tab bar enters the page at its top, never at
                                // a row remembered from further down.
                                .focusRequester(contentFocus)
                                .focusGroup(),
                        ) {
                            stateHolder.SaveableStateProvider(destination.name) {
                                when (destination) {
                                    TvDestination.HOME -> TvHomeScreen(
                                        viewModel = viewModel,
                                        mediaController = mediaController,
                                        onNavigateToDetail = openDetail,
                                        onNavigateToNowPlaying = openNowPlaying,
                                    )
                                    TvDestination.EXPLORE -> TvExploreScreen(
                                        viewModel = viewModel,
                                        mediaController = mediaController,
                                        onNavigateToDetail = openDetail,
                                        onNavigateToNowPlaying = openNowPlaying,
                                    )
                                    TvDestination.LIBRARY -> TvLibraryScreen(
                                        viewModel = viewModel,
                                        mediaController = mediaController,
                                        playerState = playerState,
                                        onNavigateToDetail = openDetail,
                                        onNavigateToNowPlaying = openNowPlaying,
                                        onOpenAccount = onOpenAccount,
                                    )
                                    TvDestination.SEARCH -> TvSearchScreen(
                                        viewModel = viewModel,
                                        mediaController = mediaController,
                                        onNavigateToDetail = openDetail,
                                        onNavigateToNowPlaying = openNowPlaying,
                                    )
                                    TvDestination.SETTINGS -> TvSettingsScreen(
                                        viewModel = viewModel,
                                        onOpenAccount = onOpenAccount,
                                        onRunSetupAgain = onRunSetupAgain,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (activeDetail != null) {
                androidx.compose.runtime.key(activeDetail) {
                    CompositionLocalProvider(LocalTvScreenVisible provides !covered) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .focusRequester(detailFocus)
                                .focusGroup(),
                        ) {
                            TvDetailScreen(
                                browseId = activeDetail.browseId,
                                initialTitle = activeDetail.title,
                                initialSubtitle = activeDetail.subtitle,
                                initialThumbnailUrl = activeDetail.thumbnailUrl,
                                type = activeDetail.type,
                                viewModel = viewModel,
                                mediaController = mediaController,
                                playerState = playerState,
                                onNavigateToDetail = openDetail,
                                onNavigateToNowPlaying = openNowPlaying,
                                onBack = popDetail,
                            )
                        }
                    }
                }
            }

            TvTopBar(
                destination = destination,
                viewModel = viewModel,
                tabFocus = tabFocus,
                // Down from the bar goes into whatever page is on top.
                contentFocus = if (activeDetail != null) detailFocus else contentFocus,
                onSelect = select,
                onOpenNowPlaying = openNowPlaying,
                onOpenAccount = onOpenAccount,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(10f)
                    .graphicsLayer {
                        alpha = barProgress
                        translationY = -(1f - barProgress) * 72.dp.toPx()
                    }
                    .onFocusChanged { barHasFocus = it.hasFocus },
            )

            AnimatedVisibility(
                visible = !covered && nowPlayingPopupEnabled && playerState.song != null,
                enter = if (perf.reduceAnimation) EnterTransition.None else fadeIn(tween(200)) + scaleIn(initialScale = 0.94f, animationSpec = tween(220)),
                exit = if (perf.reduceAnimation) ExitTransition.None else fadeOut(tween(160)) + scaleOut(targetScale = 0.96f, animationSpec = tween(160)),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 34.dp, bottom = 22.dp)
                    .zIndex(9f),
            ) {
                TvNowPlayingPopup(
                    viewModel = viewModel,
                    playerState = playerState,
                    onOpenNowPlaying = openNowPlaying,
                    suppressVideo = suppressPopupVideo,
                )
            }
        }
    }
}

/**
 * The Apple Music tvOS tab bar: a translucent capsule centred at the top holding
 * the four tabs and, at its end, Search and Settings. Home, Explore and Library
 * switch as focus lands on them, the way tvOS tabs do; the rest act on select.
 */
@Composable
private fun TvTopBar(
    destination: TvDestination,
    viewModel: MainViewModel,
    tabFocus: FocusRequester,
    contentFocus: FocusRequester,
    onSelect: (TvDestination) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val googleAccounts by viewModel.googleAccounts.collectAsStateWithLifecycle()
    val activeAccountId by viewModel.activeAccountId.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    val account by viewModel.account.collectAsStateWithLifecycle()
    val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()

    val avatarUrl = remember(googleAccounts, activeAccountId, activeProfileId, account) {
        googleAccounts.firstOrNull { it.accountId == activeAccountId }
            ?.profiles?.firstOrNull { it.profileId == activeProfileId }
            ?.avatar
            ?: account?.thumbnailUrl
    }

    // Pages fill the screen from its top edge so they can scroll under this bar,
    // which puts them outside a plain "below" search from a tab. Point Down at them.
    val downToContent = Modifier.focusProperties { down = contentFocus }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 18.dp, start = 38.dp, end = 38.dp),
    ) {
        // The mark only, as the phone's Home heading shows it.
        Icon(
            painter = painterResource(R.drawable.ic_logo),
            contentDescription = "BitChord",
            tint = TvGlass.TextPrimary,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .height(21.dp)
                .aspectRatio(730f / 484f),
        )
        TvAvatarButton(
            imageUrl = if (signedIn) avatarUrl else null,
            onClick = onOpenAccount,
            modifier = Modifier.align(Alignment.CenterEnd).then(downToContent),
        )
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .clip(CircleShape)
                .background(TvGlass.Bar)
                .padding(4.dp)
                .focusRestorer(tabFocus)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(TvDestination.HOME, TvDestination.EXPLORE, TvDestination.LIBRARY).forEach { tab ->
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val perf = LocalTvPerformance.current
                LaunchedEffect(focused, perf.reduceAnimation) {
                    if (focused && destination != tab && !perf.reduceAnimation) {
                        delay(250)
                        onSelect(tab)
                    }
                }
                TvTabPill(
                    label = tab.label,
                    selected = destination == tab,
                    interactionSource = interaction,
                    onClick = { onSelect(tab) },
                    modifier = downToContent.then(if (destination == tab) Modifier.focusRequester(tabFocus) else Modifier),
                )
            }
            TvTabPill(
                label = "Now Playing",
                selected = false,
                modifier = downToContent,
                onClick = onOpenNowPlaying,
            )
            TvTabIcon(
                icon = Icons.Rounded.Search,
                contentDescription = "Search",
                selected = destination == TvDestination.SEARCH,
                onClick = { onSelect(TvDestination.SEARCH) },
                modifier = downToContent.then(if (destination == TvDestination.SEARCH) Modifier.focusRequester(tabFocus) else Modifier),
            )
            TvTabIcon(
                icon = Icons.Rounded.Settings,
                contentDescription = "Settings",
                selected = destination == TvDestination.SETTINGS,
                onClick = { onSelect(TvDestination.SETTINGS) },
                modifier = downToContent.then(if (destination == TvDestination.SETTINGS) Modifier.focusRequester(tabFocus) else Modifier),
            )
        }
    }
}

/** The account's picture at the bar's leading edge; opens Account. */
@Composable
private fun TvAvatarButton(
    imageUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(32.dp)
            .tvLift(interaction, CircleShape, focusedScale = 1.15f, elevation = 8.dp)
            .tvClick(interaction, onClick = onClick)
            .background(TvGlass.Fill),
        contentAlignment = Alignment.Center,
    ) {
        if (imageUrl.isNullOrBlank()) {
            Icon(
                imageVector = Icons.Rounded.Person,
                contentDescription = "Account",
                tint = TvGlass.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        } else {
            TvArtwork(url = imageUrl, px = 256, shape = CircleShape, modifier = Modifier.fillMaxSize())
        }
    }
}

/** The BitChord mark, for the few places that show the app itself. */
@Composable
fun TvAppMark(modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 96.dp) {
    Box(
        modifier = modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(size * 0.225f))
            .background(
                Brush.linearGradient(listOf(Color(0xFFFF5468), Color(0xFFE3173A))),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_logo),
            contentDescription = "BitChord",
            tint = Color.White,
            modifier = Modifier.size(size * 0.52f),
        )
    }
}

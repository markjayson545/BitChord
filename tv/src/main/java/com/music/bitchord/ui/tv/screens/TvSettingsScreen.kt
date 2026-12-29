package com.music.bitchord.ui.tv.screens

import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import coil3.SingletonImageLoader
import com.music.bitchord.BuildConfig
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.AppUpdateChecker
import com.music.bitchord.data.canvas.CanvasCache
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.karaoke.KaraokeDiscoveryState
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.playback.karaoke.RemoteKaraokeDiscovery
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.tv.TvAppMark
import com.music.bitchord.ui.tv.audio.TvSpatialAudioEngine
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvChromePinned
import com.music.bitchord.ui.tv.components.TvDialog
import com.music.bitchord.ui.tv.components.TvDialogButton
import com.music.bitchord.ui.tv.components.TvListHeader
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.TvTextField
import com.music.bitchord.ui.tv.components.tvInitialFocus
import com.music.bitchord.ui.tv.dialogs.TvAboutDialog
import com.music.bitchord.ui.tv.dialogs.TvConnectSettingsDialog
import com.music.bitchord.ui.tv.dialogs.TvEqualizerDialog
import com.music.bitchord.ui.tv.dialogs.TvLyricsSourcesDialog
import com.music.bitchord.ui.tv.dialogs.TvMusicQualityDialog
import com.music.bitchord.ui.tv.dialogs.TvRefreshRateDialog
import com.music.bitchord.ui.tv.dialogs.TvScrobbleDialog
import com.music.bitchord.ui.tv.dialogs.TvVideoQualityDialog
import com.music.bitchord.ui.tv.player.tvVideoQualityLabel
import com.music.bitchord.ui.player.MusicVideoEngine
import com.music.bitchord.ui.tv.TvVideoProfile
import com.music.bitchord.data.settings.TvPlayerStyle
import com.music.bitchord.ui.tv.dialogs.TvThemeDialog
import com.music.bitchord.ui.tv.dialogs.TvUpdateDialog
import com.music.bitchord.ui.tv.display.TvRefreshRateController
import com.music.bitchord.ui.tv.personalization.AppThemeOption
import com.music.bitchord.ui.tv.theme.TvDimensions
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Discord Rich Presence is hidden on TV for now; TvDiscordDialog is kept for when it returns.
private enum class SettingsSheet {
    Theme,
    RefreshRate,
    Equalizer,
    MusicQuality,
    VideoQuality,
    Connect,
    GuestWeb,
    Scrobbling,
    LyricsSources,
    Update,
    About,
    KaraokeServerSearch,
    KaraokeServerToken,
}

private const val DefaultBlurb = "Playback, sound and display preferences for BitChord on this TV."

/** Isolated so D-pad focus changing the description never recomposes the settings list. */
@Composable
private fun TvSettingsBlurbPane(
    blurbProvider: () -> String,
    modifier: Modifier = Modifier,
) {
    val blurb = blurbProvider()
    val reduceAnimation = com.music.bitchord.ui.tv.LocalTvPerformance.current.reduceAnimation
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TvAppMark(size = 120.dp)
        Spacer(modifier = Modifier.height(22.dp))
        if (reduceAnimation) {
            Text(
                text = blurb,
                style = TvType.Callout,
                color = TvGlass.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 272.dp),
            )
        } else {
            AnimatedContent(
                targetState = blurb,
                transitionSpec = { fadeIn().togetherWith(fadeOut()) },
                label = "settingsBlurb",
            ) { text ->
                Text(
                    text = text,
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 272.dp),
                )
            }
        }
    }
}

/**
 * Settings, as tvOS lays it out: the app on the left with a plain description of
 * whatever row has focus, the grouped rows on the right. Values are written out
 * ("On", "6 s") and change in place on select; rows that need a choice open one.
 */
@OptIn(UnstableApi::class)
@Composable
fun TvSettingsScreen(
    viewModel: MainViewModel,
    onOpenAccount: () -> Unit,
    onRunSetupAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TvChromePinned()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val karaokeServerUrl by TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val karaokeServerToken by TvSettings.karaokeServerToken.collectAsStateWithLifecycle()
    val hasRemoteKaraoke = karaokeServerUrl.isNotBlank()

    var cacheUsedText by remember { mutableStateOf("Calculating…") }
    var cacheCleared by remember { mutableStateOf(false) }
    var karaokeTestStatus by remember { mutableStateOf<String?>(null) }
    var karaokeTesting by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val bytes = withContext(Dispatchers.IO) { AudioCache.usedBytes() }
        cacheUsedText = formatCacheBytes(bytes)
    }

    var blurb by remember { mutableStateOf(DefaultBlurb) }
    var sheet by remember { mutableStateOf<SettingsSheet?>(null) }
    val update by AppUpdateChecker.available.collectAsStateWithLifecycle()

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(top = TvDimensions.ContentTop),
    ) {
        TvSettingsBlurbPane(
            blurbProvider = { blurb },
            modifier = Modifier
                .weight(0.42f)
                .fillMaxHeight()
                .padding(horizontal = 32.dp),
        )

        LazyColumn(
            modifier = Modifier
                .weight(0.58f)
                .fillMaxHeight(),
            contentPadding = PaddingValues(end = TvDimensions.SafeMarginHorizontal, bottom = 38.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(key = "hdr_account", contentType = "header") { TvListHeader("Account") }
            item(key = "account", contentType = "row") {
                val signedIn by viewModel.signedIn.collectAsStateWithLifecycle()
                val account by viewModel.account.collectAsStateWithLifecycle()
                TvListRow(
                    title = "YouTube Music",
                    value = if (signedIn) account?.name ?: "Signed In" else "Sign In",
                    onFocused = { blurb = "Your library, playlists and recommendations come from this account." },
                    onClick = onOpenAccount,
                )
            }

            item(key = "hdr_playback", contentType = "header") { TvListHeader("Playback") }
            item(key = "music_quality", contentType = "row") {
                val musicQuality by AppSettings.audioQualityWifi.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Music Quality",
                    value = musicQuality.label,
                    onFocused = { blurb = "Audio streaming quality ceiling for music on this TV." },
                    onClick = { sheet = SettingsSheet.MusicQuality },
                )
            }
            item(key = "youtube_premium_audio", contentType = "row") {
                val ytPremium by AppSettings.youtubePremiumAudio.collectAsStateWithLifecycle()
                TvListRow(
                    title = "YouTube Premium Audio",
                    value = onOff(ytPremium),
                    onFocused = { blurb = "Requests ~256 kbps Opus audio when signed in with a YouTube Premium account." },
                    onClick = {
                        AppSettings.setYoutubePremiumAudio(!ytPremium)
                        StreamResolver.forgetResolved()
                    },
                )
            }
            item(key = "video_quality", contentType = "row") {
                val videoQuality by MusicVideoEngine.quality.collectAsStateWithLifecycle()
                val profile = remember(context) { TvVideoProfile.cached ?: TvVideoProfile.resolve(context) }
                val label = videoQuality.held?.let(::tvVideoQualityLabel)
                    ?: "Auto · Up to ${tvVideoQualityLabel(profile.autoHeightCap)}"
                TvListRow(
                    title = "Video Quality",
                    value = label,
                    onFocused = { blurb = "Preferred playback resolution for music videos. This TV supports up to ${tvVideoQualityLabel(profile.autoHeightCap)}." },
                    onClick = { sheet = SettingsSheet.VideoQuality },
                )
            }
            item(key = "automix", contentType = "row") {
                val automix by AppSettings.smartFadeEnabled.collectAsStateWithLifecycle()
                val automixModels by AutomixModels.state.collectAsStateWithLifecycle()
                val stemPlaybackActive by RemoteKaraokeClient.stemPlaybackActive.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Automix",
                    // Its models are fetched on first use; until then songs crossfade normally.
                    value = when (val models = automixModels) {
                        is AutomixModels.State.Downloading ->
                            if (automix) "Downloading ${(models.fraction * 100).toInt()}%" else onOff(false)
                        AutomixModels.State.Failed ->
                            if (automix) "Download failed" else onOff(false)
                        else -> if (automix && stemPlaybackActive) "Paused (Karaoke)" else onOff(automix)
                    },
                    onFocused = {
                        blurb = if (automix && stemPlaybackActive) {
                            "Paused automatically while Karaoke or a stem track is playing. Resumes on regular songs."
                        } else {
                            "Blends one song into the next, matched to their tempo. Automatically pauses during Karaoke."
                        }
                    },
                    onClick = {
                        val enable = !automix
                        if (enable) {
                            AutomixModels.install(context.applicationContext)
                        }
                        AppSettings.setSmartFadeEnabled(enable)
                    },
                )
            }
            item(key = "prefer_music_only", contentType = "row") {
                val preferMusicOnly by AppSettings.preferMusicOnly.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Prefer Music Only",
                    value = onOff(preferMusicOnly),
                    onFocused = {
                        blurb = "Hides music videos across the app and Guest Web, and plays official audio tracks instead for accurate lyrics."
                    },
                    onClick = {
                        val next = !preferMusicOnly
                        AppSettings.setPreferMusicOnly(next)
                        if (next) {
                            TvSettings.setTvVersionMode(com.music.bitchord.data.settings.TvVersionMode.AUTO)
                        }
                        com.music.bitchord.ui.tv.guest.TvGuestBridge.pushSettingsUpdate()
                    },
                )
            }
            item(key = "hdr_karaoke_server", contentType = "header") { TvListHeader("Karaoke Server") }
            item(key = "remote_karaoke", contentType = "row") {
                val karaokeFeature by AppSettings.karaokeFeature.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Remote Karaoke",
                    value = if (!hasRemoteKaraoke) "Find server" else onOff(karaokeFeature),
                    onFocused = {
                        blurb = if (hasRemoteKaraoke) {
                            "Streams 4-channel dual-stem audio from your Karaoke Docker server with zero ONNX/FFT load on this TV."
                        } else {
                            "Karaoke runs only on a remote Docker server. Select to search your local network or enter a host."
                        }
                    },
                    onClick = {
                        if (!hasRemoteKaraoke) {
                            sheet = SettingsSheet.KaraokeServerSearch
                        } else {
                            val enable = !karaokeFeature
                            AppSettings.setKaraokeFeature(enable)
                            if (!enable) AppSettings.karaokeEnabled.value = false
                        }
                    },
                )
            }
            item(key = "karaoke_server_url", contentType = "row") {
                TvListRow(
                    title = "Server",
                    value = karaokeServerUrl.ifBlank { "Search or enter host" },
                    onFocused = {
                        blurb = "Search your local network for a BitChord Karaoke Docker server, or enter a host manually."
                    },
                    onClick = { sheet = SettingsSheet.KaraokeServerSearch },
                )
            }
            item(key = "karaoke_server_token", contentType = "row") {
                TvListRow(
                    title = "API Token",
                    value = if (karaokeServerToken.isNotBlank()) "Set" else "None",
                    onFocused = {
                        blurb = "Optional Bearer token sent when KARAOKE_API_TOKEN is configured on the server."
                    },
                    onClick = { sheet = SettingsSheet.KaraokeServerToken },
                )
            }
            if (hasRemoteKaraoke) {
                item(key = "karaoke_preload_count", contentType = "row") {
                    val karaokePreloadCount by TvSettings.karaokePreloadCount.collectAsStateWithLifecycle()
                    TvListRow(
                        title = "Preload Upcoming Songs",
                        value = when (karaokePreloadCount) {
                            0 -> "Off"
                            1 -> "1 song"
                            else -> "$karaokePreloadCount songs"
                        },
                        onFocused = {
                            blurb = "Pre-separates upcoming queued tracks on your Karaoke server for instant Next switching."
                        },
                        onClick = {
                            TvSettings.setKaraokePreloadCount(
                                when (karaokePreloadCount) {
                                    0 -> 1
                                    1 -> 2
                                    2 -> 3
                                    3 -> 5
                                    else -> 0
                                },
                            )
                        },
                    )
                }
                item(key = "karaoke_always_wait", contentType = "row") {
                    val karaokeAlwaysWait by TvSettings.karaokeAlwaysWait.collectAsStateWithLifecycle()
                    TvListRow(
                        title = "Always Wait for Karaoke",
                        value = onOff(karaokeAlwaysWait),
                        onFocused = {
                            blurb = "Holds playback until the Karaoke track is ready instead of starting the normal vocal mix first."
                        },
                        onClick = {
                            TvSettings.setKaraokeAlwaysWait(!karaokeAlwaysWait)
                        },
                    )
                }
            }
            item(key = "karaoke_server_test", contentType = "row") {
                TvListRow(
                    title = "Test Connection",
                    enabled = hasRemoteKaraoke && !karaokeTesting,
                    value = when {
                        karaokeTesting -> "Testing…"
                        karaokeTestStatus != null -> karaokeTestStatus
                        else -> if (hasRemoteKaraoke) "Run" else "Set URL first"
                    },
                    onFocused = {
                        blurb = karaokeTestStatus ?: "Checks GET /v1/health on your Karaoke server and reports backend name and latency."
                    },
                    onClick = {
                        if (!hasRemoteKaraoke || karaokeTesting) return@TvListRow
                        karaokeTesting = true
                        karaokeTestStatus = "Testing…"
                        scope.launch {
                            val result = RemoteKaraokeClient.checkHealth(karaokeServerUrl, karaokeServerToken)
                            karaokeTesting = false
                            val summary = result.fold(
                                onSuccess = { info -> "OK · ${info.backend} (${info.latencyMs} ms)" },
                                onFailure = { err -> "Failed: ${err.message ?: "unreachable"}" },
                            )
                            karaokeTestStatus = summary
                            blurb = summary
                        }
                    },
                )
            }
            item(key = "crossfade", contentType = "row") {
                val crossfade by AppSettings.crossfadeSeconds.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Crossfade",
                    value = if (crossfade > 0) "$crossfade s" else "Off",
                    onFocused = { blurb = "Fades each song out as the next one fades in. Select to change the length." },
                    onClick = {
                        AppSettings.setCrossfadeSeconds(
                            when (crossfade) {
                                0 -> 3
                                3 -> 6
                                6 -> 10
                                else -> 0
                            },
                        )
                    },
                )
            }
            item(key = "autoplay", contentType = "row") {
                val autoplay by AppSettings.autoplay.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Autoplay",
                    value = onOff(autoplay),
                    onFocused = { blurb = "When the queue ends, keeps playing music similar to what you were listening to." },
                    onClick = { AppSettings.setAutoplay(!autoplay) },
                )
            }
            item(key = "skip_silence", contentType = "row") {
                val skipSilence by AppSettings.skipSilence.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Skip Silence",
                    value = onOff(skipSilence),
                    onFocused = { blurb = "Skips over silent stretches at the start and end of songs." },
                    onClick = { AppSettings.setSkipSilence(!skipSilence) },
                )
            }

            item(key = "hdr_sound", contentType = "header") { TvListHeader("Sound") }
            item(key = "equalizer", contentType = "row") {
                val eqEnabled by AppSettings.equalizerEnabled.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Equalizer",
                    value = onOff(eqEnabled),
                    onFocused = { blurb = "Shape the sound with presets or seven bands of your own." },
                    onClick = { sheet = SettingsSheet.Equalizer },
                )
            }
            item(key = "spatial_audio", contentType = "row") {
                val spatial by TvSettings.spatialAudioEnabled.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Spatial Audio",
                    value = onOff(spatial),
                    onFocused = { blurb = "Widens stereo music using the TV's audio virtualizer, where it has one." },
                    onClick = {
                        TvSettings.setSpatialAudioEnabled(!spatial)
                        TvSpatialAudioEngine.setEnabled(!spatial)
                    },
                )
            }
            item(key = "sound_check", contentType = "row") {
                val loudness by AppSettings.loudnessNormalization.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Sound Check",
                    value = onOff(loudness),
                    onFocused = { blurb = "Plays every song at the same perceived loudness." },
                    onClick = { AppSettings.setLoudnessNormalization(!loudness) },
                )
            }
            item(key = "usb_dac", contentType = "row") {
                val usbDac by AppSettings.preferUsbDac.collectAsStateWithLifecycle()
                TvListRow(
                    title = "USB DAC",
                    value = onOff(usbDac),
                    onFocused = { blurb = "Sends audio straight to a connected USB DAC, unchanged, when one is attached." },
                    onClick = { AppSettings.setPreferUsbDac(!usbDac) },
                )
            }

            item(key = "hdr_now_playing", contentType = "header") { TvListHeader("Now Playing") }
            item(key = "now_playing_popup", contentType = "row") {
                val nowPlayingPopup by TvSettings.tvNowPlayingPopupEnabled.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Now Playing Popup",
                    value = onOff(nowPlayingPopup),
                    onFocused = { blurb = "Shows a compact Now Playing and live lyrics popup while browsing for more songs." },
                    onClick = { TvSettings.setTvNowPlayingPopupEnabled(!nowPlayingPopup) },
                )
            }
            item(key = "synced_lyrics", contentType = "row") {
                val syncedLyrics by AppSettings.syncedLyrics.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Synced Lyrics",
                    value = onOff(syncedLyrics),
                    onFocused = { blurb = "Lyrics that follow along with the song, line by line." },
                    onClick = { AppSettings.setSyncedLyrics(!syncedLyrics) },
                )
            }
            item(key = "lyrics_sources", contentType = "row") {
                val lyricsSources by AppSettings.lyricsSources.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Lyrics Sources",
                    value = "${lyricsSources.size} On",
                    onFocused = { blurb = "Choose which lyric databases to ask, and in what order." },
                    onClick = { sheet = SettingsSheet.LyricsSources },
                )
            }
            item(key = "motion_artwork", contentType = "row") {
                val canvas by AppSettings.animatedCanvas.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Motion Artwork",
                    value = onOff(canvas),
                    onFocused = { blurb = "Plays a song's looping video artwork behind the player, when it has one." },
                    onClick = { AppSettings.setAnimatedCanvas(!canvas) },
                )
            }
            item(key = "motion_artwork_lyrics", contentType = "row") {
                val lyricsCanvas by TvSettings.tvLyricsCanvasEnabled.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Motion Artwork in Lyrics",
                    value = onOff(lyricsCanvas),
                    onFocused = { blurb = "Keeps the video artwork playing behind full-screen lyrics." },
                    onClick = { TvSettings.setTvLyricsCanvasEnabled(!lyricsCanvas) },
                )
            }
            item(key = "nerd_stats", contentType = "row") {
                val nerdStats by AppSettings.showNerdStats.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Stats for Nerds",
                    value = onOff(nerdStats),
                    onFocused = { blurb = "Shows the codec, bitrate and sample rate of what's playing." },
                    onClick = { AppSettings.setShowNerdStats(!nerdStats) },
                )
            }

            item(key = "hdr_display", contentType = "header") { TvListHeader("Display") }
            item(key = "appearance", contentType = "row") {
                val themeId by TvSettings.tvTheme.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Appearance",
                    value = AppThemeOption.fromId(themeId).title,
                    onFocused = { blurb = "The background behind BitChord's pages." },
                    onClick = { sheet = SettingsSheet.Theme },
                )
            }
            item(key = "player_background", contentType = "row") {
                val playerStyle by TvSettings.tvPlayerStyle.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Player Background",
                    value = playerStyle.label,
                    onFocused = { blurb = "What Now Playing shows behind the song: the artwork's colours, or AMOLED's pure black." },
                    onClick = {
                        val styles = TvPlayerStyle.entries
                        TvSettings.setTvPlayerStyle(styles[(playerStyle.ordinal + 1) % styles.size])
                    },
                )
            }
            item(key = "interface_size", contentType = "row") {
                val uiScale by TvSettings.tvUiScale.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Interface Size",
                    value = "${(uiScale * 100).toInt()}%",
                    onFocused = { blurb = "Makes everything larger or smaller. Select to step through sizes." },
                    onClick = {
                        val steps = listOf(0.8f, 0.9f, 1f, 1.1f, 1.2f, 1.3f)
                        val next = steps.firstOrNull { it > uiScale + 0.01f } ?: steps.first()
                        TvSettings.setTvUiScale(next)
                    },
                )
            }
            item(key = "refresh_rate", contentType = "row") {
                val refreshRate by TvRefreshRateController.preference.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Refresh Rate",
                    value = refreshRate.label.substringBefore(" ("),
                    onFocused = { blurb = "How often the screen redraws while you browse." },
                    onClick = { sheet = SettingsSheet.RefreshRate },
                )
            }
            item(key = "reduce_motion", contentType = "row") {
                val reduceMotion by AppSettings.reduceAnimation.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Reduce Motion",
                    value = onOff(reduceMotion),
                    onFocused = { blurb = "Calms the moving background and other decorative animation." },
                    onClick = { AppSettings.setReduceAnimation(!reduceMotion) },
                )
            }
            item(key = "reduce_transparency", contentType = "row") {
                val reduceTransparency by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Reduce Transparency",
                    value = onOff(reduceTransparency),
                    onFocused = { blurb = "Replaces blurred backgrounds with solid ones. Helps on slower TVs." },
                    onClick = { AppSettings.setReduceDynamicBlur(!reduceTransparency) },
                )
            }

            item(key = "hdr_storage", contentType = "header") { TvListHeader("Storage") }
            item(key = "audio_cache_limit", contentType = "row") {
                val audioCacheLimit by AppSettings.audioCacheLimitBytes.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Audio Cache Limit",
                    value = formatCacheLimit(audioCacheLimit),
                    onFocused = { blurb = "Maximum space reserved for cached audio on this TV. Select to step through sizes." },
                    onClick = {
                        val steps = listOf(64L, 128L, 256L, 512L, 1024L).map { it * 1024L * 1024L }
                        val next = steps.firstOrNull { it > audioCacheLimit } ?: steps.first()
                        AppSettings.setAudioCacheLimitBytes(next)
                    },
                )
            }
            item(key = "clear_cache", contentType = "row") {
                TvListRow(
                    title = "Clear Cache",
                    value = if (cacheCleared) "Cleared" else cacheUsedText,
                    onFocused = { blurb = "Clears cached audio, motion artwork clips and images to free storage." },
                    onClick = {
                        cacheCleared = false
                        scope.launch(Dispatchers.IO) {
                            val loader = SingletonImageLoader.get(context)
                            loader.memoryCache?.clear()
                            loader.diskCache?.clear()
                            CanvasCache.clear()
                        }
                        AudioCache.clear {
                            cacheUsedText = "0 MB"
                            cacheCleared = true
                        }
                    },
                )
            }

            item(key = "hdr_connections", contentType = "header") { TvListHeader("Connections") }
            item(key = "bitchord_connect", contentType = "row") {
                val connectEnabled by LanConnect.enabled.collectAsStateWithLifecycle()
                val connectPeers by LanConnect.peers.collectAsStateWithLifecycle()
                val connectPaired by LanConnect.paired.collectAsStateWithLifecycle()
                val connectSpeakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()
                val connectName by LanConnect.name.collectAsStateWithLifecycle()
                val activeSpeakerName = connectSpeakerPeer?.let { id ->
                    connectPeers.firstOrNull { it.id == id }?.name
                        ?: connectPaired.firstOrNull { it.id == id }?.name
                }
                TvListRow(
                    title = "BitChord Connect",
                    value = when {
                        !connectEnabled -> "Off"
                        activeSpeakerName != null -> "Playing on $activeSpeakerName"
                        connectPeers.isNotEmpty() -> "Connected (${connectPeers.size})"
                        connectPaired.isNotEmpty() -> "${connectPaired.size} Paired"
                        else -> "Ready · $connectName"
                    },
                    onFocused = { blurb = "Find and pair with BitChord on your phone over the same Wi-Fi, hotspot, or USB tether." },
                    onClick = { sheet = SettingsSheet.Connect },
                )
            }
            item(key = "guest_karaoke_web", contentType = "row") {
                val guestWebEnabled by TvSettings.guestWebEnabled.collectAsStateWithLifecycle()
                val guestWebUrl by TvSettings.guestWebUrl.collectAsStateWithLifecycle()
                val guestConnected by com.music.bitchord.ui.tv.guest.TvGuestBridge.connected.collectAsStateWithLifecycle()
                val guestCount by com.music.bitchord.ui.tv.guest.TvGuestBridge.guestCount.collectAsStateWithLifecycle()
                TvListRow(
                    title = "Guest Karaoke Web",
                    value = when {
                        !guestWebEnabled -> "Off"
                        guestConnected && guestCount > 0 -> "Connected ($guestCount)"
                        guestConnected -> "Ready"
                        guestWebUrl.isBlank() && com.music.bitchord.ui.tv.guest.TvGuestBridge.deriveGuestUrlFromKaraoke(karaokeServerUrl).isBlank() -> "Find Server"
                        else -> "Connecting…"
                    },
                    onFocused = { blurb = "Let guests scan a QR code to search, preview lyrics and audio, and add songs from their phone." },
                    onClick = { sheet = SettingsSheet.GuestWeb },
                )
            }
            item(key = "scrobbling", contentType = "row") {
                TvListRow(
                    title = "Scrobbling",
                    onFocused = { blurb = "Last.fm and ListenBrainz." },
                    onClick = { sheet = SettingsSheet.Scrobbling },
                )
            }

            item(key = "hdr_general", contentType = "header") { TvListHeader("General") }
            if (update != null) {
                item(key = "software_update", contentType = "row") {
                    TvListRow(
                        title = "Software Update",
                        value = "${update?.version.orEmpty()} Available",
                        onFocused = { blurb = "Download and install the new version of BitChord for TV." },
                        onClick = { sheet = SettingsSheet.Update },
                    )
                }
            }
            item(key = "set_up_again", contentType = "row") {
                TvListRow(
                    title = "Set Up Again",
                    onFocused = { blurb = "Go through the first-time setup again." },
                    onClick = onRunSetupAgain,
                )
            }
            item(key = "about", contentType = "row") {
                TvListRow(
                    title = "About",
                    value = BuildConfig.VERSION_NAME,
                    onFocused = { blurb = DefaultBlurb },
                    onClick = { sheet = SettingsSheet.About },
                )
            }
        }
    }

    when (sheet) {
        SettingsSheet.Theme -> TvThemeDialog(onDismiss = { sheet = null })
        SettingsSheet.RefreshRate -> TvRefreshRateDialog(onDismiss = { sheet = null })
        SettingsSheet.Equalizer -> TvEqualizerDialog(onDismiss = { sheet = null })
        SettingsSheet.MusicQuality -> TvMusicQualityDialog(onDismiss = { sheet = null })
        SettingsSheet.VideoQuality -> TvVideoQualityDialog(onDismiss = { sheet = null })
        SettingsSheet.Connect -> TvConnectSettingsDialog(onDismiss = { sheet = null })
        SettingsSheet.GuestWeb -> com.music.bitchord.ui.tv.dialogs.TvGuestWebSettingsDialog(onDismiss = { sheet = null })
        SettingsSheet.Scrobbling -> TvScrobbleDialog(onDismiss = { sheet = null })
        SettingsSheet.LyricsSources -> TvLyricsSourcesDialog(onDismiss = { sheet = null })
        SettingsSheet.Update -> update?.let { TvUpdateDialog(update = it, onDismiss = { sheet = null }) }
        SettingsSheet.About -> TvAboutDialog(onDismiss = { sheet = null })
        SettingsSheet.KaraokeServerSearch -> TvKaraokeServerDialog(
            initialUrl = karaokeServerUrl,
            token = karaokeServerToken,
            onSelectServer = { server ->
                TvSettings.setKaraokeServerUrl(server.url)
                AppSettings.setKaraokeFeature(true)
                val summary = if (server.requiresAuth) {
                    "Auth required — set API Token"
                } else {
                    "OK · ${server.backend} (${server.latencyMs} ms)"
                }
                karaokeTestStatus = summary
                blurb = summary
                sheet = null
            },
            onSaveManual = { value ->
                TvSettings.setKaraokeServerUrl(value)
                AppSettings.setKaraokeFeature(true)
                karaokeTestStatus = null
                sheet = null
            },
            onDisconnect = {
                TvSettings.setKaraokeServerUrl("")
                AppSettings.karaokeEnabled.value = false
                karaokeTestStatus = null
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        SettingsSheet.KaraokeServerToken -> TvKaraokeTextDialog(
            title = "Karaoke API Token",
            message = "Optional Bearer token matching KARAOKE_API_TOKEN on the server.",
            placeholder = "Leave blank if no token",
            initialValue = karaokeServerToken,
            onSave = { value ->
                TvSettings.setKaraokeServerToken(value)
                karaokeTestStatus = null
                sheet = null
            },
            onClear = {
                TvSettings.setKaraokeServerToken("")
                karaokeTestStatus = null
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
}

private fun onOff(value: Boolean) = if (value) "On" else "Off"

@Composable
private fun TvKaraokeServerDialog(
    initialUrl: String,
    token: String,
    onSelectServer: (com.music.bitchord.playback.karaoke.DiscoveredKaraokeServer) -> Unit,
    onSaveManual: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var searchEpoch by remember { mutableStateOf(0) }
    var discovery by remember {
        mutableStateOf(
            KaraokeDiscoveryState(
                scanning = true,
                scanned = 0,
                total = 0,
                servers = emptyList(),
            ),
        )
    }
    var showManualInput by remember { mutableStateOf(false) }
    var manualHost by remember(initialUrl) { mutableStateOf(initialUrl) }

    LaunchedEffect(searchEpoch, token, initialUrl) {
        discovery = KaraokeDiscoveryState(scanning = true, scanned = 0, total = 0, servers = emptyList())
        RemoteKaraokeDiscovery.discover(
            context = context,
            token = token,
            extraCandidateUrls = listOfNotNull(initialUrl.takeIf { it.isNotBlank() }),
        ).collect { state ->
            discovery = state
        }
    }

    LaunchedEffect(discovery.scanning, discovery.servers.isEmpty()) {
        if (!discovery.scanning && discovery.servers.isEmpty()) {
            showManualInput = true
        }
    }

    val saveManual = {
        val cleaned = manualHost.trim()
        if (cleaned.isNotEmpty()) onSaveManual(cleaned)
    }

    TvDialog(
        title = "Find Karaoke Server",
        message = "Searching your local network for BitChord Karaoke servers.",
        onDismissRequest = onDismiss,
        width = 512.dp,
    ) {
        if (discovery.scanning) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(bottom = 14.dp),
            ) {
                TvActivityIndicator(size = 18.dp)
                Text(
                    text = if (discovery.total > 0) {
                        "Searching local network… (${discovery.scanned}/${discovery.total})"
                    } else {
                        "Searching local network…"
                    },
                    style = TvType.Callout,
                    color = TvGlass.TextSecondary,
                )
            }
        }

        if (discovery.servers.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items(discovery.servers, key = { it.url }) { server ->
                    val isCurrent = server.url == initialUrl
                    val subtitle = if (server.requiresAuth) {
                        "Authentication required · ${server.latencyMs} ms"
                    } else {
                        "${server.backend} · ${server.cachedTracks} cached · ${server.latencyMs} ms"
                    }
                    TvListRow(
                        title = "${server.host}:${server.port}",
                        subtitle = subtitle,
                        trailingIcon = if (isCurrent) Icons.Rounded.Check else null,
                        modifier = if (server == discovery.servers.first() && !showManualInput) {
                            Modifier.tvInitialFocus()
                        } else {
                            Modifier
                        },
                        onClick = { onSelectServer(server) },
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        } else if (!discovery.scanning) {
            Text(
                text = "No Karaoke servers found on your local network. Enter a host or IP below.",
                style = TvType.Callout,
                color = TvGlass.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 14.dp),
            )
        }

        if (showManualInput) {
            TvTextField(
                value = manualHost,
                onValueChange = { manualHost = it },
                placeholder = "192.168.1.50:8765 or https://…",
                capitalization = KeyboardCapitalization.None,
                imeAction = ImeAction.Done,
                onImeAction = saveManual,
                modifier = if (discovery.servers.isEmpty()) Modifier.tvInitialFocus() else Modifier,
            )
            Spacer(modifier = Modifier.height(10.dp))
            TvDialogButton(
                text = "Save Host",
                enabled = manualHost.isNotBlank(),
                onClick = saveManual,
            )
            Spacer(modifier = Modifier.height(6.dp))
        } else {
            TvDialogButton(
                text = "Enter Host Manually",
                onClick = { showManualInput = true },
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        TvDialogButton(
            text = "Search Again",
            enabled = !discovery.scanning,
            onClick = { searchEpoch++ },
        )
        if (initialUrl.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(
                text = "Disconnect Server",
                destructive = true,
                onClick = onDisconnect,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        TvDialogButton(text = "Cancel", onClick = onDismiss)
    }
}

@Composable
private fun TvKaraokeTextDialog(
    title: String,
    message: String,
    placeholder: String,
    initialValue: String,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(initialValue) { mutableStateOf(initialValue) }
    TvDialog(title = title, message = message, onDismissRequest = onDismiss) {
        TvTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = placeholder,
            capitalization = KeyboardCapitalization.None,
            imeAction = ImeAction.Done,
            onImeAction = { onSave(text) },
            modifier = Modifier.tvInitialFocus(),
        )
        Spacer(modifier = Modifier.height(16.dp))
        TvDialogButton(text = "Save", onClick = { onSave(text) })
        if (initialValue.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            TvDialogButton(text = "Clear", onClick = onClear)
        }
        Spacer(modifier = Modifier.height(6.dp))
        TvDialogButton(text = "Cancel", onClick = onDismiss)
    }
}

private fun formatCacheBytes(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes >= 1024L * 1024L * 1024L -> {
        val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        String.format(Locale.US, "%.1f GB", gb)
    }
    else -> {
        val mb = (bytes / (1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
        "$mb MB"
    }
}

private fun formatCacheLimit(bytes: Long): String = when {
    bytes >= AppSettings.UNLIMITED_CACHE_LIMIT_BYTES -> "Unlimited"
    bytes >= 1024L * 1024L * 1024L -> {
        val gb = bytes / (1024L * 1024L * 1024L)
        if (bytes % (1024L * 1024L * 1024L) == 0L) "$gb GB"
        else String.format(Locale.US, "%.1f GB", bytes.toDouble() / (1024.0 * 1024.0 * 1024.0))
    }
    else -> "${(bytes / (1024L * 1024L)).coerceAtLeast(0L)} MB"
}

package com.music.bitchord.ui.tv.dialogs

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OndemandVideo
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.PlaylistPrivacy
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.SleepTimer
import com.music.bitchord.playback.beginRadioQueue
import com.music.bitchord.playback.commitRadioQueue
import com.music.bitchord.ui.tv.player.playTvSongs
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.MusicVideoEngine
import com.music.bitchord.ui.tv.TvVideoProfile
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvArtwork
import com.music.bitchord.ui.tv.components.TvDialog
import com.music.bitchord.ui.tv.components.TvDialogButton
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.TvSongRow
import com.music.bitchord.ui.tv.components.TvTextField
import com.music.bitchord.ui.tv.components.tvInitialFocus
import com.music.bitchord.ui.tv.player.tvVideoQualityLabel
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlinx.coroutines.launch

/**
 * A song's actions from anywhere outside the player: works out whether it's
 * liked and where its album and artist pages are, then shows the menu.
 */
@Composable
fun TvSongMenu(
    song: Song,
    viewModel: MainViewModel,
    mediaController: MediaController?,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
    onDismiss: () -> Unit,
) {
    val overrides by LikeState.overrides.collectAsStateWithLifecycle()
    val isLiked = overrides[song.videoId] == LikeStatus.LIKE
    TvSongActionMenuDialog(
        song = song,
        isLiked = isLiked,
        viewModel = viewModel,
        mediaController = mediaController,
        onToggleLike = { viewModel.toggleLike(song.videoId) },
        onOpenAlbum = song.albumId?.let { id ->
            { _: String -> onNavigateToDetail(id, song.albumName.orEmpty(), song.artist, song.thumbnailUrl, BrowseType.ALBUM) }
        },
        onOpenArtist = song.artistId?.let { id ->
            { _: String -> onNavigateToDetail(id, song.artist, "", null, BrowseType.ARTIST) }
        },
        onDismiss = onDismiss,
    )
}

/**
 * The tvOS action sheet for a track: the song itself at the top, then a short
 * list of plain actions — one line each, a glyph on the right, the white
 * platter on whichever has focus.
 */
@Composable
fun TvSongActionMenuDialog(
    song: Song,
    isLiked: Boolean,
    viewModel: MainViewModel,
    mediaController: MediaController?,
    onToggleLike: () -> Unit,
    onOpenAlbum: ((String) -> Unit)? = null,
    onOpenArtist: ((String) -> Unit)? = null,
    onToggleVersion: (() -> Unit)? = null,
    isVideoVersion: Boolean = song.isVideo,
    versionMissing: Boolean = false,
    showVideoQuality: Boolean = false,
    onOpenDevices: (() -> Unit)? = null,
    devicesValue: String? = null,
    guestQrVisible: Boolean = false,
    onToggleGuestQr: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var sheet by remember { mutableStateOf(SongSheet.Actions) }
    val sleepDeadline by SleepTimer.deadline.collectAsStateWithLifecycle()
    val sleepAfterTrack by SleepTimer.afterTrack.collectAsStateWithLifecycle()
    val nerdStats by AppSettings.showNerdStats.collectAsStateWithLifecycle()
    val karaokeFeature by AppSettings.karaokeFeature.collectAsStateWithLifecycle()
    val karaokeEnabled by AppSettings.karaokeEnabled.collectAsStateWithLifecycle()
    val karaokeServerUrl by TvSettings.karaokeServerUrl.collectAsStateWithLifecycle()
    val videoQuality by MusicVideoEngine.quality.collectAsStateWithLifecycle()
    val musicQuality by AppSettings.audioQualityWifi.collectAsStateWithLifecycle()
    val hasRemoteKaraoke = karaokeServerUrl.isNotBlank()

    when (sheet) {
        SongSheet.Playlist -> {
            TvAddToPlaylistDialog(song = song, viewModel = viewModel, onDismiss = onDismiss)
            return
        }
        SongSheet.Sleep -> {
            TvSleepTimerDialog(onDismiss = onDismiss)
            return
        }
        SongSheet.Equalizer -> {
            TvEqualizerDialog(onDismiss = onDismiss)
            return
        }
        SongSheet.MusicQuality -> {
            TvMusicQualityDialog(onDismiss = onDismiss)
            return
        }
        SongSheet.VideoQuality -> {
            TvVideoQualityDialog(onDismiss = onDismiss)
            return
        }
        SongSheet.Actions -> Unit
    }

    TvDialog(title = song.title, message = song.artist.ifBlank { null }, onDismissRequest = onDismiss) {
        TvArtwork(
            url = song.thumbnailUrl,
            px = 320,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier
                .padding(bottom = 18.dp)
                .size(77.dp),
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 288.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(contentType = "action") {
                TvListRow(
                    title = "Play Next",
                    trailingIcon = Icons.AutoMirrored.Rounded.QueueMusic,
                    modifier = Modifier.tvInitialFocus(),
                    onClick = {
                        mediaController?.let {
                            if (it.mediaItemCount == 0) {
                                viewModel.viewModelScope.launch { it.playTvSongs(listOf(song), 0) }
                            } else {
                                val insertAt = (it.currentMediaItemIndex + 1).coerceIn(0, it.mediaItemCount)
                                it.addMediaItem(insertAt, song.toMediaItem())
                            }
                        }
                        Toast.makeText(context, "Playing next: ${song.title}", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Add to Queue",
                    trailingIcon = Icons.Rounded.PlaylistPlay,
                    onClick = {
                        mediaController?.let {
                            if (it.mediaItemCount == 0) {
                                viewModel.viewModelScope.launch { it.playTvSongs(listOf(song), 0) }
                            } else {
                                it.addMediaItem(song.toMediaItem())
                            }
                        }
                        Toast.makeText(context, "Added to queue: ${song.title}", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Start Station",
                    trailingIcon = Icons.Rounded.Radio,
                    onClick = {
                        val controller = mediaController
                        if (controller != null) viewModel.viewModelScope.launch { controller.startStation(song) }
                        onDismiss()
                    },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = if (isLiked) "Unlove" else "Love",
                    trailingIcon = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    onClick = {
                        onToggleLike()
                        onDismiss()
                    },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Add to Playlist…",
                    trailingIcon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                    onClick = { sheet = SongSheet.Playlist },
                )
            }
            if (onOpenAlbum != null) {
                item(contentType = "action") {
                    TvListRow(
                        title = "Go to Album",
                        trailingIcon = Icons.Rounded.Album,
                        onClick = {
                            onDismiss()
                            onOpenAlbum(song.albumId.orEmpty())
                        },
                    )
                }
            }
            if (onOpenArtist != null) {
                item(contentType = "action") {
                    TvListRow(
                        title = "Go to Artist",
                        trailingIcon = Icons.Rounded.Person,
                        onClick = {
                            onDismiss()
                            onOpenArtist(song.artistId.orEmpty())
                        },
                    )
                }
            }
            if (onToggleVersion != null) {
                item(contentType = "action") {
                    val versionTitle = when {
                        versionMissing && isVideoVersion -> "No Audio Version"
                        versionMissing -> "No Video Version"
                        isVideoVersion -> "Switch to Music Only"
                        else -> "Switch to Video"
                    }
                    TvListRow(
                        title = versionTitle,
                        trailingIcon = if (isVideoVersion) Icons.Rounded.MusicNote else Icons.Rounded.OndemandVideo,
                        enabled = !versionMissing,
                        onClick = {
                            onToggleVersion()
                            onDismiss()
                        },
                    )
                }
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Music Quality",
                    value = musicQuality.label,
                    trailingIcon = Icons.Rounded.HighQuality,
                    onClick = { sheet = SongSheet.MusicQuality },
                )
            }
            if (showVideoQuality || isVideoVersion) {
                item(contentType = "action") {
                    val qualityLabel = videoQuality.held?.let(::tvVideoQualityLabel)
                        ?: videoQuality.activeHeight?.let { "Auto (${tvVideoQualityLabel(it)})" }
                        ?: "Auto"
                    TvListRow(
                        title = "Video Quality",
                        value = qualityLabel,
                        trailingIcon = Icons.Rounded.OndemandVideo,
                        onClick = { sheet = SongSheet.VideoQuality },
                    )
                }
            }
            if (onOpenDevices != null) {
                item(contentType = "action") {
                    TvListRow(
                        title = "Devices",
                        value = devicesValue,
                        trailingIcon = Icons.Rounded.PhoneAndroid,
                        onClick = {
                            onDismiss()
                            onOpenDevices()
                        },
                    )
                }
            }
            if (onToggleGuestQr != null) {
                item(contentType = "action") {
                    TvListRow(
                        title = "Guest Karaoke QR",
                        value = if (guestQrVisible) "On" else "Off",
                        trailingIcon = Icons.Rounded.QrCode2,
                        onClick = {
                            onToggleGuestQr()
                            onDismiss()
                        },
                    )
                }
            }
            if (karaokeFeature && hasRemoteKaraoke) {
                item(contentType = "action") {
                    TvListRow(
                        title = "Karaoke Mode",
                        value = if (karaokeEnabled) "On" else "Off",
                        trailingIcon = Icons.Rounded.Mic,
                        onClick = {
                            AppSettings.karaokeEnabled.value = !karaokeEnabled
                            onDismiss()
                        },
                    )
                }
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Equalizer",
                    trailingIcon = Icons.Rounded.Equalizer,
                    onClick = { sheet = SongSheet.Equalizer },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Sleep Timer",
                    value = if (sleepDeadline != null || sleepAfterTrack) "On" else "Off",
                    trailingIcon = Icons.Rounded.Timer,
                    onClick = { sheet = SongSheet.Sleep },
                )
            }
            item(contentType = "action") {
                TvListRow(
                    title = "Stats for Nerds",
                    value = if (nerdStats) "On" else "Off",
                    trailingIcon = Icons.Rounded.Info,
                    onClick = { AppSettings.setShowNerdStats(!nerdStats) },
                )
            }
        }
    }
}

private enum class SongSheet { Actions, Playlist, Sleep, Equalizer, MusicQuality, VideoQuality }

/**
 * A station seeded from [song], as the phone builds one: YouTube's radio for
 * it, with the song itself first. If it's already the one playing, it keeps
 * playing and only the rest of the queue is replaced.
 */
private suspend fun MediaController.startStation(song: Song) {
    val related = YtMusicRepository.radio(song.videoId).getOrNull()
        ?.filterNot { it.videoId == song.videoId }
        ?: return
    beginRadioQueue()
    val index = currentMediaItemIndex
    if (index >= 0 && currentMediaItem?.mediaId == song.videoId) {
        if (index + 1 < mediaItemCount) removeMediaItems(index + 1, mediaItemCount)
        if (index > 0) removeMediaItems(0, index)
        addMediaItems(1, related.map { it.toMediaItem() })
    } else {
        playTvSongs(listOf(song) + related, 0)
    }
    commitRadioQueue()
}

/** Picks one of the account's playlists for the song, or names a new one for it. */
@Composable
fun TvAddToPlaylistDialog(
    song: Song,
    viewModel: MainViewModel,
    onDismiss: () -> Unit,
) {
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val loading by viewModel.playlistsLoading.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (playlists.isEmpty()) viewModel.loadPlaylists() }

    val done = result
    when {
        done != null -> TvDialog(title = done, onDismissRequest = onDismiss) {
            TvDialogButton(text = "OK", onClick = onDismiss, initialFocus = true)
        }
        creating -> TvDialog(
            title = "New Playlist",
            message = "It will be private, with this song in it.",
            onDismissRequest = { creating = false },
        ) {
            val create = {
                if (name.isNotBlank()) {
                    viewModel.createPlaylist(name.trim(), PlaylistPrivacy.PRIVATE, song)
                    result = "Added to “${name.trim()}”"
                }
            }
            TvTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = "Playlist Name",
                capitalization = KeyboardCapitalization.Words,
                imeAction = ImeAction.Done,
                onImeAction = create,
                modifier = Modifier.tvInitialFocus(),
            )
            Spacer(modifier = Modifier.size(16.dp))
            TvDialogButton(text = "Create", enabled = name.isNotBlank(), onClick = create)
            Spacer(modifier = Modifier.size(6.dp))
            TvDialogButton(text = "Cancel", onClick = { creating = false })
        }
        else -> TvDialog(title = "Add to Playlist", message = song.title, onDismissRequest = onDismiss) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 272.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                item(contentType = "action") {
                    TvListRow(
                        title = "New Playlist…",
                        trailingIcon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                        modifier = Modifier.tvInitialFocus(),
                        onClick = { creating = true },
                    )
                }
                if (loading && playlists.isEmpty()) {
                    item(contentType = "loading") {
                        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
                            TvActivityIndicator(size = 21.dp)
                        }
                    }
                }
                items(playlists, key = { it.playlistId }, contentType = { "playlist" }) { playlist ->
                    TvListRow(
                        title = playlist.title,
                        value = playlist.subtitle.takeIf { it.isNotBlank() },
                        onClick = {
                            viewModel.addToPlaylists(listOf(playlist), song) { added, already, _ ->
                                result = when {
                                    added > 0 -> "Added to “${playlist.title}”"
                                    already > 0 -> "Already in “${playlist.title}”"
                                    else -> "Couldn't add to “${playlist.title}”"
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

/** Stop playback after a while, or at the end of this song. */
@Composable
fun TvSleepTimerDialog(onDismiss: () -> Unit) {
    val deadline by SleepTimer.deadline.collectAsStateWithLifecycle()
    val afterTrack by SleepTimer.afterTrack.collectAsStateWithLifecycle()
    val active = deadline != null || afterTrack

    TvDialog(title = "Sleep Timer", message = "Stop playing music after", onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            listOf(15, 30, 45, 60).forEachIndexed { index, minutes ->
                TvListRow(
                    title = "$minutes Minutes",
                    modifier = if (index == 0) Modifier.tvInitialFocus() else Modifier,
                    onClick = {
                        SleepTimer.start(minutes)
                        onDismiss()
                    },
                )
            }
            TvListRow(
                title = "End of Current Song",
                trailingIcon = if (afterTrack) Icons.Rounded.Check else null,
                onClick = {
                    SleepTimer.startAfterTrack()
                    onDismiss()
                },
            )
            if (active) {
                TvListRow(
                    title = "Turn Off Timer",
                    destructive = true,
                    onClick = {
                        SleepTimer.cancel()
                        onDismiss()
                    },
                )
            }
        }
    }
}

/**
 * Unified Quality sheet opened directly from the Now Playing transport bar.
 * Starts on Video Quality in video mode or Music Quality in audio mode, with a
 * row to jump straight to the other.
 */
@Composable
fun TvPlayerQualityDialog(
    isVideoMode: Boolean,
    onDismiss: () -> Unit,
) {
    var showVideo by remember(isVideoMode) { mutableStateOf(isVideoMode) }
    if (showVideo) {
        TvVideoQualityDialog(
            onOpenMusicQuality = { showVideo = false },
            onDismiss = onDismiss,
        )
    } else {
        TvMusicQualityDialog(
            onOpenVideoQuality = { showVideo = true },
            onDismiss = onDismiss,
        )
    }
}

/** Picks the music streaming quality ceiling (Lossless / High / Medium / Low) and YT Premium Opus toggle. */
@Composable
fun TvMusicQualityDialog(
    onOpenVideoQuality: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val selected by AppSettings.audioQualityWifi.collectAsStateWithLifecycle()
    val ytPremium by AppSettings.youtubePremiumAudio.collectAsStateWithLifecycle()
    val videoQuality by MusicVideoEngine.quality.collectAsStateWithLifecycle()

    TvDialog(
        title = "Music Quality",
        message = "Applies to audio streaming on this TV.",
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            AudioQuality.entries.reversed().forEachIndexed { index, quality ->
                val active = selected == quality
                val subtitle = when (quality) {
                    AudioQuality.LOSSLESS -> "Best available · lossless when a source offers it"
                    AudioQuality.HIGH -> "Up to 320 kbps · high quality audio"
                    AudioQuality.MEDIUM -> "~171 kbps Opus · balanced"
                    AudioQuality.LOW -> "~64 kbps · lowest bandwidth"
                }
                TvListRow(
                    title = quality.label,
                    subtitle = subtitle,
                    trailingIcon = if (active) Icons.Rounded.Check else null,
                    modifier = if (index == 0) Modifier.tvInitialFocus() else Modifier,
                    onClick = {
                        AppSettings.setAudioQualityWifi(quality)
                        AppSettings.setAudioQualityCellular(quality)
                        StreamResolver.forgetResolved()
                        onDismiss()
                    },
                )
            }
            TvListRow(
                title = "YouTube Premium Audio",
                subtitle = "~256 kbps Opus for signed-in Premium accounts",
                value = if (ytPremium) "On" else "Off",
                onClick = {
                    AppSettings.setYoutubePremiumAudio(!ytPremium)
                    StreamResolver.forgetResolved()
                },
            )
            if (onOpenVideoQuality != null) {
                val videoLabel = videoQuality.held?.let(::tvVideoQualityLabel)
                    ?: videoQuality.activeHeight?.let { "Auto (${tvVideoQualityLabel(it)})" }
                    ?: "Auto"
                TvListRow(
                    title = "Video Quality",
                    value = videoLabel,
                    trailingIcon = Icons.Rounded.OndemandVideo,
                    onClick = onOpenVideoQuality,
                )
            }
        }
    }
}

/** Picks the music video playback resolution: Auto, or one of the renditions offered up to 4K. */
@Composable
fun TvVideoQualityDialog(
    onOpenMusicQuality: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val quality by MusicVideoEngine.quality.collectAsStateWithLifecycle()
    val musicQuality by AppSettings.audioQualityWifi.collectAsStateWithLifecycle()
    val profile = remember(context) { TvVideoProfile.cached ?: TvVideoProfile.resolve(context) }
    val heights = remember(quality.heights, quality.activeHeight, profile.maxHeight) {
        if (quality.heights.size >= 2) {
            quality.heights
        } else {
            val maxH = maxOf(profile.maxHeight, quality.activeHeight ?: 0, 1080)
            listOf(2160, 1440, 1080, 720, 480).filter { it <= maxH }
                .ifEmpty { listOf(1080, 720, 480) }
        }
    }
    val autoValue = when {
        quality.held != null -> null
        quality.activeHeight != null -> tvVideoQualityLabel(quality.activeHeight!!)
        else -> "Up to ${tvVideoQualityLabel(profile.autoHeightCap)}"
    }

    TvDialog(
        title = "Video Quality",
        message = "Applies to music videos on this TV.",
        onDismissRequest = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 310.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item(key = "auto") {
                TvListRow(
                    title = "Auto",
                    value = autoValue,
                    trailingIcon = if (quality.held == null) Icons.Rounded.Check else null,
                    modifier = Modifier.tvInitialFocus(),
                    onClick = {
                        MusicVideoEngine.setQuality(null, context)
                        onDismiss()
                    },
                )
            }
            items(heights, key = { it }) { height ->
                val isSelected = quality.held == height
                TvListRow(
                    title = tvVideoQualityLabel(height),
                    value = "${height}p",
                    trailingIcon = if (isSelected) Icons.Rounded.Check else null,
                    onClick = {
                        MusicVideoEngine.setQuality(height, context)
                        onDismiss()
                    },
                )
            }
            if (onOpenMusicQuality != null) {
                item(key = "music_quality") {
                    TvListRow(
                        title = "Music Quality",
                        value = musicQuality.label,
                        trailingIcon = Icons.Rounded.MusicNote,
                        onClick = onOpenMusicQuality,
                    )
                }
            }
        }
    }
}

package com.music.bitchord.ui.tv.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.session.MediaController
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.data.model.withoutVideos
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.tv.player.playTvSongs
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.screens.MOOD_CARD_ASPECT
import com.music.bitchord.ui.tv.components.TvChromeScrollEffect
import com.music.bitchord.ui.tv.components.TvErrorState
import com.music.bitchord.ui.tv.components.TvMoodCard
import com.music.bitchord.ui.tv.dialogs.TvSongMenu
import com.music.bitchord.ui.tv.theme.TvDimensions
import com.music.bitchord.ui.tv.theme.TvGlass
import com.music.bitchord.ui.tv.theme.TvType
import kotlinx.coroutines.launch

/**
 * Explore, laid out as the phone's: every mood and genre in one grid (the
 * server's sections only decide the order), each a colour-striped duotone
 * sleeve. Choosing one opens its playlists as shelves; Back returns to the grid.
 */
@Composable
fun TvExploreScreen(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
    onNavigateToNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(150L)
        viewModel.onExploreShown()
    }
    val selected by viewModel.selectedMoodGenre.collectAsStateWithLifecycle()
    val mood = selected
    if (mood == null) {
        val explore by viewModel.explore.collectAsStateWithLifecycle()
        TvMoodGrid(
            state = explore,
            onCategory = viewModel::openMoodGenre,
            onRetry = { viewModel.loadExplore() },
            modifier = modifier,
        )
    } else {
        BackHandler { viewModel.closeMoodGenre() }
        TvMoodPage(
            mood = mood,
            viewModel = viewModel,
            mediaController = mediaController,
            onNavigateToDetail = onNavigateToDetail,
            onNavigateToNowPlaying = onNavigateToNowPlaying,
            modifier = modifier,
        )
    }
}

@Composable
private fun TvMoodGrid(
    state: UiState<List<MoodGenreSection>>,
    onCategory: (MoodGenre) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val gridState = rememberLazyGridState()
    TvChromeScrollEffect(gridState)
    val moods = remember(state) {
        (state as? UiState.Success)?.data
            ?.flatMap(MoodGenreSection::items)
            ?.distinctBy { it.browseId to it.params }
            .orEmpty()
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(MOOD_MIN_WIDTH),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = TvDimensions.SafeMarginHorizontal,
            end = TvDimensions.SafeMarginHorizontal,
            top = TvDimensions.ContentTop + 3.dp,
            bottom = 38.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(MOOD_SPACING),
        verticalArrangement = Arrangement.spacedBy(MOOD_SPACING),
    ) {
        when (state) {
            UiState.Loading -> items(16, key = { "placeholder#$it" }, contentType = { "placeholder" }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(MOOD_CARD_ASPECT)
                        .clip(RoundedCornerShape(13.dp))
                        .background(Color.White.copy(alpha = 0.06f)),
                )
            }
            is UiState.Error -> item(key = "error", span = { GridItemSpan(maxLineSpan) }, contentType = "error") {
                TvErrorState(message = state.message, onRetry = onRetry, modifier = Modifier.padding(top = 48.dp))
            }
            is UiState.Success -> {
                items(moods, key = { "${it.browseId}|${it.params}" }, contentType = { "mood" }) { item ->
                    TvMoodCard(item = item, onClick = { onCategory(item) })
                }
            }
        }
    }
}

@Composable
private fun TvMoodPage(
    mood: MoodGenre,
    viewModel: MainViewModel,
    mediaController: MediaController?,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
    onNavigateToNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shelves by viewModel.moodGenreShelves.collectAsStateWithLifecycle()
    val preferMusicOnly by AppSettings.preferMusicOnly.collectAsStateWithLifecycle()
    var menuSong by remember { mutableStateOf<Song?>(null) }

    when (val state = shelves) {
        UiState.Loading -> TvShelvesLoading(modifier)
        is UiState.Error -> TvErrorState(
            message = state.message,
            onRetry = { viewModel.openMoodGenre(mood) },
            modifier = modifier,
        )
        is UiState.Success -> {
            val visibleShelves = remember(state.data, preferMusicOnly) {
                if (preferMusicOnly) state.data.withoutVideos() else state.data
            }
            TvShelfFeed(
                shelves = visibleShelves,
            onPlaySong = { song ->
                viewModel.viewModelScope.launch { mediaController?.playTvSongs(listOf(song), 0) }
                onNavigateToNowPlaying()
            },
            onSongMenu = { menuSong = it },
            onNavigateToDetail = onNavigateToDetail,
            header = {
                Text(
                    text = mood.title,
                    style = TvType.LargeTitle,
                    color = TvGlass.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(
                        start = TvDimensions.SafeMarginHorizontal,
                        end = TvDimensions.SafeMarginHorizontal,
                        bottom = 3.dp,
                    ),
                )
            },
                modifier = modifier,
            )
        }
    }

    menuSong?.let { song ->
        TvSongMenu(
            song = song,
            viewModel = viewModel,
            mediaController = mediaController,
            onNavigateToDetail = onNavigateToDetail,
            onDismiss = { menuSong = null },
        )
    }
}

/** The phone's own floor for a mood card's width; the grid fits as many columns as that allows. */
private val MOOD_MIN_WIDTH = 176.dp
private val MOOD_SPACING = 14.dp

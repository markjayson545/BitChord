package com.music.bitchord.ui.tv.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.session.MediaController
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.EntityType
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchHistoryEntity
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.tv.player.playTvSongs
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvButton
import com.music.bitchord.ui.tv.components.TvChromeScrollEffect
import com.music.bitchord.ui.tv.components.TvEmptyState
import com.music.bitchord.ui.tv.components.TvErrorState
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.TvLockup
import com.music.bitchord.ui.tv.components.TvSegmented
import com.music.bitchord.ui.tv.components.TvShelf
import com.music.bitchord.ui.tv.components.TvShelfTitle
import com.music.bitchord.ui.tv.components.TvSongRow
import com.music.bitchord.ui.tv.components.TvTextField
import com.music.bitchord.ui.tv.dialogs.TvSongMenu
import com.music.bitchord.ui.tv.theme.TvDimensions
import kotlinx.coroutines.launch

private val MusicOnlySearchFilters = listOf(
    SearchFilter.ALL,
    SearchFilter.SONGS,
    SearchFilter.ALBUMS,
    SearchFilter.ARTISTS,
    SearchFilter.PLAYLISTS,
)

private val AllSearchFilters = listOf(
    SearchFilter.ALL,
    SearchFilter.SONGS,
    SearchFilter.VIDEOS,
    SearchFilter.ALBUMS,
    SearchFilter.ARTISTS,
    SearchFilter.PLAYLISTS,
)

internal fun tvSearchFilters(preferMusicOnly: Boolean): List<SearchFilter> =
    if (preferMusicOnly) MusicOnlySearchFilters else AllSearchFilters

internal fun filterTvSearchResults(results: List<SearchResult>, preferMusicOnly: Boolean): List<SearchResult> =
    if (!preferMusicOnly) results else results.filterNot { result ->
        when (result) {
            is SearchResult.TopTrack -> result.song.isVideo
            is SearchResult.Track -> result.song.isVideo
            is SearchResult.Browse -> false
        }
    }

@Composable
fun TvSearchScreen(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
    onNavigateToNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val query by viewModel.query.collectAsStateWithLifecycle()
    val resultsState by viewModel.results.collectAsStateWithLifecycle()
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val preferMusicOnly by AppSettings.preferMusicOnly.collectAsStateWithLifecycle()
    val searchFilters = remember(preferMusicOnly) { tvSearchFilters(preferMusicOnly) }
    val history by viewModel.searchHistory.collectAsStateWithLifecycle()

    LaunchedEffect(preferMusicOnly, filter) {
        if (preferMusicOnly && filter == SearchFilter.VIDEOS) {
            viewModel.onFilterChange(SearchFilter.ALL)
        }
    }
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val loadingMore by viewModel.searchLoadingMore.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    var menuSong by remember { mutableStateOf<Song?>(null) }

    val listState = rememberLazyListState()
    TvChromeScrollEffect(listState)

    val playSong: (Song) -> Unit = { song ->
        viewModel.viewModelScope.launch { mediaController?.playTvSongs(listOf(song), 0) }
        onNavigateToNowPlaying()
    }
    // Whatever is played or opened from here is remembered, as the phone does,
    // so it shows under Recent Searches next time.
    val playResult: (Song) -> Unit = { song ->
        viewModel.recordEntity(
            SearchHistoryEntity(
                id = song.videoId,
                title = song.title,
                subtitle = song.artist,
                artworkUrl = song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ),
        )
        playSong(song)
    }
    val openBrowse: (BrowseItem) -> Unit = { item ->
        viewModel.recordEntity(
            SearchHistoryEntity(
                id = item.browseId,
                title = item.title,
                subtitle = item.subtitle,
                artworkUrl = item.thumbnailUrl,
                entityType = when (item.type) {
                    BrowseType.ALBUM -> EntityType.ALBUM
                    BrowseType.ARTIST -> EntityType.ARTIST
                    BrowseType.PLAYLIST -> EntityType.PLAYLIST
                    BrowseType.OTHER -> EntityType.OTHER
                },
            ),
        )
        onNavigateToDetail(item.browseId, item.title, item.subtitle, item.thumbnailUrl, item.type)
    }

    val results = (resultsState as? UiState.Success)?.data
    val deduped = remember(results, preferMusicOnly) {
        filterTvSearchResults(results.orEmpty(), preferMusicOnly).deduplicated()
    }
    val filterLabels = remember(searchFilters) { searchFilters.map { it.label } }
    val historyRows = remember(history) { history.chunked(GridColumns) }
    val dedupedSongs = remember(deduped) { deduped.mapNotNull { it.song() } }
    val dedupedBrowse = remember(deduped) { deduped.filterIsInstance<SearchResult.Browse>().map { it.item } }
    val topResults = remember(deduped) { deduped.take(10) }
    val topSongRows = remember(dedupedSongs) { dedupedSongs.take(12).chunked(3) }
    val allSongRows = remember(dedupedSongs) { dedupedSongs.chunked(3) }
    val browseRows = remember(dedupedBrowse) { dedupedBrowse.chunked(GridColumns) }
    val groupedBrowse = remember(dedupedBrowse) {
        listOf(
            BrowseType.ARTIST to "Artists",
            BrowseType.ALBUM to "Albums",
            BrowseType.PLAYLIST to "Playlists",
            BrowseType.OTHER to "More",
        ).mapNotNull { (t, label) ->
            dedupedBrowse.filter { it.type == t }.takeIf { it.isNotEmpty() }?.let { Triple(t, label, it) }
        }
    }
    if (results != null && filter != SearchFilter.ALL) {
        val nearEnd by remember(listState) {
            derivedStateOf {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                last >= listState.layoutInfo.totalItemsCount - 3
            }
        }
        LaunchedEffect(nearEnd, results.size) { if (nearEnd) viewModel.loadMoreSearchResults() }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = TvDimensions.ContentTop, bottom = 45.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "field", contentType = "field") {
            Column(
                modifier = Modifier.padding(horizontal = TvDimensions.SafeMarginHorizontal),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TvTextField(
                    value = query,
                    onValueChange = viewModel::onQueryChange,
                    placeholder = "Artists, Songs, Albums and More",
                    leadingIcon = Icons.Rounded.Search,
                    imeAction = ImeAction.Search,
                    onImeAction = {
                        keyboard?.hide()
                        viewModel.submitSearch()
                    },
                    modifier = Modifier.widthIn(max = 576.dp),
                )
                if (resultsState != null) {
                    Spacer(modifier = Modifier.height(14.dp))
                    TvSegmented(
                        options = filterLabels,
                        selectedIndex = searchFilters.indexOf(filter).coerceAtLeast(0),
                        onSelect = { viewModel.onFilterChange(searchFilters[it]) },
                    )
                }
                Spacer(modifier = Modifier.height(11.dp))
            }
        }

        when (val state = resultsState) {
            null -> if (query.isNotBlank() && suggestions.isNotEmpty()) {
                items(suggestions, key = { "suggest:$it" }, contentType = { "suggestion" }) { suggestion ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TvListRow(
                            title = suggestion,
                            leadingIcon = Icons.Rounded.Search,
                            resting = androidx.compose.ui.graphics.Color.Transparent,
                            modifier = Modifier.widthIn(max = 576.dp),
                            onClick = {
                                keyboard?.hide()
                                viewModel.searchFor(suggestion)
                            },
                        )
                    }
                }
            } else {
                idleContent(
                    historyRows = historyRows,
                    onHistory = { entity ->
                        val type = when (entity.entityType) {
                            EntityType.ALBUM -> BrowseType.ALBUM
                            EntityType.ARTIST -> BrowseType.ARTIST
                            EntityType.PLAYLIST -> BrowseType.PLAYLIST
                            EntityType.TRACK -> null
                            else -> BrowseType.OTHER
                        }
                        when {
                            type != null -> onNavigateToDetail(entity.id, entity.title, entity.subtitle, entity.artworkUrl, type)
                            // A typed query with nothing behind it: run it again.
                            entity.id.startsWith("q:") || entity.id.isBlank() -> viewModel.searchFor(entity.title)
                            else -> playSong(
                                Song(
                                    videoId = entity.id,
                                    title = entity.title,
                                    artist = entity.subtitle,
                                    thumbnailUrl = entity.artworkUrl,
                                ),
                            )
                        }
                    },
                    onClearHistory = viewModel::clearSearchHistory,
                    onSongMenu = { menuSong = it },
                )
            }
            UiState.Loading -> item(key = "loading", contentType = "loading") {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                    TvActivityIndicator()
                }
            }
            is UiState.Error -> item(key = "error", contentType = "error") {
                TvErrorState(message = state.message, onRetry = viewModel::submitSearch, modifier = Modifier.height(256.dp))
            }
            is UiState.Success -> if (deduped.isEmpty()) {
                item(key = "empty", contentType = "empty") {
                    TvEmptyState(
                        title = "No Results",
                        message = "Nothing matched “$query”. Check the spelling or try other words.",
                        modifier = Modifier.height(256.dp),
                    )
                }
            } else if (filter == SearchFilter.ALL) {
                groupedResults(
                    topResults = topResults,
                    topSongRows = topSongRows,
                    groupedBrowse = groupedBrowse,
                    onPlaySong = playResult,
                    onOpen = openBrowse,
                    onSongMenu = { menuSong = it },
                )
            } else {
                filteredResults(
                    showSongs = dedupedSongs.size >= deduped.size / 2,
                    songRows = allSongRows,
                    browseRows = browseRows,
                    onPlaySong = playResult,
                    onOpen = openBrowse,
                    onSongMenu = { menuSong = it },
                )
                if (loadingMore) {
                    item(key = "more", contentType = "more") {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            TvActivityIndicator()
                        }
                    }
                }
            }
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

/**
 * Before a search: what was searched for lately, laid out as the results are —
 * a grid of lockups — with a Clear on its heading.
 */
private fun LazyListScope.idleContent(
    historyRows: List<List<SearchHistoryEntity>>,
    onHistory: (SearchHistoryEntity) -> Unit,
    onClearHistory: () -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    if (historyRows.isEmpty()) {
        item(key = "idleEmpty", contentType = "empty") {
            TvEmptyState(
                title = "Search BitChord",
                message = "Find songs, albums, artists and playlists.",
                modifier = Modifier.height(240.dp),
            )
        }
        return
    }
    item(key = "recentTitle", contentType = "sectionTitle") {
        TvShelfTitle(
            title = "Recent Searches",
            trailing = { TvButton(text = "Clear", onClick = onClearHistory) },
            modifier = Modifier.padding(top = 6.dp, bottom = 5.dp),
        )
    }
    items(
        historyRows,
        key = { row -> "recent:" + row.first().let { "${it.entityType}:${it.id}:${it.title}" } },
        contentType = { "historyRow" },
    ) { row ->
        TvGridRow(count = row.size) { index, cell ->
            val entity = row[index]
            TvLockup(
                title = entity.title,
                subtitle = entity.subtitle.takeIf { it.isNotBlank() },
                artworkUrl = entity.artworkUrl,
                circle = entity.entityType == EntityType.ARTIST,
                width = Dp.Unspecified,
                onClick = { onHistory(entity) },
                onLongClick = if (entity.entityType == EntityType.TRACK) {
                    {
                        onSongMenu(
                            Song(
                                videoId = entity.id,
                                title = entity.title,
                                artist = entity.subtitle,
                                thumbnailUrl = entity.artworkUrl,
                            ),
                        )
                    }
                } else {
                    null
                },
                modifier = cell,
            )
        }
    }
}

/** Columns in Search's grids: the recent searches and a single-kind result list. */
private const val GridColumns = 5

/**
 * One row of a five-column grid, aligned to the safe margins. Short rows keep
 * their cells the width of a full row's.
 */
@Composable
private fun TvGridRow(count: Int, cell: @Composable RowScope.(index: Int, cell: Modifier) -> Unit) {
    Row(
        modifier = Modifier.padding(horizontal = TvDimensions.SafeMarginHorizontal, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(TvDimensions.CardSpacing),
    ) {
        repeat(count) { index -> cell(index, Modifier.weight(1f)) }
        repeat(GridColumns - count) { Spacer(Modifier.weight(1f)) }
    }
}

/** "All": the best matches first, then a shelf per kind. */
private fun LazyListScope.groupedResults(
    topResults: List<SearchResult>,
    topSongRows: List<List<Song>>,
    groupedBrowse: List<Triple<BrowseType, String, List<BrowseItem>>>,
    onPlaySong: (Song) -> Unit,
    onOpen: (BrowseItem) -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    item(key = "top", contentType = "shelf") {
        TvShelf(
            title = "Top Results",
            items = topResults,
            key = { it.resultKey() },
            contentType = { if (it is SearchResult.Browse && it.item.type == BrowseType.ARTIST) "artist" else "lockup" },
        ) { result ->
            ResultLockup(result, onPlaySong, onOpen, onSongMenu)
        }
    }
    if (topSongRows.isNotEmpty()) {
        item(key = "songsTitle", contentType = "sectionTitle") { TvShelfTitle(title = "Songs") }
        songGrid(topSongRows, onPlaySong, onSongMenu, keyPrefix = "song")
    }
    groupedBrowse.forEach { (type, title, group) ->
        item(key = "group:$type", contentType = "shelf") {
            TvShelf(
                title = title,
                items = group,
                key = { it.browseId },
                contentType = { if (type == BrowseType.ARTIST) "artist" else "lockup" },
            ) { item ->
                TvLockup(
                    title = item.title,
                    subtitle = if (type == BrowseType.ARTIST) null else item.subtitle,
                    artworkUrl = item.thumbnailUrl,
                    circle = type == BrowseType.ARTIST,
                    width = if (type == BrowseType.ARTIST) 120.dp else 131.dp,
                    onClick = { onOpen(item) },
                )
            }
        }
    }
}

/** One kind only: songs as a three-column list, everything else as a grid of lockups. */
private fun LazyListScope.filteredResults(
    showSongs: Boolean,
    songRows: List<List<Song>>,
    browseRows: List<List<BrowseItem>>,
    onPlaySong: (Song) -> Unit,
    onOpen: (BrowseItem) -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    if (showSongs) {
        songGrid(songRows, onPlaySong, onSongMenu, keyPrefix = "fsong")
        return
    }
    items(
        browseRows,
        key = { row -> "frow:${row.first().browseId}" },
        contentType = { "browseRow" },
    ) { row ->
        TvGridRow(count = row.size) { index, cell ->
            val item = row[index]
            TvLockup(
                title = item.title,
                subtitle = if (item.type == BrowseType.ARTIST) null else item.subtitle,
                artworkUrl = item.thumbnailUrl,
                circle = item.type == BrowseType.ARTIST,
                width = Dp.Unspecified,
                onClick = { onOpen(item) },
                modifier = cell,
            )
        }
    }
}

private fun LazyListScope.songGrid(
    songRows: List<List<Song>>,
    onPlaySong: (Song) -> Unit,
    onSongMenu: (Song) -> Unit,
    keyPrefix: String,
) {
    items(
        songRows,
        key = { row -> "$keyPrefix:${row.first().videoId}" },
        contentType = { "songRow" },
    ) { row ->
        Row(
            modifier = Modifier.padding(horizontal = TvDimensions.SafeMarginHorizontal - 11.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            row.forEach { song ->
                TvSongRow(
                    song = song,
                    showArtwork = true,
                    onClick = { onPlaySong(song) },
                    onLongClick = { onSongMenu(song) },
                    modifier = Modifier.weight(1f),
                )
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun ResultLockup(
    result: SearchResult,
    onPlaySong: (Song) -> Unit,
    onOpen: (BrowseItem) -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    val song = result.song()
    if (song != null) {
        TvLockup(
            title = song.title,
            subtitle = song.artist,
            artworkUrl = song.thumbnailUrl,
            width = 131.dp,
            onClick = { onPlaySong(song) },
            onLongClick = { onSongMenu(song) },
        )
    } else if (result is SearchResult.Browse) {
        val item = result.item
        TvLockup(
            title = item.title,
            subtitle = if (item.type == BrowseType.ARTIST) null else item.subtitle,
            artworkUrl = item.thumbnailUrl,
            circle = item.type == BrowseType.ARTIST,
            width = if (item.type == BrowseType.ARTIST) 120.dp else 131.dp,
            onClick = { onOpen(item) },
        )
    }
}

private fun SearchResult.song(): Song? = when (this) {
    is SearchResult.TopTrack -> song
    is SearchResult.Track -> song
    is SearchResult.Browse -> null
}

private fun SearchResult.resultKey(): String = when (this) {
    is SearchResult.TopTrack -> "t:${song.videoId}"
    is SearchResult.Track -> "t:${song.videoId}"
    is SearchResult.Browse -> "b:${item.browseId}"
}

/** Drops repeats: the same video id, the same title-and-artist, or the same browse id. */
private fun List<SearchResult>.deduplicated(): List<SearchResult> {
    val ids = HashSet<String>()
    val names = HashSet<String>()
    return filter { result ->
        when (result) {
            is SearchResult.Browse -> result.item.browseId.isBlank() || ids.add("b:" + result.item.browseId)
            else -> {
                val song = result.song() ?: return@filter true
                val name = song.title.trim().lowercase() + "|" + song.artist.trim().lowercase()
                (song.videoId.isBlank() || ids.add("t:" + song.videoId)) && names.add(name)
            }
        }
    }
}

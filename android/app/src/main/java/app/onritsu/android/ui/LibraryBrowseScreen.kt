package app.onritsu.android.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.AlbumGroup
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.db.TrackEntity

@Composable
fun LibraryBrowseScreen(model: MainViewModel, nav: NavState, onNavigate: (NavState) -> Unit) {
    val allTracks by model.allTracks.collectAsStateWithLifecycle()
    val offlineTracks by model.offlineTracks.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    val pages = rememberSaveableStateHolder()

    /** A page opened from a list starts at its top; going back keeps the list where it was. */
    fun open(next: NavState) {
        pages.removeState(next.libraryPageKey)
        onNavigate(next)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BrowseMode.entries.forEach { m ->
                FilterChip(
                    selected = nav.browseMode == m,
                    onClick = { onNavigate(nav.browse(m)) },
                    label = { Text(m.label) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        val base = (if (nav.browseMode == BrowseMode.OFFLINE) offlineTracks else allTracks) ?: return@Column
        // Keyed by mode, so a page never shows results computed for another one.
        key(nav.browseMode) {
            val matches = rememberComputed(base, query) { filterTracks(base, query) }
            val filtered = if (query.isBlank()) base else matches
            if (filtered != null) {
                when (nav.browseMode) {
                    BrowseMode.SONGS, BrowseMode.OFFLINE -> pages.SaveableStateProvider(nav.libraryPageKey) {
                        SongsPage(model, filtered)
                    }
                    BrowseMode.ARTISTS -> {
                        val artists = rememberComputed(filtered) { groupArtists(filtered) }
                        if (artists != null) {
                            pages.SaveableStateProvider(nav.libraryPageKey) {
                                if (nav.artist != null) {
                                    ArtistPage(
                                        model = model,
                                        name = nav.artist,
                                        tracks = artists.firstOrNull { it.name == nav.artist }?.tracks.orEmpty(),
                                        onBack = { onNavigate(nav.copy(artist = null)) },
                                    )
                                } else {
                                    ArtistsPage(artists, onOpen = { open(nav.copy(artist = it)) })
                                }
                            }
                        }
                    }
                    BrowseMode.ALBUMS -> {
                        val albums = rememberComputed(filtered) { TrackGrouping.groupAlbums(filtered) }
                        if (albums != null) {
                            pages.SaveableStateProvider(nav.libraryPageKey) {
                                if (nav.album != null) {
                                    AlbumPage(
                                        model = model,
                                        title = "${nav.album.name} · ${nav.album.artist}",
                                        tracks = albums.firstOrNull { it.key == nav.album }?.tracks.orEmpty(),
                                        onBack = { onNavigate(nav.copy(album = null)) },
                                    )
                                } else {
                                    AlbumsPage(albums, onOpen = { open(nav.copy(album = it.key)) })
                                }
                            }
                        }
                    }
                    BrowseMode.FOLDERS -> pages.SaveableStateProvider(nav.libraryPageKey) {
                        FolderPage(
                            model = model,
                            tracks = filtered,
                            path = nav.folderPath,
                            onOpen = { open(nav.openFolder(it)) },
                            onUp = { nav.back()?.let(onNavigate) },
                        )
                    }
                }
            }
        }
    }
}

/** A scrollable list of tracks that plays the whole list from the tapped track. */
@Composable
private fun TrackList(model: MainViewModel, tracks: List<TrackEntity>) {
    val current by model.currentTrack.collectAsStateWithLifecycle()
    LazyColumn(state = rememberLazyListState(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(tracks, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { idx, track ->
            LibraryTrackRow(
                model = model,
                track = track,
                isPlaying = track.id == current?.id,
                onClick = { model.playback.playList(tracks, idx) },
            )
        }
        item(key = "footer") { Spacer(Modifier.height(84.dp)) }
    }
}

@Composable
private fun SongsPage(model: MainViewModel, tracks: List<TrackEntity>) {
    Column {
        if (tracks.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = { model.playback.playList(tracks, 0) }) { Text("Play All") }
                OutlinedButton(onClick = { model.playback.playShuffled(tracks) }) { Text("Shuffle") }
            }
        }
        TrackList(model, tracks)
    }
}

@Composable
private fun ArtistsPage(artists: List<ArtistGroup>, onOpen: (String) -> Unit) {
    LazyColumn(state = rememberLazyListState(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(artists, key = { "artist:${it.name}" }) { group ->
            GroupRow(title = group.name, count = group.tracks.size, onClick = { onOpen(group.name) })
        }
        item(key = "footer") { Spacer(Modifier.height(84.dp)) }
    }
}

@Composable
private fun ArtistPage(model: MainViewModel, name: String, tracks: List<TrackEntity>, onBack: () -> Unit) {
    Column {
        DetailHeader(backLabel = "All Artists", title = name, onBack = onBack) {
            CollectionActions(model, tracks)
        }
        TrackList(model, tracks)
    }
}

@Composable
private fun AlbumsPage(albums: List<AlbumGroup>, onOpen: (AlbumGroup) -> Unit) {
    LazyColumn(state = rememberLazyListState(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(albums, key = { NavState.albumPageKey(it.key) }) { group ->
            GroupRow(
                title = group.key.name,
                subtitle = group.key.artist,
                count = group.tracks.size,
                onClick = { onOpen(group) },
            )
        }
        item(key = "footer") { Spacer(Modifier.height(84.dp)) }
    }
}

@Composable
private fun AlbumPage(model: MainViewModel, title: String, tracks: List<TrackEntity>, onBack: () -> Unit) {
    Column {
        DetailHeader(backLabel = "All Albums", title = title, onBack = onBack) {
            CollectionActions(model, tracks)
        }
        TrackList(model, tracks)
    }
}

/** Shuffle, play and download for an opened artist, album or playlist. */
@Composable
internal fun CollectionActions(model: MainViewModel, tracks: List<TrackEntity>) {
    val downloadable = countDownloadable(tracks)
    if (downloadable > 0 && model.serverConnected) {
        OutlinedButton(onClick = { model.repository.enqueueDownloads(tracks) }) { Text("Offline ($downloadable)") }
    }
    if (tracks.isNotEmpty()) {
        OutlinedButton(onClick = { model.playback.playShuffled(tracks) }) { Text("Shuffle") }
        Button(onClick = { model.playback.playList(tracks, 0) }) { Text("Play") }
    }
}

@Composable
private fun FolderPage(
    model: MainViewModel,
    tracks: List<TrackEntity>,
    path: String,
    onOpen: (String) -> Unit,
    onUp: () -> Unit,
) {
    val current by model.currentTrack.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    Column {
        if (path.isNotEmpty()) {
            DetailHeader(backLabel = "/$path", title = null, onBack = onUp)
        }
        val listing = rememberComputed(tracks, path) { listFolder(tracks, path) } ?: return@Column
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(listing.folders, key = { "folder:${it.name}" }) { folder ->
                GroupRow(
                    title = folder.name,
                    count = folder.trackCount,
                    onClick = { onOpen(folder.name) },
                    leading = {
                        Icon(
                            Icons.Default.Folder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
            itemsIndexed(listing.tracks, key = { _, t -> t.id }, contentType = { _, _ -> "track" }) { idx, track ->
                LibraryTrackRow(
                    model = model,
                    track = track,
                    isPlaying = track.id == current?.id,
                    onClick = { model.playback.playList(listing.tracks, idx) },
                )
            }
            item(key = "footer") { Spacer(Modifier.height(84.dp)) }
        }
    }
}

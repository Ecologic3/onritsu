package app.onritsu.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun PageContent(shell: Shell, entry: NavEntry, themeMode: String, onThemeChange: (String) -> Unit) {
    val model = shell.model
    when (val page = entry.page) {
        Page.Fixed.ALL -> StoredSongs(shell, entry, model.allTracks)
        Page.Fixed.FAVORITES -> StoredSongs(shell, entry, model.favorites)
        Page.Fixed.RECENT -> StoredSongs(shell, entry, model.recentlyAdded)
        Page.Fixed.TOP -> StoredSongs(shell, entry, model.mostPlayed)
        Page.Fixed.NEVER -> StoredSongs(shell, entry, model.neverPlayed)
        Page.Fixed.PHONE -> StoredSongs(shell, entry, model.offlineTracks)
        Page.Fixed.QUEUE -> QueuePage(shell, entry)
        Page.Fixed.ARTISTS -> ArtistsPage(shell, entry)
        Page.Fixed.ALBUMS -> AlbumsPage(shell, entry)
        Page.Fixed.FOLDERS -> FoldersPage(shell, entry)
        Page.Fixed.ADD -> AddMusicPage(shell, entry)
        Page.Fixed.MISSING -> MissingPage(shell, entry)
        Page.Fixed.STATS -> StatsPage(shell, entry)
        Page.Fixed.SETTINGS -> SettingsPage(shell, entry, themeMode, onThemeChange)
        Page.Fixed.LIBRARIES -> LibrariesPage(shell, entry)
        Page.Fixed.STATUS -> StatusPage(shell, entry)
        Page.Fixed.SIGN_IN -> SignInPage(shell, entry)
        is Page.Playlist -> PlaylistPage(shell, entry, page)
        is Page.Artist -> {
            val songs = librarySongs(shell, page) { all -> artistSongs(all, page.name) }
            SongsPage(shell, entry, page.name, songs)
        }
        is Page.Album -> {
            val songs = librarySongs(shell, page) { all -> all.filter { TrackGrouping.albumKeyFor(it) == page.album } }
            SongsPage(shell, entry, page.album.name, songs)
        }
        is Page.Folder -> {
            val tracks by model.allTracks.collectAsStateWithLifecycle()
            val listing = tracks?.let { rememberComputed(it, page) { listFolder(it, page.path) } }
            SongsPage(
                shell,
                entry,
                page.path.substringAfterLast('/'),
                listing?.tracks,
                folders = listing?.folders.orEmpty(),
            )
        }
    }
}

@Composable
private fun StoredSongs(shell: Shell, entry: NavEntry, songs: StateFlow<List<TrackEntity>?>) {
    val tracks by songs.collectAsStateWithLifecycle()
    SongsPage(shell, entry, (entry.page as Page.Fixed).label, tracks)
}

@Composable
private fun librarySongs(shell: Shell, page: Page, pick: (List<TrackEntity>) -> List<TrackEntity>): List<TrackEntity>? {
    val tracks by shell.model.allTracks.collectAsStateWithLifecycle()
    return tracks?.let { all -> rememberComputed(all, page) { pick(all) } }
}

@Composable
private fun PlaylistPage(shell: Shell, entry: NavEntry, page: Page.Playlist) {
    val playlists = shell.playlists
    val playlist = playlists?.firstOrNull { it.id == page.id }
    LaunchedEffect(playlists == null, playlist == null) {
        if (playlists != null && playlist == null) {
            // One that was just created takes a moment to show up.
            delay(1_000L)
            shell.navigate(shell.nav.close(page))
        }
    }
    val tracks by remember(page.id) { shell.model.repository.observePlaylistTracks(page.id) }
        .collectAsStateWithLifecycle(initialValue = null)
    val missing by remember(page.id, playlist?.remoteId) { shell.model.repository.observeWantedSongs(playlist) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    if (playlist != null) SongsPage(shell, entry, playlist.name, tracks, playlist, missing = missing)
}

@Composable
private fun QueuePage(shell: Shell, entry: NavEntry) {
    val queue = shell.queue
    val library by shell.model.allTracks.collectAsStateWithLifecycle()
    val isRestored by produceState(initialValue = false) {
        shell.model.playback.awaitRestored()
        value = true
    }
    // The queue holds copies of its songs, so favorites and the like come from the library.
    val tracks = rememberComputed(queue.tracks, library) {
        val byId = library.orEmpty().associateBy { it.id }
        queue.tracks.map { byId[it.id] ?: it }
    }.takeIf { isRestored }
    SongsPage(shell, entry, Page.Fixed.QUEUE.label, tracks)
}

@Composable
private fun ArtistsPage(shell: Shell, entry: NavEntry) {
    val tracks by shell.model.allTracks.collectAsStateWithLifecycle()
    val all = tracks?.let { rememberComputed(it) { groupArtists(it) } }
    val groups = all?.let { rememberComputed(it, entry.filter) { filterArtists(it, entry.filter) } }
    GroupPage(shell, entry, "artist", groups, key = { it.name }) { group ->
        GroupRow(
            name = group.name,
            detail = null,
            count = group.tracks.size,
            cover = rememberGroupCover(shell, group.tracks),
            onClick = { shell.open(Page.Artist(group.name)) },
        )
    }
}

@Composable
private fun AlbumsPage(shell: Shell, entry: NavEntry) {
    val tracks by shell.model.allTracks.collectAsStateWithLifecycle()
    val all = tracks?.let { rememberComputed(it) { TrackGrouping.groupAlbums(it) } }
    val groups = all?.let { rememberComputed(it, entry.filter) { filterAlbums(it, entry.filter) } }
    GroupPage(shell, entry, "album", groups, key = { Page.Album(it.key).key }) { group ->
        GroupRow(
            name = group.key.name,
            detail = group.key.artist,
            count = group.tracks.size,
            cover = rememberGroupCover(shell, group.tracks),
            onClick = { shell.open(Page.Album(group.key)) },
        )
    }
}

@Composable
private fun FoldersPage(shell: Shell, entry: NavEntry) {
    val tracks by shell.model.allTracks.collectAsStateWithLifecycle()
    val listing = tracks?.let { rememberComputed(it) { listFolder(it, "") } }
    if (listing != null && listing.tracks.isNotEmpty()) {
        SongsPage(shell, entry, Page.Fixed.FOLDERS.label, listing.tracks, folders = listing.folders)
        return
    }
    val folders = remember(listing, entry.filter) { listing?.let { filterFolders(it.folders, entry.filter) } }
    GroupPage(shell, entry, "folder", folders, key = { it.name }) { folder ->
        FolderRow(shell, folder, parent = null)
    }
}

/** The cover of the first song that has one. */
@Composable
private fun rememberGroupCover(shell: Shell, tracks: List<TrackEntity>): Any? =
    remember(tracks) { tracks.firstNotNullOfOrNull { shell.model.repository.resolveCoverModel(it) } }

@Composable
private fun <T : Any> GroupPage(
    shell: Shell,
    entry: NavEntry,
    noun: String,
    groups: List<T>?,
    key: (T) -> Any,
    row: @Composable (T) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        PageHeader(
            shell = shell,
            entry = entry,
            title = (entry.page as Page.Fixed).label,
            summary = groups?.let { countOf(it.size, noun) }.orEmpty(),
            canFilter = true,
        )
        when {
            groups == null -> Unit
            groups.isEmpty() -> EmptyText(if (entry.filter.isBlank()) "No songs" else "No matches")
            else -> LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(groups, key = key) { row(it) }
            }
        }
    }
}

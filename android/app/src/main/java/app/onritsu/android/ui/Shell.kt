package app.onritsu.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaySource

/** What every page needs: the app's state, the menu host and the way to other pages. */
@Stable
internal class Shell(
    val model: MainViewModel,
    navState: State<NavState>,
    queueState: State<PlayingQueue>,
    playlistsState: State<List<PlaylistEntity>?>,
    val isDrawerOpen: () -> Boolean,
    val openDrawer: () -> Unit,
    val navigate: (NavState) -> Unit,
) {
    val menus = MenuHost()
    val nav: NavState by navState
    val queue: PlayingQueue by queueState

    /** Null until they were read. */
    val playlists: List<PlaylistEntity>? by playlistsState

    fun open(page: Page) = navigate(nav.open(page))

    fun back() {
        nav.back()?.let(navigate)
    }

    fun showNowPlaying() = navigate(nav.copy(showNowPlaying = true))

    /** Actions for one song. [own] are those of the list it is in. */
    fun songMenu(track: TrackEntity, own: List<MenuEntry> = emptyList()): ActionMenu {
        val tracks = listOf(track)
        val artists = model.artists.value.namesOf(track.artist)
        return ActionMenu(
            "${track.artist} - ${track.title}",
            listOfNotNull(
                MenuEntry(Glyph.NEXT1, "Play next") { model.playNext(tracks) },
                MenuEntry(Glyph.QUEUE, "Add to queue") { model.addToQueue(tracks) },
                MenuEntry(Glyph.PLUS, "Add to playlist") { model.dialog = OpenDialog.PickPlaylist(tracks) },
                MenuEntry(
                    Glyph.HEART,
                    if (track.isFavorite) "Remove from favorites" else "Add to favorites",
                    active = track.isFavorite,
                ) { model.toggleFavorite(track) },
                MenuEntry(Glyph.PHONE, "Keep on phone") { model.repository.enqueueDownloads(tracks) }
                    .takeIf { track.isDownloadable && model.serverConnected },
                MenuEntry(Glyph.PHONE, "Remove from phone", active = true) { model.removeOfflineCopy(track) }
                    .takeIf { track.isKeptFromServer },
            ),
            artists.map { name ->
                MenuEntry(Glyph.ARTIST, if (artists.size > 1) "Go to $name" else "Go to artist") { open(Page.Artist(name)) }
            } + listOfNotNull(
                MenuEntry(Glyph.ALBUM, "Go to album") { open(Page.Album(TrackGrouping.albumKeyFor(track))) },
                MenuEntry(Glyph.EDIT, "Edit tags") { model.openTagEditor(track) }.takeIf { model.canEditTags(track) },
            ),
            own,
        )
    }

    /** Actions for a whole list, or for what a filter left of it. */
    fun listMenu(title: String, page: Page, tracks: List<TrackEntity>, playlist: PlaylistEntity?): ActionMenu = ActionMenu(
        title,
        if (tracks.isEmpty()) {
            emptyList()
        } else {
            listOfNotNull(
                MenuEntry(Glyph.SHUFFLE, "Shuffle") { model.playback.playShuffled(tracks, PlaySource(page.key, title)) },
                MenuEntry(Glyph.NEXT1, "Play next") { model.playNext(tracks) },
                MenuEntry(Glyph.QUEUE, "Add to queue") { model.addToQueue(tracks) },
                MenuEntry(Glyph.PLUS, "Add to playlist") { model.dialog = OpenDialog.PickPlaylist(tracks) },
                MenuEntry(Glyph.PHONE, "Keep on phone") { model.repository.enqueueDownloads(tracks) }
                    .takeIf { model.serverConnected && countDownloadable(tracks) > 0 },
            )
        },
        if (playlist == null) {
            emptyList()
        } else {
            val all = playlists.orEmpty()
            listOf(MenuEntry(Glyph.EDIT, "Rename") { model.dialog = OpenDialog.RenamePlaylist(playlist) }) +
                moveEntries(all.indexOfFirst { it.id == playlist.id }, all.size) { step -> model.movePlaylist(playlist, step) } +
                MenuEntry(Glyph.REMOVE, "Delete", danger = true) { model.dialog = OpenDialog.DeletePlaylist(playlist) }
        },
    )

    fun queueMenu(): ActionMenu = ActionMenu(
        Page.Fixed.QUEUE.label,
        listOf(
            MenuEntry(Glyph.LIST, "Save as playlist") { model.dialog = OpenDialog.SaveQueue(queue.tracks) },
            MenuEntry(Glyph.CLOSE, "Clear queue") { model.playback.clearQueue() },
        ),
    )
}

/** For the entry at [index] of [count]. [onMove] gets -1 for up and 1 for down. */
internal fun moveEntries(index: Int, count: Int, onMove: (Int) -> Unit): List<MenuEntry> = listOf(
    MenuEntry(Glyph.UP, "Move up", enabled = index > 0, stays = true) { onMove(-1) },
    MenuEntry(Glyph.DOWN, "Move down", enabled = index in 0 until count - 1, stays = true) { onMove(1) },
)

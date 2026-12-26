package app.onritsu.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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

    /** A color for the open page alone, see [PageAccent]. */
    var pageAccent by mutableStateOf<Int?>(null)

    val nav: NavState by navState
    val queue: PlayingQueue by queueState

    /** Null until they were read. */
    val playlists: List<PlaylistEntity>? by playlistsState

    fun open(page: Page) = navigate(nav.open(page))

    fun back() {
        nav.back()?.let(navigate)
    }

    /** Starts to move songs, in the order the list has of its own. */
    fun reorder() {
        model.selection = null
        model.setSortOrder(nav.page, SortOrder.DEFAULT)
        navigate(nav.filter("", open = false))
        model.reordering = true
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
                    .takeIf { track.isKeptFromServer && !model.repository.prefs.keepAll },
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
            listOf(
                MenuEntry(Glyph.EDIT, "Rename") { model.dialog = OpenDialog.RenamePlaylist(playlist) },
                MenuEntry(Glyph.REMOVE, "Delete", danger = true) { model.dialog = OpenDialog.DeletePlaylist(playlist) },
            )
        },
    )

    fun queueMenu(): ActionMenu = ActionMenu(
        Page.Fixed.QUEUE.label,
        listOfNotNull(
            MenuEntry(Glyph.LIST, "Save as playlist") { model.dialog = OpenDialog.SaveQueue(queue.tracks) },
            MenuEntry(Glyph.DRAG, "Reorder") { reorder() }.takeIf { queue.tracks.size > 1 },
            MenuEntry(Glyph.CLOSE, "Clear queue") { model.playback.clearQueue() },
        ),
    )
}

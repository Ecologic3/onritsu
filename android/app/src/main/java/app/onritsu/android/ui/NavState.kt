package app.onritsu.android.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import app.onritsu.android.data.AlbumKey

enum class MainTab(val label: String) {
    HOME("Home"),
    LIBRARY("Library"),
    PLAYLISTS("Playlists"),
    STATS("Stats"),
    SETTINGS("Settings"),
}

enum class BrowseMode(val label: String) {
    SONGS("Songs"),
    ARTISTS("Artists"),
    ALBUMS("Albums"),
    FOLDERS("Folders"),
    OFFLINE("On Phone"),
}

enum class SmartPlaylist(val label: String) {
    FAVORITES("Favorites"),
    MOST_PLAYED("Most Played"),
    RECENTLY_ADDED("Recently Added"),
    NEVER_PLAYED("Never Played"),
}

/** Where the user is. Kept as plain data so Back, rotation and process death all use the same state. */
data class NavState(
    val tab: MainTab = MainTab.HOME,
    val browseMode: BrowseMode = BrowseMode.SONGS,
    val artist: String? = null,
    val album: AlbumKey? = null,
    val folderPath: String = "",
    val smartPlaylist: SmartPlaylist? = null,
    val playlistId: String? = null,
    val showImport: Boolean = false,
    val showNowPlaying: Boolean = false,
) {
    /** The state one Back press leads to, or null when Back leaves the app. */
    fun back(): NavState? = when {
        showNowPlaying -> copy(showNowPlaying = false)
        showImport -> copy(showImport = false)
        tab == MainTab.LIBRARY && browseMode == BrowseMode.ARTISTS && artist != null -> copy(artist = null)
        tab == MainTab.LIBRARY && browseMode == BrowseMode.ALBUMS && album != null -> copy(album = null)
        tab == MainTab.LIBRARY && browseMode == BrowseMode.FOLDERS && folderPath.isNotEmpty() ->
            copy(folderPath = folderPath.substringBeforeLast('/', ""))
        tab == MainTab.PLAYLISTS && (smartPlaylist != null || playlistId != null) ->
            copy(smartPlaylist = null, playlistId = null)
        tab != MainTab.HOME -> copy(tab = MainTab.HOME)
        else -> null
    }

    /** Switching keeps what is open in each tab; tapping the open tab again returns to its list. */
    fun selectTab(next: MainTab): NavState = when {
        next != tab -> copy(tab = next)
        next == MainTab.LIBRARY -> copy(artist = null, album = null, folderPath = "")
        next == MainTab.PLAYLISTS -> copy(smartPlaylist = null, playlistId = null)
        else -> this
    }

    fun browse(mode: BrowseMode): NavState =
        copy(browseMode = mode, artist = null, album = null, folderPath = "")

    fun openFolder(name: String): NavState =
        copy(folderPath = if (folderPath.isEmpty()) name else "$folderPath/$name")

    /** Identifies the open library page, so each one keeps its own scroll position. */
    val libraryPageKey: String
        get() = when (browseMode) {
            BrowseMode.SONGS -> "songs"
            BrowseMode.OFFLINE -> "offline"
            BrowseMode.ARTISTS -> artist?.let { "artist:$it" } ?: "artists"
            BrowseMode.ALBUMS -> album?.let { albumPageKey(it) } ?: "albums"
            BrowseMode.FOLDERS -> "folder:$folderPath"
        }

    fun toSaved(): List<String?> = listOf(
        tab.name,
        browseMode.name,
        artist,
        album?.name,
        album?.artist,
        album?.isSingles?.toString(),
        folderPath,
        smartPlaylist?.name,
        playlistId,
        showImport.toString(),
        showNowPlaying.toString(),
    )

    companion object {
        fun albumPageKey(key: AlbumKey): String = "album:${key.artist}|${key.name}|${key.isSingles}"

        fun fromSaved(saved: List<String?>): NavState {
            val albumName = saved.getOrNull(3)
            val albumArtist = saved.getOrNull(4)
            return NavState(
                tab = MainTab.entries.firstOrNull { it.name == saved.getOrNull(0) } ?: MainTab.HOME,
                browseMode = BrowseMode.entries.firstOrNull { it.name == saved.getOrNull(1) } ?: BrowseMode.SONGS,
                artist = saved.getOrNull(2),
                album = if (albumName != null && albumArtist != null) {
                    AlbumKey(albumName, albumArtist, saved.getOrNull(5).toBoolean())
                } else {
                    null
                },
                folderPath = saved.getOrNull(6).orEmpty(),
                smartPlaylist = SmartPlaylist.entries.firstOrNull { it.name == saved.getOrNull(7) },
                playlistId = saved.getOrNull(8),
                showImport = saved.getOrNull(9).toBoolean(),
                showNowPlaying = saved.getOrNull(10).toBoolean(),
            )
        }
    }
}

val NavStateSaver: Saver<NavState, Any> = listSaver(
    save = { it.toSaved() },
    restore = { NavState.fromSaved(it) },
)

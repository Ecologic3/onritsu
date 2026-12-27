package app.onritsu.android.ui

import androidx.compose.runtime.saveable.Saver
import app.onritsu.android.data.AlbumKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
sealed interface Page {
    /** Identifies the page, its sort order and the list it plays. */
    val key: String

    /** The row of the menu that is marked while the page is open. */
    val menuKey: String
        get() = key

    /** Opened from another page, which it leads back to. */
    val isDetail: Boolean
        get() = menuKey != key

    @Serializable
    enum class Fixed(val label: String, val icon: Glyph, private val parent: Fixed? = null) : Page {
        QUEUE("Queue", Glyph.QUEUE),
        ADD("Add music", Glyph.ADD),
        STATS("Stats", Glyph.STATS),
        ALL("All songs", Glyph.ALL),
        FAVORITES("Favorites", Glyph.HEART),
        RECENT("Recently added", Glyph.RECENT),
        TOP("Most played", Glyph.TOP),
        NEVER("Never played", Glyph.NEVER),
        PHONE("On this phone", Glyph.PHONE),
        ARTISTS("Artists", Glyph.ARTIST),
        ALBUMS("Albums", Glyph.ALBUM),
        FOLDERS("Folders", Glyph.FOLDER),
        MISSING("Missing", Glyph.ADD, ADD),
        SETTINGS("Settings", Glyph.GEAR),
        LIBRARIES("Libraries", Glyph.GEAR, SETTINGS),
        STATUS("Server status", Glyph.GEAR, SETTINGS),
        SIGN_IN("Sign in", Glyph.GEAR, SETTINGS),
        ;

        override val key: String get() = name.lowercase()
        override val menuKey: String get() = (parent ?: this).key
    }

    @Serializable
    data class Playlist(val id: String) : Page {
        override val key: String get() = "playlist:$id"
    }

    @Serializable
    data class Artist(val name: String) : Page {
        override val key: String get() = "artist:$name"
        override val menuKey: String get() = Fixed.ARTISTS.key
    }

    @Serializable
    data class Album(val album: AlbumKey) : Page {
        override val key: String get() = "album:${album.isSingles}|${album.artist}|${album.name}"
        override val menuKey: String get() = Fixed.ALBUMS.key
    }

    @Serializable
    data class Folder(val path: String) : Page {
        override val key: String get() = "folder:$path"
        override val menuKey: String get() = Fixed.FOLDERS.key

        fun child(name: String) = Folder(if (path.isEmpty()) name else "$path/$name")
    }
}

/** An open page. [id] tells two visits apart, so going back finds the page as it was left. */
@Serializable
data class NavEntry(
    val id: Int,
    val page: Page,
    val filter: String = "",
    /** Whether the filter field is open on narrow screens. */
    val filterOpen: Boolean = false,
)

/** Where the user is. Kept as plain data so Back, rotation and process death all use the same state. */
@Serializable
data class NavState(
    val entries: List<NavEntry> = listOf(NavEntry(0, Page.Fixed.ALL)),
    val nextId: Int = 1,
    val showNowPlaying: Boolean = false,
) {
    val entry: NavEntry get() = entries.last()
    val page: Page get() = entry.page

    /** The state one Back press leads to, or null when Back leaves the app. */
    fun back(): NavState? = when {
        showNowPlaying -> copy(showNowPlaying = false)
        entries.size > 1 -> copy(entries = entries.dropLast(1))
        else -> null
    }

    /** All songs is always the first page. A page that is open already starts anew at the top. */
    fun open(next: Page): NavState {
        val below = if (next == Page.Fixed.ALL) emptyList() else entries.filter { it.page != next }
        return NavState(below + NavEntry(nextId, next), nextId + 1)
    }

    /** For a page whose content is gone, such as a deleted playlist. */
    fun close(gone: Page): NavState =
        if (gone == Page.Fixed.ALL) this else copy(entries = entries.filter { it.page != gone })

    fun filter(text: String, open: Boolean = entry.filterOpen): NavState =
        copy(entries = entries.dropLast(1) + entry.copy(filter = text, filterOpen = open))

    fun toSaved(): String = json.encodeToString(this)

    companion object {
        /** An enum among other types can only be written this way. */
        private val json = Json { useArrayPolymorphism = true }

        fun fromSaved(saved: String): NavState =
            runCatching { json.decodeFromString<NavState>(saved) }.getOrNull()?.takeIf { it.entries.isNotEmpty() } ?: NavState()
    }
}

val NavStateSaver: Saver<NavState, String> = Saver(save = { it.toSaved() }, restore = { NavState.fromSaved(it) })

package app.onritsu.source

import android.content.Context
import java.io.File

/**
 * Finds new songs and fetches them on the phone itself, without a server. Onritsu has none. A build can
 * bring one along, see "Song sources" in docs/ARCHITECTURE.md. Never called on the main thread.
 */
interface SongSource {
    fun search(context: Context, query: String): List<SourceSong>

    /** Puts a song into [folder], which is empty: one that was found, or the one behind [link]. */
    fun fetch(context: Context, song: SourceSong?, link: String?, folder: File): SourceFile

    /** The service whose export [readLibrary] can read, or null. */
    val libraryName: String? get() = null

    /** Reads what the service gives its users, and returns it as JSON like the body of the server's `POST /import`. */
    fun readLibrary(context: Context, export: File): String = throw SourceException("Unsupported format")
}

data class SourceSong(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    /** Address of the cover. */
    val cover: String? = null,
)

/** A finished audio file in a format that can hold tags. The app writes them. */
data class SourceFile(
    val file: File,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    /** A JPEG or PNG. */
    val cover: File? = null,
)

/** What the user reads when a song was not found or fetched. */
class SourceException(message: String, cause: Throwable? = null) : Exception(message, cause)

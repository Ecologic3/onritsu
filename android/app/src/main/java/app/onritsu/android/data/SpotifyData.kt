package app.onritsu.android.data

import java.io.InputStream
import java.net.URLDecoder
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.zip.ZipInputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.decodeToSequence

/** What another service knew, as the server takes it. Everything names a song by its place in [songs]. */
@Serializable
class LibraryImport(
    /** Title, artist and album. */
    val songs: List<List<String?>>,
    val playlists: List<ImportedPlaylist>,
    /** The newest first. */
    val favorites: List<Int>,
    /**
     * The song, when it ended in Unix seconds, for how many milliseconds it was heard and how it ended,
     * one of [PLAY_COMPLETED], [PLAY_SKIPPED] or 0 if nobody knows.
     */
    val plays: List<LongArray>,
)

@Serializable
data class ImportedPlaylist(val name: String, val songs: List<Int>)

const val PLAY_COMPLETED = 1L
const val PLAY_SKIPPED = 2L

/**
 * Reads playlists, liked songs and plays from the data that Spotify gives its users, zipped or not.
 * The web app does the same in `spotify.ts`, and a test of both reads `web/src/lib/spotify.sample.zip`.
 */
@OptIn(ExperimentalSerializationApi::class)
object SpotifyData {
    class Source(val name: String, val open: () -> InputStream)

    /** The rest of the data is personal and not read at all. */
    private val HISTORY = Regex("(streaming_?history|endsong)[^/]*\\.json$", RegexOption.IGNORE_CASE)
    private val LIBRARY = Regex("(playlist|yourlibrary)[^/]*\\.json$", RegexOption.IGNORE_CASE)

    /** The players of Onritsu do not store shorter ones either. */
    private const val MIN_LISTENED_MS = 8_000L
    private const val LOCAL = "spotify:local:"

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun read(sources: List<Source>): LibraryImport {
        val libraries = ArrayList<Library>()
        eachFile(sources, LIBRARY) { libraries += json.decodeFromStream<Library>(it) }
        // The names in playlists are better than those of the plays, which name the artist of the album.
        val found = Collector()
        for (library in libraries) library.playlists.forEach(found::add)
        for (library in libraries) library.tracks.forEach(found::add)
        // One by one, because years of them would not fit into the memory of a phone.
        eachFile(sources, HISTORY) { file -> json.decodeToSequence<Play>(file, DecodeSequenceMode.ARRAY_WRAPPED).forEach(found::add) }
        if (found.songs.isEmpty()) throw UserMessageException("No Spotify data")
        return LibraryImport(found.songs, found.playlists, found.favorites, found.plays)
    }

    private fun eachFile(sources: List<Source>, names: Regex, read: (InputStream) -> Unit) {
        for (source in sources) {
            source.open().buffered().use { input ->
                try {
                    if (source.name.endsWith(".json", ignoreCase = true)) {
                        if (names.containsMatchIn(source.name)) read(input)
                    } else {
                        val zip = ZipInputStream(input)
                        var entry = zip.nextEntry ?: throw UserMessageException("Unsupported format")
                        while (true) {
                            if (names.containsMatchIn(entry.name)) read(zip)
                            entry = zip.nextEntry ?: break
                        }
                    }
                } catch (_: SerializationException) {
                    throw UserMessageException("Unsupported format")
                }
            }
        }
    }

    private class Collector {
        val songs = ArrayList<List<String?>>()
        val playlists = ArrayList<ImportedPlaylist>()
        val favorites = ArrayList<Int>()
        val plays = ArrayList<LongArray>()
        private val known = HashMap<String, Int>()

        /** The place of a song, or null without a name. The first name of a song stays. */
        private fun song(title: String?, artist: String?, album: String?, uri: String?): Int? {
            val clean = title?.trim().orEmpty()
            val by = artist?.trim().orEmpty()
            val on = album?.trim()?.ifEmpty { null }
            if (clean.isEmpty() || by.isEmpty()) return null
            val at = uri?.let { known[it] } ?: known.getOrPut("$by\n$clean") {
                songs += listOf(clean, by, on)
                songs.lastIndex
            }
            if (uri != null) known[uri] = at
            if (songs[at][2] == null && on != null) songs[at] = songs[at].take(2) + on
            return at
        }

        private fun song(item: Item): Int? {
            val local = item.localTrack?.uri?.takeIf { it.startsWith(LOCAL) }
            if (local != null) {
                val parts = local.removePrefix(LOCAL).split(':').map { decode(it) }
                return song(parts.getOrNull(2), parts[0], parts.getOrNull(1), local)
            }
            return item.track?.let { song(it.trackName, it.artistName, it.albumName, it.trackUri) }
        }

        fun add(playlist: Playlist) {
            val entries = playlist.items.mapNotNull { song(it) }
            val name = playlist.name.trim()
            if (name.isNotEmpty() && entries.isNotEmpty()) playlists += ImportedPlaylist(name, entries)
        }

        fun add(track: SavedTrack) {
            song(track.track, track.artist, track.album, track.uri)?.let { favorites += it }
        }

        fun add(play: Play) {
            // The list of the last year has no seconds and says nothing about the end.
            val at = if (play.endTime != null) {
                song(play.trackName, play.artistName, null, null)
            } else {
                song(play.title, play.artist, play.album, play.uri)
            }
            val ended = play.endedAt()
            val listened = play.msPlayed ?: play.ms ?: 0L
            if (at == null || ended == null || listened < MIN_LISTENED_MS) return
            plays += longArrayOf(at.toLong(), ended, listened, play.end())
        }

        private fun decode(part: String): String =
            try {
                URLDecoder.decode(part, "UTF-8").trim()
            } catch (_: IllegalArgumentException) {
                part
            }
    }

    @Serializable
    private class Library(val playlists: List<Playlist> = emptyList(), val tracks: List<SavedTrack> = emptyList())

    @Serializable
    private class Playlist(val name: String = "", val items: List<Item> = emptyList())

    @Serializable
    private class Item(val track: Track? = null, val localTrack: LocalTrack? = null)

    @Serializable
    private class LocalTrack(val uri: String? = null)

    @Serializable
    private class Track(
        val trackName: String? = null,
        val artistName: String? = null,
        val albumName: String? = null,
        val trackUri: String? = null,
    )

    @Serializable
    private class SavedTrack(val track: String? = null, val artist: String? = null, val album: String? = null, val uri: String? = null)

    /** From the list of the last year or from the one of all years. */
    @Serializable
    private class Play(
        val endTime: String? = null,
        val trackName: String? = null,
        val artistName: String? = null,
        val msPlayed: Long? = null,
        val ts: String? = null,
        @SerialName("ms_played") val ms: Long? = null,
        @SerialName("master_metadata_track_name") val title: String? = null,
        @SerialName("master_metadata_album_artist_name") val artist: String? = null,
        @SerialName("master_metadata_album_album_name") val album: String? = null,
        @SerialName("spotify_track_uri") val uri: String? = null,
        @SerialName("reason_end") val reasonEnd: String? = null,
        val skipped: JsonPrimitive? = null,
    ) {
        /** In UTC. */
        fun endedAt(): Long? =
            try {
                endTime?.let { LocalDateTime.parse(it.replace(' ', 'T')).toEpochSecond(ZoneOffset.UTC) }
                    ?: ts?.let { Instant.parse(it).epochSecond }
            } catch (_: DateTimeException) {
                null
            }

        fun end(): Long = when {
            reasonEnd == "trackdone" -> PLAY_COMPLETED
            skipped?.content == "true" || reasonEnd == "fwdbtn" || reasonEnd == "backbtn" -> PLAY_SKIPPED
            else -> 0L
        }
    }
}

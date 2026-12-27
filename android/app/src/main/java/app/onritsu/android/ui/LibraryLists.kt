package app.onritsu.android.ui

import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import app.onritsu.android.data.AlbumGroup
import app.onritsu.android.data.Artists
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity
import java.text.Normalizer
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToLong

data class ArtistGroup(val name: String, val tracks: List<TrackEntity>)

data class FolderEntry(val name: String, val trackCount: Int)

data class FolderListing(val folders: List<FolderEntry>, val tracks: List<TrackEntity>)

enum class SortOrder(val label: String) {
    DEFAULT("Default"),
    TITLE("Title"),
    ARTIST("Artist"),
    ALBUM("Album"),
    LENGTH("Length"),
    ADDED("Date added"),
}

/** Lists without an order of their own go by artist. */
val Page.defaultSort: SortOrder
    get() = when (this) {
        Page.Fixed.ALL, Page.Fixed.NEVER, Page.Fixed.PHONE -> SortOrder.ARTIST
        else -> SortOrder.DEFAULT
    }

/** A line of a song list. [index] is its place in the list without a filter or sort order. */
data class SongItem(val key: String, val index: Int, val track: TrackEntity)

/** What a list shows, ready to draw. */
class ShownSongs(val items: List<SongItem>) {
    val tracks: List<TrackEntity> = items.map { it.track }
    val summary: String = songSummary(tracks)
}

fun shownSongs(tracks: List<TrackEntity>, filter: String, sort: SortOrder): ShownSongs {
    val keys = occurrenceKeys(tracks.map { it.id })
    val items = tracks.mapIndexed { i, track -> SongItem(keys[i], i, track) }
    val matches = songMatcher(filter) ?: return ShownSongs(sortSongs(items, sort))
    return ShownSongs(sortSongs(items.filter { matches(it.track) }, sort))
}

/** Every word has to be in the title, artist or album. Null without a filter. */
fun songMatcher(filter: String): ((TrackEntity) -> Boolean)? =
    textMatcher(filter)?.let { matches -> { matches("${it.title}\n${it.artist}\n${it.album.orEmpty()}") } }

/** True for texts with every word of [filter]. Case and accents do not matter. */
private fun textMatcher(filter: String): ((String) -> Boolean)? {
    val words = foldText(filter).split(WHITESPACE).filter { it.isNotEmpty() }
    if (words.isEmpty()) return null
    return { text -> foldText(text).let { folded -> words.all { it in folded } } }
}

private val WHITESPACE = Regex("\\s+")
private val ACCENTS = Regex("\\p{M}+")

internal fun foldText(text: String): String {
    val plain = if (text.all { it.code < 128 }) text else Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "")
    return plain.lowercase(Locale.ROOT)
}

/** Ascending, except that the newest songs come first. Equal songs keep their order. */
private fun sortSongs(items: List<SongItem>, sort: SortOrder): List<SongItem> = when (sort) {
    SortOrder.DEFAULT -> items
    SortOrder.TITLE -> sortByText(items) { it.title }
    SortOrder.ARTIST -> sortByText(items) { it.artist }
    SortOrder.ALBUM -> sortByText(items) { it.album.orEmpty() }
    SortOrder.LENGTH -> items.sortedBy { it.track.durationMs }
    SortOrder.ADDED -> items.sortedByDescending { it.track.createdAt }
}

private fun sortByText(items: List<SongItem>, text: (TrackEntity) -> String): List<SongItem> {
    val collator = Collator.getInstance().apply {
        strength = Collator.PRIMARY
        // "Part 2" comes before "Part 10".
        (this as? RuleBasedCollator)?.numericCollation = true
    }
    return items.map { it to collator.getCollationKey(text(it.track)) }.sortedBy { it.second }.map { it.first }
}

/** For example "42 / 2:40:00 / 272 MB". */
fun songSummary(tracks: List<TrackEntity>): String =
    "${tracks.size} / ${formatMs(tracks.sumOf { it.durationMs })} / ${sizeText(tracks.sumOf { it.fileSize })}"

fun sizeText(bytes: Long): String {
    val megabytes = (bytes / 1e6).roundToLong()
    return if (megabytes < 1000L) "$megabytes MB" else String.format(Locale.US, "%.1f GB", bytes / 1e9)
}

/** A song with several artists is in the group of each, behind the songs they made alone. */
fun groupArtists(tracks: List<TrackEntity>): List<ArtistGroup> {
    val artists = Artists.of(tracks)
    return tracks
        .flatMap { track -> artists.keysOf(track.artist).map { it to track } }
        .groupBy({ it.first }, { it.second })
        .map { (key, list) -> ArtistGroup(artists.nameOf(key), list.sortedBy { artists.keysOf(it.artist).size > 1 }) }
        .sortedBy { it.name.lowercase() }
}

/** The songs of one artist, in the same order as in their group. */
fun artistSongs(tracks: List<TrackEntity>, name: String): List<TrackEntity> {
    val artists = Artists.of(tracks)
    return tracks.filter { artists.isBy(it.artist, name) }.sortedBy { artists.keysOf(it.artist).size > 1 }
}

fun filterArtists(groups: List<ArtistGroup>, filter: String): List<ArtistGroup> =
    textMatcher(filter)?.let { matches -> groups.filter { matches(it.name) } } ?: groups

fun filterAlbums(groups: List<AlbumGroup>, filter: String): List<AlbumGroup> =
    textMatcher(filter)?.let { matches -> groups.filter { matches("${it.key.name}\n${it.key.artist}") } } ?: groups

fun filterMissing(songs: List<WantedSong>, filter: String): List<WantedSong> =
    textMatcher(filter)?.let { matches -> songs.filter { matches("${it.title}\n${it.artist}\n${it.album.orEmpty()}") } } ?: songs

fun filterFolders(folders: List<FolderEntry>, filter: String): List<FolderEntry> =
    textMatcher(filter)?.let { matches -> folders.filter { matches(it.name) } } ?: folders

fun listFolder(tracks: List<TrackEntity>, path: String): FolderListing {
    val prefix = if (path.isEmpty()) "" else "$path/"
    val counts = HashMap<String, Int>()
    val direct = mutableListOf<TrackEntity>()
    for (t in tracks) {
        val norm = folderPath(t)
        if (!norm.startsWith(prefix)) continue
        val rest = norm.removePrefix(prefix)
        val slash = rest.indexOf('/')
        if (slash >= 0) {
            counts.merge(rest.substring(0, slash), 1, Int::plus)
        } else {
            direct += t
        }
    }
    return FolderListing(
        folders = counts.map { (name, count) -> FolderEntry(name, count) }.sortedBy { it.name.lowercase() },
        tracks = direct.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { folderPath(it) }),
    )
}

fun folderPath(track: TrackEntity): String = track.relPath.replace('\\', '/').trimStart('/')

/** List keys that stay unique when the same song is queued more than once. */
fun occurrenceKeys(ids: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return ids.map { id ->
        val n = seen.merge(id, 1, Int::plus)!!
        "$id#$n"
    }
}

fun <T> List<T>.withMoved(from: Int, to: Int): List<T> {
    if (from == to || from !in indices || to !in indices) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

fun countDownloadable(tracks: List<TrackEntity>): Int =
    tracks.count { it.isDownloadable }

/** Index of the lyric line being sung at [positionMs], or -1 before the first one. */
fun activeLyricIndex(lines: List<SyncedLineDto>, positionMs: Long): Int {
    val sec = positionMs / 1000.0 + 0.15
    return lines.indexOfLast { it.t <= sec }
}

fun playedFraction(positionMs: Long, durationMs: Long): Float =
    if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

/** Playback position under a finger at [x] on a bar of [width] pixels. */
fun seekTarget(x: Float, width: Int, durationMs: Long): Long {
    if (width <= 0 || durationMs <= 0L) return 0L
    return ((x / width.toFloat()).coerceIn(0f, 1f).toDouble() * durationMs).toLong()
}

const val WAVE_BAR = 2.5f
const val WAVE_STEP = 4f
private const val NO_WAVE = 0.25f

/** Heights of the bars that fit into [width] dp, from 0 to 1: each one the highest peak of its share. */
fun waveBars(peaks: List<Float>?, width: Float): FloatArray {
    val count = floor((width + WAVE_STEP - WAVE_BAR) / WAVE_STEP).toInt().coerceAtLeast(0)
    if (peaks.isNullOrEmpty()) return FloatArray(count) { NO_WAVE }
    return FloatArray(count) { i ->
        val from = i * peaks.size / count
        val to = ((i + 1) * peaks.size / count).coerceIn(from + 1, peaks.size)
        (from until to).maxOf { peaks[it] }.coerceIn(0f, 1f)
    }
}

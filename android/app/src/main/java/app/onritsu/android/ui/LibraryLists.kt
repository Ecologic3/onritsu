package app.onritsu.android.ui

import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity

data class ArtistGroup(val name: String, val tracks: List<TrackEntity>)

data class FolderEntry(val name: String, val trackCount: Int)

data class FolderListing(val folders: List<FolderEntry>, val tracks: List<TrackEntity>)

fun filterTracks(tracks: List<TrackEntity>, query: String): List<TrackEntity> {
    val q = query.trim()
    if (q.isEmpty()) return tracks
    return tracks.filter {
        it.title.contains(q, ignoreCase = true) ||
            it.artist.contains(q, ignoreCase = true) ||
            it.album?.contains(q, ignoreCase = true) == true
    }
}

fun groupArtists(tracks: List<TrackEntity>): List<ArtistGroup> =
    tracks
        .groupBy { it.artist }
        .map { (name, list) -> ArtistGroup(name, list) }
        .sortedBy { it.name.lowercase() }

fun listFolder(tracks: List<TrackEntity>, path: String): FolderListing {
    val prefix = if (path.isEmpty()) "" else "$path/"
    val counts = HashMap<String, Int>()
    val direct = mutableListOf<TrackEntity>()
    for (t in tracks) {
        val norm = t.relPath.replace('\\', '/').trimStart('/')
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
        tracks = direct,
    )
}

/** List keys that stay unique when the same track is queued more than once. */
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
    tracks.count { it.remoteId != null && it.offlinePath.isNullOrBlank() }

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

package app.onritsu.android.data

import androidx.room.withTransaction
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalScanner
import java.text.Normalizer
import kotlin.math.abs

/**
 * Shows a song that is both on this phone and on the server once. The server's row stays and plays
 * the file of the phone. The phone's row is hidden, with [TrackEntity.twinId] naming the other one.
 */
class Twins(
    private val db: OnritsuDatabase,
    private val playlistEdits: PlaylistEdits,
) {
    private val dao = db.dao()

    /**
     * Pairs what belongs together now and separates what no longer does. Returns the rows that were
     * replaced in the lists, by the id of the old one.
     */
    suspend fun link(): Map<String, String> = db.withTransaction {
        val server = dao.getTracksBySource("remote").associateBy { it.id }
        val phone = dao.getTracksBySourceWithMissing("local").sortedBy { it.missingSince != null }
        val pairs = TwinMatcher.match(phone.filter { it.missingSince == null }, server.values)

        val replaced = HashMap<String, String>()
        for (song in phone) {
            val old = song.twinId
            // A file that is missing may come back, or be all that is left after signing out.
            val new = pairs[song.id] ?: old?.takeIf { song.missingSince != null && it in server }
            if (old == new) continue
            // The song left the server or this phone signed out, so everything goes on here.
            if (old != null && old !in server) {
                giveBack(song, old)
                replaced[old] = song.id
            }
            if (new == null) {
                // What happens to the song from now on is only known to the server's row.
                if (old != null && old in server) dao.setFavorite(song.id, false, 0L, false)
                dao.setTwin(song.id, null, null)
            } else {
                handOver(song, server.getValue(new))
                dao.setTwin(song.id, new, TwinMatcher.keyOf(song))
                replaced[song.id] = new
            }
        }
        if (replaced.isNotEmpty()) dao.recountLocalPlays()

        val fileOf = phone.filter { it.id in pairs }.associateBy { pairs.getValue(it.id) }
        for (row in server.values) {
            val file = fileOf[row.id]
            if (row.localUri != file?.localUri || row.lyricsUri != file?.lyricsUri) {
                dao.setPhoneFile(row.id, file?.localUri, file?.lyricsUri)
            }
        }
        dao.copyFavoritesToTwins()
        replaced
    }

    /** Favorite, plays and playlist entries of [song], which is only on this phone, become those of [target]. */
    internal suspend fun handOver(song: TrackEntity, target: TrackEntity) {
        // Only what was made here. After an earlier pairing it is a copy of the server's.
        if (song.isFavorite && !(dao.getTrackById(target.id)?.isFavorite ?: false)) {
            dao.setFavorite(target.id, true, song.favoritedAt, pendingSync = target.remoteId != null)
        }
        val plays = dao.countOwnPlays(song.id)
        target.remoteId?.let { dao.sendOwnPlays(song.id, target.id, it) }
        dao.movePlays(song.id, target.id)
        if (plays > 0) dao.addPlays(target.id, plays)
        playlistEdits.replaceTrack(song.id, target.id)
    }

    private suspend fun giveBack(song: TrackEntity, oldId: String) {
        dao.movePlays(oldId, song.id)
        playlistEdits.replaceTrack(oldId, song.id)
    }
}

object TwinMatcher {
    /** Both sides read the length from the same data, but not with the same program. */
    private const val MAX_LENGTH_DIFFERENCE_MS = 2_000L

    fun keyOf(track: TrackEntity): String = "${plainText(track.artist)}\n${plainText(track.title)}"

    /** The song as it was before it was edited on this phone. */
    private fun unedited(song: TrackEntity): TrackEntity? =
        song.editedFrom?.let { song.copy(title = it.title, artist = it.artist, album = it.album) }

    /** Ids of server songs by those of the same songs on the phone. */
    fun match(phone: List<TrackEntity>, server: Collection<TrackEntity>): Map<String, String> {
        val byId = server.associateBy { it.id }
        val pairs = HashMap<String, String>()
        val taken = HashSet<String>()
        for (song in phone) {
            val twin = byId[song.twinId ?: song.lastTwinId ?: continue] ?: continue
            // New tags on the server do not make it another song, nor do edits made here.
            val keys = listOfNotNull(song, unedited(song)).map { keyOf(it) }
            val same = sameLength(song, twin) && (song.twinKey in keys || keyOf(twin) in keys)
            if (same && taken.add(twin.id)) pairs[song.id] = twin.id
        }
        val byKey = server.filter { it.id !in taken }.groupBy { keyOf(it) }
        for (song in phone) {
            if (song.id in pairs) continue
            val twin = listOfNotNull(song, unedited(song))
                .firstNotNullOfOrNull { best(it, byKey[keyOf(it)].orEmpty().filter { row -> row.id !in taken }) } ?: continue
            taken += twin.id
            pairs[song.id] = twin.id
        }
        return pairs
    }

    private fun best(song: TrackEntity, server: List<TrackEntity>): TrackEntity? = server
        .filter { sameLength(song, it) && sameAlbum(song, it) && isSure(song, it) }
        .minWithOrNull(
            compareBy<TrackEntity>(
                { it.fileSize != song.fileSize },
                { plainText(it.album) != plainText(song.album) },
                { abs(it.durationMs - song.durationMs) },
                { it.id },
            ),
        )

    private fun sameLength(a: TrackEntity, b: TrackEntity) =
        a.durationMs > 0L && abs(a.durationMs - b.durationMs) <= MAX_LENGTH_DIFFERENCE_MS

    /** The same recording on two albums stays two songs. */
    private fun sameAlbum(a: TrackEntity, b: TrackEntity): Boolean {
        val (x, y) = plainText(a.album) to plainText(b.album)
        return x == y || x.isEmpty() || y.isEmpty()
    }

    /** Without an artist the title is often just the name of the file. */
    private fun isSure(a: TrackEntity, b: TrackEntity) =
        plainText(a.artist) != plainText(LocalScanner.UNKNOWN_ARTIST) || a.fileSize == b.fileSize
}

private val SPACES = Regex("\\s+")

/** Text without the differences that two readers of the same tags can have. */
internal fun plainText(text: String?): String =
    Normalizer.normalize(text.orEmpty(), Normalizer.Form.NFKC).lowercase().trim().replace(SPACES, " ")

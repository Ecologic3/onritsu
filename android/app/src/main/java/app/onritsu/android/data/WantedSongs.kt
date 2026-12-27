package app.onritsu.android.data

import androidx.room.withTransaction
import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.MatchedDto
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.db.WANTED_ID_PREFIX
import java.util.UUID

/** A song of an import that is not in the library yet. */
data class WantedSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val isFavorite: Boolean,
    /** Without the skipped ones. */
    val plays: Int,
    /** The server knows it, this phone does not. */
    val isOnServer: Boolean = false,
)

/**
 * Takes in what another service knew when there is no server to do it. Songs that are not here yet
 * become rows without a file, which hold their places in playlists, their favorite and their plays.
 */
class WantedSongs(
    private val db: OnritsuDatabase,
    private val playlistEdits: PlaylistEdits,
    private val twins: Twins,
) {
    private val dao = db.dao()

    /** Takes in everything or nothing. The same data again only adds what is new in it. */
    suspend fun import(data: LibraryImport): ImportReportDto = db.withTransaction {
        val matcher = matcher()
        val now = System.currentTimeMillis()
        val rows = data.songs.map { (title, artist, album) ->
            matcher.find(title!!, artist!!, album) ?: placeholder(title, artist, album, now / 1000L)
        }
        val listed = (data.playlists.flatMap { it.songs } + data.favorites).distinct()
        val used = listed + data.plays.map { it[0].toInt() }
        dao.insertTracks(used.distinct().map { rows[it] }.filter { it.isWanted }.distinctBy { it.id })

        val names = HashMap<String, Int>()
        for (playlist in data.playlists) {
            val name = shortPlaylistName(playlist.name)
            val nth = (names[name] ?: 0) + 1
            names[name] = nth
            // Always the same, also after it was renamed here.
            val id = "local_pl_${idOf("imported-playlist", name, nth)}"
            if (dao.getPlaylistById(id) == null) playlistEdits.create(name, id)
            playlistEdits.add(id, playlist.songs.map { rows[it].id })
        }
        data.favorites.forEachIndexed { i, song ->
            val row = dao.getTrackById(rows[song].id) ?: return@forEachIndexed
            if (!row.isFavorite) dao.setFavorite(row.id, true, now - i, pendingSync = row.remoteId != null)
        }
        val plays = importPlays(data, rows, now / 1000L)
        dao.recountLocalPlays()
        ImportReportDto(
            playlists = data.playlists.size,
            songs = MatchedDto(listed.count { !rows[it].isWanted }, listed.size),
            plays = plays,
        )
    }

    private suspend fun importPlays(data: LibraryImport, rows: List<TrackEntity>, now: Long): MatchedDto {
        val titles = data.songs.map { SongMatcher.nameKey(it[0]!!) }
        val seen = HashSet<UUID>()
        var matched = 0
        // One service can have two lists of the same plays, and only one of them knows how a play ended.
        for (batch in data.plays.sortedBy { it[3] == 0L }.chunked(PLAY_BATCH)) {
            val events = batch.mapNotNull { (song, endedAt, listenedMs, end) ->
                val startedAt = endedAt - listenedMs / 1000L
                if (startedAt !in EARLIEST_PLAY..now) return@mapNotNull null
                val row = rows[song.toInt()]
                val id = idOf("imported-play", titles[song.toInt()], endedAt / 60L)
                if (!seen.add(id)) return@mapNotNull null
                if (!row.isWanted) matched++
                val isWhole = isWhole(listenedMs, row.durationMs)
                PlayEventEntity(
                    id = id.toString(),
                    trackId = row.id,
                    remoteTrackId = row.remoteId,
                    startedAt = startedAt,
                    listenedMs = if (row.durationMs > 0L) listenedMs.coerceAtMost(row.durationMs) else listenedMs,
                    durationMs = row.durationMs,
                    completed = end == PLAY_COMPLETED || (end == 0L && isWhole),
                    skipped = end == PLAY_SKIPPED || (end == 0L && !isWhole && listenedMs < MIN_PLAYED_MS),
                    synced = row.remoteId == null,
                ) to end
            }
            dao.insertPlayEvents(events.map { it.first }).forEachIndexed { i, added ->
                val (event, end) = events[i]
                when {
                    added == -1L -> if (end != 0L) dao.setPlayEnd(event.id, event.completed, event.skipped)
                    // Those of the phone are counted at the end.
                    event.remoteTrackId != null && !event.skipped -> dao.incrementPlayCount(event.trackId)
                }
            }
        }
        return MatchedDto(matched, seen.size)
    }

    /** Runs after everything that brings songs or changes their names. */
    suspend fun fill() {
        if (dao.getWantedTracks().isEmpty()) return
        db.withTransaction {
            val matcher = matcher()
            for (song in dao.getWantedTracks()) {
                matcher.find(song.title, song.artist, song.album)?.let { replace(song, it) }
            }
            dao.deleteUnusedWantedTracks()
        }
    }

    /** Takes [trackId] for the wanted song, whatever its name is. */
    suspend fun take(wantedId: String, trackId: String) = db.withTransaction {
        // It can have been found by its name before.
        val song = dao.getTrackById(wantedId)?.takeIf { it.isWanted } ?: return@withTransaction
        val track = dao.getTrackById(trackId) ?: throw UserMessageException("Song is no longer in the library")
        replace(song, track.twinId?.let { dao.getTrackById(it) } ?: track)
    }

    /** Takes the song out of one playlist, or out of the favorites and every playlist. Its plays still wait for it. */
    suspend fun remove(wantedId: String, playlistId: String?) = db.withTransaction {
        if (playlistId == null) dao.setFavorite(wantedId, favorite = false, favoritedAt = 0L, pendingSync = false)
        for (id in playlistId?.let { listOf(it) } ?: dao.getPlaylistsWith(wantedId)) playlistEdits.remove(id, wantedId)
        dao.deleteUnusedWantedTracks()
    }

    private suspend fun replace(song: TrackEntity, track: TrackEntity) {
        dao.setLengthOfPlays(song.id, track.durationMs)
        twins.handOver(song, track)
        dao.deleteTracksByIds(listOf(song.id))
    }

    /** The songs that are here, the ones of the phone and of the server. */
    private suspend fun matcher(): SongMatcher<TrackEntity> {
        val rows = dao.getAllTracksWithMissing().filter { it.missingSince == null && it.twinId == null }
        return SongMatcher(rows.sortedWith(compareBy({ it.createdAt }, { it.id }))) {
            SongMatcher.Name(it.title, it.artist, it.album, it.albumArtist)
        }
    }

    private fun placeholder(title: String, artist: String, album: String?, now: Long) = TrackEntity(
        id = "$WANTED_ID_PREFIX${idOf("wanted", SongMatcher.nameKey(artist), SongMatcher.nameKey(title))}",
        source = "local",
        relPath = title,
        format = "",
        durationMs = 0L,
        title = title,
        artist = artist,
        album = album,
        missingSince = now,
    )

    private fun idOf(vararg parts: Any): UUID = UUID.nameUUIDFromBytes(parts.joinToString("\u0000").toByteArray())

    companion object {
        /** The year 2000, like the server. */
        private const val EARLIEST_PLAY = 946_684_800L

        /** Where nobody knows how a play ended, a shorter one was skipped. */
        private const val MIN_PLAYED_MS = 30_000L
        private const val PLAY_BATCH = 500

        /** Nearly all of the song. */
        private fun isWhole(listenedMs: Long, durationMs: Long) = durationMs > 0L && listenedMs >= durationMs * 9 / 10

        private fun shortPlaylistName(name: String): String =
            name.trim().let { if (it.codePointCount(0, it.length) > 120) it.substring(0, it.offsetByCodePoints(0, 120)) else it }
    }
}

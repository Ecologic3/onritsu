package app.onritsu.android.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import app.onritsu.android.data.WantedSong
import kotlinx.coroutines.flow.Flow

/** SQLite before Android 11 accepts at most 999 bound values, so callers split longer lists. */
const val MAX_SQL_IDS = 900

@Dao
interface OnritsuDao {
    // Tracks. Every list leaves out rows whose file is currently missing, and songs of the phone
    // that the server has too.
    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL ORDER BY artist COLLATE NOCASE ASC, COALESCE(album, '') COLLATE NOCASE ASC, COALESCE(discNumber, 0) ASC, COALESCE(trackNumber, 0) ASC, title COLLATE NOCASE ASC")
    fun observeAllTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL AND (source = 'local' OR localUri IS NOT NULL OR (offlinePath IS NOT NULL AND offlinePath != '')) ORDER BY artist COLLATE NOCASE ASC, title COLLATE NOCASE ASC")
    fun observeOfflineTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL AND isFavorite = 1 ORDER BY favoritedAt DESC, title COLLATE NOCASE ASC, id ASC")
    fun observeFavoriteTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL AND playCount > 0 ORDER BY playCount DESC, title COLLATE NOCASE ASC LIMIT 50")
    fun observeMostPlayedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL ORDER BY createdAt DESC, title COLLATE NOCASE ASC LIMIT 50")
    fun observeRecentlyAddedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE missingSince IS NULL AND twinId IS NULL AND playCount = 0 ORDER BY artist COLLATE NOCASE ASC, title COLLATE NOCASE ASC LIMIT 200")
    fun observeNeverPlayedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT artist, COUNT(*) AS songs FROM tracks WHERE missingSince IS NULL AND twinId IS NULL GROUP BY artist")
    fun observeArtistNames(): Flow<List<ArtistName>>

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    fun observeTrack(id: String): Flow<TrackEntity?>

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    suspend fun getTrackById(id: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE id IN (:ids)")
    suspend fun getTracksByIds(ids: List<String>): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE source = :source AND missingSince IS NULL")
    suspend fun getTracksBySource(source: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE source = :source")
    suspend fun getTracksBySourceWithMissing(source: String): List<TrackEntity>

    @Query("SELECT * FROM tracks")
    suspend fun getAllTracksWithMissing(): List<TrackEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTracks(tracks: List<TrackEntity>)

    @Update(entity = TrackEntity::class)
    suspend fun updateRemoteTracks(rows: List<RemoteTrackUpdate>)

    @Update(entity = TrackEntity::class)
    suspend fun updateLocalFiles(rows: List<LocalFileUpdate>)

    @Update(entity = TrackEntity::class)
    suspend fun updateTags(row: TagUpdate): Int

    @Query("UPDATE tracks SET missingSince = :since WHERE id IN (:ids) AND missingSince IS NULL")
    suspend fun markTracksMissing(ids: List<String>, since: Long)

    @Query("UPDATE tracks SET missingSince = NULL, lyricsUri = :lyricsUri WHERE id = :id")
    suspend fun setLocalFilePresent(id: String, lyricsUri: String?)

    @Query("DELETE FROM tracks WHERE id IN (:ids)")
    suspend fun deleteTracksByIds(ids: List<String>)

    @Query("DELETE FROM tracks WHERE source = 'remote'")
    suspend fun deleteAllRemoteTracks()

    @Query("DELETE FROM tracks WHERE source = 'remote' AND (offlinePath IS NULL OR offlinePath = '')")
    suspend fun deleteRemoteTracksWithoutFile()

    @Query("UPDATE tracks SET isFavorite = :favorite, favoritedAt = :favoritedAt, pendingFavoriteSync = :pendingSync WHERE id = :trackId")
    suspend fun setFavorite(trackId: String, favorite: Boolean, favoritedAt: Long, pendingSync: Boolean): Int

    @Query("UPDATE tracks SET isFavorite = :favorite, favoritedAt = :favoritedAt WHERE id = :trackId AND pendingFavoriteSync = 0")
    suspend fun setFavoriteFromServer(trackId: String, favorite: Boolean, favoritedAt: Long)

    @Query("SELECT * FROM tracks WHERE pendingFavoriteSync = 1 AND remoteId IS NOT NULL")
    suspend fun getPendingFavoriteTracks(): List<TrackEntity>

    /** Only clears the flag when the favorite still has the value that was sent. */
    @Query("UPDATE tracks SET pendingFavoriteSync = 0 WHERE id = :trackId AND isFavorite = :sent")
    suspend fun clearPendingFavoriteSync(trackId: String, sent: Boolean)

    @Query("UPDATE tracks SET pendingFavoriteSync = 0 WHERE pendingFavoriteSync = 1")
    suspend fun forgetPendingFavorites()

    @Query("UPDATE tracks SET offlinePath = :path, offlineServerSize = :serverSize WHERE id = :trackId")
    suspend fun setOfflineFile(trackId: String, path: String?, serverSize: Long?): Int

    @Query("UPDATE tracks SET offlineServerSize = :serverSize WHERE id = :trackId AND offlinePath IS NOT NULL")
    suspend fun setOfflineServerSize(trackId: String, serverSize: Long)

    @Query("UPDATE tracks SET coverPath = :path WHERE id = :trackId")
    suspend fun setCoverPath(trackId: String, path: String?): Int

    @Query("UPDATE tracks SET coverPath = :path, hasCover = :path IS NOT NULL WHERE id = :trackId")
    suspend fun setLocalCover(trackId: String, path: String?)

    @Query("UPDATE tracks SET playCount = playCount + 1 WHERE id = :trackId")
    suspend fun incrementPlayCount(trackId: String)

    @Query("UPDATE tracks SET playCount = :count WHERE id = :trackId")
    suspend fun setPlayCount(trackId: String, count: Int)

    @Query("UPDATE tracks SET playCount = (SELECT COUNT(*) FROM play_events e WHERE e.trackId = tracks.id AND e.skipped = 0) WHERE source = 'local'")
    suspend fun recountLocalPlays()

    @Query("SELECT * FROM tracks WHERE source = 'local' AND missingSince IS NULL AND twinId IS NULL AND loudnessFailures < :maxFailures ORDER BY playCount DESC, createdAt DESC")
    suspend fun getAnalyzableTracks(maxFailures: Int): List<TrackEntity>

    @Query("UPDATE tracks SET replayGainDb = :gainDb, loudnessFailures = 0 WHERE id = :trackId AND fileSize = :fileSize AND fileModifiedAt = :modifiedAt")
    suspend fun setLoudness(trackId: String, gainDb: Double, fileSize: Long, modifiedAt: Long)

    @Query("UPDATE tracks SET replayGainDb = :gainDb WHERE id = :trackId AND replayGainDb IS NULL")
    suspend fun setServerLoudness(trackId: String, gainDb: Double)

    @Query("UPDATE tracks SET loudnessFailures = loudnessFailures + 1 WHERE id = :trackId")
    suspend fun addLoudnessFailure(trackId: String)

    // Songs that are both on the phone and on the server
    @Query(
        """
        UPDATE tracks SET
            lastTwinId = COALESCE(:twinId, twinId, lastTwinId),
            twinId = :twinId,
            twinKey = COALESCE(:twinKey, twinKey)
        WHERE id = :id
        """,
    )
    suspend fun setTwin(id: String, twinId: String?, twinKey: String?)

    @Query("UPDATE tracks SET tagsBefore = :tags WHERE id = :id")
    suspend fun setTagsBefore(id: String, tags: String?)

    @Query("SELECT * FROM tracks WHERE tagsBefore IS NOT NULL AND twinId IS NOT NULL")
    suspend fun getUnsentTagEdits(): List<TrackEntity>

    @Query("UPDATE tracks SET localUri = :localUri, lyricsUri = :lyricsUri WHERE id = :id")
    suspend fun setPhoneFile(id: String, localUri: String?, lyricsUri: String?)

    /** Keeps the favorites of the hidden rows up to date, for the time after signing out. */
    @Query(
        """
        UPDATE tracks SET
            isFavorite = (SELECT t.isFavorite FROM tracks t WHERE t.id = tracks.twinId),
            favoritedAt = (SELECT t.favoritedAt FROM tracks t WHERE t.id = tracks.twinId)
        WHERE twinId IN (SELECT id FROM tracks)
        """,
    )
    suspend fun copyFavoritesToTwins()

    @Query("SELECT COUNT(*) FROM play_events WHERE trackId = :id AND remoteTrackId IS NULL AND skipped = 0")
    suspend fun countOwnPlays(id: String): Int

    /** Plays the server has never heard of are sent with the next sync. */
    @Query("UPDATE play_events SET trackId = :twinId, remoteTrackId = :remoteId, synced = 0 WHERE trackId = :id AND remoteTrackId IS NULL")
    suspend fun sendOwnPlays(id: String, twinId: String, remoteId: String)

    @Query("UPDATE play_events SET trackId = :to WHERE trackId = :from")
    suspend fun movePlays(from: String, to: String)

    @Query("UPDATE tracks SET playCount = playCount + :plays WHERE id = :id")
    suspend fun addPlays(id: String, plays: Int)

    // Songs of an import that are not here yet
    /** Those of one playlist in its order, or all that are favorites or in a playlist, the most played first. */
    @Query(
        """
        SELECT t.id, t.title, t.artist, t.album, t.isFavorite, t.playCount AS plays, 0 AS isOnServer FROM tracks t
        LEFT JOIN playlist_tracks pt ON pt.trackId = t.id AND pt.playlistId = :playlistId
        WHERE t.id LIKE '$WANTED_ID_PREFIX%' AND CASE WHEN :playlistId IS NULL
            THEN t.isFavorite = 1 OR EXISTS (SELECT 1 FROM playlist_tracks p WHERE p.trackId = t.id)
            ELSE pt.playlistId IS NOT NULL END
        ORDER BY pt.position ASC, plays DESC, t.artist COLLATE NOCASE ASC, t.title COLLATE NOCASE ASC
        """,
    )
    fun observeWantedSongs(playlistId: String?): Flow<List<WantedSong>>

    @Query("SELECT * FROM tracks WHERE id LIKE '$WANTED_ID_PREFIX%'")
    suspend fun getWantedTracks(): List<TrackEntity>

    @Query(
        """
        DELETE FROM tracks WHERE id LIKE '$WANTED_ID_PREFIX%' AND isFavorite = 0
        AND NOT EXISTS (SELECT 1 FROM playlist_tracks p WHERE p.trackId = tracks.id)
        AND NOT EXISTS (SELECT 1 FROM play_events e WHERE e.trackId = tracks.id)
        """,
    )
    suspend fun deleteUnusedWantedTracks()

    /** Only with the length of the song it shows whether nearly all of it was played. */
    @Query(
        """
        UPDATE play_events SET durationMs = :durationMs,
            completed = completed OR (NOT skipped AND :durationMs > 0 AND listenedMs >= :durationMs * 9 / 10)
        WHERE trackId = :trackId AND durationMs = 0
        """,
    )
    suspend fun setLengthOfPlays(trackId: String, durationMs: Long)

    @Query("UPDATE play_events SET completed = :completed, skipped = :skipped WHERE id = :id")
    suspend fun setPlayEnd(id: String, completed: Boolean, skipped: Boolean)

    // Playlists
    @Query("SELECT * FROM playlists ORDER BY sortOrder ASC, name COLLATE NOCASE ASC")
    fun observePlaylists(): Flow<List<PlaylistEntity>>

    @Query("SELECT * FROM playlists ORDER BY sortOrder ASC, name COLLATE NOCASE ASC")
    suspend fun getPlaylists(): List<PlaylistEntity>

    @Query("SELECT * FROM playlists WHERE id = :id LIMIT 1")
    suspend fun getPlaylistById(id: String): PlaylistEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylist(playlist: PlaylistEntity)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun deletePlaylist(id: String)

    @Query("UPDATE playlists SET name = :name, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renamePlaylist(id: String, name: String, updatedAt: Long): Int

    @Query("UPDATE playlists SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun setPlaylistOrder(id: String, sortOrder: Int)

    @Query("UPDATE playlists SET remoteId = :remoteId WHERE id = :id")
    suspend fun setPlaylistRemoteId(id: String, remoteId: String): Int

    @Query("UPDATE playlists SET source = 'local' WHERE id = :id AND remoteId IS NULL")
    suspend fun makePlaylistLocal(id: String)

    @Query("UPDATE playlists SET source = 'local' WHERE source = 'remote' AND remoteId IS NULL")
    suspend fun keepUnsyncedPlaylistsAsLocal()

    @Query("DELETE FROM playlists WHERE source = 'remote'")
    suspend fun deleteAllRemotePlaylists()

    @Query(
        """
        DELETE FROM playlists WHERE source = 'remote' AND remoteId IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN tracks t ON t.id = pt.trackId
            WHERE pt.playlistId = playlists.id AND t.missingSince IS NULL
        )
        """,
    )
    suspend fun deleteRemotePlaylistsWithoutTracks()

    @Query("DELETE FROM playlist_tracks WHERE playlistId NOT IN (SELECT id FROM playlists)")
    suspend fun deleteOrphanPlaylistTracks()

    @Query(
        """
        SELECT t.* FROM playlist_tracks pt
        INNER JOIN tracks t ON t.id = pt.trackId
        WHERE pt.playlistId = :playlistId AND t.missingSince IS NULL
        ORDER BY pt.position ASC
        """,
    )
    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>>

    @Query(
        """
        SELECT pt.playlistId AS playlistId, COUNT(*) AS songs FROM playlist_tracks pt
        INNER JOIN tracks t ON t.id = pt.trackId
        WHERE t.missingSince IS NULL
        GROUP BY pt.playlistId
        """,
    )
    fun observePlaylistSizes(): Flow<List<PlaylistSize>>

    @Query("SELECT playlistId FROM playlist_tracks WHERE trackId = :trackId")
    suspend fun getPlaylistsWith(trackId: String): List<String>

    @Query("SELECT * FROM playlist_tracks WHERE playlistId = :playlistId ORDER BY position ASC")
    suspend fun getPlaylistEntries(playlistId: String): List<PlaylistTrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylistTracks(items: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun clearPlaylistTracks(playlistId: String)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String): Int

    // Playlist changes waiting for the server
    @Insert
    suspend fun insertPlaylistEdit(edit: PendingPlaylistEditEntity): Long

    @Query("SELECT * FROM pending_playlist_edits ORDER BY id ASC")
    suspend fun getPlaylistEdits(): List<PendingPlaylistEditEntity>

    @Query("SELECT * FROM pending_playlist_edits ORDER BY id ASC LIMIT 1")
    suspend fun getNextPlaylistEdit(): PendingPlaylistEditEntity?

    @Query("SELECT * FROM pending_playlist_edits WHERE playlistId = :playlistId ORDER BY id DESC LIMIT 1")
    suspend fun getLastPlaylistEdit(playlistId: String): PendingPlaylistEditEntity?

    @Query("UPDATE pending_playlist_edits SET attempts = attempts + 1 WHERE id = :id")
    suspend fun addPlaylistEditAttempt(id: Long)

    @Query("DELETE FROM pending_playlist_edits WHERE id = :id")
    suspend fun deletePlaylistEdit(id: Long)

    @Query("DELETE FROM pending_playlist_edits WHERE playlistId = :playlistId")
    suspend fun deletePlaylistEditsOf(playlistId: String)

    @Query("DELETE FROM pending_playlist_edits WHERE kind = :kind")
    suspend fun deletePlaylistEditsOfKind(kind: String)

    /** A stored "delete" is what remains of its playlist, so it stays. */
    @Query("DELETE FROM pending_playlist_edits WHERE kind != 'delete' AND playlistId NOT IN (SELECT id FROM playlists)")
    suspend fun deleteOrphanPlaylistEdits()

    @Query("DELETE FROM pending_playlist_edits")
    suspend fun deleteAllPlaylistEdits()

    // Play Events & Stats
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlayEvent(event: PlayEventEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlayEvents(events: List<PlayEventEntity>): List<Long>

    @Query("SELECT * FROM play_events WHERE synced = 0 AND remoteTrackId IS NOT NULL ORDER BY startedAt ASC LIMIT 200")
    suspend fun getUnsyncedRemotePlays(): List<PlayEventEntity>

    @Query("SELECT remoteTrackId FROM play_events WHERE synced = 0 AND skipped = 0 AND remoteTrackId IS NOT NULL")
    suspend fun getUnsyncedPlayedRemoteIds(): List<String>

    @Query("UPDATE play_events SET synced = 1 WHERE id IN (:ids)")
    suspend fun markPlaysSynced(ids: List<String>)

    @Query("UPDATE play_events SET synced = 1 WHERE synced = 0")
    suspend fun forgetUnsyncedPlays()

    @Query("SELECT * FROM play_events WHERE startedAt >= :sinceEpochSec ORDER BY startedAt DESC")
    suspend fun getPlaysSince(sinceEpochSec: Long): List<PlayEventEntity>

    // Lyrics
    @Query("SELECT * FROM lyrics_cache WHERE trackId = :trackId LIMIT 1")
    suspend fun getCachedLyrics(trackId: String): LyricsCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun cacheLyrics(entry: LyricsCacheEntity)

    @Query("DELETE FROM lyrics_cache WHERE trackId = :trackId")
    suspend fun deleteCachedLyrics(trackId: String)

    // Covers found online
    @Query("SELECT * FROM cover_cache WHERE `key` = :key LIMIT 1")
    suspend fun getCachedCover(key: String): CoverCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun cacheCover(entry: CoverCacheEntity)
}

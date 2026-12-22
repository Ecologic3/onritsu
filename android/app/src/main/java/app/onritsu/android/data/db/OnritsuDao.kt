package app.onritsu.android.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OnritsuDao {
    @Query("SELECT * FROM tracks ORDER BY artist COLLATE NOCASE ASC, COALESCE(album, '') COLLATE NOCASE ASC, COALESCE(discNumber, 0) ASC, COALESCE(trackNumber, 0) ASC, title COLLATE NOCASE ASC")
    fun observeAllTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE source = 'local' OR (offlinePath IS NOT NULL AND offlinePath != '') ORDER BY artist COLLATE NOCASE ASC, title COLLATE NOCASE ASC")
    fun observeOfflineTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE isFavorite = 1 ORDER BY updatedAt DESC, title COLLATE NOCASE ASC")
    fun observeFavoriteTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE playCount > 0 ORDER BY playCount DESC, title COLLATE NOCASE ASC LIMIT 50")
    fun observeMostPlayedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks ORDER BY createdAt DESC, title COLLATE NOCASE ASC LIMIT 50")
    fun observeRecentlyAddedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE playCount = 0 ORDER BY artist COLLATE NOCASE ASC, title COLLATE NOCASE ASC LIMIT 200")
    fun observeNeverPlayedTracks(): Flow<List<TrackEntity>>

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    suspend fun getTrackById(id: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE source = :source")
    suspend fun getTracksBySource(source: String): List<TrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<TrackEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTrack(track: TrackEntity)

    @Query("DELETE FROM tracks WHERE id IN (:ids)")
    suspend fun deleteTracksByIds(ids: List<String>)

    @Query("DELETE FROM tracks WHERE source = 'remote'")
    suspend fun deleteAllRemoteTracks()

    @Query("UPDATE tracks SET isFavorite = :favorite, pendingFavoriteSync = :pendingSync WHERE id = :trackId")
    suspend fun setFavorite(trackId: String, favorite: Boolean, pendingSync: Boolean = false)

    @Query("SELECT * FROM tracks WHERE pendingFavoriteSync = 1 AND remoteId IS NOT NULL")
    suspend fun getPendingFavoriteTracks(): List<TrackEntity>

    @Query("UPDATE tracks SET pendingFavoriteSync = 0 WHERE id = :trackId")
    suspend fun clearPendingFavoriteSync(trackId: String)

    @Query("UPDATE tracks SET offlinePath = :path WHERE id = :trackId")
    suspend fun setOfflinePath(trackId: String, path: String?)

    @Query("UPDATE tracks SET playCount = playCount + 1 WHERE id = :trackId")
    suspend fun incrementPlayCount(trackId: String)

    // Playlists
    @Query("SELECT * FROM playlists ORDER BY sortOrder ASC, name COLLATE NOCASE ASC")
    fun observePlaylists(): Flow<List<PlaylistEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylist(playlist: PlaylistEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylists(playlists: List<PlaylistEntity>)

    @Query("DELETE FROM playlists WHERE id = :id")
    suspend fun deletePlaylist(id: String)

    @Query("UPDATE playlists SET name = :name, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renamePlaylist(id: String, name: String, updatedAt: Long)

    @Query("UPDATE playlists SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updatePlaylistSortOrder(id: String, sortOrder: Int)

    @Query("DELETE FROM playlists WHERE source = 'remote'")
    suspend fun deleteAllRemotePlaylists()

    @Query(
        """
        SELECT t.* FROM playlist_tracks pt
        INNER JOIN tracks t ON t.id = pt.trackId
        WHERE pt.playlistId = :playlistId
        ORDER BY pt.position ASC
        """,
    )
    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>>

    @Query("SELECT COUNT(*) FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun getPlaylistTrackCount(playlistId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaylistTracks(items: List<PlaylistTrackEntity>)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId")
    suspend fun clearPlaylistTracks(playlistId: String)

    @Query("DELETE FROM playlist_tracks WHERE playlistId = :playlistId AND trackId = :trackId")
    suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String)

    // Play Events & Stats
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlayEvent(event: PlayEventEntity)

    @Query("SELECT * FROM play_events WHERE synced = 0 AND remoteTrackId IS NOT NULL ORDER BY startedAt ASC LIMIT 200")
    suspend fun getUnsyncedRemotePlays(): List<PlayEventEntity>

    @Query("UPDATE play_events SET synced = 1 WHERE id IN (:ids)")
    suspend fun markPlaysSynced(ids: List<String>)

    @Query("SELECT * FROM play_events WHERE startedAt >= :sinceEpochSec ORDER BY startedAt DESC")
    suspend fun getPlaysSince(sinceEpochSec: Long): List<PlayEventEntity>
}

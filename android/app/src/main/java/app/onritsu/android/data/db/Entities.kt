package app.onritsu.android.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "tracks",
    indices = [
        Index("source"),
        Index("artist"),
        Index("album"),
        Index("remoteId"),
    ],
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val source: String, // "local" | "remote"
    val remoteId: String? = null,
    val libraryId: String? = null,
    val localUri: String? = null,
    val offlinePath: String? = null,
    val relPath: String,
    val format: String,
    val durationMs: Long,
    val bitrateKbps: Int? = null,
    val title: String,
    val artist: String,
    val albumArtist: String? = null,
    val album: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val hasCover: Boolean = false,
    val coverPath: String? = null,
    val replayGainDb: Double? = null,
    val isFavorite: Boolean = false,
    val pendingFavoriteSync: Boolean = false,
    val playCount: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val isAvailableOffline: Boolean
        get() = source == "local" || !offlinePath.isNullOrBlank()
}

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val source: String, // "local" | "remote"
    val remoteId: String? = null,
    val name: String,
    val sortOrder: Int = 0,
    val updatedAt: Long = 0L,
)

@Entity(
    tableName = "playlist_tracks",
    primaryKeys = ["playlistId", "trackId"],
    indices = [Index("playlistId"), Index("trackId")],
)
data class PlaylistTrackEntity(
    val playlistId: String,
    val trackId: String,
    val position: Int,
    val addedAt: Long,
)

@Entity(
    tableName = "play_events",
    indices = [Index("synced"), Index("startedAt"), Index("trackId")],
)
data class PlayEventEntity(
    @PrimaryKey val id: String,
    val trackId: String,
    val remoteTrackId: String? = null,
    val startedAt: Long,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val skipped: Boolean,
    val synced: Boolean = false,
)

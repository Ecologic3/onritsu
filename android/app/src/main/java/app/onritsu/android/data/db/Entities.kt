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
    val coverHash: String? = null,
    val fileSize: Long = 0L,
    /** Last modified time of an on-device file in epoch ms, compared on every scan. */
    val fileModifiedAt: Long = 0L,
    /** Server file size at the time [offlinePath] was downloaded, null for older downloads. */
    val offlineServerSize: Long? = null,
    /** Epoch ms, newest first in Favorites. */
    val favoritedAt: Long = 0L,
    /** Set while the file cannot be found. Such rows stay in the database but in no list. */
    val missingSince: Long? = null,
    /** Lyrics file found next to an on-device song. */
    val lyricsUri: String? = null,
    val loudnessFailures: Int = 0,
    /** The cover on the public internet, for services that cannot reach the server, such as Discord. */
    val publicCoverUrl: String? = null,
    /** The row of the server that is shown in place of this on-device song, see [app.onritsu.android.data.Twins]. */
    val twinId: String? = null,
    /** Artist and title of this song when it got its [twinId]. */
    val twinKey: String? = null,
    /** The last [twinId], to find the same song again after signing out and in. */
    val lastTwinId: String? = null,
    /** Tags of an on-device song before it was edited here, until the server has the edit. */
    val tagsBefore: String? = null,
) {
    /** Songs of the server have a [localUri] when the same song is on this phone anyway. */
    val isAvailableOffline: Boolean
        get() = source == "local" || !offlinePath.isNullOrBlank() || !localUri.isNullOrBlank()

    val isDownloadable: Boolean
        get() = remoteId != null && !isAvailableOffline

    /** A song of the server that was saved on this phone by the app. */
    val isKeptFromServer: Boolean
        get() = remoteId != null && !offlinePath.isNullOrBlank()

    val isWanted: Boolean
        get() = id.startsWith(WANTED_ID_PREFIX)
}

/** Begins the id of a song that is only here by its name, see [app.onritsu.android.data.WantedSongs]. */
const val WANTED_ID_PREFIX = "local_want_"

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

/** A name on songs, with the number of them. */
data class ArtistName(
    val artist: String,
    val songs: Int,
)

/** Number of songs in a playlist. Empty playlists are left out. */
data class PlaylistSize(val playlistId: String, val songs: Int)

/** Playlist change that still has to reach the server. Replayed in [id] order. */
@Entity(
    tableName = "pending_playlist_edits",
    indices = [Index("playlistId")],
)
data class PendingPlaylistEditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val playlistId: String,
    /** Server id of a deleted playlist, whose own row is already gone. */
    val remoteId: String? = null,
    val kind: String, // "create" | "rename" | "add" | "remove" | "reorder" | "delete" | "order"
    val name: String? = null,
    val trackIds: String = "", // comma separated server track ids
    val attempts: Int = 0,
)

@Entity(tableName = "lyrics_cache")
data class LyricsCacheEntity(
    @PrimaryKey val trackId: String,
    val source: String,
    val found: Boolean,
    val instrumental: Boolean = false,
    val syncedJson: String? = null,
    val plain: String? = null,
    val fetchedAt: Long,
)

/** What [app.onritsu.android.data.CoverSearch] found. A null [url] means there is no cover. */
@Entity(tableName = "cover_cache")
data class CoverCacheEntity(
    @PrimaryKey val key: String,
    val url: String?,
    val fetchedAt: Long,
)

/** Columns of a track that belong to the server; everything else on the row is local state. */
data class RemoteTrackUpdate(
    val id: String,
    val remoteId: String?,
    val libraryId: String?,
    val relPath: String,
    val format: String,
    val durationMs: Long,
    val bitrateKbps: Int?,
    val title: String,
    val artist: String,
    val albumArtist: String?,
    val album: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val hasCover: Boolean,
    val coverHash: String?,
    val publicCoverUrl: String?,
    val replayGainDb: Double?,
    val fileSize: Long,
    val createdAt: Long,
    val missingSince: Long?,
)

/** Columns of an on-device track that come from the file. */
data class LocalFileUpdate(
    val id: String,
    val localUri: String?,
    val offlinePath: String?,
    val relPath: String,
    val format: String,
    val durationMs: Long,
    val title: String,
    val artist: String,
    val albumArtist: String?,
    val album: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val hasCover: Boolean,
    val coverPath: String?,
    val replayGainDb: Double?,
    val loudnessFailures: Int,
    val fileSize: Long,
    val fileModifiedAt: Long,
    val lyricsUri: String?,
    val missingSince: Long?,
    val updatedAt: Long,
)

/** Tags of an on-device track after an edit. */
data class TagUpdate(
    val id: String,
    val title: String,
    val artist: String,
    val albumArtist: String?,
    val album: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val updatedAt: Long,
)

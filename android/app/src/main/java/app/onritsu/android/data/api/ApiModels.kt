package app.onritsu.android.data.api

import app.onritsu.android.data.SongPlays
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HealthDto(
    val status: String,
    val name: String,
    val version: String,
    @SerialName("api_version") val apiVersion: Int = 0,
    @SerialName("min_app_api_version") val minAppApiVersion: Int = 0,
    @SerialName("server_id") val serverId: String? = null,
    @SerialName("setup_required") val setupRequired: Boolean = false,
)

@Serializable
data class UserDto(
    val id: String,
    val username: String,
    val role: String,
)

@Serializable
data class LoginResponseDto(
    val user: UserDto,
    val token: String? = null,
)

@Serializable
data class MeResponseDto(
    val user: UserDto,
)

@Serializable
data class TracksResponseDto(
    val tracks: List<RemoteTrackDto> = emptyList(),
    val count: Int = 0,
)

@Serializable
data class RemoteTrackDto(
    val id: String,
    @SerialName("library_id") val libraryId: String,
    @SerialName("rel_path") val relPath: String,
    @SerialName("file_size") val fileSize: Long = 0,
    val format: String,
    @SerialName("duration_ms") val durationMs: Long = 0,
    @SerialName("bitrate_kbps") val bitrateKbps: Int? = null,
    val title: String,
    val artist: String,
    @SerialName("album_artist") val albumArtist: String? = null,
    val album: String? = null,
    @SerialName("track_number") val trackNumber: Int? = null,
    @SerialName("disc_number") val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    @SerialName("has_cover") val hasCover: Boolean = false,
    @SerialName("cover_hash") val coverHash: String? = null,
    @SerialName("public_cover_url") val publicCoverUrl: String? = null,
    @SerialName("replay_gain_db") val replayGainDb: Double? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    @SerialName("play_count") val playCount: Int = 0,
)

@Serializable
data class TrackPatchDto(
    val title: String? = null,
    val artist: String? = null,
    @SerialName("album_artist") val albumArtist: String? = null,
    val album: String? = null,
    @SerialName("track_number") val trackNumber: Int? = null,
    @SerialName("disc_number") val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    @SerialName("cover_base64") val coverBase64: String? = null,
    @SerialName("cover_mime") val coverMime: String? = null,
    @SerialName("clear_cover") val clearCover: Boolean = false,
    @SerialName("clear_fields") val clearFields: List<String> = emptyList(),
)

@Serializable
data class PlaylistsResponseDto(
    val playlists: List<RemotePlaylistDto> = emptyList(),
)

@Serializable
data class CreatePlaylistResponseDto(
    val playlist: RemotePlaylistDto,
)

@Serializable
data class PlaylistTrackIdsBodyDto(
    @SerialName("track_ids") val trackIds: List<String>,
)

@Serializable
data class RemotePlaylistDto(
    val id: String,
    val name: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("track_count") val trackCount: Int = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
)

@Serializable
data class PlaylistDetailDto(
    val playlist: RemotePlaylistDto,
    val tracks: List<RemoteTrackDto> = emptyList(),
)

@Serializable
data class SmartPlaylistDto(
    val tracks: List<RemoteTrackDto> = emptyList(),
)

@Serializable
data class WaveformResponseDto(
    val peaks: List<Float> = emptyList(),
)

@Serializable
data class SyncedLineDto(
    val t: Double,
    val text: String,
)

@Serializable
data class LyricsResponseDto(
    val found: Boolean = false,
    val source: String = "none",
    val instrumental: Boolean = false,
    val synced: List<SyncedLineDto> = emptyList(),
    val plain: String? = null,
)

@Serializable
data class PlayEventUploadDto(
    val id: String,
    @SerialName("track_id") val trackId: String,
    @SerialName("started_at") val startedAt: Long,
    @SerialName("listened_ms") val listenedMs: Long,
    @SerialName("duration_ms") val durationMs: Long,
    val completed: Boolean,
    val skipped: Boolean,
    val source: String = "android",
)

@Serializable
data class RecordPlaysBodyDto(
    val plays: List<PlayEventUploadDto>,
)

@Serializable
data class NowPlayingBodyDto(
    @SerialName("track_id") val trackId: String?,
    @SerialName("position_ms") val positionMs: Long,
    val speed: Double,
    val playing: Boolean,
    val source: String = "android",
)

@Serializable
data class StatsResponseDto(
    val range: String = "month",
    @SerialName("total_plays") val totalPlays: Long = 0,
    @SerialName("total_listened_ms") val totalListenedMs: Long = 0,
    @SerialName("completed_plays") val completedPlays: Long = 0,
    @SerialName("skipped_plays") val skippedPlays: Long = 0,
    /** All that were played, the most played first. */
    val tracks: List<TrackPlaysDto> = emptyList(),
    val artists: List<ArtistPlaysDto> = emptyList(),
    val days: List<DayPlaysDto> = emptyList(),
)

@Serializable
data class TrackPlaysDto(
    @SerialName("track_id") val trackId: String,
    val title: String,
    val artist: String,
    @SerialName("cover_hash") val coverHash: String? = null,
    val plays: Long,
    @SerialName("listened_ms") val listenedMs: Long,
)

@Serializable
data class ArtistPlaysDto(
    val artist: String,
    val plays: Long,
    @SerialName("listened_ms") val listenedMs: Long,
    /** Places in the list of tracks, the most played first. */
    val tracks: List<Int> = emptyList(),
)

/** Plays of one local day, for example "2026-12-23". Days without a play are left out. */
@Serializable
data class DayPlaysDto(
    val day: String,
    /** For each song its place in the list of tracks, the plays and the milliseconds listened. */
    val tracks: List<List<Long>>,
) {
    val songs: List<SongPlays> get() = tracks.map { (place, plays, listenedMs) -> SongPlays(place.toInt(), plays, listenedMs) }

    companion object {
        fun of(day: String, songs: List<SongPlays>) = DayPlaysDto(
            day,
            songs.sortedWith(compareByDescending<SongPlays> { it.plays }.thenBy { it.track }).map { listOf(it.track.toLong(), it.plays, it.listenedMs) },
        )
    }
}

@Serializable
data class LibraryRecordDto(
    val id: String,
    val name: String,
    @SerialName("root_path") val rootPath: String,
    @SerialName("owner_user_id") val ownerUserId: String? = null,
    @SerialName("is_shared") val isShared: Boolean = false,
    @SerialName("track_count") val trackCount: Long = 0,
    @SerialName("can_write") val canWrite: Boolean = true,
    @SerialName("can_manage") val canManage: Boolean = false,
    val available: Boolean = true,
)

@Serializable
data class LibrariesResponseDto(
    val libraries: List<LibraryRecordDto> = emptyList(),
)

@Serializable
data class ScanReportDto(
    @SerialName("library_id") val libraryId: String,
    val added: Int = 0,
    val updated: Int = 0,
    val removed: Int = 0,
    val moved: Int = 0,
    val restored: Int = 0,
    val skipped: Int = 0,
    val errors: Int = 0,
)

@Serializable
data class ImportM3u8ResponseDto(
    @SerialName("playlist_id") val playlistId: String,
    val name: String,
    val matched: Int = 0,
    val unmatched: Int = 0,
    @SerialName("unmatched_entries") val unmatchedEntries: List<String> = emptyList(),
)

@Serializable
data class ApiErrorBodyDto(
    val error: String? = null,
)

@Serializable
data class ServerStatusDto(
    val version: String = "",
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("total_tracks") val totalTracks: Long = 0,
    @SerialName("analyzed_loudness") val analyzedLoudness: Long = 0,
    @SerialName("analyzed_waveform") val analyzedWaveform: Long = 0,
    @SerialName("library_count") val libraryCount: Long = 0,
    @SerialName("user_count") val userCount: Long = 0,
    @SerialName("transcode_cache_bytes") val transcodeCacheBytes: Long = 0,
    @SerialName("transcode_cache_max_bytes") val transcodeCacheMaxBytes: Long = 0,
)

@Serializable
data class ImporterSummaryDto(
    val id: String,
    val name: String,
    @SerialName("base_url") val baseUrl: String,
    val enabled: Boolean = true,
    @SerialName("has_secret") val hasSecret: Boolean = false,
    @SerialName("created_at") val createdAt: Long = 0,
)

@Serializable
data class ImportersResponseDto(
    val importers: List<ImporterSummaryDto> = emptyList(),
)

@Serializable
data class ImporterCapabilitiesDto(
    /** It can read the export of its service. */
    @SerialName("supports_library") val supportsLibrary: Boolean = false,
)

@Serializable
data class CreateImporterResponseDto(
    val importer: ImporterSummaryDto,
)

@Serializable
data class ImporterSearchItemDto(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("has_cover") val hasCover: Boolean = false,
)

@Serializable
data class ImporterSearchResponseDto(
    val items: List<ImporterSearchItemDto> = emptyList(),
)

@Serializable
data class ImporterJobDto(
    val id: String,
    val status: String,
    val title: String? = null,
    val artist: String? = null,
    val error: String? = null,
    /** The song of a finished job. */
    @SerialName("track_id") val trackId: String? = null,
)

@Serializable
data class ImporterJobsResponseDto(
    val jobs: List<ImporterJobDto> = emptyList(),
)

@Serializable
data class ImporterTriggerResponseDto(
    @SerialName("job_id") val jobId: String? = null,
    val status: String? = null,
)

@Serializable
data class PasswordChangeDto(
    @SerialName("revoked_api_keys") val revokedApiKeys: Int = 0,
)

@Serializable
data class UploadFailureDto(
    val name: String,
    val error: String,
)

@Serializable
data class UploadResponseDto(
    val uploaded: List<String> = emptyList(),
    val duplicates: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    @SerialName("failed_details") val failedDetails: List<UploadFailureDto> = emptyList(),
)

/** How many of the imported ones are of songs in the library. */
@Serializable
data class MatchedDto(val matched: Int = 0, val total: Int = 0)

@Serializable
data class ImportReportDto(
    val playlists: Int = 0,
    /** Those in playlists and favorites. */
    val songs: MatchedDto = MatchedDto(),
    val plays: MatchedDto = MatchedDto(),
)

@Serializable
data class WantedSongDto(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    val plays: Int = 0,
)

@Serializable
data class WantedSongsResponseDto(val songs: List<WantedSongDto> = emptyList())

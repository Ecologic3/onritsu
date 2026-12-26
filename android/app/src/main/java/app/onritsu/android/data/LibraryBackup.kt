package app.onritsu.android.data

import androidx.room.withTransaction
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.math.abs

@Serializable
data class BackupFile(
    val format: String = "",
    val version: Int = 0,
    @SerialName("exported_at") val exportedAt: Long = 0,
    /** Every track the lists below refer to, by its index. */
    val tracks: List<BackupTrack> = emptyList(),
    val playlists: List<BackupPlaylist> = emptyList(),
    val favorites: List<BackupFavorite> = emptyList(),
    val plays: List<BackupPlay> = emptyList(),
    val settings: BackupSettings = BackupSettings(),
) {
    val entryCount: Int get() = playlists.size + favorites.size + plays.size
}

@Serializable
data class BackupTrack(
    val id: String,
    @SerialName("remote_id") val remoteId: String? = null,
    @SerialName("rel_path") val relPath: String = "",
    @SerialName("file_size") val fileSize: Long = 0,
    @SerialName("duration_ms") val durationMs: Long = 0,
    val format: String = "",
    val title: String = "",
    val artist: String = "",
    @SerialName("album_artist") val albumArtist: String? = null,
    val album: String? = null,
)

@Serializable
data class BackupPlaylist(
    val name: String,
    @SerialName("remote_id") val remoteId: String? = null,
    val tracks: List<Int> = emptyList(),
)

@Serializable
data class BackupFavorite(
    val track: Int,
    @SerialName("favorited_at") val favoritedAt: Long = 0,
)

@Serializable
data class BackupPlay(
    val id: String,
    val track: Int,
    @SerialName("started_at") val startedAt: Long,
    @SerialName("listened_ms") val listenedMs: Long,
    @SerialName("duration_ms") val durationMs: Long,
    val completed: Boolean,
    val skipped: Boolean,
    val synced: Boolean,
)

@Serializable
data class BackupSettings(
    @SerialName("server_url") val serverUrl: String? = null,
    val username: String? = null,
    @SerialName("stream_quality") val streamQuality: String? = null,
    @SerialName("crossfade_secs") val crossfadeSecs: Int? = null,
    @SerialName("even_volume") val evenVolume: Boolean? = null,
    @SerialName("playback_speed") val playbackSpeed: Float? = null,
    @SerialName("eq_enabled") val eqEnabled: Boolean? = null,
    @SerialName("eq_bands_mb") val eqBandsMb: List<Int>? = null,
    @SerialName("allow_lrclib") val allowLrclib: Boolean? = null,
    @SerialName("discord_enabled") val discordEnabled: Boolean? = null,
    @SerialName("discord_covers") val discordCovers: Boolean? = null,
    @SerialName("theme_mode") val themeMode: String? = null,
)

/** Finds the tracks of a backup in the library of this device. */
class BackupTrackMatcher(library: List<TrackEntity>) {
    // Present files first, so a row whose file is missing only matches when nothing else does.
    private val rows = library.sortedBy { it.missingSince != null }
    private val byId = rows.associateBy { it.id }
    private val byRemoteId = rows.filter { it.remoteId != null }.groupBy { it.remoteId }
    private val byFile = rows.filter { it.fileSize > 0L }.groupBy { fileKey(it.relPath, it.fileSize) }
    private val byTags = rows.groupBy { tagKey(it.title, it.artist) }

    fun find(track: BackupTrack): TrackEntity? =
        byRemoteId[track.remoteId]?.firstOrNull()
            // Ids of on-device songs can mean another song on another phone.
            ?: byId[track.id]?.takeIf { it.source == "local" && sameTags(it, track) }
            ?: byFile[fileKey(track.relPath, track.fileSize)]?.firstOrNull()
            ?: byTags[tagKey(track.title, track.artist)]
                ?.filter { sameLength(it.durationMs, track.durationMs) }
                ?.minByOrNull { if (it.album.orEmpty().equals(track.album.orEmpty(), ignoreCase = true)) 0 else 1 }

    private fun sameTags(row: TrackEntity, track: BackupTrack) =
        tagKey(row.title, row.artist) == tagKey(track.title, track.artist) &&
            sameLength(row.durationMs, track.durationMs)

    private fun sameLength(a: Long, b: Long) = a == 0L || b == 0L || abs(a - b) <= 3_000L

    private fun fileKey(relPath: String, size: Long) = "${relPath.substringAfterLast('/').lowercase()}|$size"

    private fun tagKey(title: String, artist: String) =
        "${M3u8Matcher.tagKey(title)}|${M3u8Matcher.tagKey(artist)}"
}

/** Playlists, favorites, play history and settings as one JSON file. The sign-in is never part of it. */
class LibraryBackup(
    private val db: OnritsuDatabase,
    private val prefs: Prefs,
    private val playlistEdits: PlaylistEdits,
) {
    private val dao = db.dao()

    suspend fun export(): BackupFile = db.withTransaction {
        val rows = dao.getAllTracksWithMissing().filter { it.twinId == null }.associateBy { it.id }
        val tracks = ArrayList<BackupTrack>()
        val indexById = HashMap<String, Int>()
        fun indexOf(trackId: String): Int = indexById.getOrPut(trackId) {
            tracks += rows[trackId]?.toBackup() ?: BackupTrack(
                id = trackId,
                remoteId = trackId.takeIf { it.startsWith(REMOTE_ID_PREFIX) }?.removePrefix(REMOTE_ID_PREFIX),
            )
            tracks.lastIndex
        }

        val playlists = dao.getPlaylists().map { playlist ->
            BackupPlaylist(
                name = playlist.name,
                remoteId = playlist.remoteId,
                tracks = dao.getPlaylistEntries(playlist.id).map { indexOf(it.trackId) },
            )
        }
        val favorites = rows.values.filter { it.isFavorite }
            .sortedByDescending { it.favoritedAt }
            .map { BackupFavorite(indexOf(it.id), it.favoritedAt) }
        val plays = dao.getPlaysSince(0L).map {
            BackupPlay(
                id = it.id,
                track = indexOf(it.trackId),
                startedAt = it.startedAt,
                listenedMs = it.listenedMs,
                durationMs = it.durationMs,
                completed = it.completed,
                skipped = it.skipped,
                synced = it.synced,
            )
        }
        BackupFile(
            format = FORMAT,
            version = VERSION,
            exportedAt = System.currentTimeMillis() / 1000L,
            tracks = tracks,
            playlists = playlists,
            favorites = favorites,
            plays = plays,
            settings = readSettings(),
        )
    }

    /** Adds to what is there; nothing on this device is removed. Returns the number of entries. */
    suspend fun import(backup: BackupFile): Int {
        db.withTransaction {
            val trackIds = resolveTracks(backup)
            importFavorites(backup, trackIds)
            importPlays(backup, trackIds)
            importPlaylists(backup, trackIds)
            dao.recountLocalPlays()
        }
        writeSettings(backup.settings)
        return backup.entryCount
    }

    /**
     * Songs that are not on this device yet become rows without a file. The scan gives them their
     * file as soon as it turns up, together with everything that was imported for them.
     */
    private suspend fun resolveTracks(backup: BackupFile): List<String> {
        val library = dao.getAllTracksWithMissing()
        val usedIds = library.mapTo(HashSet()) { it.id }
        val matcher = BackupTrackMatcher(library)
        val twins = library.associate { it.id to it.twinId }
        val placeholders = ArrayList<TrackEntity>()
        val ids = backup.tracks.map { track ->
            matcher.find(track)?.let { twins[it.id] ?: it.id }
                // Server tracks come back with the next sync under the same id.
                ?: track.remoteId?.let { "$REMOTE_ID_PREFIX$it" }
                ?: placeholder(track, usedIds).also { placeholders += it }.id
        }
        if (placeholders.isNotEmpty()) dao.insertTracks(placeholders)
        return ids
    }

    private fun placeholder(track: BackupTrack, usedIds: MutableSet<String>) = TrackEntity(
        id = track.id.takeIf { it.startsWith("local_") && usedIds.add(it) } ?: "local_bak_${UUID.randomUUID()}",
        source = "local",
        relPath = track.relPath.ifBlank { track.title },
        format = track.format,
        durationMs = track.durationMs,
        title = track.title.ifBlank { track.relPath.substringAfterLast('/') },
        artist = track.artist,
        albumArtist = track.albumArtist,
        album = track.album,
        fileSize = track.fileSize,
        missingSince = System.currentTimeMillis() / 1000L,
    )

    private suspend fun importFavorites(backup: BackupFile, trackIds: List<String>) {
        for (favorite in backup.favorites) {
            val row = trackIds.getOrNull(favorite.track)?.let { dao.getTrackById(it) } ?: continue
            if (row.isFavorite) continue
            val time = favorite.favoritedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
            dao.setFavorite(row.id, favorite = true, favoritedAt = time, pendingSync = row.remoteId != null)
        }
    }

    private suspend fun importPlays(backup: BackupFile, trackIds: List<String>) {
        val events = backup.plays.mapNotNull { play ->
            val trackId = trackIds.getOrNull(play.track) ?: return@mapNotNull null
            // A play of an on-device song stays one, even if a server track matches it here.
            val remoteId = backup.tracks[play.track].remoteId
            PlayEventEntity(
                id = play.id,
                trackId = trackId,
                remoteTrackId = remoteId,
                startedAt = play.startedAt,
                listenedMs = play.listenedMs,
                durationMs = play.durationMs,
                completed = play.completed,
                skipped = play.skipped,
                synced = play.synced || remoteId == null,
            )
        }
        events.chunked(INSERT_BATCH).forEach { dao.insertPlayEvents(it) }
    }

    private suspend fun importPlaylists(backup: BackupFile, trackIds: List<String>) {
        for (playlist in backup.playlists) {
            if (playlist.name.isBlank()) continue
            val known = dao.getPlaylists()
            val target = known.firstOrNull { playlist.remoteId != null && it.remoteId == playlist.remoteId }
                ?: known.firstOrNull { it.name.equals(playlist.name.trim(), ignoreCase = true) }
                ?: playlistEdits.create(playlist.name)
            playlistEdits.add(target.id, playlist.tracks.mapNotNull { trackIds.getOrNull(it) })
        }
    }

    private fun TrackEntity.toBackup() = BackupTrack(
        id = id,
        remoteId = remoteId,
        relPath = relPath,
        fileSize = fileSize,
        durationMs = durationMs,
        format = format,
        title = title,
        artist = artist,
        albumArtist = albumArtist,
        album = album,
    )

    private fun readSettings() = BackupSettings(
        serverUrl = prefs.serverUrl.ifBlank { null },
        username = prefs.username,
        streamQuality = prefs.streamQuality,
        crossfadeSecs = prefs.crossfadeSecs,
        evenVolume = prefs.evenVolume,
        playbackSpeed = prefs.playbackSpeed,
        eqEnabled = prefs.eqEnabled,
        eqBandsMb = prefs.eqBandLevelsMb,
        allowLrclib = prefs.allowLrclib,
        discordEnabled = prefs.discordRpcEnabled,
        discordCovers = prefs.discordCovers,
        themeMode = prefs.themeMode,
    )

    private fun writeSettings(settings: BackupSettings) {
        // Never point an active session at another server.
        if (prefs.bearerToken == null) {
            settings.serverUrl?.let { prefs.serverUrl = it }
            settings.username?.let { prefs.username = it }
        }
        settings.streamQuality?.let { prefs.streamQuality = it }
        settings.crossfadeSecs?.let { prefs.crossfadeSecs = it }
        settings.evenVolume?.let { prefs.evenVolume = it }
        settings.playbackSpeed?.let { prefs.playbackSpeed = it }
        settings.eqEnabled?.let { prefs.eqEnabled = it }
        settings.eqBandsMb?.let { prefs.eqBandLevelsMb = it }
        settings.allowLrclib?.let { prefs.allowLrclib = it }
        settings.discordEnabled?.let { prefs.discordRpcEnabled = it }
        settings.discordCovers?.let { prefs.discordCovers = it }
        settings.themeMode?.let { prefs.themeMode = it }
    }

    companion object {
        private const val FORMAT = "onritsu-library"
        private const val VERSION = 1
        private const val INSERT_BATCH = 500
        private val json = Json { ignoreUnknownKeys = true }

        fun encode(backup: BackupFile): String = json.encodeToString(backup)

        fun decode(text: String): BackupFile {
            val backup = runCatching { json.decodeFromString<BackupFile>(text) }.getOrNull()
            if (backup == null || backup.format != FORMAT) throw UserMessageException("Not an Onritsu library file")
            if (backup.version > VERSION) throw UserMessageException("Made by a newer version of Onritsu")
            return backup
        }
    }
}

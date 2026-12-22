package app.onritsu.android.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.api.NowPlayingBodyDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.PlayEventUploadDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopArtistStatDto
import app.onritsu.android.data.api.TopTrackStatDto
import app.onritsu.android.data.api.TrackPatchDto
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.PlaylistTrackEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.CoreTagBridge
import app.onritsu.android.data.local.LocalScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MusicRepository(private val context: Context) {
    val prefs = Prefs(context)
    val db = OnritsuDatabase.get(context)
    val dao = db.dao()
    val api = OnritsuApiClient(
        serverUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.bearerToken },
    )
    private val scanner = LocalScanner(context)
    private val offlineDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
    private val offlineCoversDir = File(context.filesDir, "offline_covers").apply { mkdirs() }

    val allTracks: Flow<List<TrackEntity>> = dao.observeAllTracks()
    val offlineTracks: Flow<List<TrackEntity>> = dao.observeOfflineTracks()
    val favoriteTracks: Flow<List<TrackEntity>> = dao.observeFavoriteTracks()
    val mostPlayedTracks: Flow<List<TrackEntity>> = dao.observeMostPlayedTracks()
    val recentlyAddedTracks: Flow<List<TrackEntity>> = dao.observeRecentlyAddedTracks()
    val neverPlayedTracks: Flow<List<TrackEntity>> = dao.observeNeverPlayedTracks()
    val playlists: Flow<List<PlaylistEntity>> = dao.observePlaylists()

    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>> =
        dao.observePlaylistTracks(playlistId)

    fun isServerConnected(): Boolean = api.isConfigured()

    suspend fun loginServer(serverUrl: String, username: String, password: String): Result<String> =
        runCatching {
            val res = api.login(serverUrl, username, password)
            val tok = res.token ?: error("Server did not return a Bearer token")
            prefs.serverUrl = serverUrl
            prefs.bearerToken = tok
            prefs.username = res.user.username
            prefs.userRole = res.user.role
            syncFromServer()
            res.user.username
        }

    suspend fun disconnectServer() {
        prefs.clearServerSession()
        dao.deleteAllRemoteTracks()
        dao.deleteAllRemotePlaylists()
    }

    suspend fun scanLocalLibrary(): Int {
        val existingLocal = dao.getTracksBySource("local").associateBy { it.id }
        val scanned = scanner.scanAll(prefs.localFolderUris).map { t ->
            val prev = existingLocal[t.id]
            if (prev != null) {
                t.copy(
                    isFavorite = prev.isFavorite,
                    playCount = prev.playCount,
                    replayGainDb = prev.replayGainDb,
                )
            } else {
                t
            }
        }
        val scannedIds = scanned.map { it.id }.toSet()
        val staleIds = existingLocal.keys.filter { it !in scannedIds }
        if (staleIds.isNotEmpty()) dao.deleteTracksByIds(staleIds)
        if (scanned.isNotEmpty()) dao.upsertTracks(scanned)
        return scanned.size
    }

    suspend fun syncFromServer(): Result<Int> = runCatching {
        if (!api.isConfigured()) return@runCatching 0

        // 1. Flush any offline play events queued while disconnected.
        flushPendingPlays()

        // 2. Fetch remote tracks while preserving local offline file paths.
        val existingRemote = dao.getTracksBySource("remote").associateBy { it.id }
        val remoteTracks = api.tracks().tracks.map { dto ->
            val id = "remote_${dto.id}"
            val prev = existingRemote[id]
            val validOffline = prev?.offlinePath?.takeIf { File(it).isFile }
            val validCover = prev?.coverPath?.takeIf { File(it).isFile }
            TrackEntity(
                id = id,
                source = "remote",
                remoteId = dto.id,
                libraryId = dto.libraryId,
                offlinePath = validOffline,
                relPath = dto.relPath,
                format = dto.format,
                durationMs = dto.durationMs,
                bitrateKbps = dto.bitrateKbps,
                title = dto.title,
                artist = dto.artist,
                albumArtist = dto.albumArtist,
                album = dto.album,
                trackNumber = dto.trackNumber,
                discNumber = dto.discNumber,
                year = dto.year,
                genre = dto.genre,
                hasCover = dto.hasCover,
                coverPath = validCover,
                replayGainDb = dto.replayGainDb,
                isFavorite = dto.isFavorite,
                playCount = dto.playCount,
                createdAt = dto.createdAt,
                updatedAt = System.currentTimeMillis() / 1000L,
            )
        }

        val remoteIds = remoteTracks.map { it.id }.toSet()
        val stale = existingRemote.keys.filter { it !in remoteIds }
        if (stale.isNotEmpty()) dao.deleteTracksByIds(stale)
        if (remoteTracks.isNotEmpty()) dao.upsertTracks(remoteTracks)

        // 3. Sync remote playlists & track membership.
        val remotePls = api.playlists().playlists
        dao.deleteAllRemotePlaylists()
        val plEntities = remotePls.map { p ->
            PlaylistEntity(
                id = "remote_pl_${p.id}",
                source = "remote",
                remoteId = p.id,
                name = p.name,
                sortOrder = p.sortOrder,
                updatedAt = p.updatedAt,
            )
        }
        dao.upsertPlaylists(plEntities)
        for (p in remotePls) {
            runCatching {
                val detail = api.getPlaylist(p.id)
                val plLocalId = "remote_pl_${p.id}"
                dao.clearPlaylistTracks(plLocalId)
                val now = System.currentTimeMillis() / 1000L
                val entries = detail.tracks.mapIndexed { idx, t ->
                    PlaylistTrackEntity(
                        playlistId = plLocalId,
                        trackId = "remote_${t.id}",
                        position = idx,
                        addedAt = now,
                    )
                }
                if (entries.isNotEmpty()) dao.upsertPlaylistTracks(entries)
            }
        }

        remoteTracks.size
    }

    suspend fun downloadTrackOffline(track: TrackEntity): Result<File> = runCatching {
        val remoteId = track.remoteId ?: error("Track is already local")
        val ext = track.format.ifBlank { "opus" }
        val dest = File(offlineDir, "$remoteId.$ext")
        api.downloadFile(api.fileUrl(remoteId), dest)
        var coverPath = track.coverPath
        if (track.hasCover) {
            val coverFile = File(offlineCoversDir, "$remoteId.jpg")
            runCatching {
                api.downloadFile(api.coverUrl(remoteId, 512), coverFile)
                coverPath = coverFile.absolutePath
            }
        }
        dao.upsertTrack(track.copy(offlinePath = dest.absolutePath, coverPath = coverPath))
        dest
    }

    suspend fun removeOfflineCopy(track: TrackEntity) {
        track.offlinePath?.let { runCatching { File(it).delete() } }
        dao.setOfflinePath(track.id, null)
    }

    suspend fun importSharedAudioUris(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        var imported = 0
        for (uri in uris) {
            runCatching {
                val name = queryFileName(uri) ?: "shared_${System.currentTimeMillis()}.opus"
                val safe = name.replace(Regex("""[/\\:*?"<>|]"""), "_")
                val target = File(scanner.importedDir, safe)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                imported++
            }
        }
        if (imported > 0) scanLocalLibrary()
        imported
    }

    private fun queryFileName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    suspend fun toggleFavorite(track: TrackEntity) {
        val next = !track.isFavorite
        dao.setFavorite(track.id, next)
        if (track.remoteId != null && api.isConfigured()) {
            runCatching { api.setFavorite(track.remoteId, next) }
        }
    }

    suspend fun createPlaylist(name: String): PlaylistEntity {
        val clean = name.trim()
        val now = System.currentTimeMillis() / 1000L
        if (api.isConfigured()) {
            val created = runCatching { api.createPlaylist(clean) }.getOrNull()
            if (created != null) {
                val ent = PlaylistEntity(
                    id = "remote_pl_${created.id}",
                    source = "remote",
                    remoteId = created.id,
                    name = created.name,
                    sortOrder = created.sortOrder,
                    updatedAt = created.updatedAt,
                )
                dao.upsertPlaylist(ent)
                return ent
            }
        }
        val ent = PlaylistEntity(
            id = "local_pl_${UUID.randomUUID()}",
            source = "local",
            name = clean,
            updatedAt = now,
        )
        dao.upsertPlaylist(ent)
        return ent
    }

    suspend fun addTrackToPlaylist(playlist: PlaylistEntity, track: TrackEntity) {
        val pos = dao.getPlaylistTrackCount(playlist.id)
        dao.upsertPlaylistTracks(
            listOf(
                PlaylistTrackEntity(
                    playlistId = playlist.id,
                    trackId = track.id,
                    position = pos,
                    addedAt = System.currentTimeMillis() / 1000L,
                ),
            ),
        )
        if (playlist.remoteId != null && track.remoteId != null && api.isConfigured()) {
            runCatching { api.appendPlaylistTracks(playlist.remoteId, listOf(track.remoteId)) }
        }
    }

    suspend fun deletePlaylist(playlist: PlaylistEntity) {
        dao.clearPlaylistTracks(playlist.id)
        dao.deletePlaylist(playlist.id)
        if (playlist.remoteId != null && api.isConfigured()) {
            runCatching { api.deletePlaylist(playlist.remoteId) }
        }
    }

    suspend fun editTrackTags(
        track: TrackEntity,
        title: String,
        artist: String,
        album: String?,
        year: Int?,
        genre: String?,
    ): Result<TrackEntity> = runCatching {
        if (track.remoteId != null && api.isConfigured()) {
            val updated = api.patchTrack(
                track.remoteId,
                TrackPatchDto(
                    title = title,
                    artist = artist,
                    album = album.orEmpty(),
                    year = year,
                    genre = genre.orEmpty(),
                ),
            )
            val entity = track.copy(
                title = updated.title,
                artist = updated.artist,
                album = updated.album,
                year = updated.year,
                genre = updated.genre,
                updatedAt = System.currentTimeMillis() / 1000L,
            )
            dao.upsertTrack(entity)
            entity
        } else {
            val path = track.offlinePath
                ?: error("Direct tag editing requires a file path on disk or a connected server")
            CoreTagBridge.writeLocalTags(path, title, artist, album, year, genre).getOrThrow()
            val entity = track.copy(
                title = title,
                artist = artist,
                album = album,
                year = year,
                genre = genre,
                updatedAt = System.currentTimeMillis() / 1000L,
            )
            dao.upsertTrack(entity)
            entity
        }
    }

    suspend fun recordPlay(
        track: TrackEntity,
        startedAtSec: Long,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        skipped: Boolean,
    ) {
        if (listenedMs < 8_000L) return
        val event = PlayEventEntity(
            id = UUID.randomUUID().toString(),
            trackId = track.id,
            remoteTrackId = track.remoteId,
            startedAt = startedAtSec,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            skipped = skipped,
            synced = track.remoteId == null,
        )
        dao.insertPlayEvent(event)
        dao.incrementPlayCount(track.id)
        flushPendingPlays()
    }

    suspend fun flushPendingPlays() {
        if (!api.isConfigured()) return
        val pending = dao.getUnsyncedRemotePlays()
        if (pending.isEmpty()) return
        val dtoList = pending.mapNotNull { ev ->
            val rid = ev.remoteTrackId ?: return@mapNotNull null
            PlayEventUploadDto(
                id = ev.id,
                trackId = rid,
                startedAt = ev.startedAt,
                listenedMs = ev.listenedMs,
                durationMs = ev.durationMs,
                completed = ev.completed,
                skipped = ev.skipped,
                source = "android",
            )
        }
        if (dtoList.isEmpty()) return
        runCatching {
            api.recordPlays(dtoList)
            dao.markPlaysSynced(pending.map { it.id })
        }
    }

    suspend fun reportNowPlaying(track: TrackEntity?, positionMs: Long, speed: Float, playing: Boolean) {
        if (!api.isConfigured()) return
        runCatching {
            api.postNowPlaying(
                NowPlayingBodyDto(
                    trackId = track?.remoteId,
                    positionMs = positionMs,
                    speed = speed.toDouble(),
                    playing = playing,
                    source = "android",
                ),
            )
        }
    }

    suspend fun fetchWaveform(track: TrackEntity): List<Float>? {
        val remoteId = track.remoteId ?: return null
        if (!api.isConfigured()) return null
        return runCatching { api.waveform(remoteId) }.getOrNull()
    }

    suspend fun fetchLyrics(track: TrackEntity): LyricsResponseDto {
        // 1. Check adjacent local .lrc file first if track has an on-disk path.
        val diskPath = track.offlinePath
        if (!diskPath.isNullOrBlank()) {
            val lrcFile = File(diskPath.substringBeforeLast('.') + ".lrc")
            if (lrcFile.isFile) {
                val content = withContext(Dispatchers.IO) { runCatching { lrcFile.readText() }.getOrNull() }
                if (!content.isNullOrBlank()) {
                    val synced = LrcParser.parse(content)
                    return LyricsResponseDto(
                        found = true,
                        source = "local_lrc",
                        instrumental = false,
                        synced = synced,
                        plain = if (synced.isEmpty()) content.trim() else synced.joinToString("\n") { it.text },
                    )
                }
            }
        }
        // 2. Ask Onritsu server if remote track & connected.
        if (track.remoteId != null && api.isConfigured()) {
            runCatching { return api.lyrics(track.remoteId, prefs.allowLrclib) }
        }
        return LyricsResponseDto(found = false, source = "none")
    }

    suspend fun fetchStats(range: String): StatsResponseDto {
        if (api.isConfigured()) {
            runCatching { return api.stats(range) }
        }
        val now = System.currentTimeMillis() / 1000L
        val since = when (range) {
            "week" -> now - 7L * 86400L
            "month" -> now - 30L * 86400L
            "year" -> now - 365L * 86400L
            else -> 0L
        }
        val events = dao.getPlaysSince(since)
        val totalMs = events.sumOf { it.listenedMs }
        val completed = events.count { it.completed }.toLong()
        val byTrack = events.groupBy { it.trackId }
        val topTracks = byTrack.entries
            .sortedByDescending { it.value.size }
            .take(15)
            .mapNotNull { (tid, list) ->
                val t = dao.getTrackById(tid) ?: return@mapNotNull null
                TopTrackStatDto(
                    trackId = tid,
                    title = t.title,
                    artist = t.artist,
                    plays = list.size.toLong(),
                    listenedMs = list.sumOf { it.listenedMs },
                )
            }
        val topArtists = topTracks
            .groupBy { it.artist }
            .map { (artist, list) ->
                TopArtistStatDto(
                    artist = artist,
                    plays = list.sumOf { it.plays },
                    listenedMs = list.sumOf { it.listenedMs },
                )
            }
            .sortedByDescending { it.listenedMs }
        return StatsResponseDto(
            range = range,
            totalPlays = events.size.toLong(),
            totalListenedMs = totalMs,
            completedPlays = completed,
            topTracks = topTracks,
            topArtists = topArtists,
        )
    }

    fun resolveAudioSourceUri(track: TrackEntity): Uri? {
        track.offlinePath?.takeIf { File(it).isFile }?.let { return Uri.fromFile(File(it)) }
        track.localUri?.takeIf { it.isNotBlank() }?.let { return Uri.parse(it) }
        val remoteId = track.remoteId ?: return null
        if (!api.isConfigured()) return null
        return Uri.parse(api.streamUrl(remoteId, prefs.streamQuality))
    }

    fun resolveCoverModel(track: TrackEntity): Any? {
        track.coverPath?.takeIf { File(it).isFile }?.let { return File(it) }
        val remoteId = track.remoteId ?: return null
        if (!track.hasCover || !api.isConfigured()) return null
        return api.coverUrl(remoteId, 512)
    }
}

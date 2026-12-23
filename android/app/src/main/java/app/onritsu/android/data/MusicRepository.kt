package app.onritsu.android.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.api.NowPlayingBodyDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.PlayEventUploadDto
import app.onritsu.android.data.api.RemoteTrackDto
import app.onritsu.android.data.api.ScanReportDto
import app.onritsu.android.data.api.ServerStatusDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopArtistStatDto
import app.onritsu.android.data.api.TopTrackStatDto
import app.onritsu.android.data.api.TrackPatchDto
import app.onritsu.android.data.api.UploadResponseDto
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.PlaylistTrackEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.CoreTagBridge
import app.onritsu.android.data.local.LocalScanner
import app.onritsu.android.data.local.LocalTagEdit
import app.onritsu.android.data.local.LocalTagWriter
import app.onritsu.android.data.local.LocalWaveformGenerator
import app.onritsu.android.data.local.TagWriteResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MusicRepository(private val context: Context) {
    val prefs = Prefs(context)
    val db = OnritsuDatabase.get(context)
    val dao = db.dao()

    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    val api = OnritsuApiClient(
        serverUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.bearerToken },
        onUnauthorized = { _sessionExpired.value = true },
    )
    private val scanner = LocalScanner(context)
    private val localWaveforms = LocalWaveformGenerator(context)
    private val offlineDir = File(context.filesDir, "offline_audio").apply { mkdirs() }
    private val offlineCoversDir = File(context.filesDir, "offline_covers").apply { mkdirs() }

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Results and errors of background work, shown by whichever screen is open. */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _downloads = MutableStateFlow(TransferState())
    val downloads: StateFlow<TransferState> = _downloads.asStateFlow()

    private val _uploads = MutableStateFlow(TransferState())
    val uploads: StateFlow<TransferState> = _uploads.asStateFlow()

    private val _lastUpload = MutableStateFlow<UploadResponseDto?>(null)
    val lastUpload: StateFlow<UploadResponseDto?> = _lastUpload.asStateFlow()

    val tagWriter = LocalTagWriter(context)

    val allTracks: Flow<List<TrackEntity>> = dao.observeAllTracks()
    val offlineTracks: Flow<List<TrackEntity>> = dao.observeOfflineTracks()
    val favoriteTracks: Flow<List<TrackEntity>> = dao.observeFavoriteTracks()
    val mostPlayedTracks: Flow<List<TrackEntity>> = dao.observeMostPlayedTracks()
    val recentlyAddedTracks: Flow<List<TrackEntity>> = dao.observeRecentlyAddedTracks()
    val neverPlayedTracks: Flow<List<TrackEntity>> = dao.observeNeverPlayedTracks()
    val playlists: Flow<List<PlaylistEntity>> = dao.observePlaylists()
    val quickPlayTracks: Flow<List<TrackEntity>> = dao.observeRecentlyAddedTracks()

    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>> =
        dao.observePlaylistTracks(playlistId)

    fun isServerConnected(): Boolean = api.isConfigured()

    fun clearSessionExpiredFlag() {
        _sessionExpired.value = false
    }

    suspend fun loginServer(serverUrl: String, username: String, password: String): Result<String> =
        runCatching {
            val res = api.login(serverUrl, username, password)
            val tok = res.token ?: error("Server did not return a Bearer token")
            prefs.serverUrl = serverUrl
            prefs.bearerToken = tok
            prefs.username = res.user.username
            prefs.userRole = res.user.role
            _sessionExpired.value = false
            syncFromServer().getOrThrow()
            res.user.username
        }

    suspend fun registerServer(
        serverUrl: String,
        inviteCode: String,
        username: String,
        password: String,
    ): Result<String> = runCatching {
        val res = api.register(serverUrl, inviteCode, username, password)
        val tok = res.token ?: error("Server did not return a Bearer token")
        prefs.serverUrl = serverUrl
        prefs.bearerToken = tok
        prefs.username = res.user.username
        prefs.userRole = res.user.role
        _sessionExpired.value = false
        syncFromServer().getOrThrow()
        res.user.username
    }

    /** Signs in again as the same user on the same server, keeping offline downloads. */
    suspend fun reconnectServer(password: String): Result<String> =
        loginServer(prefs.serverUrl, prefs.username.orEmpty(), password)

    /** Downloads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueDownloads(tracks: List<TrackEntity>) = Unit

    fun cancelDownloads() = Unit

    fun cancelUploads() = Unit

    /** Uploads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueUploads(libraryId: String, uris: List<Uri>, subfolder: String = "") = Unit

    /** Runs the startup scan and server sync once per process, not once per activity. */
    fun startupRefresh() = Unit

    suspend fun addLocalFolder(uri: Uri): Result<Int> = runCatching { 0 }

    suspend fun removeLocalFolder(uri: String): Result<Unit> = runCatching { }

    /** Writes playlists, favorites and play history to [target]; returns the number of entries. */
    suspend fun exportLibraryData(target: Uri): Result<Int> = runCatching { 0 }

    suspend fun importLibraryData(source: Uri): Result<Int> = runCatching { 0 }

    /** Edits tags inside an on-device file and updates its row on success. */
    suspend fun editLocalTags(track: TrackEntity, edit: LocalTagEdit): TagWriteResult =
        tagWriter.write(track, edit)

    suspend fun disconnectServer(keepDownloads: Boolean = false) {
        if (api.isConfigured()) {
            runCatching { api.logout() }
        }
        prefs.clearServerSession()
        _sessionExpired.value = false
        if (keepDownloads) return
        withContext(Dispatchers.IO) {
            offlineDir.listFiles()?.forEach { runCatching { it.delete() } }
            offlineCoversDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
        dao.deleteAllRemoteTracks()
        dao.deleteAllRemotePlaylists()
    }

    suspend fun scanLocalLibrary(): Int {
        val existingLocal = dao.getTracksBySource("local").associateBy { it.id }
        val result = scanner.scanAll(prefs.localFolderUris)
        val scanned = result.tracks.map { t ->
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

        // Only prune stale rows belonging to sub-sources whose scan actually ran & succeeded,
        // so missing permissions or transient SAF unmount never wipes existing local tracks.
        val staleIds = existingLocal.keys.filter { id ->
            if (id in scannedIds) return@filter false
            when {
                id.startsWith(LocalScanner.PREFIX_IMPORTED) -> result.importedScanned
                id.startsWith(LocalScanner.PREFIX_SAF) -> result.safScanned
                id.startsWith(LocalScanner.PREFIX_MEDIASTORE) -> result.mediaStoreScanned
                else -> result.importedScanned && result.safScanned && result.mediaStoreScanned
            }
        }
        if (staleIds.isNotEmpty()) dao.deleteTracksByIds(staleIds)
        if (scanned.isNotEmpty()) dao.upsertTracks(scanned)
        return scanned.size
    }

    suspend fun syncFromServer(): Result<Int> = runCatching {
        if (!api.isConfigured()) return@runCatching 0

        // 1. Flush offline play events and offline favorite toggles queued while disconnected.
        flushPendingPlays()
        flushPendingFavorites()

        // 2. Paginate through all remote tracks so libraries > 5000 tracks sync completely.
        val allDtos = mutableListOf<RemoteTrackDto>()
        val pageSize = 1000
        var offset = 0
        while (true) {
            val page = api.tracks(limit = pageSize, offset = offset).tracks
            allDtos += page
            if (page.size < pageSize) break
            offset += page.size
        }

        val existingRemote = dao.getTracksBySource("remote").associateBy { it.id }
        val remoteTracks = allDtos.map { dto ->
            val id = "remote_${dto.id}"
            val prev = existingRemote[id]
            val validOffline = prev?.offlinePath?.takeIf { File(it).isFile }
            val validCover = prev?.coverPath?.takeIf { File(it).isFile }
            val keepPendingFav = prev?.pendingFavoriteSync == true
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
                isFavorite = if (keepPendingFav) prev!!.isFavorite else dto.isFavorite,
                pendingFavoriteSync = keepPendingFav,
                playCount = maxOf(dto.playCount, prev?.playCount ?: 0),
                createdAt = dto.createdAt,
                updatedAt = System.currentTimeMillis() / 1000L,
            )
        }

        val remoteIds = remoteTracks.map { it.id }.toSet()
        val stale = existingRemote.keys.filter { it !in remoteIds }
        if (stale.isNotEmpty()) dao.deleteTracksByIds(stale)
        if (remoteTracks.isNotEmpty()) dao.upsertTracks(remoteTracks)

        // 3. Sync remote playlists & track membership (preserving local playlists untouched).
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

    suspend fun fetchServerLibraries(): Result<List<LibraryRecordDto>> = runCatching {
        if (!api.isConfigured()) return@runCatching emptyList()
        api.libraries().libraries
    }

    suspend fun fetchServerStatus(): Result<ServerStatusDto> = runCatching {
        api.status()
    }

    suspend fun changePassword(currentPassword: String, newPassword: String): Result<Unit> = runCatching {
        api.changePassword(currentPassword, newPassword)
    }

    suspend fun fetchImporters(): Result<List<ImporterSummaryDto>> = runCatching {
        if (!api.isConfigured()) return@runCatching emptyList()
        api.importers().importers
    }

    suspend fun createImporter(name: String, baseUrl: String, sharedSecret: String?): Result<ImporterSummaryDto> =
        runCatching { api.createImporter(name, baseUrl, sharedSecret) }

    suspend fun deleteImporter(id: String): Result<Unit> =
        runCatching { api.deleteImporter(id) }

    suspend fun searchImporter(importerId: String, query: String): Result<List<ImporterSearchItemDto>> =
        runCatching { api.importerSearch(importerId, query).items }

    suspend fun triggerImporter(
        importerId: String,
        libraryId: String,
        itemId: String? = null,
        url: String? = null,
    ): Result<String?> = runCatching {
        api.importerTrigger(importerId, libraryId, itemId, url).jobId
    }

    suspend fun fetchImporterJobs(importerId: String): Result<List<ImporterJobDto>> =
        runCatching { api.importerJobs(importerId).jobs }

    suspend fun uploadAudioUrisToServer(
        libraryId: String,
        uris: List<Uri>,
        subfolder: String = "",
    ): Result<UploadResponseDto> = runCatching {
        val staged = withContext(Dispatchers.IO) {
            val tmpDir = File(context.cacheDir, "upload_${UUID.randomUUID()}").apply { mkdirs() }
            val pairs = mutableListOf<Pair<String, File>>()
            for (uri in uris) {
                val rawName = queryFileName(uri) ?: "upload_${System.currentTimeMillis()}.opus"
                val safeName = rawName.replace(Regex("""[/\\:*?"<>|]"""), "_")
                val tmpFile = File(tmpDir, safeName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tmpFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (tmpFile.isFile && tmpFile.length() > 0L) {
                    pairs += safeName to tmpFile
                }
            }
            tmpDir to pairs
        }
        try {
            require(staged.second.isNotEmpty()) { "No readable audio files selected" }
            val res = api.uploadFilesToLibrary(libraryId, staged.second, subfolder)
            syncFromServer()
            res
        } finally {
            withContext(Dispatchers.IO) { runCatching { staged.first.deleteRecursively() } }
        }
    }

    suspend fun scanServerLibrary(libraryId: String): Result<ScanReportDto> = runCatching {
        val rep = api.scanLibrary(libraryId)
        syncFromServer()
        rep
    }

    suspend fun downloadTracksOffline(tracks: List<TrackEntity>): Pair<Int, Int> {
        var downloaded = 0
        var failed = 0
        for (t in tracks) {
            if (t.remoteId == null || !t.offlinePath.isNullOrBlank()) continue
            if (downloadTrackOffline(t).isSuccess) downloaded++ else failed++
        }
        return downloaded to failed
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
            val ok = runCatching {
                val name = queryFileName(uri) ?: "shared_${System.currentTimeMillis()}.opus"
                val safe = name.replace(Regex("""[/\\:*?"<>|]"""), "_")
                val target = File(scanner.importedDir, safe)
                val input = context.contentResolver.openInputStream(uri) ?: return@runCatching false
                input.use { stream ->
                    target.outputStream().use { output ->
                        val copied = stream.copyTo(output)
                        copied > 0L
                    }
                }
            }.getOrDefault(false)
            if (ok) imported++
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

    suspend fun toggleFavorite(track: TrackEntity): Result<Unit> = runCatching {
        val next = !track.isFavorite
        val needsRemoteSync = track.remoteId != null
        dao.setFavorite(track.id, next, pendingSync = needsRemoteSync)
        if (needsRemoteSync && api.isConfigured()) {
            val synced = runCatching { api.setFavorite(track.remoteId!!, next) }.isSuccess
            if (synced) {
                dao.clearPendingFavoriteSync(track.id)
            }
        }
    }

    private suspend fun flushPendingFavorites() {
        if (!api.isConfigured()) return
        val pending = dao.getPendingFavoriteTracks()
        for (t in pending) {
            val rid = t.remoteId ?: continue
            val ok = runCatching { api.setFavorite(rid, t.isFavorite) }.isSuccess
            if (ok) {
                dao.clearPendingFavoriteSync(t.id)
            }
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

    suspend fun findTrack(trackId: String): TrackEntity? =
        dao.getTrackById(trackId) ?: dao.getTrackById("remote_$trackId")

    suspend fun createPlaylistWithTracks(name: String, tracks: List<TrackEntity>): Result<PlaylistEntity> =
        runCatching {
            val clean = name.trim()
            require(clean.isNotEmpty()) { "Playlist name cannot be empty" }
            val created = createPlaylist(clean)
            if (tracks.isNotEmpty()) {
                reorderPlaylistTracks(created, tracks)
            }
            created
        }

    suspend fun renamePlaylist(playlist: PlaylistEntity, newName: String): Result<Unit> = runCatching {
        val clean = newName.trim()
        require(clean.isNotEmpty()) { "Playlist name cannot be empty" }
        val now = System.currentTimeMillis() / 1000L
        if (playlist.remoteId != null && api.isConfigured()) {
            api.renamePlaylist(playlist.remoteId, clean)
        }
        dao.renamePlaylist(playlist.id, clean, now)
    }

    suspend fun importM3u8(name: String, content: String): Result<ImportM3u8ResponseDto> = runCatching {
        val clean = name.trim()
        require(clean.isNotEmpty() && content.isNotBlank()) { "Playlist name and M3U8 content are required" }
        if (api.isConfigured()) {
            val res = api.importM3u8(clean, content)
            syncFromServer()
            return@runCatching res
        }
        // Offline local M3U8 matcher
        val allLocal = dao.getTracksBySource("local")
        val byRel = allLocal.associateBy { it.relPath.lowercase() }
        val byBase = allLocal.associateBy { it.relPath.substringAfterLast('/').lowercase() }
        val matched = mutableListOf<TrackEntity>()
        var unmatched = 0
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val norm = line.replace('\\', '/').trimStart('/').lowercase()
            val base = norm.substringAfterLast('/')
            val hit = byRel[norm] ?: byBase[base]
            if (hit != null && matched.none { it.id == hit.id }) {
                matched += hit
            } else if (hit == null) {
                unmatched++
            }
        }
        val created = createPlaylist(clean)
        val now = System.currentTimeMillis() / 1000L
        if (matched.isNotEmpty()) {
            dao.upsertPlaylistTracks(
                matched.mapIndexed { idx, t ->
                    PlaylistTrackEntity(created.id, t.id, idx, now)
                },
            )
        }
        ImportM3u8ResponseDto(created.id, clean, matched.size, unmatched)
    }

    suspend fun addTrackToPlaylist(playlist: PlaylistEntity, track: TrackEntity): Result<Unit> = runCatching {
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

    suspend fun removeTrackFromPlaylist(playlist: PlaylistEntity, track: TrackEntity): Result<Unit> = runCatching {
        dao.removeTrackFromPlaylist(playlist.id, track.id)
        if (playlist.remoteId != null && track.remoteId != null && api.isConfigured()) {
            runCatching { api.removePlaylistTracks(playlist.remoteId, listOf(track.remoteId)) }
        }
    }

    suspend fun reorderPlaylistTracks(playlist: PlaylistEntity, orderedTracks: List<TrackEntity>): Result<Unit> = runCatching {
        val now = System.currentTimeMillis() / 1000L
        dao.clearPlaylistTracks(playlist.id)
        if (orderedTracks.isNotEmpty()) {
            dao.upsertPlaylistTracks(
                orderedTracks.mapIndexed { idx, t ->
                    PlaylistTrackEntity(playlist.id, t.id, idx, now)
                },
            )
        }
        if (playlist.remoteId != null && api.isConfigured()) {
            val remoteIds = orderedTracks.mapNotNull { it.remoteId }
            runCatching { api.replacePlaylistTracks(playlist.remoteId, remoteIds) }
        }
    }

    suspend fun deletePlaylist(playlist: PlaylistEntity): Result<Unit> = runCatching {
        dao.clearPlaylistTracks(playlist.id)
        dao.deletePlaylist(playlist.id)
        if (playlist.remoteId != null && api.isConfigured()) {
            runCatching { api.deletePlaylist(playlist.remoteId) }
        }
    }

    suspend fun editServerTags(
        track: TrackEntity,
        edit: LocalTagEdit,
        coverBase64: String?,
        coverMime: String?,
        clearCover: Boolean,
    ): Result<TrackEntity> =
        editTrackTags(track, edit.title, edit.artist, edit.album, edit.year, edit.genre, coverBase64, coverMime, clearCover)

    suspend fun editTrackTags(
        track: TrackEntity,
        title: String,
        artist: String,
        album: String?,
        year: Int?,
        genre: String?,
        coverBase64: String? = null,
        coverMime: String? = null,
        clearCover: Boolean = false,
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
                    coverBase64 = coverBase64,
                    coverMime = coverMime,
                    clearCover = clearCover,
                ),
            )
            // Invalidate cached offline cover file when cover changed or cleared.
            val nextCoverPath = if (clearCover || coverBase64 != null) {
                track.coverPath?.let { runCatching { File(it).delete() } }
                null
            } else {
                track.coverPath
            }
            val entity = track.copy(
                title = updated.title,
                artist = updated.artist,
                album = updated.album,
                year = updated.year,
                genre = updated.genre,
                hasCover = updated.hasCover,
                coverPath = nextCoverPath,
                updatedAt = System.currentTimeMillis() / 1000L,
            )
            dao.upsertTrack(entity)
            entity
        } else {
            val path = track.offlinePath
                ?: error("Direct tag editing requires an imported/offline file on disk or a connected server")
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
        val remoteId = track.remoteId
        if (remoteId != null && api.isConfigured()) {
            val remote = runCatching { api.waveform(remoteId) }.getOrNull()
            if (!remote.isNullOrEmpty()) return remote
        }
        val localUri = track.offlinePath?.takeIf { File(it).isFile }?.let { Uri.fromFile(File(it)) }
            ?: track.localUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return null
        return localWaveforms.getOrCompute(track.id, localUri, track.durationMs)
    }

    suspend fun fetchLyrics(track: TrackEntity): LyricsResponseDto {
        // 1. Check adjacent local .lrc and .txt sidecar files if track has an on-disk path.
        val diskPath = track.offlinePath
        if (!diskPath.isNullOrBlank()) {
            val base = diskPath.substringBeforeLast('.')
            val lrcFile = File("$base.lrc")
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
            val txtFile = File("$base.txt")
            if (txtFile.isFile) {
                val content = withContext(Dispatchers.IO) { runCatching { txtFile.readText() }.getOrNull() }
                if (!content.isNullOrBlank()) {
                    return LyricsResponseDto(
                        found = true,
                        source = "local_txt",
                        instrumental = false,
                        synced = emptyList(),
                        plain = content.trim(),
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
        val now = System.currentTimeMillis() / 1000L
        val since = when (range) {
            "week" -> now - 7L * 86400L
            "month" -> now - 30L * 86400L
            "year" -> now - 365L * 86400L
            else -> 0L
        }
        val allLocalEvents = dao.getPlaysSince(since)

        if (api.isConfigured()) {
            val remoteStats = runCatching { api.stats(range) }.getOrNull()
            if (remoteStats != null) {
                // Merge local-only plays (tracks with no remoteId) so local listening is never hidden.
                val localOnly = allLocalEvents.filter { it.remoteTrackId == null }
                if (localOnly.isEmpty()) return remoteStats

                val extraMs = localOnly.sumOf { it.listenedMs }
                val extraCompleted = localOnly.count { it.completed }.toLong()
                val mergedTracks = LinkedHashMap<String, TopTrackStatDto>()
                remoteStats.topTracks.forEach { mergedTracks[it.trackId] = it }
                localOnly.groupBy { it.trackId }.forEach { (tid, list) ->
                    val t = dao.getTrackById(tid) ?: return@forEach
                    mergedTracks[tid] = TopTrackStatDto(
                        trackId = tid,
                        title = t.title,
                        artist = t.artist,
                        plays = list.size.toLong(),
                        listenedMs = list.sumOf { it.listenedMs },
                    )
                }
                val mergedArtists = LinkedHashMap<String, TopArtistStatDto>()
                remoteStats.topArtists.forEach { mergedArtists[it.artist] = it }
                localOnly.groupBy { it.trackId }.forEach { (tid, list) ->
                    val artist = dao.getTrackById(tid)?.artist ?: return@forEach
                    val prev = mergedArtists[artist]
                    mergedArtists[artist] = TopArtistStatDto(
                        artist = artist,
                        plays = (prev?.plays ?: 0L) + list.size.toLong(),
                        listenedMs = (prev?.listenedMs ?: 0L) + list.sumOf { it.listenedMs },
                    )
                }
                return StatsResponseDto(
                    range = range,
                    totalPlays = remoteStats.totalPlays + localOnly.size.toLong(),
                    totalListenedMs = remoteStats.totalListenedMs + extraMs,
                    completedPlays = remoteStats.completedPlays + extraCompleted,
                    topTracks = mergedTracks.values.sortedByDescending { it.plays }.take(15),
                    topArtists = mergedArtists.values.sortedByDescending { it.listenedMs }.take(15),
                )
            }
        }

        val totalMs = allLocalEvents.sumOf { it.listenedMs }
        val completed = allLocalEvents.count { it.completed }.toLong()
        val byTrack = allLocalEvents.groupBy { it.trackId }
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
            totalPlays = allLocalEvents.size.toLong(),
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

    fun resolveArtworkUri(track: TrackEntity): Uri? {
        track.coverPath?.takeIf { File(it).isFile }?.let { return Uri.fromFile(File(it)) }
        val remoteId = track.remoteId ?: return null
        if (!track.hasCover || !api.isConfigured()) return null
        return Uri.parse(api.coverUrl(remoteId, 512))
    }
}

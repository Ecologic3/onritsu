package app.onritsu.android.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.LoginResponseDto
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.api.NowPlayingBodyDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.ScanReportDto
import app.onritsu.android.data.api.ServerStatusDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TrackPatchDto
import app.onritsu.android.data.api.UploadFailureDto
import app.onritsu.android.data.api.UploadResponseDto
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TagUpdate
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.ImportedFiles
import app.onritsu.android.data.local.LocalLibrary
import app.onritsu.android.data.local.LocalLoudnessAnalyzer
import app.onritsu.android.data.local.LocalScanner
import app.onritsu.android.data.local.LocalTagEdit
import app.onritsu.android.data.local.LocalTagWriter
import app.onritsu.android.data.local.LocalWaveformGenerator
import app.onritsu.android.data.local.LoudnessBackfill
import app.onritsu.android.data.local.TagWriteResult
import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MusicRepository(
    private val context: Context,
    val db: OnritsuDatabase = OnritsuDatabase.get(context),
    clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
) {
    val prefs = Prefs(context)
    val dao = db.dao()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Results and errors of background work, shown by whichever screen is open. */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Outlives every screen. */
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> report(e.readableMessage()) },
    )

    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    val api = OnritsuApiClient(
        serverUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.bearerToken },
        onUnauthorized = { if (isServerConnected()) _sessionExpired.value = true },
        clientBuilder = clientBuilder,
    )

    private val offline = OfflineStore(context, api, dao)
    private val playlistEdits = PlaylistEdits(db) { api.isConfigured() }
    private val sync = ServerSync(db, api, offline, playlistEdits, ::report)
    private val backup = LibraryBackup(db, prefs, playlistEdits)
    private val lyrics = LyricsSource(context, dao, api, prefs)

    private val scanner = LocalScanner(context)
    private val importedFiles = ImportedFiles(context, scanner.importedDir)
    private val localWaveforms = LocalWaveformGenerator(context)
    private val localLibrary = LocalLibrary(db, scanner) { trackId, oldCover ->
        localWaveforms.forget(trackId)
        oldCover?.let { scanner.deleteCover(it) }
    }
    private val loudness = LoudnessBackfill(context, dao, appScope, LocalLoudnessAnalyzer(context)) { prefs.evenVolume }
    val tagWriter = LocalTagWriter(context)

    private val evenVolumeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_EVEN_VOLUME) loudness.start()
    }

    private class DownloadItem(val track: TrackEntity)

    private val downloadsRequested = AtomicBoolean(false)

    @Volatile
    private var downloadError: Throwable? = null
    private val downloadQueue = TransferQueue<DownloadItem>(
        scope = appScope,
        parallelism = 3,
        keyOf = { it.track.id },
        onBatchStart = { downloadError = null },
        onItemFailed = { _, error -> downloadError = downloadError ?: error },
        onBatchDone = { result ->
            // Refreshing outdated copies after a sync is nobody's request, so it stays quiet.
            if (downloadsRequested.getAndSet(false)) {
                reportBatch("Saved ${result.done} offline", result.failed, downloadError?.readableMessage())
            }
        },
        transfer = { offline.download(it.track) },
    )
    val downloads: StateFlow<TransferState> = downloadQueue.state

    private val uploadResult = MutableStateFlow(UploadResponseDto())
    private val _lastUpload = MutableStateFlow<UploadResponseDto?>(null)

    /** Merged result of the last upload batch, null while the first one or a new one is running. */
    val lastUpload: StateFlow<UploadResponseDto?> = _lastUpload.asStateFlow()

    private val uploadQueue = TransferQueue<UploadItem>(
        scope = appScope,
        parallelism = 2,
        keyOf = { "${it.libraryId}|${it.subfolder}|${it.uri}" },
        onBatchStart = {
            uploadResult.value = UploadResponseDto()
            _lastUpload.value = null
        },
        onItemFailed = { item, error ->
            addUploadResult(uploadFailure(item.uri, error))
            context.releaseReadAccess(item.uri)
        },
        onBatchDone = { finishUploads() },
        transfer = { item ->
            addUploadResult(upload(item))
            context.releaseReadAccess(item.uri)
        },
    )
    val uploads: StateFlow<TransferState> = uploadQueue.state

    val allTracks: Flow<List<TrackEntity>> = dao.observeAllTracks()
    val offlineTracks: Flow<List<TrackEntity>> = dao.observeOfflineTracks()
    val favoriteTracks: Flow<List<TrackEntity>> = dao.observeFavoriteTracks()
    val mostPlayedTracks: Flow<List<TrackEntity>> = dao.observeMostPlayedTracks()
    val recentlyAddedTracks: Flow<List<TrackEntity>> = dao.observeRecentlyAddedTracks()
    val neverPlayedTracks: Flow<List<TrackEntity>> = dao.observeNeverPlayedTracks()
    val playlists: Flow<List<PlaylistEntity>> = dao.observePlaylists()

    /** Recently played and random songs, in an order that does not change while a screen shows it. */
    val quickPlayTracks: Flow<List<TrackEntity>> = QuickPlayMix(dao).tracks

    private val startupDone = AtomicBoolean(false)

    init {
        prefs.registerListener(evenVolumeListener)
        // The first read goes through the Keystore, which must not happen on the main thread later.
        appScope.launch(Dispatchers.IO) { prefs.bearerToken }
    }

    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>> =
        dao.observePlaylistTracks(playlistId)

    private fun report(message: String) {
        _messages.tryEmit(message)
    }

    private fun reportBatch(done: String, failed: Int, reason: String?) {
        val failure = if (failed > 0) " ($failed failed${reason?.let { ": $it" }.orEmpty()})" else ""
        report(done + failure)
    }

    /** Lets [block] finish even when the screen that asked for it goes away. */
    private suspend fun <T> toTheEnd(block: suspend () -> T): T = appScope.async { block() }.await()

    // Server session

    fun isServerConnected(): Boolean = api.isConfigured()

    fun clearSessionExpiredFlag() {
        _sessionExpired.value = false
    }

    suspend fun loginServer(serverUrl: String, username: String, password: String): Result<String> =
        resultOf { startSession(serverUrl, api.login(serverUrl, username, password)) }

    suspend fun registerServer(
        serverUrl: String,
        inviteCode: String,
        username: String,
        password: String,
    ): Result<String> =
        resultOf { startSession(serverUrl, api.register(serverUrl, inviteCode, username, password)) }

    /** Signs in again as the same user on the same server, keeping offline downloads. */
    suspend fun reconnectServer(password: String): Result<String> =
        loginServer(prefs.serverUrl, prefs.username.orEmpty(), password)

    private suspend fun startSession(serverUrl: String, res: LoginResponseDto): String {
        val token = res.token ?: throw UserMessageException("Server did not return a token")
        val account = "${serverUrl.trim().trimEnd('/').lowercase()}|${res.user.username.lowercase()}"
        if (prefs.lastAccount != null && prefs.lastAccount != account) forgetServerPlaylists()
        prefs.serverUrl = serverUrl
        prefs.bearerToken = token
        prefs.username = res.user.username
        prefs.userRole = res.user.role
        prefs.lastAccount = account
        _sessionExpired.value = false
        syncFromServer().onFailure { report("Sync failed: ${it.readableMessage()}") }
        return res.user.username
    }

    /**
     * With [keepDownloads] the saved tracks and the playlists they are in stay playable, and signing
     * in to the same server again takes them over without another download.
     */
    suspend fun disconnectServer(keepDownloads: Boolean = false) {
        downloadQueue.cancel()
        cancelUploads()
        if (api.isConfigured()) {
            withTimeoutOrNull(LOGOUT_TIMEOUT_MS) { resultOf { api.logout() } }
        }
        prefs.clearServerSession()
        _sessionExpired.value = false
        if (keepDownloads) {
            db.withTransaction {
                dao.deleteRemoteTracksWithoutFile()
                dao.deleteRemotePlaylistsWithoutTracks()
                dao.deleteOrphanPlaylistTracks()
                dao.deleteOrphanPlaylistEdits()
            }
        } else {
            forgetServerPlaylists()
            dao.deleteAllRemoteTracks()
            withContext(Dispatchers.IO) { offline.deleteAllFiles() }
        }
    }

    /** Playlists that never reached the server were made on this device, so they stay. */
    private suspend fun forgetServerPlaylists() = db.withTransaction {
        dao.deleteAllPlaylistEdits()
        dao.keepUnsyncedPlaylistsAsLocal()
        dao.deleteAllRemotePlaylists()
        dao.deleteOrphanPlaylistTracks()
    }

    suspend fun changePassword(currentPassword: String, newPassword: String): Result<Unit> = resultOf {
        try {
            api.changePassword(currentPassword, newPassword)
        } catch (e: ApiHttpException) {
            if (e.message == "invalid_current_password") throw UserMessageException("Current password is wrong")
            throw e
        }
    }

    // Startup, scan and sync

    /** Runs the startup scan and server sync once per process, not once per activity. */
    fun startupRefresh() {
        if (!startupDone.compareAndSet(false, true)) return
        appScope.launch {
            resultOf { withContext(Dispatchers.IO) { offline.deleteLeftovers() } }
            withContext(Dispatchers.IO) { importedFiles.deleteLeftovers() }
            scanLocalLibrary()
            // Starting without a connection is normal, so only other problems are worth a message.
            syncFromServer().onFailure {
                if (it is ApiHttpException && it.statusCode != 401) report("Sync failed: ${it.readableMessage()}")
            }
        }
    }

    suspend fun scanLocalLibrary(): Int = toTheEnd {
        resultOf { localLibrary.scan(prefs.localFolderUris) }
            .onSuccess { loudness.start() }
            .getOrElse {
                report("Scan failed: ${it.readableMessage()}")
                0
            }
    }

    suspend fun syncFromServer(): Result<Int> = resultOf {
        if (!api.isConfigured()) return@resultOf 0
        val outcome = toTheEnd { sync.sync() }
        downloadQueue.enqueue(outcome.toRefresh.map { DownloadItem(it) })
        outcome.trackCount
    }

    /** Sends stored changes now. What cannot be sent stays stored for the next sync. */
    private fun pushInBackground(push: suspend () -> Unit) {
        if (api.isConfigured()) appScope.launch { resultOf { push() } }
    }

    // On-device folders

    /** Returns the number of songs in the folder. */
    suspend fun addLocalFolder(uri: Uri): Result<Int> = resultOf {
        val resolver = context.contentResolver
        val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, readWrite)
        } catch (_: SecurityException) {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        prefs.localFolderUris += uri.toString()
        scanLocalLibrary()
        dao.getTracksBySource("local").count { it.localUri.orEmpty().startsWith("$uri/document/") }
    }

    /** The songs leave the library, but their favorites and plays return with the folder. */
    suspend fun removeLocalFolder(uri: String): Result<Unit> = resultOf {
        prefs.localFolderUris -= uri
        runCatching {
            val resolver = context.contentResolver
            val held = resolver.persistedUriPermissions.firstOrNull { it.uri.toString() == uri }
            var flags = 0
            if (held?.isReadPermission == true) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (held?.isWritePermission == true) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            if (held != null) resolver.releasePersistableUriPermission(held.uri, flags)
        }
        scanLocalLibrary()
    }

    suspend fun importSharedAudioUris(uris: List<Uri>): Int = toTheEnd {
        var imported = 0
        var failure: Throwable? = null
        withContext(Dispatchers.IO) {
            for (uri in uris) {
                resultOf { importedFiles.import(uri) }
                    .onSuccess { imported++ }
                    .onFailure { failure = it }
            }
        }
        if (imported > 0) scanLocalLibrary()
        failure?.let { report("${uris.size - imported} not imported: ${it.readableMessage()}") }
        imported
    }

    // Backup

    /** Writes playlists, favorites, play history and settings to [target]; returns the number of entries. */
    suspend fun exportLibraryData(target: Uri): Result<Int> = resultOf {
        toTheEnd {
            val data = backup.export()
            withContext(Dispatchers.IO) {
                val out = context.contentResolver.openOutputStream(target, "wt") ?: throw FileNotFoundException()
                out.use { it.write(LibraryBackup.encode(data).toByteArray()) }
            }
            data.entryCount
        }
    }

    suspend fun importLibraryData(source: Uri): Result<Int> = resultOf {
        toTheEnd {
            val text = withContext(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(source) ?: throw FileNotFoundException()
                input.use { it.readBytes().decodeToString() }
            }
            val count = backup.import(LibraryBackup.decode(text))
            // Finds the files of songs the backup knew under another address.
            scanLocalLibrary()
            pushInBackground {
                sync.pushFavorites()
                sync.pushPlays()
                sync.pushPlaylistEdits()
            }
            count
        }
    }

    // Server administration

    suspend fun fetchServerLibraries(): Result<List<LibraryRecordDto>> = resultOf {
        if (!api.isConfigured()) return@resultOf emptyList()
        api.libraries().libraries
    }

    suspend fun fetchServerStatus(): Result<ServerStatusDto> = resultOf { api.status() }

    suspend fun fetchImporters(): Result<List<ImporterSummaryDto>> = resultOf {
        if (!api.isConfigured()) return@resultOf emptyList()
        api.importers().importers
    }

    suspend fun createImporter(name: String, baseUrl: String, sharedSecret: String?): Result<ImporterSummaryDto> =
        resultOf { api.createImporter(name, baseUrl, sharedSecret) }

    suspend fun deleteImporter(id: String): Result<Unit> =
        resultOf { api.deleteImporter(id) }

    suspend fun searchImporter(importerId: String, query: String): Result<List<ImporterSearchItemDto>> =
        resultOf { api.importerSearch(importerId, query).items }

    suspend fun triggerImporter(
        importerId: String,
        libraryId: String,
        itemId: String? = null,
        url: String? = null,
    ): Result<String?> = resultOf {
        api.importerTrigger(importerId, libraryId, itemId, url).jobId
    }

    suspend fun fetchImporterJobs(importerId: String): Result<List<ImporterJobDto>> =
        resultOf { api.importerJobs(importerId).jobs }

    suspend fun scanServerLibrary(libraryId: String): Result<ScanReportDto> = resultOf {
        val report = api.scanLibrary(libraryId)
        syncFromServer()
        report
    }

    // Uploads

    /** Uploads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueUploads(libraryId: String, uris: List<Uri>, subfolder: String = "") {
        context.holdReadAccess(uris)
        uploadQueue.enqueue(uris.map { UploadItem(libraryId, it, subfolder) })
    }

    /** Stops the running batch. What was uploaded so far is in [lastUpload]. */
    fun cancelUploads() {
        if (!uploads.value.isActive) return
        uploadQueue.cancel()
        appScope.launch { finishUploads(cancelled = true) }
    }

    private suspend fun upload(item: UploadItem): UploadResponseDto {
        val body = UriRequestBody(context.contentResolver, item.uri)
        val name = importedFiles.nameOf(item.uri)
        val res = api.uploadFile(item.libraryId, name, body, item.subfolder)
        // Servers before the duplicate check answer 200 with only a failed name.
        if (res.uploaded.isEmpty() && res.duplicates.isEmpty() && res.failed.isNotEmpty()) {
            val reason = res.failedDetails.firstOrNull()?.let { serverErrorText(it.error) }
            throw UserMessageException(reason ?: "Upload failed")
        }
        return res
    }

    private fun uploadFailure(uri: Uri, error: Throwable): UploadResponseDto {
        val refused = (error as? ApiHttpException)?.let { OnritsuApiClient.parseUploadError(it.body) }
        if (refused != null && refused.failedDetails.isNotEmpty()) return refused
        val name = importedFiles.nameOf(uri)
        return UploadResponseDto(
            failed = listOf(name),
            failedDetails = listOf(UploadFailureDto(name, error.readableMessage())),
        )
    }

    private fun addUploadResult(res: UploadResponseDto) = uploadResult.update {
        UploadResponseDto(
            uploaded = it.uploaded + res.uploaded,
            duplicates = it.duplicates + res.duplicates,
            failed = it.failed + res.failed,
            failedDetails = it.failedDetails + res.failedDetails,
        )
    }

    private suspend fun finishUploads(cancelled: Boolean = false) {
        val result = uploadResult.value
        _lastUpload.value = result
        if (!cancelled) {
            val known = if (result.duplicates.isEmpty()) "" else ", ${result.duplicates.size} already there"
            reportBatch(
                "Uploaded ${result.uploaded.size}$known",
                result.failed.size,
                result.failedDetails.firstOrNull()?.let { serverErrorText(it.error) },
            )
        }
        if (result.uploaded.isNotEmpty()) syncFromServer()
    }

    suspend fun uploadAudioUrisToServer(
        libraryId: String,
        uris: List<Uri>,
        subfolder: String = "",
    ): Result<UploadResponseDto> = resultOf {
        uploadResult.value = UploadResponseDto()
        for (uri in uris) {
            resultOf { upload(UploadItem(libraryId, uri, subfolder)) }
                .onSuccess { addUploadResult(it) }
                .onFailure { addUploadResult(uploadFailure(uri, it)) }
        }
        val result = uploadResult.value
        if (result.uploaded.isNotEmpty()) syncFromServer()
        result
    }

    // Offline copies

    /** Downloads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueDownloads(tracks: List<TrackEntity>) {
        val wanted = tracks.filter { it.remoteId != null && it.offlinePath.isNullOrBlank() }
        if (wanted.isEmpty()) return
        downloadsRequested.set(true)
        downloadQueue.enqueue(wanted.map { DownloadItem(it) })
    }

    fun cancelDownloads() {
        downloadsRequested.set(false)
        downloadQueue.cancel()
    }

    suspend fun downloadTracksOffline(tracks: List<TrackEntity>): Pair<Int, Int> {
        val results = tracks.filter { it.remoteId != null && it.offlinePath.isNullOrBlank() }
            .map { downloadTrackOffline(it).isSuccess }
        return results.count { it } to results.count { !it }
    }

    suspend fun downloadTrackOffline(track: TrackEntity): Result<File> =
        resultOf { offline.download(track) }

    suspend fun removeOfflineCopy(track: TrackEntity) = offline.remove(track)

    // Favorites

    suspend fun toggleFavorite(track: TrackEntity): Result<Unit> = resultOf {
        val next = !track.isFavorite
        val changed = dao.setFavorite(
            trackId = track.id,
            favorite = next,
            favoritedAt = if (next) System.currentTimeMillis() else 0L,
            pendingSync = track.remoteId != null,
        )
        if (changed == 0) throw UserMessageException("Track is no longer in the library")
        if (track.remoteId != null) pushInBackground { sync.pushFavorites() }
    }

    // Playlists. Changes apply here at once and are stored for the server until it has them.

    /** The result has a [PlaylistEntity.remoteId] when the server took the playlist right away. */
    suspend fun createPlaylist(name: String): PlaylistEntity = createPlaylistOf(name, emptyList())

    suspend fun createPlaylistWithTracks(name: String, tracks: List<TrackEntity>): Result<PlaylistEntity> =
        resultOf { createPlaylistOf(name, tracks.map { it.id }) }

    private suspend fun createPlaylistOf(name: String, trackIds: List<String>): PlaylistEntity {
        val playlist = db.withTransaction {
            playlistEdits.create(name).also { playlistEdits.add(it.id, trackIds) }
        }
        if (!api.isConfigured()) return playlist
        val push = appScope.async { resultOf { sync.pushPlaylistEdits() } }
        withTimeoutOrNull(CREATE_TIMEOUT_MS) { push.await() }
        return dao.getPlaylistById(playlist.id) ?: playlist
    }

    suspend fun renamePlaylist(playlist: PlaylistEntity, newName: String): Result<Unit> =
        changePlaylist { playlistEdits.rename(playlist.id, newName) }

    /** On-device songs stay in a server playlist as entries of this device. */
    suspend fun addTrackToPlaylist(playlist: PlaylistEntity, track: TrackEntity): Result<Unit> =
        changePlaylist {
            if (playlistEdits.add(playlist.id, listOf(track.id)) == 0) {
                throw UserMessageException("Already in ${playlist.name}")
            }
        }

    suspend fun removeTrackFromPlaylist(playlist: PlaylistEntity, track: TrackEntity): Result<Unit> =
        changePlaylist { playlistEdits.remove(playlist.id, track.id) }

    suspend fun reorderPlaylistTracks(playlist: PlaylistEntity, orderedTracks: List<TrackEntity>): Result<Unit> =
        changePlaylist { playlistEdits.reorder(playlist.id, orderedTracks.map { it.id }) }

    suspend fun deletePlaylist(playlist: PlaylistEntity): Result<Unit> =
        changePlaylist { playlistEdits.delete(playlist.id) }

    private suspend fun changePlaylist(change: suspend () -> Unit): Result<Unit> = resultOf {
        change()
        pushInBackground { sync.pushPlaylistEdits() }
    }

    suspend fun importM3u8(name: String, content: String): Result<ImportM3u8ResponseDto> = resultOf {
        val clean = name.trim()
        if (clean.isEmpty()) throw UserMessageException("Playlist name cannot be empty")
        if (content.isBlank()) throw UserMessageException("Playlist file is empty")
        if (api.isConfigured()) {
            try {
                val res = api.importM3u8(clean, content)
                syncFromServer()
                return@resultOf res
            } catch (e: ApiHttpException) {
                throw e
            } catch (_: IOException) {
                // Out of reach: match on this device and create the playlist later.
            }
        }
        val library = (dao.getTracksBySource("remote") + dao.getTracksBySource("local"))
        val match = withContext(Dispatchers.Default) { M3u8Matcher(library).match(content) }
        val created = createPlaylistOf(clean, match.trackIds)
        ImportM3u8ResponseDto(
            playlistId = created.id,
            name = created.name,
            matched = match.trackIds.size,
            unmatched = match.unmatched.size,
            unmatchedEntries = match.unmatched.take(MAX_UNMATCHED_LISTED),
        )
    }

    // Tags

    /** Edits tags inside an on-device file and updates its row on success. Null clears a field. */
    suspend fun editLocalTags(track: TrackEntity, edit: LocalTagEdit): TagWriteResult {
        val clean = edit.normalized()
        val result = tagWriter.write(track, clean)
        if (result == TagWriteResult.Done) {
            dao.updateTags(
                TagUpdate(
                    id = track.id,
                    title = clean.title,
                    artist = clean.artist,
                    albumArtist = clean.albumArtist,
                    album = clean.album,
                    trackNumber = clean.trackNumber,
                    discNumber = clean.discNumber,
                    year = clean.year,
                    genre = clean.genre,
                    updatedAt = System.currentTimeMillis() / 1000L,
                ),
            )
        }
        return result
    }

    /** Edits a server track. Null in [edit] clears the field. */
    suspend fun editServerTags(
        track: TrackEntity,
        edit: LocalTagEdit,
        coverBase64: String?,
        coverMime: String?,
        clearCover: Boolean,
    ): Result<TrackEntity> = resultOf {
        val remoteId = track.remoteId ?: throw UserMessageException("Not a server track")
        if (!api.isConfigured()) throw UserMessageException("Not connected to a server")
        val updated = api.patchTrack(
            remoteId,
            tagPatch(track, edit.normalized()).copy(
                coverBase64 = coverBase64,
                coverMime = coverMime,
                clearCover = clearCover,
            ),
        )
        sync.applyEditedTrack(updated)
        val row = dao.getTrackById(track.id) ?: throw UserMessageException("Track is no longer on the server")
        if (OfflineStore.needsRefresh(row)) downloadQueue.enqueue(listOf(DownloadItem(row)))
        row
    }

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
    ): Result<TrackEntity> {
        val edit = LocalTagEdit(title, artist, album, track.albumArtist, track.trackNumber, track.discNumber, year, genre)
        if (track.remoteId != null) return editServerTags(track, edit, coverBase64, coverMime, clearCover)
        return when (val result = editLocalTags(track, edit)) {
            TagWriteResult.Done -> resultOf { dao.getTrackById(track.id) ?: track }
            is TagWriteResult.NeedsConsent -> Result.failure(UserMessageException("No write access to this file"))
            is TagWriteResult.Failed -> Result.failure(UserMessageException(result.message))
        }
    }

    // Plays, now playing and stats

    suspend fun recordPlay(
        track: TrackEntity,
        startedAtSec: Long,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        skipped: Boolean,
    ) {
        if (listenedMs < 8_000L) return
        db.withTransaction {
            dao.insertPlayEvent(
                PlayEventEntity(
                    id = UUID.randomUUID().toString(),
                    trackId = track.id,
                    remoteTrackId = track.remoteId,
                    startedAt = startedAtSec,
                    listenedMs = listenedMs,
                    durationMs = durationMs,
                    completed = completed,
                    skipped = skipped,
                    synced = track.remoteId == null,
                ),
            )
            if (!skipped) dao.incrementPlayCount(track.id)
        }
        pushInBackground { sync.pushPlays() }
    }

    suspend fun reportNowPlaying(track: TrackEntity?, positionMs: Long, speed: Float, playing: Boolean) {
        if (!api.isConfigured()) return
        resultOf {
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

    suspend fun fetchStats(range: String): StatsResponseDto {
        val now = System.currentTimeMillis()
        val since = when (range) {
            "week" -> now / 1000L - 7L * 86400L
            "month" -> now / 1000L - 30L * 86400L
            "year" -> now / 1000L - 365L * 86400L
            else -> 0L
        }
        val events = dao.getPlaysSince(since)
        val tracks = events.map { it.trackId }.distinct().chunked(MAX_SQL_IDS)
            .flatMap { dao.getTracksByIds(it) }
            .associateBy { it.id }
        if (api.isConfigured()) {
            val offsetMinutes = TimeZone.getDefault().getOffset(now) / 60_000
            val server = resultOf { api.stats(range, offsetMinutes) }.getOrNull()
            if (server != null) {
                return PlayStats.merge(server, PlayStats.compute(range, events.filter { it.remoteTrackId == null }, tracks))
            }
        }
        return PlayStats.compute(range, events, tracks)
    }

    suspend fun findTrack(trackId: String): TrackEntity? =
        (dao.getTrackById(trackId) ?: dao.getTrackById("$REMOTE_ID_PREFIX$trackId"))?.takeIf { it.missingSince == null }

    // Waveforms and lyrics

    suspend fun fetchWaveform(track: TrackEntity): List<Float>? {
        val remoteId = track.remoteId
        if (remoteId != null && api.isConfigured()) {
            val remote = resultOf { api.waveform(remoteId) }.getOrNull()
            if (!remote.isNullOrEmpty()) return remote
        }
        val localUri = track.offlinePath?.takeIf { File(it).isFile }?.let { Uri.fromFile(File(it)) }
            ?: track.localUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return null
        return localWaveforms.getOrCompute(track.id, localUri, track.durationMs)
    }

    suspend fun fetchLyrics(track: TrackEntity): LyricsResponseDto = lyrics.fetch(track)

    // Addresses for the player and the image loader. Neither carries the token: the shared
    // HTTP client adds it as a header.

    fun resolveAudioSourceUri(track: TrackEntity): Uri? {
        track.offlinePath?.takeIf { File(it).isFile }?.let { return Uri.fromFile(File(it)) }
        track.localUri?.takeIf { it.isNotBlank() }?.let { return Uri.parse(it) }
        val remoteId = track.remoteId ?: return null
        if (!api.isConfigured()) return null
        return Uri.parse(api.streamUrl(remoteId, prefs.streamQuality))
    }

    fun resolveCoverModel(track: TrackEntity): Any? {
        track.coverPath?.takeIf { File(it).isFile }?.let { return File(it) }
        return coverUrl(track)
    }

    fun resolveArtworkUri(track: TrackEntity): Uri? {
        track.coverPath?.takeIf { File(it).isFile }?.let { return Uri.fromFile(File(it)) }
        return coverUrl(track)?.let { Uri.parse(it) }
    }

    private fun coverUrl(track: TrackEntity): String? {
        val remoteId = track.remoteId ?: return null
        if (!track.hasCover || !api.isConfigured()) return null
        return api.coverUrl(remoteId, 512, track.coverHash)
    }

    companion object {
        private const val LOGOUT_TIMEOUT_MS = 5_000L
        private const val CREATE_TIMEOUT_MS = 5_000L
        private const val MAX_UNMATCHED_LISTED = 200

        fun LocalTagEdit.normalized() = copy(
            title = title.trim(),
            artist = artist.trim(),
            album = album?.trim()?.ifEmpty { null },
            albumArtist = albumArtist?.trim()?.ifEmpty { null },
            genre = genre?.trim()?.ifEmpty { null },
            year = year?.takeIf { it > 0 },
            trackNumber = trackNumber?.takeIf { it > 0 },
            discNumber = discNumber?.takeIf { it > 0 },
        )

        /** The server reads null as "unchanged", so emptied fields are named one by one. */
        fun tagPatch(track: TrackEntity, edit: LocalTagEdit) = TrackPatchDto(
            title = edit.title,
            artist = edit.artist,
            albumArtist = edit.albumArtist,
            album = edit.album,
            trackNumber = edit.trackNumber,
            discNumber = edit.discNumber,
            year = edit.year,
            genre = edit.genre,
            clearFields = buildList {
                if (edit.album == null && track.album != null) add("album")
                if (edit.albumArtist == null && track.albumArtist != null) add("album_artist")
                if (edit.genre == null && track.genre != null) add("genre")
                if (edit.year == null && track.year != null) add("year")
                if (edit.trackNumber == null && track.trackNumber != null) add("track_number")
                if (edit.discNumber == null && track.discNumber != null) add("disc_number")
            },
        )
    }
}

package app.onritsu.android.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import androidx.room.withTransaction
import app.onritsu.android.BuildConfig
import app.onritsu.android.KeepJobService
import app.onritsu.android.TransferJobService
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.IncompatibleServerException
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.api.LoginResponseDto
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.api.NowPlayingBodyDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.ScanReportDto
import app.onritsu.android.data.api.ServerStatusDto
import app.onritsu.android.data.api.TrackPatchDto
import app.onritsu.android.data.api.TrackPlaysDto
import app.onritsu.android.data.db.MAX_SQL_IDS
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.PlaylistSize
import app.onritsu.android.data.db.TagUpdate
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.db.WANTED_ID_PREFIX
import app.onritsu.android.data.local.CoverEdit
import app.onritsu.android.data.local.ImportedFiles
import app.onritsu.android.data.local.LocalLibrary
import app.onritsu.android.data.local.LocalLoudnessAnalyzer
import app.onritsu.android.data.local.LocalScanner
import app.onritsu.android.data.local.LocalTagEdit
import app.onritsu.android.data.local.LocalTagWriter
import app.onritsu.android.data.local.LocalWaveforms
import app.onritsu.android.data.local.LoudnessBackfill
import app.onritsu.android.data.local.SongStore
import app.onritsu.android.data.local.TagWriteResult
import app.onritsu.android.data.local.nameOf
import app.onritsu.source.SongSource
import app.onritsu.source.SourceSong
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.ServiceLoader
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/** One short line for the user. */
data class Notice(val text: String, val isError: Boolean = false)

/** How many shared songs are new, were there already or could not be read. */
data class SharedImport(val imported: Int, val known: Int, val failed: Int)

class MusicRepository(
    private val context: Context,
    val db: OnritsuDatabase = OnritsuDatabase.get(context),
    clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
    songSource: SongSource? = ServiceLoader.load(SongSource::class.java, SongSource::class.java.classLoader).firstOrNull(),
    private val findServer: suspend (id: String) -> String? = { findServer(context, it) },
) {
    val prefs = Prefs(context)
    val dao = db.dao()

    private val _messages = MutableSharedFlow<Notice>(extraBufferCapacity = 16)

    /** Results and errors of background work, shown by whichever screen is open. */
    val messages: SharedFlow<Notice> = _messages.asSharedFlow()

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
    private val twins = Twins(db, playlistEdits)
    private val wanted = WantedSongs(db, playlistEdits, twins)
    private val backup = LibraryBackup(db, prefs, playlistEdits)
    private val lyrics = LyricsSource(context, dao, api, prefs)
    private val covers = CoverSearch(api.httpClient, dao)

    private val scanner = LocalScanner(context)
    private val importedFiles = ImportedFiles(context, scanner.importedDir)
    private val localWaveforms = LocalWaveforms(context)
    private val localLibrary = LocalLibrary(db, scanner) { trackId, oldCover ->
        localWaveforms.forget(trackId)
        oldCover?.let { scanner.deleteCover(it) }
    }
    private val loudness = LoudnessBackfill(
        context = context,
        dao = dao,
        scope = appScope,
        waveforms = localWaveforms,
        analyze = LocalLoudnessAnalyzer(context)::analyze,
        isEnabled = { prefs.evenVolume },
    )
    val tagWriter = LocalTagWriter(context)

    /** Null in builds that a store updates. */
    @Suppress("KotlinConstantConditions")
    val updates: AppUpdates? =
        if (BuildConfig.UPDATES_FROM.isEmpty()) null else AppUpdates(context, api.httpClient, prefs, BuildConfig.UPDATES_FROM)

    val isTransferring: Boolean
        get() = listOf(downloads, uploads, phoneSource?.state).any { it?.value?.isActive == true }

    fun reportUpdateFailure(reason: String?) = report("Not updated: ${reason ?: "Unknown error"}")

    /** Null in builds without a source of songs. */
    val phoneSource: PhoneSource? = songSource?.let {
        PhoneSource(context, appScope, it, SongStore(context, scanner.importedDir), ::addStored)
    }

    private val evenVolumeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_EVEN_VOLUME) loudness.start()
    }

    private class DownloadItem(
        val track: TrackEntity,
        /** Only wanted because all songs are to be kept, so it is not worth any mobile data. */
        val isAutomatic: Boolean = false,
    )

    private val downloadsRequested = AtomicBoolean(false)

    /** Keeping all songs was cancelled. It goes on with the next start of the app. */
    @Volatile
    private var isKeepAllPaused = false

    /** Songs to be kept failed for a reason that goes away, such as a lost connection. */
    @Volatile
    private var isKeepAllOpen = false
    private var cancels = 0
    private var isStorageReported = false
    internal val wantedDownloads = WaitingSongs(context, WaitingSongs.DOWNLOADS)

    @Volatile
    private var downloadError: Throwable? = null
    private val downloadQueue = TransferQueue<DownloadItem>(
        scope = appScope,
        parallelism = 3,
        keyOf = { it.track.id },
        onBatchStart = {
            downloadError = null
            isKeepAllOpen = false
        },
        onItemFailed = { item, error ->
            downloadError = downloadError ?: error
            if (item.isAutomatic && (error.isTransient() || error is WaitingForWifiException)) isKeepAllOpen = true
            // After a lost connection the next sync tries it again.
            if (!error.isTransient()) wantedDownloads.remove(listOf(item.track.id))
        },
        endsBatch = { it is StorageFullException || it.isNetworkFailure() || (it as? ApiHttpException)?.statusCode == 401 },
        onBatchDone = { result ->
            // What a sync starts is nobody's request, so it stays quiet. Only a full phone has to be known, once.
            val isStorageNews = downloadError is StorageFullException && !isStorageReported
            if (downloadsRequested.getAndSet(false) || isStorageNews) {
                isStorageReported = isStorageReported || isStorageNews
                reportBatch("Kept on phone: ${result.done}", result.failed, downloadError?.readableMessage())
            }
        },
        transfer = {
            // It can have been asked for since it was queued.
            if (it.isAutomatic && waitsForWifi() && it.track.id !in wantedDownloads.all()) throw WaitingForWifiException()
            offline.download(it.track)
            wantedDownloads.remove(listOf(it.track.id))
        },
    )
    val downloads: StateFlow<TransferState> = downloadQueue.state

    private val _uploadRows = MutableStateFlow<List<UploadRow>>(emptyList())

    /** The files of the running or last upload batch. */
    val uploadRows: StateFlow<List<UploadRow>> = _uploadRows.asStateFlow()

    private val newSongs = WaitingSongs(context, WaitingSongs.UPLOADS)
    private val newSongsSent = AtomicBoolean(false)
    private val uploadQueue = TransferQueue<UploadItem>(
        scope = appScope,
        parallelism = 2,
        keyOf = { it.key },
        onBatchStart = { _uploadRows.update { rows -> rows.filter { it.state == UploadState.WAITING } } },
        onItemFailed = { item, error ->
            setUploadState(item, UploadState.FAILED, uploadError(error))
            context.releaseReadAccess(item.uri)
            // After a lost connection, or without Wi-Fi, a later sync tries it again.
            if (item.newSongId != null && !error.isTransient() && error !is WaitingForWifiException) {
                newSongs.remove(listOf(item.newSongId))
                report("${item.name}: ${uploadError(error)}")
            }
        },
        onBatchDone = { finishUploads() },
        transfer = { item ->
            // The Wi-Fi can have gone since it was queued.
            if (item.newSongId != null && waitsForWifi()) throw WaitingForWifiException()
            setUploadState(item, UploadState.UPLOADING)
            setUploadState(item, upload(item))
            context.releaseReadAccess(item.uri)
            if (item.newSongId != null) {
                newSongs.remove(listOf(item.newSongId))
                newSongsSent.set(true)
            }
        },
    )
    val uploads: StateFlow<TransferState> = uploadQueue.state

    /** Every saved song changes the list. While many are, it is not read again for each of them. */
    val allTracks: Flow<List<TrackEntity>> = dao.observeAllTracks().transform {
        emit(it)
        if (downloads.value.isActive) delay(DOWNLOADING_LIST_MS)
    }
    val offlineTracks: Flow<List<TrackEntity>> = dao.observeOfflineTracks()
    val favoriteTracks: Flow<List<TrackEntity>> = dao.observeFavoriteTracks()
    val mostPlayedTracks: Flow<List<TrackEntity>> = dao.observeMostPlayedTracks()
    val recentlyAddedTracks: Flow<List<TrackEntity>> = dao.observeRecentlyAddedTracks()
    val neverPlayedTracks: Flow<List<TrackEntity>> = dao.observeNeverPlayedTracks()
    val playlists: Flow<List<PlaylistEntity>> = dao.observePlaylists()

    /** Who is behind the names on the songs. */
    val artists: Flow<Artists> = dao.observeArtistNames().distinctUntilChanged()
        .map { names -> Artists(names.associate { it.artist to it.songs }) }
        .flowOn(Dispatchers.Default)
    val playlistSizes: Flow<List<PlaylistSize>> = dao.observePlaylistSizes()

    private val _replacedTracks = MutableSharedFlow<Map<String, String>>(extraBufferCapacity = 16)

    /** Rows that another one took the place of, by the id of the old one. */
    val replacedTracks: SharedFlow<Map<String, String>> = _replacedTracks.asSharedFlow()

    private val _foldersWithoutAccess = MutableStateFlow<Set<String>>(emptySet())

    /** The addresses in [Prefs.localFolderUris] that Android no longer lets the app read. Follows every scan. */
    val foldersWithoutAccess: StateFlow<Set<String>> = _foldersWithoutAccess.asStateFlow()

    /** Counts them, because the wanted songs of the server are asked for anew after each. */
    private val libraryChanges = MutableStateFlow(0)

    private val startupDone = AtomicBoolean(false)
    private var lastRefresh = 0L

    init {
        prefs.registerListener(evenVolumeListener)
        // The first read goes through the Keystore, which must not happen on the main thread later.
        appScope.launch(Dispatchers.IO) { prefs.bearerToken }
    }

    fun observePlaylistTracks(playlistId: String): Flow<List<TrackEntity>> =
        dao.observePlaylistTracks(playlistId)

    /** Follows changes of one song. Null once it is gone. */
    fun observeTrack(trackId: String): Flow<TrackEntity?> = dao.observeTrack(trackId)

    suspend fun serverTrack(remoteId: String): TrackEntity? = dao.getTrackById("$REMOTE_ID_PREFIX$remoteId")

    private fun report(message: String, isError: Boolean = true) {
        _messages.tryEmit(Notice(message, isError))
    }

    private fun reportBatch(done: String, failed: Int, reason: String?) {
        val failure = if (failed > 0) " ($failed failed${reason?.let { ": $it" }.orEmpty()})" else ""
        report(done + failure, isError = failed > 0)
    }

    /** Lets [block] finish even when the screen that asked for it goes away. */
    private suspend fun <T> toTheEnd(block: suspend () -> T): T = appScope.async { block() }.await()

    // Server session

    fun isServerConnected(): Boolean = api.isConfigured()

    suspend fun loginServer(serverUrl: String, username: String, password: String): Result<String> =
        resultOf {
            val server = api.requireCompatible(serverUrl)
            startSession(serverUrl, server.serverId, api.login(serverUrl, username, password))
        }

    /** Signs in again as the same user on the same server, keeping offline downloads. */
    suspend fun reconnectServer(password: String): Result<String> =
        loginServer(prefs.serverUrl, prefs.username.orEmpty(), password)

    private suspend fun startSession(serverUrl: String, serverId: String?, res: LoginResponseDto): String {
        val token = res.token ?: throw UserMessageException("Server did not return a token")
        val account = accountOf(serverUrl, res.user.username)
        sync.changeSession {
            val last = prefs.lastAccount
            val isSameServer = serverId != null && serverId == prefs.serverId
            if (last != null && last != account && !(isSameServer && last.substringAfterLast('|') == account.substringAfterLast('|'))) {
                forgetServerPlaylists()
                // What the other account has not sent yet must not count for this one.
                dao.forgetPendingFavorites()
                dao.forgetUnsyncedPlays()
                wantedDownloads.clear()
                newSongs.clear()
                prefs.keepAll = false
            }
            prefs.serverUrl = serverUrl
            prefs.serverId = serverId
            prefs.bearerToken = token
            prefs.username = res.user.username
            prefs.userRole = res.user.role
            prefs.lastAccount = account
        }
        _sessionExpired.value = false
        syncFromServer().onFailure { report("Sync failed: ${it.readableMessage()}") }
        return res.user.username
    }

    private fun accountOf(serverUrl: String, username: String): String =
        "${serverUrl.trim().trimEnd('/').lowercase()}|${username.lowercase()}"

    /**
     * Goes on at the new address of a server in the own network. Only there: the token must not be sent
     * to a machine that merely claims to be a server on the internet. True when there is one.
     */
    private suspend fun followServer(): Boolean {
        val old = prefs.serverUrl
        val id = prefs.serverId ?: return false
        if (!isPrivateAddress(old) || old.startsWith("https://")) return false
        val new = findServer(id)?.takeIf { it != old && it.startsWith("http://") && isPrivateAddress(it) } ?: return false
        if (resultOf { api.health(new) }.getOrNull()?.serverId != id) return false
        return sync.changeSession {
            val isSame = prefs.serverUrl == old && prefs.serverId == id
            if (isSame) {
                prefs.serverUrl = new
                prefs.lastAccount = accountOf(new, prefs.username.orEmpty())
            }
            isSame
        }
    }

    /**
     * With [keepDownloads] the saved tracks and the playlists they are in stay playable, and signing
     * in to the same server again takes them over without another download.
     */
    suspend fun disconnectServer(keepDownloads: Boolean = false) = sync.changeSession {
        cancelDownloads()
        cancelUploads()
        newSongs.clear()
        if (api.isConfigured()) {
            withTimeoutOrNull(LOGOUT_TIMEOUT_MS) { resultOf { api.logout() } }
        }
        prefs.clearServerSession()
        KeepJobService.update(context, isOn = false)
        _sessionExpired.value = false
        if (keepDownloads) {
            db.withTransaction {
                dao.deleteRemoteTracksWithoutFile()
                linkTwins()
                dao.deleteRemotePlaylistsWithoutTracks()
                dao.deleteOrphanPlaylistTracks()
                dao.deleteOrphanPlaylistEdits()
            }
        } else {
            forgetServerPlaylists()
            dao.deleteAllRemoteTracks()
            linkTwins()
            withContext(Dispatchers.IO) { offline.deleteAllFiles() }
        }
    }

    /** Runs after everything that changes which songs are on the phone or on the server. */
    private suspend fun linkTwins() {
        val replaced = twins.link()
        wanted.fill()
        libraryChanges.update { it + 1 }
        if (replaced.isNotEmpty()) _replacedTracks.tryEmit(replaced)
    }

    /** Playlists that never reached the server were made on this device, so they stay. */
    private suspend fun forgetServerPlaylists() = db.withTransaction {
        dao.deleteAllPlaylistEdits()
        dao.keepUnsyncedPlaylistsAsLocal()
        dao.deleteAllRemotePlaylists()
        dao.deleteOrphanPlaylistTracks()
    }

    suspend fun changePassword(currentPassword: String, newPassword: String): Result<Int> =
        resultOf { api.changePassword(currentPassword, newPassword) }

    // Startup, scan and sync

    /** Runs the startup scan and server sync once per process, not once per activity. */
    fun startupRefresh() {
        if (!startupDone.compareAndSet(false, true)) return
        lastRefresh = SystemClock.elapsedRealtime()
        appScope.launch {
            withContext(Dispatchers.IO) { context.releaseReadAccessExcept(prefs.localFolderUris) }
            resultOf { withContext(Dispatchers.IO) { offline.deleteLeftovers() } }
            withContext(Dispatchers.IO) { importedFiles.deleteLeftovers() }
            scanLocalLibrary()
            // Starting without a connection is normal, so only other problems are worth a message.
            syncFromServer().onFailure {
                val isUsual = it !is IncompatibleServerException && (it as? ApiHttpException)?.statusCode in setOf(null, 401)
                if (!isUsual) report("Sync failed: ${it.readableMessage()}")
            }
        }
    }

    /** Looks for new files and for changes on the server when the app is opened again. */
    fun refreshOnReturn() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefresh < if (isNetworkMetered()) REFRESH_METERED_MS else REFRESH_MS) return
        lastRefresh = now
        appScope.launch {
            scanLocalLibrary()
            if (!sessionExpired.value) syncFromServer()
        }
    }

    private fun isNetworkMetered(): Boolean =
        context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    private fun waitsForWifi(): Boolean = !prefs.syncOnMobileData && isNetworkMetered()

    suspend fun scanLocalLibrary(): Int = toTheEnd {
        _foldersWithoutAccess.value = withContext(Dispatchers.IO) { scanner.withoutAccess(prefs.localFolderUris) }
        resultOf { localLibrary.scan(prefs.localFolderUris).also { linkTwins() } }
            .onSuccess {
                pushAll()
                loudness.start()
            }
            .getOrElse {
                report("Scan failed: ${it.readableMessage()}")
                0
            }
    }

    suspend fun syncFromServer(): Result<Int> {
        val result = syncAtAddress()
        return if (result.exceptionOrNull()?.isNetworkFailure() == true && followServer()) syncAtAddress() else result
    }

    private suspend fun syncAtAddress(): Result<Int> = resultOf {
        if (!api.isConfigured()) return@resultOf 0
        val outcome = toTheEnd {
            // Also after a sync that broke off halfway.
            try {
                sync.sync()
            } finally {
                linkTwins()
            }
        }
        prefs.readOnlyLibraries = outcome.readOnlyLibraries
        if (prefs.serverId == null) prefs.serverId = resultOf { api.health(prefs.serverUrl) }.getOrNull()?.serverId
        pushAll()
        if (!prefs.keepAll || !waitsForWifi()) {
            enqueueUnlessCancelled {
                withContext(Dispatchers.IO) { dao.getTracksBySource("remote").filter { OfflineStore.needsRefresh(it) } }
                    .map { DownloadItem(it, isAutomatic = prefs.keepAll) }
            }
        }
        uploadNewSongs(outcome.ownLibraries)
        if (resumeDownloads() || uploads.value.isActive) TransferJobService.schedule(context)
        outcome.trackCount
    }

    /** True when there was something left to do. */
    private suspend fun resumeDownloads(): Boolean {
        if (!api.isConfigured() || sessionExpired.value) return false
        return enqueueUnlessCancelled {
            unfinishedDownloads().map { DownloadItem(it) } + songsToKeep().map { DownloadItem(it, isAutomatic = true) }
        }
    }

    /** Reading a long list takes a moment, and it can be cancelled in between. True when there was something in it. */
    private suspend fun enqueueUnlessCancelled(items: suspend () -> List<DownloadItem>): Boolean {
        val before = synchronized(downloadQueue) { cancels }
        val open = items()
        synchronized(downloadQueue) {
            if (cancels != before) return false
            downloadQueue.enqueue(open)
        }
        return open.isNotEmpty()
    }

    /** What is not on this phone yet although all songs are to be kept on it. */
    private suspend fun songsToKeep(): List<TrackEntity> {
        if (!prefs.keepAll || isKeepAllPaused || waitsForWifi()) return emptyList()
        return dao.getTracksBySource("remote").filter { it.isDownloadable }
    }

    fun hasUnfinishedDownloads(): Boolean =
        api.isConfigured() && !sessionExpired.value && wantedDownloads.all().isNotEmpty()

    /** Keeping all songs was interrupted before it was through. */
    fun hasUnfinishedKeeping(): Boolean =
        api.isConfigured() && !sessionExpired.value && prefs.keepAll && !isKeepAllPaused &&
            (isKeepAllOpen || downloads.value.isActive)

    /**
     * Goes on with unfinished downloads and returns once nothing is transferred any more. True when
     * something is left that needs another try later.
     */
    suspend fun runTransfers(onProgress: (downloads: TransferState, uploads: TransferState) -> Unit): Boolean {
        resumeDownloads()
        combine(downloads, uploads, phoneSource?.state ?: flowOf(TransferState())) { down, up, fetched ->
            listOf(down, fetched).filter { it.isActive }.fold(TransferState(), TransferState::plus) to up
        }
            .takeWhile { (down, up) -> down.isActive || up.isActive }
            .collect { (down, up) -> onProgress(down, up) }
        return hasUnfinishedDownloads()
    }

    /** Songs that were still to be saved when the app was closed or the connection was lost. */
    private suspend fun unfinishedDownloads(): List<TrackEntity> {
        val wanted = wantedDownloads.all()
        val open = wanted.chunked(MAX_SQL_IDS).flatMap { dao.getTracksByIds(it) }
            .filter { it.isDownloadable }
        wantedDownloads.remove(wanted - open.mapTo(HashSet()) { it.id })
        return open
    }

    /** Sends stored changes now. What cannot be sent stays stored for the next sync. */
    private fun pushInBackground(push: suspend () -> Unit) {
        if (api.isConfigured()) appScope.launch { resultOf { push() } }
    }

    private fun pushAll() = pushInBackground {
        sync.pushFavorites()
        sync.pushPlays()
        sync.pushPlaylistEdits()
        sync.pushTagEdits()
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

    suspend fun importSharedAudioUris(uris: List<Uri>): SharedImport = toTheEnd {
        var imported = 0
        var known = 0
        var failure: Throwable? = null
        withContext(Dispatchers.IO) {
            for (uri in uris) {
                resultOf { importedFiles.import(uri) }
                    .onSuccess { if (it) imported++ else known++ }
                    .onFailure { failure = it }
            }
        }
        if (imported > 0) scanLocalLibrary()
        val failed = uris.size - imported - known
        failure?.let { report("$failed not imported: ${it.readableMessage()}") }
        SharedImport(imported, known, failed)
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

    /** Those of [importers] that can read the export of their service. One that does not answer reads nothing. */
    suspend fun fetchReaders(importers: List<ImporterSummaryDto>): List<ImporterSummaryDto> = coroutineScope {
        importers.map { async { resultOf { api.importerCapabilities(it.id).supportsLibrary }.getOrDefault(false) } }
            .awaitAll()
            .let { able -> importers.filterIndexed { i, _ -> able[i] } }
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

    /** Takes a file from the [SongStore] into the library. Returns the id of the song. */
    internal suspend fun addStored(address: Uri): String? {
        scanLocalLibrary()
        val song = dao.getTracksBySource("local").firstOrNull { it.localUri == address.toString() } ?: return null
        if (api.isConfigured() && prefs.uploadNewSongs && song.twinId == null) {
            newSongs.add(listOf(song.id))
            KeepJobService.update(context, isOn = true)
            appScope.launch { syncFromServer() }
        }
        return song.id
    }

    /** Fetches a song with [phoneSource]. Returns the id of the job. */
    fun fetchOnPhone(song: SourceSong?, link: String?): String? =
        phoneSource?.start(song, link)?.also { TransferJobService.schedule(context) }

    suspend fun scanServerLibrary(libraryId: String): Result<ScanReportDto> = resultOf {
        val report = api.scanLibrary(libraryId)
        syncFromServer()
        report
    }

    // Uploads

    /** Uploads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueUploads(libraryId: String, uris: List<Uri>, subfolder: String = "") {
        context.holdReadAccess(uris)
        appScope.launch(Dispatchers.IO) {
            val items = uris.map { UploadItem(libraryId, it, importedFiles.nameOf(it), subfolder) }
            _uploadRows.update { rows ->
                val open = rows.filter { !it.state.isFinal }.map { it.key }.toSet()
                val fresh = items.distinctBy { it.key }.filter { it.key !in open }.map { UploadRow(it.key, it.name) }
                val again = fresh.map { it.key }.toSet()
                rows.filter { it.key !in again } + fresh
            }
            uploadQueue.enqueue(items)
            TransferJobService.schedule(context)
        }
    }

    fun setUploadNewSongs(isOn: Boolean) {
        prefs.uploadNewSongs = isOn
        if (!isOn) newSongs.clear()
    }

    /** Sends the songs that were fetched on this phone into a library of this user, never into somebody else's. */
    private suspend fun uploadNewSongs(ownLibraries: List<LibraryRecordDto>) {
        val waiting = newSongs.all()
        if (waiting.isEmpty() || waitsForWifi()) return
        val songs = if (ownLibraries.isEmpty()) emptyList() else waiting.chunked(MAX_SQL_IDS).flatMap { dao.getTracksByIds(it) }
        // The server can have got the song in another way by now.
        val open = songs.filter { it.twinId == null && it.missingSince == null }
        newSongs.remove(waiting - open.mapTo(HashSet()) { it.id })
        val library = ownLibraries.firstOrNull { it.available } ?: return
        uploadQueue.enqueue(
            open.map { song ->
                val uri = Uri.parse(song.localUri)
                UploadItem(library.id, uri, importedFiles.nameOf(uri), SongStore.folderOf(song.relPath), song.id)
            },
        )
    }

    /** There is something to do with the server that nobody has to open the app for. */
    fun hasServerWork(): Boolean = api.isConfigured() && (prefs.keepAll || newSongs.all().isNotEmpty())

    /** Stops the running batch. What was uploaded so far stays. */
    fun cancelUploads() {
        if (!uploads.value.isActive) return
        newSongs.clear()
        uploadQueue.cancel()
        context.releaseReadAccessExcept(prefs.localFolderUris)
        _uploadRows.update { rows -> rows.map { if (it.state.isFinal) it else it.copy(state = UploadState.CANCELLED) } }
        appScope.launch { finishUploads(cancelled = true) }
    }

    private suspend fun upload(item: UploadItem): UploadState {
        val body = UriRequestBody(context.contentResolver, item.uri)
        val res = api.uploadFile(item.libraryId, item.name, body, item.subfolder)
        // Servers before the duplicate check answer 200 with only a failed name.
        if (res.uploaded.isEmpty() && res.duplicates.isEmpty() && res.failed.isNotEmpty()) {
            throw UserMessageException(res.failedDetails.firstOrNull()?.let { serverErrorText(it.error) } ?: "Upload failed")
        }
        return if (res.uploaded.isEmpty() && res.duplicates.isNotEmpty()) UploadState.DUPLICATE else UploadState.ADDED
    }

    private fun uploadError(error: Throwable): String {
        val refused = (error as? ApiHttpException)?.let { OnritsuApiClient.parseUploadError(it.body) }
        return refused?.failedDetails?.firstOrNull()?.let { serverErrorText(it.error) } ?: error.readableMessage()
    }

    private fun setUploadState(item: UploadItem, state: UploadState, error: String? = null) = _uploadRows.update { rows ->
        rows.map { if (it.key == item.key && !it.state.isFinal) it.copy(state = state, error = error) else it }
    }

    private suspend fun finishUploads(cancelled: Boolean = false) {
        val rows = _uploadRows.value
        if (!cancelled && rows.isNotEmpty()) report(uploadSummary(rows), isError = rows.any { it.state == UploadState.FAILED })
        if (newSongsSent.getAndSet(false) || rows.any { it.state == UploadState.ADDED }) syncFromServer()
    }

    // Offline copies

    /** Downloads in app scope, so leaving the screen does not cancel the batch. */
    fun enqueueDownloads(tracks: List<TrackEntity>) {
        val wanted = tracks.filter { it.isDownloadable }
        if (wanted.isEmpty()) return
        downloadsRequested.set(true)
        wantedDownloads.add(wanted.map { it.id })
        downloadQueue.enqueue(wanted.map { DownloadItem(it) })
        TransferJobService.schedule(context)
    }

    /** Keeps every song of the server on this phone, also those that are added later. */
    fun setKeepAll(isOn: Boolean) {
        prefs.keepAll = isOn
        KeepJobService.update(context, isOn = hasServerWork())
        if (!isOn) return cancelDownloads()
        isKeepAllPaused = false
        isStorageReported = false
        if (waitsForWifi()) report(WaitingForWifiException().readableMessage(), isError = false)
        appScope.launch {
            if (songsToKeep().isNotEmpty()) downloadsRequested.set(true)
            if (resumeDownloads()) TransferJobService.schedule(context)
        }
    }

    fun setSyncOnMobileData(isOn: Boolean) {
        prefs.syncOnMobileData = isOn
        KeepJobService.changeNetwork(context)
        if (isOn) appScope.launch { syncFromServer() }
    }

    fun cancelDownloads() = synchronized(downloadQueue) {
        cancels++
        isKeepAllPaused = true
        downloadsRequested.set(false)
        wantedDownloads.clear()
        downloadQueue.cancel()
    }

    suspend fun removeOfflineCopy(track: TrackEntity) {
        wantedDownloads.remove(listOf(track.id))
        offline.remove(track)
    }

    // Favorites

    suspend fun toggleFavorite(track: TrackEntity): Result<Unit> = resultOf {
        val row = findTrack(track.id) ?: throw UserMessageException("Song is no longer in the library")
        val next = !track.isFavorite
        dao.setFavorite(
            trackId = row.id,
            favorite = next,
            favoritedAt = if (next) System.currentTimeMillis() else 0L,
            pendingSync = row.remoteId != null,
        )
        dao.copyFavoritesToTwins()
        if (row.remoteId != null) pushInBackground { sync.pushFavorites() }
    }

    // Playlists. Changes apply here at once and are stored for the server until it has them.

    /** The result has a [PlaylistEntity.remoteId] when the server took the playlist right away. */
    suspend fun createPlaylist(name: String, tracks: List<TrackEntity> = emptyList()): Result<PlaylistEntity> =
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

    /** Counts the songs that were not there yet. On-device songs stay in a server playlist as entries of this device. */
    suspend fun addToPlaylist(playlist: PlaylistEntity, tracks: List<TrackEntity>): Result<Int> =
        changePlaylist { playlistEdits.add(playlist.id, tracks.map { it.id }) }

    suspend fun removeTrackFromPlaylist(playlist: PlaylistEntity, track: TrackEntity): Result<Unit> =
        changePlaylist { playlistEdits.remove(playlist.id, track.id) }

    suspend fun reorderPlaylistTracks(playlist: PlaylistEntity, orderedTracks: List<TrackEntity>): Result<Unit> =
        changePlaylist { playlistEdits.reorder(playlist.id, orderedTracks.map { it.id }) }

    suspend fun deletePlaylist(playlist: PlaylistEntity): Result<Unit> =
        changePlaylist { playlistEdits.delete(playlist.id) }

    suspend fun orderPlaylists(ordered: List<PlaylistEntity>): Result<Unit> =
        changePlaylist { playlistEdits.orderPlaylists(ordered.map { it.id }) }

    private suspend fun <T> changePlaylist(change: suspend () -> T): Result<T> = resultOf {
        change().also { pushInBackground { sync.pushPlaylistEdits() } }
    }

    /** Name without its extension, and text of a playlist file. */
    suspend fun readPlaylistFile(uri: Uri): Result<Pair<String, String>> = resultOf {
        withContext(Dispatchers.IO) {
            val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
            val bytes = input.use { it.readAtMost(MAX_PLAYLIST_BYTES) } ?: throw UserMessageException("Too large")
            val text = LyricsText.decode(bytes) ?: throw UserMessageException("Unsupported format")
            importedFiles.nameOf(uri).substringBeforeLast('.') to text
        }
    }

    suspend fun importM3u8(name: String, content: String): Result<ImportM3u8ResponseDto> = resultOf {
        val clean = requirePlaylistName(name)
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
        val library = dao.getTracksBySource("remote") + dao.getTracksBySource("local").filter { it.twinId == null }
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

    // Songs of an import that are not in the library yet

    /** Takes playlists, liked songs and plays from the data that Spotify gives its users. */
    suspend fun importSpotify(files: List<Uri>): Result<ImportReportDto> = resultOf {
        toTheEnd {
            takeIn(withContext(Dispatchers.IO) { SpotifyData.read(files.map { SpotifyData.Source(context.nameOf(it)) { open(it) } }) })
        }
    }

    /** The same from the export of a service that an importer of the server can read, or without one this phone. */
    suspend fun importExport(importerId: String?, file: Uri): Result<ImportReportDto> = resultOf {
        toTheEnd {
            if (importerId == null) {
                takeIn(checkNotNull(phoneSource).readLibrary { open(file) })
            } else {
                api.importExport(importerId, UriRequestBody(context.contentResolver, file)).also { syncFromServer() }
            }
        }
    }

    private fun open(file: Uri): InputStream = context.contentResolver.openInputStream(file) ?: throw FileNotFoundException()

    private suspend fun takeIn(data: LibraryImport): ImportReportDto =
        if (api.isConfigured()) api.importLibrary(data).also { syncFromServer() } else wanted.import(data)

    /** Those of one playlist, or all of them. Without a connection only those that this phone knows. */
    fun observeWantedSongs(playlist: PlaylistEntity? = null): Flow<List<WantedSong>> {
        val onServer = libraryChanges.map {
            val isThere = api.isConfigured() && (playlist == null || playlist.remoteId != null)
            if (isThere) resultOf { api.wantedSongs(playlist?.remoteId) }.getOrDefault(emptyList()) else emptyList()
        }.onStart { emit(emptyList()) }
        return combine(dao.observeWantedSongs(playlist?.id), onServer) { here, there ->
            here + there.map { WantedSong(it.id, it.title, it.artist, it.album, it.isFavorite, it.plays, isOnServer = true) }
        }
    }

    /** Takes a song of the server, or one of this phone, for a missing one, whatever its name is. */
    suspend fun takeForWanted(song: WantedSong, trackId: String): Result<Unit> = resultOf {
        if (!song.isOnServer) return@resultOf wanted.take(song.id, trackId)
        try {
            api.takeForWanted(song.id, trackId)
        } catch (e: ApiHttpException) {
            // The server found it itself.
            if (e.statusCode != 404) throw e
        }
    }

    /** Takes a missing song out of one playlist, or out of everything. */
    suspend fun removeWanted(song: WantedSong, playlist: PlaylistEntity?): Result<Unit> = resultOf {
        val playlistOnServer = playlist?.remoteId
        when {
            !song.isOnServer -> wanted.remove(song.id, playlist?.id)
            playlistOnServer != null -> api.removePlaylistTracks(playlistOnServer, listOf(song.id))
            else -> api.removeWanted(song.id)
        }
        if (song.isOnServer) libraryChanges.update { it + 1 }
    }

    // Tags

    /** Edits tags and cover inside an on-device file and updates its row on success. Null clears a field. */
    suspend fun editLocalTags(track: TrackEntity, edit: LocalTagEdit, cover: CoverEdit = CoverEdit.Keep): TagWriteResult {
        val clean = edit.normalized()
        val result = tagWriter.write(track, clean, cover)
        if (result == TagWriteResult.Done) {
            saveLocalTags(track.id, clean)
            wanted.fill()
            if (cover != CoverEdit.Keep) saveLocalCover(track.id, (cover as? CoverEdit.Replace)?.bytes)
        }
        return result
    }

    /** The same picture file that the next scan makes from the cover in the song. */
    private suspend fun saveLocalCover(trackId: String, bytes: ByteArray?) = withContext(Dispatchers.IO) {
        val old = dao.getTrackById(trackId)?.coverPath
        val new = bytes?.let { scanner.saveCover(trackId, it) }
        dao.setLocalCover(trackId, new)
        if (old != null && old != new) scanner.deleteCover(old)
    }

    /** The server gets them too once it turns out to have this song. */
    internal suspend fun saveLocalTags(trackId: String, tags: LocalTagEdit) = db.withTransaction {
        val row = dao.getTrackById(trackId) ?: return@withTransaction
        dao.setTagsBefore(trackId, (row.editedFrom ?: row.tags).takeIf { it != tags }?.toSaved())
        dao.updateTags(
            TagUpdate(
                id = trackId,
                title = tags.title,
                artist = tags.artist,
                albumArtist = tags.albumArtist,
                album = tags.album,
                trackNumber = tags.trackNumber,
                discNumber = tags.discNumber,
                year = tags.year,
                genre = tags.genre,
                updatedAt = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    /** Edits a server track. Null in [edit] clears the field. */
    suspend fun editServerTags(
        track: TrackEntity,
        edit: LocalTagEdit,
        coverBase64: String?,
        coverMime: String?,
        clearCover: Boolean,
    ): Result<TrackEntity> = resultOf {
        val remoteId = track.remoteId ?: throw UserMessageException("Not a server song")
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
        wanted.fill()
        val row = dao.getTrackById(track.id) ?: throw UserMessageException("Song is no longer on the server")
        if (OfflineStore.needsRefresh(row)) downloadQueue.enqueue(listOf(DownloadItem(row)))
        row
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
            val row = findTrack(track.id) ?: track
            dao.insertPlayEvent(
                PlayEventEntity(
                    id = UUID.randomUUID().toString(),
                    trackId = row.id,
                    remoteTrackId = row.remoteId,
                    startedAt = startedAtSec,
                    listenedMs = listenedMs,
                    durationMs = durationMs,
                    completed = completed,
                    skipped = skipped,
                    synced = row.remoteId == null,
                ),
            )
            if (!skipped) dao.incrementPlayCount(row.id)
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

    suspend fun fetchStats(range: String): Stats = withContext(Dispatchers.IO) {
        val since = StatsLayout.firstDay(range, LocalDate.now())?.atStartOfDay(ZoneId.systemDefault())?.toEpochSecond() ?: 0L
        val events = dao.getPlaysSince(since).filter { !it.trackId.startsWith(WANTED_ID_PREFIX) }
        val tracks = rowsOf(events.map { it.trackId })
        val artists = artists.first()
        val server = if (api.isConfigured()) {
            val offsetMinutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
            resultOf { api.stats(range, offsetMinutes) }.getOrNull()
        } else {
            null
        }
        val plays = if (server == null) {
            PlayStats.compute(range, events, tracks, artists)
        } else {
            PlayStats.merge(server, PlayStats.compute(range, events.filter { it.remoteTrackId == null }, tracks, artists))
        }
        Stats(plays, coversOf(plays.tracks))
    }

    private suspend fun rowsOf(ids: List<String>): Map<String, TrackEntity> =
        ids.distinct().chunked(MAX_SQL_IDS).flatMap { dao.getTracksByIds(it) }.associateBy { it.id }

    private suspend fun coversOf(songs: List<TrackPlaysDto>): List<Any?> {
        val rows = rowsOf(songs.flatMap { listOf(it.trackId, "$REMOTE_ID_PREFIX${it.trackId}") })
        val twins = rowsOf(rows.values.mapNotNull { it.twinId })
        return songs.map { song ->
            val row = rows[song.trackId] ?: rows["$REMOTE_ID_PREFIX${song.trackId}"]
            when {
                row != null -> twins[row.twinId]?.let { resolveCoverModel(it) } ?: resolveCoverModel(row)
                song.coverHash != null -> api.coverUrl(song.trackId, 512, song.coverHash)
                else -> null
            }
        }
    }

    /** The row to play after the one of [track] could not be: without a file that turned out to be gone. */
    suspend fun withoutLostFile(track: TrackEntity, failed: Uri?): TrackEntity? {
        val row = dao.getTrackById(track.id) ?: return null
        if (row.remoteId == null || row.localUri == null || Uri.parse(row.localUri) != failed) return row
        dao.setPhoneFile(row.id, null, null)
        return dao.getTrackById(row.id)
    }

    suspend fun findTrack(trackId: String): TrackEntity? {
        val row = dao.getTrackById(trackId) ?: dao.getTrackById("$REMOTE_ID_PREFIX$trackId") ?: return null
        return (row.twinId?.let { dao.getTrackById(it) } ?: row).takeIf { it.missingSince == null }
    }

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
        return loudness.waveformOf(track, localUri)
    }

    /** The new row of a song the server has measured since the last sync, or null. */
    suspend fun askForLoudness(track: TrackEntity): TrackEntity? {
        val remoteId = track.remoteId ?: return null
        if (!api.isConfigured()) return null
        val gain = resultOf { api.track(remoteId) }.getOrNull()?.replayGainDb ?: return null
        dao.setServerLoudness(track.id, gain)
        return dao.getTrackById(track.id)
    }

    suspend fun fetchLyrics(track: TrackEntity): LyricsResponseDto = lyrics.fetch(track)

    /** A link to the cover that anyone can open, or null. Asks online services. */
    suspend fun findPublicCover(track: TrackEntity): String? = resultOf { covers.find(track) }.getOrNull()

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
        private const val REFRESH_MS = 30_000L
        private const val REFRESH_METERED_MS = 15 * 60_000L
        private const val DOWNLOADING_LIST_MS = 500L
        private const val MAX_UNMATCHED_LISTED = 200
        private const val MAX_PLAYLIST_BYTES = 1024 * 1024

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

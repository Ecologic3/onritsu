package app.onritsu.android.ui

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import app.onritsu.android.OnritsuApp
import app.onritsu.android.data.AppUpdates
import app.onritsu.android.data.Artists
import app.onritsu.android.data.Notice
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.CoverEdit
import app.onritsu.android.data.local.TagWriteResult
import app.onritsu.android.data.resultOf
import app.onritsu.android.data.retryAfterSecs
import app.onritsu.android.player.CarLibrary
import app.onritsu.android.player.PlaySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TagEditorState(
    val track: TrackEntity,
    val target: TagEditTarget,
    val form: TagForm = TagForm.from(track),
    val cover: PickedCover? = null,
    val clearCover: Boolean = false,
    val busy: Boolean = false,
    val consentAsked: Boolean = false,
    val error: String? = null,
    /** Tells two editors apart, also for the same song. */
    val opened: Any = Any(),
) {
    val isUnchanged: Boolean
        get() = form == TagForm.from(track) && cover == null && !clearCover

    val coverEdit: CoverEdit
        get() = when {
            cover != null -> CoverEdit.Replace(cover.bytes)
            clearCover -> CoverEdit.Remove
            else -> CoverEdit.Keep
        }
}

/** The part of the player state that lists follow. */
data class PlayingQueue(
    val tracks: List<TrackEntity> = emptyList(),
    val index: Int = -1,
    val source: PlaySource? = null,
) {
    /** For example "4 of 42", empty without a queue. */
    val place: String
        get() = if (tracks.isEmpty()) "" else "${index + 1} of ${tracks.size}"
}

/** The dialog that is open. Kept here, so it stays open when the screen is rotated. */
/** [lockedUntil] is on the clock of [SystemClock.elapsedRealtime], after too many attempts. */
data class SignInError(val text: String, val lockedUntil: Long?)

sealed interface OpenDialog {
    /** [selection] is the one that [tracks] come from. */
    data class PickPlaylist(val tracks: List<TrackEntity>, val selection: Set<String>? = null) : OpenDialog
    data object NewPlaylist : OpenDialog
    data class SaveQueue(val tracks: List<TrackEntity>) : OpenDialog
    data class RenamePlaylist(val playlist: PlaylistEntity) : OpenDialog
    data class DeletePlaylist(val playlist: PlaylistEntity) : OpenDialog
    data class ImportPlaylist(val name: String, val content: String) : OpenDialog
    data class RemoveFolder(val uri: String) : OpenDialog
    data object Subfolder : OpenDialog
    data class RemoveImporter(val importer: ImporterSummaryDto) : OpenDialog
    data object AddImporter : OpenDialog
    data object ChangePassword : OpenDialog
    data object SignOut : OpenDialog
    data class Update(val version: String) : OpenDialog
}

/** Screen state and actions that must outlive rotation and leaving a screen. */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    val repository = (application as OnritsuApp).repository
    val playback = (application as OnritsuApp).playbackManager

    /** Everything a screen has to tell the user: results of its own actions, background work and playback errors. */
    val messages = Channel<Notice>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // Null until the first database result, so a restored scroll position is not applied to an empty list.
    val allTracks = repository.allTracks.held()
    val offlineTracks = repository.offlineTracks.held()
    val favorites = repository.favoriteTracks.held()
    val mostPlayed = repository.mostPlayedTracks.held()
    val recentlyAdded = repository.recentlyAddedTracks.held()
    val neverPlayed = repository.neverPlayedTracks.held()
    val playlists = repository.playlists.held()
    val artists: StateFlow<Artists> = repository.artists.stateIn(viewModelScope, SharingStarted.Eagerly, Artists.NONE)
    val playlistSizes = repository.playlistSizes.map { sizes -> sizes.associate { it.playlistId to it.songs } }.held()

    /** Songs of an import that are not in the library yet, the most played first. */
    val missing = repository.observeWantedSongs().map { songs -> songs.sortedByDescending { it.plays } }.held()

    /** The queue holds copies of its songs, so the loaded one is followed in the library. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val currentTrack: StateFlow<TrackEntity?> = playback.state
        .map { it.currentTrack }
        .distinctUntilChangedBy { it?.id }
        .flatMapLatest { queued ->
            if (queued == null) {
                flowOf(null)
            } else {
                repository.observeTrack(queued.id).map { it ?: queued }.onStart { emit(queued) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, playback.state.value.currentTrack)
    val queue: StateFlow<PlayingQueue> = playback.state
        .map { PlayingQueue(it.queue, it.currentIndex, it.source) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, PlayingQueue())

    var serverConnected by mutableStateOf(repository.isServerConnected())
        private set
    var authBusy by mutableStateOf(false)
        private set
    var signInError by mutableStateOf<SignInError?>(null)
    var showReconnect by mutableStateOf(false)
        private set
    var reconnectError by mutableStateOf<String?>(null)
        private set
    /** Changes when an imported backup replaced the settings, so screens read them again. */
    var importedSettings by mutableIntStateOf(0)
        private set

    var localFolders by mutableStateOf(repository.prefs.localFolderUris.sorted())
        private set
    var scanning by mutableStateOf(false)
        private set

    /** The service whose data is read right now: [SPOTIFY], [PHONE] or the id of an importer. */
    var importing by mutableStateOf<String?>(null)
        private set

    /** Chosen orders by [Page.key]. */
    private val sortOrders = mutableStateMapOf<String, SortOrder>().apply {
        for ((page, name) in repository.prefs.sortOrders) SortOrder.entries.find { it.name == name }?.let { put(page, it) }
    }

    /** Keys of the selected songs on the open page, null while nothing can be selected. */
    var selection by mutableStateOf<Set<String>?>(null)

    /** The songs of the open page have handles to move them. */
    var reordering by mutableStateOf(false)
    private var openDialog by mutableStateOf<OpenDialog?>(null)

    /** Every dialog starts without the error of the one before. */
    var dialog: OpenDialog?
        get() = openDialog
        set(value) {
            openDialog = value
            dialogBusy = false
            dialogError = null
        }
    var dialogBusy by mutableStateOf(false)
        private set
    var dialogError by mutableStateOf<String?>(null)
        private set
    var tagEditor by mutableStateOf<TagEditorState?>(null)
        private set
    var consentRequest by mutableStateOf<IntentSender?>(null)
        private set

    /** Entries of the last imported playlist file that are not in the library. */
    var notFound by mutableStateOf<List<String>>(emptyList())
        private set

    val finder = SongFinder(repository, playback, viewModelScope, show = ::show, fail = ::fail)

    init {
        viewModelScope.launch {
            merge(repository.messages, playback.errors.map { Notice(it, isError = true) }).collect { messages.trySend(it) }
        }
        repository.updates?.let { viewModelScope.launch { offerUpdate(it) } }
        viewModelScope.launch {
            repository.sessionExpired.collect { expired -> if (expired) fail("Session expired") }
        }
    }

    private fun <T> Flow<T>.held(): StateFlow<T?> =
        map<T, T?> { it }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    /** Asks for a new version that Android does not install unseen. */
    private suspend fun offerUpdate(updates: AppUpdates) {
        val prefs = repository.prefs
        if (!prefs.autoUpdate) return
        val version = resultOf { updates.look(download = false) }.getOrNull() ?: return
        if (!updates.mayAsk(version)) return
        snapshotFlow { dialog }.first { it == null }
        dialog = OpenDialog.Update(version)
        prefs.offeredUpdate = version
    }

    fun update() = launch {
        val updates = repository.updates ?: return@launch
        resultOf { updates.look(download = true)?.let { updates.install(it, ask = true) } }.onFailure { fail("Not updated: ${errorText(it)}") }
    }

    fun show(message: String) {
        messages.trySend(Notice(message))
    }

    fun fail(message: String) {
        messages.trySend(Notice(message, isError = true))
    }

    /** Runs work the user started; it continues when the screen that started it is gone. */
    fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    // Lists

    fun sortOrder(page: Page): SortOrder = sortOrders[page.key] ?: page.defaultSort

    fun setSortOrder(page: Page, order: SortOrder) {
        reordering = false
        if (order == page.defaultSort) sortOrders -= page.key else sortOrders[page.key] = order
        repository.prefs.sortOrders = sortOrders.mapValues { it.value.name }
    }

    fun endModes() {
        selection = null
        reordering = false
    }

    // Songs

    fun playNext(tracks: List<TrackEntity>) {
        playback.playNext(tracks)
        show(if (tracks.size == 1) "Plays next" else "${countOf(tracks.size, "song")} play next")
    }

    fun addToQueue(tracks: List<TrackEntity>) {
        playback.enqueue(tracks)
        show("Added ${countOf(tracks.size, "song")} to the queue")
    }

    /** False when the queue has changed since a list showed [track] at [index]. */
    fun isQueued(track: TrackEntity, index: Int): Boolean = playback.state.value.queue.getOrNull(index)?.id == track.id

    fun toggleFavorite(track: TrackEntity) = launch {
        repository.toggleFavorite(track).onFailure { fail("Favorite not saved: ${errorText(it)}") }
    }

    fun removeOfflineCopy(track: TrackEntity) = launch {
        outcome { repository.removeOfflineCopy(track) }
            .onSuccess { show("Removed from phone: ${track.title}") }
            .onFailure { fail("Not removed from phone: ${errorText(it)}") }
    }

    fun addToPlaylist(playlist: PlaylistEntity, picked: OpenDialog.PickPlaylist) = launch {
        repository.addToPlaylist(playlist, picked.tracks)
            .onSuccess {
                show(playlistAddMessage(playlist.name, picked.tracks.size, it))
                endSelection(picked)
            }
            .onFailure { fail("Not added to \"${playlist.name}\": ${errorText(it)}") }
    }

    /** The songs are in a playlist now. Another selection made meanwhile stays. */
    fun endSelection(picked: OpenDialog.PickPlaylist) {
        if (selection == picked.selection) selection = null
    }

    fun removeFromPlaylist(playlist: PlaylistEntity, track: TrackEntity) = launch {
        repository.removeTrackFromPlaylist(playlist, track)
            .onFailure { fail("Not removed from \"${playlist.name}\": ${errorText(it)}") }
    }

    fun reorderPlaylist(playlist: PlaylistEntity, tracks: List<TrackEntity>, onFailed: () -> Unit) = launch {
        repository.reorderPlaylistTracks(playlist, tracks).onFailure {
            onFailed()
            fail("Order not saved: ${errorText(it)}")
        }
    }

    fun createPlaylist(name: String, tracks: List<TrackEntity>, onCreated: (PlaylistEntity) -> Unit) = launch {
        repository.createPlaylist(name, tracks)
            .onSuccess { created ->
                onCreated(created)
                playlistCreatedMessage(created.name, serverConnected, created.source == "remote")?.let { fail(it) }
            }
            .onFailure { fail("Playlist not created: ${errorText(it)}") }
    }

    fun orderPlaylists(ordered: List<PlaylistEntity>, onFailed: () -> Unit) = launch {
        repository.orderPlaylists(ordered).onFailure {
            onFailed()
            fail("Order not saved: ${errorText(it)}")
        }
    }

    fun renamePlaylist(playlist: PlaylistEntity, name: String) = launch {
        repository.renamePlaylist(playlist, name)
            .onFailure { fail("Playlist not renamed: ${errorText(it)}") }
    }

    fun deletePlaylist(playlist: PlaylistEntity) = launch {
        repository.deletePlaylist(playlist)
            .onFailure { fail("\"${playlist.name}\" not deleted: ${errorText(it)}") }
    }

    /** Reads a playlist file and asks for the name of the playlist. */
    fun openPlaylistFile(uri: Uri) = launch {
        notFound = emptyList()
        repository.readPlaylistFile(uri)
            .onSuccess { (name, content) ->
                // Not in place of a dialog that was opened meanwhile.
                snapshotFlow { dialog }.first { it == null }
                dialog = OpenDialog.ImportPlaylist(name, content)
            }
            .onFailure { fail("File not read: ${errorText(it)}") }
    }

    fun importPlaylist(name: String, content: String, onComplete: (playlistId: String) -> Unit) = launch {
        repository.importM3u8(name, content)
            .onSuccess {
                notFound = it.unmatchedEntries
                show(m3u8ImportMessage(it))
                if (it.unmatched == 0) onComplete(it.playlistId)
            }
            .onFailure { fail("Import failed: ${errorText(it)}") }
    }

    fun importSpotify(files: List<Uri>) = importData(SPOTIFY) { repository.importSpotify(files) }

    /** [importerId] is one of the server, or [PHONE]. */
    fun importExport(importerId: String, file: Uri) =
        importData(importerId) { repository.importExport(importerId.takeIf { it != PHONE }, file) }

    private fun importData(service: String, action: suspend () -> Result<ImportReportDto>) {
        if (importing != null) return
        importing = service
        launch {
            action()
                .onSuccess { show(libraryImportMessage(it)) }
                .onFailure { fail("Import failed: ${errorText(it)}") }
            importing = null
        }
    }

    fun removeMissing(song: WantedSong, playlist: PlaylistEntity?) = launch {
        repository.removeWanted(song, playlist).onFailure { fail("\"${song.title}\" not removed: ${errorText(it)}") }
    }

    fun addImporter(name: String, url: String, secret: String?) = fromDialog("Importer not added") {
        repository.createImporter(name, url, secret).onSuccess { finder.load() }
    }

    /** Closes the open dialog once [action] is through. An error is shown in it, or as a message if it was closed. */
    private fun fromDialog(failure: String, action: suspend () -> Result<*>) {
        val asking = dialog
        if (dialogBusy) return
        dialogBusy = true
        dialogError = null
        launch {
            val error = action().exceptionOrNull()?.let { errorText(it) }
            val isOpen = dialog === asking
            when {
                error == null -> if (isOpen) dialog = null
                isOpen -> {
                    dialogBusy = false
                    dialogError = error
                }
                else -> fail("$failure: $error")
            }
        }
    }

    fun removeImporter(importer: ImporterSummaryDto) = launch {
        repository.deleteImporter(importer.id)
            .onSuccess { finder.load() }
            .onFailure { fail("Importer not removed: ${errorText(it)}") }
    }

    /** The assistant was asked to play something. It fills in [extras] as far as it understood that. */
    fun playSpoken(query: String, extras: Bundle?) {
        launch {
            playback.awaitRestored()
            if (query.isBlank() && playback.canResume) {
                if (!playback.state.value.isPlaying) playback.togglePlayPause()
                return@launch
            }
            val request = MediaItem.RequestMetadata.Builder().setSearchQuery(query).setExtras(extras).build()
            val songs = CarLibrary(getApplication(), repository).songsFor(MediaItem.Builder().setRequestMetadata(request).build())
            when {
                songs == null -> fail("No matches")
                songs.isShuffled -> playback.playShuffled(songs.tracks, songs.source)
                else -> playback.playList(songs.tracks, songs.index, songs.source)
            }
        }
    }

    // Shared files, device scan, folders and backup

    fun importShared(uris: List<Uri>) = launch {
        outcome { repository.importSharedAudioUris(uris) }
            .onSuccess { if (it.failed == 0) show(sharedImportMessage(it)) else fail(sharedImportMessage(it)) }
            .onFailure { fail("Import failed: ${errorText(it)}") }
    }

    fun scanDevice(permissionGranted: Boolean) = scan {
        outcome { repository.scanLocalLibrary() }
            .onSuccess {
                val message = deviceScanMessage(it, permissionGranted)
                if (permissionGranted) show(message) else fail(message)
            }
            .onFailure { fail("Scan failed: ${errorText(it)}") }
    }

    fun addFolder(uri: Uri) = scan {
        runCatching {
            getApplication<Application>().contentResolver
                .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        repository.addLocalFolder(uri)
            .onSuccess { show("Added ${folderLabel(uri.toString())}: ${countOf(it, "song")}") }
            .onFailure { fail("Folder not added: ${errorText(it)}") }
    }

    fun removeFolder(uri: String) = scan {
        repository.removeLocalFolder(uri)
            .onSuccess { show("Removed ${folderLabel(uri)}") }
            .onFailure { fail("Folder not removed: ${errorText(it)}") }
    }

    private fun scan(block: suspend () -> Unit) {
        if (scanning) return
        scanning = true
        launch {
            try {
                block()
            } finally {
                localFolders = repository.prefs.localFolderUris.sorted()
                scanning = false
            }
        }
    }

    fun exportData(target: Uri) = launch {
        repository.exportLibraryData(target)
            .onSuccess { show("Exported ${entryCount(it)}") }
            .onFailure { fail("Export failed: ${errorText(it)}") }
    }

    fun importData(source: Uri) = launch {
        repository.importLibraryData(source)
            .onSuccess {
                importedSettings++
                playback.onSettingsImported()
                show("Imported ${entryCount(it)}")
            }
            .onFailure { fail("Import failed: ${errorText(it)}") }
    }

    private fun entryCount(count: Int): String = if (count == 1) "1 entry" else "$count entries"

    // Server session

    fun signIn(serverUrl: String, username: String, password: String) {
        if (authBusy) return
        authBusy = true
        signInError = null
        launch {
            repository.loginServer(serverUrl, username, password)
                .onSuccess {
                    finder.reset()
                    show("Signed in as $it")
                }
                .onFailure { signInError = SignInError(errorText(it), it.retryAfterSecs()?.let { secs -> SystemClock.elapsedRealtime() + secs * 1_000L }) }
            serverConnected = repository.isServerConnected()
            authBusy = false
        }
    }

    fun openReconnect() {
        reconnectError = null
        showReconnect = true
    }

    fun closeReconnect() {
        showReconnect = false
    }

    fun reconnect(password: String) {
        if (authBusy) return
        authBusy = true
        reconnectError = null
        launch {
            repository.reconnectServer(password)
                .onSuccess {
                    showReconnect = false
                    show("Signed in as $it")
                }
                .onFailure { reconnectError = errorText(it) }
            serverConnected = repository.isServerConnected()
            authBusy = false
        }
    }

    fun changePassword(current: String, next: String) = fromDialog("Password not changed") {
        repository.changePassword(current, next).onSuccess { keys -> show(passwordChangedText(keys)) }
    }

    fun signOut(keepDownloads: Boolean) = launch {
        playback.clearRemotePlayback()
        finder.reset()
        outcome { repository.disconnectServer(keepDownloads = keepDownloads) }
            .onSuccess { show("Signed out") }
            .onFailure { fail("Sign out failed: ${errorText(it)}") }
        serverConnected = repository.isServerConnected()
    }

    // Tag editor

    fun canEditTags(track: TrackEntity): Boolean = editTarget(track) != null

    private fun editTarget(track: TrackEntity): TagEditTarget? =
        tagEditTarget(track, serverConnected, repository.prefs.readOnlyLibraries, repository.tagWriter.isAvailable)

    fun openTagEditor(track: TrackEntity) {
        val target = editTarget(track) ?: return
        tagEditor = TagEditorState(track, target)
    }

    fun closeTagEditor() {
        tagEditor = null
    }

    fun updateTagForm(form: TagForm) {
        tagEditor = tagEditor?.copy(form = form, error = null)
    }

    fun setClearCover(clear: Boolean) {
        tagEditor = tagEditor?.let { it.copy(clearCover = clear, cover = if (clear) null else it.cover) }
    }

    fun pickCover(uri: Uri) {
        val editor = tagEditor ?: return
        launch {
            val picked = outcome { CoverImage.load(getApplication(), uri) }
            val open = stillOpen(editor) ?: return@launch
            tagEditor = picked.fold(
                { open.copy(cover = it, clearCover = false, error = null) },
                { open.copy(error = "Cover not loaded: ${errorText(it)}") },
            )
        }
    }

    fun saveTags() {
        val editor = tagEditor ?: return
        if (editor.busy) return
        val invalid = editor.form.validate()
        when {
            invalid != null -> tagEditor = editor.copy(error = invalid)
            editor.isUnchanged -> tagEditor = null
            else -> {
                val saving = editor.copy(busy = true, error = null)
                tagEditor = saving
                launch { writeTags(saving) }
            }
        }
    }

    /** The current state of [editor], or null when it was closed since. */
    private fun stillOpen(editor: TagEditorState): TagEditorState? = tagEditor?.takeIf { it.opened === editor.opened }

    private suspend fun writeTags(editor: TagEditorState) {
        val track = editor.track
        val edit = editor.form.toEdit()
        when (editor.target) {
            TagEditTarget.SERVER ->
                repository.editServerTags(track, edit, editor.cover?.base64, editor.cover?.mime, editor.clearCover)
                    .onSuccess { tagsSaved(editor) }
                    .onFailure { tagsFailed(editor, errorText(it)) }
            TagEditTarget.DEVICE -> when (val result = repository.editLocalTags(track, edit, editor.coverEdit)) {
                TagWriteResult.Done -> tagsSaved(editor)
                is TagWriteResult.Failed -> tagsFailed(editor, result.message)
                is TagWriteResult.NeedsConsent -> {
                    // Closed in the meantime means cancelled, so there is nothing left to ask for.
                    val open = stillOpen(editor) ?: return
                    if (open.consentAsked) {
                        tagsFailed(editor, "No write access to this file")
                    } else {
                        tagEditor = open.copy(consentAsked = true)
                        consentRequest = result.sender
                    }
                }
            }
        }
    }

    private fun tagsSaved(editor: TagEditorState) {
        if (stillOpen(editor) != null) tagEditor = null
        show("Saved")
    }

    private fun tagsFailed(editor: TagEditorState, message: String) {
        val open = stillOpen(editor)
        if (open != null) {
            tagEditor = open.copy(busy = false, consentAsked = false, error = "Not saved: $message")
        } else {
            fail("Tags not saved for ${editor.track.title}: $message")
        }
    }

    fun consentLaunched() {
        consentRequest = null
    }

    /** Answer to Android's own "allow this app to change the file" dialog. */
    fun onConsentResult(granted: Boolean) {
        val editor = tagEditor ?: return
        if (granted) {
            launch { writeTags(editor) }
        } else {
            tagsFailed(editor, "No write access to this file")
        }
    }

    private suspend fun <T> outcome(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
}

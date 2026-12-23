package app.onritsu.android.ui

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.onritsu.android.OnritsuApp
import app.onritsu.android.data.api.ImportM3u8ResponseDto
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.TagWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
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
) {
    val isUnchanged: Boolean
        get() = form == TagForm.from(track) && cover == null && !clearCover
}

/** Screen state and actions that must outlive rotation and leaving a screen. */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    val repository = (application as OnritsuApp).repository
    val playback = (application as OnritsuApp).playbackManager

    private val pendingMessages = Channel<String>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Everything a screen has to tell the user: results of its own actions, background work and playback errors. */
    val messages: Flow<String> = pendingMessages.receiveAsFlow()

    // Null until the first database result, so a restored scroll position is not applied to an empty list.
    val allTracks = repository.allTracks.held()
    val offlineTracks = repository.offlineTracks.held()
    val quickPlayTracks = repository.quickPlayTracks.map { mix -> mix.distinctBy { it.id } }.held()
    val favorites = repository.favoriteTracks.held()
    val mostPlayed = repository.mostPlayedTracks.held()
    val recentlyAdded = repository.recentlyAddedTracks.held()
    val neverPlayed = repository.neverPlayedTracks.held()
    val playlists = repository.playlists.held()

    val currentTrack: StateFlow<TrackEntity?> = playback.state
        .map { it.currentTrack }
        .stateIn(viewModelScope, SharingStarted.Eagerly, playback.state.value.currentTrack)
    val isPlaying: StateFlow<Boolean> = playback.state
        .map { it.isPlaying }
        .stateIn(viewModelScope, SharingStarted.Eagerly, playback.state.value.isPlaying)

    var serverConnected by mutableStateOf(repository.isServerConnected())
        private set
    var authBusy by mutableStateOf(false)
        private set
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
    var playlistPickerTrack by mutableStateOf<TrackEntity?>(null)
    var tagEditor by mutableStateOf<TagEditorState?>(null)
        private set
    var consentRequest by mutableStateOf<IntentSender?>(null)
        private set
    var m3u8Draft by mutableStateOf("")

    /** Set after an import that left entries without a matching song. */
    var m3u8Result by mutableStateOf<ImportM3u8ResponseDto?>(null)

    init {
        viewModelScope.launch {
            merge(repository.messages, playback.errors).collect { show(it) }
        }
        viewModelScope.launch {
            repository.sessionExpired.collect { expired -> if (expired) show("Session expired") }
        }
    }

    private fun <T> Flow<T>.held(): StateFlow<T?> =
        map<T, T?> { it }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun show(message: String) {
        pendingMessages.trySend(message)
    }

    /** Runs work the user started; it continues when the screen that started it is gone. */
    fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    // Tracks

    fun playNext(track: TrackEntity) {
        playback.playNext(track)
        show("Playing next: ${track.title}")
    }

    fun addToQueue(track: TrackEntity) {
        playback.enqueue(track)
        show("Added to queue: ${track.title}")
    }

    fun toggleFavorite(track: TrackEntity) = launch {
        repository.toggleFavorite(track).onFailure { show("Favorite not saved: ${errorText(it)}") }
    }

    fun removeOfflineCopy(track: TrackEntity) = launch {
        outcome { repository.removeOfflineCopy(track) }
            .onSuccess { show("Removed offline copy") }
            .onFailure { show("Offline copy not removed: ${errorText(it)}") }
    }

    fun addToPlaylist(playlist: PlaylistEntity, track: TrackEntity) = launch {
        show(playlistAddMessage(playlist.name, repository.addTrackToPlaylist(playlist, track)))
    }

    fun removeFromPlaylist(playlist: PlaylistEntity, track: TrackEntity) = launch {
        repository.removeTrackFromPlaylist(playlist, track)
            .onSuccess { show("Removed from ${playlist.name}") }
            .onFailure { show("Not removed from ${playlist.name}: ${errorText(it)}") }
    }

    fun reorderPlaylist(playlist: PlaylistEntity, tracks: List<TrackEntity>) = launch {
        repository.reorderPlaylistTracks(playlist, tracks)
            .onFailure { show("Order not saved: ${errorText(it)}") }
    }

    fun createPlaylist(name: String) = launch {
        outcome { repository.createPlaylist(name) }
            .onSuccess { created ->
                playlistCreatedMessage(created.name, serverConnected, created.source == "remote")?.let { show(it) }
            }
            .onFailure { show("Playlist not created: ${errorText(it)}") }
    }

    fun renamePlaylist(playlist: PlaylistEntity, name: String) = launch {
        repository.renamePlaylist(playlist, name)
            .onSuccess { show("Renamed playlist to $name") }
            .onFailure { show("Playlist not renamed: ${errorText(it)}") }
    }

    fun deletePlaylist(playlist: PlaylistEntity) = launch {
        repository.deletePlaylist(playlist)
            .onSuccess { show("Deleted ${playlist.name}") }
            .onFailure { show("${playlist.name} not deleted: ${errorText(it)}") }
    }

    fun importM3u8(name: String) = launch {
        repository.importM3u8(name, m3u8Draft)
            .onSuccess {
                m3u8Draft = ""
                if (it.unmatchedEntries.isNotEmpty()) m3u8Result = it else show(m3u8ImportMessage(it))
            }
            .onFailure { show("Import failed: ${errorText(it)}") }
    }

    // Shared files, device scan, folders and backup

    fun importShared(uris: List<Uri>) = launch {
        outcome { repository.importSharedAudioUris(uris) }
            .onSuccess { show(sharedImportMessage(it, uris.size)) }
            .onFailure { show("Import failed: ${errorText(it)}") }
    }

    fun scanDevice(permissionGranted: Boolean) = scan {
        outcome { repository.scanLocalLibrary() }
            .onSuccess { show(deviceScanMessage(it, permissionGranted)) }
            .onFailure { show("Scan failed: ${errorText(it)}") }
    }

    fun addFolder(uri: Uri) = scan {
        runCatching {
            getApplication<Application>().contentResolver
                .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        repository.addLocalFolder(uri)
            .onSuccess { show("Added ${folderLabel(uri.toString())}: ${countOf(it, "track")}") }
            .onFailure { show("Folder not added: ${errorText(it)}") }
    }

    fun removeFolder(uri: String) = scan {
        repository.removeLocalFolder(uri)
            .onSuccess { show("Removed ${folderLabel(uri)}") }
            .onFailure { show("Folder not removed: ${errorText(it)}") }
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
            .onFailure { show("Export failed: ${errorText(it)}") }
    }

    fun importData(source: Uri) = launch {
        repository.importLibraryData(source)
            .onSuccess {
                importedSettings++
                playback.onSettingsImported()
                show("Imported ${entryCount(it)}")
            }
            .onFailure { show("Import failed: ${errorText(it)}") }
    }

    private fun entryCount(count: Int): String = if (count == 1) "1 entry" else "$count entries"

    // Server session

    fun signIn(serverUrl: String, username: String, password: String) =
        authenticate("Sign in failed") { repository.loginServer(serverUrl, username, password) }

    fun register(serverUrl: String, inviteCode: String, username: String, password: String) =
        authenticate("Registration failed") {
            repository.registerServer(serverUrl, inviteCode, username, password)
        }

    private fun authenticate(failure: String, block: suspend () -> Result<String>) {
        if (authBusy) return
        authBusy = true
        launch {
            block()
                .onSuccess { show("Signed in as $it") }
                .onFailure { show("$failure: ${errorText(it)}") }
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

    fun disconnect(keepDownloads: Boolean) = launch {
        playback.clearRemotePlayback()
        outcome { repository.disconnectServer(keepDownloads = keepDownloads) }
            .onSuccess { show("Disconnected") }
            .onFailure { show("Disconnect failed: ${errorText(it)}") }
        serverConnected = repository.isServerConnected()
    }

    // Tag editor

    fun canEditTags(track: TrackEntity): Boolean = editTarget(track) != null

    private fun editTarget(track: TrackEntity): TagEditTarget? =
        tagEditTarget(track, serverConnected, repository.tagWriter.isAvailable)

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
        val trackId = tagEditor?.track?.id ?: return
        launch {
            val picked = outcome { CoverImage.load(getApplication(), uri) }
            val open = tagEditor?.takeIf { it.track.id == trackId } ?: return@launch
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

    private suspend fun writeTags(editor: TagEditorState) {
        val track = editor.track
        val edit = editor.form.toEdit()
        when (editor.target) {
            TagEditTarget.SERVER ->
                repository.editServerTags(track, edit, editor.cover?.base64, editor.cover?.mime, editor.clearCover)
                    .onSuccess { tagsSaved(track, edit.title) }
                    .onFailure { tagsFailed(track, errorText(it)) }
            TagEditTarget.DEVICE -> when (val result = repository.editLocalTags(track, edit)) {
                TagWriteResult.Done -> tagsSaved(track, edit.title)
                is TagWriteResult.Failed -> tagsFailed(track, result.message)
                is TagWriteResult.NeedsConsent -> {
                    // Closed in the meantime means cancelled, so there is nothing left to ask for.
                    val open = tagEditor?.takeIf { it.track.id == track.id } ?: return
                    if (open.consentAsked) {
                        tagsFailed(track, "No write access to this file")
                    } else {
                        tagEditor = open.copy(consentAsked = true)
                        consentRequest = result.sender
                    }
                }
            }
        }
    }

    private fun tagsSaved(track: TrackEntity, title: String) {
        if (tagEditor?.track?.id == track.id) tagEditor = null
        show("Saved tags for $title")
    }

    private fun tagsFailed(track: TrackEntity, message: String) {
        val open = tagEditor?.takeIf { it.track.id == track.id }
        if (open != null) {
            tagEditor = open.copy(busy = false, consentAsked = false, error = "Not saved: $message")
        } else {
            show("Tags not saved for ${track.title}: $message")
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
            tagsFailed(editor.track, "No write access to this file")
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

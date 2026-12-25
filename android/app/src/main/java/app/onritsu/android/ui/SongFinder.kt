package app.onritsu.android.ui

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.serverErrorText
import app.onritsu.android.player.PlaybackManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A song that an importer found, or a link to one. */
data class FoundSong(
    val key: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    /** Address of the cover. */
    val cover: String? = null,
    val isLink: Boolean = false,
)

data class SongImport(
    val state: State,
    val title: String,
    /** Set while the importer works on it. */
    val jobId: String? = null,
    /** The song on the server, once it is added. */
    val trackId: String? = null,
    val error: String? = null,
) {
    enum class State { ADDING, ADDED, FAILED }
}

private const val POLL_MS = 2_500L
private const val POLL_MAX_MS = 30_000L
private val LINK = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

internal fun isLink(text: String): Boolean = LINK.matches(text.trim())

internal fun ImporterJobDto.isPending(): Boolean = status == "queued" || status == "running"

/** Finds new songs with an importer of the server. Lives on while other pages are open. */
class SongFinder(
    private val repository: MusicRepository,
    private val playback: PlaybackManager,
    private val scope: CoroutineScope,
    private val show: (String) -> Unit,
    private val fail: (String) -> Unit,
) {
    /** Null until they are known. */
    var libraries by mutableStateOf<List<LibraryRecordDto>?>(null)
        private set
    var librariesError by mutableStateOf<String?>(null)
        private set
    var targetId by mutableStateOf("")
    var importers by mutableStateOf<List<ImporterSummaryDto>>(emptyList())
        private set
    var importerId by mutableStateOf("")
        private set
    var query by mutableStateOf("")
    var isSearching by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** Null until something was searched. */
    var songs by mutableStateOf<List<FoundSong>?>(null)
        private set

    /** The songs that were added here, by their key. */
    var imports by mutableStateOf<Map<String, SongImport>>(emptyMap())
        private set

    /** What else the importer works on, or could not do. */
    var others by mutableStateOf<List<ImporterJobDto>>(emptyList())
        private set

    val choices by derivedStateOf { importers.filter { it.enabled } }
    val isReady by derivedStateOf { choices.any { it.id == importerId } && libraries.orEmpty().any { it.canWrite } }
    val isAsked by derivedStateOf { isSearching || error != null || songs != null }

    /** Its page is open, where every song shows how it went. */
    var isOpen = false

    /** The jobs that were started here. */
    private val ownJobs = HashSet<String>()
    private var polling: Job? = null
    private var searching: Job? = null
    private var loading: Job? = null
    private var isShown = false

    private val isWaiting: Boolean
        get() = imports.values.any { it.state == SongImport.State.ADDING && it.jobId != null } || others.any { it.isPending() }

    /** Forgets everything of the last account. */
    fun reset() {
        loading?.cancel()
        libraries = null
        librariesError = null
        targetId = ""
        importers = emptyList()
        choose("")
    }

    /** With [quiet] nobody asked for it, so nobody hears that it failed. */
    fun load(quiet: Boolean = false) {
        loading?.cancel()
        loading = scope.launch {
            librariesError = null
            repository.fetchServerLibraries()
                .onSuccess {
                    libraries = it
                    targetId = pickUploadTarget(it, targetId)
                }
                .onFailure { librariesError = errorText(it) }
            repository.fetchImporters()
                .onSuccess { loaded ->
                    importers = loaded
                    if (choices.none { it.id == importerId }) choose(choices.firstOrNull()?.id.orEmpty()) else poll()
                }
                .onFailure { if (!quiet) fail("Importers not loaded: ${errorText(it)}") }
        }
    }

    fun choose(id: String) {
        importerId = id
        clear()
        others = emptyList()
        imports = emptyMap()
        ownJobs.clear()
        poll()
    }

    fun clear() {
        display(null)
        query = ""
    }

    private fun display(found: List<FoundSong>?) {
        searching?.cancel()
        isSearching = false
        error = null
        songs = found
    }

    fun search() {
        val text = query.trim()
        val id = importerId
        if (text.isEmpty() || id.isEmpty()) return
        if (isLink(text)) {
            val song = FoundSong(key = text, title = text, isLink = true)
            display(listOf(song))
            add(song)
            return
        }
        display(null)
        isSearching = true
        searching = scope.launch {
            repository.searchImporter(id, text)
                .onSuccess { items -> songs = items.distinctBy { it.id }.map { found(id, it) } }
                .onFailure { error = errorText(it) }
            isSearching = false
        }
    }

    private fun found(importerId: String, item: ImporterSearchItemDto) = FoundSong(
        key = item.id,
        title = item.title,
        artist = item.artist,
        album = item.album,
        durationMs = item.durationMs,
        cover = if (item.hasCover) repository.api.importerCoverUrl(importerId, item.id) else null,
    )

    /** What a tap on a song does. */
    fun open(song: FoundSong) {
        val import = imports[song.key]
        when (import?.state) {
            null, SongImport.State.FAILED -> add(song)
            SongImport.State.ADDED -> import.trackId?.let { play(it) }
            SongImport.State.ADDING -> Unit
        }
    }

    fun add(song: FoundSong) {
        val id = importerId
        if (id.isEmpty() || targetId.isEmpty() || imports[song.key]?.state == SongImport.State.ADDING) return
        imports += song.key to SongImport(SongImport.State.ADDING, song.title)
        scope.launch {
            val started = repository.triggerImporter(id, targetId, itemId = song.key.takeIf { !song.isLink }, url = song.key.takeIf { song.isLink })
            if (id != importerId) return@launch
            val jobId = started.getOrNull()
            if (jobId != null) {
                ownJobs += jobId
                imports += song.key to SongImport(SongImport.State.ADDING, song.title, jobId)
                poll(POLL_MS)
            } else {
                val reason = started.exceptionOrNull()?.let { errorText(it) } ?: serverErrorText("bad_response")
                imports += song.key to SongImport(SongImport.State.FAILED, song.title, error = reason)
            }
        }
    }

    private fun play(trackId: String) {
        scope.launch {
            // The sync after the import may have failed.
            if (repository.serverTrack(trackId) == null) repository.syncFromServer()
            val track = repository.serverTrack(trackId)
            if (track == null) fail("Song not loaded") else playback.playList(listOf(track))
        }
    }

    /** The app is on the screen again. */
    fun resume() {
        isShown = true
        if (isWaiting) poll()
    }

    fun pause() {
        isShown = false
        polling?.cancel()
    }

    /** Asks for the jobs until none is left to wait for. */
    private fun poll(firstAfterMs: Long = 0L) {
        polling?.cancel()
        val id = importerId
        if (id.isEmpty() || !isShown) return
        polling = scope.launch {
            var pauseMs = firstAfterMs
            do {
                delay(pauseMs)
                // A job that starts while the answer is on its way is not in it.
                val started = imports.values.mapNotNullTo(HashSet()) { it.jobId }
                repository.fetchImporterJobs(id)
                    .onSuccess {
                        take(it, started)
                        pauseMs = POLL_MS
                    }
                    .onFailure {
                        val status = (it as? ApiHttpException)?.statusCode
                        if (status == 401) return@launch
                        // Without the importer nothing is left to wait for.
                        if (status == 404) take(emptyList(), started)
                        pauseMs = (pauseMs * 2).coerceIn(POLL_MS, POLL_MAX_MS)
                    }
            } while (isWaiting)
        }
    }

    private fun take(jobs: List<ImporterJobDto>, started: Set<String>) {
        val byId = jobs.associateBy { it.id }
        val done = LinkedHashMap<String, SongImport>()
        for ((key, import) in imports) {
            if (import.state != SongImport.State.ADDING || import.jobId == null || import.jobId !in started) continue
            val job = byId[import.jobId]
            if (job != null && job.isPending()) continue
            val title = job?.title?.takeIf { it.isNotBlank() && isLink(import.title) } ?: import.title
            if (job?.status == "done") {
                done[key] = SongImport(SongImport.State.ADDED, title, trackId = job.trackId)
                imports += key to import.copy(title = title, jobId = null)
            } else {
                val reason = serverErrorText(job?.error?.takeIf { it.isNotBlank() } ?: "import_stopped")
                imports += key to SongImport(SongImport.State.FAILED, title, error = reason)
                if (!isOpen) fail("$title not added: $reason")
            }
        }
        val othersDone = others.any { it.isPending() && byId[it.id]?.status == "done" }
        others = jobs.filter { it.status != "done" && it.id !in ownJobs }
        if (done.isEmpty() && !othersDone) return
        val id = importerId
        scope.launch {
            // Only then the songs are in the lists of the phone.
            repository.syncFromServer()
            if (done.isEmpty() || id != importerId) return@launch
            imports += done
            show("${done.values.singleOrNull()?.title ?: countOf(done.size, "song")} added")
        }
    }
}

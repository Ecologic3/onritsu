package app.onritsu.android.ui

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.REMOTE_ID_PREFIX
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.api.ImporterSearchItemDto
import app.onritsu.android.data.api.ImporterSummaryDto
import app.onritsu.android.data.api.LibraryRecordDto
import app.onritsu.android.data.resultOf
import app.onritsu.android.data.serverErrorText
import app.onritsu.android.player.PlaybackManager
import app.onritsu.source.SourceSong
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
    /** What the phone needs to fetch it itself. */
    val source: SourceSong? = null,
)

data class SongImport(
    val state: State,
    val title: String,
    /** Set while the importer works on it. */
    val jobId: String? = null,
    /** The song on the server, or on the phone if it was fetched there, once it is added. */
    val trackId: String? = null,
    val error: String? = null,
    /** The missing song it was added for. */
    val wanted: WantedSong? = null,
) {
    enum class State { ADDING, ADDED, FAILED }
}

/** Stands among the importers for the phone itself. */
internal const val PHONE = "phone"
internal const val SPOTIFY = "spotify"
private const val POLL_MS = 2_500L
private const val POLL_MAX_MS = 30_000L
private val LINK = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

internal fun isLink(text: String): Boolean = LINK.matches(text.trim())

internal fun ImporterJobDto.isPending(): Boolean = status == "queued" || status == "running"

/** Finds new songs with an importer of the server, or on the phone itself. Lives on while other pages are open. */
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

    /** Where uploads go in the library, empty for its top. */
    var subfolder by mutableStateOf("")
    var importers by mutableStateOf<List<ImporterSummaryDto>>(emptyList())
        private set

    /** Ids and names of those that can read the export of their service. */
    var readers by mutableStateOf(readersOnPhone())
        private set
    private val onlyChoice = if (repository.phoneSource != null) PHONE else ""

    /** The importer that is asked, or [PHONE]. */
    var importerId by mutableStateOf(onlyChoice)
        private set
    var query by mutableStateOf("")

    /** The missing song that the next added one is for. */
    var wanted by mutableStateOf<WantedSong?>(null)
        private set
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

    /** What else it works on, or could not do. */
    var others by mutableStateOf<List<ImporterJobDto>>(emptyList())
        private set

    /** Ids and names. */
    val choices by derivedStateOf {
        val usable = importers.filter { it.enabled && libraries.orEmpty().any { library -> library.canWrite } }
        usable.map { it.id to it.name } + if (repository.phoneSource != null) listOf(PHONE to "This phone") else emptyList()
    }
    val isReady by derivedStateOf { choices.any { it.first == importerId } }
    val isOnPhone by derivedStateOf { importerId == PHONE }

    /** There is a place for a song. */
    val canAdd by derivedStateOf { isOnPhone || targetId.isNotEmpty() }
    val isAsked by derivedStateOf { isSearching || error != null || songs != null }

    /** Its page is open, where every song shows how it went. */
    var isOpen = false

    /** The jobs that were started here. */
    private val ownJobs = HashSet<String>()
    private var polling: Job? = null
    private var searching: Job? = null
    private var loading: Job? = null
    private var isShown = false
    private var isChosen = false

    private val isWaiting: Boolean
        get() = imports.values.any { it.state == SongImport.State.ADDING && it.jobId != null } || others.any { it.isPending() }

    /** Forgets everything of the last account. */
    fun reset() {
        loading?.cancel()
        libraries = null
        librariesError = null
        targetId = ""
        subfolder = ""
        importers = emptyList()
        readers = readersOnPhone()
        isChosen = false
        use(onlyChoice)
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
                    val first = choices.firstOrNull()?.first.orEmpty()
                    val isUnused = !isChosen && query.isEmpty() && !isAsked && imports.isEmpty()
                    if (!isReady || (isUnused && importerId != first)) use(first) else poll()
                    val able = repository.fetchReaders(loaded.filter { it.enabled }).map { it.id to it.name }
                    readers = able + readersOnPhone().filter { (_, name) -> able.none { it.second == name } }
                }
                .onFailure { if (!quiet) fail("Importers not loaded: ${errorText(it)}") }
        }
    }

    private fun readersOnPhone(): List<Pair<String, String>> =
        listOfNotNull(repository.phoneSource?.libraryName?.let { PHONE to it })

    fun choose(id: String) {
        isChosen = true
        use(id)
    }

    private fun use(id: String) {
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
        wanted = null
    }

    fun searchFor(song: WantedSong) {
        clear()
        wanted = song
        query = "${song.artist} ${song.title}"
        search()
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
            find(id, text)
                .onSuccess { found -> songs = found.distinctBy { it.key } }
                .onFailure { error = errorText(it) }
            isSearching = false
        }
    }

    private suspend fun find(id: String, text: String): Result<List<FoundSong>> {
        val phone = repository.phoneSource.takeIf { id == PHONE } ?: return repository.searchImporter(id, text).map { items -> items.map { found(id, it) } }
        return resultOf { phone.search(text) }.map { songs -> songs.map { found(it) } }
    }

    private fun found(song: SourceSong) = FoundSong(
        key = song.id,
        title = song.title,
        artist = song.artist,
        album = song.album,
        durationMs = song.durationMs,
        cover = song.cover,
        source = song,
    )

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
            // The server forgets which song it was when it restarts.
            SongImport.State.ADDED -> import.trackId?.let { play(it) } ?: fail("Song not loaded")
            SongImport.State.ADDING -> Unit
        }
    }

    fun add(song: FoundSong) {
        val id = importerId
        if (id.isEmpty() || !canAdd || imports[song.key]?.state == SongImport.State.ADDING) return
        val missing = wanted ?: imports[song.key]?.wanted
        wanted = null
        imports += song.key to SongImport(SongImport.State.ADDING, song.title, wanted = missing)
        scope.launch {
            val link = song.key.takeIf { song.isLink }
            val started = if (id == PHONE) {
                resultOf { repository.fetchOnPhone(song.source, link) }
            } else {
                repository.triggerImporter(id, targetId, itemId = song.key.takeIf { !song.isLink }, url = link)
            }
            if (id != importerId) return@launch
            val jobId = started.getOrNull()
            if (jobId != null) {
                ownJobs += jobId
                imports += song.key to SongImport(SongImport.State.ADDING, song.title, jobId, wanted = missing)
                poll(POLL_MS)
            } else {
                val reason = started.exceptionOrNull()?.let { errorText(it) } ?: serverErrorText("bad_response")
                imports += song.key to SongImport(SongImport.State.FAILED, song.title, error = reason, wanted = missing)
            }
        }
    }

    private fun play(trackId: String) {
        val isLocal = isOnPhone
        scope.launch {
            // The sync after the import may have failed.
            if (!isLocal && repository.serverTrack(trackId) == null) repository.syncFromServer()
            val track = if (isLocal) repository.findTrack(trackId) else repository.serverTrack(trackId)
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
                fetchJobs(id)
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

    private suspend fun fetchJobs(id: String): Result<List<ImporterJobDto>> =
        if (id == PHONE) Result.success(repository.phoneSource?.jobs.orEmpty()) else repository.fetchImporterJobs(id)

    private fun take(jobs: List<ImporterJobDto>, started: Set<String>) {
        val byId = jobs.associateBy { it.id }
        val done = LinkedHashMap<String, SongImport>()
        for ((key, import) in imports) {
            if (import.state != SongImport.State.ADDING || import.jobId == null || import.jobId !in started) continue
            val job = byId[import.jobId]
            if (job != null && job.isPending()) continue
            val title = job?.title?.takeIf { it.isNotBlank() && isLink(import.title) } ?: import.title
            if (job?.status == "done") {
                done[key] = SongImport(SongImport.State.ADDED, title, trackId = job.trackId, wanted = import.wanted)
                imports += key to import.copy(title = title, jobId = null)
            } else {
                val reason = serverErrorText(job?.error?.takeIf { it.isNotBlank() } ?: "import_stopped")
                imports += key to SongImport(SongImport.State.FAILED, title, error = reason, wanted = import.wanted)
                if (!isOpen) fail("$title not added: $reason")
            }
        }
        val othersDone = others.any { it.isPending() && byId[it.id]?.status == "done" }
        others = jobs.filter { it.status != "done" && it.id !in ownJobs }
        if (done.isEmpty() && !othersDone) return
        val id = importerId
        scope.launch {
            val (ofServer, ofPhone) = done.values.filter { it.wanted != null }.partition { it.wanted!!.isOnServer }
            // A song that this phone fetched is not on the server yet, where its name has to do.
            if (id != PHONE) ofServer.forEach { takeForWanted(it, it.trackId) }
            // Only then the songs are in the lists of the phone.
            if (id != PHONE) repository.syncFromServer()
            ofPhone.forEach { import -> takeForWanted(import, import.trackId?.let { if (id == PHONE) it else "$REMOTE_ID_PREFIX$it" }) }
            if (done.isEmpty() || id != importerId) return@launch
            imports += done
            show("${done.values.singleOrNull()?.title ?: countOf(done.size, "song")} added")
        }
    }

    /** Puts an added song in the place of a missing one, also when their names differ. */
    private suspend fun takeForWanted(import: SongImport, trackId: String?) {
        if (trackId == null) return
        repository.takeForWanted(import.wanted!!, trackId).onFailure { fail("${import.title} still missing: ${errorText(it)}") }
    }
}

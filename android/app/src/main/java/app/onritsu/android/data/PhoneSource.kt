package app.onritsu.android.data

import android.content.Context
import android.net.Uri
import app.onritsu.android.data.api.ImporterJobDto
import app.onritsu.android.data.local.SongStore
import app.onritsu.source.SongSource
import app.onritsu.source.SourceSong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.util.UUID

/** New songs that the phone fetches itself, in builds that bring a [SongSource]. Works like an importer of the server. */
class PhoneSource(
    private val context: Context,
    scope: CoroutineScope,
    private val source: SongSource,
    private val store: SongStore,
    /** Puts a stored file into the library and returns the id of the song. */
    private val add: suspend (Uri) -> String?,
) {
    private class Item(val jobId: String, val song: SourceSong?, val link: String?)

    private val queue = TransferQueue<Item>(
        scope = scope,
        parallelism = 2,
        keyOf = { it.jobId },
        onItemFailed = { item, error -> change(item) { it.copy(status = "error", error = error.readableMessage()) } },
        transfer = { fetch(it) },
    )
    val state: StateFlow<TransferState> = queue.state

    /** Since the start of the app, the newest first. */
    @Volatile
    var jobs: List<ImporterJobDto> = emptyList()
        private set

    /** The service whose export it can read. */
    val libraryName: String? get() = source.libraryName

    suspend fun readLibrary(open: () -> InputStream): LibraryImport = withContext(Dispatchers.IO) {
        val file = File(context.cacheDir, "export_${UUID.randomUUID()}")
        try {
            open().use { input -> file.outputStream().use { input.copyTo(it) } }
            Json.decodeFromString<LibraryImport>(source.readLibrary(context, file))
        } finally {
            file.delete()
        }
    }

    suspend fun search(query: String): List<SourceSong> = withContext(Dispatchers.IO) { source.search(context, query) }

    /** Fetches a song that was found, or the one behind a link. Returns the id of the job. */
    fun start(song: SourceSong?, link: String?): String {
        val item = Item(UUID.randomUUID().toString(), song, link)
        synchronized(this) { jobs = listOf(ImporterJobDto(item.jobId, "queued", song?.title ?: link)) + jobs }
        queue.enqueue(listOf(item))
        return item.jobId
    }

    private suspend fun fetch(item: Item) = withContext(Dispatchers.IO) {
        change(item) { it.copy(status = "running") }
        val folder = File(context.cacheDir, "fetch_${item.jobId}")
        try {
            folder.deleteRecursively()
            folder.mkdirs()
            val file = source.fetch(context, item.song, item.link, folder)
            val id = add(store.store(file))
            change(item) { it.copy(status = "done", title = file.title, trackId = id) }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Synchronized
    private fun change(item: Item, change: (ImporterJobDto) -> ImporterJobDto) {
        jobs = jobs.map { if (it.id == item.jobId) change(it) else it }
    }
}

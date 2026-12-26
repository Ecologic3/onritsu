package app.onritsu.android.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** Progress of a background download or upload batch. */
data class TransferState(
    val total: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
) {
    val isActive: Boolean
        get() = done + failed < total

    operator fun plus(other: TransferState) = TransferState(total + other.total, done + other.done, failed + other.failed)
}

/**
 * Runs transfers in [scope] with at most [parallelism] at a time. Items added while a batch is
 * running join it; the next item after that starts a new batch.
 */
class TransferQueue<T : Any>(
    private val scope: CoroutineScope,
    private val parallelism: Int,
    private val keyOf: (T) -> String,
    private val maxAttempts: Int = 3,
    private val retryDelayMs: (attempt: Int) -> Long = { attempt -> 2_000L * attempt },
    private val onBatchStart: () -> Unit = {},
    private val onItemFailed: (T, Throwable) -> Unit = { _, _ -> },
    private val onBatchDone: suspend (TransferState) -> Unit = {},
    private val transfer: suspend (T) -> Unit,
) {
    private val lock = Any()
    private val waiting = ArrayDeque<T>()
    private val keys = HashSet<String>()
    private var workers = 0
    private var batchJob: Job? = null

    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state.asStateFlow()

    fun enqueue(items: List<T>) {
        synchronized(lock) {
            val fresh = items.filter { keyOf(it) !in keys }.distinctBy(keyOf)
            if (fresh.isEmpty()) return
            if (batchJob == null) {
                batchJob = Job(scope.coroutineContext[Job])
                _state.value = TransferState()
                onBatchStart()
            }
            val batch = batchJob!!
            fresh.forEach { keys += keyOf(it) }
            waiting += fresh
            _state.update { it.copy(total = it.total + fresh.size) }
            repeat(minOf(parallelism - workers, waiting.size)) {
                workers++
                scope.launch(batch) { work(batch) }
            }
        }
    }

    /** Drops waiting items and aborts running ones. */
    fun cancel() {
        synchronized(lock) {
            waiting.clear()
            keys.clear()
            workers = 0
            batchJob?.cancel()
            batchJob = null
            _state.value = TransferState()
        }
    }

    private suspend fun work(batch: Job) {
        while (true) {
            val item = synchronized(lock) {
                if (batchJob !== batch) return
                waiting.removeFirstOrNull().also { if (it == null) workers-- }
            } ?: return
            val error = runItem(item)
            // The batch ends together with its last item, so nothing can join it after that.
            val finished = synchronized(lock) {
                if (batchJob !== batch) return
                keys -= keyOf(item)
                _state.update {
                    if (error == null) it.copy(done = it.done + 1) else it.copy(failed = it.failed + 1)
                }
                _state.value.takeIf { !it.isActive }?.also {
                    batchJob = null
                    workers = 0
                }
            }
            if (error != null) onItemFailed(item, error)
            if (finished != null) {
                // The batch job is done, so the report must not depend on it.
                scope.launch { onBatchDone(finished) }
                batch.cancel()
                return
            }
        }
    }

    private suspend fun runItem(item: T): Throwable? {
        var attempt = 1
        while (true) {
            try {
                transfer(item)
                return null
            } catch (e: Throwable) {
                coroutineContext.ensureActive()
                if (attempt >= maxAttempts || !e.isTransient()) return e
                delay(retryDelayMs(attempt))
                attempt++
            }
        }
    }
}

/** Ids of songs that are still to be transferred, so the next app start goes on with them. */
class WaitingSongs(context: Context, private val key: String) {
    private val sp = context.getSharedPreferences("onritsu_downloads", Context.MODE_PRIVATE)

    @Synchronized
    fun all(): Set<String> = sp.getStringSet(key, null)?.toSet().orEmpty()

    @Synchronized
    fun add(ids: Collection<String>) = save(all() + ids)

    @Synchronized
    fun remove(ids: Collection<String>) {
        val saved = all()
        val left = saved - ids.toSet()
        if (left.size != saved.size) save(left)
    }

    @Synchronized
    fun clear() = save(emptySet())

    private fun save(ids: Set<String>) = sp.edit().putStringSet(key, ids).apply()

    companion object {
        /** To be saved on this phone. */
        const val DOWNLOADS = "wanted"

        /** Fetched on this phone and not on the server yet. */
        const val UPLOADS = "new"
    }
}

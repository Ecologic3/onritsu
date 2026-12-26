package app.onritsu.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class TransferQueueTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val results = Collections.synchronizedList(mutableListOf<TransferState>())
    private val failures = Collections.synchronizedList(mutableListOf<String>())
    private var batchDone = CompletableDeferred<Unit>()

    @After
    fun stop() = scope.cancel()

    private fun queue(parallelism: Int = 3, transfer: suspend (String) -> Unit) = TransferQueue(
        scope = scope,
        parallelism = parallelism,
        keyOf = { it: String -> it },
        retryDelayMs = { 1L },
        onItemFailed = { item, _ -> failures += item },
        onBatchDone = {
            results += it
            batchDone.complete(Unit)
        },
        transfer = transfer,
    )

    @Test
    fun aFailureThatIsTheSameForAllEndsTheBatch() {
        val started = CopyOnWriteArrayList<String>()
        val queue = TransferQueue(
            scope = scope,
            parallelism = 1,
            keyOf = { it: String -> it },
            onItemFailed = { item, _ -> failures += item },
            endsBatch = { it is StorageFullException },
            onBatchDone = {
                results += it
                batchDone.complete(Unit)
            },
            transfer = {
                started += it
                if (it == "b") throw StorageFullException()
            },
        )
        queue.enqueue(listOf("a", "b", "c", "d"))
        awaitBatch()
        assertEquals(listOf("a", "b"), started)
        assertEquals(listOf("b", "c", "d"), failures)
        assertEquals(listOf(TransferState(total = 4, done = 1, failed = 3)), results)
        // They can be tried again.
        batchDone = CompletableDeferred()
        queue.enqueue(listOf("c", "d"))
        awaitBatch()
        assertEquals(TransferState(total = 2, done = 2), results.last())
    }

    private fun awaitBatch() = runBlocking { withTimeout(10_000L) { batchDone.await() } }

    @Test
    fun runsAFewItemsAtATimeAndCountsThem() {
        val running = AtomicInteger()
        val most = AtomicInteger()
        val queue = queue {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(5L)
            running.decrementAndGet()
        }
        queue.enqueue(List(20) { "$it" })
        awaitBatch()
        assertEquals(listOf(TransferState(total = 20, done = 20)), results)
        assertEquals(3, most.get())
        assertFalse(queue.state.value.isActive)
    }

    @Test
    fun retriesNetworkErrorsOnly() {
        // Counted while other workers add to it.
        val attempts = CopyOnWriteArrayList<String>()
        val queue = queue {
            attempts += it
            if (it == "flaky" && attempts.count { a -> a == it } < 3) throw IOException("reset")
            if (it == "down") throw IOException("reset")
            if (it == "full") throw StorageFullException()
        }
        queue.enqueue(listOf("flaky", "down", "full"))
        awaitBatch()
        assertEquals(3, attempts.count { it == "flaky" })
        assertEquals(3, attempts.count { it == "down" })
        assertEquals(1, attempts.count { it == "full" })
        assertEquals(listOf(TransferState(total = 3, done = 1, failed = 2)), results)
        assertEquals(setOf("down", "full"), failures.toSet())
    }

    @Test
    fun anItemIsNotQueuedTwice() {
        val gate = CompletableDeferred<Unit>()
        val queue = queue { gate.await() }
        queue.enqueue(listOf("a", "b", "a"))
        queue.enqueue(listOf("b", "c"))
        assertEquals(3, queue.state.value.total)
        gate.complete(Unit)
        awaitBatch()
        assertEquals(listOf(TransferState(total = 3, done = 3)), results)
    }

    @Test
    fun nothingJoinsABatchThatIsDone() = runBlocking {
        val queue = queue { }
        repeat(500) {
            queue.enqueue(listOf("$it"))
            assertEquals(1, queue.state.value.total)
            withTimeout(10_000L) { queue.state.first { state -> !state.isActive } }
        }
    }

    @Test
    fun cancelStopsEverythingAndTheNextBatchStartsFresh() {
        val stopped = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val queue = queue(parallelism = 1) {
            if (it == "next") return@queue
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                stopped.incrementAndGet()
            }
        }
        queue.enqueue(listOf("a", "b"))
        runBlocking { withTimeout(10_000L) { started.await() } }
        assertTrue(queue.state.value.isActive)
        queue.cancel()
        assertFalse(queue.state.value.isActive)
        queue.enqueue(listOf("next"))
        awaitBatch()
        assertEquals(listOf(TransferState(total = 1, done = 1)), results)
        runBlocking { withTimeout(10_000L) { while (stopped.get() == 0) delay(1L) } }
        assertEquals(1, stopped.get())
        assertEquals(emptyList<String>(), failures)
    }
}

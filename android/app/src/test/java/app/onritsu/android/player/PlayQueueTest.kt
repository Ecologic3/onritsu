package app.onritsu.android.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.random.Random

class PlayQueueTest {
    private val abcde = tracks("a", "b", "c", "d", "e")

    @Test
    fun shuffleKeepsTheCurrentTrackFirstAndEveryTrackOnce() {
        val queue = PlayQueue.of(abcde, startIndex = 2, shuffle = true, random = Random(7))
        assertEquals("c", queue.current?.track?.id)
        assertEquals(0, queue.currentIndex)
        assertEquals(listOf("a", "b", "c", "d", "e"), queue.ids.sorted())
    }

    @Test
    fun turningShuffleOffRestoresTheOrderAroundTheCurrentTrack() {
        val shuffled = PlayQueue.of(abcde, startIndex = 2, shuffle = true, random = Random(7)).withCurrent(3)
        val playing = shuffled.current
        val plain = shuffled.withShuffle(false)
        assertEquals(listOf("a", "b", "c", "d", "e"), plain.ids)
        assertEquals(playing, plain.current)
        assertEquals(emptyList<Long>(), plain.sourceOrder)
    }

    @Test
    fun playNextUnderShuffleIsReallyNext() {
        val queue = PlayQueue.of(abcde, startIndex = 1, shuffle = true, random = Random(3)).insertNext(track("x"))
        assertEquals("x", queue.entries[queue.nextIndex(wrap = false)!!].track.id)
        // Unshuffled it follows the track it was queued after.
        assertEquals(listOf("a", "b", "x", "c", "d", "e"), queue.withShuffle(false).ids)
    }

    @Test
    fun appendGoesToTheEndInBothOrders() {
        val queue = PlayQueue.of(abcde, shuffle = true, random = Random(3)).append(track("x"))
        assertEquals("x", queue.ids.last())
        assertEquals("x", queue.withShuffle(false).ids.last())
    }

    @Test
    fun theSameTrackTwiceStaysTwoSlots() {
        val queue = PlayQueue.of(tracks("a", "a", "b"), startIndex = 1)
        val left = queue.remove(0)
        assertEquals(listOf("a", "b"), left.ids)
        assertEquals(queue.current, left.current)
    }

    @Test
    fun moveFollowsTheCurrentTrack() {
        val queue = PlayQueue.of(abcde, startIndex = 2)
        assertEquals("c", queue.move(2, 4).current?.track?.id)
        assertEquals("c", queue.move(0, 4).current?.track?.id)
        assertEquals("c", queue.move(4, 0).current?.track?.id)
        assertEquals("c", queue.move(2, 0).current?.track?.id)
        assertEquals(listOf("b", "c", "d", "e", "a"), queue.move(0, 4).ids)
        assertSame(queue, queue.move(0, 9))
    }

    @Test
    fun removingTheCurrentTrackSelectsTheNextOne() {
        val queue = PlayQueue.of(abcde, startIndex = 2)
        assertEquals("d", queue.remove(2).current?.track?.id)
        assertEquals("c", queue.remove(0).current?.track?.id)
        assertEquals("c", queue.remove(4).current?.track?.id)
        assertEquals("a", queue.withCurrent(4).remove(4).current?.track?.id)
        assertNull(PlayQueue.of(tracks("a")).remove(0).current)
    }

    @Test
    fun droppingUnplayableTracksKeepsTheNearestCurrent() {
        val queue = PlayQueue.of(abcde, startIndex = 2)
        fun keep(vararg ids: String) =
            queue.retain(queue.entries.filter { it.track.id in ids }.map { it.uid }.toSet()).current?.track?.id
        assertEquals("c", keep("a", "c"))
        assertEquals("e", keep("a", "e"))
        assertEquals("b", keep("a", "b"))
        assertNull(keep())
    }

    @Test
    fun nextAndPreviousWrapOnlyWhenAsked() {
        val last = PlayQueue.of(abcde, startIndex = 4)
        assertNull(last.nextIndex(wrap = false))
        assertEquals(0, last.nextIndex(wrap = true))
        val first = PlayQueue.of(abcde)
        assertNull(first.previousIndex(wrap = false))
        assertEquals(4, first.previousIndex(wrap = true))
        assertNull(PlayQueue().nextIndex(wrap = true))
    }

    @Test
    fun restoreSkipsTracksThatAreGone() {
        val slots = listOf(track("a"), null, track("c"), track("d"))
        // Playing slot 1, which was deleted: the next one left takes over.
        val queue = PlayQueue.restore(slots, index = 1, sourceOrder = listOf(3, 1, 0, 2))
        assertEquals(listOf("a", "c", "d"), queue.ids)
        assertEquals("c", queue.current?.track?.id)
        assertEquals(listOf("d", "a", "c"), queue.withShuffle(false).ids)
    }
}

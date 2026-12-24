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

    /** What plays next until nothing is left. */
    private fun PlayQueue.playToTheEnd(): List<String> =
        generateSequence(this) { queue -> queue.nextIndex(wrap = false)?.let { queue.withCurrent(it) } }
            .map { it.current!!.track.id }.toList()

    @Test
    fun shuffleInTheMiddlePlaysOnlyWhatWasNotHeard() {
        val heard = PlayQueue.of(abcde).withCurrent(1).withCurrent(2)
        for (seed in 0..9) {
            val queue = heard.withShuffle(true, Random(seed))
            assertEquals(2, queue.currentIndex)
            assertEquals(listOf("a", "b", "c"), queue.ids.take(3))
            assertEquals(listOf("d", "e"), queue.ids.drop(3).sorted())
        }
        // Songs before the start were not heard, and Previous takes one back.
        assertEquals(0, PlayQueue.of(abcde, startIndex = 3).withShuffle(true).currentIndex)
        assertEquals(1, heard.withCurrent(1).withShuffle(true).currentIndex)
        // Off and on again does not forget it.
        assertEquals(heard.played, heard.withShuffle(true).withShuffle(false).played)
    }

    @Test
    fun jumpingUnderShuffleKeepsTheSongsInBetween() {
        val queue = PlayQueue.of(abcde, shuffle = true, random = Random(3)).withCurrent(1)
        val ids = queue.ids
        val later = queue.jumpTo(4)
        assertEquals(2, later.currentIndex)
        assertEquals(listOf(ids[4], ids[2], ids[3]), later.playToTheEnd())
        val earlier = queue.jumpTo(0)
        assertEquals(1, earlier.currentIndex)
        assertEquals(listOf(ids[1], ids[0], ids[2], ids[3], ids[4]), earlier.ids)
        assertSame(queue, queue.jumpTo(1))

        val plain = PlayQueue.of(abcde).jumpTo(3)
        assertEquals(3, plain.currentIndex)
        assertEquals(abcde.map { it.id }, plain.ids)
        assertEquals(1, plain.withShuffle(true).currentIndex)
    }

    @Test
    fun everyRoundIsShuffledAgainAndStartsWithAnotherSong() {
        val firsts = HashSet<String>()
        val orders = HashSet<List<String>>()
        for (seed in 0..49) {
            val random = Random(seed)
            val last = PlayQueue.of(abcde, shuffle = true, random = Random(1)).withCurrent(4)
            val planned = last.withNextRoundPlanned(random)
            assertEquals(last.current, planned.current)
            assertEquals(last.entries[3], planned.entries[3])
            val round = planned.newRound(reshuffle = true, random = random)
            assertEquals(0, round.currentIndex)
            assertEquals(planned.entries.first(), round.current)
            assertEquals(listOf("a", "b", "c", "d", "e"), round.playToTheEnd().sorted())
            assertEquals(listOf("a", "b", "c", "d", "e"), round.withShuffle(false).ids)
            assertEquals(emptyList<Long>(), round.played)
            firsts += round.ids.first()
            orders += round.ids
        }
        assertEquals(3, firsts.size)
        assertEquals(true, orders.size > 20)
        val plain = PlayQueue.of(abcde, startIndex = 4)
        assertSame(plain, plain.withNextRoundPlanned())
        assertEquals(plain.ids, plain.newRound(reshuffle = true).ids)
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
        val queue = PlayQueue.of(abcde, startIndex = 1, shuffle = true, random = Random(3)).insertNext(tracks("x"))
        assertEquals("x", queue.entries[queue.nextIndex(wrap = false)!!].track.id)
        // Unshuffled it follows the track it was queued after.
        assertEquals(listOf("a", "b", "x", "c", "d", "e"), queue.withShuffle(false).ids)
    }

    @Test
    fun severalSongsKeepTheirOrder() {
        val queue = PlayQueue.of(abcde, startIndex = 1)
        assertEquals(listOf("a", "b", "x", "y", "c", "d", "e"), queue.insertNext(tracks("x", "y")).ids)
        assertEquals(listOf("a", "b", "c", "d", "e", "x", "y"), queue.append(tracks("x", "y")).ids)
        val shuffled = PlayQueue.of(abcde, startIndex = 1, shuffle = true, random = Random(3)).insertNext(tracks("x", "y"))
        assertEquals(listOf("b", "x", "y"), shuffled.ids.take(3))
        assertEquals(listOf("a", "b", "x", "y", "c", "d", "e"), shuffled.withShuffle(false).ids)
    }

    @Test
    fun appendGoesToTheEndInBothOrders() {
        val queue = PlayQueue.of(abcde, shuffle = true, random = Random(3)).append(tracks("x"))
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
        assertEquals(listOf(0L), PlayQueue.restore(slots, index = 2, sourceOrder = emptyList(), played = listOf(0, 1)).played)
    }
}

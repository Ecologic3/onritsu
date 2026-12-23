package app.onritsu.android.player

import org.junit.Assert.assertEquals
import org.junit.Test

class ListenClockTest {
    private var now = 1_000L
    private val clock = ListenClock { now }

    @Test
    fun countsOnlyWhilePlaying() {
        clock.start()
        now += 5_000L
        clock.pause()
        now += 60_000L
        clock.start()
        now += 3_000L
        assertEquals(8_000L, clock.heardMs)
    }

    @Test
    fun takingStartsTheNextTrackWithoutStopping() {
        clock.start()
        now += 5_000L
        assertEquals(5_000L, clock.take())
        now += 2_000L
        assertEquals(2_000L, clock.take())
    }

    @Test
    fun startingTwiceDoesNotRestart() {
        clock.start()
        now += 4_000L
        clock.start()
        now += 1_000L
        assertEquals(5_000L, clock.heardMs)
    }
}

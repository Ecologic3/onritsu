package app.onritsu.android.player

import android.media.AudioManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class CrossfadeTest : PlayerHarness() {
    private val current: String?
        get() = playback.state.value.currentTrack?.id

    private fun realPlayer(): Player = (player as ForwardingPlayer).wrappedPlayer

    /** Plays the last seconds of the current song until the next one has come in. Returns the player that leaves. */
    private fun fadeInto(id: String): Player {
        waitFor("playback") { player?.isPlaying == true }
        val leaving = realPlayer()
        playback.seekTo(24_000L)
        waitFor("crossfade") { current == id }
        return leaving
    }

    @Test
    fun theNextSongComesInWhileTheCurrentOneFadesOut() {
        playback.setCrossfade(4)
        playback.playList(songs("a", "b", "c"))
        val leaving = fadeInto("b")
        assertNotSame(leaving, realPlayer())
        assertTrue(leaving.currentPosition in 25_500L..27_000L)

        waitFor("the middle") { player!!.currentPosition > 1_500L }
        assertTrue(leaving.isPlaying && player!!.isPlaying)
        assertTrue("in ${player!!.volume}", player!!.volume in 0.25f..0.75f)
        assertTrue("out ${leaving.volume}", leaving.volume in 0.25f..0.75f)
        assertSameOrder()

        waitFor("the end") { leaving.playbackState == Player.STATE_IDLE }
        assertEquals("b", current)
        assertEquals(1f, player!!.volume)
        assertTrue(playback.state.value.isPlaying && player!!.isPlaying)
        assertEquals(emptyList<String>(), errors)

        // The two players take turns.
        playback.seekTo(24_000L)
        waitFor("the next crossfade") { current == "c" }
        assertSame(leaving, realPlayer())
        assertSameOrder()
        waitFor("plays") { plays().size == 2 }
        assertTrue(plays().all { it.completed && !it.skipped })
    }

    @Test
    fun aSongThatFadesOutCountsToItsEnd() {
        playback.setCrossfade(12)
        playback.playList(songs("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        val startMs = SystemClock.elapsedRealtime()
        val leaving = realPlayer()
        waitFor("crossfade") { current == "b" }
        // The simulated clock is ahead of the simulated player.
        val passedMs = SystemClock.elapsedRealtime() - startMs
        val restMs = 30_000L - leaving.currentPosition
        waitFor("play") { plays().isNotEmpty() }
        val heardMs = plays().single().listenedMs
        assertTrue("$heardMs, $passedMs, $restMs", heardMs - passedMs - restMs in -500L..500L)
    }

    @Test
    fun pauseStopsBothSongsAndPlayGoesOnWithBoth() {
        playback.setCrossfade(4)
        playback.playList(songs("a", "b"))
        val leaving = fadeInto("b")
        waitFor("both") { player!!.currentPosition > 1_000L }
        playback.togglePlayPause()
        waitFor("pause") { !player!!.isPlaying && !leaving.isPlaying }
        val volume = player!!.volume
        advance(10_000L)
        assertEquals(volume, player!!.volume)

        playback.togglePlayPause()
        waitFor("both again") { player!!.isPlaying && leaving.isPlaying }
        waitFor("the end") { player!!.volume == 1f }
        assertFalse(leaving.isPlaying)
    }

    @Test
    fun nextEndsTheFadeAndAnotherQueueToo() {
        playback.setCrossfade(4)
        playback.playList(songs("a", "b", "c"))
        val leaving = fadeInto("b")
        playback.next()
        waitFor("next") { current == "c" && player!!.isPlaying }
        assertFalse(leaving.isPlaying)
        assertEquals(1f, player!!.volume)

        playback.playList(songs("d", "e"))
        val second = fadeInto("e")
        playback.playList(songs("f"))
        waitFor("another queue") { current == "f" && player!!.isPlaying }
        assertFalse(second.isPlaying)
        assertEquals(1f, player!!.volume)
        assertSameOrder()
    }

    @Test
    fun aShuffledRoundGoesOnIntoTheNextOne() {
        playback.setCrossfade(3)
        playback.playShuffled(songs("a", "b", "c", "d"))
        playback.cycleRepeat()
        waitFor("playback") { player?.isPlaying == true }
        val heard = mutableListOf(current)
        repeat(8) {
            val before = current
            playback.seekTo(25_000L)
            waitFor("song ${it + 2}") { current != before }
            heard += current
            assertSameOrder()
            waitFor("end of the fade") { player!!.volume == 1f }
        }
        assertEquals(4, heard.take(4).toSet().size)
        assertEquals(4, heard.drop(4).take(4).toSet().size)
        assertEquals(RepeatMode.ALL, playback.state.value.repeatMode)
        assertEquals(Player.REPEAT_MODE_ALL, player!!.repeatMode)
        assertTrue(player!!.shuffleModeEnabled)
    }

    @Test
    fun aSongThatRepeatsOrIsTheLastOnePlaysToItsEnd() {
        playback.setCrossfade(4)
        playOnRepeat(songs("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        val first = realPlayer()
        playback.seekTo(24_000L)
        waitFor("repeat") { player!!.currentPosition < 5_000L }
        assertEquals("a", current)
        assertSame(first, realPlayer())

        playback.cycleRepeat()
        playback.setSleepTimer(null, endOfTrack = true)
        playback.seekTo(24_000L)
        waitFor("end of the song") { !playback.state.value.isPlaying }
        assertSame(first, realPlayer())

        playback.playList(songs("c"))
        waitFor("playback") { player?.isPlaying == true }
        playback.seekTo(24_000L)
        waitFor("the end of the queue") { !playback.state.value.isPlaying }
        assertSame(first, realPlayer())
    }

    @Test
    fun onlyTheCurrentSongHoldsTheAudioFocus() {
        playback.setCrossfade(4)
        playback.playList(songs("a", "b"))
        val leaving = fadeInto("b")
        val audio = org.robolectric.Shadows.shadowOf(app.getSystemService(AudioManager::class.java))
        waitFor("focus") { audio.lastAudioFocusRequest != null }
        waitFor("both") { player!!.currentPosition > 1_000L }
        assertTrue(leaving.isPlaying && player!!.isPlaying)
        audio.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        waitFor("pause") { !player!!.isPlaying && !leaving.isPlaying }
        assertFalse(playback.state.value.isPlaying)
    }

    @Test
    fun closingThePlayerInTheMiddleLeavesNothingBehind() {
        playback.setCrossfade(4)
        playback.playList(songs("a", "b"))
        val leaving = fadeInto("b")
        playback.clearQueue()
        assertFalse(leaving.isPlaying)
        assertEquals(0, leaving.mediaItemCount)
        assertEquals(0, player?.mediaItemCount ?: 0)
        service.destroy()
        service = org.robolectric.Robolectric.buildService(OnritsuPlaybackService::class.java).create()
    }
}

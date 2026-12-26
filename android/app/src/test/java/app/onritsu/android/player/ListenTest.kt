package app.onritsu.android.player

import android.media.AudioManager
import androidx.media3.common.Player
import app.onritsu.android.data.db.PlayEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/** What is recorded as a play, and where the player goes. */
class ListenTest : PlayerHarness() {
    private fun start(vararg ids: String, startIndex: Int = 0) {
        playback.playList(songs(*ids), startIndex)
        waitFor("playback") { player?.isPlaying == true }
    }

    private fun listen() = advance(9_000L)

    private fun assertHeard(seconds: Int, play: PlayEventEntity) =
        assertTrue("${play.listenedMs}", play.listenedMs in seconds * 1_000L..seconds * 1_000L + 500L)

    private fun recorded(count: Int = 1): List<PlayEventEntity> {
        waitFor("$count plays") { plays().size >= count }
        advance(500)
        return plays().also { assertEquals(count, it.size) }
    }

    private fun current() = playback.state.value.currentTrack?.id

    @Test
    fun closingThePlayerIsAPlayThatWasNeitherCompletedNorSkipped() {
        start("a", "b")
        listen()
        playback.clearQueue()
        recorded().single().let {
            assertEquals("a", it.trackId)
            assertFalse(it.completed)
            assertFalse(it.skipped)
            assertHeard(9, it)
        }
    }

    @Test
    fun removingTheOnlySongIsAPlayAndNextIsASkip() {
        start("a")
        listen()
        playback.removeFromQueue(0)
        assertFalse(recorded().single().skipped)

        start("b", "c")
        listen()
        playback.next()
        assertTrue(recorded(2).single { it.trackId == "b" }.skipped)
    }

    @Test
    fun oneListenIsOnePlayHoweverOftenTheServiceEnds() {
        start("a", "b")
        listen()
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        restartService()
        advance(60_000)
        assertEquals(emptyList<PlayEventEntity>(), plays())

        playback.togglePlayPause()
        waitFor("playback") { player?.isPlaying == true }
        listen()
        playback.clearQueue()
        assertHeard(18, recorded().single())
    }

    @Test
    fun aPlayGoesOnInTheNextProcess() {
        start("a", "b")
        listen()
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        waitFor("saved queue") { PlaybackStore(app).readQueue() != null }
        val startedAt = PlaybackStore(app).startedAtSec
        assertTrue(PlaybackStore(app).heardMs >= 9_000L)

        val revived = PlaybackManager(app, app.repository)
        waitFor("restored queue") { revived.state.value.queue.isNotEmpty() }
        assertEquals(emptyList<PlayEventEntity>(), plays())
        revived.clearQueue()
        val play = recorded().single()
        assertHeard(9, play)
        assertEquals(startedAt, play.startedAt)
        assertEquals(0L, PlaybackStore(app).heardMs)
    }

    @Test
    fun aHeadsetGoesOnWithTheSamePlay() {
        start("a", "b")
        listen()
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        restartService()
        val controller = connectController()
        controller.play()
        waitFor("resumed playback") { player?.isPlaying == true }
        listen()
        playback.clearQueue()
        assertHeard(18, recorded().single())
        controller.release()
    }

    @Test
    fun aSongThatIsStillLoadingIsBuffering() {
        val songs = songs("a", "b")
        playback.playList(songs)
        assertTrue(playback.state.value.isPlaying)
        assertTrue(playback.state.value.isBuffering)
        playback.togglePlayPause()
        assertFalse(playback.state.value.isBuffering)
        playback.togglePlayPause()
        assertTrue(playback.state.value.isBuffering)
        waitFor("playback") { player?.isPlaying == true }
        advance(20)
        assertFalse(playback.state.value.isBuffering)
        playback.togglePlayPause()
        assertFalse(playback.state.value.isPlaying)
        assertFalse(playback.state.value.isBuffering)
        playback.playList(songs)
        playback.clearQueue()
        assertFalse(playback.state.value.isBuffering)
    }

    @Test
    fun withoutAConnectionTheSongStays() {
        val songs = songs("a", "b").map { it.copy(localUri = "http://127.0.0.1:1/${it.id}.wav") }
        runBlocking { app.repository.dao.insertTracks(songs) }
        playback.playList(songs)
        waitFor("the error") { errors.isNotEmpty() }
        assertEquals("a", current())
        waitFor("the last attempt", clockLead = 10L) { player?.playWhenReady == false }
        assertEquals(listOf("Server unreachable"), errors)
        assertEquals("a", current())
        assertFalse(playback.state.value.isPlaying)
        assertFalse(playback.state.value.isBuffering)
    }

    private fun playWithoutAServer() {
        val songs = songs("a", "b").map { it.copy(localUri = "http://127.0.0.1:1/${it.id}.wav") }
        runBlocking { app.repository.dao.insertTracks(songs) }
        playback.playList(songs)
        waitFor("the error") { errors.isNotEmpty() && player?.playbackState == Player.STATE_IDLE }
        advance(20)
    }

    @Test
    fun waitingForTheServerCanBeStopped() {
        playWithoutAServer()
        assertTrue(playback.state.value.isPlaying)
        assertTrue(playback.state.value.isBuffering)
        playback.togglePlayPause()
        assertFalse(playback.state.value.isPlaying)
        advance(60_000)
        assertFalse(player!!.playWhenReady)
        assertEquals(Player.STATE_IDLE, player!!.playbackState)
        playback.togglePlayPause()
        assertTrue(playback.state.value.isPlaying)
    }

    @Test
    fun whileAnotherAppPlaysTheServerIsNotWaitedFor() {
        playWithoutAServer()
        shadowOf(app.getSystemService(AudioManager::class.java)).setIsMusicActive(true)
        waitFor("the pause", clockLead = 10L) { !player!!.playWhenReady }
        assertFalse(playback.state.value.isPlaying)
        assertEquals(listOf("Server unreachable"), errors)
    }

    @Test
    fun nextAndPreviousStartAPausedPlayer() {
        start("a", "b", "c")
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        playback.next()
        waitFor("the next song") { current() == "b" && player?.isPlaying == true }
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        playback.seekTo(0L)
        playback.prev()
        waitFor("the song before") { current() == "a" && player?.isPlaying == true }

        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        restartService()
        playback.next()
        waitFor("the next song") { current() == "b" && player?.isPlaying == true }
    }

    @Test
    fun removingTheLastSongGoesToTheFirstOnePaused() {
        start("a", "b", "c", startIndex = 2)
        playback.removeFromQueue(2)
        assertEquals("a", current())
        advance(500)
        assertSameOrder()
        assertFalse(playback.state.value.isPlaying)
        assertFalse(player!!.playWhenReady)
        playback.togglePlayPause()
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("a", player!!.currentMediaItem?.mediaId)
    }

    @Test
    fun withRepeatAllRemovingTheLastSongPlaysOn() {
        start("a", "b", "c", "d", startIndex = 0)
        playback.cycleRepeat()
        playback.toggleShuffle()
        playback.next()
        playback.next()
        playback.next()
        val last = current()
        playback.removeFromQueue(3)
        waitFor("a new round") { player?.isPlaying == true && playback.state.value.currentIndex == 0 }
        assertSameOrder()
        assertEquals(3, playback.state.value.queue.size)
        assertFalse(playback.state.value.queue.any { it.id == last })
    }

    @Test
    fun thePlayerFollowsShuffledRoundsAndJumps() {
        start("a", "b", "c", "d", "e")
        playback.next()
        playback.next()
        playback.toggleShuffle()
        assertEquals(2, playback.state.value.currentIndex)
        assertEquals(listOf("a", "b", "c"), playback.state.value.queue.map { it.id }.take(3))
        assertSameOrder()

        val target = playback.state.value.queue[4].id
        playback.jumpToQueueIndex(4)
        assertEquals(target, current())
        assertEquals(3, playback.state.value.currentIndex)
        assertSameOrder()

        playback.cycleRepeat()
        playback.next()
        assertEquals(4, playback.state.value.currentIndex)
        assertSameOrder()
        val first = playback.state.value.queue.first().id
        playback.next()
        assertEquals(0, playback.state.value.currentIndex)
        assertEquals(first, current())
        assertSameOrder()
        waitFor("playback") { player?.isPlaying == true }
        assertNull(errors.firstOrNull())
    }
}

package app.onritsu.android.player

import android.app.Application
import android.app.Notification
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.io.File

@OptIn(UnstableApi::class)
class PlaybackServiceTest : PlayerHarness() {
    @Test
    fun playingShowsTheMediaNotificationInTheForeground() {
        // The app opens before the service exists. While it is on screen only Media3 itself posts
        // the notification, and only for a session that a controller has connected to.
        restartService { playback.onUiStarted() }
        playback.playList(songs("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        waitFor("foreground") { shadowOf(service.get()).lastForegroundNotification != null }

        val notification = shadowOf(service.get()).lastForegroundNotification
        assertEquals("Title a", notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString())
        assertNotNull(notification.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION))
        assertTrue(playback.state.value.isPlaying)
        assertEquals(1, service.get().sessions.size)
    }

    @Test
    fun swipingTheAppAwayKeepsPlayingMusicButEndsAPausedService() {
        playOnRepeat(songs("a", seconds = 240))
        waitFor("foreground") { player?.isPlaying == true && service.get().isPlaybackOngoing }
        service.get().onTaskRemoved(Intent())
        assertFalse(shadowOf(service.get()).isStoppedBySelf)
        assertTrue(player!!.isPlaying)

        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        service.get().onTaskRemoved(Intent())
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
    }

    @Test
    fun importedSoundSettingsApplyAtOnce() {
        playback.playList(songs("a"))
        waitFor("playback") { player?.isPlaying == true }
        app.repository.prefs.run {
            playbackSpeed = 1.5f
            evenVolume = false
            eqEnabled = true
            eqBandLevelsMb = listOf(300, 0, 0, 0, 0)
        }
        playback.onSettingsImported()
        val state = playback.state.value
        assertEquals(1.5f, state.speed)
        assertFalse(state.evenVolume)
        assertTrue(state.eqEnabled)
        waitFor("speed") { player?.playbackParameters?.speed == 1.5f }
        assertEquals(listOf(300, 0, 0, 0, 0), app.repository.prefs.eqBandLevelsMb)
    }

    @Test
    fun theQueueSurvivesProcessDeath() {
        playback.playShuffled(songs("a", "b", "c", "d"), PlaySource("artists", "Artists"))
        waitFor("playback") { player?.isPlaying == true }
        playback.cycleRepeat()
        playback.setSpeed(1.25f)
        playback.seekTo(12_000L)
        playback.togglePlayPause()
        advance(1_000L)
        waitFor("saved queue") { PlaybackStore(app).readQueue() != null }
        val before = playback.state.value

        val revived = PlaybackManager(app, app.repository)
        waitFor("restored queue") { revived.state.value.queue.isNotEmpty() }
        val after = revived.state.value
        assertEquals(before.queue.map { it.id }, after.queue.map { it.id })
        assertEquals(before.currentIndex, after.currentIndex)
        assertEquals(PlaySource("artists", "Artists"), after.source)
        assertTrue(after.shuffle)
        assertEquals(RepeatMode.ALL, after.repeatMode)
        assertEquals(1.25f, after.speed)
        assertFalse(after.isPlaying)
        assertTrue(revived.position.value.positionMs >= 12_000L)
        revived.toggleShuffle()
        assertEquals(listOf("a", "b", "c", "d"), revived.state.value.queue.map { it.id })
    }

    @Test
    fun aHeadsetOrTheSystemControlsResumeTheSavedQueue() {
        playOnRepeat(songs("a", "b", "c", seconds = 240), startIndex = 1)
        waitFor("playback") { player?.isPlaying == true }
        playback.togglePlayPause()
        playback.seekTo(9_000L)
        waitFor("saved queue") { PlaybackStore(app).hasQueue }
        restartService()

        val controller = connectController()
        assertEquals(0, controller.mediaItemCount)
        var resumedAt: Long? = null
        player!!.addListener(
            object : Player.Listener {
                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (!timeline.isEmpty && resumedAt == null) resumedAt = player!!.currentPosition
                }
            },
        )
        controller.play()
        waitFor("resumed playback") { player?.isPlaying == true }
        assertEquals("b", player!!.currentMediaItem?.mediaId)
        assertEquals(3, player!!.mediaItemCount)
        assertEquals(9_000L, resumedAt)
        assertTrue(playback.state.value.isPlaying)
        controller.release()
    }

    @Test
    fun aHeadsetButtonStartsTheServiceOnlyWithSomethingToResume() {
        val play = Intent(Intent.ACTION_MEDIA_BUTTON)
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        PlaybackButtonReceiver().onReceive(app, play)
        assertNull(shadowOf(app as Application).nextStartedService)

        PlaybackStore(app).hasQueue = true
        PlaybackButtonReceiver().onReceive(app, play)
        assertEquals(
            OnritsuPlaybackService::class.java.name,
            shadowOf(app as Application).nextStartedService.component?.className,
        )
    }

    @Test
    fun otherAppsControlPlaybackButNotTheQueue() {
        playback.playList(songs("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        val controller = connectController()
        controller.setMediaItem(MediaItem.fromUri("https://example.com/other.mp3"))
        controller.clearMediaItems()
        controller.seekToNextMediaItem()
        waitFor("next track") { playback.state.value.currentTrack?.id == "b" }
        assertEquals(2, player!!.mediaItemCount)
        controller.pause()
        waitFor("pause") { !playback.state.value.isPlaying }
        controller.release()
    }

    @Test
    fun playerOrderFollowsTheVisibleQueue() {
        playback.playList(songs("a", "b", "c", "d", "e"), startIndex = 2)
        waitFor("playback") { player?.isPlaying == true }

        playback.toggleShuffle()
        assertSameOrder()
        assertEquals("c", player!!.currentMediaItem?.mediaId)

        playback.playNext(songs("x"))
        assertSameOrder()
        assertEquals("x", player!!.getMediaItemAt(player!!.nextMediaItemIndex).mediaId)

        playback.moveQueueItem(0, 3)
        playback.enqueue(songs("y"))
        playback.removeFromQueue(1)
        assertSameOrder()

        playback.toggleShuffle()
        assertSameOrder()
        assertEquals("c", player!!.currentMediaItem?.mediaId)
        assertTrue(player!!.isPlaying)
    }

    @Test
    fun removingTheCurrentTrackMovesOnToTheNext() {
        playback.onUiStarted()
        playback.playList(songs("a", "b").map { it.copy(offlinePath = File(app.cacheDir, "${it.id}.wav").path) })
        waitFor("playback") { player?.isPlaying == true }
        playback.removeFromQueue(0)
        assertEquals("b", playback.state.value.currentTrack?.id)
        assertEquals("b", player!!.currentMediaItem?.mediaId)
        waitFor("lyrics") { !playback.state.value.lyricsLoading }

        File(app.cacheDir, "b.lrc").writeText("[00:01.00]Line")
        playback.reloadLyrics()
        assertTrue(playback.state.value.lyricsLoading)
        playback.removeFromQueue(0)
        assertNull(playback.state.value.currentTrack)
        assertFalse(playback.state.value.lyricsLoading)
        assertFalse(playback.state.value.isPlaying)
        advance(1_000L)
        assertNull(playback.state.value.lyrics)
    }

    @Test
    fun aBrokenTrackIsSkippedWithOneMessage() {
        val songs = songs("a", "broken", "c")
        File(app.cacheDir, "broken.wav").writeText("not audio")
        playback.playList(songs, startIndex = 1)
        waitFor("skip") { playback.state.value.currentTrack?.id == "c" && player?.isPlaying == true }
        assertEquals(listOf("This song cannot be played"), errors)
    }

    @Test
    fun onlyBrokenTracksStopAndPlayWorksOnceTheyAreBack() {
        val songs = songs("a", "b", "c")
        songs.forEach { File(app.cacheDir, "${it.id}.wav").writeText("not audio") }
        playback.playList(songs)
        waitFor("stop") { errors.isNotEmpty() && !playback.state.value.isPlaying }
        advance(60_000L)
        assertEquals(1, errors.size)
        assertFalse(playback.state.value.isPlaying)

        songs("a", "b", "c")
        playback.togglePlayPause()
        waitFor("playback") { player?.isPlaying == true }
    }

    @Test
    fun playStartsOverAfterTheQueueEnded() {
        playback.playList(songs("a", "b", seconds = 1))
        waitFor("last track") { playback.state.value.currentTrack?.id == "b" }
        waitFor("end") { !playback.state.value.isPlaying }
        assertEquals("a", playback.state.value.currentTrack?.id)
        assertFalse(player!!.playWhenReady)
        playback.togglePlayPause()
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("a", player!!.currentMediaItem?.mediaId)
    }

    @Test
    fun endOfTrackSleepAlsoStopsRepeatOne() {
        playback.playList(songs("a", "b", seconds = 2))
        playback.cycleRepeat()
        playback.cycleRepeat()
        assertEquals(RepeatMode.ONE, playback.state.value.repeatMode)
        playback.setSleepTimer(null, endOfTrack = true)
        waitFor("playback") { player?.isPlaying == true }
        waitFor("sleep") { !playback.state.value.isPlaying }
        assertFalse(playback.state.value.sleepEndOfTrack)
        advance(5_000L)
        assertFalse(player!!.isPlaying)
        assertEquals("a", playback.state.value.currentTrack?.id)
    }

    @Test
    fun repeatOnePlaysCountAsCompleted() {
        // The simulated speaker swallows audio faster than real time. On a slow machine the song
        // would end before the clock has counted it as heard.
        playOnRepeat(songs("a", seconds = 240))
        waitFor("a counted play", clockLead = 10L) { plays().isNotEmpty() }
        val play = plays().first()
        assertTrue(play.completed)
        assertFalse(play.skipped)
    }

    @Test
    fun equalizerIsUnknownUntilAPlayerWasAttached() {
        app.repository.prefs.eqBandLevelsMb = listOf(300, 100)
        val fresh = PlaybackManager(app, app.repository)
        assertNull(fresh.state.value.eqAvailable)
        assertEquals(listOf(300, 100), app.repository.prefs.eqBandLevelsMb)
    }

    @Test
    fun aHugeLibraryIsNotMirroredToThePlatformSession() {
        val uri = Uri.fromFile(wav("huge", 30)).toString()
        playback.playList((0 until 5_000).map { track("t$it", uri, 30_000L) }, startIndex = 4_000)
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("t4000", player!!.currentMediaItem?.mediaId)
        assertNull(android.media.session.MediaController(app, service.get().sessions.single().platformToken).queue)
    }
}

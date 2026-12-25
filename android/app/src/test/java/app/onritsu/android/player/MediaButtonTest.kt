package app.onritsu.android.player

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import app.onritsu.android.OnritsuApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.io.File

/** Headset buttons and notification buttons that reach a service without a loaded player. */
@OptIn(UnstableApi::class)
class MediaButtonTest : PlayerHarness() {
    private val shown: Notification?
        get() = app.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID }?.notification

    private fun press(keyCode: Int) {
        val button = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(app, OnritsuPlaybackService::class.java)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            service.get().onStartCommand(Intent(button).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, keyCode)), 0, 1)
        }
    }

    private val isOngoing: Boolean
        get() = shown!!.flags and Notification.FLAG_ONGOING_EVENT != 0

    /** Everything a killed process forgets. The new one is still reading the queue when this returns. */
    private fun restartProcess() = restartService {
        playback = PlaybackManager(app, app.repository)
        OnritsuApp::class.java.getDeclaredField("playbackManager").apply { isAccessible = true }.set(app, playback)
    }

    /** Leaves a paused queue behind and a process that has not read it yet. */
    private fun pauseAndRestart() {
        playOnRepeat(songs("a", "b"), startIndex = 1)
        waitFor("playback") { player?.isPlaying == true }
        playback.togglePlayPause()
        waitFor("the saved queue") { PlaybackStore(app).hasQueue }
        restartProcess()
    }

    @Test
    fun aDoublePressWithTheAppClosedPlaysTheSavedQueue() {
        pauseAndRestart()
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        advance(1)
        // What Android waits for after startForegroundService.
        assertNotNull(shadowOf(service.get()).lastForegroundNotification)
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("b", player!!.currentMediaItem?.mediaId)
        advance(1_000)
        assertTrue(player!!.isPlaying)
    }

    @Test
    fun aDoublePressPlaysAlsoWhenTheQueueIsLoadedBetweenThePresses() {
        pauseAndRestart()
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        // The clock stands still meanwhile.
        while (player?.playWhenReady != true) advance(0)
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        advance(1_000)
        waitFor("playback") { player!!.isPlaying }
        assertEquals("b", player!!.currentMediaItem?.mediaId)
    }

    @Test
    fun aSinglePressPlaysAndTheNextOnePauses() {
        pauseAndRestart()
        press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        waitFor("playback") { player?.isPlaying == true }
        advance(1_000)
        press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        waitFor("pause") { !playback.state.value.isPlaying }
        assertEquals("b", player!!.currentMediaItem?.mediaId)
    }

    @Test
    fun aClosedPlayerIgnoresTheButtons() {
        pauseAndRestart()
        waitFor("the restored queue") { playback.state.value.currentTrack != null }
        playback.clearQueue()
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        press(KeyEvent.KEYCODE_HEADSETHOOK)
        advance(20_000)
        assertNull(shown)
        assertNull(playback.state.value.currentTrack)
        assertFalse(player?.playWhenReady == true)
    }

    @Test
    fun pausingAPausedPlayerKeepsTheButtonsOfTheNotification() {
        playOnRepeat(songs("a", "b"))
        waitFor("the notification") { player?.isPlaying == true && shown?.actions?.size == 4 }
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        // Media3 leaves the foreground after ten minutes.
        advance(11 * 60_000L)
        assertEquals(4, shown!!.actions.size)

        press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        val controller = connectController()
        controller.pause()
        advance(1_000)
        assertEquals(4, shown!!.actions.size)
        controller.play()
        waitFor("playback") { player?.isPlaying == true }
        controller.release()
    }

    @Test
    fun closeWorksInANotificationThatOutlivedItsProcess() {
        playOnRepeat(songs("a", "b"))
        waitFor("the notification") { player?.isPlaying == true && shown?.actions?.size == 4 }
        playback.togglePlayPause()
        waitFor("the saved queue") { PlaybackStore(app).hasQueue }
        val close = shadowOf(shown!!.actions.last().actionIntent).savedIntent
        restartProcess()
        assertNull(player)

        service.get().onStartCommand(close, 0, 1)
        waitFor("the end") { shadowOf(service.get()).isStoppedBySelf }
        advance(1_000)
        assertNull(playback.state.value.currentTrack)
        assertFalse(PlaybackStore(app).hasQueue)
        assertNull(shown)
    }

    @Test
    fun otherAppsCannotCloseThePlayer() {
        playOnRepeat(songs("a", "b"))
        waitFor("the notification") { player?.isPlaying == true && shown?.actions?.size == 4 }
        waitFor("the saved queue") { PlaybackStore(app).hasQueue }
        val button = shown!!.actions.last().actionIntent
        assertTrue(button.isImmutable)
        val close = shadowOf(button).savedIntent

        val name = close.action!!
        val forged = listOf(
            Intent(close).replaceExtras(Bundle.EMPTY),
            Intent(close).replaceExtras(Bundle().apply { close.extras!!.keySet().forEach { putString(it, "guess") } }),
            // What Media3 puts into notifications.
            Intent("androidx.media3.session.CUSTOM_NOTIFICATION_ACTION")
                .setClass(app, OnritsuPlaybackService::class.java)
                .putExtra("androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION", name)
                .putExtra("androidx.media3.session.EXTRAS_KEY_CUSTOM_NOTIFICATION_ACTION_EXTRAS", Bundle.EMPTY),
        )
        forged.forEach { service.get().onStartCommand(it, 0, 1) }
        advance(1_000)
        assertTrue(player!!.isPlaying)

        restartProcess()
        forged.forEach { service.get().onStartCommand(it, 0, 1) }
        waitFor("the restored queue") { playback.state.value.currentTrack != null }
        advance(1_000)
        assertEquals(listOf("a", "b"), playback.state.value.queue.map { it.id })
        assertTrue(PlaybackStore(app).hasQueue)

        service.get().onStartCommand(close, 0, 1)
        waitFor("the end") { playback.state.value.currentTrack == null }
        assertFalse(PlaybackStore(app).hasQueue)
    }

    @Test
    fun aLostQueueFileIsNotOfferedAgain() {
        playOnRepeat(songs("a", "b"))
        waitFor("the saved queue") { PlaybackStore(app).hasQueue }
        playback.togglePlayPause()
        advance(1_000)
        File(app.filesDir, "playback_queue.json").writeText("{")
        restartProcess()
        waitFor("the end of the search") { !PlaybackStore(app).hasQueue }
        assertFalse(playback.canResume)
    }

    @Test
    fun playInANotificationWithoutAQueueEndsTheService() {
        press(KeyEvent.KEYCODE_MEDIA_PLAY)
        // Robolectric keeps the number after the service has left the foreground.
        assertEquals(
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            shadowOf(service.get()).lastForegroundNotificationId,
        )
        advance(20_000)
        assertNull(shown)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
    }

    @Test
    fun theNotificationCannotBeSwipedAwayWhilePlayingOrPaused() {
        val cover = File(app.cacheDir, "cover.png")
        cover.outputStream().use {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        val songs = songs("a", "b").map { it.copy(coverPath = cover.path) }
        runBlocking { app.repository.dao.insertTracks(songs) }
        playOnRepeat(songs)
        waitFor("the notification") { player?.isPlaying == true && shown?.actions?.size == 4 }
        assertTrue(isOngoing)
        // Arrives in a later update.
        waitFor("the cover") { shown?.getLargeIcon() != null }
        assertTrue(isOngoing)

        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        advance(1_000)
        assertTrue(isOngoing)
        // Media3 leaves the foreground after ten minutes.
        advance(11 * 60_000L)
        assertTrue(isOngoing)
        playback.next()
        waitFor("the next song") { shown?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Title b" }
        assertTrue(isOngoing)

        playback.clearQueue()
        advance(1_000)
        assertNull(shown)
    }

    @Test
    fun theNotificationEndsWithTheService() {
        playOnRepeat(songs("a", "b"))
        waitFor("the notification") { player?.isPlaying == true && shown?.actions?.size == 4 }
        playback.togglePlayPause()
        advance(11 * 60_000L)
        assertNotNull(shown)
        restartService { assertNull(shown) }
        advance(1_000)
        assertNull(shown)
    }

    @Test
    fun aNotificationOfAKilledProcessGoesWithTheNextService() {
        restartService {
            val leftover = Notification.Builder(app, DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID).build()
            app.getSystemService(NotificationManager::class.java)
                .notify(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, leftover)
            assertNotNull(shown)
        }
        assertNull(shown)
    }
}

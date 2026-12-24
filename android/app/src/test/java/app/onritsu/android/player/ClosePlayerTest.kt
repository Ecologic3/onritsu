package app.onritsu.android.player

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import app.onritsu.android.widget.WidgetState
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.util.Collections

/** Once closed, nothing may bring the player back before something is played again. */
@OptIn(UnstableApi::class)
class ClosePlayerTest : PlayerHarness() {
    private val shown: Notification?
        get() = app.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID }?.notification

    private fun send(intent: PendingIntent) {
        service.get().onStartCommand(shadowOf(intent).savedIntent, 0, 1)
        advance(500)
    }

    private fun pressPlayOnAHeadset() {
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        PlaybackButtonReceiver().onReceive(app, Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, key))
    }

    private fun startMusic(vararg ids: String = arrayOf("a", "b")) {
        playback.playList(songs(*ids), source = PlaySource("all", "All songs"))
        waitFor("the notification") { player?.isPlaying == true && shown != null }
        waitFor("the saved queue") { PlaybackStore(app).hasQueue }
    }

    private fun assertClosed() {
        assertNull(playback.state.value.currentTrack)
        assertNull(playback.state.value.source)
        assertFalse(playback.state.value.isPlaying)
        assertEquals(0, player?.mediaItemCount)
        assertNull(shown)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertEquals(WidgetState(null, null, isPlaying = false), widget())
    }

    @Test
    fun closingForgetsTheQueueAtOnce() {
        startMusic()
        playback.setSleepTimer(30)
        playback.clearQueue()
        assertFalse(PlaybackStore(app).hasQueue)
        assertNull(PlaybackStore(app).readQueue())
        assertNull(playback.state.value.sleepPresetMins)
        assertEquals(0, playback.state.value.sleepRemainingSec)

        // A headset button that arrives before the service is gone, and one after it.
        val controller = connectController()
        controller.play()
        advance(1_000)
        assertFalse(player!!.playWhenReady)
        controller.release()
        while (shadowOf(app as Application).nextStartedService != null) Unit
        pressPlayOnAHeadset()
        assertNull(shadowOf(app as Application).nextStartedService)
        assertClosed()

        // Nor does it come back with time, or with the next process.
        advance(20 * 60_000L)
        assertClosed()
        val revived = PlaybackManager(app, app.repository)
        advance(1_000)
        assertNull(revived.state.value.currentTrack)

        startMusic("c")
        assertEquals("c", player!!.currentMediaItem?.mediaId)
    }

    @Test
    fun closingWhileASongIsStillLoadingStartsNothing() {
        playback.playList(songs("a", "b"))
        playback.clearQueue()
        advance(20_000)
        assertNull(playback.state.value.currentTrack)
        assertFalse(playback.state.value.isPlaying)
        assertFalse(PlaybackStore(app).hasQueue)
        assertNull(shown)

        // Songs that were still being added go with the player.
        startMusic()
        playback.enqueue(songs(*Array(150) { "more$it" }, seconds = 1))
        playback.clearQueue()
        advance(20_000)
        assertClosed()
    }

    @Test
    fun theNotificationHasACloseButtonBehindTheOthers() {
        startMusic()
        playback.next()
        waitFor("the last song") { playback.state.value.currentTrack?.id == "b" && shown?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Title b" }
        val labels = shown!!.actions.map { it.title.toString() }
        assertEquals(4, labels.size)
        assertEquals("Close player", labels.last())
        assertEquals(listOf(0, 1, 2), shown!!.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS)?.toList())

        send(shown!!.actions.last().actionIntent)
        assertClosed()
    }

    @Test
    fun aNotificationThatWasSwipedAwayStaysAway() {
        startMusic()
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        playback.seekTo(9_000L)
        advance(500)
        send(shown!!.deleteIntent)
        assertNull(shown)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)

        // The queue is still there, but no change of it shows the notification again.
        val current = playback.state.value.currentTrack!!.id
        assertEquals(9_000L, playback.position.value.positionMs)
        assertEquals(listOf("a", "b"), playback.state.value.queue.map { it.id })
        playback.moveQueueItem(1, 0)
        playback.enqueue(songs("c"))
        while (playback.state.value.repeatMode != RepeatMode.ONE) playback.cycleRepeat()
        playback.setSpeed(1.5f)
        playback.seekTo(12_000L)
        advance(20 * 60_000L)
        assertNull(shown)

        playback.togglePlayPause()
        waitFor("the notification") { player?.isPlaying == true && shown != null }
        assertEquals(current, player!!.currentMediaItem?.mediaId)
        assertSameOrder()
    }

    /** The system only sends a stop when its media controls are hidden. */
    @Test
    fun hiddenMediaControlsStayAway() {
        startMusic()
        while (playback.state.value.repeatMode != RepeatMode.ONE) playback.cycleRepeat()
        val controller = connectController()
        controller.stop()
        waitFor("stop") { shown == null }
        controller.release()
        advance(20 * 60_000L)
        assertNull(shown)
        assertFalse(playback.state.value.isPlaying)
        assertEquals("a", playback.state.value.currentTrack?.id)
        // A headset may go on with the saved queue.
        while (shadowOf(app as Application).nextStartedService != null) Unit
        pressPlayOnAHeadset()
        assertEquals(OnritsuPlaybackService::class.java.name, shadowOf(app as Application).nextStartedService.component?.className)
    }

    @Test
    fun theServerHearsThatNothingIsPlaying() {
        val reports = Collections.synchronizedList(mutableListOf<JSONObject>())
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/now-playing") reports += JSONObject(request.body.readUtf8())
                return MockResponse().setResponseCode(204)
            }
        }
        server.start()
        app.repository.prefs.serverUrl = server.url("/").toString()
        app.repository.prefs.bearerToken = "token"

        playback.playList(songs("a").map { it.copy(remoteId = "r1") })
        waitFor("a playing report") { reports.lastOrNull()?.getBoolean("playing") == true }
        assertEquals("r1", reports.last().getString("track_id"))
        playback.clearQueue()
        waitFor("an empty report") { reports.last().isNull("track_id") }
        assertFalse(reports.last().getBoolean("playing"))
        server.shutdown()
    }
}

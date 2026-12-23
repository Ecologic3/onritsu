package app.onritsu.android.player

import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.action.ActionCallback
import app.onritsu.android.widget.NextAction
import app.onritsu.android.widget.PlayPauseAction
import app.onritsu.android.widget.WidgetState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WidgetActionTest : PlayerHarness() {
    private val nothing: ActionParameters = actionParametersOf()

    @Test
    fun buttonsWorkFromGlancesBackgroundThread() {
        songs("a", "b")
        // Nothing queued yet: Play starts the library.
        tap(PlayPauseAction())
        waitFor("playback") { player?.isPlaying == true }
        val first = playback.state.value.currentTrack
        assertEquals(WidgetState(first?.title, first?.artist, isPlaying = true), WidgetState.of(playback.state.value))

        tap(NextAction())
        waitFor("next track") { playback.state.value.currentIndex == 1 }
        tap(PlayPauseAction())
        waitFor("pause") { !playback.state.value.isPlaying }
        assertFalse(player!!.playWhenReady)
    }

    @Test
    fun playWorksAfterTheServiceWasStopped() {
        playback.playList(songs("a", "b"), startIndex = 1)
        waitFor("playback") { player?.isPlaying == true }
        restartService()
        assertFalse(playback.state.value.isPlaying)
        tap(PlayPauseAction())
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("b", player!!.currentMediaItem?.mediaId)
    }

    private fun tap(action: ActionCallback) {
        scope.launch(Dispatchers.Default) { action.onAction(app, object : GlanceId {}, nothing) }
    }
}

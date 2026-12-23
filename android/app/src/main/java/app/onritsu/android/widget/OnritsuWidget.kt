package app.onritsu.android.widget

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import app.onritsu.android.MainActivity
import app.onritsu.android.OnritsuApp
import app.onritsu.android.R
import app.onritsu.android.player.PlaybackManager
import app.onritsu.android.player.PlaybackUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Everything the widget shows. It is redrawn only when this changes. */
data class WidgetState(val title: String?, val artist: String?, val isPlaying: Boolean) {
    companion object {
        fun of(state: PlaybackUiState): WidgetState =
            WidgetState(state.currentTrack?.title, state.currentTrack?.artist, state.isPlaying)
    }
}

class OnritsuWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val playback = (context.applicationContext as OnritsuApp).playbackManager
        // After a process restart the queue comes back from disk first.
        playback.awaitRestored()
        val initial = WidgetState.of(playback.state.value)
        val states = playback.state.map { WidgetState.of(it) }.distinctUntilChanged()

        provideContent {
            val state by states.collectAsState(initial)
            Content(context, state)
        }
    }

    @Composable
    private fun Content(context: Context, state: WidgetState) {
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(Color(0xFF141821))
                .padding(start = 14.dp, end = 4.dp)
                .clickable(actionStartActivity<MainActivity>()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = state.title ?: context.getString(R.string.app_name),
                    maxLines = 1,
                    style = TextStyle(
                        color = ColorProvider(Color(0xFFF2F4F8)),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                state.artist?.let {
                    Text(
                        text = it,
                        maxLines = 1,
                        style = TextStyle(
                            color = ColorProvider(Color(0xFF98A2B3)),
                            fontSize = 12.sp,
                        ),
                    )
                }
            }

            WidgetButton(
                icon = R.drawable.ic_widget_previous,
                label = context.getString(R.string.widget_previous),
                tint = Color(0xFFF2F4F8),
                action = actionRunCallback<PrevAction>(),
            )
            WidgetButton(
                icon = if (state.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                label = context.getString(if (state.isPlaying) R.string.widget_pause else R.string.widget_play),
                tint = Color(0xFF4CC9F0),
                action = actionRunCallback<PlayPauseAction>(),
            )
            WidgetButton(
                icon = R.drawable.ic_widget_next,
                label = context.getString(R.string.widget_next),
                tint = Color(0xFFF2F4F8),
                action = actionRunCallback<NextAction>(),
            )
        }
    }

    @Composable
    private fun WidgetButton(@DrawableRes icon: Int, label: String, tint: Color, action: Action) {
        Box(
            modifier = GlanceModifier.size(44.dp).clickable(action),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                provider = ImageProvider(icon),
                contentDescription = label,
                modifier = GlanceModifier.size(26.dp),
                colorFilter = ColorFilter.tint(ColorProvider(tint)),
            )
        }
    }
}

class OnritsuWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuWidget()
}

/** Glance runs actions on a background thread, the player only accepts the main thread. */
private suspend fun withPlayback(context: Context, action: suspend PlaybackManager.(OnritsuApp) -> Unit) {
    val app = context.applicationContext as OnritsuApp
    withContext(Dispatchers.Main.immediate) {
        app.playbackManager.awaitRestored()
        app.playbackManager.action(app)
    }
}

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        withPlayback(context) { app ->
            if (state.value.queue.isEmpty()) {
                playList(app.repository.dao.getTracksBySource("local") + app.repository.dao.getTracksBySource("remote"))
            } else {
                togglePlayPause()
            }
        }
}

class NextAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        withPlayback(context) { next() }
}

class PrevAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        withPlayback(context) { prev() }
}

object OnritsuWidgetUpdater {
    suspend fun refresh(context: Context) {
        runCatching { OnritsuWidget().updateAll(context.applicationContext) }
    }
}

package app.onritsu.android.widget

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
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
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import app.onritsu.android.MainActivity
import app.onritsu.android.OnritsuApp

class OnritsuWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext as OnritsuApp
        val st = app.playbackManager.state.value
        val title = st.currentTrack?.title ?: "Onritsu"
        val artist = st.currentTrack?.artist ?: "Tap to open music"
        val playing = st.isPlaying

        provideContent {
            Row(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .background(Color(0xFF141821))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .clickable(actionStartActivity<MainActivity>()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = GlanceModifier.defaultWeight()) {
                    Text(
                        text = title,
                        maxLines = 1,
                        style = TextStyle(
                            color = ColorProvider(Color(0xFFF2F4F8)),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Text(
                        text = artist,
                        maxLines = 1,
                        style = TextStyle(
                            color = ColorProvider(Color(0xFF98A2B3)),
                            fontSize = 12.sp,
                        ),
                    )
                }

                Spacer(GlanceModifier.width(8.dp))

                Text(
                    text = "⏮",
                    modifier = GlanceModifier
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .clickable(actionRunCallback<PrevAction>()),
                    style = TextStyle(color = ColorProvider(Color(0xFFF2F4F8)), fontSize = 18.sp),
                )
                Text(
                    text = if (playing) "⏸" else "▶",
                    modifier = GlanceModifier
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .clickable(actionRunCallback<PlayPauseAction>()),
                    style = TextStyle(color = ColorProvider(Color(0xFF4CC9F0)), fontSize = 20.sp),
                )
                Text(
                    text = "⏭",
                    modifier = GlanceModifier
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .clickable(actionRunCallback<NextAction>()),
                    style = TextStyle(color = ColorProvider(Color(0xFFF2F4F8)), fontSize = 18.sp),
                )
            }
        }
    }
}

class OnritsuWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuWidget()
}

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val app = context.applicationContext as OnritsuApp
        if (app.playbackManager.state.value.queue.isEmpty()) {
            val all = app.repository.dao.getTracksBySource("local") + app.repository.dao.getTracksBySource("remote")
            if (all.isNotEmpty()) {
                app.playbackManager.playList(all, 0)
            }
        } else {
            app.playbackManager.togglePlayPause()
        }
        OnritsuWidgetUpdater.refresh(context)
    }
}

class NextAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        (context.applicationContext as OnritsuApp).playbackManager.next()
        OnritsuWidgetUpdater.refresh(context)
    }
}

class PrevAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        (context.applicationContext as OnritsuApp).playbackManager.prev()
        OnritsuWidgetUpdater.refresh(context)
    }
}

object OnritsuWidgetUpdater {
    suspend fun refresh(context: Context) {
        runCatching { OnritsuWidget().updateAll(context.applicationContext) }
    }
}

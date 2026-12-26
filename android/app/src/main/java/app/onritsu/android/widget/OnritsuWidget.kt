package app.onritsu.android.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import app.onritsu.android.MainActivity
import app.onritsu.android.OnritsuApp
import app.onritsu.android.R
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.player.PlaySource
import app.onritsu.android.player.PlaybackManager
import app.onritsu.android.player.PlaybackUiState
import app.onritsu.android.ui.Page
import app.onritsu.android.ui.defaultSort
import app.onritsu.android.ui.loadSmallCover
import app.onritsu.android.ui.shownSongs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Everything the widgets show. They are redrawn only when this changes. */
data class WidgetState(val title: String?, val artist: String?, val isPlaying: Boolean, val cover: Any? = null) {
    companion object {
        fun of(states: Flow<PlaybackUiState>, repository: MusicRepository): Flow<WidgetState> = states
            .map { it.currentTrack to it.isPlaying }
            .distinctUntilChanged()
            .map { (track, isPlaying) ->
                WidgetState(track?.title, track?.artist, isPlaying, track?.let { repository.resolveCoverModel(it) })
            }
            .distinctUntilChanged()
    }
}

/** Title over artist and the controls, 3x1. */
class OnritsuWidget : PlayerWidget(hasCover = false)

/** The same with the cover in front, 4x1. */
class OnritsuCoverWidget : PlayerWidget(hasCover = true)

/** The class that widgets on home screens refer to. Under another name they would disappear. */
class OnritsuWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuWidget()
}

class OnritsuCoverWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuCoverWidget()
}

abstract class PlayerWidget(private val hasCover: Boolean) : GlanceAppWidget() {
    /** Wide enough for the title next to all three buttons. A launcher with many columns gives less. */
    private val full = DpSize(if (hasCover) 270.dp else 220.dp, 40.dp)
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(110.dp, 40.dp), full))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext as OnritsuApp
        // After a process restart the queue comes back from disk first.
        app.playbackManager.awaitRestored()
        val states = WidgetState.of(app.playbackManager.state, app.repository)
        val initial = states.first()
        // Drawn without the cover when that takes long.
        val initialCover = withTimeoutOrNull(COVER_WAIT_MS) { coverOf(context, initial) }

        provideContent {
            val state by states.collectAsState(initial)
            // The last cover stays until the next one is there.
            val cover by produceState(initialCover, state.cover) { value = coverOf(context, state) }
            Content(context, state, cover)
        }
    }

    private suspend fun coverOf(context: Context, state: WidgetState): Bitmap? =
        if (hasCover) WidgetCover.load(context, state.cover) else null

    @Composable
    private fun Content(context: Context, state: WidgetState, cover: Bitmap?) {
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(R.color.widget_background)
                .padding(start = if (hasCover) 8.dp else 14.dp, end = 4.dp)
                .clickable(actionStartActivity<MainActivity>()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasCover) {
                CoverBox(cover)
                Spacer(GlanceModifier.width(12.dp))
            }
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = state.title ?: context.getString(R.string.app_name),
                    maxLines = 1,
                    style = TextStyle(
                        color = colorOf(R.color.widget_text),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                state.artist?.let {
                    Text(
                        text = it,
                        maxLines = 1,
                        style = TextStyle(
                            color = colorOf(R.color.widget_muted),
                            fontSize = 12.sp,
                        ),
                    )
                }
            }

            if (LocalSize.current.width >= full.width) {
                WidgetButton(
                    icon = R.drawable.ic_widget_previous,
                    label = context.getString(R.string.widget_previous),
                    tint = R.color.widget_text,
                    action = actionRunCallback<PrevAction>(),
                )
            }
            WidgetButton(
                icon = if (state.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                label = context.getString(if (state.isPlaying) R.string.widget_pause else R.string.widget_play),
                tint = R.color.widget_accent,
                action = actionRunCallback<PlayPauseAction>(),
            )
            WidgetButton(
                icon = R.drawable.ic_widget_next,
                label = context.getString(R.string.widget_next),
                tint = R.color.widget_text,
                action = actionRunCallback<NextAction>(),
            )
        }
    }

    @Composable
    private fun colorOf(@ColorRes id: Int) = ColorProvider(Color(LocalContext.current.getColor(id)))

    @Composable
    private fun CoverBox(cover: Bitmap?) {
        Box(
            modifier = GlanceModifier.size(48.dp).background(R.color.widget_cover),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(
                    provider = ImageProvider(cover),
                    contentDescription = null,
                    modifier = GlanceModifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Image(
                    provider = ImageProvider(R.drawable.ic_widget_all),
                    contentDescription = null,
                    modifier = GlanceModifier.size(24.dp),
                    colorFilter = ColorFilter.tint(colorOf(R.color.widget_muted)),
                )
            }
        }
    }

    @Composable
    private fun WidgetButton(@DrawableRes icon: Int, label: String, @ColorRes tint: Int, action: Action) {
        Box(
            modifier = GlanceModifier.size(44.dp).clickable(action),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                provider = ImageProvider(icon),
                contentDescription = label,
                modifier = GlanceModifier.size(26.dp),
                colorFilter = ColorFilter.tint(colorOf(tint)),
            )
        }
    }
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
            if (state.value.queue.isNotEmpty()) {
                togglePlayPause()
                return@withPlayback
            }
            val songs = app.repository.allTracks.first()
            if (songs.isEmpty()) {
                app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                val sorted = withContext(Dispatchers.Default) { shownSongs(songs, "", Page.Fixed.ALL.defaultSort).tracks }
                playList(sorted, source = PlaySource(Page.Fixed.ALL.key, Page.Fixed.ALL.label))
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
        for (widget in listOf(OnritsuWidget(), OnritsuCoverWidget())) {
            runCatching { widget.updateAll(context.applicationContext) }
        }
    }
}

/** Keeps the last cover, so the widgets do not load it again for every other change. */
private object WidgetCover {
    @Volatile
    private var last: Pair<Any, Bitmap>? = null

    suspend fun load(context: Context, model: Any?): Bitmap? {
        if (model == null) return null
        last?.let { (known, cover) -> if (known == model) return cover }
        return loadSmallCover(context, model)?.also { last = model to it }
    }
}

private const val COVER_WAIT_MS = 1_000L

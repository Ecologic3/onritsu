package app.onritsu.android.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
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
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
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
import app.onritsu.android.ui.AccentColor
import app.onritsu.android.ui.AccentExtractor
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

/** The 3x1 and the 4x1 only differ in the size they start with. */
class OnritsuWidget : PlayerWidget()

class OnritsuCoverWidget : PlayerWidget()

/** The class that widgets on home screens refer to. Under another name they would disappear. */
class OnritsuWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuWidget()
}

class OnritsuCoverWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OnritsuCoverWidget()
}

abstract class PlayerWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(TINY, LOW, LOW_WIDE, TALL, TALL_MEDIUM, TALL_WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext as OnritsuApp
        // After a process restart the queue comes back from disk first.
        app.playbackManager.awaitRestored()
        val states = WidgetState.of(app.playbackManager.state, app.repository)
        val initial = states.first()
        // Drawn without the cover when that takes long.
        val initialCover = withTimeoutOrNull(COVER_WAIT_MS) { WidgetCover.load(context, initial.cover) }

        provideContent {
            val state by states.collectAsState(initial)
            // The last cover stays until the next one is there.
            val cover by produceState(initialCover, state.cover) { value = WidgetCover.load(context, state.cover) }
            Content(context, state, cover)
        }
    }

    @Composable
    private fun Content(context: Context, state: WidgetState, cover: SmallCover?) {
        val size = LocalSize.current
        val isTall = size.height >= TALL.height
        val colors = remember(cover?.accent) { WidgetColors.of(context, cover?.accent) }
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(ImageProvider(colors.background), ContentScale.FillBounds)
                .clickable(actionStartActivity<MainActivity>()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (size != TINY) CoverBox(cover?.bitmap, if (isTall) 92.dp else 56.dp, colors)
            if (isTall && size != TALL_WIDE) {
                Column(modifier = GlanceModifier.defaultWeight().padding(end = 4.dp)) {
                    Titles(context, state, colors, 15.sp, GlanceModifier.padding(start = 14.dp, end = 8.dp))
                    Row(modifier = GlanceModifier.fillMaxWidth()) {
                        val button = if (size == TALL) GlanceModifier.defaultWeight() else GlanceModifier.width(46.dp)
                        Buttons(context, state, colors, hasPrevious = true, button.height(40.dp))
                    }
                }
            } else {
                Titles(context, state, colors, if (isTall) 15.sp else 14.sp, GlanceModifier.defaultWeight().padding(start = 14.dp))
                Buttons(context, state, colors, hasPrevious = size.width >= LOW_WIDE.width, GlanceModifier.size(44.dp))
                Spacer(GlanceModifier.width(6.dp))
            }
        }
    }

    @Composable
    private fun Titles(context: Context, state: WidgetState, colors: WidgetColors, titleSize: TextUnit, modifier: GlanceModifier) {
        Column(modifier) {
            Text(
                text = state.title ?: context.getString(R.string.app_name),
                maxLines = 1,
                style = TextStyle(color = ColorProvider(colors.text), fontSize = titleSize, fontWeight = FontWeight.Bold),
            )
            state.artist?.let {
                Text(text = it, maxLines = 1, style = TextStyle(color = ColorProvider(colors.muted), fontSize = 12.sp))
            }
        }
    }

    @Composable
    private fun Buttons(context: Context, state: WidgetState, colors: WidgetColors, hasPrevious: Boolean, modifier: GlanceModifier) {
        if (hasPrevious) {
            WidgetButton(R.drawable.ic_widget_previous, context.getString(R.string.widget_previous), colors.text, actionRunCallback<PrevAction>(), modifier)
        }
        WidgetButton(
            icon = if (state.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
            label = context.getString(if (state.isPlaying) R.string.widget_pause else R.string.widget_play),
            tint = colors.accent,
            action = actionRunCallback<PlayPauseAction>(),
            modifier = modifier,
        )
        WidgetButton(R.drawable.ic_widget_next, context.getString(R.string.widget_next), colors.text, actionRunCallback<NextAction>(), modifier)
    }

    @Composable
    private fun CoverBox(cover: Bitmap?, width: Dp, colors: WidgetColors) {
        Box(
            modifier = GlanceModifier.width(width).fillMaxHeight().background(R.color.widget_cover),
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
                    colorFilter = ColorFilter.tint(ColorProvider(colors.muted)),
                )
            }
        }
    }

    @Composable
    private fun WidgetButton(@DrawableRes icon: Int, label: String, tint: Color, action: Action, modifier: GlanceModifier) {
        Box(modifier = modifier.clickable(action), contentAlignment = Alignment.Center) {
            Image(
                provider = ImageProvider(icon),
                contentDescription = label,
                modifier = GlanceModifier.size(26.dp),
                colorFilter = ColorFilter.tint(ColorProvider(tint)),
            )
        }
    }

    private companion object {
        /** Launchers differ a lot in the size of a cell. */
        val TINY = DpSize(110.dp, 40.dp)
        val LOW = DpSize(190.dp, 40.dp)

        /** Wide enough for the title next to all three buttons. */
        val LOW_WIDE = DpSize(270.dp, 40.dp)

        /** Two lines of text and the buttons below them. The widest has room for all of it in one row. */
        val TALL = DpSize(190.dp, 84.dp)
        val TALL_MEDIUM = DpSize(260.dp, 84.dp)
        val TALL_WIDE = DpSize(340.dp, 84.dp)
    }
}

/** The dark colors of the app with the accent of the cover: strong at the cover, weaker to the other side. */
private class WidgetColors(val background: Bitmap, val text: Color, val muted: Color, val accent: Color) {
    companion object {
        fun of(context: Context, cover: Int?): WidgetColors {
            val accent = AccentColor.forTheme(cover, dark = true)
            val base = context.getColor(R.color.widget_background)
            val text = context.getColor(R.color.widget_text)
            // Not more than behind the open entry of the menu, where the accent is still readable.
            val steps = IntArray(SHADES) { AccentColor.mix(base, accent, 0.26 - 0.18 * it / (SHADES - 1)) }
            return WidgetColors(
                background = Bitmap.createBitmap(steps, SHADES, 1, Bitmap.Config.ARGB_8888),
                text = Color(text),
                muted = Color(AccentColor.mix(steps[0], text, 0.7)),
                accent = Color(accent),
            )
        }

        private const val SHADES = 64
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

private class SmallCover(val bitmap: Bitmap, val accent: Int?)

/** Keeps the last cover, so the widgets do not load it again for every other change. */
private object WidgetCover {
    @Volatile
    private var last: Pair<Any, SmallCover>? = null

    suspend fun load(context: Context, model: Any?): SmallCover? {
        if (model == null) return null
        last?.let { (known, cover) -> if (known == model) return cover }
        val bitmap = loadSmallCover(context, model) ?: return null
        return SmallCover(bitmap, AccentExtractor.fromSmallCover(bitmap)).also { last = model to it }
    }
}

private const val COVER_WAIT_MS = 1_000L

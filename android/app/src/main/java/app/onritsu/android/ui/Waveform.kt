package app.onritsu.android.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.player.PlaybackPosition
import kotlinx.coroutines.flow.StateFlow

/** Position shown by a waveform and its times: that of the player, or of the finger during a drag. */
@Stable
internal class Scrub(private val position: State<PlaybackPosition>, val durationMs: Long) {
    var dragMs by mutableStateOf<Long?>(null)

    val shownMs: Long
        get() = dragMs ?: position.value.positionMs
}

@Composable
internal fun rememberScrub(position: StateFlow<PlaybackPosition>): Scrub {
    val current = position.collectAsStateWithLifecycle()
    val durationMs by remember(current) { derivedStateOf { current.value.durationMs } }
    return remember(current, durationMs) { Scrub(current, durationMs) }
}

/** The only text that follows the position tick. */
@Composable
internal fun PositionText(scrub: Scrub, modifier: Modifier = Modifier) {
    Line(formatMs(scrub.shownMs), modifier, size = 13.sp, color = colors.muted, digits = true)
}

/** Reads the position while drawing, so a tick recomposes nothing. A drag seeks once, when it ends. */
@Composable
internal fun Waveform(peaks: List<Float>?, scrub: Scrub, onSeekMs: (Long) -> Unit, modifier: Modifier = Modifier) {
    val colors = colors
    val seek by rememberUpdatedState(onSeekMs)
    val durationMs = scrub.durationMs
    Spacer(
        modifier
            .systemGestureExclusion()
            .semantics {
                contentDescription = "Position"
                stateDescription = "${formatMs(scrub.shownMs)} / ${formatMs(durationMs)}"
                progressBarRangeInfo = ProgressBarRangeInfo(playedFraction(scrub.shownMs, durationMs), 0f..1f)
                setProgress { target ->
                    if (durationMs > 0L) seek((target.coerceIn(0f, 1f).toDouble() * durationMs).toLong())
                    durationMs > 0L
                }
            }
            .pointerInput(scrub) {
                if (durationMs <= 0L) return@pointerInput
                detectTapGestures { offset -> seek(seekTarget(offset.x, size.width, durationMs)) }
            }
            .pointerInput(scrub) {
                if (durationMs <= 0L) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { scrub.dragMs = seekTarget(it.x, size.width, durationMs) },
                    onDragEnd = {
                        scrub.dragMs?.let(seek)
                        scrub.dragMs = null
                    },
                    onDragCancel = { scrub.dragMs = null },
                ) { change, _ ->
                    change.consume()
                    scrub.dragMs = seekTarget(change.position.x, size.width, durationMs)
                }
            }
            .drawWithCache {
                val bars = waveBars(peaks, size.width / density)
                val barWidth = WAVE_BAR.dp.toPx()
                val step = WAVE_STEP.dp.toPx()
                val lowest = 2.dp.toPx()
                onDrawBehind {
                    val played = playedFraction(scrub.shownMs, durationMs)
                    val accent = colors.accent
                    bars.forEachIndexed { i, peak ->
                        val height = (peak * size.height * 0.96f).coerceAtLeast(lowest)
                        drawRect(
                            color = if ((i + 0.5f) / bars.size <= played) accent else colors.idle,
                            topLeft = Offset(i * step, (size.height - height) / 2f),
                            size = Size(barWidth, height),
                        )
                    }
                }
            },
    )
}

fun formatMs(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000L
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hours > 0L) {
        "$hours:${mins.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    } else {
        "$mins:${secs.toString().padStart(2, '0')}"
    }
}

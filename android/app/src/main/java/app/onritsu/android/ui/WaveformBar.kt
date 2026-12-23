package app.onritsu.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.onritsu.android.player.PlaybackPosition
import kotlinx.coroutines.flow.StateFlow

private val PLACEHOLDER_PEAKS = List(72) { 0.28f }

/** Waveform and time labels. The only part of the player tab that follows the position tick. */
@Composable
fun PlaybackScrubber(
    peaks: List<Float>?,
    position: StateFlow<PlaybackPosition>,
    onSeekMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current by position.collectAsStateWithLifecycle()
    var dragMs by remember(current.durationMs) { mutableStateOf<Long?>(null) }
    val shownMs = dragMs ?: current.positionMs
    val durationMs = current.durationMs

    Column(modifier.fillMaxWidth()) {
        WaveformBar(
            peaks = peaks,
            positionMs = shownMs,
            durationMs = durationMs,
            onDrag = { dragMs = it },
            onDragEnd = {
                dragMs?.let(onSeekMs)
                dragMs = null
            },
            onDragCancel = { dragMs = null },
            onSeekMs = onSeekMs,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatMs(shownMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(formatMs(durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun WaveformBar(
    peaks: List<Float>?,
    positionMs: Long,
    durationMs: Long,
    onDrag: (Long) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    onSeekMs: (Long) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    val inactive = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    val bars = if (!peaks.isNullOrEmpty()) peaks else PLACEHOLDER_PEAKS
    val progress = playedFraction(positionMs, durationMs)
    val seek by rememberUpdatedState(onSeekMs)
    val drag by rememberUpdatedState(onDrag)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val dragCancel by rememberUpdatedState(onDragCancel)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .systemGestureExclusion()
            .semantics {
                contentDescription = "Position"
                stateDescription = "${formatMs(positionMs)} / ${formatMs(durationMs)}"
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                setProgress { target ->
                    if (durationMs > 0L) seek((target.coerceIn(0f, 1f).toDouble() * durationMs).toLong())
                    durationMs > 0L
                }
            }
            .pointerInput(durationMs) {
                if (durationMs <= 0L) return@pointerInput
                detectTapGestures { offset -> seek(seekTarget(offset.x, size.width, durationMs)) }
            }
            .pointerInput(durationMs) {
                if (durationMs <= 0L) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { drag(seekTarget(it.x, size.width, durationMs)) },
                    onDragEnd = { dragEnd() },
                    onDragCancel = { dragCancel() },
                ) { change, _ ->
                    change.consume()
                    drag(seekTarget(change.position.x, size.width, durationMs))
                }
            }
            .padding(vertical = 5.dp),
    ) {
        val gap = 2.dp.toPx()
        val count = bars.size
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1.5f)
        for (i in 0 until count) {
            val ratio = (i + 0.5f) / count.toFloat()
            val amp = bars[i].coerceIn(0.12f, 1f)
            val barH = (amp * (size.height - 4f)).coerceAtLeast(4f)
            val x = i * (barW + gap)
            val y = (size.height - barH) / 2f
            drawRoundRect(
                color = if (ratio <= progress) accent else inactive,
                topLeft = Offset(x, y),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(3f, 3f),
            )
        }
    }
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

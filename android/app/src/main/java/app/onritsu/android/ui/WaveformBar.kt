package app.onritsu.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

@Composable
fun WaveformBar(
    peaks: List<Float>?,
    positionMs: Long,
    durationMs: Long,
    onSeekMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val inactive = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    val bars = if (!peaks.isNullOrEmpty()) peaks else List(72) { 0.28f }
    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(38.dp)
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs > 0L && size.width > 0) {
                        val ratio = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        onSeekMs((ratio * durationMs).toLong())
                    }
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures { change, _ ->
                    if (durationMs > 0L && size.width > 0) {
                        val ratio = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        onSeekMs((ratio * durationMs).toLong())
                    }
                }
            },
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

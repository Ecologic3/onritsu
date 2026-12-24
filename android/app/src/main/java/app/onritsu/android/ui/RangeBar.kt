package app.onritsu.android.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

private val THUMB = 16.dp

/** A slider along its longer side. [text] is read out as its value. */
@Composable
internal fun RangeBar(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    label: String,
    text: String,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    /** For sliders that change nothing right now. */
    isMuted: Boolean = false,
) {
    val colors = colors
    val change by rememberUpdatedState(onChange)
    val length = range.endInclusive - range.start
    val part = if (length > 0f) ((value - range.start) / length).coerceIn(0f, 1f) else 0f

    fun valueAt(finger: Offset, size: IntSize, thumb: Float): Float {
        val room = ((if (vertical) size.height else size.width) - thumb).coerceAtLeast(1f)
        val along = ((if (vertical) finger.y else finger.x) - thumb / 2f) / room
        return range.start + (if (vertical) 1f - along else along).coerceIn(0f, 1f) * length
    }

    Spacer(
        modifier
            .semantics {
                contentDescription = label
                stateDescription = text
                progressBarRangeInfo = ProgressBarRangeInfo(value, range)
                setProgress { target ->
                    change(target.coerceIn(range))
                    true
                }
            }
            .pointerInput(range, vertical) {
                detectTapGestures { change(valueAt(it, size, THUMB.toPx())) }
            }
            .pointerInput(range, vertical) {
                val thumb = THUMB.toPx()
                if (vertical) {
                    detectVerticalDragGestures { point, _ ->
                        point.consume()
                        change(valueAt(point.position, size, thumb))
                    }
                } else {
                    detectHorizontalDragGestures { point, _ ->
                        point.consume()
                        change(valueAt(point.position, size, thumb))
                    }
                }
            }
            .drawBehind {
                val radius = THUMB.toPx() / 2f
                val thick = 4.dp.toPx()
                val round = CornerRadius(thick / 2f)
                val color = if (isMuted) colors.muted else colors.accent
                if (vertical) {
                    val x = (size.width - thick) / 2f
                    val y = radius + (1f - part) * (size.height - 2f * radius)
                    drawRoundRect(colors.idle, Offset(x, 0f), Size(thick, size.height), round)
                    drawRoundRect(color, Offset(x, y), Size(thick, size.height - y), round)
                    drawCircle(color, radius, Offset(size.width / 2f, y))
                } else {
                    val y = (size.height - thick) / 2f
                    val x = radius + part * (size.width - 2f * radius)
                    drawRoundRect(colors.idle, Offset(0f, y), Size(size.width, thick), round)
                    drawRoundRect(color, Offset(0f, y), Size(x, thick), round)
                    drawCircle(color, radius, Offset(x, size.height / 2f))
                }
            },
    )
}

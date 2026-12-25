package app.onritsu.android.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val MOVE_MS = 150
private const val SAVE_MS = 3_000L

/** Near an edge the list scrolls, faster the closer the finger is. */
private val EDGE = 56.dp
private val SPEED = 900.dp

/** The end of a row, where its handle is. */
private val HANDLE_WIDTH = 50.dp

/**
 * Moves the rows of [list] by their handles. All of them have the same height and follow each other.
 * The place of a row is its place among them, also when the list has other rows in front.
 */
@Stable
internal class Reorder<T>(
    val list: LazyListState,
    private val scope: CoroutineScope,
    private val haptics: HapticFeedback,
    /** The key of a row in the list. */
    private val keyOf: (T) -> Any,
    /** What stays the same when a row moves. */
    private val idOf: (T) -> Any,
) {
    /** Place of the lifted row, or -1. */
    var from by mutableIntStateOf(-1)
        private set

    /** The place it would get. */
    var to by mutableIntStateOf(-1)
        private set

    /** Distance of the lifted row from the top of the list. */
    var top by mutableFloatStateOf(0f)
        private set
    var isDragging by mutableStateOf(false)
        private set

    /** The rows as they were dropped, until the saved list has them in this order too. */
    private var dropped by mutableStateOf<List<T>?>(null)
    private var rows: List<T> = emptyList()
    private var onMove: (List<T>, Int, Int) -> Unit = { _, _, _ -> }

    private var id: Any? = null
    private var firstRow = 0
    private var height = 0
    private var finger = 0f
    private var grip = 0f
    private var landing: Job? = null
    private var waiting: Job? = null

    /** The rows to show for the saved ones. */
    fun rows(saved: List<T>, onMove: (rows: List<T>, from: Int, to: Int) -> Unit): List<T> {
        rows = dropped?.takeIf { it.size == saved.size } ?: saved
        this.onMove = onMove
        return rows
    }

    /** The saved list has changed. */
    fun saved(saved: List<T>) {
        val own = dropped ?: return
        val ids = saved.map(idOf)
        if (ids == own.map(idOf) || ids.toSet() != own.mapTo(HashSet(), idOf)) dropped = null
    }

    /** The new order could not be saved. */
    fun restore() {
        dropped = null
    }

    /** How far the row at [index] makes room for the lifted one. */
    fun shift(index: Int): Float = when {
        !isDragging -> 0f
        index in (from + 1)..to -> -height.toFloat()
        index in to until from -> height.toFloat()
        else -> 0f
    }

    /** False when there is no row at [y]. */
    fun grab(y: Float): Boolean {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size } ?: return false
        val index = rows.indexOfFirst { keyOf(it) == item.key }
        if (index < 0) return false
        landing?.cancel()
        firstRow = item.index - index
        height = item.size
        id = idOf(rows[index])
        finger = y
        grip = y - item.offset
        from = index
        to = index
        top = item.offset.toFloat()
        isDragging = true
        haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        return true
    }

    fun drag(y: Float) {
        finger = y
        place()
    }

    /** Scrolls while the finger is near an edge. Ends with the drag. */
    suspend fun follow(density: Density) {
        val edge = with(density) { EDGE.toPx() }
        val speed = with(density) { SPEED.toPx() }
        list.stopScroll(MutatePriority.PreventUserInput)
        var last = withFrameNanos { it }
        while (isDragging) {
            val now = withFrameNanos { it }
            val seconds = ((now - last) / 1e9f).coerceAtMost(0.05f)
            last = now
            // The list has changed under the row.
            if (rows.getOrNull(from)?.let(idOf) != id) return cancel()
            val bottom = list.layoutInfo.viewportSize.height
            val above = edge - finger
            val below = finger - (bottom - edge)
            val start = rowTop(0) ?: continue
            if (above > 0f && start < 0f) {
                list.dispatchRawDelta(-(above / edge).coerceAtMost(2f) * speed * seconds)
            } else if (below > 0f && start + rows.size * height > bottom) {
                list.dispatchRawDelta((below / edge).coerceAtMost(2f) * speed * seconds)
            }
            place()
        }
    }

    private fun rowTop(index: Int): Float? {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index - firstRow in rows.indices } ?: return null
        return item.offset + (index - (item.index - firstRow)) * height.toFloat()
    }

    private fun place() {
        val start = rowTop(0) ?: return
        top = (finger - grip).coerceIn(start, start + (rows.size - 1).coerceAtLeast(0) * height)
        val next = ((top - start) / height).roundToInt()
        if (next == to) return
        to = next
        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
    }

    fun drop() {
        if (!isDragging) return
        if (rows.getOrNull(from)?.let(idOf) != id) return cancel()
        val (old, new) = from to to
        haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
        land(new)
        if (old != new) move(old, new)
    }

    /** Puts the row back. */
    fun cancel() {
        if (isDragging) land(from)
    }

    fun move(old: Int, new: Int) {
        if (old !in rows.indices || new !in rows.indices) return
        val before = rows
        dropped = before.withMoved(old, new)
        // The saved list may already have moved on to another order.
        waiting?.cancel()
        waiting = scope.launch {
            delay(SAVE_MS)
            dropped = null
        }
        // Otherwise the list would follow its first row to the new place.
        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        onMove(before, old, new)
    }

    private fun land(index: Int) {
        val target = rowTop(index) ?: top
        isDragging = false
        from = index
        to = index
        landing = scope.launch {
            animate(top, target, animationSpec = tween(MOVE_MS)) { value, _ -> top = value }
            from = -1
        }
    }
}

@Composable
internal fun <T> rememberReorder(list: LazyListState, keyOf: (T) -> Any, idOf: (T) -> Any = keyOf): Reorder<T> {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    return remember(list) { Reorder(list, scope, haptics, keyOf, idOf) }
}

/** Around the list of [reorder]. [lifted] draws the row that follows the finger. */
@Composable
internal fun MovableRows(
    reorder: Reorder<*>,
    /** The rows have their handles. */
    enabled: Boolean,
    modifier: Modifier = Modifier,
    lifted: @Composable (index: Int) -> Unit,
    list: @Composable () -> Unit,
) {
    val colors = colors
    val direction = LocalLayoutDirection.current
    Box(modifier.clipToBounds().then(if (enabled) Modifier.dragHandles(reorder, direction) else Modifier)) {
        list()
        if (reorder.from >= 0) {
            Box(
                Modifier
                    .offset { IntOffset(0, reorder.top.roundToInt()) }
                    .fillMaxWidth()
                    .shadow(12.dp, RectangleShape)
                    .background(colors.hover)
                    .drawWithContent {
                        drawContent()
                        val line = Size(size.width, 1.dp.toPx())
                        drawRect(colors.line, size = line)
                        drawRect(colors.line, topLeft = Offset(0f, size.height - line.height), size = line)
                    }
                    .clearAndSetSemantics {},
            ) { lifted(reorder.from) }
        }
    }
    if (reorder.isDragging) {
        val density = LocalDensity.current
        LaunchedEffect(reorder) { reorder.follow(density) }
    }
}

/** Takes the touches on the handles, before the list scrolls or the menu slides in. */
private fun Modifier.dragHandles(reorder: Reorder<*>, direction: LayoutDirection): Modifier = pointerInput(reorder, direction) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val fromEnd = if (direction == LayoutDirection.Ltr) size.width - down.position.x else down.position.x
        if (fromEnd > HANDLE_WIDTH.toPx() || !reorder.grab(down.position.y)) return@awaitEachGesture
        down.consume()
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                reorder.drag(change.position.y)
                if (!change.pressed) {
                    reorder.drop()
                    break
                }
            }
        } finally {
            reorder.cancel()
        }
    }
}

/** For the row at [index], which makes room for the lifted one or is empty while it is the lifted one. */
@Composable
internal fun Modifier.movable(reorder: Reorder<*>, index: Int): Modifier {
    val isDragging = reorder.isDragging
    val shift by animateFloatAsState(reorder.shift(index), if (isDragging) tween(MOVE_MS) else snap(), label = "shift")
    return graphicsLayer {
        translationY = if (reorder.isDragging) shift else 0f
        alpha = if (reorder.from == index) 0f else 1f
    }
}

/** Two lines to drag a row by. Screen readers move the row with actions. */
@Composable
internal fun Handle(reorder: Reorder<*>, index: Int, count: Int, label: String, modifier: Modifier = Modifier) {
    val at by rememberUpdatedState(index)
    Box(
        modifier.size(44.dp).clearAndSetSemantics {
            contentDescription = "Move $label, place ${index + 1}"
            customActions = listOfNotNull(
                CustomAccessibilityAction("Move up") { reorder.move(at, at - 1).let { true } }.takeIf { index > 0 },
                CustomAccessibilityAction("Move down") { reorder.move(at, at + 1).let { true } }.takeIf { index < count - 1 },
            )
        },
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(Glyph.DRAG) }
}

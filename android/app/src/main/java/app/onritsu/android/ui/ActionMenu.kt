package app.onritsu.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.launch

internal class MenuEntry(
    val glyph: Glyph?,
    val label: String,
    /** For one of several choices whether it is the current one, otherwise null. */
    val chosen: Boolean? = null,
    val active: Boolean = chosen == true,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    /** The menu stays open after a tap, for things that are tapped several times. */
    val stays: Boolean = false,
    val onClick: () -> Unit,
)

/** Groups of entries with a line between them. */
internal class ActionMenu(val title: String, vararg groups: List<MenuEntry>) {
    val groups = groups.filter { it.isNotEmpty() }
}

/** The button a menu belongs to. On wide screens the menu opens next to it. */
internal class MenuAnchor {
    var coordinates: LayoutCoordinates? = null

    val bounds: Rect
        get() = coordinates?.takeIf { it.isAttached }?.boundsInWindow() ?: Rect.Zero
}

internal fun Modifier.menuAnchor(anchor: MenuAnchor): Modifier = onPlaced { anchor.coordinates = it }

/** The one menu that can be open. */
@Stable
internal class MenuHost {
    /** Built again while it is open, whenever something it reads changes. */
    var open by mutableStateOf<(() -> ActionMenu)?>(null)
        private set
    var anchor: Rect = Rect.Zero
        private set

    fun show(at: MenuAnchor, menu: () -> ActionMenu) {
        anchor = at.bounds
        open = menu
    }

    fun close() {
        open = null
    }
}

internal val LocalMenus = staticCompositionLocalOf<MenuHost> { error("No MenuHost") }

@Composable
internal fun MenuButton(
    glyph: Glyph,
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    tint: Color = colors.muted,
    menu: () -> ActionMenu,
) {
    val menus = LocalMenus.current
    val anchor = remember { MenuAnchor() }
    IconAction(
        glyph,
        label,
        onClick = { menus.show(anchor, menu) },
        modifier = modifier.menuAnchor(anchor),
        active = active,
        enabled = enabled,
        tint = tint,
    )
}

/** A line whose value is chosen from a menu. */
@Composable
internal fun <T> ChoiceRow(
    label: String,
    options: List<Pair<T, String>>,
    chosen: T?,
    onChoose: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    otherwise: String = "",
    sides: Dp = inset,
) {
    val menus = LocalMenus.current
    val anchor = remember { MenuAnchor() }
    SettingRow(
        label = label,
        value = options.firstOrNull { it.first == chosen }?.second ?: otherwise,
        enabled = enabled,
        sides = sides,
        modifier = modifier.menuAnchor(anchor),
        onClick = {
            menus.show(anchor) {
                ActionMenu(label, options.map { (value, text) -> MenuEntry(null, text, value == chosen) { onChoose(value) } })
            }
        },
    )
}

private val POPOVER_WIDTH = 236.dp

@Composable
internal fun MenuSurface(menus: MenuHost) {
    val menu = menus.open?.invoke() ?: return
    if (LocalWide.current) Popover(menus, menu) else Sheet(menus, menu)
}

@Composable
private fun Popover(menus: MenuHost, menu: ActionMenu) {
    val margin = with(LocalDensity.current) { 8.dp.roundToPx() }
    val anchor = menus.anchor
    val position = remember(anchor, margin) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val rightmost = (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)
                val x = (anchor.right.toInt() - popupContentSize.width).coerceIn(margin, rightmost)
                val fitsBelow = anchor.bottom + popupContentSize.height <= windowSize.height - margin
                val y = if (fitsBelow) anchor.bottom.toInt() else (anchor.top.toInt() - popupContentSize.height).coerceAtLeast(margin)
                return IntOffset(x, y)
            }
        }
    }
    val maxHeight = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height * 0.8f).toDp() }
    Popup(popupPositionProvider = position, onDismissRequest = menus::close, properties = PopupProperties(focusable = true)) {
        Column(
            Modifier
                .width(POPOVER_WIDTH)
                .shadow(12.dp, RectangleShape)
                .background(colors.up)
                .border(1.dp, colors.line)
                .heightIn(max = maxHeight)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 5.dp),
        ) {
            MenuContent(menu, entryHeight = 38.dp, sides = 16.dp) { entry ->
                if (!entry.stays) menus.close()
                entry.onClick()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(menus: MenuHost, menu: ActionMenu) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = menus::close,
        sheetState = state,
        sheetMaxWidth = Dp.Unspecified,
        shape = RectangleShape,
        containerColor = colors.up,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        scrimColor = SCRIM,
        dragHandle = null,
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal) },
    ) {
        Column(
            Modifier
                .lineAbove(colors)
                .verticalScroll(rememberScrollState())
                .padding(top = 5.dp, bottom = 14.dp),
        ) {
            MenuContent(menu, entryHeight = 48.dp, sides = 20.dp) { entry ->
                entry.onClick()
                if (!entry.stays) scope.launch { state.hide() }.invokeOnCompletion { menus.close() }
            }
        }
    }
}

internal val SCRIM = Color.Black.copy(alpha = 0.5f)

@Composable
private fun MenuContent(menu: ActionMenu, entryHeight: Dp, sides: Dp, onClick: (MenuEntry) -> Unit) {
    val colors = colors
    val wide = LocalWide.current
    Line(
        menu.title,
        Modifier.fillMaxWidth().padding(start = sides, top = 7.dp, end = sides, bottom = 9.dp),
        size = if (wide) 13.sp else 15.sp,
        color = if (wide) colors.muted else colors.text,
    )
    MenuLine(Modifier.padding(bottom = 5.dp))
    menu.groups.forEachIndexed { i, group ->
        if (i > 0) MenuLine(Modifier.padding(vertical = 5.dp))
        group.forEach { entry ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (entry.chosen == null) {
                            Modifier.clickable(enabled = entry.enabled, role = Role.Button) { onClick(entry) }
                        } else {
                            Modifier.selectable(entry.chosen, enabled = entry.enabled, role = Role.RadioButton) { onClick(entry) }
                        },
                    )
                    .heightIn(min = entryHeight)
                    .alpha(if (entry.enabled) 1f else DISABLED)
                    .padding(horizontal = sides),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                val marked = if (entry.danger) colors.danger else colors.accent.takeIf { entry.active }
                if (entry.glyph != null) GlyphIcon(entry.glyph, size = 18.dp, tint = marked ?: colors.muted)
                Line(entry.label, color = marked ?: colors.text)
            }
        }
    }
}

@Composable
private fun MenuLine(modifier: Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(colors.line))
}

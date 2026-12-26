package app.onritsu.android.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.onritsu.android.data.StorageFullException
import app.onritsu.android.data.TransferState
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Distance of text and controls from the sides of a page. */
internal val inset: Dp
    @Composable get() = if (LocalWide.current) 20.dp else 14.dp

/** Sorts and filters big lists off the main thread. Null until the first result; keeps the old one while updating. */
@Composable
internal fun <T : Any> rememberComputed(vararg keys: Any?, compute: () -> T): T? {
    val current by rememberUpdatedState(compute)
    val result by produceState<T?>(initialValue = null, *keys) {
        val work = current
        value = withContext(Dispatchers.Default) { work() }
    }
    return result
}

/** One line of text, which starts with its first word in every script. [digits] gives every digit the same width. */
@Composable
internal fun Line(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 15.sp,
    color: Color = Color.Unspecified,
    weight: FontWeight? = null,
    digits: Boolean = false,
    align: TextAlign? = null,
    maxLines: Int = 1,
    lineHeight: TextUnit = TextUnit.Unspecified,
) {
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    Text(
        text = text,
        modifier = modifier,
        color = color,
        fontSize = size,
        fontWeight = weight,
        // The side follows the app, not the text.
        textAlign = when (align) {
            null -> if (isLtr) TextAlign.Left else TextAlign.Right
            TextAlign.End -> if (isLtr) TextAlign.Right else TextAlign.Left
            else -> align
        },
        lineHeight = lineHeight,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content, fontFeatureSettings = if (digits) "tnum" else null),
    )
}

@Composable
internal fun GlyphIcon(glyph: Glyph, modifier: Modifier = Modifier, size: Dp = 22.dp, tint: Color = colors.muted, label: String? = null) {
    Icon(glyph.vector, contentDescription = label, tint = tint, modifier = modifier.size(size))
}

@Composable
internal fun IconAction(
    glyph: Glyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    size: Dp = 22.dp,
    target: Dp = 44.dp,
    tint: Color = colors.muted,
) {
    Box(
        modifier
            .size(target)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph, size = size, tint = if (active) colors.accent else tint, label = label)
    }
}

internal const val DISABLED = 0.4f

/** Room around the text of a [TextAction], which its row has to leave out to line up with the others. */
internal val TEXT_ACTION_SIDES = 8.dp

/** A button that is nothing but accent text. */
@Composable
internal fun TextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = colors.accent,
    description: String? = null,
) {
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED)
            .padding(horizontal = TEXT_ACTION_SIDES)
            .then(if (description == null) Modifier else Modifier.semantics { contentDescription = description }),
        contentAlignment = Alignment.Center,
    ) {
        Line(label, color = color, weight = FontWeight.Medium)
    }
}

/** The cover, or a note on a plain square. */
@Composable
internal fun Cover(model: Any?, modifier: Modifier = Modifier, radius: Dp = 3.dp, glyph: Glyph = Glyph.ALL, glyphSize: Dp = 22.dp) {
    val colors = colors
    var hasFailed by remember(model) { mutableStateOf(false) }
    Box(
        modifier.clip(RoundedCornerShape(radius)).drawBehind { drawRect(colors.hover) },
        contentAlignment = Alignment.Center,
    ) {
        if (model != null && !hasFailed) {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { hasFailed = true },
                modifier = Modifier.matchParentSize(),
            )
        } else {
            GlyphIcon(glyph, size = glyphSize)
        }
    }
}

/** Turns while something is on its way. */
@Composable
internal fun Ring(label: String) {
    val colors = colors
    val turn by rememberInfiniteTransition(label).animateFloat(0f, 360f, infiniteRepeatable(tween(800, easing = LinearEasing)), label)
    Spacer(
        Modifier.size(20.dp).semantics { contentDescription = label }.drawBehind {
            val width = 3.dp.toPx()
            val topLeft = Offset(width / 2f, width / 2f)
            val area = Size(size.width - width, size.height - width)
            drawArc(colors.idle, 0f, 360f, useCenter = false, topLeft, area, style = Stroke(width))
            drawArc(colors.accent, turn - 135f, 90f, useCenter = false, topLeft, area, style = Stroke(width))
        },
    )
}

/** Marks the line of the playing song or the open page from edge to edge. */
internal fun Modifier.rowMark(colors: OnritsuColors, active: Boolean, selected: Boolean = false): Modifier = drawBehind {
    if (active) {
        drawRect(colors.soft)
        drawRect(colors.accent, size = Size(3.dp.toPx(), size.height))
    } else if (selected) {
        drawRect(colors.hover)
    }
}

internal fun Modifier.lineAbove(colors: OnritsuColors): Modifier = drawBehind {
    drawRect(colors.line, size = Size(size.width, 1.dp.toPx()))
}

internal fun Modifier.lineBelow(color: () -> Color): Modifier = drawBehind {
    val width = 1.dp.toPx()
    drawRect(color(), topLeft = Offset(0f, size.height - width), size = Size(size.width, width))
}

@Composable
internal fun SectionHeading(text: String, action: @Composable (() -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(start = inset, top = 12.dp, end = if (action == null) inset else inset - TEXT_ACTION_SIDES),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Line(text, Modifier.weight(1f).semantics { heading() }, size = 13.sp, color = colors.muted)
        action?.invoke()
    }
}

/** A flat line of a settings page: a label and what belongs to it on the right. */
@Composable
internal fun SettingRow(
    label: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    valueColor: Color = colors.muted,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    color: Color = Color.Unspecified,
    detail: String? = null,
    detailColor: Color = colors.muted,
    weight: FontWeight? = null,
    sides: Dp = inset,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                } else {
                    // A screen reader says the label and the value in one go.
                    Modifier.semantics(mergeDescendants = true) {}
                },
            )
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED)
            .padding(start = sides, end = if (trailing == null) sides else sides - TEXT_ACTION_SIDES),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Line(label, color = color, weight = weight, maxLines = 3)
            if (detail != null) Line(detail, size = 12.5.sp, color = detailColor, maxLines = 3)
        }
        if (value != null) {
            Line(value, Modifier.atMostShare(0.6f), color = valueColor, align = TextAlign.End, digits = true, maxLines = 2)
        }
        trailing?.invoke()
    }
}

/** Takes at most [share] of the width that is left. */
private fun Modifier.atMostShare(share: Float): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = (constraints.maxWidth * share).toInt()))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** A line that does something at once. */
@Composable
internal fun ActionRow(label: String, onClick: () -> Unit, enabled: Boolean = true, value: String? = null) {
    SettingRow(label, value = value, onClick = onClick, enabled = enabled, color = colors.accent, weight = FontWeight.Medium)
}

/** The whole line is the switch, so its label is read out with it and the target is large enough. */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
    sides: Dp = inset,
) {
    Row(
        modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else DISABLED)
            .padding(horizontal = sides),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Line(label, maxLines = 3)
            if (detail != null) Line(detail, size = 12.5.sp, color = colors.muted)
        }
        SwitchMark(checked)
    }
}

@Composable
private fun SwitchMark(checked: Boolean) {
    val colors = colors
    Box(
        Modifier.size(34.dp, 18.dp).drawBehind {
            drawRoundRect(if (checked) colors.accent else colors.idle, cornerRadius = CornerRadius(size.height / 2f))
            val radius = 7.dp.toPx()
            val fromSide = 2.dp.toPx() + radius
            drawCircle(
                color = if (checked) colors.onAccent else colors.text,
                radius = radius,
                center = Offset(if (checked) size.width - fromSide else fromSide, size.height / 2f),
            )
        },
    )
}

/** A field with only a line below it and a small label above. */
@Composable
internal fun LineField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onDone: (() -> Unit)? = null,
    transformation: VisualTransformation = VisualTransformation.None,
) {
    Column(modifier.fillMaxWidth().alpha(if (enabled) 1f else DISABLED)) {
        Line(label, size = 13.sp, color = colors.muted)
        BareField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            enabled = enabled,
            isError = isError,
            options = KeyboardOptions(keyboardType = keyboardType, imeAction = if (onDone != null) ImeAction.Done else ImeAction.Next),
            onAction = onDone,
            transformation = transformation,
        )
    }
}

/** The text and the line below it. */
@Composable
internal fun BareField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    enabled: Boolean = true,
    isError: Boolean = false,
    minHeight: Dp = 42.dp,
    sides: Dp = 0.dp,
    options: KeyboardOptions = KeyboardOptions.Default,
    onAction: (() -> Unit)? = null,
    transformation: VisualTransformation = VisualTransformation.None,
    trailing: @Composable (() -> Unit)? = null,
) {
    val colors = colors
    var focused by remember { mutableStateOf(false) }
    // Starts with the cursor behind the text.
    var typed by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    BasicTextField(
        value = if (typed.text == value) typed else TextFieldValue(value, TextRange(value.length)),
        onValueChange = {
            typed = it
            if (it.text != value) onValueChange(it.text)
        },
        enabled = enabled,
        singleLine = true,
        textStyle = LocalTextStyle.current.copy(color = colors.text, fontSize = 16.sp),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = options,
        keyboardActions = if (onAction != null) KeyboardActions { onAction() } else KeyboardActions.Default,
        visualTransformation = transformation,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .semantics {
                contentDescription = label
                if (isError) error(label)
            },
        decorationBox = { field ->
            Row(
                Modifier
                    .heightIn(min = minHeight)
                    .lineBelow { if (isError) colors.danger else if (focused) colors.accent else colors.line },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).padding(horizontal = sides), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder != null) Line(placeholder, Modifier.clearAndSetSemantics {}, size = 16.sp, color = colors.muted)
                    field()
                }
                trailing?.invoke()
            }
        },
    )
}

/** Focuses a field and opens the keyboard, which only works once the window of a dialog has the focus. */
@Composable
internal fun Modifier.focusAtStart(): Modifier {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val hasWindowFocus = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(hasWindowFocus) {
        if (hasWindowFocus) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    return focusRequester(focus)
}

@Composable
internal fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean = true,
    isError: Boolean = false,
    onDone: (() -> Unit)? = null,
) {
    LineField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        enabled = enabled,
        isError = isError,
        keyboardType = KeyboardType.Password,
        onDone = onDone,
        transformation = PasswordVisualTransformation(),
    )
}

/** Title, content and text buttons at the bottom right. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppDialog(
    title: String,
    onDismiss: () -> Unit,
    actions: @Composable FlowRowScope.() -> Unit,
    sides: Dp = 20.dp,
    content: @Composable (ColumnScope.() -> Unit)? = null,
) {
    // Since Android 15 the window is not made smaller for the keyboard any more, and the buttons would be behind it.
    val properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    Dialog(onDismissRequest = onDismiss, properties = properties) {
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(20.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .background(colors.up)
                .border(1.dp, colors.line),
        ) {
            Line(
                title,
                Modifier.padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 10.dp).semantics { heading() },
                size = 17.sp,
                weight = FontWeight.Bold,
                maxLines = 2,
            )
            if (content != null) Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = sides, top = 4.dp, end = sides, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                content = content,
            )
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                content = actions,
            )
        }
    }
}

@Composable
internal fun ConfirmDialog(title: String, confirmLabel: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppDialog(
        title = title,
        onDismiss = onDismiss,
        actions = {
            TextAction("Cancel", onDismiss, color = colors.muted)
            TextAction(
                confirmLabel,
                color = colors.danger,
                onClick = {
                    onDismiss()
                    onConfirm()
                },
            )
        },
    )
}

@Composable
internal fun ErrorText(text: String, modifier: Modifier = Modifier) {
    Line(text, modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.danger, maxLines = 4)
}

/** Why a page could not be loaded. */
@Composable
internal fun LoadError(text: String, onRetry: () -> Unit) {
    Column(Modifier.padding(horizontal = inset, vertical = 40.dp)) {
        ErrorText(text)
        TextAction("Retry", onRetry, Modifier.offset(x = -TEXT_ACTION_SIDES))
    }
}

/** All there is to see when nothing can be saved at all. */
@Composable
internal fun StorageFull(themeMode: String, onRetry: () -> Unit) = OnritsuTheme(coverAccent = null, themeMode) {
    Box(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        LoadError(StorageFullException().message!!, onRetry)
    }
}

/** Progress of a background download or upload batch, shown while it runs. */
@Composable
internal fun TransferRow(verb: String, state: TransferState, onCancel: () -> Unit) {
    if (!state.isActive) return
    val colors = colors
    Row(Modifier.fillMaxWidth().padding(start = inset, end = inset - TEXT_ACTION_SIDES), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Line(transferLabel(verb, state.total, state.done, state.failed), size = 13.sp, digits = true)
            Box(
                Modifier.fillMaxWidth().heightIn(min = 2.dp).drawBehind {
                    drawRect(colors.idle)
                    val part = (state.done + state.failed).toFloat() / state.total.coerceAtLeast(1)
                    drawRect(colors.accent, size = Size(size.width * part, size.height))
                },
            )
        }
        TextAction("Cancel", onCancel, description = "Cancel ${verb.lowercase()}")
    }
}

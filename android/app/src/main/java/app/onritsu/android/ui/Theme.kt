package app.onritsu.android.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

private const val ACCENT_CHANGE_MS = 600

/** The curve of a CSS transition. */
private val ACCENT_EASING = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

/**
 * The same colors as in the web app. Everything follows [accent], which takes a moment to reach the color of
 * the next cover, so read colors while drawing where a whole list would change with them.
 */
@Stable
class OnritsuColors(val isDark: Boolean, private val accentState: State<Color>) {
    private val baseBg = if (isDark) Color(0xFF0C0E13) else Color(0xFFF6F8FB)
    private val baseUp = if (isDark) Color(0xFF141821) else Color(0xFFFFFFFF)
    private val baseHover = if (isDark) Color(0xFF1C2230) else Color(0xFFEDF1F7)

    val line = if (isDark) Color.White.copy(alpha = 0.08f) else Color(0xFF0F172A).copy(alpha = 0.11f)
    val text = if (isDark) Color(0xFFF2F4F8) else Color(0xFF101828)
    val muted = if (isDark) Color(0xFF98A2B3) else Color(0xFF475467)
    val idle = if (isDark) Color.White.copy(alpha = 0.20f) else Color(0xFF0F172A).copy(alpha = 0.18f)
    val heart = if (isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
    val danger = if (isDark) Color(0xFFFCA5A5) else Color(0xFFC81E1E)
    val onAccent = if (isDark) Color(0xFF091018) else Color.White

    val accent: Color get() = accentState.value
    val bg: Color get() = mixSrgb(baseBg, accent, 0.04f)
    val up: Color get() = mixSrgb(baseUp, accent, 0.08f)
    val hover: Color get() = mixSrgb(baseHover, accent, 0.13f)
    val soft: Color get() = accent.copy(alpha = 0.20f)

    /** Top of the gradient behind Now playing. */
    val glow: Color get() = mixSrgb(bg, accent, 0.22f)
}

private val LocalColors = staticCompositionLocalOf<OnritsuColors> { error("No OnritsuTheme") }

internal val colors: OnritsuColors
    @Composable @ReadOnlyComposable
    get() = LocalColors.current

/** True above 860 dp: the menu stays open and the player bar is tall. */
internal val LocalWide = staticCompositionLocalOf { false }

/** Tells Android the chosen theme, so that the app also starts in it. */
private fun Context.setNightMode(themeMode: String) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    getSystemService(UiModeManager::class.java).setApplicationNightMode(
        when (themeMode) {
            "dark" -> UiModeManager.MODE_NIGHT_YES
            "light" -> UiModeManager.MODE_NIGHT_NO
            else -> UiModeManager.MODE_NIGHT_AUTO // follows the system
        },
    )
}

/** Mixes the stored channels like CSS does. Compose's own lerp goes through another color space. */
internal fun mixSrgb(from: Color, to: Color, amount: Float): Color = Color(
    red = from.red + (to.red - from.red) * amount,
    green = from.green + (to.green - from.green) * amount,
    blue = from.blue + (to.blue - from.blue) * amount,
)

private val BaseText = TextStyle(
    fontSize = 15.sp,
    lineHeight = 1.4.em,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

private suspend fun MutableState<Color>.moveTo(target: Color) {
    val from = value
    // Runs in no time when animations are switched off in the system settings.
    if (from != target) {
        animate(0f, 1f, animationSpec = tween(ACCENT_CHANGE_MS, easing = ACCENT_EASING)) { part, _ ->
            value = mixSrgb(from, target, part)
        }
    }
}

/** Gives a page the accent of another cover than the playing one, null for the usual one. */
@Composable
internal fun PageAccent(coverAccent: Int?, content: @Composable () -> Unit) {
    val usual = colors
    val target = coverAccent?.let { Color(AccentColor.forTheme(it, usual.isDark)) }
    // Starts with its first color, only a change between two covers moves.
    val accent = remember(usual, target == null) { mutableStateOf(target ?: usual.accent) }
    val own = remember(accent) { OnritsuColors(usual.isDark, accent) }
    LaunchedEffect(accent, target) { if (target != null) accent.moveTo(target) }
    CompositionLocalProvider(LocalColors provides if (target == null) usual else own, content = content)
}

@Composable
fun OnritsuTheme(coverAccent: Int?, themeMode: String, content: @Composable () -> Unit) {
    // Read with every theme: enableEdgeToEdge() sets the colors of the system bars again whenever it changes.
    val systemIsDark = isSystemInDarkTheme()
    val darkTheme = if (themeMode == "system") systemIsDark else themeMode == "dark"
    val target = Color(AccentColor.forTheme(coverAccent, darkTheme))
    val accent = remember { mutableStateOf(target) }
    LaunchedEffect(target) { accent.moveTo(target) }
    val own = remember(darkTheme) { OnritsuColors(darkTheme, accent) }
    // For the few Material parts in use: the drawer, the sheet, ripples and text selection.
    val scheme = remember(target, darkTheme) {
        val base = if (darkTheme) darkColorScheme() else lightColorScheme()
        base.copy(primary = target, onPrimary = own.onAccent, surface = own.up, onSurface = own.text)
    }

    val view = LocalView.current
    LaunchedEffect(themeMode) { view.context.setNightMode(themeMode) }
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(colorScheme = scheme, typography = Typography(bodyLarge = BaseText)) {
        CompositionLocalProvider(
            LocalColors provides own,
            LocalContentColor provides own.text,
            LocalTextSelectionColors provides TextSelectionColors(target, target.copy(alpha = 0.4f)),
            content = content,
        )
    }
}

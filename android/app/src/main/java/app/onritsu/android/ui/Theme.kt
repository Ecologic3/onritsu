package app.onritsu.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val OnritsuBg = Color(0xFF0C0E13)
val OnritsuElevated = Color(0xFF141821)
val OnritsuHover = Color(0xFF1C2230)
val OnritsuDefaultAccent = Color(0xFF4CC9F0)
val OnritsuText = Color(0xFFF2F4F8)
val OnritsuMuted = Color(0xFF98A2B3)

@Composable
fun OnritsuTheme(
    accentColor: Color = OnritsuDefaultAccent,
    content: @Composable () -> Unit,
) {
    val scheme = darkColorScheme(
        primary = accentColor,
        onPrimary = Color(0xFF091018),
        secondary = accentColor.copy(alpha = 0.8f),
        background = OnritsuBg,
        onBackground = OnritsuText,
        surface = OnritsuElevated,
        onSurface = OnritsuText,
        surfaceVariant = OnritsuHover,
        onSurfaceVariant = OnritsuMuted,
        outline = Color.White.copy(alpha = 0.12f),
    )

    MaterialTheme(
        colorScheme = scheme,
        content = content,
    )
}

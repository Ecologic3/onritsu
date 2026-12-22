package app.onritsu.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val OnritsuBg = Color(0xFF0C0E13)
val OnritsuElevated = Color(0xFF141821)
val OnritsuHover = Color(0xFF1C2230)
val OnritsuDefaultAccent = Color(0xFF4CC9F0)
val OnritsuText = Color(0xFFF2F4F8)
val OnritsuMuted = Color(0xFF98A2B3)

val OnritsuLightBg = Color(0xFFF6F8FB)
val OnritsuLightElevated = Color(0xFFFFFFFF)
val OnritsuLightHover = Color(0xFFEDF1F7)
val OnritsuLightText = Color(0xFF101828)
val OnritsuLightMuted = Color(0xFF475467)

@Composable
fun OnritsuTheme(
    accentColor: Color = OnritsuDefaultAccent,
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) {
        darkColorScheme(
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
    } else {
        val lightAccent = if (accentColor == OnritsuDefaultAccent) Color(0xFF0284C7) else accentColor
        lightColorScheme(
            primary = lightAccent,
            onPrimary = Color.White,
            secondary = lightAccent.copy(alpha = 0.85f),
            background = OnritsuLightBg,
            onBackground = OnritsuLightText,
            surface = OnritsuLightElevated,
            onSurface = OnritsuLightText,
            surfaceVariant = OnritsuLightHover,
            onSurfaceVariant = OnritsuLightMuted,
            outline = Color(0xFF0F172A).copy(alpha = 0.14f),
        )
    }

    MaterialTheme(
        colorScheme = scheme,
        content = content,
    )
}

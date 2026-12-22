package app.onritsu.android.ui

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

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
            primaryContainer = accentColor.copy(alpha = 0.20f),
            onPrimaryContainer = accentColor,
            secondary = accentColor.copy(alpha = 0.85f),
            onSecondary = Color(0xFF091018),
            secondaryContainer = accentColor.copy(alpha = 0.18f),
            onSecondaryContainer = accentColor,
            tertiary = accentColor,
            onTertiary = Color(0xFF091018),
            background = OnritsuBg,
            onBackground = OnritsuText,
            surface = OnritsuElevated,
            onSurface = OnritsuText,
            surfaceVariant = OnritsuHover,
            onSurfaceVariant = OnritsuMuted,
            surfaceContainerLowest = OnritsuBg,
            surfaceContainerLow = OnritsuBg,
            surfaceContainer = OnritsuElevated,
            surfaceContainerHigh = OnritsuHover,
            surfaceContainerHighest = Color(0xFF232B3D),
            outline = Color.White.copy(alpha = 0.14f),
            outlineVariant = Color.White.copy(alpha = 0.08f),
        )
    } else {
        val lightAccent = if (accentColor == OnritsuDefaultAccent) Color(0xFF0284C7) else accentColor
        lightColorScheme(
            primary = lightAccent,
            onPrimary = Color.White,
            primaryContainer = lightAccent.copy(alpha = 0.15f),
            onPrimaryContainer = lightAccent,
            secondary = lightAccent.copy(alpha = 0.85f),
            onSecondary = Color.White,
            secondaryContainer = lightAccent.copy(alpha = 0.14f),
            onSecondaryContainer = lightAccent,
            tertiary = lightAccent,
            onTertiary = Color.White,
            background = OnritsuLightBg,
            onBackground = OnritsuLightText,
            surface = OnritsuLightElevated,
            onSurface = OnritsuLightText,
            surfaceVariant = OnritsuLightHover,
            onSurfaceVariant = OnritsuLightMuted,
            surfaceContainerLowest = OnritsuLightElevated,
            surfaceContainerLow = OnritsuLightBg,
            surfaceContainer = OnritsuLightElevated,
            surfaceContainerHigh = OnritsuLightHover,
            surfaceContainerHighest = Color(0xFFE2E8F0),
            outline = Color(0xFF0F172A).copy(alpha = 0.16f),
            outlineVariant = Color(0xFF0F172A).copy(alpha = 0.08f),
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = scheme,
        content = content,
    )
}

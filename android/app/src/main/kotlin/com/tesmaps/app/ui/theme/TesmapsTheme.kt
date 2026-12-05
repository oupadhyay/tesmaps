package com.tesmaps.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object TesmapsColors {
    val Background = Color(0xFF0A0A0A)
    val Surface = Color(0xFF171717)
    val SurfaceElevated = Color(0xFF1F1F22)
    val Hairline = Color(0xFF2A2A2E)
    val TextPrimary = Color(0xFFF4F4F6)
    val TextSecondary = Color(0xFF9CA3AF)
    val TextMuted = Color(0xFF6B7280)
    val AccentBlue = Color(0xFF3E6AE1)
    val StatusGreen = Color(0xFF22C55E)
    val StatusAmber = Color(0xFFF59E0B)
    val StatusRed = Color(0xFFEF4444)
    val StatusOff = Color(0xFF4B5563)
}

private val TesmapsDarkScheme = darkColorScheme(
    primary = TesmapsColors.AccentBlue,
    onPrimary = Color.White,
    background = TesmapsColors.Background,
    onBackground = TesmapsColors.TextPrimary,
    surface = TesmapsColors.Surface,
    onSurface = TesmapsColors.TextPrimary,
    surfaceVariant = TesmapsColors.SurfaceElevated,
    onSurfaceVariant = TesmapsColors.TextSecondary,
    outline = TesmapsColors.Hairline,
    error = TesmapsColors.StatusRed,
    onError = Color.White,
)

@Composable
fun TesmapsTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TesmapsDarkScheme,
        content = content,
    )
}

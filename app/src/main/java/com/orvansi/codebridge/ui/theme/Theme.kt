package com.orvansi.codebridge.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object BridgeColors {
    val Void = Color(0xFF09090B)
    val Surface = Color(0xFF111114)
    val SurfaceElevated = Color(0xFF18181B)
    val Border = Color(0xFF27272A)
    val BorderStrong = Color(0xFF3F3F46)
    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)
    val Emerald = Color(0xFF22C55E)
    val EmeraldBg = Color(0xFF0D2818)
    val Amber = Color(0xFFF59E0B)
    val AmberBg = Color(0xFF2A1C07)
    val Red = Color(0xFFEF4444)
    val RedBg = Color(0xFF2B0E0E)
}

private val DarkIndustrialScheme = darkColorScheme(
    primary = BridgeColors.Emerald,
    onPrimary = Color(0xFF052E16),
    secondary = BridgeColors.Amber,
    onSecondary = Color(0xFF1C1917),
    background = BridgeColors.Void,
    onBackground = BridgeColors.TextPrimary,
    surface = BridgeColors.Surface,
    onSurface = BridgeColors.TextPrimary,
    surfaceVariant = BridgeColors.SurfaceElevated,
    onSurfaceVariant = BridgeColors.TextSecondary,
    outline = BridgeColors.Border,
    error = BridgeColors.Red,
    onError = Color.White
)

@Composable
fun OrvansiBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkIndustrialScheme,
        content = content
    )
}

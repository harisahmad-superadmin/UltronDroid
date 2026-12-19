package com.ultrondroid.assistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object UltronColors {
    val DeepVoid = Color(0xFF0A0A0D)
    val SurfaceCard = Color(0xFF121218)
    val SurfaceElevated = Color(0xFF1A1A22)
    val CoreRed = Color(0xFFFF1744)
    val BrightRed = Color(0xFFFF5252)
    val DarkCrimson = Color(0xFF4A000A)
    val GlowRed = Color(0x80FF002B)
    val BorderCrimson = Color(0xFF3A1219)
    val TextPrimary = Color(0xFFF3F4F6)
    val TextSecondary = Color(0xFF9CA3AF)
    val NominalGreen = Color(0xFF22C55E)
    val WarningAmber = Color(0xFFF59E0B)
}

private val UltronDarkScheme = darkColorScheme(
    primary = UltronColors.CoreRed,
    onPrimary = Color.White,
    primaryContainer = UltronColors.DarkCrimson,
    onPrimaryContainer = UltronColors.BrightRed,
    secondary = UltronColors.BrightRed,
    onSecondary = Color.White,
    background = UltronColors.DeepVoid,
    onBackground = UltronColors.TextPrimary,
    surface = UltronColors.SurfaceCard,
    onSurface = UltronColors.TextPrimary,
    surfaceVariant = UltronColors.SurfaceElevated,
    onSurfaceVariant = UltronColors.TextSecondary,
    outline = UltronColors.BorderCrimson,
    error = UltronColors.BrightRed
)

private val UltronTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        letterSpacing = 1.2.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        letterSpacing = 0.4.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        letterSpacing = 0.8.sp
    )
)

@Composable
fun UltronDroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = UltronDarkScheme,
        typography = UltronTypography,
        content = content
    )
}

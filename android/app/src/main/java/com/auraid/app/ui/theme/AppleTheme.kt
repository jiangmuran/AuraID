package com.auraid.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Apple iOS 18 / visionOS Dark HIG Palette & Squircle Design Tokens.
 * Strictly avoids pill/capsule widgets in favor of refined continuous squircle geometry.
 */
object AppleColors {
    val Background = Color(0xFF000000)
    val GroupedBackground = Color(0xFF0A0A0C)
    val SurfaceElevated = Color(0xFF1C1C1E)
    val SurfaceSecondary = Color(0xFF2C2C2E)
    val SurfaceGlass = Color(0xD618181B)
    val SurfaceGlassLight = Color(0xB8242428)
    val HairlineBorder = Color(0x26FFFFFF)
    val Separator = Color(0xFF38383A)

    val LabelPrimary = Color(0xFFFFFFFF)
    val LabelSecondary = Color(0xFFA1A1A6)
    val LabelTertiary = Color(0xFF6E6E73)

    val SystemBlue = Color(0xFF0A84FF)
    val SystemGreen = Color(0xFF30D158)
    val CameraGold = Color(0xFFFFD60A)
    val SystemOrange = Color(0xFFFF9F0A)
    val SystemRed = Color(0xFFFF453A)
}

object AppleShapes {
    val Control = RoundedCornerShape(12.dp)
    val Card = RoundedCornerShape(16.dp)
    val Tile = RoundedCornerShape(13.dp)
    val Sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val FloatingCard = RoundedCornerShape(20.dp)
    val Portrait = RoundedCornerShape(16.dp)
    val MiniPortrait = RoundedCornerShape(11.dp)
}

val TabularNumStyle = TextStyle(fontFeatureSettings = "tnum")

private val AppleDarkScheme = darkColorScheme(
    primary = AppleColors.SystemBlue,
    onPrimary = Color.White,
    secondary = AppleColors.SystemGreen,
    onSecondary = Color.Black,
    background = AppleColors.Background,
    onBackground = AppleColors.LabelPrimary,
    surface = AppleColors.SurfaceElevated,
    onSurface = AppleColors.LabelPrimary,
    surfaceVariant = AppleColors.SurfaceSecondary,
    onSurfaceVariant = AppleColors.LabelSecondary,
    error = AppleColors.SystemRed,
    outline = AppleColors.Separator
)

private val AppleTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.5).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.4).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.25).sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.15).sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.1).sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.1.sp
    )
)

@Composable
fun AuraAppleTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AppleDarkScheme,
        typography = AppleTypography,
        shapes = Shapes(
            small = AppleShapes.Control,
            medium = AppleShapes.Card,
            large = AppleShapes.FloatingCard
        ),
        content = content
    )
}

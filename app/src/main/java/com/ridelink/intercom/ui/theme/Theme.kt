package com.ridelink.intercom.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Direct-access palette for custom high-contrast components. */
object RideLinkPalette {
    val Background = Color(0xFF07090B)
    val Panel = Color(0xFF0F141A)
    val PanelHigh = Color(0xFF161E27)
    val Stroke = Color(0xFF27323D)
    val Accent = Color(0xFFFF7A1A)
    val AccentSoft = Color(0xFFFFB37A)
    val Ok = Color(0xFF5BE37D)
    val Info = Color(0xFF5CC8FF)
    val Danger = Color(0xFFFF5C5C)
    val Warn = Color(0xFFFFC857)
    val TextPrimary = Color(0xFFF2F5F7)
    val TextSecondary = Color(0xFFA7B3BF)
    val TextMuted = Color(0xFF7C8996)
}

private val RideLinkColorScheme = darkColorScheme(
    primary = RideLinkPalette.Accent,
    onPrimary = Color(0xFF1B0C00),
    primaryContainer = Color(0xFF3B1B04),
    onPrimaryContainer = Color(0xFFFFD8BC),
    secondary = RideLinkPalette.Ok,
    onSecondary = Color(0xFF00210A),
    secondaryContainer = Color(0xFF0E3318),
    onSecondaryContainer = Color(0xFFB9F5C7),
    tertiary = RideLinkPalette.Info,
    onTertiary = Color(0xFF00243A),
    background = RideLinkPalette.Background,
    onBackground = RideLinkPalette.TextPrimary,
    surface = RideLinkPalette.Panel,
    onSurface = RideLinkPalette.TextPrimary,
    surfaceVariant = RideLinkPalette.PanelHigh,
    onSurfaceVariant = RideLinkPalette.TextSecondary,
    outline = RideLinkPalette.Stroke,
    outlineVariant = Color(0xFF1C252E),
    error = RideLinkPalette.Danger,
    onError = Color(0xFF2A0000),
    errorContainer = Color(0xFF4A0E0E),
    onErrorContainer = Color(0xFFFFD5D5),
    surfaceContainer = Color(0xFF111820),
    surfaceContainerLow = Color(0xFF0C1117),
    surfaceContainerHigh = Color(0xFF17202A),
    surfaceContainerHighest = Color(0xFF1D2833),
)

private val RideLinkTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 32.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 31.sp,
        letterSpacing = (-0.25).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.4.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.6.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.9.sp,
    ),
)

@Composable
fun RideLinkTheme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    // The app is dark-mode first by design: night riding, minimal glare.
    MaterialTheme(
        colorScheme = RideLinkColorScheme,
        typography = RideLinkTypography,
        content = content,
    )
}

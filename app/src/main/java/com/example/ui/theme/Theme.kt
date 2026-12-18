package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = CyanElectric,
    onPrimary = Color(0xFF042030),
    primaryContainer = Color(0xFF0C354D),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = AmberSignal,
    onSecondary = Color(0xFF2E1B00),
    secondaryContainer = Color(0xFF452A04),
    onSecondaryContainer = Color(0xFFFDE68A),
    tertiary = EmeraldWifi,
    onTertiary = Color(0xFF032813),
    tertiaryContainer = Color(0xFF0C3E22),
    onTertiaryContainer = Color(0xFFBBF7D0),
    error = RoseError,
    onError = Color(0xFF380410),
    errorContainer = Color(0xFF4C0D1B),
    onErrorContainer = Color(0xFFFECDD3),
    background = ConsoleBgDark,
    onBackground = Color(0xFFE2E8F0),
    surface = GlassCardFill.copy(alpha = 0.68f),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = GlassCardElevatedFill.copy(alpha = 0.56f),
    onSurfaceVariant = SlateMutedDark,
    outline = GlassCardBorderBright.copy(alpha = 0.34f),
)

private val LightColorScheme = lightColorScheme(
    primary = CyanDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF082F49),
    secondary = AmberDeep,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFEF3C7),
    onSecondaryContainer = Color(0xFF451A03),
    tertiary = EmeraldDeep,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDCFCE7),
    onTertiaryContainer = Color(0xFF052E16),
    error = RoseDeep,
    onError = Color.White,
    errorContainer = Color(0xFFFFE4E6),
    onErrorContainer = Color(0xFF4C0519),
    background = ConsoleBgLight,
    onBackground = Color(0xFF0F172A),
    surface = ConsoleSurfaceLight,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = ConsoleSurfaceVariantLight,
    onSurfaceVariant = SlateMutedLight,
    outline = ConsoleOutlineLight,
)

@Composable
fun UsbSwitcherTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else DarkColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        content = content,
    )
}

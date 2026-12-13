package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val OpticaDarkColorScheme = darkColorScheme(
    primary = OpticaDarkGold,
    onPrimary = OpticaDarkOnGold,
    primaryContainer = OpticaDarkGoldContainer,
    onPrimaryContainer = OpticaDarkOnGoldContainer,
    secondary = OpticaDarkBlue,
    onSecondary = OpticaDarkOnBlue,
    secondaryContainer = OpticaDarkBlueContainer,
    onSecondaryContainer = OpticaDarkOnBlueContainer,
    tertiary = OpticaDarkGreen,
    onTertiary = OpticaDarkOnGreen,
    tertiaryContainer = OpticaDarkGreenContainer,
    onTertiaryContainer = OpticaDarkOnGreenContainer,
    background = OpticaDarkBackground,
    onBackground = OpticaDarkTextPrimary,
    surface = OpticaDarkSurface,
    onSurface = OpticaDarkTextPrimary,
    surfaceVariant = OpticaDarkSurfaceContainer,
    onSurfaceVariant = OpticaDarkTextSecondary,
    surfaceContainerLowest = OpticaDarkBackground,
    surfaceContainerLow = OpticaDarkSurfaceLow,
    surfaceContainer = OpticaDarkSurfaceContainer,
    surfaceContainerHigh = OpticaDarkSurfaceHigh,
    outline = OpticaDarkBorder,
    outlineVariant = OpticaDarkBorder.copy(alpha = 0.65f),
    error = OpticaDarkRed,
    onError = OpticaDarkOnRed,
    errorContainer = OpticaDarkRedContainer,
    onErrorContainer = OpticaDarkOnRedContainer,
)

private val OpticaLightColorScheme = lightColorScheme(
    primary = OpticaLightGold,
    onPrimary = OpticaLightOnGold,
    primaryContainer = OpticaLightGoldContainer,
    onPrimaryContainer = OpticaLightOnGoldContainer,
    secondary = OpticaLightBlue,
    onSecondary = OpticaLightOnBlue,
    secondaryContainer = OpticaLightBlueContainer,
    onSecondaryContainer = OpticaLightOnBlueContainer,
    tertiary = OpticaLightGreen,
    onTertiary = OpticaLightOnGreen,
    tertiaryContainer = OpticaLightGreenContainer,
    onTertiaryContainer = OpticaLightOnGreenContainer,
    background = OpticaLightBackground,
    onBackground = OpticaLightTextPrimary,
    surface = OpticaLightSurface,
    onSurface = OpticaLightTextPrimary,
    surfaceVariant = OpticaLightSurfaceContainer,
    onSurfaceVariant = OpticaLightTextSecondary,
    surfaceContainerLowest = OpticaLightSurfaceLow,
    surfaceContainerLow = OpticaLightBackground,
    surfaceContainer = OpticaLightSurfaceContainer,
    surfaceContainerHigh = OpticaLightSurfaceHigh,
    outline = OpticaLightBorder,
    outlineVariant = OpticaLightBorder.copy(alpha = 0.65f),
    error = OpticaLightRed,
    onError = OpticaLightOnRed,
    errorContainer = OpticaLightRedContainer,
    onErrorContainer = OpticaLightOnRedContainer,
)

private val OpticaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun OpticaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) OpticaDarkColorScheme else OpticaLightColorScheme,
        typography = OpticaTypography,
        shapes = OpticaShapes,
        content = content,
    )
}

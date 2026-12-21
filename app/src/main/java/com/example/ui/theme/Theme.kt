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
    primary = OpticaDarkVermilion,
    onPrimary = OpticaDarkOnVermilion,
    primaryContainer = OpticaDarkVermilionContainer,
    onPrimaryContainer = OpticaDarkOnVermilionContainer,
    secondary = OpticaDarkSilver,
    onSecondary = OpticaDarkOnSilver,
    secondaryContainer = OpticaDarkSilverContainer,
    onSecondaryContainer = OpticaDarkOnSilverContainer,
    tertiary = OpticaDarkBrass,
    onTertiary = OpticaDarkOnBrass,
    tertiaryContainer = OpticaDarkBrassContainer,
    onTertiaryContainer = OpticaDarkOnBrassContainer,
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
    outlineVariant = OpticaDarkBorder.copy(alpha = 0.55f),
    error = OpticaDarkError,
    onError = OpticaDarkOnError,
    errorContainer = OpticaDarkErrorContainer,
    onErrorContainer = OpticaDarkOnErrorContainer,
)

private val OpticaLightColorScheme = lightColorScheme(
    primary = OpticaLightVermilion,
    onPrimary = OpticaLightOnVermilion,
    primaryContainer = OpticaLightVermilionContainer,
    onPrimaryContainer = OpticaLightOnVermilionContainer,
    secondary = OpticaLightSilver,
    onSecondary = OpticaLightOnSilver,
    secondaryContainer = OpticaLightSilverContainer,
    onSecondaryContainer = OpticaLightOnSilverContainer,
    tertiary = OpticaLightBrass,
    onTertiary = OpticaLightOnBrass,
    tertiaryContainer = OpticaLightBrassContainer,
    onTertiaryContainer = OpticaLightOnBrassContainer,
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
    outlineVariant = OpticaLightBorder.copy(alpha = 0.55f),
    error = OpticaLightError,
    onError = OpticaLightOnError,
    errorContainer = OpticaLightErrorContainer,
    onErrorContainer = OpticaLightOnErrorContainer,
)

private val OpticaShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(26.dp),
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

package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val OpticaDarkColorScheme = darkColorScheme(
    primary = OpticaAmber,
    onPrimary = OpticaOnAmber,
    primaryContainer = OpticaAmberContainer,
    onPrimaryContainer = OpticaOnAmberContainer,
    secondary = OpticaCyan,
    onSecondary = OpticaOnCyan,
    secondaryContainer = OpticaCyanContainer,
    onSecondaryContainer = OpticaOnCyanContainer,
    tertiary = OpticaEmerald,
    onTertiary = OpticaOnEmerald,
    tertiaryContainer = OpticaEmeraldContainer,
    onTertiaryContainer = OpticaOnEmeraldContainer,
    background = OpticaObsidian,
    onBackground = OpticaTextPrimary,
    surface = OpticaGraphite,
    onSurface = OpticaTextPrimary,
    surfaceVariant = OpticaSlate,
    onSurfaceVariant = OpticaTextSecondary,
    surfaceContainerLowest = OpticaObsidian,
    surfaceContainerLow = OpticaGraphite,
    surfaceContainer = OpticaSlate,
    surfaceContainerHigh = OpticaSlateElevated,
    outline = OpticaBorder,
    outlineVariant = OpticaBorder.copy(alpha = 0.6f),
    error = OpticaCrimson,
    onError = OpticaOnCrimson,
    errorContainer = OpticaCrimsonContainer,
    onErrorContainer = OpticaOnCrimsonContainer,
)

private val OpticaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun OpticaTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = OpticaDarkColorScheme,
        typography = OpticaTypography,
        shapes = OpticaShapes,
        content = content,
    )
}

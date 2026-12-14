package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.camera.OpticaUiState
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private data class RulerLandmark(
    val normalizedPos: Float,
    val label: String,
    val value: Float,
)

/**
 * HyperOS-style transparent moving scale ruler for Portrait aperture (f/1.4 .. f/16).
 * Zero opaque card background: shows a minimal translucent f-stop pill when idle,
 * and reveals a transparent scrolling tick-mark ruler with key f-stop labels while adjusting,
 * automatically fading back down 1.4s after release.
 */
@Composable
fun HyperOsApertureControl(
    apertureFStop: Float,
    onApertureChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    var isAdjusting by remember { mutableStateOf(false) }
    var lastInteractionTick by remember { mutableStateOf(0L) }

    LaunchedEffect(isAdjusting, lastInteractionTick) {
        if (isAdjusting) {
            delay(1450L)
            isAdjusting = false
        }
    }

    val fStops = remember { listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f, 11f, 16f) }
    val minF = 1.4f
    val maxF = 16f
    val logMin = remember { ln(minF.toDouble()) }
    val logMax = remember { ln(maxF.toDouble()) }

    val normalized = ((ln(apertureFStop.coerceIn(minF, maxF).toDouble()) - logMin) / (logMax - logMin))
        .toFloat()
        .coerceIn(0f, 1f)

    val landmarks = remember {
        fStops.map { f ->
            val pos = ((ln(f.toDouble()) - logMin) / (logMax - logMin)).toFloat().coerceIn(0f, 1f)
            val txt = if (f >= 10f) "${f.roundToInt()}" else String.format(Locale.US, "%.1f", f)
            RulerLandmark(pos, txt, f)
        }
    }

    val latestAperture by rememberUpdatedState(apertureFStop)
    val latestOnChange by rememberUpdatedState(onApertureChange)

    Column(
        modifier = modifier.widthIn(max = 320.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedVisibility(
            visible = isAdjusting,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(320)),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = String.format(Locale.US, "f/%.1f", apertureFStop),
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    style = TextStyle(
                        shadow = Shadow(Color.Black.copy(alpha = 0.75f), Offset(0f, 1.5f), 4f),
                    ),
                )
                Spacer(modifier = Modifier.height(4.dp))
                HyperOsTransparentRulerCanvas(
                    normalizedValue = normalized,
                    landmarks = landmarks,
                    showLabels = isAdjusting,
                    accentColor = MaterialTheme.colorScheme.primary,
                    onDeltaNormalized = { deltaNorm ->
                        isAdjusting = true
                        lastInteractionTick = System.nanoTime()
                        val curNorm = ((ln(latestAperture.coerceIn(minF, maxF).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                        val nextNorm = (curNorm + deltaNorm).coerceIn(0f, 1f)
                        val nextF = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                        latestOnChange(nextF)
                    },
                    onInteractionStart = {
                        isAdjusting = true
                        lastInteractionTick = System.nanoTime()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .testTag("portrait_aperture_slider"),
                )
            }
        }

        if (!isAdjusting) {
            Surface(
                color = Color.Black.copy(alpha = 0.34f),
                shape = CircleShape,
                border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.22f)),
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        isAdjusting = true
                        lastInteractionTick = System.nanoTime()
                    }
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                isAdjusting = true
                                lastInteractionTick = System.nanoTime()
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                lastInteractionTick = System.nanoTime()
                                val deltaNorm = -dragAmount / 480f
                                val curNorm = ((ln(latestAperture.coerceIn(minF, maxF).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                                val nextNorm = (curNorm + deltaNorm).coerceIn(0f, 1f)
                                val nextF = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                                latestOnChange(nextF)
                            },
                        )
                    }
                    .testTag("portrait_aperture_slider"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BlurOn,
                        contentDescription = "Ouverture bokeh",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = String.format(Locale.US, "f/%.1f", apertureFStop),
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/**
 * HyperOS-style transparent sliding scale ruler for continuous optical/digital zoom.
 * - Includes Macro on full zoom-out when available
 * - Completely transparent over the viewfinder (no card box)
 * - Displays key zoom landmarks while sliding/pinching and fades cleanly after settling
 * - Keeps manual lens pill strip out of the viewfinder (moved into the bottom pull-up drawer)
 */
@Composable
fun HyperOsZoomControl(
    selectedCameraId: String?,
    isFrontSelected: Boolean,
    hasMacroLens: Boolean,
    hasUwLens: Boolean,
    has2xLens: Boolean,
    has5xLens: Boolean,
    globalZoom: Float,
    minZoom: Float,
    maxZoom: Float,
    isZoomActive: Boolean,
    isRulerExpanded: Boolean,
    onToggleRuler: (Boolean) -> Unit,
    onContinuousZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val safeMin = minZoom.coerceAtLeast(0.4f)
    val safeMax = maxZoom.coerceAtLeast(safeMin + 0.5f)
    val logMin = remember(safeMin) { ln(safeMin.toDouble()) }
    val logMax = remember(safeMax) { ln(safeMax.toDouble()) }

    val clampedZoom = globalZoom.coerceIn(safeMin, safeMax)
    val normalized = remember(clampedZoom, safeMin, safeMax) {
        ((ln(clampedZoom.toDouble()) - logMin) / (logMax - logMin))
            .toFloat()
            .coerceIn(0f, 1f)
    }

    val landmarks = remember(safeMin, safeMax, isFrontSelected, hasMacroLens, hasUwLens, has2xLens, has5xLens) {
        val candidates = if (isFrontSelected) {
            listOf(1.0f, 1.5f, 2.0f)
        } else {
            buildList {
                if (hasMacroLens && safeMin <= 0.45f) add(OpticaUiState.MACRO_ZOOM_VALUE)
                if (hasUwLens && safeMin <= 0.65f) add(0.6f)
                add(1.0f)
                if (has2xLens || safeMax >= 2.0f) add(2.0f)
                if (has5xLens || safeMax >= 5.0f) add(5.0f)
                if (safeMax >= 10.0f) add(10.0f)
                if (safeMax >= 20.0f) add(20.0f)
                if (safeMax >= 50.0f) add(50.0f)
            }
        }
        candidates
            .filter { it in safeMin..safeMax }
            .distinct()
            .map { value ->
                val pos = ((ln(value.toDouble()) - logMin) / (logMax - logMin)).toFloat().coerceIn(0f, 1f)
                val label = if (hasMacroLens && abs(value - OpticaUiState.MACRO_ZOOM_VALUE) < 0.05f) {
                    "M"
                } else {
                    formatZoomBadge(value, showSuffix = false)
                }
                RulerLandmark(pos, label, value)
            }
    }

    val latestZoom by rememberUpdatedState(clampedZoom)
    val latestOnZoom by rememberUpdatedState(onContinuousZoomChange)
    val isMacro = !isFrontSelected && (selectedCameraId == "4" || (hasMacroLens && globalZoom < 0.49f))
    val activeZoomLabel = if (isMacro) "Macro" else formatZoomBadge(clampedZoom, showSuffix = true)

    val showRuler = isRulerExpanded || isZoomActive
    val labelAlpha by animateFloatAsState(
        targetValue = if (showRuler) 1f else 0f,
        animationSpec = tween(220),
        label = "zoom_key_numbers_alpha",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedVisibility(
            visible = showRuler,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(280)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 360.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = activeZoomLabel,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    style = TextStyle(
                        shadow = Shadow(Color.Black.copy(alpha = 0.78f), Offset(0f, 1.5f), 5f),
                    ),
                )
                Spacer(modifier = Modifier.height(2.dp))
                HyperOsTransparentRulerCanvas(
                    normalizedValue = normalized,
                    landmarks = landmarks,
                    showLabels = labelAlpha > 0.05f,
                    accentColor = MaterialTheme.colorScheme.primary,
                    onDeltaNormalized = { deltaNorm ->
                        val curNorm = ((ln(latestZoom.coerceIn(safeMin, safeMax).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                        val nextNorm = (curNorm + deltaNorm).coerceIn(0f, 1f)
                        val nextZoom = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                        latestOnZoom(nextZoom)
                    },
                    onInteractionStart = {
                        onToggleRuler(true)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("continuous_zoom_slider"),
                )
            }
        }

        if (!showRuler) {
            // Sleek single transparent zoom badge when idle; tap or drag horizontally to slide HyperOS ruler
            Surface(
                color = Color.Black.copy(alpha = 0.34f),
                shape = CircleShape,
                border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.22f)),
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
                    .clip(CircleShape)
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleRuler(true)
                    }
                    .pointerInput(safeMin, safeMax) {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                onToggleRuler(true)
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                val curNorm = ((ln(latestZoom.coerceIn(safeMin, safeMax).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                                val nextNorm = (curNorm - dragAmount / 520f).coerceIn(0f, 1f)
                                val nextZoom = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                                latestOnZoom(nextZoom)
                            },
                        )
                    }
                    .testTag("zoom_pill_toggle"),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = activeZoomLabel,
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun HyperOsTransparentRulerCanvas(
    normalizedValue: Float,
    landmarks: List<RulerLandmark>,
    showLabels: Boolean,
    accentColor: Color,
    onDeltaNormalized: (Float) -> Unit,
    onInteractionStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    var lastHapticLandmark by remember { mutableFloatStateOf(-1f) }
    val latestOnDelta by rememberUpdatedState(onDeltaNormalized)
    val latestOnStart by rememberUpdatedState(onInteractionStart)

    LaunchedEffect(normalizedValue, landmarks) {
        val hit = landmarks.firstOrNull { abs(it.normalizedPos - normalizedValue) < 0.012f }
        if (hit != null && abs(hit.value - lastHapticLandmark) > 0.01f) {
            lastHapticLandmark = hit.value
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        } else if (hit == null) {
            lastHapticLandmark = -1f
        }
    }

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { latestOnStart() },
                    onHorizontalDrag = { _, dragAmount ->
                        val trackPx = (size.width * 1.45f).coerceAtLeast(360f)
                        latestOnDelta(-dragAmount / trackPx)
                    },
                )
            },
    ) {
        val centerX = size.width / 2f
        val scaleSpanPx = size.width * 1.35f
        val offsetPx = -normalizedValue * scaleSpanPx
        val totalTicks = 48

        // Fine scrolling tick marks
        for (i in 0..totalTicks) {
            val tickNorm = i.toFloat() / totalTicks.toFloat()
            val x = centerX + tickNorm * scaleSpanPx + offsetPx
            if (x < 0f || x > size.width) continue

            val distRatio = (abs(x - centerX) / (size.width / 2f)).coerceIn(0f, 1f)
            val edgeAlpha = (1f - distRatio * distRatio).coerceIn(0f, 1f)
            val isMajor = i % 6 == 0
            val tickHeight = if (isMajor) 14.dp.toPx() else 8.dp.toPx()
            val topY = 2.dp.toPx() + (14.dp.toPx() - tickHeight)

            // Shadow for legibility over bright scenes without any background card
            drawLine(
                color = Color.Black.copy(alpha = 0.35f * edgeAlpha),
                start = Offset(x + 0.8f, topY + 0.8f),
                end = Offset(x + 0.8f, topY + tickHeight + 0.8f),
                strokeWidth = if (isMajor) 1.6.dp.toPx() else 1.dp.toPx(),
            )
            drawLine(
                color = Color.White.copy(alpha = (if (isMajor) 0.86f else 0.45f) * edgeAlpha),
                start = Offset(x, topY),
                end = Offset(x, topY + tickHeight),
                strokeWidth = if (isMajor) 1.5.dp.toPx() else 1.dp.toPx(),
            )
        }

        // Key landmark labels that appear during zooming and vanish afterward
        if (showLabels) {
            landmarks.forEach { lm ->
                val x = centerX + lm.normalizedPos * scaleSpanPx + offsetPx
                if (x in 16f..(size.width - 16f)) {
                    val distRatio = (abs(x - centerX) / (size.width / 2f)).coerceIn(0f, 1f)
                    val edgeAlpha = (1f - distRatio * distRatio).coerceIn(0f, 1f)
                    val isNearCenter = abs(x - centerX) < 12.dp.toPx()
                    val textColor = if (isNearCenter) accentColor else Color.White.copy(alpha = 0.88f * edgeAlpha)
                    val layout = textMeasurer.measure(
                        text = lm.label,
                        style = TextStyle(
                            color = textColor,
                            fontSize = if (isNearCenter) 11.5.sp else 10.5.sp,
                            fontWeight = if (isNearCenter) FontWeight.Bold else FontWeight.Medium,
                            shadow = Shadow(Color.Black.copy(alpha = 0.75f * edgeAlpha), Offset(0f, 1f), 3f),
                        ),
                    )
                    drawText(
                        textLayoutResult = layout,
                        topLeft = Offset(x - layout.size.width / 2f, 20.dp.toPx()),
                    )
                }
            }
        }

        // Fixed center HyperOS indicator needle
        val needleTop = 0.dp.toPx()
        val needleBot = 18.dp.toPx()
        drawLine(
            color = Color.Black.copy(alpha = 0.45f),
            start = Offset(centerX + 0.8f, needleTop + 0.8f),
            end = Offset(centerX + 0.8f, needleBot + 0.8f),
            strokeWidth = 2.4.dp.toPx(),
        )
        drawLine(
            color = accentColor,
            start = Offset(centerX, needleTop),
            end = Offset(centerX, needleBot),
            strokeWidth = 2.2.dp.toPx(),
        )
    }
}

fun formatZoomBadge(zoom: Float, showSuffix: Boolean): String {
    val rounded = (zoom * 10f).roundToInt() / 10f
    val text = if (abs(rounded - rounded.roundToInt()) < 0.05f && rounded >= 1f) {
        "${rounded.roundToInt()}"
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
    return if (showSuffix) "${text}x" else text
}

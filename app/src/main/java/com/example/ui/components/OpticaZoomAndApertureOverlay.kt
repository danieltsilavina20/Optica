package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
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
    val focalLabel: String,
    val value: Float,
)

private val LeicaInk = Color(0xFFECE9E2)
private val LeicaMuted = Color(0xFF9E9A92)
private val LeicaObsidianGlass = Color(0xFF101012).copy(alpha = 0.56f)

/**
 * Modern Leica-styled aperture ruler for Portrait mode (f/1.4 .. f/8.0).
 * Keeps a calm matte-obsidian pill when idle and smoothly expands into a
 * curved precision tick ruler with spring physics while adjusting.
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
            delay(1600L)
            isAdjusting = false
        }
    }

    val fStops = remember { listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f) }
    val minF = 1.4f
    val maxF = 8.0f
    val logMin = remember { ln(minF.toDouble()) }
    val logMax = remember { ln(maxF.toDouble()) }

    val rawNormalized = ((ln(apertureFStop.coerceIn(minF, maxF).toDouble()) - logMin) / (logMax - logMin))
        .toFloat()
        .coerceIn(0f, 1f)
    val animatedNormalized by animateFloatAsState(
        targetValue = rawNormalized,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 520f),
        label = "aperture_dial_spring",
    )

    val landmarks = remember {
        fStops.map { f ->
            val pos = ((ln(f.toDouble()) - logMin) / (logMax - logMin)).toFloat().coerceIn(0f, 1f)
            val txt = String.format(Locale.US, "%.1f", f)
            RulerLandmark(pos, txt, "f/$txt", f)
        }
    }

    val latestAperture by rememberUpdatedState(apertureFStop)
    val latestOnChange by rememberUpdatedState(onApertureChange)

    Column(
        modifier = modifier.widthIn(max = 320.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedContent(
            targetState = isAdjusting,
            transitionSpec = {
                (fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                    scaleIn(initialScale = 0.94f, animationSpec = spring(dampingRatio = 0.82f, stiffness = 380f))) togetherWith
                    (fadeOut(tween(180)) + scaleOut(targetScale = 0.96f))
            },
            label = "aperture_mode_switch",
        ) { expanded ->
            if (expanded) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = String.format(Locale.US, "f/%.1f", apertureFStop),
                        color = LeicaInk,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.8.sp,
                        style = TextStyle(
                            fontFeatureSettings = "tnum",
                            shadow = Shadow(Color.Black.copy(alpha = 0.78f), Offset(0f, 1.5f), 4f),
                        ),
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    LeicaArcDialCanvas(
                        normalizedValue = animatedNormalized,
                        landmarks = landmarks,
                        showLabels = true,
                        showFocalLabels = false,
                        accentColor = MaterialTheme.colorScheme.primary,
                        curvedArc = false,
                        onDeltaNormalized = { deltaNorm ->
                            isAdjusting = true
                            lastInteractionTick = System.nanoTime()
                            val curNorm = ((ln(latestAperture.coerceIn(minF, maxF).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                            val nextNorm = (curNorm + deltaNorm).coerceIn(0f, 1f)
                            val nextF = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                            latestOnChange(nextF)
                        },
                        onSelectLandmark = { lm ->
                            isAdjusting = true
                            lastInteractionTick = System.nanoTime()
                            latestOnChange(lm.value)
                        },
                        onInteractionStart = {
                            isAdjusting = true
                            lastInteractionTick = System.nanoTime()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .testTag("portrait_aperture_slider"),
                    )
                }
            } else {
                Surface(
                    color = LeicaObsidianGlass,
                    shape = CircleShape,
                    border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.20f)),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 64.dp, minHeight = 36.dp)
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
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BlurOn,
                            contentDescription = "Ouverture bokeh",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = String.format(Locale.US, "f/%.1f", apertureFStop),
                            color = LeicaInk,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            style = TextStyle(fontFeatureSettings = "tnum"),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Mi Camera-styled continuous zoom control matching Xiaomi tucana reference UI:
 * - Collapsed state: compact row of 5 stops (0.6, 1, 3.7, 5, 10) with small white dots for
 *   inactive stops and a translucent circular badge displaying the active zoom value (e.g. "1X").
 * - Expanded state: 5 circular preset buttons (active = solid white/black text, inactive = dark
 *   translucent/white text) above a straight horizontal white tick ruler with a taller yellow
 *   indicator needle (#FFD60A).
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
    // Ruler primary span matches Mi Camera presets (0.6x..10x) while allowing pinch/drag up to safeMax
    val rulerMax = remember(safeMin, safeMax, isFrontSelected) {
        if (isFrontSelected) safeMax else minOf(safeMax, 10.0f).coerceAtLeast(safeMin + 0.5f)
    }
    val logMin = remember(safeMin) { ln(safeMin.toDouble()) }
    val logRulerMax = remember(rulerMax) { ln(rulerMax.toDouble()) }
    val logSafeMax = remember(safeMax) { ln(safeMax.toDouble()) }

    val clampedZoom = globalZoom.coerceIn(safeMin, safeMax)
    val rawRulerNorm = remember(clampedZoom, safeMin, rulerMax) {
        ((ln(clampedZoom.coerceIn(safeMin, rulerMax).toDouble()) - logMin) / (logRulerMax - logMin))
            .toFloat()
            .coerceIn(0f, 1f)
    }
    val animatedRulerNorm by animateFloatAsState(
        targetValue = rawRulerNorm,
        animationSpec = spring(dampingRatio = 0.90f, stiffness = 620f),
        label = "micam_zoom_ruler_spring",
    )

    // Strictly the 5 stops requested by user for rear camera: 0.6, 1, 3.7, 5, 10
    val zoomStops = remember(safeMin, safeMax, isFrontSelected) {
        val requested = if (isFrontSelected) {
            listOf(1.0f, 1.5f, 2.0f)
        } else {
            listOf(0.6f, 1.0f, 3.7f, 5.0f, 10.0f)
        }
        requested
            .filter { it in (safeMin - 0.01f)..(safeMax + 0.01f) }
            .ifEmpty { listOf(safeMin.coerceAtLeast(1.0f)) }
            .map { value ->
                val clamped = value.coerceIn(safeMin, safeMax)
                val norm = ((ln(clamped.coerceIn(safeMin, rulerMax).toDouble()) - logMin) / (logRulerMax - logMin))
                    .toFloat()
                    .coerceIn(0f, 1f)
                RulerLandmark(
                    normalizedPos = norm,
                    label = formatZoomBadge(value, showSuffix = false),
                    focalLabel = formatZoomBadge(value, showSuffix = true).uppercase(Locale.US),
                    value = clamped,
                )
            }
    }

    val activeStopIndex = remember(zoomStops, clampedZoom) {
        if (zoomStops.isEmpty()) 0
        else {
            val clampedLog = ln(clampedZoom.toDouble())
            zoomStops.indices.minByOrNull { idx ->
                abs(ln(zoomStops[idx].value.toDouble()) - clampedLog)
            } ?: 0
        }
    }

    val latestZoom by rememberUpdatedState(clampedZoom)
    val latestOnZoom by rememberUpdatedState(onContinuousZoomChange)
    val activeZoomLabelUpper = formatZoomBadge(clampedZoom, showSuffix = true).uppercase(Locale.US)
    val showRuler = isRulerExpanded || isZoomActive
    val miCamYellow = Color(0xFFFFD60A)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedContent(
            targetState = showRuler,
            transitionSpec = {
                (fadeIn(tween(150, easing = FastOutSlowInEasing)) +
                    scaleIn(initialScale = 0.96f, animationSpec = tween(150))) togetherWith
                    (fadeOut(tween(120)) + scaleOut(targetScale = 0.97f))
            },
            label = "micam_zoom_expand_anim",
        ) { expanded ->
            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 440.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Row of circular Mi Camera preset buttons: 0.6X, 1X, 3.7X, 5X, 10X
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        zoomStops.forEachIndexed { idx, stop ->
                            val isSelected = idx == activeStopIndex
                            val bgColor by animateColorAsState(
                                targetValue = if (isSelected) Color.White else Color(0xFF1A1A1E).copy(alpha = 0.62f),
                                animationSpec = tween(140),
                                label = "micam_circle_bg",
                            )
                            val fgColor by animateColorAsState(
                                targetValue = if (isSelected) Color.Black else Color.White,
                                animationSpec = tween(140),
                                label = "micam_circle_fg",
                            )
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        latestOnZoom(stop.value)
                                        onToggleRuler(true)
                                    }
                                    .testTag("zoom_preset_${stop.label.replace('.', '_')}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(bgColor),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = stop.focalLabel,
                                        color = fgColor,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Straight horizontal Mi Camera tick ruler with taller yellow needle
                    MiCamLinearZoomRuler(
                        normalizedValue = animatedRulerNorm,
                        landmarks = zoomStops,
                        accentColor = miCamYellow,
                        onSetNormalized = { targetNorm ->
                            val clampedNorm = targetNorm.coerceIn(0f, 1f)
                            val targetLog = logMin + clampedNorm * (logRulerMax - logMin)
                            val nextZoom = exp(targetLog.coerceAtMost(logSafeMax)).toFloat()
                            latestOnZoom(nextZoom)
                        },
                        onInteractionStart = {
                            onToggleRuler(true)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(horizontal = 24.dp)
                            .testTag("continuous_zoom_slider"),
                    )
                }
            } else {
                // Collapsed Mi Camera dot/pill switcher: active shows "1X" badge, others are crisp white dots
                Row(
                    modifier = Modifier
                        .pointerInput(safeMin, safeMax, logRulerMax) {
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    onToggleRuler(true)
                                },
                                onHorizontalDrag = { _, dragAmount ->
                                    val curNorm = ((ln(latestZoom.coerceIn(safeMin, rulerMax).toDouble()) - logMin) / (logRulerMax - logMin)).toFloat()
                                    val nextNorm = (curNorm + dragAmount / 480f).coerceIn(0f, 1f)
                                    val nextZoom = exp(logMin + nextNorm * (logRulerMax - logMin)).toFloat()
                                    latestOnZoom(nextZoom)
                                },
                            )
                        }
                        .padding(horizontal = 8.dp)
                        .testTag("zoom_pill_toggle"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    zoomStops.forEachIndexed { idx, stop ->
                        val isActiveStop = idx == activeStopIndex
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (isActiveStop) {
                                        onToggleRuler(true)
                                    } else {
                                        latestOnZoom(stop.value)
                                    }
                                }
                                .testTag("zoom_dot_${stop.label.replace('.', '_')}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isActiveStop) {
                                Surface(
                                    color = Color(0xFF141416).copy(alpha = 0.56f),
                                    shape = CircleShape,
                                    border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.28f)),
                                ) {
                                    Box(
                                        modifier = Modifier.size(34.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = activeZoomLabelUpper,
                                            color = Color.White,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            style = TextStyle(
                                                fontFeatureSettings = "tnum",
                                                shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(0f, 1f), 2f),
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.90f)),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiCamLinearZoomRuler(
    normalizedValue: Float,
    landmarks: List<RulerLandmark>,
    accentColor: Color,
    onSetNormalized: (Float) -> Unit,
    onInteractionStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    var lastHapticLandmark by remember { mutableFloatStateOf(-1f) }
    var lastTickBucket by remember { mutableFloatStateOf(-1f) }
    val latestOnSet by rememberUpdatedState(onSetNormalized)
    val latestOnStart by rememberUpdatedState(onInteractionStart)

    LaunchedEffect(normalizedValue, landmarks) {
        val hit = landmarks.firstOrNull { abs(it.normalizedPos - normalizedValue) < 0.018f }
        if (hit != null && abs(hit.value - lastHapticLandmark) > 0.01f) {
            lastHapticLandmark = hit.value
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        } else if (hit == null) {
            lastHapticLandmark = -1f
            val bucket = (normalizedValue * 44f).roundToInt().toFloat()
            if (lastTickBucket >= 0f && abs(bucket - lastTickBucket) >= 3f) {
                lastTickBucket = bucket
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else if (lastTickBucket < 0f) {
                lastTickBucket = bucket
            }
        }
    }

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    latestOnStart()
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    latestOnSet((offset.x / w).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        latestOnStart()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        latestOnSet((offset.x / w).coerceIn(0f, 1f))
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        latestOnSet((change.position.x / w).coerceIn(0f, 1f))
                    },
                )
            },
    ) {
        val tickCount = 44
        val w = size.width
        val centerY = size.height / 2f
        val shortTickHalf = 5.5.dp.toPx()
        val longNeedleHalf = 9.5.dp.toPx()
        val tickStroke = 1.9.dp.toPx()
        val needleStroke = 2.6.dp.toPx()

        for (i in 0..tickCount) {
            val x = w * (i.toFloat() / tickCount.toFloat())
            drawLine(
                color = Color.White.copy(alpha = 0.88f),
                start = Offset(x, centerY - shortTickHalf),
                end = Offset(x, centerY + shortTickHalf),
                strokeWidth = tickStroke,
                cap = StrokeCap.Round,
            )
        }

        val needleX = (w * normalizedValue.coerceIn(0f, 1f))
        drawLine(
            color = accentColor,
            start = Offset(needleX, centerY - longNeedleHalf),
            end = Offset(needleX, centerY + longNeedleHalf),
            strokeWidth = needleStroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun LeicaArcDialCanvas(
    normalizedValue: Float,
    landmarks: List<RulerLandmark>,
    showLabels: Boolean,
    showFocalLabels: Boolean,
    accentColor: Color,
    curvedArc: Boolean,
    onDeltaNormalized: (Float) -> Unit,
    onSelectLandmark: (RulerLandmark) -> Unit,
    onInteractionStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val haptics = LocalHapticFeedback.current
    var lastHapticLandmark by remember { mutableFloatStateOf(-1f) }
    var lastMicroDetent by remember { mutableFloatStateOf(-1f) }
    val latestOnDelta by rememberUpdatedState(onDeltaNormalized)
    val latestOnSelect by rememberUpdatedState(onSelectLandmark)
    val latestOnStart by rememberUpdatedState(onInteractionStart)
    val latestNorm by rememberUpdatedState(normalizedValue)
    val latestLandmarks by rememberUpdatedState(landmarks)

    val baseLabelStyle = remember {
        TextStyle(
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            fontFeatureSettings = "tnum",
        )
    }
    val measuredLabels = remember(landmarks, showFocalLabels, textMeasurer) {
        landmarks.map { lm ->
            val displayText = if (showFocalLabels) lm.focalLabel else lm.label
            textMeasurer.measure(text = displayText, style = baseLabelStyle)
        }
    }
    val labelShadow = remember {
        Shadow(Color.Black.copy(alpha = 0.85f), Offset(0f, 1.2f), 4f)
    }

    LaunchedEffect(normalizedValue, landmarks) {
        val hit = landmarks.firstOrNull { abs(it.normalizedPos - normalizedValue) < 0.014f }
        if (hit != null && abs(hit.value - lastHapticLandmark) > 0.01f) {
            lastHapticLandmark = hit.value
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        } else if (hit == null) {
            lastHapticLandmark = -1f
            val bucket = (normalizedValue * 36f).roundToInt().toFloat()
            if (lastMicroDetent >= 0f && abs(bucket - lastMicroDetent) >= 2f) {
                lastMicroDetent = bucket
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else if (lastMicroDetent < 0f) {
                lastMicroDetent = bucket
            }
        }
    }

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val centerX = w / 2f
                    val scaleSpanPx = w * 1.48f
                    val offsetPx = -latestNorm * scaleSpanPx
                    val tapped = latestLandmarks.minByOrNull { lm ->
                        val lx = centerX + lm.normalizedPos * scaleSpanPx + offsetPx
                        abs(lx - offset.x)
                    }
                    if (tapped != null) {
                        val lx = centerX + tapped.normalizedPos * scaleSpanPx + offsetPx
                        if (abs(lx - offset.x) < 34.dp.toPx()) {
                            latestOnSelect(tapped)
                        }
                    }
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { latestOnStart() },
                    onHorizontalDrag = { _, dragAmount ->
                        val trackPx = (size.width * 1.52f).coerceAtLeast(380f)
                        latestOnDelta(-dragAmount / trackPx)
                    },
                )
            },
    ) {
        val centerX = size.width / 2f
        val halfW = (size.width / 2f).coerceAtLeast(1f)
        val scaleSpanPx = size.width * 1.48f
        val offsetPx = -normalizedValue * scaleSpanPx
        val totalTicks = 72
        val baseLineY = 23.dp.toPx()

        for (i in 0..totalTicks) {
            val tickNorm = i.toFloat() / totalTicks.toFloat()
            val x = centerX + tickNorm * scaleSpanPx + offsetPx
            if (x < 0f || x > size.width) continue

            val distRatio = (abs(x - centerX) / halfW).coerceIn(0f, 1f)
            val tickFocus = exp(-(distRatio * distRatio) * 7.5f).coerceIn(0f, 1f)
            if (tickFocus <= 0.03f) continue

            val isMajor = i % 12 == 0
            val isMid = i % 6 == 0 && !isMajor
            val edgeHeight = when {
                isMajor -> 7.5.dp.toPx()
                isMid -> 5.8.dp.toPx()
                else -> 4.5.dp.toPx()
            }
            val centerBoost = when {
                isMajor -> 14.5.dp.toPx()
                isMid -> 11.5.dp.toPx()
                else -> 8.5.dp.toPx()
            }
            val tickHeight = edgeHeight + centerBoost * tickFocus * tickFocus
            val topY = baseLineY - tickHeight
            val strokeW = when {
                isMajor -> 1.35.dp.toPx() + 0.45.dp.toPx() * tickFocus
                isMid -> 1.0.dp.toPx() + 0.25.dp.toPx() * tickFocus
                else -> 0.72.dp.toPx() + 0.18.dp.toPx() * tickFocus
            }
            val tickAlpha = when {
                isMajor -> 0.96f
                isMid -> 0.70f
                else -> 0.44f
            } * (0.28f + 0.72f * tickFocus)

            drawLine(
                color = Color.Black.copy(alpha = 0.34f * tickFocus),
                start = Offset(x + 0.7f, topY + 0.7f),
                end = Offset(x + 0.7f, baseLineY + 0.7f),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = LeicaInk.copy(alpha = tickAlpha),
                start = Offset(x, topY),
                end = Offset(x, baseLineY),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }

        if (showLabels) {
            for (index in landmarks.indices) {
                val lm = landmarks[index]
                val layout = measuredLabels.getOrNull(index) ?: continue
                val x = centerX + lm.normalizedPos * scaleSpanPx + offsetPx
                if (x < 6f || x > size.width - 6f) continue

                val distRatio = (abs(x - centerX) / halfW).coerceIn(0f, 1f)
                val focus = exp(-(distRatio * distRatio) * 9.5f).coerceIn(0f, 1f)
                val labelAlpha = (0.04f + 0.96f * focus * focus).coerceIn(0f, 1f)
                if (labelAlpha <= 0.05f) continue

                val stopTickFocus = exp(-(distRatio * distRatio) * 18.0f).coerceIn(0f, 1f)
                if (stopTickFocus > 0.05f) {
                    val accentTopY = baseLineY - (10.dp.toPx() + 13.dp.toPx() * stopTickFocus)
                    drawLine(
                        color = accentColor.copy(alpha = 0.94f * stopTickFocus),
                        start = Offset(x, accentTopY),
                        end = Offset(x, baseLineY),
                        strokeWidth = (1.15f + 0.6f * stopTickFocus).dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                val labelScale = 0.58f + 0.48f * focus
                val labelLiftY = -3.5.dp.toPx() * focus
                val labelTopY = 30.dp.toPx() + labelLiftY
                val labelLeftX = x - layout.size.width / 2f
                val pivot = Offset(x, labelTopY + layout.size.height / 2f)
                val colorBlend = (focus * focus * 1.15f).coerceIn(0f, 1f)
                val labelColor = lerp(LeicaInk, accentColor, colorBlend)

                scale(scaleX = labelScale, scaleY = labelScale, pivot = pivot) {
                    drawText(
                        textLayoutResult = layout,
                        color = labelColor,
                        alpha = labelAlpha,
                        shadow = labelShadow,
                        topLeft = Offset(labelLeftX, labelTopY),
                    )
                }
            }
        }

        val needleTop = 3.dp.toPx()
        val needleBot = 24.dp.toPx()
        drawLine(
            color = Color.Black.copy(alpha = 0.48f),
            start = Offset(centerX + 0.8f, needleTop + 0.8f),
            end = Offset(centerX + 0.8f, needleBot + 0.8f),
            strokeWidth = 2.4.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawLine(
            color = accentColor,
            start = Offset(centerX, needleTop),
            end = Offset(centerX, needleBot),
            strokeWidth = 2.0.dp.toPx(),
            cap = StrokeCap.Round,
        )
        val capPath = Path().apply {
            moveTo(centerX, needleTop + 1.5.dp.toPx())
            lineTo(centerX - 3.2.dp.toPx(), needleTop - 2.6.dp.toPx())
            lineTo(centerX + 3.2.dp.toPx(), needleTop - 2.6.dp.toPx())
            close()
        }
        drawPath(capPath, color = accentColor)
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

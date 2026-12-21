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
                        curvedArc = true,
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
 * Modern Leica Camera continuous focal-length zoom dial.
 * - Idle state: crisp minimal optical stop badges (showing 35mm eq. / zoom) centered softly.
 * - Active/dragged state: fluid spring-animated curved barrel arc with 72 machined ticks,
 *   35mm focal length readout (e.g. "50 mm · 2.0×"), vermilion center index needle, tap-to-jump
 *   landmarks, and tactile haptic detents.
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
    val rawNormalized = remember(clampedZoom, safeMin, safeMax) {
        ((ln(clampedZoom.toDouble()) - logMin) / (logMax - logMin))
            .toFloat()
            .coerceIn(0f, 1f)
    }
    val animatedNormalized by animateFloatAsState(
        targetValue = rawNormalized,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 500f),
        label = "leica_zoom_dial_spring",
    )
    val readoutScale by animateFloatAsState(
        targetValue = if (isZoomActive) 1.07f else 1.0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "leica_readout_scale",
    )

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
                val isMacroStop = hasMacroLens && abs(value - OpticaUiState.MACRO_ZOOM_VALUE) < 0.05f
                val label = if (isMacroStop) "M" else formatZoomBadge(value, showSuffix = false)
                val focal = if (isMacroStop) "M" else "${zoomToFocalMm(value)}"
                RulerLandmark(pos, label, focal, value)
            }
    }

    // Compact quick optical stops for effortless idle Leica focal selection
    val quickStops = remember(landmarks) {
        landmarks.filter { it.value <= 5.05f }.take(4)
    }

    val latestZoom by rememberUpdatedState(clampedZoom)
    val latestOnZoom by rememberUpdatedState(onContinuousZoomChange)
    val isMacro = !isFrontSelected && (selectedCameraId == "4" || (hasMacroLens && globalZoom < 0.49f))
    val activeZoomLabel = if (isMacro) "Macro" else formatZoomBadge(clampedZoom, showSuffix = true)
    val activeFocalMmLabel = if (isMacro) "Macro" else "${zoomToFocalMm(clampedZoom)} mm"
    val showRuler = isRulerExpanded || isZoomActive

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedContent(
            targetState = showRuler,
            transitionSpec = {
                (fadeIn(tween(190, easing = FastOutSlowInEasing)) +
                    scaleIn(initialScale = 0.94f, animationSpec = spring(dampingRatio = 0.80f, stiffness = 360f))) togetherWith
                    (fadeOut(tween(180)) + scaleOut(targetScale = 0.95f))
            },
            label = "leica_zoom_expand_anim",
        ) { expanded ->
            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 380.dp)
                        .padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Leica focal-length readout: crisp tabular 35mm mm + subtle vermilion zoom badge
                    Row(
                        modifier = Modifier.graphicsLayer {
                            scaleX = readoutScale
                            scaleY = readoutScale
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = activeFocalMmLabel,
                            color = LeicaInk,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.6.sp,
                            style = TextStyle(
                                fontFeatureSettings = "tnum",
                                shadow = Shadow(Color.Black.copy(alpha = 0.82f), Offset(0f, 1.5f), 5f),
                            ),
                        )
                        if (!isMacro) {
                            Box(
                                modifier = Modifier
                                    .size(3.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                            )
                            Text(
                                text = activeZoomLabel,
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.4.sp,
                                style = TextStyle(
                                    fontFeatureSettings = "tnum",
                                    shadow = Shadow(Color.Black.copy(alpha = 0.78f), Offset(0f, 1f), 4f),
                                ),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(2.dp))

                    LeicaArcDialCanvas(
                        normalizedValue = animatedNormalized,
                        landmarks = landmarks,
                        showLabels = true,
                        showFocalLabels = true,
                        accentColor = MaterialTheme.colorScheme.primary,
                        curvedArc = true,
                        onDeltaNormalized = { deltaNorm ->
                            val curNorm = ((ln(latestZoom.coerceIn(safeMin, safeMax).toDouble()) - logMin) / (logMax - logMin)).toFloat()
                            val nextNorm = (curNorm + deltaNorm).coerceIn(0f, 1f)
                            val nextZoom = exp(logMin + nextNorm * (logMax - logMin)).toFloat()
                            latestOnZoom(nextZoom)
                        },
                        onSelectLandmark = { lm ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            latestOnZoom(lm.value)
                            onToggleRuler(true)
                        },
                        onInteractionStart = {
                            onToggleRuler(true)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp)
                            .testTag("continuous_zoom_slider"),
                    )
                }
            } else {
                // Calm modern Leica idle stop pill strip: whisper-thin dark glass bar with quick optical stops
                Surface(
                    color = LeicaObsidianGlass,
                    shape = CircleShape,
                    border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.16f)),
                    modifier = Modifier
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
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (quickStops.size >= 2) {
                            quickStops.forEach { stop ->
                                val isActiveStop = if (isMacro) {
                                    abs(stop.value - OpticaUiState.MACRO_ZOOM_VALUE) < 0.05f
                                } else {
                                    abs(clampedZoom - stop.value) / stop.value.coerceAtLeast(0.4f) < 0.14f
                                }
                                val bgColor by animateColorAsState(
                                    targetValue = if (isActiveStop) Color.White.copy(alpha = 0.14f) else Color.Transparent,
                                    animationSpec = tween(180),
                                    label = "leica_stop_bg",
                                )
                                val txtColor by animateColorAsState(
                                    targetValue = if (isActiveStop) LeicaInk else LeicaMuted,
                                    animationSpec = tween(180),
                                    label = "leica_stop_fg",
                                )
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 40.dp, minHeight = 32.dp)
                                        .clip(CircleShape)
                                        .background(bgColor)
                                        .clickable {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            if (isActiveStop) {
                                                onToggleRuler(true)
                                            } else {
                                                latestOnZoom(stop.value)
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (isActiveStop && !isMacro) activeZoomLabel else "${stop.label}×",
                                        color = txtColor,
                                        fontSize = if (isActiveStop) 11.5.sp else 11.sp,
                                        fontWeight = if (isActiveStop) FontWeight.SemiBold else FontWeight.Normal,
                                        style = TextStyle(fontFeatureSettings = "tnum"),
                                        maxLines = 1,
                                    )
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 56.dp, minHeight = 32.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleRuler(true)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "$activeFocalMmLabel · $activeZoomLabel",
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
        val baseCurveDrop = if (curvedArc) 10.dp.toPx() else 0f

        // Delicate concave barrel hairline guide with spotlight falloff at ends
        if (curvedArc) {
            val arcPath = Path().apply {
                val steps = 28
                for (s in 0..steps) {
                    val t = s.toFloat() / steps
                    val x = t * size.width
                    val dr = (x - centerX) / halfW
                    val y = 10.dp.toPx() + (dr * dr) * baseCurveDrop
                    if (s == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
            drawPath(
                path = arcPath,
                color = Color.White.copy(alpha = 0.11f),
                style = Stroke(width = 0.6.dp.toPx()),
            )
        }

        // 72 machined Leica dial tick marks with smooth Gaussian spotlight falloff
        for (i in 0..totalTicks) {
            val tickNorm = i.toFloat() / totalTicks.toFloat()
            val x = centerX + tickNorm * scaleSpanPx + offsetPx
            if (x < 0f || x > size.width) continue

            val distRatio = (abs(x - centerX) / halfW).coerceIn(0f, 1f)
            val tickFocus = exp(-(distRatio * distRatio) * 6.5f).coerceIn(0f, 1f)
            if (tickFocus <= 0.03f) continue

            val curveY = (distRatio * distRatio) * baseCurveDrop
            val isMajor = i % 12 == 0
            val isMid = i % 6 == 0 && !isMajor
            val baseHeight = when {
                isMajor -> 15.dp.toPx()
                isMid -> 10.5.dp.toPx()
                else -> 6.dp.toPx()
            }
            // Gently magnify tick length as it passes through the center spotlight
            val tickHeight = baseHeight * (0.76f + 0.30f * tickFocus)
            val topY = 8.dp.toPx() + curveY + (16.dp.toPx() - tickHeight) * 0.35f
            val strokeW = when {
                isMajor -> 1.4.dp.toPx()
                isMid -> 1.0.dp.toPx()
                else -> 0.72.dp.toPx()
            }
            val tickAlpha = when {
                isMajor -> 0.94f
                isMid -> 0.62f
                else -> 0.36f
            } * tickFocus

            drawLine(
                color = Color.Black.copy(alpha = 0.34f * tickFocus),
                start = Offset(x + 0.7f, topY + 0.7f),
                end = Offset(x + 0.7f, topY + tickHeight + 0.7f),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = LeicaInk.copy(alpha = tickAlpha),
                start = Offset(x, topY),
                end = Offset(x, topY + tickHeight),
                strokeWidth = strokeW,
                cap = StrokeCap.Round,
            )
        }

        // Optical stop labels: continuous Leica spotlight magnification & fade (no discrete snap)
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
                val curveY = (distRatio * distRatio) * baseCurveDrop

                // Smoothly glowing accent tick above the stop as it glides through center
                if (stopTickFocus > 0.05f) {
                    drawLine(
                        color = accentColor.copy(alpha = 0.92f * stopTickFocus),
                        start = Offset(x, 6.dp.toPx() + curveY),
                        end = Offset(x, 22.dp.toPx() + curveY),
                        strokeWidth = (1.1f + 0.6f * stopTickFocus).dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // Smooth scale & vertical lift as the measurement reaches the center needle
                val labelScale = 0.56f + 0.52f * focus
                val labelLiftY = -4.5.dp.toPx() * focus
                val labelTopY = 30.dp.toPx() + curveY + labelLiftY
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

        // Fixed Leica center index needle with subtle pointer cap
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

private fun zoomToFocalMm(zoom: Float): Int {
    return (zoom * 24f).roundToInt().coerceAtLeast(10)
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

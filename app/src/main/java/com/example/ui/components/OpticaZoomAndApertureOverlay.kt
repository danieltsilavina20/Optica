package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.camera.model.CameraNodeInfo
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

@Composable
fun PortraitApertureControlBar(
    apertureFStop: Float,
    onApertureChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF111216).copy(alpha = 0.66f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
        modifier = modifier.widthIn(max = 320.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.BlurOn,
                contentDescription = "Ouverture bokeh",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Slider(
                value = apertureFStop,
                onValueChange = onApertureChange,
                valueRange = 1.4f..16f,
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .testTag("portrait_aperture_slider"),
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                ),
            )
            Text(
                text = String.format(Locale.US, "f/%.1f", apertureFStop),
                color = MaterialTheme.colorScheme.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun MiuiContinuousZoomDeck(
    rearLenses: List<CameraNodeInfo>,
    selectedCameraId: String?,
    isFrontSelected: Boolean,
    globalZoom: Float,
    minZoom: Float,
    maxZoom: Float,
    isRulerExpanded: Boolean,
    onToggleRuler: (Boolean) -> Unit,
    onSelectLens: (String) -> Unit,
    onContinuousZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AnimatedVisibility(
            visible = isRulerExpanded,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut() + scaleOut(targetScale = 0.94f),
        ) {
            ContinuousZoomRuler(
                currentZoom = globalZoom,
                minZoom = minZoom,
                maxZoom = maxZoom,
                onZoomChange = onContinuousZoomChange,
                onClose = { onToggleRuler(false) },
            )
        }

        if (isFrontSelected) {
            Surface(
                color = Color(0xFF101014).copy(alpha = 0.58f),
                shape = CircleShape,
                border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val quickStops = listOf(1.0f, 1.5f, 2.0f).filter { it <= maxZoom + 0.05f }
                    quickStops.forEach { stop ->
                        val active = abs(globalZoom - stop) < 0.15f
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 42.dp, minHeight = 36.dp)
                                .clip(CircleShape)
                                .background(if (active) Color.White else Color.Transparent)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onContinuousZoomChange(stop)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = formatZoomBadge(stop, showSuffix = active),
                                color = if (active) Color(0xFF111114) else Color.White.copy(alpha = 0.88f),
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        } else if (rearLenses.isNotEmpty()) {
            var dragAccumulator by remember { mutableFloatStateOf(0f) }
            Surface(
                color = Color(0xFF101014).copy(alpha = 0.58f),
                shape = CircleShape,
                border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
                modifier = Modifier.pointerInput(minZoom, maxZoom, globalZoom) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragAccumulator = 0f
                            onToggleRuler(true)
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccumulator += dragAmount
                            val sensitivity = 0.0045f
                            val factor = exp((dragAmount * sensitivity).toDouble()).toFloat()
                            onContinuousZoomChange((globalZoom * factor).coerceIn(minZoom, maxZoom))
                        },
                    )
                },
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 4.dp, vertical = 3.dp)
                        .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    rearLenses.forEach { lens ->
                        val isSelected = lens.id == selectedCameraId
                        val label = lensDynamicLabel(lens, isSelected, globalZoom)
                        val bgColor by animateColorAsState(
                            targetValue = if (isSelected) Color.White else Color.Transparent,
                            label = "lens_pill_bg",
                        )
                        val textColor by animateColorAsState(
                            targetValue = if (isSelected) Color(0xFF111114) else Color.White.copy(alpha = 0.90f),
                            label = "lens_pill_fg",
                        )
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(CircleShape)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (isSelected && lens.id != "4") {
                                        onToggleRuler(!isRulerExpanded)
                                    } else {
                                        onSelectLens(lens.id)
                                    }
                                }
                                .testTag("camera_id_chip_${lens.id}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 34.dp, minHeight = 34.dp)
                                    .clip(CircleShape)
                                    .background(bgColor)
                                    .padding(horizontal = if (isSelected) 9.dp else 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    color = textColor,
                                    fontSize = if (isSelected) 12.sp else 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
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
private fun ContinuousZoomRuler(
    currentZoom: Float,
    minZoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    onClose: () -> Unit,
) {
    val safeMin = minZoom.coerceAtLeast(0.5f)
    val safeMax = maxZoom.coerceAtLeast(safeMin + 0.5f)
    val logMin = ln(safeMin.toDouble())
    val logMax = ln(safeMax.toDouble())
    val normalized = ((ln(currentZoom.coerceIn(safeMin, safeMax).toDouble()) - logMin) / (logMax - logMin))
        .toFloat()
        .coerceIn(0f, 1f)

    val stops = listOf(0.6f, 1f, 2f, 5f, 10f, 20f, 50f).filter { it in safeMin..safeMax }

    Surface(
        color = Color(0xFF111216).copy(alpha = 0.72f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.18f)),
        modifier = Modifier.widthIn(max = 336.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatZoomBadge(currentZoom, showSuffix = true),
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    stops.forEach { stop ->
                        val active = abs(currentZoom - stop) < 0.08f * stop
                        Surface(
                            color = if (active) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.12f),
                            shape = CircleShape,
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { onZoomChange(stop) },
                        ) {
                            Text(
                                text = formatZoomBadge(stop, showSuffix = true),
                                color = if (active) Color(0xFF151200) else Color.White.copy(alpha = 0.88f),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(2.dp))
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Fermer le curseur de zoom",
                            tint = Color.White.copy(alpha = 0.75f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(26.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(16.dp)) {
                    val ticks = 28
                    val step = size.width / ticks
                    for (i in 0..ticks) {
                        val x = i * step
                        val major = i % 7 == 0
                        val h = if (major) size.height else size.height * 0.5f
                        val y0 = (size.height - h) / 2f
                        drawLine(
                            color = Color.White.copy(alpha = if (major) 0.55f else 0.25f),
                            start = Offset(x, y0),
                            end = Offset(x, y0 + h),
                            strokeWidth = if (major) 1.5.dp.toPx() else 1.dp.toPx(),
                        )
                    }
                }
                Slider(
                    value = normalized,
                    onValueChange = { t ->
                        val nextZoom = exp(logMin + t * (logMax - logMin)).toFloat()
                        onZoomChange(nextZoom)
                    },
                    valueRange = 0f..1f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("continuous_zoom_slider"),
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = Color.Transparent,
                        inactiveTrackColor = Color.Transparent,
                    ),
                )
            }
        }
    }
}

private fun lensDynamicLabel(lens: CameraNodeInfo, selected: Boolean, globalZoom: Float): String {
    if (lens.id == "4") {
        return if (selected) "Macro" else "M"
    }
    if (selected) {
        return formatZoomBadge(globalZoom, showSuffix = true)
    }
    return when (lens.id) {
        "3" -> "0.6"
        "0" -> "1"
        "2" -> "2"
        "5" -> "5"
        else -> lens.shortBadge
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

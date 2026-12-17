package com.example.ui.components

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import java.util.Locale
import kotlin.math.abs

@Composable
fun PortraitRefocusEditorSheet(
    sharpPreviewBitmap: Bitmap?,
    bokehPreviewBitmap: Bitmap?,
    apertureFStop: Float,
    focusNormX: Float,
    focusNormY: Float,
    lensId: String,
    isLoading: Boolean,
    isRenderingPreview: Boolean,
    isSaving: Boolean,
    onApertureChange: (Float) -> Unit,
    onRefocusPoint: (Float, Float) -> Unit,
    onSaveCopy: () -> Unit,
    onOpenSystemGallery: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = {
        if (!isSaving) onDismiss()
    })

    val haptics = LocalHapticFeedback.current
    var showOriginal by remember { mutableStateOf(false) }

    val displayedBitmap = if (showOriginal) {
        sharpPreviewBitmap ?: bokehPreviewBitmap
    } else {
        bokehPreviewBitmap ?: sharpPreviewBitmap
    }

    val animFx by animateFloatAsState(
        targetValue = focusNormX.coerceIn(0.05f, 0.95f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "editor_focus_x",
    )
    val animFy by animateFloatAsState(
        targetValue = focusNormY.coerceIn(0.05f, 0.95f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "editor_focus_y",
    )

    val presets = remember { listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f) }
    val lensSubtitle = remember(lensId) {
        when (lensId) {
            "2" -> "Téléobjectif 50 mm"
            "1" -> "Frontal"
            else -> "Grand-angle 27 mm"
        }
    }

    Surface(
        color = Color(0xFF07080B),
        modifier = modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IconButton(
                    onClick = { if (!isSaving) onDismiss() },
                    modifier = Modifier.testTag("portrait_editor_close"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.portrait_editor_close_cd),
                        tint = Color.White,
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.portrait_editor_title),
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "$lensSubtitle · ${String.format(Locale.US, "f/%.1f", apertureFStop)}",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                OutlinedButton(
                    onClick = onOpenSystemGallery,
                    enabled = !isSaving,
                    border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("portrait_editor_gallery"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PhotoLibrary,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.portrait_editor_gallery),
                        color = Color.White,
                        fontSize = 12.5.sp,
                    )
                }
            }

            // Interactive image + tap-to-refocus canvas
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading || displayedBitmap == null) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                } else {
                    val imgRatio = (displayedBitmap.width.toFloat() / displayedBitmap.height.coerceAtLeast(1).toFloat())
                        .coerceIn(0.4f, 2.5f)
                    val imgBitmap = remember(displayedBitmap) { displayedBitmap.asImageBitmap() }

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .aspectRatio(imgRatio)
                                .clip(RoundedCornerShape(16.dp))
                                .pointerInput(isSaving) {
                                    if (!isSaving) {
                                        detectTapGestures { offset ->
                                            val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                                            val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            showOriginal = false
                                            onRefocusPoint(nx, ny)
                                        }
                                    }
                                }
                                .testTag("portrait_editor_canvas"),
                        ) {
                            Image(
                                bitmap = imgBitmap,
                                contentDescription = stringResource(R.string.portrait_editor_title),
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize(),
                            )

                            val primaryColor = MaterialTheme.colorScheme.primary
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val cx = animFx * size.width
                                val cy = animFy * size.height
                                val radius = 22.dp.toPx()
                                drawCircle(
                                    color = Color.Black.copy(alpha = 0.45f),
                                    radius = radius + 1.5.dp.toPx(),
                                    center = Offset(cx, cy),
                                    style = Stroke(width = 2.6.dp.toPx()),
                                )
                                drawCircle(
                                    color = primaryColor,
                                    radius = radius,
                                    center = Offset(cx, cy),
                                    style = Stroke(width = 2.dp.toPx()),
                                )
                                drawCircle(
                                    color = primaryColor,
                                    radius = 3.dp.toPx(),
                                    center = Offset(cx, cy),
                                )
                            }

                            if (isRenderingPreview) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.56f),
                                    shape = CircleShape,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(10.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .padding(6.dp)
                                            .size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Hint pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.CenterFocusWeak,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.68f),
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.portrait_tap_refocus_hint),
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 11.5.sp,
                )
            }

            // Aperture controls & action bar
            Surface(
                color = Color(0xFF12141B),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.10f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp)
                    .align(Alignment.CenterHorizontally),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.BlurOn,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Ouverture virtuelle",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Text(
                            text = String.format(Locale.US, "f/%.1f", apertureFStop),
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    Slider(
                        value = apertureFStop.coerceIn(1.4f, 8.0f),
                        onValueChange = { next ->
                            showOriginal = false
                            onApertureChange(next)
                        },
                        valueRange = 1.4f..8.0f,
                        enabled = !isSaving && !isLoading,
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color.White.copy(alpha = 0.18f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("portrait_editor_aperture_ruler"),
                    )

                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        items(presets) { stop ->
                            val selected = abs(apertureFStop - stop) < 0.2f
                            Surface(
                                color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                shape = CircleShape,
                                border = BorderStroke(
                                    width = if (selected) 1.2.dp else 0.7.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.18f),
                                ),
                                modifier = Modifier
                                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = !isSaving && !isLoading) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        showOriginal = false
                                        onApertureChange(stop)
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "f/%.1f", stop),
                                        color = if (selected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.88f),
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showOriginal = !showOriginal
                            },
                            enabled = !isSaving && !isLoading,
                            border = BorderStroke(
                                width = if (showOriginal) 1.4.dp else 0.8.dp,
                                color = if (showOriginal) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.26f),
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("portrait_editor_original"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Compare,
                                contentDescription = null,
                                tint = if (showOriginal) MaterialTheme.colorScheme.primary else Color.White,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.portrait_editor_original),
                                color = if (showOriginal) MaterialTheme.colorScheme.primary else Color.White,
                            )
                        }

                        Button(
                            onClick = onSaveCopy,
                            enabled = !isSaving && !isLoading && sharpPreviewBitmap != null,
                            modifier = Modifier
                                .weight(1.3f)
                                .minimumInteractiveComponentSize()
                                .testTag("portrait_editor_save"),
                        ) {
                            if (isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.portrait_editor_saving))
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.portrait_editor_save))
                            }
                        }
                    }
                }
            }
        }
    }
}

package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.camera.OpticaUiState
import com.example.camera.OpticaViewModel
import com.example.camera.PreviewSurfaceHandle
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.SessionVisualState
import com.example.ui.components.CameraInspectorSheet
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.currentDisplayRotation
import kotlinx.coroutines.delay

@Composable
fun OpticaCameraScreen(
    viewModel: OpticaViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onPermissionChanged(granted)
    }

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.buildReportText().toByteArray())
                    out.flush()
                }
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { context.startActivity(viewIntent) }
        }
    }

    val logFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.bindLogFolder(treeUri)
        }
    }

    val displayRot = currentDisplayRotation(context)
    LaunchedEffect(displayRot) {
        viewModel.updateDisplayRotation(displayRot)
    }

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.onPermissionChanged(true)
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        if (!uiState.hasCameraPermission) {
            CameraPermissionGate(
                onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                onOpenAppSettings = {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                    context.startActivity(intent)
                },
            )
        } else {
            OpticaViewfinderWorkspace(
                uiState = uiState,
                onSurfaceAvailable = viewModel::attachSurface,
                onSurfaceDestroyed = viewModel::detachSurface,
                onSelectCamera = viewModel::selectCamera,
                onToggleFrontCamera = viewModel::toggleFrontCamera,
                onRetryCamera = viewModel::retryCurrentCamera,
                onCapture = {
                    val rot = currentDisplayRotation(context)
                    viewModel.capturePhoto(rot)
                },
                onTapToFocus = viewModel::onTapToFocus,
                onToggleGrid = viewModel::toggleGrid,
                onOpenInspector = { viewModel.setInspectorOpen(true) },
                onOpenGallery = {
                    val lastUri = uiState.lastCapturedPhoto?.uri
                    if (lastUri != null) {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(lastUri, "image/jpeg")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val launched = runCatching { context.startActivity(viewIntent) }.isSuccess
                        if (!launched) {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        }
                    } else {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    }
                },
            )
        }

        if (uiState.showInspectorSheet) {
            CameraInspectorSheet(
                selectedCamera = uiState.selectedCamera,
                allCameras = uiState.cameras,
                telemetry = uiState.telemetry,
                logs = uiState.logs,
                activeLogPath = uiState.activeLogPath,
                isSafLogFolderBound = uiState.isSafLogFolderBound,
                onBindLogFolder = {
                    logFolderLauncher.launch(viewModel.getSuggestedLogFolderUri())
                },
                onRescanCameras = viewModel::discoverCameras,
                onSelectCamera = viewModel::selectCamera,
                onShareReport = {
                    viewModel.prepareShareReport { uri ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Optica Tucana Camera2 Diagnostic Report")
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "Partager le rapport Optica"))
                    }
                },
                onSaveReportFile = {
                    saveDocumentLauncher.launch("optica_tucana_diagnostic.txt")
                },
                onDismiss = { viewModel.setInspectorOpen(false) },
            )
        }
    }
}

@Composable
private fun OpticaViewfinderWorkspace(
    uiState: OpticaUiState,
    onSurfaceAvailable: (PreviewSurfaceHandle) -> Unit,
    onSurfaceDestroyed: (Long) -> Unit,
    onSelectCamera: (String) -> Unit,
    onToggleFrontCamera: () -> Unit,
    onRetryCamera: () -> Unit,
    onCapture: () -> Unit,
    onTapToFocus: (Float, Float, Float, Float) -> Unit,
    onToggleGrid: () -> Unit,
    onOpenInspector: () -> Unit,
    onOpenGallery: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val selected = uiState.selectedCamera

    var showDelayedOpening by remember { mutableStateOf(false) }
    val isOpening = uiState.sessionState is SessionVisualState.Opening
    LaunchedEffect(isOpening, uiState.selectedCameraId) {
        if (isOpening) {
            showDelayedOpening = false
            delay(380L)
            showDelayedOpening = true
        } else {
            showDelayedOpening = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        MiuiTopBar(
            showGrid = uiState.showGrid,
            onToggleGrid = onToggleGrid,
            onOpenInspector = onOpenInspector,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            CameraPreviewSurface(
                surfaceKey = uiState.surfaceInstanceKey,
                useSurfaceView = uiState.usesSurfaceView,
                previewSize = uiState.effectivePreviewSize ?: selected?.selectedPreviewSize,
                facing = selected?.facing ?: CameraFacingKind.BACK,
                showGrid = uiState.showGrid,
                focusReticle = uiState.focusReticle,
                captureFlashTick = uiState.captureFlashTick,
                onSurfaceAvailable = onSurfaceAvailable,
                onSurfaceDestroyed = onSurfaceDestroyed,
                onTapToFocus = onTapToFocus,
                yuvFallbackBitmap = uiState.yuvFallbackBitmap,
            )

            androidx.compose.animation.AnimatedVisibility(
                visible = (showDelayedOpening && isOpening) || uiState.isClosingHal,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.56f),
                    shape = CircleShape,
                    border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Ouverture…",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White,
                        )
                    }
                }
            }

            val session = uiState.sessionState
            if (session is SessionVisualState.Error) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    shape = MaterialTheme.shapes.large,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .padding(24.dp)
                        .widthIn(max = 380.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(30.dp),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = session.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = session.detail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = onOpenInspector,
                                modifier = Modifier.minimumInteractiveComponentSize(),
                            ) {
                                Text("Journal")
                            }
                            Button(
                                onClick = onRetryCamera,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("retry_camera_button"),
                            ) {
                                Text(stringResource(R.string.retry_camera_label))
                            }
                        }
                    }
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = uiState.statusBannerMessage != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp, start = 20.dp, end = 20.dp),
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.62f),
                    shape = CircleShape,
                    border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
                ) {
                    Text(
                        text = uiState.statusBannerMessage.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = !uiState.isFrontCameraSelected && uiState.rearLenses.isNotEmpty(),
                enter = fadeIn() + scaleIn(initialScale = 0.94f),
                exit = fadeOut() + scaleOut(targetScale = 0.94f),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
            ) {
                MiuiLensSelectorPill(
                    rearLenses = uiState.rearLenses,
                    selectedCameraId = uiState.selectedCameraId,
                    onSelectLens = { id ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectCamera(id)
                    },
                )
            }
        }

        MiuiBottomDeck(
            lastCapturedPhoto = uiState.lastCapturedPhoto,
            canCaptureStill = uiState.canCaptureStill,
            isCapturing = uiState.sessionState is SessionVisualState.Capturing,
            hasFrontCamera = uiState.hasFrontCamera,
            isFrontSelected = uiState.isFrontCameraSelected,
            onCapture = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onCapture()
            },
            onOpenGallery = onOpenGallery,
            onToggleFrontCamera = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleFrontCamera()
            },
        )
    }
}

@Composable
private fun MiuiTopBar(
    showGrid: Boolean,
    onToggleGrid: () -> Unit,
    onOpenInspector: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        IconButton(
            onClick = onToggleGrid,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("grid_toggle_button"),
        ) {
            Icon(
                imageVector = if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                contentDescription = stringResource(R.string.grid_toggle_cd),
                tint = if (showGrid) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onBackground.copy(alpha = 0.78f)
                },
                modifier = Modifier.size(22.dp),
            )
        }

        IconButton(
            onClick = onOpenInspector,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("inspector_button"),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .border(
                        width = 1.4.dp,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.72f),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreHoriz,
                    contentDescription = stringResource(R.string.inspector_open_cd),
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun MiuiLensSelectorPill(
    rearLenses: List<CameraNodeInfo>,
    selectedCameraId: String?,
    onSelectLens: (String) -> Unit,
) {
    Surface(
        color = Color(0xFF101014).copy(alpha = 0.56f),
        shape = CircleShape,
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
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
                val label = lensPillLabel(lens, isSelected)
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
                        .clickable { onSelectLens(lens.id) }
                        .testTag("camera_id_chip_${lens.id}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 34.dp, minHeight = 34.dp)
                            .clip(CircleShape)
                            .background(bgColor)
                            .padding(horizontal = if (isSelected && lens.id == "4") 10.dp else 7.dp),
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

private fun lensPillLabel(lens: CameraNodeInfo, selected: Boolean): String {
    return when (lens.id) {
        "3" -> if (selected) "0.6x" else "0.6"
        "0" -> if (selected) "1x" else "1"
        "2" -> if (selected) "2x" else "2"
        "5" -> if (selected) "5x" else "5"
        "4" -> if (selected) "Macro" else "M"
        else -> lens.shortBadge
    }
}

@Composable
private fun MiuiBottomDeck(
    lastCapturedPhoto: CapturedPhoto?,
    canCaptureStill: Boolean,
    isCapturing: Boolean,
    hasFrontCamera: Boolean,
    isFrontSelected: Boolean,
    onCapture: () -> Unit,
    onOpenGallery: () -> Unit,
    onToggleFrontCamera: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .padding(top = 12.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(bottom = 18.dp),
        ) {
            Text(
                text = if (isFrontSelected) "Photo • Frontale" else "Photo",
                style = MaterialTheme.typography.titleMedium,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 34.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            GalleryThumbnailButton(
                lastCapturedPhoto = lastCapturedPhoto,
                onClick = onOpenGallery,
            )

            MiuiShutterButton(
                enabled = canCaptureStill,
                capturing = isCapturing,
                onClick = onCapture,
            )

            FrontSwitchButton(
                enabled = hasFrontCamera,
                isFrontSelected = isFrontSelected,
                onClick = onToggleFrontCamera,
            )
        }
    }
}

@Composable
private fun GalleryThumbnailButton(
    lastCapturedPhoto: CapturedPhoto?,
    onClick: () -> Unit,
) {
    val thumb = lastCapturedPhoto?.thumbnail
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = CircleShape,
        border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier
            .size(50.dp)
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .testTag("gallery_button"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (thumb != null) {
                val imageBitmap = remember(thumb) { thumb.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = stringResource(R.string.gallery_open_cd),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Outlined.PhotoLibrary,
                    contentDescription = stringResource(R.string.gallery_open_cd),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun FrontSwitchButton(
    enabled: Boolean,
    isFrontSelected: Boolean,
    onClick: () -> Unit,
) {
    var flipTurns by remember { mutableIntStateOf(0) }
    val rotation by animateFloatAsState(
        targetValue = flipTurns * 180f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "front_switch_rotation",
    )

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = CircleShape,
        border = BorderStroke(
            width = if (isFrontSelected) 1.5.dp else 1.dp,
            color = if (isFrontSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        ),
        modifier = Modifier
            .size(50.dp)
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(enabled = enabled) {
                flipTurns += 1
                onClick()
            }
            .testTag("flip_camera_button"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.Cameraswitch,
                contentDescription = stringResource(R.string.flip_camera_cd),
                tint = if (isFrontSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

@Composable
private fun MiuiShutterButton(
    enabled: Boolean,
    capturing: Boolean,
    onClick: () -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val innerScale by animateFloatAsState(
        targetValue = if (isPressed) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "shutter_scale",
    )

    val ringColor = when {
        capturing -> MaterialTheme.colorScheme.primary
        enabled -> MaterialTheme.colorScheme.onBackground
        else -> MaterialTheme.colorScheme.onBackground.copy(alpha = 0.3f)
    }
    val innerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        isDark -> Color.White
        else -> Color(0xFF151519)
    }

    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(width = 3.5.dp, color = ringColor, shape = CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .testTag("shutter_button"),
        contentAlignment = Alignment.Center,
    ) {
        if (capturing) {
            CircularProgressIndicator(
                modifier = Modifier.size(30.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .graphicsLayer {
                        scaleX = innerScale
                        scaleY = innerScale
                    }
                    .clip(CircleShape)
                    .background(innerColor),
            )
        }
    }
}

@Composable
private fun CameraPermissionGate(
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.large,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.widthIn(max = 460.dp),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = CircleShape,
                    modifier = Modifier.size(64.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.CameraAlt,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text(
                    text = stringResource(R.string.camera_permission_title),
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.camera_permission_desc),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(22.dp))
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("grant_camera_permission_button"),
                ) {
                    Text(stringResource(R.string.camera_permission_button))
                }
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenAppSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("open_settings_button"),
                ) {
                    Text(stringResource(R.string.camera_permission_settings))
                }
            }
        }
    }
}

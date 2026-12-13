package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Brush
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
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaFlashMode
import com.example.camera.model.SessionVisualState
import com.example.ui.components.CameraInspectorSheet
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.MiuiContinuousZoomDeck
import com.example.ui.components.OpticaSettingsScreen
import com.example.ui.components.PortraitApertureControlBar
import com.example.ui.components.currentDisplayRotation
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun OpticaCameraScreen(
    viewModel: OpticaViewModel,
    isDarkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onPermissionChanged(granted)
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onAudioPermissionChanged(granted)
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
            val mime = context.contentResolver.getType(uri) ?: "image/*"
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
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
        val camGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        val audioGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        viewModel.onAudioPermissionChanged(audioGranted)
        if (camGranted) {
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
                isDarkTheme = isDarkTheme,
                onSurfaceAvailable = viewModel::attachSurface,
                onSurfaceDestroyed = viewModel::detachSurface,
                onSelectLens = viewModel::selectLensChip,
                onContinuousZoom = viewModel::onContinuousZoomChanged,
                onPinchZoom = viewModel::onPinchZoomScale,
                onToggleZoomRuler = viewModel::setZoomRulerExpanded,
                onSelectMode = { mode, snap ->
                    if (mode == OpticaCameraMode.VIDEO && !uiState.hasAudioPermission) {
                        val audioOk = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (audioOk) {
                            viewModel.onAudioPermissionChanged(true)
                        } else {
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    viewModel.selectCameraMode(mode, snap)
                },
                onToggleFrontCamera = viewModel::toggleFrontCamera,
                onRetryCamera = viewModel::retryCurrentCamera,
                onShutterClick = { screenAspect ->
                    val rot = currentDisplayRotation(context)
                    viewModel.onShutterClick(rot, screenAspect)
                },
                onTapToFocus = viewModel::onTapToFocus,
                onCycleFlash = viewModel::cycleFlashMode,
                onCycleRatio = viewModel::cycleAspectRatio,
                onToggleGrid = viewModel::toggleGrid,
                onApertureChange = viewModel::setPortraitAperture,
                onOpenSettings = { viewModel.setSettingsOpen(true) },
                onOpenInspector = { viewModel.setInspectorOpen(true) },
                onOpenGallery = {
                    val last = uiState.lastCapturedPhoto
                    if (last != null) {
                        val mime = if (last.isVideo) "video/mp4" else "image/jpeg"
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(last.uri, mime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        val launched = runCatching { context.startActivity(viewIntent) }.isSuccess
                        if (!launched) {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                            )
                        }
                    } else {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                        )
                    }
                },
            )
        }

        AnimatedVisibility(
            visible = uiState.showSettingsSheet,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
        ) {
            OpticaSettingsScreen(
                settings = uiState.userSettings,
                activeCameraSupportsRaw = uiState.selectedCamera?.supportsRaw == true,
                activeLogPath = uiState.activeLogPath,
                onSelectTheme = viewModel::setThemePreference,
                onSelectAspectRatio = viewModel::setAspectRatio,
                onSelectPhotoResolution = viewModel::setPhotoResolution,
                onSelectOutputFormat = viewModel::setOutputFormat,
                onSelectVideoResolution = viewModel::setVideoResolution,
                onToggleGrid = viewModel::toggleGrid,
                onOpenInspector = { viewModel.setInspectorOpen(true) },
                onClose = { viewModel.setSettingsOpen(false) },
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
    isDarkTheme: Boolean,
    onSurfaceAvailable: (PreviewSurfaceHandle) -> Unit,
    onSurfaceDestroyed: (Long) -> Unit,
    onSelectLens: (String, (() -> Bitmap?)?) -> Unit,
    onContinuousZoom: (Float, (() -> Bitmap?)?) -> Unit,
    onPinchZoom: (Float, (() -> Bitmap?)?) -> Unit,
    onToggleZoomRuler: (Boolean) -> Unit,
    onSelectMode: (OpticaCameraMode, (() -> Bitmap?)?) -> Unit,
    onToggleFrontCamera: ((() -> Bitmap?)?) -> Unit,
    onRetryCamera: () -> Unit,
    onShutterClick: (Float?) -> Unit,
    onTapToFocus: (Float, Float, Float, Float) -> Unit,
    onCycleFlash: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
    onApertureChange: (Float) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenInspector: () -> Unit,
    onOpenGallery: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val selected = uiState.selectedCamera
    var snapshotProvider by remember { mutableStateOf<(() -> Bitmap?)?>(null) }

    var showDelayedOpening by remember { mutableStateOf(false) }
    val isOpening = uiState.sessionState is SessionVisualState.Opening
    LaunchedEffect(isOpening, uiState.selectedCameraId) {
        if (isOpening) {
            showDelayedOpening = false
            delay(1150L)
            showDelayedOpening = true
        } else {
            showDelayedOpening = false
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isDarkTheme) Color.Black else MaterialTheme.colorScheme.background),
    ) {
        val portraitScreenAspect = remember(maxWidth, maxHeight) {
            val w = maxWidth.value
            val h = maxHeight.value
            if (w > 0f && h > 0f) minOf(w, h) / maxOf(w, h) else 9f / 19.5f
        }

        // Layer 0: Edge-to-edge live viewfinder canvas
        CameraPreviewSurface(
            surfaceKey = uiState.surfaceInstanceKey,
            useSurfaceView = uiState.usesSurfaceView,
            previewSize = uiState.effectivePreviewSize ?: selected?.selectedPreviewSize,
            facing = selected?.facing ?: CameraFacingKind.BACK,
            cameraMode = uiState.cameraMode,
            aspectRatio = uiState.aspectRatio,
            showGrid = uiState.showGrid,
            focusReticle = uiState.focusReticle,
            captureFlashTick = uiState.captureFlashTick,
            onSurfaceAvailable = onSurfaceAvailable,
            onSurfaceDestroyed = onSurfaceDestroyed,
            onTapToFocus = onTapToFocus,
            onPinchZoomScale = { scale -> onPinchZoom(scale, snapshotProvider) },
            onRegisterSnapshotProvider = { provider -> snapshotProvider = provider },
            yuvFallbackBitmap = uiState.yuvFallbackBitmap,
            portraitBokehBitmap = uiState.portraitBokehBitmap,
            transitionBitmap = uiState.transitionBitmap,
            modifier = Modifier.fillMaxSize(),
        )

        // Layer 1: Translucent frosted Top Bar floating over viewfinder
        MiuiTranslucentTopBar(
            isDarkTheme = isDarkTheme,
            flashMode = uiState.flashMode,
            hasFlash = selected?.hasFlash == true,
            isVideoMode = uiState.cameraMode == OpticaCameraMode.VIDEO,
            aspectRatio = uiState.aspectRatio,
            showGrid = uiState.showGrid,
            isRecording = uiState.sessionState is SessionVisualState.Recording,
            onCycleFlash = onCycleFlash,
            onCycleRatio = onCycleRatio,
            onToggleGrid = onToggleGrid,
            onOpenSettings = onOpenSettings,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Layer 2: Status / Recording / Portrait / Night / Error overlays
        val session = uiState.sessionState
        if (session is SessionVisualState.Recording) {
            RecordingTimerPill(
                elapsedSec = session.elapsedSec,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 62.dp),
            )
        } else if (session is SessionVisualState.NightProcessing) {
            NightProcessingPill(
                progress = session.progress,
                modifier = Modifier.align(Alignment.Center),
            )
        } else if (session is SessionVisualState.PortraitProcessing) {
            PortraitProcessingPill(
                stepLabel = session.stepLabel,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        AnimatedVisibility(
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

        if (session is SessionVisualState.Error) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                modifier = Modifier
                    .align(Alignment.Center)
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

        AnimatedVisibility(
            visible = uiState.statusBannerMessage != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp, start = 20.dp, end = 20.dp),
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.64f),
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

        // Layer 3: Floating Controls + Translucent Bottom Deck
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                visible = uiState.cameraMode == OpticaCameraMode.PORTRAIT &&
                    session !is SessionVisualState.Error,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                PortraitApertureControlBar(
                    apertureFStop = uiState.portraitApertureFStop,
                    onApertureChange = onApertureChange,
                )
            }

            MiuiContinuousZoomDeck(
                rearLenses = uiState.visibleRearLensesForMode,
                selectedCameraId = uiState.selectedCameraId,
                isFrontSelected = uiState.isFrontCameraSelected,
                globalZoom = uiState.globalZoom,
                minZoom = uiState.minGlobalZoom,
                maxZoom = uiState.maxGlobalZoom,
                isRulerExpanded = uiState.isZoomRulerExpanded,
                onToggleRuler = onToggleZoomRuler,
                onSelectLens = { id -> onSelectLens(id, snapshotProvider) },
                onContinuousZoomChange = { z -> onContinuousZoom(z, snapshotProvider) },
                modifier = Modifier.padding(bottom = 10.dp),
            )

            MiuiTranslucentBottomDeck(
                isDarkTheme = isDarkTheme,
                cameraMode = uiState.cameraMode,
                lastCapturedPhoto = uiState.lastCapturedPhoto,
                canUseShutter = uiState.canUseShutter,
                isCapturing = session is SessionVisualState.Capturing ||
                    session is SessionVisualState.PortraitProcessing ||
                    session is SessionVisualState.NightProcessing,
                isRecording = session is SessionVisualState.Recording,
                hasFrontCamera = uiState.hasFrontCamera,
                isFrontSelected = uiState.isFrontCameraSelected,
                onSelectMode = { mode ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectMode(mode, snapshotProvider)
                },
                onShutterClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onShutterClick(portraitScreenAspect)
                },
                onOpenGallery = onOpenGallery,
                onToggleFrontCamera = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleFrontCamera(snapshotProvider)
                },
            )
        }
    }
}

@Composable
private fun MiuiTranslucentTopBar(
    isDarkTheme: Boolean,
    flashMode: OpticaFlashMode,
    hasFlash: Boolean,
    isVideoMode: Boolean,
    aspectRatio: OpticaAspectRatio,
    showGrid: Boolean,
    isRecording: Boolean,
    onCycleFlash: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val barTint = if (isDarkTheme) Color(0xFF0C0C10) else Color(0xFFF6F6F9)
    val iconTint = if (isDarkTheme) Color.White else Color(0xFF141418)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(barTint.copy(alpha = if (isDarkTheme) 0.56f else 0.78f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // Flash control
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .clickable(enabled = !isRecording) { onCycleFlash() }
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("flash_button"),
            ) {
                val flashIcon = when {
                    !hasFlash || flashMode == OpticaFlashMode.OFF -> Icons.Rounded.FlashOff
                    flashMode == OpticaFlashMode.AUTO -> Icons.Rounded.FlashAuto
                    flashMode == OpticaFlashMode.ON -> Icons.Rounded.FlashOn
                    else -> Icons.Rounded.FlashlightOn
                }
                val flashActive = hasFlash && flashMode != OpticaFlashMode.OFF
                Icon(
                    imageVector = flashIcon,
                    contentDescription = stringResource(R.string.flash_mode_cd),
                    tint = when {
                        !hasFlash -> iconTint.copy(alpha = 0.32f)
                        flashActive -> MaterialTheme.colorScheme.primary
                        else -> iconTint.copy(alpha = 0.85f)
                    },
                    modifier = Modifier.size(21.dp),
                )
                if (flashActive) {
                    Text(
                        text = flashMode.label,
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }

            // Aspect ratio pill
            if (!isVideoMode) {
                Surface(
                    color = iconTint.copy(alpha = 0.12f),
                    shape = CircleShape,
                    border = BorderStroke(0.75.dp, iconTint.copy(alpha = 0.22f)),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(enabled = !isRecording) { onCycleRatio() }
                        .testTag("ratio_button"),
                ) {
                    Text(
                        text = aspectRatio.label,
                        color = iconTint,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            } else {
                Spacer(modifier = Modifier.size(48.dp))
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onToggleGrid,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("grid_toggle_button"),
                ) {
                    Icon(
                        imageVector = if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                        contentDescription = stringResource(R.string.grid_toggle_cd),
                        tint = if (showGrid) MaterialTheme.colorScheme.primary else iconTint.copy(alpha = 0.84f),
                        modifier = Modifier.size(21.dp),
                    )
                }

                IconButton(
                    onClick = onOpenSettings,
                    enabled = !isRecording,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("settings_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.settings_open_cd),
                        tint = iconTint.copy(alpha = if (isRecording) 0.35f else 0.9f),
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        HorizontalDivider(
            thickness = 0.5.dp,
            color = iconTint.copy(alpha = 0.08f),
        )
    }
}

@Composable
private fun MiuiTranslucentBottomDeck(
    isDarkTheme: Boolean,
    cameraMode: OpticaCameraMode,
    lastCapturedPhoto: CapturedPhoto?,
    canUseShutter: Boolean,
    isCapturing: Boolean,
    isRecording: Boolean,
    hasFrontCamera: Boolean,
    isFrontSelected: Boolean,
    onSelectMode: (OpticaCameraMode) -> Unit,
    onShutterClick: () -> Unit,
    onOpenGallery: () -> Unit,
    onToggleFrontCamera: () -> Unit,
) {
    val deckBase = if (isDarkTheme) Color(0xFF0C0C10) else Color(0xFFF6F6F9)
    val textColor = if (isDarkTheme) Color.White else Color(0xFF141418)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(deckBase.copy(alpha = if (isDarkTheme) 0.60f else 0.84f))
            .navigationBarsPadding()
            .padding(bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalDivider(
            thickness = 0.5.dp,
            color = textColor.copy(alpha = 0.08f),
            modifier = Modifier.padding(bottom = 8.dp),
        )
        // Horizontal MIUI/iOS Camera Mode Strip
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            contentPadding = PaddingValues(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(OpticaCameraMode.entries) { mode ->
                val selected = mode == cameraMode
                val labelColor by animateColorAsState(
                    targetValue = when {
                        selected -> MaterialTheme.colorScheme.primary
                        else -> textColor.copy(alpha = 0.72f)
                    },
                    label = "mode_strip_color",
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isRecording && !isCapturing) { onSelectMode(mode) }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("mode_${mode.name}"),
                ) {
                    Text(
                        text = mode.label,
                        color = labelColor,
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .size(4.5.dp)
                            .clip(CircleShape)
                            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
                    )
                }
            }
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

            MiuiAdaptiveShutterButton(
                isDarkTheme = isDarkTheme,
                cameraMode = cameraMode,
                enabled = canUseShutter,
                capturing = isCapturing,
                recording = isRecording,
                onClick = onShutterClick,
            )

            FrontSwitchButton(
                enabled = hasFrontCamera && !isRecording,
                isFrontSelected = isFrontSelected,
                onClick = onToggleFrontCamera,
            )
        }
    }
}

@Composable
private fun RecordingTimerPill(
    elapsedSec: Long,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "rec_dot_blink")
    val dotAlpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse),
        label = "rec_dot_alpha",
    )
    val mins = elapsedSec / 60L
    val secs = elapsedSec % 60L
    Surface(
        color = Color(0xFF141418).copy(alpha = 0.72f),
        shape = CircleShape,
        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .graphicsLayer { alpha = dotAlpha }
                    .clip(CircleShape)
                    .background(Color(0xFFFF3B30)),
            )
            Text(
                text = String.format(Locale.US, "%02d:%02d", mins, secs),
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun NightProcessingPill(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF101014).copy(alpha = 0.76f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                progress = { progress.coerceIn(0.05f, 1f) },
                modifier = Modifier.size(22.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.5.dp,
            )
            Text(
                text = "Pose longue Nuit…",
                color = Color.White,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun PortraitProcessingPill(
    stepLabel: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xFF101014).copy(alpha = 0.80f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.5.dp,
            )
            Text(
                text = stepLabel,
                color = Color.White,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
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
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
        shape = CircleShape,
        border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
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
                if (lastCapturedPhoto.isVideo) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.58f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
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
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 200f),
        label = "front_switch_rotation",
    )

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
        shape = CircleShape,
        border = BorderStroke(
            width = if (isFrontSelected) 1.5.dp else 1.dp,
            color = if (isFrontSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.7f),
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
                    MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.35f)
                },
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

@Composable
private fun MiuiAdaptiveShutterButton(
    isDarkTheme: Boolean,
    cameraMode: OpticaCameraMode,
    enabled: Boolean,
    capturing: Boolean,
    recording: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val innerScale by animateFloatAsState(
        targetValue = if (isPressed) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 400f),
        label = "shutter_scale",
    )
    val innerCorner by animateDpAsState(
        targetValue = if (recording) 8.dp else 30.dp,
        label = "shutter_corner",
    )
    val innerSize by animateDpAsState(
        targetValue = if (recording) 28.dp else 60.dp,
        label = "shutter_size",
    )

    val ringColor = when {
        capturing -> MaterialTheme.colorScheme.primary
        recording -> Color(0xFFFF3B30)
        !enabled -> MaterialTheme.colorScheme.onBackground.copy(alpha = 0.3f)
        cameraMode == OpticaCameraMode.NIGHT || cameraMode == OpticaCameraMode.PORTRAIT ->
            MaterialTheme.colorScheme.primary
        else -> if (isDarkTheme) Color.White else Color(0xFF151519)
    }
    val innerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        cameraMode == OpticaCameraMode.VIDEO -> Color(0xFFFF3B30)
        isDarkTheme -> Color.White
        else -> Color(0xFF151519)
    }

    val cd = when {
        recording -> stringResource(R.string.stop_video_cd)
        cameraMode == OpticaCameraMode.VIDEO -> stringResource(R.string.record_video_cd)
        else -> stringResource(R.string.capture_shutter_cd)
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
                onClickLabel = cd,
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
                    .size(innerSize)
                    .graphicsLayer {
                        scaleX = innerScale
                        scaleY = innerScale
                    }
                    .clip(RoundedCornerShape(innerCorner))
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
            .background(MaterialTheme.colorScheme.background)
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

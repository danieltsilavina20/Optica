package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.HdrStrong
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Portrait
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.camera.LivePortraitMaskFrame
import com.example.camera.OpticaPhotoEffect
import com.example.camera.OpticaUiState
import com.example.camera.OpticaViewModel
import com.example.camera.PreviewSurfaceHandle
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaFlashMode
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.PortraitSubjectMode
import com.example.camera.model.SessionVisualState
import com.example.camera.model.SubjectBoxNorm
import com.example.ui.components.CameraInspectorSheet
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.HyperOsZoomControl
import com.example.ui.components.OpticaSettingsScreen
import com.example.ui.components.currentDisplayRotation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun OpticaCameraScreen(
    viewModel: OpticaViewModel,
    isDarkTheme: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val aiCamDetection by viewModel.aiCamDetection.collectAsStateWithLifecycle()
    val trackedSubjectBox by viewModel.trackedSubjectBox.collectAsStateWithLifecycle()
    val detectedFaceBoxes by viewModel.detectedFaceBoxes.collectAsStateWithLifecycle()
    var permissionPromptCompleted by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionPromptCompleted = true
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
            permissionPromptCompleted = true
            viewModel.onPermissionChanged(true)
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    BackHandler(enabled = uiState.showModesDrawer && !uiState.showSettingsSheet) {
        viewModel.setModesDrawerOpen(false)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (!uiState.hasCameraPermission) {
            if (permissionPromptCompleted) {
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
            }
        } else {
            OpticaViewfinderWorkspace(
                uiState = uiState,
                aiCamDetection = aiCamDetection,
                livePortraitMaskFlow = viewModel.livePortraitMask,
                trackedSubjectBox = trackedSubjectBox,
                detectedFaceBoxes = detectedFaceBoxes,
                isDarkTheme = isDarkTheme,
                onSurfaceAvailable = viewModel::attachSurface,
                onSurfaceDestroyed = viewModel::detachSurface,
                onFirstFrameRendered = viewModel::onPreviewFirstFrameRendered,
                onSelectLens = viewModel::selectLensChip,
                onSelectMacro = viewModel::selectMacroShortcut,
                onSetModesDrawerOpen = viewModel::setModesDrawerOpen,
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
                onFocusExposureBiasChange = viewModel::setFocusExposureBiasEv,
                onFocusExposureInteraction = viewModel::touchFocusReticle,
                onCycleFlash = viewModel::cycleFlashMode,
                onCycleHdr = viewModel::cycleHdrMode,
                onCycleRatio = viewModel::cycleAspectRatio,
                onToggleGrid = viewModel::toggleGrid,
                onToggleEffectsPicker = viewModel::toggleEffectsPicker,
                onSelectPhotoEffect = viewModel::selectPhotoEffect,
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
                onToggleSubjectTracking = viewModel::setSubjectTrackingEnabled,
                onToggleFaceDetection = viewModel::setFaceDetectionEnabled,
                onToggleMirrorSelfie = viewModel::setMirrorSelfie,
                onToggleEffectsEnabled = viewModel::setEffectsEnabled,
                onToggleWatermark = viewModel::setWatermarkEnabled,
                onSelectWatermarkStyle = viewModel::setWatermarkStyle,
                onChangeWatermarkCustomText = viewModel::setWatermarkCustomText,
                onToggleEnabledMode = viewModel::toggleEnabledMode,
                onMoveModeUp = viewModel::moveModeUp,
                onMoveModeDown = viewModel::moveModeDown,
                onResetEnabledModes = viewModel::resetEnabledModes,
                onExportPdfGuide = {
                    viewModel.exportReproductionGuidePdf { uri ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/pdf"
                            putExtra(Intent.EXTRA_SUBJECT, "Optica Tucana — Guide de reproduction PDF")
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "Exporter le guide PDF"))
                    }
                },
                onOpenInspector = { viewModel.setInspectorOpen(true) },
                onClose = { viewModel.setSettingsOpen(false) },
            )
        }

        if (uiState.showInspectorSheet) {
            CameraInspectorSheet(
                selectedCamera = uiState.selectedCamera,
                allCameras = uiState.cameras,
                telemetry = uiState.telemetry,
                halCapabilities = uiState.halCapabilities,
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
    aiCamDetection: AiCamDetectionState,
    livePortraitMaskFlow: StateFlow<LivePortraitMaskFrame?>,
    trackedSubjectBox: SubjectBoxNorm?,
    detectedFaceBoxes: List<SubjectBoxNorm>,
    isDarkTheme: Boolean,
    onSurfaceAvailable: (PreviewSurfaceHandle) -> Unit,
    onSurfaceDestroyed: (Long) -> Unit,
    onFirstFrameRendered: (String) -> Unit,
    onSelectLens: (String, (() -> Bitmap?)?) -> Unit,
    onSelectMacro: ((() -> Bitmap?)?) -> Unit,
    onSetModesDrawerOpen: (Boolean) -> Unit,
    onContinuousZoom: (Float, (() -> Bitmap?)?) -> Unit,
    onPinchZoom: (Float, (() -> Bitmap?)?) -> Unit,
    onToggleZoomRuler: (Boolean) -> Unit,
    onSelectMode: (OpticaCameraMode, (() -> Bitmap?)?) -> Unit,
    onToggleFrontCamera: ((() -> Bitmap?)?) -> Unit,
    onRetryCamera: () -> Unit,
    onShutterClick: (Float?) -> Unit,
    onTapToFocus: (Float, Float, Float, Float, Float, Float) -> Unit,
    onFocusExposureBiasChange: (Float) -> Unit,
    onFocusExposureInteraction: () -> Unit,
    onCycleFlash: () -> Unit,
    onCycleHdr: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
    onToggleEffectsPicker: () -> Unit,
    onSelectPhotoEffect: (OpticaPhotoEffect) -> Unit,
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
            delay(2600L)
            showDelayedOpening = true
        } else {
            showDelayedOpening = false
        }
    }

    val isEdgeToEdgePreview = uiState.aspectRatio == OpticaAspectRatio.FULL_SCREEN ||
        uiState.aspectRatio == OpticaAspectRatio.RATIO_16_9 ||
        uiState.cameraMode == OpticaCameraMode.VIDEO

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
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
            cameraId = uiState.selectedCameraId,
            onSurfaceAvailable = onSurfaceAvailable,
            onSurfaceDestroyed = onSurfaceDestroyed,
            onTapToFocus = onTapToFocus,
            onFocusExposureBiasChange = onFocusExposureBiasChange,
            onFocusExposureInteraction = onFocusExposureInteraction,
            onPinchZoomScale = { scale -> onPinchZoom(scale, snapshotProvider) },
            onRegisterSnapshotProvider = { provider -> snapshotProvider = provider },
            yuvFallbackBitmap = uiState.yuvFallbackBitmap,
            livePortraitMaskFlow = livePortraitMaskFlow,
            trackedSubjectBox = trackedSubjectBox,
            subjectTrackingEnabled = uiState.userSettings.subjectTrackingEnabled,
            detectedFaceBoxes = detectedFaceBoxes,
            faceDetectionEnabled = uiState.userSettings.faceDetectionEnabled,
            portraitApertureFStop = uiState.portraitApertureFStop,
            liveFocusDistanceNorm = uiState.liveFocusDistanceNorm,
            liveAfFocused = uiState.liveAfFocused,
            transitionBitmap = uiState.transitionBitmap,
            transitionAnchorZoom = uiState.transitionAnchorZoom,
            currentGlobalZoom = uiState.globalZoom,
            macroBridgeScale = uiState.macroBridgeScale,
            transitionAlignDxNorm = uiState.transitionAlignDxNorm,
            transitionAlignDyNorm = uiState.transitionAlignDyNorm,
            isZoomHandoverActive = uiState.isZoomHandoverActive,
            isAwaitingFirstFrame = uiState.isAwaitingNewSessionFirstFrame,
            activePhotoEffect = if (uiState.userSettings.effectsEnabled) uiState.activePhotoEffect else OpticaPhotoEffect.ORIGINAL,
            onFirstFrameRendered = onFirstFrameRendered,
            modifier = Modifier.fillMaxSize(),
        )

        val session = uiState.sessionState
        val isCapturingNow = session is SessionVisualState.Capturing ||
            session is SessionVisualState.HdrProcessing ||
            session is SessionVisualState.PortraitProcessing ||
            session is SessionVisualState.AiCamProcessing ||
            session is SessionVisualState.NightProcessing

        // Layer 1: Transparent / gradient floating Top Bar + optional sleek effects strip
        Column(
            modifier = Modifier.align(Alignment.TopCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MiuiTranslucentTopBar(
                isEdgeToEdge = isEdgeToEdgePreview,
                flashMode = uiState.flashMode,
                hasFlash = selected?.hasFlash == true,
                hdrMode = uiState.hdrMode,
                showHdrControl = uiState.cameraMode == OpticaCameraMode.PHOTO ||
                    uiState.cameraMode == OpticaCameraMode.PORTRAIT,
                isVideoMode = uiState.cameraMode == OpticaCameraMode.VIDEO,
                isAiCamMode = uiState.cameraMode == OpticaCameraMode.AI_CAM,
                aiCamDetection = aiCamDetection,
                aspectRatio = uiState.aspectRatio,
                showGrid = uiState.showGrid,
                effectsEnabled = uiState.userSettings.effectsEnabled,
                showEffectsPicker = uiState.showEffectsPicker,
                hasActiveEffect = uiState.activePhotoEffect != OpticaPhotoEffect.ORIGINAL,
                isRecording = session is SessionVisualState.Recording,
                isCapturing = isCapturingNow,
                onCycleFlash = onCycleFlash,
                onCycleHdr = onCycleHdr,
                onCycleRatio = onCycleRatio,
                onToggleGrid = onToggleGrid,
                onToggleEffectsPicker = onToggleEffectsPicker,
                onOpenSettings = onOpenSettings,
            )

            AnimatedVisibility(
                visible = uiState.userSettings.effectsEnabled && uiState.showEffectsPicker && session !is SessionVisualState.Recording,
                enter = fadeIn(tween(180)) + slideInVertically(initialOffsetY = { -it / 3 }),
                exit = fadeOut(tween(140)) + slideOutVertically(targetOffsetY = { -it / 3 }),
            ) {
                PhotoEffectsStrip(
                    selectedEffect = uiState.activePhotoEffect,
                    onSelectEffect = onSelectPhotoEffect,
                )
            }
        }

        // Layer 2: Minimal recording timer (no center processing text overlays — GCam spinner lives on gallery thumbnail)
        if (session is SessionVisualState.Recording) {
            RecordingTimerPill(
                elapsedSec = session.elapsedSec,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 62.dp),
            )
        }

        AnimatedVisibility(
            visible = ((showDelayedOpening && isOpening) || uiState.isClosingHal) && !uiState.isZoomHandoverActive,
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
                color = Color(0xFF14151A).copy(alpha = 0.94f),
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
                        color = Color.White.copy(alpha = 0.78f),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = onOpenInspector,
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Text("Journal", color = Color.White)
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

        // Large centered Mi Camera zoom readout (e.g. "0.6X") while zooming
        AnimatedVisibility(
            visible = (uiState.isZoomActive || uiState.isZoomRulerExpanded) && !uiState.showModesDrawer,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(160)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 86.dp),
        ) {
            Text(
                text = com.example.ui.components.formatZoomBadge(uiState.globalZoom, showSuffix = true)
                    .uppercase(Locale.US),
                color = Color.White,
                fontSize = 30.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp,
                style = TextStyle(
                    fontFeatureSettings = "tnum",
                    shadow = Shadow(Color.Black.copy(alpha = 0.65f), Offset(0f, 1.5f), 6f),
                ),
            )
        }

        // Lightweight static translucent scrim (GPU alpha only, zero layout churn)
        if (uiState.showModesDrawer) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.24f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSetModesDrawerOpen(false) },
                    ),
            )
        }

        // Unified Layer 3/4: Floating Leica Controls + Single Stretching Bottom Mode Deck
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                visible = !uiState.showModesDrawer,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(120)),
            ) {
                HyperOsZoomControl(
                    selectedCameraId = uiState.selectedCameraId,
                    isFrontSelected = uiState.isFrontCameraSelected,
                    hasMacroLens = uiState.rearLenses.any { it.id == "4" },
                    hasUwLens = uiState.rearLenses.any { it.id == "3" },
                    has2xLens = uiState.rearLenses.any { it.id == "2" },
                    has5xLens = uiState.rearLenses.any { it.id == "5" },
                    globalZoom = uiState.globalZoom,
                    minZoom = uiState.minGlobalZoom,
                    maxZoom = uiState.maxGlobalZoom,
                    isZoomActive = uiState.isZoomActive,
                    isRulerExpanded = uiState.isZoomRulerExpanded,
                    onToggleRuler = onToggleZoomRuler,
                    onContinuousZoomChange = { z -> onContinuousZoom(z, snapshotProvider) },
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }

            val deckScope = rememberCoroutineScope()
            LeicaUnifiedBottomDeck(
                isEdgeToEdge = isEdgeToEdgePreview,
                isExpanded = uiState.showModesDrawer,
                cameraMode = uiState.cameraMode,
                primaryModes = uiState.primaryModes,
                secondaryModes = uiState.secondaryModes,
                rearLenses = uiState.rearLenses,
                selectedCameraId = uiState.selectedCameraId,
                isMacroSelected = uiState.selectedCameraId == "4",
                showGrid = uiState.showGrid,
                lastCapturedPhoto = uiState.lastCapturedPhoto,
                quickThumbnailBitmap = uiState.quickThumbnailBitmap,
                isProcessingGallery = uiState.isBackgroundProcessing,
                processingProgress = uiState.processingProgress,
                canUseShutter = uiState.canUseShutter,
                isCapturing = isCapturingNow,
                isRecording = session is SessionVisualState.Recording,
                hasFrontCamera = uiState.hasFrontCamera,
                isFrontSelected = uiState.isFrontCameraSelected,
                onSelectMode = { mode, fromDrawer ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (fromDrawer) {
                        onSetModesDrawerOpen(false)
                        // Let the drawer dismiss cleanly on this frame before swapping camera surfaces
                        deckScope.launch {
                            delay(24L)
                            onSelectMode(mode, snapshotProvider)
                        }
                    } else {
                        onSelectMode(mode, snapshotProvider)
                    }
                },
                onSelectMacro = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSetModesDrawerOpen(false)
                    deckScope.launch {
                        delay(24L)
                        onSelectMacro(snapshotProvider)
                    }
                },
                onSelectLens = { id ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectLens(id, snapshotProvider)
                },
                onToggleGrid = onToggleGrid,
                onOpenSettings = {
                    onSetModesDrawerOpen(false)
                    onOpenSettings()
                },
                onSetExpanded = { open ->
                    if (session !is SessionVisualState.Recording) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSetModesDrawerOpen(open)
                    }
                },
                onShutterClick = {
                    if (uiState.showModesDrawer) {
                        onSetModesDrawerOpen(false)
                    } else {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onShutterClick(portraitScreenAspect)
                    }
                },
                onOpenGallery = {
                    if (uiState.showModesDrawer) onSetModesDrawerOpen(false)
                    onOpenGallery()
                },
                onToggleFrontCamera = {
                    if (uiState.showModesDrawer) onSetModesDrawerOpen(false)
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleFrontCamera(snapshotProvider)
                },
            )
        }
    }
}

@Composable
private fun MiuiTranslucentTopBar(
    isEdgeToEdge: Boolean,
    flashMode: OpticaFlashMode,
    hasFlash: Boolean,
    hdrMode: OpticaHdrMode,
    showHdrControl: Boolean,
    isVideoMode: Boolean,
    isAiCamMode: Boolean,
    aiCamDetection: AiCamDetectionState,
    aspectRatio: OpticaAspectRatio,
    showGrid: Boolean,
    effectsEnabled: Boolean,
    showEffectsPicker: Boolean,
    hasActiveEffect: Boolean,
    isRecording: Boolean,
    isCapturing: Boolean,
    onCycleFlash: () -> Unit,
    onCycleHdr: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
    onToggleEffectsPicker: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val topBrush = remember(isEdgeToEdge) {
        if (isEdgeToEdge) {
            Brush.verticalGradient(
                colors = listOf(
                    Color.Black.copy(alpha = 0.42f),
                    Color.Black.copy(alpha = 0.16f),
                    Color.Transparent,
                ),
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF0A0B0F).copy(alpha = 0.62f),
                    Color(0xFF0A0B0F).copy(alpha = 0.24f),
                    Color.Transparent,
                ),
            )
        }
    }
    val iconShadow = remember { Shadow(Color.Black.copy(alpha = 0.7f), Offset(0f, 1.5f), 4f) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(topBrush),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // Left: Flash control (hidden in AI Cam — AI handles scene/exposure automatically)
            if (!isAiCamMode) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(enabled = !isRecording) { onCycleFlash() }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("flash_button"),
                ) {
                    val flashActive = hasFlash && flashMode != OpticaFlashMode.OFF
                    LeicaFlashIcon(
                        flashMode = flashMode,
                        hasFlash = hasFlash,
                        tint = when {
                            !hasFlash -> Color.White.copy(alpha = 0.36f)
                            flashActive -> MaterialTheme.colorScheme.primary
                            else -> Color.White.copy(alpha = 0.94f)
                        },
                        modifier = Modifier.size(21.dp),
                    )
                    if (flashActive) {
                        Text(
                            text = flashMode.label,
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TextStyle(shadow = iconShadow),
                            modifier = Modifier.padding(start = 5.dp),
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.size(48.dp))
            }

            // Center controls: AI Cam live scene/subject pill OR HDR + Aspect Ratio
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isAiCamMode) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.80f)),
                        modifier = Modifier
                            .defaultMinSize(minHeight = 36.dp)
                            .testTag("ai_cam_badge"),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = stringResource(R.string.ai_cam_badge_cd),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "AI · ${aiCamDetection.badgeLabel}",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    if (showHdrControl) {
                        val hdrTint = when (hdrMode) {
                            OpticaHdrMode.OFF -> Color.White.copy(alpha = 0.56f)
                            OpticaHdrMode.HDR -> Color.White
                            OpticaHdrMode.HDR_PLUS -> MaterialTheme.colorScheme.primary
                            OpticaHdrMode.ENHANCED_HDR -> MaterialTheme.colorScheme.primary
                        }
                        val hdrText = when (hdrMode) {
                            OpticaHdrMode.OFF -> "OFF"
                            OpticaHdrMode.HDR -> "HDR"
                            OpticaHdrMode.HDR_PLUS -> "HDR+"
                            OpticaHdrMode.ENHANCED_HDR -> "HDR++"
                        }
                        // 100% transparent Leica-style floating HDR indicator (zero background pill or border)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(CircleShape)
                                .clickable(enabled = !isRecording && !isCapturing) { onCycleHdr() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("hdr_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.HdrStrong,
                                contentDescription = stringResource(R.string.hdr_mode_cd),
                                tint = hdrTint,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = hdrText,
                                color = hdrTint,
                                fontSize = 11.5.sp,
                                fontWeight = if (hdrMode == OpticaHdrMode.ENHANCED_HDR) FontWeight.ExtraBold else FontWeight.Bold,
                                letterSpacing = 0.4.sp,
                                style = TextStyle(shadow = iconShadow),
                            )
                        }
                    }

                    if (!isVideoMode) {
                        // 100% transparent floating aspect ratio control
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(CircleShape)
                                .clickable(enabled = !isRecording) { onCycleRatio() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("ratio_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = aspectRatio.label,
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.4.sp,
                                style = TextStyle(shadow = iconShadow),
                            )
                        }
                    } else if (!showHdrControl) {
                        Spacer(modifier = Modifier.size(48.dp))
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (effectsEnabled) {
                    IconButton(
                        onClick = onToggleEffectsPicker,
                        enabled = !isRecording,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("effects_toggle_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoFixHigh,
                            contentDescription = "Effets photo",
                            tint = when {
                                showEffectsPicker || hasActiveEffect -> MaterialTheme.colorScheme.primary
                                else -> Color.White.copy(alpha = 0.92f)
                            },
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }

                if (!isAiCamMode) {
                    IconButton(
                        onClick = onToggleGrid,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("grid_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                            contentDescription = stringResource(R.string.grid_toggle_cd),
                            tint = if (showGrid) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.92f),
                            modifier = Modifier.size(21.dp),
                        )
                    }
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
                        tint = Color.White.copy(alpha = if (isRecording) 0.36f else 0.94f),
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}

/**
 * Custom Leica-style precision flash icon drawn via Canvas:
 * razor-sharp italic bolt with refined diagonal strike (OFF), subtle "A" dot badge (AUTO),
 * or balanced continuous rays (TORCH).
 */
@Composable
private fun LeicaFlashIcon(
    flashMode: OpticaFlashMode,
    hasFlash: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val shadowColor = Color.Black.copy(alpha = 0.55f)
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val bolt = Path().apply {
            moveTo(w * 0.58f, h * 0.10f)
            lineTo(w * 0.25f, h * 0.54f)
            lineTo(w * 0.50f, h * 0.54f)
            lineTo(w * 0.42f, h * 0.90f)
            lineTo(w * 0.76f, h * 0.44f)
            lineTo(w * 0.51f, h * 0.44f)
            close()
        }
        val strokeW = (w * 0.068f).coerceAtLeast(1.2f)
        val strokeStyle = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Subtle dark drop silhouette for legibility against bright highlights
        drawPath(
            path = bolt,
            color = shadowColor,
            style = Stroke(width = strokeW + 1.4f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        val isFilled = hasFlash && (flashMode == OpticaFlashMode.ON || flashMode == OpticaFlashMode.TORCH)
        if (isFilled) {
            drawPath(path = bolt, color = tint)
        } else {
            drawPath(path = bolt, color = tint, style = strokeStyle)
        }

        if (!hasFlash || flashMode == OpticaFlashMode.OFF) {
            // Precision diagonal strike-through
            val start = Offset(w * 0.16f, h * 0.18f)
            val end = Offset(w * 0.84f, h * 0.82f)
            drawLine(color = shadowColor, start = start, end = end, strokeWidth = strokeW + 1.6f, cap = StrokeCap.Round)
            drawLine(color = tint, start = start, end = end, strokeWidth = strokeW, cap = StrokeCap.Round)
        } else if (flashMode == OpticaFlashMode.AUTO) {
            // Minimal geometric "A" indicator in bottom-right corner
            val ax = w * 0.78f
            val ayTop = h * 0.62f
            val ayBot = h * 0.90f
            val leg = w * 0.11f
            val aStroke = strokeW * 0.85f
            val aPath = Path().apply {
                moveTo(ax - leg, ayBot)
                lineTo(ax, ayTop)
                lineTo(ax + leg, ayBot)
                moveTo(ax - leg * 0.55f, (ayTop + ayBot) * 0.58f)
                lineTo(ax + leg * 0.55f, (ayTop + ayBot) * 0.58f)
            }
            drawPath(aPath, color = shadowColor, style = Stroke(width = aStroke + 1.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(aPath, color = tint, style = Stroke(width = aStroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else if (flashMode == OpticaFlashMode.TORCH) {
            // Fine symmetrical beam rays indicating continuous illumination
            val rayW = strokeW * 0.82f
            val r1s = Offset(w * 0.76f, h * 0.22f)
            val r1e = Offset(w * 0.90f, h * 0.14f)
            val r2s = Offset(w * 0.82f, h * 0.36f)
            val r2e = Offset(w * 0.94f, h * 0.36f)
            drawLine(color = tint, start = r1s, end = r1e, strokeWidth = rayW, cap = StrokeCap.Round)
            drawLine(color = tint, start = r2s, end = r2e, strokeWidth = rayW, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun PhotoEffectsStrip(
    selectedEffect: OpticaPhotoEffect,
    onSelectEffect: (OpticaPhotoEffect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeAccent = MaterialTheme.colorScheme.primary
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        modifier = modifier
            .fillMaxWidth()
            .testTag("effects_picker_strip"),
    ) {
        items(OpticaPhotoEffect.entries, key = { it.name }) { effect ->
            val isSelected = effect == selectedEffect
            val previewBrush = remember(effect) {
                Brush.linearGradient(
                    colors = listOf(
                        Color(effect.swatchStartHex),
                        Color(effect.swatchEndHex),
                    ),
                )
            }
            val cardShape = RoundedCornerShape(14.dp)
            Surface(
                shape = cardShape,
                color = if (isSelected) {
                    Color(0xFF1A1A1D).copy(alpha = 0.88f)
                } else {
                    Color(0xFF111114).copy(alpha = 0.68f)
                },
                shadowElevation = if (isSelected) 8.dp else 4.dp,
                tonalElevation = if (isSelected) 4.dp else 1.dp,
                border = BorderStroke(
                    width = if (isSelected) 1.4.dp else 0.6.dp,
                    color = if (isSelected) {
                        activeAccent
                    } else {
                        Color.White.copy(alpha = 0.16f)
                    },
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .width(74.dp)
                    .clip(cardShape)
                    .clickable { onSelectEffect(effect) }
                    .testTag("effect_chip_${effect.name}"),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .background(previewBrush),
                        contentAlignment = Alignment.TopEnd,
                    ) {
                        if (isSelected) {
                            Box(
                                modifier = Modifier
                                    .padding(5.dp)
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(Color.White),
                            )
                        } else if (effect.isOpticalRender) {
                            // Tiny subtle optical dot distinguishing rendering styles without clutter
                            Box(
                                modifier = Modifier
                                    .padding(5.dp)
                                    .size(4.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.62f)),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = effect.label,
                            fontSize = 10.5.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) {
                                activeAccent
                            } else {
                                Color.White.copy(alpha = 0.90f)
                            },
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LeicaUnifiedBottomDeck(
    isEdgeToEdge: Boolean,
    isExpanded: Boolean,
    cameraMode: OpticaCameraMode,
    primaryModes: List<OpticaCameraMode>,
    secondaryModes: List<OpticaCameraMode>,
    rearLenses: List<CameraNodeInfo>,
    selectedCameraId: String?,
    isMacroSelected: Boolean,
    showGrid: Boolean,
    lastCapturedPhoto: CapturedPhoto?,
    quickThumbnailBitmap: Bitmap?,
    isProcessingGallery: Boolean,
    processingProgress: Float?,
    canUseShutter: Boolean,
    isCapturing: Boolean,
    isRecording: Boolean,
    hasFrontCamera: Boolean,
    isFrontSelected: Boolean,
    onSelectMode: (OpticaCameraMode, Boolean) -> Unit,
    onSelectMacro: () -> Unit,
    onSelectLens: (String) -> Unit,
    onToggleGrid: () -> Unit,
    onOpenSettings: () -> Unit,
    onSetExpanded: (Boolean) -> Unit,
    onShutterClick: () -> Unit,
    onOpenGallery: () -> Unit,
    onToggleFrontCamera: () -> Unit,
) {
    val density = LocalDensity.current
    val hasMacroLens = remember(rearLenses) { rearLenses.any { it.id == "4" } }
    val drawerModes = remember(secondaryModes) {
        secondaryModes.take(OpticaCameraMode.MAX_SECONDARY_MODES)
    }
    val showMacroInDrawer = hasMacroLens && drawerModes.size < OpticaCameraMode.MAX_SECONDARY_MODES

    // Pre-allocated static brushes & shape: zero per-frame allocations during drawer open/close
    val collapsedBrush = remember(isEdgeToEdge) {
        val baseAlpha = if (isEdgeToEdge) 0.72f else 0.86f
        Brush.verticalGradient(
            colors = listOf(
                Color.Transparent,
                Color(0xFF101012).copy(alpha = baseAlpha * 0.56f),
                Color(0xFF101012).copy(alpha = baseAlpha),
            ),
        )
    }
    val expandedBrush = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color(0xFF121215).copy(alpha = 0.92f),
                Color(0xFF101012).copy(alpha = 0.96f),
            ),
        )
    }
    val drawerShape = remember { RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp) }
    val labelShadow = remember { Shadow(Color.Black.copy(alpha = 0.65f), Offset(0f, 1f), 3f) }
    var dragAccumPx by remember { mutableFloatStateOf(0f) }
    val triggerThresholdPx = with(density) { 28.dp.toPx() }
    val textPrimary = Color(0xFFECE9E2)
    val textSecondary = Color(0xFF9E9A92)

    val drawerRows = remember(drawerModes, showMacroInDrawer) {
        val entries = buildList<OpticaCameraMode?> {
            drawerModes.forEach { add(it) }
            if (showMacroInDrawer) add(null) // null represents Macro shortcut
        }
        entries.chunked(3)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isExpanded) {
                    Modifier
                        .clip(drawerShape)
                        .background(expandedBrush)
                        .border(0.5.dp, Color.White.copy(alpha = 0.14f), drawerShape)
                } else {
                    Modifier.background(collapsedBrush)
                },
            )
            .pointerInput(isRecording, isExpanded) {
                detectVerticalDragGestures(
                    onDragStart = { dragAccumPx = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        if (isRecording) return@detectVerticalDragGestures
                        dragAccumPx += dragAmount
                        if (!isExpanded && dragAccumPx < -triggerThresholdPx) {
                            dragAccumPx = 0f
                            onSetExpanded(true)
                        } else if (isExpanded && dragAccumPx > triggerThresholdPx) {
                            dragAccumPx = 0f
                            onSetExpanded(false)
                        }
                    },
                )
            }
            .navigationBarsPadding()
            .padding(top = 6.dp, bottom = 20.dp)
            .testTag(if (isExpanded) "modes_pullup_drawer" else "modes_collapsed_deck"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Slim machined Leica handle: pull or tap to stretch the base modes upward
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(enabled = !isRecording) { onSetExpanded(!isExpanded) }
                .padding(horizontal = 32.dp, vertical = 8.dp)
                .testTag("modes_drawer_handle"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(if (isExpanded) 38.dp else 30.dp)
                    .height(2.5.dp)
                    .clip(CircleShape)
                    .background(textPrimary.copy(alpha = if (isExpanded) 0.50f else 0.36f)),
            )
        }

        // Fast GPU slide+fade drawer extension (zero FlowRow measure churn, zero relayout storm)
        AnimatedVisibility(
            visible = isExpanded,
            enter = slideInVertically(tween(170)) { it / 3 } + fadeIn(tween(150)),
            exit = slideOutVertically(tween(130)) { it / 3 } + fadeOut(tween(110)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                drawerRows.forEach { rowItems ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        rowItems.forEach { item ->
                            if (item != null) {
                                val selected = cameraMode == item && !isMacroSelected
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isRecording) { onSelectMode(item, true) }
                                        .padding(horizontal = 6.dp, vertical = 8.dp)
                                        .testTag("drawer_active_mode_${item.name}"),
                                ) {
                                    Text(
                                        text = item.label.uppercase(Locale.getDefault()),
                                        color = if (selected) textPrimary else textPrimary.copy(alpha = 0.68f),
                                        fontSize = 11.5.sp,
                                        letterSpacing = 1.3.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                    )
                                    Spacer(modifier = Modifier.height(5.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(4.dp)
                                            .clip(CircleShape)
                                            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
                                    )
                                }
                            } else {
                                val selectedMacro = isMacroSelected && !isFrontSelected
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isRecording) { onSelectMacro() }
                                        .padding(horizontal = 6.dp, vertical = 8.dp)
                                        .testTag("drawer_mode_macro"),
                                ) {
                                    Text(
                                        text = "MACRO",
                                        color = if (selectedMacro) textPrimary else textPrimary.copy(alpha = 0.68f),
                                        fontSize = 11.5.sp,
                                        letterSpacing = 1.3.sp,
                                        fontWeight = if (selectedMacro) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                    )
                                    Spacer(modifier = Modifier.height(5.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(4.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (selectedMacro) MaterialTheme.colorScheme.primary else Color.Transparent,
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.76f)
                        .padding(vertical = 8.dp)
                        .height(0.5.dp)
                        .background(Color.White.copy(alpha = 0.12f)),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        rearLenses.forEach { lens ->
                            val isSelected = !isFrontSelected && selectedCameraId == lens.id
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(CircleShape)
                                    .clickable { onSelectLens(lens.id) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .testTag("drawer_lens_${lens.id}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = lens.shortBadge,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else textSecondary,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onToggleGrid,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("drawer_grid_toggle"),
                        ) {
                            Icon(
                                imageVector = if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                                contentDescription = "Grille",
                                tint = if (showGrid) MaterialTheme.colorScheme.primary else textSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(CircleShape)
                                .clickable { onOpenSettings() }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("drawer_customize_modes_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Modes +",
                                color = textPrimary.copy(alpha = 0.85f),
                                fontSize = 11.sp,
                                letterSpacing = 0.8.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 4.dp)
                        .height(0.5.dp)
                        .background(Color.White.copy(alpha = 0.08f)),
                )
            }
        }

        // Subtle pill when a mode outside the 3 primary modes or Macro is active (only when collapsed)
        if (!isExpanded && (cameraMode !in primaryModes || isMacroSelected)) {
            Surface(
                color = Color(0xFF141416).copy(alpha = 0.72f),
                shape = CircleShape,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .minimumInteractiveComponentSize()
                    .clickable(enabled = !isRecording) { onSetExpanded(true) },
            ) {
                Text(
                    text = if (isMacroSelected) "MACRO" else cameraMode.label.uppercase(Locale.getDefault()),
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 10.sp,
                    letterSpacing = 1.2.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        }

        // Lightweight static Row for the <= 3 primary modes (zero LazyRow subcomposition overhead)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 4.dp)
                .padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(26.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            primaryModes.forEach { mode ->
                val selected = mode == cameraMode && !isMacroSelected
                val labelColor by animateColorAsState(
                    targetValue = if (selected) textPrimary else textPrimary.copy(alpha = 0.54f),
                    label = "mode_strip_color",
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !isRecording) { onSelectMode(mode, false) }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("mode_${mode.name}"),
                ) {
                    Text(
                        text = mode.label.uppercase(Locale.getDefault()),
                        color = labelColor,
                        fontSize = 11.5.sp,
                        letterSpacing = 1.3.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        style = TextStyle(shadow = labelShadow),
                        maxLines = 1,
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    Box(
                        modifier = Modifier
                            .size(4.dp)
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
                quickThumbnailBitmap = quickThumbnailBitmap,
                isProcessing = isProcessingGallery,
                processingProgress = processingProgress,
                onClick = onOpenGallery,
            )

            MiuiAdaptiveShutterButton(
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
private fun GalleryThumbnailButton(
    lastCapturedPhoto: CapturedPhoto?,
    quickThumbnailBitmap: Bitmap?,
    isProcessing: Boolean,
    processingProgress: Float?,
    onClick: () -> Unit,
) {
    val thumb = quickThumbnailBitmap ?: lastCapturedPhoto?.thumbnail
    val thumbAlpha by animateFloatAsState(
        targetValue = if (isProcessing) 0.78f else 1f,
        animationSpec = tween(160),
        label = "gallery_processing_alpha",
    )

    Box(
        modifier = Modifier
            .size(56.dp)
            .minimumInteractiveComponentSize()
            .testTag("gallery_button"),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = Color.Black.copy(alpha = 0.44f),
            shape = CircleShape,
            border = BorderStroke(
                width = if (isProcessing) 0.dp else 1.2.dp,
                color = if (isProcessing) Color.Transparent else Color.White.copy(alpha = 0.34f),
            ),
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (thumb != null) {
                    val imageBitmap = remember(thumb) { thumb.asImageBitmap() }
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = stringResource(R.string.gallery_open_cd),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = thumbAlpha },
                    )
                    if (quickThumbnailBitmap == null && lastCapturedPhoto?.isVideo == true) {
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
                        tint = Color.White.copy(alpha = thumbAlpha),
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
        }

        // GCam-style circular loading ring around the gallery thumbnail (zero center text clutter)
        if (isProcessing) {
            if (processingProgress != null) {
                CircularProgressIndicator(
                    progress = { processingProgress.coerceIn(0.06f, 1f) },
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("gallery_processing_ring"),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Color.White.copy(alpha = 0.22f),
                    strokeWidth = 2.4.dp,
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("gallery_processing_ring"),
                    color = Color(0xFFECE9E2),
                    trackColor = Color.White.copy(alpha = 0.18f),
                    strokeWidth = 2.4.dp,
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
        color = Color.Black.copy(alpha = 0.44f),
        shape = CircleShape,
        border = BorderStroke(
            width = if (isFrontSelected) 1.5.dp else 1.dp,
            color = if (isFrontSelected) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.34f),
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
                    Color.White.copy(alpha = if (enabled) 1f else 0.35f)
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
    cameraMode: OpticaCameraMode,
    enabled: Boolean,
    capturing: Boolean,
    recording: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val innerScale by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.86f
            capturing -> 0.90f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 420f),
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
        recording -> MaterialTheme.colorScheme.primary
        !enabled && !capturing -> Color(0xFFECE9E2).copy(alpha = 0.28f)
        else -> Color(0xFFECE9E2).copy(alpha = 0.92f)
    }
    val innerColor = when {
        !enabled && !capturing -> Color(0xFFECE9E2).copy(alpha = 0.22f)
        cameraMode == OpticaCameraMode.VIDEO -> MaterialTheme.colorScheme.primary
        else -> Color(0xFFECE9E2)
    }

    val cd = when {
        recording -> stringResource(R.string.stop_video_cd)
        cameraMode == OpticaCameraMode.VIDEO -> stringResource(R.string.record_video_cd)
        else -> stringResource(R.string.capture_shutter_cd)
    }

    val showRedDot = !recording && (
        cameraMode == OpticaCameraMode.PORTRAIT ||
            cameraMode == OpticaCameraMode.NIGHT ||
            cameraMode == OpticaCameraMode.AI_CAM
        )

    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(width = 2.dp, color = ringColor, shape = CircleShape)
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
        Box(
            modifier = Modifier
                .size(innerSize)
                .graphicsLayer {
                    scaleX = innerScale
                    scaleY = innerScale
                }
                .clip(RoundedCornerShape(innerCorner))
                .background(innerColor),
            contentAlignment = Alignment.Center,
        ) {
            if (showRedDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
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
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = Color(0xFF12151E).copy(alpha = 0.88f),
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
            modifier = Modifier.widthIn(max = 380.dp),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                    shape = CircleShape,
                    modifier = Modifier.size(56.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.CameraAlt,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.camera_permission_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.camera_permission_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("grant_camera_permission_button"),
                ) {
                    Text(stringResource(R.string.camera_permission_button))
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOpenAppSettings,
                    border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("open_settings_button"),
                ) {
                    Text(
                        text = stringResource(R.string.camera_permission_settings),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import com.example.ui.components.CameraInspectorSheet
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.HyperOsApertureControl
import com.example.ui.components.HyperOsZoomControl
import com.example.ui.components.OpticaSettingsScreen
import com.example.ui.components.PortraitRefocusEditorSheet
import com.example.ui.components.currentDisplayRotation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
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
    val portraitEditorState by viewModel.portraitEditorState.collectAsStateWithLifecycle()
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
                onCycleFlash = viewModel::cycleFlashMode,
                onCycleHdr = viewModel::cycleHdrMode,
                onCycleRatio = viewModel::cycleAspectRatio,
                onToggleGrid = viewModel::toggleGrid,
                onApertureChange = viewModel::setPortraitAperture,
                onClearPortraitObjectFocus = viewModel::clearPortraitObjectFocus,
                onOpenSettings = { viewModel.setSettingsOpen(true) },
                onOpenInspector = { viewModel.setInspectorOpen(true) },
                onOpenGallery = {
                    val last = uiState.lastCapturedPhoto
                    if (last != null && !last.isVideo && last.isPortraitEditable) {
                        viewModel.openPortraitEditor(last.uri)
                    } else if (last != null) {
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
                onToggleEnabledMode = viewModel::toggleEnabledMode,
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

        AnimatedVisibility(
            visible = uiState.showPortraitEditor,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(160)),
        ) {
            PortraitRefocusEditorSheet(
                sharpPreviewBitmap = portraitEditorState.sharpPreviewBitmap,
                bokehPreviewBitmap = portraitEditorState.bokehPreviewBitmap,
                apertureFStop = portraitEditorState.apertureFStop,
                focusNormX = portraitEditorState.focusNormX,
                focusNormY = portraitEditorState.focusNormY,
                lensId = portraitEditorState.lensId,
                isLoading = portraitEditorState.isLoading,
                isRenderingPreview = portraitEditorState.isRenderingPreview,
                isSaving = portraitEditorState.isSaving,
                onApertureChange = viewModel::updatePortraitEditorAperture,
                onRefocusPoint = viewModel::updatePortraitEditorFocus,
                onSaveCopy = viewModel::saveEditedPortraitCopy,
                onOpenSystemGallery = {
                    val uri = portraitEditorState.sourceUri ?: uiState.lastCapturedPhoto?.uri
                    if (uri != null) {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "image/jpeg")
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
                onDismiss = viewModel::closePortraitEditor,
            )
        }
    }
}

@Composable
private fun OpticaViewfinderWorkspace(
    uiState: OpticaUiState,
    aiCamDetection: AiCamDetectionState,
    livePortraitMaskFlow: StateFlow<LivePortraitMaskFrame?>,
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
    onCycleFlash: () -> Unit,
    onCycleHdr: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
    onApertureChange: (Float) -> Unit,
    onClearPortraitObjectFocus: () -> Unit,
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
            onPinchZoomScale = { scale -> onPinchZoom(scale, snapshotProvider) },
            onRegisterSnapshotProvider = { provider -> snapshotProvider = provider },
            yuvFallbackBitmap = uiState.yuvFallbackBitmap,
            livePortraitMaskFlow = livePortraitMaskFlow,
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
            onFirstFrameRendered = onFirstFrameRendered,
            modifier = Modifier.fillMaxSize(),
        )

        val session = uiState.sessionState
        val isCapturingNow = session is SessionVisualState.Capturing ||
            session is SessionVisualState.HdrProcessing ||
            session is SessionVisualState.PortraitProcessing ||
            session is SessionVisualState.AiCamProcessing ||
            session is SessionVisualState.NightProcessing

        // Layer 1: Transparent / gradient floating Top Bar over live viewfinder (no white bar)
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
            isRecording = session is SessionVisualState.Recording,
            isCapturing = isCapturingNow,
            onCycleFlash = onCycleFlash,
            onCycleHdr = onCycleHdr,
            onCycleRatio = onCycleRatio,
            onToggleGrid = onToggleGrid,
            onOpenSettings = onOpenSettings,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Layer 2: Status / Recording / Portrait / HDR+ / AI Cam / Night / Error overlays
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
        } else if (session is SessionVisualState.AiCamProcessing) {
            PortraitProcessingPill(
                stepLabel = session.stepLabel,
                modifier = Modifier.align(Alignment.Center),
            )
        } else if (session is SessionVisualState.HdrProcessing) {
            PortraitProcessingPill(
                stepLabel = session.stepLabel,
                modifier = Modifier.align(Alignment.Center),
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

        // Layer 3: Floating HyperOS Transparent Controls + Translucent Bottom Deck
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
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PortraitSubjectStatusPill(
                        subjectMode = uiState.portraitSubjectMode,
                        onResetObjectFocus = onClearPortraitObjectFocus,
                    )
                    HyperOsApertureControl(
                        apertureFStop = uiState.portraitApertureFStop,
                        onApertureChange = onApertureChange,
                    )
                }
            }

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

            MiuiTranslucentBottomDeck(
                isEdgeToEdge = isEdgeToEdgePreview,
                cameraMode = uiState.cameraMode,
                enabledModes = uiState.enabledModes,
                isMacroSelected = uiState.selectedCameraId == "4",
                lastCapturedPhoto = uiState.lastCapturedPhoto,
                canUseShutter = uiState.canUseShutter,
                isCapturing = isCapturingNow,
                isRecording = session is SessionVisualState.Recording,
                hasFrontCamera = uiState.hasFrontCamera,
                isFrontSelected = uiState.isFrontCameraSelected,
                onSelectMode = { mode ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectMode(mode, snapshotProvider)
                },
                onOpenModesDrawer = {
                    if (session !is SessionVisualState.Recording) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSetModesDrawerOpen(true)
                    }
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

        // Layer 4: Pull-Up Drawer for Extra Modes + Camera/Lens Choices (Macro, 0.6x, 1x, 2x, 5x)
        if (uiState.showModesDrawer) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.22f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSetModesDrawerOpen(false) },
                    ),
            )
        }

        AnimatedVisibility(
            visible = uiState.showModesDrawer,
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(tween(180)),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(tween(160)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            OpticaPullUpModesDrawer(
                isDarkTheme = isDarkTheme,
                cameraMode = uiState.cameraMode,
                enabledModes = uiState.enabledModes,
                rearLenses = uiState.rearLenses,
                selectedCameraId = uiState.selectedCameraId,
                isFrontSelected = uiState.isFrontCameraSelected,
                showGrid = uiState.showGrid,
                onSelectMode = { mode ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSetModesDrawerOpen(false)
                    onSelectMode(mode, snapshotProvider)
                },
                onSelectMacro = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectMacro(snapshotProvider)
                },
                onSelectLens = { id ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelectLens(id, snapshotProvider)
                },
                onToggleFrontCamera = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSetModesDrawerOpen(false)
                    onToggleFrontCamera(snapshotProvider)
                },
                onToggleGrid = onToggleGrid,
                onOpenSettings = {
                    onSetModesDrawerOpen(false)
                    onOpenSettings()
                },
                onDismiss = { onSetModesDrawerOpen(false) },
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
    isRecording: Boolean,
    isCapturing: Boolean,
    onCycleFlash: () -> Unit,
    onCycleHdr: () -> Unit,
    onCycleRatio: () -> Unit,
    onToggleGrid: () -> Unit,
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
                            !hasFlash -> Color.White.copy(alpha = 0.36f)
                            flashActive -> MaterialTheme.colorScheme.primary
                            else -> Color.White.copy(alpha = 0.92f)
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
                            modifier = Modifier.padding(start = 4.dp),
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
                        val hdrBg = when (hdrMode) {
                            OpticaHdrMode.OFF -> Color.Black.copy(alpha = 0.28f)
                            OpticaHdrMode.HDR -> Color.White.copy(alpha = 0.18f)
                            OpticaHdrMode.HDR_PLUS -> MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                        }
                        val hdrBorder = when (hdrMode) {
                            OpticaHdrMode.OFF -> Color.White.copy(alpha = 0.20f)
                            OpticaHdrMode.HDR -> Color.White.copy(alpha = 0.65f)
                            OpticaHdrMode.HDR_PLUS -> MaterialTheme.colorScheme.primary
                        }
                        val hdrTint = when (hdrMode) {
                            OpticaHdrMode.OFF -> Color.White.copy(alpha = 0.50f)
                            OpticaHdrMode.HDR -> Color.White
                            OpticaHdrMode.HDR_PLUS -> MaterialTheme.colorScheme.primary
                        }
                        Surface(
                            color = hdrBg,
                            shape = CircleShape,
                            border = BorderStroke(0.9.dp, hdrBorder),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(CircleShape)
                                .clickable(enabled = !isRecording && !isCapturing) { onCycleHdr() }
                                .testTag("hdr_button"),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.HdrStrong,
                                    contentDescription = stringResource(R.string.hdr_mode_cd),
                                    tint = hdrTint,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = when (hdrMode) {
                                        OpticaHdrMode.OFF -> "OFF"
                                        OpticaHdrMode.HDR -> "HDR"
                                        OpticaHdrMode.HDR_PLUS -> "HDR+"
                                    },
                                    color = hdrTint,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }

                    if (!isVideoMode) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.34f),
                            shape = CircleShape,
                            border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.28f)),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(CircleShape)
                                .clickable(enabled = !isRecording) { onCycleRatio() }
                                .testTag("ratio_button"),
                        ) {
                            Text(
                                text = aspectRatio.label,
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    } else if (!showHdrControl) {
                        Spacer(modifier = Modifier.size(48.dp))
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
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

@Composable
private fun MiuiTranslucentBottomDeck(
    isEdgeToEdge: Boolean,
    cameraMode: OpticaCameraMode,
    enabledModes: List<OpticaCameraMode>,
    isMacroSelected: Boolean,
    lastCapturedPhoto: CapturedPhoto?,
    canUseShutter: Boolean,
    isCapturing: Boolean,
    isRecording: Boolean,
    hasFrontCamera: Boolean,
    isFrontSelected: Boolean,
    onSelectMode: (OpticaCameraMode) -> Unit,
    onOpenModesDrawer: () -> Unit,
    onShutterClick: () -> Unit,
    onOpenGallery: () -> Unit,
    onToggleFrontCamera: () -> Unit,
) {
    val deckBrush = remember(isEdgeToEdge) {
        if (isEdgeToEdge) {
            Brush.verticalGradient(
                colors = listOf(
                    Color.Transparent,
                    Color(0xFF0A0A0B).copy(alpha = 0.42f),
                    Color(0xFF0A0A0B).copy(alpha = 0.78f),
                ),
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(
                    Color.Transparent,
                    Color(0xFF0A0A0B).copy(alpha = 0.56f),
                    Color(0xFF0A0A0B).copy(alpha = 0.88f),
                ),
            )
        }
    }
    val labelShadow = remember { Shadow(Color.Black.copy(alpha = 0.70f), Offset(0f, 1f), 3f) }
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(deckBrush)
            .pointerInput(isRecording) {
                detectVerticalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        dragAccum += dragAmount
                        if (dragAccum < -36f && !isRecording) {
                            dragAccum = 0f
                            onOpenModesDrawer()
                        }
                    },
                )
            }
            .navigationBarsPadding()
            .padding(top = 6.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Minimal Leica pull-up handle: pulling upward lifts the active modes cleanly
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(enabled = !isRecording) { onOpenModesDrawer() }
                .padding(horizontal = 28.dp, vertical = 8.dp)
                .testTag("modes_drawer_handle"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(30.dp)
                    .height(2.5.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFF3F1EC).copy(alpha = 0.40f)),
            )
        }

        // Subtle indicator if an out-of-strip mode or Macro is active
        if (cameraMode !in enabledModes || isMacroSelected) {
            Surface(
                color = Color(0xFF141416).copy(alpha = 0.72f),
                shape = CircleShape,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)),
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .minimumInteractiveComponentSize()
                    .clickable(enabled = !isRecording) { onOpenModesDrawer() },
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

        // Minimal centered Leica mode bar displaying ONLY user-enabled modes (default: Portrait · Photo · Vidéo)
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            contentPadding = PaddingValues(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(26.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(enabledModes) { mode ->
                val selected = mode == cameraMode && !isMacroSelected
                val labelColor by animateColorAsState(
                    targetValue = if (selected) Color(0xFFF3F1EC) else Color(0xFFF3F1EC).copy(alpha = 0.56f),
                    label = "mode_strip_color",
                )
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !isRecording && !isCapturing) { onSelectMode(mode) }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpticaPullUpModesDrawer(
    isDarkTheme: Boolean,
    cameraMode: OpticaCameraMode,
    enabledModes: List<OpticaCameraMode>,
    rearLenses: List<CameraNodeInfo>,
    selectedCameraId: String?,
    isFrontSelected: Boolean,
    showGrid: Boolean,
    onSelectMode: (OpticaCameraMode) -> Unit,
    onSelectMacro: () -> Unit,
    onSelectLens: (String) -> Unit,
    onToggleFrontCamera: () -> Unit,
    onToggleGrid: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetBg = if (isDarkTheme) {
        Color(0xFF0E0E10).copy(alpha = 0.92f)
    } else {
        Color(0xFF161618).copy(alpha = 0.92f)
    }
    val textPrimary = Color(0xFFF3F1EC)
    val textSecondary = Color(0xFF9A9790)
    val tileBg = Color.White.copy(alpha = 0.06f)
    val tileBorder = Color.White.copy(alpha = 0.12f)
    var dragDownAccum by remember { mutableFloatStateOf(0f) }

    Surface(
        color = sheetBg,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)),
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { dragDownAccum = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        dragDownAccum += dragAmount
                        if (dragDownAccum > 52f) {
                            dragDownAccum = 0f
                            onDismiss()
                        }
                    },
                )
            }
            .testTag("modes_pullup_drawer"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 14.dp),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 14.dp)
                    .width(34.dp)
                    .height(2.5.dp)
                    .clip(CircleShape)
                    .background(textSecondary.copy(alpha = 0.45f)),
            )

            // Active modes smoothly lifted into the drawer (zero clutter, no inactive duplicates)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "MODES ACTIFS",
                    color = textSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.6.sp,
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Fermer le tiroir",
                        tint = textSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                enabledModes.forEach { mode ->
                    val modeIcon = when (mode) {
                        OpticaCameraMode.PHOTO -> Icons.Outlined.PhotoCamera
                        OpticaCameraMode.PORTRAIT -> Icons.Outlined.Portrait
                        OpticaCameraMode.NIGHT -> Icons.Outlined.AutoAwesome
                        OpticaCameraMode.AI_CAM -> Icons.Outlined.AutoFixHigh
                        OpticaCameraMode.PRO_108MP -> Icons.Outlined.HdrStrong
                        OpticaCameraMode.VIDEO -> Icons.Outlined.Videocam
                    }
                    DrawerActionTile(
                        label = mode.label,
                        icon = modeIcon,
                        selected = cameraMode == mode && selectedCameraId != "4",
                        tileBg = tileBg,
                        tileBorder = tileBorder,
                        textPrimary = textPrimary,
                        onClick = { onSelectMode(mode) },
                        modifier = Modifier.testTag("drawer_active_mode_${mode.name}"),
                    )
                }
                if (rearLenses.any { it.id == "4" }) {
                    DrawerActionTile(
                        label = "Macro",
                        icon = Icons.Outlined.CenterFocusStrong,
                        selected = selectedCameraId == "4" && !isFrontSelected,
                        tileBg = tileBg,
                        tileBorder = tileBorder,
                        textPrimary = textPrimary,
                        onClick = onSelectMacro,
                        modifier = Modifier.testTag("drawer_mode_macro"),
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))
            Text(
                text = "OBJECTIFS",
                color = textSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.6.sp,
            )
            Spacer(modifier = Modifier.height(10.dp))

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rearLenses.forEach { lens ->
                    val isSelected = !isFrontSelected && selectedCameraId == lens.id
                    Surface(
                        color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else tileBg,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(
                            width = if (isSelected) 1.dp else 0.5.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else tileBorder,
                        ),
                        modifier = Modifier
                            .defaultMinSize(minWidth = 60.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectLens(lens.id) }
                            .testTag("drawer_lens_${lens.id}"),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = lens.shortBadge,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else textPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
                Surface(
                    color = if (isFrontSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else tileBg,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(
                        width = if (isFrontSelected) 1.dp else 0.5.dp,
                        color = if (isFrontSelected) MaterialTheme.colorScheme.primary else tileBorder,
                    ),
                    modifier = Modifier
                        .defaultMinSize(minWidth = 72.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onToggleFrontCamera() }
                        .testTag("drawer_lens_front"),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Frontal",
                            color = if (isFrontSelected) MaterialTheme.colorScheme.primary else textPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (isFrontSelected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(Color.White.copy(alpha = 0.10f)),
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onToggleGrid() }
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                        .testTag("drawer_grid_toggle"),
                ) {
                    Icon(
                        imageVector = if (showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                        contentDescription = null,
                        tint = if (showGrid) MaterialTheme.colorScheme.primary else textSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (showGrid) "Grille active" else "Grille",
                        color = if (showGrid) textPrimary else textSecondary,
                        fontSize = 12.5.sp,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onOpenSettings() }
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                        .testTag("drawer_customize_modes_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Personnaliser les modes",
                        color = textPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun DrawerActionTile(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    tileBg: Color,
    tileBorder: Color,
    textPrimary: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeColor = MaterialTheme.colorScheme.primary
    Surface(
        color = if (selected) activeColor.copy(alpha = 0.18f) else tileBg,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = if (selected) 1.2.dp else 0.75.dp,
            color = if (selected) activeColor else tileBorder,
        ),
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) activeColor else textPrimary.copy(alpha = 0.85f),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                color = if (selected) activeColor else textPrimary,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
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
        color = Color.Black.copy(alpha = 0.44f),
        shape = CircleShape,
        border = BorderStroke(1.2.dp, Color.White.copy(alpha = 0.34f)),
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
                } else if (lastCapturedPhoto.isPortraitEditable) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BlurOn,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            } else {
                Icon(
                    imageVector = Icons.Outlined.PhotoLibrary,
                    contentDescription = stringResource(R.string.gallery_open_cd),
                    tint = Color.White,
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
        recording -> MaterialTheme.colorScheme.primary
        !enabled -> Color(0xFFF3F1EC).copy(alpha = 0.28f)
        else -> Color(0xFFF3F1EC).copy(alpha = 0.92f)
    }
    val innerColor = when {
        !enabled -> Color(0xFFF3F1EC).copy(alpha = 0.22f)
        cameraMode == OpticaCameraMode.VIDEO -> MaterialTheme.colorScheme.primary
        else -> Color(0xFFF3F1EC)
    }

    val cd = when {
        recording -> stringResource(R.string.stop_video_cd)
        cameraMode == OpticaCameraMode.VIDEO -> stringResource(R.string.record_video_cd)
        else -> stringResource(R.string.capture_shutter_cd)
    }

    val showRedDot = !capturing && !recording && (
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
        if (capturing) {
            CircularProgressIndicator(
                modifier = Modifier.size(30.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.5.dp,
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

@Composable
private fun PortraitSubjectStatusPill(
    subjectMode: PortraitSubjectMode,
    onResetObjectFocus: () -> Unit,
) {
    val labelText = when (subjectMode) {
        PortraitSubjectMode.STANDBY_SHARP -> stringResource(R.string.portrait_standby_sharp_pill)
        PortraitSubjectMode.HUMAN_ACTIVE -> stringResource(R.string.portrait_human_active_pill)
        PortraitSubjectMode.TAP_OBJECT_ACTIVE -> stringResource(R.string.portrait_tap_object_active_pill)
    }
    val tintColor = when (subjectMode) {
        PortraitSubjectMode.STANDBY_SHARP -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
        PortraitSubjectMode.HUMAN_ACTIVE -> MaterialTheme.colorScheme.primary
        PortraitSubjectMode.TAP_OBJECT_ACTIVE -> MaterialTheme.colorScheme.secondary
    }
    val pillBg = when (subjectMode) {
        PortraitSubjectMode.STANDBY_SHARP -> MaterialTheme.colorScheme.surface.copy(alpha = 0.56f)
        PortraitSubjectMode.HUMAN_ACTIVE -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
        PortraitSubjectMode.TAP_OBJECT_ACTIVE -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.56f)
    }
    val pillModifier = if (subjectMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE) {
        Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(
                onClickLabel = stringResource(R.string.portrait_tap_object_reset_cd),
                onClick = onResetObjectFocus,
            )
            .testTag("portrait_subject_pill")
    } else {
        Modifier
            .clip(CircleShape)
            .testTag("portrait_subject_pill")
    }

    Surface(
        color = pillBg,
        shape = CircleShape,
        border = BorderStroke(0.75.dp, tintColor.copy(alpha = 0.45f)),
        modifier = pillModifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = when (subjectMode) {
                    PortraitSubjectMode.HUMAN_ACTIVE -> Icons.Outlined.Portrait
                    PortraitSubjectMode.TAP_OBJECT_ACTIVE -> Icons.Outlined.CenterFocusStrong
                    PortraitSubjectMode.STANDBY_SHARP -> Icons.Outlined.BlurOn
                },
                contentDescription = null,
                tint = tintColor,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = labelText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
            )
            if (subjectMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.portrait_tap_object_reset_cd),
                    tint = tintColor,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

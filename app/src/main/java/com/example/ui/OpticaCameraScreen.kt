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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.camera.OpticaUiState
import com.example.camera.OpticaViewModel
import com.example.camera.PreviewSurfaceHandle
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraTestStatus
import com.example.camera.model.SessionVisualState
import com.example.camera.model.Tele5xProfile
import com.example.ui.components.CameraInspectorSheet
import com.example.ui.components.CameraPreviewSurface
import com.example.ui.components.currentDisplayRotation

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
                onSelectTele5xProfile = viewModel::selectTele5xProfile,
                onToggleAutoProbeTele5x = {
                    if (uiState.isAutoProbingTele5x) {
                        viewModel.stopTele5xAutoProbe()
                    } else {
                        viewModel.startTele5xAutoProbe()
                    }
                },
                onRetryCamera = viewModel::retryCurrentCamera,
                onCapture = {
                    val rot = currentDisplayRotation(context)
                    viewModel.capturePhoto(rot)
                },
                onTapToFocus = viewModel::onTapToFocus,
                onToggleGrid = viewModel::toggleGrid,
                onRescanCameras = viewModel::discoverCameras,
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
    onSelectTele5xProfile: (Tele5xProfile) -> Unit,
    onToggleAutoProbeTele5x: () -> Unit,
    onRetryCamera: () -> Unit,
    onCapture: () -> Unit,
    onTapToFocus: (Float, Float, Float, Float) -> Unit,
    onToggleGrid: () -> Unit,
    onRescanCameras: () -> Unit,
    onOpenInspector: () -> Unit,
    onOpenGallery: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val selected = uiState.selectedCamera

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surfaceContainerLowest,
                    ),
                ),
            ),
    ) {
        TopTelemetryBar(
            selectedCamera = selected,
            uiState = uiState,
            onToggleGrid = onToggleGrid,
            onRescan = onRescanCameras,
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
                facing = selected?.facing ?: com.example.camera.model.CameraFacingKind.BACK,
                showGrid = uiState.showGrid,
                focusReticle = uiState.focusReticle,
                captureFlashTick = uiState.captureFlashTick,
                onSurfaceAvailable = onSurfaceAvailable,
                onSurfaceDestroyed = onSurfaceDestroyed,
                onTapToFocus = onTapToFocus,
                yuvFallbackBitmap = uiState.yuvFallbackBitmap,
            )

            when (val session = uiState.sessionState) {
                is SessionVisualState.Opening -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = when {
                                    uiState.isClosingHal -> if (session.cameraId == "5") {
                                        "Libération pipeline HAL CamX (ID 5)…"
                                    } else {
                                        "Libération HAL CamX en cours…"
                                    }
                                    uiState.isAutoProbingTele5x && session.cameraId == "5" ->
                                        "Auto-test ID 5 : ${uiState.tele5xProfile.shortLabel} (${uiState.tele5xTestedProfiles.size + 1}/${Tele5xProfile.entries.size})…"
                                    else -> "Initialisation ID ${session.cameraId}…"
                                },
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }

                is SessionVisualState.Error -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = MaterialTheme.shapes.large,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                        modifier = Modifier
                            .padding(24.dp)
                            .widthIn(max = 420.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(32.dp),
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
                                    Text("Voir logs")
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

                else -> Unit
            }

            if (uiState.isClosingHal && uiState.sessionState !is SessionVisualState.Opening) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp, start = 16.dp, end = 16.dp),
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
                            text = if (uiState.selectedCameraId == "5") {
                                "Libération pipeline HAL CamX (ID 5)…"
                            } else {
                                "Libération HAL CamX en cours…"
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            } else if (uiState.isAutoProbingTele5x && uiState.selectedCameraId == "5") {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                ) {
                    Text(
                        text = "Auto-test ID 5 : ${uiState.tele5xProfile.shortLabel} (${uiState.tele5xTestedProfiles.size + 1}/${Tele5xProfile.entries.size})…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            } else if (uiState.isPipelineStalled && uiState.sessionState is SessionVisualState.Streaming) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                ) {
                    Text(
                        text = if (selected?.id == "5") {
                            "0 trame reçue en ${if (uiState.isAutoProbingTele5x) "1.6s" else "2.5s"} — essai du profil suivant…"
                        } else {
                            "Pipeline figé : 0 trame reçue en 2.5s"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = uiState.statusBannerMessage != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp, start = 16.dp, end = 16.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f)),
                ) {
                    Text(
                        text = uiState.statusBannerMessage.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }

        if (uiState.selectedCameraId == "5") {
            Tele5xProfileSelectorBar(
                activeProfile = uiState.tele5xProfile,
                isAutoProbing = uiState.isAutoProbingTele5x,
                testedProfiles = uiState.tele5xTestedProfiles,
                workingProfile = uiState.tele5xWorkingProfile,
                onToggleAutoProbe = onToggleAutoProbeTele5x,
                onSelectProfile = onSelectTele5xProfile,
            )
        }

        BottomControlDeck(
            cameras = uiState.previewableCameras,
            selectedCameraId = uiState.selectedCameraId,
            canCaptureStill = uiState.canCaptureStill,
            sessionState = uiState.sessionState,
            onSelectCamera = onSelectCamera,
            onCapture = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onCapture()
            },
            onOpenGallery = onOpenGallery,
            onOpenInspector = onOpenInspector,
        )
    }
}

@Composable
private fun Tele5xProfileSelectorBar(
    activeProfile: Tele5xProfile,
    isAutoProbing: Boolean,
    testedProfiles: Set<Tele5xProfile>,
    workingProfile: Tele5xProfile?,
    onToggleAutoProbe: () -> Unit,
    onSelectProfile: (Tele5xProfile) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "auto_probe_chip") {
                Surface(
                    color = if (isAutoProbing) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                    shape = CircleShape,
                    border = BorderStroke(
                        1.dp,
                        if (isAutoProbing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(onClick = onToggleAutoProbe)
                        .testTag("tele5x_auto_probe_chip"),
                ) {
                    Text(
                        text = if (isAutoProbing) "Stop auto" else "Auto-test (${Tele5xProfile.entries.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isAutoProbing) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            items(Tele5xProfile.entries, key = { it.name }) { profile ->
                val selected = profile == activeProfile
                val isWorking = profile == workingProfile
                val isTestedFail = testedProfiles.contains(profile) && !isWorking
                val prefix = when {
                    isWorking -> "✓ "
                    isTestedFail -> "× "
                    else -> ""
                }
                Surface(
                    color = when {
                        isWorking && selected -> MaterialTheme.colorScheme.tertiaryContainer
                        selected -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    },
                    shape = CircleShape,
                    border = BorderStroke(
                        1.dp,
                        when {
                            isWorking -> MaterialTheme.colorScheme.tertiary
                            selected -> MaterialTheme.colorScheme.secondary
                            isTestedFail -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                            else -> MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable { onSelectProfile(profile) }
                        .testTag("tele5x_profile_chip_${profile.name}"),
                ) {
                    Text(
                        text = "$prefix${profile.shortLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            isWorking -> MaterialTheme.colorScheme.onTertiaryContainer
                            selected -> MaterialTheme.colorScheme.onSecondaryContainer
                            isTestedFail -> MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopTelemetryBar(
    selectedCamera: CameraNodeInfo?,
    uiState: OpticaUiState,
    onToggleGrid: () -> Unit,
    onRescan: () -> Unit,
    onOpenInspector: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "OPTICA",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = selectedCamera?.let { "ID ${it.id} • ${it.displayName}" } ?: "Scan en cours…",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (selectedCamera != null) {
                        val preview = (uiState.effectivePreviewSize ?: selectedCamera.selectedPreviewSize)?.label ?: "—"
                        val fps = if (uiState.telemetry.fpsEstimate > 0f) {
                            String.format("%.0ffps", uiState.telemetry.fpsEstimate)
                        } else {
                            "—fps"
                        }
                        val frames = uiState.telemetry.completedFrames
                        val iso = uiState.telemetry.iso?.let { "ISO $it" } ?: "ISO —"
                        Text(
                            text = "$preview • $fps (${frames}f) • $iso • ${uiState.telemetry.shutterLabel} • ${uiState.telemetry.afState}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onToggleGrid,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("grid_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (uiState.showGrid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                            contentDescription = stringResource(R.string.grid_toggle_cd),
                            tint = if (uiState.showGrid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onRescan,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("rescan_cameras_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.refresh_cameras_cd),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        onClick = onOpenInspector,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("inspector_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BugReport,
                            contentDescription = stringResource(R.string.inspector_open_cd),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomControlDeck(
    cameras: List<CameraNodeInfo>,
    selectedCameraId: String?,
    canCaptureStill: Boolean,
    sessionState: SessionVisualState,
    onSelectCamera: (String) -> Unit,
    onCapture: () -> Unit,
    onOpenGallery: () -> Unit,
    onOpenInspector: () -> Unit,
) {
    val testedOkCount = cameras.count {
        it.testStatus == CameraTestStatus.STREAMING_OK || it.testStatus == CameraTestStatus.CAPTURE_OK
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 14.dp),
        ) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(cameras, key = { it.id }) { cam ->
                    CameraIdChip(
                        camera = cam,
                        selected = cam.id == selectedCameraId,
                        onClick = { onSelectCamera(cam.id) },
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .size(52.dp)
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(onClick = onOpenGallery)
                        .testTag("gallery_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.PhotoLibrary,
                            contentDescription = stringResource(R.string.gallery_open_cd),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                val isCapturing = sessionState is SessionVisualState.Capturing
                ShutterButton(
                    enabled = canCaptureStill,
                    capturing = isCapturing,
                    onClick = onCapture,
                )

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(onClick = onOpenInspector)
                        .testTag("report_sheet_button"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "$testedOkCount/${cameras.size}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            text = "IDs OK",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraIdChip(
    camera: CameraNodeInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val dotColor = when (camera.testStatus) {
        CameraTestStatus.UNTESTED -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        CameraTestStatus.OPENING -> MaterialTheme.colorScheme.primary
        CameraTestStatus.STREAMING_OK -> MaterialTheme.colorScheme.secondary
        CameraTestStatus.CAPTURE_OK -> MaterialTheme.colorScheme.tertiary
        CameraTestStatus.FAILED -> MaterialTheme.colorScheme.error
    }

    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("camera_id_chip_${camera.id}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Text(
                text = "#${camera.id}",
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = camera.shortBadge,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ShutterButton(
    enabled: Boolean,
    capturing: Boolean,
    onClick: () -> Unit,
) {
    val ringColor = if (enabled || capturing) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }
    val innerColor = if (enabled) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh

    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(width = 3.dp, color = ringColor, shape = CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .testTag("shutter_button"),
        contentAlignment = Alignment.Center,
    ) {
        if (capturing) {
            CircularProgressIndicator(
                modifier = Modifier.size(32.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 3.dp,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(58.dp)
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

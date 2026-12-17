package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraTestStatus
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.TucanaHalCapabilities

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraInspectorSheet(
    selectedCamera: CameraNodeInfo?,
    allCameras: List<CameraNodeInfo>,
    telemetry: LiveTelemetry,
    halCapabilities: TucanaHalCapabilities = TucanaHalCapabilities(),
    logs: List<SessionLogEntry>,
    activeLogPath: String,
    isSafLogFolderBound: Boolean,
    onBindLogFolder: () -> Unit,
    onRescanCameras: () -> Unit,
    onSelectCamera: (String) -> Unit,
    onShareReport: () -> Unit,
    onSaveReportFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTab by remember { mutableIntStateOf(0) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.84f)
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Inspecteur Matériel & Logs",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${allCameras.count { it.supportsPreview }} avec aperçu / ${allCameras.size} IDs HAL • ${allCameras.count { it.testStatus == CameraTestStatus.STREAMING_OK || it.testStatus == CameraTestStatus.CAPTURE_OK }} validés",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = onRescanCameras,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("rescan_cameras_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.refresh_cameras_cd),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            PrimaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    modifier = Modifier.testTag("inspector_tab_active"),
                    text = { Text("Capteur actif", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    modifier = Modifier.testTag("inspector_tab_matrix"),
                    text = { Text("Tous les IDs", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    modifier = Modifier.testTag("inspector_tab_logs"),
                    text = { Text("Journal (${logs.size})", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (selectedTab) {
                    0 -> ActiveCameraDetailsTab(selectedCamera, telemetry, halCapabilities)
                    1 -> AllCamerasMatrixTab(
                        cameras = allCameras,
                        selectedId = selectedCamera?.id,
                        onSelect = { id ->
                            onSelectCamera(id)
                            onDismiss()
                        },
                    )
                    2 -> LogsHistoryTab(
                        logs = logs,
                        activeLogPath = activeLogPath,
                        isSafLogFolderBound = isSafLogFolderBound,
                        onBindLogFolder = onBindLogFolder,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onSaveReportFile,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("save_report_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.save_report_label))
                }
                Button(
                    onClick = onShareReport,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("share_report_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.export_report_label))
                }
            }
        }
    }
}

@Composable
private fun ActiveCameraDetailsTab(
    camera: CameraNodeInfo?,
    telemetry: LiveTelemetry,
    halCapabilities: TucanaHalCapabilities,
) {
    if (camera == null) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Aucun capteur sélectionné.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "ID ${camera.id} • ${camera.displayName}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        StatusPill(status = camera.testStatus)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = camera.tucanaHint,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    camera.lastError?.let { err ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Dernière erreur : $err",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        item {
            SectionTitle("Télémétrie Temps Réel")
            SpecGrid(
                items = listOf(
                    "État AF" to telemetry.afState,
                    "État AE" to telemetry.aeState,
                    "ISO" to (telemetry.iso?.toString() ?: "—"),
                    "Vitesse" to telemetry.shutterLabel,
                    "FPS / Trames" to "${if (telemetry.fpsEstimate > 0f) String.format("%.1f", telemetry.fpsEstimate) else "—"} (${telemetry.completedFrames})",
                    "ZSL" to if (telemetry.zslDisabled) "OFF (forcé)" else "Défaut HAL",
                ),
            )
        }

        item {
            SectionTitle("Caractéristiques Capteur & HAL")
            SpecGrid(
                items = listOf(
                    "Orientation" to "${camera.facing.label} (${camera.sensorOrientation}°)",
                    "Niveau HAL" to camera.hardwareLevel,
                    "Active Array" to "${camera.activeArrayWidth}×${camera.activeArrayHeight} (${camera.activeArrayMegaPixels})",
                    "Optique" to "${camera.primaryFocalLabel} • ${camera.primaryApertureLabel}",
                    "OIS / RAW" to "${if (camera.hasOis) "OIS Oui" else "OIS Non"} / ${if (camera.supportsRaw) "RAW Oui" else "RAW Non"}",
                    "Focus min" to if (camera.minFocusDistance > 0f) String.format("%.1f dpt", camera.minFocusDistance) else "Focale fixe",
                    "Aperçu / Rôle" to "${if (camera.supportsPreview) "Oui" else "Non"} (role=${camera.xiaomiCameraRole ?: "-"}, ltype=${camera.logicalCameraType ?: "-"})",
                    "Zoom max" to "${String.format("%.1f", camera.zoomRatioRange.first)}–${String.format("%.1f", camera.zoomRatioRange.second)}x",
                ),
            )
        }

        item {
            SectionTitle(stringResource(R.string.hal_camx_section_title))
            SpecGrid(
                items = listOf(
                    "Mode Privilège" to halCapabilities.privilegeLabel,
                    "SAT CamX" to halCapabilities.satStatusLabel,
                    "Dual Bokeh HAL" to halCapabilities.bokehHalLabel,
                    "Caméras Concurrentes" to halCapabilities.concurrentLabel,
                    "Contrôle Zoom API30" to if (halCapabilities.supportsZoomRatioControl) "CONTROL_ZOOM_RATIO" else "SCALER_CROP_REGION",
                    "Vendor Prefixes" to halCapabilities.vendorTagPrefixes.joinToString(", ").ifEmpty { "Standard" },
                ),
            )
        }

        if (camera.physicalCameraIds.isNotEmpty()) {
            item {
                SectionTitle("Capteurs Physiques Associés")
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = "IDs physiques : ${camera.physicalCameraIds.joinToString(", ")}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }
        }

        item {
            SectionTitle("Flux Sélectionnés & Capacités")
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Preview : ${camera.selectedPreviewSize?.label ?: "—"} | JPEG : ${camera.selectedCaptureSize?.label ?: "—"} | YUV : ${camera.selectedYuvCaptureSize?.label ?: "—"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Capacités : ${camera.capabilities.joinToString(" • ").ifEmpty { "Aucune" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Résolutions JPEG (${camera.availableJpegSizes.size}) : ${camera.availableJpegSizes.take(10).joinToString(", ") { it.label }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (camera.availableRawSensorSizes.isNotEmpty()) {
                        Text(
                            text = "Résolutions RAW_SENSOR (${camera.availableRawSensorSizes.size}) : ${camera.availableRawSensorSizes.take(6).joinToString(", ") { it.label }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (camera.availableRaw10Sizes.isNotEmpty()) {
                        Text(
                            text = "Résolutions RAW10 (${camera.availableRaw10Sizes.size}) : ${camera.availableRaw10Sizes.take(6).joinToString(", ") { it.label }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "Vendor Keys (${camera.vendorKeyCount}) : ${camera.vendorKeySample.take(5).joinToString(", ").ifEmpty { "Aucune" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AllCamerasMatrixTab(
    cameras: List<CameraNodeInfo>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(cameras, key = { it.id }) { cam ->
            val isSelected = cam.id == selectedId
            Surface(
                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(enabled = cam.supportsPreview) { onSelect(cam.id) }
                    .testTag("matrix_camera_row_${cam.id}"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "#${cam.id}",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (cam.supportsPreview) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = cam.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                color = if (cam.supportsPreview) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (cam.supportsPreview) {
                                "${cam.primaryFocalLabel} • ${cam.primaryApertureLabel} • JPEG ${cam.selectedCaptureSize?.label ?: "—"}"
                            } else {
                                "Logique MIUI (role=${cam.xiaomiCameraRole ?: "-"}, ltype=${cam.logicalCameraType ?: "-"}) — aperçu non supporté"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    if (cam.supportsPreview) {
                        StatusPill(status = cam.testStatus)
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = CircleShape,
                        ) {
                            Text(
                                text = "Logique MIUI",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogsHistoryTab(
    logs: List<SessionLogEntry>,
    activeLogPath: String,
    isSafLogFolderBound: Boolean,
    onBindLogFolder: () -> Unit,
) {
    val reversed = remember(logs) { logs.asReversed() }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    Text(
                        text = "Journal temps réel enregistré",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = activeLogPath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!isSafLogFolderBound && !activeLogPath.startsWith("/sdcard/OPTICA/LOG")) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onBindLogFolder,
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .testTag("bind_log_folder_button"),
                        ) {
                            Text(stringResource(R.string.bind_log_folder_label))
                        }
                    }
                }
            }
        }

        if (logs.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text("Aucune entrée de journal.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            items(reversed) { entry ->
                val levelColor = when (entry.level) {
                    LogLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
                    LogLevel.SUCCESS -> MaterialTheme.colorScheme.tertiary
                    LogLevel.WARN -> MaterialTheme.colorScheme.primary
                    LogLevel.ERROR -> MaterialTheme.colorScheme.error
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(
                            text = "${entry.timestamp} • ID ${entry.cameraId} • ${entry.level.name}",
                            style = MaterialTheme.typography.labelSmall,
                            color = levelColor,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = entry.message,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

@Composable
private fun SpecGrid(items: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(2).forEach { pairRow ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pairRow.forEach { (label, value) ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = value,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (pairRow.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun StatusPill(status: CameraTestStatus) {
    val (bg, fg) = when (status) {
        CameraTestStatus.UNTESTED -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
        CameraTestStatus.OPENING -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        CameraTestStatus.STREAMING_OK -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.secondary
        CameraTestStatus.CAPTURE_OK -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.tertiary
        CameraTestStatus.FAILED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
    }
    Surface(
        color = bg,
        shape = CircleShape,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(fg),
            )
            Text(
                text = status.label,
                style = MaterialTheme.typography.labelSmall,
                color = fg,
            )
        }
    }
}

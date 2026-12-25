package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaOutputFormat
import com.example.camera.model.OpticaPhotoResolution
import com.example.camera.model.OpticaThemePreference
import com.example.camera.model.OpticaUserSettings
import com.example.camera.model.OpticaVideoResolution
import com.example.camera.model.OpticaWatermarkStyle

@Composable
fun OpticaSettingsScreen(
    settings: OpticaUserSettings,
    activeCameraSupportsRaw: Boolean,
    activeLogPath: String,
    onSelectTheme: (OpticaThemePreference) -> Unit,
    onSelectAspectRatio: (OpticaAspectRatio) -> Unit,
    onSelectPhotoResolution: (OpticaPhotoResolution) -> Unit,
    onSelectOutputFormat: (OpticaOutputFormat) -> Unit,
    onSelectVideoResolution: (OpticaVideoResolution) -> Unit,
    onToggleGrid: () -> Unit,
    onToggleSubjectTracking: (Boolean) -> Unit,
    onToggleFaceDetection: (Boolean) -> Unit,
    onToggleMirrorSelfie: (Boolean) -> Unit,
    onToggleEffectsEnabled: (Boolean) -> Unit,
    onToggleWatermark: (Boolean) -> Unit,
    onSelectWatermarkStyle: (OpticaWatermarkStyle) -> Unit,
    onChangeWatermarkCustomText: (String) -> Unit,
    onToggleEnabledMode: (OpticaCameraMode) -> Unit,
    onMoveModeUp: (OpticaCameraMode) -> Unit,
    onMoveModeDown: (OpticaCameraMode) -> Unit,
    onResetEnabledModes: () -> Unit,
    onExportPdfGuide: () -> Unit,
    onOpenInspector: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler { onClose() }

    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    var watermarkMenuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("settings_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Retour à l'appareil photo",
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
                Spacer(modifier = Modifier.size(6.dp))
                Text(
                    text = "Paramètres",
                    style = MaterialTheme.typography.headlineSmall.copy(
                        letterSpacing = (-0.3).sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .align(Alignment.CenterHorizontally)
                    .weight(1f),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 44.dp),
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                // Modes & Order
                item {
                    val orderedModes = settings.modeOrder
                    val enabledOrdered = orderedModes.filter { it in settings.enabledModes }
                    val primarySet = enabledOrdered.take(OpticaCameraMode.MAX_PRIMARY_MODES).toSet()
                    val secondarySet = enabledOrdered
                        .drop(OpticaCameraMode.MAX_PRIMARY_MODES)
                        .take(OpticaCameraMode.MAX_SECONDARY_MODES)
                        .toSet()

                    LeicaSection(
                        title = "MODES",
                        trailing = {
                            Text(
                                text = "Réinitialiser",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    letterSpacing = 0.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onResetEnabledModes() }
                                    .padding(horizontal = 8.dp, vertical = 10.dp)
                                    .testTag("reset_modes_button"),
                            )
                        },
                    ) {
                        orderedModes.forEachIndexed { idx, mode ->
                            val isEnabled = mode in settings.enabledModes
                            val isLocked = mode in OpticaCameraMode.LOCKED_MODES
                            val slotBadge = when {
                                !isEnabled -> "MASQUÉ"
                                mode in primarySet -> "BARRE ${enabledOrdered.indexOf(mode) + 1}"
                                mode in secondarySet -> "TIROIR ${enabledOrdered.indexOf(mode) - OpticaCameraMode.MAX_PRIMARY_MODES + 1}"
                                else -> "MASQUÉ"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !isLocked) { onToggleEnabledMode(mode) }
                                    .padding(vertical = 8.dp)
                                    .testTag("toggle_mode_${mode.name}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = mode.label,
                                        style = MaterialTheme.typography.bodyLarge.copy(
                                            fontWeight = FontWeight.Normal,
                                        ),
                                        color = if (isEnabled) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                    Text(
                                        text = slotBadge,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 9.sp,
                                            letterSpacing = 0.8.sp,
                                        ),
                                        color = when {
                                            mode in primarySet -> MaterialTheme.colorScheme.tertiary
                                            mode in secondarySet -> MaterialTheme.colorScheme.onSurfaceVariant
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                        },
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = { onMoveModeUp(mode) },
                                        enabled = idx > 0,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("move_mode_up_${mode.name}"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowUp,
                                            contentDescription = "Monter ${mode.label}",
                                            modifier = Modifier.size(20.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                alpha = if (idx > 0) 0.9f else 0.25f,
                                            ),
                                        )
                                    }
                                    IconButton(
                                        onClick = { onMoveModeDown(mode) },
                                        enabled = idx < orderedModes.lastIndex,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("move_mode_down_${mode.name}"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = "Descendre ${mode.label}",
                                            modifier = Modifier.size(20.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                                alpha = if (idx < orderedModes.lastIndex) 0.9f else 0.25f,
                                            ),
                                        )
                                    }
                                    Switch(
                                        checked = isEnabled,
                                        onCheckedChange = { if (!isLocked) onToggleEnabledMode(mode) },
                                        enabled = !isLocked,
                                        colors = leicaSwitchColors(),
                                    )
                                }
                            }
                            if (idx < orderedModes.lastIndex) {
                                HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                            }
                        }
                    }
                }

                // Focus & Tracking
                item {
                    LeicaSection(title = "MISE AU POINT & SUIVI") {
                        LeicaToggleRow(
                            title = "Suivi du sujet",
                            checked = settings.subjectTrackingEnabled,
                            testTag = "settings_subject_tracking_toggle",
                            onToggle = onToggleSubjectTracking,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        LeicaToggleRow(
                            title = "Détection de visages",
                            checked = settings.faceDetectionEnabled,
                            testTag = "settings_face_detection_toggle",
                            onToggle = onToggleFaceDetection,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        LeicaToggleRow(
                            title = "Miroir selfie",
                            checked = settings.mirrorSelfie,
                            testTag = "settings_mirror_selfie_toggle",
                            onToggle = onToggleMirrorSelfie,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        LeicaToggleRow(
                            title = "Effets photo",
                            checked = settings.effectsEnabled,
                            testTag = "settings_effects_enabled_toggle",
                            onToggle = onToggleEffectsEnabled,
                        )
                    }
                }

                // Watermark / Filigrane
                item {
                    LeicaSection(title = "FILIGRANE") {
                        LeicaToggleRow(
                            title = "Filigrane",
                            checked = settings.watermarkEnabled,
                            testTag = "settings_watermark_toggle",
                            onToggle = onToggleWatermark,
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        Box(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clickable { watermarkMenuExpanded = true }
                                    .padding(vertical = 14.dp)
                                    .testTag("settings_watermark_style_dropdown"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Style",
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = settings.watermarkStyle.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Icon(
                                        imageVector = Icons.Rounded.KeyboardArrowDown,
                                        contentDescription = "Choisir le style de filigrane",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = watermarkMenuExpanded,
                                onDismissRequest = { watermarkMenuExpanded = false },
                            ) {
                                OpticaWatermarkStyle.entries.forEach { style ->
                                    val isSelected = style == settings.watermarkStyle
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = style.label,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (isSelected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                            )
                                        },
                                        trailingIcon = {
                                            if (isSelected) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        },
                                        onClick = {
                                            watermarkMenuExpanded = false
                                            onSelectWatermarkStyle(style)
                                        },
                                        modifier = Modifier.testTag("watermark_style_${style.name}"),
                                    )
                                }
                            }
                        }
                        if (settings.watermarkStyle == OpticaWatermarkStyle.CUSTOM) {
                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                            OutlinedTextField(
                                value = settings.watermarkCustomText,
                                onValueChange = { onChangeWatermarkCustomText(it.take(40)) },
                                label = { Text("Texte personnalisé") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp)
                                    .testTag("settings_watermark_custom_input"),
                            )
                        }
                    }
                }

                // Appearance & Composition
                item {
                    LeicaSection(title = "APPARENCE & CADRAGE") {
                        Column(modifier = Modifier.padding(vertical = 12.dp)) {
                            Text(
                                text = "Thème",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            LeicaSegmentedRow(
                                options = OpticaThemePreference.entries,
                                selected = settings.themePreference,
                                labelOf = { it.label },
                                tagPrefix = "theme_option_",
                                onSelect = onSelectTheme,
                            )
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        LeicaToggleRow(
                            title = "Grille de composition",
                            checked = settings.showGrid,
                            testTag = "settings_grid_toggle",
                            onToggle = { onToggleGrid() },
                        )
                    }
                }

                // Photo & Output
                item {
                    LeicaSection(title = "PHOTO & SORTIE") {
                        Column(modifier = Modifier.padding(vertical = 12.dp)) {
                            Text(
                                text = "Format d'image",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            LeicaSegmentedRow(
                                options = OpticaAspectRatio.entries,
                                selected = settings.aspectRatio,
                                labelOf = { it.label },
                                tagPrefix = "ratio_option_",
                                onSelect = onSelectAspectRatio,
                            )
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        Column(modifier = Modifier.padding(vertical = 12.dp)) {
                            Text(
                                text = "Résolution",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OpticaPhotoResolution.entries.forEach { res ->
                                LeicaOptionRow(
                                    title = res.label,
                                    selected = settings.photoResolution == res,
                                    testTag = "photo_res_${res.name}",
                                    onClick = { onSelectPhotoResolution(res) },
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        Column(modifier = Modifier.padding(vertical = 12.dp)) {
                            Text(
                                text = "Format de fichier",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OpticaOutputFormat.entries.forEach { fmt ->
                                val enabled = fmt == OpticaOutputFormat.JPEG || activeCameraSupportsRaw
                                LeicaOptionRow(
                                    title = fmt.label,
                                    selected = settings.outputFormat == fmt,
                                    enabled = enabled,
                                    testTag = "output_format_${fmt.name}",
                                    onClick = { onSelectOutputFormat(fmt) },
                                )
                            }
                        }
                    }
                }

                // Video
                item {
                    LeicaSection(title = "VIDÉO") {
                        Column(modifier = Modifier.padding(vertical = 10.dp)) {
                            OpticaVideoResolution.entries.forEach { vid ->
                                LeicaOptionRow(
                                    title = vid.label,
                                    selected = settings.videoResolution == vid,
                                    testTag = "video_res_${vid.name}",
                                    onClick = { onSelectVideoResolution(vid) },
                                )
                            }
                        }
                    }
                }

                // Guide & Diagnostic
                item {
                    LeicaSection(title = "GUIDE & DIAGNOSTIC") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clickable { onExportPdfGuide() }
                                .padding(vertical = 14.dp)
                                .testTag("export_pdf_guide_button"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Description,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(21.dp),
                            )
                            Text(
                                text = "Exporter le guide PDF",
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clickable {
                                    onClose()
                                    onOpenInspector()
                                }
                                .padding(vertical = 14.dp)
                                .testTag("inspector_button"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeveloperMode,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(21.dp),
                            )
                            Text(
                                text = "Inspecteur capteurs & journaux",
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LeicaSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.5.sp,
                    letterSpacing = 1.6.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (trailing != null) {
                trailing()
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        )
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        )
    }
}

@Composable
private fun LeicaToggleRow(
    title: String,
    checked: Boolean,
    testTag: String,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable { onToggle(!checked) }
            .padding(vertical = 12.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = leicaSwitchColors(),
        )
    }
}

@Composable
private fun <T> LeicaSegmentedRow(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    tagPrefix: String,
    onSelect: (T) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                Surface(
                    color = if (isSelected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelect(option) }
                        .testTag("$tagPrefix$option"),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = labelOf(option),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                                letterSpacing = 0.2.sp,
                            ),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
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
private fun LeicaOptionRow(
    title: String,
    selected: Boolean,
    enabled: Boolean = true,
    testTag: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 2.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = when {
                selected -> MaterialTheme.colorScheme.primary
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

@Composable
private fun leicaSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    uncheckedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
)

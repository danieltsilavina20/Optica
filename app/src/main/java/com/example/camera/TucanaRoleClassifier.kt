package com.example.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.TucanaHalCapabilities
import kotlin.math.abs

object TucanaRoleClassifier {

    /** Matches MiuiCamera HybridZoomingSystem.TOLERANCE_FOR_ZOOM_RATIO_CHANGED */
    const val ZOOM_RATIO_TOLERANCE = 0.01f

    /** Matches MiuiCamera HybridZoomingSystem.FLOAT_ZOOM_RATIO_ULTR */
    const val SAT_ULTRA_WIDE_MIN_ZOOM = 0.6f

    /**
     * Exact port of MiuiCamera HybridZoomingSystem.toCropRegion(zoomRatio, activeArray).
     * Intentionally does NOT clamp below 1.0x so negative coordinates (e.g. Rect(-2005, -1503, 8021, 6015)
     * at 0.6x on 6016x4512) signal the Qualcomm CamX SAT HAL to switch to the ultra-wide sensor.
     */
    fun computeMiuiSatCropRegion(
        zoomRatio: Float,
        activeArray: Rect,
    ): Rect {
        val safeZoom = if (zoomRatio.isFinite() && zoomRatio > 0f) zoomRatio else 1.0f
        val cx = activeArray.width() / 2
        val cy = activeArray.height() / 2
        val halfW = (activeArray.width().toFloat() / (2.0f * safeZoom)).toInt()
        val halfH = (activeArray.height().toFloat() / (2.0f * safeZoom)).toInt()
        return Rect(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }

    fun isSatLogicalNode(node: CameraNodeInfo): Boolean {
        val role = node.xiaomiCameraRole
        return role in setOf(60, 62, 120, 180) ||
            node.id in setOf("6", "8", "10", "11", "60", "62", "120", "180")
    }

    data class RoleClassification(
        val shortBadge: String,
        val displayName: String,
        val tucanaHint: String,
    )

    fun classify(
        id: String,
        facing: CameraFacingKind,
        focalLengthMm: Float?,
        aperture: Float?,
        activeWidth: Int,
        activeHeight: Int,
        isLogicalMultiCamera: Boolean,
        physicalIds: List<String>,
        minFocusDistance: Float,
        hasOis: Boolean,
        capabilities: List<String>,
    ): RoleClassification {
        // On tucana, IDs 6..14 are Xiaomi/CamX logical or Type-6 cameras (even when LOGICAL_MULTI_CAM bit is omitted)
        when (id) {
            "6" -> return RoleClassification(
                shortBadge = "SAT#6",
                displayName = "Logique SAT #6",
                tucanaHint = "CamX role 60 • Zoom logique 1–50x (MIUI)",
            )
            "7" -> return RoleClassification(
                shortBadge = "Bokeh#7",
                displayName = "Dual Bokeh #7",
                tucanaHint = "CamX role 61 • Dual Bokeh logique (MIUI)",
            )
            "8" -> return RoleClassification(
                shortBadge = "SAT#8",
                displayName = "Logique SAT #8",
                tucanaHint = "CamX role 62 • Zoom logique 1–50x (MIUI)",
            )
            "9" -> return RoleClassification(
                shortBadge = "Bokeh#9",
                displayName = "Dual Bokeh #9",
                tucanaHint = "CamX role 63 • Dual Bokeh logique (MIUI)",
            )
            "10" -> return RoleClassification(
                shortBadge = "SAT#10",
                displayName = "Logique SAT #10",
                tucanaHint = "CamX role 120 • Zoom logique 1–50x (MIUI)",
            )
            "11" -> return RoleClassification(
                shortBadge = "SAT#11",
                displayName = "Logique SAT #11",
                tucanaHint = "CamX role 180 • Zoom logique 1–50x (MIUI)",
            )
            "12" -> return RoleClassification(
                shortBadge = "Aux#12",
                displayName = "Spéciale Type6 #12",
                tucanaHint = "CamX role 100 • logical_camera_type=6",
            )
            "13" -> return RoleClassification(
                shortBadge = "F#13",
                displayName = "Frontale Type6 #13",
                tucanaHint = "CamX role 101 • logical_camera_type=6",
            )
            "14" -> return RoleClassification(
                shortBadge = "Aux#14",
                displayName = "Spéciale Type6 #14",
                tucanaHint = "CamX role 102 • logical_camera_type=6",
            )
        }

        if (facing == CameraFacingKind.FRONT) {
            return if (id == "1" || activeWidth >= 3000) {
                RoleClassification(
                    shortBadge = "Front",
                    displayName = "Frontale 32MP",
                    tucanaHint = "s5kgd1_tucana • Active ${activeWidth}×${activeHeight}",
                )
            } else {
                RoleClassification(
                    shortBadge = "F#$id",
                    displayName = "Frontale Logique #$id",
                    tucanaHint = "ID frontal auxiliaire / Type 6",
                )
            }
        }

        if (isLogicalMultiCamera || physicalIds.size > 1) {
            return RoleClassification(
                shortBadge = "Log#$id",
                displayName = "Multi-Caméra #$id",
                tucanaHint = "Multi-caméra logique (${physicalIds.joinToString("+").ifEmpty { "HAL CamX" }})",
            )
        }

        // Physical rear sensors on Xiaomi Mi Note 10 (tucana)
        val focal = focalLengthMm ?: 0f
        return when {
            id == "0" || (activeWidth >= 5800 && focal in 5.5f..7.5f) -> RoleClassification(
                shortBadge = "1x",
                displayName = "Principal 108/27MP",
                tucanaHint = "s5khmx_tucana • ${if (hasOis) "OIS" else "6.74mm"} f/${aperture ?: 1.69f}",
            )
            id == "2" || (focal in 7.6f..8.45f && !hasOis) -> RoleClassification(
                shortBadge = "2x",
                displayName = "Téléobjectif 2x",
                tucanaHint = "s5k2l7 • 12MP Portrait 8.16mm",
            )
            id == "3" || (focal in 2.15f..3.0f && activeWidth >= 4000) -> RoleClassification(
                shortBadge = "UW",
                displayName = "Ultra Grand-Angle",
                tucanaHint = "imx350_tucana • 20MP 2.35mm",
            )
            id == "4" || (focal in 1.5f..2.14f && (minFocusDistance >= 10f || activeWidth <= 2000)) -> RoleClassification(
                shortBadge = "Macro",
                displayName = "Macro 2MP",
                tucanaHint = "ov02a10_tucana • 1.94mm f/2.4 RAW",
            )
            id == "5" || (focal >= 8.45f && (hasOis || activeWidth in 3000..3600)) -> RoleClassification(
                shortBadge = "5x",
                displayName = "Téléobjectif 5x OIS",
                tucanaHint = "ov08a10_tucana • 8MP OIS 8.74mm (~3.8x réel)",
            )
            else -> RoleClassification(
                shortBadge = "ID $id",
                displayName = "Capteur #$id",
                tucanaHint = "Détecté via HAL (${activeWidth}×${activeHeight})",
            )
        }
    }

    fun isPreviewSupported(
        id: String,
        logicalCameraType: Int?,
        xiaomiCameraRole: Int?,
        isLogicalMultiCamera: Boolean,
        physicalIds: List<String>,
        capabilities: List<String>,
        hasPreviewSizes: Boolean,
        isTucanaDevice: Boolean = Build.DEVICE.equals("tucana", ignoreCase = true),
    ): Boolean {
        if (!hasPreviewSizes) return false
        if (capabilities.isNotEmpty() && !capabilities.contains("BACKWARD_COMPATIBLE")) return false
        if (isLogicalMultiCamera || physicalIds.size > 1) return false
        if (logicalCameraType != null && logicalCameraType != 0) return false
        if (xiaomiCameraRole != null && xiaomiCameraRole >= 60) return false
        // Fallback if HAL strips vendor characteristics for unprivileged packages on tucana
        if (isTucanaDevice && logicalCameraType == null && xiaomiCameraRole == null) {
            val numericId = id.toIntOrNull()
            if (numericId != null && numericId >= 6) return false
        }
        return true
    }

    /**
     * Pure-math normalized focus distance [0=far, 1=close] and soft DoF gain [0.85..1.35].
     * Ignores bogus HAL minFocusDistance reported on UW (ID 3: 66.67) and Macro (ID 4: 50.0).
     */
    fun computeFocusDofResponse(
        focusDiopters: Float?,
        minFocusDistance: Float,
        afFocused: Boolean,
        lensId: String? = null,
    ): Pair<Float, Float> {
        val isBogusAfSensor = lensId == "3" || lensId == "4"
        if (isBogusAfSensor || minFocusDistance <= 0.05f || focusDiopters == null || !focusDiopters.isFinite()) {
            return 0f to 1.0f
        }
        val norm = (focusDiopters / minFocusDistance.coerceAtLeast(1.0f)).coerceIn(0f, 1f)
        val effectiveGain = if (afFocused) {
            (0.85f + norm * 0.50f).coerceIn(0.85f, 1.35f)
        } else {
            1.0f
        }
        return norm to effectiveGain
    }

    /**
     * Picks a safe preview size aligned with tucana's working Aperture/LMC profile
     * (prefers 4:3 aspect ratio with width <= 1920 and height <= 1440, targeting 1600x1200 or 1440x1080).
     */
    fun selectSafePreviewSize(sizes: List<CameraSize>): CameraSize? {
        if (sizes.isEmpty()) return null
        val bounded = sizes.filter { it.width in 640..1920 && it.height in 480..1440 }
        val pool = bounded.ifEmpty { sizes }

        val fourByThree = pool.filter { abs(it.aspectRatio - (4f / 3f)) <= 0.08f }
        val preferred = fourByThree.sortedByDescending { it.width * it.height }
        if (preferred.isNotEmpty()) {
            return preferred.firstOrNull { it.width <= 1600 } ?: preferred.first()
        }
        return pool
            .sortedByDescending { it.width * it.height }
            .firstOrNull { it.width <= 1920 } ?: pool.minByOrNull { it.width * it.height }
    }

    /**
     * Picks the largest standard 4:3 JPEG capture size exposed in SCALER_STREAM_CONFIGURATION_MAP.
     * Avoids forcing unexposed QCFA full-sensor streams in Step 1.
     */
    fun selectSafeJpegSize(sizes: List<CameraSize>): CameraSize? {
        if (sizes.isEmpty()) return null
        val fourByThree = sizes.filter { abs(it.aspectRatio - (4f / 3f)) <= 0.08f }
        return (fourByThree.ifEmpty { sizes })
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    /**
     * Picks a safe YUV_420_888 capture size for sensors like ov08a10 (ID 5) where
     * hardware JPEG streams stall CamX or require offline noise reprocess.
     */
    fun selectSafeYuvSize(sizes: List<CameraSize>): CameraSize? {
        if (sizes.isEmpty()) return null
        val fourByThree = sizes.filter { abs(it.aspectRatio - (4f / 3f)) <= 0.08f }
        val pool = fourByThree.ifEmpty { sizes }
        return pool
            .filter { it.width <= 4096 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: pool.maxByOrNull { it.width.toLong() * it.height.toLong() }
    }

    fun resolvePreviewSize(
        node: CameraNodeInfo,
        tele5xProfile: com.example.camera.model.Tele5xProfile?,
    ): CameraSize? {
        val targetWidth = tele5xProfile?.preferredPreviewWidth
        if (targetWidth != null && node.availablePreviewSizes.isNotEmpty()) {
            val exactFourByThree = node.availablePreviewSizes.firstOrNull {
                it.width == targetWidth && abs(it.aspectRatio - (4f / 3f)) <= 0.08f
            }
            if (exactFourByThree != null) return exactFourByThree
            val exactWidth = node.availablePreviewSizes.firstOrNull { it.width == targetWidth }
            if (exactWidth != null) return exactWidth
        }
        return node.selectedPreviewSize
    }

    fun resolvePreviewSizeForSession(
        node: CameraNodeInfo,
        tele5xProfile: com.example.camera.model.Tele5xProfile?,
        cameraMode: com.example.camera.model.OpticaCameraMode,
        videoResolution: com.example.camera.model.OpticaVideoResolution,
    ): CameraSize? {
        if (tele5xProfile != null) {
            return resolvePreviewSize(node, tele5xProfile)
        }
        if (cameraMode == com.example.camera.model.OpticaCameraMode.VIDEO && node.availablePreviewSizes.isNotEmpty()) {
            val targetVid = selectVideoSizeForSettings(node.availableVideoSizes, videoResolution)
            val matchedVideoPreview = node.availablePreviewSizes
                .filter { it.width <= 1920 && abs(it.aspectRatio - targetVid.aspectRatio) <= 0.08f }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            if (matchedVideoPreview != null) return matchedVideoPreview
        }
        return resolvePreviewSize(node, null)
    }

    fun resolveSizeByMaxWidth(
        sizes: List<CameraSize>,
        maxWidth: Int,
        fallback: CameraSize?,
    ): CameraSize? {
        if (sizes.isEmpty()) return fallback
        val fourByThree = sizes.filter { abs(it.aspectRatio - (4f / 3f)) <= 0.08f }
        val pool = fourByThree.ifEmpty { sizes }
        return pool
            .filter { it.width <= maxWidth }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: fallback
    }

    fun selectCaptureSizeForSettings(
        sizes: List<CameraSize>,
        resolutionPref: com.example.camera.model.OpticaPhotoResolution,
        fallback: CameraSize?,
    ): CameraSize? {
        if (sizes.isEmpty()) return fallback
        val fourByThree = sizes.filter { abs(it.aspectRatio - (4f / 3f)) <= 0.08f }
        val pool = fourByThree.ifEmpty { sizes }
        val cap = resolutionPref.maxWidthCap ?: return pool.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: fallback
        return pool
            .filter { it.width <= cap }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: pool.minByOrNull { it.width.toLong() * it.height.toLong() }
            ?: fallback
    }

    fun selectVideoSizeForSettings(
        videoSizes: List<CameraSize>,
        requested: com.example.camera.model.OpticaVideoResolution,
    ): CameraSize {
        if (videoSizes.isEmpty()) {
            return CameraSize(requested.width.coerceAtMost(1920), requested.height.coerceAtMost(1080))
        }
        val exact = videoSizes.firstOrNull { it.width == requested.width && it.height == requested.height }
        if (exact != null) return exact
        val sixteenByNine = videoSizes.filter { abs(it.aspectRatio - (16f / 9f)) <= 0.08f }
        val pool = sixteenByNine.ifEmpty { videoSizes }
        return pool
            .filter { it.width <= requested.width && it.height <= requested.height }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: pool.minByOrNull { abs(it.width - requested.width) + abs(it.height - requested.height) }
            ?: CameraSize(1920, 1080)
    }

    fun selectSafeAfMode(
        availableAfModes: List<Int>,
        minFocusDistance: Float,
    ): Int? {
        if (availableAfModes.isEmpty()) return null
        if (minFocusDistance <= 0f && availableAfModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
            return CaptureRequest.CONTROL_AF_MODE_OFF
        }
        val order = listOf(
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CaptureRequest.CONTROL_AF_MODE_AUTO,
            CaptureRequest.CONTROL_AF_MODE_MACRO,
            CaptureRequest.CONTROL_AF_MODE_OFF,
        )
        return order.firstOrNull { availableAfModes.contains(it) } ?: availableAfModes.first()
    }

    fun selectSafeAeMode(availableAeModes: List<Int>): Int? {
        if (availableAeModes.isEmpty()) return null
        return if (availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) {
            CaptureRequest.CONTROL_AE_MODE_ON
        } else {
            availableAeModes.first()
        }
    }

    fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($level)"
    }

    fun capabilityNames(rawCaps: IntArray?): List<String> {
        if (rawCaps == null) return emptyList()
        return rawCaps.map { cap ->
            when (cap) {
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROC"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROC"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROC"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "HFR_VIDEO"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAM"
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RES"
                else -> "CAP_$cap"
            }
        }
    }

    fun buildDiagnosticReport(
        packageName: String,
        cameras: List<CameraNodeInfo>,
        logs: List<SessionLogEntry>,
        halCapabilities: TucanaHalCapabilities? = null,
    ): String = buildString {
        appendLine("====================================================")
        appendLine("OPTICA - RAPPORT DIAGNOSTIC CAMERA2 (TUCANA STEP 1)")
        appendLine("====================================================")
        appendLine("Package      : $packageName")
        appendLine("Device       : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.BOARD})")
        appendLine("Android      : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Build ID     : ${Build.DISPLAY}")
        appendLine("Total IDs    : ${cameras.size} (${cameras.count { it.supportsPreview }} avec aperçu)")
        if (halCapabilities != null) {
            appendLine("CamX Privilege: ${halCapabilities.privilegeLabel}")
            appendLine("CamX SAT IDs  : ${halCapabilities.satStatusLabel}")
            appendLine("Dual Bokeh ID : ${halCapabilities.bokehHalLabel}")
            appendLine("Concurrent    : ${halCapabilities.concurrentLabel}")
            if (halCapabilities.vendorTagPrefixes.isNotEmpty()) {
                appendLine("Vendor Prefixes: ${halCapabilities.vendorTagPrefixes.joinToString(", ")}")
            }
        }
        appendLine()
        appendLine("--- RESUME DES TESTS PAR ID ---")
        cameras.forEach { cam ->
            appendLine(
                "[ID ${cam.id.padEnd(2)}] ${cam.displayName.padEnd(22)} | ${cam.testStatus.label.padEnd(11)} | " +
                    "Apercu=${cam.supportsPreview} | Role=${cam.xiaomiCameraRole ?: "-"} | LType=${cam.logicalCameraType ?: "-"} | " +
                    "${cam.primaryFocalLabel} ${cam.primaryApertureLabel} | " +
                    "HW=${cam.hardwareLevel} | Preview=${cam.selectedPreviewSize?.label ?: "—"} | JPEG=${cam.selectedCaptureSize?.label ?: "—"} | YUV=${cam.selectedYuvCaptureSize?.label ?: "—"}"
            )
            cam.lastError?.let { err ->
                appendLine("       -> Erreur: $err")
            }
        }
        appendLine()
        appendLine("--- DETAILS TECHNIQUES DES CAPTEURS ---")
        cameras.forEach { cam ->
            appendLine("Camera ID ${cam.id} (${cam.displayName} — ${cam.tucanaHint})")
            appendLine("  ActiveArray : ${cam.activeArrayWidth}x${cam.activeArrayHeight} (${cam.activeArrayMegaPixels})")
            appendLine("  MinFocusDist: ${cam.minFocusDistance} dioptres | OIS=${cam.hasOis} | ZslCtrl=${cam.supportsZslControl} | RAW=${cam.supportsRaw}")
            appendLine("  Previewable : ${cam.supportsPreview} | logicalCameraType=${cam.logicalCameraType} | xiaomiRole=${cam.xiaomiCameraRole}")
            appendLine("  LogicalMulti: ${cam.isLogicalMultiCamera} | PhysicalIDs=${cam.physicalCameraIds}")
            appendLine("  ZoomRange   : ${cam.zoomRatioRange.first}x .. ${cam.zoomRatioRange.second}x (MaxDigital=${cam.maxDigitalZoom}x)")
            appendLine("  Capabilities: ${cam.capabilities.joinToString(", ")}")
            appendLine("  JPEG Sizes  : ${cam.availableJpegSizes.take(8).joinToString(", ") { it.label }}")
            appendLine("  YUV Sizes   : ${cam.availableYuvSizes.take(8).joinToString(", ") { it.label }}")
            if (cam.availableRawSensorSizes.isNotEmpty()) {
                appendLine("  RAW Sizes   : ${cam.availableRawSensorSizes.take(6).joinToString(", ") { it.label }}")
            }
            if (cam.availableRaw10Sizes.isNotEmpty()) {
                appendLine("  RAW10 Sizes : ${cam.availableRaw10Sizes.take(6).joinToString(", ") { it.label }}")
            }
            appendLine("  VendorKeys  : ${cam.vendorKeyCount} (Sample: ${cam.vendorKeySample.take(6).joinToString(", ")})")
            appendLine()
        }
        appendLine("--- JOURNAL D'EXECUTION (${logs.size} entrees) ---")
        logs.forEach { entry ->
            appendLine("${entry.timestamp} [${entry.level.name}] [ID:${entry.cameraId}] ${entry.message}")
        }
    }
}

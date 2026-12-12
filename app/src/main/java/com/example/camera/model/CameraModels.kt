package com.example.camera.model

import android.net.Uri

enum class CameraFacingKind(val label: String) {
    BACK("Arrière"),
    FRONT("Frontale"),
    EXTERNAL("Externe"),
    UNKNOWN("Inconnue"),
}

enum class CameraTestStatus(val label: String) {
    UNTESTED("Non testé"),
    OPENING("Ouverture…"),
    STREAMING_OK("Aperçu OK"),
    CAPTURE_OK("Capture OK"),
    FAILED("Erreur HAL"),
}

enum class LogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR,
}

enum class TeleCaptureStreamMode {
    NONE,
    YUV_PREVIEW_SIZE,
    YUV_2432,
    YUV_3264,
    JPEG_2432,
    JPEG_3264,
    RAW_SENSOR_PLUS_YUV,
}

enum class Tele5xProfile(
    val shortLabel: String,
    val description: String,
    val usesSurfaceView: Boolean,
    val preferredPreviewWidth: Int?,
    val captureStreamMode: TeleCaptureStreamMode,
    val rawTemplateUntouched: Boolean,
    val forceAfOff: Boolean,
    val forceZslOff: Boolean,
    val forceOisOn: Boolean?,
    val preferFixed30Fps: Boolean,
    val useSessionParameters: Boolean,
    val useLegacyCreateSession: Boolean,
) {
    PURE_SV_1440(
        shortLabel = "Pur 1440p",
        description = "SurfaceView 1440×1080 seul + OIS défaut + FPS [8..30] + sessionParams",
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.NONE,
        rawTemplateUntouched = false,
        forceAfOff = false,
        forceZslOff = false,
        forceOisOn = null,
        preferFixed30Fps = false,
        useSessionParameters = true,
        useLegacyCreateSession = false,
    ),
    RAW_TEMPLATE_SV(
        shortLabel = "Template Pur",
        description = "SurfaceView 1440×1080 + TEMPLATE_PREVIEW brut sans aucune surcharge",
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.NONE,
        rawTemplateUntouched = true,
        forceAfOff = false,
        forceZslOff = false,
        forceOisOn = null,
        preferFixed30Fps = false,
        useSessionParameters = false,
        useLegacyCreateSession = false,
    ),
    LMC_RAW_YUV_SV(
        shortLabel = "LMC RAW+YUV",
        description = "Style GCam/LMC : SurfaceView 1440×1080 + RAW_SENSOR 3264×2448 + YUV 1440×1080",
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV,
        rawTemplateUntouched = false,
        forceAfOff = false,
        forceZslOff = false,
        forceOisOn = true,
        preferFixed30Fps = false,
        useSessionParameters = true,
        useLegacyCreateSession = false,
    ),
    MODE1_YUV_2432(
        shortLabel = "Mode1 YUV",
        description = "SurfaceView 1440×1080 + YUV 2432×1824 (SensorMode 1) + 30fps + sessionParams",
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_2432,
        rawTemplateUntouched = false,
        forceAfOff = false,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = true,
        useLegacyCreateSession = false,
    ),
    AF_OFF_OIS_OFF_SV(
        shortLabel = "AF=OFF OIS=OFF",
        description = "SurfaceView 1440×1080 + YUV 1440×1080 + AF OFF + OIS OFF + 30fps",
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        rawTemplateUntouched = false,
        forceAfOff = true,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = true,
        useLegacyCreateSession = false,
    ),
    LEGACY_SESSION_JPEG(
        shortLabel = "Legacy JPEG",
        description = "API legacy createCaptureSession + SV 1600×1200 + JPEG 2432×1824 + OIS ON",
        usesSurfaceView = true,
        preferredPreviewWidth = 1600,
        captureStreamMode = TeleCaptureStreamMode.JPEG_2432,
        rawTemplateUntouched = false,
        forceAfOff = false,
        forceZslOff = true,
        forceOisOn = true,
        preferFixed30Fps = false,
        useSessionParameters = false,
        useLegacyCreateSession = true,
    ),
    TEXTURE_YUV_STANDARD(
        shortLabel = "TV+YUV 1600",
        description = "TextureView 1600×1200 + YUV 3264×2448 + OIS OFF + 30fps + sessionParams",
        usesSurfaceView = false,
        preferredPreviewWidth = 1600,
        captureStreamMode = TeleCaptureStreamMode.YUV_3264,
        rawTemplateUntouched = false,
        forceAfOff = false,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = true,
        useLegacyCreateSession = false,
    );

    val previewOnly: Boolean
        get() = captureStreamMode == TeleCaptureStreamMode.NONE
}

data class CameraSize(
    val width: Int,
    val height: Int,
) {
    val aspectRatio: Float
        get() = if (height == 0) 1f else width.toFloat() / height.toFloat()

    val megaPixels: Float
        get() = (width.toLong() * height.toLong()) / 1_000_000f

    val label: String
        get() = "${width}×${height}"
}

data class CameraNodeInfo(
    val id: String,
    val inPublicList: Boolean,
    val shortBadge: String,
    val displayName: String,
    val tucanaHint: String,
    val facing: CameraFacingKind,
    val hardwareLevel: String,
    val focalLengthsMm: List<Float>,
    val apertures: List<Float>,
    val sensorOrientation: Int,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val minFocusDistance: Float,
    val hasOis: Boolean,
    val supportsZslControl: Boolean,
    val supportsRaw: Boolean,
    val isLogicalMultiCamera: Boolean,
    val logicalCameraType: Int? = null,
    val xiaomiCameraRole: Int? = null,
    val supportsPreview: Boolean = true,
    val physicalCameraIds: List<String>,
    val maxDigitalZoom: Float,
    val zoomRatioRange: Pair<Float, Float>,
    val selectedPreviewSize: CameraSize?,
    val selectedCaptureSize: CameraSize?,
    val selectedYuvCaptureSize: CameraSize? = null,
    val availablePreviewSizes: List<CameraSize>,
    val availableJpegSizes: List<CameraSize>,
    val availableYuvSizes: List<CameraSize> = emptyList(),
    val availableRawSensorSizes: List<CameraSize> = emptyList(),
    val capabilities: List<String>,
    val availableAfModes: List<Int>,
    val availableAeModes: List<Int>,
    val vendorKeyCount: Int,
    val vendorKeySample: List<String>,
    val testStatus: CameraTestStatus = CameraTestStatus.UNTESTED,
    val lastError: String? = null,
    val lastCaptureUri: Uri? = null,
) {
    val primaryFocalLabel: String
        get() = focalLengthsMm.firstOrNull()?.let { String.format("%.2fmm", it) } ?: "—"

    val primaryApertureLabel: String
        get() = apertures.firstOrNull()?.let { String.format("f/%.2f", it) } ?: "—"

    val activeArrayMegaPixels: String
        get() {
            if (activeArrayWidth <= 0 || activeArrayHeight <= 0) return "—"
            val mp = (activeArrayWidth.toLong() * activeArrayHeight.toLong()) / 1_000_000f
            return String.format("%.1f MP", mp)
        }
}

data class LiveTelemetry(
    val afState: String = "—",
    val aeState: String = "—",
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val focusDistanceDiopters: Float? = null,
    val fpsEstimate: Float = 0f,
    val completedFrames: Long = 0L,
    val zslDisabled: Boolean = true,
) {
    val shutterLabel: String
        get() {
            val ns = exposureTimeNs ?: return "—"
            if (ns <= 0L) return "—"
            val seconds = ns / 1_000_000_000.0
            return if (seconds >= 1.0) {
                String.format("%.1fs", seconds)
            } else {
                val denom = (1.0 / seconds).toInt().coerceAtLeast(1)
                "1/${denom}s"
            }
        }
}

data class SessionLogEntry(
    val timestamp: String,
    val cameraId: String,
    val level: LogLevel,
    val message: String,
)

data class CapturedPhoto(
    val uri: Uri,
    val cameraId: String,
    val resolutionLabel: String,
    val byteSize: Int,
)

sealed interface SessionVisualState {
    data object Idle : SessionVisualState
    data class Opening(val cameraId: String) : SessionVisualState
    data class Streaming(val cameraId: String, val previewSize: CameraSize) : SessionVisualState
    data class Capturing(val cameraId: String) : SessionVisualState
    data class Error(val cameraId: String, val title: String, val detail: String) : SessionVisualState
}

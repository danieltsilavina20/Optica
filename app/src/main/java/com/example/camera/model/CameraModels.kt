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

enum class Tele5xProfile(
    val shortLabel: String,
    val description: String,
    val usesSurfaceView: Boolean,
    val useYuvCapture: Boolean,
    val previewOnly: Boolean,
    val forceZslOff: Boolean,
    val forceOisOn: Boolean?,
    val preferFixed30Fps: Boolean,
    val useSessionParameters: Boolean,
) {
    LMC_YUV_SURFACEVIEW(
        shortLabel = "LMC (SV+YUV)",
        description = "SurfaceView + YUV_420_888 + OIS OFF + 30fps fixe",
        usesSurfaceView = true,
        useYuvCapture = true,
        previewOnly = false,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = false,
    ),
    PREVIEW_ONLY_SURFACEVIEW(
        shortLabel = "Preview seul (SV)",
        description = "SurfaceView uniquement sans ImageReader + OIS OFF + 30fps",
        usesSurfaceView = true,
        useYuvCapture = false,
        previewOnly = true,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = false,
    ),
    TEXTURE_YUV_OIS_OFF(
        shortLabel = "TV+YUV (OIS OFF)",
        description = "TextureView neuf + YUV_420_888 + OIS OFF + 30fps",
        usesSurfaceView = false,
        useYuvCapture = true,
        previewOnly = false,
        forceZslOff = false,
        forceOisOn = false,
        preferFixed30Fps = true,
        useSessionParameters = false,
    ),
    STANDARD_JPEG(
        shortLabel = "JPEG Std (OIS ON)",
        description = "TextureView + JPEG matériel + OIS ON + ZSL OFF",
        usesSurfaceView = false,
        useYuvCapture = false,
        previewOnly = false,
        forceZslOff = true,
        forceOisOn = true,
        preferFixed30Fps = false,
        useSessionParameters = true,
    ),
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

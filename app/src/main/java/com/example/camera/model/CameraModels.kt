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
    RAW10_PLUS_YUV,
}

enum class Tele5xProfile(
    val shortLabel: String,
    val description: String,
    val operatingMode: Int = 0,
    val requestTemplate: Int = 1, // CameraDevice.TEMPLATE_PREVIEW
    val usesSurfaceView: Boolean = true,
    val yuvOnlyPreview: Boolean = false,
    val preferredPreviewWidth: Int? = 1440,
    val captureStreamMode: TeleCaptureStreamMode = TeleCaptureStreamMode.NONE,
    val rawTemplateUntouched: Boolean = false,
    val forceFullCropRegion: Boolean = true,
    val forceZoomRatioOne: Boolean = true,
    val forceSceneModeDisabled: Boolean = true,
    val forceAeRegionCenter: Boolean = false,
    val forceEarlyPcrDisable: Boolean = false,
    val forceAfOff: Boolean = false,
    val forceZslOff: Boolean = true,
    val forceOisOn: Boolean? = true,
    val preferFixed30Fps: Boolean = false,
    val useSessionParameters: Boolean = true,
    val useLegacyCreateSession: Boolean = false,
    val includeRawInRepeating: Boolean = false,
) {
    OPMODE_61444_LMC(
        shortLabel = "LMC 0xF004",
        description = "OpMode 61444 (0xF004 EISv2) + SV 1440×1080 + YUV + FullCrop + Zoom=1 + EarlyPCR=0",
        operatingMode = 61444,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceEarlyPcrDisable = true,
        forceOisOn = true,
        forceZslOff = true,
        useSessionParameters = true,
    ),
    OPMODE_32772_MIUI_ZSL(
        shortLabel = "MIUI 0x8004",
        description = "OpMode 32772 (0x8004 MIUI ZSL) + SV 1440×1080 + YUV + FullCrop + Zoom=1 + EarlyPCR=0",
        operatingMode = 32772,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceEarlyPcrDisable = true,
        forceOisOn = true,
        forceZslOff = false,
        useSessionParameters = true,
    ),
    OPMODE_61448_EISV3(
        shortLabel = "EISv3 0xF008",
        description = "OpMode 61448 (0xF008 EISv3) + SV 1440×1080 + YUV + FullCrop + Zoom=1",
        operatingMode = 61448,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = true,
        useSessionParameters = true,
    ),
    OPMODE_32776_PREVIEW(
        shortLabel = "MIUI 0x8008",
        description = "OpMode 32776 (0x8008 Preview) + SV 1440×1080 + YUV + FullCrop + Zoom=1",
        operatingMode = 32776,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = false,
        useSessionParameters = true,
    ),
    OPMODE_32769_PHOTO(
        shortLabel = "Photo 0x8001",
        description = "OpMode 32769 (0x8001 Photo) + SV 1440×1080 + YUV + FullCrop + Zoom=1",
        operatingMode = 32769,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = false,
        useSessionParameters = true,
    ),
    FULL_CROP_REGULAR_SV(
        shortLabel = "FullCrop+Zoom1",
        description = "SESSION_REGULAR + SV 1440×1080 seul + FullCrop 3264×2448 + Zoom=1 + AE_REGION + EarlyPCR=0",
        operatingMode = 0,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.NONE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceAeRegionCenter = true,
        forceEarlyPcrDisable = true,
        forceOisOn = null,
        forceZslOff = true,
        useSessionParameters = true,
    ),
    YUV_DIRECT_NO_0X22(
        shortLabel = "YUV Direct",
        description = "Sans surface 0x22/UBWC : ImageReader YUV_420_888 2432×1824 direct + FullCrop + OIS OFF",
        operatingMode = 0,
        usesSurfaceView = false,
        yuvOnlyPreview = true,
        preferredPreviewWidth = 2432,
        captureStreamMode = TeleCaptureStreamMode.YUV_2432,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceAeRegionCenter = true,
        forceOisOn = false,
        forceZslOff = true,
        preferFixed30Fps = true,
        useSessionParameters = true,
    ),
    RECORD_TEMPLATE_2432(
        shortLabel = "Record 2432p",
        description = "TEMPLATE_RECORD (vidéo sans ZSL) + SV 2432×1824 (SensorMode 1) + FullCrop + OIS OFF + 30fps",
        operatingMode = 0,
        requestTemplate = 3, // CameraDevice.TEMPLATE_RECORD
        usesSurfaceView = true,
        preferredPreviewWidth = 2432,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceAeRegionCenter = true,
        forceOisOn = false,
        forceZslOff = true,
        preferFixed30Fps = true,
        useSessionParameters = true,
    ),
    LMC_RAW10_61444(
        shortLabel = "RAW10+0xF004",
        description = "OpMode 61444 + SV 1440×1080 + RAW10(37) 3264×2448 + YUV 1440×1080 + FullCrop",
        operatingMode = 61444,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.RAW10_PLUS_YUV,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = false,
        useSessionParameters = true,
        includeRawInRepeating = false,
    ),
    OPMODE_32784_VIDEO(
        shortLabel = "Vidéo 0x8010",
        description = "OpMode 32784 (0x8010 Vidéo) + TEMPLATE_RECORD + SV 1440×1080 + YUV + FullCrop + OIS OFF",
        operatingMode = 32784,
        requestTemplate = 3, // CameraDevice.TEMPLATE_RECORD
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = false,
        forceZslOff = true,
        preferFixed30Fps = true,
        useSessionParameters = true,
    ),
    OPMODE_36864_MANUAL(
        shortLabel = "Manuel 0x9000",
        description = "OpMode 36864 (0x9000 Pro/Manual) + SV 1440×1080 + YUV + FullCrop + Zoom=1",
        operatingMode = 36864,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = true,
        useSessionParameters = true,
    ),
    OPMODE_32778_NIGHT(
        shortLabel = "Nuit 0x800A",
        description = "OpMode 32778 (0x800A Night) + SV 1440×1080 + YUV + FullCrop + Zoom=1",
        operatingMode = 32778,
        usesSurfaceView = true,
        preferredPreviewWidth = 1440,
        captureStreamMode = TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
        forceFullCropRegion = true,
        forceZoomRatioOne = true,
        forceSceneModeDisabled = true,
        forceOisOn = true,
        forceZslOff = false,
        useSessionParameters = true,
    );

    val previewOnly: Boolean
        get() = captureStreamMode == TeleCaptureStreamMode.NONE && !yuvOnlyPreview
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
    val availableRaw10Sizes: List<CameraSize> = emptyList(),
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

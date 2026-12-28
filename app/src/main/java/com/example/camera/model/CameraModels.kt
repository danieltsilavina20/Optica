package com.example.camera.model

import android.graphics.Bitmap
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

enum class OpticaCameraMode(val label: String, val description: String) {
    @Deprecated("Migrated to pure-optical PORTRAIT mode")
    BOKEH("Portrait", "Migré vers le mode Portrait optique"),
    PHOTO("Photo", "Capture principale équilibrée (mode essentiel)"),
    VIDEO("Vidéo", "Enregistrement fluide jusqu'en 4K UHD (mode essentiel)"),
    PORTRAIT("Portrait", "Flou optique naturel de l’objectif, capture rapide et fidèle"),
    NIGHT("Nuit", "Pose longue multi-images en basse lumière"),
    AI_CAM("AI Cam", "Détection automatique de scène et réglages"),
    PRO_108MP("108 MP", "Pleine résolution native du capteur principal"),
    ;

    companion object {
        const val MAX_PRIMARY_MODES: Int = 3
        const val MAX_SECONDARY_MODES: Int = 5

        val LOCKED_MODES: Set<OpticaCameraMode> = setOf(
            PHOTO,
            VIDEO,
        )

        val DEFAULT_MODE_ORDER: List<OpticaCameraMode> = listOf(
            PORTRAIT,
            PHOTO,
            VIDEO,
            NIGHT,
            AI_CAM,
            PRO_108MP,
        )

        val DEFAULT_ENABLED_MODES: List<OpticaCameraMode> = DEFAULT_MODE_ORDER
    }
}

enum class OpticaAspectRatio(val label: String, val landscapeRatio: Float?) {
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f),
    FULL_SCREEN("Plein", null),
}

enum class OpticaFlashMode(val label: String) {
    OFF("Désactivé"),
    AUTO("Auto"),
    ON("Activé"),
    TORCH("Torche"),
}

enum class OpticaHdrMode(val label: String, val badgeLabel: String) {
    OFF("Désactivé", "HDR OFF"),
    HDR("HDR", "HDR"),
    HDR_PLUS("HDR+", "HDR+"),
    ENHANCED_HDR("HDR Enhanced", "HDR++"),
}

enum class OpticaWatermarkStyle(val label: String) {
    XIAOMI_NOTE_10_PRO("Xiaomi Note 10 Pro"),
    MI_CC9_PRO("Mi CC9 Pro"),
    OPTICA("Optica"),
    CUSTOM("Personnalisé"),
}

enum class OpticaThemePreference(val label: String) {
    SYSTEM("Système"),
    LIGHT("Clair"),
    DARK("Sombre"),
}

enum class OpticaPhotoResolution(val label: String, val subtitle: String, val maxWidthCap: Int?) {
    MAX("Maximale", "Pleine résolution disponible du capteur", null),
    STANDARD_12MP("12 MP", "4032×3024 — équilibre optimal", 4096),
    COMPACT_8MP("8 MP", "3264×2448 — léger et rapide", 3264),
}

enum class OpticaOutputFormat(val label: String, val subtitle: String) {
    JPEG("JPEG", "Format universel rapide"),
    RAW_DNG("RAW (DNG)", "Négatif numérique brut (si supporté)"),
    JPEG_AND_RAW("JPEG + RAW", "Double sauvegarde JPEG et DNG"),
}

enum class OpticaVideoResolution(
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
) {
    UHD_4K("4K UHD", 3840, 2160, 30, 42_000_000),
    FHD_1080P_60("1080p 60fps", 1920, 1080, 60, 26_000_000),
    FHD_1080P("1080p FHD", 1920, 1080, 30, 18_000_000),
    HD_720P("720p HD", 1280, 720, 30, 10_000_000),
}

data class OpticaUserSettings(
    val themePreference: OpticaThemePreference = OpticaThemePreference.DARK,
    val aspectRatio: OpticaAspectRatio = OpticaAspectRatio.RATIO_4_3,
    val photoResolution: OpticaPhotoResolution = OpticaPhotoResolution.MAX,
    val outputFormat: OpticaOutputFormat = OpticaOutputFormat.JPEG,
    val videoResolution: OpticaVideoResolution = OpticaVideoResolution.FHD_1080P,
    val showGrid: Boolean = false,
    val portraitApertureFStop: Float = 2.8f,
    val hdrMode: OpticaHdrMode = OpticaHdrMode.HDR,
    val modeOrder: List<OpticaCameraMode> = OpticaCameraMode.DEFAULT_MODE_ORDER,
    val enabledModes: List<OpticaCameraMode> = OpticaCameraMode.DEFAULT_ENABLED_MODES,
    val subjectTrackingEnabled: Boolean = true,
    val mirrorSelfie: Boolean = true,
    val effectsEnabled: Boolean = false,
    val faceDetectionEnabled: Boolean = false,
    val watermarkEnabled: Boolean = false,
    val watermarkStyle: OpticaWatermarkStyle = OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO,
    val watermarkCustomText: String = "",
)

data class SubjectBoxNorm(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val isFace: Boolean = true,
)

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
    val requestTemplate: Int = 1,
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
    val hasFlash: Boolean = false,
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
    val availableHighResJpegSizes: List<CameraSize> = emptyList(),
    val availableYuvSizes: List<CameraSize> = emptyList(),
    val availableRawSensorSizes: List<CameraSize> = emptyList(),
    val availableRaw10Sizes: List<CameraSize> = emptyList(),
    val availableVideoSizes: List<CameraSize> = emptyList(),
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
    val thumbnail: Bitmap? = null,
    val isVideo: Boolean = false,
    val extraRawUri: Uri? = null,
    val isPortraitEditable: Boolean = false,
    val portraitApertureFStop: Float? = null,
    val portraitLensId: String? = null,
)

enum class AiCamScene(val label: String) {
    STANDARD("AI Pro"),
    PORTRAIT("Portrait"),
    PORTRAIT_NIGHT("Portrait Nuit"),
    NIGHT("Nuit"),
    LANDSCAPE("Paysage"),
    SUNSET("Coucher de soleil"),
    ARCHITECTURE("Architecture"),
    MACRO("Macro"),
    FOOD("Gastronomie"),
    DOCUMENT("Document"),
}

enum class AiCamStrategy {
    PORTRAIT_PRO,
    PORTRAIT_NIGHT_STACK,
    NIGHT_STACK,
    HDR_PLUS_SCENE,
    SUNSET_FILMIC,
    MACRO_PRO,
    FOOD_BOKEH,
    DOCUMENT_CRISP,
    BALANCED_HDR,
}

data class AiCamDetectionState(
    val scene: AiCamScene = AiCamScene.STANDARD,
    val strategy: AiCamStrategy = AiCamStrategy.BALANCED_HDR,
    val confidence: Float = 0.0f,
    val eyeFocusNorm: Pair<Float, Float>? = null,
) {
    val badgeLabel: String
        get() = scene.label
}

enum class PortraitSubjectMode(val label: String) {
    STANDBY_SHARP("Net · Cadrez ou touchez"),
    HUMAN_ACTIVE("Portrait actif"),
    TAP_OBJECT_ACTIVE("Objet ciblé"),
}

data class TucanaHalCapabilities(
    val isSystemApp: Boolean = false,
    val satLogicalIds: List<String> = emptyList(),
    val preferredSatId: String? = null,
    val dualBokehLogicalIds: List<String> = emptyList(),
    val preferredBokehId: String? = null,
    val concurrentRearPairs: List<Set<String>> = emptyList(),
    val supportsConcurrentWideTele: Boolean = false,
    val supportsDepthOutput: Boolean = false,
    val supportsZoomRatioControl: Boolean = false,
    val vendorTagPrefixes: List<String> = emptyList(),
    val blockedLogicalIds: Set<String> = emptySet(),
) {
    fun canUseLogicalSatZoom(): Boolean {
        val satId = preferredSatId ?: return false
        return isSystemApp && !blockedLogicalIds.contains(satId)
    }

    val satStatusLabel: String
        get() = when {
            satLogicalIds.isEmpty() -> "Non exposé"
            preferredSatId != null && blockedLogicalIds.contains(preferredSatId) -> "Bloqué HAL (Repli physique)"
            isSystemApp && preferredSatId != null -> "CamX SAT #$preferredSatId actif"
            else -> "CamX SAT ${satLogicalIds.joinToString(",")} (PrivApp requis)"
        }

    val bokehHalLabel: String
        get() = when {
            dualBokehLogicalIds.isEmpty() -> "Optique + GLSL/NEON"
            isSystemApp && preferredBokehId != null -> "CamX Dual Bokeh #$preferredBokehId"
            else -> "CamX Bokeh ${dualBokehLogicalIds.joinToString(",")} + Optique"
        }

    val concurrentLabel: String
        get() = if (concurrentRearPairs.isEmpty()) {
            "Non exposé (handover rapide)"
        } else {
            concurrentRearPairs.joinToString(" | ") { it.sorted().joinToString("+") }
        }

    val privilegeLabel: String
        get() = if (isSystemApp) "App système (/system/priv-app)" else "Espace utilisateur"
}

sealed interface SessionVisualState {
    data object Idle : SessionVisualState
    data class Opening(val cameraId: String) : SessionVisualState
    data class Streaming(val cameraId: String, val previewSize: CameraSize) : SessionVisualState
    data class Capturing(val cameraId: String) : SessionVisualState
    data class HdrProcessing(val cameraId: String, val stepLabel: String) : SessionVisualState
    data class PortraitProcessing(val cameraId: String, val stepLabel: String) : SessionVisualState
    data class AiCamProcessing(val cameraId: String, val stepLabel: String) : SessionVisualState
    data class NightProcessing(val cameraId: String, val progress: Float) : SessionVisualState
    data class Recording(val cameraId: String, val previewSize: CameraSize, val elapsedSec: Long) : SessionVisualState
    data class Error(val cameraId: String, val title: String, val detail: String) : SessionVisualState
}

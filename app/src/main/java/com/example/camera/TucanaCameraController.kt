package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.AiCamScene
import com.example.camera.model.AiCamStrategy
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaFlashMode
import com.example.camera.model.TucanaHalCapabilities
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.OpticaOutputFormat
import com.example.camera.model.OpticaPhotoResolution
import com.example.camera.model.OpticaVideoResolution
import com.example.camera.model.OpticaWatermarkStyle
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.SessionVisualState
import com.example.camera.model.SubjectBoxNorm
import com.example.camera.model.Tele5xProfile
import com.example.camera.model.TeleCaptureStreamMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

data class PreviewSurfaceInput(
    val surface: Surface?,
    val surfaceTexture: SurfaceTexture?,
    val isSurfaceView: Boolean,
    val viewWidth: Int = 0,
    val viewHeight: Int = 0,
)

data class CameraSessionOptions(
    val cameraMode: OpticaCameraMode = OpticaCameraMode.PHOTO,
    val aspectRatio: OpticaAspectRatio = OpticaAspectRatio.RATIO_4_3,
    val photoResolution: OpticaPhotoResolution = OpticaPhotoResolution.MAX,
    val outputFormat: OpticaOutputFormat = OpticaOutputFormat.JPEG,
    val videoResolution: OpticaVideoResolution = OpticaVideoResolution.FHD_1080P,
    val flashMode: OpticaFlashMode = OpticaFlashMode.OFF,
    val initialZoomRatio: Float = 1.0f,
    val portraitApertureFStop: Float = 2.8f,
    val subjectTrackingEnabled: Boolean = true,
    val faceDetectionEnabled: Boolean = false,
)

class TucanaCameraController(
    private val context: Context,
) {
    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val cameraThread = HandlerThread("OpticaCameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { command -> cameraHandler.post(command) }
    private val yuvPreviewExecutor = Executors.newSingleThreadExecutor()
    private val portraitScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val portraitBokehProcessor = PortraitBokehProcessor(context)
    private val superResEngine = OfflineSuperResEngine(context)
    private val aiCamAnalyzer = AiCamAnalyzer()

    private val cameraMutex = Mutex()
    private val generation = AtomicLong(0L)
    private val startedFramesCount = AtomicLong(0L)
    private val completedFramesCount = AtomicLong(0L)
    private val isEncodingYuvPreview = AtomicBoolean(false)
    private val isProcessingPortraitLive = AtomicBoolean(false)

    private var activeDevice: CameraDevice? = null
    private var activeSession: CameraCaptureSession? = null
    private var activeImageReader: ImageReader? = null
    private var activePortraitAnalysisReader: ImageReader? = null
    private var activeRawImageReader: ImageReader? = null
    private var activePreviewSurface: Surface? = null
    private var ownsPreviewSurface: Boolean = false
    private var activeNode: CameraNodeInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeSupportedRequestKeys: Set<String> = emptySet()
    private var activeClosedDeferred: CompletableDeferred<Unit>? = null
    @Volatile
    private var pendingCaptureDeferred: CompletableDeferred<ByteArray>? = null
    @Volatile
    private var pendingCaptureBitmapDeferred: CompletableDeferred<Bitmap>? = null
    @Volatile
    private var pendingCaptureBitmapRotation: Int = 0
    @Volatile
    private var pendingRawDeferred: CompletableDeferred<Pair<Image, TotalCaptureResult?>>? = null
    @Volatile
    private var pendingCaptureTotalResult: CompletableDeferred<TotalCaptureResult>? = null
    private var activeRepeatingCallback: CameraCaptureSession.CaptureCallback? = null
    private var activeTeleProfile: Tele5xProfile? = null
    private var activeCaptureSize: CameraSize? = null
    private var activePreviewSize: CameraSize? = null
    private var activePreviewBitmapCallback: ((Bitmap?) -> Unit)? = null
    private var activePortraitMaskCallback: ((LivePortraitMaskFrame?) -> Unit)? = null
    private var activeAiDetectionCallback: ((AiCamDetectionState) -> Unit)? = null
    private var activeTrackedSubjectCallback: ((SubjectBoxNorm?) -> Unit)? = null
    private var activeDetectedFacesCallback: ((List<SubjectBoxNorm>) -> Unit)? = null
    private var activeDisplayRotation: Int = Surface.ROTATION_0
    private var activeSessionOptions: CameraSessionOptions = CameraSessionOptions()

    @Volatile
    private var activeZoomRatio: Float = 1.0f

    @Volatile
    private var pendingOpenZoomRatio: Float? = null

    @Volatile
    private var activeFlashMode: OpticaFlashMode = OpticaFlashMode.OFF

    @Volatile
    private var activePortraitAperture: Float = 2.8f

    @Volatile
    private var activeFocusNorm: Pair<Float, Float> = 0.5f to 0.45f

    @Volatile
    private var activeFocusDisplayNorm: Pair<Float, Float> = 0.5f to 0.45f

    @Volatile
    private var activeAfFocused: Boolean = false

    @Volatile
    private var activeFocusDistanceNorm: Float = 0.5f

    @Volatile
    private var activeFocusDofGain: Float = 1.0f

    @Volatile
    private var activeAiDetection: AiCamDetectionState = AiCamDetectionState()

    @Volatile
    private var activeIso: Int? = null

    @Volatile
    private var activeExposureTimeNs: Long? = null

    @Volatile
    private var activeFocusDiopters: Float? = null

    @Volatile
    private var userManualFocusTimestampMs: Long = 0L

    @Volatile
    private var isPortraitCapturePaused: Boolean = false

    @Volatile
    private var isPortraitObjectFocusArmed: Boolean = false

    @Volatile
    private var lastLiveBokehActiveMs: Long = 0L

    @Volatile
    private var activeExposureBiasEv: Float = 0f

    @Volatile
    private var activeAfMeteringRect: MeteringRectangle? = null

    @Volatile
    private var activeAeMeteringRect: MeteringRectangle? = null

    @Volatile
    private var activeSubjectTrackingEnabled: Boolean = true

    @Volatile
    private var activeFaceDetectionEnabled: Boolean = false

    @Volatile
    private var activeMirrorSelfie: Boolean = true

    @Volatile
    private var activePhotoEffect: OpticaPhotoEffect = OpticaPhotoEffect.ORIGINAL

    @Volatile
    private var activeWatermarkEnabled: Boolean = false

    @Volatile
    private var activeWatermarkStyle: OpticaWatermarkStyle = OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO

    @Volatile
    private var activeWatermarkCustomText: String = ""

    private data class TrackedFaceEntry(
        val box: SubjectBoxNorm,
        val lastSeenMs: Long,
    )

    private val multiFaceLock = Any()
    private var trackedMultiFaces: List<TrackedFaceEntry> = emptyList()

    @Volatile
    private var lastFaceDetectedMs: Long = 0L

    @Volatile
    private var lastTrackedEmitMs: Long = 0L

    @Volatile
    private var lastMultiFaceEmitMs: Long = 0L

    @Volatile
    private var lastHardwareMultiFaceMs: Long = 0L

    @Volatile
    private var lastBokehTrackEmitMs: Long = 0L

    @Volatile
    private var smoothedTrackedBox: SubjectBoxNorm? = null

    @Volatile
    private var lastValidTrackedBoxMs: Long = 0L

    @Volatile
    private var cachedHalCapabilities: TucanaHalCapabilities = TucanaHalCapabilities()

    private val blockedLogicalIds: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    private val native108MpRejectedIds = mutableSetOf<String>()

    // Video recording state
    private var mediaRecorder: MediaRecorder? = null
    private var activeVideoTempFile: File? = null
    private var isRecordingVideo: Boolean = false

    fun currentGeneration(): Long = generation.get()

    fun currentFrameCounters(expectedGeneration: Long): Pair<Long, Long>? {
        if (generation.get() != expectedGeneration) return null
        return startedFramesCount.get() to completedFramesCount.get()
    }

    fun discoverCameras(): Pair<List<CameraNodeInfo>, List<SessionLogEntry>> {
        TucanaProfileManager.init(context)
        val (primary, primaryLogs) = discoverPrimaryCameras()
        val (extra, extraLogs) = discoverRemainingCameras(primary.map { it.id }.toSet())
        val all = (primary + extra).sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
        val caps = probeHalCapabilities(all)
        val hasSysCam = TucanaHalBridge.hasSystemCameraPermission(context)
        val runtimeLog = logEntry(
            "-",
            LogLevel.INFO,
            "Optica System: isSystem=${caps.isSystemApp}, SYSTEM_CAMERA=$hasSysCam, " +
                "libs=${OpticaNativeEngine.loadedLibs.size}/10 (${OpticaNativeEngine.loadedLibs.joinToString(",")})",
        )
        return all to (listOf(runtimeLog) + primaryLogs + extraLogs)
    }

    fun probeHalCapabilities(allCameras: List<CameraNodeInfo>): TucanaHalCapabilities {
        val blockedSnapshot = synchronized(blockedLogicalIds) { blockedLogicalIds.toSet() }
        val caps = TucanaHalBridge.probeCapabilities(
            context = context,
            cameraManager = cameraManager,
            cameras = allCameras,
            blockedLogicalIds = blockedSnapshot,
        )
        cachedHalCapabilities = caps
        return caps
    }

    fun getHalCapabilities(): TucanaHalCapabilities = cachedHalCapabilities

    fun clearPortraitObjectFocus() {
        isPortraitObjectFocusArmed = false
    }

    fun discoverPrimaryCameras(
        priorityIds: List<String> = listOf("0", "1"),
    ): Pair<List<CameraNodeInfo>, List<SessionLogEntry>> {
        val logs = mutableListOf<SessionLogEntry>()
        val publicIds = runCatching { cameraManager.cameraIdList.toList() }
            .onFailure {
                logs += logEntry("-", LogLevel.ERROR, "cameraIdList échec: ${it.message}")
            }
            .getOrDefault(emptyList())

        val candidateIds = (priorityIds + publicIds.take(2)).distinct()
        val discovered = probeCameraIds(candidateIds, publicIds.toSet(), logs)
        return discovered to logs
    }

    fun discoverRemainingCameras(
        alreadyDiscoveredIds: Set<String>,
    ): Pair<List<CameraNodeInfo>, List<SessionLogEntry>> {
        val logs = mutableListOf<SessionLogEntry>()
        val publicIds = runCatching { cameraManager.cameraIdList.toList() }
            .getOrDefault(emptyList())

        val candidateIds = (publicIds + (0..15).map { it.toString() })
            .distinct()
            .filterNot { alreadyDiscoveredIds.contains(it) }
            .sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))

        val discovered = probeCameraIds(candidateIds, publicIds.toSet(), logs)
        if (discovered.isEmpty() && alreadyDiscoveredIds.isEmpty()) {
            logs += logEntry("-", LogLevel.ERROR, "Aucun capteur Camera2 accessible sur cet appareil.")
        } else {
            val totalCount = alreadyDiscoveredIds.size + discovered.size
            logs += logEntry("-", LogLevel.SUCCESS, "$totalCount IDs inventoriés (${discovered.count { it.supportsPreview }} auxiliaires aperçu).")
        }
        return discovered to logs
    }

    private fun probeCameraIds(
        candidateIds: List<String>,
        publicIdSet: Set<String>,
        logs: MutableList<SessionLogEntry>,
    ): List<CameraNodeInfo> {
        val discovered = mutableListOf<CameraNodeInfo>()
        for (id in candidateIds) {
            val inPublic = publicIdSet.contains(id)
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val node = buildNodeInfo(id, inPublic, chars)
                discovered += node
                val sourceTag = if (inPublic) "public" else "sonde directe"
                val previewTag = if (node.supportsPreview) "Aperçu=OUI" else "Aperçu=NON(Logique)"
                logs += logEntry(
                    id,
                    LogLevel.INFO,
                    "Détecté ($sourceTag): ${node.displayName} [$previewTag, ${node.hardwareLevel}, Preview=${node.selectedPreviewSize?.label ?: "—"}, JPEG=${node.selectedCaptureSize?.label ?: "—"}, Flash=${node.hasFlash}, RAW=${node.availableRawSensorSizes.firstOrNull()?.label ?: "—"}]",
                )
            } catch (_: IllegalArgumentException) {
                // ID absent sur ce matériel/ROM
            } catch (se: SecurityException) {
                logs += logEntry(id, LogLevel.WARN, "Accès restreint (SecurityException): ${se.message}")
            } catch (cae: CameraAccessException) {
                logs += logEntry(id, LogLevel.WARN, "Indisponible (CameraAccessException ${cae.reason}): ${cae.message}")
            } catch (t: Throwable) {
                logs += logEntry(id, LogLevel.WARN, "Erreur lecture caractéristiques: ${t.message}")
            }
        }
        return discovered
    }

    private fun buildNodeInfo(
        id: String,
        inPublicList: Boolean,
        chars: CameraCharacteristics,
    ): CameraNodeInfo {
        val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> CameraFacingKind.BACK
            CameraCharacteristics.LENS_FACING_FRONT -> CameraFacingKind.FRONT
            CameraCharacteristics.LENS_FACING_EXTERNAL -> CameraFacingKind.EXTERNAL
            else -> CameraFacingKind.UNKNOWN
        }
        val hwLevel = TucanaRoleClassifier.hardwareLevelName(
            chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL),
        )
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty()
        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty()
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 0, 0)
        val minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val hasOis = oisModes?.any { it == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON } == true
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        val requestKeys = runCatching { chars.availableCaptureRequestKeys.map { it.name } }.getOrDefault(emptyList())
        val supportsZslControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            requestKeys.contains(CaptureRequest.CONTROL_ENABLE_ZSL.name)

        val capabilities = TucanaRoleClassifier.capabilityNames(
            chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
        )
        val supportsRaw = capabilities.contains("RAW")
        val isLogical = capabilities.contains("LOGICAL_MULTI_CAM")
        val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { chars.physicalCameraIds.toList().sortedBy { it.toIntOrNull() ?: 999 } }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val logicalCameraType = readVendorIntCharacteristic(
            chars,
            "org.codeaurora.qcamera3.logicalCameraType.logical_camera_type",
        )
        val xiaomiCameraRole = readVendorIntCharacteristic(
            chars,
            "com.xiaomi.cameraid.role.cameraId",
        )

        val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) range.lower to range.upper else 1f to maxDigitalZoom
            }.getOrDefault(1f to maxDigitalZoom)
        } else {
            1f to maxDigitalZoom
        }

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSizes = streamMap
            ?.getOutputSizes(SurfaceTexture::class.java)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val jpegSizes = streamMap
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val highResJpegSizes = streamMap
            ?.getHighResolutionOutputSizes(ImageFormat.JPEG)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val yuvSizes = streamMap
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val rawSensorSizes = streamMap
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val raw10Sizes = streamMap
            ?.getOutputSizes(ImageFormat.RAW10)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()
        val videoSizes = streamMap
            ?.getOutputSizes(MediaRecorder::class.java)
            ?.map { CameraSize(it.width, it.height) }
            ?.sortedByDescending { it.width * it.height }
            .orEmpty()

        val selectedPreview = TucanaRoleClassifier.selectSafePreviewSize(previewSizes)
        val selectedCapture = TucanaRoleClassifier.selectSafeJpegSize(jpegSizes)
        val selectedYuv = TucanaRoleClassifier.selectSafeYuvSize(yuvSizes)

        val supportsPreview = TucanaRoleClassifier.isPreviewSupported(
            id = id,
            logicalCameraType = logicalCameraType,
            xiaomiCameraRole = xiaomiCameraRole,
            isLogicalMultiCamera = isLogical,
            physicalIds = physicalIds,
            capabilities = capabilities,
            hasPreviewSizes = previewSizes.isNotEmpty(),
        )

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toList().orEmpty()
        val vendorKeys = requestKeys.filter { !it.startsWith("android.") }

        val role = TucanaRoleClassifier.classify(
            id = id,
            facing = facing,
            focalLengthMm = focalLengths.firstOrNull(),
            aperture = apertures.firstOrNull(),
            activeWidth = activeRect.width(),
            activeHeight = activeRect.height(),
            isLogicalMultiCamera = isLogical,
            physicalIds = physicalIds,
            minFocusDistance = minFocusDistance,
            hasOis = hasOis,
            capabilities = capabilities,
        )

        return CameraNodeInfo(
            id = id,
            inPublicList = inPublicList,
            shortBadge = role.shortBadge,
            displayName = role.displayName,
            tucanaHint = role.tucanaHint,
            facing = facing,
            hardwareLevel = hwLevel,
            focalLengthsMm = focalLengths,
            apertures = apertures,
            sensorOrientation = sensorOrientation,
            activeArrayWidth = activeRect.width(),
            activeArrayHeight = activeRect.height(),
            minFocusDistance = minFocusDistance,
            hasOis = hasOis,
            hasFlash = hasFlash,
            supportsZslControl = supportsZslControl,
            supportsRaw = supportsRaw,
            isLogicalMultiCamera = isLogical,
            logicalCameraType = logicalCameraType,
            xiaomiCameraRole = xiaomiCameraRole,
            supportsPreview = supportsPreview,
            physicalCameraIds = physicalIds,
            maxDigitalZoom = maxDigitalZoom,
            zoomRatioRange = zoomRange,
            selectedPreviewSize = selectedPreview,
            selectedCaptureSize = selectedCapture,
            selectedYuvCaptureSize = selectedYuv,
            availablePreviewSizes = previewSizes,
            availableJpegSizes = jpegSizes,
            availableHighResJpegSizes = highResJpegSizes,
            availableYuvSizes = yuvSizes,
            availableRawSensorSizes = rawSensorSizes,
            availableRaw10Sizes = raw10Sizes,
            availableVideoSizes = videoSizes,
            capabilities = capabilities,
            availableAfModes = afModes,
            availableAeModes = aeModes,
            vendorKeyCount = vendorKeys.size,
            vendorKeySample = vendorKeys.take(12),
        )
    }

    private fun readVendorIntCharacteristic(
        chars: CameraCharacteristics,
        keyName: String,
    ): Int? = runCatching {
        val key = chars.keys.firstOrNull { it.name == keyName } ?: return null
        when (val value = chars.get(key)) {
            is Byte -> value.toInt()
            is ByteArray -> value.firstOrNull()?.toInt()
            is Int -> value
            is IntArray -> value.firstOrNull()
            else -> null
        }
    }.getOrNull()

    @SuppressLint("MissingPermission")
    suspend fun openCamera(
        node: CameraNodeInfo,
        surfaceInput: PreviewSurfaceInput,
        tele5xProfile: Tele5xProfile?,
        displayRotation: Int = Surface.ROTATION_0,
        options: CameraSessionOptions = CameraSessionOptions(),
        onPreviewBitmap: (Bitmap?) -> Unit = {},
        onPortraitLiveMask: (LivePortraitMaskFrame?) -> Unit = {},
        onAiCamDetection: (AiCamDetectionState) -> Unit = {},
        onTrackedSubjectBox: (SubjectBoxNorm?) -> Unit = {},
        onDetectedFaceBoxes: (List<SubjectBoxNorm>) -> Unit = {},
        onTelemetry: (LiveTelemetry) -> Unit,
        onSessionState: (SessionVisualState) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<Pair<Long, CameraSize>> = cameraMutex.withLock {
        val currentGen = generation.incrementAndGet()
        startedFramesCount.set(0L)
        completedFramesCount.set(0L)
        onSessionState(SessionVisualState.Opening(node.id))

        activeSessionOptions = options
        activeSubjectTrackingEnabled = options.subjectTrackingEnabled
        activeFaceDetectionEnabled = options.faceDetectionEnabled
        lastFaceDetectedMs = 0L
        lastTrackedEmitMs = 0L
        lastMultiFaceEmitMs = 0L
        lastHardwareMultiFaceMs = 0L
        lastBokehTrackEmitMs = 0L
        smoothedTrackedBox = null
        lastValidTrackedBoxMs = 0L
        val initialClampedZoom = options.initialZoomRatio.coerceIn(node.zoomRatioRange.first, node.zoomRatioRange.second)
        activeZoomRatio = initialClampedZoom
        pendingOpenZoomRatio = initialClampedZoom
        activeFlashMode = if (node.hasFlash) options.flashMode else OpticaFlashMode.OFF
        activePortraitAperture = options.portraitApertureFStop
        activeAfFocused = node.minFocusDistance <= 0f
        activeFocusDistanceNorm = 0.5f
        activeFocusDofGain = 1.0f
        activeFocusDisplayNorm = 0.5f to 0.45f
        activeIso = null
        activeExposureTimeNs = null
        activeFocusDiopters = null
        userManualFocusTimestampMs = 0L
        isPortraitObjectFocusArmed = false
        activeExposureBiasEv = 0f
        activeAfMeteringRect = null
        activeAeMeteringRect = null
        activeAiDetection = AiCamDetectionState()
        portraitBokehProcessor.resetTemporalState()
        aiCamAnalyzer.reset()

        val profileTag = tele5xProfile?.shortLabel ?: options.cameraMode.label
        onLog(logEntry(node.id, LogLevel.INFO, "Fermeture session précédente et ouverture ID ${node.id} [$profileTag]…"))

        val closedPrevious = closeInternalLocked(onLog)
        if (closedPrevious) {
            delay(if (tele5xProfile != null) 70L else 20L)
        }

        val previewSize = TucanaRoleClassifier.resolvePreviewSizeForSession(
            node = node,
            tele5xProfile = tele5xProfile,
            cameraMode = options.cameraMode,
            videoResolution = options.videoResolution,
        )

        val native108Candidate = if (options.cameraMode == OpticaCameraMode.PRO_108MP &&
            node.id == "0" &&
            !native108MpRejectedIds.contains(node.id)
        ) {
            node.availableHighResJpegSizes
                .firstOrNull { it.width >= 10000 }
        } else {
            null
        }

        val captureMode = tele5xProfile?.captureStreamMode
        val yuvOnlyPreview = tele5xProfile?.yuvOnlyPreview == true
        val previewOnly = captureMode == TeleCaptureStreamMode.NONE && !yuvOnlyPreview
        val chosenCaptureFormat = when (captureMode) {
            TeleCaptureStreamMode.NONE -> if (yuvOnlyPreview) ImageFormat.YUV_420_888 else null
            TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
            TeleCaptureStreamMode.YUV_2432,
            TeleCaptureStreamMode.YUV_3264,
            TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV,
            TeleCaptureStreamMode.RAW10_PLUS_YUV, -> ImageFormat.YUV_420_888
            TeleCaptureStreamMode.JPEG_2432,
            TeleCaptureStreamMode.JPEG_3264,
            null, -> ImageFormat.JPEG
        }
        val chosenCaptureSize: CameraSize? = when (captureMode) {
            TeleCaptureStreamMode.NONE -> if (yuvOnlyPreview) previewSize else null
            TeleCaptureStreamMode.YUV_PREVIEW_SIZE -> previewSize
            TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV,
            TeleCaptureStreamMode.RAW10_PLUS_YUV, ->
                previewSize ?: TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 1600, node.selectedYuvCaptureSize)
            TeleCaptureStreamMode.YUV_2432 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 2432, node.selectedYuvCaptureSize ?: previewSize)
            TeleCaptureStreamMode.YUV_3264 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 3264, node.selectedYuvCaptureSize ?: previewSize)
            TeleCaptureStreamMode.JPEG_2432 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableJpegSizes, 2432, node.selectedCaptureSize ?: previewSize)
            TeleCaptureStreamMode.JPEG_3264 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableJpegSizes, 3264, node.selectedCaptureSize ?: previewSize)
            null -> {
                if (options.cameraMode == OpticaCameraMode.PRO_108MP && node.id == "0") {
                    native108Candidate
                        ?: TucanaRoleClassifier.selectSafeJpegSize(node.availableJpegSizes)
                        ?: node.selectedCaptureSize ?: previewSize
                } else {
                    TucanaRoleClassifier.selectCaptureSizeForSettings(
                        sizes = node.availableJpegSizes,
                        resolutionPref = options.photoResolution,
                        fallback = node.selectedCaptureSize ?: previewSize,
                    )
                }
            }
        }

        if (previewSize == null || (!previewOnly && chosenCaptureSize == null)) {
            val msg = "Aucune résolution Preview/Capture compatible exposée par l'ID ${node.id}"
            onLog(logEntry(node.id, LogLevel.ERROR, msg))
            onSessionState(SessionVisualState.Error(node.id, "Flux non supporté", msg))
            return@withLock Result.failure(IllegalStateException(msg))
        }

        return@withLock try {
            val openStartMs = SystemClock.elapsedRealtime()
            val chars = cameraManager.getCameraCharacteristics(node.id)
            val requestKeySet = runCatching {
                chars.availableCaptureRequestKeys.map { it.name }.toSet()
            }.getOrDefault(emptySet())
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
            val partialResultCount = chars.get(CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT) ?: 1

            onLog(
                logEntry(
                    node.id,
                    LogLevel.INFO,
                    "HAL Caps: HW=${node.hardwareLevel} | partialRes=$partialResultCount | OIS=$oisModes | FPS=${fpsRanges.joinToString(",") { "[${it.lower}..${it.upper}]" }}",
                ),
            )

            val closedSignal = CompletableDeferred<Unit>()
            val openedDevice = try {
                openDeviceAwait(
                    cameraId = node.id,
                    closedSignal = closedSignal,
                    currentGen = currentGen,
                    onDisconnected = {
                        if (generation.get() == currentGen) {
                            onLog(logEntry(node.id, LogLevel.WARN, "Caméra déconnectée par le système (préemption)."))
                            onSessionState(
                                SessionVisualState.Error(
                                    node.id,
                                    "Caméra préemptée",
                                    "Une autre application ou le système a repris la ressource caméra.",
                                ),
                            )
                        }
                    },
                    onError = { errCode ->
                        if (generation.get() == currentGen) {
                            val reason = deviceErrorLabel(errCode)
                            onLog(logEntry(node.id, LogLevel.ERROR, "CameraDevice.onError($errCode): $reason"))
                            onSessionState(SessionVisualState.Error(node.id, "Erreur HAL ($errCode)", reason))
                        }
                    },
                )
            } catch (cae: CameraAccessException) {
                if (cae.reason == CameraAccessException.CAMERA_IN_USE && generation.get() == currentGen) {
                    onLog(logEntry(node.id, LogLevel.WARN, "Capteur occupé (CAMERA_IN_USE), nouvelle tentative dans 300ms…"))
                    delay(300L)
                    openDeviceAwait(
                        cameraId = node.id,
                        closedSignal = closedSignal,
                        currentGen = currentGen,
                        onDisconnected = {
                            if (generation.get() == currentGen) {
                                onSessionState(SessionVisualState.Error(node.id, "Caméra préemptée", "Capteur repris par le système."))
                            }
                        },
                        onError = { errCode ->
                            if (generation.get() == currentGen) {
                                onSessionState(SessionVisualState.Error(node.id, "Erreur HAL ($errCode)", deviceErrorLabel(errCode)))
                            }
                        },
                    )
                } else {
                    throw cae
                }
            }

            if (generation.get() != currentGen) {
                openedDevice.close()
                withTimeoutOrNull(2500L) { closedSignal.await() }
                return@withLock Result.failure(IllegalStateException("Ouverture annulée par un changement d'ID"))
            }

            activeDevice = openedDevice
            activeClosedDeferred = closedSignal
            activeNode = node
            activeCharacteristics = chars
            activeSupportedRequestKeys = requestKeySet
            activeTeleProfile = tele5xProfile
            activeCaptureSize = chosenCaptureSize
            activePreviewSize = previewSize
            activePreviewBitmapCallback = onPreviewBitmap
            activePortraitMaskCallback = onPortraitLiveMask
            activeAiDetectionCallback = onAiCamDetection
            activeTrackedSubjectCallback = onTrackedSubjectBox
            activeDetectedFacesCallback = onDetectedFaceBoxes
            activeDisplayRotation = displayRotation
            isPortraitCapturePaused = false

            val previewSurface: Surface?
            if (yuvOnlyPreview) {
                previewSurface = null
                ownsPreviewSurface = false
            } else if (surfaceInput.surfaceTexture != null) {
                surfaceInput.surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewSurface = Surface(surfaceInput.surfaceTexture)
                ownsPreviewSurface = true
            } else {
                previewSurface = requireNotNull(surfaceInput.surface) { "Surface SurfaceView invalide" }
                ownsPreviewSurface = false
            }
            activePreviewSurface = previewSurface

            val firstYuvLogged = AtomicBoolean(false)
            val lastPreviewEncodeMs = AtomicLong(0L)
            val requestSubmittedRef = AtomicLong(SystemClock.elapsedRealtime())
            val imageReader = if (!previewOnly && chosenCaptureSize != null && chosenCaptureFormat != null) {
                val maxImgs = when {
                    yuvOnlyPreview -> 2
                    native108Candidate != null -> 2
                    options.cameraMode == OpticaCameraMode.NIGHT -> 3
                    options.cameraMode == OpticaCameraMode.PRO_108MP ||
                        options.cameraMode == OpticaCameraMode.AI_CAM -> 2
                    else -> 2
                }
                ImageReader.newInstance(
                    chosenCaptureSize.width,
                    chosenCaptureSize.height,
                    chosenCaptureFormat,
                    maxImgs,
                ).apply {
                    if (yuvOnlyPreview) {
                        setOnImageAvailableListener({ r ->
                            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                            try {
                                if (generation.get() != currentGen) return@setOnImageAvailableListener
                                if (firstYuvLogged.compareAndSet(false, true)) {
                                    val dt = SystemClock.elapsedRealtime() - requestSubmittedRef.get()
                                    onLog(logEntry(node.id, LogLevel.SUCCESS, "1er buffer YUV direct reçu (+${dt}ms, ${img.width}x${img.height})"))
                                }
                                val bmpDeferred = pendingCaptureBitmapDeferred
                                val deferred = pendingCaptureDeferred
                                if (bmpDeferred != null && !bmpDeferred.isCompleted) {
                                    val rot = pendingCaptureBitmapRotation
                                    val fastBmp = convertYuvImageToBitmapFast(img, rot)
                                    if (fastBmp != null) {
                                        bmpDeferred.complete(fastBmp)
                                    } else {
                                        bmpDeferred.completeExceptionally(
                                            IllegalStateException("Native YUV->RGBA unavailable"),
                                        )
                                    }
                                } else if (deferred != null && !deferred.isCompleted) {
                                    val rot = computeJpegOrientation(chars, activeDisplayRotation)
                                    runCatching { encodeYuvImageToJpeg(img, rot) }
                                        .onSuccess { deferred.complete(it) }
                                        .onFailure { deferred.completeExceptionally(it) }
                                } else {
                                    val now = SystemClock.elapsedRealtime()
                                    if (now - lastPreviewEncodeMs.get() >= 65L && isEncodingYuvPreview.compareAndSet(false, true)) {
                                        lastPreviewEncodeMs.set(now)
                                        val rot = computeJpegOrientation(chars, activeDisplayRotation)
                                        val fastBmp = convertYuvImageToBitmapFast(img, rot)
                                        if (fastBmp != null) {
                                            yuvPreviewExecutor.execute {
                                                try {
                                                    if (generation.get() == currentGen) {
                                                        activePreviewBitmapCallback?.invoke(fastBmp)
                                                    } else {
                                                        fastBmp.recycle()
                                                    }
                                                } finally {
                                                    isEncodingYuvPreview.set(false)
                                                }
                                            }
                                        } else {
                                            val w = img.width
                                            val h = img.height
                                            val nv21 = yuv420888ToNv21(img)
                                            yuvPreviewExecutor.execute {
                                                try {
                                                    if (generation.get() == currentGen) {
                                                        val bmp = decodeNv21PreviewBitmap(nv21, w, h, rot)
                                                        if (bmp != null && generation.get() == currentGen) {
                                                            activePreviewBitmapCallback?.invoke(bmp)
                                                        } else {
                                                            bmp?.recycle()
                                                        }
                                                    }
                                                } finally {
                                                    isEncodingYuvPreview.set(false)
                                                }
                                            }
                                        }
                                    }
                                }
                            } finally {
                                img.close()
                            }
                        }, cameraHandler)
                    } else {
                        setOnImageAvailableListener({ r ->
                            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                            try {
                                if (generation.get() != currentGen) return@setOnImageAvailableListener
                                val deferred = pendingCaptureDeferred
                                if (deferred != null && !deferred.isCompleted) {
                                    val bytes = if (img.format == ImageFormat.YUV_420_888) {
                                        encodeYuvImageToJpeg(img, computeJpegOrientation(chars, activeDisplayRotation))
                                    } else {
                                        val buffer = img.planes[0].buffer
                                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                                    }
                                    deferred.complete(bytes)
                                }
                            } catch (t: Throwable) {
                                pendingCaptureDeferred?.let { d ->
                                    if (!d.isCompleted) d.completeExceptionally(t)
                                }
                            } finally {
                                img.close()
                            }
                        }, cameraHandler)
                    }
                }
            } else {
                null
            }
            activeImageReader = imageReader

            // Live analysis reader (Bokeh segmentation at 320x240 <=15fps OR AI Cam scene recognition)
            // Pure-optical PORTRAIT mode uses ZERO live analysis stream for peak fluidity and zero overhead.
            var portraitAnalysisReader: ImageReader? = null
            val maxHwFaces = chars.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
            val needsLiveAnalysis = options.cameraMode == OpticaCameraMode.BOKEH ||
                options.cameraMode == OpticaCameraMode.AI_CAM ||
                (options.faceDetectionEnabled && maxHwFaces <= 0 && options.cameraMode != OpticaCameraMode.VIDEO)
            if (needsLiveAnalysis && tele5xProfile == null && !yuvOnlyPreview) {
                val analysisTargetWidth = if (options.cameraMode == OpticaCameraMode.BOKEH) 256 else 480
                val analysisDefaultSize = if (options.cameraMode == OpticaCameraMode.BOKEH) {
                    CameraSize(256, 192)
                } else {
                    CameraSize(480, 360)
                }
                val pSize = TucanaRoleClassifier.resolveSizeByMaxWidth(
                    node.availableYuvSizes,
                    analysisTargetWidth,
                    analysisDefaultSize,
                ) ?: analysisDefaultSize
                val lastPortraitTickMs = AtomicLong(0L)
                var reusableAnalysisBmp: Bitmap? = null
                portraitAnalysisReader = runCatching {
                    ImageReader.newInstance(pSize.width, pSize.height, ImageFormat.YUV_420_888, 2).apply {
                        setOnImageAvailableListener({ r ->
                            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                            var launched = false
                            try {
                                val modeNow = activeSessionOptions.cameraMode
                                val isAnalysisActive = modeNow == OpticaCameraMode.BOKEH ||
                                    modeNow == OpticaCameraMode.AI_CAM ||
                                    (activeFaceDetectionEnabled && maxHwFaces <= 0 && modeNow != OpticaCameraMode.VIDEO)
                                if (generation.get() != currentGen ||
                                    !isAnalysisActive ||
                                    pendingCaptureDeferred != null ||
                                    pendingCaptureBitmapDeferred != null ||
                                    (modeNow == OpticaCameraMode.BOKEH && isPortraitCapturePaused)
                                ) {
                                    return@setOnImageAvailableListener
                                }
                                val now = SystemClock.elapsedRealtime()
                                val minIntervalMs = if (modeNow == OpticaCameraMode.AI_CAM) 200L else 58L
                                if (now - lastPortraitTickMs.get() < minIntervalMs ||
                                    !isProcessingPortraitLive.compareAndSet(false, true)
                                ) {
                                    return@setOnImageAvailableListener
                                }
                                try {
                                    lastPortraitTickMs.set(now)
                                    val w = img.width
                                    val h = img.height
                                    val rot = computeJpegOrientation(chars, activeDisplayRotation)
                                    val isFront = node.facing == CameraFacingKind.FRONT
                                    val (fx, fy) = activeFocusDisplayNorm

                                    val uprightW = if (rot == 90 || rot == 270) h else w
                                    val uprightH = if (rot == 90 || rot == 270) w else h
                                    val targetAnalysisDim = if (modeNow == OpticaCameraMode.BOKEH) 256f else 360f
                                    val downScale = minOf(1f, targetAnalysisDim / maxOf(uprightW, uprightH).toFloat())
                                    val dstW = (uprightW * downScale).roundToInt().coerceAtLeast(96)
                                    val dstH = (uprightH * downScale).roundToInt().coerceAtLeast(96)

                                    var nativeConverted = false
                                    var passedBmp: Bitmap? = null
                                    var fallbackNv21: ByteArray? = null
                                    if (OpticaNativeEngine.isBokehLoaded) {
                                        val existing = reusableAnalysisBmp
                                        val bmp = if (existing != null && !existing.isRecycled &&
                                            existing.width == dstW && existing.height == dstH
                                        ) {
                                            existing
                                        } else {
                                            if (existing != null && !existing.isRecycled) existing.recycle()
                                            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also {
                                                reusableAnalysisBmp = it
                                            }
                                        }
                                        val yP = img.planes[0]
                                        val uP = img.planes[1]
                                        val vP = img.planes[2]
                                        nativeConverted = OpticaNativeEngine.convertYuvToAnalysisBitmap(
                                            yBuffer = yP.buffer,
                                            uBuffer = uP.buffer,
                                            vBuffer = vP.buffer,
                                            yRowStride = yP.rowStride,
                                            uvRowStride = uP.rowStride,
                                            uvPixelStride = uP.pixelStride,
                                            srcWidth = w,
                                            srcHeight = h,
                                            rotationDegrees = rot,
                                            mirrorHorizontally = isFront,
                                            dstBitmap = bmp,
                                        )
                                        if (nativeConverted) {
                                            // Safe without copy: isProcessingPortraitLive serializes cameraHandler write vs portraitScope read
                                            passedBmp = bmp
                                        }
                                    }
                                    if (!nativeConverted) {
                                        fallbackNv21 = yuv420888ToNv21(img)
                                    }

                                    launched = true
                                    portraitScope.launch {
                                        var tempBmp: Bitmap? = null
                                        try {
                                            if (generation.get() == currentGen) {
                                                val analysisBmp = if (nativeConverted) {
                                                    passedBmp
                                                } else {
                                                    fallbackNv21?.let { nv ->
                                                        decodeNv21PortraitAnalysisBitmap(nv, w, h, rot, isFront)
                                                    }.also { tempBmp = it }
                                                }
                                                if (analysisBmp != null && !analysisBmp.isRecycled && generation.get() == currentGen) {
                                                    val execMode = activeSessionOptions.cameraMode
                                                    val allowAutoEyeFocus =
                                                        SystemClock.elapsedRealtime() - userManualFocusTimestampMs > 2500L
                                                    if (execMode == OpticaCameraMode.BOKEH) {
                                                        val maskCaptureTsMs = System.currentTimeMillis()
                                                        val maskFrame = portraitBokehProcessor.processLiveMaskFrame(
                                                            sourceBitmap = analysisBmp,
                                                            afFocused = activeAfFocused,
                                                            focusNormX = fx,
                                                            focusNormY = fy,
                                                            focusDistanceNorm = activeFocusDistanceNorm,
                                                            allowTapObject = isPortraitObjectFocusArmed,
                                                            capturedAtMs = maskCaptureTsMs,
                                                        )
                                                        if (maskFrame != null && maskFrame.presenceAlpha > 0.15f) {
                                                            lastLiveBokehActiveMs = SystemClock.elapsedRealtime()
                                                        }
                                                        if (allowAutoEyeFocus &&
                                                            !isPortraitObjectFocusArmed &&
                                                            maskFrame?.detectedEyeFocusNorm != null
                                                        ) {
                                                            activeFocusDisplayNorm = maskFrame.detectedEyeFocusNorm
                                                        }
                                                        if (activeSubjectTrackingEnabled) {
                                                            val nowMaskTrack = SystemClock.elapsedRealtime()
                                                            val candidateBox = maskFrame?.detectedSubjectBox
                                                                ?: extractSubjectBoxFromMask(maskFrame)
                                                            if (candidateBox != null) {
                                                                lastBokehTrackEmitMs = nowMaskTrack
                                                                emitSmoothedTrackedBox(candidateBox, nowMaskTrack)
                                                            } else if (nowMaskTrack - maxOf(lastBokehTrackEmitMs, lastFaceDetectedMs) > 900L &&
                                                                smoothedTrackedBox != null
                                                            ) {
                                                                smoothedTrackedBox = null
                                                                activeTrackedSubjectCallback?.invoke(null)
                                                            }
                                                        }
                                                        if (generation.get() == currentGen &&
                                                            activeSessionOptions.cameraMode == OpticaCameraMode.BOKEH
                                                        ) {
                                                            activePortraitMaskCallback?.invoke(maskFrame)
                                                        }
                                                    } else if (execMode == OpticaCameraMode.AI_CAM) {
                                                        val det = aiCamAnalyzer.analyzeFrame(
                                                            bitmap = analysisBmp,
                                                            iso = activeIso,
                                                            exposureTimeNs = activeExposureTimeNs,
                                                            focusDiopters = activeFocusDiopters,
                                                            minFocusDistance = node.minFocusDistance,
                                                            activeLensId = node.id,
                                                        )
                                                        activeAiDetection = det
                                                        if (allowAutoEyeFocus && det.eyeFocusNorm != null) {
                                                            activeFocusDisplayNorm = det.eyeFocusNorm
                                                        }
                                                        if (generation.get() == currentGen &&
                                                            activeSessionOptions.cameraMode == OpticaCameraMode.AI_CAM
                                                        ) {
                                                            activeAiDetectionCallback?.invoke(det)
                                                        }
                                                    }
                                                    // ML Kit multi-face fallback when enabled and hardware ISP doesn't emit faces
                                                    if (activeFaceDetectionEnabled &&
                                                        generation.get() == currentGen &&
                                                        (SystemClock.elapsedRealtime() - lastHardwareMultiFaceMs > 700L)
                                                    ) {
                                                        val mlBoxes = aiCamAnalyzer.detectAllFaceBoxes(analysisBmp)
                                                        if (generation.get() == currentGen) {
                                                            emitStabilizedMultiFaces(mlBoxes, SystemClock.elapsedRealtime())
                                                        }
                                                    }
                                                }
                                            }
                                        } catch (_: Throwable) {
                                            // Keep live stream alive if analysis throws on any custom ROM frame
                                        } finally {
                                            tempBmp?.let { if (!it.isRecycled) it.recycle() }
                                            isProcessingPortraitLive.set(false)
                                        }
                                    }
                                } finally {
                                    if (!launched) {
                                        isProcessingPortraitLive.set(false)
                                    }
                                }
                            } catch (_: Throwable) {
                                // Ignore malformed frame during session teardown
                            } finally {
                                img.close()
                            }
                        }, cameraHandler)
                    }
                }.onFailure { err ->
                    onLog(logEntry(node.id, LogLevel.WARN, "Flux analyse Portrait/AI indisponible: ${err.message}"))
                }.getOrNull()
            }
            activePortraitAnalysisReader = portraitAnalysisReader

            // Optional RAW_SENSOR ImageReader only in standard PHOTO mode when explicitly requested by user
            var rawReader: ImageReader? = null
            val wantsRawOutput = tele5xProfile == null &&
                node.supportsRaw &&
                node.availableRawSensorSizes.isNotEmpty() &&
                options.cameraMode == OpticaCameraMode.PHOTO &&
                options.outputFormat != OpticaOutputFormat.JPEG
            if (wantsRawOutput) {
                val rawSize = node.availableRawSensorSizes.first()
                rawReader = runCatching {
                    ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
                }.onFailure { err ->
                    onLog(logEntry(node.id, LogLevel.WARN, "ImageReader RAW_SENSOR refusé: ${err.message}"))
                }.getOrNull()
            }
            activeRawImageReader = rawReader

            val operatingMode = tele5xProfile?.operatingMode ?: SessionConfiguration.SESSION_REGULAR
            val requestTemplate = when {
                tele5xProfile != null -> tele5xProfile.requestTemplate
                options.cameraMode == OpticaCameraMode.VIDEO -> CameraDevice.TEMPLATE_RECORD
                else -> CameraDevice.TEMPLATE_PREVIEW
            }
            val useSessionParams = tele5xProfile?.useSessionParameters ?: true
            val sessionParamRequest = if (useSessionParams) {
                buildSafeRequest(
                    device = openedDevice,
                    template = requestTemplate,
                    node = node,
                    requestKeySet = requestKeySet,
                    chars = chars,
                    targets = emptyList(),
                    tele5xProfile = tele5xProfile,
                    zoomRatio = activeZoomRatio,
                    flashMode = activeFlashMode,
                    cameraMode = options.cameraMode,
                ).build()
            } else {
                null
            }

            val sessionOutputs = if (yuvOnlyPreview) {
                listOfNotNull(imageReader?.surface)
            } else {
                listOfNotNull(
                    previewSurface,
                    imageReader?.surface,
                    portraitAnalysisReader?.surface,
                    rawReader?.surface,
                )
            }
            val useLegacySession = tele5xProfile?.useLegacyCreateSession == true

            val sessionStartMs = SystemClock.elapsedRealtime()
            val session = try {
                createSessionAwait(
                    cameraId = node.id,
                    device = openedDevice,
                    outputs = sessionOutputs,
                    operatingMode = operatingMode,
                    sessionParameters = sessionParamRequest,
                    useLegacyCreateSession = useLegacySession,
                    onLog = onLog,
                )
            } catch (sessionErr: Throwable) {
                when {
                    native108Candidate != null && generation.get() == currentGen -> {
                        native108MpRejectedIds.add(node.id)
                        onLog(logEntry(node.id, LogLevel.WARN, "Flux matériel 108MP natif refusé (${sessionErr.message}) -> repli haute résolution"))
                        val safeSize = TucanaRoleClassifier.selectSafeJpegSize(node.availableJpegSizes)
                            ?: node.selectedCaptureSize ?: previewSize
                        activeImageReader?.close()
                        val fallbackReader = ImageReader.newInstance(
                            safeSize.width,
                            safeSize.height,
                            ImageFormat.JPEG,
                            2,
                        )
                        activeImageReader = fallbackReader
                        activeCaptureSize = safeSize
                        val fallbackOutputs = listOfNotNull(
                            previewSurface,
                            fallbackReader.surface,
                        )
                        createSessionAwait(
                            cameraId = node.id,
                            device = openedDevice,
                            outputs = fallbackOutputs,
                            operatingMode = operatingMode,
                            sessionParameters = null,
                            useLegacyCreateSession = useLegacySession,
                            onLog = onLog,
                        )
                    }
                    portraitAnalysisReader != null && generation.get() == currentGen -> {
                        onLog(logEntry(node.id, LogLevel.WARN, "Session avec flux d'analyse refusée (${sessionErr.message}) -> repli sans analyse"))
                        runCatching { portraitAnalysisReader?.close() }
                        portraitAnalysisReader = null
                        activePortraitAnalysisReader = null
                        val minimalOutputs = listOfNotNull(
                            previewSurface,
                            imageReader?.surface,
                        )
                        createSessionAwait(
                            cameraId = node.id,
                            device = openedDevice,
                            outputs = minimalOutputs,
                            operatingMode = operatingMode,
                            sessionParameters = null,
                            useLegacyCreateSession = useLegacySession,
                            onLog = onLog,
                        )
                    }
                    else -> throw sessionErr
                }
            }
            if (generation.get() != currentGen) {
                closeInternalLocked(onLog)
                return@withLock Result.failure(IllegalStateException("Session annulée"))
            }
            activeSession = session
            val sessionElapsedMs = SystemClock.elapsedRealtime() - sessionStartMs

            val repeatingTargets = buildList {
                if (yuvOnlyPreview) {
                    imageReader?.surface?.let { add(it) }
                } else {
                    previewSurface?.let { add(it) }
                    portraitAnalysisReader?.surface?.let { add(it) }
                }
            }
            val liveOpenZoom = (pendingOpenZoomRatio ?: activeZoomRatio).coerceIn(node.zoomRatioRange.first, node.zoomRatioRange.second)
            activeZoomRatio = liveOpenZoom
            pendingOpenZoomRatio = null
            val previewRequestBuilder = buildSafeRequest(
                device = openedDevice,
                template = requestTemplate,
                node = node,
                requestKeySet = requestKeySet,
                chars = chars,
                targets = repeatingTargets,
                tele5xProfile = tele5xProfile,
                zoomRatio = liveOpenZoom,
                flashMode = activeFlashMode,
                cameraMode = options.cameraMode,
            )
            val builtPreviewRequest = previewRequestBuilder.build()

            val requestSubmittedMs = SystemClock.elapsedRealtime()
            requestSubmittedRef.set(requestSubmittedMs)
            val startedLogCount = AtomicInteger(0)
            val completedLogCount = AtomicInteger(0)
            val stable15Logged = AtomicBoolean(false)
            var lastTelemetryMs = 0L
            var fpsWindowFrameCount = 0
            var fpsWindowStartMs = requestSubmittedMs
            var lastFps = 0f

            val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long,
                ) {
                    if (generation.get() != currentGen) return
                    startedFramesCount.incrementAndGet()
                    val idx = startedLogCount.incrementAndGet()
                    if (idx <= 3) {
                        val dt = SystemClock.elapsedRealtime() - requestSubmittedMs
                        onLog(logEntry(node.id, LogLevel.INFO, "SOF #$idx (+${dt}ms, frame=$frameNumber)"))
                    }
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    if (generation.get() != currentGen) return
                    val afInt = result.get(CaptureResult.CONTROL_AF_STATE)
                    if (node.minFocusDistance <= 0f) {
                        activeAfFocused = true
                    } else if (afInt != null) {
                        activeAfFocused = afInt == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                            afInt == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                    }
                    val focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                    activeIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                    activeExposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    activeFocusDiopters = focusDiopters
                    val (distNorm, dofGain) = PortraitBokehProcessor.computeFocusDofResponse(
                        focusDiopters = focusDiopters,
                        minFocusDistance = node.minFocusDistance,
                        afFocused = activeAfFocused,
                    )
                    activeFocusDistanceNorm = distNorm
                    activeFocusDofGain = dofGain
                    if (activeFaceDetectionEnabled || activeSubjectTrackingEnabled) {
                        val nowTrack = SystemClock.elapsedRealtime()
                        val faces = result.get(CaptureResult.STATISTICS_FACES)
                        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

                        if (activeFaceDetectionEnabled && nowTrack - lastMultiFaceEmitMs >= 45L) {
                            lastMultiFaceEmitMs = nowTrack
                            if (faces != null && activeArray != null && activeArray.width() > 0 && activeArray.height() > 0) {
                                val mappedFaces = faces.mapNotNull { f ->
                                    mapSensorRectToDisplayNorm(
                                        rect = f.bounds,
                                        activeArray = activeArray,
                                        zoomRatio = activeZoomRatio,
                                        sensorOrientation = node.sensorOrientation,
                                        displayRotation = activeDisplayRotation,
                                        isFront = node.facing == CameraFacingKind.FRONT,
                                    )
                                }
                                if (mappedFaces.isNotEmpty()) {
                                    lastHardwareMultiFaceMs = nowTrack
                                }
                                emitStabilizedMultiFaces(mappedFaces, nowTrack)
                            }
                        }

                        if (activeSubjectTrackingEnabled) {
                            val inBokehWithLiveTracker = activeSessionOptions.cameraMode == OpticaCameraMode.BOKEH &&
                                (nowTrack - lastBokehTrackEmitMs < 650L)
                            if (nowTrack - lastTrackedEmitMs >= 55L && !inBokehWithLiveTracker) {
                                val bestFace = faces?.maxByOrNull { f ->
                                    val b = f.bounds
                                    b.width().toLong() * b.height().toLong()
                                }
                                if (bestFace != null && activeArray != null && activeArray.width() > 0 && activeArray.height() > 0) {
                                    val box = mapSensorRectToDisplayNorm(
                                        rect = bestFace.bounds,
                                        activeArray = activeArray,
                                        zoomRatio = activeZoomRatio,
                                        sensorOrientation = node.sensorOrientation,
                                        displayRotation = activeDisplayRotation,
                                        isFront = node.facing == CameraFacingKind.FRONT,
                                    )
                                    if (box != null) {
                                        lastFaceDetectedMs = nowTrack
                                        lastTrackedEmitMs = nowTrack
                                        emitSmoothedTrackedBox(box, nowTrack)
                                    }
                                } else if (nowTrack - maxOf(lastFaceDetectedMs, lastBokehTrackEmitMs) > 900L &&
                                    smoothedTrackedBox != null
                                ) {
                                    lastTrackedEmitMs = nowTrack
                                    smoothedTrackedBox = null
                                    activeTrackedSubjectCallback?.invoke(null)
                                }
                            }
                        }
                    }
                    val total = completedFramesCount.incrementAndGet()
                    fpsWindowFrameCount++
                    val now = SystemClock.elapsedRealtime()
                    val elapsedFps = now - fpsWindowStartMs
                    if (elapsedFps >= 1000L) {
                        lastFps = (fpsWindowFrameCount * 1000f) / elapsedFps.toFloat()
                        fpsWindowFrameCount = 0
                        fpsWindowStartMs = now
                    }
                    val compIdx = completedLogCount.incrementAndGet()
                    if (compIdx == 1) {
                        val dt = now - requestSubmittedMs
                        onLog(logEntry(node.id, LogLevel.SUCCESS, "1ère trame reçue en ${dt}ms"))
                        val pendingAfterBuild = pendingOpenZoomRatio?.coerceIn(node.zoomRatioRange.first, node.zoomRatioRange.second)
                        val zoomChangedDuringSetup = pendingAfterBuild != null &&
                            kotlin.math.abs(pendingAfterBuild - activeZoomRatio) > 0.005f
                        if (zoomChangedDuringSetup) {
                            activeZoomRatio = pendingAfterBuild!!
                            pendingOpenZoomRatio = null
                        }
                        if (zoomChangedDuringSetup || (tele5xProfile != null && activeZoomRatio > 1.02f)) {
                            cameraHandler.post {
                                applyLiveRepeatingSettingsLocked()
                            }
                        }
                    } else if (total == 15L && stable15Logged.compareAndSet(false, true)) {
                        val dt = now - requestSubmittedMs
                        val effectiveFps = if (lastFps > 0f) lastFps else (total * 1000f) / dt.coerceAtLeast(1L).toFloat()
                        onLog(logEntry(node.id, LogLevel.SUCCESS, "Flux validé: 15 trames en ${dt}ms (${String.format(Locale.US, "%.1f", effectiveFps)} fps)"))
                    }
                    if (now - lastTelemetryMs >= 180L || total <= 2L) {
                        lastTelemetryMs = now
                        val displayFps = if (lastFps > 0f) {
                            lastFps
                        } else {
                            val dt = now - requestSubmittedMs
                            if (dt > 100L) (total * 1000f) / dt.toFloat() else 0f
                        }
                        onTelemetry(
                            extractTelemetry(
                                result = result,
                                fps = displayFps,
                                completedFrames = total,
                                zslDisabled = tele5xProfile?.forceZslOff ?: node.supportsZslControl,
                            ),
                        )
                    }
                }
            }
            activeRepeatingCallback = repeatingCallback
            session.setRepeatingRequest(builtPreviewRequest, repeatingCallback, cameraHandler)

            val totalSetupMs = SystemClock.elapsedRealtime() - openStartMs
            onLog(
                logEntry(
                    node.id,
                    LogLevel.INFO,
                    "Session configurée (${sessionElapsedMs}ms, total=${totalSetupMs}ms): Preview=${previewSize.label} | Capture=${chosenCaptureSize?.label ?: "—"} | Mode=${options.cameraMode.label}",
                ),
            )
            onSessionState(SessionVisualState.Streaming(node.id, previewSize))
            Result.success(currentGen to previewSize)
        } catch (t: Throwable) {
            closeInternalLocked(onLog)
            val isLogicalId = (node.id.toIntOrNull() ?: -1) >= 6
            if (isLogicalId && (t is SecurityException || t is CameraAccessException ||
                    t.message?.contains("onConfigureFailed", ignoreCase = true) == true)
            ) {
                blockedLogicalIds.add(node.id)
                onLog(logEntry(node.id, LogLevel.WARN, "ID logique CamX bloqué (${t::class.java.simpleName}) -> bascule physique."))
            }
            val detail = "${t::class.java.simpleName}: ${t.message ?: "échec ouverture"}"
            onLog(logEntry(node.id, LogLevel.ERROR, detail))
            onSessionState(SessionVisualState.Error(node.id, "Échec ouverture ID ${node.id}", detail))
            Result.failure(t)
        }
    }

    fun updatePortraitAperture(fStop: Float) {
        activePortraitAperture = fStop.coerceIn(1.4f, 8.0f)
    }

    fun updatePortraitFocusDisplayNorm(nx: Float, ny: Float) {
        val clampedX = nx.coerceIn(0.08f, 0.92f)
        val clampedY = ny.coerceIn(0.08f, 0.92f)
        activeFocusDisplayNorm = clampedX to clampedY
        userManualFocusTimestampMs = SystemClock.elapsedRealtime()
        if (activeSessionOptions.cameraMode == OpticaCameraMode.BOKEH) {
            isPortraitObjectFocusArmed = true
            portraitBokehProcessor.resetTemporalForNewTap()
        }
    }

    fun updateZoomRatio(sensorZoomRatio: Float) {
        val node = activeNode
        if (node == null) {
            pendingOpenZoomRatio = sensorZoomRatio.coerceAtLeast(1.0f)
            return
        }
        val clamped = sensorZoomRatio.coerceIn(node.zoomRatioRange.first, node.zoomRatioRange.second)
        pendingOpenZoomRatio = clamped
        if (kotlin.math.abs(clamped - activeZoomRatio) < 0.005f) return
        activeZoomRatio = clamped
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateFlashMode(flashMode: OpticaFlashMode) {
        val node = activeNode ?: return
        activeFlashMode = if (node.hasFlash) flashMode else OpticaFlashMode.OFF
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateCameraModeSilently(mode: OpticaCameraMode) {
        if (activeSessionOptions.cameraMode == mode) return
        activeSessionOptions = activeSessionOptions.copy(cameraMode = mode)
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateExposureBiasEv(biasEv: Float) {
        val clamped = biasEv.coerceIn(-2.0f, 2.0f)
        if (kotlin.math.abs(clamped - activeExposureBiasEv) < 0.02f && clamped != 0f) return
        activeExposureBiasEv = clamped
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateSubjectTrackingEnabled(enabled: Boolean) {
        activeSubjectTrackingEnabled = enabled
        if (!enabled) {
            lastFaceDetectedMs = 0L
            lastBokehTrackEmitMs = 0L
            smoothedTrackedBox = null
            lastValidTrackedBoxMs = 0L
            activeTrackedSubjectCallback?.invoke(null)
        }
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateFaceDetectionEnabled(enabled: Boolean) {
        activeFaceDetectionEnabled = enabled
        if (!enabled) {
            lastHardwareMultiFaceMs = 0L
            lastMultiFaceEmitMs = 0L
            synchronized(multiFaceLock) {
                trackedMultiFaces = emptyList()
            }
            activeDetectedFacesCallback?.invoke(emptyList())
        }
        cameraHandler.post {
            applyLiveRepeatingSettingsLocked()
        }
    }

    fun updateMirrorSelfie(enabled: Boolean) {
        activeMirrorSelfie = enabled
    }

    fun updatePhotoEffect(effect: OpticaPhotoEffect) {
        activePhotoEffect = effect
    }

    fun updateWatermarkSettings(
        enabled: Boolean,
        style: OpticaWatermarkStyle,
        customText: String,
    ) {
        activeWatermarkEnabled = enabled
        activeWatermarkStyle = style
        activeWatermarkCustomText = customText
    }

    private fun emitStabilizedMultiFaces(rawFaces: List<SubjectBoxNorm>, nowMs: Long) {
        val holdWindowMs = 820L
        val nextBoxes = synchronized(multiFaceLock) {
            val usedPrev = BooleanArray(trackedMultiFaces.size)
            val updated = ArrayList<TrackedFaceEntry>(maxOf(rawFaces.size, trackedMultiFaces.size))

            for (incoming in rawFaces) {
                val icx = (incoming.left + incoming.right) * 0.5f
                val icy = (incoming.top + incoming.bottom) * 0.5f
                var bestIdx = -1
                var bestDist = 0.22f
                for (i in trackedMultiFaces.indices) {
                    if (usedPrev[i]) continue
                    val prev = trackedMultiFaces[i].box
                    val pcx = (prev.left + prev.right) * 0.5f
                    val pcy = (prev.top + prev.bottom) * 0.5f
                    val dx = icx - pcx
                    val dy = icy - pcy
                    val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestIdx = i
                    }
                }
                if (bestIdx >= 0) {
                    usedPrev[bestIdx] = true
                    val prev = trackedMultiFaces[bestIdx].box
                    val dl = kotlin.math.abs(incoming.left - prev.left)
                    val dt = kotlin.math.abs(incoming.top - prev.top)
                    val dr = kotlin.math.abs(incoming.right - prev.right)
                    val db = kotlin.math.abs(incoming.bottom - prev.bottom)
                    val maxDelta = maxOf(dl, dt, dr, db)
                    val smoothed = if (maxDelta < 0.008f) {
                        prev
                    } else {
                        val gain = when {
                            maxDelta > 0.14f -> 0.52f
                            maxDelta > 0.05f -> 0.36f
                            else -> 0.24f
                        }
                        SubjectBoxNorm(
                            left = prev.left + (incoming.left - prev.left) * gain,
                            top = prev.top + (incoming.top - prev.top) * gain,
                            right = prev.right + (incoming.right - prev.right) * gain,
                            bottom = prev.bottom + (incoming.bottom - prev.bottom) * gain,
                            isFace = true,
                        )
                    }
                    updated.add(TrackedFaceEntry(smoothed, nowMs))
                } else {
                    updated.add(TrackedFaceEntry(incoming, nowMs))
                }
            }

            // Retain recently seen faces across momentary HAL/ML drops so boxes never blink
            for (i in trackedMultiFaces.indices) {
                if (!usedPrev[i] && nowMs - trackedMultiFaces[i].lastSeenMs <= holdWindowMs) {
                    updated.add(trackedMultiFaces[i])
                }
            }

            trackedMultiFaces = updated
            updated.map { it.box }
        }
        activeDetectedFacesCallback?.invoke(nextBoxes)
    }

    /**
     * Applies per-sensor calibrated ISP mastering (when explicitly requested),
     * active film/optical effect, horizontal selfie mirror, and optional watermark,
     * recycling intermediate bitmaps cleanly.
     */
    private fun applyFinalPhotoFinishing(
        source: Bitmap,
        isFront: Boolean,
        lensId: String = if (isFront) "1" else "0",
        applyIspMastering: Boolean = false,
        watermarkMeta: WatermarkMetadata? = null,
        zoomRatio: Float = activeZoomRatio,
        isBokeh: Boolean = false,
        isPortrait: Boolean = false,
        isAiCam: Boolean = false,
        isSuperResZoomBurst: Boolean = false,
        subjectAlphaMask: FloatArray? = null,
        maskWidth: Int = 0,
        maskHeight: Int = 0,
        onSrStage: (String) -> Unit = {},
    ): Bitmap {
        var current = source
        val srEnhanced = try {
            superResEngine.enhanceCapture(
                source = current,
                zoomRatio = zoomRatio,
                isPortrait = isPortrait,
                isBokeh = isBokeh,
                isAiCam = isAiCam,
                isSuperResZoomBurst = isSuperResZoomBurst,
                subjectAlphaMask = subjectAlphaMask,
                maskWidth = maskWidth,
                maskHeight = maskHeight,
                onStage = onSrStage,
            )
        } catch (_: OutOfMemoryError) {
            current
        } catch (_: Throwable) {
            current
        }
        if (srEnhanced !== current) {
            current.recycle()
            current = srEnhanced
        }
        // Apply 3-band DSLR micro-texture + Google Pixel local contrast mastering on every capture from 1x onward
        // (masked strictly off blurred bokeh backgrounds so optical blur remains creamy & noise-free).
        val hdMastered = try {
            val isHighResNative = current.width.toLong() * current.height.toLong() > 28_000_000L
            HdMasteringEngine.applyMastering(
                source = current,
                subjectAlphaMask = subjectAlphaMask,
                maskWidth = maskWidth,
                maskHeight = maskHeight,
                protectBokehBackground = isBokeh,
                isPortrait = isPortrait,
                zoomRatio = zoomRatio,
                strength = if (isPortrait) 0.90f else 1.0f,
                allowKotlinFallback = !isHighResNative,
            )
        } catch (_: OutOfMemoryError) {
            current
        } catch (_: Throwable) {
            current
        }
        if (hdMastered !== current) {
            current.recycle()
            current = hdMastered
        }
        if (applyIspMastering) {
            val mastered = try {
                GcamPortraitPostProcessor.process(
                    source = current,
                    isFront = isFront,
                    applyVignette = false,
                    lensId = lensId,
                    sensorProfile = TucanaProfileManager.profileForLens(lensId),
                )
            } catch (_: OutOfMemoryError) {
                current
            } catch (_: Throwable) {
                current
            }
            if (mastered !== current) {
                current.recycle()
                current = mastered
            }
        }
        val effect = activePhotoEffect
        if (effect != OpticaPhotoEffect.ORIGINAL) {
            val graded = try {
                PhotoEffects.applyEffect(current, effect)
            } catch (_: OutOfMemoryError) {
                current
            } catch (_: Throwable) {
                current
            }
            if (graded !== current) {
                current.recycle()
                current = graded
            }
        }
        if (isFront && activeMirrorSelfie) {
            val mirrored = MediaStorageHelper.applyHorizontalMirror(current)
            if (mirrored !== current) {
                current.recycle()
                current = mirrored
            }
        }
        if (activeWatermarkEnabled) {
            val meta = watermarkMeta ?: WatermarkMetadata(
                focalLengthMm = activeNode?.focalLengthsMm?.firstOrNull(),
                aperture = activeNode?.apertures?.firstOrNull(),
                exposureTimeNs = activeExposureTimeNs,
                iso = activeIso,
            )
            val stamped = WatermarkProcessor.applyWatermark(
                source = current,
                style = activeWatermarkStyle,
                customText = activeWatermarkCustomText,
                metadata = meta,
            )
            if (stamped !== current) {
                current.recycle()
                current = stamped
            }
        }
        return current
    }

    private fun applyLiveRepeatingSettingsLocked() {
        val device = activeDevice ?: return
        val session = activeSession ?: return
        val node = activeNode ?: return
        val chars = activeCharacteristics ?: return
        val repeatingTargets = buildList {
            if (activeTeleProfile?.yuvOnlyPreview == true) {
                activeImageReader?.surface?.let { add(it) }
            } else {
                activePreviewSurface?.let { add(it) }
                if (!isRecordingVideo) {
                    activePortraitAnalysisReader?.surface?.let { add(it) }
                } else {
                    mediaRecorder?.surface?.let { add(it) }
                }
            }
        }
        if (repeatingTargets.isEmpty()) return

        runCatching {
            val template = when {
                isRecordingVideo || activeSessionOptions.cameraMode == OpticaCameraMode.VIDEO -> CameraDevice.TEMPLATE_RECORD
                activeTeleProfile != null -> activeTeleProfile!!.requestTemplate
                else -> CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = buildSafeRequest(
                device = device,
                template = template,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = repeatingTargets,
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = activeSessionOptions.cameraMode,
            )
            session.setRepeatingRequest(builder.build(), activeRepeatingCallback, cameraHandler)
        }
    }

    private data class SingleFrameGrab(
        val rawJpegBytes: ByteArray,
        val dngUri: android.net.Uri?,
        val nodeId: String,
        val nodeBadge: String,
        val isFront: Boolean,
        val decodeRotation: Int,
        val capturedSizeLabel: String,
        val capturedLongSide: Int,
        val focusDisplayNorm: Pair<Float, Float>,
        val focusDofGain: Float,
        val allowTapObject: Boolean,
        val requestedZoomRatio: Float,
        val appliedHalZoom: Float,
    )

    suspend fun captureStillPhoto(
        displayRotation: Int,
        cameraMode: OpticaCameraMode,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        outputFormat: OpticaOutputFormat,
        portraitApertureFStop: Float,
        hdrMode: OpticaHdrMode = OpticaHdrMode.OFF,
        onNightProgress: (Float) -> Unit = {},
        onPortraitStage: (String) -> Unit = {},
        onHdrStage: (String) -> Unit = {},
        onAiStage: (String) -> Unit = {},
        onSensorReleased: () -> Unit = {},
        onQuickThumbnail: (Bitmap?) -> Unit = {},
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> {
        var pendingSuperResGrab: SuperResZoomGrab? = null
        val grabResult = cameraMutex.withLock {
            val device = activeDevice
            val session = activeSession
            val reader = activeImageReader
            val rawReader = activeRawImageReader
            val node = activeNode
            val chars = activeCharacteristics

            if (device == null || session == null || node == null || chars == null) {
                return@withLock Result.failure<CapturedPhoto>(IllegalStateException("Aucune session caméra active")) to null
            }
            if (reader == null) {
                return@withLock Result.failure<CapturedPhoto>(IllegalStateException("Capture désactivée en mode Preview seul")) to null
            }

            // On tucana ID 5 (OV08A10, opMode=0xF004), the vendor CamX HAL ignores zoom crops
            // on YUV capture streams while echoing requested zoom values in TotalCaptureResult.
            // Capture a real 4-frame uncropped sensor burst and run GCam-style Super Res Zoom
            // (sub-pixel alignment + Sabre robust merge + Catmull-Rom + overshoot-clamped sharpen).
            if (activeTeleProfile != null &&
                activeZoomRatio > 1.04f &&
                cameraMode != OpticaCameraMode.VIDEO &&
                cameraMode != OpticaCameraMode.NIGHT &&
                outputFormat == OpticaOutputFormat.JPEG
            ) {
                val burstGrab = grabSuperResZoomBurstLocked(
                    device = device,
                    session = session,
                    reader = reader,
                    node = node,
                    chars = chars,
                    displayRotation = displayRotation,
                    cameraMode = cameraMode,
                    onHdrStage = onHdrStage,
                    onLog = onLog,
                )
                if (burstGrab != null) {
                    pendingSuperResGrab = burstGrab
                    return@withLock null to null
                }
            }

            if (cameraMode == OpticaCameraMode.AI_CAM) {
                val res = captureAiCamPhotoLocked(
                    device = device,
                    session = session,
                    reader = reader,
                    node = node,
                    chars = chars,
                    displayRotation = displayRotation,
                    aspectRatio = aspectRatio,
                    screenAspectPortrait = screenAspectPortrait,
                    onNightProgress = onNightProgress,
                    onAiStage = onAiStage,
                    onLog = onLog,
                )
                return@withLock res to null
            }

            if (cameraMode == OpticaCameraMode.NIGHT) {
                val res = captureNightBurstLocked(
                    device = device,
                    session = session,
                    reader = reader,
                    node = node,
                    chars = chars,
                    displayRotation = displayRotation,
                    aspectRatio = aspectRatio,
                    screenAspectPortrait = screenAspectPortrait,
                    onNightProgress = onNightProgress,
                    onLog = onLog,
                )
                return@withLock res to null
            }

            val capturedLongSideCheck = activeCaptureSize?.let { maxOf(it.width, it.height) } ?: 0
            if (cameraMode == OpticaCameraMode.PRO_108MP &&
                node.id == "0" &&
                capturedLongSideCheck < 10000 &&
                outputFormat == OpticaOutputFormat.JPEG &&
                OpticaNativeEngine.isMfsrLoaded
            ) {
                val res = capture108MpMfsrBurstLocked(
                    device = device,
                    session = session,
                    reader = reader,
                    node = node,
                    chars = chars,
                    displayRotation = displayRotation,
                    aspectRatio = aspectRatio,
                    screenAspectPortrait = screenAspectPortrait,
                    onLog = onLog,
                )
                return@withLock res to null
            }

            val wantsMultiFrameHdr = (hdrMode == OpticaHdrMode.HDR ||
                hdrMode == OpticaHdrMode.HDR_PLUS ||
                hdrMode == OpticaHdrMode.ENHANCED_HDR)
            if (wantsMultiFrameHdr &&
                (cameraMode == OpticaCameraMode.PHOTO || cameraMode == OpticaCameraMode.BOKEH || cameraMode == OpticaCameraMode.PORTRAIT) &&
                outputFormat == OpticaOutputFormat.JPEG &&
                activeTeleProfile?.yuvOnlyPreview != true &&
                activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION.name)
            ) {
                val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
                val bracketSteps = if (aeRange != null) {
                    HdrProcessor.computeBracketEvSteps(aeRange.lower, aeRange.upper, aeStep, hdrMode)
                } else {
                    emptyList()
                }
                if (bracketSteps.size >= 2) {
                    val res = captureHdrPlusBracketLocked(
                        device = device,
                        session = session,
                        reader = reader,
                        node = node,
                        chars = chars,
                        displayRotation = displayRotation,
                        cameraMode = cameraMode,
                        aspectRatio = aspectRatio,
                        screenAspectPortrait = screenAspectPortrait,
                        portraitApertureFStop = portraitApertureFStop,
                        bracketSteps = bracketSteps,
                        hdrMode = hdrMode,
                        onHdrStage = onHdrStage,
                        onPortraitStage = onPortraitStage,
                        onLog = onLog,
                    )
                    return@withLock res to null
                }
            }

            var portraitLockUsed = false
            if (cameraMode == OpticaCameraMode.BOKEH) {
                isPortraitCapturePaused = true
            }
            try {
                val jpegOrientation = computeJpegOrientation(chars, displayRotation)
                val wantsRaw = rawReader != null && outputFormat != OpticaOutputFormat.JPEG

                if (cameraMode == OpticaCameraMode.BOKEH || cameraMode == OpticaCameraMode.PORTRAIT) {
                    onPortraitStage("AF…")
                    portraitLockUsed = runAfLockPrecaptureLocked(device, session, node, chars, onLog)
                }

                // Run flash precapture if Flash ON or AUTO
                if (node.hasFlash &&
                    activeFlashMode != OpticaFlashMode.OFF &&
                    activeFlashMode != OpticaFlashMode.TORCH
                ) {
                    runAePrecaptureLocked(device, session, node, chars, onLog)
                }

                suspend fun runCaptureAttempt(
                    template: Int,
                    targets: List<Surface>,
                    timeoutMs: Long,
                ): Pair<ByteArray, TotalCaptureResult?> {
                    val attemptDeferred = CompletableDeferred<ByteArray>()
                    val totalResultDeferred = CompletableDeferred<TotalCaptureResult>()
                    pendingCaptureDeferred = attemptDeferred
                    pendingCaptureTotalResult = totalResultDeferred

                    val rawDeferred = if (wantsRaw && rawReader != null) {
                        CompletableDeferred<Image>().also { rd ->
                            rawReader.setOnImageAvailableListener({ r ->
                                val rawImg = r.acquireNextImage() ?: return@setOnImageAvailableListener
                                if (!rd.complete(rawImg)) {
                                    rawImg.close()
                                }
                            }, cameraHandler)
                        }
                    } else {
                        null
                    }

                    if (activeTeleProfile?.yuvOnlyPreview != true) {
                        attachLiveDeferredCaptureListener(reader, chars, generation.get())
                    }

                    val captureBuilder = buildSafeRequest(
                        device = device,
                        template = template,
                        node = node,
                        requestKeySet = activeSupportedRequestKeys,
                        chars = chars,
                        targets = targets,
                        tele5xProfile = activeTeleProfile,
                        zoomRatio = activeZoomRatio,
                        flashMode = activeFlashMode,
                        cameraMode = cameraMode,
                        isStillCapture = true,
                    )

                    if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                        captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    }
                    if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                        captureBuilder.set(CaptureRequest.JPEG_QUALITY, if (cameraMode == OpticaCameraMode.PRO_108MP) 97.toByte() else 95.toByte())
                    }

                    val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            totalResultDeferred.complete(result)
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure,
                        ) {
                            if (!attemptDeferred.isCompleted) {
                                attemptDeferred.completeExceptionally(
                                    IllegalStateException("HAL capture failed (reason=${failure.reason})"),
                                )
                            }
                        }
                    }

                    session.capture(captureBuilder.build(), captureCallback, cameraHandler)
                    val jpegBytes = withTimeout(timeoutMs) { attemptDeferred.await() }
                    val totalRes = withTimeoutOrNull(900L) { totalResultDeferred.await() }

                    if (rawDeferred != null && totalRes != null) {
                        val rawImg = withTimeoutOrNull(2200L) { rawDeferred.await() }
                        if (rawImg != null) {
                            try {
                                val dngUri = MediaStorageHelper.saveDngCapture(
                                    context = context,
                                    characteristics = chars,
                                    captureResult = totalRes,
                                    rawImage = rawImg,
                                    orientationDegrees = jpegOrientation,
                                    cameraId = node.id,
                                    badge = node.shortBadge,
                                ).getOrNull()
                                if (dngUri != null) {
                                    onLog(logEntry(node.id, LogLevel.SUCCESS, "Négatif RAW (.dng) sauvegardé"))
                                    pendingRawDeferred = null
                                    lastSavedDngUri = dngUri
                                }
                            } finally {
                                rawImg.close()
                            }
                        }
                    }
                    return jpegBytes to totalRes
                }

                lastSavedDngUri = null
                // On tucana ID 5 (tele5xProfile), use TEMPLATE_PREVIEW with preview+YUV reader
                // so the captured frame matches the exact live 5x optical stream & crop.
                val useTeleLiveMatchCapture = activeTeleProfile != null &&
                    activeTeleProfile?.yuvOnlyPreview != true &&
                    reader.imageFormat == ImageFormat.YUV_420_888
                val targetsPrimary = if (useTeleLiveMatchCapture) {
                    listOfNotNull(activePreviewSurface, reader.surface).distinct()
                } else {
                    buildList {
                        add(reader.surface)
                        if (wantsRaw && rawReader != null) add(rawReader.surface)
                    }
                }
                if (useTeleLiveMatchCapture) {
                    runCatching { reader.acquireLatestImage()?.close() }
                }

                val activeArrayForZoom = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val requestedZoomForGrab = activeZoomRatio
                val (rawJpegBytes, captureTotalResult) = try {
                    val primaryTimeout = if (reader.imageFormat == ImageFormat.YUV_420_888 && activeTeleProfile != null) {
                        2200L
                    } else {
                        5000L
                    }
                    runCaptureAttempt(
                        template = if (useTeleLiveMatchCapture) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_STILL_CAPTURE,
                        targets = targetsPrimary,
                        timeoutMs = primaryTimeout,
                    )
                } catch (primaryErr: Throwable) {
                    when {
                        wantsRaw && rawReader != null -> {
                            onLog(logEntry(node.id, LogLevel.WARN, "Capture RAW+JPEG échouée -> repli JPEG seul (${primaryErr.message})"))
                            runCaptureAttempt(
                                template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                                targets = listOf(reader.surface),
                                timeoutMs = 4200L,
                            )
                        }
                        reader.imageFormat == ImageFormat.YUV_420_888 && activeTeleProfile?.yuvOnlyPreview != true -> {
                            onLog(logEntry(node.id, LogLevel.WARN, "Capture fallback -> TEMPLATE_STILL_CAPTURE (${primaryErr.message})"))
                            val fallbackTargets = listOfNotNull(activePreviewSurface, reader.surface).distinct()
                            runCaptureAttempt(
                                template = if (useTeleLiveMatchCapture) CameraDevice.TEMPLATE_STILL_CAPTURE else CameraDevice.TEMPLATE_PREVIEW,
                                targets = fallbackTargets,
                                timeoutMs = 3200L,
                            )
                        }
                        else -> throw primaryErr
                    }
                } finally {
                    pendingCaptureDeferred = null
                    pendingCaptureTotalResult = null
                }

                val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
                val appliedHalZoom = extractAppliedHalZoom(
                    result = captureTotalResult,
                    activeArray = activeArrayForZoom,
                    fallbackZoom = if (activeTeleProfile != null) 1.0f else requestedZoomForGrab,
                    ignoreHalEcho = activeTeleProfile != null,
                )
                val grab = SingleFrameGrab(
                    rawJpegBytes = rawJpegBytes,
                    dngUri = lastSavedDngUri,
                    nodeId = node.id,
                    nodeBadge = node.shortBadge,
                    isFront = node.facing == CameraFacingKind.FRONT,
                    decodeRotation = if (isYuvOriented) 0 else jpegOrientation,
                    capturedSizeLabel = activeCaptureSize?.label ?: "${reader.width}×${reader.height}",
                    capturedLongSide = activeCaptureSize?.let { maxOf(it.width, it.height) } ?: 0,
                    focusDisplayNorm = activeFocusDisplayNorm,
                    focusDofGain = activeFocusDofGain,
                    allowTapObject = isPortraitObjectFocusArmed ||
                        (SystemClock.elapsedRealtime() - lastLiveBokehActiveMs <= 3500L),
                    requestedZoomRatio = requestedZoomForGrab,
                    appliedHalZoom = appliedHalZoom,
                )
                null to grab
            } catch (t: Throwable) {
                pendingCaptureDeferred = null
                pendingCaptureTotalResult = null
                onLog(logEntry(node.id, LogLevel.ERROR, "Échec capture: ${t.message}"))
                Result.failure<CapturedPhoto>(t) to null
            } finally {
                if (cameraMode == OpticaCameraMode.BOKEH || cameraMode == OpticaCameraMode.PORTRAIT) {
                    if (portraitLockUsed) {
                        releaseAfLockLocked(device, session, node, chars)
                    }
                    isPortraitCapturePaused = false
                }
            }
        }

        val superResGrab = pendingSuperResGrab
        if (superResGrab != null) {
            return finishSuperResZoomBurst(
                grab = superResGrab,
                cameraMode = cameraMode,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                portraitApertureFStop = portraitApertureFStop,
                hdrMode = hdrMode,
                onPortraitStage = onPortraitStage,
                onHdrStage = onHdrStage,
                onAiStage = onAiStage,
                onSensorReleased = onSensorReleased,
                onQuickThumbnail = onQuickThumbnail,
                onLog = onLog,
            )
        }

        val immediateResult = grabResult.first
        val grab = grabResult.second
            ?: return immediateResult ?: Result.failure(IllegalStateException("Capture interrompue"))

        // Camera2 sensor & mutex are now free — immediately release viewfinder / shutter like GCam!
        onSensorReleased()

        // Emit instant low-cost thumbnail right away so the bottom-left gallery button responds immediately
        val instantThumb = decodeThumbnailBitmap(grab.rawJpegBytes, grab.decodeRotation)
        if (instantThumb != null) {
            onQuickThumbnail(instantThumb)
        }

        val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
        val alreadyNative108Mp = cameraMode == OpticaCameraMode.PRO_108MP && grab.capturedLongSide >= 10000
        val isBokehMode = cameraMode == OpticaCameraMode.BOKEH
        val isOpticalPortrait = cameraMode == OpticaCameraMode.PORTRAIT
        val applyHdrSingle = (hdrMode == OpticaHdrMode.HDR ||
            hdrMode == OpticaHdrMode.HDR_PLUS ||
            hdrMode == OpticaHdrMode.ENHANCED_HDR) &&
            (cameraMode == OpticaCameraMode.PHOTO || isBokehMode || isOpticalPortrait)
        val needsMirrorFlip = grab.isFront && activeMirrorSelfie
        val needsPhotoEffect = activePhotoEffect != OpticaPhotoEffect.ORIGINAL
        val needsWatermark = activeWatermarkEnabled
        val needsDigitalZoomCrop = grab.requestedZoomRatio > 1.04f &&
            grab.appliedHalZoom < grab.requestedZoomRatio * 0.96f
        // Fast path: standard PHOTO with HDR OFF, no effect, no watermark, no mirror, no missing zoom crop, and native 4:3 skips 27MP re-encode!
        val needsBitmapPostProcess = isBokehMode ||
            isOpticalPortrait ||
            applyHdrSingle ||
            needsMirrorFlip ||
            needsPhotoEffect ||
            needsWatermark ||
            needsDigitalZoomCrop ||
            (cameraMode == OpticaCameraMode.PRO_108MP && !alreadyNative108Mp) ||
            (targetAspectFloat != null && !alreadyNative108Mp)

        val suffix = when {
            isBokehMode && applyHdrSingle -> "Bokeh_HDR"
            isBokehMode -> "Bokeh"
            isOpticalPortrait && applyHdrSingle -> "Portrait_HDR"
            isOpticalPortrait -> "Portrait"
            cameraMode == OpticaCameraMode.PRO_108MP -> "108MP"
            hdrMode == OpticaHdrMode.ENHANCED_HDR && applyHdrSingle -> "HDR_Enhanced"
            hdrMode == OpticaHdrMode.HDR_PLUS && applyHdrSingle -> "HDR+"
            applyHdrSingle -> "HDR"
            else -> null
        }

        return try {
            var finalBytes: ByteArray = grab.rawJpegBytes
            var finalSizeLabel: String = grab.capturedSizeLabel
            var thumbBitmap: Bitmap? = null

            if (needsBitmapPostProcess) {
                val processedPair = withTimeoutOrNull(26_000L) {
                    val decoded = try {
                        MediaStorageHelper.decodeOrientedBitmap(grab.rawJpegBytes, grab.decodeRotation)
                    } catch (_: OutOfMemoryError) {
                        null
                    }
                    if (decoded == null) return@withTimeoutOrNull null

                    val oriented = if (needsDigitalZoomCrop) {
                        applyDigitalZoomCropIfNeeded(
                            source = decoded,
                            requestedZoom = grab.requestedZoomRatio,
                            appliedHalZoom = grab.appliedHalZoom,
                        ).also { if (it !== decoded) decoded.recycle() }
                    } else {
                        decoded
                    }

                    var baseProcessed = try {
                        if (applyHdrSingle) {
                            HdrProcessor.applySingleFrameHdr(oriented).also {
                                if (it !== oriented) oriented.recycle()
                            }
                        } else {
                            oriented
                        }
                    } catch (_: Throwable) {
                        oriented
                    }

                    if (isBokehMode || isOpticalPortrait) {
                        if (targetAspectFloat != null) {
                            val croppedSharp = MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                                bitmap = baseProcessed,
                                targetAspectWidthOverHeight = targetAspectFloat,
                                upscaleTargetLongSide = null,
                            )
                            if (croppedSharp !== baseProcessed) {
                                baseProcessed.recycle()
                                baseProcessed = croppedSharp
                            }
                        }
                        val portraitLong = maxOf(baseProcessed.width, baseProcessed.height)
                        val runtime = Runtime.getRuntime()
                        val freeHeapBytes = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
                        // Keep crisp 12-16MP (<= 4096px) on Adreno 618 so EGL PBuffer + direct buffers never OOM
                        val maxPortraitLong = if (isBokehMode && freeHeapBytes >= 240L * 1024L * 1024L) 4096 else 3264
                        if (portraitLong > maxPortraitLong) {
                            val s = maxPortraitLong.toFloat() / portraitLong.toFloat()
                            val capped = Bitmap.createScaledBitmap(
                                baseProcessed,
                                (baseProcessed.width * s).roundToInt().coerceAtLeast(1),
                                (baseProcessed.height * s).roundToInt().coerceAtLeast(1),
                                true,
                            )
                            if (capped !== baseProcessed) {
                                baseProcessed.recycle()
                                baseProcessed = capped
                            }
                        }
                    }

                    var bokehAlphaMap: FloatArray? = null
                    var bokehMaskW = 0
                    var bokehMaskH = 0
                    var processed = try {
                        when {
                            isBokehMode -> {
                                // Pro-grade GCam tonal/detail mastering BEFORE optical bokeh
                                // (without double vignette; StillBokehGLRenderer applies optical vignette)
                                val mastered = GcamPortraitPostProcessor.process(
                                    source = baseProcessed,
                                    isFront = grab.isFront,
                                    applyVignette = false,
                                    lensId = grab.nodeId,
                                    sensorProfile = TucanaProfileManager.profileForLens(grab.nodeId),
                                )
                                if (mastered !== baseProcessed) {
                                    baseProcessed.recycle()
                                    baseProcessed = mastered
                                }
                                val (fx, fy) = grab.focusDisplayNorm
                                val res = portraitBokehProcessor.processStillPortraitWithData(
                                    fullResBitmap = baseProcessed,
                                    apertureFStop = portraitApertureFStop,
                                    focusNormX = fx,
                                    focusNormY = fy,
                                    focusDistanceGain = grab.focusDofGain,
                                    lensId = grab.nodeId,
                                    allowTapObject = grab.allowTapObject,
                                    onStage = onPortraitStage,
                                )
                                if (res.renderedBitmap !== baseProcessed) baseProcessed.recycle()
                                if (res.engineLabel != "StandbySharp" && res.engineLabel != "Fallback") {
                                    bokehAlphaMap = res.alphaMap
                                    bokehMaskW = res.maskWidth
                                    bokehMaskH = res.maskHeight
                                }
                                if (res.engineLabel == "StandbySharp" || res.engineLabel == "Fallback") {
                                    onLog(logEntry(grab.nodeId, LogLevel.WARN, "Bokeh engine=${res.engineLabel} (sujet non confirmé)"))
                                } else {
                                    onLog(logEntry(grab.nodeId, LogLevel.INFO, "Bokeh rendu via ${res.engineLabel}"))
                                }
                                res.renderedBitmap
                            }
                            isOpticalPortrait -> {
                                val gcamRes = GcamPortraitPostProcessor.process(
                                    source = baseProcessed,
                                    isFront = grab.isFront,
                                    lensId = grab.nodeId,
                                    sensorProfile = TucanaProfileManager.profileForLens(grab.nodeId),
                                )
                                if (gcamRes !== baseProcessed) baseProcessed.recycle()
                                gcamRes
                            }
                            else -> baseProcessed
                        }
                    } catch (err: Throwable) {
                        onLog(logEntry(grab.nodeId, LogLevel.WARN, "Fallback traitement (${err.javaClass.simpleName}): ${err.message}"))
                        baseProcessed
                    }

                    val upscale108Target = if (cameraMode == OpticaCameraMode.PRO_108MP && grab.nodeId == "0") {
                        9024
                    } else {
                        null
                    }
                    val ratioProcessed = if (isBokehMode || isOpticalPortrait) {
                        processed
                    } else {
                        MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                            bitmap = processed,
                            targetAspectWidthOverHeight = targetAspectFloat,
                            upscaleTargetLongSide = upscale108Target,
                        ).also {
                            if (it !== processed) processed.recycle()
                        }
                    }
                    processed = applyFinalPhotoFinishing(
                        source = ratioProcessed,
                        isFront = grab.isFront,
                        lensId = grab.nodeId,
                        applyIspMastering = !isBokehMode && !isOpticalPortrait && !alreadyNative108Mp && !applyHdrSingle,
                        zoomRatio = grab.requestedZoomRatio,
                        isBokeh = isBokehMode,
                        isPortrait = isOpticalPortrait,
                        isAiCam = cameraMode == OpticaCameraMode.AI_CAM,
                        subjectAlphaMask = bokehAlphaMap,
                        maskWidth = bokehMaskW,
                        maskHeight = bokehMaskH,
                        onSrStage = onPortraitStage,
                    )
                    val sizeLbl = "${processed.width}×${processed.height}"
                    val jpegQuality = if (isBokehMode || isOpticalPortrait || applyHdrSingle) 95 else 94
                    val thumb = createScaledThumbnail(processed)
                    val jpegOut = MediaStorageHelper.compressBitmapToJpeg(processed, quality = jpegQuality)
                    processed.recycle()
                    Triple(jpegOut, sizeLbl, thumb)
                }

                if (processedPair != null) {
                    finalBytes = processedPair.first
                    finalSizeLabel = processedPair.second
                    thumbBitmap = processedPair.third
                } else {
                    onLog(logEntry(grab.nodeId, LogLevel.WARN, "Traitement lent -> sauvegarde JPEG brut immédiate"))
                    thumbBitmap = decodeThumbnailBitmap(finalBytes, grab.decodeRotation)
                }
            } else {
                thumbBitmap = decodeThumbnailBitmap(finalBytes, grab.decodeRotation)
            }

            val savedUri = if (outputFormat == OpticaOutputFormat.RAW_DNG && grab.dngUri != null) {
                grab.dngUri
            } else {
                MediaStorageHelper.saveJpegCapture(
                    context = context,
                    jpegBytes = finalBytes,
                    cameraId = grab.nodeId,
                    badge = grab.nodeBadge,
                    suffix = suffix,
                ).getOrThrow()
            }

            onLog(
                logEntry(
                    grab.nodeId,
                    LogLevel.SUCCESS,
                    "${cameraMode.label} enregistré ($finalSizeLabel, ${finalBytes.size / 1024} Ko)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = savedUri,
                    cameraId = grab.nodeId,
                    resolutionLabel = finalSizeLabel,
                    byteSize = finalBytes.size,
                    thumbnail = thumbBitmap,
                    extraRawUri = grab.dngUri,
                    isPortraitEditable = false,
                ),
            )
        } catch (t: Throwable) {
            // Last-chance guaranteed raw JPEG save inside NonCancellable so no captured photo is ever silently lost
            val fallbackUri = withContext(NonCancellable) {
                runCatching {
                    MediaStorageHelper.saveJpegCapture(
                        context = context,
                        jpegBytes = grab.rawJpegBytes,
                        cameraId = grab.nodeId,
                        badge = grab.nodeBadge,
                        suffix = suffix,
                    ).getOrNull()
                }.getOrNull()
            }
            if (fallbackUri != null) {
                onLog(logEntry(grab.nodeId, LogLevel.WARN, "Sauvegarde de secours effectuée: ${t.message}"))
                Result.success(
                    CapturedPhoto(
                        uri = fallbackUri,
                        cameraId = grab.nodeId,
                        resolutionLabel = grab.capturedSizeLabel,
                        byteSize = grab.rawJpegBytes.size,
                        thumbnail = decodeThumbnailBitmap(grab.rawJpegBytes, grab.decodeRotation),
                        extraRawUri = grab.dngUri,
                        isPortraitEditable = false,
                    ),
                )
            } else {
                onLog(logEntry(grab.nodeId, LogLevel.ERROR, "Échec sauvegarde: ${t.message}"))
                Result.failure(t)
            }
        }
    }

    @Volatile
    private var lastSavedDngUri: android.net.Uri? = null

    private suspend fun captureAiCamPhotoLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        onNightProgress: (Float) -> Unit,
        onAiStage: (String) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> {
        val det = activeAiDetection
        val strategy = det.strategy
        onLog(
            logEntry(
                node.id,
                LogLevel.INFO,
                "AI Cam: [${det.badgeLabel}] -> stratégie=${strategy.name}",
            ),
        )

        val supportsAeBracket = activeTeleProfile?.yuvOnlyPreview != true &&
            activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION.name)
        val bracketSteps = if (supportsAeBracket) {
            val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
            if (aeRange != null) HdrProcessor.computeBracketEvSteps(aeRange.lower, aeRange.upper, aeStep) else emptyList()
        } else {
            emptyList()
        }

        if (strategy == AiCamStrategy.NIGHT_STACK) {
            onAiStage("IA · ${det.badgeLabel} (pose longue)")
            return captureNightBurstLocked(
                device = device,
                session = session,
                reader = reader,
                node = node,
                chars = chars,
                displayRotation = displayRotation,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                onNightProgress = { p ->
                    onNightProgress(p)
                    onAiStage("IA · ${det.badgeLabel} ${(p * 100).roundToInt()}%")
                },
                onLog = onLog,
                suffixOverride = "AI_Nuit",
            )
        }

        if (strategy == AiCamStrategy.PORTRAIT_NIGHT_STACK) {
            onAiStage("IA · ${det.badgeLabel} (multi-trames)")
            return captureNightBurstLocked(
                device = device,
                session = session,
                reader = reader,
                node = node,
                chars = chars,
                displayRotation = displayRotation,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                onNightProgress = { p ->
                    onNightProgress(p)
                    onAiStage("IA · ${det.badgeLabel} ${(p * 100).roundToInt()}%")
                },
                onLog = onLog,
                suffixOverride = "AI_Portrait_Nuit",
                applyPortraitBokeh = true,
                portraitApertureFStop = 2.4f,
            )
        }

        val canUseUltraMax108Mp = activeTeleProfile == null &&
            node.id == "0" &&
            activeSessionOptions.photoResolution == OpticaPhotoResolution.MAX &&
            reader.imageFormat == ImageFormat.JPEG
        val isMfsrSceneEligible = strategy == AiCamStrategy.BALANCED_HDR ||
            strategy == AiCamStrategy.HDR_PLUS_SCENE ||
            strategy == AiCamStrategy.SUNSET_FILMIC ||
            strategy == AiCamStrategy.DOCUMENT_CRISP

        if (canUseUltraMax108Mp && isMfsrSceneEligible) {
            return captureAiCamMfsrBurstLocked(
                device = device,
                session = session,
                reader = reader,
                node = node,
                chars = chars,
                displayRotation = displayRotation,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                det = det,
                targetLongSide = 12032,
                onAiStage = onAiStage,
                onLog = onLog,
            )
        }

        if ((strategy == AiCamStrategy.HDR_PLUS_SCENE ||
                strategy == AiCamStrategy.SUNSET_FILMIC ||
                strategy == AiCamStrategy.PORTRAIT_PRO) &&
            bracketSteps.size >= 2
        ) {
            val isPortrait = strategy == AiCamStrategy.PORTRAIT_PRO
            val stagePrefix = "IA · ${det.badgeLabel}"
            onAiStage("$stagePrefix (HDR+)")
            return captureHdrPlusBracketLocked(
                device = device,
                session = session,
                reader = reader,
                node = node,
                chars = chars,
                displayRotation = displayRotation,
                cameraMode = if (isPortrait) OpticaCameraMode.BOKEH else OpticaCameraMode.PHOTO,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                portraitApertureFStop = if (isPortrait) 2.2f else 2.8f,
                bracketSteps = bracketSteps,
                onHdrStage = { s -> onAiStage("$stagePrefix · $s") },
                onPortraitStage = { s -> onAiStage("$stagePrefix · $s") },
                onLog = onLog,
                suffixOverride = if (isPortrait) "AI_Portrait" else "AI_${det.scene.label.replace(' ', '_')}",
                aiSceneOrdinal = if (!isPortrait) det.scene.ordinal else null,
            )
        }

        // Fast multi-frame clean MFSR at native lens resolution for non-108MP DOCUMENT/BALANCED shots
        if (activeTeleProfile == null &&
            reader.imageFormat == ImageFormat.JPEG &&
            (strategy == AiCamStrategy.DOCUMENT_CRISP || strategy == AiCamStrategy.BALANCED_HDR)
        ) {
            val nativeLong = activeCaptureSize?.let { maxOf(it.width, it.height) } ?: 4032
            return captureAiCamMfsrBurstLocked(
                device = device,
                session = session,
                reader = reader,
                node = node,
                chars = chars,
                displayRotation = displayRotation,
                aspectRatio = aspectRatio,
                screenAspectPortrait = screenAspectPortrait,
                det = det,
                targetLongSide = nativeLong,
                onAiStage = onAiStage,
                onLog = onLog,
            )
        }

        // Fast shutter + AI Geodesic Bokeh / HDR pipeline (PORTRAIT_PRO fallback / FOOD_BOKEH / MACRO_PRO / tele)
        return try {
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
            val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
            val decodeRot = if (isYuvOriented) 0 else jpegOrientation

            onAiStage("IA · ${det.badgeLabel}…")
            val frameDeferred = CompletableDeferred<ByteArray>()
            pendingCaptureDeferred = frameDeferred

            if (activeTeleProfile?.yuvOnlyPreview != true) {
                attachLiveDeferredCaptureListener(reader, chars, generation.get())
            }

            val builder = buildSafeRequest(
                device = device,
                template = if (activeTeleProfile != null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_STILL_CAPTURE,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = if (activeTeleProfile != null) {
                    listOfNotNull(activePreviewSurface, reader.surface).distinct()
                } else {
                    listOf(reader.surface)
                },
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = OpticaFlashMode.OFF,
                cameraMode = OpticaCameraMode.AI_CAM,
                isStillCapture = true,
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            }
            if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                builder.set(CaptureRequest.JPEG_QUALITY, 96.toByte())
            }

            val activeArrayForZoom = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val requestedZoom = activeZoomRatio
            val aiResultRef = java.util.concurrent.atomic.AtomicReference<TotalCaptureResult?>(null)
            val aiCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    aiResultRef.set(result)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure,
                ) {
                    if (!frameDeferred.isCompleted) {
                        frameDeferred.completeExceptionally(
                            IllegalStateException("AI HAL capture failed (reason=${failure.reason})"),
                        )
                    }
                }
            }
            val rawBytes = try {
                session.capture(builder.build(), aiCaptureCallback, cameraHandler)
                withTimeout(4500L) { frameDeferred.await() }
            } finally {
                pendingCaptureDeferred = null
            }
            val aiAppliedZoom = extractAppliedHalZoom(
                result = aiResultRef.get(),
                activeArray = activeArrayForZoom,
                fallbackZoom = if (activeTeleProfile != null) 1.0f else requestedZoom,
            )

            val decodedOriented = MediaStorageHelper.decodeOrientedBitmap(rawBytes, decodeRot)
                ?: error("Décodage bitmap AI Cam impossible")
            val oriented = applyDigitalZoomCropIfNeeded(
                source = decodedOriented,
                requestedZoom = requestedZoom,
                appliedHalZoom = aiAppliedZoom,
            ).also { if (it !== decodedOriented) decodedOriented.recycle() }

            onAiStage("IA · Rendu optique ${det.badgeLabel}…")
            val hdrBmp = HdrProcessor.applySingleFrameHdr(oriented).also {
                if (it !== oriented) oriented.recycle()
            }

            val (fx, fy) = activeFocusDisplayNorm
            var aiAlphaMap: FloatArray? = null
            var aiMaskW = 0
            var aiMaskH = 0
            var processed = when (strategy) {
                AiCamStrategy.PORTRAIT_PRO -> {
                    val pRes = portraitBokehProcessor.processStillPortraitWithData(
                        fullResBitmap = hdrBmp,
                        apertureFStop = 2.2f,
                        focusNormX = fx,
                        focusNormY = fy,
                        focusDistanceGain = activeFocusDofGain,
                        lensId = node.id,
                        depthPolicyOverride = DepthScenePolicy.AI_CAM_PORTRAIT,
                        onStage = { s -> onAiStage("IA · $s") },
                    )
                    if (pRes.engineLabel != "StandbySharp" && pRes.engineLabel != "Fallback") {
                        aiAlphaMap = pRes.alphaMap
                        aiMaskW = pRes.maskWidth
                        aiMaskH = pRes.maskHeight
                    }
                    pRes.renderedBitmap.also { if (it !== hdrBmp) hdrBmp.recycle() }
                }
                AiCamStrategy.FOOD_BOKEH -> {
                    portraitBokehProcessor.processSubjectStillBokeh(
                        fullResBitmap = hdrBmp,
                        apertureFStop = 2.6f,
                        focusNormX = fx,
                        focusNormY = fy,
                        focusDistanceGain = activeFocusDofGain,
                        depthPolicy = DepthScenePolicy.AI_CAM_FOOD,
                        onStage = { s -> onAiStage("IA · $s") },
                    ).also { if (it !== hdrBmp) hdrBmp.recycle() }
                }
                AiCamStrategy.MACRO_PRO -> {
                    portraitBokehProcessor.processSubjectStillBokeh(
                        fullResBitmap = hdrBmp,
                        apertureFStop = 2.8f,
                        focusNormX = fx,
                        focusNormY = fy,
                        focusDistanceGain = activeFocusDofGain,
                        depthPolicy = DepthScenePolicy.AI_CAM_MACRO,
                        onStage = { s -> onAiStage("IA · $s") },
                    ).also { if (it !== hdrBmp) hdrBmp.recycle() }
                }
                else -> {
                    val nativeGraded = OpticaNativeEngine.applyAiSceneGrading(hdrBmp, det.scene.ordinal)
                    AiCamPostProcessor.applySmartScenePolish(
                        bitmap = hdrBmp,
                        sceneOrdinal = det.scene.ordinal,
                        nativeAlreadyApplied = nativeGraded,
                    )
                }
            }

            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            val finalBmp = MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                bitmap = processed,
                targetAspectWidthOverHeight = targetAspectFloat,
                upscaleTargetLongSide = null,
            )
            if (finalBmp !== processed) {
                processed.recycle()
                processed = finalBmp
            }

            processed = applyFinalPhotoFinishing(
                source = processed,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = false,
                zoomRatio = requestedZoom,
                isBokeh = strategy == AiCamStrategy.PORTRAIT_PRO ||
                    strategy == AiCamStrategy.FOOD_BOKEH ||
                    strategy == AiCamStrategy.MACRO_PRO,
                isPortrait = strategy == AiCamStrategy.PORTRAIT_PRO,
                isAiCam = true,
                subjectAlphaMask = aiAlphaMap,
                maskWidth = aiMaskW,
                maskHeight = aiMaskH,
                onSrStage = onAiStage,
            )
            val finalBytes = MediaStorageHelper.compressBitmapToJpeg(processed, quality = 97)
            val thumb = createScaledThumbnail(processed)
            val sizeLabel = "${processed.width}×${processed.height}"
            processed.recycle()

            val suffix = if (det.scene != AiCamScene.STANDARD) {
                "AI_${det.scene.label.replace(' ', '_')}"
            } else {
                "AI_Pro"
            }
            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = finalBytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = suffix,
            ).getOrThrow()

            onLog(logEntry(node.id, LogLevel.SUCCESS, "AI Cam [${det.badgeLabel}] enregistré ($sizeLabel, ${finalBytes.size / 1024} Ko)"))
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = sizeLabel,
                    byteSize = finalBytes.size,
                    thumbnail = thumb,
                ),
            )
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec capture AI Cam: ${t.message}"))
            Result.failure(t)
        }
    }

    private suspend fun captureAiCamMfsrBurstLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        det: AiCamDetectionState,
        targetLongSide: Int,
        onAiStage: (String) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> {
        return try {
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
            val is108 = targetLongSide >= 10000
            val frameCount = 2
            val burstBytes = mutableListOf<ByteArray>()
            var lastMfsrAppliedZoom = activeZoomRatio

            for (i in 0 until frameCount) {
                onAiStage("IA · ${det.badgeLabel} (${i + 1}/$frameCount)")
                val frameDeferred = CompletableDeferred<ByteArray>()
                pendingCaptureDeferred = frameDeferred
                attachLiveDeferredCaptureListener(reader, chars, generation.get())

                val builder = buildSafeRequest(
                    device = device,
                    template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = listOf(reader.surface),
                    tele5xProfile = null,
                    zoomRatio = activeZoomRatio,
                    flashMode = activeFlashMode,
                    cameraMode = OpticaCameraMode.AI_CAM,
                    isStillCapture = true,
                )
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                    captureBuilderSetOrientation(builder, jpegOrientation)
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                    builder.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                }
                val mfsrArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val mfsrReqZoom = activeZoomRatio
                val mfsrResultRef = java.util.concurrent.atomic.AtomicReference<TotalCaptureResult?>(null)
                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            mfsrResultRef.set(result)
                        }
                    },
                    cameraHandler,
                )
                val bytes = withTimeoutOrNull(3500L) { frameDeferred.await() }
                pendingCaptureDeferred = null
                if (bytes != null) burstBytes.add(bytes)
                lastMfsrAppliedZoom = extractAppliedHalZoom(
                    result = mfsrResultRef.get(),
                    activeArray = mfsrArray,
                    fallbackZoom = mfsrReqZoom,
                )
            }

            if (burstBytes.isEmpty()) error("Aucune trame AI Cam MFSR capturée")

            onAiStage(
                if (is108) "IA · Super-Résolution 108 MP…" else "IA · Fusion optique ${det.badgeLabel}…",
            )
            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            val rawReconstructed = MediaStorageHelper.reconstruct108MpFromBurst(
                burstJpegs = burstBytes,
                rotationDegrees = jpegOrientation,
                targetAspectWidthOverHeight = targetAspectFloat,
                targetLongSide = targetLongSide,
                sceneProfile = det.scene.ordinal,
            ) ?: error("Échec reconstruction AI Cam")
            val reconstructed = applyDigitalZoomCropIfNeeded(
                source = rawReconstructed,
                requestedZoom = activeZoomRatio,
                appliedHalZoom = lastMfsrAppliedZoom,
            ).also { if (it !== rawReconstructed) rawReconstructed.recycle() }

            val finishedAi = applyFinalPhotoFinishing(
                source = reconstructed,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = maxOf(reconstructed.width, reconstructed.height) <= 6000,
                zoomRatio = activeZoomRatio,
                isAiCam = true,
                onSrStage = onAiStage,
            )
            val finalSizeLabel = "${finishedAi.width}×${finishedAi.height}"
            val finalBytes = MediaStorageHelper.compressBitmapToJpeg(finishedAi, quality = 97)
            val thumbBitmap = createScaledThumbnail(finishedAi)
            finishedAi.recycle()

            val sceneSlug = if (det.scene != AiCamScene.STANDARD) {
                det.scene.label.replace(' ', '_')
            } else {
                "Pro"
            }
            val suffix = if (is108) "AI_108MP_$sceneSlug" else "AI_$sceneSlug"
            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = finalBytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = suffix,
            ).getOrThrow()

            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "AI Cam [${det.badgeLabel}] MFSR (${burstBytes.size} trames, $finalSizeLabel, ${finalBytes.size / 1024} Ko)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = finalSizeLabel,
                    byteSize = finalBytes.size,
                    thumbnail = thumbBitmap,
                ),
            )
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec AI Cam MFSR: ${t.message}"))
            Result.failure(t)
        }
    }

    private suspend fun captureHdrPlusBracketLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        cameraMode: OpticaCameraMode,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        portraitApertureFStop: Float,
        bracketSteps: List<Pair<Int, Float>>,
        hdrMode: OpticaHdrMode = OpticaHdrMode.HDR_PLUS,
        onHdrStage: (String) -> Unit,
        onPortraitStage: (String) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
        suffixOverride: String? = null,
        aiSceneOrdinal: Int? = null,
    ): Result<CapturedPhoto> {
        var portraitLockUsed = false
        val isBokehMode = cameraMode == OpticaCameraMode.BOKEH
        val isOpticalPortrait = cameraMode == OpticaCameraMode.PORTRAIT
        if (isBokehMode) {
            isPortraitCapturePaused = true
        }
        return try {
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
            val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
            val decodeRot = if (isYuvOriented) 0 else jpegOrientation

            if (isBokehMode || isOpticalPortrait) {
                onPortraitStage("Verrouillage Dual Pixel AF…")
                portraitLockUsed = runAfLockPrecaptureLocked(device, session, node, chars, onLog)
            }

            if (node.hasFlash &&
                activeFlashMode != OpticaFlashMode.OFF &&
                activeFlashMode != OpticaFlashMode.TORCH
            ) {
                runAePrecaptureLocked(device, session, node, chars, onLog)
            }

            val hdrLabel = when (hdrMode) {
                OpticaHdrMode.ENHANCED_HDR -> "HDR Enhanced"
                OpticaHdrMode.HDR_PLUS -> "HDR+"
                else -> "HDR"
            }
            onHdrStage("Capture $hdrLabel (${bracketSteps.size} vues)…")
            val requestedZoom = activeZoomRatio
            val activeArrayForZoom = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            var minAppliedHalZoom = Float.MAX_VALUE
            val capturedBytes = mutableListOf<Pair<ByteArray, Float>>()
            for ((stepInt, evFloat) in bracketSteps) {
                val frameDeferred = CompletableDeferred<ByteArray>()
                val hdrResultRef = java.util.concurrent.atomic.AtomicReference<TotalCaptureResult?>(null)
                pendingCaptureDeferred = frameDeferred

                attachLiveDeferredCaptureListener(reader, chars, generation.get())

                val builder = buildSafeRequest(
                    device = device,
                    template = if (activeTeleProfile != null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_STILL_CAPTURE,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = if (activeTeleProfile != null) {
                        listOfNotNull(activePreviewSurface, reader.surface).distinct()
                    } else {
                        listOf(reader.surface)
                    },
                    tele5xProfile = activeTeleProfile,
                    zoomRatio = requestedZoom,
                    flashMode = if (stepInt == 0) activeFlashMode else OpticaFlashMode.OFF,
                    cameraMode = cameraMode,
                    isStillCapture = true,
                )
                if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION.name)) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, stepInt)
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                    builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                    builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                }

                val hdrCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        hdrResultRef.set(result)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        if (!frameDeferred.isCompleted) {
                            frameDeferred.completeExceptionally(
                                IllegalStateException("HDR+ HAL capture failed (reason=${failure.reason})"),
                            )
                        }
                    }
                }
                val bytes = try {
                    session.capture(builder.build(), hdrCaptureCallback, cameraHandler)
                    withTimeoutOrNull(2400L) { frameDeferred.await() }
                } catch (_: Throwable) {
                    null
                } finally {
                    pendingCaptureDeferred = null
                }
                if (bytes != null) {
                    val frameZoom = extractAppliedHalZoom(
                        result = hdrResultRef.get(),
                        activeArray = activeArrayForZoom,
                        fallbackZoom = if (activeTeleProfile != null) 1.0f else requestedZoom,
                        ignoreHalEcho = activeTeleProfile != null,
                    )
                    if (frameZoom < minAppliedHalZoom) minAppliedHalZoom = frameZoom
                    capturedBytes.add(bytes to evFloat)
                }
            }

            if (capturedBytes.isEmpty()) {
                error("Aucune trame HDR+ capturée")
            }
            val appliedHdrZoom = if (minAppliedHalZoom == Float.MAX_VALUE) 1.0f else minAppliedHalZoom
            val fallbackBaseBytes = capturedBytes.first().first
            val fallbackSuffix = suffixOverride ?: when {
                isBokehMode -> "Bokeh_HDR+"
                isOpticalPortrait -> "Portrait_HDR+"
                hdrMode == OpticaHdrMode.ENHANCED_HDR -> "HDR_Enhanced"
                hdrMode == OpticaHdrMode.HDR_PLUS -> "HDR+"
                else -> "HDR"
            }

            // Sensor bracket is complete — immediately unpause live Bokeh & release AF lock
            if (isBokehMode || isOpticalPortrait) {
                if (portraitLockUsed) {
                    releaseAfLockLocked(device, session, node, chars)
                    portraitLockUsed = false
                }
                isPortraitCapturePaused = false
            }

            return withContext(NonCancellable) {
                try {
            onHdrStage("Fusion $hdrLabel…")
            val decodedFrames = mutableListOf<Pair<Bitmap, Float>>()
            val maxHdrSide = 4096
            for ((bytes, ev) in capturedBytes) {
                val bmp = MediaStorageHelper.decodeOrientedBitmap(bytes, decodeRot) ?: continue
                val curMax = maxOf(bmp.width, bmp.height)
                val workBmp = if (curMax > maxHdrSide) {
                    val s = maxHdrSide.toFloat() / curMax.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * s).roundToInt().coerceAtLeast(1),
                        (bmp.height * s).roundToInt().coerceAtLeast(1),
                        true,
                    )
                    bmp.recycle()
                    scaled
                } else {
                    bmp
                }
                decodedFrames.add(workBmp to ev)
            }

            var hdrBitmap = HdrProcessor.mergeHdrPlusFrames(decodedFrames, hdrMode = hdrMode)
                ?: error("Échec fusion $hdrLabel")
            decodedFrames.forEach { (bmp, _) ->
                if (bmp !== hdrBitmap) bmp.recycle()
            }

            if (requestedZoom > 1.04f && appliedHdrZoom < requestedZoom * 0.96f) {
                val zoomedHdr = applyDigitalZoomCropIfNeeded(
                    source = hdrBitmap,
                    requestedZoom = requestedZoom,
                    appliedHalZoom = appliedHdrZoom,
                )
                if (zoomedHdr !== hdrBitmap) {
                    hdrBitmap.recycle()
                    hdrBitmap = zoomedHdr
                }
            }

            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            if ((isBokehMode || isOpticalPortrait) && targetAspectFloat != null) {
                val croppedSharp = MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                    bitmap = hdrBitmap,
                    targetAspectWidthOverHeight = targetAspectFloat,
                    upscaleTargetLongSide = null,
                )
                if (croppedSharp !== hdrBitmap) {
                    hdrBitmap.recycle()
                    hdrBitmap = croppedSharp
                }
            }

            var hdrBokehAlpha: FloatArray? = null
            var hdrBokehW = 0
            var hdrBokehH = 0
            when {
                isBokehMode -> {
                    val (fx, fy) = activeFocusDisplayNorm
                    val pRes = portraitBokehProcessor.processStillPortraitWithData(
                        fullResBitmap = hdrBitmap,
                        apertureFStop = portraitApertureFStop,
                        focusNormX = fx,
                        focusNormY = fy,
                        focusDistanceGain = activeFocusDofGain,
                        lensId = node.id,
                        allowTapObject = isPortraitObjectFocusArmed ||
                            (SystemClock.elapsedRealtime() - lastLiveBokehActiveMs <= 3500L),
                        onStage = onPortraitStage,
                    )
                    if (pRes.engineLabel != "StandbySharp" && pRes.engineLabel != "Fallback") {
                        hdrBokehAlpha = pRes.alphaMap
                        hdrBokehW = pRes.maskWidth
                        hdrBokehH = pRes.maskHeight
                    }
                    if (pRes.renderedBitmap !== hdrBitmap) {
                        hdrBitmap.recycle()
                        hdrBitmap = pRes.renderedBitmap
                    }
                }
                isOpticalPortrait -> {
                    onPortraitStage("Traitement GCam Portrait…")
                    val gcamBmp = GcamPortraitPostProcessor.process(
                        source = hdrBitmap,
                        isFront = node.facing == CameraFacingKind.FRONT,
                        lensId = node.id,
                        sensorProfile = TucanaProfileManager.profileForLens(node.id),
                    )
                    if (gcamBmp !== hdrBitmap) {
                        hdrBitmap.recycle()
                        hdrBitmap = gcamBmp
                    }
                }
                aiSceneOrdinal != null -> {
                    val nativeGraded = OpticaNativeEngine.applyAiSceneGrading(hdrBitmap, aiSceneOrdinal)
                    AiCamPostProcessor.applySmartScenePolish(
                        bitmap = hdrBitmap,
                        sceneOrdinal = aiSceneOrdinal,
                        nativeAlreadyApplied = nativeGraded,
                    )
                }
            }

            val ratioBmp = if (isBokehMode || isOpticalPortrait) {
                hdrBitmap
            } else {
                MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                    bitmap = hdrBitmap,
                    targetAspectWidthOverHeight = targetAspectFloat,
                    upscaleTargetLongSide = null,
                ).also {
                    if (it !== hdrBitmap) hdrBitmap.recycle()
                }
            }
            val finalBmp = applyFinalPhotoFinishing(
                source = ratioBmp,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = false,
                zoomRatio = requestedZoom,
                isBokeh = isBokehMode,
                isPortrait = isOpticalPortrait,
                isAiCam = aiSceneOrdinal != null,
                subjectAlphaMask = hdrBokehAlpha,
                maskWidth = hdrBokehW,
                maskHeight = hdrBokehH,
                onSrStage = onHdrStage,
            )

            val jpegQuality = if (isBokehMode || isOpticalPortrait || hdrMode == OpticaHdrMode.ENHANCED_HDR) 95 else 94
            val thumb = createScaledThumbnail(finalBmp)
            val finalBytes = MediaStorageHelper.compressBitmapToJpeg(finalBmp, quality = jpegQuality)
            val sizeLabel = "${finalBmp.width}×${finalBmp.height}"
            finalBmp.recycle()

            val suffix = suffixOverride ?: when {
                isBokehMode -> "Bokeh_HDR+"
                isOpticalPortrait -> "Portrait_HDR+"
                hdrMode == OpticaHdrMode.ENHANCED_HDR -> "HDR_Enhanced"
                hdrMode == OpticaHdrMode.HDR_PLUS -> "HDR+"
                else -> "HDR"
            }
            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = finalBytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = fallbackSuffix,
            ).getOrThrow()

            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "${cameraMode.label} HDR+ fusionné (${decodedFrames.size} trames, $sizeLabel, ${finalBytes.size / 1024} Ko)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = sizeLabel,
                    byteSize = finalBytes.size,
                    thumbnail = thumb,
                    isPortraitEditable = false,
                ),
            )
                } catch (postErr: Throwable) {
                    val savedUri = runCatching {
                        MediaStorageHelper.saveJpegCapture(
                            context = context,
                            jpegBytes = fallbackBaseBytes,
                            cameraId = node.id,
                            badge = node.shortBadge,
                            suffix = fallbackSuffix,
                        ).getOrNull()
                    }.getOrNull()
                    if (savedUri != null) {
                        onLog(logEntry(node.id, LogLevel.WARN, "HDR+ secours enregistré: ${postErr.message}"))
                        Result.success(
                            CapturedPhoto(
                                uri = savedUri,
                                cameraId = node.id,
                                resolutionLabel = activeCaptureSize?.label ?: "${reader.width}×${reader.height}",
                                byteSize = fallbackBaseBytes.size,
                                thumbnail = decodeThumbnailBitmap(fallbackBaseBytes, decodeRot),
                                isPortraitEditable = false,
                            ),
                        )
                    } else {
                        throw postErr
                    }
                }
            }
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec capture HDR+: ${t.message}"))
            Result.failure(t)
        } finally {
            if (isBokehMode || isOpticalPortrait) {
                if (portraitLockUsed) {
                    releaseAfLockLocked(device, session, node, chars)
                }
                isPortraitCapturePaused = false
            }
        }
    }

    private suspend fun captureNightBurstLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        onNightProgress: (Float) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
        suffixOverride: String = "Nuit",
        applyPortraitBokeh: Boolean = false,
        portraitApertureFStop: Float = 2.4f,
    ): Result<CapturedPhoto> {
        return try {
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
            val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
            val decodeRot = if (isYuvOriented) 0 else jpegOrientation
            val frameCount = if (activeTeleProfile != null) 3 else 5
            val capturedBytesList = mutableListOf<ByteArray>()

            val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val maxEv = (aeRange?.upper ?: 0).coerceAtMost(2)
            val evSteps = intArrayOf(0, 0, 0, maxEv.coerceAtMost(1), maxEv)

            val requestedNightZoom = activeZoomRatio
            val nightArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            var minNightHalZoom = Float.MAX_VALUE
            // Capture all frames tightly in sequence BEFORE decoding to minimize hand-shake delta
            for (i in 0 until frameCount) {
                onNightProgress((i.toFloat() / frameCount.toFloat() * 0.65f).coerceIn(0.08f, 0.65f))
                val frameDeferred = CompletableDeferred<ByteArray>()
                val nightResultRef = java.util.concurrent.atomic.AtomicReference<TotalCaptureResult?>(null)
                pendingCaptureDeferred = frameDeferred

                if (activeTeleProfile?.yuvOnlyPreview != true) {
                    attachLiveDeferredCaptureListener(reader, chars, generation.get())
                }

                val builder = buildSafeRequest(
                    device = device,
                    template = if (activeTeleProfile != null) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_STILL_CAPTURE,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = if (activeTeleProfile != null) {
                        listOfNotNull(activePreviewSurface, reader.surface).distinct()
                    } else {
                        listOf(reader.surface)
                    },
                    tele5xProfile = activeTeleProfile,
                    zoomRatio = requestedNightZoom,
                    flashMode = OpticaFlashMode.OFF,
                    cameraMode = OpticaCameraMode.NIGHT,
                    isStillCapture = true,
                )
                if (maxEv > 0 && activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION.name)) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps[i.coerceIn(0, evSteps.lastIndex)])
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                    builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                    builder.set(CaptureRequest.JPEG_QUALITY, 94.toByte())
                }

                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            nightResultRef.set(result)
                        }
                    },
                    cameraHandler,
                )
                val bytes = withTimeoutOrNull(2200L) { frameDeferred.await() }
                pendingCaptureDeferred = null
                if (bytes != null) {
                    val fz = extractAppliedHalZoom(
                        result = nightResultRef.get(),
                        activeArray = nightArray,
                        fallbackZoom = if (activeTeleProfile != null) 1.0f else requestedNightZoom,
                        ignoreHalEcho = activeTeleProfile != null,
                    )
                    if (fz < minNightHalZoom) minNightHalZoom = fz
                    capturedBytesList.add(bytes)
                }
            }
            val appliedNightZoom = if (minNightHalZoom == Float.MAX_VALUE) 1.0f else minNightHalZoom
            val nightFallbackBytes = capturedBytesList.firstOrNull()
                ?: error("Aucune trame Nuit capturée")

            withContext(NonCancellable) {
                try {
            onNightProgress(0.75f)
            val bitmaps = mutableListOf<Bitmap>()
            val maxSide = 3264
            for (bytes in capturedBytesList) {
                val bmp = MediaStorageHelper.decodeOrientedBitmap(bytes, decodeRot) ?: continue
                val curMax = maxOf(bmp.width, bmp.height)
                val workBmp = if (curMax > maxSide) {
                    val s = maxSide.toFloat() / curMax.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * s).roundToInt().coerceAtLeast(1),
                        (bmp.height * s).roundToInt().coerceAtLeast(1),
                        true,
                    )
                    bmp.recycle()
                    scaled
                } else {
                    bmp
                }
                bitmaps.add(workBmp)
            }

            onNightProgress(0.88f)
            var merged = NightStackProcessor.mergeNightFrames(bitmaps)
                ?: error("Aucune trame Nuit capturée")
            bitmaps.forEach { it.recycle() }

            if (requestedNightZoom > 1.04f && appliedNightZoom < requestedNightZoom * 0.96f) {
                val zoomedNight = applyDigitalZoomCropIfNeeded(
                    source = merged,
                    requestedZoom = requestedNightZoom,
                    appliedHalZoom = appliedNightZoom,
                )
                if (zoomedNight !== merged) {
                    merged.recycle()
                    merged = zoomedNight
                }
            }

            if (applyPortraitBokeh) {
                onNightProgress(0.93f)
                val (fx, fy) = activeFocusDisplayNorm
                val portraitNight = portraitBokehProcessor.processStillPortrait(
                    fullResBitmap = merged,
                    apertureFStop = portraitApertureFStop,
                    focusNormX = fx,
                    focusNormY = fy,
                    focusDistanceGain = activeFocusDofGain,
                    lensId = node.id,
                )
                if (portraitNight !== merged) {
                    merged.recycle()
                    merged = portraitNight
                }
            }

            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            val ratioNight = MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                bitmap = merged,
                targetAspectWidthOverHeight = targetAspectFloat,
                upscaleTargetLongSide = null,
            )
            if (ratioNight !== merged) {
                merged.recycle()
            }
            val finalBmp = applyFinalPhotoFinishing(
                source = ratioNight,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = !applyPortraitBokeh,
                zoomRatio = requestedNightZoom,
                isBokeh = applyPortraitBokeh,
                isPortrait = applyPortraitBokeh,
            )

            val bytes = MediaStorageHelper.compressBitmapToJpeg(finalBmp, quality = 97)
            val thumb = createScaledThumbnail(finalBmp)
            val sizeLabel = "${finalBmp.width}×${finalBmp.height}"
            finalBmp.recycle()

            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = bytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = suffixOverride,
            ).getOrThrow()

            onNightProgress(1f)
            onLog(logEntry(node.id, LogLevel.SUCCESS, "Mode Nuit fusionné (${bitmaps.size} trames, $sizeLabel)"))
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = sizeLabel,
                    byteSize = bytes.size,
                    thumbnail = thumb,
                ),
            )
                } catch (postErr: Throwable) {
                    val savedUri = runCatching {
                        MediaStorageHelper.saveJpegCapture(
                            context = context,
                            jpegBytes = nightFallbackBytes,
                            cameraId = node.id,
                            badge = node.shortBadge,
                            suffix = suffixOverride,
                        ).getOrNull()
                    }.getOrNull()
                    if (savedUri != null) {
                        onLog(logEntry(node.id, LogLevel.WARN, "Mode Nuit secours enregistré: ${postErr.message}"))
                        Result.success(
                            CapturedPhoto(
                                uri = savedUri,
                                cameraId = node.id,
                                resolutionLabel = activeCaptureSize?.label ?: "${reader.width}×${reader.height}",
                                byteSize = nightFallbackBytes.size,
                                thumbnail = decodeThumbnailBitmap(nightFallbackBytes, decodeRot),
                            ),
                        )
                    } else {
                        throw postErr
                    }
                }
            }
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec mode Nuit: ${t.message}"))
            Result.failure(t)
        }
    }

    private suspend fun capture108MpMfsrBurstLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> {
        return try {
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
            val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
            val decodeRot = if (isYuvOriented) 0 else jpegOrientation

            if (node.hasFlash &&
                activeFlashMode != OpticaFlashMode.OFF &&
                activeFlashMode != OpticaFlashMode.TORCH
            ) {
                runAePrecaptureLocked(device, session, node, chars, onLog)
            }

            val requested108Zoom = activeZoomRatio
            val mfsr108Array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            var last108HalZoom = requested108Zoom
            val burstBytes = mutableListOf<ByteArray>()
            val frameCount = 2
            for (i in 0 until frameCount) {
                val frameDeferred = CompletableDeferred<ByteArray>()
                val mfsr108ResultRef = java.util.concurrent.atomic.AtomicReference<TotalCaptureResult?>(null)
                pendingCaptureDeferred = frameDeferred
                attachLiveDeferredCaptureListener(reader, chars, generation.get())

                val builder = buildSafeRequest(
                    device = device,
                    template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = listOf(reader.surface),
                    tele5xProfile = null,
                    zoomRatio = requested108Zoom,
                    flashMode = activeFlashMode,
                    cameraMode = OpticaCameraMode.PRO_108MP,
                    isStillCapture = true,
                )
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                    captureBuilderSetOrientation(builder, jpegOrientation)
                }
                if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                    builder.set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                }
                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            mfsr108ResultRef.set(result)
                        }
                    },
                    cameraHandler,
                )
                val bytes = withTimeoutOrNull(3500L) { frameDeferred.await() }
                pendingCaptureDeferred = null
                if (bytes != null) {
                    burstBytes.add(bytes)
                    last108HalZoom = extractAppliedHalZoom(
                        result = mfsr108ResultRef.get(),
                        activeArray = mfsr108Array,
                        fallbackZoom = requested108Zoom,
                    )
                }
            }

            if (burstBytes.isEmpty()) {
                error("Aucune trame 108 MP capturée")
            }

            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            val rawReconstructed = MediaStorageHelper.reconstruct108MpFromBurst(
                burstJpegs = burstBytes,
                rotationDegrees = decodeRot,
                targetAspectWidthOverHeight = targetAspectFloat,
                targetLongSide = 12032,
            ) ?: MediaStorageHelper.decodeOrientedBitmap(burstBytes.first(), decodeRot)
                ?: error("Échec reconstruction 108 MP")

            val reconstructed = applyDigitalZoomCropIfNeeded(
                source = rawReconstructed,
                requestedZoom = requested108Zoom,
                appliedHalZoom = last108HalZoom,
            ).also { if (it !== rawReconstructed) rawReconstructed.recycle() }

            val finished108 = applyFinalPhotoFinishing(
                source = reconstructed,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = maxOf(reconstructed.width, reconstructed.height) <= 6000,
            )
            val finalSizeLabel = "${finished108.width}×${finished108.height}"
            val finalBytes = MediaStorageHelper.compressBitmapToJpeg(finished108, quality = 94)
            val thumbBitmap = createScaledThumbnail(finished108)
            finished108.recycle()

            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = finalBytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = "108MP",
            ).getOrThrow()

            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "108 MP Super-Résolution (${burstBytes.size} trames, $finalSizeLabel, ${finalBytes.size / 1024} Ko)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = finalSizeLabel,
                    byteSize = finalBytes.size,
                    thumbnail = thumbBitmap,
                ),
            )
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec 108 MP MFSR: ${t.message}"))
            Result.failure(t)
        }
    }

    private fun captureBuilderSetOrientation(builder: CaptureRequest.Builder, orientation: Int) {
        builder.set(CaptureRequest.JPEG_ORIENTATION, orientation)
    }

    @Suppress("DEPRECATION")
    suspend fun startVideoRecording(
        displayRotation: Int,
        videoResolution: OpticaVideoResolution,
        hasAudioPermission: Boolean,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<Unit> = cameraMutex.withLock {
        val device = activeDevice ?: return@withLock Result.failure(IllegalStateException("Caméra inactive"))
        val node = activeNode ?: return@withLock Result.failure(IllegalStateException("Capteur inconnu"))
        val chars = activeCharacteristics ?: return@withLock Result.failure(IllegalStateException("Caractéristiques absentes"))
        val previewSurface = activePreviewSurface ?: return@withLock Result.failure(IllegalStateException("Surface aperçu absente"))

        if (isRecordingVideo) return@withLock Result.success(Unit)

        return@withLock try {
            val prevSession = activeSession
            activeSession = null
            runCatching { prevSession?.stopRepeating() }
            runCatching { prevSession?.abortCaptures() }
            runCatching { prevSession?.close() }

            val chosenSize = TucanaRoleClassifier.selectVideoSizeForSettings(node.availableVideoSizes, videoResolution)
            val tempFile = MediaStorageHelper.createTempVideoFile(context, node.id)
            activeVideoTempFile = tempFile

            val orientationHint = computeJpegOrientation(chars, displayRotation)
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            recorder.apply {
                if (hasAudioPermission) {
                    setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(tempFile.absolutePath)
                setVideoEncodingBitRate(videoResolution.bitrate)
                setVideoFrameRate(videoResolution.fps)
                setVideoSize(chosenSize.width, chosenSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (hasAudioPermission) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(128_000)
                    setAudioSamplingRate(44_100)
                }
                setOrientationHint(orientationHint)
                prepare()
            }
            mediaRecorder = recorder

            val recSurface = recorder.surface
            val outputs = listOfNotNull(previewSurface, recSurface, activeImageReader?.surface)
            val opMode = activeTeleProfile?.operatingMode ?: SessionConfiguration.SESSION_REGULAR
            val session = createSessionAwait(
                cameraId = node.id,
                device = device,
                outputs = outputs,
                operatingMode = opMode,
                sessionParameters = null,
                useLegacyCreateSession = false,
                onLog = onLog,
            )
            activeSession = session

            val builder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_RECORD,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(previewSurface, recSurface),
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = OpticaCameraMode.VIDEO,
            )
            session.setRepeatingRequest(builder.build(), activeRepeatingCallback, cameraHandler)
            recorder.start()
            isRecordingVideo = true
            onLog(logEntry(node.id, LogLevel.SUCCESS, "Enregistrement vidéo démarré (${chosenSize.label} @ ${videoResolution.fps}fps, audio=$hasAudioPermission)"))
            Result.success(Unit)
        } catch (t: Throwable) {
            isRecordingVideo = false
            runCatching { mediaRecorder?.reset() }
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            activeVideoTempFile?.delete()
            activeVideoTempFile = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec démarrage vidéo: ${t.message}"))
            Result.failure(t)
        }
    }

    suspend fun stopVideoRecording(
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> = cameraMutex.withLock {
        val node = activeNode
        val device = activeDevice
        val chars = activeCharacteristics
        val previewSurface = activePreviewSurface
        val recorder = mediaRecorder
        val tempFile = activeVideoTempFile

        isRecordingVideo = false
        mediaRecorder = null
        activeVideoTempFile = null

        val currentSession = activeSession
        activeSession = null
        runCatching { currentSession?.stopRepeating() }
        runCatching { currentSession?.abortCaptures() }

        var stopError: Throwable? = null
        if (recorder != null) {
            runCatching { recorder.stop() }.onFailure { stopError = it }
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }
        runCatching { currentSession?.close() }

        // Restore normal preview session right away
        if (device != null && node != null && chars != null && previewSurface != null) {
            runCatching {
                val outputs = listOfNotNull(previewSurface, activeImageReader?.surface, activeRawImageReader?.surface)
                val opMode = activeTeleProfile?.operatingMode ?: SessionConfiguration.SESSION_REGULAR
                val restoredSession = createSessionAwait(
                    cameraId = node.id,
                    device = device,
                    outputs = outputs,
                    operatingMode = opMode,
                    sessionParameters = null,
                    useLegacyCreateSession = false,
                    onLog = onLog,
                )
                activeSession = restoredSession
                val builder = buildSafeRequest(
                    device = device,
                    template = CameraDevice.TEMPLATE_PREVIEW,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = listOf(previewSurface),
                    tele5xProfile = activeTeleProfile,
                    zoomRatio = activeZoomRatio,
                    flashMode = activeFlashMode,
                    cameraMode = OpticaCameraMode.VIDEO,
                )
                restoredSession.setRepeatingRequest(builder.build(), activeRepeatingCallback, cameraHandler)
            }
        }

        if (stopError != null || tempFile == null || !tempFile.exists() || tempFile.length() == 0L) {
            tempFile?.delete()
            return@withLock Result.failure(stopError ?: IllegalStateException("Vidéo trop courte"))
        }

        val thumb = extractVideoThumbnail(tempFile)
        val byteLen = tempFile.length().toInt()
        val uri = MediaStorageHelper.publishVideoToGallery(context, tempFile, node?.id ?: "0").getOrThrow()
        onLog(logEntry(node?.id ?: "-", LogLevel.SUCCESS, "Vidéo MP4 enregistrée (${byteLen / 1024} Ko)"))

        return@withLock Result.success(
            CapturedPhoto(
                uri = uri,
                cameraId = node?.id ?: "0",
                resolutionLabel = activeSessionOptions.videoResolution.label,
                byteSize = byteLen,
                thumbnail = thumb,
                isVideo = true,
            ),
        )
    }

    private fun extractVideoThumbnail(file: File): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(0L) ?: return@runCatching null
            createScaledThumbnail(frame).also {
                if (it !== frame) frame.recycle()
            }
        } finally {
            retriever.release()
        }
    }.getOrNull()

    private suspend fun runAfLockPrecaptureLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        onLog: (SessionLogEntry) -> Unit,
    ): Boolean {
        if (node.minFocusDistance <= 0f) return false
        val previewTarget = activePreviewSurface ?: return false
        if (!activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER.name)) return false
        return runCatching {
            val locked = CompletableDeferred<Boolean>()
            val lockBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(previewTarget),
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = activeSessionOptions.cameraMode,
            )
            lockBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(
                lockBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        val af = result.get(CaptureResult.CONTROL_AF_STATE)
                        if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                            af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                        ) {
                            locked.complete(true)
                        }
                    }
                },
                cameraHandler,
            )
            withTimeoutOrNull(380L) { locked.await() } ?: false
        }.getOrElse {
            onLog(logEntry(node.id, LogLevel.WARN, "Verrouillage Dual Pixel AF ignoré: ${it.message}"))
            false
        }
    }

    private fun releaseAfLockLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
    ) {
        val previewTarget = activePreviewSurface ?: return
        runCatching {
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER.name)) {
                val cancelBuilder = buildSafeRequest(
                    device = device,
                    template = CameraDevice.TEMPLATE_PREVIEW,
                    node = node,
                    requestKeySet = activeSupportedRequestKeys,
                    chars = chars,
                    targets = listOf(previewTarget),
                    tele5xProfile = activeTeleProfile,
                    zoomRatio = activeZoomRatio,
                    flashMode = activeFlashMode,
                    cameraMode = activeSessionOptions.cameraMode,
                )
                cancelBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(cancelBuilder.build(), null, cameraHandler)
            }
            applyLiveRepeatingSettingsLocked()
        }
    }

    private suspend fun runAePrecaptureLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        onLog: (SessionLogEntry) -> Unit,
    ) {
        val previewTarget = activePreviewSurface ?: return
        runCatching {
            val converged = CompletableDeferred<Unit>()
            val precapBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(previewTarget),
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = activeSessionOptions.cameraMode,
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER.name)) {
                precapBuilder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START,
                )
            }
            session.capture(
                precapBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        if (ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                            ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                        ) {
                            converged.complete(Unit)
                        }
                    }
                },
                cameraHandler,
            )
            withTimeoutOrNull(650L) { converged.await() }
        }.onFailure {
            onLog(logEntry(node.id, LogLevel.WARN, "Pré-flash AE ignoré: ${it.message}"))
        }
    }

    private fun resolveTargetAspectPortraitAware(
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
    ): Float? {
        return when (aspectRatio) {
            OpticaAspectRatio.RATIO_4_3 -> null
            OpticaAspectRatio.RATIO_16_9 -> 9f / 16f
            OpticaAspectRatio.FULL_SCREEN -> screenAspectPortrait ?: (9f / 19.5f)
        }
    }

    /**
     * Converts a Camera2 YUV_420_888 Image directly to an oriented ARGB_8888 Bitmap via
     * ARM64 NEON C++20 (liboptica_core.so) with zero NV21 byte copying and zero JPEG round-trip.
     * Returns null when native core is unavailable or buffers are non-direct.
     */
    private fun convertYuvImageToBitmapFast(
        image: Image,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean = false,
    ): Bitmap? {
        if (!OpticaNativeEngine.isCoreLoaded || image.format != ImageFormat.YUV_420_888) return null
        val planes = image.planes
        if (planes.size < 3) return null
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        if (!yBuf.isDirect || !uBuf.isDirect || !vBuf.isDirect) return null

        val srcW = image.width
        val srcH = image.height
        val rot = ((rotationDegrees % 360) + 360) % 360
        val dstW = if (rot == 90 || rot == 270) srcH else srcW
        val dstH = if (rot == 90 || rot == 270) srcW else srcH
        if (dstW < 2 || dstH < 2) return null

        val dst = runCatching { Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return null
        val ok = OpticaNativeEngine.convertYuvToRgbaBitmap(
            yBuffer = yBuf,
            uBuffer = uBuf,
            vBuffer = vBuf,
            yRowStride = planes[0].rowStride,
            yPixelStride = planes[0].pixelStride,
            uvRowStride = planes[1].rowStride,
            uPixelStride = planes[1].pixelStride,
            vPixelStride = planes[2].pixelStride,
            srcWidth = srcW,
            srcHeight = srcH,
            rotationDegrees = rot,
            mirrorHorizontally = mirrorHorizontally,
            dstBitmap = dst,
        )
        if (!ok) {
            dst.recycle()
            return null
        }
        return dst
    }

    private fun encodeYuvImageToJpeg(image: Image, rotationDegrees: Int): ByteArray {
        val fastBmp = convertYuvImageToBitmapFast(image, rotationDegrees)
        if (fastBmp != null) {
            return ByteArrayOutputStream().use { out ->
                fastBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                fastBmp.recycle()
                out.toByteArray()
            }
        }
        val width = image.width
        val height = image.height
        val nv21 = yuv420888ToNv21(image)
        val rawBaos = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 95, rawBaos)
        val rawJpeg = rawBaos.toByteArray()
        if (rotationDegrees % 360 == 0) {
            return rawJpeg
        }
        val bitmap = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: return rawJpeg
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) {
            bitmap.recycle()
        }
        return ByteArrayOutputStream().use { out ->
            rotated.compress(Bitmap.CompressFormat.JPEG, 95, out)
            rotated.recycle()
            out.toByteArray()
        }
    }

    private fun decodeNv21PreviewBitmap(
        nv21: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): Bitmap? = runCatching {
        val baos = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 80, baos)
        val jpegBytes = baos.toByteArray()
        val opts = BitmapFactory.Options().apply {
            inSampleSize = if (width >= 2000) 2 else 1
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
        if (rotationDegrees % 360 == 0) return decoded
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) {
            decoded.recycle()
        }
        rotated
    }.getOrNull()

    private fun decodeNv21PortraitAnalysisBitmap(
        nv21: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
    ): Bitmap? = runCatching {
        val baos = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 85, baos)
        val jpegBytes = baos.toByteArray()
        val opts = BitmapFactory.Options().apply {
            inSampleSize = if (width >= 1000) 2 else 1
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
        val matrix = Matrix().apply {
            if (rotationDegrees % 360 != 0) postRotate(rotationDegrees.toFloat())
            if (mirrorHorizontally) postScale(-1f, 1f)
        }
        if (matrix.isIdentity) return decoded
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) {
            decoded.recycle()
        }
        transformed
    }.getOrNull()

    private fun createScaledThumbnail(bitmap: Bitmap): Bitmap {
        val maxDim = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        if (maxDim <= 220) return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val scale = 220f / maxDim.toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
    }

    private fun decodeThumbnailBitmap(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
    ): Bitmap? = runCatching {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, boundsOpts)
        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight).coerceAtLeast(1)
        var sample = 1
        while (maxDim / (sample * 2) >= 160) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts) ?: return null
        if (rotationDegrees % 360 == 0) return decoded
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) {
            decoded.recycle()
        }
        rotated
    }.getOrNull()

    private fun yuv420888ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        if (yRowStride == width && yPixelStride == 1 && yBuffer.remaining() >= ySize) {
            yBuffer.get(nv21, 0, ySize)
            pos = ySize
        } else {
            val row = ByteArray(yRowStride)
            val yLimit = yBuffer.limit()
            for (r in 0 until height) {
                val rowStart = (r * yRowStride).coerceAtMost(yLimit)
                yBuffer.position(rowStart)
                val toRead = minOf(yRowStride, yBuffer.remaining())
                yBuffer.get(row, 0, toRead)
                if (yPixelStride == 1) {
                    val copyLen = minOf(width, toRead)
                    System.arraycopy(row, 0, nv21, pos, copyLen)
                    pos += width
                } else {
                    for (c in 0 until width) {
                        val idx = c * yPixelStride
                        nv21[pos++] = if (idx < toRead) row[idx] else 0
                    }
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vBuffer = vPlane.buffer
        val uBuffer = uPlane.buffer
        val vLimit = (vBuffer.limit() - 1).coerceAtLeast(0)
        val uLimit = (uBuffer.limit() - 1).coerceAtLeast(0)
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uPixelStride = uPlane.pixelStride

        for (r in 0 until chromaHeight) {
            for (c in 0 until chromaWidth) {
                val vIdx = (r * vRowStride + c * vPixelStride).coerceAtMost(vLimit)
                val uIdx = (r * uRowStride + c * uPixelStride).coerceAtMost(uLimit)
                nv21[pos++] = vBuffer.get(vIdx)
                nv21[pos++] = uBuffer.get(uIdx)
            }
        }
        return nv21
    }

    suspend fun triggerTapToFocus(
        normX: Float,
        normY: Float,
        onLog: (SessionLogEntry) -> Unit,
    ): Boolean = cameraMutex.withLock {
        userManualFocusTimestampMs = SystemClock.elapsedRealtime()
        activeFocusNorm = normX.coerceIn(0.1f, 0.9f) to normY.coerceIn(0.1f, 0.9f)
        if (activeSessionOptions.cameraMode == OpticaCameraMode.BOKEH) {
            isPortraitObjectFocusArmed = true
        }
        val device = activeDevice ?: return@withLock false
        val session = activeSession ?: return@withLock false
        val repeatingTarget = if (activeTeleProfile?.yuvOnlyPreview == true) {
            activeImageReader?.surface
        } else {
            activePreviewSurface
        } ?: return@withLock false
        val node = activeNode ?: return@withLock false
        val chars = activeCharacteristics ?: return@withLock false

        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        if (maxAfRegions <= 0 || node.minFocusDistance <= 0f) {
            return@withLock false
        }
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@withLock false
        if (!node.availableAfModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) return@withLock false

        return@withLock runCatching {
            val boxSize = (minOf(activeArray.width(), activeArray.height()) * 0.14f).roundToInt().coerceAtLeast(100)
            val cx = (normX.coerceIn(0f, 1f) * activeArray.width()).roundToInt()
            val cy = (normY.coerceIn(0f, 1f) * activeArray.height()).roundToInt()
            val rect = Rect(
                (cx - boxSize / 2).coerceIn(activeArray.left, activeArray.right - 1),
                (cy - boxSize / 2).coerceIn(activeArray.top, activeArray.bottom - 1),
                (cx + boxSize / 2).coerceIn(activeArray.left + 1, activeArray.right),
                (cy + boxSize / 2).coerceIn(activeArray.top + 1, activeArray.bottom),
            )
            val meteringRect = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            activeAfMeteringRect = meteringRect
            activeAeMeteringRect = meteringRect
            activeExposureBiasEv = 0f

            val triggerBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(repeatingTarget),
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = activeSessionOptions.cameraMode,
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS.name)) {
                triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            }
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_REGIONS.name)) {
                triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
            }
            triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)

            session.capture(triggerBuilder.build(), null, cameraHandler)

            delay(150L)
            val resumeBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(repeatingTarget),
                tele5xProfile = activeTeleProfile,
                zoomRatio = activeZoomRatio,
                flashMode = activeFlashMode,
                cameraMode = activeSessionOptions.cameraMode,
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS.name)) {
                resumeBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            }
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AE_REGIONS.name)) {
                resumeBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
            }
            session.setRepeatingRequest(resumeBuilder.build(), activeRepeatingCallback, cameraHandler)
            true
        }.getOrElse {
            onLog(logEntry(node.id, LogLevel.WARN, "AF tactile ignoré: ${it.message}"))
            false
        }
    }

    suspend fun closeCamera(
        onLog: ((SessionLogEntry) -> Unit)? = null,
        onStateReset: ((Long) -> Unit)? = null,
    ) {
        val closedGen = cameraMutex.withLock {
            val gen = generation.incrementAndGet()
            closeInternalLocked(onLog)
            gen
        }
        onStateReset?.invoke(closedGen)
    }

    fun release() {
        generation.incrementAndGet()
        isRecordingVideo = false
        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        activeVideoTempFile?.delete()
        activeVideoTempFile = null

        activePreviewBitmapCallback?.invoke(null)
        activePreviewBitmapCallback = null
        activePortraitMaskCallback?.invoke(null)
        activePortraitMaskCallback = null
        activeAiDetectionCallback?.invoke(AiCamDetectionState())
        activeAiDetectionCallback = null
        runCatching { activeSession?.close() }
        runCatching { activeDevice?.close() }
        runCatching { activeImageReader?.close() }
        runCatching { activePortraitAnalysisReader?.close() }
        runCatching { activeRawImageReader?.close() }
        if (ownsPreviewSurface) {
            runCatching { activePreviewSurface?.release() }
        }
        activeSession = null
        activeDevice = null
        activeImageReader = null
        activePortraitAnalysisReader = null
        activeRawImageReader = null
        activePreviewSurface = null
        ownsPreviewSurface = false
        activeRepeatingCallback = null
        portraitBokehProcessor.close()
        superResEngine.close()
        aiCamAnalyzer.close()
        portraitScope.cancel()
        yuvPreviewExecutor.shutdownNow()
        cameraThread.quitSafely()
    }

    private suspend fun closeInternalLocked(onLog: ((SessionLogEntry) -> Unit)? = null): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            if (isRecordingVideo) {
                isRecordingVideo = false
                runCatching { mediaRecorder?.stop() }
                runCatching { mediaRecorder?.release() }
                mediaRecorder = null
                activeVideoTempFile?.delete()
                activeVideoTempFile = null
            }
            pendingCaptureDeferred?.cancel()
            pendingCaptureDeferred = null
            pendingCaptureBitmapDeferred?.cancel()
            pendingCaptureBitmapDeferred = null
            pendingCaptureTotalResult?.cancel()
            pendingCaptureTotalResult = null

            val bitmapCb = activePreviewBitmapCallback
            activePreviewBitmapCallback = null
            bitmapCb?.invoke(null)

            val portraitCb = activePortraitMaskCallback
            activePortraitMaskCallback = null
            portraitCb?.invoke(null)

            val aiCb = activeAiDetectionCallback
            activeAiDetectionCallback = null
            aiCb?.invoke(AiCamDetectionState())
            aiCamAnalyzer.reset()

            val prevId = activeNode?.id ?: "-"
            val hadCompletedFrames = completedFramesCount.get() > 0L
            val hadStartedFrames = startedFramesCount.get() > 0L
            val session = activeSession
            val reader = activeImageReader
            val portraitReader = activePortraitAnalysisReader
            val rawReader = activeRawImageReader
            val surface = activePreviewSurface
            val shouldReleaseSurface = ownsPreviewSurface
            val device = activeDevice
            val closedDeferred = activeClosedDeferred

            activeSession = null
            activeImageReader = null
            activePortraitAnalysisReader = null
            activeRawImageReader = null
            activePreviewSurface = null
            ownsPreviewSurface = false
            activeDevice = null
            activeClosedDeferred = null
            activeNode = null
            activeCharacteristics = null
            activeSupportedRequestKeys = emptySet()
            activeRepeatingCallback = null
            activeTeleProfile = null
            activeCaptureSize = null
            activePreviewSize = null

            val hadDevice = device != null
            if (!hadDevice && session == null && reader == null && portraitReader == null && rawReader == null && !shouldReleaseSurface) {
                return@withContext false
            }

            val skipAbortOnStall = session != null && !hadCompletedFrames
            val closeStart = SystemClock.elapsedRealtime()
            if (session != null) {
                runCatching { session.stopRepeating() }
                if (!skipAbortOnStall) {
                    runCatching { session.abortCaptures() }
                }
            }
            if (device != null) {
                runCatching { device.close() }
                if (closedDeferred != null) {
                    val onClosedBudgetMs = if (!hadCompletedFrames && hadStartedFrames) 42_000L else 3_500L
                    withTimeoutOrNull(onClosedBudgetMs) { closedDeferred.await() }
                }
            }

            runCatching { session?.close() }
            runCatching { reader?.close() }
            runCatching { portraitReader?.close() }
            runCatching { rawReader?.close() }
            if (shouldReleaseSurface) {
                runCatching { surface?.release() }
            }

            val totalMs = SystemClock.elapsedRealtime() - closeStart
            if (hadDevice) {
                onLog?.invoke(logEntry(prevId, LogLevel.INFO, "Fermeture ID $prevId terminée en ${totalMs}ms"))
            }
            hadDevice
        }

    @SuppressLint("MissingPermission")
    private suspend fun openDeviceAwait(
        cameraId: String,
        closedSignal: CompletableDeferred<Unit>,
        currentGen: Long,
        onDisconnected: () -> Unit,
        onError: (Int) -> Unit,
    ): CameraDevice {
        val opened = CompletableDeferred<CameraDevice>()
        cameraManager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!opened.complete(camera)) {
                        camera.close()
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (!opened.isCompleted) {
                        opened.completeExceptionally(IllegalStateException("Caméra déconnectée pendant l'ouverture"))
                    }
                    if (generation.get() == currentGen) onDisconnected()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (!opened.isCompleted) {
                        opened.completeExceptionally(
                            IllegalStateException("Erreur CameraDevice ($error): ${deviceErrorLabel(error)}"),
                        )
                    }
                    if (generation.get() == currentGen) onError(error)
                }

                override fun onClosed(camera: CameraDevice) {
                    closedSignal.complete(Unit)
                }
            },
            cameraHandler,
        )
        return withTimeout(4500L) { opened.await() }
    }

    @Suppress("DEPRECATION")
    private suspend fun createSessionAwait(
        cameraId: String,
        device: CameraDevice,
        outputs: List<Surface>,
        operatingMode: Int = SessionConfiguration.SESSION_REGULAR,
        sessionParameters: CaptureRequest? = null,
        useLegacyCreateSession: Boolean = false,
        onLog: (SessionLogEntry) -> Unit,
    ): CameraCaptureSession {
        val deferred = CompletableDeferred<CameraCaptureSession>()
        val tCreateStart = SystemClock.elapsedRealtime()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val dt = SystemClock.elapsedRealtime() - tCreateStart
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onConfigured (+${dt}ms)"))
                if (!deferred.complete(session)) {
                    session.close()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                val dt = SystemClock.elapsedRealtime() - tCreateStart
                onLog(logEntry(cameraId, LogLevel.ERROR, "Session.onConfigureFailed (+${dt}ms, opMode=$operatingMode)"))
                deferred.completeExceptionally(
                    IllegalStateException("Configuration de session refusée par le HAL (onConfigureFailed, opMode=$operatingMode)"),
                )
            }
        }

        if (!useLegacyCreateSession && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val configs = outputs.map { OutputConfiguration(it) }
            val sessionConfig = SessionConfiguration(
                operatingMode,
                configs,
                cameraExecutor,
                callback,
            ).apply {
                if (sessionParameters != null) {
                    this.sessionParameters = sessionParameters
                }
            }
            device.createCaptureSession(sessionConfig)
        } else {
            device.createCaptureSession(outputs, callback, cameraHandler)
        }

        return withTimeout(4500L) { deferred.await() }
    }

    private fun buildSafeRequest(
        device: CameraDevice,
        template: Int,
        node: CameraNodeInfo,
        requestKeySet: Set<String>,
        chars: CameraCharacteristics,
        targets: List<Surface>,
        tele5xProfile: Tele5xProfile?,
        zoomRatio: Float = 1.0f,
        flashMode: OpticaFlashMode = OpticaFlashMode.OFF,
        cameraMode: OpticaCameraMode = OpticaCameraMode.PHOTO,
        isStillCapture: Boolean = false,
        forceUncroppedTeleCrop: Boolean = true,
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(template)
        targets.forEach { builder.addTarget(it) }

        if (tele5xProfile?.rawTemplateUntouched == true) {
            return builder
        }

        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val clampedZoom = zoomRatio.coerceIn(node.zoomRatioRange.first, node.zoomRatioRange.second)
        val canUseZoomRatioApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            requestKeySet.contains(CaptureRequest.CONTROL_ZOOM_RATIO.name)
        // tucana ID 5 (OV08A10, opMode=0xF004) ignores zoom on YUV/still streams while echoing
        // requested crop/ratio in TotalCaptureResult. On reader-only / non-preview still capture,
        // force 1.0x uncropped so software cropping produces the exact requested FOV with zero
        // double-crop AND zero zoom-bounce flicker on the live preview surface.
        val forceUncroppedTeleStill = isStillCapture &&
            forceUncroppedTeleCrop &&
            tele5xProfile != null &&
            clampedZoom > 1.01f

        if (forceUncroppedTeleStill && activeArray != null &&
            activeArray.width() > 0 && activeArray.height() > 0
        ) {
            if (canUseZoomRatioApi) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f)
            }
            if (requestKeySet.contains(CaptureRequest.SCALER_CROP_REGION.name)) {
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(0, 0, activeArray.width(), activeArray.height()))
            }
        } else if (canUseZoomRatioApi) {
            if (activeArray != null && activeArray.width() > 0 && activeArray.height() > 0 &&
                requestKeySet.contains(CaptureRequest.SCALER_CROP_REGION.name)
            ) {
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(0, 0, activeArray.width(), activeArray.height()))
            }
            val effectiveZoom = if (tele5xProfile != null && tele5xProfile.forceZoomRatioOne && clampedZoom <= 1.02f) {
                1.0f
            } else {
                clampedZoom
            }
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, effectiveZoom)
        } else if (activeArray != null && activeArray.width() > 0 && activeArray.height() > 0 &&
            requestKeySet.contains(CaptureRequest.SCALER_CROP_REGION.name)
        ) {
            if (clampedZoom <= 1.01f) {
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(0, 0, activeArray.width(), activeArray.height()))
            } else {
                val cropW = (activeArray.width() / clampedZoom).roundToInt().coerceIn(2, activeArray.width())
                val cropH = (activeArray.height() / clampedZoom).roundToInt().coerceIn(2, activeArray.height())
                val left = (activeArray.width() - cropW) / 2
                val top = (activeArray.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }

        if (tele5xProfile?.forceSceneModeDisabled == true) {
            if (requestKeySet.contains(CaptureRequest.CONTROL_MODE.name)) {
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            }
            if (requestKeySet.contains(CaptureRequest.CONTROL_SCENE_MODE.name)) {
                builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
            }
            if (requestKeySet.contains(CaptureRequest.CONTROL_CAPTURE_INTENT.name)) {
                val intent = when (template) {
                    CameraDevice.TEMPLATE_RECORD -> CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                    CameraDevice.TEMPLATE_STILL_CAPTURE -> CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
                    else -> CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
                }
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, intent)
            }
            if (requestKeySet.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE.name)) {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
            }
        } else if ((activeSubjectTrackingEnabled || activeFaceDetectionEnabled) &&
            requestKeySet.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE.name)
        ) {
            val availableFaceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            if (availableFaceModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true) {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
            } else if (availableFaceModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) == true) {
                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL)
            }
        }

        if (tele5xProfile?.forceAeRegionCenter == true &&
            activeArray != null &&
            activeArray.width() > 0 &&
            activeArray.height() > 0 &&
            (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0 &&
            requestKeySet.contains(CaptureRequest.CONTROL_AE_REGIONS.name)
        ) {
            val aeRect = Rect(
                activeArray.width() / 4,
                activeArray.height() / 4,
                (activeArray.width() * 3) / 4,
                (activeArray.height() * 3) / 4,
            )
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(aeRect, 500)))
        }

        if (tele5xProfile?.forceEarlyPcrDisable == true) {
            setVendorByteKey(builder, "org.quic.camera.EarlyPCRenable.EarlyPCRenable", 0.toByte())
        }

        val shouldForceZslOff = tele5xProfile?.forceZslOff ?: true
        if (shouldForceZslOff &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            node.supportsZslControl &&
            requestKeySet.contains(CaptureRequest.CONTROL_ENABLE_ZSL.name)
        ) {
            builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
        }

        val afMode = if (tele5xProfile?.forceAfOff == true &&
            node.availableAfModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)
        ) {
            CaptureRequest.CONTROL_AF_MODE_OFF
        } else if (cameraMode == OpticaCameraMode.VIDEO &&
            node.availableAfModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        ) {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        } else {
            TucanaRoleClassifier.selectSafeAfMode(node.availableAfModes, node.minFocusDistance)
        }
        if (afMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AF_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        // Flash & AE mapping
        val desiredAeMode = when {
            !node.hasFlash || flashMode == OpticaFlashMode.OFF || flashMode == OpticaFlashMode.TORCH ->
                TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
            flashMode == OpticaFlashMode.AUTO ->
                if (node.availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
                    CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                } else {
                    TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
                }
            flashMode == OpticaFlashMode.ON ->
                if (node.availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
                    CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                } else {
                    TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
                }
            else -> TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
        }
        if (desiredAeMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AE_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, desiredAeMode)
        }
        val afRect = activeAfMeteringRect
        if (afRect != null &&
            tele5xProfile?.forceAfOff != true &&
            (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 &&
            requestKeySet.contains(CaptureRequest.CONTROL_AF_REGIONS.name)
        ) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(afRect))
        }
        val aeRect = activeAeMeteringRect
        if (aeRect != null &&
            tele5xProfile?.forceAeRegionCenter != true &&
            (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0 &&
            requestKeySet.contains(CaptureRequest.CONTROL_AE_REGIONS.name)
        ) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRect))
        }
        if (activeExposureBiasEv != 0f &&
            requestKeySet.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION.name)
        ) {
            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f)
            if (evRange != null && evStep > 0.01f) {
                val targetStep = (activeExposureBiasEv / evStep).roundToInt()
                    .coerceIn(evRange.lower, evRange.upper)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, targetStep)
            }
        }
        if (requestKeySet.contains(CaptureRequest.FLASH_MODE.name)) {
            val hwFlashMode = when {
                !node.hasFlash -> CaptureRequest.FLASH_MODE_OFF
                flashMode == OpticaFlashMode.TORCH -> CaptureRequest.FLASH_MODE_TORCH
                isStillCapture && flashMode == OpticaFlashMode.ON && desiredAeMode == CaptureRequest.CONTROL_AE_MODE_ON ->
                    CaptureRequest.FLASH_MODE_SINGLE
                else -> CaptureRequest.FLASH_MODE_OFF
            }
            builder.set(CaptureRequest.FLASH_MODE, hwFlashMode)
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val safeFps = selectSafeFpsRange(
            ranges = fpsRanges,
            preferFixed30Fps = tele5xProfile?.preferFixed30Fps == true || cameraMode == OpticaCameraMode.VIDEO,
        )
        if (safeFps != null && requestKeySet.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE.name)) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, safeFps)
        }

        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
        if (awbModes.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) &&
            requestKeySet.contains(CaptureRequest.CONTROL_AWB_MODE.name)
        ) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        val desiredOisOn = if (tele5xProfile != null) tele5xProfile.forceOisOn else true
        if (desiredOisOn != null &&
            node.hasOis &&
            requestKeySet.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE.name)
        ) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (desiredOisOn) {
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                } else {
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                },
            )
        }

        if (isStillCapture && tele5xProfile == null) {
            if (requestKeySet.contains(CaptureRequest.NOISE_REDUCTION_MODE.name)) {
                builder.set(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                )
            }
            if (requestKeySet.contains(CaptureRequest.EDGE_MODE.name)) {
                builder.set(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                )
            }
        }

        return builder
    }

    private fun setVendorByteKey(
        builder: CaptureRequest.Builder,
        keyName: String,
        value: Byte,
    ): Boolean = runCatching {
        val key = CaptureRequest.Key(keyName, Byte::class.javaObjectType)
        builder.set(key, value)
        true
    }.getOrElse {
        runCatching {
            val key = CaptureRequest.Key(keyName, ByteArray::class.java)
            builder.set(key, byteArrayOf(value))
            true
        }.getOrDefault(false)
    }

    private fun selectSafeFpsRange(
        ranges: List<Range<Int>>,
        preferFixed30Fps: Boolean,
    ): Range<Int>? {
        if (ranges.isEmpty()) return null
        if (preferFixed30Fps) {
            return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: ranges.firstOrNull { it.upper == 30 }
                ?: ranges.firstOrNull()
        }
        return ranges.firstOrNull { it.lower <= 15 && it.upper == 30 }
            ?: ranges.firstOrNull { it.upper == 30 }
            ?: ranges.firstOrNull()
    }

    private fun extractTelemetry(
        result: TotalCaptureResult,
        fps: Float,
        completedFrames: Long,
        zslDisabled: Boolean,
    ): LiveTelemetry {
        val afState = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIF"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "SCAN"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "NET"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "AF SCAN"
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "AF LOCK"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "AF FAIL"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "FLOU"
            else -> "—"
        }
        val aeState = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
            CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIF"
            CaptureResult.CONTROL_AE_STATE_SEARCHING -> "AE SCAN"
            CaptureResult.CONTROL_AE_STATE_CONVERGED -> "AE OK"
            CaptureResult.CONTROL_AE_STATE_LOCKED -> "AE LOCK"
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH"
            CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAP"
            else -> "—"
        }
        return LiveTelemetry(
            afState = afState,
            aeState = aeState,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
            exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
            fpsEstimate = fps,
            completedFrames = completedFrames,
            zslDisabled = zslDisabled,
        )
    }

    /**
     * Reads the effective digital zoom actually reported by the HAL for a capture result
     * (combining CONTROL_ZOOM_RATIO on API 30+ and SCALER_CROP_REGION).
     */
    private fun extractAppliedHalZoom(
        result: TotalCaptureResult?,
        activeArray: Rect?,
        fallbackZoom: Float,
        ignoreHalEcho: Boolean = false,
    ): Float {
        if (ignoreHalEcho) return 1.0f
        if (result == null) return fallbackZoom.coerceAtLeast(1.0f)
        var ratioZoom = 1.0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ratioZoom = runCatching { result.get(CaptureResult.CONTROL_ZOOM_RATIO) }.getOrNull() ?: 1.0f
        }
        var cropZoom = 1.0f
        val crop = runCatching { result.get(CaptureResult.SCALER_CROP_REGION) }.getOrNull()
        if (crop != null &&
            activeArray != null &&
            activeArray.width() > 0 &&
            activeArray.height() > 0 &&
            crop.width() > 0 &&
            crop.height() > 0
        ) {
            val zw = activeArray.width().toFloat() / crop.width().toFloat()
            val zh = activeArray.height().toFloat() / crop.height().toFloat()
            cropZoom = maxOf(zw, zh).coerceAtLeast(1.0f)
        }
        return (ratioZoom.coerceAtLeast(1.0f) * cropZoom).coerceAtLeast(1.0f)
    }

    private data class SuperResZoomGrab(
        val burstJpegs: List<ByteArray>,
        val burstBitmaps: List<Bitmap> = emptyList(),
        val decodeRotation: Int,
        val node: CameraNodeInfo,
        val requestedZoom: Float,
        val appliedHalZoom: Float,
    )

    /**
     * Captures a tight 4-frame uncropped sensor burst on tucana ID 5 (OV08A10) for true
     * GCam-style Super Res Zoom reconstruction — zero PixelCopy screen-grabs.
     * Uses direct native YUV_420_888 -> ARGB_8888 conversion (zero double JPEG round-trip)
     * whenever liboptica_core.so is available.
     */
    private suspend fun grabSuperResZoomBurstLocked(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        node: CameraNodeInfo,
        chars: CameraCharacteristics,
        displayRotation: Int,
        cameraMode: OpticaCameraMode,
        onHdrStage: (String) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): SuperResZoomGrab? {
        val jpegOrientation = computeJpegOrientation(chars, displayRotation)
        val isYuvOriented = reader.imageFormat == ImageFormat.YUV_420_888
        val useDirectYuvBitmap = isYuvOriented && OpticaNativeEngine.isCoreLoaded
        val decodeRot = if (isYuvOriented) 0 else jpegOrientation
        val requestedZoom = activeZoomRatio
        val targetFrames = 4
        val burst = ArrayList<ByteArray>(targetFrames)
        val burstBitmaps = ArrayList<Bitmap>(targetFrames)
        val isYuvOnly = activeTeleProfile?.yuvOnlyPreview == true
        // Keep flash steady across the entire burst to prevent visible flash/AE flicker mid-capture
        val burstFlashMode = if (activeFlashMode == OpticaFlashMode.TORCH) {
            OpticaFlashMode.TORCH
        } else {
            OpticaFlashMode.OFF
        }

        return try {
            onHdrStage("Super Res Zoom (${targetFrames} vues)…")
            if (!isYuvOnly) {
                runCatching { reader.acquireLatestImage()?.close() }

                suspend fun runBatchedBurst(
                    burstTargets: List<Surface>,
                    forceUncroppedCrop: Boolean,
                ): Boolean {
                    val acceptBurst = AtomicBoolean(true)
                    val failedCount = AtomicInteger(0)
                    val burstLock = Any()
                    val doneDeferred = CompletableDeferred<Boolean>()
                    var collected = 0

                    reader.setOnImageAvailableListener({ r ->
                        val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            if (!acceptBurst.get()) return@setOnImageAvailableListener
                            if (useDirectYuvBitmap) {
                                val fastBmp = convertYuvImageToBitmapFast(img, jpegOrientation)
                                if (fastBmp != null) {
                                    var isDone = false
                                    synchronized(burstLock) {
                                        if (acceptBurst.get() && burstBitmaps.size < targetFrames) {
                                            burstBitmaps.add(fastBmp)
                                            collected = burstBitmaps.size
                                            isDone = collected >= targetFrames
                                        } else {
                                            fastBmp.recycle()
                                        }
                                    }
                                    if (isDone && !doneDeferred.isCompleted) {
                                        doneDeferred.complete(true)
                                    }
                                }
                            } else {
                                val bytes = if (img.format == ImageFormat.YUV_420_888) {
                                    encodeYuvImageToJpeg(img, jpegOrientation)
                                } else {
                                    val buffer = img.planes[0].buffer
                                    ByteArray(buffer.remaining()).also { buffer.get(it) }
                                }
                                var isDone = false
                                synchronized(burstLock) {
                                    if (acceptBurst.get() && burst.size < targetFrames) {
                                        burst.add(bytes)
                                        collected = burst.size
                                        isDone = collected >= targetFrames
                                    }
                                }
                                if (isDone && !doneDeferred.isCompleted) {
                                    doneDeferred.complete(true)
                                }
                            }
                        } catch (_: Throwable) {
                            if (failedCount.incrementAndGet() >= targetFrames &&
                                collected == 0 &&
                                !doneDeferred.isCompleted
                            ) {
                                doneDeferred.complete(false)
                            }
                        } finally {
                            img.close()
                        }
                    }, cameraHandler)

                    val requests = ArrayList<CaptureRequest>(targetFrames)
                    for (i in 0 until targetFrames) {
                        val builder = buildSafeRequest(
                            device = device,
                            template = CameraDevice.TEMPLATE_PREVIEW,
                            node = node,
                            requestKeySet = activeSupportedRequestKeys,
                            chars = chars,
                            targets = burstTargets,
                            tele5xProfile = activeTeleProfile,
                            zoomRatio = requestedZoom,
                            flashMode = burstFlashMode,
                            cameraMode = cameraMode,
                            isStillCapture = true,
                            forceUncroppedTeleCrop = forceUncroppedCrop,
                        )
                        if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        }
                        if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                            builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                        }
                        requests.add(builder.build())
                    }

                    try {
                        session.captureBurst(
                            requests,
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureFailed(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    failure: CaptureFailure,
                                ) {
                                    if (failedCount.incrementAndGet() >= targetFrames &&
                                        synchronized(burstLock) { collected == 0 } &&
                                        !doneDeferred.isCompleted
                                    ) {
                                        doneDeferred.complete(false)
                                    }
                                }
                            },
                            cameraHandler,
                        )
                        withTimeoutOrNull(2600L) { doneDeferred.await() }
                    } catch (_: Throwable) {
                        // Fall through to caller's check
                    } finally {
                        acceptBurst.set(false)
                        if (activeTeleProfile?.yuvOnlyPreview != true) {
                            attachLiveDeferredCaptureListener(reader, chars, generation.get())
                        }
                    }
                    return synchronized(burstLock) {
                        burst.isNotEmpty() || burstBitmaps.isNotEmpty()
                    }
                }

                // Attempt A (Zero-flicker): reader-only back-to-back burst at 1.0x uncropped.
                // Preview surface is untouched so it never bounces max-zoom -> 1.0x -> max-zoom!
                val gotReaderOnly = runBatchedBurst(
                    burstTargets = listOf(reader.surface),
                    forceUncroppedCrop = true,
                )
                if (!gotReaderOnly) {
                    // Attempt B (Fallback for strict CamX sessions): include preview surface
                    // but keep requestedZoom steady so live preview has zero zoom-bounce flicker.
                    val fallbackTargets = listOfNotNull(activePreviewSurface, reader.surface).distinct()
                    runBatchedBurst(
                        burstTargets = fallbackTargets,
                        forceUncroppedCrop = false,
                    )
                }
            } else {
                // yuvOnlyPreview shares one repeating YUV stream with live preview (maxImages=2).
                // Keep forceUncroppedTeleCrop=false and steady flash so live preview never flickers.
                val targets = listOf(reader.surface)
                for (i in 0 until targetFrames) {
                    val frameDeferred = if (useDirectYuvBitmap) null else CompletableDeferred<ByteArray>()
                    val bitmapDeferred = if (useDirectYuvBitmap) CompletableDeferred<Bitmap>() else null
                    pendingCaptureDeferred = frameDeferred
                    pendingCaptureBitmapDeferred = bitmapDeferred
                    pendingCaptureBitmapRotation = jpegOrientation

                    val builder = buildSafeRequest(
                        device = device,
                        template = CameraDevice.TEMPLATE_PREVIEW,
                        node = node,
                        requestKeySet = activeSupportedRequestKeys,
                        chars = chars,
                        targets = targets,
                        tele5xProfile = activeTeleProfile,
                        zoomRatio = requestedZoom,
                        flashMode = burstFlashMode,
                        cameraMode = cameraMode,
                        isStillCapture = true,
                        forceUncroppedTeleCrop = false,
                    )
                    if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    }
                    if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                        builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    }

                    val gotFrame = try {
                        session.capture(
                            builder.build(),
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureFailed(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    failure: CaptureFailure,
                                ) {
                                    val err = IllegalStateException("SRZ frame $i failed (reason=${failure.reason})")
                                    if (bitmapDeferred != null && !bitmapDeferred.isCompleted) {
                                        bitmapDeferred.completeExceptionally(err)
                                    }
                                    if (frameDeferred != null && !frameDeferred.isCompleted) {
                                        frameDeferred.completeExceptionally(err)
                                    }
                                }
                            },
                            cameraHandler,
                        )
                        val timeoutMs = if (i == 0) 2000L else 1200L
                        if (bitmapDeferred != null) {
                            val bmp = withTimeoutOrNull(timeoutMs) { bitmapDeferred.await() }
                            if (bmp != null) {
                                burstBitmaps.add(bmp)
                                true
                            } else {
                                false
                            }
                        } else if (frameDeferred != null) {
                            val bytes = withTimeoutOrNull(timeoutMs) { frameDeferred.await() }
                            if (bytes != null) {
                                burst.add(bytes)
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    } catch (_: Throwable) {
                        false
                    } finally {
                        pendingCaptureDeferred = null
                        pendingCaptureBitmapDeferred = null
                    }

                    val collected = if (useDirectYuvBitmap) burstBitmaps.size else burst.size
                    if (!gotFrame && collected >= 2) {
                        break
                    }
                }
            }

            if (burst.isEmpty() && burstBitmaps.isEmpty()) {
                onLog(logEntry(node.id, LogLevel.WARN, "Burst Super Res vide -> repli capture standard"))
                return null
            }

            SuperResZoomGrab(
                burstJpegs = burst,
                burstBitmaps = burstBitmaps,
                decodeRotation = decodeRot,
                node = node,
                requestedZoom = requestedZoom,
                appliedHalZoom = 1.0f,
            )
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            pendingCaptureBitmapDeferred = null
            for (b in burstBitmaps) {
                if (!b.isRecycled) b.recycle()
            }
            onLog(logEntry(node.id, LogLevel.WARN, "Repli burst Super Res: ${t.message}"))
            null
        }
    }

    /**
     * Completes a real multi-frame GCam Super Res Zoom burst outside `cameraMutex`,
     * releasing the shutter immediately while merging & mastering in the background.
     */
    private suspend fun finishSuperResZoomBurst(
        grab: SuperResZoomGrab,
        cameraMode: OpticaCameraMode,
        aspectRatio: OpticaAspectRatio,
        screenAspectPortrait: Float?,
        portraitApertureFStop: Float,
        hdrMode: OpticaHdrMode,
        onPortraitStage: (String) -> Unit,
        onHdrStage: (String) -> Unit,
        onAiStage: (String) -> Unit,
        onSensorReleased: () -> Unit,
        onQuickThumbnail: (Bitmap?) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> {
        val node = grab.node
        val decodedFrames = ArrayList<Bitmap>(maxOf(grab.burstBitmaps.size, grab.burstJpegs.size))
        return try {
            onSensorReleased()

            if (grab.burstBitmaps.isNotEmpty()) {
                decodedFrames.addAll(grab.burstBitmaps)
            } else {
                for (bytes in grab.burstJpegs) {
                    val bmp = MediaStorageHelper.decodeOrientedBitmap(bytes, grab.decodeRotation)
                    if (bmp != null) decodedFrames.add(bmp)
                }
            }
            if (decodedFrames.isEmpty()) {
                error("Impossible de décoder la rafale Super Res Zoom")
            }

            // Emit immediate zoomed thumbnail matching final FOV
            val previewCropThumb = SuperResZoomProcessor.cropAndUpscaleSharp(
                source = decodedFrames.first(),
                remainingZoom = grab.requestedZoom / grab.appliedHalZoom.coerceAtLeast(1.0f),
                targetLongSide = 320,
            )
            onQuickThumbnail(previewCropThumb)

            onHdrStage("Reconstruction Super Res (${decodedFrames.size} vues)…")
            var work = SuperResZoomProcessor.reconstructFromFrames(
                frames = decodedFrames,
                requestedZoom = grab.requestedZoom,
                appliedHalZoom = grab.appliedHalZoom,
                targetLongSide = 2048,
            ) ?: error("Échec reconstruction Super Res Zoom")

            for (f in decodedFrames) {
                if (f !== work && !f.isRecycled) f.recycle()
            }
            decodedFrames.clear()

            if (!work.isMutable || work.config != Bitmap.Config.ARGB_8888) {
                val mutableCopy = work.copy(Bitmap.Config.ARGB_8888, true)
                if (mutableCopy != null) {
                    work.recycle()
                    work = mutableCopy
                }
            }

            val isBokehMode = cameraMode == OpticaCameraMode.BOKEH
            val isOpticalPortrait = cameraMode == OpticaCameraMode.PORTRAIT
            val applyHdr = (hdrMode == OpticaHdrMode.HDR ||
                hdrMode == OpticaHdrMode.HDR_PLUS ||
                hdrMode == OpticaHdrMode.ENHANCED_HDR) &&
                (cameraMode == OpticaCameraMode.PHOTO || isBokehMode || isOpticalPortrait)

            if (applyHdr) {
                if (OpticaNativeEngine.isDenoiseLoaded) {
                    OpticaNativeEngine.applyChromaLumaDenoise(
                        bitmap = work,
                        chromaStrength = 0.42f,
                        lumaStrength = 0.06f,
                    )
                }
                onHdrStage("Traitement HDR+…")
                val hdrOut = HdrProcessor.applySingleFrameHdr(work)
                if (hdrOut !== work) {
                    work.recycle()
                    work = hdrOut
                }
            }

            val targetAspectFloat = resolveTargetAspectPortraitAware(aspectRatio, screenAspectPortrait)
            if (targetAspectFloat != null) {
                val cropped = MediaStorageHelper.postProcessBitmapForRatioAndResolution(
                    bitmap = work,
                    targetAspectWidthOverHeight = targetAspectFloat,
                    upscaleTargetLongSide = null,
                )
                if (cropped !== work) {
                    work.recycle()
                    work = cropped
                }
            }

            var srzBokehAlpha: FloatArray? = null
            var srzBokehW = 0
            var srzBokehH = 0
            if (isBokehMode) {
                val (fx, fy) = activeFocusDisplayNorm
                val pRes = portraitBokehProcessor.processStillPortraitWithData(
                    fullResBitmap = work,
                    apertureFStop = portraitApertureFStop,
                    focusNormX = fx,
                    focusNormY = fy,
                    focusDistanceGain = activeFocusDofGain,
                    lensId = node.id,
                    allowTapObject = isPortraitObjectFocusArmed ||
                        (SystemClock.elapsedRealtime() - lastLiveBokehActiveMs <= 3500L),
                    onStage = onPortraitStage,
                )
                if (pRes.engineLabel != "StandbySharp" && pRes.engineLabel != "Fallback") {
                    srzBokehAlpha = pRes.alphaMap
                    srzBokehW = pRes.maskWidth
                    srzBokehH = pRes.maskHeight
                }
                if (pRes.renderedBitmap !== work) {
                    work.recycle()
                    work = pRes.renderedBitmap
                }
            } else if (isOpticalPortrait) {
                onPortraitStage("Traitement Portrait…")
                val gcam = GcamPortraitPostProcessor.process(
                    source = work,
                    isFront = node.facing == CameraFacingKind.FRONT,
                    lensId = node.id,
                    sensorProfile = TucanaProfileManager.profileForLens(node.id),
                )
                if (gcam !== work) {
                    work.recycle()
                    work = gcam
                }
            } else if (cameraMode == OpticaCameraMode.AI_CAM) {
                val det = activeAiDetection
                onAiStage("IA · ${det.badgeLabel}")
                val nativeGraded = OpticaNativeEngine.applyAiSceneGrading(work, det.scene.ordinal)
                AiCamPostProcessor.applySmartScenePolish(
                    bitmap = work,
                    sceneOrdinal = det.scene.ordinal,
                    nativeAlreadyApplied = nativeGraded,
                )
            }

            val finished = applyFinalPhotoFinishing(
                source = work,
                isFront = node.facing == CameraFacingKind.FRONT,
                lensId = node.id,
                applyIspMastering = !applyHdr && !isBokehMode && !isOpticalPortrait,
                zoomRatio = grab.requestedZoom,
                isBokeh = isBokehMode,
                isPortrait = isOpticalPortrait,
                isAiCam = cameraMode == OpticaCameraMode.AI_CAM,
                isSuperResZoomBurst = true,
                subjectAlphaMask = srzBokehAlpha,
                maskWidth = srzBokehW,
                maskHeight = srzBokehH,
                onSrStage = onHdrStage,
            )
            val sizeLabel = "${finished.width}×${finished.height}"
            val jpegBytes = MediaStorageHelper.compressBitmapToJpeg(finished, quality = 95)
            val thumb = createScaledThumbnail(finished)
            finished.recycle()

            val suffix = when {
                isBokehMode -> "Bokeh_SRZ"
                isOpticalPortrait -> "Portrait_SRZ"
                hdrMode == OpticaHdrMode.ENHANCED_HDR && applyHdr -> "HDR_Enhanced_SRZ"
                hdrMode == OpticaHdrMode.HDR_PLUS && applyHdr -> "HDR+_SRZ"
                applyHdr -> "HDR_SRZ"
                else -> "SRZ"
            }
            val uri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = jpegBytes,
                cameraId = node.id,
                badge = node.shortBadge,
                suffix = suffix,
            ).getOrThrow()

            val frameCountUsed = maxOf(grab.burstBitmaps.size, grab.burstJpegs.size)
            val pathTag = if (grab.burstBitmaps.isNotEmpty()) "YUV direct" else "JPEG"
            val totalZoomLabel = String.format(Locale.US, "%.0f", grab.requestedZoom * 5f)
            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "Super Res Zoom ${totalZoomLabel}x ($frameCountUsed vues $pathTag, $sizeLabel, ${jpegBytes.size / 1024} Ko)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = uri,
                    cameraId = node.id,
                    resolutionLabel = sizeLabel,
                    byteSize = jpegBytes.size,
                    thumbnail = thumb,
                ),
            )
        } catch (t: Throwable) {
            for (f in decodedFrames) {
                if (!f.isRecycled) f.recycle()
            }
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec Super Res Zoom: ${t.message}"))
            Result.failure(t)
        }
    }

    /**
     * Applies an exact centered software crop with Catmull-Rom + overshoot-clamped reconstruction
     * whenever the camera HAL did not apply the full requested digital zoom ratio (for example,
     * pre-R vendor CamX blobs on tucana ID 5).
     */
    private fun applyDigitalZoomCropIfNeeded(
        source: Bitmap,
        requestedZoom: Float,
        appliedHalZoom: Float,
    ): Bitmap {
        val remaining = requestedZoom / appliedHalZoom.coerceAtLeast(1.0f)
        if (remaining <= 1.04f || source.width < 64 || source.height < 64) return source
        return SuperResZoomProcessor.cropAndUpscaleSharp(
            source = source,
            remainingZoom = remaining,
            targetLongSide = maxOf(source.width, source.height).coerceIn(1440, 2592),
        )
    }

    private fun attachLiveDeferredCaptureListener(
        reader: ImageReader,
        chars: CameraCharacteristics,
        expectedGen: Long,
    ) {
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (generation.get() != expectedGen) return@setOnImageAvailableListener
                val deferred = pendingCaptureDeferred
                if (deferred != null && !deferred.isCompleted) {
                    val bytes = if (img.format == ImageFormat.YUV_420_888) {
                        encodeYuvImageToJpeg(img, computeJpegOrientation(chars, activeDisplayRotation))
                    } else {
                        val buffer = img.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    }
                    deferred.complete(bytes)
                }
            } catch (t: Throwable) {
                pendingCaptureDeferred?.let { d ->
                    if (!d.isCompleted) d.completeExceptionally(t)
                }
            } finally {
                img.close()
            }
        }, cameraHandler)
    }

    private fun computeJpegOrientation(chars: CameraCharacteristics, displayRotation: Int): Int {
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val adjusted = if (isFront) (deviceDegrees + sensorOrientation) else (sensorOrientation - deviceDegrees + 360)
        return adjusted % 360
    }

    private fun deviceErrorLabel(error: Int): String = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "Capteur déjà utilisé"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "Limite matérielle atteinte"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "Caméra désactivée par stratégie système"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "Erreur du périphérique CamX"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "Service cameraserver indisponible"
        else -> "Code erreur inconnu ($error)"
    }

    private fun mapSensorRectToDisplayNorm(
        rect: Rect,
        activeArray: Rect,
        zoomRatio: Float,
        sensorOrientation: Int,
        displayRotation: Int,
        isFront: Boolean,
    ): SubjectBoxNorm? {
        val aw = activeArray.width().toFloat()
        val ah = activeArray.height().toFloat()
        if (aw <= 0f || ah <= 0f) return null

        val z = zoomRatio.coerceAtLeast(1.0f)
        val cropW = aw / z
        val cropH = ah / z
        val cropLeft = (aw - cropW) * 0.5f
        val cropTop = (ah - cropH) * 0.5f

        val sx0 = ((rect.left - cropLeft) / cropW).coerceIn(0f, 1f)
        val sy0 = ((rect.top - cropTop) / cropH).coerceIn(0f, 1f)
        val sx1 = ((rect.right - cropLeft) / cropW).coerceIn(0f, 1f)
        val sy1 = ((rect.bottom - cropTop) / cropH).coerceIn(0f, 1f)
        if (sx1 - sx0 < 0.02f || sy1 - sy0 < 0.02f) return null

        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val rot = if (isFront) {
            (deviceDegrees + sensorOrientation) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }

        fun mapPoint(sx: Float, sy: Float): Pair<Float, Float> {
            val (rx, ry) = when (rot) {
                90 -> (1f - sy) to sx
                180 -> (1f - sx) to (1f - sy)
                270 -> sy to (1f - sx)
                else -> sx to sy
            }
            val finalX = if (isFront) 1f - rx else rx
            return finalX to ry
        }

        val (xA, yA) = mapPoint(sx0, sy0)
        val (xB, yB) = mapPoint(sx1, sy1)
        val rawLeft = minOf(xA, xB)
        val rawRight = maxOf(xA, xB)
        val rawTop = minOf(yA, yB)
        val rawBottom = maxOf(yA, yB)
        val padX = (rawRight - rawLeft) * 0.14f
        val padY = (rawBottom - rawTop) * 0.16f
        val left = (rawLeft - padX).coerceIn(0.03f, 0.94f)
        val top = (rawTop - padY).coerceIn(0.04f, 0.94f)
        val right = (rawRight + padX).coerceIn((left + 0.08f).coerceAtMost(0.97f), 0.97f)
        val bottom = (rawBottom + padY).coerceIn((top + 0.08f).coerceAtMost(0.96f), 0.96f)
        return SubjectBoxNorm(left = left, top = top, right = right, bottom = bottom, isFace = true)
    }

    private fun emitSmoothedTrackedBox(candidate: SubjectBoxNorm, nowMs: Long) {
        lastValidTrackedBoxMs = nowMs
        val prev = smoothedTrackedBox
        val next = if (prev == null || prev.isFace != candidate.isFace) {
            // Avoid snapping rapidly between a face box and a wide silhouette box during brief glitches
            if (prev != null && prev.isFace && !candidate.isFace && (nowMs - lastFaceDetectedMs < 750L)) {
                return
            }
            candidate
        } else {
            val dl = kotlin.math.abs(candidate.left - prev.left)
            val dt = kotlin.math.abs(candidate.top - prev.top)
            val dr = kotlin.math.abs(candidate.right - prev.right)
            val db = kotlin.math.abs(candidate.bottom - prev.bottom)
            val maxDelta = maxOf(dl, dt, dr, db)
            // Dead-zone suppresses micro jitter so the focus frame rests rock-solid on the subject
            if (maxDelta < 0.010f) {
                return
            }
            val gain = when {
                maxDelta > 0.14f -> 0.56f
                maxDelta > 0.05f -> 0.36f
                else -> 0.22f
            }
            SubjectBoxNorm(
                left = prev.left + (candidate.left - prev.left) * gain,
                top = prev.top + (candidate.top - prev.top) * gain,
                right = prev.right + (candidate.right - prev.right) * gain,
                bottom = prev.bottom + (candidate.bottom - prev.bottom) * gain,
                isFace = candidate.isFace,
            )
        }
        smoothedTrackedBox = next
        activeTrackedSubjectCallback?.invoke(next)
    }

    private fun extractSubjectBoxFromMask(maskFrame: LivePortraitMaskFrame?): SubjectBoxNorm? {
        if (maskFrame == null || maskFrame.presenceAlpha < 0.32f) return null
        val mw = maskFrame.width
        val mh = maskFrame.height
        val bytes = maskFrame.rgbaBytes
        if (mw < 8 || mh < 8 || bytes.size < mw * mh * 4) return null

        val step = 4
        val xs = IntArray((mw / step + 1) * (mh / step + 1))
        val ys = IntArray(xs.size)
        var count = 0
        var y = 0
        while (y < mh) {
            val rowOff = y * mw * 4
            var x = 0
            while (x < mw) {
                val a = bytes[rowOff + x * 4].toInt() and 0xFF
                if (a >= 165) {
                    xs[count] = x
                    ys[count] = y
                    count++
                }
                x += step
            }
            y += step
        }
        if (count < 18) return null
        val sortedX = xs.copyOf(count).apply { sort() }
        val sortedY = ys.copyOf(count).apply { sort() }
        val lo = (count * 0.06f).toInt().coerceIn(0, count - 1)
        val hi = (count * 0.94f).toInt().coerceIn(0, count - 1)
        val left = (sortedX[lo].toFloat() / mw.toFloat()).coerceIn(0.05f, 0.88f)
        val right = (sortedX[hi].toFloat() / mw.toFloat()).coerceIn(0.12f, 0.95f)
        val top = (sortedY[lo].toFloat() / mh.toFloat()).coerceIn(0.05f, 0.86f)
        val bottom = (sortedY[hi].toFloat() / mh.toFloat()).coerceIn(0.14f, 0.95f)
        val wNorm = right - left
        val hNorm = bottom - top
        // Ignore tiny noise specks and full-screen silhouettes
        if (wNorm > 0.88f && hNorm > 0.88f) return null
        if (wNorm < 0.12f || hNorm < 0.12f) return null
        return SubjectBoxNorm(left = left, top = top, right = right, bottom = bottom, isFace = false)
    }

    private fun logEntry(cameraId: String, level: LogLevel, message: String): SessionLogEntry {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        return SessionLogEntry(time, cameraId, level, message)
    }
}

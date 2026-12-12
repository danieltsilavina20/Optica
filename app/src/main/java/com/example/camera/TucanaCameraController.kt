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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.SessionVisualState
import com.example.camera.model.Tele5xProfile
import com.example.camera.model.TeleCaptureStreamMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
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

class TucanaCameraController(
    private val context: Context,
) {
    private val cameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val cameraThread = HandlerThread("OpticaCameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { command -> cameraHandler.post(command) }

    private val cameraMutex = Mutex()
    private val generation = AtomicLong(0L)
    private val startedFramesCount = AtomicLong(0L)
    private val completedFramesCount = AtomicLong(0L)

    private var activeDevice: CameraDevice? = null
    private var activeSession: CameraCaptureSession? = null
    private var activeImageReader: ImageReader? = null
    private var activeRawImageReader: ImageReader? = null
    private var activePreviewSurface: Surface? = null
    private var ownsPreviewSurface: Boolean = false
    private var activeNode: CameraNodeInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeSupportedRequestKeys: Set<String> = emptySet()
    private var activeClosedDeferred: CompletableDeferred<Unit>? = null
    private var pendingCaptureDeferred: CompletableDeferred<ByteArray>? = null
    private var activeRepeatingCallback: CameraCaptureSession.CaptureCallback? = null
    private var activeTeleProfile: Tele5xProfile? = null
    private var activeCaptureSize: CameraSize? = null

    fun currentGeneration(): Long = generation.get()

    fun currentFrameCounters(expectedGeneration: Long): Pair<Long, Long>? {
        if (generation.get() != expectedGeneration) return null
        return startedFramesCount.get() to completedFramesCount.get()
    }

    fun discoverCameras(): Pair<List<CameraNodeInfo>, List<SessionLogEntry>> {
        val logs = mutableListOf<SessionLogEntry>()
        val publicIds = runCatching { cameraManager.cameraIdList.toList() }
            .onFailure {
                logs += logEntry("-", LogLevel.ERROR, "cameraIdList échec: ${it.message}")
            }
            .getOrDefault(emptyList())

        val candidateIds = (publicIds + (0..15).map { it.toString() })
            .distinct()
            .sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))

        val discovered = mutableListOf<CameraNodeInfo>()
        for (id in candidateIds) {
            val inPublic = publicIds.contains(id)
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val node = buildNodeInfo(id, inPublic, chars)
                discovered += node
                val sourceTag = if (inPublic) "public" else "sonde directe"
                val previewTag = if (node.supportsPreview) "Aperçu=OUI" else "Aperçu=NON(Logique)"
                logs += logEntry(
                    id,
                    LogLevel.INFO,
                    "Détecté ($sourceTag): ${node.displayName} [$previewTag, ${node.hardwareLevel}, Preview=${node.selectedPreviewSize?.label ?: "—"}, JPEG=${node.selectedCaptureSize?.label ?: "—"}, YUV=${node.selectedYuvCaptureSize?.label ?: "—"}, RAW=${node.availableRawSensorSizes.firstOrNull()?.label ?: "—"}]",
                )
            } catch (_: IllegalArgumentException) {
                // ID non présent sur ce matériel/ROM
            } catch (se: SecurityException) {
                logs += logEntry(id, LogLevel.WARN, "Accès restreint (SecurityException): ${se.message}")
            } catch (cae: CameraAccessException) {
                logs += logEntry(id, LogLevel.WARN, "Indisponible (CameraAccessException ${cae.reason}): ${cae.message}")
            } catch (t: Throwable) {
                logs += logEntry(id, LogLevel.WARN, "Erreur lecture caractéristiques: ${t.message}")
            }
        }

        if (discovered.isEmpty()) {
            logs += logEntry("-", LogLevel.ERROR, "Aucun capteur Camera2 accessible sur cet appareil.")
        } else {
            val previewCount = discovered.count { it.supportsPreview }
            logs += logEntry("-", LogLevel.SUCCESS, "${discovered.size} IDs inventoriés ($previewCount compatibles aperçu en direct).")
        }
        return discovered to logs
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
            availableYuvSizes = yuvSizes,
            availableRawSensorSizes = rawSensorSizes,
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
        onTelemetry: (LiveTelemetry) -> Unit,
        onSessionState: (SessionVisualState) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<Pair<Long, CameraSize>> = cameraMutex.withLock {
        val currentGen = generation.incrementAndGet()
        startedFramesCount.set(0L)
        completedFramesCount.set(0L)
        onSessionState(SessionVisualState.Opening(node.id))

        val profileTag = tele5xProfile?.shortLabel ?: if (surfaceInput.isSurfaceView) "SurfaceView" else "Standard"
        onLog(logEntry(node.id, LogLevel.INFO, "Fermeture session précédente et ouverture ID ${node.id} [$profileTag]…"))

        val closedPrevious = closeInternalLocked(onLog)
        if (closedPrevious) {
            delay(150L)
        }

        val previewSize = TucanaRoleClassifier.resolvePreviewSize(node, tele5xProfile)
        val captureMode = tele5xProfile?.captureStreamMode
        val previewOnly = captureMode == TeleCaptureStreamMode.NONE
        val chosenCaptureFormat = when (captureMode) {
            TeleCaptureStreamMode.NONE -> null
            TeleCaptureStreamMode.YUV_PREVIEW_SIZE,
            TeleCaptureStreamMode.YUV_2432,
            TeleCaptureStreamMode.YUV_3264,
            TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV, -> ImageFormat.YUV_420_888
            TeleCaptureStreamMode.JPEG_2432,
            TeleCaptureStreamMode.JPEG_3264,
            null, -> ImageFormat.JPEG
        }
        val chosenCaptureSize: CameraSize? = when (captureMode) {
            TeleCaptureStreamMode.NONE -> null
            TeleCaptureStreamMode.YUV_PREVIEW_SIZE -> previewSize
            TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV ->
                previewSize ?: TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 1600, node.selectedYuvCaptureSize)
            TeleCaptureStreamMode.YUV_2432 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 2432, node.selectedYuvCaptureSize ?: previewSize)
            TeleCaptureStreamMode.YUV_3264 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableYuvSizes, 3264, node.selectedYuvCaptureSize ?: previewSize)
            TeleCaptureStreamMode.JPEG_2432 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableJpegSizes, 2432, node.selectedCaptureSize ?: previewSize)
            TeleCaptureStreamMode.JPEG_3264 ->
                TucanaRoleClassifier.resolveSizeByMaxWidth(node.availableJpegSizes, 3264, node.selectedCaptureSize ?: previewSize)
            null -> node.selectedCaptureSize ?: previewSize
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
            val sessionKeyNames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { chars.availableSessionKeys.map { it.name } }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val partialResultCount = chars.get(CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT) ?: 1

            onLog(
                logEntry(
                    node.id,
                    LogLevel.INFO,
                    "HAL Caps: HW=${node.hardwareLevel} | partialRes=$partialResultCount | AF=${node.availableAfModes} | AE=${node.availableAeModes} | OIS=$oisModes | FPS=${fpsRanges.joinToString(",") { "[${it.lower}..${it.upper}]" }} | SessionKeys=${sessionKeyNames.joinToString(",").ifEmpty { "NONE" }} | RAW=${node.availableRawSensorSizes.take(3).joinToString(",") { it.label }.ifEmpty { "NONE" }}",
                ),
            )

            val closedSignal = CompletableDeferred<Unit>()
            val openedDevice = openDeviceAwait(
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
                                "Une autre application prioritaire ou le système a repris la ressource caméra.",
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

            val previewSurface: Surface
            if (surfaceInput.surfaceTexture != null) {
                surfaceInput.surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewSurface = Surface(surfaceInput.surfaceTexture)
                ownsPreviewSurface = true
            } else {
                previewSurface = requireNotNull(surfaceInput.surface) { "Surface SurfaceView invalide" }
                ownsPreviewSurface = false
            }
            activePreviewSurface = previewSurface

            val imageReader = if (!previewOnly && chosenCaptureSize != null && chosenCaptureFormat != null) {
                ImageReader.newInstance(
                    chosenCaptureSize.width,
                    chosenCaptureSize.height,
                    chosenCaptureFormat,
                    2,
                )
            } else {
                null
            }
            activeImageReader = imageReader

            var rawReader: ImageReader? = null
            var rawSizeChosen: CameraSize? = null
            if (captureMode == TeleCaptureStreamMode.RAW_SENSOR_PLUS_YUV) {
                rawSizeChosen = TucanaRoleClassifier.resolveSizeByMaxWidth(
                    node.availableRawSensorSizes,
                    3264,
                    node.availableRawSensorSizes.firstOrNull(),
                )
                if (rawSizeChosen != null) {
                    rawReader = runCatching {
                        ImageReader.newInstance(
                            rawSizeChosen.width,
                            rawSizeChosen.height,
                            ImageFormat.RAW_SENSOR,
                            2,
                        ).apply {
                            setOnImageAvailableListener({ r ->
                                runCatching { r.acquireLatestImage()?.close() }
                            }, cameraHandler)
                        }
                    }.onFailure { err ->
                        onLog(logEntry(node.id, LogLevel.WARN, "ImageReader RAW_SENSOR ${rawSizeChosen.label} refusé localement: ${err.message}"))
                    }.getOrNull()
                } else {
                    onLog(logEntry(node.id, LogLevel.WARN, "RAW_SENSOR demandé mais aucune taille RAW_SENSOR exposée par ID ${node.id}"))
                }
            }
            activeRawImageReader = rawReader

            val useSessionParams = tele5xProfile?.useSessionParameters ?: true
            val sessionParamRequest = if (useSessionParams) {
                buildSafeRequest(
                    device = openedDevice,
                    template = CameraDevice.TEMPLATE_PREVIEW,
                    node = node,
                    requestKeySet = requestKeySet,
                    chars = chars,
                    targets = emptyList(),
                    tele5xProfile = tele5xProfile,
                ).build()
            } else {
                null
            }

            val sessionOutputs = listOfNotNull(previewSurface, imageReader?.surface, rawReader?.surface)
            val useLegacySession = tele5xProfile?.useLegacyCreateSession == true
            val outputsDesc = buildString {
                val pKind = if (surfaceInput.isSurfaceView) "SV" else "TV"
                append("1:$pKind(${previewSize.label} valid=${previewSurface.isValid} view=${surfaceInput.viewWidth}x${surfaceInput.viewHeight})")
                if (imageReader != null && chosenCaptureSize != null) {
                    val cKind = if (chosenCaptureFormat == ImageFormat.YUV_420_888) "YUV" else "JPEG"
                    append(", 2:$cKind(${chosenCaptureSize.label})")
                }
                if (rawReader != null && rawSizeChosen != null) {
                    append(", 3:RAW_SENSOR(${rawSizeChosen.label})")
                }
            }
            val sessionApiDesc = if (useLegacySession || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                "LEGACY createCaptureSession"
            } else {
                "SessionConfiguration(REGULAR, sessionParams=${if (sessionParamRequest != null) "SET" else "NULL"})"
            }
            onLog(logEntry(node.id, LogLevel.INFO, "Config Session -> $sessionApiDesc | Outputs=[$outputsDesc]"))

            val sessionStartMs = SystemClock.elapsedRealtime()
            val session = createSessionAwait(
                cameraId = node.id,
                device = openedDevice,
                outputs = sessionOutputs,
                sessionParameters = sessionParamRequest,
                useLegacyCreateSession = useLegacySession,
                onLog = onLog,
            )
            if (generation.get() != currentGen) {
                closeInternalLocked(onLog)
                return@withLock Result.failure(IllegalStateException("Session annulée"))
            }
            activeSession = session
            val sessionElapsedMs = SystemClock.elapsedRealtime() - sessionStartMs

            val previewRequestBuilder = buildSafeRequest(
                device = openedDevice,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = requestKeySet,
                chars = chars,
                targets = listOf(previewSurface),
                tele5xProfile = tele5xProfile,
            )
            val builtPreviewRequest = previewRequestBuilder.build()
            onLog(
                logEntry(
                    node.id,
                    LogLevel.INFO,
                    "Repeating Request [${if (tele5xProfile?.rawTemplateUntouched == true) "TEMPLATE_BRUT" else "SAFE"}]: ${summarizeCaptureRequest(builtPreviewRequest)}",
                ),
            )

            val requestSubmittedMs = SystemClock.elapsedRealtime()
            val startedLogCount = AtomicInteger(0)
            val progressedLogCount = AtomicInteger(0)
            val completedLogCount = AtomicInteger(0)
            val failedLogCount = AtomicInteger(0)
            val bufferLostLogCount = AtomicInteger(0)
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
                    if (idx <= 5) {
                        val dt = SystemClock.elapsedRealtime() - requestSubmittedMs
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.INFO,
                                "SOF #$idx (onCaptureStarted +${dt}ms, frame=$frameNumber, sensorTs=$timestamp)",
                            ),
                        )
                    }
                }

                override fun onCaptureProgressed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    partialResult: CaptureResult,
                ) {
                    if (generation.get() != currentGen) return
                    val idx = progressedLogCount.incrementAndGet()
                    if (idx <= 5) {
                        val dt = SystemClock.elapsedRealtime() - requestSubmittedMs
                        val af = partialResult.get(CaptureResult.CONTROL_AF_STATE)
                        val ae = partialResult.get(CaptureResult.CONTROL_AE_STATE)
                        val awb = partialResult.get(CaptureResult.CONTROL_AWB_STATE)
                        val keysCount = runCatching { partialResult.keys.size }.getOrDefault(-1)
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.INFO,
                                "Partial #$idx (onCaptureProgressed +${dt}ms, frame=${partialResult.frameNumber}, keys=$keysCount, AF=$af, AE=$ae, AWB=$awb)",
                            ),
                        )
                    }
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    if (generation.get() != currentGen) return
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
                    if (compIdx <= 3) {
                        val dt = now - requestSubmittedMs
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: -1
                        val expMs = (result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1_000_000.0
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.SUCCESS,
                                "Trame complète #$compIdx reçue en ${dt}ms (frame=${result.frameNumber}, ISO=$iso, Exp=${String.format(Locale.US, "%.1fms", expMs)})",
                            ),
                        )
                    } else if (total == 15L && stable15Logged.compareAndSet(false, true)) {
                        val dt = now - requestSubmittedMs
                        val effectiveFps = if (lastFps > 0f) {
                            lastFps
                        } else if (dt > 0L) {
                            (total * 1000f) / dt.toFloat()
                        } else {
                            0f
                        }
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.SUCCESS,
                                "Flux validé: 15 trames complètes reçues en ${dt}ms (${String.format(Locale.US, "%.1f", effectiveFps)} fps)",
                            ),
                        )
                    }
                    if (now - lastTelemetryMs >= 160L || total == 1L) {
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

                override fun onCaptureBufferLost(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    target: Surface,
                    frameNumber: Long,
                ) {
                    if (generation.get() != currentGen) return
                    val idx = bufferLostLogCount.incrementAndGet()
                    if (idx <= 5 || idx % 30 == 0) {
                        val targetLabel = when (target) {
                            activePreviewSurface -> "Preview"
                            activeImageReader?.surface -> "CaptureReader"
                            activeRawImageReader?.surface -> "RawReader"
                            else -> "Surface@${System.identityHashCode(target)}"
                        }
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.WARN,
                                "Buffer perdu #$idx ($targetLabel, onCaptureBufferLost frame=$frameNumber)",
                            ),
                        )
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure,
                ) {
                    if (generation.get() != currentGen) return
                    val idx = failedLogCount.incrementAndGet()
                    if (idx <= 5 || idx % 20 == 0) {
                        val reasonLabel = when (failure.reason) {
                            CaptureFailure.REASON_ERROR -> "ERROR"
                            CaptureFailure.REASON_FLUSHED -> "FLUSHED"
                            else -> "REASON_${failure.reason}"
                        }
                        onLog(
                            logEntry(
                                node.id,
                                LogLevel.WARN,
                                "Trame échouée #$idx (reason=$reasonLabel, frame=${failure.frameNumber}, seq=${failure.sequenceId}, captured=${failure.wasImageCaptured()})",
                            ),
                        )
                    }
                }

                override fun onCaptureSequenceCompleted(
                    session: CameraCaptureSession,
                    sequenceId: Int,
                    frameNumber: Long,
                ) {
                    if (generation.get() != currentGen) return
                    onLog(logEntry(node.id, LogLevel.INFO, "Séquence terminée (seq=$sequenceId, lastFrame=$frameNumber)"))
                }

                override fun onCaptureSequenceAborted(
                    session: CameraCaptureSession,
                    sequenceId: Int,
                ) {
                    if (generation.get() != currentGen) return
                    onLog(logEntry(node.id, LogLevel.WARN, "Séquence interrompue par le HAL (seq=$sequenceId)"))
                }
            }
            activeRepeatingCallback = repeatingCallback

            session.setRepeatingRequest(
                builtPreviewRequest,
                repeatingCallback,
                cameraHandler,
            )

            val surfaceLabel = if (surfaceInput.isSurfaceView) "SurfaceView" else "TextureView"
            val captureLabel = when {
                previewOnly -> "Aucun (Preview seul)"
                rawReader != null -> "RAW(${rawSizeChosen?.label}) + YUV(${chosenCaptureSize?.label})"
                chosenCaptureFormat == ImageFormat.YUV_420_888 -> "YUV ${chosenCaptureSize?.label}"
                else -> "JPEG ${chosenCaptureSize?.label}"
            }
            val zslLabel = when {
                tele5xProfile?.rawTemplateUntouched == true -> "Brut(Template)"
                !node.supportsZslControl -> "N/A"
                tele5xProfile == null -> "OFF"
                tele5xProfile.forceZslOff -> "OFF(forcé)"
                else -> "Défaut HAL"
            }
            val oisLabel = when {
                tele5xProfile?.rawTemplateUntouched == true -> "Brut(Template)"
                !node.hasOis -> "N/A"
                tele5xProfile?.forceOisOn == false -> "OFF"
                tele5xProfile?.forceOisOn == true || tele5xProfile == null -> "ON"
                else -> "Défaut"
            }
            val fpsLabel = builtPreviewRequest.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)?.let { "${it.lower}..${it.upper}" } ?: "Auto"

            val totalSetupMs = SystemClock.elapsedRealtime() - openStartMs
            onLog(
                logEntry(
                    node.id,
                    LogLevel.INFO,
                    "Session configurée (${sessionElapsedMs}ms, total=${totalSetupMs}ms): $surfaceLabel | Preview=${previewSize.label} | Capture=$captureLabel | OIS=$oisLabel | FPS=[$fpsLabel] | ZSL=$zslLabel | Attente 1ère trame…",
                ),
            )
            onSessionState(SessionVisualState.Streaming(node.id, previewSize))
            Result.success(currentGen to previewSize)
        } catch (t: Throwable) {
            closeInternalLocked(onLog)
            val idInt = node.id.toIntOrNull() ?: -1
            val detail = if (idInt >= 6 && t.message?.contains("onConfigureFailed") == true) {
                "Caméra logique Xiaomi (#${node.id}) refusée en mode Camera2 standard (nécessite opmode propriétaire MIUI)."
            } else {
                "${t::class.java.simpleName}: ${t.message ?: "échec ouverture"}"
            }
            onLog(logEntry(node.id, LogLevel.ERROR, detail))
            onSessionState(SessionVisualState.Error(node.id, "Échec ouverture ID ${node.id}", detail))
            Result.failure(t)
        }
    }

    suspend fun captureStillJpeg(
        displayRotation: Int,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CapturedPhoto> = cameraMutex.withLock {
        val device = activeDevice
        val session = activeSession
        val reader = activeImageReader
        val node = activeNode
        val chars = activeCharacteristics

        if (device == null || session == null || node == null || chars == null) {
            return@withLock Result.failure(IllegalStateException("Aucune session caméra active"))
        }
        if (reader == null) {
            return@withLock Result.failure(IllegalStateException("Capture désactivée en mode Preview seul"))
        }

        return@withLock try {
            val imageBytesDeferred = CompletableDeferred<ByteArray>()
            pendingCaptureDeferred = imageBytesDeferred
            val jpegOrientation = computeJpegOrientation(chars, displayRotation)

            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val bytes = if (img.format == ImageFormat.YUV_420_888) {
                        encodeYuvImageToJpeg(img, jpegOrientation)
                    } else {
                        val buffer = img.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    }
                    imageBytesDeferred.complete(bytes)
                } catch (t: Throwable) {
                    imageBytesDeferred.completeExceptionally(t)
                } finally {
                    img.close()
                }
            }, cameraHandler)

            val captureBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(reader.surface),
                tele5xProfile = activeTeleProfile,
            )

            if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_ORIENTATION.name)) {
                captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            }
            if (activeSupportedRequestKeys.contains(CaptureRequest.JPEG_QUALITY.name)) {
                captureBuilder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            }

            session.capture(captureBuilder.build(), null, cameraHandler)
            val bytes = withTimeout(6000L) { imageBytesDeferred.await() }
            pendingCaptureDeferred = null

            val savedUri = MediaStorageHelper.saveJpegCapture(
                context = context,
                jpegBytes = bytes,
                cameraId = node.id,
                badge = node.shortBadge,
            ).getOrThrow()

            val sizeLabel = activeCaptureSize?.label ?: "${reader.width}×${reader.height}"
            val formatTag = if (reader.imageFormat == ImageFormat.YUV_420_888) "YUV→JPEG" else "JPEG"
            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "$formatTag capturé ($sizeLabel, ${bytes.size / 1024} Ko, rot=$jpegOrientation°)",
                ),
            )
            Result.success(
                CapturedPhoto(
                    uri = savedUri,
                    cameraId = node.id,
                    resolutionLabel = sizeLabel,
                    byteSize = bytes.size,
                ),
            )
        } catch (t: Throwable) {
            pendingCaptureDeferred = null
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec capture: ${t.message}"))
            Result.failure(t)
        }
    }

    private fun encodeYuvImageToJpeg(image: Image, rotationDegrees: Int): ByteArray {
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
        if (yRowStride == width && yPixelStride == 1) {
            yBuffer.get(nv21, 0, ySize)
            pos = ySize
        } else {
            val row = ByteArray(yRowStride)
            for (r in 0 until height) {
                yBuffer.position(r * yRowStride)
                val toRead = minOf(yRowStride, yBuffer.remaining())
                yBuffer.get(row, 0, toRead)
                if (yPixelStride == 1) {
                    System.arraycopy(row, 0, nv21, pos, width)
                    pos += width
                } else {
                    for (c in 0 until width) {
                        nv21[pos++] = row[c * yPixelStride]
                    }
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vBuffer = vPlane.buffer
        val uBuffer = uPlane.buffer
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uPixelStride = uPlane.pixelStride

        for (r in 0 until chromaHeight) {
            for (c in 0 until chromaWidth) {
                val vIdx = r * vRowStride + c * vPixelStride
                val uIdx = r * uRowStride + c * uPixelStride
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
        val device = activeDevice ?: return@withLock false
        val session = activeSession ?: return@withLock false
        val previewSurface = activePreviewSurface ?: return@withLock false
        val node = activeNode ?: return@withLock false
        val chars = activeCharacteristics ?: return@withLock false

        val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        if (maxAfRegions <= 0 || node.minFocusDistance <= 0f) {
            onLog(logEntry(node.id, LogLevel.INFO, "Mise au point tactile ignorée (objectif à focale fixe)."))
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

            val triggerBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(previewSurface),
                tele5xProfile = activeTeleProfile,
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
            onLog(logEntry(node.id, LogLevel.INFO, "AF déclenché (${(normX * 100).roundToInt()}%, ${(normY * 100).roundToInt()}%)"))

            delay(150L)
            val resumeBuilder = buildSafeRequest(
                device = device,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = activeSupportedRequestKeys,
                chars = chars,
                targets = listOf(previewSurface),
                tele5xProfile = activeTeleProfile,
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS.name)) {
                resumeBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            }
            session.setRepeatingRequest(resumeBuilder.build(), activeRepeatingCallback, cameraHandler)
            true
        }.getOrElse {
            onLog(logEntry(node.id, LogLevel.WARN, "AF tactile non supporté sur cet ID: ${it.message}"))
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
        runCatching { activeSession?.close() }
        runCatching { activeDevice?.close() }
        runCatching { activeImageReader?.close() }
        runCatching { activeRawImageReader?.close() }
        if (ownsPreviewSurface) {
            runCatching { activePreviewSurface?.release() }
        }
        activeSession = null
        activeDevice = null
        activeImageReader = null
        activeRawImageReader = null
        activePreviewSurface = null
        ownsPreviewSurface = false
        activeRepeatingCallback = null
        cameraThread.quitSafely()
    }

    private suspend fun closeInternalLocked(onLog: ((SessionLogEntry) -> Unit)? = null): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            pendingCaptureDeferred?.cancel()
            pendingCaptureDeferred = null

            val prevId = activeNode?.id ?: "-"
            val session = activeSession
            val reader = activeImageReader
            val rawReader = activeRawImageReader
            val surface = activePreviewSurface
            val shouldReleaseSurface = ownsPreviewSurface
            val device = activeDevice
            val closedDeferred = activeClosedDeferred

            activeSession = null
            activeImageReader = null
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

            val hadDevice = device != null
            if (!hadDevice && session == null && reader == null && rawReader == null && !shouldReleaseSurface) {
                return@withContext false
            }

            if (hadDevice) {
                onLog?.invoke(
                    logEntry(
                        prevId,
                        LogLevel.INFO,
                        "Fermeture ID $prevId en cours (stopRepeating/abortCaptures/device.close)…",
                    ),
                )
            }

            val closeStart = SystemClock.elapsedRealtime()
            var stopRepMs = 0L
            var abortCapMs = 0L
            if (session != null) {
                val t0 = SystemClock.elapsedRealtime()
                runCatching { session.stopRepeating() }
                stopRepMs = SystemClock.elapsedRealtime() - t0
                val tAbort = SystemClock.elapsedRealtime()
                runCatching { session.abortCaptures() }
                abortCapMs = SystemClock.elapsedRealtime() - tAbort
            }

            var devCloseCallMs = 0L
            var onClosedWaitMs = 0L
            var onClosedTimedOut = false
            if (device != null) {
                val t1 = SystemClock.elapsedRealtime()
                runCatching { device.close() }
                devCloseCallMs = SystemClock.elapsedRealtime() - t1
                if (closedDeferred != null) {
                    val t2 = SystemClock.elapsedRealtime()
                    onClosedTimedOut = withTimeoutOrNull(3500L) { closedDeferred.await() } == null
                    onClosedWaitMs = SystemClock.elapsedRealtime() - t2
                }
            }

            runCatching { session?.close() }
            runCatching { reader?.close() }
            runCatching { rawReader?.close() }
            if (shouldReleaseSurface) {
                runCatching { surface?.release() }
            }

            val totalMs = SystemClock.elapsedRealtime() - closeStart
            if (hadDevice) {
                val level = if (totalMs > 1200L || onClosedTimedOut) LogLevel.WARN else LogLevel.INFO
                onLog?.invoke(
                    logEntry(
                        prevId,
                        level,
                        "Fermeture ID $prevId terminée en ${totalMs}ms (stopRep=${stopRepMs}ms, abortCap=${abortCapMs}ms, devClose=${devCloseCallMs}ms, onClosed=${onClosedWaitMs}ms${if (onClosedTimedOut) ", TIMEOUT" else ""})",
                    ),
                )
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
                onLog(logEntry(cameraId, LogLevel.ERROR, "Session.onConfigureFailed (+${dt}ms)"))
                deferred.completeExceptionally(
                    IllegalStateException("Configuration de session refusée par le HAL (onConfigureFailed)"),
                )
            }

            override fun onActive(session: CameraCaptureSession) {
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onActive"))
            }

            override fun onReady(session: CameraCaptureSession) {
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onReady"))
            }

            override fun onCaptureQueueEmpty(session: CameraCaptureSession) {
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onCaptureQueueEmpty"))
            }

            override fun onSurfacePrepared(session: CameraCaptureSession, surface: Surface) {
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onSurfacePrepared"))
            }

            override fun onClosed(session: CameraCaptureSession) {
                onLog(logEntry(cameraId, LogLevel.INFO, "Session.onClosed"))
            }
        }

        if (!useLegacyCreateSession && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val configs = outputs.map { OutputConfiguration(it) }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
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
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(template)
        targets.forEach { builder.addTarget(it) }

        if (tele5xProfile?.rawTemplateUntouched == true) {
            return builder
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
        } else {
            TucanaRoleClassifier.selectSafeAfMode(node.availableAfModes, node.minFocusDistance)
        }
        if (afMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AF_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        val aeMode = TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
        if (aeMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AE_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val safeFps = selectSafeFpsRange(
            ranges = fpsRanges,
            preferFixed30Fps = tele5xProfile?.preferFixed30Fps == true,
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

        return builder
    }

    private fun summarizeCaptureRequest(req: CaptureRequest): String {
        val ctrl = req.get(CaptureRequest.CONTROL_MODE)
        val af = req.get(CaptureRequest.CONTROL_AF_MODE)
        val ae = req.get(CaptureRequest.CONTROL_AE_MODE)
        val awb = req.get(CaptureRequest.CONTROL_AWB_MODE)
        val fps = req.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)?.let { "${it.lower}..${it.upper}" } ?: "null"
        val zsl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) req.get(CaptureRequest.CONTROL_ENABLE_ZSL) else null
        val ois = req.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)
        val vidStab = req.get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)
        val scene = req.get(CaptureRequest.CONTROL_SCENE_MODE)
        val face = req.get(CaptureRequest.STATISTICS_FACE_DETECT_MODE)
        val crop = req.get(CaptureRequest.SCALER_CROP_REGION)
        return "CTRL=$ctrl AF=$af AE=$ae AWB=$awb FPS=$fps ZSL=$zsl OIS=$ois VID_STAB=$vidStab SCENE=$scene FACE=$face CROP=${crop?.toShortString() ?: "null"}"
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
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "Capteur déjà utilisé (resource_cost=98)"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "Limite matérielle de caméras actives atteinte"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "Caméra désactivée par stratégie système"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "Erreur fatale du périphérique CamX"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "Service cameraserver indisponible"
        else -> "Code erreur inconnu ($error)"
    }

    private fun logEntry(cameraId: String, level: LogLevel, message: String): SessionLogEntry {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        return SessionLogEntry(time, cameraId, level, message)
    }
}

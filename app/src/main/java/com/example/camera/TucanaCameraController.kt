package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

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

    private var activeDevice: CameraDevice? = null
    private var activeSession: CameraCaptureSession? = null
    private var activeImageReader: ImageReader? = null
    private var activePreviewSurface: Surface? = null
    private var activeNode: CameraNodeInfo? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeSupportedRequestKeys: Set<String> = emptySet()
    private var activeClosedDeferred: CompletableDeferred<Unit>? = null
    private var pendingCaptureDeferred: CompletableDeferred<ByteArray>? = null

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
                logs += logEntry(
                    id,
                    LogLevel.INFO,
                    "Détecté ($sourceTag): ${node.displayName} [${node.hardwareLevel}, Preview=${node.selectedPreviewSize?.label ?: "—"}, JPEG=${node.selectedCaptureSize?.label ?: "—"}]",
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
            logs += logEntry("-", LogLevel.SUCCESS, "${discovered.size} IDs caméra inventoriés avec succès.")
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

        val selectedPreview = TucanaRoleClassifier.selectSafePreviewSize(previewSizes)
        val selectedCapture = TucanaRoleClassifier.selectSafeJpegSize(jpegSizes)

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
            physicalCameraIds = physicalIds,
            maxDigitalZoom = maxDigitalZoom,
            zoomRatioRange = zoomRange,
            selectedPreviewSize = selectedPreview,
            selectedCaptureSize = selectedCapture,
            availablePreviewSizes = previewSizes,
            availableJpegSizes = jpegSizes,
            capabilities = capabilities,
            availableAfModes = afModes,
            availableAeModes = aeModes,
            vendorKeyCount = vendorKeys.size,
            vendorKeySample = vendorKeys.take(12),
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun openCamera(
        node: CameraNodeInfo,
        surfaceTexture: SurfaceTexture,
        onTelemetry: (LiveTelemetry) -> Unit,
        onSessionState: (SessionVisualState) -> Unit,
        onLog: (SessionLogEntry) -> Unit,
    ): Result<CameraSize> = cameraMutex.withLock {
        val currentGen = generation.incrementAndGet()
        onSessionState(SessionVisualState.Opening(node.id))
        onLog(logEntry(node.id, LogLevel.INFO, "Fermeture session précédente et ouverture ID ${node.id}…"))

        val closedPrevious = closeInternalLocked()
        if (closedPrevious) {
            delay(140L)
        }

        val previewSize = node.selectedPreviewSize
        val captureSize = node.selectedCaptureSize ?: previewSize
        if (previewSize == null || captureSize == null) {
            val msg = "Aucune résolution SurfaceTexture/JPEG compatible exposée par l'ID ${node.id}"
            onLog(logEntry(node.id, LogLevel.ERROR, msg))
            onSessionState(SessionVisualState.Error(node.id, "Flux non supporté", msg))
            return@withLock Result.failure(IllegalStateException(msg))
        }

        return@withLock try {
            val chars = cameraManager.getCameraCharacteristics(node.id)
            val requestKeySet = runCatching {
                chars.availableCaptureRequestKeys.map { it.name }.toSet()
            }.getOrDefault(emptySet())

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

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(surfaceTexture)
            activePreviewSurface = previewSurface

            val imageReader = ImageReader.newInstance(
                captureSize.width,
                captureSize.height,
                ImageFormat.JPEG,
                2,
            )
            activeImageReader = imageReader

            val sessionParamRequest = buildSafeRequest(
                device = openedDevice,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = requestKeySet,
                chars = chars,
                targets = emptyList(),
            ).build()

            var previewOnlyMode = false
            val session = try {
                createSessionAwait(
                    device = openedDevice,
                    outputs = listOf(previewSurface, imageReader.surface),
                    sessionParameters = sessionParamRequest,
                )
            } catch (primaryErr: Throwable) {
                val idInt = node.id.toIntOrNull() ?: -1
                if (idInt >= 6 && generation.get() == currentGen) {
                    onLog(
                        logEntry(
                            node.id,
                            LogLevel.WARN,
                            "Session Preview+JPEG refusée sur ID logique ${node.id}, tentative Preview seul…",
                        ),
                    )
                    previewOnlyMode = true
                    runCatching { imageReader.close() }
                    activeImageReader = null
                    createSessionAwait(
                        device = openedDevice,
                        outputs = listOf(previewSurface),
                        sessionParameters = sessionParamRequest,
                    )
                } else {
                    throw primaryErr
                }
            }
            if (generation.get() != currentGen) {
                closeInternalLocked()
                return@withLock Result.failure(IllegalStateException("Session annulée"))
            }
            activeSession = session

            val previewRequest = buildSafeRequest(
                device = openedDevice,
                template = CameraDevice.TEMPLATE_PREVIEW,
                node = node,
                requestKeySet = requestKeySet,
                chars = chars,
                targets = listOf(previewSurface),
            )

            var lastTelemetryMs = 0L
            var frameCount = 0
            var fpsWindowStartMs = SystemClock.elapsedRealtime()
            var lastFps = 0f

            session.setRepeatingRequest(
                previewRequest.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        if (generation.get() != currentGen) return
                        frameCount++
                        val now = SystemClock.elapsedRealtime()
                        val elapsedFps = now - fpsWindowStartMs
                        if (elapsedFps >= 1000L) {
                            lastFps = (frameCount * 1000f) / elapsedFps.toFloat()
                            frameCount = 0
                            fpsWindowStartMs = now
                        }
                        if (now - lastTelemetryMs >= 180L) {
                            lastTelemetryMs = now
                            onTelemetry(extractTelemetry(result, lastFps, node.supportsZslControl))
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        if (generation.get() != currentGen) return
                        if (failure.reason != CaptureFailure.REASON_FLUSHED) {
                            onLog(logEntry(node.id, LogLevel.WARN, "Trame échouée (reason=${failure.reason})"))
                        }
                    }
                },
                cameraHandler,
            )

            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "Streaming actif: Preview=${previewSize.label}, JPEG=${if (previewOnlyMode) "N/A (Preview seul)" else captureSize.label}, ZSL=${if (node.supportsZslControl) "OFF" else "N/A"}",
                ),
            )
            onSessionState(SessionVisualState.Streaming(node.id, previewSize))
            Result.success(previewSize)
        } catch (t: Throwable) {
            closeInternalLocked()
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

        if (device == null || session == null || reader == null || node == null || chars == null) {
            return@withLock Result.failure(IllegalStateException("Aucune session caméra active"))
        }

        return@withLock try {
            val imageBytesDeferred = CompletableDeferred<ByteArray>()
            pendingCaptureDeferred = imageBytesDeferred

            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buffer = img.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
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
            )

            val jpegOrientation = computeJpegOrientation(chars, displayRotation)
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

            val sizeLabel = node.selectedCaptureSize?.label ?: "${reader.width}×${reader.height}"
            onLog(
                logEntry(
                    node.id,
                    LogLevel.SUCCESS,
                    "JPEG capturé ($sizeLabel, ${bytes.size / 1024} Ko, rot=$jpegOrientation°)",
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
            onLog(logEntry(node.id, LogLevel.ERROR, "Échec capture JPEG: ${t.message}"))
            Result.failure(t)
        }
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
            )
            if (activeSupportedRequestKeys.contains(CaptureRequest.CONTROL_AF_REGIONS.name)) {
                resumeBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            }
            session.setRepeatingRequest(resumeBuilder.build(), null, cameraHandler)
            true
        }.getOrElse {
            onLog(logEntry(node.id, LogLevel.WARN, "AF tactile non supporté sur cet ID: ${it.message}"))
            false
        }
    }

    suspend fun closeCamera(onStateReset: (() -> Unit)? = null) = cameraMutex.withLock {
        generation.incrementAndGet()
        closeInternalLocked()
        onStateReset?.invoke()
    }

    fun release() {
        generation.incrementAndGet()
        runCatching { activeSession?.close() }
        runCatching { activeDevice?.close() }
        runCatching { activeImageReader?.close() }
        runCatching { activePreviewSurface?.release() }
        activeSession = null
        activeDevice = null
        activeImageReader = null
        activePreviewSurface = null
        cameraThread.quitSafely()
    }

    private suspend fun closeInternalLocked(): Boolean = withContext(NonCancellable) {
        pendingCaptureDeferred?.cancel()
        pendingCaptureDeferred = null

        val session = activeSession
        val reader = activeImageReader
        val surface = activePreviewSurface
        val device = activeDevice
        val closedDeferred = activeClosedDeferred

        activeSession = null
        activeImageReader = null
        activePreviewSurface = null
        activeDevice = null
        activeClosedDeferred = null
        activeNode = null
        activeCharacteristics = null
        activeSupportedRequestKeys = emptySet()

        val hadDevice = device != null
        if (session != null) {
            runCatching { session.stopRepeating() }
        }

        // CRITICAL for QCOM CamX (especially ov08a10 Tele 5x OIS):
        // Close CameraDevice and wait for onClosed() BEFORE releasing output Surfaces/ImageReader,
        // and avoid abortCaptures() which triggers a 30s CamX OIS/IFE flush timeout.
        if (device != null) {
            runCatching { device.close() }
            if (closedDeferred != null) {
                withTimeoutOrNull(3500L) { closedDeferred.await() }
            }
        }

        runCatching { session?.close() }
        runCatching { reader?.close() }
        runCatching { surface?.release() }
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
        device: CameraDevice,
        outputs: List<Surface>,
        sessionParameters: CaptureRequest? = null,
    ): CameraCaptureSession {
        val deferred = CompletableDeferred<CameraCaptureSession>()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!deferred.complete(session)) {
                    session.close()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                deferred.completeExceptionally(
                    IllegalStateException("Configuration de session refusée par le HAL (onConfigureFailed)"),
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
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
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(template)
        targets.forEach { builder.addTarget(it) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            node.supportsZslControl &&
            requestKeySet.contains(CaptureRequest.CONTROL_ENABLE_ZSL.name)
        ) {
            builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
        }

        val afMode = TucanaRoleClassifier.selectSafeAfMode(node.availableAfModes, node.minFocusDistance)
        if (afMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AF_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        val aeMode = TucanaRoleClassifier.selectSafeAeMode(node.availableAeModes)
        if (aeMode != null && requestKeySet.contains(CaptureRequest.CONTROL_AE_MODE.name)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val safeFps = selectSafeFpsRange(fpsRanges)
        if (safeFps != null && requestKeySet.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE.name)) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, safeFps)
        }

        val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
        if (awbModes.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO) &&
            requestKeySet.contains(CaptureRequest.CONTROL_AWB_MODE.name)
        ) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        if (node.hasOis && requestKeySet.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE.name)) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON,
            )
        }

        return builder
    }

    private fun selectSafeFpsRange(ranges: List<Range<Int>>): Range<Int>? {
        if (ranges.isEmpty()) return null
        return ranges.firstOrNull { it.lower <= 15 && it.upper == 30 }
            ?: ranges.firstOrNull { it.upper == 30 }
            ?: ranges.firstOrNull()
    }

    private fun extractTelemetry(
        result: TotalCaptureResult,
        fps: Float,
        supportsZslControl: Boolean,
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
            zslDisabled = supportsZslControl,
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

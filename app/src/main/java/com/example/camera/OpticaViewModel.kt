package com.example.camera

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.CameraTestStatus
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.SessionVisualState
import com.example.camera.model.Tele5xProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PreviewSurfaceHandle(
    val token: Long,
    val key: String,
    val input: PreviewSurfaceInput,
)

data class FocusReticleState(
    val xPx: Float,
    val yPx: Float,
    val id: Long,
)

data class OpticaUiState(
    val hasCameraPermission: Boolean = false,
    val isDiscovering: Boolean = false,
    val cameras: List<CameraNodeInfo> = emptyList(),
    val selectedCameraId: String? = null,
    val lastRearCameraId: String = "0",
    val tele5xProfile: Tele5xProfile = Tele5xProfile.OPMODE_61444_LMC,
    val yuvFallbackBitmap: Bitmap? = null,
    val isClosingHal: Boolean = false,
    val sessionState: SessionVisualState = SessionVisualState.Idle,
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val isPipelineStalled: Boolean = false,
    val logs: List<SessionLogEntry> = emptyList(),
    val showGrid: Boolean = false,
    val showInspectorSheet: Boolean = false,
    val lastCapturedPhoto: CapturedPhoto? = null,
    val statusBannerMessage: String? = null,
    val captureFlashTick: Long = 0L,
    val focusReticle: FocusReticleState? = null,
    val activeLogPath: String = "Initialisation…",
    val isSafLogFolderBound: Boolean = false,
) {
    val selectedCamera: CameraNodeInfo?
        get() = cameras.firstOrNull { it.id == selectedCameraId }

    val effectivePreviewSize: CameraSize?
        get() {
            val cam = selectedCamera ?: return null
            return if (cam.id == "5") {
                TucanaRoleClassifier.resolvePreviewSize(cam, tele5xProfile)
            } else {
                cam.selectedPreviewSize
            }
        }

    val previewableCameras: List<CameraNodeInfo>
        get() = cameras.filter { it.supportsPreview }

    val rearLenses: List<CameraNodeInfo>
        get() {
            val rearCandidates = previewableCameras.filter {
                it.id != "1" && it.facing != CameraFacingKind.FRONT
            }
            val orderMap = REAR_LENS_DISPLAY_ORDER.withIndex().associate { it.value to it.index }
            return rearCandidates.sortedWith(
                compareBy(
                    { orderMap[it.id] ?: Int.MAX_VALUE },
                    { it.id.toIntOrNull() ?: Int.MAX_VALUE },
                ),
            )
        }

    val hasFrontCamera: Boolean
        get() = previewableCameras.any { it.id == "1" || it.facing == CameraFacingKind.FRONT }

    val isFrontCameraSelected: Boolean
        get() = selectedCamera?.let { it.id == "1" || it.facing == CameraFacingKind.FRONT }
            ?: (selectedCameraId == "1")

    val usesSurfaceView: Boolean
        get() = selectedCameraId == "5" && tele5xProfile.usesSurfaceView && !tele5xProfile.yuvOnlyPreview

    val surfaceInstanceKey: String
        get() = computeSurfaceKey(selectedCameraId, tele5xProfile)

    val canCaptureStill: Boolean
        get() = sessionState is SessionVisualState.Streaming &&
            !(selectedCameraId == "5" && tele5xProfile.previewOnly)

    companion object {
        private val REAR_LENS_DISPLAY_ORDER = listOf("3", "0", "2", "5", "4")

        fun computeSurfaceKey(cameraId: String?, tele5xProfile: Tele5xProfile): String {
            return if (cameraId == "5") "id5_${tele5xProfile.name}" else "std_texture"
        }
    }
}

class OpticaViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private val controller = TucanaCameraController(application.applicationContext)
    private val fileLogger = SessionFileLogger(application.applicationContext)
    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var tele5xWorkingProfile: Tele5xProfile? = prefs.getString(KEY_TELE5X_WORKING_PROFILE, null)
        ?.let { savedName -> Tele5xProfile.entries.firstOrNull { it.name == savedName } }
    private val tele5xFailedProfiles = mutableSetOf<Tele5xProfile>()

    private val _uiState = MutableStateFlow(
        OpticaUiState(
            tele5xProfile = tele5xWorkingProfile ?: Tele5xProfile.OPMODE_61444_LMC,
        ),
    )
    val uiState: StateFlow<OpticaUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val location = fileLogger.getActiveLocation()
            _uiState.update {
                it.copy(
                    activeLogPath = location,
                    isSafLogFolderBound = fileLogger.hasSafBinding(),
                )
            }
        }
    }

    private var currentSurfaceHandle: PreviewSurfaceHandle? = null
    private var currentDisplayRotation: Int = Surface.ROTATION_0
    private var isForegroundResumed: Boolean = true
    private var openJob: Job? = null
    private var closeJob: Job? = null
    private var closingBadgeJob: Job? = null
    private var watchdogJob: Job? = null
    private var reticleClearJob: Job? = null
    private var bannerClearJob: Job? = null

    fun updateDisplayRotation(rotation: Int) {
        currentDisplayRotation = rotation
    }

    fun onPermissionChanged(granted: Boolean) {
        val wasGranted = _uiState.value.hasCameraPermission
        _uiState.update { it.copy(hasCameraPermission = granted) }
        if (granted && (!wasGranted || _uiState.value.cameras.isEmpty())) {
            discoverCameras()
        }
    }

    fun discoverCameras() {
        if (_uiState.value.isDiscovering) return
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscovering = true) }
            val (discovered, discoveryLogs) = withContext(Dispatchers.IO) {
                controller.discoverCameras()
            }
            val currentSelected = _uiState.value.selectedCameraId
            val targetId = when {
                currentSelected != null && discovered.any { it.id == currentSelected && it.supportsPreview } -> currentSelected
                discovered.any { it.id == "0" && it.supportsPreview } -> "0"
                else -> discovered.firstOrNull { it.supportsPreview }?.id ?: discovered.firstOrNull()?.id
            }

            fileLogger.enqueue(discoveryLogs)
            _uiState.update { state ->
                val mergedLogs = (state.logs + discoveryLogs).takeLast(350)
                val targetIsRear = targetId != null && targetId != "1" &&
                    discovered.firstOrNull { it.id == targetId }?.facing != CameraFacingKind.FRONT
                state.copy(
                    isDiscovering = false,
                    cameras = discovered,
                    selectedCameraId = targetId,
                    lastRearCameraId = if (targetIsRear) targetId!! else state.lastRearCameraId,
                    logs = mergedLogs,
                )
            }
            val updatedPath = fileLogger.flushPending()
            _uiState.update { it.copy(activeLogPath = updatedPath) }

            val handle = currentSurfaceHandle
            val expectedKey = _uiState.value.surfaceInstanceKey
            if (targetId != null && isForegroundResumed && handle != null && handle.key == expectedKey) {
                openCameraId(targetId)
            }
        }
    }

    fun attachSurface(handle: PreviewSurfaceHandle) {
        val previous = currentSurfaceHandle
        val isDuplicateReady = previous != null &&
            previous.token == handle.token &&
            previous.key == handle.key
        currentSurfaceHandle = handle

        val state = _uiState.value
        val selected = state.selectedCameraId
        if (state.hasCameraPermission &&
            isForegroundResumed &&
            selected != null &&
            handle.key == state.surfaceInstanceKey
        ) {
            val activeSessionRunning = state.sessionState is SessionVisualState.Streaming ||
                (state.sessionState is SessionVisualState.Opening && openJob?.isActive == true)
            if (!isDuplicateReady || !activeSessionRunning) {
                openCameraId(selected)
            }
        }
    }

    fun detachSurface(token: Long) {
        val existing = currentSurfaceHandle ?: return
        if (existing.token != token) return
        currentSurfaceHandle = null
        if (existing.key != _uiState.value.surfaceInstanceKey) {
            return
        }
        openJob?.cancel()
        watchdogJob?.cancel()
        scheduleCloseCameraAsync(resetToIdleOnFinish = true)
    }

    fun onAppResumed() {
        isForegroundResumed = true
        val state = _uiState.value
        val selected = state.selectedCameraId
        val handle = currentSurfaceHandle
        if (state.hasCameraPermission &&
            handle != null &&
            handle.key == state.surfaceInstanceKey &&
            selected != null
        ) {
            val session = state.sessionState
            if (session is SessionVisualState.Idle || session is SessionVisualState.Error) {
                openCameraId(selected)
            }
        }
    }

    fun onAppPaused() {
        isForegroundResumed = false
        openJob?.cancel()
        watchdogJob?.cancel()
        scheduleCloseCameraAsync(resetToIdleOnFinish = true)
    }

    fun toggleFrontCamera() {
        val state = _uiState.value
        val frontId = state.previewableCameras.firstOrNull {
            it.id == "1" || it.facing == CameraFacingKind.FRONT
        }?.id ?: return
        if (state.isFrontCameraSelected) {
            val rearFallback = state.rearLenses.firstOrNull { it.id == state.lastRearCameraId }?.id
                ?: state.rearLenses.firstOrNull { it.id == "0" }?.id
                ?: state.rearLenses.firstOrNull()?.id
                ?: return
            selectCamera(rearFallback)
        } else {
            selectCamera(frontId)
        }
    }

    fun selectCamera(cameraId: String) {
        if (!_uiState.value.hasCameraPermission) return
        val currentState = _uiState.value
        if (cameraId == currentState.selectedCameraId &&
            (currentState.sessionState is SessionVisualState.Streaming ||
                currentState.sessionState is SessionVisualState.Opening)
        ) {
            return
        }
        val oldKey = currentState.surfaceInstanceKey
        val newKey = OpticaUiState.computeSurfaceKey(cameraId, currentState.tele5xProfile)
        val isRear = cameraId != "1" &&
            currentState.cameras.firstOrNull { it.id == cameraId }?.facing != CameraFacingKind.FRONT

        if (cameraId == "5") {
            tele5xFailedProfiles.clear()
        }

        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
                lastRearCameraId = if (isRear) cameraId else it.lastRearCameraId,
                yuvFallbackBitmap = null,
                telemetry = LiveTelemetry(),
                focusReticle = null,
                isPipelineStalled = false,
            )
        }
        if (newKey == oldKey) {
            val handle = currentSurfaceHandle
            if (isForegroundResumed && handle != null && handle.key == newKey) {
                openCameraId(cameraId)
            }
        } else {
            openJob?.cancel()
            watchdogJob?.cancel()
            _uiState.update { it.copy(sessionState = SessionVisualState.Opening(cameraId)) }
            scheduleCloseCameraAsync(resetToIdleOnFinish = false)
        }
    }

    fun retryCurrentCamera() {
        val selected = _uiState.value.selectedCameraId ?: return
        if (selected == "5") {
            tele5xFailedProfiles.clear()
        }
        _uiState.update { it.copy(isPipelineStalled = false) }
        openCameraId(selected)
    }

    private fun switchTele5xSilently(nextProfile: Tele5xProfile) {
        val currentState = _uiState.value
        if (currentState.selectedCameraId != "5" || nextProfile == currentState.tele5xProfile) return
        openJob?.cancel()
        watchdogJob?.cancel()
        _uiState.update {
            it.copy(
                tele5xProfile = nextProfile,
                yuvFallbackBitmap = null,
                telemetry = LiveTelemetry(),
                focusReticle = null,
                isPipelineStalled = false,
                sessionState = SessionVisualState.Opening("5"),
            )
        }
        appendLog(
            SessionLogEntry(
                timestamp = nowTimestamp(),
                cameraId = "5",
                level = LogLevel.INFO,
                message = "Bascule silencieuse ID 5 vers profil éprouvé : ${nextProfile.shortLabel}",
            ),
        )
        scheduleCloseCameraAsync(resetToIdleOnFinish = false)
    }

    private fun scheduleCloseCameraAsync(resetToIdleOnFinish: Boolean) {
        val previousClose = closeJob
        closingBadgeJob?.cancel()
        closingBadgeJob = viewModelScope.launch {
            delay(750L)
            _uiState.update { it.copy(isClosingHal = true) }
        }
        closeJob = viewModelScope.launch(Dispatchers.IO) {
            previousClose?.join()
            controller.closeCamera(onLog = { entry -> appendLog(entry) }) { closedGen ->
                closingBadgeJob?.cancel()
                val shouldReset = resetToIdleOnFinish &&
                    controller.currentGeneration() == closedGen &&
                    openJob?.isActive != true
                _uiState.update { state ->
                    state.copy(
                        isClosingHal = false,
                        yuvFallbackBitmap = if (shouldReset) null else state.yuvFallbackBitmap,
                        sessionState = if (shouldReset) SessionVisualState.Idle else state.sessionState,
                        isPipelineStalled = if (shouldReset) false else state.isPipelineStalled,
                    )
                }
            }
        }
    }

    private fun openCameraId(cameraId: String) {
        val handle = currentSurfaceHandle ?: return
        val stateSnapshot = _uiState.value
        if (handle.key != stateSnapshot.surfaceInstanceKey) return
        val node = stateSnapshot.cameras.firstOrNull { it.id == cameraId } ?: return
        val profileForNode = if (cameraId == "5") stateSnapshot.tele5xProfile else null

        openJob?.cancel()
        watchdogJob?.cancel()
        openJob = viewModelScope.launch {
            closeJob?.join()
            if (!isForegroundResumed) return@launch
            val latestHandle = currentSurfaceHandle ?: return@launch
            val latestState = _uiState.value
            if (latestHandle.key != latestState.surfaceInstanceKey || latestState.selectedCameraId != cameraId) {
                return@launch
            }
            closingBadgeJob?.cancel()
            _uiState.update {
                it.copy(
                    isClosingHal = false,
                    isPipelineStalled = false,
                    yuvFallbackBitmap = null,
                )
            }
            updateNodeStatus(cameraId, CameraTestStatus.OPENING, error = null)

            val result = withContext(Dispatchers.IO) {
                controller.openCamera(
                    node = node,
                    surfaceInput = latestHandle.input,
                    tele5xProfile = profileForNode,
                    displayRotation = currentDisplayRotation,
                    onPreviewBitmap = { bmp ->
                        _uiState.update { it.copy(yuvFallbackBitmap = bmp) }
                    },
                    onTelemetry = { telemetry ->
                        if (cameraId == "5" &&
                            profileForNode != null &&
                            telemetry.completedFrames > 0L &&
                            tele5xWorkingProfile != profileForNode
                        ) {
                            tele5xWorkingProfile = profileForNode
                            prefs.edit().putString(KEY_TELE5X_WORKING_PROFILE, profileForNode.name).apply()
                        }
                        _uiState.update { state ->
                            state.copy(
                                telemetry = telemetry,
                                isPipelineStalled = false,
                                isClosingHal = false,
                            )
                        }
                    },
                    onSessionState = { visualState ->
                        _uiState.update { it.copy(sessionState = visualState, isClosingHal = false) }
                    },
                    onLog = { entry -> appendLog(entry) },
                )
            }

            result.onSuccess { (openGen, _) ->
                val existingStatus = _uiState.value.cameras.firstOrNull { it.id == cameraId }?.testStatus
                val nextStatus = if (existingStatus == CameraTestStatus.CAPTURE_OK) {
                    CameraTestStatus.CAPTURE_OK
                } else {
                    CameraTestStatus.STREAMING_OK
                }
                updateNodeStatus(cameraId, nextStatus, error = null)
                startFrameStallWatchdog(cameraId, openGen, profileForNode)
            }.onFailure { err ->
                if (err is CancellationException) return@onFailure
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = err.message ?: err::class.java.simpleName,
                )
                if (cameraId == "5" && profileForNode != null) {
                    trySilentFallbackForId5(profileForNode)
                }
            }
        }
    }

    private fun startFrameStallWatchdog(
        cameraId: String,
        openGen: Long,
        profileForNode: Tele5xProfile?,
    ) {
        watchdogJob?.cancel()
        watchdogJob = viewModelScope.launch {
            val waitMs = 2400L
            delay(waitMs)
            val counters = controller.currentFrameCounters(openGen) ?: return@launch
            val (started, completed) = counters
            if (completed == 0L) {
                appendLog(
                    SessionLogEntry(
                        timestamp = nowTimestamp(),
                        cameraId = cameraId,
                        level = LogLevel.ERROR,
                        message = "PIPELINE FIGÉ : 0 trame reçue en ${waitMs}ms (SOF=$started).",
                    ),
                )
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = "Pipeline figé (0 trame reçue en 2.4s)",
                )
                _uiState.update { it.copy(isPipelineStalled = true) }

                if (cameraId == "5" && profileForNode != null && trySilentFallbackForId5(profileForNode)) {
                    return@launch
                }

                showTemporaryBanner("Capteur ID $cameraId indisponible — réessayez")
            } else {
                if (cameraId == "5" && profileForNode != null && tele5xWorkingProfile != profileForNode) {
                    tele5xWorkingProfile = profileForNode
                    prefs.edit().putString(KEY_TELE5X_WORKING_PROFILE, profileForNode.name).apply()
                }
                delay(2500L)
                val nextCounters = controller.currentFrameCounters(openGen) ?: return@launch
                if (nextCounters.second == completed) {
                    appendLog(
                        SessionLogEntry(
                            timestamp = nowTimestamp(),
                            cameraId = cameraId,
                            level = LogLevel.WARN,
                            message = "Flux gelé après $completed trames (aucune nouvelle trame depuis 2.5s)",
                        ),
                    )
                    _uiState.update { it.copy(isPipelineStalled = true) }
                }
            }
        }
    }

    private fun trySilentFallbackForId5(failedProfile: Tele5xProfile): Boolean {
        tele5xFailedProfiles.add(failedProfile)
        val fallback = Tele5xProfile.entries.firstOrNull { it !in tele5xFailedProfiles } ?: return false
        switchTele5xSilently(fallback)
        return true
    }

    fun capturePhoto(displayRotation: Int = Surface.ROTATION_0) {
        val stateSnapshot = _uiState.value
        if (stateSnapshot.sessionState !is SessionVisualState.Streaming) return
        val selected = stateSnapshot.selectedCamera ?: return
        if (!stateSnapshot.canCaptureStill) return

        viewModelScope.launch {
            _uiState.update { it.copy(sessionState = SessionVisualState.Capturing(selected.id)) }
            val result = withContext(Dispatchers.IO) {
                controller.captureStillJpeg(displayRotation) { entry -> appendLog(entry) }
            }

            val previewSize = _uiState.value.effectivePreviewSize ?: selected.selectedPreviewSize
            _uiState.update { state ->
                val restoredState = if (previewSize != null && state.sessionState is SessionVisualState.Capturing) {
                    SessionVisualState.Streaming(selected.id, previewSize)
                } else {
                    state.sessionState
                }
                state.copy(sessionState = restoredState)
            }

            result.onSuccess { photo ->
                _uiState.update { state ->
                    state.copy(
                        lastCapturedPhoto = photo,
                        captureFlashTick = state.captureFlashTick + 1L,
                        cameras = state.cameras.map { cam ->
                            if (cam.id == selected.id) {
                                cam.copy(
                                    testStatus = CameraTestStatus.CAPTURE_OK,
                                    lastCaptureUri = photo.uri,
                                    lastError = null,
                                )
                            } else {
                                cam
                            }
                        },
                    )
                }
            }.onFailure { err ->
                showTemporaryBanner("Échec capture : ${err.message}")
            }
        }
    }

    fun onTapToFocus(normX: Float, normY: Float, viewX: Float, viewY: Float) {
        if (_uiState.value.sessionState !is SessionVisualState.Streaming) return
        val reticleId = System.currentTimeMillis()
        _uiState.update { it.copy(focusReticle = FocusReticleState(viewX, viewY, reticleId)) }
        reticleClearJob?.cancel()
        reticleClearJob = viewModelScope.launch {
            delay(1300L)
            _uiState.update { state ->
                if (state.focusReticle?.id == reticleId) state.copy(focusReticle = null) else state
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            controller.triggerTapToFocus(normX, normY) { entry -> appendLog(entry) }
        }
    }

    fun toggleGrid() {
        _uiState.update { it.copy(showGrid = !it.showGrid) }
    }

    fun setInspectorOpen(open: Boolean) {
        _uiState.update { it.copy(showInspectorSheet = open) }
    }

    fun dismissBanner() {
        bannerClearJob?.cancel()
        _uiState.update { it.copy(statusBannerMessage = null) }
    }

    fun buildReportText(): String {
        val state = _uiState.value
        return TucanaRoleClassifier.buildDiagnosticReport(
            packageName = getApplication<Application>().packageName,
            cameras = state.cameras,
            logs = state.logs,
        )
    }

    fun prepareShareReport(onReady: (Uri) -> Unit) {
        viewModelScope.launch {
            val report = buildReportText()
            val result = MediaStorageHelper.writeTempDiagnosticReport(
                context = getApplication(),
                reportText = report,
            )
            result.onSuccess { uri ->
                onReady(uri)
            }.onFailure { err ->
                appendLog(
                    SessionLogEntry(
                        timestamp = "EXPORT",
                        cameraId = "-",
                        level = LogLevel.ERROR,
                        message = "Échec création fichier rapport: ${err.message}",
                    ),
                )
                showTemporaryBanner("Erreur export rapport : ${err.message}")
            }
        }
    }

    private fun updateNodeStatus(cameraId: String, status: CameraTestStatus, error: String?) {
        _uiState.update { state ->
            state.copy(
                cameras = state.cameras.map { cam ->
                    if (cam.id == cameraId) {
                        cam.copy(testStatus = status, lastError = error)
                    } else {
                        cam
                    }
                },
            )
        }
    }

    fun getSuggestedLogFolderUri(): Uri? = fileLogger.getInitialSafSuggestedUri()

    fun bindLogFolder(treeUri: Uri) {
        viewModelScope.launch {
            val updatedPath = fileLogger.bindSafTreeUri(treeUri)
            _uiState.update {
                it.copy(
                    activeLogPath = updatedPath,
                    isSafLogFolderBound = fileLogger.hasSafBinding(),
                )
            }
            showTemporaryBanner("Dossier log lié : $updatedPath")
        }
    }

    private fun appendLog(entry: SessionLogEntry) {
        fileLogger.enqueue(listOf(entry))
        _uiState.update { state ->
            state.copy(logs = (state.logs + entry).takeLast(350))
        }
        viewModelScope.launch(Dispatchers.IO) {
            val updatedPath = fileLogger.flushPending()
            _uiState.update { it.copy(activeLogPath = updatedPath) }
        }
    }

    private fun showTemporaryBanner(message: String) {
        _uiState.update { it.copy(statusBannerMessage = message) }
        bannerClearJob?.cancel()
        bannerClearJob = viewModelScope.launch {
            delay(2600L)
            _uiState.update { it.copy(statusBannerMessage = null) }
        }
    }

    private fun nowTimestamp(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    override fun onCleared() {
        openJob?.cancel()
        closeJob?.cancel()
        closingBadgeJob?.cancel()
        watchdogJob?.cancel()
        controller.release()
        super.onCleared()
    }

    companion object {
        private const val PREFS_NAME = "optica_prefs"
        private const val KEY_TELE5X_WORKING_PROFILE = "tele5x_working_profile"
    }
}

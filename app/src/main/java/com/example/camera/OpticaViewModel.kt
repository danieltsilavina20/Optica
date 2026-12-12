package com.example.camera

import android.app.Application
import android.net.Uri
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraTestStatus
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.SessionVisualState
import com.example.camera.model.Tele5xProfile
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
    val tele5xProfile: Tele5xProfile = Tele5xProfile.LMC_YUV_SURFACEVIEW,
    val sessionState: SessionVisualState = SessionVisualState.Idle,
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val isPipelineStalled: Boolean = false,
    val logs: List<SessionLogEntry> = emptyList(),
    val showGrid: Boolean = true,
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

    val previewableCameras: List<CameraNodeInfo>
        get() = cameras.filter { it.supportsPreview }

    val usesSurfaceView: Boolean
        get() = selectedCameraId == "5" && tele5xProfile.usesSurfaceView

    val surfaceInstanceKey: String
        get() = computeSurfaceKey(selectedCameraId, tele5xProfile)

    val canCaptureStill: Boolean
        get() = sessionState is SessionVisualState.Streaming &&
            !(selectedCameraId == "5" && tele5xProfile.previewOnly)

    companion object {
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

    private val _uiState = MutableStateFlow(OpticaUiState())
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
    private var isForegroundResumed: Boolean = true
    private var openJob: Job? = null
    private var watchdogJob: Job? = null
    private var reticleClearJob: Job? = null
    private var bannerClearJob: Job? = null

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
                currentSelected != null && discovered.any { it.id == currentSelected } -> currentSelected
                discovered.any { it.id == "0" && it.supportsPreview } -> "0"
                else -> discovered.firstOrNull { it.supportsPreview }?.id ?: discovered.firstOrNull()?.id
            }

            _uiState.update { state ->
                val mergedLogs = (state.logs + discoveryLogs).takeLast(250)
                state.copy(
                    isDiscovering = false,
                    cameras = discovered,
                    selectedCameraId = targetId,
                    logs = mergedLogs,
                )
            }
            val updatedPath = fileLogger.appendEntries(discoveryLogs)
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
                state.sessionState is SessionVisualState.Opening
            if (!isDuplicateReady || !activeSessionRunning) {
                openCameraId(selected)
            }
        }
    }

    fun detachSurface(token: Long) {
        val existing = currentSurfaceHandle ?: return
        if (existing.token != token) return
        currentSurfaceHandle = null
        openJob?.cancel()
        watchdogJob?.cancel()
        viewModelScope.launch {
            controller.closeCamera(onLog = { entry -> appendLog(entry) }) {
                _uiState.update {
                    it.copy(
                        sessionState = SessionVisualState.Idle,
                        isPipelineStalled = false,
                    )
                }
            }
        }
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
        viewModelScope.launch {
            controller.closeCamera(onLog = { entry -> appendLog(entry) }) {
                _uiState.update {
                    it.copy(
                        sessionState = SessionVisualState.Idle,
                        isPipelineStalled = false,
                    )
                }
            }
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
        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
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
            viewModelScope.launch {
                controller.closeCamera(onLog = { entry -> appendLog(entry) }) {
                    _uiState.update { it.copy(sessionState = SessionVisualState.Idle) }
                }
            }
        }
    }

    fun selectTele5xProfile(profile: Tele5xProfile) {
        val currentState = _uiState.value
        if (profile == currentState.tele5xProfile) return
        openJob?.cancel()
        watchdogJob?.cancel()
        _uiState.update {
            it.copy(
                tele5xProfile = profile,
                telemetry = LiveTelemetry(),
                focusReticle = null,
                isPipelineStalled = false,
            )
        }
        appendLog(
            SessionLogEntry(
                timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()),
                cameraId = "5",
                level = LogLevel.INFO,
                message = "Profil ID 5 sélectionné : ${profile.shortLabel} (${profile.description})",
            ),
        )
        viewModelScope.launch {
            controller.closeCamera(onLog = { entry -> appendLog(entry) }) {
                _uiState.update { it.copy(sessionState = SessionVisualState.Idle) }
            }
        }
    }

    fun retryCurrentCamera() {
        val selected = _uiState.value.selectedCameraId ?: return
        _uiState.update { it.copy(isPipelineStalled = false) }
        openCameraId(selected)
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
            updateNodeStatus(cameraId, CameraTestStatus.OPENING, error = null)
            _uiState.update { it.copy(isPipelineStalled = false) }
            val result = withContext(Dispatchers.IO) {
                controller.openCamera(
                    node = node,
                    surfaceInput = handle.input,
                    tele5xProfile = profileForNode,
                    onTelemetry = { telemetry ->
                        _uiState.update { it.copy(telemetry = telemetry, isPipelineStalled = false) }
                    },
                    onSessionState = { visualState ->
                        _uiState.update { it.copy(sessionState = visualState) }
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
                startFrameStallWatchdog(cameraId, openGen)
            }.onFailure { err ->
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = err.message ?: err::class.java.simpleName,
                )
            }
        }
    }

    private fun startFrameStallWatchdog(cameraId: String, openGen: Long) {
        watchdogJob?.cancel()
        watchdogJob = viewModelScope.launch {
            delay(2500L)
            val counters = controller.currentFrameCounters(openGen) ?: return@launch
            val (started, completed) = counters
            if (completed == 0L) {
                appendLog(
                    SessionLogEntry(
                        timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()),
                        cameraId = cameraId,
                        level = LogLevel.ERROR,
                        message = "PIPELINE FIGÉ : 0 trame complète reçue en 2500ms (SOF=$started). CamX bloqué avant le 1er buffer.",
                    ),
                )
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = "Pipeline figé (0 trame reçue en 2.5s, SOF=$started)",
                )
                _uiState.update { it.copy(isPipelineStalled = true) }
                showTemporaryBanner(
                    if (cameraId == "5") {
                        "ID 5 figé (0 trame en 2.5s) — essayez un autre profil"
                    } else {
                        "ID $cameraId figé (0 trame reçue en 2.5s)"
                    },
                )
            } else {
                delay(2500L)
                val nextCounters = controller.currentFrameCounters(openGen) ?: return@launch
                if (nextCounters.second == completed) {
                    appendLog(
                        SessionLogEntry(
                            timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()),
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

    fun capturePhoto(displayRotation: Int = Surface.ROTATION_0) {
        val selected = _uiState.value.selectedCamera ?: return
        if (!_uiState.value.canCaptureStill) {
            if (selected.id == "5" && _uiState.value.tele5xProfile.previewOnly) {
                showTemporaryBanner("Capture désactivée en mode Preview seul")
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(sessionState = SessionVisualState.Capturing(selected.id)) }
            val result = withContext(Dispatchers.IO) {
                controller.captureStillJpeg(displayRotation) { entry -> appendLog(entry) }
            }

            val previewSize = selected.selectedPreviewSize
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
                showTemporaryBanner("Photo enregistrée • ID ${photo.cameraId} (${photo.resolutionLabel})")
            }.onFailure { err ->
                showTemporaryBanner("Échec capture ID ${selected.id} : ${err.message}")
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
        _uiState.update { state ->
            state.copy(logs = (state.logs + entry).takeLast(300))
        }
        viewModelScope.launch {
            val updatedPath = fileLogger.appendEntries(listOf(entry))
            _uiState.update { it.copy(activeLogPath = updatedPath) }
        }
    }

    private fun showTemporaryBanner(message: String) {
        _uiState.update { it.copy(statusBannerMessage = message) }
        bannerClearJob?.cancel()
        bannerClearJob = viewModelScope.launch {
            delay(3200L)
            _uiState.update { it.copy(statusBannerMessage = null) }
        }
    }

    override fun onCleared() {
        openJob?.cancel()
        watchdogJob?.cancel()
        controller.release()
        super.onCleared()
    }
}

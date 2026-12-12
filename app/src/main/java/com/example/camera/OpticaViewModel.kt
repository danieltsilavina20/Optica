package com.example.camera

import android.app.Application
import android.graphics.SurfaceTexture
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val sessionState: SessionVisualState = SessionVisualState.Idle,
    val telemetry: LiveTelemetry = LiveTelemetry(),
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

    private var currentSurfaceTexture: SurfaceTexture? = null
    private var isForegroundResumed: Boolean = true
    private var openJob: Job? = null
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
                discovered.any { it.id == "0" } -> "0"
                else -> discovered.firstOrNull()?.id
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

            if (targetId != null && isForegroundResumed && currentSurfaceTexture != null) {
                openCameraId(targetId)
            }
        }
    }

    fun attachSurfaceTexture(surfaceTexture: SurfaceTexture) {
        currentSurfaceTexture = surfaceTexture
        val selected = _uiState.value.selectedCameraId
        if (_uiState.value.hasCameraPermission && isForegroundResumed && selected != null) {
            openCameraId(selected)
        }
    }

    fun detachSurfaceTexture() {
        currentSurfaceTexture = null
        openJob?.cancel()
        viewModelScope.launch {
            controller.closeCamera {
                _uiState.update { it.copy(sessionState = SessionVisualState.Idle) }
            }
        }
    }

    fun onAppResumed() {
        isForegroundResumed = true
        val selected = _uiState.value.selectedCameraId
        if (_uiState.value.hasCameraPermission && currentSurfaceTexture != null && selected != null) {
            val state = _uiState.value.sessionState
            if (state is SessionVisualState.Idle || state is SessionVisualState.Error) {
                openCameraId(selected)
            }
        }
    }

    fun onAppPaused() {
        isForegroundResumed = false
        openJob?.cancel()
        viewModelScope.launch {
            controller.closeCamera {
                _uiState.update { it.copy(sessionState = SessionVisualState.Idle) }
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
        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
                telemetry = LiveTelemetry(),
                focusReticle = null,
            )
        }
        if (isForegroundResumed && currentSurfaceTexture != null) {
            openCameraId(cameraId)
        }
    }

    fun retryCurrentCamera() {
        val selected = _uiState.value.selectedCameraId ?: return
        openCameraId(selected)
    }

    private fun openCameraId(cameraId: String) {
        val surface = currentSurfaceTexture ?: return
        val node = _uiState.value.cameras.firstOrNull { it.id == cameraId } ?: return

        openJob?.cancel()
        openJob = viewModelScope.launch {
            updateNodeStatus(cameraId, CameraTestStatus.OPENING, error = null)
            val result = withContext(Dispatchers.IO) {
                controller.openCamera(
                    node = node,
                    surfaceTexture = surface,
                    onTelemetry = { telemetry ->
                        _uiState.update { it.copy(telemetry = telemetry) }
                    },
                    onSessionState = { visualState ->
                        _uiState.update { it.copy(sessionState = visualState) }
                    },
                    onLog = { entry -> appendLog(entry) },
                )
            }

            result.onSuccess {
                val existingStatus = _uiState.value.cameras.firstOrNull { it.id == cameraId }?.testStatus
                val nextStatus = if (existingStatus == CameraTestStatus.CAPTURE_OK) {
                    CameraTestStatus.CAPTURE_OK
                } else {
                    CameraTestStatus.STREAMING_OK
                }
                updateNodeStatus(cameraId, nextStatus, error = null)
            }.onFailure { err ->
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = err.message ?: err::class.java.simpleName,
                )
            }
        }
    }

    fun capturePhoto(displayRotation: Int = Surface.ROTATION_0) {
        val selected = _uiState.value.selectedCamera ?: return
        if (_uiState.value.sessionState !is SessionVisualState.Streaming) return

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
        controller.release()
        super.onCleared()
    }
}

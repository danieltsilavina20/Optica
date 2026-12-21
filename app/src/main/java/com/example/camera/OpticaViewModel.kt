package com.example.camera

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.CameraTestStatus
import com.example.camera.model.CapturedPhoto
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.LogLevel
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaFlashMode
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.OpticaOutputFormat
import com.example.camera.model.OpticaPhotoResolution
import com.example.camera.model.OpticaThemePreference
import com.example.camera.model.OpticaUserSettings
import com.example.camera.model.OpticaVideoResolution
import com.example.camera.model.PortraitSubjectMode
import com.example.camera.model.SessionLogEntry
import com.example.camera.model.SessionVisualState
import com.example.camera.model.Tele5xProfile
import com.example.camera.model.TucanaHalCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class PreviewSurfaceHandle(
    val token: Long,
    val key: String,
    val input: PreviewSurfaceInput,
)

data class FocusReticleState(
    val xPx: Float,
    val yPx: Float,
    val id: Long,
    val exposureBiasEv: Float = 0f,
    val isLocked: Boolean = false,
)

data class OpticaUiState(
    val hasCameraPermission: Boolean = false,
    val hasAudioPermission: Boolean = false,
    val isDiscovering: Boolean = false,
    val cameras: List<CameraNodeInfo> = emptyList(),
    val selectedCameraId: String? = null,
    val lastRearCameraId: String = "0",
    val tele5xProfile: Tele5xProfile = Tele5xProfile.OPMODE_61444_LMC,
    val cameraMode: OpticaCameraMode = OpticaCameraMode.PHOTO,
    val flashMode: OpticaFlashMode = OpticaFlashMode.OFF,
    val globalZoom: Float = 1.0f,
    val isZoomRulerExpanded: Boolean = false,
    val isZoomActive: Boolean = false,
    val showModesDrawer: Boolean = false,
    val userSettings: OpticaUserSettings = OpticaUserSettings(),
    val yuvFallbackBitmap: Bitmap? = null,
    val transitionBitmap: Bitmap? = null,
    val transitionAnchorZoom: Float = 1.0f,
    val isZoomHandoverActive: Boolean = false,
    val isAwaitingNewSessionFirstFrame: Boolean = false,
    val transitionAlignDxNorm: Float = 0f,
    val transitionAlignDyNorm: Float = 0f,
    val isClosingHal: Boolean = false,
    val sessionState: SessionVisualState = SessionVisualState.Idle,
    val activeSessionPreviewSize: CameraSize? = null,
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val isPipelineStalled: Boolean = false,
    val logs: List<SessionLogEntry> = emptyList(),
    val showSettingsSheet: Boolean = false,
    val showInspectorSheet: Boolean = false,
    val showPortraitEditor: Boolean = false,
    val lastCapturedPhoto: CapturedPhoto? = null,
    val statusBannerMessage: String? = null,
    val captureFlashTick: Long = 0L,
    val focusReticle: FocusReticleState? = null,
    val activeLogPath: String = "Initialisation…",
    val isSafLogFolderBound: Boolean = false,
    val halCapabilities: TucanaHalCapabilities = TucanaHalCapabilities(),
    val portraitSubjectMode: PortraitSubjectMode = PortraitSubjectMode.STANDBY_SHARP,
) {
    val showGrid: Boolean
        get() = userSettings.showGrid

    val aspectRatio: OpticaAspectRatio
        get() = userSettings.aspectRatio

    val portraitApertureFStop: Float
        get() = userSettings.portraitApertureFStop

    val hdrMode: OpticaHdrMode
        get() = userSettings.hdrMode

    val enabledModes: List<OpticaCameraMode>
        get() = userSettings.enabledModes

    val liveAfFocused: Boolean
        get() {
            val cam = selectedCamera
            if (cam != null && cam.minFocusDistance <= 0.05f) return true
            return telemetry.afState == "NET" || telemetry.afState == "AF LOCK"
        }

    val liveFocusDistanceNorm: Float
        get() = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = telemetry.focusDistanceDiopters,
            minFocusDistance = selectedCamera?.minFocusDistance ?: 0f,
            afFocused = liveAfFocused,
        ).first

    val selectedCamera: CameraNodeInfo?
        get() = cameras.firstOrNull { it.id == selectedCameraId }

    val effectivePreviewSize: CameraSize?
        get() {
            val cam = selectedCamera ?: return null
            // Keep outgoing session buffer dimensions until the new CaptureSession configures its stream
            val sessionMatch = activeSessionPreviewSize
            if (sessionMatch != null) {
                return sessionMatch
            }
            val profile = if (cam.id == "5") tele5xProfile else null
            return TucanaRoleClassifier.resolvePreviewSizeForSession(
                node = cam,
                tele5xProfile = profile,
                cameraMode = cameraMode,
                videoResolution = userSettings.videoResolution,
            ) ?: cam.selectedPreviewSize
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

    val visibleRearLensesForMode: List<CameraNodeInfo>
        get() = when (cameraMode) {
            OpticaCameraMode.PRO_108MP -> rearLenses.filter { it.id == "0" }.ifEmpty { rearLenses }
            OpticaCameraMode.PORTRAIT -> rearLenses.filter { it.id == "0" || it.id == "2" }.ifEmpty { rearLenses }
            else -> rearLenses
        }

    val hasFrontCamera: Boolean
        get() = previewableCameras.any { it.id == "1" || it.facing == CameraFacingKind.FRONT }

    val isFrontCameraSelected: Boolean
        get() = selectedCamera?.let { it.id == "1" || it.facing == CameraFacingKind.FRONT }
            ?: (selectedCameraId == "1")

    val usesSurfaceView: Boolean
        get() = selectedCameraId == "5" && tele5xProfile.usesSurfaceView && !tele5xProfile.yuvOnlyPreview

    val surfaceInstanceKey: String
        get() = computeSurfaceKey(selectedCameraId, tele5xProfile, cameraMode)

    val canUseShutter: Boolean
        get() = when (sessionState) {
            is SessionVisualState.Streaming -> !(selectedCameraId == "5" && tele5xProfile.previewOnly)
            is SessionVisualState.Recording -> true
            else -> false
        }

    val minGlobalZoom: Float
        get() = when {
            isFrontCameraSelected -> 1.0f
            cameraMode == OpticaCameraMode.PRO_108MP -> 1.0f
            cameraMode == OpticaCameraMode.PORTRAIT -> 1.0f
            rearLenses.any { it.id == "4" } -> MACRO_ZOOM_VALUE
            rearLenses.any { it.id == "3" } -> 0.6f
            else -> 1.0f
        }

    val maxGlobalZoom: Float
        get() = when {
            isFrontCameraSelected -> (selectedCamera?.zoomRatioRange?.second ?: 2.0f).coerceIn(1.5f, 2.5f)
            cameraMode == OpticaCameraMode.PRO_108MP -> 10.0f
            cameraMode == OpticaCameraMode.PORTRAIT -> when {
                rearLenses.any { it.id == "2" } && rearLenses.any { it.id == "5" } -> 5.0f
                rearLenses.any { it.id == "2" } -> 4.0f
                else -> 3.0f
            }
            rearLenses.any { it.id == "5" } -> 50.0f
            rearLenses.any { it.id == "2" } -> 20.0f
            else -> 10.0f
        }

    val isMacroZoomActive: Boolean
        get() = !isFrontCameraSelected &&
            (selectedCameraId == "4" || (rearLenses.any { it.id == "4" } && globalZoom < 0.49f))

    val macroBridgeScale: Float
        get() = if (selectedCameraId == "4" && globalZoom > 0.402f) {
            (globalZoom / MACRO_ZOOM_VALUE).coerceIn(1.0f, 1.35f)
        } else {
            1.0f
        }

    companion object {
        const val MACRO_ZOOM_VALUE = 0.4f
        private val REAR_LENS_DISPLAY_ORDER = listOf("4", "3", "0", "2", "5")

        fun computeSurfaceKey(
            cameraId: String?,
            tele5xProfile: Tele5xProfile,
            cameraMode: OpticaCameraMode = OpticaCameraMode.PHOTO,
        ): String {
            if (cameraId == "5") return "id5_${tele5xProfile.name}"
            return if (cameraMode == OpticaCameraMode.PORTRAIT) "portrait_gl" else "std_texture"
        }

        fun baseZoomForLens(cameraId: String): Float = when (cameraId) {
            "4" -> MACRO_ZOOM_VALUE
            "3" -> 0.6f
            "0" -> 1.0f
            "2" -> 2.0f
            "5" -> 5.0f
            else -> 1.0f
        }

        fun isStreamingForSelected(state: OpticaUiState): Boolean {
            val selected = state.selectedCameraId ?: return false
            return when (val session = state.sessionState) {
                is SessionVisualState.Streaming -> session.cameraId == selected
                is SessionVisualState.Recording -> session.cameraId == selected
                else -> false
            }
        }

        fun defaultRearLensForPortrait(
            rearLenses: List<CameraNodeInfo>,
            isFrontCameraSelected: Boolean,
            currentId: String,
        ): String = when {
            isFrontCameraSelected -> currentId
            rearLenses.any { it.id == "2" } -> "2"
            rearLenses.any { it.id == "0" } -> "0"
            else -> currentId
        }

        fun shouldDismissTransitionSnapshot(
            state: OpticaUiState,
            minCompletedFrames: Long = 2L,
            hasSnapshot: Boolean = state.transitionBitmap != null,
        ): Boolean {
            return !state.isAwaitingNewSessionFirstFrame &&
                hasSnapshot &&
                isStreamingForSelected(state) &&
                state.telemetry.completedFrames >= minCompletedFrames
        }
    }
}

data class PortraitEditorState(
    val sourceUri: Uri? = null,
    val sharpPreviewBitmap: Bitmap? = null,
    val bokehPreviewBitmap: Bitmap? = null,
    val apertureFStop: Float = 2.8f,
    val focusNormX: Float = 0.5f,
    val focusNormY: Float = 0.45f,
    val lensId: String = "2",
    val isLoading: Boolean = false,
    val isRenderingPreview: Boolean = false,
    val isSaving: Boolean = false,
)

class OpticaViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private val controller = TucanaCameraController(application.applicationContext)
    private val fileLogger = SessionFileLogger(application.applicationContext)
    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val userPrefsRepo = OpticaPreferencesRepository(application.applicationContext)

    private var tele5xWorkingProfile: Tele5xProfile? = prefs.getString(KEY_TELE5X_WORKING_PROFILE, null)
        ?.let { savedName -> Tele5xProfile.entries.firstOrNull { it.name == savedName } }
    private val tele5xFailedProfiles = mutableSetOf<Tele5xProfile>()

    private val _uiState = MutableStateFlow(
        OpticaUiState(
            tele5xProfile = tele5xWorkingProfile ?: Tele5xProfile.OPMODE_61444_LMC,
        ),
    )
    val uiState: StateFlow<OpticaUiState> = _uiState.asStateFlow()

    private val _livePortraitMask = MutableStateFlow<LivePortraitMaskFrame?>(null)
    val livePortraitMask: StateFlow<LivePortraitMaskFrame?> = _livePortraitMask.asStateFlow()

    private val _aiCamDetection = MutableStateFlow(AiCamDetectionState())
    val aiCamDetection: StateFlow<AiCamDetectionState> = _aiCamDetection.asStateFlow()

    private val _portraitEditorState = MutableStateFlow(PortraitEditorState())
    val portraitEditorState: StateFlow<PortraitEditorState> = _portraitEditorState.asStateFlow()

    private var activeEditorBundle: EditablePortraitBundle? = null
    private var editorPreviewRenderJob: Job? = null
    private val editorBokehProcessor by lazy { PortraitBokehProcessor(getApplication()) }

    private var currentSurfaceHandle: PreviewSurfaceHandle? = null
    private var currentDisplayRotation: Int = Surface.ROTATION_0
    private var isForegroundResumed: Boolean = true
    private var pendingInitialSensorZoom: Float = 1.0f
    private var openJob: Job? = null
    private var closeJob: Job? = null
    private var closingBadgeJob: Job? = null
    private var watchdogJob: Job? = null
    private var reticleClearJob: Job? = null
    private var bannerClearJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var transitionClearJob: Job? = null
    private var transitionFallbackJob: Job? = null
    private var lensSwitchDebounceJob: Job? = null
    private var zoomIdleCollapseJob: Job? = null
    private var lastSnapshotProvider: (() -> Bitmap?)? = null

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
        viewModelScope.launch {
            userPrefsRepo.settingsFlow.collect { loaded ->
                val prev = _uiState.value.userSettings
                _uiState.update { it.copy(userSettings = loaded) }
                controller.updatePortraitAperture(loaded.portraitApertureFStop)

                val needsSessionReconfig = prev.photoResolution != loaded.photoResolution ||
                    prev.outputFormat != loaded.outputFormat ||
                    prev.videoResolution != loaded.videoResolution
                val activeId = _uiState.value.selectedCameraId
                if (needsSessionReconfig &&
                    activeId != null &&
                    isForegroundResumed &&
                    _uiState.value.sessionState is SessionVisualState.Streaming
                ) {
                    openCameraId(activeId)
                }
            }
        }
    }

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

    fun onAudioPermissionChanged(granted: Boolean) {
        _uiState.update { it.copy(hasAudioPermission = granted) }
    }

    fun discoverCameras() {
        if (_uiState.value.isDiscovering) return
        viewModelScope.launch {
            _uiState.update { it.copy(isDiscovering = true) }
            val (primary, primaryLogs) = withContext(Dispatchers.IO) {
                controller.discoverPrimaryCameras()
            }
            val currentSelected = _uiState.value.selectedCameraId
            val targetId = when {
                currentSelected != null && primary.any { it.id == currentSelected && it.supportsPreview } -> currentSelected
                primary.any { it.id == "0" && it.supportsPreview } -> "0"
                else -> primary.firstOrNull { it.supportsPreview }?.id ?: primary.firstOrNull()?.id
            }

            fileLogger.enqueue(primaryLogs)
            _uiState.update { state ->
                val mergedCameras = (state.cameras + primary.filter { p -> state.cameras.none { it.id == p.id } })
                    .sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
                val mergedLogs = (state.logs + primaryLogs).takeLast(350)
                val targetIsRear = targetId != null && targetId != "1" &&
                    mergedCameras.firstOrNull { it.id == targetId }?.facing != CameraFacingKind.FRONT
                state.copy(
                    cameras = mergedCameras,
                    selectedCameraId = targetId ?: state.selectedCameraId,
                    lastRearCameraId = if (targetIsRear && targetId != null) targetId else state.lastRearCameraId,
                    logs = mergedLogs,
                )
            }

            // Open primary camera ("0") immediately without waiting for secondary/hidden sensors
            val handle = currentSurfaceHandle
            val expectedKey = _uiState.value.surfaceInstanceKey
            if (targetId != null && isForegroundResumed && handle != null && handle.key == expectedKey) {
                openCameraId(targetId)
            }

            // Probe auxiliary sensors (2x, 0.6x, macro, 5x, hidden IDs) in parallel without interrupting stream
            val primaryIds = primary.map { it.id }.toSet()
            val (extra, extraLogs) = withContext(Dispatchers.IO) {
                controller.discoverRemainingCameras(primaryIds)
            }
            fileLogger.enqueue(extraLogs)
            val mergedAll = (_uiState.value.cameras + extra.filter { e -> _uiState.value.cameras.none { it.id == e.id } })
                .sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
            val halCaps = withContext(Dispatchers.IO) {
                controller.probeHalCapabilities(mergedAll)
            }
            _uiState.update { state ->
                val existingIds = state.cameras.map { it.id }.toSet()
                val mergedCameras = (state.cameras + extra.filter { it.id !in existingIds })
                    .sortedWith(compareBy({ it.id.toIntOrNull() ?: Int.MAX_VALUE }, { it.id }))
                val fallbackId = state.selectedCameraId
                    ?: mergedCameras.firstOrNull { it.id == "0" && it.supportsPreview }?.id
                    ?: mergedCameras.firstOrNull { it.supportsPreview }?.id
                    ?: mergedCameras.firstOrNull()?.id
                state.copy(
                    isDiscovering = false,
                    cameras = mergedCameras,
                    selectedCameraId = fallbackId,
                    halCapabilities = halCaps,
                    logs = (state.logs + extraLogs).takeLast(350),
                )
            }
            if (targetId == null) {
                val delayedTarget = _uiState.value.selectedCameraId
                val latestHandle = currentSurfaceHandle
                if (delayedTarget != null && isForegroundResumed && latestHandle != null &&
                    latestHandle.key == _uiState.value.surfaceInstanceKey
                ) {
                    openCameraId(delayedTarget)
                }
            }
            val updatedPath = withContext(Dispatchers.IO) { fileLogger.flushPending() }
            _uiState.update { it.copy(activeLogPath = updatedPath) }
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
                state.sessionState is SessionVisualState.Recording ||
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
        _livePortraitMask.value = null
        _aiCamDetection.value = AiCamDetectionState()
        if (existing.key != _uiState.value.surfaceInstanceKey) {
            return
        }
        recordingTimerJob?.cancel()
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
        _livePortraitMask.value = null
        _aiCamDetection.value = AiCamDetectionState()
        recordingTimerJob?.cancel()
        openJob?.cancel()
        watchdogJob?.cancel()
        transitionFallbackJob?.cancel()
        scheduleCloseCameraAsync(resetToIdleOnFinish = true)
    }

    fun toggleFrontCamera(snapshotProvider: (() -> Bitmap?)? = null) {
        if (snapshotProvider != null) {
            lastSnapshotProvider = snapshotProvider
        }
        val state = _uiState.value
        if (state.sessionState is SessionVisualState.Recording) return
        val frontId = state.previewableCameras.firstOrNull {
            it.id == "1" || it.facing == CameraFacingKind.FRONT
        }?.id ?: return
        if (state.isFrontCameraSelected) {
            val rearFallback = state.rearLenses.firstOrNull { it.id == state.lastRearCameraId }?.id
                ?: state.rearLenses.firstOrNull { it.id == "0" }?.id
                ?: state.rearLenses.firstOrNull()?.id
                ?: return
            selectLensChip(rearFallback, snapshotProvider ?: lastSnapshotProvider)
        } else {
            selectLensChip(frontId, snapshotProvider ?: lastSnapshotProvider)
        }
    }

    fun selectLensChip(cameraId: String, snapshotProvider: (() -> Bitmap?)? = null) {
        lensSwitchDebounceJob?.cancel()
        if (snapshotProvider != null) {
            lastSnapshotProvider = snapshotProvider
        }
        val currentState = _uiState.value
        if (currentState.sessionState is SessionVisualState.Recording) return
        val nextMode = when {
            currentState.cameraMode == OpticaCameraMode.PRO_108MP && cameraId != "0" -> OpticaCameraMode.PHOTO
            currentState.cameraMode == OpticaCameraMode.PORTRAIT && cameraId !in setOf("0", "2", "1") -> OpticaCameraMode.PHOTO
            else -> currentState.cameraMode
        }
        val modeChanged = nextMode != currentState.cameraMode
        val targetZoom = OpticaUiState.baseZoomForLens(cameraId)
        if (!modeChanged &&
            cameraId == currentState.selectedCameraId &&
            (currentState.sessionState is SessionVisualState.Streaming ||
                currentState.sessionState is SessionVisualState.Opening)
        ) {
            pendingInitialSensorZoom = 1.0f
            _uiState.update { it.copy(globalZoom = targetZoom, showModesDrawer = false) }
            controller.updateZoomRatio(1.0f)
            return
        }
        val prevSurfaceKey = currentState.surfaceInstanceKey
        val preservePendingCover = currentState.transitionBitmap != null &&
            (currentState.isAwaitingNewSessionFirstFrame || !OpticaUiState.isStreamingForSelected(currentState))
        val snapshot = if (preservePendingCover) {
            currentState.transitionBitmap
        } else {
            (snapshotProvider ?: lastSnapshotProvider)?.invoke()
        }
        if (modeChanged) {
            _livePortraitMask.value = null
            _aiCamDetection.value = AiCamDetectionState()
        }
        _uiState.update {
            it.copy(
                cameraMode = nextMode,
                globalZoom = targetZoom,
                showModesDrawer = false,
            )
        }
        switchCameraInternal(
            cameraId = cameraId,
            initialSensorZoom = 1.0f,
            transitionSnapshot = snapshot,
            forceReopenSameCamera = modeChanged,
            previousSurfaceKey = prevSurfaceKey,
        )
    }

    fun selectCamera(cameraId: String) {
        selectLensChip(cameraId, null)
    }

    fun onContinuousZoomChanged(
        rawTargetZoom: Float,
        snapshotProvider: (() -> Bitmap?)? = null,
    ) {
        val state = _uiState.value
        if (!state.hasCameraPermission || state.selectedCameraId == null) return
        if (snapshotProvider != null) lastSnapshotProvider = snapshotProvider
        val targetZoom = rawTargetZoom.coerceIn(state.minGlobalZoom, state.maxGlobalZoom)
        if (abs(targetZoom - state.globalZoom) < 0.004f) return

        val currentId = state.selectedCameraId
        val activeBase = if (currentId == "4") 0.4f else OpticaUiState.baseZoomForLens(currentId)
        val activeSensorMax = state.selectedCamera?.zoomRatioRange?.second ?: 10f

        // Smooth 60fps digital continuity on active sensor (Macro stays at 1.0x sensor zoom until exit)
        val immediateSensorZoom = if (currentId == "4") {
            1.0f
        } else {
            (targetZoom / activeBase).coerceIn(1.0f, activeSensorMax)
        }
        pendingInitialSensorZoom = immediateSensorZoom
        _uiState.update { it.copy(globalZoom = targetZoom, isZoomActive = true) }
        controller.updateZoomRatio(immediateSensorZoom)
        scheduleZoomIdleCollapse()

        if (state.sessionState is SessionVisualState.Recording) return

        val (targetLensId, _) = resolveLensAndSensorZoom(
            state = state.copy(globalZoom = targetZoom),
            targetGlobalZoom = targetZoom,
        )

        if (targetLensId == currentId) {
            lensSwitchDebounceJob?.cancel()
        } else {
            // Reset settle-debounce while sweeping fast across lenses so we land directly on target sensor
            lensSwitchDebounceJob?.cancel()
            lensSwitchDebounceJob = viewModelScope.launch {
                delay(115L)
                val latest = _uiState.value
                if (latest.sessionState is SessionVisualState.Recording) return@launch
                val (settledLensId, settledSensorZoom) = resolveLensAndSensorZoom(
                    state = latest,
                    targetGlobalZoom = latest.globalZoom,
                )
                if (settledLensId != latest.selectedCameraId) {
                    val preservePendingCover = latest.transitionBitmap != null &&
                        (latest.isAwaitingNewSessionFirstFrame || !OpticaUiState.isStreamingForSelected(latest))
                    val snap = if (preservePendingCover) {
                        latest.transitionBitmap
                    } else {
                        lastSnapshotProvider?.invoke()
                    }
                    switchCameraInternal(
                        cameraId = settledLensId,
                        initialSensorZoom = settledSensorZoom,
                        transitionSnapshot = snap,
                        isZoomHandover = true,
                    )
                }
            }
        }
    }

    fun onPinchZoomScale(
        scaleFactor: Float,
        snapshotProvider: (() -> Bitmap?)? = null,
    ) {
        val state = _uiState.value
        if (scaleFactor.isNaN() || abs(scaleFactor - 1f) < 0.002f) return
        val nextZoom = (state.globalZoom * scaleFactor).coerceIn(state.minGlobalZoom, state.maxGlobalZoom)
        if (!state.isZoomRulerExpanded) {
            _uiState.update { it.copy(isZoomRulerExpanded = true, isZoomActive = true) }
        }
        onContinuousZoomChanged(nextZoom, snapshotProvider)
    }

    fun setZoomRulerExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isZoomRulerExpanded = expanded, isZoomActive = expanded) }
        if (expanded) {
            scheduleZoomIdleCollapse()
        } else {
            zoomIdleCollapseJob?.cancel()
        }
    }

    private fun scheduleZoomIdleCollapse() {
        zoomIdleCollapseJob?.cancel()
        zoomIdleCollapseJob = viewModelScope.launch {
            delay(1500L)
            _uiState.update { it.copy(isZoomActive = false, isZoomRulerExpanded = false) }
        }
    }

    private fun resolveLensAndSensorZoom(
        state: OpticaUiState,
        targetGlobalZoom: Float,
    ): Pair<String, Float> {
        val currentId = state.selectedCameraId ?: "0"
        if (state.isFrontCameraSelected || state.cameraMode == OpticaCameraMode.PRO_108MP) {
            return currentId to targetGlobalZoom.coerceAtLeast(1.0f)
        }

        val hasMacro = state.rearLenses.any { it.id == "4" }
        val hasUw = state.rearLenses.any { it.id == "3" }
        val has2x = state.rearLenses.any { it.id == "2" }
        val has5x = state.rearLenses.any { it.id == "5" }

        // Hybrid CamX SAT continuous zoom (0.6x..50x) when app holds privileged system role and logical SAT is exposed
        val satId = state.halCapabilities.preferredSatId
        if (satId != null &&
            state.halCapabilities.canUseLogicalSatZoom() &&
            state.cameraMode != OpticaCameraMode.PORTRAIT &&
            currentId == satId &&
            targetGlobalZoom >= (if (hasMacro) 0.52f else 0.4f)
        ) {
            return satId to targetGlobalZoom.coerceAtLeast(0.6f)
        }

        if (state.cameraMode == OpticaCameraMode.PORTRAIT) {
            val use2x = has2x && (
                (currentId == "2" && targetGlobalZoom >= 1.90f) ||
                    (currentId != "2" && targetGlobalZoom >= 1.98f)
                )
            return if (use2x) {
                "2" to (targetGlobalZoom / 2.0f).coerceAtLeast(1.0f)
            } else {
                "0" to targetGlobalZoom.coerceAtLeast(1.0f)
            }
        }

        // Hysteresis thresholds prevent flickering across Macro <-> 0.6x <-> 1x <-> 2x <-> 5x
        val macroThreshold = if (currentId == "4") 0.52f else 0.48f
        val uwThreshold = if (currentId == "3") 0.99f else 0.94f
        val mainThreshold = if (currentId == "0") 2.02f else 1.92f
        val tele2xThreshold = if (currentId == "2") 5.05f else 4.82f

        return when {
            hasMacro && targetGlobalZoom < macroThreshold ->
                "4" to 1.0f
            hasUw && targetGlobalZoom < uwThreshold ->
                "3" to (targetGlobalZoom / 0.6f).coerceAtLeast(1.0f)
            targetGlobalZoom < mainThreshold ->
                "0" to targetGlobalZoom.coerceAtLeast(1.0f)
            has2x && targetGlobalZoom < tele2xThreshold ->
                "2" to (targetGlobalZoom / 2.0f).coerceAtLeast(1.0f)
            has5x && targetGlobalZoom >= tele2xThreshold ->
                "5" to (targetGlobalZoom / 5.0f).coerceAtLeast(1.0f)
            has2x ->
                "2" to (targetGlobalZoom / 2.0f).coerceAtLeast(1.0f)
            else ->
                "0" to targetGlobalZoom.coerceAtLeast(1.0f)
        }
    }

    fun selectCameraMode(
        mode: OpticaCameraMode,
        snapshotProvider: (() -> Bitmap?)? = null,
    ) {
        lensSwitchDebounceJob?.cancel()
        val state = _uiState.value
        if (state.cameraMode == mode) return
        if (state.sessionState is SessionVisualState.Recording) return

        val currentId = state.selectedCameraId ?: "0"
        val nextId = when (mode) {
            OpticaCameraMode.PRO_108MP -> if (state.rearLenses.any { it.id == "0" }) "0" else currentId
            OpticaCameraMode.PORTRAIT -> OpticaUiState.defaultRearLensForPortrait(
                rearLenses = state.rearLenses,
                isFrontCameraSelected = state.isFrontCameraSelected,
                currentId = currentId,
            )
            else -> currentId
        }
        val nextZoom = if (nextId != currentId) {
            OpticaUiState.baseZoomForLens(nextId)
        } else {
            state.globalZoom.coerceIn(
                if (mode == OpticaCameraMode.PRO_108MP || mode == OpticaCameraMode.PORTRAIT) 1.0f else state.minGlobalZoom,
                state.maxGlobalZoom,
            )
        }
        val nextSensorZoom = (nextZoom / OpticaUiState.baseZoomForLens(nextId)).coerceAtLeast(1.0f)
        val nextFlash = if (mode == OpticaCameraMode.VIDEO &&
            (state.flashMode == OpticaFlashMode.AUTO || state.flashMode == OpticaFlashMode.ON)
        ) {
            OpticaFlashMode.OFF
        } else {
            state.flashMode
        }

        val canReuseWithoutReopen = nextId == currentId &&
            state.sessionState is SessionVisualState.Streaming &&
            (state.cameraMode == OpticaCameraMode.PHOTO || state.cameraMode == OpticaCameraMode.NIGHT) &&
            (mode == OpticaCameraMode.PHOTO || mode == OpticaCameraMode.NIGHT)

        if (snapshotProvider != null) {
            lastSnapshotProvider = snapshotProvider
        }
        val prevSurfaceKey = state.surfaceInstanceKey
        _livePortraitMask.value = null
        _aiCamDetection.value = AiCamDetectionState()
        val preservePendingCover = state.transitionBitmap != null &&
            (state.isAwaitingNewSessionFirstFrame || !OpticaUiState.isStreamingForSelected(state))
        val snapshot = when {
            canReuseWithoutReopen -> null
            preservePendingCover -> state.transitionBitmap
            else -> (snapshotProvider ?: lastSnapshotProvider)?.invoke()
        }
        _uiState.update {
            it.copy(
                cameraMode = mode,
                flashMode = nextFlash,
                globalZoom = nextZoom,
                isZoomRulerExpanded = false,
                isZoomActive = false,
                showModesDrawer = false,
                portraitSubjectMode = PortraitSubjectMode.STANDBY_SHARP,
            )
        }
        if (canReuseWithoutReopen) {
            // Instant zero-flicker mode switch between Photo and Night
            controller.updateFlashMode(nextFlash)
            return
        }
        switchCameraInternal(
            cameraId = nextId,
            initialSensorZoom = nextSensorZoom,
            transitionSnapshot = snapshot,
            forceReopenSameCamera = true,
            previousSurfaceKey = prevSurfaceKey,
        )
    }

    fun selectMacroShortcut(snapshotProvider: (() -> Bitmap?)? = null) {
        if (snapshotProvider != null) {
            lastSnapshotProvider = snapshotProvider
        }
        val state = _uiState.value
        if (state.sessionState is SessionVisualState.Recording) return
        val macroNode = state.rearLenses.firstOrNull { it.id == "4" } ?: return
        val prevSurfaceKey = state.surfaceInstanceKey
        val exitedPortrait = state.cameraMode == OpticaCameraMode.PORTRAIT
        if (exitedPortrait) _livePortraitMask.value = null
        _uiState.update {
            it.copy(
                cameraMode = if (it.cameraMode == OpticaCameraMode.PORTRAIT || it.cameraMode == OpticaCameraMode.PRO_108MP) {
                    OpticaCameraMode.PHOTO
                } else {
                    it.cameraMode
                },
                showModesDrawer = false,
                globalZoom = OpticaUiState.MACRO_ZOOM_VALUE,
            )
        }
        val snapshot = (snapshotProvider ?: lastSnapshotProvider)?.invoke()
        switchCameraInternal(
            cameraId = macroNode.id,
            initialSensorZoom = 1.0f,
            transitionSnapshot = snapshot,
            forceReopenSameCamera = state.cameraMode == OpticaCameraMode.PORTRAIT || state.cameraMode == OpticaCameraMode.PRO_108MP,
            previousSurfaceKey = prevSurfaceKey,
        )
    }

    fun setModesDrawerOpen(open: Boolean) {
        _uiState.update { it.copy(showModesDrawer = open) }
    }

    private fun switchCameraInternal(
        cameraId: String,
        initialSensorZoom: Float,
        transitionSnapshot: Bitmap?,
        forceReopenSameCamera: Boolean = false,
        isZoomHandover: Boolean = false,
        previousSurfaceKey: String? = null,
    ) {
        if (!_uiState.value.hasCameraPermission) return
        val currentState = _uiState.value
        if (!forceReopenSameCamera &&
            cameraId == currentState.selectedCameraId &&
            (currentState.sessionState is SessionVisualState.Streaming ||
                currentState.sessionState is SessionVisualState.Opening)
        ) {
            return
        }

        val oldKey = previousSurfaceKey ?: currentState.surfaceInstanceKey
        val newKey = OpticaUiState.computeSurfaceKey(
            cameraId = cameraId,
            tele5xProfile = currentState.tele5xProfile,
            cameraMode = currentState.cameraMode,
        )
        val isRear = cameraId != "1" &&
            currentState.cameras.firstOrNull { it.id == cameraId }?.facing != CameraFacingKind.FRONT

        if (cameraId == "5") {
            tele5xFailedProfiles.clear()
        }
        pendingInitialSensorZoom = initialSensorZoom

        val preservePendingCover = currentState.transitionBitmap != null &&
            (currentState.isAwaitingNewSessionFirstFrame || !OpticaUiState.isStreamingForSelected(currentState))
        val effectiveSnapshot = if (preservePendingCover) {
            currentState.transitionBitmap
        } else {
            transitionSnapshot
        }
        val effectiveAnchorZoom = if (preservePendingCover) {
            currentState.transitionAnchorZoom
        } else {
            currentState.globalZoom
        }

        transitionClearJob?.cancel()
        transitionFallbackJob?.cancel()
        controller.clearPortraitObjectFocus()
        _livePortraitMask.value = null
        _aiCamDetection.value = AiCamDetectionState()
        // Mark session Opening immediately and keep outgoing activeSessionPreviewSize until new session streams
        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
                lastRearCameraId = if (isRear) cameraId else it.lastRearCameraId,
                yuvFallbackBitmap = null,
                transitionBitmap = effectiveSnapshot,
                transitionAnchorZoom = effectiveAnchorZoom,
                isZoomHandoverActive = isZoomHandover || (preservePendingCover && it.isZoomHandoverActive),
                isAwaitingNewSessionFirstFrame = effectiveSnapshot != null,
                transitionAlignDxNorm = 0f,
                transitionAlignDyNorm = 0f,
                sessionState = SessionVisualState.Opening(cameraId),
                telemetry = LiveTelemetry(),
                focusReticle = null,
                isPipelineStalled = false,
                portraitSubjectMode = PortraitSubjectMode.STANDBY_SHARP,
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
        _livePortraitMask.value = null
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
            delay(2600L)
            _uiState.update { it.copy(isClosingHal = true) }
        }
        closeJob = viewModelScope.launch(Dispatchers.IO) {
            previousClose?.join()
            controller.closeCamera(onLog = { entry -> appendLog(entry) }) { closedGen ->
                closingBadgeJob?.cancel()
                val shouldReset = resetToIdleOnFinish &&
                    controller.currentGeneration() == closedGen &&
                    openJob?.isActive != true
                if (shouldReset) {
                    _livePortraitMask.value = null
                    _aiCamDetection.value = AiCamDetectionState()
                }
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
        val sessionOptions = CameraSessionOptions(
            cameraMode = stateSnapshot.cameraMode,
            aspectRatio = stateSnapshot.userSettings.aspectRatio,
            photoResolution = stateSnapshot.userSettings.photoResolution,
            outputFormat = stateSnapshot.userSettings.outputFormat,
            videoResolution = stateSnapshot.userSettings.videoResolution,
            flashMode = stateSnapshot.flashMode,
            initialZoomRatio = pendingInitialSensorZoom,
            portraitApertureFStop = stateSnapshot.userSettings.portraitApertureFStop,
        )

        openJob?.cancel()
        watchdogJob?.cancel()
        transitionFallbackJob?.cancel()
        openJob = viewModelScope.launch {
            closeJob?.join()
            if (!isForegroundResumed) return@launch
            val latestHandle = currentSurfaceHandle ?: return@launch
            val latestState = _uiState.value
            if (latestHandle.key != latestState.surfaceInstanceKey || latestState.selectedCameraId != cameraId) {
                return@launch
            }
            closingBadgeJob?.cancel()
            _livePortraitMask.value = null
            _aiCamDetection.value = AiCamDetectionState()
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
                    options = sessionOptions,
                    onPreviewBitmap = { bmp ->
                        _uiState.update { it.copy(yuvFallbackBitmap = bmp) }
                    },
                    onPortraitLiveMask = { maskFrame ->
                        if (_uiState.value.cameraMode == OpticaCameraMode.PORTRAIT) {
                            _livePortraitMask.value = maskFrame
                            val nextSubjectMode = maskFrame?.subjectMode ?: PortraitSubjectMode.STANDBY_SHARP
                            if (_uiState.value.portraitSubjectMode != nextSubjectMode) {
                                _uiState.update { it.copy(portraitSubjectMode = nextSubjectMode) }
                            }
                        }
                    },
                    onAiCamDetection = { detection ->
                        if (_uiState.value.cameraMode == OpticaCameraMode.AI_CAM) {
                            _aiCamDetection.value = detection
                        }
                    },
                    onTelemetry = { telemetry ->
                        if (_uiState.value.selectedCameraId != cameraId) return@openCamera
                        if (cameraId == "5" &&
                            profileForNode != null &&
                            telemetry.completedFrames > 0L &&
                            tele5xWorkingProfile != profileForNode
                        ) {
                            tele5xWorkingProfile = profileForNode
                            prefs.edit().putString(KEY_TELE5X_WORKING_PROFILE, profileForNode.name).apply()
                        }
                        val latestState = _uiState.updateAndGet { state ->
                            if (state.selectedCameraId != cameraId) return@updateAndGet state
                            val readySurfaceView = state.usesSurfaceView &&
                                OpticaUiState.isStreamingForSelected(state) &&
                                telemetry.completedFrames >= 3L
                            state.copy(
                                telemetry = telemetry,
                                isPipelineStalled = false,
                                isClosingHal = false,
                                isAwaitingNewSessionFirstFrame = if (readySurfaceView) false else state.isAwaitingNewSessionFirstFrame,
                            )
                        }
                        if (OpticaUiState.shouldDismissTransitionSnapshot(latestState, minCompletedFrames = 3L)) {
                            scheduleClearTransitionSnapshot()
                        }
                    },
                    onSessionState = { visualState ->
                        _uiState.update { state ->
                            if (state.selectedCameraId != cameraId) return@update state
                            val newSize = when (visualState) {
                                is SessionVisualState.Streaming -> visualState.previewSize
                                is SessionVisualState.Recording -> visualState.previewSize
                                is SessionVisualState.Idle -> null
                                else -> state.activeSessionPreviewSize
                            }
                            state.copy(
                                sessionState = visualState,
                                activeSessionPreviewSize = newSize,
                                isClosingHal = false,
                            )
                        }
                    },
                    onLog = { entry -> appendLog(entry) },
                )
            }

            result.onSuccess { (openGen, openPreviewSize) ->
                if (_uiState.value.selectedCameraId != cameraId) return@onSuccess
                _uiState.update { it.copy(activeSessionPreviewSize = openPreviewSize) }
                val existingStatus = _uiState.value.cameras.firstOrNull { it.id == cameraId }?.testStatus
                val nextStatus = if (existingStatus == CameraTestStatus.CAPTURE_OK) {
                    CameraTestStatus.CAPTURE_OK
                } else {
                    CameraTestStatus.STREAMING_OK
                }
                updateNodeStatus(cameraId, nextStatus, error = null)
                startFrameStallWatchdog(cameraId, openGen, profileForNode)
                if (_uiState.value.transitionBitmap != null) {
                    transitionFallbackJob?.cancel()
                    transitionFallbackJob = viewModelScope.launch {
                        delay(1800L)
                        val st = _uiState.value
                        if (st.selectedCameraId == cameraId && st.transitionBitmap != null) {
                            _uiState.update { it.copy(isAwaitingNewSessionFirstFrame = false) }
                            scheduleClearTransitionSnapshot(immediate = false)
                        }
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) return@onFailure
                scheduleClearTransitionSnapshot(immediate = true)
                updateNodeStatus(
                    cameraId,
                    CameraTestStatus.FAILED,
                    error = err.message ?: err::class.java.simpleName,
                )
                val updatedCaps = controller.probeHalCapabilities(_uiState.value.cameras)
                _uiState.update { it.copy(halCapabilities = updatedCaps) }
                if ((cameraId.toIntOrNull() ?: -1) >= 6) {
                    val physicalFallback = _uiState.value.rearLenses.firstOrNull { it.id == "0" }?.id
                    if (physicalFallback != null) {
                        showTemporaryBanner("CamX logique refusé · Bascule capteur physique")
                        switchCameraInternal(
                            cameraId = physicalFallback,
                            initialSensorZoom = 1.0f,
                            transitionSnapshot = null,
                            forceReopenSameCamera = true,
                        )
                        return@launch
                    }
                }
                if (cameraId == "5" && profileForNode != null) {
                    trySilentFallbackForId5(profileForNode)
                }
            }
        }
    }

    fun onPreviewFirstFrameRendered(surfaceKey: String) {
        val state = _uiState.value
        if (state.surfaceInstanceKey != surfaceKey) return
        if (!OpticaUiState.isStreamingForSelected(state)) return
        if (!state.isAwaitingNewSessionFirstFrame && state.transitionBitmap == null) return

        val updated = _uiState.updateAndGet { it.copy(isAwaitingNewSessionFirstFrame = false) }
        if (OpticaUiState.shouldDismissTransitionSnapshot(updated, minCompletedFrames = 3L)) {
            scheduleClearTransitionSnapshot()
        }
    }

    private fun scheduleClearTransitionSnapshot(immediate: Boolean = false) {
        if (transitionClearJob?.isActive == true && !immediate) return
        transitionClearJob?.cancel()
        transitionFallbackJob?.cancel()
        transitionClearJob = viewModelScope.launch {
            if (!immediate) {
                // Allow 2 display frames for the first live sensor frames to settle underneath before cross-dissolve
                delay(24L)
            }
            _uiState.update {
                it.copy(
                    transitionBitmap = null,
                    isZoomHandoverActive = false,
                    isAwaitingNewSessionFirstFrame = false,
                )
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
                _uiState.update { it.copy(isPipelineStalled = true, transitionBitmap = null) }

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
                if (nextCounters.second == completed && _uiState.value.sessionState !is SessionVisualState.Recording) {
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

    fun onShutterClick(
        displayRotation: Int = Surface.ROTATION_0,
        screenAspectPortrait: Float? = null,
    ) {
        val stateSnapshot = _uiState.value
        val selected = stateSnapshot.selectedCamera ?: return
        if (!stateSnapshot.canUseShutter) return

        if (stateSnapshot.cameraMode == OpticaCameraMode.VIDEO) {
            if (stateSnapshot.sessionState is SessionVisualState.Recording) {
                stopVideoRecording(selected)
            } else {
                startVideoRecording(selected, displayRotation, stateSnapshot)
            }
            return
        }

        captureStillPhoto(selected, displayRotation, screenAspectPortrait, stateSnapshot)
    }

    private fun startVideoRecording(
        selected: CameraNodeInfo,
        displayRotation: Int,
        stateSnapshot: OpticaUiState,
    ) {
        viewModelScope.launch {
            val previewSize = stateSnapshot.effectivePreviewSize ?: selected.selectedPreviewSize
                ?: CameraSize(1920, 1080)
            val result = withContext(Dispatchers.IO) {
                controller.startVideoRecording(
                    displayRotation = displayRotation,
                    videoResolution = stateSnapshot.userSettings.videoResolution,
                    hasAudioPermission = stateSnapshot.hasAudioPermission,
                    onLog = { entry -> appendLog(entry) },
                )
            }
            result.onSuccess {
                _uiState.update {
                    it.copy(sessionState = SessionVisualState.Recording(selected.id, previewSize, 0L))
                }
                recordingTimerJob?.cancel()
                recordingTimerJob = viewModelScope.launch {
                    var secs = 0L
                    while (isActive) {
                        delay(1000L)
                        secs += 1L
                        _uiState.update { st ->
                            val cur = st.sessionState
                            if (cur is SessionVisualState.Recording) {
                                st.copy(sessionState = cur.copy(elapsedSec = secs))
                            } else {
                                st
                            }
                        }
                    }
                }
                if (!stateSnapshot.hasAudioPermission) {
                    showTemporaryBanner("Vidéo sans son (autorisation micro refusée)")
                }
            }.onFailure { err ->
                showTemporaryBanner("Vidéo impossible : ${err.message}")
            }
        }
    }

    private fun stopVideoRecording(selected: CameraNodeInfo) {
        recordingTimerJob?.cancel()
        viewModelScope.launch {
            val previewSize = _uiState.value.effectivePreviewSize ?: selected.selectedPreviewSize
            val result = withContext(Dispatchers.IO) {
                controller.stopVideoRecording { entry -> appendLog(entry) }
            }
            _uiState.update { state ->
                val restored = if (previewSize != null) {
                    SessionVisualState.Streaming(selected.id, previewSize)
                } else {
                    state.sessionState
                }
                state.copy(sessionState = restored)
            }
            result.onSuccess { videoMedia ->
                _uiState.update { state ->
                    state.copy(
                        lastCapturedPhoto = videoMedia,
                        cameras = state.cameras.map { cam ->
                            if (cam.id == selected.id) {
                                cam.copy(
                                    testStatus = CameraTestStatus.CAPTURE_OK,
                                    lastCaptureUri = videoMedia.uri,
                                    lastError = null,
                                )
                            } else {
                                cam
                            }
                        },
                    )
                }
                showTemporaryBanner("Vidéo enregistrée (${videoMedia.resolutionLabel})")
            }.onFailure { err ->
                showTemporaryBanner("Échec sauvegarde vidéo : ${err.message}")
            }
        }
    }

    private fun captureStillPhoto(
        selected: CameraNodeInfo,
        displayRotation: Int,
        screenAspectPortrait: Float?,
        stateSnapshot: OpticaUiState,
    ) {
        viewModelScope.launch {
            val initialVisual = when {
                stateSnapshot.cameraMode == OpticaCameraMode.NIGHT ->
                    SessionVisualState.NightProcessing(selected.id, 0.08f)
                stateSnapshot.cameraMode == OpticaCameraMode.PORTRAIT ->
                    SessionVisualState.PortraitProcessing(selected.id, "Capture Portrait…")
                stateSnapshot.cameraMode == OpticaCameraMode.AI_CAM ->
                    SessionVisualState.AiCamProcessing(selected.id, "Analyse IA…")
                stateSnapshot.cameraMode == OpticaCameraMode.PHOTO && stateSnapshot.hdrMode == OpticaHdrMode.HDR_PLUS ->
                    SessionVisualState.HdrProcessing(selected.id, "Capture HDR+…")
                else -> SessionVisualState.Capturing(selected.id)
            }
            _uiState.update { it.copy(sessionState = initialVisual) }

            val result = withContext(Dispatchers.IO) {
                controller.captureStillPhoto(
                    displayRotation = displayRotation,
                    cameraMode = stateSnapshot.cameraMode,
                    aspectRatio = stateSnapshot.userSettings.aspectRatio,
                    screenAspectPortrait = screenAspectPortrait,
                    outputFormat = stateSnapshot.userSettings.outputFormat,
                    portraitApertureFStop = stateSnapshot.userSettings.portraitApertureFStop,
                    hdrMode = stateSnapshot.hdrMode,
                    onNightProgress = { p ->
                        _uiState.update { st ->
                            if (st.sessionState is SessionVisualState.NightProcessing) {
                                st.copy(sessionState = SessionVisualState.NightProcessing(selected.id, p))
                            } else {
                                st
                            }
                        }
                    },
                    onPortraitStage = { label ->
                        _uiState.update { st ->
                            if (st.sessionState is SessionVisualState.PortraitProcessing) {
                                st.copy(sessionState = SessionVisualState.PortraitProcessing(selected.id, label))
                            } else {
                                st
                            }
                        }
                    },
                    onHdrStage = { label ->
                        _uiState.update { st ->
                            when (st.sessionState) {
                                is SessionVisualState.HdrProcessing ->
                                    st.copy(sessionState = SessionVisualState.HdrProcessing(selected.id, label))
                                is SessionVisualState.PortraitProcessing ->
                                    st.copy(sessionState = SessionVisualState.PortraitProcessing(selected.id, label))
                                else -> st
                            }
                        }
                    },
                    onAiStage = { label ->
                        _uiState.update { st ->
                            if (st.sessionState is SessionVisualState.AiCamProcessing) {
                                st.copy(sessionState = SessionVisualState.AiCamProcessing(selected.id, label))
                            } else {
                                st
                            }
                        }
                    },
                    onLog = { entry -> appendLog(entry) },
                )
            }

            val previewSize = _uiState.value.effectivePreviewSize ?: selected.selectedPreviewSize
            _uiState.update { state ->
                val restoredState = if (previewSize != null &&
                    (state.sessionState is SessionVisualState.Capturing ||
                        state.sessionState is SessionVisualState.HdrProcessing ||
                        state.sessionState is SessionVisualState.PortraitProcessing ||
                        state.sessionState is SessionVisualState.AiCamProcessing ||
                        state.sessionState is SessionVisualState.NightProcessing)
                ) {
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
                if (photo.extraRawUri != null) {
                    showTemporaryBanner("Enregistré (${photo.resolutionLabel}) + RAW DNG")
                }
            }.onFailure { err ->
                showTemporaryBanner("Échec capture : ${err.message}")
            }
        }
    }

    fun onTapToFocus(
        normX: Float,
        normY: Float,
        viewX: Float,
        viewY: Float,
        displayNormX: Float = 0.5f,
        displayNormY: Float = 0.45f,
    ) {
        val session = _uiState.value.sessionState
        if (session !is SessionVisualState.Streaming && session !is SessionVisualState.Recording) return
        controller.updatePortraitFocusDisplayNorm(displayNormX, displayNormY)
        val reticleId = System.currentTimeMillis()
        _uiState.update {
            it.copy(
                focusReticle = FocusReticleState(
                    xPx = viewX,
                    yPx = viewY,
                    id = reticleId,
                    exposureBiasEv = 0f,
                    isLocked = false,
                ),
            )
        }
        scheduleReticleDismiss(reticleId, delayMs = 3600L)
        viewModelScope.launch(Dispatchers.IO) {
            val locked = controller.triggerTapToFocus(normX, normY) { entry -> appendLog(entry) }
            if (locked) {
                _uiState.update { state ->
                    val current = state.focusReticle
                    if (current?.id == reticleId) {
                        state.copy(focusReticle = current.copy(isLocked = true))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun setFocusExposureBiasEv(biasEv: Float) {
        val clamped = biasEv.coerceIn(-2.0f, 2.0f)
        val current = _uiState.value.focusReticle ?: return
        _uiState.update { state ->
            val reticle = state.focusReticle
            if (reticle != null) {
                state.copy(focusReticle = reticle.copy(exposureBiasEv = clamped))
            } else {
                state
            }
        }
        controller.updateExposureBiasEv(clamped)
        scheduleReticleDismiss(current.id, delayMs = 3600L)
    }

    fun touchFocusReticle() {
        val current = _uiState.value.focusReticle ?: return
        scheduleReticleDismiss(current.id, delayMs = 3600L)
    }

    private fun scheduleReticleDismiss(reticleId: Long, delayMs: Long) {
        reticleClearJob?.cancel()
        reticleClearJob = viewModelScope.launch {
            delay(delayMs)
            _uiState.update { state ->
                if (state.focusReticle?.id == reticleId) state.copy(focusReticle = null) else state
            }
        }
    }

    fun clearPortraitObjectFocus() {
        controller.clearPortraitObjectFocus()
        _livePortraitMask.value = null
        _uiState.update { it.copy(portraitSubjectMode = PortraitSubjectMode.STANDBY_SHARP) }
    }

    fun cycleFlashMode() {
        val state = _uiState.value
        val hasFlash = state.selectedCamera?.hasFlash == true
        if (!hasFlash) {
            showTemporaryBanner("Aucun flash disponible sur cet objectif")
            return
        }
        val next = if (state.cameraMode == OpticaCameraMode.VIDEO) {
            when (state.flashMode) {
                OpticaFlashMode.OFF -> OpticaFlashMode.TORCH
                else -> OpticaFlashMode.OFF
            }
        } else {
            when (state.flashMode) {
                OpticaFlashMode.OFF -> OpticaFlashMode.AUTO
                OpticaFlashMode.AUTO -> OpticaFlashMode.ON
                OpticaFlashMode.ON -> OpticaFlashMode.TORCH
                OpticaFlashMode.TORCH -> OpticaFlashMode.OFF
            }
        }
        _uiState.update { it.copy(flashMode = next) }
        controller.updateFlashMode(next)
    }

    fun cycleAspectRatio() {
        val next = when (_uiState.value.aspectRatio) {
            OpticaAspectRatio.RATIO_4_3 -> OpticaAspectRatio.RATIO_16_9
            OpticaAspectRatio.RATIO_16_9 -> OpticaAspectRatio.FULL_SCREEN
            OpticaAspectRatio.FULL_SCREEN -> OpticaAspectRatio.RATIO_4_3
        }
        setAspectRatio(next)
    }

    fun cycleHdrMode() {
        val next = when (_uiState.value.hdrMode) {
            OpticaHdrMode.OFF -> OpticaHdrMode.HDR
            OpticaHdrMode.HDR -> OpticaHdrMode.HDR_PLUS
            OpticaHdrMode.HDR_PLUS -> OpticaHdrMode.OFF
        }
        viewModelScope.launch {
            userPrefsRepo.setHdrMode(next)
        }
    }

    fun setAspectRatio(ratio: OpticaAspectRatio) {
        viewModelScope.launch {
            userPrefsRepo.setAspectRatio(ratio)
        }
    }

    fun toggleGrid() {
        val next = !_uiState.value.showGrid
        viewModelScope.launch {
            userPrefsRepo.setShowGrid(next)
        }
    }

    fun setPortraitAperture(fStop: Float) {
        val clamped = fStop.coerceIn(1.4f, 8.0f)
        controller.updatePortraitAperture(clamped)
        _uiState.update {
            it.copy(userSettings = it.userSettings.copy(portraitApertureFStop = clamped))
        }
        viewModelScope.launch {
            userPrefsRepo.setPortraitAperture(clamped)
        }
    }

    fun openPortraitEditor(uri: Uri) {
        editorPreviewRenderJob?.cancel()
        releaseEditorBitmaps()
        _uiState.update { it.copy(showPortraitEditor = true) }
        _portraitEditorState.value = PortraitEditorState(
            sourceUri = uri,
            isLoading = true,
        )
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            val bundle = withContext(Dispatchers.IO) {
                PortraitMetadataHelper.loadEditablePortraitBundle(appCtx, uri)
            }
            if (bundle == null) {
                _uiState.update { it.copy(showPortraitEditor = false) }
                _portraitEditorState.value = PortraitEditorState()
                showTemporaryBanner("Données bokeh non-destructives indisponibles")
                return@launch
            }
            activeEditorBundle = bundle
            val previewSharp = withContext(Dispatchers.Default) {
                val src = bundle.sharpBitmap
                val maxSide = 1280f
                val longSide = maxOf(src.width, src.height).coerceAtLeast(1)
                if (longSide > maxSide) {
                    val s = maxSide / longSide.toFloat()
                    Bitmap.createScaledBitmap(
                        src,
                        (src.width * s).toInt().coerceAtLeast(1),
                        (src.height * s).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    src.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
            val initialBokeh = withContext(Dispatchers.Default) {
                editorBokehProcessor.renderStillBokehWithMask(
                    sharpBitmap = previewSharp,
                    alphaMap = bundle.alphaMap,
                    maskW = bundle.maskWidth,
                    maskH = bundle.maskHeight,
                    apertureFStop = bundle.metadata.apertureFStop,
                    focusNormX = bundle.metadata.focusNormX,
                    focusNormY = bundle.metadata.focusNormY,
                    lensId = bundle.metadata.lensId,
                )
            }
            _portraitEditorState.value = PortraitEditorState(
                sourceUri = uri,
                sharpPreviewBitmap = previewSharp,
                bokehPreviewBitmap = initialBokeh,
                apertureFStop = bundle.metadata.apertureFStop.coerceIn(1.4f, 8.0f),
                focusNormX = bundle.metadata.focusNormX.coerceIn(0.05f, 0.95f),
                focusNormY = bundle.metadata.focusNormY.coerceIn(0.05f, 0.95f),
                lensId = bundle.metadata.lensId,
                isLoading = false,
                isRenderingPreview = false,
                isSaving = false,
            )
        }
    }

    fun updatePortraitEditorAperture(fStop: Float) {
        val clamped = fStop.coerceIn(1.4f, 8.0f)
        val cur = _portraitEditorState.value
        _portraitEditorState.value = cur.copy(apertureFStop = clamped)
        scheduleEditorPreviewRender(
            apertureFStop = clamped,
            focusNormX = cur.focusNormX,
            focusNormY = cur.focusNormY,
        )
    }

    fun updatePortraitEditorFocus(normX: Float, normY: Float) {
        val fx = normX.coerceIn(0.05f, 0.95f)
        val fy = normY.coerceIn(0.05f, 0.95f)
        val cur = _portraitEditorState.value
        _portraitEditorState.value = cur.copy(focusNormX = fx, focusNormY = fy)
        scheduleEditorPreviewRender(
            apertureFStop = cur.apertureFStop,
            focusNormX = fx,
            focusNormY = fy,
        )
    }

    private fun scheduleEditorPreviewRender(
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
    ) {
        val bundle = activeEditorBundle ?: return
        val sharpPreview = _portraitEditorState.value.sharpPreviewBitmap ?: return
        editorPreviewRenderJob?.cancel()
        editorPreviewRenderJob = viewModelScope.launch {
            delay(42L)
            _portraitEditorState.update { it.copy(isRenderingPreview = true) }
            val rendered = withContext(Dispatchers.Default) {
                editorBokehProcessor.renderStillBokehWithMask(
                    sharpBitmap = sharpPreview,
                    alphaMap = bundle.alphaMap,
                    maskW = bundle.maskWidth,
                    maskH = bundle.maskHeight,
                    apertureFStop = apertureFStop,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    lensId = bundle.metadata.lensId,
                )
            }
            val oldPreview = _portraitEditorState.value.bokehPreviewBitmap
            _portraitEditorState.update {
                it.copy(
                    bokehPreviewBitmap = rendered,
                    isRenderingPreview = false,
                )
            }
            if (oldPreview != null && oldPreview !== rendered && oldPreview !== sharpPreview && !oldPreview.isRecycled) {
                oldPreview.recycle()
            }
        }
    }

    fun saveEditedPortraitCopy() {
        val bundle = activeEditorBundle ?: return
        val edState = _portraitEditorState.value
        if (edState.isSaving) return
        _portraitEditorState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            val saveRes = withContext(Dispatchers.Default) {
                runCatching {
                    val fullRendered = editorBokehProcessor.renderStillBokehWithMask(
                        sharpBitmap = bundle.sharpBitmap,
                        alphaMap = bundle.alphaMap,
                        maskW = bundle.maskWidth,
                        maskH = bundle.maskHeight,
                        apertureFStop = edState.apertureFStop,
                        focusNormX = edState.focusNormX,
                        focusNormY = edState.focusNormY,
                        lensId = bundle.metadata.lensId,
                    )
                    val editId = PortraitMetadataHelper.newEditId()
                    val newMeta = PortraitXmpMetadata(
                        apertureFStop = edState.apertureFStop,
                        focusNormX = edState.focusNormX,
                        focusNormY = edState.focusNormY,
                        lensId = bundle.metadata.lensId,
                        maskWidth = bundle.maskWidth,
                        maskHeight = bundle.maskHeight,
                        editId = editId,
                    )
                    val rawJpeg = MediaStorageHelper.compressBitmapToJpeg(fullRendered, quality = 95)
                    val xmpJpeg = PortraitMetadataHelper.injectXmpIntoJpeg(
                        rawJpeg,
                        PortraitMetadataHelper.buildPortraitXmpXml(newMeta),
                    )
                    val sizeLabel = "${fullRendered.width}×${fullRendered.height}"
                    val thumb = Bitmap.createScaledBitmap(
                        fullRendered,
                        220.coerceAtMost(fullRendered.width),
                        ((220f / fullRendered.width.coerceAtLeast(1)) * fullRendered.height).toInt().coerceAtLeast(1),
                        true,
                    )
                    if (fullRendered !== bundle.sharpBitmap && !fullRendered.isRecycled) {
                        fullRendered.recycle()
                    }
                    val badge = if (bundle.metadata.lensId == "2") "2x" else if (bundle.metadata.lensId == "1") "Front" else "1x"
                    val uri = MediaStorageHelper.saveJpegCapture(
                        context = appCtx,
                        jpegBytes = xmpJpeg,
                        cameraId = bundle.metadata.lensId,
                        badge = badge,
                        suffix = "Portrait_Edit",
                    ).getOrThrow()
                    PortraitMetadataHelper.saveEditablePortraitBundle(
                        context = appCtx,
                        savedUri = uri,
                        sharpBaseBitmap = bundle.sharpBitmap,
                        alphaMap = bundle.alphaMap,
                        maskW = bundle.maskWidth,
                        maskH = bundle.maskHeight,
                        meta = newMeta,
                    )
                    CapturedPhoto(
                        uri = uri,
                        cameraId = bundle.metadata.lensId,
                        resolutionLabel = sizeLabel,
                        byteSize = xmpJpeg.size,
                        thumbnail = thumb,
                        isPortraitEditable = true,
                        portraitApertureFStop = edState.apertureFStop,
                        portraitLensId = bundle.metadata.lensId,
                    )
                }
            }
            saveRes.onSuccess { newPhoto ->
                _uiState.update { it.copy(lastCapturedPhoto = newPhoto) }
                closePortraitEditor()
                showTemporaryBanner("Portrait ré-édité enregistré (${String.format(Locale.US, "f/%.1f", edState.apertureFStop)})")
            }.onFailure { err ->
                _portraitEditorState.update { it.copy(isSaving = false) }
                showTemporaryBanner("Échec sauvegarde édition : ${err.message}")
            }
        }
    }

    fun closePortraitEditor() {
        editorPreviewRenderJob?.cancel()
        _uiState.update { it.copy(showPortraitEditor = false) }
        _portraitEditorState.value = PortraitEditorState()
        releaseEditorBitmaps()
    }

    private fun releaseEditorBitmaps() {
        val prev = _portraitEditorState.value
        val bundle = activeEditorBundle
        activeEditorBundle = null
        runCatching {
            if (prev.bokehPreviewBitmap != null &&
                prev.bokehPreviewBitmap !== prev.sharpPreviewBitmap &&
                !prev.bokehPreviewBitmap.isRecycled
            ) {
                prev.bokehPreviewBitmap.recycle()
            }
            if (prev.sharpPreviewBitmap != null &&
                prev.sharpPreviewBitmap !== bundle?.sharpBitmap &&
                !prev.sharpPreviewBitmap.isRecycled
            ) {
                prev.sharpPreviewBitmap.recycle()
            }
            if (bundle != null && !bundle.sharpBitmap.isRecycled) {
                bundle.sharpBitmap.recycle()
            }
        }
    }

    fun setThemePreference(theme: OpticaThemePreference) {
        viewModelScope.launch { userPrefsRepo.setThemePreference(theme) }
    }

    fun setPhotoResolution(res: OpticaPhotoResolution) {
        viewModelScope.launch { userPrefsRepo.setPhotoResolution(res) }
    }

    fun setOutputFormat(fmt: OpticaOutputFormat) {
        viewModelScope.launch { userPrefsRepo.setOutputFormat(fmt) }
    }

    fun setVideoResolution(res: OpticaVideoResolution) {
        viewModelScope.launch { userPrefsRepo.setVideoResolution(res) }
    }

    fun toggleEnabledMode(mode: OpticaCameraMode) {
        if (mode == OpticaCameraMode.PHOTO) {
            showTemporaryBanner("Le mode Photo reste toujours actif")
            return
        }
        val current = _uiState.value.userSettings.enabledModes.toMutableList()
        if (mode in current) {
            if (current.size <= 2) {
                showTemporaryBanner("Conservez au moins 2 modes actifs")
                return
            }
            current.remove(mode)
            if (_uiState.value.cameraMode == mode) {
                selectCameraMode(OpticaCameraMode.PHOTO)
            }
        } else {
            current.add(mode)
        }
        val ordered = OpticaCameraMode.entries.filter { it in current }
        _uiState.update { it.copy(userSettings = it.userSettings.copy(enabledModes = ordered)) }
        viewModelScope.launch { userPrefsRepo.setEnabledModes(ordered) }
    }

    fun resetEnabledModes() {
        val defaults = OpticaCameraMode.DEFAULT_MINIMAL_MODES
        if (_uiState.value.cameraMode !in defaults) {
            selectCameraMode(OpticaCameraMode.PHOTO)
        }
        _uiState.update { it.copy(userSettings = it.userSettings.copy(enabledModes = defaults)) }
        viewModelScope.launch { userPrefsRepo.setEnabledModes(defaults) }
    }

    fun exportReproductionGuidePdf(onReady: (Uri) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                OpticaPdfGuideExporter.generateGuidePdf(
                    context = getApplication(),
                    cameras = _uiState.value.cameras,
                    halCapabilities = _uiState.value.halCapabilities,
                )
            }
            result.onSuccess { uri ->
                onReady(uri)
            }.onFailure { err ->
                appendLog(
                    SessionLogEntry(
                        timestamp = "EXPORT",
                        cameraId = "-",
                        level = LogLevel.ERROR,
                        message = "Échec export guide PDF : ${err.message}",
                    ),
                )
                showTemporaryBanner("Erreur export PDF : ${err.message}")
            }
        }
    }

    fun setSettingsOpen(open: Boolean) {
        _uiState.update { it.copy(showSettingsSheet = open) }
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
            halCapabilities = state.halCapabilities,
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
        zoomIdleCollapseJob?.cancel()
        lensSwitchDebounceJob?.cancel()
        recordingTimerJob?.cancel()
        transitionClearJob?.cancel()
        openJob?.cancel()
        closeJob?.cancel()
        closingBadgeJob?.cancel()
        watchdogJob?.cancel()
        editorPreviewRenderJob?.cancel()
        releaseEditorBitmaps()
        controller.release()
        super.onCleared()
    }

    companion object {
        private const val PREFS_NAME = "optica_prefs"
        private const val KEY_TELE5X_WORKING_PROFILE = "tele5x_working_profile"
    }
}

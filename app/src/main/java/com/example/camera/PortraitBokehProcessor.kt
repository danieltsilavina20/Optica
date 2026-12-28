package com.example.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.camera.model.PortraitSubjectMode
import com.example.camera.model.SubjectBoxNorm
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class PortraitStillResult(
    val renderedBitmap: Bitmap,
    val alphaMap: FloatArray,
    val maskWidth: Int,
    val maskHeight: Int,
    val focusNormX: Float,
    val focusNormY: Float,
    val apertureFStop: Float,
    val lensId: String,
    val engineLabel: String,
    val depthCocMap: FloatArray? = null,
    val depthSpread: Float = 0f,
    val physicalDepthActive: Boolean = false,
)

data class LivePortraitMaskFrame(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val presenceAlpha: Float,
    val afFocused: Boolean,
    val focusNormX: Float = 0.5f,
    val focusNormY: Float = 0.45f,
    val focusDistanceNorm: Float = 0.5f,
    val detectedEyeFocusNorm: Pair<Float, Float>? = null,
    val detectedSubjectBox: SubjectBoxNorm? = null,
    val subjectMode: PortraitSubjectMode = PortraitSubjectMode.STANDBY_SHARP,
    val depthCalibrated: Boolean = false,
    val depthSpread: Float = 0f,
    val depthGeneration: Int = 0,
    val isDepthCalibrating: Boolean = false,
    val physicalDepthActive: Boolean = false,
    val capturedAtMs: Long = 0L,
    val shiftNormX: Float = 0f,
    val shiftNormY: Float = 0f,
    val shiftConfidence: Float = 0f,
)

enum class PortraitOpticalLens(
    val lensId: String,
    val focalEqMm: Float,
    val bokehScale: Float,
    val bgFloor: Float,
    val vignetteStrength: Float,
    val edgeFeatherLo: Float,
    val edgeFeatherHi: Float,
) {
    MAIN_27MM(
        lensId = "0",
        focalEqMm = 27f,
        bokehScale = 0.88f,
        bgFloor = 0.16f,
        vignetteStrength = 0.042f,
        edgeFeatherLo = 0.06f,
        edgeFeatherHi = 0.94f,
    ),
    TELE_50MM(
        lensId = "2",
        focalEqMm = 50f,
        bokehScale = 1.12f,
        bgFloor = 0.24f,
        vignetteStrength = 0.056f,
        edgeFeatherLo = 0.06f,
        edgeFeatherHi = 0.94f,
    ),
    FRONT_SELFIE(
        lensId = "1",
        focalEqMm = 26f,
        bokehScale = 0.84f,
        bgFloor = 0.14f,
        vignetteStrength = 0.036f,
        edgeFeatherLo = 0.05f,
        edgeFeatherHi = 0.95f,
    ),
    AI_OBJECT(
        lensId = "ai",
        focalEqMm = 35f,
        bokehScale = 0.94f,
        bgFloor = 0.16f,
        vignetteStrength = 0.040f,
        edgeFeatherLo = 0.08f,
        edgeFeatherHi = 0.92f,
    );

    companion object {
        fun fromLensId(lensId: String?, isFront: Boolean = false): PortraitOpticalLens = when {
            isFront || lensId == "1" -> FRONT_SELFIE
            lensId == "2" -> TELE_50MM
            lensId == "ai" -> AI_OBJECT
            else -> MAIN_27MM
        }
    }
}

/**
 * Natural optical Portrait & Bokeh engine calibrated to Xiaomi Mi Note 10 (tucana) lenses:
 * - Lens-aware optics: 27mm Main f/1.69, 50mm Leica-style Tele, 32MP Front Selfie
 * - Live Eye/Face Focus Anchor: uses ML Kit Face Detection landmarks to keep eyes & head
 *   naturally sharp while modulating optical DoF falloff
 * - Live preview: outputs a lightweight guided & motion-stabilized RG(BA) alpha+depth mask
 *   rendered on GPU with 4-level pure-background pull-push extrapolation & Optical Disc shaders
 * - Still capture: uses native C++20/NEON liboptica_bokeh.so 72-tap Leica cat's-eye optical disc
 */
class PortraitBokehProcessor(
    private val context: Context? = null,
) {

    private val segmentationEngine = PortraitSegmentationEngine(context)
    private val depthEstimator = OfflineDepthEstimator(context)

    @Volatile
    private var pendingTapDepthRefresh: Boolean = false

    @Volatile
    private var lastAppliedDepthGen: Int = 0

    private val liveFaceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
        FaceDetection.getClient(options)
    }

    private val stillFaceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.06f)
            .build()
        FaceDetection.getClient(options)
    }

    private var nativeSessionHandle: Long = -1L
    private var prevMask: FloatArray? = null
    private var prevLuma: FloatArray? = null
    private var prevMaskW: Int = 0
    private var prevMaskH: Int = 0
    private var kotlinPresenceFade: Float = 0f
    private var kotlinMissingFrames: Int = 0
    private var kotlinConfirmStreak: Int = 0
    private var liveFrameCounter: Int = 0
    private var cachedLiveFaces: List<Face> = emptyList()
    private var cachedEyeFocusNorm: Pair<Float, Float>? = null
    private var cachedFaceBoxNorm: SubjectBoxNorm? = null
    private var faceMissStreak: Int = 0

    private var prevFocusX: Float = 0.5f
    private var prevFocusY: Float = 0.45f
    private var prevWasHuman: Boolean = false

    // Last good live mask snapshot so still capture NEVER saves an unblurred photo when live bokeh worked!
    private class LiveMaskSnapshot(
        val alpha: FloatArray,
        val width: Int,
        val height: Int,
        val timestampMs: Long,
        val isHuman: Boolean,
        val focusNormX: Float,
        val focusNormY: Float,
    )

    @Volatile
    private var lastGoodLiveSnapshot: LiveMaskSnapshot? = null

    /**
     * Immediately drops stale temporal mask buffers on an explicit user tap-to-focus so the
     * first calibrated frame behind the optical rack-focus veil snaps purely to the new subject.
     */
    fun resetTemporalForNewTap() {
        prevMask = null
        prevLuma = null
        prevMaskW = 0
        prevMaskH = 0
        cachedEyeFocusNorm = null
        cachedFaceBoxNorm = null
        lastGoodLiveSnapshot = null
        kotlinMissingFrames = 0
        pendingTapDepthRefresh = true
        depthEstimator.resetLiveDepthCache()
    }

    private val srgbToLinearLut = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }
    private val linearToSrgbLut = IntArray(4097) { i ->
        val norm = (i / 4096.0).coerceIn(0.0, 1.0)
        (norm.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    private val liveDiscOffsets = buildFibonacciDisc(24)
    private val studioDiscOffsets = buildFibonacciDisc(72)

    private data class RawMaskResult(
        val buffer: FloatArray,
        val width: Int,
        val height: Int,
    )

    suspend fun processLiveMaskFrame(
        sourceBitmap: Bitmap,
        afFocused: Boolean = true,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        focusDistanceNorm: Float = 0.5f,
        allowTapObject: Boolean = false,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): LivePortraitMaskFrame? {
        return runCatching {
            // Live Bokeh runs strictly at full 25-30 Hz on ML Kit Selfie + tight GPU edge snap:
            // avoid background ViT depth CPU contention and global parallax drift on handheld motion.
            val liveDepth: DepthMapData? = null
            pendingTapDepthRefresh = false

            // Responsive face cadence: every 2 frames while actively tracking a face, every 4 when idle (cool thermals)
            val faceStride = if (cachedLiveFaces.isNotEmpty() || cachedFaceBoxNorm != null) 2 else 4
            val shouldRunFaces = (liveFrameCounter % faceStride == 0) || (liveFrameCounter <= 2)
            liveFrameCounter++
            val (segResult, faces) = if (shouldRunFaces) {
                coroutineScope {
                    val segDeferred = async { segmentationEngine.segmentLiveFrame(sourceBitmap) }
                    val faceDeferred = async {
                        runCatching { awaitFaces(liveFaceDetector, sourceBitmap) }.getOrDefault(emptyList())
                    }
                    val seg = segDeferred.await()
                    val detFaces = faceDeferred.await()
                    if (detFaces.isNotEmpty()) {
                        cachedLiveFaces = detFaces
                        faceMissStreak = 0
                    } else {
                        faceMissStreak++
                        if (faceMissStreak >= 5) {
                            cachedLiveFaces = emptyList()
                            cachedFaceBoxNorm = null
                        }
                    }
                    seg to detFaces
                }
            } else {
                segmentationEngine.segmentLiveFrame(sourceBitmap) to cachedLiveFaces
            }
            if (segResult == null) return@runCatching null
            val maskW = segResult.width
            val maskH = segResult.height
            val rawArray = segResult.alpha

            val sw = sourceBitmap.width.coerceAtLeast(1)
            val sh = sourceBitmap.height.coerceAtLeast(1)
            val eyeAnchor = if (shouldRunFaces && faces.isNotEmpty()) {
                extractDominantEyeFocusNorm(faces, sw, sh).also { cachedEyeFocusNorm = it }
            } else if (faceMissStreak >= 5) {
                null.also { cachedEyeFocusNorm = null }
            } else {
                cachedEyeFocusNorm
            }
            val faceBox = if (shouldRunFaces && faces.isNotEmpty()) {
                extractDominantSubjectBoxNorm(faces, sw, sh).also { nextBox ->
                    cachedFaceBoxNorm = smoothSubjectBox(cachedFaceBoxNorm, nextBox)
                }
                cachedFaceBoxNorm
            } else if (faceMissStreak >= 5) {
                null
            } else {
                cachedFaceBoxNorm
            }
            val activeFacesForMask = if (faces.isNotEmpty()) faces else if (faceMissStreak < 3) cachedLiveFaces else emptyList()
            val swF = sw.toFloat().coerceAtLeast(1f)
            val shF = sh.toFloat().coerceAtLeast(1f)
            val facesToReinforce = if (allowTapObject) {
                activeFacesForMask.filter { face ->
                    val b = face.boundingBox
                    val cx = (b.exactCenterX() / swF).coerceIn(0f, 1f)
                    val cy = (b.exactCenterY() / shF).coerceIn(0f, 1f)
                    val padX = (b.width() / swF) * 0.85f + 0.10f
                    val padY = (b.height() / shF) * 1.15f + 0.14f
                    kotlin.math.abs(focusNormX - cx) <= padX && kotlin.math.abs(focusNormY - cy) <= padY
                }
            } else {
                activeFacesForMask
            }
            if (facesToReinforce.isNotEmpty()) {
                reinforceFacesInMask(rawArray, maskW, maskH, facesToReinforce, sw, sh, minAlpha = 0.96f)
            }
            if (segResult.isHumanDetected || activeFacesForMask.isNotEmpty()) {
                PortraitSegmentationEngine.fillInteriorSubjectHoles(rawArray, maskW, maskH)
            }
            // Never let auto-eye tracking override an explicit user tap-to-focus coordinate!
            val effectiveFocusX = if (allowTapObject) focusNormX else (eyeAnchor?.first ?: focusNormX)
            val effectiveFocusY = if (allowTapObject) focusNormY else (eyeAnchor?.second ?: focusNormY)
            val lockMult = if (afFocused) 1.0f else 0.78f
            val focusGain = ((0.74f + 0.54f * focusDistanceNorm) * lockMult).coerceIn(0.68f, 1.28f)

            val maxMaskDim = 256f
            val scale = minOf(1f, maxMaskDim / maxOf(sw, sh).toFloat())
            val outW = (sw * scale).roundToInt().coerceIn(64, 256)
            val outH = (sh * scale).roundToInt().coerceIn(64, 256)
            val rgbaOut = ByteArray(outW * outH * 4)

            if (OpticaNativeEngine.isBokehLoaded) {
                if (nativeSessionHandle <= 0L) {
                    nativeSessionHandle = OpticaNativeEngine.createBokehSession()
                }
                if (nativeSessionHandle > 0L) {
                    val presence = OpticaNativeEngine.computePortraitLiveMask(
                        sessionHandle = nativeSessionHandle,
                        analysisBitmap = sourceBitmap,
                        rawMaskArray = rawArray,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        focusNormX = effectiveFocusX,
                        focusNormY = effectiveFocusY,
                        focusGain = focusGain,
                        outWidth = outW,
                        outHeight = outH,
                        allowTapObject = allowTapObject,
                        outRgbaMask = rgbaOut,
                    )
                    if (presence >= 0f) {
                        val resolvedMode = when {
                            presence <= 0.02f -> PortraitSubjectMode.STANDBY_SHARP
                            rgbaOut.size >= 3 && (rgbaOut[2].toInt() and 0xFF) >= 200 -> PortraitSubjectMode.HUMAN_ACTIVE
                            rgbaOut.size >= 3 && (rgbaOut[2].toInt() and 0xFF) >= 100 -> PortraitSubjectMode.TAP_OBJECT_ACTIVE
                            activeFacesForMask.isNotEmpty() || segResult.isHumanDetected -> PortraitSubjectMode.HUMAN_ACTIVE
                            else -> PortraitSubjectMode.STANDBY_SHARP
                        }
                        val depthFusion = applyLiveDepthFusionToRgba(
                            rgbaOut = rgbaOut,
                            outW = outW,
                            outH = outH,
                            liveDepth = liveDepth,
                            focusNormX = effectiveFocusX,
                            focusNormY = effectiveFocusY,
                            resolvedMode = resolvedMode,
                            activeFaces = facesToReinforce,
                            srcWidth = sw,
                            srcHeight = sh,
                        )
                        val finalMode = if (depthFusion != null && !depthFusion.shouldApplyBokeh && resolvedMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE) {
                            PortraitSubjectMode.STANDBY_SHARP
                        } else {
                            resolvedMode
                        }
                        val finalPresence = if (finalMode == PortraitSubjectMode.STANDBY_SHARP) 0f else presence
                        val depthGen = liveDepth?.generation ?: lastAppliedDepthGen
                        if (liveDepth != null) lastAppliedDepthGen = liveDepth.generation
                        val resolvedBox = faceBox ?: if (finalMode != PortraitSubjectMode.STANDBY_SHARP) {
                            extractRobustMaskSubjectBox(rgbaOut, outW, outH)
                        } else {
                            null
                        }
                        if (finalPresence > 0.15f && rgbaOut.size >= outW * outH * 4) {
                            snapshotLiveMask(rgbaOut, outW, outH, finalMode == PortraitSubjectMode.HUMAN_ACTIVE, effectiveFocusX, effectiveFocusY)
                        }
                        return@runCatching LivePortraitMaskFrame(
                            rgbaBytes = rgbaOut,
                            width = outW,
                            height = outH,
                            presenceAlpha = finalPresence,
                            afFocused = afFocused,
                            focusNormX = effectiveFocusX,
                            focusNormY = effectiveFocusY,
                            focusDistanceNorm = focusDistanceNorm,
                            detectedEyeFocusNorm = eyeAnchor,
                            detectedSubjectBox = resolvedBox,
                            subjectMode = finalMode,
                            depthCalibrated = depthFusion != null,
                            depthSpread = depthFusion?.depthSpread ?: 0f,
                            depthGeneration = depthGen,
                            isDepthCalibrating = depthEstimator.isCalibratingLive,
                            physicalDepthActive = depthFusion != null && depthFusion.shouldApplyBokeh,
                            capturedAtMs = capturedAtMs,
                            shiftNormX = 0f,
                            shiftNormY = 0f,
                            shiftConfidence = 0f,
                        )
                    }
                }
            }

            // Kotlin fallback producing the exact same RG(BA) mask buffer for GPU shader
            val fallbackFrame = buildKotlinFallbackLiveMask(
                sourceBitmap = sourceBitmap,
                rawMask = rawArray,
                maskW = maskW,
                maskH = maskH,
                outW = outW,
                outH = outH,
                focusNormX = effectiveFocusX,
                focusNormY = effectiveFocusY,
                focusGain = focusGain,
                afFocused = afFocused,
                focusDistanceNorm = focusDistanceNorm,
                detectedEyeFocusNorm = eyeAnchor,
                allowTapObject = allowTapObject,
                outRgba = rgbaOut,
            )
            val fallbackFusion = applyLiveDepthFusionToRgba(
                rgbaOut = fallbackFrame.rgbaBytes,
                outW = fallbackFrame.width,
                outH = fallbackFrame.height,
                liveDepth = liveDepth,
                focusNormX = effectiveFocusX,
                focusNormY = effectiveFocusY,
                resolvedMode = fallbackFrame.subjectMode,
                activeFaces = facesToReinforce,
                srcWidth = sw,
                srcHeight = sh,
            )
            val finalFallbackMode = if (fallbackFusion != null && !fallbackFusion.shouldApplyBokeh &&
                fallbackFrame.subjectMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE
            ) {
                PortraitSubjectMode.STANDBY_SHARP
            } else {
                fallbackFrame.subjectMode
            }
            val finalFallbackPresence = if (finalFallbackMode == PortraitSubjectMode.STANDBY_SHARP) 0f else fallbackFrame.presenceAlpha
            val fallbackDepthGen = liveDepth?.generation ?: lastAppliedDepthGen
            if (liveDepth != null) lastAppliedDepthGen = liveDepth.generation
            val fallbackBox = faceBox ?: if (finalFallbackMode != PortraitSubjectMode.STANDBY_SHARP) {
                extractRobustMaskSubjectBox(fallbackFrame.rgbaBytes, fallbackFrame.width, fallbackFrame.height)
            } else {
                null
            }
            if (finalFallbackPresence > 0.15f && fallbackFrame.rgbaBytes.size >= fallbackFrame.width * fallbackFrame.height * 4) {
                snapshotLiveMask(
                    fallbackFrame.rgbaBytes,
                    fallbackFrame.width,
                    fallbackFrame.height,
                    finalFallbackMode == PortraitSubjectMode.HUMAN_ACTIVE,
                    effectiveFocusX,
                    effectiveFocusY,
                )
            }
            fallbackFrame.copy(
                presenceAlpha = finalFallbackPresence,
                subjectMode = finalFallbackMode,
                detectedSubjectBox = fallbackBox,
                depthCalibrated = fallbackFusion != null,
                depthSpread = fallbackFusion?.depthSpread ?: 0f,
                depthGeneration = fallbackDepthGen,
                isDepthCalibrating = depthEstimator.isCalibratingLive,
                physicalDepthActive = fallbackFusion != null && fallbackFusion.shouldApplyBokeh,
                capturedAtMs = capturedAtMs,
                shiftNormX = 0f,
                shiftNormY = 0f,
                shiftConfidence = 0f,
            )
        }.getOrNull()
    }

    /**
     * Fuses the latest offline 3D neural depth map directly into the live RG(BA) mask texture:
     *  - Channel R: co-planar-safe foreground alpha (adjacent subjects/objects on same plane stay sharp)
     *  - Channel G: true physical Circle-of-Confusion (`0` = focal plane sharp, `255` = distant background)
     */
    private fun applyLiveDepthFusionToRgba(
        rgbaOut: ByteArray,
        outW: Int,
        outH: Int,
        liveDepth: DepthMapData?,
        focusNormX: Float,
        focusNormY: Float,
        resolvedMode: PortraitSubjectMode,
        activeFaces: List<Face>,
        srcWidth: Int,
        srcHeight: Int,
    ): DepthFusionResult? {
        if (liveDepth == null || resolvedMode == PortraitSubjectMode.STANDBY_SHARP) return null
        val n = outW * outH
        if (n <= 0 || rgbaOut.size < n * 4) return null
        val segAlpha = FloatArray(n) { i -> (rgbaOut[i * 4].toInt() and 0xFF) / 255f }
        // Inviolably reinforce ALL detected faces (e.g., parent + toddler) BEFORE passing protectCoreMask
        val reinforcedCore = segAlpha.copyOf()
        if (activeFaces.isNotEmpty() && resolvedMode == PortraitSubjectMode.HUMAN_ACTIVE) {
            reinforceFacesInMask(reinforcedCore, outW, outH, activeFaces, srcWidth, srcHeight, minAlpha = 0.98f)
        }
        val policy = when {
            resolvedMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE -> DepthScenePolicy.BOKEH_OBJECT
            activeFaces.size >= 2 -> DepthScenePolicy.BOKEH_GROUP
            else -> DepthScenePolicy.BOKEH_PORTRAIT
        }
        val fusion = DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = reinforcedCore,
            maskW = outW,
            maskH = outH,
            nearDepth = liveDepth.nearValues,
            depthW = liveDepth.width,
            depthH = liveDepth.height,
            focusNormX = focusNormX,
            focusNormY = focusNormY,
            policy = policy,
            hasMultipleFaces = activeFaces.size >= 2,
            protectCoreMask = if (resolvedMode == PortraitSubjectMode.HUMAN_ACTIVE) reinforcedCore else null,
            // Never let low-res live depth balloon the sharp contour outside the subject mask;
            // live depth drives progressive background bokeh softness cleanly without halo rims.
            allowCoPlanarExpansion = false,
        )
        if (!fusion.shouldApplyBokeh) {
            if (resolvedMode == PortraitSubjectMode.TAP_OBJECT_ACTIVE) {
                for (i in 0 until n) {
                    val p = i * 4
                    rgbaOut[p] = 0
                    rgbaOut[p + 1] = 0
                    rgbaOut[p + 2] = 0
                    rgbaOut[p + 3] = 255.toByte()
                }
            }
            return fusion
        }
        val outAlpha = fusion.refinedAlpha.copyOf()
        val outCoc = fusion.physicalDepthCoc.copyOf()
        if (activeFaces.isNotEmpty() && resolvedMode == PortraitSubjectMode.HUMAN_ACTIVE) {
            // Re-lock ALL detected faces sharp (alpha >= 0.98, CoC = 0) AFTER depth fusion
            val normFaces = activeFaces.map { f ->
                val b = f.boundingBox
                val swF = srcWidth.toFloat().coerceAtLeast(1f)
                val shF = srcHeight.toFloat().coerceAtLeast(1f)
                NormalizedFaceRect(
                    left = (b.left / swF).coerceIn(0f, 1f),
                    top = (b.top / shF).coerceIn(0f, 1f),
                    right = (b.right / swF).coerceIn(0f, 1f),
                    bottom = (b.bottom / shF).coerceIn(0f, 1f),
                )
            }
            MultiFaceMaskProtector.reinforceNormalizedFaces(
                mask = outAlpha,
                maskW = outW,
                maskH = outH,
                faces = normFaces,
                minAlpha = 0.98f,
                cocToZero = outCoc,
            )
        }
        for (i in 0 until n) {
            val p = i * 4
            rgbaOut[p] = (outAlpha[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
            rgbaOut[p + 1] = (outCoc[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
        return fusion
    }

    private fun snapshotLiveMask(
        rgba: ByteArray,
        w: Int,
        h: Int,
        isHuman: Boolean,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ) {
        val n = w * h
        if (w < 16 || h < 16 || rgba.size < n * 4) return
        val alpha = FloatArray(n)
        var fgHits = 0
        for (i in 0 until n) {
            val v = (rgba[i * 4].toInt() and 0xFF) / 255f
            alpha[i] = v
            if (v >= 0.45f) fgHits++
        }
        if (fgHits >= (n * 0.025f).toInt()) {
            lastGoodLiveSnapshot = LiveMaskSnapshot(
                alpha = alpha,
                width = w,
                height = h,
                timestampMs = System.currentTimeMillis(),
                isHuman = isHuman,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            )
        }
    }

    private fun getFreshLiveMaskSnapshot(
        maxAgeMs: Long = 450L,
        expectedFocusX: Float? = null,
        expectedFocusY: Float? = null,
        maxFocusDrift: Float = 0.10f,
    ): LiveMaskSnapshot? {
        val snap = lastGoodLiveSnapshot ?: return null
        val nowMs = System.currentTimeMillis()
        if (!isLiveSnapshotReusable(
                snapshotTimestampMs = snap.timestampMs,
                nowMs = nowMs,
                maxAgeMs = maxAgeMs,
                snapshotFocusX = snap.focusNormX,
                snapshotFocusY = snap.focusNormY,
                expectedFocusX = expectedFocusX,
                expectedFocusY = expectedFocusY,
                maxFocusDrift = maxFocusDrift,
            )
        ) {
            return null
        }
        return snap
    }

    private fun buildKotlinFallbackLiveMask(
        sourceBitmap: Bitmap,
        rawMask: FloatArray,
        maskW: Int,
        maskH: Int,
        outW: Int,
        outH: Int,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        afFocused: Boolean,
        focusDistanceNorm: Float,
        detectedEyeFocusNorm: Pair<Float, Float>? = null,
        allowTapObject: Boolean = false,
        outRgba: ByteArray,
    ): LivePortraitMaskFrame {
        var fgHits = 0
        var strongCore = 0
        for (v in rawMask) {
            if (v >= 0.54f) fgHits++
            if (v >= 0.86f) strongCore++
        }
        val nRaw = rawMask.size.coerceAtLeast(1)
        val cov = fgHits.toFloat() / nRaw
        val core = strongCore.toFloat() / nRaw
        val purity = strongCore.toFloat() / fgHits.coerceAtLeast(1)
        val validHuman = cov in 0.045f..0.84f && core >= 0.026f && purity >= 0.36f

        if (!validHuman && !allowTapObject) {
            prevMask = null
            prevLuma = null
            kotlinConfirmStreak = 0
            kotlinPresenceFade = 0f
            for (i in 0 until outW * outH) {
                val p = i * 4
                outRgba[p] = 0
                outRgba[p + 1] = 0
                outRgba[p + 2] = 0
                outRgba[p + 3] = 255.toByte()
            }
            return LivePortraitMaskFrame(
                rgbaBytes = outRgba,
                width = outW,
                height = outH,
                presenceAlpha = 0f,
                afFocused = afFocused,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
                focusDistanceNorm = focusDistanceNorm,
                detectedEyeFocusNorm = detectedEyeFocusNorm,
                subjectMode = PortraitSubjectMode.STANDBY_SHARP,
            )
        }

        val scaledBmp = if (sourceBitmap.width != outW || sourceBitmap.height != outH) {
            Bitmap.createScaledBitmap(sourceBitmap, outW, outH, true)
        } else {
            sourceBitmap
        }
        val pixels = IntArray(outW * outH)
        scaledBmp.getPixels(pixels, 0, outW, 0, 0, outW, outH)
        if (scaledBmp !== sourceBitmap) scaledBmp.recycle()

        val guideLuma = computeLumaArray(pixels)
        val rawSource: FloatArray
        val activeMode: PortraitSubjectMode
        val (tapHumanMean, tapHumanPeak) = if (allowTapObject && validHuman) {
            sampleTapHumanConfidence(rawMask, maskW, maskH, focusNormX, focusNormY)
        } else {
            1f to 1f
        }
        val userTappedOffHuman = allowTapObject && validHuman && tapHumanMean < 0.24f && tapHumanPeak < 0.42f
        val useHumanMode = validHuman && !userTappedOffHuman
        if (useHumanMode) {
            kotlinMissingFrames = 0
            kotlinConfirmStreak = (kotlinConfirmStreak + 1).coerceAtMost(12)
            kotlinPresenceFade = (kotlinPresenceFade + 0.25f).coerceAtMost(1f)
            rawSource = bilinearUpscaleMask(rawMask, maskW, maskH, outW, outH)
            if (allowTapObject) {
                isolateTappedHumanComponent(rawSource, outW, outH, focusNormX, focusNormY)
            }
            activeMode = PortraitSubjectMode.HUMAN_ACTIVE
        } else {
            val geodesicObj = buildGeodesicObjectMask(pixels, outW, outH, focusNormX, focusNormY, focusGain)
            if (!isValidTapObjectMask(geodesicObj, pixels, outW, outH)) {
                prevMask = null
                prevLuma = null
                kotlinConfirmStreak = 0
                kotlinPresenceFade = 0f
                for (i in 0 until outW * outH) {
                    val p = i * 4
                    outRgba[p] = 0
                    outRgba[p + 1] = 0
                    outRgba[p + 2] = 0
                    outRgba[p + 3] = 255.toByte()
                }
                return LivePortraitMaskFrame(
                    rgbaBytes = outRgba,
                    width = outW,
                    height = outH,
                    presenceAlpha = 0f,
                    afFocused = afFocused,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    focusDistanceNorm = focusDistanceNorm,
                    detectedEyeFocusNorm = detectedEyeFocusNorm,
                    subjectMode = PortraitSubjectMode.STANDBY_SHARP,
                )
            }
            kotlinConfirmStreak = 0
            kotlinMissingFrames = 0
            kotlinPresenceFade = (kotlinPresenceFade + 0.28f).coerceAtMost(1f)
            rawSource = geodesicObj
            activeMode = PortraitSubjectMode.TAP_OBJECT_ACTIVE
        }

        val focusJumped = kotlin.math.abs(focusNormX - prevFocusX) > 0.08f ||
            kotlin.math.abs(focusNormY - prevFocusY) > 0.08f ||
            useHumanMode != prevWasHuman
        prevFocusX = focusNormX
        prevFocusY = focusNormY
        prevWasHuman = useHumanMode

        val refined = guidedFilter(
            guide = guideLuma,
            src = rawSource,
            w = outW,
            h = outH,
            radius = 2,
            eps = 0.0009f,
        )

        val pMask = prevMask
        val pLuma = prevLuma
        if (!focusJumped && pMask != null && pLuma != null && prevMaskW == outW && prevMaskH == outH) {
            for (i in refined.indices) {
                val dl = kotlin.math.abs(guideLuma[i] - pLuma[i]) * 255f
                val da = kotlin.math.abs(refined[i] - pMask[i])
                val motion = ((dl - 2.0f) / 7.5f).coerceIn(0f, 1f)
                val jump = ((da - 0.08f) / 0.22f).coerceIn(0f, 1f)
                val w = (0.88f + 0.11f * maxOf(motion, jump)).coerceIn(0.88f, 0.99f)
                refined[i] = (pMask[i] * (1f - w) + refined[i] * w).coerceIn(0f, 1f)
            }
        }
        prevMask = refined
        prevLuma = guideLuma
        prevMaskW = outW
        prevMaskH = outH

        val depth = buildContinuousDepthFalloff(refined, outW, outH, focusNormY)
        val roleByte = if (activeMode == PortraitSubjectMode.HUMAN_ACTIVE) 255.toByte() else 128.toByte()
        for (i in refined.indices) {
            val p = i * 4
            outRgba[p] = (refined[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
            outRgba[p + 1] = (depth[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
            outRgba[p + 2] = roleByte
            outRgba[p + 3] = 255.toByte()
        }
        return LivePortraitMaskFrame(
            rgbaBytes = outRgba,
            width = outW,
            height = outH,
            presenceAlpha = kotlinPresenceFade.coerceIn(0f, 1f),
            afFocused = afFocused,
            focusNormX = focusNormX,
            focusNormY = focusNormY,
            focusDistanceNorm = focusDistanceNorm,
            detectedEyeFocusNorm = detectedEyeFocusNorm,
            subjectMode = activeMode,
        )
    }

    suspend fun processStillPortrait(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        focusDistanceGain: Float = 1.0f,
        lensId: String = "0",
        allowTapObject: Boolean = false,
        depthPolicyOverride: DepthScenePolicy? = null,
        onStage: (String) -> Unit = {},
    ): Bitmap = processStillPortraitWithData(
        fullResBitmap = fullResBitmap,
        apertureFStop = apertureFStop,
        focusNormX = focusNormX,
        focusNormY = focusNormY,
        focusDistanceGain = focusDistanceGain,
        lensId = lensId,
        allowTapObject = allowTapObject,
        depthPolicyOverride = depthPolicyOverride,
        onStage = onStage,
    ).renderedBitmap

    suspend fun processStillPortraitWithData(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        focusDistanceGain: Float = 1.0f,
        lensId: String = "0",
        allowTapObject: Boolean = false,
        depthPolicyOverride: DepthScenePolicy? = null,
        onStage: (String) -> Unit = {},
    ): PortraitStillResult {
        val fallbackMaskW = 64
        val fallbackMaskH = 64
        return try {
            onStage("Segmentation précision…")
            // 512px analysis is ~2.2x faster than 768px on Snapdragon 730G with crisp guided-filtered hair/edges
            val maxAnalysisDim = 512
            val scale = minOf(
                1f,
                maxAnalysisDim.toFloat() / maxOf(fullResBitmap.width, fullResBitmap.height).coerceAtLeast(1),
            )
            val analysisBitmap = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    fullResBitmap,
                    (fullResBitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (fullResBitmap.height * scale).roundToInt().coerceAtLeast(1),
                    true,
                )
            } else {
                fullResBitmap
            }

            val aW = analysisBitmap.width
            val aH = analysisBitmap.height
            val lensProfile = PortraitOpticalLens.fromLensId(lensId)
            val dofGain = (focusDistanceGain.coerceIn(0.75f, 1.32f) * lensProfile.bokehScale).coerceIn(0.72f, 1.55f)

            try {
                val faces = runCatching { awaitFaces(stillFaceDetector, analysisBitmap) }.getOrDefault(emptyList())
                val eyeAnchor = extractDominantEyeFocusNorm(faces, aW, aH)
                val userOverrodeFocus = allowTapObject ||
                    kotlin.math.abs(focusNormX - 0.5f) > 0.08f ||
                    kotlin.math.abs(focusNormY - 0.45f) > 0.10f
                val effectiveFocusX = if (userOverrodeFocus || eyeAnchor == null) focusNormX else eyeAnchor.first
                val effectiveFocusY = if (userOverrodeFocus || eyeAnchor == null) focusNormY else eyeAnchor.second

                val freshLive = getFreshLiveMaskSnapshot(
                    maxAgeMs = 450L,
                    expectedFocusX = effectiveFocusX,
                    expectedFocusY = effectiveFocusY,
                    maxFocusDrift = 0.10f,
                )
                val effectiveAllowTap = allowTapObject || (freshLive != null)

                val segData = segmentationEngine.segmentStillPortrait(
                    analysisBitmap = analysisBitmap,
                    focusNormX = effectiveFocusX,
                    focusNormY = effectiveFocusY,
                    focusGain = dofGain,
                    hasDetectedFaces = faces.isNotEmpty(),
                    allowTapObject = effectiveAllowTap,
                )
                var rawBuffer = segData.alpha
                var rawW = segData.width
                var rawH = segData.height
                var engineUsed = segData.engineLabel
                var hasHuman = faces.isNotEmpty() || segData.isHumanDetected

                val analysisPixels = IntArray(aW * aH)
                analysisBitmap.getPixels(analysisPixels, 0, aW, 0, 0, aW, aH)

                // Match live tap arbitration on still capture: tapping off a person onto an object locks the object!
                if (allowTapObject && hasHuman) {
                    val (tapMean, tapPeak) = sampleTapHumanConfidence(rawBuffer, rawW, rawH, effectiveFocusX, effectiveFocusY)
                    if (tapMean < 0.24f && tapPeak < 0.42f) {
                        val geoW = (aW / 3).coerceIn(120, 256)
                        val geoH = ((geoW.toFloat() * aH) / aW.coerceAtLeast(1)).roundToInt().coerceIn(90, 256)
                        val geoField = FloatArray(geoW * geoH)
                        val nativeGeoOk = OpticaNativeEngine.isBokehLoaded &&
                            OpticaNativeEngine.computeGeodesicStillMask(
                                analysisBitmap = analysisBitmap,
                                focusNormX = effectiveFocusX,
                                focusNormY = effectiveFocusY,
                                focusGain = dofGain,
                                outWidth = geoW,
                                outHeight = geoH,
                                outMask = geoField,
                            )
                        val objMask = if (nativeGeoOk) {
                            geoField
                        } else {
                            val geoBmp = Bitmap.createScaledBitmap(analysisBitmap, geoW, geoH, true)
                            val geoPix = IntArray(geoW * geoH)
                            geoBmp.getPixels(geoPix, 0, geoW, 0, 0, geoW, geoH)
                            geoBmp.recycle()
                            buildGeodesicObjectMask(geoPix, geoW, geoH, effectiveFocusX, effectiveFocusY, dofGain)
                        }
                        if (objMask.any { it >= 0.48f }) {
                            rawBuffer = objMask
                            rawW = geoW
                            rawH = geoH
                            hasHuman = false
                            engineUsed = "TapObjectGeodesic"
                        }
                    } else {
                        val aWf = aW.toFloat().coerceAtLeast(1f)
                        val aHf = aH.toFloat().coerceAtLeast(1f)
                        val tappedFaces = faces.filter { face ->
                            val b = face.boundingBox
                            val cx = (b.exactCenterX() / aWf).coerceIn(0f, 1f)
                            val cy = (b.exactCenterY() / aHf).coerceIn(0f, 1f)
                            val padX = (b.width() / aWf) * 0.85f + 0.10f
                            val padY = (b.height() / aHf) * 1.15f + 0.14f
                            kotlin.math.abs(effectiveFocusX - cx) <= padX && kotlin.math.abs(effectiveFocusY - cy) <= padY
                        }
                        if (tappedFaces.isNotEmpty()) {
                            reinforceFacesInMask(rawBuffer, rawW, rawH, tappedFaces, aW, aH, minAlpha = 0.96f)
                        }
                        isolateTappedHumanComponent(rawBuffer, rawW, rawH, effectiveFocusX, effectiveFocusY)
                    }
                } else if (faces.isNotEmpty()) {
                    reinforceFacesInMask(rawBuffer, rawW, rawH, faces, aW, aH, minAlpha = 0.96f)
                }

                var hasSubject = when {
                    hasHuman -> rawBuffer.any { it >= 0.40f }
                    effectiveAllowTap -> rawBuffer.any { it >= 0.48f }
                    else -> false
                }

                // Guaranteed safety net: if still segmentation missed, reuse the exact live mask that worked on screen!
                if (!hasSubject && freshLive != null) {
                    Log.w("OpticaBokeh", "Still segmentation missed ($engineUsed); reusing fresh live mask ${freshLive.width}x${freshLive.height}")
                    rawBuffer = freshLive.alpha.copyOf()
                    rawW = freshLive.width
                    rawH = freshLive.height
                    hasHuman = freshLive.isHuman
                    engineUsed = "LiveMaskReuse"
                    if (faces.isNotEmpty()) {
                        reinforceFacesInMask(rawBuffer, rawW, rawH, faces, aW, aH, minAlpha = 0.96f)
                    }
                    PortraitSegmentationEngine.fillInteriorSubjectHoles(rawBuffer, rawW, rawH)
                    hasSubject = true
                }

                if (!hasSubject) {
                    Log.w("OpticaBokeh", "No subject detected in BOKEH still capture (engine=$engineUsed, faces=${faces.size}, allowTap=$effectiveAllowTap)")
                    return PortraitStillResult(
                        renderedBitmap = fullResBitmap,
                        alphaMap = FloatArray(fallbackMaskW * fallbackMaskH),
                        maskWidth = fallbackMaskW,
                        maskHeight = fallbackMaskH,
                        focusNormX = effectiveFocusX,
                        focusNormY = effectiveFocusY,
                        apertureFStop = apertureFStop.coerceIn(1.4f, 8.0f),
                        lensId = lensId,
                        engineLabel = "StandbySharp",
                    )
                }

                val coarseAnalysis = bilinearUpscaleMask(rawBuffer, rawW, rawH, aW, aH)
                // Single crisp edge-refinement pass (NO stacked guided/bilateral smear!):
                // when liboptica_matte.so is active, it performs the sole guided polish + bilinear
                // hair decontamination directly below; otherwise run one tight Kotlin guided filter.
                val basePolished = if (OpticaNativeEngine.isMatteLoaded) {
                    FloatArray(coarseAnalysis.size) { i -> coarseAnalysis[i].coerceIn(0f, 1f) }
                } else {
                    val guideLuma = computeLumaArray(analysisPixels)
                    val singleGf = guidedFilter(
                        guide = guideLuma,
                        src = coarseAnalysis,
                        w = aW,
                        h = aH,
                        radius = (min(aW, aH) / 72).coerceIn(3, 5),
                        eps = 0.0012f,
                    )
                    FloatArray(singleGf.size) { i -> singleGf[i].coerceIn(0f, 1f) }
                }

                // Hair-strand preservation without double-blurring body edges
                val rawHair = segData.hairAlpha
                val hairPolished = if (engineUsed != "LiveMaskReuse" && rawHair != null && rawHair.size >= segData.width * segData.height) {
                    val coarseHair = bilinearUpscaleMask(rawHair, segData.width, segData.height, aW, aH)
                    FloatArray(basePolished.size) { i ->
                        val hProb = coarseHair[i]
                        if (hProb > 0.12f) {
                            val blend = smoothStep(0.12f, 0.56f, hProb)
                            basePolished[i] * (1f - blend * 0.45f) + coarseAnalysis[i].coerceIn(0f, 1f) * (blend * 0.45f)
                        } else {
                            basePolished[i]
                        }
                    }
                } else {
                    basePolished
                }
                var outAlpha = hairPolished
                if (faces.isNotEmpty()) {
                    reinforceFacesInMask(outAlpha, aW, aH, faces, aW, aH, minAlpha = 0.98f)
                }

                // True offline 3D monocular depth AI fusion: preserves co-planar adjacent subjects/objects
                // and computes real focal-plane Circle-of-Confusion for progressive optical bokeh.
                onStage("Profondeur 3D IA offline…")
                val stillDepth = depthEstimator.estimateStillDepth(analysisBitmap, targetMaxSide = 280)
                var depthCocForRender: FloatArray? = null
                var depthSpread = 0f
                var physicalDepthActive = false
                if (stillDepth != null) {
                    val policy = when {
                        depthPolicyOverride == DepthScenePolicy.AI_CAM_PORTRAIT && faces.size >= 2 -> DepthScenePolicy.AI_CAM_GROUP
                        depthPolicyOverride != null -> depthPolicyOverride
                        !hasHuman -> DepthScenePolicy.BOKEH_OBJECT
                        faces.size >= 2 -> DepthScenePolicy.BOKEH_GROUP
                        else -> DepthScenePolicy.BOKEH_PORTRAIT
                    }
                    val fusion = DepthPlaneFusionEngine.fuseWithSegmentation(
                        segAlpha = outAlpha,
                        maskW = aW,
                        maskH = aH,
                        nearDepth = stillDepth.nearValues,
                        depthW = stillDepth.width,
                        depthH = stillDepth.height,
                        focusNormX = effectiveFocusX,
                        focusNormY = effectiveFocusY,
                        policy = policy,
                        apertureFStop = apertureFStop,
                        hasMultipleFaces = faces.size >= 2,
                        protectCoreMask = if (hasHuman) hairPolished else null,
                    )
                    depthSpread = fusion.depthSpread
                    if (!fusion.shouldApplyBokeh && depthPolicyOverride != null) {
                        // AI Cam safety: flat or all-distant scenes stay 100% crisp with zero fake bokeh
                        return PortraitStillResult(
                            renderedBitmap = fullResBitmap,
                            alphaMap = FloatArray(aW * aH) { 1f },
                            maskWidth = aW,
                            maskHeight = aH,
                            focusNormX = effectiveFocusX,
                            focusNormY = effectiveFocusY,
                            apertureFStop = apertureFStop.coerceIn(1.4f, 8.0f),
                            lensId = lensId,
                            engineLabel = "$engineUsed + DepthFlatSharp",
                            depthCocMap = fusion.physicalDepthCoc,
                            depthSpread = depthSpread,
                            physicalDepthActive = true,
                        )
                    }
                    if (fusion.shouldApplyBokeh) {
                        outAlpha = fusion.refinedAlpha.copyOf()
                        val cocCopy = fusion.physicalDepthCoc.copyOf()
                        if (faces.isNotEmpty()) {
                            val normFaces = faces.map { f ->
                                val b = f.boundingBox
                                val swF = analysisBitmap.width.toFloat().coerceAtLeast(1f)
                                val shF = analysisBitmap.height.toFloat().coerceAtLeast(1f)
                                NormalizedFaceRect(
                                    left = (b.left / swF).coerceIn(0f, 1f),
                                    top = (b.top / shF).coerceIn(0f, 1f),
                                    right = (b.right / swF).coerceIn(0f, 1f),
                                    bottom = (b.bottom / shF).coerceIn(0f, 1f),
                                )
                            }
                            MultiFaceMaskProtector.reinforceNormalizedFaces(
                                mask = outAlpha,
                                maskW = aW,
                                maskH = aH,
                                faces = normFaces,
                                minAlpha = 0.98f,
                                cocToZero = cocCopy,
                            )
                        }
                        depthCocForRender = cocCopy
                        physicalDepthActive = true
                        engineUsed = "$engineUsed + ${stillDepth.modelLabel}"
                    }
                }

                // Hair/ear wispy edge polish & sky/wall color decontamination via liboptica_matte.so
                // Always operate on a dedicated mutable copy so fullResBitmap stays untouched for backup/XMP.
                var matteSrcBitmap = fullResBitmap
                val mutableMatte = if (OpticaNativeEngine.isMatteLoaded && aW >= 8 && aH >= 8 && outAlpha.size >= aW * aH) {
                    runCatching { fullResBitmap.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()
                } else if (OpticaNativeEngine.isDetailLoaded) {
                    runCatching { fullResBitmap.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()
                } else {
                    null
                }
                if (mutableMatte != null) {
                    if (OpticaNativeEngine.isMatteLoaded && aW >= 8 && aH >= 8 && outAlpha.size >= aW * aH) {
                        val alphaBytes = ByteArray(aW * aH) { idx ->
                            (outAlpha[idx].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                        }
                        if (OpticaNativeEngine.refineHairAndDecontaminate(
                                srcBitmap = mutableMatte,
                                alphaBytes = alphaBytes,
                                maskWidth = aW,
                                maskHeight = aH,
                                decontaminateStrength = 0.60f,
                            )
                        ) {
                            for (i in 0 until (aW * aH)) {
                                outAlpha[i] = (alphaBytes[i].toInt() and 0xFF) / 255f
                            }
                            if (faces.isNotEmpty()) {
                                val swF = aW.toFloat().coerceAtLeast(1f)
                                val shF = aH.toFloat().coerceAtLeast(1f)
                                val normFaces = faces.map { f ->
                                    val b = f.boundingBox
                                    NormalizedFaceRect(
                                        left = (b.left / swF).coerceIn(0f, 1f),
                                        top = (b.top / shF).coerceIn(0f, 1f),
                                        right = (b.right / swF).coerceIn(0f, 1f),
                                        bottom = (b.bottom / shF).coerceIn(0f, 1f),
                                    )
                                }
                                MultiFaceMaskProtector.reinforceNormalizedFaces(
                                    mask = outAlpha,
                                    maskW = aW,
                                    maskH = aH,
                                    faces = normFaces,
                                    minAlpha = 0.98f,
                                    cocToZero = depthCocForRender,
                                )
                            }
                            engineUsed = "$engineUsed + Matte"
                        }
                    }
                    // Enhance detail BEFORE bokeh so only the sharp subject gets micro-contrast (never sharpening bokeh noise/halos!)
                    OpticaNativeEngine.enhanceDetail(mutableMatte, detailStrength = 0.28f, caSuppressStrength = 0.36f)
                    matteSrcBitmap = mutableMatte
                }

                val rendered = try {
                    renderStillBokehWithMask(
                        sharpBitmap = matteSrcBitmap,
                        alphaMap = outAlpha,
                        maskW = aW,
                        maskH = aH,
                        apertureFStop = apertureFStop,
                        focusNormX = effectiveFocusX,
                        focusNormY = effectiveFocusY,
                        focusDistanceGain = focusDistanceGain,
                        lensId = lensId,
                        customDepthMap = depthCocForRender,
                        onStage = onStage,
                    )
                } finally {
                    if (matteSrcBitmap !== fullResBitmap && !matteSrcBitmap.isRecycled) {
                        matteSrcBitmap.recycle()
                    }
                }

                PortraitStillResult(
                    renderedBitmap = rendered,
                    alphaMap = outAlpha,
                    maskWidth = aW,
                    maskHeight = aH,
                    focusNormX = effectiveFocusX,
                    focusNormY = effectiveFocusY,
                    apertureFStop = apertureFStop.coerceIn(1.4f, 8.0f),
                    lensId = lensId,
                    engineLabel = engineUsed,
                    depthCocMap = depthCocForRender,
                    depthSpread = depthSpread,
                    physicalDepthActive = physicalDepthActive,
                )
            } finally {
                if (analysisBitmap !== fullResBitmap && !analysisBitmap.isRecycled) {
                    analysisBitmap.recycle()
                }
            }
        } catch (t: Throwable) {
            Log.w("OpticaBokeh", "processStillPortraitWithData failed: ${t.javaClass.simpleName}: ${t.message}")
            PortraitStillResult(
                renderedBitmap = fullResBitmap,
                alphaMap = FloatArray(fallbackMaskW * fallbackMaskH),
                maskWidth = fallbackMaskW,
                maskHeight = fallbackMaskH,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
                apertureFStop = apertureFStop.coerceIn(1.4f, 8.0f),
                lensId = lensId,
                engineLabel = "Fallback",
            )
        }
    }

    /**
     * Renders optical Circle-of-Confusion bokeh over any sharp source image + saved alpha mask.
     * Used both right after shutter capture AND during interactive post-capture re-editing (f/1.4..f/8.0).
     */
    fun renderStillBokehWithMask(
        sharpBitmap: Bitmap,
        alphaMap: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        focusDistanceGain: Float = 1.0f,
        lensId: String = "2",
        customDepthMap: FloatArray? = null,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        val clampedAperture = apertureFStop.coerceIn(1.4f, 8.0f)
        val lensProfile = PortraitOpticalLens.fromLensId(lensId)
        val dofGain = (focusDistanceGain.coerceIn(0.72f, 1.30f) * lensProfile.bokehScale).coerceIn(0.60f, 1.48f)
        val depthMap = if (customDepthMap != null && customDepthMap.size >= maskW * maskH) {
            customDepthMap
        } else {
            buildContinuousDepthFalloff(
                alpha = alphaMap,
                w = maskW,
                h = maskH,
                focusNormY = focusNormY,
            )
        }

        onStage("Rendu bokeh optique FBO…")
        val glRendered = StillBokehGLRenderer.renderOpticalBokeh(
            sharpBitmap = sharpBitmap,
            alphaMap = alphaMap,
            depthMap = depthMap,
            maskW = maskW,
            maskH = maskH,
            apertureFStop = clampedAperture,
            focusNormX = focusNormX,
            focusNormY = focusNormY,
            lensProfile = lensProfile,
            focusDistanceGain = focusDistanceGain,
        )
        if (glRendered != null) {
            return glRendered
        }

        // Native C++ fallback if headless/EGL unavailable
        onStage("Bokeh optique C++…")
        val fullLong = maxOf(sharpBitmap.width, sharpBitmap.height).coerceAtLeast(1)
        val workScale = minOf(0.60f, 1920f / fullLong.toFloat())
        val workW = (sharpBitmap.width * workScale).roundToInt().coerceAtLeast(1)
        val workH = (sharpBitmap.height * workScale).roundToInt().coerceAtLeast(1)
        val workBmp = Bitmap.createScaledBitmap(sharpBitmap, workW, workH, true)

        if (OpticaNativeEngine.isPsfLoaded && maskW >= 8 && maskH >= 8 && alphaMap.size >= maskW * maskH) {
            val psfBmp = workBmp.copy(Bitmap.Config.ARGB_8888, true)
            val alphaBytes = ByteArray(maskW * maskH) { idx ->
                (alphaMap[idx].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
            val cocBytes = ByteArray(maskW * maskH) { idx ->
                (depthMap[idx].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
            val maxR = (apertureToBlurRadius(clampedAperture, workW) * dofGain).coerceIn(3.5f, 44f)
            val psfOk = OpticaNativeEngine.renderAperturePsfBokeh(
                bitmap = psfBmp,
                alphaBytes = alphaBytes,
                cocBytes = cocBytes,
                maskWidth = maskW,
                maskHeight = maskH,
                maxBlurRadiusPx = maxR,
                apertureFStop = clampedAperture,
                highlightBoost = if (clampedAperture <= 4.0f) 0.50f else 0.28f,
            )
            if (psfOk) {
                workBmp.recycle()
                val bokehPix = IntArray(workW * workH)
                psfBmp.getPixels(bokehPix, 0, workW, 0, 0, workW, workH)
                psfBmp.recycle()
                val composited = compositeCrispSubjectOverNativeBokeh(
                    sharp = sharpBitmap,
                    bokehPix = bokehPix,
                    workW = workW,
                    workH = workH,
                    alphaMap = alphaMap,
                    maskW = maskW,
                    maskH = maskH,
                )
                return composited
            }
            psfBmp.recycle()
        }

        if (OpticaNativeEngine.isBokehLoaded) {
            val bokehWorkBmp = Bitmap.createBitmap(workW, workH, Bitmap.Config.ARGB_8888)
            val ok = if (customDepthMap != null && customDepthMap.size >= maskW * maskH) {
                OpticaNativeEngine.renderOpticalPortraitWithDepth(
                    srcBitmap = workBmp,
                    dstBitmap = bokehWorkBmp,
                    maskArray = alphaMap,
                    maskWidth = maskW,
                    maskHeight = maskH,
                    depthCocArray = customDepthMap,
                    depthWidth = maskW,
                    depthHeight = maskH,
                    apertureFStop = clampedAperture,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    liveOverlayMode = false,
                    focusGain = dofGain,
                )
            } else {
                OpticaNativeEngine.renderOpticalPortrait(
                    srcBitmap = workBmp,
                    dstBitmap = bokehWorkBmp,
                    maskArray = alphaMap,
                    maskWidth = maskW,
                    maskHeight = maskH,
                    apertureFStop = clampedAperture,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    liveOverlayMode = false,
                    focusGain = dofGain,
                )
            }
            if (ok) {
                workBmp.recycle()
                val bokehPix = IntArray(workW * workH)
                bokehWorkBmp.getPixels(bokehPix, 0, workW, 0, 0, workW, workH)
                bokehWorkBmp.recycle()
                val composited = compositeCrispSubjectOverNativeBokeh(
                    sharp = sharpBitmap,
                    bokehPix = bokehPix,
                    workW = workW,
                    workH = workH,
                    alphaMap = alphaMap,
                    maskW = maskW,
                    maskH = maskH,
                )
                return composited
            }
            bokehWorkBmp.recycle()
            Log.w("OpticaBokeh", "Native renderOpticalPortrait returned false; falling back to Kotlin multi-depth disc bokeh")
        }

        val workPix = IntArray(workW * workH)
        workBmp.getPixels(workPix, 0, workW, 0, 0, workW, workH)
        workBmp.recycle()

        val workAlpha = bilinearUpscaleMask(alphaMap, maskW, maskH, workW, workH)
        val farRadius = (apertureToBlurRadius(clampedAperture, workW) * dofGain).coerceIn(3.5f, 40f)
        val midRadius = (farRadius * 0.56f).coerceAtLeast(1.8f)
        val nearRadius = (farRadius * 0.24f).coerceAtLeast(1.1f)

        val nearPix = renderForegroundExcludedOpticalBokeh(
            srcPixels = workPix,
            fgAlpha = workAlpha,
            w = workW,
            h = workH,
            radius = nearRadius,
            offsets = liveDiscOffsets,
            highlightBloom = false,
        )
        val midPix = renderForegroundExcludedOpticalBokeh(
            srcPixels = workPix,
            fgAlpha = workAlpha,
            w = workW,
            h = workH,
            radius = midRadius,
            offsets = studioDiscOffsets,
            highlightBloom = clampedAperture <= 5.0f,
        )
        val farPix = renderForegroundExcludedOpticalBokeh(
            srcPixels = workPix,
            fgAlpha = workAlpha,
            w = workW,
            h = workH,
            radius = farRadius,
            offsets = studioDiscOffsets,
            highlightBloom = clampedAperture <= 5.0f,
        )
        return compositeMultiDepthPortrait(
            sharp = sharpBitmap,
            nearPix = nearPix,
            midPix = midPix,
            farPix = farPix,
            workW = workW,
            workH = workH,
            alphaMap = alphaMap,
            depthMap = depthMap,
            maskW = maskW,
            maskH = maskH,
            apertureFStop = clampedAperture,
            dofGain = dofGain,
        )
    }

    /**
     * Optical geodesic-contour still bokeh for AI Cam non-human subjects
     * (gastronomy, flowers, macro objects). Follows real object color & luminance boundaries
     * from the AF focal anchor instead of applying a circular cutout.
     */
    suspend fun processSubjectStillBokeh(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.5f,
        focusDistanceGain: Float = 1.0f,
        depthPolicy: DepthScenePolicy = DepthScenePolicy.BOKEH_OBJECT,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        return runCatching {
            onStage("Segmentation géodésique IA…")
            val maxAnalysisDim = 512
            val aScale = minOf(
                1f,
                maxAnalysisDim.toFloat() / maxOf(fullResBitmap.width, fullResBitmap.height).coerceAtLeast(1),
            )
            val analysisBitmap = if (aScale < 0.99f) {
                Bitmap.createScaledBitmap(
                    fullResBitmap,
                    (fullResBitmap.width * aScale).roundToInt().coerceAtLeast(1),
                    (fullResBitmap.height * aScale).roundToInt().coerceAtLeast(1),
                    true,
                )
            } else {
                fullResBitmap
            }
            val aW = analysisBitmap.width
            val aH = analysisBitmap.height
            val dofGain = focusDistanceGain.coerceIn(0.76f, 1.28f)

            val geoW = (aW / 2).coerceIn(120, 256)
            val geoH = ((geoW.toFloat() * aH) / aW.coerceAtLeast(1)).roundToInt().coerceIn(90, 256)
            val geoField = FloatArray(geoW * geoH)
            val nativeGeoOk = OpticaNativeEngine.isBokehLoaded &&
                OpticaNativeEngine.computeGeodesicStillMask(
                    analysisBitmap = analysisBitmap,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    focusGain = dofGain,
                    outWidth = geoW,
                    outHeight = geoH,
                    outMask = geoField,
                )
            val resolvedGeo = if (nativeGeoOk) {
                geoField
            } else {
                val geoBmp = Bitmap.createScaledBitmap(analysisBitmap, geoW, geoH, true)
                val geoPix = IntArray(geoW * geoH)
                geoBmp.getPixels(geoPix, 0, geoW, 0, 0, geoW, geoH)
                geoBmp.recycle()
                buildGeodesicObjectMask(geoPix, geoW, geoH, focusNormX, focusNormY, dofGain)
            }

            onStage("Profondeur 3D IA offline…")
            val stillDepth = depthEstimator.estimateStillDepth(analysisBitmap, targetMaxSide = 280)

            val analysisPixels = IntArray(aW * aH)
            analysisBitmap.getPixels(analysisPixels, 0, aW, 0, 0, aW, aH)
            if (analysisBitmap !== fullResBitmap) {
                analysisBitmap.recycle()
            }
            val guideLuma = computeLumaArray(analysisPixels)
            val upscaledGeo = bilinearUpscaleMask(resolvedGeo, geoW, geoH, aW, aH)
            val guidedGeo = guidedFilter(
                guide = guideLuma,
                src = upscaledGeo,
                w = aW,
                h = aH,
                radius = (min(aW, aH) / 64).coerceIn(3, 5),
                eps = 0.0012f,
            )
            var alphaMap = FloatArray(guidedGeo.size) { i -> smoothStep(0.10f, 0.90f, guidedGeo[i]) }
            var physicalDepthCoc: FloatArray? = null

            if (stillDepth != null) {
                val fusion = DepthPlaneFusionEngine.fuseWithSegmentation(
                    segAlpha = alphaMap,
                    maskW = aW,
                    maskH = aH,
                    nearDepth = stillDepth.nearValues,
                    depthW = stillDepth.width,
                    depthH = stillDepth.height,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    policy = depthPolicy,
                    apertureFStop = apertureFStop,
                )
                if (!fusion.shouldApplyBokeh) {
                    // Scene has no meaningful depth separation -> keep tack sharp with zero fake blur!
                    return@runCatching fullResBitmap
                }
                alphaMap = fusion.refinedAlpha
                physicalDepthCoc = fusion.physicalDepthCoc
            }

            // Enhance subject detail on a mutable copy BEFORE bokeh so background blur stays clean & noise-free
            val sharpWork = if (OpticaNativeEngine.isDetailLoaded) {
                runCatching { fullResBitmap.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()?.also { copy ->
                    OpticaNativeEngine.enhanceDetail(copy, detailStrength = 0.28f, caSuppressStrength = 0.36f)
                } ?: fullResBitmap
            } else {
                fullResBitmap
            }

            try {
                renderStillBokehWithMask(
                    sharpBitmap = sharpWork,
                    alphaMap = alphaMap,
                    maskW = aW,
                    maskH = aH,
                    apertureFStop = apertureFStop,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    focusDistanceGain = dofGain,
                    customDepthMap = physicalDepthCoc,
                    onStage = onStage,
                )
            } finally {
                if (sharpWork !== fullResBitmap && !sharpWork.isRecycled) {
                    sharpWork.recycle()
                }
            }
        }.getOrElse { fullResBitmap }
    }

    fun resetTemporalState() {
        if (nativeSessionHandle > 0L) {
            OpticaNativeEngine.releaseBokehSession(nativeSessionHandle)
            nativeSessionHandle = -1L
        }
        prevMask = null
        prevLuma = null
        prevMaskW = 0
        prevMaskH = 0
        kotlinPresenceFade = 0f
        kotlinMissingFrames = 0
        kotlinConfirmStreak = 0
        liveFrameCounter = 0
        cachedLiveFaces = emptyList()
        cachedEyeFocusNorm = null
        cachedFaceBoxNorm = null
        faceMissStreak = 0
        prevFocusX = 0.5f
        prevFocusY = 0.45f
        prevWasHuman = false
        lastGoodLiveSnapshot = null
        LiveMaskTracker.reset()
    }

    fun close() {
        runCatching { segmentationEngine.close() }
        runCatching { depthEstimator.close() }
        runCatching { liveFaceDetector.close() }
        runCatching { stillFaceDetector.close() }
        resetTemporalState()
    }

    private suspend fun awaitFaces(detector: FaceDetector, bitmap: Bitmap): List<Face> {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            detector.process(image)
                .addOnSuccessListener { faces ->
                    if (cont.isActive) cont.resume(faces)
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }
    }

    private fun extractDominantEyeFocusNorm(
        faces: List<Face>,
        imgW: Int,
        imgH: Int,
    ): Pair<Float, Float>? {
        val primary = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: return null
        val leftEye = primary.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = primary.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val (fx, fy) = when {
            leftEye != null && rightEye != null -> ((leftEye.x + rightEye.x) * 0.5f) to ((leftEye.y + rightEye.y) * 0.5f)
            leftEye != null -> leftEye.x to leftEye.y
            rightEye != null -> rightEye.x to rightEye.y
            else -> {
                val b = primary.boundingBox
                b.exactCenterX() to (b.top + b.height() * 0.36f)
            }
        }
        return (fx / imgW.coerceAtLeast(1)).coerceIn(0.08f, 0.92f) to
            (fy / imgH.coerceAtLeast(1)).coerceIn(0.08f, 0.92f)
    }

    private fun extractDominantSubjectBoxNorm(
        faces: List<Face>,
        imgW: Int,
        imgH: Int,
    ): SubjectBoxNorm? {
        val primary = faces.maxByOrNull { it.boundingBox.width().toLong() * it.boundingBox.height().toLong() }
            ?: return null
        val b = primary.boundingBox
        val fw = imgW.coerceAtLeast(1).toFloat()
        val fh = imgH.coerceAtLeast(1).toFloat()
        val rawL = b.left / fw
        val rawT = b.top / fh
        val rawR = b.right / fw
        val rawB = b.bottom / fh
        val w = (rawR - rawL).coerceAtLeast(0.06f)
        val h = (rawB - rawT).coerceAtLeast(0.06f)
        // Balanced portrait framing embracing hair/headroom and gentle upper shoulders
        val left = (rawL - w * 0.22f).coerceIn(0.04f, 0.90f)
        val top = (rawT - h * 0.28f).coerceIn(0.04f, 0.88f)
        val right = (rawR + w * 0.22f).coerceIn((left + 0.14f).coerceAtMost(0.96f), 0.96f)
        val bottom = (rawB + h * 0.30f).coerceIn((top + 0.16f).coerceAtMost(0.96f), 0.96f)
        return SubjectBoxNorm(left = left, top = top, right = right, bottom = bottom, isFace = true)
    }

    private fun smoothSubjectBox(prev: SubjectBoxNorm?, next: SubjectBoxNorm?): SubjectBoxNorm? {
        if (next == null) return prev
        if (prev == null || prev.isFace != next.isFace) return next
        val dl = kotlin.math.abs(next.left - prev.left)
        val dt = kotlin.math.abs(next.top - prev.top)
        val dr = kotlin.math.abs(next.right - prev.right)
        val db = kotlin.math.abs(next.bottom - prev.bottom)
        val maxDelta = maxOf(dl, dt, dr, db)
        // Dead-zone absorbs micro sensor noise so the frame never shimmers/flickers while idle
        if (maxDelta < 0.010f) return prev
        val gain = when {
            maxDelta > 0.12f -> 0.58f
            maxDelta > 0.05f -> 0.40f
            else -> 0.26f
        }
        return SubjectBoxNorm(
            left = prev.left + (next.left - prev.left) * gain,
            top = prev.top + (next.top - prev.top) * gain,
            right = prev.right + (next.right - prev.right) * gain,
            bottom = prev.bottom + (next.bottom - prev.bottom) * gain,
            isFace = next.isFace,
        )
    }

    private fun extractRobustMaskSubjectBox(
        rgba: ByteArray,
        w: Int,
        h: Int,
    ): SubjectBoxNorm? {
        if (w < 8 || h < 8 || rgba.size < w * h * 4) return null
        val step = 4
        val xs = IntArray((w / step + 1) * (h / step + 1))
        val ys = IntArray(xs.size)
        var count = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w * 4
            var x = 0
            while (x < w) {
                val fgAlpha = rgba[rowOff + x * 4].toInt() and 0xFF
                if (fgAlpha >= 165) {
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
        // 6th..94th percentile rejects isolated outlier pixels so framing never jumps
        val lo = (count * 0.06f).toInt().coerceIn(0, count - 1)
        val hi = (count * 0.94f).toInt().coerceIn(0, count - 1)
        val left = (sortedX[lo].toFloat() / w.toFloat()).coerceIn(0.05f, 0.88f)
        val right = (sortedX[hi].toFloat() / w.toFloat()).coerceIn(0.12f, 0.95f)
        val top = (sortedY[lo].toFloat() / h.toFloat()).coerceIn(0.05f, 0.86f)
        val bottom = (sortedY[hi].toFloat() / h.toFloat()).coerceIn(0.14f, 0.95f)
        val boxW = right - left
        val boxH = bottom - top
        if (boxW < 0.12f || boxH < 0.12f || (boxW > 0.88f && boxH > 0.88f)) return null
        return SubjectBoxNorm(left = left, top = top, right = right, bottom = bottom, isFace = false)
    }

    private fun reinforceFacesInMask(
        mask: FloatArray,
        maskW: Int,
        maskH: Int,
        faces: List<Face>,
        imgW: Int,
        imgH: Int,
        minAlpha: Float,
    ) {
        if (faces.isEmpty() || maskW <= 0 || maskH <= 0) return
        val sx = maskW.toFloat() / imgW.coerceAtLeast(1).toFloat()
        val sy = maskH.toFloat() / imgH.coerceAtLeast(1).toFloat()
        for (face in faces) {
            val box = face.boundingBox
            val cx = box.exactCenterX() * sx
            val cy = (box.exactCenterY() - box.height() * 0.04f) * sy
            val rx = (box.width() * 0.54f * sx).coerceAtLeast(3f)
            val ry = (box.height() * 0.62f * sy).coerceAtLeast(4f)
            val x0 = (cx - rx).toInt().coerceIn(0, maskW - 1)
            val x1 = (cx + rx).toInt().coerceIn(0, maskW - 1)
            val y0 = (cy - ry).toInt().coerceIn(0, maskH - 1)
            val y1 = (cy + ry).toInt().coerceIn(0, maskH - 1)
            for (y in y0..y1) {
                val dy = (y - cy) / ry
                val row = y * maskW
                for (x in x0..x1) {
                    val dx = (x - cx) / rx
                    val r2 = dx * dx + dy * dy
                    if (r2 <= 1f) {
                        val boost = if (r2 <= 0.68f) minAlpha else minAlpha * (1f - smoothStep(0.68f, 1.0f, r2))
                        if (boost > mask[row + x]) {
                            mask[row + x] = boost
                        }
                    }
                }
            }
        }
    }



    private fun compositeCrispSubjectOverNativeBokeh(
        sharp: Bitmap,
        bokehPix: IntArray,
        workW: Int,
        workH: Int,
        alphaMap: FloatArray,
        maskW: Int,
        maskH: Int,
    ): Bitmap {
        val w = sharp.width
        val h = sharp.height
        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sharpRow = IntArray(w)
        val outRow = IntArray(w)

        val maskScaleX = (maskW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val maskScaleY = (maskH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()
        val workScaleX = (workW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val workScaleY = (workH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()

        for (y in 0 until h) {
            sharp.getPixels(sharpRow, 0, w, 0, y, w, 1)
            val my = y * maskScaleY
            val my0 = my.toInt().coerceIn(0, maskH - 1)
            val my1 = (my0 + 1).coerceIn(0, maskH - 1)
            val mfy = my - my0

            val wy = y * workScaleY
            val wy0 = wy.toInt().coerceIn(0, workH - 1)
            val wy1 = (wy0 + 1).coerceIn(0, workH - 1)
            val wfy = wy - wy0

            for (x in 0 until w) {
                val mx = x * maskScaleX
                val mx0 = mx.toInt().coerceIn(0, maskW - 1)
                val mx1 = (mx0 + 1).coerceIn(0, maskW - 1)
                val mfx = mx - mx0

                val fgAlpha = ((alphaMap[my0 * maskW + mx0] * (1f - mfx) + alphaMap[my0 * maskW + mx1] * mfx) * (1f - mfy) +
                    (alphaMap[my1 * maskW + mx0] * (1f - mfx) + alphaMap[my1 * maskW + mx1] * mfx) * mfy).coerceIn(0f, 1f)

                val s = sharpRow[x]
                val fgMatte = smoothStep(0.24f, 0.74f, fgAlpha)
                if (fgMatte >= 0.998f) {
                    outRow[x] = s
                    continue
                }

                val wx = x * workScaleX
                val wx0 = wx.toInt().coerceIn(0, workW - 1)
                val wx1 = (wx0 + 1).coerceIn(0, workW - 1)
                val wfx = wx - wx0
                val i00 = wy0 * workW + wx0
                val i10 = wy0 * workW + wx1
                val i01 = wy1 * workW + wx0
                val i11 = wy1 * workW + wx1

                val br = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 16).roundToInt().coerceIn(0, 255)
                val bg = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 8).roundToInt().coerceIn(0, 255)
                val bb = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 0).roundToInt().coerceIn(0, 255)

                val sr = (s shr 16) and 0xFF
                val sg = (s shr 8) and 0xFF
                val sb = s and 0xFF

                // Exact Linear-Light Porter-Duff Over (zero dark halo or 0.80 hard-clip seam)
                val linR = srgbToLinearLut[br] + (srgbToLinearLut[sr] - srgbToLinearLut[br]) * fgMatte
                val linG = srgbToLinearLut[bg] + (srgbToLinearLut[sg] - srgbToLinearLut[bg]) * fgMatte
                val linB = srgbToLinearLut[bb] + (srgbToLinearLut[sb] - srgbToLinearLut[bb]) * fgMatte
                val outR = linearToSrgbLut[(linR.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                val outG = linearToSrgbLut[(linG.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                val outB = linearToSrgbLut[(linB.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                outRow[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
            outBitmap.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        return outBitmap
    }

    private fun bilinearUpscaleMask(
        src: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): FloatArray {
        val out = FloatArray(dstW * dstH)
        val scaleX = (srcW - 1).coerceAtLeast(1).toFloat() / (dstW - 1).coerceAtLeast(1).toFloat()
        val scaleY = (srcH - 1).coerceAtLeast(1).toFloat() / (dstH - 1).coerceAtLeast(1).toFloat()
        for (y in 0 until dstH) {
            val my = y * scaleY
            val y0 = my.toInt().coerceIn(0, srcH - 1)
            val y1 = (y0 + 1).coerceIn(0, srcH - 1)
            val fy = my - y0
            val rowOff = y * dstW
            for (x in 0 until dstW) {
                val mx = x * scaleX
                val x0 = mx.toInt().coerceIn(0, srcW - 1)
                val x1 = (x0 + 1).coerceIn(0, srcW - 1)
                val fx = mx - x0
                val m00 = src[y0 * srcW + x0]
                val m10 = src[y0 * srcW + x1]
                val m01 = src[y1 * srcW + x0]
                val m11 = src[y1 * srcW + x1]
                val interp = (m00 * (1f - fx) + m10 * fx) * (1f - fy) +
                    (m01 * (1f - fx) + m11 * fx) * fy
                out[rowOff + x] = interp.coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun guidedFilter(
        guide: FloatArray,
        src: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        eps: Float,
    ): FloatArray {
        val n = w * h
        val ii = FloatArray(n)
        val ip = FloatArray(n)
        for (i in 0 until n) {
            val g = guide[i]
            ii[i] = g * g
            ip[i] = g * src[i]
        }

        val meanI = boxMean(guide, w, h, radius)
        val meanP = boxMean(src, w, h, radius)
        val meanII = boxMean(ii, w, h, radius)
        val meanIP = boxMean(ip, w, h, radius)

        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val mI = meanI[i]
            val mP = meanP[i]
            val varI = (meanII[i] - mI * mI).coerceAtLeast(0f)
            val covIP = meanIP[i] - mI * mP
            val ak = covIP / (varI + eps)
            a[i] = ak
            b[i] = mP - ak * mI
        }

        val meanA = boxMean(a, w, h, radius)
        val meanB = boxMean(b, w, h, radius)
        return FloatArray(n) { i ->
            (meanA[i] * guide[i] + meanB[i]).coerceIn(0f, 1f)
        }
    }

    private fun boxMean(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        val rowPrefix = FloatArray(w + 1)

        for (y in 0 until h) {
            val off = y * w
            rowPrefix[0] = 0f
            for (x in 0 until w) {
                rowPrefix[x + 1] = rowPrefix[x] + src[off + x]
            }
            for (x in 0 until w) {
                val x0 = (x - r).coerceAtLeast(0)
                val x1 = (x + r).coerceAtMost(w - 1)
                val count = (x1 - x0 + 1).toFloat()
                tmp[off + x] = (rowPrefix[x1 + 1] - rowPrefix[x0]) / count
            }
        }

        val colPrefix = FloatArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0f
            for (y in 0 until h) {
                colPrefix[y + 1] = colPrefix[y] + tmp[y * w + x]
            }
            for (y in 0 until h) {
                val y0 = (y - r).coerceAtLeast(0)
                val y1 = (y + r).coerceAtMost(h - 1)
                val count = (y1 - y0 + 1).toFloat()
                dst[y * w + x] = (colPrefix[y1 + 1] - colPrefix[y0]) / count
            }
        }
        return dst
    }

    private fun buildContinuousDepthFalloff(
        alpha: FloatArray,
        w: Int,
        h: Int,
        focusNormY: Float,
    ): FloatArray {
        val n = w * h
        val maxDist = (min(w, h) * 0.24f).coerceAtLeast(16f)
        val dist = FloatArray(n) { i -> if (alpha[i] >= 0.50f) 0f else maxDist }

        // Estimate vertical subject contact band (feet/base of seated subject) for true ground-plane falloff
        val rowCounts = IntArray(h)
        var totalFg = 0
        for (y in 0 until h) {
            val row = y * w
            var c = 0
            for (x in 0 until w) {
                if (alpha[row + x] >= 0.65f) c++
            }
            rowCounts[y] = c
            totalFg += c
        }
        var subjBottomNorm = focusNormY.coerceIn(0.45f, 0.85f)
        if (totalFg > 32) {
            val target95 = (totalFg * 0.95f).toInt()
            var acc = 0
            for (y in 0 until h) {
                acc += rowCounts[y]
                if (acc >= target95) {
                    subjBottomNorm = (y.toFloat() / h.coerceAtLeast(1)).coerceIn(0.38f, 0.95f)
                    break
                }
            }
        }
        val focalPlaneY = maxOf(focusNormY, subjBottomNorm * 0.72f).coerceIn(0.35f, 0.82f)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                var d = dist[idx]
                if (d == 0f) continue
                if (x > 0) d = min(d, dist[idx - 1] + 1f)
                if (y > 0) d = min(d, dist[idx - w] + 1f)
                if (x > 0 && y > 0) d = min(d, dist[idx - w - 1] + 1.414f)
                dist[idx] = d
            }
        }
        for (y in h - 1 downTo 0) {
            val row = y * w
            for (x in w - 1 downTo 0) {
                val idx = row + x
                var d = dist[idx]
                if (d == 0f) continue
                if (x < w - 1) d = min(d, dist[idx + 1] + 1f)
                if (y < h - 1) d = min(d, dist[idx + w] + 1f)
                if (x < w - 1 && y < h - 1) d = min(d, dist[idx + w + 1] + 1.414f)
                dist[idx] = d
            }
        }

        val raw = FloatArray(n) { i ->
            val yNorm = (i / w).toFloat() / h.coerceAtLeast(1)
            val contourFactor = smoothStep(maxDist * 0.02f, maxDist * 0.78f, dist[i])
            val separatedFloor = 0.16f + 0.84f * contourFactor

            // Real perspective falloff:
            // - Around subject contact plane on floor -> keeps floor tiles grounded
            // - Near foreground below contact band -> gentle near-field bokeh (<= 0.68)
            // - Upper walls & ceiling -> smoothly ramps to 1.0 full optical CoC
            val vertWeight = if (yNorm <= focalPlaneY) {
                val t = ((focalPlaneY - yNorm) / focalPlaneY.coerceAtLeast(0.18f)).coerceIn(0f, 1f)
                0.42f + 0.58f * smoothStep(0f, 0.78f, t)
            } else {
                val below = ((yNorm - focalPlaneY) / (1f - focalPlaneY).coerceAtLeast(0.18f)).coerceIn(0f, 1f)
                val groundSharp = 1f - 0.56f * (1f - smoothStep(0.08f, 0.85f, below))
                val nearFg = 0.68f * smoothStep(0.28f, 0.96f, below)
                maxOf(groundSharp * 0.62f, nearFg).coerceIn(0.22f, 0.68f)
            }
            (separatedFloor * vertWeight).coerceIn(0f, 1f)
        }
        val smoothRad = (min(w, h) / 42).coerceIn(3, 9)
        return boxMean(raw, w, h, smoothRad)
    }

    /**
     * Foreground-excluded optical disc bokeh (Kotlin fallback): rejects subject pixels from
     * background blur gathers so foreground edges never produce a foggy halo.
     */
    private fun renderForegroundExcludedOpticalBokeh(
        srcPixels: IntArray,
        fgAlpha: FloatArray,
        w: Int,
        h: Int,
        radius: Float,
        offsets: FloatArray,
        highlightBloom: Boolean,
    ): IntArray {
        val n = w * h
        val linR = FloatArray(n)
        val linG = FloatArray(n)
        val linB = FloatArray(n)
        val bgWeight = FloatArray(n)
        val lut = srgbToLinearLut

        // Strict 1-texel eroded background isolation prevents skin/hair halos in pure background blur
        val validBg = BooleanArray(n)
        for (y in 0 until h) {
            val rowOff = y * w
            val yUp = if (y > 0) (y - 1) * w else rowOff
            val yDn = if (y + 1 < h) (y + 1) * w else rowOff
            for (x in 0 until w) {
                val i = rowOff + x
                val c = srcPixels[i]
                var r = lut[(c shr 16) and 0xFF]
                var g = lut[(c shr 8) and 0xFF]
                var b = lut[c and 0xFF]
                val xL = if (x > 0) x - 1 else x
                val xR = if (x + 1 < w) x + 1 else x
                val fgMax = maxOf(
                    fgAlpha[i],
                    fgAlpha[rowOff + xL],
                    fgAlpha[rowOff + xR],
                    fgAlpha[yUp + x],
                    fgAlpha[yDn + x],
                )
                val bgW = 1f - smoothStep(0.02f, 0.22f, fgMax)
                bgWeight[i] = bgW
                validBg[i] = bgW > 0.25f
                if (highlightBloom && bgW > 0.25f) {
                    val lum = r * 0.2126f + g * 0.7152f + b * 0.0722f
                    if (lum > 0.44f) {
                        val hiNorm = (lum - 0.44f) / 0.56f
                        val boost = 1f + hiNorm.pow(1.30f) * 1.85f * bgW
                        r *= boost
                        g *= boost
                        b *= boost
                    }
                }
                linR[i] = r
                linG[i] = g
                linB[i] = b
            }
        }

        // 4-direction pure background propagation inward across foreground mask (prevents horizontal streaks)
        val pureR = linR.copyOf()
        val pureG = linG.copyOf()
        val pureB = linB.copyOf()
        val filledCount = IntArray(n) { if (validBg[it]) 1 else 0 }
        for (y in 0 until h) {
            val rowOff = y * w
            var lastIdx = -1
            for (x in 0 until w) {
                val idx = rowOff + x
                if (validBg[idx]) {
                    lastIdx = idx
                } else if (lastIdx >= 0) {
                    pureR[idx] = pureR[lastIdx]
                    pureG[idx] = pureG[lastIdx]
                    pureB[idx] = pureB[lastIdx]
                    filledCount[idx] = 1
                }
            }
            lastIdx = -1
            for (x in w - 1 downTo 0) {
                val idx = rowOff + x
                if (validBg[idx]) {
                    lastIdx = idx
                } else if (lastIdx >= 0) {
                    if (filledCount[idx] == 0) {
                        pureR[idx] = pureR[lastIdx]
                        pureG[idx] = pureG[lastIdx]
                        pureB[idx] = pureB[lastIdx]
                    } else {
                        pureR[idx] = (pureR[idx] + pureR[lastIdx]) * 0.5f
                        pureG[idx] = (pureG[idx] + pureG[lastIdx]) * 0.5f
                        pureB[idx] = (pureB[idx] + pureB[lastIdx]) * 0.5f
                    }
                    filledCount[idx] = filledCount[idx] + 1
                }
            }
        }
        for (x in 0 until w) {
            var lastIdx = -1
            for (y in 0 until h) {
                val idx = y * w + x
                if (validBg[idx]) {
                    lastIdx = idx
                } else if (lastIdx >= 0) {
                    val cnt = filledCount[idx]
                    val inv = 1f / (cnt + 1f)
                    pureR[idx] = (pureR[idx] * cnt + pureR[lastIdx]) * inv
                    pureG[idx] = (pureG[idx] * cnt + pureG[lastIdx]) * inv
                    pureB[idx] = (pureB[idx] * cnt + pureB[lastIdx]) * inv
                    filledCount[idx] = cnt + 1
                }
            }
            lastIdx = -1
            for (y in h - 1 downTo 0) {
                val idx = y * w + x
                if (validBg[idx]) {
                    lastIdx = idx
                } else if (lastIdx >= 0) {
                    val cnt = filledCount[idx]
                    val inv = 1f / (cnt + 1f)
                    pureR[idx] = (pureR[idx] * cnt + pureR[lastIdx]) * inv
                    pureG[idx] = (pureG[idx] * cnt + pureG[lastIdx]) * inv
                    pureB[idx] = (pureB[idx] * cnt + pureB[lastIdx]) * inv
                    filledCount[idx] = cnt + 1
                }
            }
        }

        val tapCount = offsets.size / 2
        val tapRimW = FloatArray(tapCount)
        for (t in 0 until tapCount) {
            val ox = offsets[t * 2]
            val oy = offsets[t * 2 + 1]
            val rNorm = sqrt(ox * ox + oy * oy)
            tapRimW[t] = 0.80f + 0.42f * smoothStep(0.60f, 0.96f, rNorm)
        }

        val outPix = IntArray(n)
        val maxW = w - 1
        val maxH = h - 1
        val gammaLut = linearToSrgbLut

        for (y in 0 until h) {
            val rowOff = y * w
            val ny = y.toFloat() / h.coerceAtLeast(1) - 0.5f
            for (x in 0 until w) {
                val centerIdx = rowOff + x
                val nx = x.toFloat() / w.coerceAtLeast(1) - 0.5f
                val r2 = nx * nx + ny * ny
                val radialSq = ((r2 - 0.04f) / 0.46f).coerceIn(0f, 1f)
                val catSqueeze = 1f - 0.30f * radialSq
                val rLen = sqrt(r2).coerceAtLeast(0.001f)
                val dirX = nx / rLen
                val dirY = ny / rLen

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f
                for (t in 0 until tapCount) {
                    val ox = offsets[t * 2]
                    val oy = offsets[t * 2 + 1]
                    val proj = ox * dirX + oy * dirY
                    val sxOff = (ox - dirX * proj * (1f - catSqueeze)) * radius
                    val syOff = (oy - dirY * proj * (1f - catSqueeze)) * radius
                    val sx = (x + sxOff.roundToInt()).coerceIn(0, maxW)
                    val sy = (y + syOff.roundToInt()).coerceIn(0, maxH)
                    val idx = sy * w + sx
                    val wTap = (if (validBg[idx]) 1f else 0.35f) * tapRimW[t]
                    sumR += pureR[idx] * wTap
                    sumG += pureG[idx] * wTap
                    sumB += pureB[idx] * wTap
                    sumW += wTap
                }
                val inv = 1f / sumW.coerceAtLeast(0.001f)
                var avgR = sumR * inv
                var avgG = sumG * inv
                var avgB = sumB * inv
                val lum = avgR * 0.2126f + avgG * 0.7152f + avgB * 0.0722f
                if (lum > 0.88f) {
                    val roll = 1f / (1f + (lum - 0.88f) * 0.22f)
                    avgR *= roll
                    avgG *= roll
                    avgB *= roll
                }
                val sr = gammaLut[(avgR.coerceIn(0f, 1f) * 4096f).toInt().coerceIn(0, 4096)]
                val sg = gammaLut[(avgG.coerceIn(0f, 1f) * 4096f).toInt().coerceIn(0, 4096)]
                val sb = gammaLut[(avgB.coerceIn(0f, 1f) * 4096f).toInt().coerceIn(0, 4096)]
                outPix[centerIdx] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }
        return outPix
    }

    private fun compositeMultiDepthPortrait(
        sharp: Bitmap,
        nearPix: IntArray,
        midPix: IntArray,
        farPix: IntArray,
        workW: Int,
        workH: Int,
        alphaMap: FloatArray,
        depthMap: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
        dofGain: Float = 1.0f,
    ): Bitmap {
        val w = sharp.width
        val h = sharp.height
        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sharpRow = IntArray(w)
        val outRow = IntArray(w)

        val maskScaleX = (maskW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val maskScaleY = (maskH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()
        val workScaleX = (workW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val workScaleY = (workH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()

        val strength = (apertureStrength(apertureFStop) * (0.94f + 0.12f * (dofGain - 1f))).coerceIn(0.15f, 1.0f)

        for (y in 0 until h) {
            sharp.getPixels(sharpRow, 0, w, 0, y, w, 1)

            val my = y * maskScaleY
            val my0 = my.toInt().coerceIn(0, maskH - 1)
            val my1 = (my0 + 1).coerceIn(0, maskH - 1)
            val mfy = my - my0

            val wy = y * workScaleY
            val wy0 = wy.toInt().coerceIn(0, workH - 1)
            val wy1 = (wy0 + 1).coerceIn(0, workH - 1)
            val wfy = wy - wy0

            for (x in 0 until w) {
                val mx = x * maskScaleX
                val mx0 = mx.toInt().coerceIn(0, maskW - 1)
                val mx1 = (mx0 + 1).coerceIn(0, maskW - 1)
                val mfx = mx - mx0

                val fgAlpha = ((alphaMap[my0 * maskW + mx0] * (1f - mfx) + alphaMap[my0 * maskW + mx1] * mfx) * (1f - mfy) +
                    (alphaMap[my1 * maskW + mx0] * (1f - mfx) + alphaMap[my1 * maskW + mx1] * mfx) * mfy).coerceIn(0f, 1f)

                val s = sharpRow[x]
                val fgMatte = smoothStep(0.24f, 0.74f, fgAlpha)
                if (fgMatte >= 0.998f) {
                    outRow[x] = s
                    continue
                }

                val depth = ((depthMap[my0 * maskW + mx0] * (1f - mfx) + depthMap[my0 * maskW + mx1] * mfx) * (1f - mfy) +
                    (depthMap[my1 * maskW + mx0] * (1f - mfx) + depthMap[my1 * maskW + mx1] * mfx) * mfy).coerceIn(0f, 1f)

                val bgCoc = (depth * strength).coerceIn(0f, 1f)
                if (bgCoc <= 0.02f) {
                    outRow[x] = s
                    continue
                }

                val wx = x * workScaleX
                val wx0 = wx.toInt().coerceIn(0, workW - 1)
                val wx1 = (wx0 + 1).coerceIn(0, workW - 1)
                val wfx = wx - wx0

                val i00 = wy0 * workW + wx0
                val i10 = wy0 * workW + wx1
                val i01 = wy1 * workW + wx0
                val i11 = wy1 * workW + wx1

                val sr = (s shr 16) and 0xFF
                val sg = (s shr 8) and 0xFF
                val sb = s and 0xFF

                val (bgR, bgG, bgB) = when {
                    bgCoc < 0.34f -> {
                        val t = bgCoc / 0.34f
                        val nr = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val ng = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val nb = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (sr * (1f - t) + nr * t).roundToInt().coerceIn(0, 255),
                            (sg * (1f - t) + ng * t).roundToInt().coerceIn(0, 255),
                            (sb * (1f - t) + nb * t).roundToInt().coerceIn(0, 255),
                        )
                    }
                    bgCoc < 0.68f -> {
                        val t = (bgCoc - 0.34f) / 0.34f
                        val nr = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val ng = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val nb = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 0)
                        val mr = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val mg = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val mb = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (nr * (1f - t) + mr * t).roundToInt().coerceIn(0, 255),
                            (ng * (1f - t) + mg * t).roundToInt().coerceIn(0, 255),
                            (nb * (1f - t) + mb * t).roundToInt().coerceIn(0, 255),
                        )
                    }
                    else -> {
                        val t = ((bgCoc - 0.68f) / 0.32f).coerceIn(0f, 1f)
                        val mr = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val mg = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val mb = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 0)
                        val fr = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val fg = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val fb = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (mr * (1f - t) + fr * t).roundToInt().coerceIn(0, 255),
                            (mg * (1f - t) + fg * t).roundToInt().coerceIn(0, 255),
                            (mb * (1f - t) + fb * t).roundToInt().coerceIn(0, 255),
                        )
                    }
                }

                // Exact Linear-Light Porter-Duff Over (zero double-edge cutout seam)
                val linR = srgbToLinearLut[bgR] + (srgbToLinearLut[sr] - srgbToLinearLut[bgR]) * fgMatte
                val linG = srgbToLinearLut[bgG] + (srgbToLinearLut[sg] - srgbToLinearLut[bgG]) * fgMatte
                val linB = srgbToLinearLut[bgB] + (srgbToLinearLut[sb] - srgbToLinearLut[bgB]) * fgMatte
                val outR = linearToSrgbLut[(linR.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                val outG = linearToSrgbLut[(linG.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                val outB = linearToSrgbLut[(linB.coerceIn(0f, 1f) * 4095f).roundToInt().coerceIn(0, 4095)]
                outRow[x] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
            outBitmap.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        return outBitmap
    }

    private inline fun bilerpChannel(
        pix: IntArray,
        i00: Int,
        i10: Int,
        i01: Int,
        i11: Int,
        fx: Float,
        fy: Float,
        shift: Int,
    ): Float {
        val c00 = (pix[i00] shr shift) and 0xFF
        val c10 = (pix[i10] shr shift) and 0xFF
        val c01 = (pix[i01] shr shift) and 0xFF
        val c11 = (pix[i11] shr shift) and 0xFF
        val top = c00 + (c10 - c00) * fx
        val bot = c01 + (c11 - c01) * fx
        return top + (bot - top) * fy
    }

    private fun computeLumaArray(pixels: IntArray): FloatArray {
        return FloatArray(pixels.size) { i ->
            val c = pixels[i]
            val luma255 = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            luma255 / 255f
        }
    }

    private fun apertureStrength(fStop: Float): Float {
        val norm = 1f - ((fStop.coerceIn(1.4f, 8.0f) - 1.4f) / 6.6f)
        return (0.20f + 0.80f * (norm * norm * 0.35f + norm * 0.65f)).coerceIn(0.20f, 1.0f)
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Float {
        val clamped = fStop.coerceIn(1.4f, 8.0f)
        val norm = 1f - ((clamped - 1.4f) / 6.6f)
        val curved = norm * norm * 0.45f + norm * 0.55f
        val baseFraction = 0.0032f + curved * 0.0235f
        return (imageWidth * baseFraction).coerceIn(3.0f, 40f)
    }

    private fun refineAlphaContoursColorBilateral(
        pixels: IntArray,
        inAlpha: FloatArray,
        w: Int,
        h: Int,
        radius: Int = 2,
    ): FloatArray {
        val out = inAlpha.copyOf()
        if (w < 16 || h < 16) return out
        val r = radius.coerceIn(1, 3)
        val invColorVar = 1f / (2f * 24f * 24f)
        val invSpatVar = 1f / (2f * 2.2f * 2.2f)
        for (y in r until h - r) {
            val rowOff = y * w
            for (x in r until w - r) {
                val idx = rowOff + x
                val ca = inAlpha[idx]
                if (ca <= 0.03f || ca >= 0.97f) {
                    out[idx] = if (ca >= 0.97f) 1f else 0f
                    continue
                }
                val cc = pixels[idx]
                val cr = (cc shr 16) and 0xFF
                val cg = (cc shr 8) and 0xFF
                val cb = cc and 0xFF
                var sumA = ca * 1.25f
                var sumW = 1.25f
                for (ky in -r..r) {
                    val nrow = (y + ky) * w
                    for (kx in -r..r) {
                        if (kx == 0 && ky == 0) continue
                        val nidx = nrow + x + kx
                        val nc = pixels[nidx]
                        val dr = ((nc shr 16) and 0xFF) - cr
                        val dg = ((nc shr 8) and 0xFF) - cg
                        val db = (nc and 0xFF) - cb
                        val cD2 = (dr * dr + dg * dg + db * db) * 0.333f
                        val sD2 = (kx * kx + ky * ky).toFloat()
                        val wk = exp(-cD2 * invColorVar - sD2 * invSpatVar)
                        sumA += inAlpha[nidx] * wk
                        sumW += wk
                    }
                }
                out[idx] = (sumA / sumW.coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun buildFibonacciDisc(samples: Int): FloatArray {
        val goldenAngle = 2.39996323f
        val out = FloatArray(samples * 2)
        for (i in 0 until samples) {
            val r = sqrt((i + 0.5f) / samples.toFloat())
            val theta = i * goldenAngle
            out[i * 2] = r * cos(theta)
            out[i * 2 + 1] = r * sin(theta)
        }
        return out
    }

    companion object {
        private fun smoothStepCompanion(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /**
         * Guards `LiveMaskReuse` on still captures so a stale (>450ms) or focus-shifted (>0.10)
         * live silhouette can never be burned onto a new photo.
         */
        fun isLiveSnapshotReusable(
            snapshotTimestampMs: Long,
            nowMs: Long,
            maxAgeMs: Long = 450L,
            snapshotFocusX: Float,
            snapshotFocusY: Float,
            expectedFocusX: Float?,
            expectedFocusY: Float?,
            maxFocusDrift: Float = 0.10f,
        ): Boolean {
            val age = nowMs - snapshotTimestampMs
            if (age < 0L || age > maxAgeMs) return false
            if (expectedFocusX != null && expectedFocusY != null) {
                val dx = kotlin.math.abs(snapshotFocusX - expectedFocusX)
                val dy = kotlin.math.abs(snapshotFocusY - expectedFocusY)
                if (dx > maxFocusDrift || dy > maxFocusDrift) return false
            }
            return true
        }

        /**
         * Validates that an explicit Tap-to-Focus object mask isolates a real distinct foreground
         * object (bounded coverage 3.0%..58%, border spill <= 42%, and clear RGB or chroma contrast)
         * rather than a uniform wall, locker, or background texture.
         */
        fun isValidTapObjectMask(
            alpha: FloatArray,
            pixels: IntArray,
            w: Int,
            h: Int,
        ): Boolean {
            val n = w * h
            if (w <= 0 || h <= 0 || alpha.size < n || pixels.size < n) return false

            var objHits = 0
            var borderHits = 0
            var borderTotal = 0
            var fgCount = 0
            var bgCount = 0
            var fgR = 0.0
            var fgG = 0.0
            var fgB = 0.0
            var bgR = 0.0
            var bgG = 0.0
            var bgB = 0.0

            for (y in 0 until h) {
                val isYBorder = y == 0 || y == h - 1
                val rowOff = y * w
                for (x in 0 until w) {
                    val i = rowOff + x
                    val a = alpha[i]
                    if (a >= 0.55f) objHits++
                    if (isYBorder || x == 0 || x == w - 1) {
                        borderTotal++
                        if (a >= 0.50f) borderHits++
                    }
                    if (a < 0.65f && a > 0.30f) continue

                    val c = pixels[i]
                    val r = ((c shr 16) and 0xFF) / 255.0
                    val g = ((c shr 8) and 0xFF) / 255.0
                    val b = (c and 0xFF) / 255.0
                    if (a >= 0.65f) {
                        fgR += r
                        fgG += g
                        fgB += b
                        fgCount++
                    } else {
                        bgR += r
                        bgG += g
                        bgB += b
                        bgCount++
                    }
                }
            }

            val objCov = objHits.toFloat() / n.coerceAtLeast(1)
            val borderRatio = borderHits.toFloat() / borderTotal.coerceAtLeast(1)
            if (objCov < 0.022f || objCov > 0.62f || borderRatio > 0.42f || fgCount < 14 || bgCount < 14) return false

            val fgMr = fgR / fgCount
            val fgMg = fgG / fgCount
            val fgMb = fgB / fgCount
            val bgMr = bgR / bgCount
            val bgMg = bgG / bgCount
            val bgMb = bgB / bgCount

            val dr = fgMr - bgMr
            val dg = fgMg - bgMg
            val db = fgMb - bgMb
            val colorSep = sqrt(dr * dr + dg * dg + db * db)

            val fgL = (fgMr + fgMg + fgMb) / 3.0
            val bgL = (bgMr + bgMg + bgMb) / 3.0
            val cdr = (fgMr - fgL) - (bgMr - bgL)
            val cdg = (fgMg - fgL) - (bgMg - bgL)
            val cdb = (fgMb - fgL) - (bgMb - bgL)
            val chromaSep = sqrt(cdr * cdr + cdg * cdg + cdb * cdb)

            return (colorSep >= 0.18) || (chromaSep >= 0.052 && colorSep >= 0.085)
        }

        /**
         * Measures human segmentation confidence around the user's explicit tap point.
         * Allows tapping an object near a person without snapping focus back onto the person.
         */
        fun sampleTapHumanConfidence(
            rawMask: FloatArray,
            maskW: Int,
            maskH: Int,
            focusNormX: Float,
            focusNormY: Float,
        ): Pair<Float, Float> {
            if (maskW <= 0 || maskH <= 0 || rawMask.size < maskW * maskH) return 0f to 0f
            val cx = (focusNormX.coerceIn(0f, 1f) * (maskW - 1)).roundToInt().coerceIn(0, maskW - 1)
            val cy = (focusNormY.coerceIn(0f, 1f) * (maskH - 1)).roundToInt().coerceIn(0, maskH - 1)
            val rad = (min(maskW, maskH) / 36).coerceIn(2, 5)
            var sum = 0f
            var peak = 0f
            var cnt = 0
            for (ky in -rad..rad) {
                val py = cy + ky
                if (py !in 0 until maskH) continue
                for (kx in -rad..rad) {
                    val px = cx + kx
                    if (px !in 0 until maskW) continue
                    val v = rawMask[py * maskW + px]
                    sum += v
                    if (v > peak) peak = v
                    cnt++
                }
            }
            return (if (cnt > 0) sum / cnt else 0f) to peak
        }

        /**
         * When multiple disconnected people are present and the user taps on one of them,
         * retains the connected component anchored at the tap and gently softens the others.
         */
        fun isolateTappedHumanComponent(
            mask: FloatArray,
            w: Int,
            h: Int,
            focusNormX: Float,
            focusNormY: Float,
        ) {
            val n = w * h
            if (w < 8 || h < 8 || mask.size < n) return
            val cx = (focusNormX.coerceIn(0f, 1f) * (w - 1)).roundToInt().coerceIn(0, w - 1)
            val cy = (focusNormY.coerceIn(0f, 1f) * (h - 1)).roundToInt().coerceIn(0, h - 1)
            val rad = (min(w, h) / 22).coerceIn(3, 9)
            var seed = -1
            var bestVal = 0.30f
            for (ky in -rad..rad) {
                val py = cy + ky
                if (py !in 0 until h) continue
                for (kx in -rad..rad) {
                    val px = cx + kx
                    if (px !in 0 until w) continue
                    val idx = py * w + px
                    if (mask[idx] > bestVal) {
                        bestVal = mask[idx]
                        seed = idx
                    }
                }
            }
            if (seed < 0) return

            val visited = BooleanArray(n)
            val queue = IntArray(n)
            var head = 0
            var tail = 0
            visited[seed] = true
            queue[tail++] = seed
            while (head < tail) {
                val cur = queue[head++]
                val y = cur / w
                val x = cur - y * w
                if (x > 0 && !visited[cur - 1] && mask[cur - 1] >= 0.30f) {
                    visited[cur - 1] = true; queue[tail++] = cur - 1
                }
                if (x < w - 1 && !visited[cur + 1] && mask[cur + 1] >= 0.30f) {
                    visited[cur + 1] = true; queue[tail++] = cur + 1
                }
                if (y > 0 && !visited[cur - w] && mask[cur - w] >= 0.30f) {
                    visited[cur - w] = true; queue[tail++] = cur - w
                }
                if (y < h - 1 && !visited[cur + w] && mask[cur + w] >= 0.30f) {
                    visited[cur + w] = true; queue[tail++] = cur + w
                }
            }
            if (tail < (n / 40)) return
            for (i in 0 until n) {
                if (!visited[i] && mask[i] >= 0.25f) {
                    mask[i] *= 0.14f
                }
            }
        }

        /**
         * 4-sweep Geodesic Color-Barrier Subject Segmentation in Kotlin (mirrors C++ optica_bokeh.cpp):
         * uses an outlier-trimmed 5x5 perceptual seed prototype (Y, R-G, B-G), adaptive variance scaling,
         * quadratic edge barrier, and mild focal cohesion to lock crisply onto tapped objects.
         */
        fun buildGeodesicObjectMask(
            pixels: IntArray,
            w: Int,
            h: Int,
            focusNormX: Float,
            focusNormY: Float,
            focusGain: Float = 1.0f,
        ): FloatArray {
            val n = w * h
            if (w < 8 || h < 8 || pixels.size < n) return FloatArray(n)

            val pyLuma = FloatArray(n)
            val prg = FloatArray(n)
            val pbg = FloatArray(n)
            for (i in 0 until n) {
                val c = pixels[i]
                val r = ((c shr 16) and 0xFF) / 255f
                val g = ((c shr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                pyLuma[i] = 0.299f * r + 0.587f * g + 0.114f * b
                prg[i] = r - g
                pbg[i] = b - g
            }

            val fx = (focusNormX.coerceIn(0.08f, 0.92f) * (w - 1)).roundToInt().coerceIn(2, w - 3)
            val fy = (focusNormY.coerceIn(0.08f, 0.92f) * (h - 1)).roundToInt().coerceIn(2, h - 3)

            // Robust outlier-trimmed 5x5 perceptual seed prototype (keeps closest 65% of samples)
            val sampY = FloatArray(25)
            val sampRg = FloatArray(25)
            val sampBg = FloatArray(25)
            var sumY = 0f
            var sumRg = 0f
            var sumBg = 0f
            var sCnt = 0
            for (ky in -2..2) {
                val py = (fy + ky).coerceIn(0, h - 1)
                for (kx in -2..2) {
                    val px = (fx + kx).coerceIn(0, w - 1)
                    val idx = py * w + px
                    val yv = pyLuma[idx]
                    val rg = prg[idx]
                    val bg = pbg[idx]
                    sampY[sCnt] = yv
                    sampRg[sCnt] = rg
                    sampBg[sCnt] = bg
                    sumY += yv
                    sumRg += rg
                    sumBg += bg
                    sCnt++
                }
            }
            val rawMy = sumY / sCnt
            val rawMrg = sumRg / sCnt
            val rawMbg = sumBg / sCnt
            val order = (0 until sCnt).sortedBy { i ->
                val dy = sampY[i] - rawMy
                val drg = sampRg[i] - rawMrg
                val dbg = sampBg[i] - rawMbg
                dy * dy + 1.4f * (drg * drg + dbg * dbg)
            }
            val keepCnt = ((sCnt * 13) / 20).coerceAtLeast(5)
            var sy = 0f
            var srg = 0f
            var sbg = 0f
            for (k in 0 until keepCnt) {
                val i = order[k]
                sy += sampY[i]
                srg += sampRg[i]
                sbg += sampBg[i]
            }
            sy /= keepCnt
            srg /= keepCnt
            sbg /= keepCnt
            var vy = 0f
            var vrg = 0f
            var vbg = 0f
            for (k in 0 until keepCnt) {
                val i = order[k]
                val dy = sampY[i] - sy
                val drg = sampRg[i] - srg
                val dbg = sampBg[i] - sbg
                vy += dy * dy
                vrg += drg * drg
                vbg += dbg * dbg
            }
            val invSigY = 1f / (sqrt(vy / keepCnt) * 2.2f).coerceIn(0.09f, 0.30f)
            val invSigC = 1f / (sqrt((vrg + vbg) / (2f * keepCnt)) * 2.4f).coerceIn(0.075f, 0.26f)

            val dist = FloatArray(n) { 1e6f }
            val seedR = (min(w, h) / 26).coerceIn(2, 6)
            for (ky in -seedR..seedR) {
                val py = fy + ky
                if (py !in 0 until h) continue
                for (kx in -seedR..seedR) {
                    val px = fx + kx
                    if (px !in 0 until w) continue
                    if (kx * kx + ky * ky <= seedR * seedR) {
                        val idx = py * w + px
                        val ny = (pyLuma[idx] - sy) * invSigY
                        val nrg = (prg[idx] - srg) * invSigC
                        val nbg = (pbg[idx] - sbg) * invSigC
                        val pdist = sqrt(ny * ny * 0.45f + (nrg * nrg + nbg * nbg) * 0.55f)
                        if (pdist < 1.35f) {
                            dist[idx] = pdist * 0.018f
                        }
                    }
                }
            }
            dist[fy * w + fx] = 0f

            val minDim = min(w, h).coerceAtLeast(1).toFloat()
            val baseStep = 0.24f / minDim
            val invW = 1f / w.coerceAtLeast(1).toFloat()
            val invH = 1f / h.coerceAtLeast(1).toFloat()
            val edgeBarrier = 0.52f
            val seedColorWeight = 0.062f

            fun stepCost(curIdx: Int, nbrIdx: Int, stepLen: Float): Float {
                val dy = pyLuma[curIdx] - pyLuma[nbrIdx]
                val drg = prg[curIdx] - prg[nbrIdx]
                val dbg = pbg[curIdx] - pbg[nbrIdx]
                val edgeJump = sqrt(dy * dy * 0.55f + (drg * drg + dbg * dbg) * 0.58f)

                val ny = (pyLuma[curIdx] - sy) * invSigY
                val nrg = (prg[curIdx] - srg) * invSigC
                val nbg = (pbg[curIdx] - sbg) * invSigC
                val seedJump = min(3.5f, sqrt(ny * ny * 0.42f + (nrg * nrg + nbg * nbg) * 0.58f))

                val cy = curIdx / w
                val cx = curIdx - cy * w
                val dxf = (cx - fx) * invW
                val dyf = (cy - fy) * invH
                val radial2 = dxf * dxf + dyf * dyf
                val spatialPen = 0.0028f * (radial2 - 0.05f).coerceAtLeast(0f)

                val barrier = edgeJump * (0.30f + 2.25f * edgeJump) * edgeBarrier
                return stepLen * (baseStep + seedColorWeight * seedJump * baseStep * 28f + spatialPen) + barrier
            }

            // 4-direction fast sweeping (2 iterations)
            for (sweep in 0 until 2) {
                for (y in 0 until h) {
                    val row = y * w
                    for (x in 0 until w) {
                        val idx = row + x
                        var d = dist[idx]
                        if (x > 0) d = min(d, dist[idx - 1] + stepCost(idx, idx - 1, 1f))
                        if (y > 0) d = min(d, dist[idx - w] + stepCost(idx, idx - w, 1f))
                        if (x > 0 && y > 0) d = min(d, dist[idx - w - 1] + stepCost(idx, idx - w - 1, 1.414f))
                        dist[idx] = d
                    }
                }
                for (y in h - 1 downTo 0) {
                    val row = y * w
                    for (x in w - 1 downTo 0) {
                        val idx = row + x
                        var d = dist[idx]
                        if (x < w - 1) d = min(d, dist[idx + 1] + stepCost(idx, idx + 1, 1f))
                        if (y < h - 1) d = min(d, dist[idx + w] + stepCost(idx, idx + w, 1f))
                        if (x < w - 1 && y < h - 1) d = min(d, dist[idx + w + 1] + stepCost(idx, idx + w + 1, 1.414f))
                        dist[idx] = d
                    }
                }
                for (y in 0 until h) {
                    val row = y * w
                    for (x in w - 1 downTo 0) {
                        val idx = row + x
                        var d = dist[idx]
                        if (x < w - 1) d = min(d, dist[idx + 1] + stepCost(idx, idx + 1, 1f))
                        if (y > 0) d = min(d, dist[idx - w] + stepCost(idx, idx - w, 1f))
                        if (x < w - 1 && y > 0) d = min(d, dist[idx - w + 1] + stepCost(idx, idx - w + 1, 1.414f))
                        dist[idx] = d
                    }
                }
                for (y in h - 1 downTo 0) {
                    val row = y * w
                    for (x in 0 until w) {
                        val idx = row + x
                        var d = dist[idx]
                        if (x > 0) d = min(d, dist[idx - 1] + stepCost(idx, idx - 1, 1f))
                        if (y < h - 1) d = min(d, dist[idx + w] + stepCost(idx, idx + w, 1f))
                        if (x > 0 && y < h - 1) d = min(d, dist[idx + w - 1] + stepCost(idx, idx + w - 1, 1.414f))
                        dist[idx] = d
                    }
                }
            }

            val tightness = (1.12f - (focusGain - 0.72f) * 0.34f).coerceIn(0.78f, 1.24f)
            val fgLo = 0.092f * tightness
            val fgHi = 0.245f * tightness
            return FloatArray(n) { i ->
                (1f - smoothStepCompanion(fgLo, fgHi, dist[i])).coerceIn(0f, 1f)
            }
        }

        /**
         * Maps Camera2 LENS_FOCUS_DISTANCE (diopters, 1/m) and AF state to:
         * - focusDistanceNorm in [0f..1f] (0 = infinity/far landscape, 1 = close macro/portrait)
         * - dofGain in [0.68f..1.28f] to scale CoC blur radius & depth separation automatically
         */
        fun computeFocusDofResponse(
            focusDiopters: Float?,
            minFocusDistance: Float,
            afFocused: Boolean,
        ): Pair<Float, Float> {
            val distNorm = if (minFocusDistance <= 0.05f) {
                0.50f
            } else {
                val d = (focusDiopters ?: 0.9f).coerceAtLeast(0f)
                val saturating = d / (d + 1.15f)
                (saturating / 0.85f).coerceIn(0f, 1f)
            }
            val lockMult = if (afFocused) 1.0f else 0.78f
            val rawGain = (0.74f + 0.54f * distNorm) * lockMult
            return distNorm to rawGain.coerceIn(0.68f, 1.28f)
        }
    }
}

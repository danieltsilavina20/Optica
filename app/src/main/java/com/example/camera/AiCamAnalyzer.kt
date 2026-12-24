package com.example.camera

import android.graphics.Bitmap
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.AiCamScene
import com.example.camera.model.AiCamStrategy
import com.example.camera.model.SubjectBoxNorm
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

data class AiScenePixelMetrics(
    val meanLuma: Float = 0.5f,
    val warmSunsetScore: Float = 0f,
    val skyBlueRatio: Float = 0f,
    val greenFoliageRatio: Float = 0f,
    val highContrastTextScore: Float = 0f,
    val dynamicRangeSpan: Float = 0.5f,
    val lowLightScore: Float = 0f,
    val centerFocusSharpness: Float = 0.5f,
)

/**
 * 100% Offline Pro-Grade AI Cam Scene Analyzer.
 *
 * Combines bundled ML Kit Selfie Segmentation + Face/Eye Detection + Image Labeling
 * with real-time Camera2 AE/AF telemetry (ISO, exposure time, focus distance, active lens)
 * and temporal hysteresis to select the optimal computational photography pipeline.
 *
 * Human presence (via FaceDetector OR SelfieSegmenter silhouette) always takes strict
 * priority over noisy generic labels, classifying cleanly into pure photographic scenes
 * without pet/animal guesswork.
 */
class AiCamAnalyzer {

    @Volatile private var labelerInstance: ImageLabeler? = null
    @Volatile private var faceDetectorInstance: FaceDetector? = null
    @Volatile private var segmenterInstance: Segmenter? = null

    @Volatile private var labelerDisabled: Boolean = false
    @Volatile private var faceDisabled: Boolean = false
    @Volatile private var segDisabled: Boolean = false

    private var currentStable = AiCamDetectionState()
    private var candidateScene: AiCamScene? = null
    private var candidateStreak: Int = 0

    private fun getLabeler(): ImageLabeler? {
        if (labelerDisabled) return null
        labelerInstance?.let { return it }
        return try {
            val options = ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.45f)
                .build()
            ImageLabeling.getClient(options).also { labelerInstance = it }
        } catch (_: Throwable) {
            labelerDisabled = true
            null
        }
    }

    private fun getFaceDetector(): FaceDetector? {
        if (faceDisabled) return null
        faceDetectorInstance?.let { return it }
        return try {
            val options = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setMinFaceSize(0.05f)
                .build()
            FaceDetection.getClient(options).also { faceDetectorInstance = it }
        } catch (_: Throwable) {
            faceDisabled = true
            null
        }
    }

    private fun getSegmenter(): Segmenter? {
        if (segDisabled) return null
        segmenterInstance?.let { return it }
        return try {
            val options = SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .enableRawSizeMask()
                .build()
            Segmentation.getClient(options).also { segmenterInstance = it }
        } catch (_: Throwable) {
            segDisabled = true
            null
        }
    }

    suspend fun analyzeFrame(
        bitmap: Bitmap,
        iso: Int?,
        exposureTimeNs: Long?,
        focusDiopters: Float?,
        minFocusDistance: Float,
        activeLensId: String?,
    ): AiCamDetectionState {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return currentStable
        val raw = try {
            // Fast pixel metrics first (no ML Kit overhead)
            val metrics = try {
                computePixelMetrics(bitmap)
            } catch (_: Throwable) {
                null
            }

            // Build InputImage only if at least one ML Kit client is active
            val hasAnyMl = !faceDisabled || !segDisabled || !labelerDisabled
            val image = if (hasAnyMl) {
                try {
                    InputImage.fromBitmap(bitmap, 0)
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }

            // Execute sequentially so ML Kit / TFLite never races on the same Bitmap or spikes native RAM on 730G
            val faces = if (image != null) {
                val client = getFaceDetector()
                if (client != null) {
                    try {
                        awaitFaces(client, image)
                    } catch (_: Throwable) {
                        faceDisabled = true
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val segMask = if (image != null && faces.isEmpty()) {
                val client = getSegmenter()
                if (client != null) {
                    try {
                        awaitSegmentation(client, image)
                    } catch (_: Throwable) {
                        segDisabled = true
                        null
                    }
                } else {
                    null
                }
            } else {
                null
            }

            val labels = if (image != null && faces.isEmpty()) {
                val client = getLabeler()
                if (client != null) {
                    try {
                        awaitLabels(client, image)
                    } catch (_: Throwable) {
                        labelerDisabled = true
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val (hasSilhouette, silhouetteConf) = try {
                segMask?.let { validateHumanSilhouette(it) } ?: (false to 0f)
            } catch (_: Throwable) {
                false to 0f
            }
            val eyeNorm = extractEyeFocusNorm(faces, bitmap.width, bitmap.height)
            classifyDetection(
                labels = labels,
                faceCount = faces.size,
                eyeFocusNorm = eyeNorm,
                hasHumanSilhouette = hasSilhouette,
                silhouetteConfidence = silhouetteConf,
                iso = iso,
                exposureTimeNs = exposureTimeNs,
                focusDiopters = focusDiopters,
                minFocusDistance = minFocusDistance,
                activeLensId = activeLensId,
                pixelMetrics = metrics,
            )
        } catch (_: Throwable) {
            currentStable
        }
        return stabilize(raw)
    }

    /**
     * Lightweight ML Kit multi-face fallback returning ALL detected faces (no count cap)
     * in normalized upright coordinates [0..1] when hardware STATISTICS_FACES is unavailable.
     */
    suspend fun detectAllFaceBoxes(bitmap: Bitmap): List<SubjectBoxNorm> {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return emptyList()
        val detector = getFaceDetector() ?: return emptyList()
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val faces = awaitFaces(detector, image)
            val w = bitmap.width.toFloat().coerceAtLeast(1f)
            val h = bitmap.height.toFloat().coerceAtLeast(1f)
            faces.mapNotNull { face ->
                val b = face.boundingBox
                val l = (b.left / w).coerceIn(0f, 1f)
                val t = (b.top / h).coerceIn(0f, 1f)
                val r = (b.right / w).coerceIn(0f, 1f)
                val bot = (b.bottom / h).coerceIn(0f, 1f)
                if (r - l >= 0.025f && bot - t >= 0.025f) {
                    SubjectBoxNorm(left = l, top = t, right = r, bottom = bot, isFace = true)
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun computePixelMetrics(bitmap: Bitmap): AiScenePixelMetrics {
        if (OpticaNativeEngine.isDetailLoaded) {
            val out = FloatArray(8)
            if (OpticaNativeEngine.analyzeAiSceneMetrics(bitmap, out)) {
                return AiScenePixelMetrics(
                    meanLuma = out[0],
                    warmSunsetScore = out[1],
                    skyBlueRatio = out[2],
                    greenFoliageRatio = out[3],
                    highContrastTextScore = out[4],
                    dynamicRangeSpan = out[5],
                    lowLightScore = out[6],
                    centerFocusSharpness = out[7],
                )
            }
        }
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)
        return computePixelMetricsFromPixels(pix, w, h)
    }

    fun stabilize(raw: AiCamDetectionState): AiCamDetectionState {
        if (raw.scene == currentStable.scene) {
            candidateScene = null
            candidateStreak = 0
            currentStable = raw
            return currentStable
        }

        val requiredStreak = when {
            raw.scene == AiCamScene.NIGHT || raw.scene == AiCamScene.PORTRAIT_NIGHT -> 2
            raw.scene == AiCamScene.PORTRAIT && raw.confidence >= 0.80f -> 2
            raw.confidence >= 0.84f -> 2
            else -> 3
        }

        if (raw.scene == candidateScene) {
            candidateStreak++
        } else {
            candidateScene = raw.scene
            candidateStreak = 1
        }

        if (candidateStreak >= requiredStreak) {
            currentStable = raw
            candidateStreak = 0
        } else if (
            raw.eyeFocusNorm != null &&
            (currentStable.scene == AiCamScene.PORTRAIT || currentStable.scene == AiCamScene.PORTRAIT_NIGHT)
        ) {
            currentStable = currentStable.copy(eyeFocusNorm = raw.eyeFocusNorm)
        }
        return currentStable
    }

    fun reset() {
        currentStable = AiCamDetectionState()
        candidateScene = null
        candidateStreak = 0
    }

    fun close() {
        runCatching { labelerInstance?.close() }
        runCatching { faceDetectorInstance?.close() }
        runCatching { segmenterInstance?.close() }
        labelerInstance = null
        faceDetectorInstance = null
        segmenterInstance = null
        reset()
    }

    private suspend fun awaitLabels(client: ImageLabeler, image: InputImage): List<Pair<String, Float>> =
        suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { list ->
                    if (cont.isActive) {
                        cont.resume(list.map { it.text to it.confidence })
                    }
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }

    private suspend fun awaitFaces(client: FaceDetector, image: InputImage): List<Face> =
        suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { faces ->
                    if (cont.isActive) cont.resume(faces)
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }

    private suspend fun awaitSegmentation(client: Segmenter, image: InputImage): SegmentationMask =
        suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { mask ->
                    if (cont.isActive) cont.resume(mask)
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }

    private fun validateHumanSilhouette(mask: SegmentationMask): Pair<Boolean, Float> {
        val buf = mask.buffer
        buf.rewind()
        val n = (mask.width * mask.height).coerceAtLeast(1)
        var fgHits = 0
        var strongCore = 0
        for (i in 0 until n) {
            val v = if (buf.hasRemaining()) buf.float else 0f
            if (v >= 0.54f) fgHits++
            if (v >= 0.86f) strongCore++
        }
        val coverage = fgHits.toFloat() / n
        val core = strongCore.toFloat() / n
        val purity = strongCore.toFloat() / fgHits.coerceAtLeast(1)
        val valid = coverage in 0.05f..0.85f && core >= 0.03f && purity >= 0.38f
        val conf = if (valid) (0.74f + purity * 0.22f).coerceIn(0.75f, 0.96f) else 0f
        return valid to conf
    }

    private fun extractEyeFocusNorm(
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

    companion object {
        private val NIGHT_LABELS = setOf(
            "night", "darkness", "midnight", "fireworks", "neon", "moonlight", "nightscape",
        )
        private val SUNSET_LABELS = setOf(
            "sunset", "sunrise", "dusk", "dawn", "twilight", "afterglow", "horizon",
        )
        private val PERSON_LABELS = setOf(
            "person", "human", "face", "smile", "selfie", "portrait", "man", "woman", "child", "baby", "people",
        )
        private val MACRO_LABELS = setOf(
            "flower", "petal", "blossom", "rose", "tulip", "daisy", "sunflower",
            "lily", "orchid", "leaf", "dew", "macro", "closeup",
        )
        private val FOOD_LABELS = setOf(
            "food", "dish", "cuisine", "meal", "fruit", "vegetable", "dessert", "cake",
            "pizza", "burger", "pasta", "bread", "coffee", "espresso", "tea", "drink",
            "salad", "soup", "breakfast", "lunch", "dinner", "chocolate", "pastry", "plate", "restaurant",
        )
        private val DOCUMENT_LABELS = setOf(
            "document", "paper", "text", "book", "page", "receipt", "newspaper",
            "magazine", "handwriting", "whiteboard", "poster", "menu",
        )
        private val ARCHITECTURE_LABELS = setOf(
            "building", "architecture", "skyscraper", "bridge", "city", "cityscape",
            "tower", "castle", "church", "temple", "facade", "street", "house", "roof", "monument", "urban",
        )
        private val LANDSCAPE_LABELS = setOf(
            "landscape", "mountain", "sky", "cloud", "nature", "beach", "sea", "ocean",
            "forest", "tree", "lake", "river", "waterfall", "valley", "hill", "field",
            "meadow", "countryside", "scenery",
        )

        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

        /**
         * Pure Kotlin fallback / test helper mirroring native C++ `nativeAnalyzeAiSceneMetricsBitmap`.
         */
        fun computePixelMetricsFromPixels(pixels: IntArray, w: Int, h: Int): AiScenePixelMetrics {
            if (w < 8 || h < 8 || pixels.size < w * h) return AiScenePixelMetrics()
            val hist = IntArray(64)
            var lumaSum = 0.0
            var totalSamples = 0
            var darkHits = 0
            var sunsetHits = 0
            var upperSamples = 0
            var skyBlueHits = 0
            var foliageHits = 0
            var bimodalBwHits = 0
            var docEdgeHits = 0
            var centerEdgeSamples = 0
            var centerEdgeSum = 0.0

            val stepY = (h / 120).coerceAtLeast(1)
            val stepX = (w / 120).coerceAtLeast(1)

            var y = 1
            while (y < h - 1) {
                val rowOff = y * w
                val rowDnOff = (y + 1) * w
                val isUpper = y < (h * 48) / 100
                val isCenterY = y in (h / 4)..((h * 3) / 4)
                var x = 1
                while (x < w - 1) {
                    val c = pixels[rowOff + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val luma = (77f * r + 150f * g + 29f * b) / 256f

                    lumaSum += luma
                    totalSamples++
                    val hbin = (luma.toInt() shr 2).coerceIn(0, 63)
                    hist[hbin]++
                    if (luma < 44f) darkHits++

                    val maxC = maxOf(r, maxOf(g, b))
                    val minC = minOf(r, minOf(g, b))
                    val sat = maxC - minC

                    if (isUpper) {
                        upperSamples++
                        if (r > b + 28 && r >= g + 8 && sat >= 36 && luma in 52f..236f) {
                            sunsetHits++
                        }
                        if (b > r + 18 && b >= g + 4 && luma in 70f..245f) {
                            skyBlueHits++
                        }
                    }
                    if (g > r + 10 && g > b + 10 && sat >= 20) {
                        foliageHits++
                    }

                    val cr = pixels[rowOff + x + 1]
                    val cd = pixels[rowDnOff + x]
                    val lR = (77f * ((cr shr 16) and 0xFF) + 150f * ((cr shr 8) and 0xFF) + 29f * (cr and 0xFF)) / 256f
                    val lD = (77f * ((cd shr 16) and 0xFF) + 150f * ((cd shr 8) and 0xFF) + 29f * (cd and 0xFF)) / 256f
                    val edge = abs(luma - lR) + abs(luma - lD)

                    if ((luma > 165f && sat < 34) || (luma < 68f && sat < 36)) {
                        bimodalBwHits++
                    }
                    if (edge > 34f && sat < 40) {
                        docEdgeHits++
                    }
                    if (isCenterY && x in (w / 4)..((w * 3) / 4)) {
                        centerEdgeSum += edge
                        centerEdgeSamples++
                    }
                    x += stepX
                }
                y += stepY
            }

            val denom = totalSamples.coerceAtLeast(1).toFloat()
            val uDenom = upperSamples.coerceAtLeast(1).toFloat()
            var p05 = 0
            var p95 = 63
            var acc = 0
            val p05T = (totalSamples / 20).coerceAtLeast(1)
            val p95T = ((totalSamples * 19) / 20).coerceAtLeast(1)
            for (i in 0 until 64) {
                acc += hist[i]
                if (acc >= p05T) {
                    p05 = i
                    break
                }
            }
            acc = 0
            for (i in 0 until 64) {
                acc += hist[i]
                if (acc >= p95T) {
                    p95 = i
                    break
                }
            }

            val meanLuma = (lumaSum / (denom * 255.0)).toFloat().coerceIn(0f, 1f)
            return AiScenePixelMetrics(
                meanLuma = meanLuma,
                warmSunsetScore = ((sunsetHits / uDenom) * 1.45f).coerceIn(0f, 1f),
                skyBlueRatio = (skyBlueHits / uDenom).coerceIn(0f, 1f),
                greenFoliageRatio = (foliageHits / denom).coerceIn(0f, 1f),
                highContrastTextScore = ((bimodalBwHits / denom) * 0.55f + (docEdgeHits / denom) * 3.8f).coerceIn(0f, 1f),
                dynamicRangeSpan = ((p95 - p05) / 58f).coerceIn(0f, 1f),
                lowLightScore = ((darkHits / denom) * 0.72f + (1f - meanLuma) * 0.45f).coerceIn(0f, 1f),
                centerFocusSharpness = ((centerEdgeSum / centerEdgeSamples.coerceAtLeast(1)) / 42.0).toFloat().coerceIn(0f, 1f),
            )
        }

        /**
         * Pure deterministic classifier combining offline ML Kit outputs, pixel scene telemetry,
         * and Camera2 AE/AF hardware telemetry.
         */
        fun classifyDetection(
            labels: List<Pair<String, Float>>,
            faceCount: Int,
            eyeFocusNorm: Pair<Float, Float>?,
            hasHumanSilhouette: Boolean = false,
            silhouetteConfidence: Float = 0f,
            iso: Int?,
            exposureTimeNs: Long?,
            focusDiopters: Float?,
            minFocusDistance: Float,
            activeLensId: String?,
            pixelMetrics: AiScenePixelMetrics? = null,
        ): AiCamDetectionState {
            val normalized = labels.map { (rawLabel, conf) ->
                val lower = rawLabel.lowercase(Locale.US).trim()
                val tokens = lower.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }.toSet()
                Triple(lower, tokens, conf)
            }
            fun maxConf(keys: Set<String>): Float =
                normalized.filter { (lbl, tokens, _) ->
                    lbl in keys || tokens.any { it in keys }
                }.maxOfOrNull { it.third } ?: 0f

            val personConf = maxConf(PERSON_LABELS)
            val macroConf = maxConf(MACRO_LABELS)
            val foodConf = maxConf(FOOD_LABELS)
            val documentConf = maxConf(DOCUMENT_LABELS)
            val archConf = maxConf(ARCHITECTURE_LABELS)
            val landscapeConf = maxConf(LANDSCAPE_LABELS)
            val sunsetConf = maxConf(SUNSET_LABELS)
            val nightLabelConf = maxConf(NIGHT_LABELS)

            val isoVal = iso ?: 0
            val expMs = (exposureTimeNs ?: 0L) / 1_000_000L
            val pixelDarkBoost = pixelMetrics != null && pixelMetrics.lowLightScore >= 0.62f && isoVal >= 750
            val isLowLight = (isoVal >= 1000 && expMs >= 33L) || isoVal >= 1650 || nightLabelConf >= 0.58f || pixelDarkBoost
            val isExtremeNight = (isoVal >= 2200 && expMs >= 50L) || nightLabelConf >= 0.72f
            val isCloseFocus = minFocusDistance >= 3.5f && focusDiopters != null && focusDiopters >= 3.2f
            val isCloseMacro = activeLensId == "4" || isCloseFocus
            val hasHumanPresence = faceCount > 0 || hasHumanSilhouette || personConf >= 0.65f

            val pixelSunsetDetected = pixelMetrics != null &&
                pixelMetrics.warmSunsetScore >= 0.42f &&
                (sunsetConf >= 0.30f || landscapeConf >= 0.45f || pixelMetrics.warmSunsetScore >= 0.60f)
            val pixelDocumentDetected = pixelMetrics != null &&
                pixelMetrics.highContrastTextScore >= 0.52f &&
                (focusDiopters == null || focusDiopters >= 1.1f || isCloseFocus) &&
                (documentConf >= 0.30f || pixelMetrics.highContrastTextScore >= 0.66f)
            val pixelLandscapeDetected = pixelMetrics != null &&
                ((pixelMetrics.skyBlueRatio >= 0.24f || pixelMetrics.greenFoliageRatio >= 0.28f) && landscapeConf >= 0.35f ||
                    (pixelMetrics.skyBlueRatio >= 0.36f && pixelMetrics.greenFoliageRatio >= 0.16f && (focusDiopters ?: 0f) < 1.2f))
            val pixelBacklitDynamicRange = pixelMetrics != null &&
                pixelMetrics.dynamicRangeSpan >= 0.72f &&
                (pixelMetrics.skyBlueRatio >= 0.18f || pixelMetrics.warmSunsetScore >= 0.28f)
            val pixelDetailArch = pixelMetrics != null &&
                archConf >= 0.42f &&
                pixelMetrics.centerFocusSharpness >= 0.56f &&
                pixelMetrics.dynamicRangeSpan >= 0.42f

            val (scene, sceneConf) = when {
                hasHumanPresence && isLowLight ->
                    AiCamScene.PORTRAIT_NIGHT to maxOf(0.88f, silhouetteConfidence, personConf, nightLabelConf)
                hasHumanPresence ->
                    AiCamScene.PORTRAIT to maxOf(if (faceCount > 0) 0.94f else 0.84f, silhouetteConfidence, personConf)
                isExtremeNight ->
                    AiCamScene.NIGHT to maxOf(0.88f, nightLabelConf)
                sunsetConf >= 0.54f || pixelSunsetDetected ->
                    AiCamScene.SUNSET to maxOf(sunsetConf, (pixelMetrics?.warmSunsetScore ?: 0f).coerceAtMost(0.92f))
                isCloseMacro || (macroConf >= 0.58f && (focusDiopters ?: 0f) >= 2.0f) ->
                    AiCamScene.MACRO to maxOf(0.82f, macroConf)
                (documentConf >= 0.58f && (focusDiopters == null || focusDiopters >= 1.2f || isCloseFocus)) || pixelDocumentDetected ->
                    AiCamScene.DOCUMENT to maxOf(documentConf, (pixelMetrics?.highContrastTextScore ?: 0f).coerceAtMost(0.90f))
                foodConf >= 0.54f ->
                    AiCamScene.FOOD to foodConf
                isLowLight ->
                    AiCamScene.NIGHT to maxOf(0.82f, nightLabelConf)
                (archConf >= 0.54f && archConf >= landscapeConf) || pixelDetailArch ->
                    AiCamScene.ARCHITECTURE to maxOf(archConf, if (pixelDetailArch) 0.76f else 0f)
                landscapeConf >= 0.52f || pixelLandscapeDetected || pixelBacklitDynamicRange ->
                    AiCamScene.LANDSCAPE to maxOf(landscapeConf, if (pixelLandscapeDetected) 0.78f else if (pixelBacklitDynamicRange) 0.75f else 0f)
                else -> {
                    val proConf = if (pixelMetrics != null) {
                        (0.70f + pixelMetrics.centerFocusSharpness * 0.12f + pixelMetrics.dynamicRangeSpan * 0.08f).coerceIn(0.68f, 0.90f)
                    } else {
                        0.72f
                    }
                    AiCamScene.STANDARD to proConf
                }
            }

            val strategy = when (scene) {
                AiCamScene.PORTRAIT -> AiCamStrategy.PORTRAIT_PRO
                AiCamScene.PORTRAIT_NIGHT -> AiCamStrategy.PORTRAIT_NIGHT_STACK
                AiCamScene.NIGHT -> AiCamStrategy.NIGHT_STACK
                AiCamScene.SUNSET -> AiCamStrategy.SUNSET_FILMIC
                AiCamScene.LANDSCAPE, AiCamScene.ARCHITECTURE -> AiCamStrategy.HDR_PLUS_SCENE
                AiCamScene.MACRO -> AiCamStrategy.MACRO_PRO
                AiCamScene.FOOD -> AiCamStrategy.FOOD_BOKEH
                AiCamScene.DOCUMENT -> AiCamStrategy.DOCUMENT_CRISP
                AiCamScene.STANDARD -> AiCamStrategy.BALANCED_HDR
            }

            return AiCamDetectionState(
                scene = scene,
                strategy = strategy,
                confidence = sceneConf.coerceIn(0f, 1f),
                eyeFocusNorm = if (faceCount > 0) eyeFocusNorm else null,
            )
        }
    }
}

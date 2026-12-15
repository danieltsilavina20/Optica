package com.example.camera

import android.graphics.Bitmap
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.AiCamScene
import com.example.camera.model.AiCamStrategy
import com.example.camera.model.AiCamSubject
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 100% Offline AI Cam Scene & Subject Analyzer.
 *
 * Combines bundled ML Kit Image Labeling + ML Kit Face/Eye Detection with real-time
 * Camera2 AE/AF telemetry (ISO, exposure time, focus distance, active sensor lens)
 * and temporal hysteresis to pick the optimal computational photography pipeline.
 */
class AiCamAnalyzer {

    private val labeler: ImageLabeler by lazy {
        val options = ImageLabelerOptions.Builder()
            .setConfidenceThreshold(0.45f)
            .build()
        ImageLabeling.getClient(options)
    }

    private val faceDetector: FaceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
        FaceDetection.getClient(options)
    }

    private var currentStable = AiCamDetectionState()
    private var candidateScene: AiCamScene? = null
    private var candidateSubject: AiCamSubject? = null
    private var candidateStreak: Int = 0

    suspend fun analyzeFrame(
        bitmap: Bitmap,
        iso: Int?,
        exposureTimeNs: Long?,
        focusDiopters: Float?,
        minFocusDistance: Float,
        activeLensId: String?,
    ): AiCamDetectionState {
        val raw = runCatching {
            val image = InputImage.fromBitmap(bitmap, 0)
            val (labels, faces) = coroutineScope {
                val labelDeferred = async { runCatching { awaitLabels(image) }.getOrDefault(emptyList()) }
                val faceDeferred = async { runCatching { awaitFaces(image) }.getOrDefault(emptyList()) }
                labelDeferred.await() to faceDeferred.await()
            }
            val eyeNorm = extractEyeFocusNorm(faces, bitmap.width, bitmap.height)
            classifyDetection(
                labels = labels,
                faceCount = faces.size,
                eyeFocusNorm = eyeNorm,
                iso = iso,
                exposureTimeNs = exposureTimeNs,
                focusDiopters = focusDiopters,
                minFocusDistance = minFocusDistance,
                activeLensId = activeLensId,
            )
        }.getOrElse {
            currentStable
        }
        return stabilize(raw)
    }

    fun stabilize(raw: AiCamDetectionState): AiCamDetectionState {
        // Always update continuous eye coordinates immediately while keeping scene/subject stable
        if (raw.scene == currentStable.scene && raw.subject == currentStable.subject) {
            candidateScene = null
            candidateSubject = null
            candidateStreak = 0
            currentStable = raw
            return currentStable
        }

        val requiredStreak = when {
            raw.scene == AiCamScene.NIGHT -> 2
            raw.confidence >= 0.80f -> 2
            else -> 3
        }

        if (raw.scene == candidateScene && raw.subject == candidateSubject) {
            candidateStreak++
        } else {
            candidateScene = raw.scene
            candidateSubject = raw.subject
            candidateStreak = 1
        }

        if (candidateStreak >= requiredStreak) {
            currentStable = raw
            candidateStreak = 0
        } else if (raw.eyeFocusNorm != null && currentStable.subject == AiCamSubject.PERSON) {
            currentStable = currentStable.copy(eyeFocusNorm = raw.eyeFocusNorm)
        }
        return currentStable
    }

    fun reset() {
        currentStable = AiCamDetectionState()
        candidateScene = null
        candidateSubject = null
        candidateStreak = 0
    }

    fun close() {
        runCatching { labeler.close() }
        runCatching { faceDetector.close() }
        reset()
    }

    private suspend fun awaitLabels(image: InputImage): List<Pair<String, Float>> =
        suspendCancellableCoroutine { cont ->
            labeler.process(image)
                .addOnSuccessListener { list ->
                    if (cont.isActive) {
                        cont.resume(list.map { it.text to it.confidence })
                    }
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }

    private suspend fun awaitFaces(image: InputImage): List<Face> =
        suspendCancellableCoroutine { cont ->
            faceDetector.process(image)
                .addOnSuccessListener { faces ->
                    if (cont.isActive) cont.resume(faces)
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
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
        private val NIGHT_LABELS = setOf("night", "darkness", "midnight", "fireworks", "neon")
        private val CAT_LABELS = setOf("cat", "kitten", "felidae", "feline")
        private val DOG_LABELS = setOf("dog", "puppy", "canidae", "canine", "hound")
        private val BIRD_LABELS = setOf("bird", "owl", "eagle", "sparrow", "pigeon", "duck", "parrot", "duckling", "beak")
        private val ANIMAL_LABELS = setOf(
            "animal", "pet", "wildlife", "mammal", "horse", "cow", "sheep", "goat",
            "rabbit", "bunny", "fox", "deer", "squirrel", "bear", "monkey", "fish",
            "butterfly", "insect", "bee", "dragonfly", "turtle", "reptile",
        )
        private val PERSON_LABELS = setOf("person", "human", "face", "smile", "selfie", "portrait", "man", "woman", "child", "baby")
        private val FLOWER_LABELS = setOf("flower", "petal", "blossom", "rose", "tulip", "daisy", "sunflower", "lily", "orchid")
        private val FOOD_LABELS = setOf(
            "food", "dish", "cuisine", "meal", "fruit", "vegetable", "dessert", "cake",
            "pizza", "burger", "pasta", "bread", "coffee", "espresso", "tea", "drink",
            "salad", "soup", "breakfast", "lunch", "dinner", "chocolate", "pastry",
        )
        private val VEHICLE_LABELS = setOf("car", "vehicle", "automobile", "motorcycle", "bicycle", "bike", "truck", "bus", "train", "airplane")
        private val ARCHITECTURE_LABELS = setOf(
            "building", "architecture", "skyscraper", "bridge", "city", "cityscape",
            "tower", "castle", "church", "temple", "facade", "street", "house", "roof",
        )
        private val LANDSCAPE_LABELS = setOf(
            "landscape", "mountain", "sky", "cloud", "sunset", "sunrise", "nature",
            "beach", "sea", "ocean", "forest", "tree", "lake", "river", "waterfall",
            "valley", "hill", "field", "meadow", "horizon", "countryside",
        )

        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

        /**
         * Pure deterministic classifier combining offline ML Kit outputs with Camera2 telemetry.
         */
        fun classifyDetection(
            labels: List<Pair<String, Float>>,
            faceCount: Int,
            eyeFocusNorm: Pair<Float, Float>?,
            iso: Int?,
            exposureTimeNs: Long?,
            focusDiopters: Float?,
            minFocusDistance: Float,
            activeLensId: String?,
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

            val catConf = maxConf(CAT_LABELS)
            val dogConf = maxConf(DOG_LABELS)
            val birdConf = maxConf(BIRD_LABELS)
            val animalConf = maxConf(ANIMAL_LABELS)
            val personConf = maxConf(PERSON_LABELS)
            val flowerConf = maxConf(FLOWER_LABELS)
            val foodConf = maxConf(FOOD_LABELS)
            val vehicleConf = maxConf(VEHICLE_LABELS)
            val archConf = maxConf(ARCHITECTURE_LABELS)
            val landscapeConf = maxConf(LANDSCAPE_LABELS)
            val nightLabelConf = maxConf(NIGHT_LABELS)

            val isoVal = iso ?: 0
            val expMs = (exposureTimeNs ?: 0L) / 1_000_000L
            val isLowLight = (isoVal >= 1000 && expMs >= 33L) || isoVal >= 1650 || nightLabelConf >= 0.58f
            val isExtremeNight = (isoVal >= 2200 && expMs >= 50L) || nightLabelConf >= 0.72f
            val isCloseMacro = activeLensId == "4" ||
                (minFocusDistance >= 3.5f && focusDiopters != null && focusDiopters >= 3.2f)

            // 1. Determine primary subject
            val (subject, subjectConf) = when {
                faceCount > 0 -> AiCamSubject.PERSON to maxOf(0.92f, personConf)
                catConf >= 0.48f && catConf >= dogConf -> AiCamSubject.CAT to catConf
                dogConf >= 0.48f -> AiCamSubject.DOG to dogConf
                birdConf >= 0.48f -> AiCamSubject.BIRD to birdConf
                animalConf >= 0.50f -> AiCamSubject.ANIMAL to animalConf
                personConf >= 0.62f -> AiCamSubject.PERSON to personConf
                flowerConf >= 0.50f -> AiCamSubject.FLOWER to flowerConf
                vehicleConf >= 0.55f -> AiCamSubject.VEHICLE to vehicleConf
                foodConf >= 0.52f -> AiCamSubject.OBJECT to foodConf
                else -> {
                    val topGeneric = normalized.firstOrNull { (lbl, tokens, c) ->
                        c >= 0.65f &&
                            lbl !in LANDSCAPE_LABELS && tokens.none { it in LANDSCAPE_LABELS } &&
                            lbl !in ARCHITECTURE_LABELS && tokens.none { it in ARCHITECTURE_LABELS } &&
                            lbl !in NIGHT_LABELS && tokens.none { it in NIGHT_LABELS }
                    }
                    if (topGeneric != null) {
                        AiCamSubject.OBJECT to topGeneric.third
                    } else {
                        AiCamSubject.NONE to 0f
                    }
                }
            }

            // 2. Determine primary scene
            val (scene, sceneConf) = when {
                isExtremeNight -> AiCamScene.NIGHT to maxOf(0.88f, nightLabelConf)
                faceCount > 0 || (subject == AiCamSubject.PERSON && personConf >= 0.62f) ->
                    AiCamScene.PORTRAIT to maxOf(0.90f, personConf)
                isLowLight && subject != AiCamSubject.CAT && subject != AiCamSubject.DOG ->
                    AiCamScene.NIGHT to maxOf(0.82f, nightLabelConf)
                isCloseMacro || (flowerConf >= 0.55f && isCloseMacro) ->
                    AiCamScene.MACRO to maxOf(0.80f, flowerConf)
                foodConf >= 0.52f ->
                    AiCamScene.FOOD to foodConf
                archConf >= 0.54f && archConf >= landscapeConf ->
                    AiCamScene.ARCHITECTURE to archConf
                landscapeConf >= 0.50f ->
                    AiCamScene.LANDSCAPE to landscapeConf
                isLowLight ->
                    AiCamScene.NIGHT to 0.80f
                else -> AiCamScene.STANDARD to maxOf(subjectConf, 0.5f)
            }

            // 3. Determine optimal processing strategy
            val strategy = when {
                scene == AiCamScene.NIGHT -> AiCamStrategy.NIGHT_STACK
                scene == AiCamScene.PORTRAIT -> AiCamStrategy.PORTRAIT_PRO
                subject == AiCamSubject.CAT ||
                    subject == AiCamSubject.DOG ||
                    subject == AiCamSubject.BIRD ||
                    subject == AiCamSubject.ANIMAL -> AiCamStrategy.ANIMAL_BOKEH
                scene == AiCamScene.MACRO ||
                    scene == AiCamScene.FOOD ||
                    subject == AiCamSubject.FLOWER -> AiCamStrategy.MACRO_PRO
                scene == AiCamScene.LANDSCAPE ||
                    scene == AiCamScene.ARCHITECTURE -> AiCamStrategy.HDR_PLUS_SCENE
                else -> AiCamStrategy.BALANCED_HDR
            }

            return AiCamDetectionState(
                scene = scene,
                subject = subject,
                strategy = strategy,
                confidence = maxOf(subjectConf, sceneConf).coerceIn(0f, 1f),
                eyeFocusNorm = if (faceCount > 0) eyeFocusNorm else null,
            )
        }
    }
}

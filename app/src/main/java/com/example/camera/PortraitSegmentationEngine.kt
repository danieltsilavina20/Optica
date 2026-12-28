package com.example.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class SegmentationMaskData(
    val alpha: FloatArray,
    val width: Int,
    val height: Int,
    val hairAlpha: FloatArray? = null,
    val engineLabel: String,
    val isHumanDetected: Boolean,
)

/**
 * Dual-mode Portrait & Subject Segmentation Engine:
 * 1) Live 60fps pipeline: Bundled ML Kit Selfie Segmentation (STREAM_MODE, zero GMS required)
 *    with MediaPipe ImageSegmenter (selfie_segmenter.tflite, Delegate.CPU) fallback so custom ROMs
 *    and Adreno drivers never hit MediaPipe Delegate.GPU SIGABRTs on non-EGL threads.
 * 2) High-precision still capture:
 *    - Automatically uses GMS ML Kit Subject Segmentation when Google Play Services + module are present
 *    - Seamlessly runs standalone offline fusion (MediaPipe selfie_multiclass_256x256.tflite +
 *      ONNX Runtime u2netp.onnx CPU inference) on ROMs without Google Apps.
 * 3) Enforces morphological core closing + exterior-BFS interior hole filling so arms, hands,
 *    clothing, and ears never get smeared with background bokeh.
 */
class PortraitSegmentationEngine(
    private val context: Context?,
) {
    private val liveSegExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpticaLiveSeg").apply { isDaemon = true }
    }
    private val liveSegDispatcher = liveSegExecutor.asCoroutineDispatcher()

    private val stillInferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpticaStillSeg").apply { isDaemon = true }
    }
    private val stillInferenceDispatcher = stillInferenceExecutor.asCoroutineDispatcher()

    @Volatile
    private var isClosed = false

    @Volatile
    private var liveMediaPipeInitialized = false
    private var liveMediaPipeSegmenter: ImageSegmenter? = null

    @Volatile
    private var multiclassInitialized = false
    private var multiclassSegmenter: ImageSegmenter? = null

    @Volatile
    private var u2netInitialized = false
    private var ortEnv: OrtEnvironment? = null
    private var u2netSession: OrtSession? = null
    private var u2netInputName: String = "input.1"

    @Volatile
    private var gmsModuleInstallTriggered = false

    @Volatile
    private var gmsModuleAvailableCache: Boolean? = null

    private val mlkitStreamFallback: Segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(options)
    }

    private val mlkitStillFallback: Segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        Segmentation.getClient(options)
    }

    private val gmsSubjectSegmenter: SubjectSegmenter by lazy {
        val options = SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .build()
        SubjectSegmentation.getClient(options)
    }

    suspend fun segmentLiveFrame(bitmap: Bitmap): SegmentationMaskData? = withContext(liveSegDispatcher) {
        if (isClosed || bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return@withContext null
        }

        // Primary live path: Bundled ML Kit Selfie Segmentation (STREAM_MODE, zero GMS required, ~8-15ms at 320px)
        val mlkitResult = runCatching {
            val mask = awaitMlkitSelfie(mlkitStreamFallback, bitmap)
            val mw = mask.width
            val mh = mask.height
            val buf = mask.buffer
            buf.rewind()
            val raw = FloatArray(mw * mh)
            for (i in raw.indices) {
                raw[i] = if (buf.hasRemaining()) buf.float.coerceIn(0f, 1f) else 0f
            }
            SegmentationMaskData(
                alpha = raw,
                width = mw,
                height = mh,
                engineLabel = "MLKit Selfie",
                isHumanDetected = hasHumanPresence(raw),
            )
        }.getOrNull()
        if (mlkitResult != null) return@withContext mlkitResult

        if (isClosed || bitmap.isRecycled) return@withContext null

        // Secondary fallback: MediaPipe CPU Selfie Segmenter (strictly Delegate.CPU, zero GMS, never GPU SIGABRT)
        val segmenter = ensureLiveMediaPipeSegmenter() ?: return@withContext null
        runCatching {
            val argb = ensureArgb8888(bitmap) ?: return@runCatching null
            try {
                val mpImg = BitmapImageBuilder(argb).build()
                val res = segmenter.segment(mpImg)
                val masks = res.confidenceMasks().orElse(null)
                if (!masks.isNullOrEmpty()) {
                    val targetIdx = if (masks.size >= 2) 1 else 0
                    val maskImg = masks[targetIdx]
                    val mw = maskImg.width
                    val mh = maskImg.height
                    val buf = ByteBufferExtractor.extract(maskImg).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val raw = FloatArray(mw * mh)
                    for (i in raw.indices) {
                        val v = if (buf.hasRemaining()) buf.get() else 0f
                        raw[i] = (if (targetIdx == 0 && masks.size == 1) 1f - v else v).coerceIn(0f, 1f)
                    }
                    SegmentationMaskData(
                        alpha = raw,
                        width = mw,
                        height = mh,
                        engineLabel = "MediaPipe CPU",
                        isHumanDetected = hasHumanPresence(raw),
                    )
                } else {
                    null
                }
            } finally {
                if (argb !== bitmap && !argb.isRecycled) argb.recycle()
            }
        }.getOrNull()
    }

    suspend fun segmentStillPortrait(
        analysisBitmap: Bitmap,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        hasDetectedFaces: Boolean,
        allowTapObject: Boolean = false,
    ): SegmentationMaskData = withContext(stillInferenceDispatcher) {
        if (isClosed || analysisBitmap.isRecycled) {
            return@withContext SegmentationMaskData(
                alpha = FloatArray(64 * 64),
                width = 64,
                height = 64,
                engineLabel = "Closed",
                isHumanDetected = hasDetectedFaces,
            )
        }
        val w = analysisBitmap.width
        val h = analysisBitmap.height

        // 1) Optional GMS Subject Segmentation (cached after first probe so de-Googled ROMs pay 0ms)
        val gmsMask = tryGmsSubjectSegmentation(analysisBitmap)

        // 2) Standalone MediaPipe MultiClass (hair, body-skin, face-skin, clothes, others)
        val multiclass = runMediaPipeMulticlass(analysisBitmap)

        // 3) Standalone ONNX U2Net-P (salient foreground objects, arms, hands, held props, pets)
        // Only run when GMS Subject is absent (GMS branch discards u2netMask completely, saving ~350–600ms!)
        val u2netMask = if (gmsMask == null &&
            (hasDetectedFaces || multiclass?.humanDetected == true || allowTapObject || multiclass == null)
        ) {
            runU2NetOnnx(analysisBitmap)
        } else {
            null
        }

        // Work at model resolution (<= 320px) for fusion & hole-filling — ~16x faster on Snapdragon 730G!
        val fuseLong = max(w, h).coerceAtLeast(1)
        val fuseScale = min(1f, 320f / fuseLong.toFloat())
        val fw = (w * fuseScale).roundToInt().coerceIn(64, 320)
        val fh = (h * fuseScale).roundToInt().coerceIn(64, 320)

        var fusedAlpha: FloatArray
        var fusedHair: FloatArray?
        var engineLabel: String
        var isHuman: Boolean

        if (gmsMask != null) {
            val gmsResized = bilinearUpscale(gmsMask.alpha, gmsMask.width, gmsMask.height, fw, fh)
            val hair = multiclass?.hairAlpha?.let {
                bilinearUpscale(it, multiclass.width, multiclass.height, fw, fh)
            }
            val humanPresent = hasDetectedFaces || (multiclass?.humanDetected == true) || hasHumanPresence(gmsResized)
            val hasSalient = allowTapObject && hasSalientSubjectPresence(gmsResized)
            isHuman = humanPresent
            if (humanPresent || hasSalient) {
                fusedAlpha = FloatArray(fw * fh) { i ->
                    val hVal = hair?.get(i) ?: 0f
                    maxOf(gmsResized[i], hVal * 0.90f).coerceIn(0f, 1f)
                }
                fusedHair = hair
                engineLabel = "GMS Subject + Hair"
            } else {
                fusedAlpha = FloatArray(fw * fh)
                fusedHair = null
                engineLabel = "StandbySharp"
            }
        } else if (multiclass != null || u2netMask != null) {
            val multiFg = multiclass?.fgAlpha?.let {
                bilinearUpscale(it, multiclass.width, multiclass.height, fw, fh)
            }
            val multiHair = multiclass?.hairAlpha?.let {
                bilinearUpscale(it, multiclass.width, multiclass.height, fw, fh)
            }
            val u2Fg = u2netMask?.let {
                bilinearUpscale(it.alpha, it.width, it.height, fw, fh)
            }

            val humanPresent = hasDetectedFaces ||
                (multiclass?.humanDetected == true) ||
                (multiFg != null && hasHumanPresence(multiFg))
            val salientPresent = u2Fg != null && hasSalientSubjectPresence(u2Fg)
            isHuman = humanPresent

            fusedAlpha = when {
                multiFg != null && u2Fg != null && humanPresent -> {
                    FloatArray(fw * fh) { i ->
                        val m = multiFg[i]
                        val u = u2Fg[i]
                        when {
                            m >= 0.70f -> maxOf(m, u)
                            m >= 0.28f -> maxOf(m * 0.85f + u * 0.25f, min(m, u) + 0.16f).coerceIn(0f, 1f)
                            m >= 0.16f && u >= 0.45f -> maxOf(m, u * 0.92f).coerceIn(0f, 1f)
                            u >= 0.62f -> (u * 0.90f).coerceIn(0f, 1f)
                            else -> maxOf(m, u * 0.65f).coerceIn(0f, 1f)
                        }
                    }
                }
                humanPresent && multiFg != null -> multiFg
                allowTapObject && u2Fg != null -> u2Fg
                allowTapObject && multiFg != null && hasSalientSubjectPresence(multiFg) -> multiFg
                salientPresent && u2Fg != null -> u2Fg
                else -> FloatArray(fw * fh)
            }
            fusedHair = if (humanPresent) multiHair else null
            engineLabel = when {
                multiFg != null && u2Fg != null && humanPresent -> "MultiClass + U2Net ONNX"
                humanPresent && multiFg != null -> "MediaPipe MultiClass"
                u2Fg != null && (allowTapObject || salientPresent) -> "U2Net ONNX"
                else -> "StandbySharp"
            }
        } else {
            fusedAlpha = FloatArray(fw * fh)
            fusedHair = null
            isHuman = hasDetectedFaces
            engineLabel = "StandbySharp"
        }

        // Guaranteed safety fallback: if primary models returned empty/no subject, try bundled ML Kit Selfie
        // unless both GMS Subject and MediaPipe MultiClass ran cleanly and agreed there is no human.
        var hasAnySubject = fusedAlpha.any { it >= 0.50f }
        if (!hasAnySubject && (gmsMask == null || multiclass == null || hasDetectedFaces)) {
            val mlMask = runCatching { awaitMlkitSelfie(mlkitStillFallback, analysisBitmap) }.getOrNull()
            if (mlMask != null) {
                val raw = FloatArray(mlMask.width * mlMask.height)
                mlMask.buffer.rewind()
                for (i in raw.indices) {
                    raw[i] = if (mlMask.buffer.hasRemaining()) mlMask.buffer.float.coerceIn(0f, 1f) else 0f
                }
                val valid = hasHumanPresence(raw) || hasSalientSubjectPresence(raw)
                if (valid || hasDetectedFaces) {
                    fusedAlpha = bilinearUpscale(raw, mlMask.width, mlMask.height, fw, fh)
                    isHuman = true
                    hasAnySubject = true
                    engineLabel = "MLKit Selfie Fallback"
                }
            }
        }

        // Also run U2Net as last-resort object detector when user shot BOKEH mode with allowTapObject
        if (!hasAnySubject && allowTapObject && u2netMask == null) {
            val lateU2 = runU2NetOnnx(analysisBitmap)
            if (lateU2 != null) {
                val u2Scaled = bilinearUpscale(lateU2.alpha, lateU2.width, lateU2.height, fw, fh)
                if (hasSalientSubjectPresence(u2Scaled)) {
                    fusedAlpha = u2Scaled
                    hasAnySubject = true
                    engineLabel = "U2Net Object Fallback"
                }
            }
        }

        // Preserve connected extremities (hands, fingers, elbows) then seal interior holes on the compact <= 320px mask
        if (hasAnySubject) {
            preserveConnectedExtremities(fusedAlpha, fw, fh)
            fillInteriorSubjectHoles(fusedAlpha, fw, fh)
        } else if (allowTapObject) {
            // Salient non-human fallback anchored cleanly on explicit focus point
            val geoW = fw.coerceIn(120, 256)
            val geoH = fh.coerceIn(90, 256)
            val geoBmp = Bitmap.createScaledBitmap(analysisBitmap, geoW, geoH, true)
            val geoPix = IntArray(geoW * geoH)
            geoBmp.getPixels(geoPix, 0, geoW, 0, 0, geoW, geoH)
            geoBmp.recycle()
            val geoMask = PortraitBokehProcessor.buildGeodesicObjectMask(
                pixels = geoPix,
                w = geoW,
                h = geoH,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
                focusGain = focusGain,
            )
            fusedAlpha = bilinearUpscale(geoMask, geoW, geoH, fw, fh)
            fillInteriorSubjectHoles(fusedAlpha, fw, fh)
            engineLabel = "Geodesic Focus"
        }

        SegmentationMaskData(
            alpha = fusedAlpha,
            width = fw,
            height = fh,
            hairAlpha = fusedHair,
            engineLabel = engineLabel,
            isHumanDetected = isHuman,
        )
    }

    @Synchronized
    private fun ensureLiveMediaPipeSegmenter(): ImageSegmenter? {
        if (isClosed) return null
        if (liveMediaPipeInitialized) return liveMediaPipeSegmenter
        liveMediaPipeInitialized = true
        val ctx = context ?: return null

        // Strictly use CPU delegate to avoid MediaPipe native SIGABRT on non-EGL threads / custom Adreno drivers
        liveMediaPipeSegmenter = createMediaPipeSegmenter(ctx, "selfie_segmenter.tflite", Delegate.CPU)
        return liveMediaPipeSegmenter
    }

    @Synchronized
    private fun ensureMulticlassSegmenter(): ImageSegmenter? {
        if (isClosed) return null
        if (multiclassInitialized) return multiclassSegmenter
        multiclassInitialized = true
        val ctx = context ?: return null
        multiclassSegmenter = createMediaPipeSegmenter(ctx, "selfie_multiclass_256x256.tflite", Delegate.CPU)
        return multiclassSegmenter
    }

    @Synchronized
    private fun ensureU2NetSession(): Pair<OrtEnvironment, OrtSession>? {
        if (isClosed) return null
        if (u2netInitialized) {
            val env = ortEnv
            val sess = u2netSession
            return if (env != null && sess != null) env to sess else null
        }
        u2netInitialized = true
        val ctx = context ?: return null
        return runCatching {
            val modelBytes = ctx.assets.open("u2netp.onnx").use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val session = env.createSession(modelBytes, opts)
            u2netInputName = session.inputNames.firstOrNull() ?: "input.1"
            ortEnv = env
            u2netSession = session
            env to session
        }.getOrNull()
    }

    private fun createMediaPipeSegmenter(
        ctx: Context,
        assetName: String,
        delegate: Delegate,
    ): ImageSegmenter? {
        return runCatching {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(assetName)
                .setDelegate(delegate)
                .build()
            val options = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setOutputConfidenceMasks(true)
                .build()
            ImageSegmenter.createFromOptions(ctx, options)
        }.getOrNull()
    }

    private data class MulticlassResult(
        val fgAlpha: FloatArray,
        val hairAlpha: FloatArray,
        val width: Int,
        val height: Int,
        val humanDetected: Boolean,
    )

    private fun runMediaPipeMulticlass(bitmap: Bitmap): MulticlassResult? {
        if (isClosed || bitmap.isRecycled) return null
        val segmenter = ensureMulticlassSegmenter() ?: return null
        val argb = ensureArgb8888(bitmap) ?: return null
        return try {
            runCatching {
                val mpImg = BitmapImageBuilder(argb).build()
                val res = segmenter.segment(mpImg)
                val masks = res.confidenceMasks().orElse(null) ?: return null
                if (masks.size < 2) return null

                val bgImg = masks[0]
                val mw = bgImg.width
                val mh = bgImg.height
                val total = mw * mh

                val bgBuf = ByteBufferExtractor.extract(bgImg).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val hairBuf = ByteBufferExtractor.extract(masks[1]).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val bodyBuf = if (masks.size > 2) ByteBufferExtractor.extract(masks[2]).order(ByteOrder.nativeOrder()).asFloatBuffer() else null
                val faceBuf = if (masks.size > 3) ByteBufferExtractor.extract(masks[3]).order(ByteOrder.nativeOrder()).asFloatBuffer() else null
                val clothesBuf = if (masks.size > 4) ByteBufferExtractor.extract(masks[4]).order(ByteOrder.nativeOrder()).asFloatBuffer() else null
                val othersBuf = if (masks.size > 5) ByteBufferExtractor.extract(masks[5]).order(ByteOrder.nativeOrder()).asFloatBuffer() else null

                val fg = FloatArray(total)
                val hair = FloatArray(total)
                var strongHumanHits = 0
                for (i in 0 until total) {
                    val bg = if (bgBuf.hasRemaining()) bgBuf.get() else 1f
                    val hProb = if (hairBuf.hasRemaining()) hairBuf.get() else 0f
                    val bProb = if (bodyBuf != null && bodyBuf.hasRemaining()) bodyBuf.get() else 0f
                    val fProb = if (faceBuf != null && faceBuf.hasRemaining()) faceBuf.get() else 0f
                    val cProb = if (clothesBuf != null && clothesBuf.hasRemaining()) clothesBuf.get() else 0f
                    val oProb = if (othersBuf != null && othersBuf.hasRemaining()) othersBuf.get() else 0f

                    val semanticSum = (hProb + bProb + fProb + cProb + oProb).coerceIn(0f, 1f)
                    val combined = maxOf(1f - bg, semanticSum).coerceIn(0f, 1f)
                    fg[i] = combined
                    hair[i] = hProb.coerceIn(0f, 1f)
                    if (hProb + bProb + fProb + cProb >= 0.55f) {
                        strongHumanHits++
                    }
                }
                val humanRatio = strongHumanHits.toFloat() / total.coerceAtLeast(1)
                MulticlassResult(
                    fgAlpha = fg,
                    hairAlpha = hair,
                    width = mw,
                    height = mh,
                    humanDetected = humanRatio >= 0.015f,
                )
            }.getOrNull()
        } finally {
            if (argb !== bitmap) argb.recycle()
        }
    }

    private data class FloatMask2D(
        val alpha: FloatArray,
        val width: Int,
        val height: Int,
    )

    private fun runU2NetOnnx(bitmap: Bitmap): FloatMask2D? {
        if (isClosed || bitmap.isRecycled) return null
        val (env, session) = ensureU2NetSession() ?: return null
        val size = 320
        val scaled = if (bitmap.width != size || bitmap.height != size) {
            Bitmap.createScaledBitmap(bitmap, size, size, true)
        } else {
            bitmap
        }
        return try {
            runCatching {
                val pixels = IntArray(size * size)
                scaled.getPixels(pixels, 0, size, 0, 0, size, size)

                val nchw = FloatArray(3 * size * size)
                val plane = size * size
                val meanR = 0.485f
                val meanG = 0.456f
                val meanB = 0.406f
                val invStdR = 1f / 0.229f
                val invStdG = 1f / 0.224f
                val invStdB = 1f / 0.225f

                for (i in 0 until plane) {
                    val c = pixels[i]
                    val r = ((c shr 16) and 0xFF) / 255f
                    val g = ((c shr 8) and 0xFF) / 255f
                    val b = (c and 0xFF) / 255f
                    nchw[i] = (r - meanR) * invStdR
                    nchw[plane + i] = (g - meanG) * invStdG
                    nchw[plane * 2 + i] = (b - meanB) * invStdB
                }

                val shape = longArrayOf(1L, 3L, size.toLong(), size.toLong())
                val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(nchw), shape)
                tensor.use { inputTensor ->
                    session.run(mapOf(u2netInputName to inputTensor)).use { result ->
                        val outTensor = result[0] as? OnnxTensor ?: return null
                        val fb = outTensor.floatBuffer
                        fb.rewind()
                        val raw = FloatArray(plane)
                        var minVal = Float.MAX_VALUE
                        var maxVal = -Float.MAX_VALUE
                        for (i in 0 until plane) {
                            val v = if (fb.hasRemaining()) fb.get() else 0f
                            raw[i] = v
                            if (v < minVal) minVal = v
                            if (v > maxVal) maxVal = v
                        }
                        if (maxVal > 1.05f || minVal < -0.05f) {
                            for (i in 0 until plane) {
                                raw[i] = (1f / (1f + exp(-raw[i].coerceIn(-12f, 12f)))).coerceIn(0f, 1f)
                            }
                        } else {
                            for (i in 0 until plane) {
                                raw[i] = raw[i].coerceIn(0f, 1f)
                            }
                        }
                        FloatMask2D(raw, size, size)
                    }
                }
            }.getOrNull()
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private suspend fun tryGmsSubjectSegmentation(bitmap: Bitmap): FloatMask2D? {
        val cached = gmsModuleAvailableCache
        if (cached == false) return null
        val ctx = context ?: return null
        val gmsReady = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (!gmsReady) {
            gmsModuleAvailableCache = false
            return null
        }

        val moduleReady = if (cached == true) {
            true
        } else {
            val probed = withTimeoutOrNull(300L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        val installClient = ModuleInstall.getClient(ctx)
                        installClient.areModulesAvailable(gmsSubjectSegmenter)
                            .addOnSuccessListener { resp ->
                                if (!resp.areModulesAvailable() && !gmsModuleInstallTriggered) {
                                    gmsModuleInstallTriggered = true
                                    runCatching {
                                        installClient.deferredInstall(gmsSubjectSegmenter)
                                    }
                                }
                                if (cont.isActive) cont.resume(resp.areModulesAvailable())
                            }
                            .addOnFailureListener {
                                if (cont.isActive) cont.resume(false)
                            }
                    }.onFailure {
                        if (cont.isActive) cont.resume(false)
                    }
                }
            } ?: false
            gmsModuleAvailableCache = probed
            probed
        }
        if (!moduleReady) return null

        return withTimeoutOrNull(1800L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    val input = InputImage.fromBitmap(bitmap, 0)
                    gmsSubjectSegmenter.process(input)
                        .addOnSuccessListener { result ->
                            val buf = result.foregroundConfidenceMask
                            if (buf != null) {
                                buf.rewind()
                                val w = bitmap.width
                                val h = bitmap.height
                                val out = FloatArray(w * h)
                                for (i in out.indices) {
                                    out[i] = if (buf.hasRemaining()) buf.get().coerceIn(0f, 1f) else 0f
                                }
                                if (cont.isActive) cont.resume(FloatMask2D(out, w, h))
                            } else {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(null)
                        }
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private suspend fun awaitMlkitSelfie(
        segmenter: Segmenter,
        bitmap: Bitmap,
    ): com.google.mlkit.vision.segmentation.SegmentationMask {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            segmenter.process(image)
                .addOnSuccessListener { mask ->
                    if (cont.isActive) cont.resume(mask)
                }
                .addOnFailureListener { ex ->
                    if (cont.isActive) cont.resumeWithException(ex)
                }
        }
    }

    private fun ensureArgb8888(bitmap: Bitmap): Bitmap? {
        if (bitmap.isRecycled) return null
        return if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
    }

    private fun hasHumanPresence(mask: FloatArray): Boolean {
        var hits = 0
        var strong = 0
        for (v in mask) {
            if (v >= 0.50f) hits++
            if (v >= 0.80f) strong++
        }
        val n = mask.size.coerceAtLeast(1)
        val cov = hits.toFloat() / n
        val core = strong.toFloat() / n
        val purity = strong.toFloat() / hits.coerceAtLeast(1)
        return cov in 0.025f..0.90f && core >= 0.012f && purity >= 0.24f
    }

    private fun hasSalientSubjectPresence(mask: FloatArray): Boolean {
        var hits = 0
        var strong = 0
        for (v in mask) {
            if (v >= 0.52f) hits++
            if (v >= 0.82f) strong++
        }
        val n = mask.size.coerceAtLeast(1)
        val cov = hits.toFloat() / n
        val core = strong.toFloat() / n
        return cov in 0.035f..0.86f && core >= 0.015f
    }

    fun close() {
        isClosed = true
        runCatching { liveMediaPipeSegmenter?.close() }
        runCatching { multiclassSegmenter?.close() }
        runCatching { u2netSession?.close() }
        runCatching { ortEnv?.close() }
        runCatching { mlkitStreamFallback.close() }
        runCatching { mlkitStillFallback.close() }
        runCatching { gmsSubjectSegmenter.close() }
        liveMediaPipeSegmenter = null
        multiclassSegmenter = null
        u2netSession = null
        ortEnv = null
        liveSegExecutor.shutdownNow()
        stillInferenceExecutor.shutdownNow()
    }

    companion object {
        /**
         * Seals interior low-confidence holes/blotches inside foreground subjects (arms, hands, shirts, ears)
         * using 1) localized morphological closing and 2) border-seeded exterior BFS flood fill.
         * Pixels unreachable from image boundaries across background regions (< 0.42) are strictly interior
         * to the subject silhouette and locked solid (>= 0.98f).
         */
        fun fillInteriorSubjectHoles(
            mask: FloatArray,
            w: Int,
            h: Int,
        ) {
            val n = w * h
            if (w < 8 || h < 8 || mask.size < n) return

            // Pass 1: Morphological closing (radius = 3) seals shallow interior dips touching frame bottom/edges
            val closeR = 3
            val dilated = FloatArray(n)
            for (y in 0 until h) {
                val y0 = (y - closeR).coerceAtLeast(0)
                val y1 = (y + closeR).coerceAtMost(h - 1)
                for (x in 0 until w) {
                    val x0 = (x - closeR).coerceAtLeast(0)
                    val x1 = (x + closeR).coerceAtMost(w - 1)
                    var mx = mask[y * w + x]
                    for (ky in y0..y1) {
                        val row = ky * w
                        for (kx in x0..x1) {
                            val v = mask[row + kx]
                            if (v > mx) mx = v
                        }
                    }
                    dilated[y * w + x] = mx
                }
            }
            val closed = FloatArray(n)
            for (y in 0 until h) {
                val y0 = (y - closeR).coerceAtLeast(0)
                val y1 = (y + closeR).coerceAtMost(h - 1)
                for (x in 0 until w) {
                    val x0 = (x - closeR).coerceAtLeast(0)
                    val x1 = (x + closeR).coerceAtMost(w - 1)
                    var mn = dilated[y * w + x]
                    for (ky in y0..y1) {
                        val row = ky * w
                        for (kx in x0..x1) {
                            val v = dilated[row + kx]
                            if (v < mn) mn = v
                        }
                    }
                    closed[y * w + x] = mn
                }
            }

            // Only lift interior valleys without expanding outward boundaries
            for (i in 0 until n) {
                if (closed[i] > mask[i] && closed[i] >= 0.68f && mask[i] >= 0.18f) {
                    mask[i] = maxOf(mask[i], closed[i])
                }
            }

            // Pass 2: 4-connected BFS flood fill from all 4 image borders across pure background (< 0.42)
            val isExteriorBg = BooleanArray(n)
            val queue = IntArray(n)
            var head = 0
            var tail = 0

            fun tryEnqueue(idx: Int) {
                if (!isExteriorBg[idx] && mask[idx] < 0.42f) {
                    isExteriorBg[idx] = true
                    queue[tail++] = idx
                }
            }

            for (x in 0 until w) {
                tryEnqueue(x)
                tryEnqueue((h - 1) * w + x)
            }
            for (y in 1 until h - 1) {
                tryEnqueue(y * w)
                tryEnqueue(y * w + (w - 1))
            }

            while (head < tail) {
                val cur = queue[head++]
                val x = cur % w
                val y = cur / w
                if (x > 0) tryEnqueue(cur - 1)
                if (x < w - 1) tryEnqueue(cur + 1)
                if (y > 0) tryEnqueue(cur - w)
                if (y < h - 1) tryEnqueue(cur + w)
            }

            for (i in 0 until n) {
                if (!isExteriorBg[i] && mask[i] < 0.96f) {
                    mask[i] = maxOf(mask[i], 0.98f)
                }
            }
        }

        /**
         * 8-connected hysteresis region-growing from high-confidence foreground core (>= 0.78)
         * through connected medium-confidence limb pixels (>= 0.24) so protruding hands, fingers,
         * elbows, and ears stay crisp instead of getting swallowed by bokeh blur, while detached
         * background noise remains completely untouched.
         */
        fun preserveConnectedExtremities(
            mask: FloatArray,
            w: Int,
            h: Int,
        ) {
            val n = w * h
            if (w < 8 || h < 8 || mask.size < n) return
            val visited = BooleanArray(n)
            val queue = IntArray(n)
            var head = 0
            var tail = 0
            for (i in 0 until n) {
                if (mask[i] >= 0.78f) {
                    visited[i] = true
                    queue[tail++] = i
                }
            }
            if (tail == 0) return

            val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
            val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
            while (head < tail) {
                val cur = queue[head++]
                val x = cur % w
                val y = cur / w
                for (k in 0 until 8) {
                    val nx = x + dx[k]
                    val ny = y + dy[k]
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue
                    val nIdx = ny * w + nx
                    if (visited[nIdx]) continue
                    val v = mask[nIdx]
                    if (v >= 0.24f) {
                        visited[nIdx] = true
                        queue[tail++] = nIdx
                    }
                }
            }

            // Gently promote connected limb/finger pixels so they hold firm against bokeh bleeding
            for (i in 0 until n) {
                val v = mask[i]
                if (visited[i] && v in 0.24f..0.88f) {
                    val lifted = (0.58f + v * 0.44f).coerceAtMost(0.92f)
                    if (lifted > v) mask[i] = lifted
                }
            }
        }

        fun bilinearUpscale(
            src: FloatArray,
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int,
        ): FloatArray {
            if (srcW == dstW && srcH == dstH) return src.copyOf()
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
                    out[rowOff + x] = ((m00 * (1f - fx) + m10 * fx) * (1f - fy) +
                        (m01 * (1f - fx) + m11 * fx) * fy).coerceIn(0f, 1f)
                }
            }
            return out
        }
    }
}

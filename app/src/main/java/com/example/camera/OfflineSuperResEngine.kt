package com.example.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Adaptive decision computed from live zoom factor, measured optical sharpness (Tenengrad gradient),
 * and capture mode before invoking the offline Real-ESRGAN Super-Resolution network.
 */
data class SuperResDecision(
    val shouldRun: Boolean,
    val detailBlendWeight: Float,
    val targetUpscaleLongSide: Int?,
    val modeLabel: String,
)

/**
 * Pure Kotlin sharpness analyzer & adaptive policy engine — 100% deterministic & JVM unit-testable.
 *
 * Guarantees:
 *  - Max-zoom / high digital zoom shots get strong texture & resolution reconstruction.
 *  - Soft/slightly blurred frames get tailored micro-texture recovery.
 *  - Portraits keep realistic skin tones (never waxy/plastic over-processing).
 *  - Already razor-sharp 1x captures skip heavy inference to save time & battery.
 */
object SuperResPolicyEngine {

    /**
     * Computes normalized image sharpness in `[0.0 .. 1.0]` using mean-normalized gradient energy
     * (Tenengrad proxy) over an ARGB pixel buffer. Low values indicate soft/blurry/zoomed-out frames.
     */
    fun measureSharpnessScore(pixels: IntArray, width: Int, height: Int): Float {
        if (width < 4 || height < 4 || pixels.size < width * height) return 0.5f
        var energySum = 0.0
        var count = 0L
        val step = max(1, min(width, height) / 96)
        var y = 1
        while (y < height - 1) {
            val row = y * width
            var x = 1
            while (x < width - 1) {
                val lL = luma(pixels[row + x - 1])
                val lR = luma(pixels[row + x + 1])
                val lU = luma(pixels[row - width + x])
                val lD = luma(pixels[row + width + x])
                val gx = (lR - lL).toDouble()
                val gy = (lD - lU).toDouble()
                energySum += kotlin.math.sqrt(gx * gx + gy * gy)
                count++
                x += step
            }
            y += step
        }
        if (count == 0L) return 0.5f
        val avgGrad = energySum / count.toDouble()
        // Typical soft/zoomed photo ~6..14; crisp daylight photo ~22..45+
        return ((avgGrad - 4.0) / 34.0).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Determines whether to run offline Real-ESRGAN, how strongly to blend neural detail/texture,
     * and whether to upscale the final resolution (e.g., max-zoom crops).
     */
    fun decide(
        zoomRatio: Float,
        sharpnessScore: Float,
        sourceLongSide: Int,
        isPortrait: Boolean,
        isBokeh: Boolean,
        isAiCam: Boolean,
        isSuperResZoomBurst: Boolean,
    ): SuperResDecision {
        val z = zoomRatio.coerceAtLeast(1.0f)
        val sharp = sharpnessScore.coerceIn(0f, 1f)

        // Portraits keep gentle natural skin restraint even when soft; Bokeh background blur
        // intentionally lowers global sharpness, so 1x Bokeh uses fast native optica_hd instead.
        if (isPortrait || isBokeh) {
            val run = if (isBokeh) {
                isSuperResZoomBurst || z >= 1.8f
            } else {
                isSuperResZoomBurst || z >= 1.8f || sharp < 0.34f
            }
            if (!run) {
                return SuperResDecision(
                    shouldRun = false,
                    detailBlendWeight = 0f,
                    targetUpscaleLongSide = null,
                    modeLabel = if (isBokeh) "SkipFastBokehHd" else "SkipSharpPortrait",
                )
            }
            val blend = when {
                isSuperResZoomBurst || z >= 4.0f -> 0.52f
                sharp < 0.24f -> 0.44f
                else -> 0.32f
            }
            val upscale = if (isSuperResZoomBurst && sourceLongSide in 640..2399) {
                min(2880, (sourceLongSide * 1.45f).roundToInt())
            } else {
                null
            }
            return SuperResDecision(
                shouldRun = true,
                detailBlendWeight = blend,
                targetUpscaleLongSide = upscale,
                modeLabel = "PortraitSkinSafeSR",
            )
        }

        // Max-zoom / Super-Res Zoom captures: strongest natural texture + true high-res upscale
        if (isSuperResZoomBurst || z >= 4.0f) {
            val blend = if (sharp < 0.28f) 0.84f else 0.72f
            val upscale = if (sourceLongSide in 480..2559) {
                min(3072, max(2400, (sourceLongSide * 1.50f).roundToInt()))
            } else {
                null
            }
            return SuperResDecision(
                shouldRun = true,
                detailBlendWeight = blend,
                targetUpscaleLongSide = upscale,
                modeLabel = "MaxZoomRealEsrgan",
            )
        }

        // Medium zoom (1.6x..3.9x) or noticeably soft/flat textures
        if (z >= 1.6f || sharp < 0.38f || (isAiCam && sharp < 0.50f)) {
            val blend = when {
                sharp < 0.22f -> 0.78f
                z >= 2.5f -> 0.64f
                else -> 0.50f
            }
            val upscale = if (sourceLongSide in 480..1999) {
                min(2560, (sourceLongSide * 1.35f).roundToInt())
            } else {
                null
            }
            return SuperResDecision(
                shouldRun = true,
                detailBlendWeight = blend,
                targetUpscaleLongSide = upscale,
                modeLabel = "AdaptiveTextureSR",
            )
        }

        // Already sharp 1x capture -> leave authentic optical micro-detail intact
        return SuperResDecision(
            shouldRun = false,
            detailBlendWeight = 0f,
            targetUpscaleLongSide = null,
            modeLabel = "SkipAlreadySharp",
        )
    }

    /**
     * Fuses high-frequency luminance/texture detail from a neural SR frame back into the base image
     * with subject/bokeh protection so out-of-focus background blur remains creamy and noise-free,
     * while focused subjects, fabrics, foliage, and zoomed edges gain crisp authentic micro-texture.
     *
     * Operates in-place on `basePixels` (same width/height as `srPixels`).
     */
    fun fuseNeuralTextureResidual(
        basePixels: IntArray,
        srPixels: IntArray,
        width: Int,
        height: Int,
        blendWeight: Float,
        subjectAlphaMask: FloatArray? = null,
        maskWidth: Int = width,
        maskHeight: Int = height,
        protectBokehBackground: Boolean = false,
    ) {
        val total = width * height
        if (total <= 0 || basePixels.size < total || srPixels.size < total) return
        val wGain = blendWeight.coerceIn(0f, 1f)
        if (wGain <= 0.005f) return

        val hasMask = subjectAlphaMask != null && maskWidth > 0 && maskHeight > 0 &&
            subjectAlphaMask.size >= maskWidth * maskHeight

        for (y in 0 until height) {
            val row = y * width
            val my = if (hasMask) {
                ((y.toFloat() / (height - 1).coerceAtLeast(1)) * (maskHeight - 1)).roundToInt().coerceIn(0, maskHeight - 1)
            } else 0
            for (x in 0 until width) {
                val i = row + x
                val maskW = if (hasMask) {
                    val mx = ((x.toFloat() / (width - 1).coerceAtLeast(1)) * (maskWidth - 1)).roundToInt().coerceIn(0, maskWidth - 1)
                    val a = subjectAlphaMask!![my * maskWidth + mx].coerceIn(0f, 1f)
                    if (protectBokehBackground) {
                        // Keep creamy blurred bokeh untouched; sharpen focused subject & crisp mid-edges
                        0.08f + 0.92f * smoothStep(0.18f, 0.78f, a)
                    } else {
                        0.72f + 0.28f * a
                    }
                } else {
                    1.0f
                }

                val effW = (wGain * maskW).coerceIn(0f, 0.92f)
                val bc = basePixels[i]
                val sc = srPixels[i]
                val ba = bc and -0x1000000
                val br = (bc ushr 16) and 0xFF
                val bg = (bc ushr 8) and 0xFF
                val bb = bc and 0xFF

                val sr = (sc ushr 16) and 0xFF
                val sg = (sc ushr 8) and 0xFF
                val sb = sc and 0xFF

                // Pure luma-anchored texture blend preserves exact original white balance & skin hues
                val bL = 0.299f * br + 0.587f * bg + 0.114f * bb
                val sL = 0.299f * sr + 0.587f * sg + 0.114f * sb
                val rawDelta = sL - bL
                // Softly clamp extreme outlier ringing halos while keeping genuine crisp micro-texture
                val clampedDelta = rawDelta.coerceIn(-42f, 42f) * effW

                // Light chroma blend (18% of effW) cleans zoom-crop color mush without shifting hue
                val chromaW = effW * 0.18f
                val nr = ((br + clampedDelta) * (1f - chromaW) + sr * chromaW).roundToInt().coerceIn(0, 255)
                val ng = ((bg + clampedDelta) * (1f - chromaW) + sg * chromaW).roundToInt().coerceIn(0, 255)
                val nb = ((bb + clampedDelta) * (1f - chromaW) + sb * chromaW).roundToInt().coerceIn(0, 255)
                basePixels[i] = ba or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    /**
     * Generates a 1D tent/linear feather weight inside an overlapping tile (`0` at outer edge, `1` inside)
     * so adjacent tiled SR inferences stitch seamlessly with zero grid borders.
     */
    fun tileFeatherWeight(pos: Int, size: Int, overlap: Int, isStartEdge: Boolean, isEndEdge: Boolean): Float {
        if (overlap <= 0) return 1f
        var w = 1f
        if (!isStartEdge && pos < overlap) {
            w = min(w, (pos + 0.5f) / overlap.toFloat())
        }
        if (!isEndEdge && pos >= size - overlap) {
            w = min(w, (size - pos - 0.5f) / overlap.toFloat())
        }
        return w.coerceIn(0.01f, 1f)
    }

    private fun luma(argb: Int): Float =
        0.299f * ((argb ushr 16) and 0xFF) + 0.587f * ((argb ushr 8) and 0xFF) + 0.114f * (argb and 0xFF)

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val denom = (edge1 - edge0).coerceAtLeast(1e-5f)
        val t = ((x - edge0) / denom).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/**
 * 100% offline tiled AI Super-Resolution & Micro-Texture Enhancer powered by Optica's existing
 * ONNX Runtime (`realesr-general-x4v3.onnx`, ~4.87 MB, dynamic `[1,3,H,W]` -> `[1,3,4H,4W]`).
 *
 * Snapdragon 730G safety design:
 *  - Only triggers when `SuperResPolicyEngine` confirms zoom/softness genuinely benefits.
 *  - Runs overlapping feathered tiles so peak RAM stays tiny & seams never appear.
 *  - Blends neural micro-texture residual back onto the base photo preserving natural skin hues
 *    and keeping blurred bokeh backgrounds silky smooth.
 */
class OfflineSuperResEngine(
    private val context: Context?,
) {
    private val lock = Any()

    @Volatile
    private var isClosed = false

    @Volatile
    private var sessionInitialized = false
    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private var inputName: String = "input"

    val isModelAvailable: Boolean
        get() = ensureSession() != null

    /**
     * Adaptively enhances sharpness, resolution, and realistic micro-texture on a captured photo.
     * Always returns a valid bitmap (returns `source` untouched if skipped or if model unavailable).
     */
    fun enhanceCapture(
        source: Bitmap,
        zoomRatio: Float,
        isPortrait: Boolean = false,
        isBokeh: Boolean = false,
        isAiCam: Boolean = false,
        isSuperResZoomBurst: Boolean = false,
        subjectAlphaMask: FloatArray? = null,
        maskWidth: Int = 0,
        maskHeight: Int = 0,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        if (isClosed || source.isRecycled || source.width < 32 || source.height < 32) return source
        if (source.config != Bitmap.Config.ARGB_8888) return source
        if (source.width.toLong() * source.height.toLong() > 28_000_000L) return source

        val srcLong = max(source.width, source.height)
        val sharpness = measureBitmapSharpness(source)
        val decision = SuperResPolicyEngine.decide(
            zoomRatio = zoomRatio,
            sharpnessScore = sharpness,
            sourceLongSide = srcLong,
            isPortrait = isPortrait,
            isBokeh = isBokeh,
            isAiCam = isAiCam,
            isSuperResZoomBurst = isSuperResZoomBurst,
        )
        if (!decision.shouldRun) {
            Log.d(TAG, "SR skipped (${decision.modeLabel}, z=${"%.1f".format(zoomRatio)}x, sharp=${"%.2f".format(sharpness)})")
            return source
        }

        val sessionPair = ensureSession() ?: return source
        onStage("IA HD · Amélioration texture & résolution…")

        return try {
            // Prepare final target resolution (upscaled cleanly for max-zoom / soft low-res crops)
            val targetLong = decision.targetUpscaleLongSide ?: srcLong
            val targetW: Int
            val targetH: Int
            if (targetLong > srcLong) {
                val upScale = targetLong.toFloat() / srcLong.toFloat()
                targetW = (source.width * upScale).roundToInt().coerceAtLeast(1)
                targetH = (source.height * upScale).roundToInt().coerceAtLeast(1)
            } else {
                targetW = source.width
                targetH = source.height
            }

            // Cap SR working input so tiled 4x inference finishes briskly on Snapdragon 730G (~2-5s)
            val srInputMaxSide = if (isSuperResZoomBurst || zoomRatio >= 4.0f) 640 else 512
            val inScale = min(1f, srInputMaxSide.toFloat() / srcLong.toFloat())
            val inW = (source.width * inScale).roundToInt().coerceIn(64, srInputMaxSide)
            val inH = (source.height * inScale).roundToInt().coerceIn(64, srInputMaxSide)

            val srInputBmp = if (inW != source.width || inH != source.height) {
                Bitmap.createScaledBitmap(source, inW, inH, true)
            } else {
                source
            }

            val sr4xBmp = try {
                runTiledSuperRes(sessionPair.first, sessionPair.second, srInputBmp, tileSize = 192, overlap = 16)
            } finally {
                if (srInputBmp !== source && !srInputBmp.isRecycled) srInputBmp.recycle()
            } ?: return source

            // Scale neural 4x result cleanly onto the target resolution (SSAA-like crispness + low noise)
            val srTargetBmp = if (sr4xBmp.width != targetW || sr4xBmp.height != targetH) {
                Bitmap.createScaledBitmap(sr4xBmp, targetW, targetH, true).also {
                    sr4xBmp.recycle()
                }
            } else {
                sr4xBmp
            }

            val baseOut = if (targetW != source.width || targetH != source.height) {
                Bitmap.createScaledBitmap(source, targetW, targetH, true)
            } else {
                source.copy(Bitmap.Config.ARGB_8888, true)
            }

            // Strip-buffered fusion keeps peak memory ultra-low even on 12MP+ photos
            val stripH = 64.coerceAtMost(targetH)
            val baseStrip = IntArray(targetW * stripH)
            val srStrip = IntArray(targetW * stripH)
            val hasFullMask = subjectAlphaMask != null && maskWidth > 0 && maskHeight > 0 &&
                subjectAlphaMask.size >= maskWidth * maskHeight

            var ry = 0
            while (ry < targetH) {
                val rows = min(stripH, targetH - ry)
                baseOut.getPixels(baseStrip, 0, targetW, 0, ry, targetW, rows)
                srTargetBmp.getPixels(srStrip, 0, targetW, 0, ry, targetW, rows)
                // Slice matching mask strip if portrait/bokeh protection is active
                val subMask = if (hasFullMask) {
                    val mY0 = ((ry.toFloat() / (targetH - 1).coerceAtLeast(1)) * (maskHeight - 1)).toInt().coerceIn(0, maskHeight - 1)
                    val mY1 = (((ry + rows - 1).toFloat() / (targetH - 1).coerceAtLeast(1)) * (maskHeight - 1)).roundToInt().coerceIn(mY0, maskHeight - 1)
                    val sliceH = (mY1 - mY0 + 1).coerceAtLeast(1)
                    FloatArray(maskWidth * sliceH) { idx ->
                        subjectAlphaMask!![(mY0 + idx / maskWidth) * maskWidth + (idx % maskWidth)]
                    }
                } else null
                val subMaskH = if (subMask != null) subMask.size / maskWidth else 0

                SuperResPolicyEngine.fuseNeuralTextureResidual(
                    basePixels = baseStrip,
                    srPixels = srStrip,
                    width = targetW,
                    height = rows,
                    blendWeight = decision.detailBlendWeight,
                    subjectAlphaMask = subMask,
                    maskWidth = maskWidth,
                    maskHeight = subMaskH,
                    protectBokehBackground = isBokeh,
                )
                baseOut.setPixels(baseStrip, 0, targetW, 0, ry, targetW, rows)
                ry += rows
            }
            srTargetBmp.recycle()

            Log.i(
                TAG,
                "Applied offline SR (${decision.modeLabel}): ${source.width}x${source.height} -> ${baseOut.width}x${baseOut.height}, z=${"%.1f".format(zoomRatio)}x, sharp=${"%.2f".format(sharpness)}, blend=${"%.2f".format(decision.detailBlendWeight)}",
            )
            baseOut
        } catch (t: Throwable) {
            Log.w(TAG, "Offline SR failed safely: ${t.javaClass.simpleName}: ${t.message}")
            source
        }
    }

    private fun runTiledSuperRes(
        env: OrtEnvironment,
        session: OrtSession,
        input: Bitmap,
        tileSize: Int,
        overlap: Int,
    ): Bitmap? {
        val w = input.width
        val h = input.height
        val outScale = 4
        val outW = w * outScale
        val outH = h * outScale
        val outOverlap = overlap * outScale

        val srcPixels = IntArray(w * h)
        input.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val accR = FloatArray(outW * outH)
        val accG = FloatArray(outW * outH)
        val accB = FloatArray(outW * outH)
        val accW = FloatArray(outW * outH)

        val stride = (tileSize - overlap).coerceAtLeast(32)
        var y0 = 0
        while (y0 < h) {
            val th = min(tileSize, h - y0)
            val isTop = (y0 == 0)
            val isBot = (y0 + th >= h)
            var x0 = 0
            while (x0 < w) {
                val tw = min(tileSize, w - x0)
                val isLeft = (x0 == 0)
                val isRight = (x0 + tw >= w)

                val plane = tw * th
                val nchw = FloatArray(3 * plane)
                for (ty in 0 until th) {
                    val srcRow = (y0 + ty) * w + x0
                    val dstRow = ty * tw
                    for (tx in 0 until tw) {
                        val c = srcPixels[srcRow + tx]
                        nchw[dstRow + tx] = ((c ushr 16) and 0xFF) / 255f
                        nchw[plane + dstRow + tx] = ((c ushr 8) and 0xFF) / 255f
                        nchw[plane * 2 + dstRow + tx] = (c and 0xFF) / 255f
                    }
                }

                val shape = longArrayOf(1L, 3L, th.toLong(), tw.toLong())
                val tileOutW = tw * outScale
                val tileOutH = th * outScale
                val tileOutPlane = tileOutW * tileOutH

                val ok = synchronized(lock) {
                    if (isClosed) return@synchronized false
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(nchw), shape).use { tensor ->
                        session.run(mapOf(inputName to tensor)).use { result ->
                            val outTensor = result[0] as? OnnxTensor ?: return@synchronized false
                            val fb = outTensor.floatBuffer
                            fb.rewind()
                            val outArr = FloatArray(3 * tileOutPlane)
                            fb.get(outArr, 0, min(outArr.size, fb.remaining()))

                            for (oy in 0 until tileOutH) {
                                val wy = SuperResPolicyEngine.tileFeatherWeight(oy, tileOutH, outOverlap, isTop, isBot)
                                val gy = y0 * outScale + oy
                                if (gy >= outH) continue
                                val tRow = oy * tileOutW
                                for (ox in 0 until tileOutW) {
                                    val gx = x0 * outScale + ox
                                    if (gx >= outW) continue
                                    val weight = wy * SuperResPolicyEngine.tileFeatherWeight(ox, tileOutW, outOverlap, isLeft, isRight)
                                    val dstIdx = gy * outW + gx
                                    val ti = tRow + ox
                                    accR[dstIdx] += outArr[ti].coerceIn(0f, 1f) * weight
                                    accG[dstIdx] += outArr[tileOutPlane + ti].coerceIn(0f, 1f) * weight
                                    accB[dstIdx] += outArr[tileOutPlane * 2 + ti].coerceIn(0f, 1f) * weight
                                    accW[dstIdx] += weight
                                }
                            }
                            true
                        }
                    }
                }
                if (!ok) return null

                if (isRight) break
                x0 += stride
            }
            if (isBot) break
            y0 += stride
        }

        val outPixels = IntArray(outW * outH)
        for (i in outPixels.indices) {
            val wt = accW[i].coerceAtLeast(1e-5f)
            val r = ((accR[i] / wt) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g = ((accG[i] / wt) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b = ((accB[i] / wt) * 255f + 0.5f).toInt().coerceIn(0, 255)
            outPixels[i] = -0x1000000 or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private fun measureBitmapSharpness(bitmap: Bitmap): Float {
        return runCatching {
            val maxSide = 160
            val scale = min(1f, maxSide.toFloat() / max(bitmap.width, bitmap.height).coerceAtLeast(1))
            val tw = (bitmap.width * scale).roundToInt().coerceAtLeast(16)
            val th = (bitmap.height * scale).roundToInt().coerceAtLeast(16)
            val thumb = Bitmap.createScaledBitmap(bitmap, tw, th, false)
            val pix = IntArray(tw * th)
            thumb.getPixels(pix, 0, tw, 0, 0, tw, th)
            if (thumb !== bitmap && !thumb.isRecycled) thumb.recycle()
            SuperResPolicyEngine.measureSharpnessScore(pix, tw, th)
        }.getOrDefault(0.4f)
    }

    private fun ensureSession(): Pair<OrtEnvironment, OrtSession>? {
        if (isClosed) return null
        if (sessionInitialized) {
            val e = ortEnv
            val s = ortSession
            return if (e != null && s != null) e to s else null
        }
        synchronized(lock) {
            if (isClosed) return null
            if (sessionInitialized) {
                val e = ortEnv
                val s = ortSession
                return if (e != null && s != null) e to s else null
            }
            sessionInitialized = true
            val ctx = context ?: return null
            return runCatching {
                val bytes = ctx.assets.open(SR_MODEL_ASSET).use { it.readBytes() }
                if (bytes.size < 1_000_000) return@runCatching null
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(bytes, opts)
                inputName = session.inputNames.firstOrNull() ?: "input"
                ortEnv = env
                ortSession = session
                Log.i(TAG, "Loaded offline SR AI: $SR_MODEL_ASSET (${bytes.size / (1024 * 1024)} MB), input=$inputName")
                env to session
            }.onFailure {
                Log.i(TAG, "No offline SR ONNX asset found yet; keeping native/Kotlin sharpening.")
            }.getOrNull()
        }
    }

    fun close() {
        isClosed = true
        synchronized(lock) {
            runCatching { ortSession?.close() }
            ortSession = null
            ortEnv = null
        }
    }

    companion object {
        private const val TAG = "OpticaSuperResAI"
        const val SR_MODEL_ASSET = "realesr-general-x4v3.onnx"
    }
}

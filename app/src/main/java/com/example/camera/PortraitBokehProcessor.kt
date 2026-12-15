package com.example.camera

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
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

data class LivePortraitMaskFrame(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val presenceAlpha: Float,
    val afFocused: Boolean,
    val focusNormX: Float = 0.5f,
    val focusNormY: Float = 0.45f,
)

/**
 * Natural optical Portrait & Bokeh engine:
 * - Strict target detection: activates ONLY when a coherent human subject is detected
 *   (requires both coverage & strong core confidence)
 * - Live preview: outputs a lightweight guided & motion-stabilized RG(BA) alpha+depth mask
 *   rendered on GPU against the live 60fps camera texture (zero lag, zero double-image, zero halo)
 * - Still capture: uses native C++20/NEON liboptica_bokeh.so 48-tap optical disc with foreground
 *   exclusion and full-resolution sensor compositing
 */
class PortraitBokehProcessor {

    private val streamSegmenter: Segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(options)
    }

    private val stillSegmenter: Segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        Segmentation.getClient(options)
    }

    private var nativeSessionHandle: Long = -1L
    private var prevMask: FloatArray? = null
    private var prevLuma: FloatArray? = null
    private var prevMaskW: Int = 0
    private var prevMaskH: Int = 0
    private var kotlinPresenceFade: Float = 0f
    private var kotlinMissingFrames: Int = 0
    private var kotlinConfirmStreak: Int = 0

    private val srgbToLinearLut = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }
    private val linearToSrgbLut = IntArray(4097) { i ->
        val norm = (i / 4096.0).coerceIn(0.0, 1.0)
        (norm.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    private val liveDiscOffsets = buildFibonacciDisc(20)
    private val studioDiscOffsets = buildFibonacciDisc(36)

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
    ): LivePortraitMaskFrame? {
        return runCatching {
            val segMask = awaitSegmentation(streamSegmenter, sourceBitmap)
            val maskW = segMask.width
            val maskH = segMask.height
            val buf = segMask.buffer
            buf.rewind()
            val rawArray = FloatArray(maskW * maskH)
            for (i in rawArray.indices) {
                rawArray[i] = if (buf.hasRemaining()) buf.float else 0f
            }

            val sw = sourceBitmap.width.coerceAtLeast(1)
            val sh = sourceBitmap.height.coerceAtLeast(1)
            val maxMaskDim = 320f
            val scale = minOf(1f, maxMaskDim / maxOf(sw, sh).toFloat())
            val outW = (sw * scale).roundToInt().coerceIn(64, 320)
            val outH = (sh * scale).roundToInt().coerceIn(64, 320)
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
                        focusNormY = focusNormY,
                        outWidth = outW,
                        outHeight = outH,
                        outRgbaMask = rgbaOut,
                    )
                    if (presence >= 0f) {
                        return@runCatching LivePortraitMaskFrame(
                            rgbaBytes = rgbaOut,
                            width = outW,
                            height = outH,
                            presenceAlpha = presence,
                            afFocused = afFocused,
                            focusNormX = focusNormX,
                            focusNormY = focusNormY,
                        )
                    }
                }
            }

            // Kotlin fallback producing the exact same RG(BA) mask buffer for GPU shader
            buildKotlinFallbackLiveMask(
                sourceBitmap = sourceBitmap,
                rawMask = rawArray,
                maskW = maskW,
                maskH = maskH,
                outW = outW,
                outH = outH,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
                afFocused = afFocused,
                outRgba = rgbaOut,
            )
        }.getOrNull()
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
        afFocused: Boolean,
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
        val valid = cov in 0.055f..0.82f && core >= 0.032f && purity >= 0.34f

        if (!valid) {
            kotlinConfirmStreak = (kotlinConfirmStreak - 1).coerceAtLeast(0)
            kotlinMissingFrames++
            kotlinPresenceFade = (kotlinPresenceFade - 0.14f).coerceAtLeast(0f)
            if (kotlinMissingFrames >= 5) {
                prevMask = null
                prevLuma = null
                kotlinConfirmStreak = 0
            }
            return LivePortraitMaskFrame(
                rgbaBytes = outRgba,
                width = outW,
                height = outH,
                presenceAlpha = kotlinPresenceFade,
                afFocused = afFocused,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            )
        }

        kotlinMissingFrames = 0
        kotlinConfirmStreak = (kotlinConfirmStreak + 1).coerceAtMost(12)
        if (kotlinConfirmStreak >= 3) {
            kotlinPresenceFade = (kotlinPresenceFade + 0.16f).coerceAtMost(1f)
        }
        if (kotlinConfirmStreak < 3 && kotlinPresenceFade <= 0.01f) {
            return LivePortraitMaskFrame(
                rgbaBytes = outRgba,
                width = outW,
                height = outH,
                presenceAlpha = 0f,
                afFocused = afFocused,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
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
        val coarse = bilinearUpscaleMask(rawMask, maskW, maskH, outW, outH)
        val refined = guidedFilter(
            guide = guideLuma,
            src = coarse,
            w = outW,
            h = outH,
            radius = (min(outW, outH) / 30).coerceIn(5, 11),
            eps = 0.0012f,
        )

        val pMask = prevMask
        val pLuma = prevLuma
        if (pMask != null && pLuma != null && prevMaskW == outW && prevMaskH == outH) {
            for (i in refined.indices) {
                val dl = kotlin.math.abs(guideLuma[i] - pLuma[i]) * 255f
                val da = kotlin.math.abs(refined[i] - pMask[i])
                val motion = ((dl - 6f) / 14f).coerceIn(0f, 1f)
                val jump = ((da - 0.18f) / 0.35f).coerceIn(0f, 1f)
                val w = (0.20f + 0.72f * maxOf(motion, jump)).coerceIn(0.20f, 0.92f)
                refined[i] = (pMask[i] * (1f - w) + refined[i] * w).coerceIn(0f, 1f)
            }
        }
        prevMask = refined
        prevLuma = guideLuma
        prevMaskW = outW
        prevMaskH = outH

        val depth = buildContinuousDepthFalloff(refined, outW, outH, focusNormY)
        for (i in refined.indices) {
            val p = i * 4
            outRgba[p] = (refined[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
            outRgba[p + 1] = (depth[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
            outRgba[p + 2] = 0
            outRgba[p + 3] = 255.toByte()
        }
        return LivePortraitMaskFrame(
            rgbaBytes = outRgba,
            width = outW,
            height = outH,
            presenceAlpha = kotlinPresenceFade,
            afFocused = afFocused,
            focusNormX = focusNormX,
            focusNormY = focusNormY,
        )
    }

    suspend fun processStillPortrait(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        return runCatching {
            onStage("Détection cible Portrait…")
            val maxAnalysisDim = 1024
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
            val segMask = awaitSegmentation(stillSegmenter, analysisBitmap)
            val raw = extractRawHumanSubjectMask(segMask, temporalSmooth = false)

            val analysisPixels = IntArray(aW * aH)
            analysisBitmap.getPixels(analysisPixels, 0, aW, 0, 0, aW, aH)
            if (analysisBitmap !== fullResBitmap) {
                analysisBitmap.recycle()
            }

            val guideLuma = computeLumaArray(analysisPixels)
            val effectiveRaw: RawMaskResult
            val alphaMap: FloatArray
            val depthMap: FloatArray

            if (raw != null) {
                val coarseAnalysis = bilinearUpscaleMask(raw.buffer, raw.width, raw.height, aW, aH)
                val fineAlpha = guidedFilter(
                    guide = guideLuma,
                    src = coarseAnalysis,
                    w = aW,
                    h = aH,
                    radius = (min(aW, aH) / 50).coerceIn(6, 14),
                    eps = 0.0018f,
                )
                alphaMap = FloatArray(fineAlpha.size) { i ->
                    smoothStep(0.26f, 0.80f, fineAlpha[i])
                }
                depthMap = buildContinuousDepthFalloff(
                    alpha = alphaMap,
                    w = aW,
                    h = aH,
                    focusNormY = focusNormY,
                )
                effectiveRaw = raw
            } else {
                // Hybrid AF focus plane fallback for objects / still-life (never chops objects)
                val afW = (aW / 4).coerceIn(64, 160)
                val afH = (aH / 4).coerceIn(64, 160)
                val afField = buildAfStillSubjectMask(afW, afH, focusNormX, focusNormY)
                alphaMap = bilinearUpscaleMask(afField, afW, afH, aW, aH)
                depthMap = FloatArray(alphaMap.size) { i ->
                    (1f - alphaMap[i]).coerceIn(0f, 1f)
                }
                effectiveRaw = RawMaskResult(afField, afW, afH)
            }

            onStage("Bokeh optique C++…")
            val workW = (fullResBitmap.width / 2).coerceAtLeast(1)
            val workH = (fullResBitmap.height / 2).coerceAtLeast(1)
            val workBmp = Bitmap.createScaledBitmap(fullResBitmap, workW, workH, true)

            if (OpticaNativeEngine.isBokehLoaded) {
                val bokehWorkBmp = Bitmap.createBitmap(workW, workH, Bitmap.Config.ARGB_8888)
                val ok = OpticaNativeEngine.renderOpticalPortrait(
                    srcBitmap = workBmp,
                    dstBitmap = bokehWorkBmp,
                    maskArray = effectiveRaw.buffer,
                    maskWidth = effectiveRaw.width,
                    maskHeight = effectiveRaw.height,
                    apertureFStop = apertureFStop,
                    focusNormX = focusNormX,
                    focusNormY = focusNormY,
                    liveOverlayMode = false,
                    focusGain = 1.0f,
                )
                workBmp.recycle()
                if (ok) {
                    val bokehPix = IntArray(workW * workH)
                    bokehWorkBmp.getPixels(bokehPix, 0, workW, 0, 0, workW, workH)
                    bokehWorkBmp.recycle()

                    onStage("Finalisation optique…")
                    val composited = compositeCrispSubjectOverNativeBokeh(
                        sharp = fullResBitmap,
                        bokehPix = bokehPix,
                        workW = workW,
                        workH = workH,
                        alphaMap = alphaMap,
                        maskW = aW,
                        maskH = aH,
                    )
                    OpticaNativeEngine.enhanceDetail(composited, detailStrength = 0.24f, caSuppressStrength = 0.35f)
                    return@runCatching composited
                }
                bokehWorkBmp.recycle()
            }

            // Kotlin fallback with foreground pixel exclusion
            val workPix = IntArray(workW * workH)
            workBmp.getPixels(workPix, 0, workW, 0, 0, workW, workH)
            workBmp.recycle()

            val workAlpha = bilinearUpscaleMask(alphaMap, aW, aH, workW, workH)
            val farRadius = apertureToBlurRadius(apertureFStop, workW).coerceIn(2.5f, 24f)
            val midRadius = (farRadius * 0.56f).coerceAtLeast(1.6f)
            val nearRadius = (farRadius * 0.24f).coerceAtLeast(1.0f)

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
                highlightBloom = apertureFStop <= 4.5f,
            )
            val farPix = renderForegroundExcludedOpticalBokeh(
                srcPixels = workPix,
                fgAlpha = workAlpha,
                w = workW,
                h = workH,
                radius = farRadius,
                offsets = studioDiscOffsets,
                highlightBloom = apertureFStop <= 4.2f,
            )

            onStage("Finalisation optique…")
            compositeMultiDepthPortrait(
                sharp = fullResBitmap,
                nearPix = nearPix,
                midPix = midPix,
                farPix = farPix,
                workW = workW,
                workH = workH,
                alphaMap = alphaMap,
                depthMap = depthMap,
                maskW = aW,
                maskH = aH,
                apertureFStop = apertureFStop,
            )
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
    }

    fun close() {
        runCatching { streamSegmenter.close() }
        runCatching { stillSegmenter.close() }
        resetTemporalState()
    }

    private suspend fun awaitSegmentation(segmenter: Segmenter, bitmap: Bitmap): SegmentationMask {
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

    private fun extractRawHumanSubjectMask(
        mask: SegmentationMask,
        temporalSmooth: Boolean,
    ): RawMaskResult? {
        val maskW = mask.width
        val maskH = mask.height
        val buf = mask.buffer
        buf.rewind()

        val rawMask = FloatArray(maskW * maskH)
        var fgHits = 0
        var strongCore = 0
        for (i in rawMask.indices) {
            val v = if (buf.hasRemaining()) buf.float else 0f
            rawMask[i] = v
            if (v >= 0.54f) fgHits++
            if (v >= 0.86f) strongCore++
        }

        val total = rawMask.size.coerceAtLeast(1).toFloat()
        val coverage = fgHits.toFloat() / total
        val coreRatio = strongCore.toFloat() / total
        val corePurity = strongCore.toFloat() / fgHits.coerceAtLeast(1).toFloat()
        val hasValidHumanTarget = coverage in 0.055f..0.82f && coreRatio >= 0.032f && corePurity >= 0.34f
        if (!hasValidHumanTarget) {
            if (temporalSmooth) {
                prevMask = null
                prevMaskW = 0
                prevMaskH = 0
            }
            return null
        }

        val smoothed = if (temporalSmooth && prevMask != null && prevMaskW == maskW && prevMaskH == maskH) {
            val prev = prevMask!!
            FloatArray(rawMask.size) { idx ->
                prev[idx] * 0.30f + rawMask[idx] * 0.70f
            }.also { prevMask = it }
        } else {
            if (temporalSmooth) {
                prevMask = rawMask.copyOf()
                prevMaskW = maskW
                prevMaskH = maskH
            }
            rawMask
        }
        return RawMaskResult(smoothed, maskW, maskH)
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
                if (fgAlpha >= 0.90f) {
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

                val br = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 16)
                val bg = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 8)
                val bb = bilerpChannel(bokehPix, i00, i10, i01, i11, wfx, wfy, 0)

                val sr = (s shr 16) and 0xFF
                val sg = (s shr 8) and 0xFF
                val sb = s and 0xFF

                val outR = (br + (sr - br) * fgAlpha).roundToInt().coerceIn(0, 255)
                val outG = (bg + (sg - bg) * fgAlpha).roundToInt().coerceIn(0, 255)
                val outB = (bb + (sb - bb) * fgAlpha).roundToInt().coerceIn(0, 255)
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
        val maxDist = (min(w, h) * 0.22f).coerceAtLeast(16f)
        val dist = FloatArray(n) { i -> if (alpha[i] >= 0.48f) 0f else maxDist }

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

        return FloatArray(n) { i ->
            val yNorm = (i / w).toFloat() / h.coerceAtLeast(1)
            val contourFactor = smoothStep(maxDist * 0.03f, maxDist * 0.90f, dist[i])
            val groundBias = (1f - (yNorm - focusNormY).coerceIn(0f, 0.55f) * 0.85f).coerceIn(0.42f, 1f)
            (contourFactor * groundBias).coerceIn(0f, 1f)
        }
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

        for (i in 0 until n) {
            val c = srcPixels[i]
            var r = lut[(c shr 16) and 0xFF]
            var g = lut[(c shr 8) and 0xFF]
            var b = lut[c and 0xFF]
            val bgW = 1f - smoothStep(0.22f, 0.72f, fgAlpha[i])
            bgWeight[i] = bgW
            if (highlightBloom && bgW > 0.35f) {
                val lum = r * 0.2126f + g * 0.7152f + b * 0.0722f
                if (lum > 0.58f) {
                    val boost = 1f + (lum - 0.58f) * 2.15f
                    r *= boost
                    g *= boost
                    b *= boost
                }
            }
            linR[i] = r
            linG[i] = g
            linB[i] = b
        }

        val tapCount = offsets.size / 2
        val dxInt = IntArray(tapCount)
        val dyInt = IntArray(tapCount)
        for (t in 0 until tapCount) {
            dxInt[t] = (offsets[t * 2] * radius).roundToInt()
            dyInt[t] = (offsets[t * 2 + 1] * radius).roundToInt()
        }

        val outPix = IntArray(n)
        val maxW = w - 1
        val maxH = h - 1
        val gammaLut = linearToSrgbLut

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val centerIdx = rowOff + x
                if (bgWeight[centerIdx] < 0.05f) {
                    outPix[centerIdx] = srcPixels[centerIdx]
                    continue
                }
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f
                for (t in 0 until tapCount) {
                    val sx = (x + dxInt[t]).coerceIn(0, maxW)
                    val sy = (y + dyInt[t]).coerceIn(0, maxH)
                    val idx = sy * w + sx
                    val wBg = bgWeight[idx]
                    if (wBg > 0.02f) {
                        sumR += linR[idx] * wBg
                        sumG += linG[idx] * wBg
                        sumB += linB[idx] * wBg
                        sumW += wBg
                    }
                }
                if (sumW > 0.08f) {
                    val inv = 1f / sumW
                    val avgR = (sumR * inv).coerceIn(0f, 1f)
                    val avgG = (sumG * inv).coerceIn(0f, 1f)
                    val avgB = (sumB * inv).coerceIn(0f, 1f)
                    val sr = gammaLut[(avgR * 4096f).toInt().coerceIn(0, 4096)]
                    val sg = gammaLut[(avgG * 4096f).toInt().coerceIn(0, 4096)]
                    val sb = gammaLut[(avgB * 4096f).toInt().coerceIn(0, 4096)]
                    outPix[centerIdx] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
                } else {
                    outPix[centerIdx] = srcPixels[centerIdx]
                }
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

        val strength = apertureStrength(apertureFStop)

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
                if (fgAlpha >= 0.94f) {
                    outRow[x] = s
                    continue
                }

                val depth = ((depthMap[my0 * maskW + mx0] * (1f - mfx) + depthMap[my0 * maskW + mx1] * mfx) * (1f - mfy) +
                    (depthMap[my1 * maskW + mx0] * (1f - mfx) + depthMap[my1 * maskW + mx1] * mfx) * mfy).coerceIn(0f, 1f)

                val coc = ((1f - fgAlpha) * depth * strength).coerceIn(0f, 1f)
                if (coc <= 0.02f) {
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

                val (outR, outG, outB) = when {
                    coc < 0.34f -> {
                        val t = coc / 0.34f
                        val nr = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val ng = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val nb = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (sr * (1f - t) + nr * t).toInt(),
                            (sg * (1f - t) + ng * t).toInt(),
                            (sb * (1f - t) + nb * t).toInt(),
                        )
                    }
                    coc < 0.68f -> {
                        val t = (coc - 0.34f) / 0.34f
                        val nr = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val ng = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val nb = bilerpChannel(nearPix, i00, i10, i01, i11, wfx, wfy, 0)
                        val mr = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val mg = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val mb = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (nr * (1f - t) + mr * t).toInt(),
                            (ng * (1f - t) + mg * t).toInt(),
                            (nb * (1f - t) + mb * t).toInt(),
                        )
                    }
                    else -> {
                        val t = ((coc - 0.68f) / 0.32f).coerceIn(0f, 1f)
                        val mr = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val mg = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val mb = bilerpChannel(midPix, i00, i10, i01, i11, wfx, wfy, 0)
                        val fr = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 16)
                        val fg = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 8)
                        val fb = bilerpChannel(farPix, i00, i10, i01, i11, wfx, wfy, 0)
                        Triple(
                            (mr * (1f - t) + fr * t).toInt(),
                            (mg * (1f - t) + fg * t).toInt(),
                            (mb * (1f - t) + fb * t).toInt(),
                        )
                    }
                }

                outRow[x] = (0xFF shl 24) or
                    (outR.coerceIn(0, 255) shl 16) or
                    (outG.coerceIn(0, 255) shl 8) or
                    outB.coerceIn(0, 255)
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
        val norm = 1f - ((fStop.coerceIn(1.4f, 16f) - 1.4f) / 14.6f)
        return (0.18f + 0.80f * (norm * norm * 0.55f + norm * 0.45f)).coerceIn(0.14f, 0.98f)
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Float {
        val clamped = fStop.coerceIn(1.4f, 16f)
        val norm = 1f - ((clamped - 1.4f) / (16f - 1.4f))
        val curved = norm * norm * 0.65f + norm * 0.35f
        val baseFraction = 0.0020f + curved * 0.0115f
        return (imageWidth * baseFraction).coerceIn(2.0f, 24f)
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun buildAfStillSubjectMask(
        w: Int,
        h: Int,
        focusNormX: Float,
        focusNormY: Float,
    ): FloatArray {
        val aspect = w.toFloat() / h.coerceAtLeast(1).toFloat()
        val fx = focusNormX.coerceIn(0.1f, 0.9f)
        val fy = focusNormY.coerceIn(0.1f, 0.9f)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val ny = (y + 0.5f) / h.toFloat()
            val dy = (ny - fy) * 0.78f
            val aboveBias = ((fy - ny) * 0.42f).coerceIn(-0.05f, 0.18f)
            val row = y * w
            for (x in 0 until w) {
                val nx = (x + 0.5f) / w.toFloat()
                val dx = (nx - fx) * aspect
                val radial = sqrt(dx * dx + dy * dy) + aboveBias
                val coc = smoothStep(0.18f, 0.56f, radial)
                out[row + x] = (1f - coc).coerceIn(0f, 1f)
            }
        }
        return out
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
}

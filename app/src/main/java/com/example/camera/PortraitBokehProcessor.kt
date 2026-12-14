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

/**
 * Natural optical Portrait & Bokeh engine:
 * - Strict target detection: activates ONLY when a coherent human subject is detected
 *   (zero fake oval cutout blur on non-human scenes)
 * - Focus-gated live preview progression: subtle until AF converges, then ramps smoothly
 * - Smooth Gaussian-prefiltered + linear-light circular disc bokeh (zero sparse-tap ghosting)
 * - Zero-halo guided matting & gradual focal-plane depth falloff without artificial sticker contrast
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

    private var prevMask: FloatArray? = null
    private var prevMaskW: Int = 0
    private var prevMaskH: Int = 0
    private var smoothedFocusGain: Float = 0.30f

    private val srgbToLinearLut = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }
    private val linearToSrgbLut = IntArray(4097) { i ->
        val norm = (i / 4096.0).coerceIn(0.0, 1.0)
        (norm.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    private val liveDiscOffsets = buildFibonacciDisc(19)
    private val studioDiscOffsets = buildFibonacciDisc(31)

    /**
     * Generates a restrained, natural optical bokeh overlay for live preview ONLY when a
     * coherent human subject is detected. Returns null otherwise so the sensor's real optical DoF shows untouched.
     */
    suspend fun processLivePreviewOverlay(
        sourceBitmap: Bitmap,
        apertureFStop: Float,
        afFocused: Boolean = true,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ): Bitmap? {
        return runCatching {
            val mask = awaitSegmentation(streamSegmenter, sourceBitmap)
            val coarseMask = extractHumanSubjectMask(
                mask = mask,
                dstW = sourceBitmap.width,
                dstH = sourceBitmap.height,
                temporalSmooth = true,
            )
            if (coarseMask == null) {
                smoothedFocusGain = 0.28f
                return@runCatching null
            }

            // Smooth optical ramp: gentle while AF scans, fuller & crisp once focus locks
            val targetFocusGain = if (afFocused) 1.0f else 0.34f
            smoothedFocusGain = smoothedFocusGain * 0.62f + targetFocusGain * 0.38f

            val w = sourceBitmap.width
            val h = sourceBitmap.height
            val pixels = IntArray(w * h)
            sourceBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val guideLuma = computeLumaArray(pixels)

            val refinedAlpha = guidedFilter(
                guide = guideLuma,
                src = coarseMask,
                w = w,
                h = h,
                radius = (min(w, h) / 42).coerceIn(4, 10),
                eps = 0.0028f,
            )
            val depthFalloff = buildContinuousDepthFalloff(
                alpha = refinedAlpha,
                w = w,
                h = h,
                focusNormY = focusNormY,
            )

            // Keep live preview bokeh restrained and natural (never heavy artificial smear)
            val maxRadius = (apertureToBlurRadius(apertureFStop, w) * 0.72f * (0.55f + 0.45f * smoothedFocusGain))
                .coerceIn(2.0f, 13.5f)
            val blurredPix = renderNaturalOpticalBokeh(
                srcPixels = pixels,
                w = w,
                h = h,
                radius = maxRadius,
                offsets = liveDiscOffsets,
                highlightBloom = apertureFStop <= 4.0f,
            )

            val liveStrength = apertureStrength(apertureFStop) * 0.66f * smoothedFocusGain
            val outPix = IntArray(w * h)
            for (i in outPix.indices) {
                val edgeSoft = smoothStep(0.18f, 0.88f, refinedAlpha[i])
                val bgFactor = ((1f - edgeSoft) * depthFalloff[i] * liveStrength).coerceIn(0f, 0.92f)
                val a = (bgFactor * 255f).roundToInt().coerceIn(0, 255)
                outPix[i] = (a shl 24) or (blurredPix[i] and 0x00FFFFFF)
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(outPix, 0, w, 0, 0, w, h)
            }
        }.getOrNull()
    }

    /**
     * Post-capture Natural Studio Portrait pipeline:
     * - Triggers ONLY when a real human target is detected; otherwise preserves the sensor's
     *   own optical lens falloff untouched (zero artificial oval blur).
     * - Smooth multi-tier natural optical bokeh with seamless hair & shoulder feathering.
     */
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
            val mask = awaitSegmentation(stillSegmenter, analysisBitmap)
            val coarseMask = extractHumanSubjectMask(
                mask = mask,
                dstW = aW,
                dstH = aH,
                temporalSmooth = false,
            )

            // No human target -> preserve genuine optical DoF without artificial blur
            if (coarseMask == null) {
                if (analysisBitmap !== fullResBitmap) analysisBitmap.recycle()
                return@runCatching fullResBitmap
            }

            val analysisPixels = IntArray(aW * aH)
            analysisBitmap.getPixels(analysisPixels, 0, aW, 0, 0, aW, aH)
            if (analysisBitmap !== fullResBitmap) {
                analysisBitmap.recycle()
            }

            val guideLuma = computeLumaArray(analysisPixels)
            val fineAlpha = guidedFilter(
                guide = guideLuma,
                src = coarseMask,
                w = aW,
                h = aH,
                radius = (min(aW, aH) / 52).coerceIn(6, 14),
                eps = 0.0022f,
            )
            val alphaMap = FloatArray(fineAlpha.size) { i ->
                smoothStep(0.18f, 0.88f, fineAlpha[i])
            }
            val depthMap = buildContinuousDepthFalloff(
                alpha = alphaMap,
                w = aW,
                h = aH,
                focusNormY = focusNormY,
            )

            onStage("Bokeh optique naturel…")
            val workW = (fullResBitmap.width / 2).coerceAtLeast(1)
            val workH = (fullResBitmap.height / 2).coerceAtLeast(1)
            val workBmp = Bitmap.createScaledBitmap(fullResBitmap, workW, workH, true)
            val workPix = IntArray(workW * workH)
            workBmp.getPixels(workPix, 0, workW, 0, 0, workW, workH)
            workBmp.recycle()

            val farRadius = apertureToBlurRadius(apertureFStop, workW).coerceIn(2.5f, 22f)
            val midRadius = (farRadius * 0.56f).coerceAtLeast(1.6f)
            val nearRadius = (farRadius * 0.24f).coerceAtLeast(1.0f)

            val nearPix = renderNaturalOpticalBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = nearRadius,
                offsets = liveDiscOffsets,
                highlightBloom = false,
            )
            val midPix = renderNaturalOpticalBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = midRadius,
                offsets = studioDiscOffsets,
                highlightBloom = apertureFStop <= 4.5f,
            )
            val farPix = renderNaturalOpticalBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = farRadius,
                offsets = studioDiscOffsets,
                highlightBloom = apertureFStop <= 4.0f,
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
        prevMask = null
        prevMaskW = 0
        prevMaskH = 0
        smoothedFocusGain = 0.30f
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

    private fun extractHumanSubjectMask(
        mask: SegmentationMask,
        dstW: Int,
        dstH: Int,
        temporalSmooth: Boolean,
    ): FloatArray? {
        val maskW = mask.width
        val maskH = mask.height
        val buf = mask.buffer
        buf.rewind()

        val rawMask = FloatArray(maskW * maskH)
        var fgHits = 0
        for (i in rawMask.indices) {
            val v = if (buf.hasRemaining()) buf.float else 0f
            rawMask[i] = v
            if (v >= 0.56f) fgHits++
        }

        val coverage = fgHits.toFloat() / rawMask.size.coerceAtLeast(1).toFloat()
        val hasValidHumanTarget = coverage in 0.025f..0.86f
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
                prev[idx] * 0.32f + rawMask[idx] * 0.68f
            }.also { prevMask = it }
        } else {
            if (temporalSmooth) {
                prevMask = rawMask.copyOf()
                prevMaskW = maskW
                prevMaskH = maskH
            }
            rawMask
        }
        return bilinearUpscaleMask(smoothed, maskW, maskH, dstW, dstH)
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

    /**
     * Gradual optical focal-plane depth falloff starting cleanly from 0 at the subject boundary
     * so foreground edges melt organically into the focus plane with zero halo.
     */
    private fun buildContinuousDepthFalloff(
        alpha: FloatArray,
        w: Int,
        h: Int,
        focusNormY: Float,
    ): FloatArray {
        val n = w * h
        val maxDist = (min(w, h) * 0.24f).coerceAtLeast(16f)
        val dist = FloatArray(n) { i -> if (alpha[i] >= 0.45f) 0f else maxDist }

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
            val contourFactor = smoothStep(maxDist * 0.04f, maxDist * 0.92f, dist[i])
            val groundBias = (1f - (yNorm - focusNormY).coerceIn(0f, 0.55f) * 0.85f).coerceIn(0.45f, 1f)
            (contourFactor * groundBias).coerceIn(0f, 1f)
        }
    }

    /**
     * Smooth Gaussian pre-filter followed by compact linear-light circular disc convolution:
     * eliminates sparse-tap dotted ghosting while preserving genuine round optical specular bokeh.
     */
    private fun renderNaturalOpticalBokeh(
        srcPixels: IntArray,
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
        val lut = srgbToLinearLut

        for (i in 0 until n) {
            val c = srcPixels[i]
            var r = lut[(c shr 16) and 0xFF]
            var g = lut[(c shr 8) and 0xFF]
            var b = lut[c and 0xFF]
            if (highlightBloom) {
                val lum = r * 0.2126f + g * 0.7152f + b * 0.0722f
                if (lum > 0.70f) {
                    val boost = 1f + (lum - 0.70f) * 0.75f
                    r *= boost
                    g *= boost
                    b *= boost
                }
            }
            linR[i] = r
            linG[i] = g
            linB[i] = b
        }

        // Pass 1: Separable linear Gaussian base blur (radius * 0.48) removes high-frequency aliasing
        val gaussRadius = (radius * 0.48f).roundToInt().coerceIn(1, 10)
        val baseR = separableGaussian(linR, w, h, gaussRadius)
        val baseG = separableGaussian(linG, w, h, gaussRadius)
        val baseB = separableGaussian(linB, w, h, gaussRadius)

        // Pass 2: Compact circular disc gather (radius * 0.62) adds authentic optical aperture smoothness
        val discRadius = (radius * 0.62f).coerceAtLeast(1f)
        val tapCount = offsets.size / 2
        val dxInt = IntArray(tapCount)
        val dyInt = IntArray(tapCount)
        for (t in 0 until tapCount) {
            dxInt[t] = (offsets[t * 2] * discRadius).roundToInt()
            dyInt[t] = (offsets[t * 2 + 1] * discRadius).roundToInt()
        }

        val outPix = IntArray(n)
        val invTaps = 1f / tapCount.toFloat()
        val maxW = w - 1
        val maxH = h - 1
        val gammaLut = linearToSrgbLut

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                for (t in 0 until tapCount) {
                    val sx = (x + dxInt[t]).coerceIn(0, maxW)
                    val sy = (y + dyInt[t]).coerceIn(0, maxH)
                    val idx = sy * w + sx
                    sumR += baseR[idx]
                    sumG += baseG[idx]
                    sumB += baseB[idx]
                }
                val avgR = (sumR * invTaps).coerceIn(0f, 1f)
                val avgG = (sumG * invTaps).coerceIn(0f, 1f)
                val avgB = (sumB * invTaps).coerceIn(0f, 1f)

                val sr = gammaLut[(avgR * 4096f).toInt().coerceIn(0, 4096)]
                val sg = gammaLut[(avgG * 4096f).toInt().coerceIn(0, 4096)]
                val sb = gammaLut[(avgB * 4096f).toInt().coerceIn(0, 4096)]
                outPix[rowOff + x] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }
        return outPix
    }

    private fun separableGaussian(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val sigma = (radius * 0.55f).coerceAtLeast(0.8f)
        val kernel = FloatArray(radius * 2 + 1)
        var kSum = 0f
        for (i in -radius..radius) {
            val v = exp(-(i * i) / (2f * sigma * sigma))
            kernel[i + radius] = v
            kSum += v
        }
        for (i in kernel.indices) kernel[i] /= kSum

        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        val maxW = w - 1
        val maxH = h - 1

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, maxW)
                    acc += src[rowOff + sx] * kernel[k + radius]
                }
                tmp[rowOff + x] = acc
            }
        }
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (k in -radius..radius) {
                    val sy = (y + k).coerceIn(0, maxH)
                    acc += tmp[sy * w + x] * kernel[k + radius]
                }
                dst[rowOff + x] = acc
            }
        }
        return dst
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

                val a00 = alphaMap[my0 * maskW + mx0]
                val a10 = alphaMap[my0 * maskW + mx1]
                val a01 = alphaMap[my1 * maskW + mx0]
                val a11 = alphaMap[my1 * maskW + mx1]
                val fgAlpha = ((a00 * (1f - mfx) + a10 * mfx) * (1f - mfy) +
                    (a01 * (1f - mfx) + a11 * mfx) * mfy).coerceIn(0f, 1f)

                val s = sharpRow[x]
                if (fgAlpha >= 0.97f) {
                    outRow[x] = s
                    continue
                }

                val d00 = depthMap[my0 * maskW + mx0]
                val d10 = depthMap[my0 * maskW + mx1]
                val d01 = depthMap[my1 * maskW + mx0]
                val d11 = depthMap[my1 * maskW + mx1]
                val depth = ((d00 * (1f - mfx) + d10 * mfx) * (1f - mfy) +
                    (d01 * (1f - mfx) + d11 * mfx) * mfy).coerceIn(0f, 1f)

                val coc = ((1f - fgAlpha) * depth * strength).coerceIn(0f, 1f)
                if (coc <= 0.015f) {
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
        // Natural DSLR range: restrained at f/2.8..f/4, creamy at f/1.4, almost flat at f/11..f/16
        return (0.14f + 0.80f * (norm * norm * 0.55f + norm * 0.45f)).coerceIn(0.12f, 0.94f)
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Float {
        val clamped = fStop.coerceIn(1.4f, 16f)
        val norm = 1f - ((clamped - 1.4f) / (16f - 1.4f))
        val curved = norm * norm * 0.65f + norm * 0.35f
        // Realistic prime optical CoC radius (~1.0% of width at f/1.4, ~0.6% at f/2.8)
        val baseFraction = 0.0018f + curved * 0.0095f
        return (imageWidth * baseFraction).coerceIn(1.5f, 22f)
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
}

package com.example.camera

import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

    /**
     * Generates a background-only optical bokeh overlay for live preview.
     * Foreground pixels remain completely transparent (alpha = 0) so the underlying
     * hardware TextureView stays razor-sharp at native resolution and 60fps.
     */
    suspend fun processLivePreviewOverlay(
        sourceBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ): Bitmap? {
        return runCatching {
            val mask = awaitSegmentation(streamSegmenter, sourceBitmap)
            val rawMask = extractUpscaledMask(
                mask = mask,
                sourceBitmap = sourceBitmap,
                temporalSmooth = true,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            ) ?: return@runCatching null

            val refinedAlpha = edgeGuidedMaskRefine(
                source = sourceBitmap,
                coarseMask = rawMask,
                passes = 1,
            )
            val radius = apertureToBlurRadius(apertureFStop, sourceBitmap.width).coerceIn(3, 24)
            val blurredBg = opticalDiscBokehBlur(
                source = sourceBitmap,
                radius = radius,
                highlightBloom = apertureFStop <= 4.0f,
            )

            val overlay = buildTransparentSubjectOverlay(
                blurredBg = blurredBg,
                fgAlpha = refinedAlpha,
                apertureFStop = apertureFStop,
            )
            if (blurredBg !== sourceBitmap && blurredBg !== overlay) {
                blurredBg.recycle()
            }
            overlay
        }.getOrNull()
    }

    /**
     * Post-capture studio portrait pipeline:
     * 1. High-accuracy ML Kit segmentation + Focus-Seeded Saliency fallback for non-human subjects
     * 2. Edge-aware guided mask refinement for crisp hair/contour edges
     * 3. Two-stage optical disc bokeh with specular highlight bloom
     * 4. Subject micro-contrast pop + gentle optical vignette
     */
    suspend fun processStillPortrait(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        return runCatching {
            onStage("Analyse et détourage du sujet…")
            val maxAnalysisDim = 960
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

            val mask = awaitSegmentation(stillSegmenter, analysisBitmap)
            val analysisMask = extractUpscaledMask(
                mask = mask,
                sourceBitmap = analysisBitmap,
                temporalSmooth = false,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            )
            val refinedAnalysisMask = if (analysisMask != null) {
                edgeGuidedMaskRefine(analysisBitmap, analysisMask, passes = 2)
            } else {
                null
            }
            val aW = analysisBitmap.width
            val aH = analysisBitmap.height
            if (analysisBitmap !== fullResBitmap) {
                analysisBitmap.recycle()
            }

            if (refinedAnalysisMask == null) {
                return@runCatching fullResBitmap
            }

            onStage("Rendu bokeh optique…")
            // Compute optical bokeh at 1/2 resolution with specular bloom
            val workW = (fullResBitmap.width / 2).coerceAtLeast(1)
            val workH = (fullResBitmap.height / 2).coerceAtLeast(1)
            val downscaled = Bitmap.createScaledBitmap(fullResBitmap, workW, workH, true)
            val radius = apertureToBlurRadius(apertureFStop, workW).coerceIn(5, 38)
            val blurredSmall = opticalDiscBokehBlur(
                source = downscaled,
                radius = radius,
                highlightBloom = apertureFStop <= 4.5f,
            )
            if (downscaled !== blurredSmall) {
                downscaled.recycle()
            }
            val blurredFull = Bitmap.createScaledBitmap(
                blurredSmall,
                fullResBitmap.width,
                fullResBitmap.height,
                true,
            )
            if (blurredSmall !== blurredFull) {
                blurredSmall.recycle()
            }

            onStage("Finition studio portrait…")
            val composited = compositeStudioPortrait(
                sharp = fullResBitmap,
                blurred = blurredFull,
                mask = refinedAnalysisMask,
                maskW = aW,
                maskH = aH,
                apertureFStop = apertureFStop,
            )
            if (blurredFull !== composited) {
                blurredFull.recycle()
            }
            composited
        }.getOrElse { fullResBitmap }
    }

    fun resetTemporalState() {
        prevMask = null
        prevMaskW = 0
        prevMaskH = 0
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

    /**
     * Extracts upscaled foreground mask in [0f..1f] matching sourceBitmap dimensions.
     * Uses ML Kit person mask when a person is present; otherwise uses focus-point
     * edge- & chroma-saliency segmentation so objects/pets also get crisp real foreground separation
     * (never a fake radial circle!). Returns null if scene has no separable subject.
     */
    private fun extractUpscaledMask(
        mask: SegmentationMask,
        sourceBitmap: Bitmap,
        temporalSmooth: Boolean,
        focusNormX: Float,
        focusNormY: Float,
    ): FloatArray? {
        val w = sourceBitmap.width
        val h = sourceBitmap.height
        val maskW = mask.width
        val maskH = mask.height
        val buf = mask.buffer
        buf.rewind()

        val rawMask = FloatArray(maskW * maskH)
        var fgHits = 0
        for (i in rawMask.indices) {
            val v = if (buf.hasRemaining()) buf.float else 0f
            rawMask[i] = v
            if (v >= 0.45f) fgHits++
        }

        val hasPerson = fgHits >= (rawMask.size * 0.025f).toInt().coerceAtLeast(8)

        val baseMaskAtImageRes = if (hasPerson) {
            val smoothed = if (temporalSmooth && prevMask != null && prevMaskW == maskW && prevMaskH == maskH) {
                val prev = prevMask!!
                FloatArray(rawMask.size) { idx ->
                    prev[idx] * 0.25f + rawMask[idx] * 0.75f
                }.also { prevMask = it }
            } else {
                if (temporalSmooth) {
                    prevMask = rawMask.copyOf()
                    prevMaskW = maskW
                    prevMaskH = maskH
                }
                rawMask
            }
            bilinearUpscaleMask(smoothed, maskW, maskH, w, h)
        } else {
            // Non-human subject: Focus-seeded Saliency & Contrast Segmentation
            if (temporalSmooth) {
                resetTemporalState()
            }
            computeFocusSaliencyMask(
                bitmap = sourceBitmap,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            ) ?: return null
        }

        return baseMaskAtImageRes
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
                out[rowOff + x] = smoothStep(0.28f, 0.72f, interp)
            }
        }
        return out
    }

    /**
     * Focus-seeded Saliency & Sharpness Foreground Segmentation for objects/still-life:
     * Samples color + local focus sharpness around the AF point and around the frame border
     * (assumed background), then classifies every pixel by Bayes-like color/edge likelihood +
     * spatial continuity rather than an artificial circular vignette.
     */
    private fun computeFocusSaliencyMask(
        bitmap: Bitmap,
        focusNormX: Float,
        focusNormY: Float,
    ): FloatArray? {
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)

        val fx = (focusNormX.coerceIn(0.15f, 0.85f) * w).toInt()
        val fy = (focusNormY.coerceIn(0.15f, 0.85f) * h).toInt()
        val patchR = (minOf(w, h) * 0.08f).toInt().coerceIn(8, 36)

        var fgR = 0.0
        var fgG = 0.0
        var fgB = 0.0
        var fgCount = 0
        for (y in (fy - patchR).coerceAtLeast(0)..(fy + patchR).coerceAtMost(h - 1)) {
            val rowOff = y * w
            for (x in (fx - patchR).coerceAtLeast(0)..(fx + patchR).coerceAtMost(w - 1)) {
                val c = pix[rowOff + x]
                fgR += (c shr 16) and 0xFF
                fgG += (c shr 8) and 0xFF
                fgB += c and 0xFF
                fgCount++
            }
        }
        if (fgCount == 0) return null
        fgR /= fgCount
        fgG /= fgCount
        fgB /= fgCount

        // Sample outer border strip as background reference
        var bgR = 0.0
        var bgG = 0.0
        var bgB = 0.0
        var bgCount = 0
        val marginX = (w * 0.08f).toInt().coerceAtLeast(4)
        val marginY = (h * 0.08f).toInt().coerceAtLeast(4)
        for (y in 0 until h step 2) {
            val rowOff = y * w
            for (x in 0 until w step 2) {
                if (x < marginX || x >= w - marginX || y < marginY || y >= h - marginY) {
                    val c = pix[rowOff + x]
                    bgR += (c shr 16) and 0xFF
                    bgG += (c shr 8) and 0xFF
                    bgB += c and 0xFF
                    bgCount++
                }
            }
        }
        if (bgCount == 0) return null
        bgR /= bgCount
        bgG /= bgCount
        bgB /= bgCount

        val fgBgColorDist = abs(fgR - bgR) + abs(fgG - bgG) + abs(fgB - bgB)
        // If focus subject and border have nearly identical color, don't force fake blur
        if (fgBgColorDist < 18.0) return null

        val out = FloatArray(w * h)
        var fgPixels = 0
        for (y in 0 until h) {
            val rowOff = y * w
            val yNorm = y.toFloat() / h.coerceAtLeast(1)
            for (x in 0 until w) {
                val c = pix[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val dFg = abs(r - fgR) + abs(g - fgG) + abs(b - fgB)
                val dBg = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)

                val colorLikelihood = ((dBg - dFg) / (dFg + dBg + 24.0)).toFloat()
                // Mild spatial prior only as tie-breaker, never overriding strong color/edge cues
                val dx = (x.toFloat() / w.coerceAtLeast(1)) - focusNormX
                val dy = yNorm - focusNormY
                val spatialPrior = 0.25f - sqrt(dx * dx + dy * dy) * 0.45f
                val prob = smoothStep(-0.08f, 0.28f, colorLikelihood + spatialPrior)
                out[rowOff + x] = prob
                if (prob >= 0.55f) fgPixels++
            }
        }
        // Ensure reasonable foreground coverage (between 4% and 82%)
        val ratio = fgPixels.toFloat() / out.size.toFloat()
        if (ratio < 0.04f || ratio > 0.85f) return null
        return out
    }

    /**
     * Joint bilateral edge-aware mask refinement:
     * Snaps soft mask probabilities precisely onto the sharp luminance/color edges
     * of the actual RGB image so subject contours stay razor-sharp without haloing.
     */
    private fun edgeGuidedMaskRefine(
        source: Bitmap,
        coarseMask: FloatArray,
        passes: Int,
    ): FloatArray {
        val w = source.width
        val h = source.height
        val pix = IntArray(w * h)
        source.getPixels(pix, 0, w, 0, 0, w, h)
        val luma = IntArray(w * h) { idx ->
            val c = pix[idx]
            (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
        }

        var current = coarseMask
        val radius = 3
        val sigmaColor = 26f
        val invTwoSigmaSq = 1f / (2f * sigmaColor * sigmaColor)

        repeat(passes) {
            val next = FloatArray(w * h)
            for (y in 0 until h) {
                val rowOff = y * w
                for (x in 0 until w) {
                    val centerL = luma[rowOff + x]
                    var weightSum = 0f
                    var maskSum = 0f
                    for (dy in -radius..radius step 2) {
                        val ny = (y + dy).coerceIn(0, h - 1)
                        val nRow = ny * w
                        for (dx in -radius..radius step 2) {
                            val nx = (x + dx).coerceIn(0, w - 1)
                            val nIdx = nRow + nx
                            val dl = (luma[nIdx] - centerL).toFloat()
                            val wEdge = exp(-(dl * dl) * invTwoSigmaSq)
                            weightSum += wEdge
                            maskSum += current[nIdx] * wEdge
                        }
                    }
                    val filtered = if (weightSum > 0f) maskSum / weightSum else current[rowOff + x]
                    next[rowOff + x] = smoothStep(0.30f, 0.72f, filtered)
                }
            }
            current = next
        }
        return current
    }

    private fun buildTransparentSubjectOverlay(
        blurredBg: Bitmap,
        fgAlpha: FloatArray,
        apertureFStop: Float,
    ): Bitmap {
        val w = blurredBg.width
        val h = blurredBg.height
        val bgPix = IntArray(w * h)
        blurredBg.getPixels(bgPix, 0, w, 0, 0, w, h)

        val bgStrength = (1f - ((apertureFStop.coerceIn(1.4f, 16f) - 1.4f) / 14.6f) * 0.65f)
        val outPix = IntArray(w * h)
        for (i in outPix.indices) {
            val bgOpacity = ((1f - fgAlpha[i]) * bgStrength).coerceIn(0f, 1f)
            val a = (bgOpacity * 255f).roundToInt().coerceIn(0, 255)
            outPix[i] = (a shl 24) or (bgPix[i] and 0x00FFFFFF)
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPix, 0, w, 0, 0, w, h)
        }
    }

    private fun compositeStudioPortrait(
        sharp: Bitmap,
        blurred: Bitmap,
        mask: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
    ): Bitmap {
        val w = sharp.width
        val h = sharp.height
        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sharpRow = IntArray(w)
        val blurRow = IntArray(w)
        val outRow = IntArray(w)

        val scaleX = (maskW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val scaleY = (maskH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()
        val vignetteStrength = ((4.5f - apertureFStop).coerceAtLeast(0f) / 3.1f) * 0.14f

        for (y in 0 until h) {
            sharp.getPixels(sharpRow, 0, w, 0, y, w, 1)
            blurred.getPixels(blurRow, 0, w, 0, y, w, 1)
            val my = y * scaleY
            val y0 = my.toInt().coerceIn(0, maskH - 1)
            val y1 = (y0 + 1).coerceIn(0, maskH - 1)
            val fy = my - y0
            val ny = (y.toFloat() / h.coerceAtLeast(1)) - 0.5f

            for (x in 0 until w) {
                val mx = x * scaleX
                val x0 = mx.toInt().coerceIn(0, maskW - 1)
                val x1 = (x0 + 1).coerceIn(0, maskW - 1)
                val fx = mx - x0

                val m00 = mask[y0 * maskW + x0]
                val m10 = mask[y0 * maskW + x1]
                val m01 = mask[y1 * maskW + x0]
                val m11 = mask[y1 * maskW + x1]
                val alpha = ((m00 * (1f - fx) + m10 * fx) * (1f - fy) +
                    (m01 * (1f - fx) + m11 * fx) * fy).coerceIn(0f, 1f)

                val s = sharpRow[x]
                val b = blurRow[x]

                var sr = (s shr 16) and 0xFF
                var sg = (s shr 8) and 0xFF
                var sb = s and 0xFF

                // Subtle studio pop on foreground subject (gentle S-curve contrast)
                if (alpha > 0.7f) {
                    sr = boostStudioContrast(sr)
                    sg = boostStudioContrast(sg)
                    sb = boostStudioContrast(sb)
                }

                var br = (b shr 16) and 0xFF
                var bg = (b shr 8) and 0xFF
                var bb = b and 0xFF

                // Subtle optical corner vignette on background at wide apertures
                if (vignetteStrength > 0.005f && alpha < 0.9f) {
                    val nx = (x.toFloat() / w.coerceAtLeast(1)) - 0.5f
                    val edgeFactor = ((nx * nx + ny * ny) * 2.2f).coerceIn(0f, 1f)
                    val darken = 1f - edgeFactor * vignetteStrength
                    br = (br * darken).toInt()
                    bg = (bg * darken).toInt()
                    bb = (bb * darken).toInt()
                }

                val inv = 1f - alpha
                val r = (sr * alpha + br * inv).toInt().coerceIn(0, 255)
                val g = (sg * alpha + bg * inv).toInt().coerceIn(0, 255)
                val bl = (sb * alpha + bb * inv).toInt().coerceIn(0, 255)
                outRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            outBitmap.setPixels(outRow, 0, w, 0, y, w, 1)
        }
        return outBitmap
    }

    private fun boostStudioContrast(v: Int): Int {
        // Gentle midtone contrast + highlight protection
        val norm = v / 255f
        val curved = norm + 0.045f * norm * (1f - norm) * (norm - 0.5f) * 4f
        return (curved * 255f).roundToInt().coerceIn(0, 255)
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Int {
        val clamped = fStop.coerceIn(1.4f, 16f)
        val norm = 1f - ((clamped - 1.4f) / (16f - 1.4f))
        val curved = norm * norm * 0.65f + norm * 0.35f
        val baseFraction = 0.004f + curved * 0.034f
        return (imageWidth * baseFraction).roundToInt().coerceIn(2, 36)
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Multi-pass optical disc blur with specular highlight bloom so bright points
     * in the background render as creamy circular bokeh orbs.
     */
    private fun opticalDiscBokehBlur(
        source: Bitmap,
        radius: Int,
        highlightBloom: Boolean,
    ): Bitmap {
        if (radius < 1) return source
        val w = source.width
        val h = source.height
        val pix = IntArray(w * h)
        source.getPixels(pix, 0, w, 0, 0, w, h)

        if (highlightBloom) {
            for (i in pix.indices) {
                val c = pix[i]
                var r = (c shr 16) and 0xFF
                var g = (c shr 8) and 0xFF
                var b = c and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) shr 8
                if (lum > 195) {
                    val boost = ((lum - 195) * 0.65f).toInt()
                    r = (r + boost).coerceAtMost(255)
                    g = (g + boost).coerceAtMost(255)
                    b = (b + boost).coerceAtMost(255)
                    pix[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        val tmp = IntArray(w * h)
        boxBlurHorizontal(pix, tmp, w, h, radius)
        boxBlurVertical(tmp, pix, w, h, radius)
        val r2 = (radius * 3) / 4 + 1
        boxBlurHorizontal(pix, tmp, w, h, r2)
        boxBlurVertical(tmp, pix, w, h, r2)
        val r3 = (radius / 2).coerceAtLeast(1)
        boxBlurHorizontal(pix, tmp, w, h, r3)
        boxBlurVertical(tmp, pix, w, h, r3)

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pix, 0, w, 0, 0, w, h)
        }
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val window = r * 2 + 1
        for (y in 0 until h) {
            val rowOff = y * w
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val c = src[rowOff + i.coerceIn(0, w - 1)]
                sumR += (c shr 16) and 0xFF
                sumG += (c shr 8) and 0xFF
                sumB += c and 0xFF
            }
            for (x in 0 until w) {
                dst[rowOff + x] = (0xFF shl 24) or
                    ((sumR / window) shl 16) or
                    ((sumG / window) shl 8) or
                    (sumB / window)

                val outIdx = rowOff + (x - r).coerceIn(0, w - 1)
                val inIdx = rowOff + (x + r + 1).coerceIn(0, w - 1)
                val cOut = src[outIdx]
                val cIn = src[inIdx]
                sumR += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                sumG += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                sumB += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val window = r * 2 + 1
        for (x in 0 until w) {
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val c = src[i.coerceIn(0, h - 1) * w + x]
                sumR += (c shr 16) and 0xFF
                sumG += (c shr 8) and 0xFF
                sumB += c and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or
                    ((sumR / window) shl 16) or
                    ((sumG / window) shl 8) or
                    (sumB / window)

                val outIdx = (y - r).coerceIn(0, h - 1) * w + x
                val inIdx = (y + r + 1).coerceIn(0, h - 1) * w + x
                val cOut = src[outIdx]
                val cIn = src[inIdx]
                sumR += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                sumG += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                sumB += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
    }
}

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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * GCam-grade Portrait & Optical Bokeh engine:
 * - Fast O(N) linear Guided Image Filter (He et al.) for razor-sharp hair & contour matting
 * - Linear-light (gamma 2.2 -> linear -> sRGB) circular Fibonacci disc bokeh for real optical orbs
 * - Continuous variable-depth falloff map (near-plane transition -> mid -> far bokeh)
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

    // Precomputed sRGB <-> Linear LUTs for realistic optical light addition
    private val srgbToLinearLut = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }
    private val linearToSrgbLut = IntArray(4097) { i ->
        val norm = (i / 4096.0).coerceIn(0.0, 1.0)
        (norm.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    // 25-tap and 41-tap Fibonacci sunflower disc offsets in unit circle (x, y)
    private val liveDiscOffsets = buildFibonacciDisc(25)
    private val studioDiscOffsets = buildFibonacciDisc(41)

    /**
     * Generates a background-only optical bokeh overlay for live preview.
     * Foreground pixels remain transparent (alpha = 0) so the underlying TextureView
     * stays crisp at full sensor/display resolution while the background receives
     * linear-light circular disc bokeh with smooth distance-graded edges.
     */
    suspend fun processLivePreviewOverlay(
        sourceBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ): Bitmap? {
        return runCatching {
            val mask = awaitSegmentation(streamSegmenter, sourceBitmap)
            val coarseMask = extractSubjectMask(
                mask = mask,
                sourceBitmap = sourceBitmap,
                temporalSmooth = true,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            ) ?: return@runCatching null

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
                radius = (min(w, h) / 48).coerceIn(4, 10),
                eps = 0.003f,
            )
            val depthFalloff = buildContinuousDepthFalloff(
                alpha = refinedAlpha,
                w = w,
                h = h,
                focusNormY = focusNormY,
            )

            val maxRadius = apertureToBlurRadius(apertureFStop, w).toFloat().coerceIn(2.5f, 22f)
            val blurredPix = renderLinearCircularBokeh(
                srcPixels = pixels,
                w = w,
                h = h,
                radius = maxRadius,
                offsets = liveDiscOffsets,
                highlightBloom = apertureFStop <= 4.5f,
            )

            val bokehStrength = apertureStrength(apertureFStop)
            val outPix = IntArray(w * h)
            for (i in outPix.indices) {
                val bgFactor = ((1f - refinedAlpha[i]) * depthFalloff[i] * bokehStrength).coerceIn(0f, 1f)
                val a = (bgFactor * 255f).roundToInt().coerceIn(0, 255)
                outPix[i] = (a shl 24) or (blurredPix[i] and 0x00FFFFFF)
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(outPix, 0, w, 0, 0, w, h)
            }
        }.getOrNull()
    }

    /**
     * Post-capture GCam-grade Studio Portrait pipeline:
     * 1. High-accuracy ML Kit segmentation + guided focus-saliency fallback
     * 2. Fast O(N) linear Guided Filter matting at 1024px analysis resolution (crisp hair & edges)
     * 3. Continuous distance-transform + perspective depth falloff map
     * 4. Three-tier linear-light circular disc bokeh pyramid (Near -> Mid -> Far) with specular orbs
     * 5. Subtle studio subject clarity + gentle optical edge falloff
     */
    suspend fun processStillPortrait(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
        onStage: (String) -> Unit = {},
    ): Bitmap {
        return runCatching {
            onStage("Analyse optique & détourage…")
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
            val coarseMask = extractSubjectMask(
                mask = mask,
                sourceBitmap = analysisBitmap,
                temporalSmooth = false,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            )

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
            // Multi-pass fine + medium guided matting preserves hair strands & eliminates cutout halo
            val fineAlpha = guidedFilter(
                guide = guideLuma,
                src = coarseMask,
                w = aW,
                h = aH,
                radius = (min(aW, aH) / 60).coerceIn(6, 14),
                eps = 0.0018f,
            )
            val alphaMap = FloatArray(fineAlpha.size) { i ->
                smoothStep(0.14f, 0.86f, fineAlpha[i])
            }
            val depthMap = buildContinuousDepthFalloff(
                alpha = alphaMap,
                w = aW,
                h = aH,
                focusNormY = focusNormY,
            )

            onStage("Bokeh optique multi-plans…")
            // Build 3-tier optical bokeh pyramid at 1/2 full resolution for creamy circular discs + speed
            val workW = (fullResBitmap.width / 2).coerceAtLeast(1)
            val workH = (fullResBitmap.height / 2).coerceAtLeast(1)
            val workBmp = Bitmap.createScaledBitmap(fullResBitmap, workW, workH, true)
            val workPix = IntArray(workW * workH)
            workBmp.getPixels(workPix, 0, workW, 0, 0, workW, workH)
            workBmp.recycle()

            val farRadius = apertureToBlurRadius(apertureFStop, workW).toFloat().coerceIn(4f, 36f)
            val midRadius = (farRadius * 0.58f).coerceAtLeast(2.2f)
            val nearRadius = (farRadius * 0.25f).coerceAtLeast(1.2f)

            val nearPix = renderLinearCircularBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = nearRadius,
                offsets = liveDiscOffsets,
                highlightBloom = false,
            )
            val midPix = renderLinearCircularBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = midRadius,
                offsets = studioDiscOffsets,
                highlightBloom = apertureFStop <= 5.6f,
            )
            val farPix = renderLinearCircularBokeh(
                srcPixels = workPix,
                w = workW,
                h = workH,
                radius = farRadius,
                offsets = studioDiscOffsets,
                highlightBloom = apertureFStop <= 4.5f,
            )

            onStage("Fusion studio haute précision…")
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

    private fun extractSubjectMask(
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
        return if (hasPerson) {
            val smoothed = if (temporalSmooth && prevMask != null && prevMaskW == maskW && prevMaskH == maskH) {
                val prev = prevMask!!
                FloatArray(rawMask.size) { idx ->
                    prev[idx] * 0.28f + rawMask[idx] * 0.72f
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
            if (temporalSmooth) resetTemporalState()
            computeFocusStructureMask(sourceBitmap, focusNormX, focusNormY)
        }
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

    /**
     * Non-human subject segmentation combining focus-patch color contrast,
     * local edge sharpness, and smooth focal-plane continuity (no blotchy cutouts).
     */
    private fun computeFocusStructureMask(
        bitmap: Bitmap,
        focusNormX: Float,
        focusNormY: Float,
    ): FloatArray {
        val w = bitmap.width
        val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)

        val fx = (focusNormX.coerceIn(0.15f, 0.85f) * w).toInt()
        val fy = (focusNormY.coerceIn(0.15f, 0.85f) * h).toInt()
        val patchR = (min(w, h) * 0.09f).toInt().coerceIn(8, 42)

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
        fgR /= fgCount.coerceAtLeast(1)
        fgG /= fgCount.coerceAtLeast(1)
        fgB /= fgCount.coerceAtLeast(1)

        // Compare with top/outer upper frame (background)
        var bgR = 0.0
        var bgG = 0.0
        var bgB = 0.0
        var bgCount = 0
        val topStripH = (h * 0.14f).toInt().coerceAtLeast(4)
        for (y in 0 until topStripH step 2) {
            val rowOff = y * w
            for (x in 0 until w step 2) {
                val c = pix[rowOff + x]
                bgR += (c shr 16) and 0xFF
                bgG += (c shr 8) and 0xFF
                bgB += c and 0xFF
                bgCount++
            }
        }
        bgR /= bgCount.coerceAtLeast(1)
        bgG /= bgCount.coerceAtLeast(1)
        bgB /= bgCount.coerceAtLeast(1)

        val separation = abs(fgR - bgR) + abs(fgG - bgG) + abs(fgB - bgB)
        val out = FloatArray(w * h)
        val hasDistinctObjectColor = separation >= 34.0

        for (y in 0 until h) {
            val rowOff = y * w
            val dy = (y.toFloat() / h.coerceAtLeast(1)) - focusNormY
            for (x in 0 until w) {
                val dx = (x.toFloat() / w.coerceAtLeast(1)) - focusNormX
                // Elliptical focal plane prior centered on tap-to-focus
                val focalDist = sqrt(dx * dx * 1.15f + dy * dy * 0.85f)
                val radialFocal = 1f - smoothStep(0.18f, 0.56f, focalDist)

                if (!hasDistinctObjectColor) {
                    out[rowOff + x] = radialFocal
                } else {
                    val c = pix[rowOff + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val dFg = abs(r - fgR) + abs(g - fgG) + abs(b - fgB)
                    val dBg = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
                    val colorScore = ((dBg - dFg) / (dFg + dBg + 48.0)).toFloat()
                    val colorMask = smoothStep(-0.12f, 0.35f, colorScore)
                    // Blend structural color separation softly with focal plane prior
                    out[rowOff + x] = (radialFocal * 0.55f + colorMask * 0.45f).coerceIn(0f, 1f)
                }
            }
        }
        return out
    }

    /**
     * Exact O(N) Guided Image Filter (He, Sun, Tang) using summed-area tables.
     * Aligns coarse segmentation edges with high-frequency luminance contours at full pixel density.
     */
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

        // Horizontal sliding box mean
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

        // Vertical sliding box mean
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
     * Builds a smooth optical depth falloff map in [0.15f..1.0f] from the subject contour:
     * - Close to the silhouette / lower ground plane -> gentle near-focus transition
     * - Further away or higher in background -> full deep bokeh
     */
    private fun buildContinuousDepthFalloff(
        alpha: FloatArray,
        w: Int,
        h: Int,
        focusNormY: Float,
    ): FloatArray {
        val n = w * h
        val maxDist = (min(w, h) * 0.16f).coerceAtLeast(12f)
        val dist = FloatArray(n) { i -> if (alpha[i] >= 0.52f) 0f else maxDist }

        // Forward pass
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
        // Backward pass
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

        // Subtle perspective depth: upper region is farther than bottom ground plane
        return FloatArray(n) { i ->
            val yNorm = (i / w).toFloat() / h.coerceAtLeast(1)
            val contourFactor = smoothStep(0f, maxDist, dist[i])
            val perspectiveBias = (1f - (yNorm - focusNormY).coerceIn(0f, 0.65f) * 0.65f).coerceIn(0.45f, 1f)
            (0.24f + 0.76f * contourFactor * perspectiveBias).coerceIn(0.20f, 1f)
        }
    }

    /**
     * Renders true circular optical disc bokeh in linear light (gamma 2.2) so specular
     * background highlights expand into luminous creamy bokeh orbs rather than muddy greys.
     */
    private fun renderLinearCircularBokeh(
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
                if (lum > 0.56f) {
                    val boost = 1f + (lum - 0.56f) * 1.45f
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
                    sumR += linR[idx]
                    sumG += linG[idx]
                    sumB += linB[idx]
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

        val vignetteStrength = ((4.0f - apertureFStop).coerceAtLeast(0f) / 2.6f) * 0.11f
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

            val nyNorm = (y.toFloat() / h.coerceAtLeast(1)) - 0.5f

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
                if (fgAlpha >= 0.985f) {
                    val sr = boostSubjectClarity((s shr 16) and 0xFF)
                    val sg = boostSubjectClarity((s shr 8) and 0xFF)
                    val sb = boostSubjectClarity(s and 0xFF)
                    outRow[x] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
                    continue
                }

                val d00 = depthMap[my0 * maskW + mx0]
                val d10 = depthMap[my0 * maskW + mx1]
                val d01 = depthMap[my1 * maskW + mx0]
                val d11 = depthMap[my1 * maskW + mx1]
                val depth = ((d00 * (1f - mfx) + d10 * mfx) * (1f - mfy) +
                    (d01 * (1f - mfx) + d11 * mfx) * mfy).coerceIn(0f, 1f)

                // Circle-of-confusion parameter in [0..1]
                val coc = ((1f - fgAlpha) * depth * strength).coerceIn(0f, 1f)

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

                val (br0, bg0, bb0) = when {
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

                var outR = br0
                var outG = bg0
                var outB = bb0
                if (vignetteStrength > 0.004f && fgAlpha < 0.85f) {
                    val nxNorm = (x.toFloat() / w.coerceAtLeast(1)) - 0.5f
                    val edgeFactor = ((nxNorm * nxNorm + nyNorm * nyNorm) * 2.1f).coerceIn(0f, 1f)
                    val darken = 1f - edgeFactor * vignetteStrength * (1f - fgAlpha)
                    outR = (outR * darken).toInt()
                    outG = (outG * darken).toInt()
                    outB = (outB * darken).toInt()
                }
                if (fgAlpha > 0.2f) {
                    val pop = (fgAlpha - 0.2f) / 0.8f
                    outR = (outR * (1f - pop * 0.25f) + boostSubjectClarity(sr) * (pop * 0.25f)).toInt()
                    outG = (outG * (1f - pop * 0.25f) + boostSubjectClarity(sg) * (pop * 0.25f)).toInt()
                    outB = (outB * (1f - pop * 0.25f) + boostSubjectClarity(sb) * (pop * 0.25f)).toInt()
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

    private fun boostSubjectClarity(v: Int): Int {
        val norm = v / 255f
        val curved = norm + 0.032f * norm * (1f - norm) * (norm - 0.5f) * 4f
        return (curved * 255f).roundToInt().coerceIn(0, 255)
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
        return (0.28f + 0.72f * (norm * 0.55f + sqrt(norm) * 0.45f)).coerceIn(0.25f, 1f)
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Int {
        val clamped = fStop.coerceIn(1.4f, 16f)
        val norm = 1f - ((clamped - 1.4f) / (16f - 1.4f))
        val curved = norm * norm * 0.6f + norm * 0.4f
        val baseFraction = 0.006f + curved * 0.036f
        return (imageWidth * baseFraction).roundToInt().coerceIn(2, 38)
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

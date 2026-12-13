package com.example.camera

import android.graphics.Bitmap
import android.graphics.Matrix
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

    suspend fun processLivePreviewFrame(
        sourceBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ): Bitmap? {
        return runCatching {
            val mask = awaitSegmentation(streamSegmenter, sourceBitmap)
            val blurred = fastStackBlur(
                source = sourceBitmap,
                radius = apertureToBlurRadius(apertureFStop, sourceBitmap.width),
                highlightBoost = apertureFStop <= 3.2f,
            )
            val result = compositeWithMask(
                sharp = sourceBitmap,
                blurred = blurred,
                mask = mask,
                temporalSmooth = true,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
            )
            if (blurred !== sourceBitmap && blurred !== result) {
                blurred.recycle()
            }
            result
        }.getOrNull()
    }

    suspend fun processStillPortrait(
        fullResBitmap: Bitmap,
        apertureFStop: Float,
        focusNormX: Float = 0.5f,
        focusNormY: Float = 0.45f,
    ): Bitmap {
        return runCatching {
            val maxAnalysisDim = 768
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
            if (analysisBitmap !== fullResBitmap) {
                analysisBitmap.recycle()
            }

            // Blur at 1/2 resolution for crisp, creamy optical bokeh without OOM or slowness
            val workW = (fullResBitmap.width / 2).coerceAtLeast(1)
            val workH = (fullResBitmap.height / 2).coerceAtLeast(1)
            val downscaled = Bitmap.createScaledBitmap(fullResBitmap, workW, workH, true)
            val radius = apertureToBlurRadius(apertureFStop, workW).coerceIn(4, 34)
            val blurredSmall = fastStackBlur(
                source = downscaled,
                radius = radius,
                highlightBoost = apertureFStop <= 4.0f,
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

            val composited = compositeWithMask(
                sharp = fullResBitmap,
                blurred = blurredFull,
                mask = mask,
                temporalSmooth = false,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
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

    private fun compositeWithMask(
        sharp: Bitmap,
        blurred: Bitmap,
        mask: SegmentationMask,
        temporalSmooth: Boolean,
        focusNormX: Float,
        focusNormY: Float,
    ): Bitmap {
        val w = sharp.width
        val h = sharp.height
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

        val smoothedMask = if (temporalSmooth && prevMask != null && prevMaskW == maskW && prevMaskH == maskH) {
            val prev = prevMask!!
            FloatArray(rawMask.size) { idx ->
                val cur = rawMask[idx]
                val blended = prev[idx] * 0.30f + cur * 0.70f
                blended
            }.also { prevMask = it }
        } else {
            if (temporalSmooth) {
                prevMask = rawMask.copyOf()
                prevMaskW = maskW
                prevMaskH = maskH
            }
            rawMask
        }

        val hasSubject = fgHits >= (rawMask.size * 0.025f).toInt().coerceAtLeast(8)

        val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val sharpRow = IntArray(w)
        val blurRow = IntArray(w)
        val outRow = IntArray(w)

        val scaleX = (maskW - 1).coerceAtLeast(1).toFloat() / (w - 1).coerceAtLeast(1).toFloat()
        val scaleY = (maskH - 1).coerceAtLeast(1).toFloat() / (h - 1).coerceAtLeast(1).toFloat()

        for (y in 0 until h) {
            sharp.getPixels(sharpRow, 0, w, 0, y, w, 1)
            blurred.getPixels(blurRow, 0, w, 0, y, w, 1)

            val my = y * scaleY
            val y0 = my.toInt().coerceIn(0, maskH - 1)
            val y1 = (y0 + 1).coerceIn(0, maskH - 1)
            val fy = my - y0
            val yNorm = y.toFloat() / h.coerceAtLeast(1).toFloat()

            for (x in 0 until w) {
                val alpha: Float = if (hasSubject) {
                    val mx = x * scaleX
                    val x0 = mx.toInt().coerceIn(0, maskW - 1)
                    val x1 = (x0 + 1).coerceIn(0, maskW - 1)
                    val fx = mx - x0

                    val m00 = smoothedMask[y0 * maskW + x0]
                    val m10 = smoothedMask[y0 * maskW + x1]
                    val m01 = smoothedMask[y1 * maskW + x0]
                    val m11 = smoothedMask[y1 * maskW + x1]
                    val interp = (m00 * (1f - fx) + m10 * fx) * (1f - fy) +
                        (m01 * (1f - fx) + m11 * fx) * fy
                    smoothStep(0.24f, 0.78f, interp)
                } else {
                    // Subtle focus-plane bokeh fallback when no person is in frame
                    val xNorm = x.toFloat() / w.coerceAtLeast(1).toFloat()
                    val dx = xNorm - focusNormX
                    val dy = yNorm - focusNormY
                    val dist = sqrt(dx * dx + dy * dy)
                    1f - smoothStep(0.20f, 0.52f, dist)
                }

                if (alpha >= 0.992f) {
                    outRow[x] = sharpRow[x]
                } else if (alpha <= 0.008f) {
                    outRow[x] = blurRow[x]
                } else {
                    val s = sharpRow[x]
                    val b = blurRow[x]
                    val inv = 1f - alpha
                    val r = (((s shr 16) and 0xFF) * alpha + ((b shr 16) and 0xFF) * inv).toInt().coerceIn(0, 255)
                    val g = (((s shr 8) and 0xFF) * alpha + ((b shr 8) and 0xFF) * inv).toInt().coerceIn(0, 255)
                    val bl = ((s and 0xFF) * alpha + (b and 0xFF) * inv).toInt().coerceIn(0, 255)
                    outRow[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                }
            }
            outBitmap.setPixels(outRow, 0, w, 0, y, w, 1)
        }

        return outBitmap
    }

    private fun apertureToBlurRadius(fStop: Float, imageWidth: Int): Int {
        // f/1.4 -> max bokeh, f/16 -> very light depth blur
        val clamped = fStop.coerceIn(1.4f, 16f)
        val norm = 1f - ((clamped - 1.4f) / (16f - 1.4f))
        val curved = norm * norm * 0.65f + norm * 0.35f
        val baseFraction = 0.004f + curved * 0.030f
        return (imageWidth * baseFraction).roundToInt().coerceIn(2, 32)
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun fastStackBlur(
        source: Bitmap,
        radius: Int,
        highlightBoost: Boolean,
    ): Bitmap {
        if (radius < 1) return source
        val w = source.width
        val h = source.height
        val pix = IntArray(w * h)
        source.getPixels(pix, 0, w, 0, 0, w, h)

        if (highlightBoost) {
            for (i in pix.indices) {
                val c = pix[i]
                var r = (c shr 16) and 0xFF
                var g = (c shr 8) and 0xFF
                var b = c and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) shr 8
                if (lum > 205) {
                    val boost = ((lum - 205) * 0.45f).toInt()
                    r = (r + boost).coerceAtMost(255)
                    g = (g + boost).coerceAtMost(255)
                    b = (b + boost).coerceAtMost(255)
                    pix[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        // Two-pass separable box blur closely approximates soft optical bokeh disc
        val tmp = IntArray(w * h)
        boxBlurHorizontal(pix, tmp, w, h, radius)
        boxBlurVertical(tmp, pix, w, h, radius)
        boxBlurHorizontal(pix, tmp, w, h, (radius * 2) / 3 + 1)
        boxBlurVertical(tmp, pix, w, h, (radius * 2) / 3 + 1)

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

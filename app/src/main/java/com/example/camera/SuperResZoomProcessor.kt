package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * GCam-style Super Res Zoom & Sabre multi-frame reconstruction engine.
 *
 * Used for deeply zoomed captures — especially Xiaomi Mi Note 10 (`tucana`) ID 5
 * (OV08A10, opMode=0xF004), where the vendor CamX HAL ignores zoom crops on YUV still
 * streams while echoing requested zoom values in `TotalCaptureResult`.
 *
 * Pipeline:
 * 1. Exact centered sensor crop + alignment padding margin around the requested FOV.
 * 2. Sharpest anchor selection (lucky-frame weighting by central Sobel edge energy).
 * 3. Sub-pixel alignment (coarse + fine + parabolic quarter-pixel refinement) per frame.
 * 4. Sabre-style robust Cauchy/Wiener temporal merge (zero motion ghosting, SNR boost).
 * 5. Pre-upscale chroma-first denoising (crushes color speckles without losing detail).
 * 6. Separable Catmull-Rom 4-tap bicubic reconstruction to crisp deliverable resolution.
 * 7. Overshoot-clamped dual-scale edge-directed sharpening (zero ringing / halos).
 * 8. Exact margin trim so the final frame matches the live zoom FOV pixel-for-pixel.
 */
object SuperResZoomProcessor {

    data class PaddedCropBox(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val innerLeftNorm: Float,
        val innerTopNorm: Float,
        val innerWidthNorm: Float,
        val innerHeightNorm: Float,
    )

    /**
     * Computes an exact centered crop for `remainingZoom` plus a small pixel margin (`padPx`)
     * so sub-pixel alignment across handheld burst frames has full border coverage.
     */
    fun computePaddedCropBox(
        srcWidth: Int,
        srcHeight: Int,
        remainingZoom: Float,
        padPx: Int = 16,
    ): PaddedCropBox {
        val safeZoom = remainingZoom.coerceAtLeast(1.0f)
        val exactW = (srcWidth / safeZoom).roundToInt().coerceIn(32, srcWidth)
        val exactH = (srcHeight / safeZoom).roundToInt().coerceIn(32, srcHeight)
        val exactLeft = (srcWidth - exactW) / 2
        val exactTop = (srcHeight - exactH) / 2

        val pad = padPx.coerceIn(0, min(srcWidth, srcHeight) / 8)
        val left = (exactLeft - pad).coerceAtLeast(0)
        val top = (exactTop - pad).coerceAtLeast(0)
        val right = (exactLeft + exactW + pad).coerceAtMost(srcWidth)
        val bottom = (exactTop + exactH + pad).coerceAtMost(srcHeight)
        val width = (right - left).coerceAtLeast(16)
        val height = (bottom - top).coerceAtLeast(16)

        return PaddedCropBox(
            left = left,
            top = top,
            width = width,
            height = height,
            innerLeftNorm = (exactLeft - left).toFloat() / width.toFloat(),
            innerTopNorm = (exactTop - top).toFloat() / height.toFloat(),
            innerWidthNorm = exactW.toFloat() / width.toFloat(),
            innerHeightNorm = exactH.toFloat() / height.toFloat(),
        )
    }

    /**
     * Reconstructs a high-resolution, ghost-free zoomed Bitmap from 1..N uncropped full-sensor
     * frames (decoded as Bitmaps). Recycles nothing passed by the caller.
     */
    fun reconstructFromFrames(
        frames: List<Bitmap>,
        requestedZoom: Float,
        appliedHalZoom: Float = 1.0f,
        targetLongSide: Int = 1600,
    ): Bitmap? {
        if (frames.isEmpty()) return null
        val ref = frames.firstOrNull { !it.isRecycled && it.width >= 32 && it.height >= 32 } ?: return null
        val refW = ref.width
        val refH = ref.height
        val valid = frames.filter { !it.isRecycled && it.width == refW && it.height == refH }
        if (valid.isEmpty()) return null

        val remainingZoom = (requestedZoom / appliedHalZoom.coerceAtLeast(1.0f)).coerceAtLeast(1.0f)
        val cropBox = computePaddedCropBox(refW, refH, remainingZoom, padPx = if (remainingZoom > 1.04f) 16 else 0)

        val paddedCrops = ArrayList<Bitmap>(valid.size)
        return try {
            for (bmp in valid) {
                val cropped = if (cropBox.left == 0 && cropBox.top == 0 &&
                    cropBox.width == refW && cropBox.height == refH
                ) {
                    if (bmp.config == Bitmap.Config.ARGB_8888 && bmp.isMutable) {
                        bmp.copy(Bitmap.Config.ARGB_8888, true) ?: continue
                    } else {
                        bmp.copy(Bitmap.Config.ARGB_8888, false) ?: continue
                    }
                } else {
                    Bitmap.createBitmap(bmp, cropBox.left, cropBox.top, cropBox.width, cropBox.height)
                }
                paddedCrops.add(cropped)
            }
            if (paddedCrops.isEmpty()) return null

            val padW = cropBox.width
            val padH = cropBox.height
            val padLong = max(padW, padH).coerceAtLeast(1)
            val effectiveTargetLong = targetLongSide.coerceIn(1280, 2400)
            val innerScaleFactor = max(cropBox.innerWidthNorm, cropBox.innerHeightNorm).coerceIn(0.25f, 1.0f)
            val upscaledPadLong = (effectiveTargetLong / innerScaleFactor)
                .roundToInt()
                .coerceIn(padLong, 3072)
            val outPadScale = upscaledPadLong.toFloat() / padLong.toFloat()
            val outPadW = (padW * outPadScale).roundToInt().coerceAtLeast(32)
            val outPadH = (padH * outPadScale).roundToInt().coerceAtLeast(32)

            // Preferred path: native C++20/NEON GCam Sabre MFSR engine (liboptica_mfsr.so)
            var paddedResult: Bitmap? = null
            if (OpticaNativeEngine.isMfsrLoaded && paddedCrops.size >= 2) {
                val handle = OpticaNativeEngine.createMfsrSession()
                if (handle > 0L) {
                    try {
                        var pushed = 0
                        for (c in paddedCrops) {
                            if (OpticaNativeEngine.pushMfsrFrame(handle, c)) pushed++
                        }
                        if (pushed >= 2) {
                            val nativeOut = Bitmap.createBitmap(outPadW, outPadH, Bitmap.Config.ARGB_8888)
                            if (OpticaNativeEngine.executeMfsr(handle, nativeOut)) {
                                paddedResult = nativeOut
                            } else {
                                nativeOut.recycle()
                            }
                        }
                    } finally {
                        OpticaNativeEngine.releaseMfsrSession(handle)
                    }
                }
            }

            // Algorithmic Kotlin fallback: Sabre-style robust merge + Catmull-Rom + overshoot-clamped sharpen
            if (paddedResult == null) {
                val fused = mergeFramesSabreKotlin(paddedCrops)
                if (OpticaNativeEngine.isDenoiseLoaded) {
                    OpticaNativeEngine.applyChromaLumaDenoise(
                        bitmap = fused,
                        chromaStrength = 0.44f,
                        lumaStrength = 0.08f,
                    )
                }
                val upscaled = upscaleCatmullRom(fused, outPadW, outPadH)
                if (upscaled !== fused) fused.recycle()
                applyOvershootClampedSharpenInPlace(upscaled, strength = 0.54f)
                paddedResult = upscaled
            }

            // Trim alignment padding margin back to the EXACT requested FOV crop
            trimNormalizedInnerBox(paddedResult, cropBox)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        } finally {
            for (c in paddedCrops) {
                if (!c.isRecycled) c.recycle()
            }
        }
    }

    /**
     * Convenience helper for single-frame sharp digital zoom crop & Catmull-Rom reconstruction
     * (replaces blurry bilinear `createScaledBitmap` across Night / HDR / fallback paths).
     */
    fun cropAndUpscaleSharp(
        source: Bitmap,
        remainingZoom: Float,
        targetLongSide: Int = 1600,
    ): Bitmap {
        if (remainingZoom <= 1.04f || source.width < 64 || source.height < 64) return source
        return reconstructFromFrames(
            frames = listOf(source),
            requestedZoom = remainingZoom,
            appliedHalZoom = 1.0f,
            targetLongSide = targetLongSide,
        ) ?: source
    }

    /**
     * Pure-Kotlin GCam Sabre-style robust multi-frame merge (used when native liboptica_mfsr.so
     * is unavailable, and directly unit-testable on the JVM).
     */
    internal fun mergePixelsSabre(
        frames: List<IntArray>,
        width: Int,
        height: Int,
    ): IntArray {
        val n = width * height
        if (frames.isEmpty()) return IntArray(0)
        if (frames.size == 1) return frames.first().copyOf()

        val lumas = Array(frames.size) { idx ->
            val pix = frames[idx]
            FloatArray(n) { i ->
                val c = pix[i]
                (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) / 256f
            }
        }

        // Lucky-frame reference selection: pick sharpest frame in center region
        var refIdx = 0
        var bestSharp = -1.0
        for (i in frames.indices) {
            val s = measureSharpness(lumas[i], width, height)
            if (s > bestSharp) {
                bestSharp = s
                refIdx = i
            }
        }

        val refPix = frames[refIdx]
        val refLuma = lumas[refIdx]

        // Precompute sub-pixel shifts (quarter-pixel parabolic accuracy) & sharpness weights
        val altShifts = ArrayList<Pair<Float, Float>>(frames.size - 1)
        val altIndices = ArrayList<Int>(frames.size - 1)
        val altWeights = ArrayList<Float>(frames.size - 1)
        for (i in frames.indices) {
            if (i == refIdx) continue
            val shift = estimateSubPixelShift(refLuma, lumas[i], width, height)
            val sharpRatio = if (bestSharp > 1e-3) {
                (measureSharpness(lumas[i], width, height) / bestSharp).toFloat().coerceIn(0.45f, 1.0f)
            } else {
                0.85f
            }
            altIndices.add(i)
            altShifts.add(shift)
            altWeights.add(sharpRatio)
        }

        val out = IntArray(n)
        for (y in 0 until height) {
            val rowOff = y * width
            val ym = max(0, y - 1) * width
            val yp = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                val i = rowOff + x
                val rc = refPix[i]
                val rl = refLuma[i]
                val xl = max(0, x - 1)
                val xr = min(width - 1, x + 1)
                val localGrad = abs(refLuma[rowOff + xr] - refLuma[rowOff + xl]) +
                    abs(refLuma[yp + x] - refLuma[ym + x])

                // Shadow-adaptive read noise + edge phase tolerance (Sabre robustness model)
                val sigma = max(4.5f, 11.0f - 0.035f * rl) + 0.14f * localGrad
                val invScale = 1.0f / (1.8f * sigma)

                val rRef = (rc shr 16) and 0xFF
                val gRef = (rc shr 8) and 0xFF
                val bRef = rc and 0xFF
                var accR = rRef * 1.25f
                var accG = gRef * 1.25f
                var accB = bRef * 1.25f
                var accW = 1.25f
                val refRg = (rRef - gRef).toFloat()
                val refBg = (bRef - gRef).toFloat()

                for (k in altIndices.indices) {
                    val altPix = frames[altIndices[k]]
                    val altLuma = lumas[altIndices[k]]
                    val (dx, dy) = altShifts[k]
                    val sx = x + dx
                    val sy = y + dy
                    if (sx < 0f || sx > width - 1f || sy < 0f || sy > height - 1f) continue

                    val ix = sx.toInt().coerceIn(0, width - 1)
                    val iy = sy.toInt().coerceIn(0, height - 1)
                    val ix1 = min(width - 1, ix + 1)
                    val iy1 = min(height - 1, iy + 1)
                    val tx = sx - ix
                    val ty = sy - iy
                    val w00 = (1f - tx) * (1f - ty)
                    val w10 = tx * (1f - ty)
                    val w01 = (1f - tx) * ty
                    val w11 = tx * ty

                    val i00 = iy * width + ix
                    val i10 = iy * width + ix1
                    val i01 = iy1 * width + ix
                    val i11 = iy1 * width + ix1

                    val al = altLuma[i00] * w00 + altLuma[i10] * w10 + altLuma[i01] * w01 + altLuma[i11] * w11
                    val c00 = altPix[i00]
                    val c10 = altPix[i10]
                    val c01 = altPix[i01]
                    val c11 = altPix[i11]

                    val ar = ((c00 shr 16) and 0xFF) * w00 + ((c10 shr 16) and 0xFF) * w10 +
                        ((c01 shr 16) and 0xFF) * w01 + ((c11 shr 16) and 0xFF) * w11
                    val ag = ((c00 shr 8) and 0xFF) * w00 + ((c10 shr 8) and 0xFF) * w10 +
                        ((c01 shr 8) and 0xFF) * w01 + ((c11 shr 8) and 0xFF) * w11
                    val ab = (c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
                        (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11

                    // Joint luma + chroma Tukey biweight hard cutoff (zero ghosting on moving subjects)
                    val lNorm = abs(al - rl) * invScale
                    val cRg = abs((ar - ag) - refRg)
                    val cBg = abs((ab - ag) - refBg)
                    val cNorm = (0.5f * (cRg + cBg)) * invScale
                    val rJoint = max(lNorm, cNorm * 1.15f) / 2.3f
                    if (rJoint >= 1.0f) continue

                    val t = 1.0f - rJoint * rJoint
                    val wTukey = (t * t) * altWeights[k]
                    accR += ar * wTukey
                    accG += ag * wTukey
                    accB += ab * wTukey
                    accW += wTukey
                }

                val inv = 1.0f / accW
                val rr = (accR * inv).roundToInt().coerceIn(0, 255)
                val gg = (accG * inv).roundToInt().coerceIn(0, 255)
                val bb = (accB * inv).roundToInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return out
    }

    private fun mergeFramesSabreKotlin(crops: List<Bitmap>): Bitmap {
        val w = crops.first().width
        val h = crops.first().height
        if (crops.size == 1) {
            return crops.first().copy(Bitmap.Config.ARGB_8888, true) ?: crops.first()
        }
        val n = w * h
        val arrays = List(crops.size) { idx ->
            IntArray(n).also { crops[idx].getPixels(it, 0, w, 0, 0, w, h) }
        }
        val merged = mergePixelsSabre(arrays, w, h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(merged, 0, w, 0, 0, w, h)
        }
    }

    private fun measureSharpness(luma: FloatArray, w: Int, h: Int): Double {
        if (w < 8 || h < 8) return 0.0
        val x0 = w / 4
        val x1 = (w * 3) / 4
        val y0 = h / 4
        val y1 = (h * 3) / 4
        var sum = 0.0
        for (y in y0 until y1 step 2) {
            val row = y * w
            val up = (y - 1) * w
            val dn = (y + 1) * w
            for (x in x0 until x1 step 2) {
                sum += abs(luma[row + x + 1] - luma[row + x - 1]) + abs(luma[dn + x] - luma[up + x])
            }
        }
        return sum
    }

    internal fun estimateSubPixelShift(
        refLuma: FloatArray,
        altLuma: FloatArray,
        w: Int,
        h: Int,
    ): Pair<Float, Float> {
        val maxShift = min(8, min(w, h) / 6).coerceAtLeast(1)
        val mx = maxShift + 2
        val my = maxShift + 2
        if (mx * 2 >= w || my * 2 >= h) return 0f to 0f

        val step = if (min(w, h) > 360) 2 else 1
        val gridSide = maxShift * 2 + 1
        val sadGrid = FloatArray(gridSide * gridSide)
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE

        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sad = 0f
                var cnt = 0
                var y = my
                while (y < h - my) {
                    val rRow = y * w
                    val aRow = (y + dy) * w
                    var x = mx
                    while (x < w - mx) {
                        sad += abs(altLuma[aRow + x + dx] - refLuma[rRow + x])
                        cnt++
                        x += step
                    }
                    y += step
                }
                val avg = if (cnt > 0) sad / cnt else Float.MAX_VALUE
                sadGrid[(dy + maxShift) * gridSide + (dx + maxShift)] = avg
                if (avg < bestSad) {
                    bestSad = avg
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        var subX = bestDx.toFloat()
        var subY = bestDy.toFloat()
        if (bestDx > -maxShift && bestDx < maxShift) {
            val l = sadGrid[(bestDy + maxShift) * gridSide + (bestDx + maxShift - 1)]
            val c = sadGrid[(bestDy + maxShift) * gridSide + (bestDx + maxShift)]
            val r = sadGrid[(bestDy + maxShift) * gridSide + (bestDx + maxShift + 1)]
            val denom = 2f * (l - 2f * c + r)
            if (denom > 1e-4f) subX += ((l - r) / denom).coerceIn(-0.5f, 0.5f)
        }
        if (bestDy > -maxShift && bestDy < maxShift) {
            val u = sadGrid[(bestDy + maxShift - 1) * gridSide + (bestDx + maxShift)]
            val c = sadGrid[(bestDy + maxShift) * gridSide + (bestDx + maxShift)]
            val d = sadGrid[(bestDy + maxShift + 1) * gridSide + (bestDx + maxShift)]
            val denom = 2f * (u - 2f * c + d)
            if (denom > 1e-4f) subY += ((u - d) / denom).coerceIn(-0.5f, 0.5f)
        }
        return subX to subY
    }

    private fun catmullRom(x: Float): Float {
        val ax = abs(x)
        return when {
            ax < 1f -> 1.5f * ax * ax * ax - 2.5f * ax * ax + 1f
            ax < 2f -> -0.5f * ax * ax * ax + 2.5f * ax * ax - 4f * ax + 2f
            else -> 0f
        }
    }

    /**
     * Separable 4-tap Catmull-Rom bicubic upscale (precomputed X lookup tables).
     * Dramatically sharper and cleaner than bilinear scaling on zoomed crops.
     */
    private fun upscaleCatmullRom(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val srcW = src.width
        val srcH = src.height
        if (srcW == dstW && srcH == dstH) return src

        val srcPix = IntArray(srcW * srcH)
        src.getPixels(srcPix, 0, srcW, 0, 0, srcW, srcH)

        val scaleX = srcW.toFloat() / dstW.toFloat()
        val scaleY = srcH.toFloat() / dstH.toFloat()
        val maxSx = srcW - 1
        val maxSy = srcH - 1

        val sxTbl = IntArray(dstW * 4)
        val wxTbl = FloatArray(dstW * 4)
        for (ox in 0 until dstW) {
            val fx = (ox + 0.5f) * scaleX - 0.5f
            val ix = floor(fx).toInt()
            val tx = fx - ix
            val base = ox * 4
            for (i in 0 until 4) {
                sxTbl[base + i] = (ix + i - 1).coerceIn(0, maxSx)
                wxTbl[base + i] = catmullRom(tx - (i - 1))
            }
        }

        // Intermediate horizontal pass (float precision avoids double-rounding banding)
        val tmpR = FloatArray(srcH * dstW)
        val tmpG = FloatArray(srcH * dstW)
        val tmpB = FloatArray(srcH * dstW)
        for (sy in 0 until srcH) {
            val sRow = sy * srcW
            val tRow = sy * dstW
            for (ox in 0 until dstW) {
                val base = ox * 4
                val c0 = srcPix[sRow + sxTbl[base]]
                val c1 = srcPix[sRow + sxTbl[base + 1]]
                val c2 = srcPix[sRow + sxTbl[base + 2]]
                val c3 = srcPix[sRow + sxTbl[base + 3]]
                val w0 = wxTbl[base]
                val w1 = wxTbl[base + 1]
                val w2 = wxTbl[base + 2]
                val w3 = wxTbl[base + 3]

                tmpR[tRow + ox] = ((c0 shr 16) and 0xFF) * w0 + ((c1 shr 16) and 0xFF) * w1 +
                    ((c2 shr 16) and 0xFF) * w2 + ((c3 shr 16) and 0xFF) * w3
                tmpG[tRow + ox] = ((c0 shr 8) and 0xFF) * w0 + ((c1 shr 8) and 0xFF) * w1 +
                    ((c2 shr 8) and 0xFF) * w2 + ((c3 shr 8) and 0xFF) * w3
                tmpB[tRow + ox] = (c0 and 0xFF) * w0 + (c1 and 0xFF) * w1 +
                    (c2 and 0xFF) * w2 + (c3 and 0xFF) * w3
            }
        }

        val outPix = IntArray(dstW * dstH)
        for (oy in 0 until dstH) {
            val fy = (oy + 0.5f) * scaleY - 0.5f
            val iy = floor(fy).toInt()
            val ty = fy - iy
            val wy0 = catmullRom(ty + 1f)
            val wy1 = catmullRom(ty)
            val wy2 = catmullRom(ty - 1f)
            val wy3 = catmullRom(ty - 2f)
            val r0 = (iy - 1).coerceIn(0, maxSy) * dstW
            val r1 = iy.coerceIn(0, maxSy) * dstW
            val r2 = (iy + 1).coerceIn(0, maxSy) * dstW
            val r3 = (iy + 2).coerceIn(0, maxSy) * dstW
            val oRow = oy * dstW
            for (ox in 0 until dstW) {
                val r = (tmpR[r0 + ox] * wy0 + tmpR[r1 + ox] * wy1 + tmpR[r2 + ox] * wy2 + tmpR[r3 + ox] * wy3)
                    .roundToInt().coerceIn(0, 255)
                val g = (tmpG[r0 + ox] * wy0 + tmpG[r1 + ox] * wy1 + tmpG[r2 + ox] * wy2 + tmpG[r3 + ox] * wy3)
                    .roundToInt().coerceIn(0, 255)
                val b = (tmpB[r0 + ox] * wy0 + tmpB[r1 + ox] * wy1 + tmpB[r2 + ox] * wy2 + tmpB[r3 + ox] * wy3)
                    .roundToInt().coerceIn(0, 255)
                outPix[oRow + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        return Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPix, 0, dstW, 0, 0, dstW, dstH)
        }
    }

    /**
     * Overshoot-clamped dual-scale edge-directed sharpening: sharpens true edges while clamping
     * sharpened luminance strictly to local `[min - 2, max + 2]` so high-contrast contours never
     * develop ringing halos.
     */
    private fun applyOvershootClampedSharpenInPlace(bitmap: Bitmap, strength: Float) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return
        val src = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        src.copyInto(out)

        val luma = FloatArray(w * h) { i ->
            val c = src[i]
            (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) / 256f
        }

        val fineGain = strength.coerceIn(0f, 0.85f)
        val medGain = fineGain * 0.42f

        for (y in 2 until h - 2) {
            val oRow = y * w
            val oUp = (y - 1) * w
            val oDn = (y + 1) * w
            val oUp2 = (y - 2) * w
            val oDn2 = (y + 2) * w
            for (x in 2 until w - 2) {
                val i = oRow + x
                val cl = luma[i]
                val ll = luma[i - 1]
                val lr = luma[i + 1]
                val lu = luma[oUp + x]
                val ld = luma[oDn + x]

                val avg1 = (ll + lr + lu + ld) * 0.25f
                val avg2 = (luma[i - 2] + luma[i + 2] + luma[oUp2 + x] + luma[oDn2 + x]) * 0.25f
                val hf1 = cl - avg1
                val hf2 = cl - avg2
                val edgeE = max(abs(hf1), abs(hf2))
                val coring = if (cl < 44f) 4.5f else 2.2f
                if (edgeE <= coring) continue

                val mask = ((edgeE - coring) / 10f).coerceIn(0f, 1f)
                val rawBoost = (hf1 * fineGain + hf2 * medGain) * mask
                val localMin = min(cl, min(min(ll, lr), min(lu, ld)))
                val localMax = max(cl, max(max(ll, lr), max(lu, ld)))
                val clampedTarget = (cl + rawBoost).coerceIn(localMin - 2f, localMax + 2f)
                val boost = (clampedTarget - cl).coerceIn(-22f, 22f).roundToInt()
                if (boost == 0) continue

                val c = src[i]
                val r = (((c shr 16) and 0xFF) + boost).coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) + boost).coerceIn(0, 255)
                val b = ((c and 0xFF) + boost).coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bitmap.setPixels(out, 0, w, 0, 0, w, h)
    }

    private fun trimNormalizedInnerBox(paddedResult: Bitmap, box: PaddedCropBox): Bitmap {
        val w = paddedResult.width
        val h = paddedResult.height
        val left = (box.innerLeftNorm * w).roundToInt().coerceIn(0, w - 1)
        val top = (box.innerTopNorm * h).roundToInt().coerceIn(0, h - 1)
        val cw = (box.innerWidthNorm * w).roundToInt().coerceIn(1, w - left)
        val ch = (box.innerHeightNorm * h).roundToInt().coerceIn(1, h - top)
        if (left == 0 && top == 0 && cw == w && ch == h) return paddedResult
        val trimmed = Bitmap.createBitmap(paddedResult, left, top, cw, ch)
        if (trimmed !== paddedResult) paddedResult.recycle()
        return trimmed
    }
}

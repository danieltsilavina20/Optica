package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

object NightStackProcessor {

    /**
     * Computational Night Mode burst fusion:
     * 1. Selects the sharpest frame (highest edge gradient energy) as reference
     * 2. Coarse-to-fine zero-mean luminance translation alignment (eliminates handshake double-edges)
     * 3. Gain-normalized pixel-wise robust rejection (crushes noise without motion ghosting)
     * 4. Edge-preserving shadow luma/chroma denoising + noise-floor-safe tone lift + crisp edge sharpen
     */
    fun mergeNightFrames(frames: List<Bitmap>): Bitmap? {
        if (frames.isEmpty()) return null
        val refW = frames.first().width
        val refH = frames.first().height
        val validFrames = frames.filter { it.width == refW && it.height == refH }
        if (validFrames.isEmpty()) return null

        if (OpticaNativeEngine.isNightLoaded) {
            val handle = OpticaNativeEngine.createNightSession()
            if (handle > 0L) {
                try {
                    var pushed = 0
                    for (f in validFrames) {
                        if (OpticaNativeEngine.pushNightFrame(handle, f)) {
                            pushed++
                        }
                    }
                    if (pushed > 0) {
                        val outBmp = Bitmap.createBitmap(refW, refH, Bitmap.Config.ARGB_8888)
                        if (OpticaNativeEngine.executeNightMerge(handle, outBmp)) {
                            if (OpticaNativeEngine.isDenoiseLoaded) {
                                OpticaNativeEngine.applyChromaLumaDenoise(
                                    bitmap = outBmp,
                                    chromaStrength = 0.58f,
                                    lumaStrength = 0.16f,
                                )
                            }
                            return outBmp
                        }
                        outBmp.recycle()
                    }
                } finally {
                    OpticaNativeEngine.releaseNightSession(handle)
                }
            }
        }

        val n = refW * refH
        val framePixels = Array(validFrames.size) { idx ->
            IntArray(n).also { validFrames[idx].getPixels(it, 0, refW, 0, 0, refW, refH) }
        }
        val frameLuma = Array(validFrames.size) { idx ->
            extractLuma(framePixels[idx])
        }

        val refIdx = pickSharpestReferenceIndex(frameLuma, refW, refH)
        val refPix = framePixels[refIdx]
        val refLuma = frameLuma[refIdx]

        val mergedPix = if (validFrames.size == 1) {
            refPix.copyOf()
        } else {
            val accR = FloatArray(n)
            val accG = FloatArray(n)
            val accB = FloatArray(n)
            val accW = FloatArray(n)

            for (i in 0 until n) {
                val c = refPix[i]
                accR[i] = ((c shr 16) and 0xFF).toFloat()
                accG[i] = ((c shr 8) and 0xFF).toFloat()
                accB[i] = (c and 0xFF).toFloat()
                accW[i] = 1.0f
            }

            val refMean = computeMeanLuma(refLuma)
            for (fIdx in validFrames.indices) {
                if (fIdx == refIdx) continue
                val altPix = framePixels[fIdx]
                val altLuma = frameLuma[fIdx]
                val (dx, dy) = estimateTranslation(refLuma, altLuma, refW, refH)
                val altMean = computeMeanLuma(altLuma).coerceAtLeast(8f)
                val gainRatio = (refMean / altMean).coerceIn(0.45f, 2.2f)

                for (y in 0 until refH) {
                    val sy = y + dy
                    if (sy < 0 || sy >= refH) continue
                    val refRow = y * refW
                    val altRow = sy * refW
                    for (x in 0 until refW) {
                        val sx = x + dx
                        if (sx < 0 || sx >= refW) continue
                        val ri = refRow + x
                        val ai = altRow + sx

                        val rL = refLuma[ri]
                        val aLMatched = altLuma[ai] * gainRatio
                        val diff = abs(aLMatched - rL)

                        // Soft Tukey motion/outlier rejection: merges stationary noise-reduced pixels,
                        // rejects handshake/moving edges cleanly back to sharp reference
                        if (diff >= 38f) continue
                        var w = if (diff <= 14f) 1.0f else (38f - diff) / 24f

                        // Protect highlights on ref from clipping on +EV frames
                        if (rL > 205f && gainRatio < 0.95f) {
                            w *= 0.25f
                        }

                        val ac = altPix[ai]
                        val ar = (((ac shr 16) and 0xFF) * gainRatio).coerceIn(0f, 255f)
                        val ag = (((ac shr 8) and 0xFF) * gainRatio).coerceIn(0f, 255f)
                        val ab = ((ac and 0xFF) * gainRatio).coerceIn(0f, 255f)

                        accR[ri] += ar * w
                        accG[ri] += ag * w
                        accB[ri] += ab * w
                        accW[ri] += w
                    }
                }
            }

            IntArray(n) { i ->
                val inv = 1f / accW[i].coerceAtLeast(1f)
                val r = (accR[i] * inv).roundToInt().coerceIn(0, 255)
                val g = (accG[i] * inv).roundToInt().coerceIn(0, 255)
                val b = (accB[i] * inv).roundToInt().coerceIn(0, 255)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val denoised = denoiseShadowsEdgePreserving(mergedPix, refW, refH)
        val tonedAndCrisp = applyCleanNightToneAndEdgeSharpen(denoised, refW, refH)

        return Bitmap.createBitmap(refW, refH, Bitmap.Config.ARGB_8888).apply {
            setPixels(tonedAndCrisp, 0, refW, 0, 0, refW, refH)
            if (OpticaNativeEngine.isDenoiseLoaded) {
                OpticaNativeEngine.applyChromaLumaDenoise(
                    bitmap = this,
                    chromaStrength = 0.58f,
                    lumaStrength = 0.16f,
                )
            }
        }
    }

    private fun extractLuma(pixels: IntArray): FloatArray {
        return FloatArray(pixels.size) { i ->
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            (77 * r + 150 * g + 29 * b) / 256f
        }
    }

    private fun computeMeanLuma(luma: FloatArray): Float {
        var sum = 0.0
        var count = 0
        for (i in luma.indices step 8) {
            sum += luma[i]
            count++
        }
        return (sum / count.coerceAtLeast(1)).toFloat()
    }

    private fun pickSharpestReferenceIndex(
        lumas: Array<FloatArray>,
        w: Int,
        h: Int,
    ): Int {
        if (lumas.size <= 1) return 0
        val x0 = (w * 0.25f).toInt().coerceAtLeast(1)
        val x1 = (w * 0.75f).toInt().coerceAtMost(w - 2)
        val y0 = (h * 0.25f).toInt().coerceAtLeast(1)
        val y1 = (h * 0.75f).toInt().coerceAtMost(h - 2)

        var bestIdx = 0
        var bestScore = -1.0
        for (idx in lumas.indices) {
            val luma = lumas[idx]
            var gradSum = 0.0
            for (y in y0..y1 step 2) {
                val off = y * w
                for (x in x0..x1 step 2) {
                    val gx = abs(luma[off + x + 1] - luma[off + x - 1])
                    val gy = abs(luma[off + w + x] - luma[off - w + x])
                    gradSum += gx + gy
                }
            }
            if (gradSum > bestScore) {
                bestScore = gradSum
                bestIdx = idx
            }
        }
        return bestIdx
    }

    /**
     * Two-stage coarse-to-fine zero-mean translation search (handles exposure shifts cleanly).
     * Returns (dx, dy) such that alt[y + dy, x + dx] aligns with ref[y, x].
     */
    internal fun estimateTranslation(
        refLuma: FloatArray,
        altLuma: FloatArray,
        w: Int,
        h: Int,
    ): Pair<Int, Int> {
        val targetCoarseW = 180
        val step = (w / targetCoarseW).coerceAtLeast(1)
        val cw = (w / step).coerceAtLeast(16)
        val ch = (h / step).coerceAtLeast(16)

        val refCoarse = FloatArray(cw * ch)
        val altCoarse = FloatArray(cw * ch)
        var refMean = 0f
        var altMean = 0f
        for (cy in 0 until ch) {
            val sy = (cy * step).coerceAtMost(h - 1)
            for (cx in 0 until cw) {
                val sx = (cx * step).coerceAtMost(w - 1)
                val rv = refLuma[sy * w + sx]
                val av = altLuma[sy * w + sx]
                refCoarse[cy * cw + cx] = rv
                altCoarse[cy * cw + cx] = av
                refMean += rv
                altMean += av
            }
        }
        val count = (cw * ch).toFloat()
        refMean /= count
        altMean /= count
        for (i in refCoarse.indices) {
            refCoarse[i] -= refMean
            altCoarse[i] -= altMean
        }

        val maxCoarseShift = (48 / step).coerceIn(3, 12)
        val marginX = (cw / 6).coerceAtLeast(maxCoarseShift + 2)
        val marginY = (ch / 6).coerceAtLeast(maxCoarseShift + 2)

        var bestCx = 0
        var bestCy = 0
        var bestSad = Float.MAX_VALUE

        for (dy in -maxCoarseShift..maxCoarseShift) {
            for (dx in -maxCoarseShift..maxCoarseShift) {
                var sad = 0f
                var samples = 0
                for (cy in marginY until (ch - marginY)) {
                    val rOff = cy * cw
                    val aOff = (cy + dy) * cw
                    for (cx in marginX until (cw - marginX)) {
                        sad += abs(altCoarse[aOff + cx + dx] - refCoarse[rOff + cx])
                        samples++
                    }
                }
                val avgSad = sad / samples.coerceAtLeast(1)
                if (avgSad < bestSad) {
                    bestSad = avgSad
                    bestCx = dx
                    bestCy = dy
                }
            }
        }

        // Fine local refinement at full pixel resolution
        val baseDx = bestCx * step
        val baseDy = bestCy * step
        val fineRadius = (step / 2 + 2).coerceIn(2, 6)
        val fMarginX = (w / 4).coerceAtLeast(abs(baseDx) + fineRadius + 4)
        val fMarginY = (h / 4).coerceAtLeast(abs(baseDy) + fineRadius + 4)
        val gainRatio = (refMean.coerceAtLeast(8f) / altMean.coerceAtLeast(8f)).coerceIn(0.45f, 2.2f)

        var bestDx = baseDx
        var bestDy = baseDy
        var bestFineSad = Float.MAX_VALUE

        for (dy in (baseDy - fineRadius)..(baseDy + fineRadius)) {
            for (dx in (baseDx - fineRadius)..(baseDx + fineRadius)) {
                var sad = 0f
                var samples = 0
                for (y in fMarginY until (h - fMarginY) step 4) {
                    val rOff = y * w
                    val aOff = (y + dy) * w
                    for (x in fMarginX until (w - fMarginX) step 4) {
                        sad += abs(altLuma[aOff + x + dx] * gainRatio - refLuma[rOff + x])
                        samples++
                    }
                }
                val avgSad = sad / samples.coerceAtLeast(1)
                if (avgSad < bestFineSad) {
                    bestFineSad = avgSad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    /**
     * Suppresses low-light color speckle ("grésillement") and flat shadow grain while keeping
     * edges crisp via fast 3x3 range-weighted bilateral filtering.
     */
    private fun denoiseShadowsEdgePreserving(pixels: IntArray, w: Int, h: Int): IntArray {
        val out = pixels.copyOf()
        if (w < 8 || h < 8) return out

        for (y in 1 until h - 1) {
            val rowOff = y * w
            for (x in 1 until w - 1) {
                val idx = rowOff + x
                val c = pixels[idx]
                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF
                val cLuma = (77 * cr + 150 * cg + 29 * cb) shr 8

                // Bright well-lit regions need minimal smoothing; shadow noise shrinks smoothly
                if (cLuma > 165) continue

                val rangeThresh = if (cLuma < 55) 26 else 18
                var sumR = cr * 2
                var sumG = cg * 2
                var sumB = cb * 2
                var sumW = 2

                for (ky in -1..1) {
                    val kOff = (y + ky) * w
                    for (kx in -1..1) {
                        if (kx == 0 && ky == 0) continue
                        val nc = pixels[kOff + x + kx]
                        val nr = (nc shr 16) and 0xFF
                        val ng = (nc shr 8) and 0xFF
                        val nb = nc and 0xFF
                        val nLuma = (77 * nr + 150 * ng + 29 * nb) shr 8
                        val diff = abs(nLuma - cLuma)
                        if (diff <= rangeThresh) {
                            val wPix = if (diff <= rangeThresh / 2) 2 else 1
                            sumR += nr * wPix
                            sumG += ng * wPix
                            sumB += nb * wPix
                            sumW += wPix
                        }
                    }
                }

                // Stronger blend in dark shadows, lighter blend in midtones
                val shadowStrength = ((165 - cLuma) / 145f).coerceIn(0.15f, 0.85f)
                val avgR = sumR / sumW.toFloat()
                val avgG = sumG / sumW.toFloat()
                val avgB = sumB / sumW.toFloat()

                val fr = (cr + (avgR - cr) * shadowStrength).roundToInt().coerceIn(0, 255)
                val fg = (cg + (avgG - cg) * shadowStrength).roundToInt().coerceIn(0, 255)
                val fb = (cb + (avgB - cb) * shadowStrength).roundToInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
            }
        }
        return out
    }

    /**
     * Lifts mid-shadows gently while anchoring deep blacks (< 8/255) so dark noise never blooms,
     * and applies edge-masked micro-sharpen exclusively on real contours (never flat noise).
     */
    private fun applyCleanNightToneAndEdgeSharpen(pixels: IntArray, w: Int, h: Int): IntArray {
        val lut = IntArray(256) { i ->
            val norm = i / 255.0
            val lifted = if (norm < 0.03) {
                norm * 0.95
            } else {
                val toe = ((norm - 0.03) / 0.97).coerceIn(0.0, 1.0)
                (0.0285 + toe.pow(0.84) * 0.9715).coerceIn(0.0, 1.0)
            }
            (lifted * 255.0).roundToInt().coerceIn(0, 255)
        }

        val toned = IntArray(pixels.size) { i ->
            val c = pixels[i]
            val r = lut[(c shr 16) and 0xFF]
            val g = lut[(c shr 8) and 0xFF]
            val b = lut[c and 0xFF]
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        if (w < 8 || h < 8) return toned
        val out = toned.copyOf()
        val amount = 0.24f
        for (y in 1 until h - 1) {
            val rowOff = y * w
            for (x in 1 until w - 1) {
                val idx = rowOff + x
                val c = toned[idx]
                val l = toned[idx - 1]
                val r = toned[idx + 1]
                val u = toned[idx - w]
                val d = toned[idx + w]

                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF

                val avgR = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF)) * 0.25f
                val avgG = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF)) * 0.25f
                val avgB = ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF)) * 0.25f

                val edgeEnergy = abs(cr - avgR) + abs(cg - avgG) + abs(cb - avgB)
                // Only sharpen real contours (skip low-contrast noise floor)
                if (edgeEnergy < 18f) continue

                val nr = (cr + (cr - avgR) * amount).roundToInt().coerceIn(0, 255)
                val ng = (cg + (cg - avgG) * amount).roundToInt().coerceIn(0, 255)
                val nb = (cb + (cb - avgB) * amount).roundToInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return out
    }
}

package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Computational HDR & HDR+ engine for Optica.
 *
 * - HDR (Single-frame): Linear-light highlight shoulder compression + local luminance shadow lift
 *   + micro-contrast + CA suppression.
 * - HDR+ (Multi-frame EV bracket [0 EV, -EV, +EV]): Native C++20/NEON coarse + 64px local tile
 *   alignment, ghost-rejected linear-light extended dynamic range fusion, and ACES/Filmic tone mapping.
 *   Includes an exact algorithmic Kotlin fallback for non-NDK builds and JVM unit tests.
 */
object HdrProcessor {

    private val srgbToLinearLut = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }
    private val linearToSrgbLut = IntArray(4097) { i ->
        val norm = (i / 4096.0).coerceIn(0.0, 1.0)
        (norm.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    fun applySingleFrameHdr(bitmap: Bitmap): Bitmap {
        val work = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return bitmap
        }

        if (OpticaNativeEngine.isDetailLoaded && OpticaNativeEngine.applySingleFrameHdr(work)) {
            return work
        }

        val w = work.width
        val h = work.height
        if (w < 16 || h < 16) return work

        val n = w * h
        return try {
            if (n > 8_000_000) {
                // Fast zero-huge-allocation row-by-row filmic HDR tone curve for 12–27 MP frames
                val lut = IntArray(256) { i ->
                    val lin = srgbToLinearLut[i] * 1.06f
                    val mapped = toneMapFilmic(lin).coerceIn(0f, 1f)
                    val srgb = (mapped.pow(1f / 2.2f) * 255f).roundToInt().coerceIn(0, 255)
                    srgb
                }
                val rowBuf = IntArray(w)
                for (ry in 0 until h) {
                    work.getPixels(rowBuf, 0, w, 0, ry, w, 1)
                    for (rx in 0 until w) {
                        val c = rowBuf[rx]
                        val a = c and (0xFF shl 24)
                        val r = lut[(c shr 16) and 0xFF]
                        val g = lut[(c shr 8) and 0xFF]
                        val b = lut[c and 0xFF]
                        rowBuf[rx] = a or (r shl 16) or (g shl 8) or b
                    }
                    work.setPixels(rowBuf, 0, w, 0, ry, w, 1)
                }
                work
            } else {
                val pixels = IntArray(n)
                work.getPixels(pixels, 0, w, 0, 0, w, h)

                val linRgb = FloatArray(n * 3)
                for (i in 0 until n) {
                    val c = pixels[i]
                    val p3 = i * 3
                    linRgb[p3] = srgbToLinearLut[(c shr 16) and 0xFF]
                    linRgb[p3 + 1] = srgbToLinearLut[(c shr 8) and 0xFF]
                    linRgb[p3 + 2] = srgbToLinearLut[c and 0xFF]
                }

                toneMapLinearHdrIntoPixels(linRgb, w, h, isMultiFrame = false, outPixels = pixels)
                applyCoredDetailAndCaPolish(pixels, w, h, detailStrength = 0.28f)
                work.setPixels(pixels, 0, w, 0, 0, w, h)
                work
            }
        } catch (_: OutOfMemoryError) {
            work
        } catch (_: Throwable) {
            work
        }
    }

    /**
     * Merges bracketed exposure frames `List<Pair<Bitmap, evOffset>>` into a single tone-mapped
     * high-dynamic-range ARGB_8888 Bitmap.
     */
    fun mergeHdrPlusFrames(frames: List<Pair<Bitmap, Float>>): Bitmap? {
        if (frames.isEmpty()) return null
        val refW = frames.first().first.width
        val refH = frames.first().first.height
        val valid = frames.filter { (bmp, _) -> !bmp.isRecycled && bmp.width == refW && bmp.height == refH }
        if (valid.isEmpty()) return null
        if (valid.size == 1) {
            val single = valid.first().first.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            return applySingleFrameHdr(single)
        }

        if (OpticaNativeEngine.isHdrProLoaded) {
            val proHandle = OpticaNativeEngine.createHdrProSession()
            if (proHandle > 0L) {
                try {
                    var pushed = 0
                    for ((bmp, ev) in valid) {
                        val rgbaBmp = if (bmp.config == Bitmap.Config.ARGB_8888) {
                            bmp
                        } else {
                            bmp.copy(Bitmap.Config.ARGB_8888, false)
                        }
                        if (rgbaBmp != null) {
                            if (OpticaNativeEngine.pushHdrProFrame(proHandle, rgbaBmp, ev)) {
                                pushed++
                            }
                            if (rgbaBmp !== bmp) rgbaBmp.recycle()
                        }
                    }
                    if (pushed > 0) {
                        val outBmp = Bitmap.createBitmap(refW, refH, Bitmap.Config.ARGB_8888)
                        if (OpticaNativeEngine.executeHdrProMerge(proHandle, outBmp)) {
                            return outBmp
                        }
                        outBmp.recycle()
                    }
                } finally {
                    OpticaNativeEngine.releaseHdrProSession(proHandle)
                }
            }
        }

        if (OpticaNativeEngine.isDetailLoaded) {
            val handle = OpticaNativeEngine.createHdrSession()
            if (handle > 0L) {
                try {
                    var pushed = 0
                    for ((bmp, ev) in valid) {
                        val rgbaBmp = if (bmp.config == Bitmap.Config.ARGB_8888) {
                            bmp
                        } else {
                            bmp.copy(Bitmap.Config.ARGB_8888, false)
                        }
                        if (rgbaBmp != null) {
                            if (OpticaNativeEngine.pushHdrFrame(handle, rgbaBmp, ev)) {
                                pushed++
                            }
                            if (rgbaBmp !== bmp) rgbaBmp.recycle()
                        }
                    }
                    if (pushed > 0) {
                        val outBmp = Bitmap.createBitmap(refW, refH, Bitmap.Config.ARGB_8888)
                        if (OpticaNativeEngine.executeHdrMerge(handle, outBmp)) {
                            return outBmp
                        }
                        outBmp.recycle()
                    }
                } finally {
                    OpticaNativeEngine.releaseHdrSession(handle)
                }
            }
        }

        // Full Kotlin HDR+ algorithmic fallback
        val n = refW * refH
        val framePixels = Array(valid.size) { idx ->
            IntArray(n).also { valid[idx].first.getPixels(it, 0, refW, 0, 0, refW, refH) }
        }
        val frameLuma = Array(valid.size) { idx ->
            extractLuma(framePixels[idx])
        }

        val refIdx = valid.indices.minByOrNull { abs(valid[it].second) } ?: 0
        val refPix = framePixels[refIdx]
        val refLuma = frameLuma[refIdx]

        val accR = FloatArray(n)
        val accG = FloatArray(n)
        val accB = FloatArray(n)
        val accW = FloatArray(n)

        for (i in 0 until n) {
            val rl = refLuma[i]
            val wRef = if (rl > 224f) 1f - 0.86f * smoothStep(224f, 252f, rl) else 1f
            val c = refPix[i]
            accR[i] = srgbToLinearLut[(c shr 16) and 0xFF] * wRef
            accG[i] = srgbToLinearLut[(c shr 8) and 0xFF] * wRef
            accB[i] = srgbToLinearLut[c and 0xFF] * wRef
            accW[i] = wRef
        }

        for (fIdx in valid.indices) {
            if (fIdx == refIdx) continue
            val altPix = framePixels[fIdx]
            val altLuma = frameLuma[fIdx]
            val ev = valid[fIdx].second
            val gain = computeEmpiricalGain(refLuma, altLuma, ev)
            val (dx, dy) = estimateHdrPlusTranslation(refLuma, altLuma, refW, refH)

            for (y in 0 until refH) {
                val sy = y + dy
                if (sy < 0 || sy >= refH) continue
                val rRow = y * refW
                val aRow = sy * refW
                for (x in 0 until refW) {
                    val sx = x + dx
                    if (sx < 0 || sx >= refW) continue
                    val ri = rRow + x
                    val ai = aRow + sx

                    val rl = refLuma[ri]
                    val al = altLuma[ai]
                    val diff = abs(al * gain - rl)
                    val wM = when {
                        ev < -0.15f -> {
                            if (al > 250f) 0f else {
                                val refClipped = rl >= 238f
                                if (!refClipped && diff >= 36f) 0f else {
                                    val gw = if (refClipped) 1f else if (diff <= 14f) 1f else (36f - diff) / 22f
                                    gw * (0.25f + 2.40f * smoothStep(150f, 240f, rl))
                                }
                            }
                        }
                        ev > 0.15f -> {
                            if (al > 246f || rl > 195f || diff >= 30f) 0f else {
                                val gw = if (diff <= 12f) 1f else (30f - diff) / 18f
                                gw * (0.35f + 1.85f * (1f - smoothStep(28f, 145f, rl)))
                            }
                        }
                        else -> {
                            if (diff >= 28f) 0f else if (diff <= 10f) 1f else (28f - diff) / 18f
                        }
                    }
                    if (wM <= 0f) continue

                    val ac = altPix[ai]
                    accR[ri] += srgbToLinearLut[(ac shr 16) and 0xFF] * gain * wM
                    accG[ri] += srgbToLinearLut[(ac shr 8) and 0xFF] * gain * wM
                    accB[ri] += srgbToLinearLut[ac and 0xFF] * gain * wM
                    accW[ri] += wM
                }
            }
        }

        val fusedLin = FloatArray(n * 3)
        for (i in 0 until n) {
            val inv = 1f / accW[i].coerceAtLeast(0.05f)
            val p3 = i * 3
            fusedLin[p3] = (accR[i] * inv).coerceIn(0f, 4.0f)
            fusedLin[p3 + 1] = (accG[i] * inv).coerceIn(0f, 4.0f)
            fusedLin[p3 + 2] = (accB[i] * inv).coerceIn(0f, 4.0f)
        }

        val outPixels = IntArray(n)
        toneMapLinearHdrIntoPixels(fusedLin, refW, refH, isMultiFrame = true, outPixels = outPixels)
        return Bitmap.createBitmap(refW, refH, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, refW, 0, 0, refW, refH)
        }
    }

    internal fun estimateHdrPlusTranslation(
        refLuma: FloatArray,
        altLuma: FloatArray,
        w: Int,
        h: Int,
    ): Pair<Int, Int> {
        if (w < 16 || h < 16) return 0 to 0
        val step = (w / 180).coerceAtLeast(1)
        val cw = (w / step).coerceAtLeast(16)
        val ch = (h / step).coerceAtLeast(16)

        val rc = FloatArray(cw * ch)
        val ac = FloatArray(cw * ch)
        var rMean = 0f
        var aMean = 0f
        for (cy in 0 until ch) {
            val sy = min(h - 1, cy * step)
            for (cx in 0 until cw) {
                val sx = min(w - 1, cx * step)
                val rv = refLuma[sy * w + sx]
                val av = altLuma[sy * w + sx]
                rc[cy * cw + cx] = rv
                ac[cy * cw + cx] = av
                rMean += rv
                aMean += av
            }
        }
        val cnt = (cw * ch).toFloat()
        rMean /= cnt
        aMean /= cnt
        val normScale = (rMean / max(6f, aMean)).coerceIn(0.25f, 4.0f)
        for (i in rc.indices) {
            rc[i] -= rMean
            ac[i] = (ac[i] - aMean) * normScale
        }

        val maxShift = (48 / step).coerceIn(3, 12)
        val mx = max(maxShift + 2, cw / 6)
        val my = max(maxShift + 2, ch / 6)
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE

        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sad = 0f
                var samples = 0
                for (cy in my until (ch - my)) {
                    val rOff = cy * cw
                    val aOff = (cy + dy) * cw
                    for (cx in mx until (cw - mx)) {
                        sad += abs(ac[aOff + cx + dx] - rc[rOff + cx])
                        samples++
                    }
                }
                val avg = sad / samples.coerceAtLeast(1)
                if (avg < bestSad) {
                    bestSad = avg
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return (bestDx * step) to (bestDy * step)
    }

    /**
     * Computes Camera2 integer AE compensation steps `[0, negStep, posStep]` and their approximate EV floats
     * from HAL `CONTROL_AE_COMPENSATION_RANGE` and `CONTROL_AE_COMPENSATION_STEP`.
     */
    fun computeBracketEvSteps(
        minStep: Int,
        maxStep: Int,
        stepEv: Float,
    ): List<Pair<Int, Float>> {
        val safeStep = if (stepEv > 0.01f) stepEv else (1f / 3f)
        val desiredNeg = (-2.0f / safeStep).roundToInt().coerceIn(minStep, 0)
        val desiredPos = (1.0f / safeStep).roundToInt().coerceIn(0, maxStep)
        return buildList {
            add(0 to 0f)
            if (desiredNeg < 0) add(desiredNeg to (desiredNeg * safeStep))
            if (desiredPos > 0) add(desiredPos to (desiredPos * safeStep))
        }
    }

    fun toneMapFilmic(x: Float): Float {
        if (x <= 0f) return 0f
        // Asymptotic filmic shoulder: luminous white at 1.0 (0.864) with monotonic HDR headroom through 4.0+ (0.983)
        val num = x * (2.85f * x + 0.46f)
        val den = x * (2.85f * x + 0.56f) + 0.42f
        return (num / den).coerceIn(0f, 1f)
    }

    private fun computeEmpiricalGain(
        refLuma: FloatArray,
        altLuma: FloatArray,
        evOffset: Float,
    ): Float {
        var sumR = 0.0
        var sumA = 0.0
        var cnt = 0
        for (i in refLuma.indices step 12) {
            val rl = refLuma[i]
            val al = altLuma[i]
            if (rl in 24f..218f && al in 16f..230f) {
                sumR += rl
                sumA += al
                cnt++
            }
        }
        if (cnt >= 64 && sumA > 1.0) {
            return (sumR / sumA).toFloat().coerceIn(0.22f, 4.5f)
        }
        if (abs(evOffset) > 0.05f) {
            return 2f.pow(-evOffset).coerceIn(0.22f, 4.5f)
        }
        return 1f
    }

    private fun extractLuma(pixels: IntArray): FloatArray = FloatArray(pixels.size) { i ->
        val c = pixels[i]
        (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) / 256f
    }

    private fun toneMapLinearHdrIntoPixels(
        linRgb: FloatArray,
        w: Int,
        h: Int,
        isMultiFrame: Boolean,
        outPixels: IntArray,
    ) {
        val n = w * h
        val linLuma = FloatArray(n) { i ->
            val p3 = i * 3
            0.2126f * linRgb[p3] + 0.7152f * linRgb[p3 + 1] + 0.0722f * linRgb[p3 + 2]
        }

        val dsW = max(8, w / 4)
        val dsH = max(8, h / 4)
        val ds = FloatArray(dsW * dsH)
        for (dy in 0 until dsH) {
            val sy = min(h - 1, (dy * h) / dsH)
            for (dx in 0 until dsW) {
                val sx = min(w - 1, (dx * w) / dsW)
                ds[dy * dsW + dx] = linLuma[sy * w + sx]
            }
        }
        val blurredDs = guidedSelfFilter(ds, dsW, dsH, min(dsW, dsH).div(10).coerceIn(4, 18), eps = 0.025f)

        val sxScale = (dsW - 1).toFloat() / max(1, w - 1).toFloat()
        val syScale = (dsH - 1).toFloat() / max(1, h - 1).toFloat()
        val shadowGain = if (isMultiFrame) 0.24f else 0.18f
        val hiGain = if (isMultiFrame) 0.26f else 0.18f
        // Natural linear-light saturation (prevents cheap/over-colored neon HDR look!)
        val satBase = if (isMultiFrame) 0.93f else 0.94f

        for (y in 0 until h) {
            val fyFull = y * syScale
            val iy0 = fyFull.toInt().coerceIn(0, dsH - 1)
            val iy1 = min(dsH - 1, iy0 + 1)
            val fy = fyFull - iy0
            val r0 = iy0 * dsW
            val r1 = iy1 * dsW
            val rowOff = y * w

            for (x in 0 until w) {
                val fxFull = x * sxScale
                val ix0 = fxFull.toInt().coerceIn(0, dsW - 1)
                val ix1 = min(dsW - 1, ix0 + 1)
                val fx = fxFull - ix0
                val loc = (blurredDs[r0 + ix0] * (1f - fx) + blurredDs[r0 + ix1] * fx) * (1f - fy) +
                    (blurredDs[r1 + ix0] * (1f - fx) + blurredDs[r1 + ix1] * fx) * fy

                val i = rowOff + x
                val p3 = i * 3
                val r = linRgb[p3]
                val g = linRgb[p3 + 1]
                val b = linRgb[p3 + 2]
                val lum = linLuma[i]

                // Lift shadows gently while anchoring deep blacks so grain is never amplified
                val shadowZone = (1f - smoothStep(0.03f, 0.22f, loc)) * smoothStep(0.02f, 0.08f, lum)
                val shadowMult = 1f + shadowZone * shadowGain
                val hiZone = smoothStep(0.55f, 1.45f, loc)
                val hiMult = 1f - hiZone * hiGain
                // Crisp natural local contrast only above noise floor
                val detailRatio = ((lum + 0.08f) / (loc + 0.08f)).coerceIn(0.88f, 1.15f)
                val localContrast = 1f + (detailRatio - 1f) * 0.09f

                val adaptedLum = max(1e-5f, lum * shadowMult * hiMult * localContrast)
                val mappedLum = if (isMultiFrame) {
                    toneMapFilmic(adaptedLum)
                } else {
                    ((adaptedLum * (2.35f * adaptedLum + 0.52f)) / (adaptedLum * (2.35f * adaptedLum + 0.60f) + 0.46f)).coerceIn(0f, 1f)
                }

                val lumScale = mappedLum / max(1e-5f, lum)
                // Smooth highlight & deep-shadow desaturation for Leica/GCam tonal realism
                val hiDesat = 1f - 0.28f * smoothStep(0.62f, 1.0f, mappedLum)
                val shDesat = 0.86f + 0.14f * smoothStep(0.02f, 0.22f, mappedLum)
                val satGain = satBase * hiDesat * shDesat
                val outR = (mappedLum + (r * lumScale - mappedLum) * satGain).coerceIn(0f, 1f)
                val outG = (mappedLum + (g * lumScale - mappedLum) * satGain).coerceIn(0f, 1f)
                val outB = (mappedLum + (b * lumScale - mappedLum) * satGain).coerceIn(0f, 1f)

                val sr = linearToSrgbLut[(outR * 4095f).roundToInt().coerceIn(0, 4095)]
                val sg = linearToSrgbLut[(outG * 4095f).roundToInt().coerceIn(0, 4095)]
                val sb = linearToSrgbLut[(outB * 4095f).roundToInt().coerceIn(0, 4095)]
                outPixels[i] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }
    }

    /**
     * Edge-aware luminance detail sharpening with shadow-noise coring so zoomed HDR photos
     * look crisp, natural, and grain-free without ringing halos.
     */
    private fun applyCoredDetailAndCaPolish(
        pixels: IntArray,
        w: Int,
        h: Int,
        detailStrength: Float,
    ) {
        if (w < 8 || h < 8 || pixels.size < w * h) return
        val luma = extractLuma(pixels)
        val out = pixels.copyOf()
        val amount = detailStrength.coerceIn(0f, 0.65f)
        for (y in 1 until h - 1) {
            val row = y * w
            val up = (y - 1) * w
            val dn = (y + 1) * w
            for (x in 1 until w - 1) {
                val i = row + x
                val lc = luma[i]
                // Higher noise coring threshold in deep shadows so lifted dark areas stay spotless
                val coring = if (lc < 42f) 5.2f else if (lc < 96f) 3.4f else 2.5f
                val lAvg = (luma[i - 1] + luma[i + 1] + luma[up + x] + luma[dn + x]) * 0.25f
                val hf = lc - lAvg
                val absHf = abs(hf)
                if (absHf > coring) {
                    val edgeMask = ((absHf - coring) / 14f).coerceIn(0f, 1f)
                    val delta = (hf * amount * edgeMask).coerceIn(-18f, 18f).roundToInt()
                    val c = pixels[i]
                    val r = (((c shr 16) and 0xFF) + delta).coerceIn(0, 255)
                    val g = (((c shr 8) and 0xFF) + delta).coerceIn(0, 255)
                    val b = ((c and 0xFF) + delta).coerceIn(0, 255)
                    out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        System.arraycopy(out, 0, pixels, 0, w * h)
    }

    private fun guidedSelfFilter(src: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val ii = FloatArray(n) { i -> src[i] * src[i] }
        val meanI = boxMean(src, w, h, r)
        val meanII = boxMean(ii, w, h, r)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val m = meanI[i]
            val varI = (meanII[i] - m * m).coerceAtLeast(0f)
            val ak = varI / (varI + eps)
            a[i] = ak
            b[i] = m - ak * m
        }
        val meanA = boxMean(a, w, h, r)
        val meanB = boxMean(b, w, h, r)
        return FloatArray(n) { i ->
            (meanA[i] * src[i] + meanB[i]).coerceAtLeast(0f)
        }
    }

    private fun boxMean(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        val rowPrefix = FloatArray(w + 1)
        for (y in 0 until h) {
            val off = y * w
            rowPrefix[0] = 0f
            for (x in 0 until w) rowPrefix[x + 1] = rowPrefix[x] + src[off + x]
            for (x in 0 until w) {
                val x0 = (x - r).coerceAtLeast(0)
                val x1 = (x + r).coerceAtMost(w - 1)
                tmp[off + x] = (rowPrefix[x1 + 1] - rowPrefix[x0]) / (x1 - x0 + 1).toFloat()
            }
        }
        val colPrefix = FloatArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0f
            for (y in 0 until h) colPrefix[y + 1] = colPrefix[y] + tmp[y * w + x]
            for (y in 0 until h) {
                val y0 = (y - r).coerceAtLeast(0)
                val y1 = (y + r).coerceAtMost(h - 1)
                dst[y * w + x] = (colPrefix[y1 + 1] - colPrefix[y0]) / (y1 - y0 + 1).toFloat()
            }
        }
        return dst
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

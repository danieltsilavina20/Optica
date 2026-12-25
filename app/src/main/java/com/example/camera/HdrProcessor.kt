package com.example.camera

import android.graphics.Bitmap
import com.example.camera.model.OpticaHdrMode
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
                // Fast heap-safe GCam + Leica HDR engine for 12–27 MP frames:
                // 1) Compact guided illumination map (~200 KB) for halo-free local tone mapping
                // 2) 64-row chunked strip linear-light GCam LTM + Leica color density & micro-contrast
                // 3) Dual-scale noise-cored Leica texture pass (for <= 16 MP)
                applyHighResGcamLeicaHdr(work, isMultiFrame = false)
                if (n <= 16_000_000) {
                    applyLeicaDualScaleTextureStrip(work, detailStrength = 0.24f)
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
                work.setPixels(pixels, 0, w, 0, 0, w, h)
                applyLeicaDualScaleTextureStrip(work, detailStrength = 0.26f)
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
    fun mergeHdrPlusFrames(
        frames: List<Pair<Bitmap, Float>>,
        hdrMode: OpticaHdrMode = OpticaHdrMode.HDR_PLUS,
    ): Bitmap? {
        if (frames.isEmpty()) return null
        val refW = frames.first().first.width
        val refH = frames.first().first.height
        val valid = frames.filter { (bmp, _) -> !bmp.isRecycled && bmp.width == refW && bmp.height == refH }
        if (valid.isEmpty()) return null
        if (valid.size == 1) {
            val single = valid.first().first.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            return applySingleFrameHdr(single)
        }
        val isEnhanced = hdrMode == OpticaHdrMode.ENHANCED_HDR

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
                            if (OpticaNativeEngine.isDetailLoaded) {
                                OpticaNativeEngine.enhanceDetail(outBmp, 0.22f, 0.52f)
                            }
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

        // Full Kotlin HDR+ algorithmic fallback (cap huge frames to prevent GC stalls/hangs)
        val n = refW * refH
        if (n > 4_500_000) {
            val refIdxFast = valid.indices.minByOrNull { abs(valid[it].second) } ?: 0
            val copy = valid[refIdxFast].first.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            applyHighResGcamLeicaHdr(copy, isMultiFrame = true, isEnhanced = isEnhanced)
            if (n <= 16_000_000) {
                applyLeicaDualScaleTextureStrip(copy, detailStrength = if (isEnhanced) 0.28f else 0.24f)
            }
            return copy
        }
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
        toneMapLinearHdrIntoPixels(
            linRgb = fusedLin,
            w = refW,
            h = refH,
            isMultiFrame = true,
            isEnhanced = isEnhanced,
            outPixels = outPixels,
        )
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

    /**
     * 4-tier HDR bracketing schedule tailored to `OpticaHdrMode`:
     * - OFF: no bracketing
     * - HDR: fast balanced 3-frame bracket `[0, -1.3 EV, +0.9 EV]`
     * - HDR_PLUS: rich 4-frame bracket `[0, -1.8 EV, -0.7 EV, +1.0 EV]`
     * - ENHANCED_HDR: wide 5-frame true HDR bracket `[0, -2.3 EV, -1.2 EV, +0.8 EV, +1.6 EV]`
     */
    fun computeBracketEvSteps(
        minStep: Int,
        maxStep: Int,
        stepEv: Float,
        hdrMode: OpticaHdrMode,
    ): List<Pair<Int, Float>> {
        if (hdrMode == OpticaHdrMode.OFF) return emptyList()
        val safeStep = if (stepEv > 0.01f) stepEv else (1f / 3f)
        val targets = when (hdrMode) {
            OpticaHdrMode.OFF -> return emptyList()
            OpticaHdrMode.HDR -> floatArrayOf(0f, -1.3f, 0.9f)
            OpticaHdrMode.HDR_PLUS -> floatArrayOf(0f, -1.8f, -0.7f, 1.0f)
            OpticaHdrMode.ENHANCED_HDR -> floatArrayOf(0f, -2.3f, -1.2f, 0.8f, 1.6f)
        }
        val seen = LinkedHashSet<Int>()
        val result = ArrayList<Pair<Int, Float>>(targets.size)
        for (ev in targets) {
            val step = if (ev == 0f) 0 else (ev / safeStep).roundToInt().coerceIn(minStep, maxStep)
            if (seen.add(step)) {
                result.add(step to (step * safeStep))
            }
        }
        return result
    }

    fun toneMapFilmic(x: Float): Float {
        if (x <= 0f) return 0f
        // Open, luminous middle-grey anchored filmic curve: 0.18 -> ~0.201 (+0.16 EV),
        // rich open shadows (no black crush!), silky monotonic HDR highlight roll-off past 4.0.
        val num = x * (2.40f * x + 0.36f)
        val den = x * (2.40f * x + 0.40f) + 0.56f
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
        isEnhanced: Boolean = false,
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
        val blurredDs = guidedSelfFilter(ds, dsW, dsH, min(dsW, dsH).div(10).coerceIn(4, 18), eps = 0.028f)

        val sxScale = (dsW - 1).toFloat() / max(1, w - 1).toFloat()
        val syScale = (dsH - 1).toFloat() / max(1, h - 1).toFloat()
        val evOpenGain = when {
            isEnhanced -> 1.16f
            isMultiFrame -> 1.12f
            else -> 1.09f
        }
        val shadowGain = when {
            isEnhanced -> 0.54f
            isMultiFrame -> 0.42f
            else -> 0.28f
        }
        val hiGain = when {
            isEnhanced -> 0.34f
            isMultiFrame -> 0.28f
            else -> 0.22f
        }
        val satBase = when {
            isEnhanced -> 1.02f
            isMultiFrame -> 0.99f
            else -> 0.98f
        }
        val contrastGain = if (isEnhanced) 0.22f else 0.17f
        val invHalfW = 1f / max(1f, w * 0.5f)
        val invHalfH = 1f / max(1f, h * 0.5f)

        for (y in 0 until h) {
            val fyFull = y * syScale
            val iy0 = fyFull.toInt().coerceIn(0, dsH - 1)
            val iy1 = min(dsH - 1, iy0 + 1)
            val fy = fyFull - iy0
            val r0 = iy0 * dsW
            val r1 = iy1 * dsW
            val rowOff = y * w
            val ny = (y - h * 0.5f) * invHalfH
            val ny2 = ny * ny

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

                // Gentle black anchor preserves true blacks without crushing shadow detail
                val blackToe = 1f - 0.03f * (1f - smoothStep(0.0f, 0.025f, lum))
                // Broad, natural GCam open-shadow lift across deep & mid shadows
                val shadowZone = (1f - smoothStep(0.04f, 0.28f, loc)) * smoothStep(0.006f, 0.035f, lum)
                val shadowMult = 1f + shadowZone * shadowGain
                // Smooth highlight shoulder protects skies, windows, and skin tones
                val hiZone = smoothStep(0.50f, 1.38f, loc)
                val hiMult = 1f - hiZone * hiGain
                val pxHiPull = 1f - 0.07f * smoothStep(0.68f, 1.32f, lum)

                // Edge-aware local micro-contrast gated by SNR
                val detailRatio = ((lum + 0.06f) / (loc + 0.06f)).coerceIn(0.84f, 1.24f)
                val snrGate = smoothStep(0.015f, 0.075f, lum) * (1f - 0.45f * smoothStep(0.76f, 1.0f, lum))
                val localContrast = 1f + (detailRatio - 1f) * (contrastGain * snrGate)

                val adaptedLum = max(1e-5f, lum * evOpenGain * blackToe * shadowMult * hiMult * pxHiPull * localContrast)
                val mappedLum = toneMapFilmic(adaptedLum)

                // Very subtle corner framing (<= 2.5%) so images remain airy and luminous
                val nx = (x - w * 0.5f) * invHalfW
                val vigT = (((nx * nx + ny2) - 0.72f) / 1.28f).coerceIn(0f, 1f)
                val vig = 1f - 0.025f * vigT
                val vigLum = mappedLum * vig

                val lumScale = vigLum / max(1e-5f, lum)
                var outR = r * lumScale
                var outG = g * lumScale
                var outB = b * lumScale

                val maxC = max(outR, max(outG, outB))
                val minC = min(outR, min(outG, outB))
                val chromaNorm = if (maxC > 1e-4f) (maxC - minC) / maxC else 0f
                val densityFactor = 1f - 0.018f * chromaNorm * (1f - vigLum).coerceIn(0f, 1f)
                val anchorLum = vigLum * densityFactor

                val hiDesat = 1f - 0.24f * smoothStep(0.66f, 1.0f, vigLum)
                val shDesat = 0.88f + 0.12f * smoothStep(0.015f, 0.14f, vigLum)
                val satGain = satBase * hiDesat * shDesat

                val midWarmMask = smoothStep(0.14f, 0.36f, vigLum) * (1f - smoothStep(0.62f, 0.88f, vigLum))
                outR *= (1f + 0.008f * midWarmMask)
                outB *= (1f - 0.008f * midWarmMask)

                outR = (anchorLum + (outR - anchorLum) * satGain).coerceIn(0f, 1f)
                outG = (anchorLum + (outG - anchorLum) * satGain).coerceIn(0f, 1f)
                outB = (anchorLum + (outB - anchorLum) * satGain).coerceIn(0f, 1f)

                val sr = linearToSrgbLut[(outR * 4095f).roundToInt().coerceIn(0, 4095)]
                val sg = linearToSrgbLut[(outG * 4095f).roundToInt().coerceIn(0, 4095)]
                val sb = linearToSrgbLut[(outB * 4095f).roundToInt().coerceIn(0, 4095)]
                outPixels[i] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }
    }

    /**
     * Heap-safe GCam HDR + Leica rendering engine for 12–27 MP frames in Kotlin fallback.
     * Builds a tiny ~200 KB guided illumination map once, then processes the full image in
     * 64-row strips so latency stays low and shadows stay open and luminous.
     */
    private fun applyHighResGcamLeicaHdr(
        bitmap: Bitmap,
        isMultiFrame: Boolean,
        isEnhanced: Boolean = false,
    ) {
        val w = bitmap.width
        val h = bitmap.height
        val longSide = max(w, h)
        val dsScale = min(1f, 256f / longSide.toFloat())
        val dsW = max(16, (w * dsScale).roundToInt())
        val dsH = max(16, (h * dsScale).roundToInt())

        val thumb = Bitmap.createScaledBitmap(bitmap, dsW, dsH, true)
        val thumbPix = IntArray(dsW * dsH)
        thumb.getPixels(thumbPix, 0, dsW, 0, 0, dsW, dsH)
        if (thumb !== bitmap) thumb.recycle()

        val ds = FloatArray(dsW * dsH) { i ->
            val c = thumbPix[i]
            val r = srgbToLinearLut[(c shr 16) and 0xFF]
            val g = srgbToLinearLut[(c shr 8) and 0xFF]
            val b = srgbToLinearLut[c and 0xFF]
            0.2126f * r + 0.7152f * g + 0.0722f * b
        }
        val blurredDs = guidedSelfFilter(ds, dsW, dsH, min(dsW, dsH).div(10).coerceIn(5, 16), eps = 0.026f)

        val sxScale = (dsW - 1).toFloat() / max(1, w - 1).toFloat()
        val syScale = (dsH - 1).toFloat() / max(1, h - 1).toFloat()
        val evOpenGain = when {
            isEnhanced -> 1.16f
            isMultiFrame -> 1.12f
            else -> 1.09f
        }
        val shadowGain = when {
            isEnhanced -> 0.54f
            isMultiFrame -> 0.42f
            else -> 0.28f
        }
        val hiGain = when {
            isEnhanced -> 0.34f
            isMultiFrame -> 0.28f
            else -> 0.22f
        }
        val satBase = when {
            isEnhanced -> 1.02f
            isMultiFrame -> 0.99f
            else -> 0.98f
        }
        val contrastGain = if (isEnhanced) 0.22f else 0.17f
        val invHalfW = 1f / max(1f, w * 0.5f)
        val invHalfH = 1f / max(1f, h * 0.5f)

        val stripH = 64.coerceAtMost(h)
        val stripBuf = IntArray(w * stripH)
        var yBase = 0
        while (yBase < h) {
            val rows = min(stripH, h - yBase)
            bitmap.getPixels(stripBuf, 0, w, 0, yBase, w, rows)
            for (ly in 0 until rows) {
                val y = yBase + ly
                val fyFull = y * syScale
                val iy0 = fyFull.toInt().coerceIn(0, dsH - 1)
                val iy1 = min(dsH - 1, iy0 + 1)
                val fy = fyFull - iy0
                val r0 = iy0 * dsW
                val r1 = iy1 * dsW
                val ny = (y - h * 0.5f) * invHalfH
                val ny2 = ny * ny
                val rowOff = ly * w

                for (x in 0 until w) {
                    val fxFull = x * sxScale
                    val ix0 = fxFull.toInt().coerceIn(0, dsW - 1)
                    val ix1 = min(dsW - 1, ix0 + 1)
                    val fx = fxFull - ix0
                    val loc = (blurredDs[r0 + ix0] * (1f - fx) + blurredDs[r0 + ix1] * fx) * (1f - fy) +
                        (blurredDs[r1 + ix0] * (1f - fx) + blurredDs[r1 + ix1] * fx) * fy

                    val c = stripBuf[rowOff + x]
                    val a = c and -0x1000000
                    val r = srgbToLinearLut[(c shr 16) and 0xFF]
                    val g = srgbToLinearLut[(c shr 8) and 0xFF]
                    val b = srgbToLinearLut[c and 0xFF]
                    val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b

                    val blackToe = 1f - 0.03f * (1f - smoothStep(0.0f, 0.025f, lum))
                    val shadowZone = (1f - smoothStep(0.04f, 0.28f, loc)) * smoothStep(0.006f, 0.035f, lum)
                    val shadowMult = 1f + shadowZone * shadowGain
                    val hiZone = smoothStep(0.50f, 1.38f, loc)
                    val hiMult = 1f - hiZone * hiGain
                    val pxHiPull = 1f - 0.07f * smoothStep(0.68f, 1.32f, lum)

                    val detailRatio = ((lum + 0.06f) / (loc + 0.06f)).coerceIn(0.84f, 1.24f)
                    val snrGate = smoothStep(0.015f, 0.075f, lum) * (1f - 0.45f * smoothStep(0.76f, 1.0f, lum))
                    val localContrast = 1f + (detailRatio - 1f) * (contrastGain * snrGate)

                    val adaptedLum = max(1e-5f, lum * evOpenGain * blackToe * shadowMult * hiMult * pxHiPull * localContrast)
                    val mappedLum = toneMapFilmic(adaptedLum)

                    val nx = (x - w * 0.5f) * invHalfW
                    val vigT = (((nx * nx + ny2) - 0.72f) / 1.28f).coerceIn(0f, 1f)
                    val vigLum = mappedLum * (1f - 0.025f * vigT)

                    val lumScale = vigLum / max(1e-5f, lum)
                    var outR = r * lumScale
                    var outG = g * lumScale
                    var outB = b * lumScale

                    val maxC = max(outR, max(outG, outB))
                    val minC = min(outR, min(outG, outB))
                    val chromaNorm = if (maxC > 1e-4f) (maxC - minC) / maxC else 0f
                    val anchorLum = vigLum * (1f - 0.018f * chromaNorm * (1f - vigLum).coerceIn(0f, 1f))

                    val hiDesat = 1f - 0.24f * smoothStep(0.66f, 1.0f, vigLum)
                    val shDesat = 0.88f + 0.12f * smoothStep(0.015f, 0.14f, vigLum)
                    val satGain = satBase * hiDesat * shDesat

                    val midWarmMask = smoothStep(0.14f, 0.36f, vigLum) * (1f - smoothStep(0.62f, 0.88f, vigLum))
                    outR *= (1f + 0.008f * midWarmMask)
                    outB *= (1f - 0.008f * midWarmMask)

                    outR = (anchorLum + (outR - anchorLum) * satGain).coerceIn(0f, 1f)
                    outG = (anchorLum + (outG - anchorLum) * satGain).coerceIn(0f, 1f)
                    outB = (anchorLum + (outB - anchorLum) * satGain).coerceIn(0f, 1f)

                    val sr = linearToSrgbLut[(outR * 4095f).roundToInt().coerceIn(0, 4095)]
                    val sg = linearToSrgbLut[(outG * 4095f).roundToInt().coerceIn(0, 4095)]
                    val sb = linearToSrgbLut[(outB * 4095f).roundToInt().coerceIn(0, 4095)]
                    stripBuf[rowOff + x] = a or (sr shl 16) or (sg shl 8) or sb
                }
            }
            bitmap.setPixels(stripBuf, 0, w, 0, yBase, w, rows)
            yBase += rows
        }
    }

    /**
     * Strip-buffered dual-scale (1px fine + 2px medium) Leica optical texture pass with
     * adaptive shadow-noise coring and highlight halo suppression.
     */
    private fun applyLeicaDualScaleTextureStrip(
        bitmap: Bitmap,
        detailStrength: Float,
    ) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 12 || h < 12) return
        val amount = detailStrength.coerceIn(0f, 0.55f)
        val stripH = 64.coerceAtMost(h - 4)
        val inBuf = IntArray(w * (stripH + 4))
        val outBuf = IntArray(w * stripH)
        var yBase = 2
        while (yBase < h - 2) {
            val rows = min(stripH, (h - 2) - yBase)
            bitmap.getPixels(inBuf, 0, w, 0, yBase - 2, w, rows + 4)
            for (ly in 0 until rows) {
                val o0 = ly * w
                val o1 = (ly + 1) * w
                val o2 = (ly + 2) * w
                val o3 = (ly + 3) * w
                val o4 = (ly + 4) * w
                val dstOff = ly * w
                outBuf[dstOff] = inBuf[o2]
                outBuf[dstOff + 1] = inBuf[o2 + 1]
                outBuf[dstOff + w - 2] = inBuf[o2 + w - 2]
                outBuf[dstOff + w - 1] = inBuf[o2 + w - 1]
                for (x in 2 until w - 2) {
                    val c = inBuf[o2 + x]
                    val a = c and -0x1000000
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lc = (77 * r + 150 * g + 29 * b) / 256f

                    val lAvg1 = (
                        pixelLuma(inBuf[o2 + x - 1]) + pixelLuma(inBuf[o2 + x + 1]) +
                            pixelLuma(inBuf[o1 + x]) + pixelLuma(inBuf[o3 + x])
                        ) * 0.25f
                    val lAvg2 = (
                        pixelLuma(inBuf[o2 + x - 2]) + pixelLuma(inBuf[o2 + x + 2]) +
                            pixelLuma(inBuf[o0 + x]) + pixelLuma(inBuf[o4 + x])
                        ) * 0.25f
                    val hf1 = lc - lAvg1
                    val hf2 = lc - lAvg2
                    val edgeE = max(abs(hf1), abs(hf2))
                    // Spotless shadows & flat skies, crisp optical grain-free edges
                    val coring = if (lc < 42f) 5.4f else if (lc < 96f) 3.5f else 2.3f
                    if (edgeE > coring) {
                        val edgeMask = ((edgeE - coring) / 13f).coerceIn(0f, 1f)
                        // Taper bright edge boost slightly to eliminate white ringing halos against bright skies
                        val hiHaloGuard = 1f - 0.38f * smoothStep(195f, 248f, lc)
                        val delta = ((hf1 * 0.72f + hf2 * 0.42f) * amount * edgeMask * hiHaloGuard)
                            .coerceIn(-18f, 18f)
                            .roundToInt()
                        val rr = (r + delta).coerceIn(0, 255)
                        val gg = (g + delta).coerceIn(0, 255)
                        val bb = (b + delta).coerceIn(0, 255)
                        outBuf[dstOff + x] = a or (rr shl 16) or (gg shl 8) or bb
                    } else {
                        outBuf[dstOff + x] = c
                    }
                }
            }
            bitmap.setPixels(outBuf, 0, w, 0, yBase, w, rows)
            yBase += rows
        }
    }

    private fun pixelLuma(p: Int): Float =
        (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) / 256f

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

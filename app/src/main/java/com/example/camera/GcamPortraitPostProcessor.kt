package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Pure-optical GCam-grade post-capture processor for the Portrait mode.
 *
 * Applies zero synthetic background blur: relies 100% on real lens optical depth-of-field
 * while dedicating the computational budget to post-capture image quality:
 * 1. Adaptive shadow lift & highlight roll-off (balanced HDR tone curve)
 * 2. Edge-aware luminance denoise (clean smooth areas without waxy skin)
 * 3. Subtle natural micro-contrast & detail sharpening (crisp eyes/eyelashes/hair)
 * 4. Gentle warm-neutral skin/color rendition (never over-saturated)
 * 5. Very subtle organic optical vignette to anchor the subject
 */
object GcamPortraitPostProcessor {

    fun process(
        source: Bitmap,
        isFront: Boolean = false,
        applyVignette: Boolean = true,
        lensId: String = if (isFront) "1" else "0",
        sensorProfile: TucanaSensorProfile? = null,
    ): Bitmap {
        if (source.isRecycled || source.width < 16 || source.height < 16) return source
        return try {
            val profile = sensorProfile ?: TucanaProfileManager.profileForLens(lensId)
            if (OpticaNativeEngine.isIspLoaded) {
                val work = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
                    source
                } else {
                    source.copy(Bitmap.Config.ARGB_8888, true) ?: source
                }
                val ispOk = OpticaNativeEngine.applyIspMastering(
                    bitmap = work,
                    shadowLiftParam = profile.shadowLift,
                    highlightRecoverParam = profile.highlightRecover,
                    sharpenParam = profile.sharpenAmount,
                    warmthParam = profile.warmth,
                    saturationParam = profile.saturation,
                    isFront = isFront,
                    applyVignette = applyVignette,
                )
                if (ispOk) {
                    if (OpticaNativeEngine.isDenoiseLoaded) {
                        OpticaNativeEngine.applyChromaLumaDenoise(
                            bitmap = work,
                            chromaStrength = (profile.denoiseChroma * 0.62f).coerceIn(0.28f, 0.48f),
                            lumaStrength = (profile.denoiseLuma * 0.28f).coerceIn(0.06f, 0.14f),
                        )
                    }
                    if (OpticaNativeEngine.isDetailLoaded) {
                        OpticaNativeEngine.enhanceDetail(
                            bitmap = work,
                            detailStrength = if (isFront) 0.12f else 0.18f,
                            caSuppressStrength = 0.24f,
                        )
                    }
                    return work
                }
                if (work !== source) work.recycle()
            }

            // Heap safety: avoid allocating a duplicate 100MB+ ARGB IntArray on ultra-res 108MP frames in Kotlin fallback
            val w = source.width
            val h = source.height
            if (maxOf(w, h) > 6000) return source

            val pixels = IntArray(w * h)
            source.getPixels(pixels, 0, w, 0, 0, w, h)

            processPixelsInPlace(
                pixels = pixels,
                width = w,
                height = h,
                isFront = isFront,
                applyVignette = applyVignette,
            )

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        }
    }

    /**
     * Pure JVM pixel pipeline so both Android runtime and unit tests can validate it deterministically.
     */
    internal fun processPixelsInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        isFront: Boolean = false,
        applyVignette: Boolean = true,
    ) {
        val total = width * height
        if (width < 4 || height < 4 || pixels.size < total) return

        // 1. Sample scene luma statistics for adaptive HDR tone mapping
        val hist = IntArray(256)
        val stepY = (height / 96).coerceAtLeast(1)
        val stepX = (width / 96).coerceAtLeast(1)
        var samples = 0
        var lumaSum = 0.0
        var y = 0
        while (y < height) {
            val row = y * width
            var x = 0
            while (x < width) {
                val c = pixels[row + x]
                val l = ((77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8)
                    .coerceIn(0, 255)
                hist[l]++
                lumaSum += l
                samples++
                x += stepX
            }
            y += stepY
        }
        val meanLuma = if (samples > 0) (lumaSum / (samples * 255.0)).toFloat() else 0.45f
        val p05 = percentile(hist, samples, 0.05f) / 255f
        val p95 = percentile(hist, samples, 0.95f) / 255f
        val shadowLift = ((0.38f - meanLuma).coerceAtLeast(0f) * 0.34f + (0.11f - p05).coerceAtLeast(0f) * 1.15f)
            .coerceIn(0.0f, 0.12f)
        val highlightRecover = ((p95 - 0.82f).coerceAtLeast(0f) * 0.65f + 0.06f)
            .coerceIn(0.04f, 0.20f)

        // Precompute smooth filmic GCam-inspired luminance LUT (neutral midtones, zero washout)
        val lut = FloatArray(256)
        for (i in 0..255) {
            val xNorm = i / 255f
            // Gentle shadow recovery via smooth toe lift only when truly needed
            val lifted = xNorm + shadowLift * xNorm * (1f - xNorm).pow(2.4f) * 2.5f
            // Soft highlight shoulder compression (preserves skin highlights & bright skies)
            val shoulder = if (lifted > 0.66f) {
                val t = (lifted - 0.66f) / 0.34f
                0.66f + 0.34f * (t / (1f + t * highlightRecover * 0.55f))
            } else {
                lifted
            }
            // Delicate S-curve micro-contrast faded in above deep shadows so blacks never crush
            val s = shoulder * shoulder * (3f - 2f * shoulder)
            val sWeight = 0.14f * ((shoulder - 0.14f) / 0.36f).coerceIn(0f, 1f)
            val blended = shoulder * (1f - sWeight) + s * sWeight
            lut[i] = blended.coerceIn(0f, 1f)
        }

        // 2. Build luminance plane for fast edge-aware denoise + micro-contrast sharpening
        val luma = ByteArray(total)
        for (idx in 0 until total) {
            val c = pixels[idx]
            val l = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
            luma[idx] = l.toByte()
        }

        val denoiseStrength = if (meanLuma < 0.32f) 0.56f else if (isFront) 0.42f else 0.34f
        val sharpenAmount = if (isFront) 0.28f else 0.40f
        val edgeThresh = if (meanLuma < 0.32f) 24 else 18

        // Optional lightweight local contrast anchor
        val invHalfW = 1f / (width * 0.5f)
        val invHalfH = 1f / (height * 0.5f)

        // Maintain small rolling neighbor copy so we never allocate a full duplicate ARGB buffer
        val currRow = IntArray(width)
        System.arraycopy(pixels, 0, currRow, 0, width)

        val lumaLow = ByteArray(width)
        val lumaCurr = ByteArray(width)
        val lumaNext = ByteArray(width)
        System.arraycopy(luma, 0, lumaCurr, 0, width)
        val edgeSpan = (edgeThresh * 2).toFloat()
        val invEdgeSpan = 1f / edgeSpan

        for (ry in 0 until height) {
            val rowOff = ry * width
            if (ry > 0) {
                System.arraycopy(lumaCurr, 0, lumaLow, 0, width)
                System.arraycopy(luma, rowOff, lumaCurr, 0, width)
            }
            if (ry + 1 < height) {
                System.arraycopy(luma, rowOff + width, lumaNext, 0, width)
            } else {
                System.arraycopy(lumaCurr, 0, lumaNext, 0, width)
            }
            System.arraycopy(pixels, rowOff, currRow, 0, width)

            val ny = (ry - height * 0.5f) * invHalfH
            val ny2 = ny * ny

            for (rx in 0 until width) {
                val c = currRow[rx]
                val a = c and (0xFF shl 24)
                val rIn = (c shr 16) and 0xFF
                val gIn = (c shr 8) and 0xFF
                val bIn = c and 0xFF

                val lCenter = lumaCurr[rx].toInt() and 0xFF

                // Zero-allocation edge-aware 5-tap luminance denoise & detail delta
                val lLeft = lumaCurr[if (rx > 0) rx - 1 else 0].toInt() and 0xFF
                val lRight = lumaCurr[if (rx + 1 < width) rx + 1 else width - 1].toInt() and 0xFF
                val lUp = if (ry > 0) (lumaLow[rx].toInt() and 0xFF) else lCenter
                val lDown = lumaNext[rx].toInt() and 0xFF

                var wSum = 1f
                var lSmooth = lCenter.toFloat()

                val dLeft = abs(lLeft - lCenter)
                if (dLeft < edgeSpan) {
                    val wt = (1f - dLeft * invEdgeSpan) * denoiseStrength
                    lSmooth += lLeft * wt
                    wSum += wt
                }
                val dRight = abs(lRight - lCenter)
                if (dRight < edgeSpan) {
                    val wt = (1f - dRight * invEdgeSpan) * denoiseStrength
                    lSmooth += lRight * wt
                    wSum += wt
                }
                val dUp = abs(lUp - lCenter)
                if (dUp < edgeSpan) {
                    val wt = (1f - dUp * invEdgeSpan) * denoiseStrength
                    lSmooth += lUp * wt
                    wSum += wt
                }
                val dDown = abs(lDown - lCenter)
                if (dDown < edgeSpan) {
                    val wt = (1f - dDown * invEdgeSpan) * denoiseStrength
                    lSmooth += lDown * wt
                    wSum += wt
                }
                val denoisedL = lSmooth / wSum

                // Subtle detail extraction (suppresses flat-area noise via coring)
                val lap = lCenter - 0.25f * (lLeft + lRight + lUp + lDown)
                val absLap = abs(lap)
                val sharpDelta = if (absLap > 3.2f) {
                    val gain = ((absLap - 3.2f) / 14f).coerceIn(0f, 1f) * sharpenAmount
                    (lap * gain).coerceIn(-16f, 16f)
                } else {
                    0f
                }

                // Target luminance combines tone-mapped LUT + denoise + crisp micro-detail
                val srcL = if (lCenter > 1) lCenter.toFloat() else 1f
                val targetLNorm = lut[denoisedL.toInt().coerceIn(0, 255)]
                val targetL = (targetLNorm * 255f + sharpDelta).coerceIn(0f, 255f)
                val lScale = targetL / srcL

                var rOut = rIn * lScale
                var gOut = gIn * lScale
                var bOut = bIn * lScale

                // Soft organic color rendition: preserve skin harmony without over-saturation
                val maxC = maxOf(rOut, maxOf(gOut, bOut))
                val minC = minOf(rOut, minOf(gOut, bOut))
                val chroma = maxC - minC
                val isSkinLike = rIn > gIn && gIn > bIn && (rIn - gIn) in 10..85 && (rIn - bIn) >= 18 && lCenter in 45..228
                if (isSkinLike) {
                    rOut *= 1.012f
                    gOut *= 1.004f
                    bOut *= 0.996f
                }

                // Gentle vibrance (restrained: pulls muted midtones softly, softens saturated peaks)
                val satNorm = if (maxC > 1f) chroma / maxC else 0f
                val vibranceFactor = if (isSkinLike) 1.02f else (1.06f - satNorm * 0.08f).coerceIn(0.96f, 1.06f)
                val lumOut = 0.299f * rOut + 0.587f * gOut + 0.114f * bOut
                rOut = lumOut + (rOut - lumOut) * vibranceFactor
                gOut = lumOut + (gOut - lumOut) * vibranceFactor
                bOut = lumOut + (bOut - lumOut) * vibranceFactor

                // Very subtle organic optical vignette (<= 6.5% at extreme corners)
                if (applyVignette) {
                    val nx = (rx - width * 0.5f) * invHalfW
                    val dist2 = nx * nx + ny2
                    val vigExcess = dist2 - 0.55f
                    val vig = if (vigExcess > 0f) (1f - vigExcess * 0.045f).coerceIn(0.935f, 1f) else 1f
                    rOut *= vig
                    gOut *= vig
                    bOut *= vig
                }

                val rFinal = rOut.toInt().coerceIn(0, 255)
                val gFinal = gOut.toInt().coerceIn(0, 255)
                val bFinal = bOut.toInt().coerceIn(0, 255)
                pixels[rowOff + rx] = a or (rFinal shl 16) or (gFinal shl 8) or bFinal
            }
        }
    }

    private fun percentile(hist: IntArray, total: Int, fraction: Float): Int {
        if (total <= 0) return 128
        val target = (total * fraction).toInt().coerceIn(1, total)
        var acc = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return 255
    }
}

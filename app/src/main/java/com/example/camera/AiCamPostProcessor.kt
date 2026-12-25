package com.example.camera

import android.graphics.Bitmap
import com.example.camera.model.AiCamScene
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Intelligent scene-adaptive still finishing engine for AI Cam.
 *
 * Works seamlessly alongside `liboptica_detail.so` (`applyAiSceneGrading`) and guarantees
 * tailored, realistic, magazine-grade results even when running without native libraries:
 *  - Dynamic auto-exposure / shadow-highlight balancing measured from actual image percentiles
 *  - Document paper white-balance normalization & razor-sharp text contrast
 *  - Architecture & landscape micro-clarity with clean natural sky/foliage saturation
 *  - Food subtle warm clarity and rich appetizing midtones without orange tinting
 *  - Sunset silky amber roll-off preserving cloud gradations
 *  - Low-light/night shadow-noise coring so dark areas stay velvety and clean
 */
object AiCamPostProcessor {

    data class SceneTune(
        val contrastS: Float,
        val shadowLift: Float,
        val highlightRolloff: Float,
        val satScale: Float,
        val warmthR: Float,
        val warmthB: Float,
        val clarityStrength: Float,
        val shadowCoring: Float,
    )

    fun tuneFor(scene: AiCamScene): SceneTune = when (scene) {
        AiCamScene.STANDARD -> SceneTune(
            contrastS = 0.08f, shadowLift = 0.06f, highlightRolloff = 0.14f,
            satScale = 1.00f, warmthR = 1.00f, warmthB = 1.00f,
            clarityStrength = 0.10f, shadowCoring = 5.2f,
        )
        AiCamScene.PORTRAIT -> SceneTune(
            contrastS = 0.07f, shadowLift = 0.08f, highlightRolloff = 0.18f,
            satScale = 0.98f, warmthR = 1.02f, warmthB = 0.985f,
            clarityStrength = 0.08f, shadowCoring = 5.8f,
        )
        AiCamScene.PORTRAIT_NIGHT -> SceneTune(
            contrastS = 0.07f, shadowLift = 0.10f, highlightRolloff = 0.20f,
            satScale = 0.96f, warmthR = 1.02f, warmthB = 0.98f,
            clarityStrength = 0.07f, shadowCoring = 6.8f,
        )
        AiCamScene.NIGHT -> SceneTune(
            contrastS = 0.08f, shadowLift = 0.08f, highlightRolloff = 0.22f,
            satScale = 0.96f, warmthR = 1.00f, warmthB = 1.00f,
            clarityStrength = 0.09f, shadowCoring = 7.0f,
        )
        AiCamScene.LANDSCAPE -> SceneTune(
            contrastS = 0.10f, shadowLift = 0.08f, highlightRolloff = 0.18f,
            satScale = 1.02f, warmthR = 1.00f, warmthB = 1.01f,
            clarityStrength = 0.15f, shadowCoring = 4.6f,
        )
        AiCamScene.SUNSET -> SceneTune(
            contrastS = 0.11f, shadowLift = 0.06f, highlightRolloff = 0.22f,
            satScale = 1.02f, warmthR = 1.03f, warmthB = 0.97f,
            clarityStrength = 0.11f, shadowCoring = 5.0f,
        )
        AiCamScene.ARCHITECTURE -> SceneTune(
            contrastS = 0.12f, shadowLift = 0.07f, highlightRolloff = 0.16f,
            satScale = 0.98f, warmthR = 1.00f, warmthB = 1.005f,
            clarityStrength = 0.18f, shadowCoring = 4.2f,
        )
        AiCamScene.MACRO -> SceneTune(
            contrastS = 0.10f, shadowLift = 0.06f, highlightRolloff = 0.16f,
            satScale = 1.01f, warmthR = 1.005f, warmthB = 0.995f,
            clarityStrength = 0.16f, shadowCoring = 4.6f,
        )
        AiCamScene.FOOD -> SceneTune(
            contrastS = 0.09f, shadowLift = 0.07f, highlightRolloff = 0.16f,
            satScale = 1.03f, warmthR = 1.025f, warmthB = 0.978f,
            clarityStrength = 0.13f, shadowCoring = 4.8f,
        )
        AiCamScene.DOCUMENT -> SceneTune(
            contrastS = 0.28f, shadowLift = 0.0f, highlightRolloff = 0.08f,
            satScale = 0.74f, warmthR = 1.00f, warmthB = 1.00f,
            clarityStrength = 0.24f, shadowCoring = 3.2f,
        )
    }

    /**
     * Applies intelligent scene-aware tonal balancing, adaptive backlit recovery,
     * optional document white-balance normalization, and cored optical micro-clarity.
     * Uses row buffers to stay heap-safe even on large captures.
     */
    fun applySmartScenePolish(
        bitmap: Bitmap,
        sceneOrdinal: Int,
        nativeAlreadyApplied: Boolean = false,
    ): Bitmap {
        if (bitmap.isRecycled || bitmap.config != Bitmap.Config.ARGB_8888 || !bitmap.isMutable) return bitmap
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return bitmap
        val scene = AiCamScene.entries.getOrNull(sceneOrdinal) ?: AiCamScene.STANDARD
        val tune = tuneFor(scene)

        // When native grading already ran, apply only a lighter intelligence pass for clarity & adaptive WB
        val strengthFactor = if (nativeAlreadyApplied) 0.42f else 1.0f

        try {
            // Fast sampled histogram via tiny 64x64 bitmap (1 JNI call instead of ~96 row copies)
            val hist = IntArray(64)
            var total = 0
            var rSum = 0.0
            var gSum = 0.0
            var bSum = 0.0
            var brightCount = 0
            val sw = min(64, w)
            val sh = min(64, h)
            val thumb = Bitmap.createScaledBitmap(bitmap, sw, sh, false)
            val thumbPix = IntArray(sw * sh)
            thumb.getPixels(thumbPix, 0, sw, 0, 0, sw, sh)
            if (thumb !== bitmap) thumb.recycle()
            for (i in thumbPix.indices) {
                val c = thumbPix[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) ushr 8
                hist[(lum ushr 2).coerceIn(0, 63)]++
                if (lum >= 185) {
                    rSum += r
                    gSum += g
                    bSum += b
                    brightCount++
                }
                total++
            }

            // Adaptive document paper neutralization (removes yellow lamp cast on scanned pages)
            var docWbR = 1f
            var docWbG = 1f
            var docWbB = 1f
            if (scene == AiCamScene.DOCUMENT && brightCount >= 64) {
                val mr = (rSum / brightCount).toFloat().coerceAtLeast(1f)
                val mg = (gSum / brightCount).toFloat().coerceAtLeast(1f)
                val mb = (bSum / brightCount).toFloat().coerceAtLeast(1f)
                val avg = (mr + mg + mb) / 3f
                docWbR = (avg / mr).coerceIn(0.84f, 1.18f)
                docWbG = (avg / mg).coerceIn(0.88f, 1.12f)
                docWbB = (avg / mb).coerceIn(0.84f, 1.24f)
            }

            // Detect backlit / high-contrast frames so shadows lift intelligently without flattening
            var p10 = 0
            var p90 = 63
            var acc = 0
            val t10 = (total / 10).coerceAtLeast(1)
            val t90 = ((total * 9) / 10).coerceAtLeast(1)
            for (i in 0 until 64) {
                acc += hist[i]
                if (acc >= t10) { p10 = i; break }
            }
            acc = 0
            for (i in 0 until 64) {
                acc += hist[i]
                if (acc >= t90) { p90 = i; break }
            }
            val dynamicSpan = ((p90 - p10) / 56f).coerceIn(0f, 1f)
            val extraBacklitLift = if (scene != AiCamScene.DOCUMENT && dynamicSpan >= 0.72f) 0.08f else 0f

            val shadowLift = (tune.shadowLift + extraBacklitLift) * strengthFactor
            val contrastS = tune.contrastS * strengthFactor
            val rolloff = tune.highlightRolloff * strengthFactor
            val satGain = 1f + (tune.satScale - 1f) * strengthFactor
            val wR = 1f + (tune.warmthR - 1f) * strengthFactor
            val wB = 1f + (tune.warmthB - 1f) * strengthFactor

            val toneLut = FloatArray(256) { i ->
                var v = i / 255f
                if (shadowLift > 0.001f) {
                    val shMask = (1f - v).pow(2.2f) * (v / 0.06f).coerceIn(0f, 1f)
                    v += shMask * shadowLift
                }
                if (contrastS > 0.001f) {
                    val smooth = v * v * (3f - 2f * v)
                    v += (smooth - v) * contrastS
                }
                if (rolloff > 0.001f && v > 0.64f) {
                    val hk = (v - 0.64f) / 0.36f
                    v = 0.64f + 0.36f * (hk / (1f + hk * rolloff * 1.2f))
                }
                v.coerceIn(0f, 1f)
            }

            // Chunked 64-row strip tonal mastering + adaptive WB + natural saturation (64x fewer JNI calls)
            val stripH = 64.coerceAtMost(h)
            val strip = IntArray(w * stripH)
            var ry = 0
            while (ry < h) {
                val rows = min(stripH, h - ry)
                bitmap.getPixels(strip, 0, w, 0, ry, w, rows)
                val count = w * rows
                for (idx in 0 until count) {
                    val c = strip[idx]
                    val a = c and -0x1000000
                    var r = toneLut[(c ushr 16) and 0xFF] * docWbR * wR
                    var g = toneLut[(c ushr 8) and 0xFF] * docWbG
                    var b = toneLut[c and 0xFF] * docWbB * wB
                    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    val hiDesat = 1f - 0.20f * ((luma - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    val effSat = satGain * hiDesat
                    r = luma + (r - luma) * effSat
                    g = luma + (g - luma) * effSat
                    b = luma + (b - luma) * effSat
                    val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                    strip[idx] = a or (ri shl 16) or (gi shl 8) or bi
                }
                bitmap.setPixels(strip, 0, w, 0, ry, w, rows)
                ry += rows
            }

            // Apply scene-tuned edge-aware optical clarity only when native grading did not already sharpen
            if (!nativeAlreadyApplied && tune.clarityStrength > 0.04f) {
                if (!OpticaNativeEngine.isDetailLoaded ||
                    !OpticaNativeEngine.enhanceDetail(bitmap, tune.clarityStrength, 0.35f)
                ) {
                    if (w.toLong() * h.toLong() <= 8_000_000L) {
                        applyStripBufferedSceneClarity(bitmap, tune.clarityStrength, tune.shadowCoring)
                    }
                }
            }
        } catch (_: Throwable) {
            // Keep bitmap intact under any tight memory edge case
        }
        return bitmap
    }

    private fun applyStripBufferedSceneClarity(
        bitmap: Bitmap,
        strength: Float,
        shadowCoring: Float,
    ) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return
        val amount = strength.coerceIn(0f, 0.75f)
        val stripH = 64.coerceAtMost(h)
        val inBuf = IntArray(w * (stripH + 2))
        val outBuf = IntArray(w * stripH)
        var yBase = 1
        while (yBase < h - 1) {
            val rows = min(stripH, (h - 1) - yBase)
            bitmap.getPixels(inBuf, 0, w, 0, yBase - 1, w, rows + 2)
            for (ly in 0 until rows) {
                val upOff = ly * w
                val curOff = (ly + 1) * w
                val dnOff = (ly + 2) * w
                val dstOff = ly * w
                outBuf[dstOff] = inBuf[curOff]
                outBuf[dstOff + w - 1] = inBuf[curOff + w - 1]
                for (x in 1 until w - 1) {
                    val c = inBuf[curOff + x]
                    val a = c and -0x1000000
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    val lc = (77 * r + 150 * g + 29 * b) / 256f
                    val coring = if (lc < 48f) shadowCoring else min(shadowCoring, 2.8f)
                    val lAvg = (
                        lumaOf(inBuf[curOff + x - 1]) + lumaOf(inBuf[curOff + x + 1]) +
                            lumaOf(inBuf[upOff + x]) + lumaOf(inBuf[dnOff + x])
                        ) * 0.25f
                    val hf = lc - lAvg
                    val absHf = abs(hf)
                    if (absHf > coring) {
                        val mask = ((absHf - coring) / 14f).coerceIn(0f, 1f)
                        val delta = (hf * amount * mask).coerceIn(-10f, 10f).roundToInt()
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

    private fun lumaOf(p: Int): Float =
        (77 * ((p ushr 16) and 0xFF) + 150 * ((p ushr 8) and 0xFF) + 29 * (p and 0xFF)) / 256f
}

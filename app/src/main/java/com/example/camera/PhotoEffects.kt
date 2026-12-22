package com.example.camera

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Curated editorial color-grading looks inspired by analog film stocks and
 * modern Leica/editorial photography. Each effect supplies:
 *  - a zero-overhead 4x5 [ColorMatrix] for real-time viewfinder preview
 *  - a full per-pixel finishing pass (split-toning, matte blacks, highlight
 *    roll-off, subtle vignette, and fine organic grain) for final saved photos.
 */
enum class OpticaPhotoEffect(
    val label: String,
    val subtitle: String,
    val swatchStartHex: Long,
    val swatchEndHex: Long,
    val grainAmount: Float = 0f,
    val vignetteStrength: Float = 0f,
    val matteLift: Float = 0f,
    val highlightRolloff: Float = 0f,
    val shadowTintR: Float = 0f,
    val shadowTintG: Float = 0f,
    val shadowTintB: Float = 0f,
    val highlightTintR: Float = 0f,
    val highlightTintG: Float = 0f,
    val highlightTintB: Float = 0f,
    val contrastS: Float = 0f,
    val isMonochrome: Boolean = false
) {
    ORIGINAL(
        label = "Original",
        subtitle = "Rendu naturel",
        swatchStartHex = 0xFF6E6B66L,
        swatchEndHex = 0xFF2B2A28L
    ),
    LUMINA_GOLD(
        label = "Lumina",
        subtitle = "Heure dorée soyeuse",
        swatchStartHex = 0xFFE5BE7AL,
        swatchEndHex = 0xFF6B4D2CL,
        grainAmount = 0.018f,
        vignetteStrength = 0.14f,
        matteLift = 0.035f,
        highlightRolloff = 0.18f,
        shadowTintR = 0.018f,
        shadowTintG = 0.006f,
        shadowTintB = -0.022f,
        highlightTintR = 0.055f,
        highlightTintG = 0.028f,
        highlightTintB = -0.038f,
        contrastS = 0.14f
    ),
    VELVET_NOIR(
        label = "Noir Velours",
        subtitle = "Monochrome Leica profond",
        swatchStartHex = 0xFFCFCBC2L,
        swatchEndHex = 0xFF141416L,
        grainAmount = 0.038f,
        vignetteStrength = 0.24f,
        matteLift = 0.042f,
        highlightRolloff = 0.16f,
        shadowTintR = 0.004f,
        shadowTintG = 0.003f,
        shadowTintB = 0.000f,
        highlightTintR = 0.018f,
        highlightTintG = 0.012f,
        highlightTintB = -0.006f,
        contrastS = 0.34f,
        isMonochrome = true
    ),
    PASTEL_FILM(
        label = "Argentique",
        subtitle = "Pastel doux façon Portra",
        swatchStartHex = 0xFFEBD6C4L,
        swatchEndHex = 0xFF7D837BL,
        grainAmount = 0.030f,
        vignetteStrength = 0.10f,
        matteLift = 0.058f,
        highlightRolloff = 0.22f,
        shadowTintR = 0.006f,
        shadowTintG = 0.016f,
        shadowTintB = 0.014f,
        highlightTintR = 0.042f,
        highlightTintG = 0.026f,
        highlightTintB = -0.016f,
        contrastS = 0.10f
    ),
    TEAL_CINEMA(
        label = "Cinéma",
        subtitle = "Sarcelle & ambre 35mm",
        swatchStartHex = 0xFFDF9B5EL,
        swatchEndHex = 0xFF1E4C56L,
        grainAmount = 0.026f,
        vignetteStrength = 0.22f,
        matteLift = 0.032f,
        highlightRolloff = 0.15f,
        shadowTintR = -0.042f,
        shadowTintG = 0.016f,
        shadowTintB = 0.046f,
        highlightTintR = 0.062f,
        highlightTintG = 0.018f,
        highlightTintB = -0.036f,
        contrastS = 0.26f
    ),
    SOLSTICE_WARM(
        label = "Solstice",
        subtitle = "Terracotta & soleil bas",
        swatchStartHex = 0xFFD98762L,
        swatchEndHex = 0xFF5A2C22L,
        grainAmount = 0.020f,
        vignetteStrength = 0.18f,
        matteLift = 0.028f,
        highlightRolloff = 0.14f,
        shadowTintR = 0.028f,
        shadowTintG = -0.004f,
        shadowTintB = -0.028f,
        highlightTintR = 0.058f,
        highlightTintG = 0.012f,
        highlightTintB = -0.040f,
        contrastS = 0.22f
    ),
    NORDIC_MIST(
        label = "Nordique",
        subtitle = "Éditorial froid & épuré",
        swatchStartHex = 0xFFCCD9E2L,
        swatchEndHex = 0xFF394B59L,
        grainAmount = 0.018f,
        vignetteStrength = 0.14f,
        matteLift = 0.052f,
        highlightRolloff = 0.20f,
        shadowTintR = -0.026f,
        shadowTintG = -0.004f,
        shadowTintB = 0.038f,
        highlightTintR = -0.010f,
        highlightTintG = 0.010f,
        highlightTintB = 0.028f,
        contrastS = 0.12f
    ),
    MATCHA_SOFT(
        label = "Matcha",
        subtitle = "Vert sauge & crème mat",
        swatchStartHex = 0xFFB8C49AL,
        swatchEndHex = 0xFF3C4936L,
        grainAmount = 0.024f,
        vignetteStrength = 0.12f,
        matteLift = 0.050f,
        highlightRolloff = 0.18f,
        shadowTintR = -0.020f,
        shadowTintG = 0.022f,
        shadowTintB = -0.016f,
        highlightTintR = 0.022f,
        highlightTintG = 0.032f,
        highlightTintB = -0.018f,
        contrastS = 0.10f
    ),
    MOODY_ESPRESSO(
        label = "Espresso",
        subtitle = "Contraste sombre & riche",
        swatchStartHex = 0xFFA6866BL,
        swatchEndHex = 0xFF231914L,
        grainAmount = 0.028f,
        vignetteStrength = 0.28f,
        matteLift = 0.044f,
        highlightRolloff = 0.24f,
        shadowTintR = 0.014f,
        shadowTintG = 0.000f,
        shadowTintB = -0.018f,
        highlightTintR = 0.036f,
        highlightTintG = 0.016f,
        highlightTintB = -0.012f,
        contrastS = 0.30f
    ),
    ROSE_BLOOM(
        label = "Aurore",
        subtitle = "Pêche rosée veloutée",
        swatchStartHex = 0xFFEBC0B8L,
        swatchEndHex = 0xFF6B4752L,
        grainAmount = 0.020f,
        vignetteStrength = 0.12f,
        matteLift = 0.048f,
        highlightRolloff = 0.20f,
        shadowTintR = 0.022f,
        shadowTintG = -0.008f,
        shadowTintB = 0.018f,
        highlightTintR = 0.048f,
        highlightTintG = 0.016f,
        highlightTintB = 0.014f,
        contrastS = 0.10f
    ),
    CHROME_STREET(
        label = "Chrome",
        subtitle = "Kodachrome rue moderne",
        swatchStartHex = 0xFFD25B4FL,
        swatchEndHex = 0xFF263344L,
        grainAmount = 0.032f,
        vignetteStrength = 0.20f,
        matteLift = 0.022f,
        highlightRolloff = 0.16f,
        shadowTintR = -0.018f,
        shadowTintG = 0.002f,
        shadowTintB = 0.026f,
        highlightTintR = 0.038f,
        highlightTintG = 0.018f,
        highlightTintB = -0.022f,
        contrastS = 0.36f
    )
}

object PhotoEffects {

    /**
     * Fast 4x5 [ColorMatrix] for real-time viewfinder rendering (via hardware layer paint
     * on TextureView or ColorFilter on Compose Image). Returns null for [OpticaPhotoEffect.ORIGINAL].
     */
    fun colorMatrixFor(effect: OpticaPhotoEffect): ColorMatrix? {
        if (effect == OpticaPhotoEffect.ORIGINAL) return null
        return when (effect) {
            OpticaPhotoEffect.ORIGINAL -> null
            OpticaPhotoEffect.LUMINA_GOLD -> buildGradeMatrix(
                saturation = 1.08f,
                contrast = 1.04f,
                brightness = 6f,
                rScale = 1.06f,
                gScale = 1.02f,
                bScale = 0.90f,
                rOffset = 6f,
                gOffset = 2f,
                bOffset = -6f
            )
            OpticaPhotoEffect.VELVET_NOIR -> {
                // Leica Monochrom tonal response: warm luminance weights + rich deep shadows
                val rW = 0.33f
                val gW = 0.56f
                val bW = 0.11f
                val c = 1.18f
                val t = (-0.5f * c + 0.5f) * 255f + 4f
                ColorMatrix(
                    floatArrayOf(
                        rW * c * 1.02f, gW * c * 1.02f, bW * c * 1.02f, 0f, t + 1f,
                        rW * c * 1.00f, gW * c * 1.00f, bW * c * 1.00f, 0f, t,
                        rW * c * 0.97f, gW * c * 0.97f, bW * c * 0.97f, 0f, t - 1f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }
            OpticaPhotoEffect.PASTEL_FILM -> buildGradeMatrix(
                saturation = 0.86f,
                contrast = 0.96f,
                brightness = 12f,
                rScale = 1.04f,
                gScale = 1.02f,
                bScale = 0.96f,
                rOffset = 8f,
                gOffset = 8f,
                bOffset = 5f
            )
            OpticaPhotoEffect.TEAL_CINEMA -> buildGradeMatrix(
                saturation = 0.96f,
                contrast = 1.10f,
                brightness = -2f,
                rScale = 1.03f,
                gScale = 1.00f,
                bScale = 1.04f,
                rOffset = -5f,
                gOffset = 3f,
                bOffset = 8f
            )
            OpticaPhotoEffect.SOLSTICE_WARM -> buildGradeMatrix(
                saturation = 1.06f,
                contrast = 1.08f,
                brightness = 2f,
                rScale = 1.10f,
                gScale = 0.98f,
                bScale = 0.86f,
                rOffset = 10f,
                gOffset = 1f,
                bOffset = -8f
            )
            OpticaPhotoEffect.NORDIC_MIST -> buildGradeMatrix(
                saturation = 0.72f,
                contrast = 0.98f,
                brightness = 9f,
                rScale = 0.94f,
                gScale = 0.99f,
                bScale = 1.07f,
                rOffset = -2f,
                gOffset = 4f,
                bOffset = 12f
            )
            OpticaPhotoEffect.MATCHA_SOFT -> buildGradeMatrix(
                saturation = 0.82f,
                contrast = 0.95f,
                brightness = 10f,
                rScale = 0.96f,
                gScale = 1.05f,
                bScale = 0.90f,
                rOffset = 4f,
                gOffset = 9f,
                bOffset = 2f
            )
            OpticaPhotoEffect.MOODY_ESPRESSO -> buildGradeMatrix(
                saturation = 0.78f,
                contrast = 1.14f,
                brightness = -10f,
                rScale = 1.04f,
                gScale = 0.99f,
                bScale = 0.92f,
                rOffset = 8f,
                gOffset = 4f,
                bOffset = 0f
            )
            OpticaPhotoEffect.ROSE_BLOOM -> buildGradeMatrix(
                saturation = 0.92f,
                contrast = 0.97f,
                brightness = 10f,
                rScale = 1.07f,
                gScale = 0.98f,
                bScale = 1.01f,
                rOffset = 10f,
                gOffset = 3f,
                bOffset = 6f
            )
            OpticaPhotoEffect.CHROME_STREET -> buildGradeMatrix(
                saturation = 1.12f,
                contrast = 1.16f,
                brightness = -4f,
                rScale = 1.05f,
                gScale = 1.00f,
                bScale = 0.98f,
                rOffset = 2f,
                gOffset = 0f,
                bOffset = -2f
            )
        }
    }

    /**
     * Full editorial finishing pass applied to still photos before JPEG encoding:
     * 1. Precomputed 4x5 base color grade matrix
     * 2. Soft S-curve contrast + highlight shoulder roll-off + matte black lift
     * 3. Shadow / highlight split-toning
     * 4. Gentle radial optical vignette
     * 5. Ultra-fine organic film grain (for filmic looks)
     */
    fun applyEffect(source: Bitmap, effect: OpticaPhotoEffect): Bitmap {
        if (effect == OpticaPhotoEffect.ORIGINAL) return source
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return source

        val work = if (source.config == Bitmap.Config.ARGB_8888 && source.isMutable) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        if (OpticaNativeEngine.isLut3dLoaded &&
            OpticaNativeEngine.applyPhotoEffectLut3d(work, effect.ordinal)
        ) {
            return work
        }

        val cm = colorMatrixFor(effect) ?: return work
        val m = cm.array

        // Precompute tone curve LUT (0..255 -> 0..1)
        val toneLut = FloatArray(256)
        val matte = effect.matteLift
        val rolloff = effect.highlightRolloff
        val contrastS = effect.contrastS
        for (i in 0..255) {
            var v = i / 255f
            // Soft S-curve in perceptual domain
            if (contrastS > 0.001f) {
                val smooth = v * v * (3f - 2f * v)
                v = v + (smooth - v) * contrastS
            }
            // Highlight shoulder roll-off preserves bright skies & skin highlights
            if (rolloff > 0.001f && v > 0.62f) {
                val h = (v - 0.62f) / 0.38f
                val compressed = 0.62f + 0.38f * (h / (1f + h * rolloff * 1.45f))
                v = compressed
            }
            // Subtle matte black floor lift for analog/editorial depth
            v = matte + v * (1f - matte * 1.15f)
            toneLut[i] = v.coerceIn(0f, 1f)
        }

        // Row-buffer processing keeps peak extra memory tiny even on 12MP–27MP photos
        val row = IntArray(width)
        val halfW = width * 0.5f
        val halfH = height * 0.5f
        val invRadius = 1f / max(1f, sqrt(halfW * halfW + halfH * halfH))
        val vigStrength = effect.vignetteStrength
        val grainAmt = effect.grainAmount
        val shR = effect.shadowTintR
        val shG = effect.shadowTintG
        val shB = effect.shadowTintB
        val hiR = effect.highlightTintR
        val hiG = effect.highlightTintG
        val hiB = effect.highlightTintB
        val mono = effect.isMonochrome

        // Fast deterministic hash for organic per-pixel grain (no RNG object overhead)
        val rowSeedBase = effect.ordinal * 2654435761L

        for (y in 0 until height) {
            work.getPixels(row, 0, width, 0, y, width, 1)
            val dy = (y - halfH) * invRadius
            val dy2 = dy * dy
            val ySeed = rowSeedBase xor (y.toLong() * 374761393L)

            for (x in 0 until width) {
                val p = row[x]
                val a = p and -0x1000000
                val sr = ((p ushr 16) and 0xFF).toFloat()
                val sg = ((p ushr 8) and 0xFF).toFloat()
                val sb = (p and 0xFF).toFloat()

                // Base ColorMatrix transform
                var r = m[0] * sr + m[1] * sg + m[2] * sb + m[4]
                var g = m[5] * sr + m[6] * sg + m[7] * sb + m[9]
                var b = m[10] * sr + m[11] * sg + m[12] * sb + m[14]

                // Clamp & run through precomputed S-curve / highlight roll-off / matte LUT
                r = toneLut[r.toInt().coerceIn(0, 255)]
                g = toneLut[g.toInt().coerceIn(0, 255)]
                b = toneLut[b.toInt().coerceIn(0, 255)]

                // Luminance for split-toning & grain falloff
                val luma = 0.299f * r + 0.587f * g + 0.114f * b

                // Smooth split-toning weights
                val shW = ((1f - luma).pow(1.6f))
                val hiW = (luma.pow(1.5f))
                r += shR * shW + hiR * hiW
                g += shG * shW + hiG * hiW
                b += shB * shW + hiB * hiW

                // Editorial chrome boost: deepen midtone micro-saturation without clipping skin
                if (effect == OpticaPhotoEffect.CHROME_STREET) {
                    val mx = max(r, max(g, b))
                    val mn = min(r, min(g, b))
                    val sat = mx - mn
                    val boost = 0.14f * (1f - sat) * (1f - abs(luma - 0.5f) * 1.4f).coerceAtLeast(0f)
                    r += (r - luma) * boost
                    g += (g - luma) * boost
                    b += (b - luma) * boost
                }

                // Subtle radial vignette
                if (vigStrength > 0.001f) {
                    val dx = (x - halfW) * invRadius
                    val d2 = dx * dx + dy2
                    val vig = 1f - vigStrength * ((d2 - 0.18f).coerceAtLeast(0f) * 1.25f).coerceAtMost(1f)
                    r *= vig
                    g *= vig
                    b *= vig
                }

                // Fine analog grain strongest in midtones, quiet in deep shadows/bright whites
                if (grainAmt > 0.001f) {
                    var h = ySeed xor (x.toLong() * 668265263L)
                    h = (h xor (h ushr 13)) * 1274126177L
                    val n = (((h xor (h ushr 16)) and 0xFFFFL).toFloat() / 32768f) - 1f
                    val midMask = (4f * luma * (1f - luma)).coerceIn(0.15f, 1f)
                    val gVal = n * grainAmt * midMask
                    if (mono) {
                        r += gVal
                        g += gVal
                        b += gVal
                    } else {
                        r += gVal * 1.02f
                        g += gVal * 0.96f
                        b += gVal * 0.92f
                    }
                }

                val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
                val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
                val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                row[x] = a or (ri shl 16) or (gi shl 8) or bi
            }
            work.setPixels(row, 0, width, 0, y, width, 1)
        }
        return work
    }

    private fun buildGradeMatrix(
        saturation: Float,
        contrast: Float,
        brightness: Float,
        rScale: Float,
        gScale: Float,
        bScale: Float,
        rOffset: Float,
        gOffset: Float,
        bOffset: Float
    ): ColorMatrix {
        val satMatrix = ColorMatrix().apply { setSaturation(saturation) }
        val t = (-0.5f * contrast + 0.5f) * 255f + brightness
        val grade = ColorMatrix(
            floatArrayOf(
                contrast * rScale, 0f, 0f, 0f, t + rOffset,
                0f, contrast * gScale, 0f, 0f, t + gOffset,
                0f, 0f, contrast * bScale, 0f, t + bOffset,
                0f, 0f, 0f, 1f, 0f
            )
        )
        grade.preConcat(satMatrix)
        return grade
    }
}

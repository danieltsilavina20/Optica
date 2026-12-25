package com.example.camera

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Curated professional film, camera-science, and optical rendering looks for Optica.
 *
 * - Ordinal 0: [ORIGINAL]
 * - Ordinals 1..16: 33³ 3D LUT photographic film & camera emulation models
 *   (accelerated by `liboptica_lut3d.so` with exact ordinal parity).
 * - Ordinals 17..23: Optical & studio spatial-rendering styles focused on micro-clarity,
 *   35mm halation, Black Pro-Mist diffusion, zone-system sculpting, and Orton glow.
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
    val isMonochrome: Boolean = false,
    val isOpticalRender: Boolean = false,
    val clarityStrength: Float = 0f,
    val bloomStrength: Float = 0f,
    val bloomThreshold: Float = 0.72f,
    val halationTintR: Float = 1f,
    val halationTintG: Float = 1f,
    val halationTintB: Float = 1f,
    val chromeBoost: Boolean = false,
) {
    ORIGINAL(
        label = "Original",
        subtitle = "Rendu naturel",
        swatchStartHex = 0xFF6E6B66L,
        swatchEndHex = 0xFF2B2A28L,
    ),
    // --- Ordinals 1..16: Pro Film & Camera Color Science (3D LUT parity with optica_lut3d.cpp) ---
    PORTRA_400(
        label = "Portra 400",
        subtitle = "Peaux crémeuses & ombres douces",
        swatchStartHex = 0xFFEDCFBAL,
        swatchEndHex = 0xFF696A62L,
        grainAmount = 0.024f,
        vignetteStrength = 0.10f,
        matteLift = 0.038f,
        highlightRolloff = 0.28f,
        shadowTintR = 0.004f,
        shadowTintG = 0.012f,
        shadowTintB = 0.006f,
        highlightTintR = 0.044f,
        highlightTintG = 0.026f,
        highlightTintB = -0.018f,
        contrastS = 0.14f,
    ),
    LEICA_MONOCHROM(
        label = "M11 Mono",
        subtitle = "Noir & blanc Leica profond",
        swatchStartHex = 0xFFD9D6CEL,
        swatchEndHex = 0xFF101012L,
        grainAmount = 0.032f,
        vignetteStrength = 0.22f,
        matteLift = 0.018f,
        highlightRolloff = 0.22f,
        shadowTintR = 0.002f,
        shadowTintG = 0.002f,
        shadowTintB = 0.002f,
        highlightTintR = 0.014f,
        highlightTintG = 0.012f,
        highlightTintB = 0.006f,
        contrastS = 0.42f,
        isMonochrome = true,
    ),
    CINESTILL_800T(
        label = "Cine 800T",
        subtitle = "Nuit tungstène cyan & ambre",
        swatchStartHex = 0xFFF29F5CL,
        swatchEndHex = 0xFF142E3EL,
        grainAmount = 0.030f,
        vignetteStrength = 0.22f,
        matteLift = 0.028f,
        highlightRolloff = 0.20f,
        shadowTintR = -0.044f,
        shadowTintG = 0.010f,
        shadowTintB = 0.056f,
        highlightTintR = 0.068f,
        highlightTintG = 0.018f,
        highlightTintB = -0.044f,
        contrastS = 0.28f,
    ),
    CLASSIC_CHROME(
        label = "C. Chrome",
        subtitle = "Reportage Fujifilm sobre",
        swatchStartHex = 0xFFB8C2BDL,
        swatchEndHex = 0xFF283438L,
        grainAmount = 0.022f,
        vignetteStrength = 0.16f,
        matteLift = 0.030f,
        highlightRolloff = 0.24f,
        shadowTintR = -0.018f,
        shadowTintG = 0.004f,
        shadowTintB = 0.018f,
        highlightTintR = 0.024f,
        highlightTintG = 0.018f,
        highlightTintB = -0.020f,
        contrastS = 0.26f,
        chromeBoost = true,
    ),
    HASSELBLAD_NATURAL(
        label = "HNCS Pro",
        subtitle = "Couleurs fidèles Hasselblad",
        swatchStartHex = 0xFFDAD5CDL,
        swatchEndHex = 0xFF43484CL,
        grainAmount = 0.008f,
        vignetteStrength = 0.08f,
        matteLift = 0.008f,
        highlightRolloff = 0.30f,
        shadowTintR = -0.004f,
        shadowTintG = 0.002f,
        shadowTintB = 0.006f,
        highlightTintR = 0.012f,
        highlightTintG = 0.008f,
        highlightTintB = -0.008f,
        contrastS = 0.14f,
    ),
    RICOH_POSITIVE(
        label = "GR Positive",
        subtitle = "Rue dense & contraste sec",
        swatchStartHex = 0xFFC59B78L,
        swatchEndHex = 0xFF1F2730L,
        grainAmount = 0.028f,
        vignetteStrength = 0.24f,
        matteLift = 0.014f,
        highlightRolloff = 0.18f,
        shadowTintR = -0.016f,
        shadowTintG = -0.002f,
        shadowTintB = 0.024f,
        highlightTintR = 0.026f,
        highlightTintG = 0.012f,
        highlightTintB = -0.018f,
        contrastS = 0.38f,
        chromeBoost = true,
    ),
    KODACHROME_64(
        label = "Koda 64",
        subtitle = "Diapositive chaude légendaire",
        swatchStartHex = 0xFFD96949L,
        swatchEndHex = 0xFF233042L,
        grainAmount = 0.028f,
        vignetteStrength = 0.20f,
        matteLift = 0.020f,
        highlightRolloff = 0.20f,
        shadowTintR = -0.016f,
        shadowTintG = 0.006f,
        shadowTintB = 0.020f,
        highlightTintR = 0.048f,
        highlightTintG = 0.022f,
        highlightTintB = -0.032f,
        contrastS = 0.34f,
        chromeBoost = true,
    ),
    TRI_X_400(
        label = "Tri-X 400",
        subtitle = "Grain argentique reportage",
        swatchStartHex = 0xFFBFBBB2L,
        swatchEndHex = 0xFF181818L,
        grainAmount = 0.052f,
        vignetteStrength = 0.26f,
        matteLift = 0.032f,
        highlightRolloff = 0.18f,
        shadowTintR = 0.006f,
        shadowTintG = 0.004f,
        shadowTintB = 0.000f,
        highlightTintR = 0.018f,
        highlightTintG = 0.012f,
        highlightTintB = -0.008f,
        contrastS = 0.44f,
        isMonochrome = true,
    ),
    BLEACH_BYPASS(
        label = "Bleach",
        subtitle = "Cinéma délavé haute densité",
        swatchStartHex = 0xFF9EA2A4L,
        swatchEndHex = 0xFF1C2024L,
        grainAmount = 0.034f,
        vignetteStrength = 0.24f,
        matteLift = 0.022f,
        highlightRolloff = 0.22f,
        shadowTintR = -0.018f,
        shadowTintG = 0.008f,
        shadowTintB = 0.016f,
        highlightTintR = 0.020f,
        highlightTintG = 0.018f,
        highlightTintB = -0.010f,
        contrastS = 0.42f,
    ),
    GOLDEN_HOUR(
        label = "Lumina",
        subtitle = "Heure dorée soyeuse",
        swatchStartHex = 0xFFE8BF78L,
        swatchEndHex = 0xFF694B2AL,
        grainAmount = 0.018f,
        vignetteStrength = 0.14f,
        matteLift = 0.030f,
        highlightRolloff = 0.22f,
        shadowTintR = 0.018f,
        shadowTintG = 0.006f,
        shadowTintB = -0.020f,
        highlightTintR = 0.056f,
        highlightTintG = 0.028f,
        highlightTintB = -0.038f,
        contrastS = 0.16f,
    ),
    TEAL_CINEMA(
        label = "Teal & Amber",
        subtitle = "Anamorphique 35mm",
        swatchStartHex = 0xFFE09858L,
        swatchEndHex = 0xFF194B57L,
        grainAmount = 0.026f,
        vignetteStrength = 0.22f,
        matteLift = 0.028f,
        highlightRolloff = 0.18f,
        shadowTintR = -0.042f,
        shadowTintG = 0.016f,
        shadowTintB = 0.046f,
        highlightTintR = 0.062f,
        highlightTintG = 0.018f,
        highlightTintB = -0.036f,
        contrastS = 0.28f,
    ),
    NORDIC_MIST(
        label = "Nordique",
        subtitle = "Éditorial froid & épuré",
        swatchStartHex = 0xFFCCD9E2L,
        swatchEndHex = 0xFF394B59L,
        grainAmount = 0.016f,
        vignetteStrength = 0.12f,
        matteLift = 0.046f,
        highlightRolloff = 0.22f,
        shadowTintR = -0.026f,
        shadowTintG = -0.004f,
        shadowTintB = 0.038f,
        highlightTintR = -0.010f,
        highlightTintG = 0.010f,
        highlightTintB = 0.028f,
        contrastS = 0.12f,
    ),
    MATCHA_SOFT(
        label = "Matcha",
        subtitle = "Botanique sauge & crème",
        swatchStartHex = 0xFFB8C49AL,
        swatchEndHex = 0xFF3C4936L,
        grainAmount = 0.022f,
        vignetteStrength = 0.12f,
        matteLift = 0.044f,
        highlightRolloff = 0.20f,
        shadowTintR = -0.020f,
        shadowTintG = 0.022f,
        shadowTintB = -0.016f,
        highlightTintR = 0.022f,
        highlightTintG = 0.032f,
        highlightTintB = -0.018f,
        contrastS = 0.10f,
    ),
    ESPRESSO_NOIR(
        label = "Espresso",
        subtitle = "Ombres torréfiées denses",
        swatchStartHex = 0xFFA6866BL,
        swatchEndHex = 0xFF231914L,
        grainAmount = 0.026f,
        vignetteStrength = 0.26f,
        matteLift = 0.038f,
        highlightRolloff = 0.24f,
        shadowTintR = 0.014f,
        shadowTintG = 0.000f,
        shadowTintB = -0.018f,
        highlightTintR = 0.036f,
        highlightTintG = 0.016f,
        highlightTintB = -0.012f,
        contrastS = 0.30f,
    ),
    ROSE_VELVET(
        label = "Aurore",
        subtitle = "Velours pêche rosée",
        swatchStartHex = 0xFFEBC0B8L,
        swatchEndHex = 0xFF6B4752L,
        grainAmount = 0.018f,
        vignetteStrength = 0.10f,
        matteLift = 0.042f,
        highlightRolloff = 0.22f,
        shadowTintR = 0.020f,
        shadowTintG = -0.008f,
        shadowTintB = 0.018f,
        highlightTintR = 0.046f,
        highlightTintG = 0.016f,
        highlightTintB = 0.014f,
        contrastS = 0.12f,
    ),
    EKTAR_100(
        label = "Ektar 100",
        subtitle = "Paysage vif ultra-fin",
        swatchStartHex = 0xFF5CA6D4L,
        swatchEndHex = 0xFF8C4234L,
        grainAmount = 0.014f,
        vignetteStrength = 0.14f,
        matteLift = 0.012f,
        highlightRolloff = 0.20f,
        shadowTintR = -0.014f,
        shadowTintG = -0.004f,
        shadowTintB = 0.022f,
        highlightTintR = 0.032f,
        highlightTintG = 0.010f,
        highlightTintB = -0.024f,
        contrastS = 0.28f,
        chromeBoost = true,
    ),
    // --- Ordinals 17..23: Optical & Final-Render Studio Styles ---
    PRO_CLARITY(
        label = "Clarté Pro",
        subtitle = "Micro-contraste & piqué optique",
        swatchStartHex = 0xFFCFD6DCL,
        swatchEndHex = 0xFF282F36L,
        vignetteStrength = 0.08f,
        highlightRolloff = 0.14f,
        contrastS = 0.16f,
        isOpticalRender = true,
        clarityStrength = 0.56f,
    ),
    PRO_HALATION(
        label = "Halation 35",
        subtitle = "Halo rouge-ambre argentique",
        swatchStartHex = 0xFFF28961L,
        swatchEndHex = 0xFF241A1CL,
        grainAmount = 0.022f,
        vignetteStrength = 0.18f,
        matteLift = 0.028f,
        highlightRolloff = 0.16f,
        contrastS = 0.18f,
        isOpticalRender = true,
        bloomStrength = 0.58f,
        bloomThreshold = 0.68f,
        halationTintR = 1.00f,
        halationTintG = 0.42f,
        halationTintB = 0.20f,
    ),
    PRO_DIFFUSION(
        label = "Pro-Mist ¼",
        subtitle = "Voile lumineux cinéma",
        swatchStartHex = 0xFFF3EFE6L,
        swatchEndHex = 0xFF474645L,
        grainAmount = 0.014f,
        vignetteStrength = 0.10f,
        matteLift = 0.042f,
        highlightRolloff = 0.20f,
        contrastS = 0.10f,
        isOpticalRender = true,
        bloomStrength = 0.42f,
        bloomThreshold = 0.64f,
        halationTintR = 1.00f,
        halationTintG = 0.96f,
        halationTintB = 0.89f,
    ),
    PRO_HIGH_KEY(
        label = "High Key",
        subtitle = "Studio aérien lumineux",
        swatchStartHex = 0xFFF7F6F2L,
        swatchEndHex = 0xFFB8BCC2L,
        vignetteStrength = 0.03f,
        matteLift = 0.038f,
        highlightRolloff = 0.24f,
        contrastS = 0.08f,
        isOpticalRender = true,
        clarityStrength = 0.18f,
        bloomStrength = 0.18f,
        bloomThreshold = 0.72f,
        halationTintR = 1.00f,
        halationTintG = 0.99f,
        halationTintB = 0.97f,
    ),
    PRO_LOW_KEY(
        label = "Low Key",
        subtitle = "Clair-obscur sculpté",
        swatchStartHex = 0xFF8C867EL,
        swatchEndHex = 0xFF0A0A0CL,
        vignetteStrength = 0.36f,
        matteLift = 0.008f,
        highlightRolloff = 0.14f,
        contrastS = 0.40f,
        isOpticalRender = true,
        clarityStrength = 0.38f,
    ),
    PRO_SILVER_GELATIN(
        label = "Argent pur",
        subtitle = "Tirage baryté haute acutance",
        swatchStartHex = 0xFFE8E6E1L,
        swatchEndHex = 0xFF17181AL,
        grainAmount = 0.028f,
        vignetteStrength = 0.18f,
        matteLift = 0.020f,
        highlightRolloff = 0.22f,
        contrastS = 0.36f,
        isMonochrome = true,
        isOpticalRender = true,
        clarityStrength = 0.52f,
    ),
    PRO_ORTON_GLOW(
        label = "Orton Glow",
        subtitle = "Netteté & lueur veloutée",
        swatchStartHex = 0xFFE8DFD3L,
        swatchEndHex = 0xFF45403AL,
        vignetteStrength = 0.14f,
        matteLift = 0.020f,
        highlightRolloff = 0.20f,
        contrastS = 0.18f,
        isOpticalRender = true,
        clarityStrength = 0.32f,
        bloomStrength = 0.34f,
        bloomThreshold = 0.56f,
        halationTintR = 1.00f,
        halationTintG = 0.95f,
        halationTintB = 0.88f,
    ),
    ;

    companion object {
        const val MAX_NATIVE_LUT_ORDINAL: Int = 16
    }
}

object PhotoEffects {

    /**
     * Fast 4x5 [ColorMatrix] for real-time viewfinder rendering (via hardware layer paint
     * on TextureView or ColorFilter on Compose Image). Returns null for [OpticaPhotoEffect.ORIGINAL].
     */
    fun colorMatrixFor(effect: OpticaPhotoEffect): ColorMatrix? = when (effect) {
        OpticaPhotoEffect.ORIGINAL -> null
        OpticaPhotoEffect.PORTRA_400 -> buildGradeMatrix(0.90f, 0.99f, 8f, 1.03f, 1.01f, 0.95f, 4f, 2.5f, 0.5f)
        OpticaPhotoEffect.LEICA_MONOCHROM -> buildMonoMatrix(0.31f, 0.58f, 0.11f, 1.22f, 3f, 0.5f, 0f, -0.5f)
        OpticaPhotoEffect.CINESTILL_800T -> buildGradeMatrix(1.02f, 1.12f, 1f, 0.98f, 1.01f, 1.10f, -3.5f, 1f, 7.5f)
        OpticaPhotoEffect.CLASSIC_CHROME -> buildGradeMatrix(0.78f, 1.10f, 1f, 0.99f, 1.01f, 0.96f, -1f, 1.5f, 3f)
        OpticaPhotoEffect.HASSELBLAD_NATURAL -> buildGradeMatrix(0.98f, 1.04f, 3.5f, 1.01f, 1.00f, 0.99f, 1f, 0.5f, -0.5f)
        OpticaPhotoEffect.RICOH_POSITIVE -> buildGradeMatrix(1.10f, 1.18f, -2.5f, 1.04f, 1.00f, 0.98f, 1.5f, -0.5f, -1.5f)
        OpticaPhotoEffect.KODACHROME_64 -> buildGradeMatrix(1.12f, 1.15f, -2f, 1.07f, 0.99f, 0.92f, 4f, 0.5f, -3.5f)
        OpticaPhotoEffect.TRI_X_400 -> buildMonoMatrix(0.31f, 0.58f, 0.11f, 1.26f, 2f, 1f, 0f, -1f)
        OpticaPhotoEffect.BLEACH_BYPASS -> buildGradeMatrix(0.42f, 1.24f, -1.5f, 0.98f, 1.01f, 0.99f, -1.5f, 1f, 2f)
        OpticaPhotoEffect.GOLDEN_HOUR -> buildGradeMatrix(1.06f, 1.05f, 5.5f, 1.06f, 1.02f, 0.89f, 5f, 2f, -5.5f)
        OpticaPhotoEffect.TEAL_CINEMA -> buildGradeMatrix(0.96f, 1.10f, -1f, 1.03f, 1.00f, 1.04f, -4.5f, 2.5f, 7f)
        OpticaPhotoEffect.NORDIC_MIST -> buildGradeMatrix(0.72f, 0.99f, 8.5f, 0.94f, 0.99f, 1.07f, -1.5f, 3.5f, 10.5f)
        OpticaPhotoEffect.MATCHA_SOFT -> buildGradeMatrix(0.84f, 0.96f, 9f, 0.96f, 1.05f, 0.90f, 3.5f, 7.5f, 1.5f)
        OpticaPhotoEffect.ESPRESSO_NOIR -> buildGradeMatrix(0.78f, 1.14f, -7f, 1.04f, 0.99f, 0.92f, 6.5f, 3.5f, 0f)
        OpticaPhotoEffect.ROSE_VELVET -> buildGradeMatrix(0.92f, 0.98f, 9f, 1.06f, 0.98f, 1.01f, 8.5f, 3f, 5.5f)
        OpticaPhotoEffect.EKTAR_100 -> buildGradeMatrix(1.16f, 1.12f, 1.5f, 1.05f, 1.01f, 1.02f, 2f, 0f, -1.5f)
        // --- Optical & studio rendering previews ---
        OpticaPhotoEffect.PRO_CLARITY -> buildGradeMatrix(0.96f, 1.10f, 0f, 1.00f, 1.00f, 1.00f, 0f, 0f, 0f)
        OpticaPhotoEffect.PRO_HALATION -> buildGradeMatrix(0.96f, 1.08f, -2f, 1.02f, 1.00f, 0.98f, 2f, 0f, -1f)
        OpticaPhotoEffect.PRO_DIFFUSION -> buildGradeMatrix(0.94f, 0.94f, 8f, 1.01f, 1.00f, 0.99f, 4f, 3f, 2f)
        OpticaPhotoEffect.PRO_HIGH_KEY -> buildGradeMatrix(0.88f, 0.96f, 24f, 1.01f, 1.01f, 1.02f, 6f, 6f, 6f)
        OpticaPhotoEffect.PRO_LOW_KEY -> buildGradeMatrix(0.86f, 1.24f, -24f, 1.01f, 1.00f, 0.99f, -4f, -4f, -4f)
        OpticaPhotoEffect.PRO_SILVER_GELATIN -> buildMonoMatrix(0.28f, 0.59f, 0.13f, 1.24f, 2f, 0f, 0f, 0f)
        OpticaPhotoEffect.PRO_ORTON_GLOW -> buildGradeMatrix(0.98f, 1.06f, 4f, 1.01f, 1.01f, 0.99f, 2f, 1f, 0f)
    }

    /**
     * Full finishing pass applied to still photos before JPEG encoding.
     * Color-grade looks (ordinals 1..16) use native `liboptica_lut3d.so` when loaded;
     * optical/rendering-result styles (ordinals 17..23) run spatial bloom/halation,
     * edge-aware micro-clarity, and zone-system tone mapping passes.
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

        if (!effect.isOpticalRender &&
            effect.ordinal in 1..OpticaPhotoEffect.MAX_NATIVE_LUT_ORDINAL &&
            OpticaNativeEngine.isLut3dLoaded &&
            OpticaNativeEngine.applyPhotoEffectLut3d(work, effect.ordinal)
        ) {
            return work
        }

        val cm = colorMatrixFor(effect) ?: return work
        val m = cm.array

        val bloomField: FloatArray?
        val bloomW: Int
        val bloomH: Int
        if (effect.bloomStrength > 0.01f && width >= 16 && height >= 16) {
            val scale = min(1f, 320f / max(width, height).toFloat())
            bloomW = (width * scale).roundToInt().coerceAtLeast(12)
            bloomH = (height * scale).roundToInt().coerceAtLeast(12)
            bloomField = buildBrightPassBloomField(
                bitmap = work,
                bw = bloomW,
                bh = bloomH,
                threshold = effect.bloomThreshold,
                blurPasses = if (effect == OpticaPhotoEffect.PRO_HALATION || effect == OpticaPhotoEffect.PRO_DIFFUSION) 3 else 2,
                radius = if (effect == OpticaPhotoEffect.PRO_DIFFUSION) 4 else 3,
            )
        } else {
            bloomField = null
            bloomW = 0
            bloomH = 0
        }

        val toneLut = FloatArray(256)
        val matte = effect.matteLift
        val rolloff = effect.highlightRolloff
        val contrastS = effect.contrastS
        for (i in 0..255) {
            var v = i / 255f
            if (contrastS > 0.001f) {
                val smooth = v * v * (3f - 2f * v)
                v += (smooth - v) * contrastS
            }
            if (rolloff > 0.001f && v > 0.62f) {
                val h = (v - 0.62f) / 0.38f
                v = 0.62f + 0.38f * (h / (1f + h * rolloff * 1.45f))
            }
            v = matte + v * (1f - matte * 1.15f)
            toneLut[i] = v.coerceIn(0f, 1f)
        }

        val halfW = width * 0.5f
        val halfH = height * 0.5f
        val invRadius = 1f / max(1f, sqrt(halfW * halfW + halfH * halfH))
        val vigStrength = effect.vignetteStrength
        val grainAmt = effect.grainAmount
        val shR = effect.shadowTintR; val shG = effect.shadowTintG; val shB = effect.shadowTintB
        val hiR = effect.highlightTintR; val hiG = effect.highlightTintG; val hiB = effect.highlightTintB
        val mono = effect.isMonochrome
        val useChromeBoost = effect.chromeBoost
        val bloomAmt = effect.bloomStrength
        val halR = effect.halationTintR; val halG = effect.halationTintG; val halB = effect.halationTintB
        val rowSeedBase = effect.ordinal * 2654435761L

        val stripH = 64.coerceAtMost(height)
        val stripBuf = IntArray(width * stripH)
        val bxScale = if (bloomW > 1) (bloomW - 1).toFloat() / max(1, width - 1).toFloat() else 0f
        val byScale = if (bloomH > 1) (bloomH - 1).toFloat() / max(1, height - 1).toFloat() else 0f

        var yBase = 0
        while (yBase < height) {
            val rows = min(stripH, height - yBase)
            work.getPixels(stripBuf, 0, width, 0, yBase, width, rows)
            for (ly in 0 until rows) {
                val y = yBase + ly
                val rowOff = ly * width
                val dy = (y - halfH) * invRadius
                val dy2 = dy * dy
                val ySeed = rowSeedBase xor (y.toLong() * 374761393L)

                val byF = y * byScale
                val by0 = byF.toInt().coerceIn(0, max(0, bloomH - 1))
                val by1 = min(max(0, bloomH - 1), by0 + 1)
                val bfy = byF - by0

                for (x in 0 until width) {
                    val p = stripBuf[rowOff + x]
                    val a = p and -0x1000000
                    val sr = ((p ushr 16) and 0xFF).toFloat()
                    val sg = ((p ushr 8) and 0xFF).toFloat()
                    val sb = (p and 0xFF).toFloat()

                    var r = m[0] * sr + m[1] * sg + m[2] * sb + m[4]
                    var g = m[5] * sr + m[6] * sg + m[7] * sb + m[9]
                    var b = m[10] * sr + m[11] * sg + m[12] * sb + m[14]

                    r = toneLut[r.toInt().coerceIn(0, 255)]
                    g = toneLut[g.toInt().coerceIn(0, 255)]
                    b = toneLut[b.toInt().coerceIn(0, 255)]

                    val luma = 0.299f * r + 0.587f * g + 0.114f * b

                    if (shR != 0f || shG != 0f || shB != 0f || hiR != 0f || hiG != 0f || hiB != 0f) {
                        val shW = (1f - luma).pow(1.65f)
                        val hiW = luma.pow(1.50f)
                        r += shR * shW + hiR * hiW
                        g += shG * shW + hiG * hiW
                        b += shB * shW + hiB * hiW
                    }

                    if (bloomField != null && bloomAmt > 0.01f) {
                        val bxF = x * bxScale
                        val bx0 = bxF.toInt().coerceIn(0, bloomW - 1)
                        val bx1 = min(bloomW - 1, bx0 + 1)
                        val bfx = bxF - bx0
                        val bTop = bloomField[by0 * bloomW + bx0] * (1f - bfx) + bloomField[by0 * bloomW + bx1] * bfx
                        val bBot = bloomField[by1 * bloomW + bx0] * (1f - bfx) + bloomField[by1 * bloomW + bx1] * bfx
                        val glow = (bTop * (1f - bfy) + bBot * bfy) * bloomAmt
                        if (glow > 0.002f) {
                            val gr = (glow * halR).coerceAtMost(0.85f)
                            val gg = (glow * halG).coerceAtMost(0.85f)
                            val gb = (glow * halB).coerceAtMost(0.85f)
                            r = 1f - (1f - r.coerceIn(0f, 1f)) * (1f - gr)
                            g = 1f - (1f - g.coerceIn(0f, 1f)) * (1f - gg)
                            b = 1f - (1f - b.coerceIn(0f, 1f)) * (1f - gb)
                        }
                    }

                    if (useChromeBoost) {
                        val mx = max(r, max(g, b))
                        val mn = min(r, min(g, b))
                        val sat = mx - mn
                        val boost = 0.14f * (1f - sat) * (1f - abs(luma - 0.5f) * 1.4f).coerceAtLeast(0f)
                        r += (r - luma) * boost
                        g += (g - luma) * boost
                        b += (b - luma) * boost
                    }

                    if (vigStrength > 0.001f) {
                        val dx = (x - halfW) * invRadius
                        val d2 = dx * dx + dy2
                        val vig = 1f - vigStrength * ((d2 - 0.18f).coerceAtLeast(0f) * 1.25f).coerceAtMost(1f)
                        r *= vig
                        g *= vig
                        b *= vig
                    }

                    if (grainAmt > 0.001f) {
                        var h = ySeed xor (x.toLong() * 668265263L)
                        h = (h xor (h ushr 13)) * 1274126177L
                        val n = (((h xor (h ushr 16)) and 0xFFFFL).toFloat() / 32768f) - 1f
                        val midMask = (4f * luma * (1f - luma)).coerceIn(0.15f, 1f)
                        val gVal = n * grainAmt * midMask
                        if (mono) {
                            r += gVal; g += gVal; b += gVal
                        } else {
                            r += gVal * 1.02f; g += gVal * 0.96f; b += gVal * 0.92f
                        }
                    }

                    val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                    stripBuf[rowOff + x] = a or (ri shl 16) or (gi shl 8) or bi
                }
            }
            work.setPixels(stripBuf, 0, width, 0, yBase, width, rows)
            yBase += rows
        }

        if (effect.clarityStrength > 0.01f && width >= 16 && height >= 16) {
            if (!OpticaNativeEngine.isDetailLoaded ||
                !OpticaNativeEngine.enhanceDetail(work, effect.clarityStrength, 0.35f)
            ) {
                if (width.toLong() * height.toLong() <= 12_000_000L) {
                    applyRowBufferedClarity(work, effect.clarityStrength)
                }
            }
        }

        return work
    }

    private fun buildBrightPassBloomField(
        bitmap: Bitmap,
        bw: Int,
        bh: Int,
        threshold: Float,
        blurPasses: Int,
        radius: Int,
    ): FloatArray {
        val small = Bitmap.createScaledBitmap(bitmap, bw, bh, true)
        val pix = IntArray(bw * bh)
        small.getPixels(pix, 0, bw, 0, 0, bw, bh)
        if (small !== bitmap) small.recycle()

        val denom = (1f - threshold).coerceAtLeast(0.08f)
        var field = FloatArray(bw * bh) { i ->
            val c = pix[i]
            val r = ((c ushr 16) and 0xFF) / 255f
            val g = ((c ushr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val t = ((luma - threshold) / denom).coerceIn(0f, 1f)
            t * t
        }
        val tmp = FloatArray(bw * bh)
        repeat(blurPasses) {
            for (y in 0 until bh) {
                val off = y * bw
                for (x in 0 until bw) {
                    var sum = 0f
                    var cnt = 0
                    val x0 = max(0, x - radius)
                    val x1 = min(bw - 1, x + radius)
                    for (kx in x0..x1) {
                        sum += field[off + kx]
                        cnt++
                    }
                    tmp[off + x] = sum / cnt.toFloat()
                }
            }
            val next = FloatArray(bw * bh)
            for (y in 0 until bh) {
                val y0 = max(0, y - radius)
                val y1 = min(bh - 1, y + radius)
                for (x in 0 until bw) {
                    var sum = 0f
                    var cnt = 0
                    for (ky in y0..y1) {
                        sum += tmp[ky * bw + x]
                        cnt++
                    }
                    next[y * bw + x] = sum / cnt.toFloat()
                }
            }
            field = next
        }
        return field
    }

    private fun applyRowBufferedClarity(bitmap: Bitmap, strength: Float) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return
        val amount = strength.coerceIn(0f, 0.85f)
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
                    val lAvg = (
                        lumaOf(inBuf[curOff + x - 1]) + lumaOf(inBuf[curOff + x + 1]) +
                            lumaOf(inBuf[upOff + x]) + lumaOf(inBuf[dnOff + x])
                        ) * 0.25f
                    val hf = lc - lAvg
                    val absHf = abs(hf)
                    if (absHf > 2.6f) {
                        val edgeMask = ((absHf - 2.6f) / 14f).coerceIn(0f, 1f)
                        val delta = (hf * amount * edgeMask).coerceIn(-20f, 20f).roundToInt()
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

    private fun buildMonoMatrix(
        rW: Float,
        gW: Float,
        bW: Float,
        contrast: Float,
        brightness: Float,
        rOff: Float,
        gOff: Float,
        bOff: Float,
    ): ColorMatrix {
        val t = (-0.5f * contrast + 0.5f) * 255f + brightness
        return ColorMatrix(
            floatArrayOf(
                rW * contrast, gW * contrast, bW * contrast, 0f, t + rOff,
                rW * contrast, gW * contrast, bW * contrast, 0f, t + gOff,
                rW * contrast, gW * contrast, bW * contrast, 0f, t + bOff,
                0f, 0f, 0f, 1f, 0f,
            )
        )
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
        bOffset: Float,
    ): ColorMatrix {
        val satMatrix = ColorMatrix().apply { setSaturation(saturation) }
        val t = (-0.5f * contrast + 0.5f) * 255f + brightness
        val grade = ColorMatrix(
            floatArrayOf(
                contrast * rScale, 0f, 0f, 0f, t + rOffset,
                0f, contrast * gScale, 0f, 0f, t + gOffset,
                0f, 0f, contrast * bScale, 0f, t + bOffset,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        grade.preConcat(satMatrix)
        return grade
    }
}

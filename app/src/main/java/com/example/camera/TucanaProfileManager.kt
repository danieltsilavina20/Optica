package com.example.camera

import android.content.Context
import org.json.JSONObject

/**
 * Per-sensor calibration parameters tailored to Xiaomi Mi Note 10 / CC9 Pro (`tucana`).
 * Loaded lazily from `assets/optica_tucana_profiles.json` with safe built-in defaults
 * so JVM unit tests and fallback environments behave deterministically.
 */
data class TucanaSensorProfile(
    val lensId: String,
    val label: String,
    val focalEquivMm: Int = 25,
    val shadowLift: Float = 0.14f,
    val highlightRecover: Float = 0.18f,
    val denoiseLuma: Float = 0.30f,
    val denoiseChroma: Float = 0.58f,
    val sharpenAmount: Float = 0.38f,
    val warmth: Float = 1.01f,
    val saturation: Float = 1.03f,
    val bokehGain: Float = 1.00f,
)

object TucanaProfileManager {

    private val defaultProfiles: Map<String, TucanaSensorProfile> = mapOf(
        "0" to TucanaSensorProfile(
            lensId = "0",
            label = "Wide 108MP (Samsung S5KHMX)",
            focalEquivMm = 25,
            shadowLift = 0.14f,
            highlightRecover = 0.18f,
            denoiseLuma = 0.30f,
            denoiseChroma = 0.58f,
            sharpenAmount = 0.38f,
            warmth = 1.01f,
            saturation = 1.03f,
            bokehGain = 1.00f,
        ),
        "1" to TucanaSensorProfile(
            lensId = "1",
            label = "Front 32MP (Samsung S5KGD1)",
            focalEquivMm = 24,
            shadowLift = 0.16f,
            highlightRecover = 0.16f,
            denoiseLuma = 0.38f,
            denoiseChroma = 0.64f,
            sharpenAmount = 0.28f,
            warmth = 1.015f,
            saturation = 1.00f,
            bokehGain = 0.92f,
        ),
        "2" to TucanaSensorProfile(
            lensId = "2",
            label = "Tele 2x 12MP (Samsung S5K2L7)",
            focalEquivMm = 50,
            shadowLift = 0.13f,
            highlightRecover = 0.16f,
            denoiseLuma = 0.32f,
            denoiseChroma = 0.56f,
            sharpenAmount = 0.42f,
            warmth = 1.008f,
            saturation = 1.04f,
            bokehGain = 1.18f,
        ),
        "3" to TucanaSensorProfile(
            lensId = "3",
            label = "UltraWide 20MP (Sony IMX350)",
            focalEquivMm = 16,
            shadowLift = 0.15f,
            highlightRecover = 0.19f,
            denoiseLuma = 0.36f,
            denoiseChroma = 0.66f,
            sharpenAmount = 0.40f,
            warmth = 0.995f,
            saturation = 1.05f,
            bokehGain = 0.80f,
        ),
        "4" to TucanaSensorProfile(
            lensId = "4",
            label = "Macro 2MP (GC02M1)",
            focalEquivMm = 28,
            shadowLift = 0.18f,
            highlightRecover = 0.14f,
            denoiseLuma = 0.42f,
            denoiseChroma = 0.72f,
            sharpenAmount = 0.46f,
            warmth = 1.00f,
            saturation = 1.06f,
            bokehGain = 1.05f,
        ),
        "5" to TucanaSensorProfile(
            lensId = "5",
            label = "Tele 5x 5MP OIS (OV08A10)",
            focalEquivMm = 94,
            shadowLift = 0.14f,
            highlightRecover = 0.17f,
            denoiseLuma = 0.38f,
            denoiseChroma = 0.68f,
            sharpenAmount = 0.44f,
            warmth = 1.004f,
            saturation = 1.02f,
            bokehGain = 1.24f,
        ),
    )

    @Volatile
    private var loadedProfiles: Map<String, TucanaSensorProfile> = defaultProfiles

    @Volatile
    private var initialized: Boolean = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            runCatching {
                val jsonText = context.assets.open("optica_tucana_profiles.json").bufferedReader().use { it.readText() }
                val root = JSONObject(jsonText)
                val sensors = root.optJSONObject("sensors")
                if (sensors != null) {
                    val parsed = LinkedHashMap<String, TucanaSensorProfile>(defaultProfiles)
                    val keys = sensors.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        val obj = sensors.optJSONObject(id) ?: continue
                        val fallback = defaultProfiles[id] ?: defaultProfiles.getValue("0")
                        parsed[id] = TucanaSensorProfile(
                            lensId = id,
                            label = obj.optString("label", fallback.label),
                            focalEquivMm = obj.optInt("focalEquivMm", fallback.focalEquivMm),
                            shadowLift = obj.optDouble("shadowLift", fallback.shadowLift.toDouble()).toFloat(),
                            highlightRecover = obj.optDouble("highlightRecover", fallback.highlightRecover.toDouble()).toFloat(),
                            denoiseLuma = obj.optDouble("denoiseLuma", fallback.denoiseLuma.toDouble()).toFloat(),
                            denoiseChroma = obj.optDouble("denoiseChroma", fallback.denoiseChroma.toDouble()).toFloat(),
                            sharpenAmount = obj.optDouble("sharpenAmount", fallback.sharpenAmount.toDouble()).toFloat(),
                            warmth = obj.optDouble("warmth", fallback.warmth.toDouble()).toFloat(),
                            saturation = obj.optDouble("saturation", fallback.saturation.toDouble()).toFloat(),
                            bokehGain = obj.optDouble("bokehGain", fallback.bokehGain.toDouble()).toFloat(),
                        )
                    }
                    loadedProfiles = parsed
                }
            }
            initialized = true
        }
    }

    fun profileForLens(lensId: String): TucanaSensorProfile {
        return loadedProfiles[lensId] ?: defaultProfiles[lensId] ?: defaultProfiles.getValue("0")
    }

    fun allProfiles(): Map<String, TucanaSensorProfile> = loadedProfiles
}

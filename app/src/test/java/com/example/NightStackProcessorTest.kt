package com.example

import com.example.camera.NightStackProcessor
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class NightStackProcessorTest {

    @Test
    fun `estimateTranslation recovers handheld shift across exposure gain difference`() {
        val w = 360
        val h = 270
        val trueDx = 12
        val trueDy = -8

        fun sampleScene(x: Int, y: Int): Float {
            val base = 90f +
                50f * sin(x * 0.055f) * cos(y * 0.045f) +
                35f * sin((x + y) * 0.09f)
            val block = if (x in 110..210 && y in 80..170) 45f else 0f
            return (base + block).coerceIn(5f, 240f)
        }

        val refLuma = FloatArray(w * h)
        val altLuma = FloatArray(w * h)

        // alt[y + dy, x + dx] = ref[y, x] * exposureGain
        // Therefore alt[ay, ax] = scene(ax - trueDx, ay - trueDy) * exposureGain
        val exposureGain = 1.35f
        for (y in 0 until h) {
            for (x in 0 until w) {
                refLuma[y * w + x] = sampleScene(x, y)
                altLuma[y * w + x] = (sampleScene(x - trueDx, y - trueDy) * exposureGain).coerceIn(5f, 255f)
            }
        }

        val (estimatedDx, estimatedDy) = NightStackProcessor.estimateTranslation(refLuma, altLuma, w, h)
        assertEquals(trueDx, estimatedDx)
        assertEquals(trueDy, estimatedDy)
    }

    @Test
    fun `native engine gracefully handles JVM environment without crashing`() {
        org.junit.Assert.assertEquals(-1L, com.example.camera.OpticaNativeEngine.createMfsrSession())
        org.junit.Assert.assertEquals(-1L, com.example.camera.OpticaNativeEngine.createNightSession())
    }

    @Test
    fun `macro bridge scale smoothly bridges 0_4x to 0_5x transition`() {
        val stateAtMacro = com.example.camera.OpticaUiState(
            selectedCameraId = "4",
            globalZoom = 0.4f,
        )
        assertEquals(1.0f, stateAtMacro.macroBridgeScale, 0.001f)

        val stateBridging = com.example.camera.OpticaUiState(
            selectedCameraId = "4",
            globalZoom = 0.48f,
        )
        assertEquals(1.2f, stateBridging.macroBridgeScale, 0.001f)
    }
}

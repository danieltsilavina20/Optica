package com.example

import com.example.camera.HdrProcessor
import com.example.camera.OpticaUiState
import com.example.camera.PortraitBokehProcessor
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.OpticaUserSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpticaComputationalTest {

    @Test
    fun `focus distance diopters scale optical bokeh depth gain monotonically`() {
        val (farNorm, farGain) = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = 0.25f,
            minFocusDistance = 10.0f,
            afFocused = true,
        )
        val (midNorm, midGain) = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = 1.4f,
            minFocusDistance = 10.0f,
            afFocused = true,
        )
        val (closeNorm, closeGain) = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = 5.0f,
            minFocusDistance = 10.0f,
            afFocused = true,
        )

        assertTrue(farNorm < midNorm && midNorm < closeNorm)
        assertTrue(farGain < midGain && midGain < closeGain)
        assertTrue(closeGain <= 1.28f)
        assertTrue(farGain >= 0.68f)

        val (_, unlockedGain) = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = 5.0f,
            minFocusDistance = 10.0f,
            afFocused = false,
        )
        assertTrue(unlockedGain < closeGain)

        val (fixedNorm, fixedGain) = PortraitBokehProcessor.computeFocusDofResponse(
            focusDiopters = null,
            minFocusDistance = 0.0f,
            afFocused = true,
        )
        assertEquals(0.50f, fixedNorm, 0.001f)
        assertTrue(fixedGain in 0.9f..1.1f)
    }

    @Test
    fun `hdr bracket ev steps select anchor negative highlight and positive shadow steps`() {
        val standard = HdrProcessor.computeBracketEvSteps(
            minStep = -6,
            maxStep = 6,
            stepEv = 1f / 3f,
        )
        assertEquals(3, standard.size)
        assertEquals(0, standard[0].first)
        assertEquals(0f, standard[0].second, 0.001f)
        assertEquals(-6, standard[1].first)
        assertEquals(-2.0f, standard[1].second, 0.05f)
        assertEquals(3, standard[2].first)
        assertEquals(1.0f, standard[2].second, 0.05f)

        val clamped = HdrProcessor.computeBracketEvSteps(
            minStep = -3,
            maxStep = 2,
            stepEv = 0f,
        )
        assertEquals(3, clamped.size)
        assertEquals(-3, clamped[1].first)
        assertEquals(2, clamped[2].first)
    }

    @Test
    fun `filmic tone mapping preserves zero and compresses extended highlights monotonically`() {
        assertEquals(0f, HdrProcessor.toneMapFilmic(0f), 0.0001f)
        val a = HdrProcessor.toneMapFilmic(0.25f)
        val b = HdrProcessor.toneMapFilmic(1.0f)
        val c = HdrProcessor.toneMapFilmic(2.5f)
        val d = HdrProcessor.toneMapFilmic(4.0f)

        assertTrue(a > 0f && a < b)
        assertTrue(b < c && c < d)
        assertTrue(d < 1.0f && d > 0.85f)
        assertFalse(d.isNaN())
    }

    @Test
    fun `hdr mode defaults to HDR and focus telemetry propagates into uiState`() {
        val settings = OpticaUserSettings()
        assertEquals(OpticaHdrMode.HDR, settings.hdrMode)

        val stateScanning = OpticaUiState(
            userSettings = settings.copy(hdrMode = OpticaHdrMode.HDR_PLUS),
            telemetry = LiveTelemetry(afState = "SCAN", focusDistanceDiopters = 2.0f),
        )
        assertEquals(OpticaHdrMode.HDR_PLUS, stateScanning.hdrMode)
        assertFalse(stateScanning.liveAfFocused)
    }
}

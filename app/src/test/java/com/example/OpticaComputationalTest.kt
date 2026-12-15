package com.example

import com.example.camera.AiCamAnalyzer
import com.example.camera.HdrProcessor
import com.example.camera.OpticaUiState
import com.example.camera.PortraitBokehProcessor
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.AiCamScene
import com.example.camera.model.AiCamStrategy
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

    @Test
    fun `ai cam classifies pure pro scenes and prioritizes human silhouette over noisy pet labels`() {
        val facePortrait = AiCamAnalyzer.classifyDetection(
            labels = listOf("Person" to 0.88f, "Smile" to 0.72f),
            faceCount = 1,
            eyeFocusNorm = 0.48f to 0.36f,
            hasHumanSilhouette = true,
            silhouetteConfidence = 0.90f,
            iso = 120,
            exposureTimeNs = 12_000_000L,
            focusDiopters = 1.1f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.PORTRAIT, facePortrait.scene)
        assertEquals(AiCamStrategy.PORTRAIT_PRO, facePortrait.strategy)
        assertEquals("Portrait", facePortrait.badgeLabel)

        // Human silhouette must ALWAYS resolve as PORTRAIT even if ImageLabeler emits "Dog" or "Pet"
        val profileHumanWithSpuriousDogLabel = AiCamAnalyzer.classifyDetection(
            labels = listOf("Dog" to 0.89f, "Pet" to 0.82f),
            faceCount = 0,
            eyeFocusNorm = null,
            hasHumanSilhouette = true,
            silhouetteConfidence = 0.86f,
            iso = 250,
            exposureTimeNs = 16_000_000L,
            focusDiopters = 1.4f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.PORTRAIT, profileHumanWithSpuriousDogLabel.scene)
        assertEquals(AiCamStrategy.PORTRAIT_PRO, profileHumanWithSpuriousDogLabel.strategy)

        val nightPortrait = AiCamAnalyzer.classifyDetection(
            labels = listOf("Person" to 0.80f, "Night" to 0.65f),
            faceCount = 1,
            eyeFocusNorm = 0.50f to 0.34f,
            hasHumanSilhouette = true,
            silhouetteConfidence = 0.88f,
            iso = 1900,
            exposureTimeNs = 45_000_000L,
            focusDiopters = 1.2f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.PORTRAIT_NIGHT, nightPortrait.scene)
        assertEquals(AiCamStrategy.PORTRAIT_NIGHT_STACK, nightPortrait.strategy)
        assertEquals("Portrait Nuit", nightPortrait.badgeLabel)

        val nightScene = AiCamAnalyzer.classifyDetection(
            labels = listOf("Building" to 0.65f, "Night" to 0.82f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 2400,
            exposureTimeNs = 65_000_000L,
            focusDiopters = 0.2f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.NIGHT, nightScene.scene)
        assertEquals(AiCamStrategy.NIGHT_STACK, nightScene.strategy)

        val sunsetScene = AiCamAnalyzer.classifyDetection(
            labels = listOf("Sunset" to 0.86f, "Sky" to 0.91f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 80,
            exposureTimeNs = 4_000_000L,
            focusDiopters = 0.1f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.SUNSET, sunsetScene.scene)
        assertEquals(AiCamStrategy.SUNSET_FILMIC, sunsetScene.strategy)
        assertEquals("Coucher de soleil", sunsetScene.badgeLabel)

        val landscapeScene = AiCamAnalyzer.classifyDetection(
            labels = listOf("Mountain" to 0.90f, "Sky" to 0.85f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 64,
            exposureTimeNs = 2_000_000L,
            focusDiopters = 0.1f,
            minFocusDistance = 10f,
            activeLensId = "3",
        )
        assertEquals(AiCamScene.LANDSCAPE, landscapeScene.scene)
        assertEquals(AiCamStrategy.HDR_PLUS_SCENE, landscapeScene.strategy)
        assertEquals("Paysage", landscapeScene.badgeLabel)

        val foodScene = AiCamAnalyzer.classifyDetection(
            labels = listOf("Food" to 0.84f, "Dish" to 0.78f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 160,
            exposureTimeNs = 10_000_000L,
            focusDiopters = 2.2f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.FOOD, foodScene.scene)
        assertEquals(AiCamStrategy.FOOD_BOKEH, foodScene.strategy)

        val documentScene = AiCamAnalyzer.classifyDetection(
            labels = listOf("Document" to 0.82f, "Paper" to 0.74f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 120,
            exposureTimeNs = 8_000_000L,
            focusDiopters = 2.4f,
            minFocusDistance = 10f,
            activeLensId = "0",
        )
        assertEquals(AiCamScene.DOCUMENT, documentScene.scene)
        assertEquals(AiCamStrategy.DOCUMENT_CRISP, documentScene.strategy)

        val macroFlower = AiCamAnalyzer.classifyDetection(
            labels = listOf("Flower" to 0.84f, "Petal" to 0.75f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 100,
            exposureTimeNs = 8_000_000L,
            focusDiopters = 6.5f,
            minFocusDistance = 10f,
            activeLensId = "4",
        )
        assertEquals(AiCamScene.MACRO, macroFlower.scene)
        assertEquals(AiCamStrategy.MACRO_PRO, macroFlower.strategy)
        assertEquals("Macro", macroFlower.badgeLabel)
    }

    @Test
    fun `ai cam analyzer applies temporal hysteresis before switching scene`() {
        val analyzer = AiCamAnalyzer()
        val landscapeCandidate = AiCamDetectionState(
            scene = AiCamScene.LANDSCAPE,
            strategy = AiCamStrategy.HDR_PLUS_SCENE,
            confidence = 0.88f,
        )
        // First hit should stay at initial STANDARD to avoid jitter
        val first = analyzer.stabilize(landscapeCandidate)
        assertEquals(AiCamScene.STANDARD, first.scene)

        // Second consecutive high-confidence hit commits the switch
        val second = analyzer.stabilize(landscapeCandidate)
        assertEquals(AiCamScene.LANDSCAPE, second.scene)
        assertEquals(AiCamStrategy.HDR_PLUS_SCENE, second.strategy)
    }
}

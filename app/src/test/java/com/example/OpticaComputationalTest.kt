package com.example

import com.example.camera.AiCamAnalyzer
import com.example.camera.AiCamPostProcessor
import com.example.camera.GcamPortraitPostProcessor
import com.example.camera.HdrProcessor
import com.example.camera.AiScenePixelMetrics
import com.example.camera.OpticaPhotoEffect
import com.example.camera.OpticaPreferencesRepository
import com.example.camera.OpticaUiState
import com.example.camera.PortraitBokehProcessor
import com.example.camera.PortraitMetadataHelper
import com.example.camera.PortraitOpticalLens
import com.example.camera.PortraitSegmentationEngine
import com.example.camera.PortraitXmpMetadata
import com.example.camera.SuperResZoomProcessor
import com.example.camera.WatermarkMetadata
import com.example.camera.WatermarkProcessor
import com.example.camera.model.AiCamDetectionState
import com.example.camera.model.AiCamScene
import com.example.camera.model.AiCamStrategy
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.CameraSize
import com.example.camera.model.LiveTelemetry
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.OpticaHdrMode
import com.example.camera.model.OpticaUserSettings
import com.example.camera.model.OpticaWatermarkStyle
import com.example.camera.model.SessionVisualState
import com.example.camera.model.TucanaHalCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        // Black-point toe gently anchors deep shadows below identity to kill milky indoor haze
        val deepShadow = HdrProcessor.toneMapFilmic(0.02f)
        assertTrue("Expected anchored deep shadow < 0.02, got $deepShadow", deepShadow > 0f && deepShadow < 0.019f)
        val midGrey = HdrProcessor.toneMapFilmic(0.18f)
        assertTrue("Expected neutral middle grey near 0.18, got $midGrey", midGrey in 0.16f..0.21f)
        val a = HdrProcessor.toneMapFilmic(0.25f)
        val b = HdrProcessor.toneMapFilmic(1.0f)
        val c = HdrProcessor.toneMapFilmic(2.5f)
        val d = HdrProcessor.toneMapFilmic(4.0f)

        assertTrue(a > 0f && a < b)
        assertTrue(b < c && c < d)
        // Rational C1 shoulder preserves meaningful headroom between 1.0, 2.5, and 4.0 linear
        assertTrue("Expected headroom between 1.0 ($b) and 2.5 ($c)", c - b > 0.08f)
        assertTrue(d < 1.0f && d > 0.90f)
        assertFalse(d.isNaN())
    }

    @Test
    fun `hdr mode defaults to HDR and focus telemetry propagates into uiState`() {
        val settings = OpticaUserSettings()
        assertEquals(OpticaHdrMode.HDR, settings.hdrMode)

        val stateEnhanced = OpticaUiState(
            userSettings = settings.copy(hdrMode = OpticaHdrMode.ENHANCED_HDR),
            telemetry = LiveTelemetry(afState = "SCAN", focusDistanceDiopters = 2.0f),
        )
        assertEquals(OpticaHdrMode.ENHANCED_HDR, stateEnhanced.hdrMode)
        assertFalse(stateEnhanced.liveAfFocused)

        val offSteps = HdrProcessor.computeBracketEvSteps(-6, 6, 1f / 3f, OpticaHdrMode.OFF)
        val hdrSteps = HdrProcessor.computeBracketEvSteps(-6, 6, 1f / 3f, OpticaHdrMode.HDR)
        val hdrPlusSteps = HdrProcessor.computeBracketEvSteps(-6, 6, 1f / 3f, OpticaHdrMode.HDR_PLUS)
        val enhancedSteps = HdrProcessor.computeBracketEvSteps(-8, 8, 1f / 3f, OpticaHdrMode.ENHANCED_HDR)
        assertTrue(offSteps.isEmpty())
        assertEquals(3, hdrSteps.size)
        assertEquals(4, hdrPlusSteps.size)
        assertEquals(5, enhancedSteps.size)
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

    @Test
    fun `geodesic object mask follows object color contours instead of radial circle`() {
        val w = 96
        val h = 72
        val bgColor = (0xFF shl 24) or (215 shl 16) or (225 shl 8) or 235 // bright cool background
        val objColor = (0xFF shl 24) or (175 shl 16) or (42 shl 8) or 65  // rich magenta/red asymmetric object
        val pixels = IntArray(w * h) { bgColor }

        // Draw an asymmetric horizontal bar shifted strictly RIGHT of the center anchor (x in 44..78, y in 28..44)
        for (y in 28..44) {
            for (x in 44..78) {
                pixels[y * w + x] = objColor
            }
        }

        val mask = PortraitBokehProcessor.buildGeodesicObjectMask(
            pixels = pixels,
            w = w,
            h = h,
            focusNormX = 0.50f,
            focusNormY = 0.50f,
            focusGain = 1.0f,
        )

        // Anchor (48, 36) is foreground
        assertTrue(mask[36 * w + 48] >= 0.85f)
        // Far right interior of the object at x=72, y=36 (24px right of anchor) stays foreground
        val rightInsideObj = mask[36 * w + 72]
        // Mirror point at equal radial distance LEFT of anchor (x=24, y=36) is background across color edge
        val leftOutsideBg = mask[36 * w + 24]
        assertTrue("Expected right object interior ($rightInsideObj) >> left background ($leftOutsideBg)", rightInsideObj > leftOutsideBg + 0.35f)
    }

    @Test
    fun `ai cam pixel metrics strengthen sunset and landscape detection without noisy labels`() {
        val w = 96
        val h = 72
        val sunsetPixels = IntArray(w * h) { i ->
            val y = i / w
            if (y < h / 2) {
                (0xFF shl 24) or (232 shl 16) or (135 shl 8) or 55
            } else {
                (0xFF shl 24) or (42 shl 16) or (34 shl 8) or 38
            }
        }
        val metrics = AiCamAnalyzer.computePixelMetricsFromPixels(sunsetPixels, w, h)
        assertTrue(metrics.warmSunsetScore >= 0.55f)

        val sunsetDet = AiCamAnalyzer.classifyDetection(
            labels = listOf("Sky" to 0.72f),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 100,
            exposureTimeNs = 8_000_000L,
            focusDiopters = 0.1f,
            minFocusDistance = 10f,
            activeLensId = "0",
            pixelMetrics = metrics,
        )
        assertEquals(AiCamScene.SUNSET, sunsetDet.scene)
        assertEquals(AiCamStrategy.SUNSET_FILMIC, sunsetDet.strategy)

        val landscapeDet = AiCamAnalyzer.classifyDetection(
            labels = emptyList(),
            faceCount = 0,
            eyeFocusNorm = null,
            iso = 100,
            exposureTimeNs = 4_000_000L,
            focusDiopters = 0.2f,
            minFocusDistance = 10f,
            activeLensId = "0",
            pixelMetrics = AiScenePixelMetrics(
                meanLuma = 0.56f,
                skyBlueRatio = 0.44f,
                greenFoliageRatio = 0.30f,
            ),
        )
        assertEquals(AiCamScene.LANDSCAPE, landscapeDet.scene)
        assertEquals(AiCamStrategy.HDR_PLUS_SCENE, landscapeDet.strategy)
    }

    @Test
    fun `portrait optical lens profiles calibrate 50mm tele stronger and front selfie softer`() {
        val main = PortraitOpticalLens.fromLensId("0")
        val tele50 = PortraitOpticalLens.fromLensId("2")
        val front = PortraitOpticalLens.fromLensId("1", isFront = true)

        assertEquals(PortraitOpticalLens.MAIN_27MM, main)
        assertEquals(PortraitOpticalLens.TELE_50MM, tele50)
        assertEquals(PortraitOpticalLens.FRONT_SELFIE, front)

        assertTrue(tele50.bokehScale > main.bokehScale && main.bokehScale > front.bokehScale)
        assertTrue(tele50.bgFloor > main.bgFloor && main.bgFloor >= front.bgFloor)
        assertTrue(front.edgeFeatherLo < main.edgeFeatherLo)
        assertTrue(front.edgeFeatherHi > main.edgeFeatherHi)
    }

    @Test
    fun `lens switch transition snapshot waits for matching streaming sensor and two completed frames`() {
        val openingState = OpticaUiState(
            selectedCameraId = "1",
            sessionState = SessionVisualState.Opening("1"),
            telemetry = LiveTelemetry(completedFrames = 5L),
        )
        assertFalse(OpticaUiState.isStreamingForSelected(openingState))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(openingState, hasSnapshot = true))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(openingState, hasSnapshot = false))

        val mismatchedStreaming = openingState.copy(
            sessionState = SessionVisualState.Streaming("0", CameraSize(1440, 1080)),
            telemetry = LiveTelemetry(completedFrames = 5L),
        )
        assertFalse(OpticaUiState.isStreamingForSelected(mismatchedStreaming))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(mismatchedStreaming, hasSnapshot = true))

        val frameOne = openingState.copy(
            sessionState = SessionVisualState.Streaming("1", CameraSize(1440, 1080)),
            telemetry = LiveTelemetry(completedFrames = 1L),
        )
        assertTrue(OpticaUiState.isStreamingForSelected(frameOne))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(frameOne, hasSnapshot = true))

        val frameTwo = frameOne.copy(telemetry = LiveTelemetry(completedFrames = 2L))
        assertFalse(
            OpticaUiState.shouldDismissTransitionSnapshot(
                frameTwo.copy(isAwaitingNewSessionFirstFrame = true),
                hasSnapshot = true,
            ),
        )
        assertTrue(OpticaUiState.shouldDismissTransitionSnapshot(frameTwo, hasSnapshot = true))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(frameTwo, hasSnapshot = false))
        assertFalse(OpticaUiState.shouldDismissTransitionSnapshot(frameTwo, minCompletedFrames = 3L, hasSnapshot = true))

        val frameThree = frameOne.copy(telemetry = LiveTelemetry(completedFrames = 3L))
        assertTrue(OpticaUiState.shouldDismissTransitionSnapshot(frameThree, minCompletedFrames = 3L, hasSnapshot = true))
    }

    @Test
    fun `fillInteriorSubjectHoles seals enclosed torso holes without bleeding exterior background`() {
        val w = 24
        val h = 24
        val mask = FloatArray(w * h) { 0.0f }

        // Solid subject ring from x=6..17, y=6..17
        for (y in 6..17) {
            for (x in 6..17) {
                mask[y * w + x] = 0.96f
            }
        }
        // Carve an enclosed interior hole (e.g. skin/shirt false negative) at x=10..13, y=10..13
        for (y in 10..13) {
            for (x in 10..13) {
                mask[y * w + x] = 0.12f
            }
        }

        PortraitSegmentationEngine.fillInteriorSubjectHoles(mask, w, h)

        // Interior hole must be filled solid while corners outside subject stay background (0.0)
        assertTrue("Expected enclosed hole filled, got ${mask[11 * w + 11]}", mask[11 * w + 11] >= 0.92f)
        assertEquals(0.0f, mask[1 * w + 1], 0.001f)
        assertEquals(0.0f, mask[22 * w + 22], 0.001f)
    }

    @Test
    fun `portrait XMP metadata injects into JPEG APP1 and round-trips cleanly`() {
        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xDA.toByte(),
            0x00, 0x04, 0x11, 0x22,
            0xFF.toByte(), 0xD9.toByte(),
        )
        val meta = PortraitXmpMetadata(
            apertureFStop = 2.0f,
            focusNormX = 0.42f,
            focusNormY = 0.38f,
            lensId = "2",
            maskWidth = 768,
            maskHeight = 1024,
            editId = "abc123def456",
        )
        val xmpXml = PortraitMetadataHelper.buildPortraitXmpXml(meta)
        val injected = PortraitMetadataHelper.injectXmpIntoJpeg(fakeJpeg, xmpXml)
        val extracted = PortraitMetadataHelper.extractXmpFromJpeg(injected)
        val parsed = PortraitMetadataHelper.parsePortraitXmpMetadata(extracted)

        assertNotNull(parsed)
        assertEquals(2.0f, parsed!!.apertureFStop, 0.01f)
        assertEquals(0.42f, parsed.focusNormX, 0.001f)
        assertEquals(0.38f, parsed.focusNormY, 0.001f)
        assertEquals("2", parsed.lensId)
        assertEquals(768, parsed.maskWidth)
        assertEquals(1024, parsed.maskHeight)
        assertEquals("abc123def456", parsed.editId)
    }

    @Test
    fun `defaultRearLensForPortrait prioritizes 2x tele ID 2 and preserves front camera`() {
        fun node(id: String, facing: CameraFacingKind) = CameraNodeInfo(
            id = id,
            inPublicList = true,
            shortBadge = id,
            displayName = id,
            tucanaHint = id,
            facing = facing,
            hardwareLevel = "FULL",
            focalLengthsMm = listOf(5f),
            apertures = listOf(2f),
            sensorOrientation = 90,
            activeArrayWidth = 4000,
            activeArrayHeight = 3000,
            minFocusDistance = 10f,
            hasOis = false,
            supportsZslControl = true,
            supportsRaw = false,
            isLogicalMultiCamera = false,
            physicalCameraIds = emptyList(),
            maxDigitalZoom = 10f,
            zoomRatioRange = 1f to 10f,
            selectedPreviewSize = null,
            selectedCaptureSize = null,
            availablePreviewSizes = emptyList(),
            availableJpegSizes = emptyList(),
            capabilities = emptyList(),
            availableAfModes = emptyList(),
            availableAeModes = emptyList(),
            vendorKeyCount = 0,
            vendorKeySample = emptyList(),
        )

        val rearWith2x = listOf(node("0", CameraFacingKind.BACK), node("2", CameraFacingKind.BACK))
        assertEquals("2", OpticaUiState.defaultRearLensForPortrait(rearWith2x, isFrontCameraSelected = false, currentId = "0"))
        assertEquals("1", OpticaUiState.defaultRearLensForPortrait(rearWith2x, isFrontCameraSelected = true, currentId = "1"))

        val rearWithout2x = listOf(node("0", CameraFacingKind.BACK))
        assertEquals("0", OpticaUiState.defaultRearLensForPortrait(rearWithout2x, isFrontCameraSelected = false, currentId = "3"))
    }

    @Test
    fun `isValidTapObjectMask rejects uniform surfaces and accepts distinct contrast objects`() {
        val w = 32
        val h = 32
        val n = w * h

        // Case 1: Uniform gray locker / wall surface (should be rejected -> StandbySharp)
        val uniformPixels = IntArray(n) { 0xFF9A9A9A.toInt() }
        val centerBlobAlpha = FloatArray(n) { i ->
            val x = i % w
            val y = i / w
            if (x in 10..21 && y in 10..21) 0.95f else 0.0f
        }
        assertFalse(PortraitBokehProcessor.isValidTapObjectMask(centerBlobAlpha, uniformPixels, w, h))

        // Case 2: Gray locker with subtle lighting gradient (must still be rejected -> StandbySharp)
        val gradientGrayLocker = IntArray(n) { i ->
            val x = i % w
            val y = i / w
            if (x in 10..21 && y in 10..21) 0xFFA2A2A2.toInt() else 0xFF8C8C8C.toInt()
        }
        assertFalse(PortraitBokehProcessor.isValidTapObjectMask(centerBlobAlpha, gradientGrayLocker, w, h))

        // Case 3: Border-spilling wall/locker mask touching >42% of perimeter (must be rejected)
        val borderSpillAlpha = FloatArray(n) { i ->
            val y = i / w
            if (y < 12) 0.92f else 0.0f
        }
        val borderSpillPixels = IntArray(n) { i ->
            val y = i / w
            if (y < 12) 0xFFE65100.toInt() else 0xFF1A237E.toInt()
        }
        assertFalse(PortraitBokehProcessor.isValidTapObjectMask(borderSpillAlpha, borderSpillPixels, w, h))

        // Case 4: Clear distinct foreground object over contrasting background (should be accepted)
        val distinctPixels = IntArray(n) { i ->
            val x = i % w
            val y = i / w
            if (x in 10..21 && y in 10..21) 0xFFE65100.toInt() else 0xFF1A237E.toInt()
        }
        assertTrue(PortraitBokehProcessor.isValidTapObjectMask(centerBlobAlpha, distinctPixels, w, h))
    }

    @Test
    fun `TucanaHalCapabilities only enables logical SAT zoom when privileged and unblocked`() {
        val userAppCaps = TucanaHalCapabilities(
            isSystemApp = false,
            satLogicalIds = listOf("6"),
            preferredSatId = "6",
        )
        assertFalse(userAppCaps.canUseLogicalSatZoom())

        val privAppBlockedCaps = TucanaHalCapabilities(
            isSystemApp = true,
            satLogicalIds = listOf("6"),
            preferredSatId = "6",
            blockedLogicalIds = setOf("6"),
        )
        assertFalse(privAppBlockedCaps.canUseLogicalSatZoom())

        val privAppReadyCaps = TucanaHalCapabilities(
            isSystemApp = true,
            satLogicalIds = listOf("6"),
            preferredSatId = "6",
            blockedLogicalIds = emptySet(),
        )
        assertTrue(privAppReadyCaps.canUseLogicalSatZoom())
    }

    @Test
    fun `sanitizeModeOrderAndEnabled locks only PHOTO and VIDEO and migrates BOKEH to PORTRAIT`() {
        val customOrder = listOf(
            OpticaCameraMode.NIGHT,
            OpticaCameraMode.PORTRAIT,
            OpticaCameraMode.PHOTO,
            OpticaCameraMode.BOKEH,
            OpticaCameraMode.VIDEO,
            OpticaCameraMode.AI_CAM,
            OpticaCameraMode.PRO_108MP,
        )
        val expectedOrder = listOf(
            OpticaCameraMode.NIGHT,
            OpticaCameraMode.PORTRAIT,
            OpticaCameraMode.PHOTO,
            OpticaCameraMode.VIDEO,
            OpticaCameraMode.AI_CAM,
            OpticaCameraMode.PRO_108MP,
        )
        // Request disabling everything including locked modes and legacy BOKEH/PORTRAIT
        val (sanitizedOrder, enabledOnlyLocked) = OpticaPreferencesRepository.sanitizeModeOrderAndEnabled(
            order = customOrder,
            enabled = emptyList(),
        )
        assertEquals(expectedOrder, sanitizedOrder)
        assertFalse(OpticaCameraMode.BOKEH in sanitizedOrder)
        assertEquals(
            listOf(OpticaCameraMode.PHOTO, OpticaCameraMode.VIDEO),
            enabledOnlyLocked,
        )
        assertFalse(OpticaCameraMode.BOKEH in enabledOnlyLocked)
        assertFalse(OpticaCameraMode.PORTRAIT in enabledOnlyLocked)

        // Legacy BOKEH in enabled list migrates cleanly to PORTRAIT without duplication
        val (_, customEnabled) = OpticaPreferencesRepository.sanitizeModeOrderAndEnabled(
            order = listOf(
                OpticaCameraMode.NIGHT,
                OpticaCameraMode.PHOTO,
                OpticaCameraMode.BOKEH,
                OpticaCameraMode.VIDEO,
                OpticaCameraMode.PRO_108MP,
            ),
            enabled = listOf(
                OpticaCameraMode.PRO_108MP,
                OpticaCameraMode.NIGHT,
                OpticaCameraMode.BOKEH,
            ),
        )
        assertFalse(OpticaCameraMode.BOKEH in customEnabled)
        assertEquals(
            listOf(
                OpticaCameraMode.NIGHT,
                OpticaCameraMode.PHOTO,
                OpticaCameraMode.PORTRAIT,
                OpticaCameraMode.VIDEO,
                OpticaCameraMode.PRO_108MP,
            ),
            customEnabled,
        )
        assertTrue(customEnabled.take(OpticaCameraMode.MAX_PRIMARY_MODES).size == 3)
        assertTrue(customEnabled.drop(OpticaCameraMode.MAX_PRIMARY_MODES).size <= OpticaCameraMode.MAX_SECONDARY_MODES)
    }

    @Test
    fun `GcamPortraitPostProcessor lifts shadows smoothly and preserves alpha without clipping`() {
        val w = 32
        val h = 24
        val darkAlpha = 0xFE
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Mix deep shadows, mid-skin tones, and bright highlights
            val r = when {
                y < 8 -> 24 + x
                y < 16 -> 148 + (x / 2)
                else -> 228 + (x / 2).coerceAtMost(24)
            }
            val g = (r - 18).coerceIn(0, 255)
            val b = (r - 32).coerceIn(0, 255)
            (darkAlpha shl 24) or (r shl 16) or (g shl 8) or b
        }
        val origShadowLuma = (77 * ((pixels[0] shr 16) and 0xFF) + 150 * ((pixels[0] shr 8) and 0xFF) + 29 * (pixels[0] and 0xFF)) shr 8

        GcamPortraitPostProcessor.processPixelsInPlace(
            pixels = pixels,
            width = w,
            height = h,
            isFront = false,
        )

        val newShadow = pixels[0]
        val newShadowAlpha = (newShadow ushr 24) and 0xFF
        val newShadowLuma = (77 * ((newShadow shr 16) and 0xFF) + 150 * ((newShadow shr 8) and 0xFF) + 29 * (newShadow and 0xFF)) shr 8

        assertEquals(darkAlpha, newShadowAlpha)
        assertTrue("Expected gentle shadow lift: $newShadowLuma >= $origShadowLuma", newShadowLuma >= origShadowLuma)
        for (px in pixels) {
            assertEquals(darkAlpha, (px ushr 24) and 0xFF)
        }

        // Uniform solid gray buffer must remain completely finite and clean
        val solid = IntArray(16 * 16) { 0xFF808080.toInt() }
        GcamPortraitPostProcessor.processPixelsInPlace(solid, 16, 16, isFront = true)
        assertEquals(0xFF, (solid[0] ushr 24) and 0xFF)
    }

    @Test
    fun `preserveConnectedExtremities lifts connected hand pixels without touching detached background`() {
        val w = 24
        val h = 16
        val mask = FloatArray(w * h) { 0.0f }

        // Strong torso core on left
        for (y in 4..11) {
            for (x in 3..8) {
                mask[y * w + x] = 0.95f
            }
        }
        // Thin outstretched arm/finger bridge connected to torso core at medium confidence
        for (x in 9..16) {
            mask[7 * w + x] = 0.34f
            mask[8 * w + x] = 0.30f
        }
        // Detached background island with same medium confidence (must NOT be promoted!)
        mask[2 * w + 20] = 0.34f
        mask[2 * w + 21] = 0.32f

        PortraitSegmentationEngine.preserveConnectedExtremities(mask, w, h)

        assertTrue("Expected connected fingertip promoted, got ${mask[7 * w + 16]}", mask[7 * w + 16] >= 0.70f)
        assertEquals("Detached background noise must stay untouched", 0.34f, mask[2 * w + 20], 0.001f)
        assertEquals(0.0f, mask[14 * w + 22], 0.001f)
    }

    @Test
    fun `optical photo effects include 16 native 3D LUT looks and 7 spatial rendering styles`() {
        val effects = OpticaPhotoEffect.entries
        assertEquals(24, effects.size)
        assertEquals(OpticaPhotoEffect.ORIGINAL, effects[0])
        val lutLooks = effects.filter { !it.isOpticalRender && it.ordinal > 0 }
        assertEquals(16, lutLooks.size)
        assertTrue("3D LUT looks must occupy ordinals 1..16", lutLooks.all { it.ordinal in 1..16 })
        val optical = effects.filter { it.isOpticalRender }
        assertEquals(7, optical.size)
        assertTrue("Optical styles must skip 3D LUT ordinals 1..16", optical.all { it.ordinal >= 17 })
    }

    @Test
    fun `watermark processor resolves all 4 styles and builds clean optical telemetry`() {
        assertEquals("Xiaomi Note 10 Pro", WatermarkProcessor.resolveTitle(OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO, "X"))
        assertEquals("Mi CC9 Pro", WatermarkProcessor.resolveTitle(OpticaWatermarkStyle.MI_CC9_PRO, "X"))
        assertEquals("OPTICA", WatermarkProcessor.resolveTitle(OpticaWatermarkStyle.OPTICA, "X"))
        assertEquals("Studio Tucana", WatermarkProcessor.resolveTitle(OpticaWatermarkStyle.CUSTOM, "  Studio Tucana  "))
        assertEquals("Optica", WatermarkProcessor.resolveTitle(OpticaWatermarkStyle.CUSTOM, "   "))

        val meta = WatermarkMetadata(
            focalLengthMm = 26.8f,
            aperture = 1.69f,
            exposureTimeNs = 2_000_000L,
            iso = 100,
        )
        val telemetry = meta.buildTelemetryLine()
        assertTrue(telemetry.contains("27mm"))
        assertTrue(telemetry.contains("f/1.69"))
        assertTrue(telemetry.contains("1/500s"))
        assertTrue(telemetry.contains("ISO100"))
    }

    @Test
    fun `AiCamPostProcessor provides tuned profiles for every scene`() {
        val docTune = AiCamPostProcessor.tuneFor(AiCamScene.DOCUMENT)
        val archTune = AiCamPostProcessor.tuneFor(AiCamScene.ARCHITECTURE)
        val nightTune = AiCamPostProcessor.tuneFor(AiCamScene.NIGHT)
        assertTrue(docTune.contrastS > archTune.contrastS)
        assertTrue(archTune.clarityStrength > nightTune.clarityStrength)
        assertTrue(nightTune.shadowCoring > archTune.shadowCoring)
        assertTrue(AiCamScene.entries.all { AiCamPostProcessor.tuneFor(it).clarityStrength >= 0f })
    }

    @Test
    fun `SuperResZoomProcessor computes exact padded crop box preserving requested zoom FOV`() {
        val box = SuperResZoomProcessor.computePaddedCropBox(
            srcWidth = 1440,
            srcHeight = 1080,
            remainingZoom = 10.0f,
            padPx = 16,
        )
        assertEquals(144 + 32, box.width)
        assertEquals(108 + 32, box.height)
        assertEquals(144f / box.width.toFloat(), box.innerWidthNorm, 0.002f)
        assertEquals(108f / box.height.toFloat(), box.innerHeightNorm, 0.002f)
        assertTrue(box.left >= 0 && box.top >= 0)
        assertTrue(box.left + box.width <= 1440 && box.top + box.height <= 1080)
    }

    @Test
    fun `SuperResZoomProcessor Sabre merge reduces noise and rejects moving ghosts`() {
        val w = 48
        val h = 36
        val n = w * h
        // Reference frame (sharpest bar contrast 210 vs 120): clean neutral 120 gray patch
        val ref = IntArray(n) { i ->
            val x = i % w
            val v = if (x in 18..28) 210 else 120
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        // Frame 1: slight +2 noise on flat area, softer bar, plus a bright moving ghost square at x=38..44, y=10..20
        val altGhost = IntArray(n) { i ->
            val x = i % w
            val y = i / w
            val isGhost = x in 38..44 && y in 10..20
            val base = if (isGhost) 250 else if (x in 18..28) 198 else 122
            (0xFF shl 24) or (base shl 16) or (base shl 8) or base
        }
        // Frame 2: slight -2 noise on flat area (cancels alt1 noise when merged!)
        val altClean = IntArray(n) { i ->
            val x = i % w
            val v = if (x in 18..28) 196 else 118
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }

        val merged = SuperResZoomProcessor.mergePixelsSabre(listOf(ref, altGhost, altClean), w, h)
        val flatIdx = 14 * w + 8
        val flatLuma = (merged[flatIdx] shr 16) and 0xFF
        val ghostIdx = 15 * w + 41
        val ghostLuma = (merged[ghostIdx] shr 16) and 0xFF

        // Noise cancels cleanly around 120 and moving bright ghost (250) is strongly rejected
        assertTrue("Expected flat region near 120, got $flatLuma", flatLuma in 118..122)
        assertTrue("Expected moving ghost rejected near 120, got $ghostLuma", ghostLuma in 116..126)
    }

    @Test
    fun `SuperResZoomProcessor Tukey biweight rejects iso-luminant moving chroma ghosts`() {
        val w = 48
        val h = 36
        val n = w * h
        // Reference: neutral gray (120, 120, 120), luma ~= 120, with high-contrast bar for lucky-frame lock
        val ref = IntArray(n) { i ->
            val x = i % w
            val v = if (x in 16..26) 220 else 120
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        // Alt frame: moving object at x=36..43, y=10..20 has nearly identical luma (~120)
        // but strong orange-red chroma (195, 92, 65 -> luma ~120.0)!
        val altChromaGhost = IntArray(n) { i ->
            val x = i % w
            val y = i / w
            if (x in 36..43 && y in 10..20) {
                (0xFF shl 24) or (195 shl 16) or (92 shl 8) or 65
            } else {
                val v = if (x in 16..26) 210 else 120
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val merged = SuperResZoomProcessor.mergePixelsSabre(listOf(ref, altChromaGhost), w, h)
        val ghostPx = merged[15 * w + 39]
        val r = (ghostPx shr 16) and 0xFF
        val g = (ghostPx shr 8) and 0xFF
        val b = ghostPx and 0xFF
        assertEquals("Expected exact zero chroma leak on R", 120, r)
        assertEquals("Expected exact zero chroma leak on G", 120, g)
        assertEquals("Expected exact zero chroma leak on B", 120, b)
    }

    @Test
    fun `bokeh tap arbitration distinguishes object tap from human tap and isolates clicked person`() {
        val w = 32
        val h = 24
        val mask = FloatArray(w * h) { 0.0f }
        // Person A on left (x=3..9, y=4..19)
        for (y in 4..19) {
            for (x in 3..9) mask[y * w + x] = 0.95f
        }
        // Person B on right (x=21..27, y=4..19)
        for (y in 4..19) {
            for (x in 21..27) mask[y * w + x] = 0.95f
        }

        val (offMean, offPeak) = PortraitBokehProcessor.sampleTapHumanConfidence(mask, w, h, 0.50f, 0.50f)
        assertTrue("Tapping empty center between people must read as object/off-human", offMean < 0.1f && offPeak < 0.1f)

        val (onMean, onPeak) = PortraitBokehProcessor.sampleTapHumanConfidence(mask, w, h, 0.20f, 0.50f)
        assertTrue("Tapping Person A must read as human", onMean > 0.7f && onPeak > 0.9f)

        PortraitBokehProcessor.isolateTappedHumanComponent(mask, w, h, 0.20f, 0.50f)
        assertTrue("Tapped Person A must remain sharp", mask[10 * w + 6] >= 0.90f)
        assertTrue("Un-tapped Person B must soften into bokeh", mask[10 * w + 24] <= 0.20f)
    }

    @Test
    fun `geodesic object mask resists outlier highlight pixel inside tap patch`() {
        val w = 40
        val h = 32
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val onObject = x in 14..26 && y in 10..22
            if (x == 20 && y == 16) {
                // Bright specular glint right at tap center must NOT break object lock!
                0xFFFFFFFF.toInt()
            } else if (onObject) {
                (0xFF shl 24) or (188 shl 16) or (66 shl 8) or 52
            } else {
                // Distinct cool neutral background
                (0xFF shl 24) or (72 shl 16) or (98 shl 8) or 126
            }
        }
        val out = PortraitBokehProcessor.buildGeodesicObjectMask(
            pixels = pixels,
            w = w,
            h = h,
            focusNormX = 20f / (w - 1),
            focusNormY = 16f / (h - 1),
            focusGain = 1.0f,
        )
        val objEdgeConfidence = out[14 * w + 17]
        val bgConfidence = out[5 * w + 5]
        assertTrue("Expected solid confidence across red object despite glint, got $objEdgeConfidence", objEdgeConfidence > 0.75f)
        assertTrue("Expected background rejected cleanly, got $bgConfidence", bgConfidence < 0.15f)
    }

    @Test
    fun `depth plane fusion keeps co-planar adjacent object sharp and blurs distant planes monotonically`() {
        val w = 48
        val h = 32
        val seg = FloatArray(w * h)
        val nearDepth = FloatArray(w * h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                when {
                    // Subject A (focus anchor, near plane = 0.82) — segmented by 2D model
                    x in 6..14 && y in 8..24 -> {
                        seg[i] = 1.0f
                        nearDepth[i] = 0.82f
                    }
                    // Adjacent Object/Subject B (same exact focal plane = 0.80) — MISSED by 2D mask!
                    x in 18..26 && y in 8..24 -> {
                        seg[i] = 0.0f
                        nearDepth[i] = 0.80f
                    }
                    // Mid-distance wall behind them (0.48)
                    x in 28..37 -> {
                        seg[i] = 0.0f
                        nearDepth[i] = 0.48f
                    }
                    // Far distant background (0.12)
                    else -> {
                        seg[i] = 0.0f
                        nearDepth[i] = 0.12f
                    }
                }
            }
        }

        val fusion = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = nearDepth,
            depthW = w,
            depthH = h,
            focusNormX = 10f / (w - 1),
            focusNormY = 16f / (h - 1),
            policy = com.example.camera.DepthScenePolicy.BOKEH_OBJECT,
            apertureFStop = 2.0f,
        )

        assertTrue("Scene with real 3D separation must enable bokeh", fusion.shouldApplyBokeh)
        val subjAAlpha = fusion.refinedAlpha[16 * w + 10]
        val adjBAlpha = fusion.refinedAlpha[16 * w + 22]
        val adjBCoc = fusion.physicalDepthCoc[16 * w + 22]
        val midCoc = fusion.physicalDepthCoc[16 * w + 33]
        val farCoc = fusion.physicalDepthCoc[16 * w + 43]

        assertTrue("Tapped subject A must stay sharp ($subjAAlpha)", subjAAlpha >= 0.90f)
        assertTrue("Adjacent co-planar object B must be rescued sharp ($adjBAlpha)", adjBAlpha >= 0.85f)
        assertTrue("Adjacent co-planar object B must have near-zero blur ($adjBCoc)", adjBCoc <= 0.08f)
        assertTrue("Mid background must blur more than co-planar object ($midCoc > $adjBCoc)", midCoc > adjBCoc + 0.30f)
        assertTrue("Far background must blur stronger than mid background ($farCoc >= $midCoc)", farCoc >= midCoc)
        assertTrue("Far background must reach strong optical bokeh ($farCoc)", farCoc >= 0.80f)
    }

    @Test
    fun `depth plane fusion aborts fake bokeh on flat documents and landscapes`() {
        val w = 32
        val h = 24
        val seg = FloatArray(w * h) { 0.8f }
        val flatDepth = FloatArray(w * h) { 0.50f }

        val docRes = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = flatDepth,
            depthW = w,
            depthH = h,
            focusNormX = 0.5f,
            focusNormY = 0.5f,
            policy = com.example.camera.DepthScenePolicy.AI_CAM_DOCUMENT,
        )
        assertFalse("Documents must never receive fake bokeh", docRes.shouldApplyBokeh)

        val variedDepth = FloatArray(w * h) { i -> (i % w).toFloat() / (w - 1) }
        val landscapeRes = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = variedDepth,
            depthW = w,
            depthH = h,
            focusNormX = 0.5f,
            focusNormY = 0.5f,
            policy = com.example.camera.DepthScenePolicy.AI_CAM_LANDSCAPE,
        )
        assertFalse("Landscape policy must stay sharp across all depth planes", landscapeRes.shouldApplyBokeh)

        val flatObjectRes = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = flatDepth,
            depthW = w,
            depthH = h,
            focusNormX = 0.5f,
            focusNormY = 0.5f,
            policy = com.example.camera.DepthScenePolicy.AI_CAM_FOOD,
        )
        assertFalse("Flat tabletop with no depth spread must abort fake bokeh", flatObjectRes.shouldApplyBokeh)
    }

    @Test
    fun `AI Cam group policy widens focal band and releases far background leaks`() {
        val w = 40
        val h = 24
        val seg = FloatArray(w * h) { i ->
            val x = i % w
            // Over-expanded 2D mask leaking onto a far distant wall on the right
            if (x in 5..30) 0.90f else 0.0f
        }
        val nearDepth = FloatArray(w * h) { i ->
            val x = i % w
            when {
                x < 18 -> 0.80f // Subject plane
                x < 24 -> 0.68f // Slightly behind second group member
                else -> 0.15f   // Far distant wall leaked into 2D mask!
            }
        }

        val portraitFusion = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = nearDepth,
            depthW = w,
            depthH = h,
            focusNormX = 0.25f,
            focusNormY = 0.5f,
            policy = com.example.camera.DepthScenePolicy.BOKEH_PORTRAIT,
        )
        val groupFusion = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = nearDepth,
            depthW = w,
            depthH = h,
            focusNormX = 0.25f,
            focusNormY = 0.5f,
            policy = com.example.camera.DepthScenePolicy.AI_CAM_GROUP,
            hasMultipleFaces = true,
        )

        assertTrue(
            "AI Cam group band (${groupFusion.sharpBand}) must be wider than single portrait (${portraitFusion.sharpBand})",
            groupFusion.sharpBand > portraitFusion.sharpBand,
        )
        assertTrue(
            "Far wall leak inside 2D mask must be released by 3D depth (${portraitFusion.refinedAlpha[12 * w + 28]})",
            portraitFusion.refinedAlpha[12 * w + 28] < 0.50f,
        )
        assertTrue(
            "Released far wall must receive non-zero bokeh (${portraitFusion.physicalDepthCoc[12 * w + 28]})",
            portraitFusion.physicalDepthCoc[12 * w + 28] > 0.35f,
        )
    }

    @Test
    fun `focal depth sampling resists single specular outlier pixel`() {
        val w = 24
        val h = 24
        val depth = FloatArray(w * h) { 0.72f }
        // Single corrupt outlier spike right under tap center
        depth[12 * w + 12] = 0.02f
        val sampled = com.example.camera.DepthPlaneFusionEngine.sampleFocalDepth(
            nearDepth = depth,
            w = w,
            h = h,
            focusNormX = 12f / (w - 1),
            focusNormY = 12f / (h - 1),
        )
        assertEquals(0.72f, sampled, 0.02f)
    }

    @Test
    fun `depth halo guard prevents unblurred wall rim around cutout in both live and still modes`() {
        val w = 48
        val h = 32
        val seg = FloatArray(w * h)
        val nearDepth = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                when {
                    // Main object (navy fabric)
                    x in 14..26 && y in 8..24 -> {
                        seg[i] = 1.0f
                        nearDepth[i] = 0.80f
                    }
                    // Low-res depth bleed hugging 2px right outside left edge of object (beige wall!)
                    x in 12..13 && y in 8..24 -> {
                        seg[i] = 0.0f
                        nearDepth[i] = 0.79f
                    }
                    // Separate far wall across frame
                    else -> {
                        seg[i] = 0.0f
                        nearDepth[i] = 0.14f
                    }
                }
            }
        }

        val stillFusion = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = nearDepth,
            depthW = w,
            depthH = h,
            focusNormX = 20f / (w - 1),
            focusNormY = 16f / (h - 1),
            policy = com.example.camera.DepthScenePolicy.BOKEH_OBJECT,
            allowCoPlanarExpansion = true,
        )
        // Wall pixel immediately hugging left cutout edge (x=13) MUST NOT become a sharp unblurred halo!
        assertTrue("Still halo rim must stay background (${stillFusion.refinedAlpha[16 * w + 13]})", stillFusion.refinedAlpha[16 * w + 13] < 0.15f)
        assertTrue("Still halo rim must get non-zero blur (${stillFusion.physicalDepthCoc[16 * w + 13]})", stillFusion.physicalDepthCoc[16 * w + 13] > 0.15f)

        val liveFusion = com.example.camera.DepthPlaneFusionEngine.fuseWithSegmentation(
            segAlpha = seg,
            maskW = w,
            maskH = h,
            nearDepth = nearDepth,
            depthW = w,
            depthH = h,
            focusNormX = 20f / (w - 1),
            focusNormY = 16f / (h - 1),
            policy = com.example.camera.DepthScenePolicy.BOKEH_OBJECT,
            allowCoPlanarExpansion = false,
        )
        assertEquals("Live mode must never expand contour outside subject mask", 0.0f, liveFusion.refinedAlpha[16 * w + 13], 0.01f)
        assertTrue("Live subject interior stays razor sharp", liveFusion.refinedAlpha[16 * w + 20] >= 0.99f)
    }

    @Test
    fun `SuperResPolicyEngine skips sharp 1x frames and triggers strong reconstruction on max zoom`() {
        val sharp1x = com.example.camera.SuperResPolicyEngine.decide(
            zoomRatio = 1.0f,
            sharpnessScore = 0.65f,
            sourceLongSide = 2048,
            isPortrait = false,
            isBokeh = false,
            isAiCam = false,
            isSuperResZoomBurst = false,
        )
        assertFalse("Already sharp 1x capture should skip SR", sharp1x.shouldRun)

        val maxZoom = com.example.camera.SuperResPolicyEngine.decide(
            zoomRatio = 10.0f,
            sharpnessScore = 0.22f,
            sourceLongSide = 1600,
            isPortrait = false,
            isBokeh = false,
            isAiCam = false,
            isSuperResZoomBurst = true,
        )
        assertTrue("Max-zoom burst must run SR", maxZoom.shouldRun)
        assertTrue("Max-zoom blend must be strong (${maxZoom.detailBlendWeight})", maxZoom.detailBlendWeight >= 0.70f)
        assertNotNull("Max-zoom crop should upscale target resolution", maxZoom.targetUpscaleLongSide)
        assertTrue(maxZoom.targetUpscaleLongSide!! > 1600)

        val portraitSoft = com.example.camera.SuperResPolicyEngine.decide(
            zoomRatio = 2.0f,
            sharpnessScore = 0.20f,
            sourceLongSide = 2048,
            isPortrait = true,
            isBokeh = true,
            isAiCam = false,
            isSuperResZoomBurst = false,
        )
        assertTrue("Soft portrait should run skin-safe SR", portraitSoft.shouldRun)
        assertTrue(
            "Portrait blend (${portraitSoft.detailBlendWeight}) must stay more restrained than max zoom (${maxZoom.detailBlendWeight})",
            portraitSoft.detailBlendWeight < maxZoom.detailBlendWeight,
        )
    }

    @Test
    fun `SuperResPolicyEngine sharpness scorer ranks crisp edges higher than blurred flat image`() {
        val w = 64
        val h = 64
        val flat = IntArray(w * h) { 0xFF808080.toInt() }
        val crisp = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (((x / 4) + (y / 4)) % 2 == 0) 0xFFE6E6E6.toInt() else 0xFF1A1A1A.toInt()
        }
        val flatScore = com.example.camera.SuperResPolicyEngine.measureSharpnessScore(flat, w, h)
        val crispScore = com.example.camera.SuperResPolicyEngine.measureSharpnessScore(crisp, w, h)
        assertTrue("Flat score should be near 0 ($flatScore)", flatScore < 0.05f)
        assertTrue("Crisp checkerboard score ($crispScore) must greatly exceed flat ($flatScore)", crispScore > flatScore + 0.40f)
    }

    @Test
    fun `SuperResPolicyEngine residual fusion enhances subject texture while protecting blurred bokeh background`() {
        val w = 24
        val h = 16
        val alphaByte = 0xFE
        val base = IntArray(w * h) { (alphaByte shl 24) or (120 shl 16) or (120 shl 8) or 120 }
        // Neural SR proposes crisp +40 luma detail everywhere
        val sr = IntArray(w * h) { (alphaByte shl 24) or (160 shl 16) or (160 shl 8) or 160 }
        // Left half = blurred background (0.0), right half = focused subject (1.0)
        val mask = FloatArray(w * h) { i -> if (i % w >= w / 2) 1.0f else 0.0f }

        com.example.camera.SuperResPolicyEngine.fuseNeuralTextureResidual(
            basePixels = base,
            srPixels = sr,
            width = w,
            height = h,
            blendWeight = 0.80f,
            subjectAlphaMask = mask,
            maskWidth = w,
            maskHeight = h,
            protectBokehBackground = true,
        )

        val bgPx = base[8 * w + 4]
        val fgPx = base[8 * w + 18]
        assertEquals(alphaByte, (bgPx ushr 24) and 0xFF)
        assertEquals(alphaByte, (fgPx ushr 24) and 0xFF)
        val bgLuma = (bgPx ushr 16) and 0xFF
        val fgLuma = (fgPx ushr 16) and 0xFF
        assertTrue("Blurred background must stay close to base ($bgLuma)", bgLuma <= 125)
        assertTrue("Focused subject must receive strong neural texture lift ($fgLuma > $bgLuma)", fgLuma >= bgLuma + 14)
    }

    @Test
    fun `SuperResPolicyEngine tile feather weights stay solid on outer edges and ramp in overlap`() {
        assertEquals(1.0f, com.example.camera.SuperResPolicyEngine.tileFeatherWeight(0, 64, 16, isStartEdge = true, isEndEdge = false), 0.001f)
        assertEquals(1.0f, com.example.camera.SuperResPolicyEngine.tileFeatherWeight(63, 64, 16, isStartEdge = false, isEndEdge = true), 0.001f)
        val innerStart = com.example.camera.SuperResPolicyEngine.tileFeatherWeight(0, 64, 16, isStartEdge = false, isEndEdge = false)
        val innerMid = com.example.camera.SuperResPolicyEngine.tileFeatherWeight(8, 64, 16, isStartEdge = false, isEndEdge = false)
        val innerCenter = com.example.camera.SuperResPolicyEngine.tileFeatherWeight(32, 64, 16, isStartEdge = false, isEndEdge = false)
        assertTrue("Overlap edge ($innerStart) < mid ($innerMid) < center ($innerCenter)", innerStart < innerMid && innerMid < innerCenter)
        assertEquals(1.0f, innerCenter, 0.001f)
    }

    @Test
    fun `OpticaNativeEngine core version reports graceful fallback on JVM`() {
        assertFalse(com.example.camera.OpticaNativeEngine.isCoreLoaded)
        assertEquals(0, com.example.camera.OpticaNativeEngine.getCoreVersion())
        assertFalse(com.example.camera.OpticaNativeEngine.isMatteLoaded)
        assertFalse(com.example.camera.OpticaNativeEngine.isPsfLoaded)
        assertFalse(com.example.camera.OpticaNativeEngine.isHdLoaded)
        assertFalse(com.example.camera.OpticaNativeEngine.isTrackerLoaded)
        assertTrue(com.example.camera.OpticaNativeEngine.loadedLibs.isEmpty())
    }

    @Test
    fun `HdMasteringEngine enhances subject contrast and micro-texture while protecting bokeh background`() {
        val w = 32
        val h = 24
        val alphaByte = 0xFD
        val original = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            // Identical textured pattern on both left (blurred bg) and right (focused subject)
            val base = if ((x + y) % 2 == 0) 110 else 150
            (alphaByte shl 24) or (base shl 16) or (base shl 8) or base
        }
        val pixels = original.copyOf()
        val mask = FloatArray(w * h) { i -> if (i % w >= w / 2) 1.0f else 0.0f }

        com.example.camera.HdMasteringEngine.applyMasteringPixels(
            pixels = pixels,
            width = w,
            height = h,
            subjectAlphaMask = mask,
            maskWidth = w,
            maskHeight = h,
            protectBokehBackground = true,
            isPortrait = false,
            zoomRatio = 1.0f,
            strength = 1.0f,
        )

        fun avgAbsDelta(xRange: IntRange): Double {
            var sum = 0.0
            var cnt = 0
            for (y in 4 until h - 4) {
                for (x in xRange) {
                    val i = y * w + x
                    assertEquals(alphaByte, (pixels[i] ushr 24) and 0xFF)
                    val l0 = (original[i] ushr 16) and 0xFF
                    val l1 = (pixels[i] ushr 16) and 0xFF
                    sum += kotlin.math.abs(l1 - l0).toDouble()
                    cnt++
                }
            }
            return sum / cnt.coerceAtLeast(1)
        }

        val bgDelta = avgAbsDelta(2..11)
        val fgDelta = avgAbsDelta(20..29)
        assertTrue("Subject micro-texture delta ($fgDelta) must clearly exceed protected bokeh bg ($bgDelta)", fgDelta > bgDelta * 3.0)
        assertTrue("Subject must receive tangible DSLR+Pixel contrast lift ($fgDelta)", fgDelta >= 8.0)
    }

    @Test
    fun `LiveMaskTracker accurately recovers rigid frame shift and rejects blank frames`() {
        val w = 48
        val h = 36
        fun pattern(ox: Int, oy: Int): ByteArray = ByteArray(w * h) { i ->
            val x = (i % w) - ox
            val y = (i / w) - oy
            val inRect = x in 14..28 && y in 10..24
            val stripe = ((x / 3) % 2 == 0)
            val v = if (inRect) (if (stripe) 220 else 60) else 130
            v.toByte()
        }
        val prev = pattern(0, 0)
        val cur = pattern(3, -2)
        val res = com.example.camera.LiveMaskTracker.estimateRigidShift(prev, cur, w, h, maxShiftPx = 6)
        assertEquals(3f / w.toFloat(), res.dxNorm, 0.025f)
        assertEquals(-2f / h.toFloat(), res.dyNorm, 0.025f)
        assertTrue("Expected confident lock on textured frame, got ${res.confidence}", res.confidence >= 0.45f)

        val blank = ByteArray(w * h) { 128.toByte() }
        val blankRes = com.example.camera.LiveMaskTracker.estimateRigidShift(blank, blank, w, h, maxShiftPx = 6)
        assertEquals(0f, blankRes.confidence, 0.001f)
    }

    @Test
    fun `MatteDecontaminator removes bright sky spill on semi-transparent rim without altering opaque core`() {
        val w = 16
        val h = 16
        val alpha = FloatArray(w * h) { i ->
            val x = i % w
            when {
                x <= 6 -> 1.0f // Solid dark hair interior
                x == 7 -> 0.40f // Semi-transparent wispy rim contaminated by bright sky
                else -> 0.0f // Bright sky background
            }
        }
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            when {
                x <= 6 -> (0xFF shl 24) or (28 shl 16) or (24 shl 8) or 22
                x == 7 -> (0xFF shl 24) or (170 shl 16) or (190 shl 8) or 220 // sky spill
                else -> (0xFF shl 24) or (225 shl 16) or (235 shl 8) or 248
            }
        }
        com.example.camera.MatteDecontaminator.decontaminateRimPixels(pixels, alpha, w, h, strength = 0.72f)
        val corePx = pixels[8 * w + 3]
        assertEquals(28, (corePx ushr 16) and 0xFF)
        assertEquals(24, (corePx ushr 8) and 0xFF)
        assertEquals(22, corePx and 0xFF)

        val rimPx = pixels[8 * w + 7]
        val rimLuma = ((rimPx ushr 16) and 0xFF + (rimPx ushr 8) and 0xFF + (rimPx and 0xFF)) / 3
        assertTrue("Expected bright sky spill reduced on hair rim ($rimLuma)", rimLuma < 145)
    }

    @Test
    fun `MultiFaceMaskProtector locks both parent and child faces sharp with zero CoC`() {
        val w = 64
        val h = 48
        val mask = FloatArray(w * h) { 0.15f }
        val coc = FloatArray(w * h) { 0.90f }
        val faces = listOf(
            com.example.camera.NormalizedFaceRect(left = 0.18f, top = 0.18f, right = 0.44f, bottom = 0.56f), // Adult
            com.example.camera.NormalizedFaceRect(left = 0.62f, top = 0.52f, right = 0.92f, bottom = 0.92f), // Child
        )
        com.example.camera.MultiFaceMaskProtector.reinforceNormalizedFaces(
            mask = mask,
            maskW = w,
            maskH = h,
            faces = faces,
            minAlpha = 0.98f,
            cocToZero = coc,
        )
        val adultIdx = (0.35f * h).toInt() * w + (0.31f * w).toInt()
        val childIdx = (0.72f * h).toInt() * w + (0.77f * w).toInt()
        val bgIdx = (0.10f * h).toInt() * w + (0.88f * w).toInt()

        assertTrue("Adult face must stay inviolably sharp (${mask[adultIdx]})", mask[adultIdx] >= 0.98f)
        assertEquals(0f, coc[adultIdx], 0.001f)
        assertTrue("Child face must stay inviolably sharp (${mask[childIdx]})", mask[childIdx] >= 0.98f)
        assertEquals(0f, coc[childIdx], 0.001f)
        assertTrue("Background far from faces must stay blurred (${mask[bgIdx]}, ${coc[bgIdx]})", mask[bgIdx] <= 0.20f && coc[bgIdx] >= 0.85f)
    }

    @Test
    fun `14 native libs match across CMakeLists and OpticaNativeEngine and build workflow`() {
        val root = java.io.File(".").let { if (java.io.File(it, "app/src/main/cpp/CMakeLists.txt").exists()) it else java.io.File(it, "..") }
        val cmake = java.io.File(root, "app/src/main/cpp/CMakeLists.txt").readText()
        val cmakeLibs = Regex("""add_library\((optica_\w+)\s+SHARED""").findAll(cmake).map { it.groupValues[1] }.toList()
        assertEquals(14, cmakeLibs.size)

        val eng = java.io.File(root, "app/src/main/java/com/example/camera/OpticaNativeEngine.kt").readText()
        val listMatch = Regex("""libraryNames\s*=\s*listOf\((.*?)\)""", RegexOption.DOT_MATCHES_ALL).find(eng)!!
        val ktLibs = Regex(""""(optica_\w+)"""").findAll(listMatch.groupValues[1]).map { it.groupValues[1] }.toList()
        assertEquals(cmakeLibs, ktLibs)

        val ymlFile = java.io.File(root, ".github/workflows/build.yml")
        if (ymlFile.exists()) {
            val yml = ymlFile.readText()
            val blocks = Regex("""EXPECTED_LIBS=\((.*?)\)""", RegexOption.DOT_MATCHES_ALL).findAll(yml).toList()
            assertEquals(2, blocks.size)
            for (blk in blocks) {
                val yLibs = Regex(""""lib(optica_\w+)\.so"""").findAll(blk.groupValues[1]).map { it.groupValues[1] }.toList()
                assertEquals(cmakeLibs, yLibs)
            }
        }
    }

    @Test
    fun `mask UV transform applies center-crop before top-down shift with exact Y sign`() {
        // Suppose subject moved DOWN (+0.02) and RIGHT (+0.015) in top-down bitmap space.
        // At center-bottom-ish preview UV (0.5, 0.3) with vertical crop (scaleY=0.8, offY=0.1):
        // cropped = (0.5, 0.34), topDown = (0.5, 0.66), shifted topDown = (0.485, 0.64).
        val (mx, my) = com.example.ui.components.PortraitPreviewGLRenderer.mapPreviewUvToMaskUv(
            uvX = 0.50f,
            uvY = 0.30f,
            cropScaleX = 1.0f,
            cropScaleY = 0.8f,
            cropOffX = 0.0f,
            cropOffY = 0.1f,
            shiftTopDownX = 0.015f,
            shiftTopDownY = 0.020f,
        )
        assertEquals(0.485f, mx, 0.0005f)
        assertEquals(0.640f, my, 0.0005f)
    }

    @Test
    fun `bounded mask shift deadzones jitter rejects low confidence and clamps large parallax`() {
        assertEquals(0f to 0f, com.example.ui.components.PortraitPreviewGLRenderer.computeBoundedMaskShift(0.05f, 0.05f, confidence = 0.45f, ageMs = 60L))
        assertEquals(0f to 0f, com.example.ui.components.PortraitPreviewGLRenderer.computeBoundedMaskShift(0.05f, 0.05f, confidence = 0.90f, ageMs = 10L))
        assertEquals(0f to 0f, com.example.ui.components.PortraitPreviewGLRenderer.computeBoundedMaskShift(0.001f, -0.001f, confidence = 0.90f, ageMs = 60L))

        val (clampedX, clampedY) = com.example.ui.components.PortraitPreviewGLRenderer.computeBoundedMaskShift(0.18f, -0.22f, confidence = 0.95f, ageMs = 80L)
        assertEquals(0.028f, clampedX, 0.0001f)
        assertEquals(-0.028f, clampedY, 0.0001f)
    }

    @Test
    fun `LiveMaskReuse guard rejects stale or focus-shifted masks`() {
        assertTrue(
            PortraitBokehProcessor.isLiveSnapshotReusable(
                snapshotTimestampMs = 10_000L,
                nowMs = 10_300L,
                snapshotFocusX = 0.50f,
                snapshotFocusY = 0.45f,
                expectedFocusX = 0.52f,
                expectedFocusY = 0.47f,
            ),
        )
        // Old 3.5s ghost mask must NEVER be reused
        assertFalse(
            PortraitBokehProcessor.isLiveSnapshotReusable(
                snapshotTimestampMs = 10_000L,
                nowMs = 13_500L,
                snapshotFocusX = 0.50f,
                snapshotFocusY = 0.45f,
                expectedFocusX = 0.50f,
                expectedFocusY = 0.45f,
            ),
        )
        // Fresh mask from a different focus target must NEVER be reused
        assertFalse(
            PortraitBokehProcessor.isLiveSnapshotReusable(
                snapshotTimestampMs = 10_000L,
                nowMs = 10_150L,
                snapshotFocusX = 0.25f,
                snapshotFocusY = 0.45f,
                expectedFocusX = 0.65f,
                expectedFocusY = 0.45f,
            ),
        )
    }

    @Test
    fun `SuperResPolicy skips slow tiled SR on 1x Bokeh even when background blur lowers sharpness`() {
        val bokeh1x = com.example.camera.SuperResPolicyEngine.decide(
            zoomRatio = 1.0f,
            sharpnessScore = 0.18f, // blurred bokeh background pulls global score down
            sourceLongSide = 4032,
            isPortrait = false,
            isBokeh = true,
            isAiCam = false,
            isSuperResZoomBurst = false,
        )
        assertFalse("1x Bokeh must use fast native optica_hd instead of slow tiled Real-ESRGAN", bokeh1x.shouldRun)

        val bokeh2x = com.example.camera.SuperResPolicyEngine.decide(
            zoomRatio = 2.0f,
            sharpnessScore = 0.18f,
            sourceLongSide = 4032,
            isPortrait = false,
            isBokeh = true,
            isAiCam = false,
            isSuperResZoomBurst = false,
        )
        assertTrue("Zoomed Bokeh >= 1.8x should still run Real-ESRGAN", bokeh2x.shouldRun)
    }

    @Test
    fun `MediaStorageHelper uses millisecond-unique timestamps to prevent rapid-shot collisions`() {
        val root = java.io.File(".").let { if (java.io.File(it, "app/src/main/java/com/example/camera/MediaStorageHelper.kt").exists()) it else java.io.File(it, "..") }
        val src = java.io.File(root, "app/src/main/java/com/example/camera/MediaStorageHelper.kt").readText()
        val msCount = Regex("""SimpleDateFormat\("yyyyMMdd_HHmmss_SSS"""").findAll(src).count()
        assertTrue("Expected millisecond timestamps in JPEG/DNG/Video helpers (found $msCount)", msCount >= 3)
    }

    @Test
    fun `still and live Bokeh shaders enforce strict foreground exclusion and Porter-Duff Over`() {
        val root = java.io.File(".").let {
            if (java.io.File(it, "app/src/main/java/com/example/camera/StillBokehGLRenderer.kt").exists()) it else java.io.File(it, "..")
        }
        val stillSrc = java.io.File(root, "app/src/main/java/com/example/camera/StillBokehGLRenderer.kt").readText()
        val liveSrc = java.io.File(root, "app/src/main/java/com/example/ui/components/PortraitPreviewGLRenderer.kt").readText()

        // 1. Strict eroded exclusion (0% foreground color enters blur pyramid)
        assertTrue(stillSrc.contains("smoothstep(0.02, 0.22, fgMax)"))
        assertTrue(liveSrc.contains("smoothstep(0.02, 0.22, fgMax)"))
        assertFalse("Old leaky foreground band must be removed from still BG_ISO", stillSrc.contains("smoothstep(0.14, 0.68, fg0)"))
        assertFalse("Old leaky foreground band must be removed from live BG_ISOLATE", liveSrc.contains("smoothstep(0.08, 0.78, fg)"))

        // 2. 4-level pull-push pyramid (1/16) with no sharp leak inside halo zones
        assertTrue(stillSrc.contains("bgDown3Fbo"))
        assertTrue(stillSrc.contains("smoothstep(0.90, 0.99, p0.a)"))
        assertFalse("Old leaky BG_FILL mix must be removed", stillSrc.contains("smoothstep(0.18, 0.78, p0.a)"))
        assertTrue(liveSrc.contains("kawaseDown3Fbo"))

        // 3. Exact Linear-Light Porter-Duff Over (no wide 0.06..0.96 double-edge ghost band)
        assertTrue(stillSrc.contains("float fgMatte = smoothstep(0.24, 0.74, mask.r);"))
        assertFalse(stillSrc.contains("1.0 - smoothstep(0.06, 0.96, mask.r)"))
        assertTrue(liveSrc.contains("float fgMatte = smoothstep(uEdgeSoftLo, uEdgeSoftHi, maskSnap.r);"))
    }

    @Test
    fun `optica_matte uses bilinear sampling and strict alpha decontamination gate`() {
        val root = java.io.File(".").let {
            if (java.io.File(it, "app/src/main/cpp/src/optica_matte.cpp").exists()) it else java.io.File(it, "..")
        }
        val matte = java.io.File(root, "app/src/main/cpp/src/optica_matte.cpp").readText()
        assertTrue("Expected bilinear helper for full-res decontamination", matte.contains("sample_bilinear_f("))
        assertTrue("Expected strict [0.35..0.82] decontamination gate", matte.contains("a < 0.35f || a > 0.82f"))
        assertFalse("Old nearest-neighbor mask index must be gone", matte.contains("int(y * inv_sy + 0.5f)"))
        assertFalse("Old sky-darkening 0.08 gate must be gone", matte.contains("a <= 0.08f || a >= 0.86f"))
    }

    @Test
    fun `live Bokeh eliminates ViT CPU contention and global parallax shift`() {
        val root = java.io.File(".").let {
            if (java.io.File(it, "app/src/main/java/com/example/camera/PortraitBokehProcessor.kt").exists()) it else java.io.File(it, "..")
        }
        val proc = java.io.File(root, "app/src/main/java/com/example/camera/PortraitBokehProcessor.kt").readText()
        val depth = java.io.File(root, "app/src/main/java/com/example/camera/OfflineDepthEstimator.kt").readText()
        assertFalse("Live Bokeh must not stall Kryo cores with ViT depth", proc.contains("depthEstimator.requestLiveDepthRefresh("))
        assertFalse("Live Bokeh must not apply drifting global rigid shift", proc.contains("LiveMaskTracker.computeFrameShift("))
        assertFalse("Artificial rimFloor halo ring must be removed", depth.contains("val rimFloor ="))
    }
}

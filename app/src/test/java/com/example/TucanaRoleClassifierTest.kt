package com.example

import android.hardware.camera2.CaptureRequest
import com.example.camera.TucanaRoleClassifier
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TucanaRoleClassifierTest {

    @Test
    fun `classifies tucana physical sensors accurately`() {
        val main = TucanaRoleClassifier.classify(
            id = "0",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 6.74f,
            aperture = 1.69f,
            activeWidth = 6016,
            activeHeight = 4512,
            isLogicalMultiCamera = false,
            physicalIds = emptyList(),
            minFocusDistance = 10f,
            hasOis = true,
            capabilities = listOf("BACKWARD_COMPATIBLE", "RAW"),
        )
        assertEquals("1x", main.shortBadge)
        assertTrue(main.tucanaHint.contains("s5khmx_tucana"))

        val macro = TucanaRoleClassifier.classify(
            id = "4",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 1.94f,
            aperture = 2.4f,
            activeWidth = 1600,
            activeHeight = 1200,
            isLogicalMultiCamera = false,
            physicalIds = emptyList(),
            minFocusDistance = 50f,
            hasOis = false,
            capabilities = listOf("BACKWARD_COMPATIBLE"),
        )
        assertEquals("Macro", macro.shortBadge)

        val tele5x = TucanaRoleClassifier.classify(
            id = "5",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 8.74f,
            aperture = 2.0f,
            activeWidth = 3264,
            activeHeight = 2448,
            isLogicalMultiCamera = false,
            physicalIds = emptyList(),
            minFocusDistance = 2.5f,
            hasOis = true,
            capabilities = listOf("BACKWARD_COMPATIBLE"),
        )
        assertEquals("5x", tele5x.shortBadge)

        val dualBokeh = TucanaRoleClassifier.classify(
            id = "7",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 6.74f,
            aperture = 1.69f,
            activeWidth = 6016,
            activeHeight = 4512,
            isLogicalMultiCamera = true,
            physicalIds = listOf("0", "2"),
            minFocusDistance = 10f,
            hasOis = true,
            capabilities = listOf("BACKWARD_COMPATIBLE", "LOGICAL_MULTI_CAM"),
        )
        assertEquals("Bokeh#7", dualBokeh.shortBadge)

        val sat6WithoutLogicalFlag = TucanaRoleClassifier.classify(
            id = "6",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 6.74f,
            aperture = 1.69f,
            activeWidth = 6016,
            activeHeight = 4512,
            isLogicalMultiCamera = false,
            physicalIds = emptyList(),
            minFocusDistance = 10f,
            hasOis = true,
            capabilities = listOf("BACKWARD_COMPATIBLE"),
        )
        assertEquals("SAT#6", sat6WithoutLogicalFlag.shortBadge)

        val aux12WithoutLogicalFlag = TucanaRoleClassifier.classify(
            id = "12",
            facing = CameraFacingKind.BACK,
            focalLengthMm = 6.74f,
            aperture = 1.69f,
            activeWidth = 6016,
            activeHeight = 4512,
            isLogicalMultiCamera = false,
            physicalIds = emptyList(),
            minFocusDistance = 10f,
            hasOis = false,
            capabilities = listOf("BACKWARD_COMPATIBLE"),
        )
        assertEquals("Aux#12", aux12WithoutLogicalFlag.shortBadge)
    }

    @Test
    fun `filters previewable ids to the 6 physical sensors on tucana`() {
        // IDs 0..5 with logical_camera_type = 0 and role < 60 are previewable
        assertTrue(
            TucanaRoleClassifier.isPreviewSupported(
                id = "5",
                logicalCameraType = 0,
                xiaomiCameraRole = 23,
                isLogicalMultiCamera = false,
                physicalIds = emptyList(),
                capabilities = listOf("BACKWARD_COMPATIBLE", "YUV_REPROC"),
                hasPreviewSizes = true,
                isTucanaDevice = true,
            )
        )

        // IDs 6..14 with vendor tags logical_camera_type=2 / role=60 are non-previewable
        assertFalse(
            TucanaRoleClassifier.isPreviewSupported(
                id = "6",
                logicalCameraType = 2,
                xiaomiCameraRole = 60,
                isLogicalMultiCamera = false,
                physicalIds = emptyList(),
                capabilities = listOf("BACKWARD_COMPATIBLE"),
                hasPreviewSizes = true,
                isTucanaDevice = true,
            )
        )

        // Fallback when vendor tags are stripped on tucana for IDs >= 6
        assertFalse(
            TucanaRoleClassifier.isPreviewSupported(
                id = "12",
                logicalCameraType = null,
                xiaomiCameraRole = null,
                isLogicalMultiCamera = false,
                physicalIds = emptyList(),
                capabilities = listOf("BACKWARD_COMPATIBLE"),
                hasPreviewSizes = true,
                isTucanaDevice = true,
            )
        )

        // Missing BACKWARD_COMPATIBLE or empty preview sizes are rejected
        assertFalse(
            TucanaRoleClassifier.isPreviewSupported(
                id = "0",
                logicalCameraType = 0,
                xiaomiCameraRole = 0,
                isLogicalMultiCamera = false,
                physicalIds = emptyList(),
                capabilities = listOf("RAW"),
                hasPreviewSizes = true,
                isTucanaDevice = true,
            )
        )
        assertFalse(
            TucanaRoleClassifier.isPreviewSupported(
                id = "0",
                logicalCameraType = 0,
                xiaomiCameraRole = 0,
                isLogicalMultiCamera = false,
                physicalIds = emptyList(),
                capabilities = listOf("BACKWARD_COMPATIBLE"),
                hasPreviewSizes = false,
                isTucanaDevice = true,
            )
        )
    }

    @Test
    fun `selects safe 4_3 preview size up to 1600x1200`() {
        val sizes = listOf(
            CameraSize(4000, 3000),
            CameraSize(1920, 1080),
            CameraSize(1600, 1200),
            CameraSize(1280, 960),
            CameraSize(640, 480),
        )
        val picked = TucanaRoleClassifier.selectSafePreviewSize(sizes)
        assertEquals(CameraSize(1600, 1200), picked)
    }

    @Test
    fun `selects largest standard 4_3 jpeg capture size`() {
        val sizes = listOf(
            CameraSize(6016, 4512),
            CameraSize(6016, 3384),
            CameraSize(4032, 3024),
        )
        val picked = TucanaRoleClassifier.selectSafeJpegSize(sizes)
        assertEquals(CameraSize(6016, 4512), picked)
    }

    @Test
    fun `selects safe 4_3 yuv capture size for ov08a10`() {
        val sizes = listOf(
            CameraSize(3264, 2448),
            CameraSize(3264, 1836),
            CameraSize(1600, 1200),
        )
        val picked = TucanaRoleClassifier.selectSafeYuvSize(sizes)
        assertEquals(CameraSize(3264, 2448), picked)
    }

    @Test
    fun `selects off af mode for fixed focus sensor`() {
        val mode = TucanaRoleClassifier.selectSafeAfMode(
            availableAfModes = listOf(
                CaptureRequest.CONTROL_AF_MODE_OFF,
                CaptureRequest.CONTROL_AF_MODE_AUTO,
            ),
            minFocusDistance = 0f,
        )
        assertEquals(CaptureRequest.CONTROL_AF_MODE_OFF, mode)
    }

    @Test
    fun `resolves Tele5xProfile preferred 4_3 preview size and capture size bounds`() {
        val previewSizes = listOf(
            CameraSize(2432, 1824),
            CameraSize(1600, 1200),
            CameraSize(1440, 1080),
            CameraSize(1280, 960),
        )
        val yuvSizes = listOf(
            CameraSize(3264, 2448),
            CameraSize(2432, 1824),
            CameraSize(1600, 1200),
        )
        val node = com.example.camera.model.CameraNodeInfo(
            id = "5",
            inPublicList = false,
            shortBadge = "5x",
            displayName = "Téléobjectif 5x OIS",
            tucanaHint = "ov08a10",
            facing = CameraFacingKind.BACK,
            hardwareLevel = "LIMITED",
            focalLengthsMm = listOf(8.74f),
            apertures = listOf(2.0f),
            sensorOrientation = 90,
            activeArrayWidth = 3264,
            activeArrayHeight = 2448,
            minFocusDistance = 2.5f,
            hasOis = true,
            supportsZslControl = true,
            supportsRaw = false,
            isLogicalMultiCamera = false,
            physicalCameraIds = emptyList(),
            maxDigitalZoom = 10f,
            zoomRatioRange = 1f to 10f,
            selectedPreviewSize = CameraSize(1600, 1200),
            selectedCaptureSize = CameraSize(3264, 2448),
            selectedYuvCaptureSize = CameraSize(3264, 2448),
            availablePreviewSizes = previewSizes,
            availableJpegSizes = yuvSizes,
            availableYuvSizes = yuvSizes,
            availableRawSensorSizes = listOf(CameraSize(3264, 2448)),
            availableRaw10Sizes = listOf(CameraSize(3264, 2448)),
            capabilities = listOf("BACKWARD_COMPATIBLE"),
            availableAfModes = listOf(0, 1, 4),
            availableAeModes = listOf(1),
            vendorKeyCount = 0,
            vendorKeySample = emptyList(),
        )

        assertEquals(
            CameraSize(1440, 1080),
            TucanaRoleClassifier.resolvePreviewSize(node, com.example.camera.model.Tele5xProfile.OPMODE_61444_LMC),
        )
        assertEquals(
            CameraSize(2432, 1824),
            TucanaRoleClassifier.resolvePreviewSize(node, com.example.camera.model.Tele5xProfile.RECORD_TEMPLATE_2432),
        )
        assertEquals(
            CameraSize(2432, 1824),
            TucanaRoleClassifier.resolveSizeByMaxWidth(yuvSizes, 2432, null),
        )
        assertEquals(
            CameraSize(3264, 2448),
            TucanaRoleClassifier.resolveSizeByMaxWidth(yuvSizes, 3264, null),
        )
    }

    @Test
    fun `exposes distinct isolated diagnostic vectors for ID 5`() {
        val profiles = com.example.camera.model.Tele5xProfile.entries
        assertEquals(12, profiles.size)
        val opModes = profiles.map { it.operatingMode }.toSet()
        assertTrue(opModes.containsAll(listOf(61444, 32772, 61448, 32776, 32769, 32784, 36864, 32778)))
        assertTrue(profiles.any { it.yuvOnlyPreview })
        assertTrue(profiles.all { it.forceFullCropRegion })
        assertTrue(profiles.any { it.requestTemplate == 3 })
        assertTrue(profiles.any { !it.usesSurfaceView })
        assertTrue(
            profiles.any {
                it.captureStreamMode == com.example.camera.model.TeleCaptureStreamMode.RAW10_PLUS_YUV
            },
        )
    }
}

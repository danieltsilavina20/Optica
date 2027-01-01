package com.example.camera

import android.content.Context
import android.content.pm.ApplicationInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.TucanaHalCapabilities

/**
 * Inspects Qualcomm CamX / Xiaomi vendor capabilities exposed cleanly through Camera2
 * without violating Treble/SELinux VNDK library isolation (`camera.qcom.so` runs in vendor HAL).
 *
 * Automatically detects:
 * - System / priv-app installation status (enables CamX SAT logical zoom if permitted by ROM)
 * - SAT logical multi-camera IDs (roles 60, 62, 120, 180 / IDs 6, 8, 10, 11 on tucana)
 * - Dual Bokeh logical IDs (roles 61, 63 / IDs 7, 9 on tucana)
 * - API 30+ concurrent camera sensor combinations (e.g. Wide 0 + Tele 2 or UW 3)
 * - Available Qualcomm (`org.codeaurora.qcamera3`, `org.quic.camera`) & Xiaomi vendor key prefixes
 */
object TucanaHalBridge {

    enum class LogicalHalRole(val label: String) {
        SAT_ZOOM("SAT Zoom continu"),
        DUAL_BOKEH("Dual Bokeh CamX"),
        AUX_LOGICAL("Logique CamX"),
    }

    fun isSystemPrivilegedApp(context: Context): Boolean = runCatching {
        val flags = context.applicationInfo.flags
        (flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    }.getOrDefault(false)

    fun hasSystemCameraPermission(context: Context): Boolean = runCatching {
        context.checkSelfPermission("android.permission.SYSTEM_CAMERA") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun classifyLogicalRole(node: CameraNodeInfo): LogicalHalRole? {
        if (!node.isLogicalMultiCamera && node.xiaomiCameraRole == null && (node.id.toIntOrNull() ?: 0) < 6) {
            return null
        }
        val role = node.xiaomiCameraRole
        return when {
            role in setOf(60, 62, 120, 180) ||
                node.id in setOf("6", "8", "10", "11", "60", "62", "120", "180") ->
                LogicalHalRole.SAT_ZOOM
            role in setOf(61, 63) || node.id in setOf("7", "9", "61", "63") ->
                LogicalHalRole.DUAL_BOKEH
            node.logicalCameraType != null && node.logicalCameraType != 0 ->
                LogicalHalRole.AUX_LOGICAL
            node.isLogicalMultiCamera || node.physicalCameraIds.size > 1 ->
                LogicalHalRole.AUX_LOGICAL
            else -> null
        }
    }

    fun probeCapabilities(
        context: Context,
        cameraManager: CameraManager,
        cameras: List<CameraNodeInfo>,
        blockedLogicalIds: Set<String> = emptySet(),
    ): TucanaHalCapabilities {
        val isSysApp = isSystemPrivilegedApp(context)

        val satIds = mutableListOf<String>()
        val bokehIds = mutableListOf<String>()
        val prefixSet = linkedSetOf<String>()
        var supportsDepth = false

        for (cam in cameras) {
            if (cam.capabilities.contains("DEPTH_OUTPUT")) {
                supportsDepth = true
            }
            for (k in cam.vendorKeySample) {
                val dot1 = k.indexOf('.')
                val dot2 = if (dot1 > 0) k.indexOf('.', dot1 + 1) else -1
                val dot3 = if (dot2 > 0) k.indexOf('.', dot2 + 1) else -1
                val prefix = when {
                    dot3 > 0 -> k.substring(0, dot3)
                    dot2 > 0 -> k.substring(0, dot2)
                    else -> k
                }
                if (prefix.isNotBlank()) prefixSet.add(prefix)
            }

            when (classifyLogicalRole(cam)) {
                LogicalHalRole.SAT_ZOOM -> satIds += cam.id
                LogicalHalRole.DUAL_BOKEH -> bokehIds += cam.id
                else -> Unit
            }
        }

        val concurrentRearPairs = queryConcurrentRearPairs(cameraManager, cameras)
        val supportsWideTele = concurrentRearPairs.any { pair ->
            pair.contains("0") && (pair.contains("2") || pair.contains("3") || pair.contains("5"))
        }

        // MiuiCamera opens STANDALONE_SAT (180) first, then SAT (120), then multi-cam SAT (60)
        val satPriorityRoles = listOf(180, 120, 60, 62)
        val prioritizedSatIds = satIds.sortedBy { id ->
            val node = cameras.firstOrNull { it.id == id }
            val role = node?.xiaomiCameraRole ?: id.toIntOrNull()
            val roleIdx = satPriorityRoles.indexOf(role)
            if (roleIdx >= 0) roleIdx else when (id) {
                "11" -> 0
                "10" -> 1
                "6" -> 2
                "8" -> 3
                else -> 10
            }
        }
        val preferredSat = prioritizedSatIds.firstOrNull { id ->
            val node = cameras.firstOrNull { it.id == id }
            node != null &&
                node.availablePreviewSizes.isNotEmpty() &&
                !blockedLogicalIds.contains(id)
        } ?: prioritizedSatIds.firstOrNull { !blockedLogicalIds.contains(it) }

        val preferredBokeh = bokehIds.firstOrNull { id ->
            val node = cameras.firstOrNull { it.id == id }
            node != null &&
                node.availablePreviewSizes.isNotEmpty() &&
                !blockedLogicalIds.contains(id)
        } ?: bokehIds.firstOrNull { !blockedLogicalIds.contains(it) }

        val supportsZoomRatio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && cameras.any { node ->
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(node.id)
                chars.availableCaptureRequestKeys.any { it.name == CaptureRequest.CONTROL_ZOOM_RATIO.name }
            }.getOrDefault(false)
        }

        return TucanaHalCapabilities(
            isSystemApp = isSysApp,
            satLogicalIds = satIds,
            preferredSatId = preferredSat,
            dualBokehLogicalIds = bokehIds,
            preferredBokehId = preferredBokeh,
            concurrentRearPairs = concurrentRearPairs,
            supportsConcurrentWideTele = supportsWideTele,
            supportsDepthOutput = supportsDepth,
            supportsZoomRatioControl = supportsZoomRatio,
            vendorTagPrefixes = prefixSet.toList(),
            blockedLogicalIds = blockedLogicalIds,
        )
    }

    private fun queryConcurrentRearPairs(
        cameraManager: CameraManager,
        cameras: List<CameraNodeInfo>,
    ): List<Set<String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val rearIds = cameras.filter { it.facing == CameraFacingKind.BACK }.map { it.id }.toSet()
        return runCatching {
            cameraManager.concurrentCameraIds
                .filter { pair -> pair.size >= 2 && pair.any { it in rearIds } }
                .take(8)
        }.getOrDefault(emptyList())
    }

    fun isPurePhysicalPreviewNode(
        id: String,
        characteristics: CameraCharacteristics,
    ): Boolean {
        val caps = TucanaRoleClassifier.capabilityNames(
            characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
        )
        val isLogical = caps.contains("LOGICAL_MULTI_CAM")
        val physicalCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { characteristics.physicalCameraIds.size }.getOrDefault(0)
        } else {
            0
        }
        val numericId = id.toIntOrNull()
        return !isLogical && physicalCount <= 1 && (numericId == null || numericId < 6)
    }
}

package com.example.camera

import android.graphics.Bitmap

/**
 * JNI bridge to the 14 modular C++20 / ARM64 NEON computational photography libraries:
 * - liboptica_core.so    : NEON linear LUTs, parallel worker pool, guided filter
 * - liboptica_detail.so  : Edge-directed deconvolution & chromatic aberration suppression
 * - liboptica_bokeh.so   : Foreground-excluded optical CoC bokeh (zero halo / zero fog)
 * - liboptica_mfsr.so    : Multi-frame sub-pixel super-resolution (108 MP)
 * - liboptica_night.so   : Pyramidal tile alignment + frequency-weighted Night fusion
 * - liboptica_flow.so    : Real-time inter-lens optical alignment & photometric matching
 * - liboptica_isp.so     : Per-sensor calibrated linear-light mini-ISP mastering
 * - liboptica_lut3d.so   : 33x33x33 trilinear 3D LUT editorial photo effects
 * - liboptica_hdr.so     : Linear-light multi-frame ghost-rejected HDR+ fusion
 * - liboptica_denoise.so : Edge-preserving YCbCr chroma + shadow-gated luma denoise
 * - liboptica_matte.so   : Chrominance-guided hair/ear matte polish & color decontamination
 * - liboptica_psf.so     : 9-blade rounded aperture-disc CoC optical bokeh PSF engine
 * - liboptica_hd.so      : 3-band Laplacian DSLR + Google Pixel HD mastering engine
 * - liboptica_tracker.so : Sub-millisecond NEON rigid mask shift tracker for live bokeh
 *
 * Gracefully reports availability so JVM unit tests and non-NDK builds never crash.
 */
object OpticaNativeEngine {

    private val libraryNames = listOf(
        "optica_core",
        "optica_detail",
        "optica_bokeh",
        "optica_mfsr",
        "optica_night",
        "optica_flow",
        "optica_isp",
        "optica_lut3d",
        "optica_hdr",
        "optica_denoise",
        "optica_matte",
        "optica_psf",
        "optica_hd",
        "optica_tracker",
    )

    val loadedLibs: List<String>
    val isCoreLoaded: Boolean
    val isDetailLoaded: Boolean
    val isBokehLoaded: Boolean
    val isMfsrLoaded: Boolean
    val isNightLoaded: Boolean
    val isFlowLoaded: Boolean
    val isIspLoaded: Boolean
    val isLut3dLoaded: Boolean
    val isHdrProLoaded: Boolean
    val isDenoiseLoaded: Boolean
    val isMatteLoaded: Boolean
    val isPsfLoaded: Boolean
    val isHdLoaded: Boolean
    val isTrackerLoaded: Boolean

    init {
        val loaded = mutableListOf<String>()
        for (lib in libraryNames) {
            val ok = try {
                System.loadLibrary(lib)
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (ok) loaded += lib
        }
        loadedLibs = loaded
        isCoreLoaded = loaded.contains("optica_core")
        isDetailLoaded = loaded.contains("optica_detail")
        isBokehLoaded = loaded.contains("optica_bokeh")
        isMfsrLoaded = loaded.contains("optica_mfsr")
        isNightLoaded = loaded.contains("optica_night")
        isFlowLoaded = loaded.contains("optica_flow")
        isIspLoaded = loaded.contains("optica_isp")
        isLut3dLoaded = loaded.contains("optica_lut3d")
        isHdrProLoaded = loaded.contains("optica_hdr")
        isDenoiseLoaded = loaded.contains("optica_denoise")
        isMatteLoaded = loaded.contains("optica_matte")
        isPsfLoaded = loaded.contains("optica_psf")
        isHdLoaded = loaded.contains("optica_hd")
        isTrackerLoaded = loaded.contains("optica_tracker")
    }

    fun getCoreVersion(): Int = if (isCoreLoaded) {
        runCatching { nativeGetCoreVersion() }.getOrDefault(0)
    } else {
        0
    }

    fun convertYuvToRgbaBitmap(
        yBuffer: java.nio.ByteBuffer,
        uBuffer: java.nio.ByteBuffer,
        vBuffer: java.nio.ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uvRowStride: Int,
        uPixelStride: Int,
        vPixelStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        dstBitmap: Bitmap,
    ): Boolean {
        if (!isCoreLoaded) return false
        return runCatching {
            nativeConvertYuvToRgbaBitmap(
                yBuffer,
                uBuffer,
                vBuffer,
                yRowStride,
                yPixelStride,
                uvRowStride,
                uPixelStride,
                vPixelStride,
                srcWidth,
                srcHeight,
                rotationDegrees,
                mirrorHorizontally,
                dstBitmap,
            )
        }.getOrDefault(false)
    }

    fun enhanceDetail(
        bitmap: Bitmap,
        detailStrength: Float = 0.34f,
        caSuppressStrength: Float = 0.50f,
    ): Boolean {
        if (!isDetailLoaded) return false
        return runCatching {
            nativeEnhanceDetailBitmap(bitmap, detailStrength, caSuppressStrength)
        }.getOrDefault(false)
    }

    fun applySingleFrameHdr(bitmap: Bitmap): Boolean {
        if (!isDetailLoaded) return false
        return runCatching { nativeApplySingleFrameHdrBitmap(bitmap) }.getOrDefault(false)
    }

    fun createHdrSession(): Long = if (isDetailLoaded) {
        runCatching { nativeCreateHdrSession() }.getOrDefault(-1L)
    } else {
        -1L
    }

    fun pushHdrFrame(handle: Long, bitmap: Bitmap, evOffset: Float): Boolean {
        if (!isDetailLoaded || handle <= 0L) return false
        return runCatching { nativePushHdrFrame(handle, bitmap, evOffset) }.getOrDefault(false)
    }

    fun executeHdrMerge(handle: Long, outBitmap: Bitmap): Boolean {
        if (!isDetailLoaded || handle <= 0L) return false
        return runCatching { nativeExecuteHdrMerge(handle, outBitmap) }.getOrDefault(false)
    }

    fun releaseHdrSession(handle: Long) {
        if (isDetailLoaded && handle > 0L) {
            runCatching { nativeReleaseHdrSession(handle) }
        }
    }

    fun analyzeAiSceneMetrics(bitmap: Bitmap, outMetrics: FloatArray): Boolean {
        if (!isDetailLoaded || outMetrics.size < 8) return false
        return runCatching { nativeAnalyzeAiSceneMetricsBitmap(bitmap, outMetrics) }.getOrDefault(false)
    }

    fun applyAiSceneGrading(bitmap: Bitmap, sceneOrdinal: Int): Boolean {
        if (!isDetailLoaded) return false
        return runCatching { nativeApplyAiSceneGradingBitmap(bitmap, sceneOrdinal) }.getOrDefault(false)
    }

    fun createBokehSession(): Long = if (isBokehLoaded) {
        runCatching { nativeCreateBokehSession() }.getOrDefault(-1L)
    } else {
        -1L
    }

    fun releaseBokehSession(handle: Long) {
        if (isBokehLoaded && handle > 0L) {
            runCatching { nativeReleaseBokehSession(handle) }
        }
    }

    fun convertYuvToAnalysisBitmap(
        yBuffer: java.nio.ByteBuffer,
        uBuffer: java.nio.ByteBuffer,
        vBuffer: java.nio.ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        dstBitmap: Bitmap,
    ): Boolean {
        if (!isBokehLoaded) return false
        return runCatching {
            nativeConvertYuvToAnalysisBitmap(
                yBuffer,
                uBuffer,
                vBuffer,
                yRowStride,
                uvRowStride,
                uvPixelStride,
                srcWidth,
                srcHeight,
                rotationDegrees,
                mirrorHorizontally,
                dstBitmap,
            )
        }.getOrDefault(false)
    }

    fun computePortraitLiveMask(
        sessionHandle: Long,
        analysisBitmap: Bitmap,
        rawMaskArray: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        outWidth: Int,
        outHeight: Int,
        allowTapObject: Boolean,
        outRgbaMask: ByteArray,
    ): Float {
        if (!isBokehLoaded || sessionHandle <= 0L) return -1f
        return runCatching {
            nativeComputePortraitLiveMask(
                sessionHandle,
                analysisBitmap,
                rawMaskArray,
                maskWidth,
                maskHeight,
                focusNormX,
                focusNormY,
                focusGain,
                outWidth,
                outHeight,
                allowTapObject,
                outRgbaMask,
            )
        }.getOrDefault(-1f)
    }

    fun computeGeodesicStillMask(
        analysisBitmap: Bitmap,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        outWidth: Int,
        outHeight: Int,
        outMask: FloatArray,
    ): Boolean {
        if (!isBokehLoaded) return false
        return runCatching {
            nativeComputeGeodesicStillMask(
                analysisBitmap,
                focusNormX,
                focusNormY,
                focusGain,
                outWidth,
                outHeight,
                outMask,
            )
        }.getOrDefault(false)
    }

    fun renderOpticalPortrait(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        maskArray: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        liveOverlayMode: Boolean,
        focusGain: Float,
    ): Boolean {
        if (!isBokehLoaded) return false
        return runCatching {
            nativeRenderOpticalPortrait(
                srcBitmap,
                dstBitmap,
                maskArray,
                maskWidth,
                maskHeight,
                apertureFStop,
                focusNormX,
                focusNormY,
                liveOverlayMode,
                focusGain,
            )
        }.getOrDefault(false)
    }

    fun renderOpticalPortraitWithDepth(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        maskArray: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        depthCocArray: FloatArray?,
        depthWidth: Int,
        depthHeight: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        liveOverlayMode: Boolean,
        focusGain: Float,
    ): Boolean {
        if (!isBokehLoaded) return false
        return runCatching {
            nativeRenderOpticalPortraitWithDepth(
                srcBitmap,
                dstBitmap,
                maskArray,
                maskWidth,
                maskHeight,
                depthCocArray,
                depthWidth,
                depthHeight,
                apertureFStop,
                focusNormX,
                focusNormY,
                liveOverlayMode,
                focusGain,
            )
        }.getOrDefault(false)
    }

    fun refinePortraitMatte(
        analysisBitmap: Bitmap,
        inMaskArray: FloatArray,
        outMaskArray: FloatArray,
        width: Int,
        height: Int,
    ): Boolean {
        if (!isBokehLoaded || width <= 0 || height <= 0) return false
        val n = width * height
        if (inMaskArray.size < n || outMaskArray.size < n) return false
        return runCatching {
            nativeRefinePortraitMatte(
                analysisBitmap,
                inMaskArray,
                outMaskArray,
                width,
                height,
            )
        }.getOrDefault(false)
    }

    fun createMfsrSession(): Long = if (isMfsrLoaded) {
        runCatching { nativeCreateMfsrSession() }.getOrDefault(-1L)
    } else {
        -1L
    }

    fun pushMfsrFrame(handle: Long, bitmap: Bitmap): Boolean {
        if (!isMfsrLoaded || handle <= 0L) return false
        return runCatching { nativePushMfsrFrame(handle, bitmap) }.getOrDefault(false)
    }

    fun executeMfsr(handle: Long, outBitmap: Bitmap): Boolean {
        if (!isMfsrLoaded || handle <= 0L) return false
        return runCatching { nativeExecuteMfsr(handle, outBitmap) }.getOrDefault(false)
    }

    fun executeMfsrWithProfile(handle: Long, outBitmap: Bitmap, sceneProfile: Int): Boolean {
        if (!isMfsrLoaded || handle <= 0L) return false
        return runCatching { nativeExecuteMfsrWithProfile(handle, outBitmap, sceneProfile) }.getOrDefault(false)
    }

    fun releaseMfsrSession(handle: Long) {
        if (isMfsrLoaded && handle > 0L) {
            runCatching { nativeReleaseMfsrSession(handle) }
        }
    }

    fun createNightSession(): Long = if (isNightLoaded) {
        runCatching { nativeCreateNightSession() }.getOrDefault(-1L)
    } else {
        -1L
    }

    fun pushNightFrame(handle: Long, bitmap: Bitmap): Boolean {
        if (!isNightLoaded || handle <= 0L) return false
        return runCatching { nativePushNightFrame(handle, bitmap) }.getOrDefault(false)
    }

    fun executeNightMerge(handle: Long, outBitmap: Bitmap): Boolean {
        if (!isNightLoaded || handle <= 0L) return false
        return runCatching { nativeExecuteNightMerge(handle, outBitmap) }.getOrDefault(false)
    }

    fun releaseNightSession(handle: Long) {
        if (isNightLoaded && handle > 0L) {
            runCatching { nativeReleaseNightSession(handle) }
        }
    }

    fun estimateZoomHandoverParams(
        prevBitmap: Bitmap,
        nextBitmap: Bitmap,
        outParams: FloatArray,
    ): Boolean {
        if (!isFlowLoaded || outParams.size < 6) return false
        return runCatching {
            nativeEstimateZoomHandoverParams(prevBitmap, nextBitmap, outParams)
        }.getOrDefault(false)
    }

    fun getIspVersion(): Int = if (isIspLoaded) {
        runCatching { nativeGetIspVersion() }.getOrDefault(0)
    } else {
        0
    }

    fun applyIspMastering(
        bitmap: Bitmap,
        shadowLiftParam: Float,
        highlightRecoverParam: Float,
        sharpenParam: Float,
        warmthParam: Float,
        saturationParam: Float,
        isFront: Boolean,
        applyVignette: Boolean,
    ): Boolean {
        if (!isIspLoaded) return false
        return runCatching {
            nativeProcessIspMastering(
                bitmap,
                shadowLiftParam,
                highlightRecoverParam,
                sharpenParam,
                warmthParam,
                saturationParam,
                isFront,
                applyVignette,
            )
        }.getOrDefault(false)
    }

    fun getLut3dVersion(): Int = if (isLut3dLoaded) {
        runCatching { nativeGetLut3dVersion() }.getOrDefault(0)
    } else {
        0
    }

    fun applyPhotoEffectLut3d(bitmap: Bitmap, effectOrdinal: Int): Boolean {
        if (!isLut3dLoaded || effectOrdinal <= 0) return false
        return runCatching {
            nativeApplyPhotoEffectLut3d(bitmap, effectOrdinal)
        }.getOrDefault(false)
    }

    fun createHdrProSession(): Long = if (isHdrProLoaded) {
        runCatching { nativeCreateHdrProSession() }.getOrDefault(-1L)
    } else {
        -1L
    }

    fun pushHdrProFrame(handle: Long, bitmap: Bitmap, evOffset: Float): Boolean {
        if (!isHdrProLoaded || handle <= 0L) return false
        return runCatching { nativePushHdrProFrame(handle, bitmap, evOffset) }.getOrDefault(false)
    }

    fun executeHdrProMerge(handle: Long, outBitmap: Bitmap): Boolean =
        executeHdrProMerge(handle, outBitmap, modeTier = 1)

    fun executeHdrProMerge(handle: Long, outBitmap: Bitmap, modeTier: Int): Boolean {
        if (!isHdrProLoaded || handle <= 0L) return false
        return runCatching {
            nativeExecuteHdrProMergeWithMode(handle, outBitmap, modeTier.coerceIn(0, 2))
        }.getOrDefault(false)
    }

    fun releaseHdrProSession(handle: Long) {
        if (isHdrProLoaded && handle > 0L) {
            runCatching { nativeReleaseHdrProSession(handle) }
        }
    }

    fun getDenoiseVersion(): Int = if (isDenoiseLoaded) {
        runCatching { nativeGetDenoiseVersion() }.getOrDefault(0)
    } else {
        0
    }

    fun applyChromaLumaDenoise(
        bitmap: Bitmap,
        chromaStrength: Float = 0.56f,
        lumaStrength: Float = 0.14f,
    ): Boolean {
        if (!isDenoiseLoaded) return false
        return runCatching {
            nativeApplyChromaLumaDenoise(bitmap, chromaStrength, lumaStrength)
        }.getOrDefault(false)
    }

    private external fun nativeGetCoreVersion(): Int

    private external fun nativeConvertYuvToRgbaBitmap(
        yBuf: java.nio.ByteBuffer,
        uBuf: java.nio.ByteBuffer,
        vBuf: java.nio.ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uvRowStride: Int,
        uPixelStride: Int,
        vPixelStride: Int,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        dstBitmap: Bitmap,
    ): Boolean

    private external fun nativeEnhanceDetailBitmap(
        bitmap: Bitmap,
        detailStrength: Float,
        caSuppressStrength: Float,
    ): Boolean

    private external fun nativeApplySingleFrameHdrBitmap(bitmap: Bitmap): Boolean
    private external fun nativeCreateHdrSession(): Long
    private external fun nativePushHdrFrame(handle: Long, bitmap: Bitmap, evOffset: Float): Boolean
    private external fun nativeExecuteHdrMerge(handle: Long, outBitmap: Bitmap): Boolean
    private external fun nativeReleaseHdrSession(handle: Long)
    private external fun nativeAnalyzeAiSceneMetricsBitmap(bitmap: Bitmap, outMetrics: FloatArray): Boolean
    private external fun nativeApplyAiSceneGradingBitmap(bitmap: Bitmap, sceneOrdinal: Int): Boolean

    private external fun nativeCreateBokehSession(): Long
    private external fun nativeReleaseBokehSession(handle: Long)
    private external fun nativeConvertYuvToAnalysisBitmap(
        yBuf: java.nio.ByteBuffer,
        uBuf: java.nio.ByteBuffer,
        vBuf: java.nio.ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        mirrorHorizontally: Boolean,
        dstBitmap: Bitmap,
    ): Boolean

    private external fun nativeComputePortraitLiveMask(
        sessionHandle: Long,
        analysisBitmap: Bitmap,
        rawMaskArray: FloatArray,
        maskW: Int,
        maskH: Int,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        outW: Int,
        outH: Int,
        allowTapObject: Boolean,
        outRgbaMask: ByteArray,
    ): Float

    private external fun nativeComputeGeodesicStillMask(
        analysisBitmap: Bitmap,
        focusNormX: Float,
        focusNormY: Float,
        focusGain: Float,
        outW: Int,
        outH: Int,
        outMask: FloatArray,
    ): Boolean

    private external fun nativeRenderOpticalPortrait(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        maskArray: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        liveOverlayMode: Boolean,
        focusGain: Float,
    ): Boolean

    private external fun nativeRenderOpticalPortraitWithDepth(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        maskArray: FloatArray,
        maskW: Int,
        maskH: Int,
        depthCocArray: FloatArray?,
        depthW: Int,
        depthH: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        liveOverlayMode: Boolean,
        focusGain: Float,
    ): Boolean

    private external fun nativeRefinePortraitMatte(
        analysisBitmap: Bitmap,
        inMaskArray: FloatArray,
        outMaskArray: FloatArray,
        maskW: Int,
        maskH: Int,
    ): Boolean

    private external fun nativeCreateMfsrSession(): Long
    private external fun nativePushMfsrFrame(handle: Long, bitmap: Bitmap): Boolean
    private external fun nativeExecuteMfsr(handle: Long, outBitmap: Bitmap): Boolean
    private external fun nativeExecuteMfsrWithProfile(handle: Long, outBitmap: Bitmap, sceneProfile: Int): Boolean
    private external fun nativeReleaseMfsrSession(handle: Long)

    private external fun nativeCreateNightSession(): Long
    private external fun nativePushNightFrame(handle: Long, bitmap: Bitmap): Boolean
    private external fun nativeExecuteNightMerge(handle: Long, outBitmap: Bitmap): Boolean
    private external fun nativeReleaseNightSession(handle: Long)

    private external fun nativeEstimateZoomHandoverParams(
        prevBitmap: Bitmap,
        nextBitmap: Bitmap,
        outParams: FloatArray,
    ): Boolean

    private external fun nativeGetIspVersion(): Int
    private external fun nativeProcessIspMastering(
        bitmap: Bitmap,
        shadowLiftParam: Float,
        highlightRecoverParam: Float,
        sharpenParam: Float,
        warmthParam: Float,
        saturationParam: Float,
        isFront: Boolean,
        applyVignette: Boolean,
    ): Boolean

    private external fun nativeGetLut3dVersion(): Int
    private external fun nativeApplyPhotoEffectLut3d(bitmap: Bitmap, effectOrdinal: Int): Boolean

    private external fun nativeCreateHdrProSession(): Long
    private external fun nativePushHdrProFrame(handle: Long, bitmap: Bitmap, evOffset: Float): Boolean
    private external fun nativeExecuteHdrProMerge(handle: Long, outBitmap: Bitmap): Boolean
    private external fun nativeExecuteHdrProMergeWithMode(handle: Long, outBitmap: Bitmap, modeTier: Int): Boolean
    private external fun nativeReleaseHdrProSession(handle: Long)

    fun getMatteVersion(): Int = if (isMatteLoaded) {
        runCatching { nativeGetMatteVersion() }.getOrDefault(0)
    } else 0

    fun refineHairAndDecontaminate(
        srcBitmap: Bitmap,
        alphaBytes: ByteArray,
        maskWidth: Int,
        maskHeight: Int,
        decontaminateStrength: Float = 0.62f,
    ): Boolean {
        if (!isMatteLoaded || srcBitmap.isRecycled || maskWidth < 8 || maskHeight < 8) return false
        return runCatching {
            nativeRefineHairAndDecontaminateBitmap(
                srcBitmap,
                alphaBytes,
                maskWidth,
                maskHeight,
                decontaminateStrength,
            )
        }.getOrDefault(false)
    }

    fun getPsfVersion(): Int = if (isPsfLoaded) {
        runCatching { nativeGetPsfVersion() }.getOrDefault(0)
    } else 0

    fun renderAperturePsfBokeh(
        bitmap: Bitmap,
        alphaBytes: ByteArray,
        cocBytes: ByteArray,
        maskWidth: Int,
        maskHeight: Int,
        maxBlurRadiusPx: Float,
        apertureFStop: Float,
        highlightBoost: Float = 0.42f,
    ): Boolean {
        if (!isPsfLoaded || bitmap.isRecycled || maskWidth < 8 || maskHeight < 8) return false
        return runCatching {
            nativeRenderAperturePsfBokeh(
                bitmap,
                alphaBytes,
                cocBytes,
                maskWidth,
                maskHeight,
                maxBlurRadiusPx,
                apertureFStop,
                highlightBoost,
            )
        }.getOrDefault(false)
    }

    fun getHdVersion(): Int = if (isHdLoaded) {
        runCatching { nativeGetHdVersion() }.getOrDefault(0)
    } else 0

    fun applyHdMastering(
        bitmap: Bitmap,
        alphaBytes: ByteArray?,
        maskWidth: Int,
        maskHeight: Int,
        protectBokehBackground: Boolean,
        isPortrait: Boolean,
        zoomRatio: Float,
        strength: Float = 1.0f,
    ): Boolean {
        if (!isHdLoaded || bitmap.isRecycled) return false
        return runCatching {
            nativeApplyHdMasteringBitmap(
                bitmap,
                alphaBytes,
                maskWidth,
                maskHeight,
                protectBokehBackground,
                isPortrait,
                zoomRatio,
                strength,
            )
        }.getOrDefault(false)
    }

    fun getTrackerVersion(): Int = if (isTrackerLoaded) {
        runCatching { nativeGetTrackerVersion() }.getOrDefault(0)
    } else 0

    fun estimateRigidMaskShift(
        prevLuma: ByteArray,
        curLuma: ByteArray,
        width: Int,
        height: Int,
        maxShiftPx: Int,
        outDxDyConf: FloatArray,
    ): Boolean {
        if (!isTrackerLoaded || outDxDyConf.size < 3) return false
        return runCatching {
            nativeEstimateRigidMaskShift(prevLuma, curLuma, width, height, maxShiftPx, outDxDyConf)
        }.getOrDefault(false)
    }

    private external fun nativeGetDenoiseVersion(): Int
    private external fun nativeApplyChromaLumaDenoise(
        bitmap: Bitmap,
        chromaStrength: Float,
        lumaStrength: Float,
    ): Boolean

    private external fun nativeGetMatteVersion(): Int
    private external fun nativeRefineHairAndDecontaminateBitmap(
        srcBitmap: Bitmap,
        alphaBytes: ByteArray,
        maskW: Int,
        maskH: Int,
        decontaminateStrength: Float,
    ): Boolean

    private external fun nativeGetPsfVersion(): Int
    private external fun nativeRenderAperturePsfBokeh(
        bitmap: Bitmap,
        alphaBytes: ByteArray,
        cocBytes: ByteArray,
        maskW: Int,
        maskH: Int,
        maxBlurRadiusPx: Float,
        apertureFStop: Float,
        highlightBoost: Float,
    ): Boolean

    private external fun nativeGetHdVersion(): Int
    private external fun nativeApplyHdMasteringBitmap(
        bitmap: Bitmap,
        alphaBytesOrNull: ByteArray?,
        maskW: Int,
        maskH: Int,
        protectBokehBackground: Boolean,
        isPortrait: Boolean,
        zoomRatio: Float,
        strength: Float,
    ): Boolean

    private external fun nativeGetTrackerVersion(): Int
    private external fun nativeEstimateRigidMaskShift(
        prevLuma: ByteArray,
        curLuma: ByteArray,
        width: Int,
        height: Int,
        maxShiftPx: Int,
        outDxDyConf: FloatArray,
    ): Boolean
}

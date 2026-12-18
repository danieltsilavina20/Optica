package com.example.ui.components

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.example.camera.LivePortraitMaskFrame
import com.example.camera.PortraitOpticalLens
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow

/**
 * 60 fps OpenGL ES 3.0 (with ES 2.0 fallback) Dual-Kawase 2-pass Live Optical Portrait renderer.
 *
 * Designed specifically for thermal efficiency on Snapdragon 730G / Adreno 618 while removing
 * contour halos, tremor, and circle artifacts:
 * - Asynchronous 320x240 MediaPipe mask (<= 15 fps) uploaded to maskTexId.
 * - Pass 0 (baseFbo, 1/2 res): Live 60 fps T_n camera frame upright + CenterCropped.
 * - Pass 1 (maskSnapFbo, 1/2 res): Live joint-bilateral contour snap locks low-res mask
 *   directly onto live T_n subject edges with zero lag/tremor.
 * - Pass 2 (bgCleanFbo, 1/2 res): Pure-background isolation (fg < 0.34, 8-dir gather) removes
 *   100% of foreground skin/hair colors before blurring -> zero contour halo.
 * - Pass 3a (kawaseDownFbo, 1/4 res): Dual-Kawase Downsample Pass 1 (5-tap premultiplied).
 * - Pass 3b (kawaseUpFbo, 1/2 res): Dual-Kawase Upsample Pass 2 (9-tap tent filter + soft highlight bloom).
 * - Pass 4 (screen): Linear-light CoC composite over crisp full-res cameraTex driven by f/1.4 .. f/8.0.
 */
class PortraitPreviewGLRenderer(
    private val mainHandler: Handler,
    private val onCameraSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
    private val onFirstFrameRendered: (() -> Unit)? = null,
) {
    private data class FboTarget(
        val fboId: Int,
        val texId: Int,
        val width: Int,
        val height: Int,
    )

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var isEs3Context: Boolean = false

    private var cameraTexId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var maskTexId: Int = 0

    private var baseFbo: FboTarget? = null
    private var maskSnapFbo: FboTarget? = null
    private var bgCleanFbo: FboTarget? = null
    private var kawaseDown1Fbo: FboTarget? = null
    private var kawaseDown2Fbo: FboTarget? = null
    private var kawaseUp1Fbo: FboTarget? = null
    private var kawaseUp2Fbo: FboTarget? = null

    private var baseProgram: Int = 0
    private var maskSnapProgram: Int = 0
    private var bgIsolateProgram: Int = 0
    private var kawaseDownProgram: Int = 0
    private var kawaseUpProgram: Int = 0
    private var compositeProgram: Int = 0

    // Base pass locations
    private var basePosLoc: Int = -1
    private var baseTexLoc: Int = -1
    private var baseCameraTexLoc: Int = -1
    private var baseTexMatrixLoc: Int = -1
    private var baseCropScaleOffsetLoc: Int = -1
    private var baseRotModeLoc: Int = -1

    // Mask snap pass locations
    private var snapPosLoc: Int = -1
    private var snapTexLoc: Int = -1
    private var snapBaseTexLoc: Int = -1
    private var snapMaskTexLoc: Int = -1
    private var snapCropScaleOffsetLoc: Int = -1
    private var snapTexelStepLoc: Int = -1
    private var snapPresenceAlphaLoc: Int = -1

    // Background isolate pass locations
    private var bgIsoPosLoc: Int = -1
    private var bgIsoTexLoc: Int = -1
    private var bgIsoBaseTexLoc: Int = -1
    private var bgIsoMaskSnapTexLoc: Int = -1
    private var bgIsoTexelStepLoc: Int = -1
    private var bgIsoPresenceAlphaLoc: Int = -1

    // Kawase Downsample pass locations
    private var downPosLoc: Int = -1
    private var downTexLoc: Int = -1
    private var downUTexLoc: Int = -1
    private var downUHalfPixelLoc: Int = -1
    private var downUOffsetLoc: Int = -1

    // Kawase Upsample pass locations
    private var upPosLoc: Int = -1
    private var upTexLoc: Int = -1
    private var upUTexLoc: Int = -1
    private var upUBgFallbackTexLoc: Int = -1
    private var upUHalfPixelLoc: Int = -1
    private var upUOffsetLoc: Int = -1
    private var upUBloomGainLoc: Int = -1

    // Final composite pass locations
    private var compPosLoc: Int = -1
    private var compTexLoc: Int = -1
    private var compCameraTexLoc: Int = -1
    private var compNearBlurTexLoc: Int = -1
    private var compFarBlurTexLoc: Int = -1
    private var compMaskSnapTexLoc: Int = -1
    private var compTexMatrixLoc: Int = -1
    private var compCropScaleOffsetLoc: Int = -1
    private var compRotModeLoc: Int = -1
    private var compLiveStrengthLoc: Int = -1
    private var compPresenceAlphaLoc: Int = -1
    private var compFocusGlLoc: Int = -1
    private var compViewAspectLoc: Int = -1
    private var compBgFloorLoc: Int = -1
    private var compEdgeSoftLoLoc: Int = -1
    private var compEdgeSoftHiLoc: Int = -1
    private var compVignetteAmtLoc: Int = -1

    private var passthroughProgram: Int = 0
    private var passPosLoc: Int = -1
    private var passTexLoc: Int = -1
    private var passCameraTexLoc: Int = -1
    private var passTexMatrixLoc: Int = -1
    private var passCropScaleOffsetLoc: Int = -1
    private var passRotModeLoc: Int = -1
    private var bokehProgramsReady: Boolean = false

    private lateinit var quadBuffer: FloatBuffer

    @Volatile
    private var viewWidth: Int = 0
    @Volatile
    private var viewHeight: Int = 0
    @Volatile
    private var previewSize: CameraSize? = null
    @Volatile
    private var displayRotation: Int = Surface.ROTATION_0
    @Volatile
    private var targetApertureFStop: Float = 2.8f
    @Volatile
    private var lensProfile: PortraitOpticalLens = PortraitOpticalLens.MAIN_27MM

    @Volatile
    private var pendingMaskFrame: LivePortraitMaskFrame? = null
    private var maskBufferDirect: ByteBuffer? = null
    private var uploadedMaskW: Int = 0
    private var uploadedMaskH: Int = 0
    private var hasValidMask: Boolean = false

    @Volatile
    private var targetPresence: Float = 0f
    private var animPresence: Float = 0f
    @Volatile
    private var targetFocusGain: Float = 0.65f
    private var animFocusGain: Float = 0.65f
    @Volatile
    private var targetFocusDistanceNorm: Float = 0.5f
    private var animFocusDistanceNorm: Float = 0.5f
    private var animApertureFStop: Float = 2.8f
    @Volatile
    private var targetFocusNormX: Float = 0.5f
    @Volatile
    private var targetFocusNormY: Float = 0.45f
    private var animFocusNormX: Float = 0.5f
    private var animFocusNormY: Float = 0.45f

    private val stMatrix = FloatArray(16)

    @Volatile
    private var frameAvailable: Boolean = false
    private var hasFirstCameraFrame: Boolean = false
    private var notifiedFirstFrame: Boolean = false

    @Volatile
    private var released: Boolean = false

    fun start(
        windowSurface: SurfaceTexture,
        width: Int,
        height: Int,
        initialPreviewSize: CameraSize?,
        initialDisplayRotation: Int,
        initialApertureFStop: Float,
    ) {
        released = false
        notifiedFirstFrame = false
        hasFirstCameraFrame = false
        frameAvailable = false
        hasValidMask = false
        uploadedMaskW = 0
        uploadedMaskH = 0
        targetPresence = 0f
        animPresence = 0f
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        previewSize = initialPreviewSize ?: previewSize
        displayRotation = initialDisplayRotation
        targetApertureFStop = initialApertureFStop.coerceIn(1.4f, 8.0f)
        animApertureFStop = targetApertureFStop

        val thread = HandlerThread("OpticaPortraitGL").also { it.start() }
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler

        handler.post {
            if (released) return@post
            val initOk = runCatching {
                if (!initEgl(windowSurface)) return@runCatching false
                initGlResources()
                cameraSurfaceTexture != null
            }.getOrDefault(false)
            if (!initOk || released) {
                runCatching {
                    releaseGlResources()
                    releaseEgl()
                }
                return@post
            }
            val camSt = cameraSurfaceTexture ?: return@post
            val w = viewWidth
            val h = viewHeight
            mainHandler.post {
                if (!released) {
                    onCameraSurfaceReady(camSt, w, h)
                }
            }
        }
    }

    fun updateViewSize(width: Int, height: Int) {
        val nw = width.coerceAtLeast(1)
        val nh = height.coerceAtLeast(1)
        viewWidth = nw
        viewHeight = nh
        renderHandler?.post {
            if (released) return@post
            runCatching {
                ensureKawaseFbos(viewWidth, viewHeight)
                if (hasFirstCameraFrame) drawFrame()
            }
        }
    }

    fun updateCameraConfig(
        previewSize: CameraSize?,
        displayRotation: Int,
        apertureFStop: Float,
    ) {
        if (this.previewSize != previewSize) {
            notifiedFirstFrame = false
        }
        this.previewSize = previewSize
        this.displayRotation = displayRotation
        this.targetApertureFStop = apertureFStop.coerceIn(1.4f, 8.0f)
        renderHandler?.post {
            if (released) return@post
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateLensProfile(cameraId: String?, facing: CameraFacingKind) {
        val nextProfile = PortraitOpticalLens.fromLensId(
            lensId = cameraId,
            isFront = facing == CameraFacingKind.FRONT,
        )
        lensProfile = nextProfile
        renderHandler?.post {
            if (released) return@post
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun notifyNewCameraSession() {
        pendingMaskFrame = null
        hasValidMask = false
        targetPresence = 0f
        renderHandler?.post {
            if (released) return@post
            hasFirstCameraFrame = false
            notifiedFirstFrame = false
            frameAvailable = false
            hasValidMask = false
            targetPresence = 0f
            animPresence = 0f
        }
    }

    fun updateFocusPoint(normX: Float, normY: Float, afFocused: Boolean? = null) {
        targetFocusNormX = normX.coerceIn(0.08f, 0.92f)
        targetFocusNormY = normY.coerceIn(0.08f, 0.92f)
        if (afFocused != null) {
            targetFocusGain = if (afFocused) 1.0f else 0.56f
        }
        renderHandler?.post {
            if (released) return@post
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateFocusTelemetry(afFocused: Boolean, focusDistanceNorm: Float) {
        targetFocusGain = if (afFocused) 1.0f else 0.56f
        targetFocusDistanceNorm = focusDistanceNorm.coerceIn(0f, 1f)
        renderHandler?.post {
            if (released) return@post
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateLiveMask(frame: LivePortraitMaskFrame?) {
        if (frame == null) {
            pendingMaskFrame = null
            targetPresence = 0f
            renderHandler?.post {
                if (!released && hasFirstCameraFrame) drawFrame()
            }
            return
        }
        pendingMaskFrame = frame
        renderHandler?.post {
            if (!released && hasFirstCameraFrame) {
                drawFrame()
            }
        }
    }

    fun release() {
        released = true
        val thread = renderThread
        val handler = renderHandler
        renderThread = null
        renderHandler = null
        if (handler != null && thread != null) {
            if (Thread.currentThread() == thread) {
                runCatching {
                    releaseGlResources()
                    releaseEgl()
                }
                thread.quitSafely()
            } else {
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    try {
                        runCatching {
                            releaseGlResources()
                            releaseEgl()
                        }
                    } finally {
                        latch.countDown()
                        thread.quitSafely()
                    }
                }
                if (posted) {
                    runCatching { latch.await(180L, TimeUnit.MILLISECONDS) }
                } else {
                    thread.quitSafely()
                }
            }
        } else {
            thread?.quitSafely()
        }
    }

    private fun initEgl(windowSurface: SurfaceTexture): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY
            return false
        }

        // Try OpenGL ES 3.0 first; cleanly fall back to ES 2.0 on legacy drivers
        val es3Config = chooseConfig(renderableType = EGL14.EGL_OPENGL_ES2_BIT or EGL_OPENGL_ES3_BIT_KHR)
        var chosenConfig = es3Config
        if (es3Config != null) {
            val es3Ctx = EGL14.eglCreateContext(
                eglDisplay,
                es3Config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
            if (es3Ctx != null && es3Ctx != EGL14.EGL_NO_CONTEXT) {
                eglContext = es3Ctx
                isEs3Context = true
            }
        }

        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            val es2Config = chooseConfig(renderableType = EGL14.EGL_OPENGL_ES2_BIT) ?: return false
            chosenConfig = es2Config
            val es2Ctx = EGL14.eglCreateContext(
                eglDisplay,
                es2Config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
            if (es2Ctx == null || es2Ctx == EGL14.EGL_NO_CONTEXT) return false
            eglContext = es2Ctx
            isEs3Context = false
        }

        val surfConfig = chosenConfig ?: return false
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val createdSurface = EGL14.eglCreateWindowSurface(eglDisplay, surfConfig, windowSurface, surfAttribs, 0)
        if (createdSurface == null || createdSurface == EGL14.EGL_NO_SURFACE) return false
        eglSurface = createdSurface
        return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun chooseConfig(renderableType: Int): EGLConfig? {
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, renderableType,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val ok = EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        return if (ok && numConfigs[0] > 0) configs[0] else null
    }

    private fun initGlResources() {
        val quadCoords = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )
        quadBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quadCoords)
        quadBuffer.position(0)

        val texIds = IntArray(2)
        GLES20.glGenTextures(2, texIds, 0)
        cameraTexId = texIds[0]
        maskTexId = texIds[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val dummy = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).apply {
            put(0)
            put(255.toByte())
            put(0)
            put(255.toByte())
            position(0)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, dummy)

        cameraSurfaceTexture = SurfaceTexture(cameraTexId).apply {
            setOnFrameAvailableListener({
                frameAvailable = true
                renderHandler?.post { drawFrame() }
            }, renderHandler)
        }

        passthroughProgram = tryBuildProgram(BASE_VS_ES2, BASE_FS_ES2)
        passPosLoc = if (passthroughProgram != 0) GLES20.glGetAttribLocation(passthroughProgram, "aPos") else -1
        passTexLoc = if (passthroughProgram != 0) GLES20.glGetAttribLocation(passthroughProgram, "aTex") else -1
        passCameraTexLoc = if (passthroughProgram != 0) GLES20.glGetUniformLocation(passthroughProgram, "uCameraTex") else -1
        passTexMatrixLoc = if (passthroughProgram != 0) GLES20.glGetUniformLocation(passthroughProgram, "uTexMatrix") else -1
        passCropScaleOffsetLoc = if (passthroughProgram != 0) GLES20.glGetUniformLocation(passthroughProgram, "uCropScaleOffset") else -1
        passRotModeLoc = if (passthroughProgram != 0) GLES20.glGetUniformLocation(passthroughProgram, "uRotMode") else -1

        baseProgram = buildProgramWithEsFallback(BASE_VS_ES3, BASE_FS_ES3, BASE_VS_ES2, BASE_FS_ES2)
        basePosLoc = if (baseProgram != 0) GLES20.glGetAttribLocation(baseProgram, "aPos") else -1
        baseTexLoc = if (baseProgram != 0) GLES20.glGetAttribLocation(baseProgram, "aTex") else -1
        baseCameraTexLoc = if (baseProgram != 0) GLES20.glGetUniformLocation(baseProgram, "uCameraTex") else -1
        baseTexMatrixLoc = if (baseProgram != 0) GLES20.glGetUniformLocation(baseProgram, "uTexMatrix") else -1
        baseCropScaleOffsetLoc = if (baseProgram != 0) GLES20.glGetUniformLocation(baseProgram, "uCropScaleOffset") else -1
        baseRotModeLoc = if (baseProgram != 0) GLES20.glGetUniformLocation(baseProgram, "uRotMode") else -1

        maskSnapProgram = buildProgramWithEsFallback(QUAD_VS_ES3, MASK_SNAP_FS_ES3, QUAD_VS_ES2, MASK_SNAP_FS_ES2)
        snapPosLoc = if (maskSnapProgram != 0) GLES20.glGetAttribLocation(maskSnapProgram, "aPos") else -1
        snapTexLoc = if (maskSnapProgram != 0) GLES20.glGetAttribLocation(maskSnapProgram, "aTex") else -1
        snapBaseTexLoc = if (maskSnapProgram != 0) GLES20.glGetUniformLocation(maskSnapProgram, "uBaseTex") else -1
        snapMaskTexLoc = if (maskSnapProgram != 0) GLES20.glGetUniformLocation(maskSnapProgram, "uMaskTex") else -1
        snapCropScaleOffsetLoc = if (maskSnapProgram != 0) GLES20.glGetUniformLocation(maskSnapProgram, "uCropScaleOffset") else -1
        snapTexelStepLoc = if (maskSnapProgram != 0) GLES20.glGetUniformLocation(maskSnapProgram, "uTexelStep") else -1
        snapPresenceAlphaLoc = if (maskSnapProgram != 0) GLES20.glGetUniformLocation(maskSnapProgram, "uPresenceAlpha") else -1

        bgIsolateProgram = buildProgramWithEsFallback(QUAD_VS_ES3, BG_ISOLATE_FS_ES3, QUAD_VS_ES2, BG_ISOLATE_FS_ES2)
        bgIsoPosLoc = if (bgIsolateProgram != 0) GLES20.glGetAttribLocation(bgIsolateProgram, "aPos") else -1
        bgIsoTexLoc = if (bgIsolateProgram != 0) GLES20.glGetAttribLocation(bgIsolateProgram, "aTex") else -1
        bgIsoBaseTexLoc = if (bgIsolateProgram != 0) GLES20.glGetUniformLocation(bgIsolateProgram, "uBaseTex") else -1
        bgIsoMaskSnapTexLoc = if (bgIsolateProgram != 0) GLES20.glGetUniformLocation(bgIsolateProgram, "uMaskSnapTex") else -1
        bgIsoTexelStepLoc = if (bgIsolateProgram != 0) GLES20.glGetUniformLocation(bgIsolateProgram, "uTexelStep") else -1
        bgIsoPresenceAlphaLoc = if (bgIsolateProgram != 0) GLES20.glGetUniformLocation(bgIsolateProgram, "uPresenceAlpha") else -1

        kawaseDownProgram = buildProgramWithEsFallback(QUAD_VS_ES3, KAWASE_DOWN_FS_ES3, QUAD_VS_ES2, KAWASE_DOWN_FS_ES2)
        downPosLoc = if (kawaseDownProgram != 0) GLES20.glGetAttribLocation(kawaseDownProgram, "aPos") else -1
        downTexLoc = if (kawaseDownProgram != 0) GLES20.glGetAttribLocation(kawaseDownProgram, "aTex") else -1
        downUTexLoc = if (kawaseDownProgram != 0) GLES20.glGetUniformLocation(kawaseDownProgram, "uTex") else -1
        downUHalfPixelLoc = if (kawaseDownProgram != 0) GLES20.glGetUniformLocation(kawaseDownProgram, "uHalfPixel") else -1
        downUOffsetLoc = if (kawaseDownProgram != 0) GLES20.glGetUniformLocation(kawaseDownProgram, "uOffset") else -1

        kawaseUpProgram = buildProgramWithEsFallback(QUAD_VS_ES3, KAWASE_UP_FS_ES3, QUAD_VS_ES2, KAWASE_UP_FS_ES2)
        upPosLoc = if (kawaseUpProgram != 0) GLES20.glGetAttribLocation(kawaseUpProgram, "aPos") else -1
        upTexLoc = if (kawaseUpProgram != 0) GLES20.glGetAttribLocation(kawaseUpProgram, "aTex") else -1
        upUTexLoc = if (kawaseUpProgram != 0) GLES20.glGetUniformLocation(kawaseUpProgram, "uTex") else -1
        upUBgFallbackTexLoc = if (kawaseUpProgram != 0) GLES20.glGetUniformLocation(kawaseUpProgram, "uBgFallbackTex") else -1
        upUHalfPixelLoc = if (kawaseUpProgram != 0) GLES20.glGetUniformLocation(kawaseUpProgram, "uHalfPixel") else -1
        upUOffsetLoc = if (kawaseUpProgram != 0) GLES20.glGetUniformLocation(kawaseUpProgram, "uOffset") else -1
        upUBloomGainLoc = if (kawaseUpProgram != 0) GLES20.glGetUniformLocation(kawaseUpProgram, "uBloomGain") else -1

        compositeProgram = buildProgramWithEsFallback(COMPOSITE_VS_ES3, COMPOSITE_FS_ES3, COMPOSITE_VS_ES2, COMPOSITE_FS_ES2)
        compPosLoc = if (compositeProgram != 0) GLES20.glGetAttribLocation(compositeProgram, "aPos") else -1
        compTexLoc = if (compositeProgram != 0) GLES20.glGetAttribLocation(compositeProgram, "aTex") else -1
        compCameraTexLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uCameraTex") else -1
        compNearBlurTexLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uNearBlurTex") else -1
        compFarBlurTexLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uFarBlurTex") else -1
        compMaskSnapTexLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uMaskSnapTex") else -1
        compTexMatrixLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uTexMatrix") else -1
        compCropScaleOffsetLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uCropScaleOffset") else -1
        compRotModeLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uRotMode") else -1
        compLiveStrengthLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uLiveStrength") else -1
        compPresenceAlphaLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uPresenceAlpha") else -1
        compFocusGlLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uFocusGl") else -1
        compViewAspectLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uViewAspect") else -1
        compBgFloorLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uBgFloor") else -1
        compEdgeSoftLoLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uEdgeSoftLo") else -1
        compEdgeSoftHiLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uEdgeSoftHi") else -1
        compVignetteAmtLoc = if (compositeProgram != 0) GLES20.glGetUniformLocation(compositeProgram, "uVignetteAmt") else -1

        bokehProgramsReady = baseProgram != 0 && basePosLoc >= 0 && baseTexLoc >= 0 &&
            maskSnapProgram != 0 && snapPosLoc >= 0 && snapTexLoc >= 0 &&
            bgIsolateProgram != 0 && bgIsoPosLoc >= 0 && bgIsoTexLoc >= 0 &&
            kawaseDownProgram != 0 && downPosLoc >= 0 && downTexLoc >= 0 &&
            kawaseUpProgram != 0 && upPosLoc >= 0 && upTexLoc >= 0 &&
            compositeProgram != 0 && compPosLoc >= 0 && compTexLoc >= 0

        if (bokehProgramsReady) {
            ensureKawaseFbos(viewWidth, viewHeight)
        }
    }

    private fun ensureKawaseFbos(vw: Int, vh: Int) {
        if (!bokehProgramsReady) return
        val baseScale = minOf(0.5f, 640f / maxOf(vw, vh).coerceAtLeast(1).toFloat())
        val bw = (vw * baseScale).toInt().coerceAtLeast(160)
        val bh = (vh * baseScale).toInt().coerceAtLeast(160)
        val currentBase = baseFbo
        if (currentBase != null && currentBase.width == bw && currentBase.height == bh) return

        deleteAllFbos()

        val kw1 = (bw / 2).coerceAtLeast(80)
        val kh1 = (bh / 2).coerceAtLeast(80)
        val kw2 = (kw1 / 2).coerceAtLeast(40)
        val kh2 = (kh1 / 2).coerceAtLeast(40)

        baseFbo = createFbo(bw, bh)
        maskSnapFbo = createFbo(bw, bh)
        bgCleanFbo = createFbo(bw, bh)
        kawaseDown1Fbo = createFbo(kw1, kh1)
        kawaseDown2Fbo = createFbo(kw2, kh2)
        kawaseUp1Fbo = createFbo(kw1, kh1)
        kawaseUp2Fbo = createFbo(bw, bh)
    }

    private fun createFbo(w: Int, h: Int): FboTarget? {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glGenTextures(1, texs, 0)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texs[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texs[0], 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glDeleteFramebuffers(1, fbos, 0)
            GLES20.glDeleteTextures(1, texs, 0)
            return null
        }
        return FboTarget(fbos[0], texs[0], w, h)
    }

    private fun deleteFbo(target: FboTarget?) {
        if (target == null) return
        GLES20.glDeleteFramebuffers(1, intArrayOf(target.fboId), 0)
        GLES20.glDeleteTextures(1, intArrayOf(target.texId), 0)
    }

    private fun deleteAllFbos() {
        deleteFbo(baseFbo)
        deleteFbo(maskSnapFbo)
        deleteFbo(bgCleanFbo)
        deleteFbo(kawaseDown1Fbo)
        deleteFbo(kawaseDown2Fbo)
        deleteFbo(kawaseUp1Fbo)
        deleteFbo(kawaseUp2Fbo)
        baseFbo = null
        maskSnapFbo = null
        bgCleanFbo = null
        kawaseDown1Fbo = null
        kawaseDown2Fbo = null
        kawaseUp1Fbo = null
        kawaseUp2Fbo = null
    }

    private fun uploadPendingMaskIfNeeded() {
        val frame = pendingMaskFrame ?: return
        pendingMaskFrame = null
        targetPresence = frame.presenceAlpha.coerceIn(0f, 1f)
        targetFocusGain = if (frame.afFocused) 1.0f else 0.56f
        targetFocusDistanceNorm = frame.focusDistanceNorm.coerceIn(0f, 1f)
        targetFocusNormX = frame.focusNormX.coerceIn(0.08f, 0.92f)
        targetFocusNormY = frame.focusNormY.coerceIn(0.08f, 0.92f)

        if (targetPresence <= 0.005f ||
            frame.width <= 0 ||
            frame.height <= 0 ||
            frame.rgbaBytes.size < frame.width * frame.height * 4
        ) {
            return
        }

        val requiredCap = frame.width * frame.height * 4
        var direct = maskBufferDirect
        if (direct == null || direct.capacity() < requiredCap) {
            direct = ByteBuffer.allocateDirect(requiredCap).order(ByteOrder.nativeOrder())
            maskBufferDirect = direct
        }
        direct.clear()
        direct.put(frame.rgbaBytes, 0, requiredCap)
        direct.position(0)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        if (uploadedMaskW != frame.width || uploadedMaskH != frame.height || !hasValidMask) {
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                frame.width,
                frame.height,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                direct,
            )
            uploadedMaskW = frame.width
            uploadedMaskH = frame.height
            hasValidMask = true
        } else {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                frame.width,
                frame.height,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                direct,
            )
        }
    }

    private fun drawFrame() {
        if (released || eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
        val camSt = cameraSurfaceTexture ?: return

        runCatching {
            if (frameAvailable) {
                frameAvailable = false
                hasFirstCameraFrame = true
                camSt.updateTexImage()
                camSt.getTransformMatrix(stMatrix)
            }
            if (!hasFirstCameraFrame) return

            uploadPendingMaskIfNeeded()

            // Smooth 60 fps optical slew
            animPresence += (targetPresence - animPresence) * 0.28f
            if (abs(targetPresence - animPresence) < 0.005f) animPresence = targetPresence
            animFocusGain += (targetFocusGain - animFocusGain) * 0.22f
            animFocusDistanceNorm += (targetFocusDistanceNorm - animFocusDistanceNorm) * 0.22f
            animApertureFStop += (targetApertureFStop - animApertureFStop) * 0.28f
            animFocusNormX += (targetFocusNormX - animFocusNormX) * 0.34f
            animFocusNormY += (targetFocusNormY - animFocusNormY) * 0.34f

            val cropParams = computeCenterCropParams()
            val cropScaleX = cropParams[0]
            val cropScaleY = cropParams[1]
            val cropOffX = cropParams[2]
            val cropOffY = cropParams[3]
            val rotMode = when (displayRotation) {
                Surface.ROTATION_90 -> 1
                Surface.ROTATION_180 -> 2
                Surface.ROTATION_270 -> 3
                else -> 0
            }

            val activeLens = lensProfile
            val normAperture = 1f - ((animApertureFStop.coerceIn(1.4f, 8.0f) - 1.4f) / 6.6f)
            val curved = normAperture.pow(1.15f)
            val focusDofScale = (0.80f + 0.32f * animFocusDistanceNorm) * activeLens.bokehScale
            val liveStrength = ((0.16f + curved * 0.80f) * animFocusGain * focusDofScale).coerceIn(0.08f, 0.96f)
            val viewAspect = viewWidth.toFloat() / viewHeight.toFloat().coerceAtLeast(1f)
            val effectivePresence = if (hasValidMask) animPresence else 0f
            val apertureVignette = activeLens.vignetteStrength * (0.55f + 0.45f * curved) * effectivePresence

            val base = baseFbo
            val mSnap = maskSnapFbo
            val bgClean = bgCleanFbo
            val kDown1 = kawaseDown1Fbo
            val kDown2 = kawaseDown2Fbo
            val kUp1 = kawaseUp1Fbo
            val kUp2 = kawaseUp2Fbo

            val canRenderFullBokeh = bokehProgramsReady &&
                base != null && mSnap != null && bgClean != null &&
                kDown1 != null && kDown2 != null && kUp1 != null && kUp2 != null

            if (canRenderFullBokeh) {
                // Pass 0: Live T_n frame upright + CenterCrop into 1/2 res baseFbo
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, base!!.fboId)
                GLES20.glViewport(0, 0, base.width, base.height)
                GLES20.glUseProgram(baseProgram)
                bindQuad(basePosLoc, baseTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
                GLES20.glUniform1i(baseCameraTexLoc, 0)
                GLES20.glUniformMatrix4fv(baseTexMatrixLoc, 1, false, stMatrix, 0)
                GLES20.glUniform4f(baseCropScaleOffsetLoc, cropScaleX, cropScaleY, cropOffX, cropOffY)
                GLES20.glUniform1i(baseRotModeLoc, rotMode)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Pass 1: Live GPU 13-tap joint-bilateral contour snap locks MediaPipe mask onto live T_n edges
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSnap!!.fboId)
                GLES20.glViewport(0, 0, mSnap.width, mSnap.height)
                GLES20.glUseProgram(maskSnapProgram)
                bindQuad(snapPosLoc, snapTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, base.texId)
                GLES20.glUniform1i(snapBaseTexLoc, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
                GLES20.glUniform1i(snapMaskTexLoc, 1)
                GLES20.glUniform4f(snapCropScaleOffsetLoc, cropScaleX, cropScaleY, cropOffX, cropOffY)
                GLES20.glUniform2f(
                    snapTexelStepLoc,
                    1.0f / base.width.coerceAtLeast(1).toFloat(),
                    1.0f / base.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(snapPresenceAlphaLoc, effectivePresence)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Pass 2: Strict pure-background isolation removes foreground skin/hair colors before Kawase blur
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgClean!!.fboId)
                GLES20.glViewport(0, 0, bgClean.width, bgClean.height)
                GLES20.glUseProgram(bgIsolateProgram)
                bindQuad(bgIsoPosLoc, bgIsoTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, base.texId)
                GLES20.glUniform1i(bgIsoBaseTexLoc, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mSnap.texId)
                GLES20.glUniform1i(bgIsoMaskSnapTexLoc, 1)
                GLES20.glUniform2f(
                    bgIsoTexelStepLoc,
                    1.0f / bgClean.width.coerceAtLeast(1).toFloat(),
                    1.0f / bgClean.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(bgIsoPresenceAlphaLoc, effectivePresence)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Dual-Kawase Downsample 1: 1/2 -> 1/4 res
                val down1Offset = (1.10f + curved * 1.45f) * focusDofScale
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, kDown1!!.fboId)
                GLES20.glViewport(0, 0, kDown1.width, kDown1.height)
                GLES20.glUseProgram(kawaseDownProgram)
                bindQuad(downPosLoc, downTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgClean.texId)
                GLES20.glUniform1i(downUTexLoc, 0)
                GLES20.glUniform2f(
                    downUHalfPixelLoc,
                    0.5f / bgClean.width.coerceAtLeast(1).toFloat(),
                    0.5f / bgClean.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(downUOffsetLoc, down1Offset)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Dual-Kawase Downsample 2: 1/4 -> 1/8 res (creamy far blur + broad interior fill)
                val down2Offset = (1.35f + curved * 2.15f) * focusDofScale
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, kDown2!!.fboId)
                GLES20.glViewport(0, 0, kDown2.width, kDown2.height)
                GLES20.glUseProgram(kawaseDownProgram)
                bindQuad(downPosLoc, downTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kDown1.texId)
                GLES20.glUniform1i(downUTexLoc, 0)
                GLES20.glUniform2f(
                    downUHalfPixelLoc,
                    0.5f / kDown1.width.coerceAtLeast(1).toFloat(),
                    0.5f / kDown1.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(downUOffsetLoc, down2Offset)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Dual-Kawase Upsample 1: 1/8 -> 1/4 res
                val up1Offset = (1.25f + curved * 2.10f) * focusDofScale
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, kUp1!!.fboId)
                GLES20.glViewport(0, 0, kUp1.width, kUp1.height)
                GLES20.glUseProgram(kawaseUpProgram)
                bindQuad(upPosLoc, upTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kDown2.texId)
                GLES20.glUniform1i(upUTexLoc, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kDown1.texId)
                GLES20.glUniform1i(upUBgFallbackTexLoc, 1)
                GLES20.glUniform2f(
                    upUHalfPixelLoc,
                    0.5f / kDown2.width.coerceAtLeast(1).toFloat(),
                    0.5f / kDown2.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(upUOffsetLoc, up1Offset)
                GLES20.glUniform1f(upUBloomGainLoc, 0.55f + curved * 0.45f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Dual-Kawase Upsample 2: 1/4 -> 1/2 res + optical specular bloom
                val up2Offset = (1.35f + curved * 2.50f) * focusDofScale
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, kUp2!!.fboId)
                GLES20.glViewport(0, 0, kUp2.width, kUp2.height)
                GLES20.glUseProgram(kawaseUpProgram)
                bindQuad(upPosLoc, upTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kUp1.texId)
                GLES20.glUniform1i(upUTexLoc, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgClean.texId)
                GLES20.glUniform1i(upUBgFallbackTexLoc, 1)
                GLES20.glUniform2f(
                    upUHalfPixelLoc,
                    0.5f / kUp1.width.coerceAtLeast(1).toFloat(),
                    0.5f / kUp1.height.coerceAtLeast(1).toFloat(),
                )
                GLES20.glUniform1f(upUOffsetLoc, up2Offset)
                GLES20.glUniform1f(upUBloomGainLoc, 0.70f + curved * 0.65f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                // Final full-res composite onto SurfaceTexture / TextureView
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, viewWidth, viewHeight)
                GLES20.glUseProgram(compositeProgram)
                bindQuad(compPosLoc, compTexLoc)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
                GLES20.glUniform1i(compCameraTexLoc, 0)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kDown1.texId)
                GLES20.glUniform1i(compNearBlurTexLoc, 1)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, kUp2.texId)
                GLES20.glUniform1i(compFarBlurTexLoc, 2)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mSnap.texId)
                GLES20.glUniform1i(compMaskSnapTexLoc, 3)

                GLES20.glUniformMatrix4fv(compTexMatrixLoc, 1, false, stMatrix, 0)
                GLES20.glUniform4f(compCropScaleOffsetLoc, cropScaleX, cropScaleY, cropOffX, cropOffY)
                GLES20.glUniform1i(compRotModeLoc, rotMode)

                GLES20.glUniform1f(compLiveStrengthLoc, liveStrength)
                GLES20.glUniform1f(compPresenceAlphaLoc, effectivePresence)
                GLES20.glUniform2f(compFocusGlLoc, animFocusNormX, 1f - animFocusNormY)
                GLES20.glUniform1f(compViewAspectLoc, viewAspect.coerceIn(0.35f, 2.5f))
                GLES20.glUniform1f(compBgFloorLoc, activeLens.bgFloor)
                GLES20.glUniform1f(compEdgeSoftLoLoc, (activeLens.edgeFeatherLo + 0.02f).coerceIn(0.06f, 0.25f))
                GLES20.glUniform1f(compEdgeSoftHiLoc, (activeLens.edgeFeatherHi - 0.04f).coerceIn(0.75f, 0.94f))
                GLES20.glUniform1f(compVignetteAmtLoc, apertureVignette)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } else if (passthroughProgram != 0 && passPosLoc >= 0 && passTexLoc >= 0) {
                // Safe passthrough ES 2.0 fallback if FBO or bokeh shaders fail on any legacy ROM
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, viewWidth, viewHeight)
                GLES20.glUseProgram(passthroughProgram)
                bindQuad(passPosLoc, passTexLoc)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
                GLES20.glUniform1i(passCameraTexLoc, 0)
                GLES20.glUniformMatrix4fv(passTexMatrixLoc, 1, false, stMatrix, 0)
                GLES20.glUniform4f(passCropScaleOffsetLoc, cropScaleX, cropScaleY, cropOffX, cropOffY)
                GLES20.glUniform1i(passRotModeLoc, rotMode)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }

            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            if (!notifiedFirstFrame) {
                notifiedFirstFrame = true
                mainHandler.post {
                    if (!released) {
                        onFirstFrameRendered?.invoke()
                    }
                }
            }
        }
    }

    private fun computeCenterCropParams(): FloatArray {
        val pSize = previewSize
        if (pSize == null || pSize.width <= 0 || pSize.height <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return floatArrayOf(1f, 1f, 0f, 0f)
        }
        val isLandscapeDisplay = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
        val bufferAspect = if (isLandscapeDisplay) {
            pSize.width.toFloat() / pSize.height.toFloat()
        } else {
            pSize.height.toFloat() / pSize.width.toFloat()
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val cropScaleX: Float
        val cropScaleY: Float
        if (bufferAspect > viewAspect) {
            cropScaleX = (viewAspect / bufferAspect).coerceIn(0.25f, 1f)
            cropScaleY = 1f
        } else {
            cropScaleX = 1f
            cropScaleY = (bufferAspect / viewAspect).coerceIn(0.25f, 1f)
        }
        return floatArrayOf(
            cropScaleX,
            cropScaleY,
            (1f - cropScaleX) * 0.5f,
            (1f - cropScaleY) * 0.5f,
        )
    }

    private fun bindQuad(posLoc: Int, texLoc: Int) {
        if (posLoc < 0 || texLoc < 0) return
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
    }

    private fun buildProgramWithEsFallback(
        vsEs3: String,
        fsEs3: String,
        vsEs2: String,
        fsEs2: String,
    ): Int {
        if (isEs3Context) {
            val progEs3 = tryBuildProgram(vsEs3, fsEs3)
            if (progEs3 != 0) return progEs3
        }
        return tryBuildProgram(vsEs2, fsEs2)
    }

    private fun tryBuildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releaseGlResources() {
        runCatching { cameraSurfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { cameraSurfaceTexture?.release() }
        cameraSurfaceTexture = null
        deleteAllFbos()
        if (cameraTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
        if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
        if (passthroughProgram != 0) GLES20.glDeleteProgram(passthroughProgram)
        if (baseProgram != 0) GLES20.glDeleteProgram(baseProgram)
        if (maskSnapProgram != 0) GLES20.glDeleteProgram(maskSnapProgram)
        if (bgIsolateProgram != 0) GLES20.glDeleteProgram(bgIsolateProgram)
        if (kawaseDownProgram != 0) GLES20.glDeleteProgram(kawaseDownProgram)
        if (kawaseUpProgram != 0) GLES20.glDeleteProgram(kawaseUpProgram)
        if (compositeProgram != 0) GLES20.glDeleteProgram(compositeProgram)
        cameraTexId = 0
        maskTexId = 0
        passthroughProgram = 0
        baseProgram = 0
        maskSnapProgram = 0
        bgIsolateProgram = 0
        kawaseDownProgram = 0
        kawaseUpProgram = 0
        compositeProgram = 0
        bokehProgramsReady = false
    }

    private fun releaseEgl() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

        // ---------------- GLSL ES 3.00 SHADERS ----------------
        private const val BASE_VS_ES3 = """#version 300 es
            in vec2 aPos;
            in vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            out vec2 vCamUv;

            vec2 rotateUv(vec2 uv, int mode) {
                if (mode == 1) return vec2(uv.y, 1.0 - uv.x);
                if (mode == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
                if (mode == 3) return vec2(1.0 - uv.y, uv.x);
                return uv;
            }

            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vec2 cropped = aTex * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val BASE_FS_ES3 = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            in vec2 vCamUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(uCameraTex, vCamUv).rgb, 1.0);
            }
        """

        private const val QUAD_VS_ES3 = """#version 300 es
            in vec2 aPos;
            in vec2 aTex;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aTex;
            }
        """

        private const val MASK_SNAP_FS_ES3 = """#version 300 es
            precision mediump float;
            uniform sampler2D uBaseTex;
            uniform sampler2D uMaskTex;
            uniform vec4 uCropScaleOffset;
            uniform vec2 uTexelStep;
            uniform float uPresenceAlpha;
            in vec2 vUv;
            out vec4 fragColor;

            vec2 toMaskUv(vec2 uv) {
                vec2 cropped = uv * uCropScaleOffset.xy + uCropScaleOffset.zw;
                return vec2(cropped.x, 1.0 - cropped.y);
            }

            void main() {
                if (uPresenceAlpha <= 0.01) {
                    fragColor = vec4(0.0, 1.0, 0.0, 1.0);
                    return;
                }
                vec3 c0 = texture(uBaseTex, vUv).rgb;
                vec2 m0 = texture(uMaskTex, toMaskUv(vUv)).rg;
                float sumA = m0.r * 1.4;
                float sumD = m0.g * 1.4;
                float sumW = 1.4;

                vec2 s1 = uTexelStep * 1.5;
                vec2 s2 = uTexelStep * 3.0;
                for (int i = 0; i < 4; i++) {
                    vec2 dir = (i == 0) ? vec2(1.0, 0.0) : (i == 1) ? vec2(-1.0, 0.0) : (i == 2) ? vec2(0.0, 1.0) : vec2(0.0, -1.0);
                    vec2 uv1 = clamp(vUv + dir * s1, vec2(0.001), vec2(0.999));
                    vec3 dc1 = texture(uBaseTex, uv1).rgb - c0;
                    float w1 = exp(-dot(dc1, dc1) * 24.0) * 0.85;
                    vec2 m1 = texture(uMaskTex, toMaskUv(uv1)).rg;
                    sumA += m1.r * w1;
                    sumD += m1.g * w1;
                    sumW += w1;

                    vec2 uv2 = clamp(vUv + dir * s2, vec2(0.001), vec2(0.999));
                    vec3 dc2 = texture(uBaseTex, uv2).rgb - c0;
                    float w2 = exp(-dot(dc2, dc2) * 24.0) * 0.45;
                    vec2 m2 = texture(uMaskTex, toMaskUv(uv2)).rg;
                    sumA += m2.r * w2;
                    sumD += m2.g * w2;
                    sumW += w2;
                }

                vec2 sd = uTexelStep * 2.1;
                for (int j = 0; j < 4; j++) {
                    vec2 ddir = (j == 0) ? vec2(1.0, 1.0) : (j == 1) ? vec2(-1.0, 1.0) : (j == 2) ? vec2(1.0, -1.0) : vec2(-1.0, -1.0);
                    vec2 uvd = clamp(vUv + ddir * sd, vec2(0.001), vec2(0.999));
                    vec3 dcd = texture(uBaseTex, uvd).rgb - c0;
                    float wd = exp(-dot(dcd, dcd) * 24.0) * 0.65;
                    vec2 md = texture(uMaskTex, toMaskUv(uvd)).rg;
                    sumA += md.r * wd;
                    sumD += md.g * wd;
                    sumW += wd;
                }

                vec2 avgMask = vec2(clamp(sumA / sumW, 0.0, 1.0), clamp(sumD / sumW, 0.0, 1.0));
                vec2 outMask = mix(m0, avgMask, 0.82);
                fragColor = vec4(clamp(outMask.r, 0.0, 1.0), clamp(outMask.g, 0.0, 1.0), 0.0, 1.0);
            }
        """

        private const val BG_ISOLATE_FS_ES3 = """#version 300 es
            precision mediump float;
            uniform sampler2D uBaseTex;
            uniform sampler2D uMaskSnapTex;
            uniform vec2 uTexelStep;
            uniform float uPresenceAlpha;
            in vec2 vUv;
            out vec4 fragColor;

            void main() {
                vec3 centerRgb = texture(uBaseTex, vUv).rgb;
                if (uPresenceAlpha <= 0.01) {
                    fragColor = vec4(centerRgb, 1.0);
                    return;
                }
                float centerFg = texture(uMaskSnapTex, vUv).r;
                float centerBgW = 1.0 - smoothstep(0.02, 0.22, centerFg);
                if (centerBgW >= 0.96) {
                    fragColor = vec4(centerRgb, 1.0);
                    return;
                }

                vec3 sumRgb = centerRgb * centerBgW;
                float sumW = centerBgW;
                for (int i = 0; i < 8; i++) {
                    float angle = float(i) * 0.78539816;
                    vec2 dir = vec2(cos(angle), sin(angle));

                    vec2 uv1 = clamp(vUv + dir * uTexelStep * 5.0, vec2(0.001), vec2(0.999));
                    float fg1 = texture(uMaskSnapTex, uv1).r;
                    float w1 = (1.0 - smoothstep(0.02, 0.22, fg1));
                    if (w1 > 0.01) {
                        sumRgb += texture(uBaseTex, uv1).rgb * w1;
                        sumW += w1;
                    }

                    vec2 uv2 = clamp(vUv + dir * uTexelStep * 14.0, vec2(0.001), vec2(0.999));
                    float fg2 = texture(uMaskSnapTex, uv2).r;
                    float w2 = (1.0 - smoothstep(0.02, 0.22, fg2)) * 0.70;
                    if (w2 > 0.01) {
                        sumRgb += texture(uBaseTex, uv2).rgb * w2;
                        sumW += w2;
                    }

                    vec2 uv3 = clamp(vUv + dir * uTexelStep * 28.0, vec2(0.001), vec2(0.999));
                    float fg3 = texture(uMaskSnapTex, uv3).r;
                    float w3 = (1.0 - smoothstep(0.02, 0.22, fg3)) * 0.45;
                    if (w3 > 0.01) {
                        sumRgb += texture(uBaseTex, uv3).rgb * w3;
                        sumW += w3;
                    }

                    vec2 uv4 = clamp(vUv + dir * uTexelStep * 46.0, vec2(0.001), vec2(0.999));
                    float fg4 = texture(uMaskSnapTex, uv4).r;
                    float w4 = (1.0 - smoothstep(0.02, 0.22, fg4)) * 0.28;
                    if (w4 > 0.01) {
                        sumRgb += texture(uBaseTex, uv4).rgb * w4;
                        sumW += w4;
                    }
                }

                if (sumW > 0.02) {
                    fragColor = vec4(sumRgb / sumW, 1.0);
                } else {
                    fragColor = vec4(centerRgb, 0.0);
                }
            }
        """

        private const val KAWASE_DOWN_FS_ES3 = """#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uHalfPixel;
            uniform float uOffset;
            in vec2 vUv;
            out vec4 fragColor;

            void main() {
                vec2 d = uHalfPixel * uOffset;
                vec4 s0 = texture(uTex, vUv);
                vec4 s1 = texture(uTex, clamp(vUv - d, vec2(0.001), vec2(0.999)));
                vec4 s2 = texture(uTex, clamp(vUv + d, vec2(0.001), vec2(0.999)));
                vec4 s3 = texture(uTex, clamp(vUv + vec2(d.x, -d.y), vec2(0.001), vec2(0.999)));
                vec4 s4 = texture(uTex, clamp(vUv - vec2(d.x, -d.y), vec2(0.001), vec2(0.999)));

                vec3 sumRgb = s0.rgb * (s0.a * 4.0) + s1.rgb * s1.a + s2.rgb * s2.a + s3.rgb * s3.a + s4.rgb * s4.a;
                float sumA = s0.a * 4.0 + s1.a + s2.a + s3.a + s4.a;
                if (sumA > 0.002) {
                    fragColor = vec4(sumRgb / sumA, clamp(sumA / 6.0, 0.0, 1.0));
                } else {
                    fragColor = vec4(s0.rgb, 0.0);
                }
            }
        """

        private const val KAWASE_UP_FS_ES3 = """#version 300 es
            precision mediump float;
            uniform sampler2D uTex;
            uniform sampler2D uBgFallbackTex;
            uniform vec2 uHalfPixel;
            uniform float uOffset;
            uniform float uBloomGain;
            in vec2 vUv;
            out vec4 fragColor;

            vec3 sampleWithWeight(vec2 uv, float baseW, inout float accW) {
                vec4 s = texture(uTex, clamp(uv, vec2(0.001), vec2(0.999)));
                float w = s.a * baseW;
                accW += w;
                vec3 lin = s.rgb * s.rgb;
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                if (lum > 0.45) {
                    lin *= (1.0 + (lum - 0.45) * uBloomGain);
                }
                return lin * w;
            }

            void main() {
                vec2 hp = uHalfPixel * uOffset;
                float accW = 0.0;
                vec3 accLin = vec3(0.0);

                accLin += sampleWithWeight(vUv + vec2(-hp.x * 2.0, 0.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(-hp.x, hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(0.0, hp.y * 2.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x, hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x * 2.0, 0.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x, -hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(0.0, -hp.y * 2.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(-hp.x, -hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv, 2.0, accW);

                vec3 avgLin;
                if (accW > 0.005) {
                    avgLin = accLin / accW;
                } else {
                    float fW = 0.0;
                    vec3 fLin = vec3(0.0);
                    fLin += sampleWithWeight(vUv + vec2(0.28, 0.0), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(-0.28, 0.0), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(0.0, 0.28), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(0.0, -0.28), 1.0, fW);
                    if (fW > 0.002) {
                        avgLin = fLin / fW;
                    } else {
                        vec3 fb = texture(uBgFallbackTex, vUv).rgb;
                        avgLin = fb * fb;
                    }
                }
                vec3 mapped = avgLin / (1.0 + max(avgLin - vec3(0.88), vec3(0.0)) * 0.34);
                fragColor = vec4(sqrt(clamp(mapped, 0.0, 1.0)), 1.0);
            }
        """

        private const val COMPOSITE_VS_ES3 = """#version 300 es
            in vec2 aPos;
            in vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            out vec2 vCamUv;
            out vec2 vScreenUv;

            vec2 rotateUv(vec2 uv, int mode) {
                if (mode == 1) return vec2(uv.y, 1.0 - uv.x);
                if (mode == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
                if (mode == 3) return vec2(1.0 - uv.y, uv.x);
                return uv;
            }

            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vScreenUv = aTex;
                vec2 cropped = aTex * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val COMPOSITE_FS_ES3 = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            uniform sampler2D uNearBlurTex;
            uniform sampler2D uFarBlurTex;
            uniform sampler2D uMaskSnapTex;
            uniform float uLiveStrength;
            uniform float uPresenceAlpha;
            uniform vec2 uFocusGl;
            uniform float uViewAspect;
            uniform float uBgFloor;
            uniform float uEdgeSoftLo;
            uniform float uEdgeSoftHi;
            uniform float uVignetteAmt;
            in vec2 vCamUv;
            in vec2 vScreenUv;
            out vec4 fragColor;

            void main() {
                vec3 sharp = texture(uCameraTex, vCamUv).rgb;
                if (uLiveStrength <= 0.01 || uPresenceAlpha <= 0.01) {
                    fragColor = vec4(sharp, 1.0);
                    return;
                }

                vec2 maskSnap = texture(uMaskSnapTex, vScreenUv).rg;
                float bgMix = 1.0 - smoothstep(uEdgeSoftLo, uEdgeSoftHi, maskSnap.r);
                float planeDist = smoothstep(0.0, 0.62, length((vScreenUv - uFocusGl) * vec2(uViewAspect * 0.65, 0.82)));
                float depthRamp = clamp(max(maskSnap.g, uBgFloor) * 0.88 + planeDist * 0.16, 0.0, 1.0);
                float coc = clamp(bgMix * smoothstep(0.02, 0.94, depthRamp) * uPresenceAlpha * uLiveStrength, 0.0, 1.0);

                vec3 linSharp = sharp * sharp;
                vec3 outLin;
                if (coc <= 0.015) {
                    outLin = linSharp;
                } else {
                    vec3 farB = texture(uFarBlurTex, vScreenUv).rgb;
                    vec4 nearSample = texture(uNearBlurTex, vScreenUv);
                    vec3 nearRgb = (nearSample.a > 0.25) ? nearSample.rgb : farB;
                    vec3 linNear = nearRgb * nearRgb;
                    vec3 linFar = farB * farB;
                    float nearT = smoothstep(0.01, 0.36, coc);
                    float farT = smoothstep(0.22, 0.90, coc);
                    vec3 stage1 = mix(linSharp, linNear, nearT);
                    outLin = mix(stage1, linFar, farT);
                }

                vec2 vCenter = (vScreenUv - vec2(0.5)) * 2.0;
                float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.22);
                outLin *= vig;
                outLin = outLin / (1.0 + max(outLin - vec3(0.88), vec3(0.0)) * 0.34);

                fragColor = vec4(sqrt(clamp(outLin, 0.0, 1.0)), 1.0);
            }
        """

        // ---------------- GLSL ES 2.00 FALLBACK SHADERS ----------------
        private const val BASE_VS_ES2 = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            varying vec2 vCamUv;

            vec2 rotateUv(vec2 uv, int mode) {
                if (mode == 1) return vec2(uv.y, 1.0 - uv.x);
                if (mode == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
                if (mode == 3) return vec2(1.0 - uv.y, uv.x);
                return uv;
            }

            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vec2 cropped = aTex * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val BASE_FS_ES2 = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            varying vec2 vCamUv;
            void main() {
                gl_FragColor = vec4(texture2D(uCameraTex, vCamUv).rgb, 1.0);
            }
        """

        private const val QUAD_VS_ES2 = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aTex;
            }
        """

        private const val MASK_SNAP_FS_ES2 = """
            precision mediump float;
            uniform sampler2D uBaseTex;
            uniform sampler2D uMaskTex;
            uniform vec4 uCropScaleOffset;
            uniform vec2 uTexelStep;
            uniform float uPresenceAlpha;
            varying vec2 vUv;

            vec2 toMaskUv(vec2 uv) {
                vec2 cropped = uv * uCropScaleOffset.xy + uCropScaleOffset.zw;
                return vec2(cropped.x, 1.0 - cropped.y);
            }

            void main() {
                if (uPresenceAlpha <= 0.01) {
                    gl_FragColor = vec4(0.0, 1.0, 0.0, 1.0);
                    return;
                }
                vec3 c0 = texture2D(uBaseTex, vUv).rgb;
                vec2 m0 = texture2D(uMaskTex, toMaskUv(vUv)).rg;
                float sumA = m0.r * 1.4;
                float sumD = m0.g * 1.4;
                float sumW = 1.4;

                vec2 s1 = uTexelStep * 1.5;
                vec2 s2 = uTexelStep * 3.0;
                for (int i = 0; i < 4; i++) {
                    vec2 dir = (i == 0) ? vec2(1.0, 0.0) : (i == 1) ? vec2(-1.0, 0.0) : (i == 2) ? vec2(0.0, 1.0) : vec2(0.0, -1.0);
                    vec2 uv1 = clamp(vUv + dir * s1, vec2(0.001), vec2(0.999));
                    vec3 dc1 = texture2D(uBaseTex, uv1).rgb - c0;
                    float w1 = exp(-dot(dc1, dc1) * 24.0) * 0.85;
                    vec2 m1 = texture2D(uMaskTex, toMaskUv(uv1)).rg;
                    sumA += m1.r * w1;
                    sumD += m1.g * w1;
                    sumW += w1;

                    vec2 uv2 = clamp(vUv + dir * s2, vec2(0.001), vec2(0.999));
                    vec3 dc2 = texture2D(uBaseTex, uv2).rgb - c0;
                    float w2 = exp(-dot(dc2, dc2) * 24.0) * 0.45;
                    vec2 m2 = texture2D(uMaskTex, toMaskUv(uv2)).rg;
                    sumA += m2.r * w2;
                    sumD += m2.g * w2;
                    sumW += w2;
                }

                vec2 sd = uTexelStep * 2.1;
                for (int j = 0; j < 4; j++) {
                    vec2 ddir = (j == 0) ? vec2(1.0, 1.0) : (j == 1) ? vec2(-1.0, 1.0) : (j == 2) ? vec2(1.0, -1.0) : vec2(-1.0, -1.0);
                    vec2 uvd = clamp(vUv + ddir * sd, vec2(0.001), vec2(0.999));
                    vec3 dcd = texture2D(uBaseTex, uvd).rgb - c0;
                    float wd = exp(-dot(dcd, dcd) * 24.0) * 0.65;
                    vec2 md = texture2D(uMaskTex, toMaskUv(uvd)).rg;
                    sumA += md.r * wd;
                    sumD += md.g * wd;
                    sumW += wd;
                }

                vec2 avgMask = vec2(clamp(sumA / sumW, 0.0, 1.0), clamp(sumD / sumW, 0.0, 1.0));
                vec2 outMask = mix(m0, avgMask, 0.82);
                gl_FragColor = vec4(clamp(outMask.r, 0.0, 1.0), clamp(outMask.g, 0.0, 1.0), 0.0, 1.0);
            }
        """

        private const val BG_ISOLATE_FS_ES2 = """
            precision mediump float;
            uniform sampler2D uBaseTex;
            uniform sampler2D uMaskSnapTex;
            uniform vec2 uTexelStep;
            uniform float uPresenceAlpha;
            varying vec2 vUv;

            void main() {
                vec3 centerRgb = texture2D(uBaseTex, vUv).rgb;
                if (uPresenceAlpha <= 0.01) {
                    gl_FragColor = vec4(centerRgb, 1.0);
                    return;
                }
                float centerFg = texture2D(uMaskSnapTex, vUv).r;
                float centerBgW = 1.0 - smoothstep(0.02, 0.22, centerFg);
                if (centerBgW >= 0.96) {
                    gl_FragColor = vec4(centerRgb, 1.0);
                    return;
                }

                vec3 sumRgb = centerRgb * centerBgW;
                float sumW = centerBgW;
                for (int i = 0; i < 8; i++) {
                    float angle = float(i) * 0.78539816;
                    vec2 dir = vec2(cos(angle), sin(angle));

                    vec2 uv1 = clamp(vUv + dir * uTexelStep * 5.0, vec2(0.001), vec2(0.999));
                    float fg1 = texture2D(uMaskSnapTex, uv1).r;
                    float w1 = (1.0 - smoothstep(0.02, 0.22, fg1));
                    if (w1 > 0.01) {
                        sumRgb += texture2D(uBaseTex, uv1).rgb * w1;
                        sumW += w1;
                    }

                    vec2 uv2 = clamp(vUv + dir * uTexelStep * 14.0, vec2(0.001), vec2(0.999));
                    float fg2 = texture2D(uMaskSnapTex, uv2).r;
                    float w2 = (1.0 - smoothstep(0.02, 0.22, fg2)) * 0.70;
                    if (w2 > 0.01) {
                        sumRgb += texture2D(uBaseTex, uv2).rgb * w2;
                        sumW += w2;
                    }

                    vec2 uv3 = clamp(vUv + dir * uTexelStep * 28.0, vec2(0.001), vec2(0.999));
                    float fg3 = texture2D(uMaskSnapTex, uv3).r;
                    float w3 = (1.0 - smoothstep(0.02, 0.22, fg3)) * 0.45;
                    if (w3 > 0.01) {
                        sumRgb += texture2D(uBaseTex, uv3).rgb * w3;
                        sumW += w3;
                    }

                    vec2 uv4 = clamp(vUv + dir * uTexelStep * 46.0, vec2(0.001), vec2(0.999));
                    float fg4 = texture2D(uMaskSnapTex, uv4).r;
                    float w4 = (1.0 - smoothstep(0.02, 0.22, fg4)) * 0.28;
                    if (w4 > 0.01) {
                        sumRgb += texture2D(uBaseTex, uv4).rgb * w4;
                        sumW += w4;
                    }
                }

                if (sumW > 0.02) {
                    gl_FragColor = vec4(sumRgb / sumW, 1.0);
                } else {
                    gl_FragColor = vec4(centerRgb, 0.0);
                }
            }
        """

        private const val KAWASE_DOWN_FS_ES2 = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uHalfPixel;
            uniform float uOffset;
            varying vec2 vUv;

            void main() {
                vec2 d = uHalfPixel * uOffset;
                vec4 s0 = texture2D(uTex, vUv);
                vec4 s1 = texture2D(uTex, clamp(vUv - d, vec2(0.001), vec2(0.999)));
                vec4 s2 = texture2D(uTex, clamp(vUv + d, vec2(0.001), vec2(0.999)));
                vec4 s3 = texture2D(uTex, clamp(vUv + vec2(d.x, -d.y), vec2(0.001), vec2(0.999)));
                vec4 s4 = texture2D(uTex, clamp(vUv - vec2(d.x, -d.y), vec2(0.001), vec2(0.999)));

                vec3 sumRgb = s0.rgb * (s0.a * 4.0) + s1.rgb * s1.a + s2.rgb * s2.a + s3.rgb * s3.a + s4.rgb * s4.a;
                float sumA = s0.a * 4.0 + s1.a + s2.a + s3.a + s4.a;
                if (sumA > 0.002) {
                    gl_FragColor = vec4(sumRgb / sumA, clamp(sumA / 6.0, 0.0, 1.0));
                } else {
                    gl_FragColor = vec4(s0.rgb, 0.0);
                }
            }
        """

        private const val KAWASE_UP_FS_ES2 = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform sampler2D uBgFallbackTex;
            uniform vec2 uHalfPixel;
            uniform float uOffset;
            uniform float uBloomGain;
            varying vec2 vUv;

            vec3 sampleWithWeight(vec2 uv, float baseW, inout float accW) {
                vec4 s = texture2D(uTex, clamp(uv, vec2(0.001), vec2(0.999)));
                float w = s.a * baseW;
                accW += w;
                vec3 lin = s.rgb * s.rgb;
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                if (lum > 0.45) {
                    lin *= (1.0 + (lum - 0.45) * uBloomGain);
                }
                return lin * w;
            }

            void main() {
                vec2 hp = uHalfPixel * uOffset;
                float accW = 0.0;
                vec3 accLin = vec3(0.0);

                accLin += sampleWithWeight(vUv + vec2(-hp.x * 2.0, 0.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(-hp.x, hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(0.0, hp.y * 2.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x, hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x * 2.0, 0.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(hp.x, -hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv + vec2(0.0, -hp.y * 2.0), 1.0, accW);
                accLin += sampleWithWeight(vUv + vec2(-hp.x, -hp.y), 2.0, accW);
                accLin += sampleWithWeight(vUv, 2.0, accW);

                vec3 avgLin;
                if (accW > 0.005) {
                    avgLin = accLin / accW;
                } else {
                    float fW = 0.0;
                    vec3 fLin = vec3(0.0);
                    fLin += sampleWithWeight(vUv + vec2(0.28, 0.0), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(-0.28, 0.0), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(0.0, 0.28), 1.0, fW);
                    fLin += sampleWithWeight(vUv + vec2(0.0, -0.28), 1.0, fW);
                    if (fW > 0.002) {
                        avgLin = fLin / fW;
                    } else {
                        vec3 fb = texture2D(uBgFallbackTex, vUv).rgb;
                        avgLin = fb * fb;
                    }
                }
                vec3 mapped = avgLin / (1.0 + max(avgLin - vec3(0.88), vec3(0.0)) * 0.34);
                gl_FragColor = vec4(sqrt(clamp(mapped, 0.0, 1.0)), 1.0);
            }
        """

        private const val COMPOSITE_VS_ES2 = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            varying vec2 vCamUv;
            varying vec2 vScreenUv;

            vec2 rotateUv(vec2 uv, int mode) {
                if (mode == 1) return vec2(uv.y, 1.0 - uv.x);
                if (mode == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
                if (mode == 3) return vec2(1.0 - uv.y, uv.x);
                return uv;
            }

            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vScreenUv = aTex;
                vec2 cropped = aTex * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val COMPOSITE_FS_ES2 = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            uniform sampler2D uNearBlurTex;
            uniform sampler2D uFarBlurTex;
            uniform sampler2D uMaskSnapTex;
            uniform float uLiveStrength;
            uniform float uPresenceAlpha;
            uniform vec2 uFocusGl;
            uniform float uViewAspect;
            uniform float uBgFloor;
            uniform float uEdgeSoftLo;
            uniform float uEdgeSoftHi;
            uniform float uVignetteAmt;
            varying vec2 vCamUv;
            varying vec2 vScreenUv;

            void main() {
                vec3 sharp = texture2D(uCameraTex, vCamUv).rgb;
                if (uLiveStrength <= 0.01 || uPresenceAlpha <= 0.01) {
                    gl_FragColor = vec4(sharp, 1.0);
                    return;
                }

                vec2 maskSnap = texture2D(uMaskSnapTex, vScreenUv).rg;
                float bgMix = 1.0 - smoothstep(uEdgeSoftLo, uEdgeSoftHi, maskSnap.r);
                float planeDist = smoothstep(0.0, 0.62, length((vScreenUv - uFocusGl) * vec2(uViewAspect * 0.65, 0.82)));
                float depthRamp = clamp(max(maskSnap.g, uBgFloor) * 0.88 + planeDist * 0.16, 0.0, 1.0);
                float coc = clamp(bgMix * smoothstep(0.02, 0.94, depthRamp) * uPresenceAlpha * uLiveStrength, 0.0, 1.0);

                vec3 linSharp = sharp * sharp;
                vec3 outLin;
                if (coc <= 0.015) {
                    outLin = linSharp;
                } else {
                    vec3 farB = texture2D(uFarBlurTex, vScreenUv).rgb;
                    vec4 nearSample = texture2D(uNearBlurTex, vScreenUv);
                    vec3 nearRgb = (nearSample.a > 0.25) ? nearSample.rgb : farB;
                    vec3 linNear = nearRgb * nearRgb;
                    vec3 linFar = farB * farB;
                    float nearT = smoothstep(0.01, 0.36, coc);
                    float farT = smoothstep(0.22, 0.90, coc);
                    vec3 stage1 = mix(linSharp, linNear, nearT);
                    outLin = mix(stage1, linFar, farT);
                }

                vec2 vCenter = (vScreenUv - vec2(0.5)) * 2.0;
                float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.22);
                outLin *= vig;
                outLin = outLin / (1.0 + max(outLin - vec3(0.88), vec3(0.0)) * 0.34);

                gl_FragColor = vec4(sqrt(clamp(outLin, 0.0, 1.0)), 1.0);
            }
        """
    }
}

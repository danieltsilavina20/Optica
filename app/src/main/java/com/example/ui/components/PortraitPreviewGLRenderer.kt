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
import com.example.camera.model.CameraSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow

/**
 * Multi-pass Dual-Kawase OpenGL ES 2.0 live Portrait Bokeh renderer.
 *
 * Key design (zero distortion / zero double-vision / zero grey halos):
 * - Pass 0: Renders live camera SurfaceTexture (upright + exact CenterCrop) into base FBO (1/2 res).
 * - Passes 1..3: Dual-Kawase 5-tap downsamples -> 1/4, 1/8, 1/16 res.
 * - Passes 4..6: Dual-Kawase 8-tap tent upsamples -> Mid Blur (1/4) & Deep Far Blur (1/4 via 1/8->1/16).
 * - Pass 7: Single-timestamp linear-light composite blending Sharp -> Mid -> Far using a
 *   hybrid focus field: strict confirmed human silhouette OR smooth AF focus plane on objects.
 */
class PortraitPreviewGLRenderer(
    private val mainHandler: Handler,
    private val onCameraSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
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

    private var cameraTexId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var maskTexId: Int = 0

    private var baseFbo: FboTarget? = null
    private var down1Fbo: FboTarget? = null
    private var down2Fbo: FboTarget? = null
    private var down3Fbo: FboTarget? = null
    private var upMidFbo: FboTarget? = null
    private var up2Fbo: FboTarget? = null
    private var upFarFbo: FboTarget? = null

    private var baseProgram: Int = 0
    private var downProgram: Int = 0
    private var opticalDiscProgram: Int = 0
    private var compositeProgram: Int = 0

    // Cached attribute & uniform locations to avoid per-frame GL lookup overhead
    private var basePosLoc: Int = -1
    private var baseTexLoc: Int = -1
    private var baseCameraTexLoc: Int = -1
    private var baseTexMatrixLoc: Int = -1
    private var baseCropScaleOffsetLoc: Int = -1
    private var baseRotModeLoc: Int = -1

    private var downPosLoc: Int = -1
    private var downTexLoc: Int = -1
    private var downUTexLoc: Int = -1
    private var downUHalfPixelLoc: Int = -1
    private var downUOffsetLoc: Int = -1

    private var discPosLoc: Int = -1
    private var discTexLoc: Int = -1
    private var discUTexLoc: Int = -1
    private var discUMaskTexLoc: Int = -1
    private var discUCropScaleOffsetLoc: Int = -1
    private var discUTexelRadiusLoc: Int = -1
    private var discUPresenceAlphaLoc: Int = -1
    private var discUBloomGainLoc: Int = -1

    private var compPosLoc: Int = -1
    private var compTexLoc: Int = -1
    private var compCameraTexLoc: Int = -1
    private var compMidBlurTexLoc: Int = -1
    private var compFarBlurTexLoc: Int = -1
    private var compMaskTexLoc: Int = -1
    private var compTexMatrixLoc: Int = -1
    private var compCropScaleOffsetLoc: Int = -1
    private var compRotModeLoc: Int = -1
    private var compLiveStrengthLoc: Int = -1
    private var compPresenceAlphaLoc: Int = -1
    private var compFocusGlLoc: Int = -1
    private var compViewAspectLoc: Int = -1
    private var compFocusTightnessLoc: Int = -1
    private var compTexelStepLoc: Int = -1

    private lateinit var quadBuffer: FloatBuffer

    private var viewWidth: Int = 0
    private var viewHeight: Int = 0
    private var previewSize: CameraSize? = null
    private var displayRotation: Int = Surface.ROTATION_0
    private var targetApertureFStop: Float = 2.8f

    @Volatile
    private var pendingMaskFrame: LivePortraitMaskFrame? = null
    private var maskBufferDirect: ByteBuffer? = null
    private var uploadedMaskW: Int = 0
    private var uploadedMaskH: Int = 0
    private var hasValidMask: Boolean = false

    private var targetPresence: Float = 0f
    private var animPresence: Float = 0f
    private var targetFocusGain: Float = 0.65f
    private var animFocusGain: Float = 0.65f
    private var targetFocusDistanceNorm: Float = 0.5f
    private var animFocusDistanceNorm: Float = 0.5f
    private var animApertureFStop: Float = 2.8f
    private var targetFocusNormX: Float = 0.5f
    private var targetFocusNormY: Float = 0.45f
    private var animFocusNormX: Float = 0.5f
    private var animFocusNormY: Float = 0.45f

    private val stMatrix = FloatArray(16)

    @Volatile
    private var frameAvailable: Boolean = false
    private var hasFirstCameraFrame: Boolean = false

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
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        previewSize = initialPreviewSize
        displayRotation = initialDisplayRotation
        targetApertureFStop = initialApertureFStop
        animApertureFStop = initialApertureFStop

        val thread = HandlerThread("OpticaPortraitGL").also { it.start() }
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler

        handler.post {
            if (released) return@post
            initEgl(windowSurface)
            initGlResources()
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
        renderHandler?.post {
            if (released) return@post
            viewWidth = width.coerceAtLeast(1)
            viewHeight = height.coerceAtLeast(1)
            ensurePyramidFbos(viewWidth, viewHeight)
        }
    }

    fun updateCameraConfig(
        previewSize: CameraSize?,
        displayRotation: Int,
        apertureFStop: Float,
    ) {
        renderHandler?.post {
            if (released) return@post
            this.previewSize = previewSize
            this.displayRotation = displayRotation
            this.targetApertureFStop = apertureFStop
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateFocusPoint(normX: Float, normY: Float, afFocused: Boolean? = null) {
        renderHandler?.post {
            if (released) return@post
            targetFocusNormX = normX.coerceIn(0.08f, 0.92f)
            targetFocusNormY = normY.coerceIn(0.08f, 0.92f)
            if (afFocused != null) {
                targetFocusGain = if (afFocused) 1.0f else 0.56f
            }
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateFocusTelemetry(afFocused: Boolean, focusDistanceNorm: Float) {
        renderHandler?.post {
            if (released) return@post
            targetFocusGain = if (afFocused) 1.0f else 0.56f
            targetFocusDistanceNorm = focusDistanceNorm.coerceIn(0f, 1f)
            if (hasFirstCameraFrame) drawFrame()
        }
    }

    fun updateLiveMask(frame: LivePortraitMaskFrame?) {
        if (frame == null) {
            pendingMaskFrame = null
            renderHandler?.post {
                targetPresence = 0f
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
                releaseGlResources()
                releaseEgl()
                thread.quitSafely()
            } else {
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    try {
                        releaseGlResources()
                        releaseEgl()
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

    private fun initEgl(windowSurface: SurfaceTexture) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: return

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, windowSurface, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initGlResources() {
        val quadCoords = floatArrayOf(
            // x, y, u, v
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

        baseProgram = buildProgram(BASE_VS, BASE_FS)
        basePosLoc = GLES20.glGetAttribLocation(baseProgram, "aPos")
        baseTexLoc = GLES20.glGetAttribLocation(baseProgram, "aTex")
        baseCameraTexLoc = GLES20.glGetUniformLocation(baseProgram, "uCameraTex")
        baseTexMatrixLoc = GLES20.glGetUniformLocation(baseProgram, "uTexMatrix")
        baseCropScaleOffsetLoc = GLES20.glGetUniformLocation(baseProgram, "uCropScaleOffset")
        baseRotModeLoc = GLES20.glGetUniformLocation(baseProgram, "uRotMode")

        downProgram = buildProgram(QUAD_VS, KAWASE_DOWN_FS)
        downPosLoc = GLES20.glGetAttribLocation(downProgram, "aPos")
        downTexLoc = GLES20.glGetAttribLocation(downProgram, "aTex")
        downUTexLoc = GLES20.glGetUniformLocation(downProgram, "uTex")
        downUHalfPixelLoc = GLES20.glGetUniformLocation(downProgram, "uHalfPixel")
        downUOffsetLoc = GLES20.glGetUniformLocation(downProgram, "uOffset")

        opticalDiscProgram = buildProgram(QUAD_VS, OPTICAL_DISC_FS)
        discPosLoc = GLES20.glGetAttribLocation(opticalDiscProgram, "aPos")
        discTexLoc = GLES20.glGetAttribLocation(opticalDiscProgram, "aTex")
        discUTexLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uTex")
        discUMaskTexLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uMaskTex")
        discUCropScaleOffsetLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uCropScaleOffset")
        discUTexelRadiusLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uTexelRadius")
        discUPresenceAlphaLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uPresenceAlpha")
        discUBloomGainLoc = GLES20.glGetUniformLocation(opticalDiscProgram, "uBloomGain")

        compositeProgram = buildProgram(COMPOSITE_VS, COMPOSITE_FS)
        compPosLoc = GLES20.glGetAttribLocation(compositeProgram, "aPos")
        compTexLoc = GLES20.glGetAttribLocation(compositeProgram, "aTex")
        compCameraTexLoc = GLES20.glGetUniformLocation(compositeProgram, "uCameraTex")
        compMidBlurTexLoc = GLES20.glGetUniformLocation(compositeProgram, "uMidBlurTex")
        compFarBlurTexLoc = GLES20.glGetUniformLocation(compositeProgram, "uFarBlurTex")
        compMaskTexLoc = GLES20.glGetUniformLocation(compositeProgram, "uMaskTex")
        compTexMatrixLoc = GLES20.glGetUniformLocation(compositeProgram, "uTexMatrix")
        compCropScaleOffsetLoc = GLES20.glGetUniformLocation(compositeProgram, "uCropScaleOffset")
        compRotModeLoc = GLES20.glGetUniformLocation(compositeProgram, "uRotMode")
        compLiveStrengthLoc = GLES20.glGetUniformLocation(compositeProgram, "uLiveStrength")
        compPresenceAlphaLoc = GLES20.glGetUniformLocation(compositeProgram, "uPresenceAlpha")
        compFocusGlLoc = GLES20.glGetUniformLocation(compositeProgram, "uFocusGl")
        compViewAspectLoc = GLES20.glGetUniformLocation(compositeProgram, "uViewAspect")
        compFocusTightnessLoc = GLES20.glGetUniformLocation(compositeProgram, "uFocusTightness")
        compTexelStepLoc = GLES20.glGetUniformLocation(compositeProgram, "uTexelStep")

        ensurePyramidFbos(viewWidth, viewHeight)
    }

    private fun ensurePyramidFbos(vw: Int, vh: Int) {
        val baseScale = minOf(0.5f, 540f / maxOf(vw, vh).coerceAtLeast(1).toFloat())
        val bw = (vw * baseScale).toInt().coerceAtLeast(128)
        val bh = (vh * baseScale).toInt().coerceAtLeast(128)
        val currentBase = baseFbo
        if (currentBase != null && currentBase.width == bw && currentBase.height == bh) return

        deleteAllPyramidFbos()

        val d1w = (bw / 2).coerceAtLeast(64)
        val d1h = (bh / 2).coerceAtLeast(64)
        val d2w = (d1w / 2).coerceAtLeast(32)
        val d2h = (d1h / 2).coerceAtLeast(32)
        val d3w = (d2w / 2).coerceAtLeast(16)
        val d3h = (d2h / 2).coerceAtLeast(16)

        baseFbo = createFbo(bw, bh)
        down1Fbo = createFbo(d1w, d1h)
        down2Fbo = createFbo(d2w, d2h)
        down3Fbo = createFbo(d3w, d3h)
        upMidFbo = createFbo(d1w, d1h)
        up2Fbo = createFbo(d2w, d2h)
        upFarFbo = createFbo(d1w, d1h)
    }

    private fun createFbo(w: Int, h: Int): FboTarget {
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
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return FboTarget(fbos[0], texs[0], w, h)
    }

    private fun deleteFbo(target: FboTarget?) {
        if (target == null) return
        GLES20.glDeleteFramebuffers(1, intArrayOf(target.fboId), 0)
        GLES20.glDeleteTextures(1, intArrayOf(target.texId), 0)
    }

    private fun deleteAllPyramidFbos() {
        deleteFbo(baseFbo)
        deleteFbo(down1Fbo)
        deleteFbo(down2Fbo)
        deleteFbo(down3Fbo)
        deleteFbo(upMidFbo)
        deleteFbo(up2Fbo)
        deleteFbo(upFarFbo)
        baseFbo = null
        down1Fbo = null
        down2Fbo = null
        down3Fbo = null
        upMidFbo = null
        up2Fbo = null
        upFarFbo = null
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

    private fun runKawasePass(
        program: Int,
        posLoc: Int,
        texLoc: Int,
        uTexLoc: Int,
        uHalfPixelLoc: Int,
        uOffsetLoc: Int,
        srcTexId: Int,
        srcW: Int,
        srcH: Int,
        dst: FboTarget,
        offset: Float,
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dst.fboId)
        GLES20.glViewport(0, 0, dst.width, dst.height)
        GLES20.glUseProgram(program)
        bindQuad(posLoc, texLoc)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTexId)
        GLES20.glUniform1i(uTexLoc, 0)
        GLES20.glUniform2f(
            uHalfPixelLoc,
            0.5f / srcW.coerceAtLeast(1).toFloat(),
            0.5f / srcH.coerceAtLeast(1).toFloat(),
        )
        GLES20.glUniform1f(uOffsetLoc, offset)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun runOpticalDiscPass(
        srcTexId: Int,
        srcW: Int,
        srcH: Int,
        dst: FboTarget,
        radiusPx: Float,
        cropParams: FloatArray,
        effectivePresence: Float,
        bloomGain: Float,
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dst.fboId)
        GLES20.glViewport(0, 0, dst.width, dst.height)
        GLES20.glUseProgram(opticalDiscProgram)
        bindQuad(discPosLoc, discTexLoc)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTexId)
        GLES20.glUniform1i(discUTexLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(discUMaskTexLoc, 1)

        GLES20.glUniform4f(
            discUCropScaleOffsetLoc,
            cropParams[0],
            cropParams[1],
            cropParams[2],
            cropParams[3],
        )
        GLES20.glUniform2f(
            discUTexelRadiusLoc,
            radiusPx / srcW.coerceAtLeast(1).toFloat(),
            radiusPx / srcH.coerceAtLeast(1).toFloat(),
        )
        GLES20.glUniform1f(discUPresenceAlphaLoc, effectivePresence)
        GLES20.glUniform1f(discUBloomGainLoc, bloomGain)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawFrame() {
        if (released || eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val camSt = cameraSurfaceTexture ?: return

        if (frameAvailable) {
            frameAvailable = false
            hasFirstCameraFrame = true
            runCatching {
                camSt.updateTexImage()
                camSt.getTransformMatrix(stMatrix)
            }
        }
        if (!hasFirstCameraFrame) return

        uploadPendingMaskIfNeeded()

        // Smooth optical animation slews at 60 FPS
        animPresence += (targetPresence - animPresence) * 0.22f
        if (abs(targetPresence - animPresence) < 0.005f) animPresence = targetPresence
        animFocusGain += (targetFocusGain - animFocusGain) * 0.16f
        animFocusDistanceNorm += (targetFocusDistanceNorm - animFocusDistanceNorm) * 0.18f
        animApertureFStop += (targetApertureFStop - animApertureFStop) * 0.25f
        animFocusNormX += (targetFocusNormX - animFocusNormX) * 0.28f
        animFocusNormY += (targetFocusNormY - animFocusNormY) * 0.28f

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

        // Focus-driven optical live bokeh: aperture + AF lock + live focus distance dynamically shape DoF
        val normAperture = 1f - ((animApertureFStop.coerceIn(1.4f, 16f) - 1.4f) / 14.6f)
        val curved = normAperture.pow(1.20f)
        val focusDofScale = 0.78f + 0.34f * animFocusDistanceNorm
        val liveStrength = ((0.12f + curved * 0.78f) * animFocusGain * focusDofScale).coerceIn(0.06f, 0.92f)
        val focusTightness = (1.14f - (animFocusDistanceNorm - 0.5f) * 0.44f).coerceIn(0.84f, 1.18f)
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat().coerceAtLeast(1f)
        val effectivePresence = if (hasValidMask) animPresence else 0f

        val base = baseFbo
        val d1 = down1Fbo
        val uMid = upMidFbo
        val uFar = upFarFbo

        if (base != null && d1 != null && uMid != null && uFar != null) {
            // Pass 0: Crisp CenterCropped upright base into 1/2 res FBO
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, base.fboId)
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

            // Pass 1: Pre-filter base -> 1/4 res d1 to prevent specular aliasing on wide aperture discs
            runKawasePass(
                downProgram, downPosLoc, downTexLoc, downUTexLoc, downUHalfPixelLoc, downUOffsetLoc,
                base.texId, base.width, base.height, d1, 1.05f,
            )

            // Pass 2: Mid optical aperture disc blur (24-tap Golden-Angle disc with foreground exclusion)
            val midRadiusPx = (6.0f + curved * 10.0f) * focusDofScale
            runOpticalDiscPass(
                srcTexId = base.texId,
                srcW = base.width,
                srcH = base.height,
                dst = uMid,
                radiusPx = midRadiusPx,
                cropParams = cropParams,
                effectivePresence = effectivePresence,
                bloomGain = 1.45f,
            )

            // Pass 3: Far optical aperture disc blur (24-tap Golden-Angle disc over pre-filtered d1 -> luminous prime orbs)
            val farRadiusPx = (7.0f + curved * 13.5f) * focusDofScale
            runOpticalDiscPass(
                srcTexId = d1.texId,
                srcW = d1.width,
                srcH = d1.height,
                dst = uFar,
                radiusPx = farRadiusPx,
                cropParams = cropParams,
                effectivePresence = effectivePresence,
                bloomGain = 2.15f,
            )
        }

        // Pass 4: Final single-frame linear-light optical composite + subject micro-clarity
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        GLES20.glUseProgram(compositeProgram)
        bindQuad(compPosLoc, compTexLoc)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glUniform1i(compCameraTexLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uMid?.texId ?: 0)
        GLES20.glUniform1i(compMidBlurTexLoc, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uFar?.texId ?: 0)
        GLES20.glUniform1i(compFarBlurTexLoc, 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(compMaskTexLoc, 3)

        GLES20.glUniformMatrix4fv(compTexMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform4f(compCropScaleOffsetLoc, cropScaleX, cropScaleY, cropOffX, cropOffY)
        GLES20.glUniform1i(compRotModeLoc, rotMode)

        GLES20.glUniform1f(compLiveStrengthLoc, liveStrength)
        GLES20.glUniform1f(compPresenceAlphaLoc, effectivePresence)
        GLES20.glUniform2f(compFocusGlLoc, animFocusNormX, 1f - animFocusNormY)
        GLES20.glUniform1f(compViewAspectLoc, viewAspect.coerceIn(0.35f, 2.5f))
        GLES20.glUniform1f(compFocusTightnessLoc, focusTightness)
        GLES20.glUniform2f(
            compTexelStepLoc,
            1.0f / viewWidth.coerceAtLeast(1).toFloat(),
            1.0f / viewHeight.coerceAtLeast(1).toFloat(),
        )

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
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
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun releaseGlResources() {
        runCatching { cameraSurfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { cameraSurfaceTexture?.release() }
        cameraSurfaceTexture = null
        deleteAllPyramidFbos()
        if (cameraTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
        if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
        if (baseProgram != 0) GLES20.glDeleteProgram(baseProgram)
        if (downProgram != 0) GLES20.glDeleteProgram(downProgram)
        if (opticalDiscProgram != 0) GLES20.glDeleteProgram(opticalDiscProgram)
        if (compositeProgram != 0) GLES20.glDeleteProgram(compositeProgram)
        cameraTexId = 0
        maskTexId = 0
        baseProgram = 0
        downProgram = 0
        opticalDiscProgram = 0
        compositeProgram = 0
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
        private const val BASE_VS = """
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

        private const val BASE_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            varying vec2 vCamUv;
            void main() {
                gl_FragColor = vec4(texture2D(uCameraTex, vCamUv).rgb, 1.0);
            }
        """

        private const val QUAD_VS = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aTex;
            }
        """

        private const val KAWASE_DOWN_FS = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uHalfPixel;
            uniform float uOffset;
            varying vec2 vUv;

            void main() {
                vec2 d = uHalfPixel * uOffset;
                vec3 sum = texture2D(uTex, vUv).rgb * 4.0;
                sum += texture2D(uTex, clamp(vUv - d, vec2(0.001), vec2(0.999))).rgb;
                sum += texture2D(uTex, clamp(vUv + d, vec2(0.001), vec2(0.999))).rgb;
                sum += texture2D(uTex, clamp(vUv + vec2(d.x, -d.y), vec2(0.001), vec2(0.999))).rgb;
                sum += texture2D(uTex, clamp(vUv - vec2(d.x, -d.y), vec2(0.001), vec2(0.999))).rgb;
                gl_FragColor = vec4(sum * 0.125, 1.0);
            }
        """

        private const val OPTICAL_DISC_FS = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform sampler2D uMaskTex;
            uniform vec4 uCropScaleOffset;
            uniform vec2 uTexelRadius;
            uniform float uPresenceAlpha;
            uniform float uBloomGain;
            varying vec2 vUv;

            vec2 toMaskUv(vec2 uv) {
                vec2 cropped = uv * uCropScaleOffset.xy + uCropScaleOffset.zw;
                return vec2(cropped.x, 1.0 - cropped.y);
            }

            float sampleBgWeight(vec2 uv) {
                if (uPresenceAlpha <= 0.01) return 1.0;
                float fg = texture2D(uMaskTex, toMaskUv(uv)).r;
                float bg = 1.0 - smoothstep(0.14, 0.62, fg);
                return mix(1.0, bg, uPresenceAlpha);
            }

            void main() {
                // Optical Cat's-Eye mechanical vignetting compression toward frame corners
                vec2 edgeVec = vUv - vec2(0.5);
                float edgeR2 = dot(edgeVec, edgeVec);
                float radialSq = smoothstep(0.04, 0.50, edgeR2);
                vec2 radialDir = (edgeR2 > 0.0005) ? normalize(edgeVec) : vec2(1.0, 0.0);
                float catSqueeze = 1.0 - 0.34 * radialSq;

                vec3 sumLin = vec3(0.0);
                float sumW = 0.0;
                const float GOLDEN_ANGLE = 2.39996323;

                for (int i = 0; i < 24; i++) {
                    float fi = float(i);
                    float rNorm = sqrt((fi + 0.5) / 24.0);
                    float theta = fi * GOLDEN_ANGLE;
                    vec2 offset = vec2(cos(theta), sin(theta)) * rNorm;

                    // Compress tap along radial vector in frame corners for genuine prime-lens cat's-eye orbs
                    float radProj = dot(offset, radialDir);
                    vec2 shaped = offset - radialDir * radProj * (1.0 - catSqueeze);

                    vec2 suv = clamp(vUv + shaped * uTexelRadius, vec2(0.001), vec2(0.999));
                    float bgW = sampleBgWeight(suv);
                    if (bgW > 0.02) {
                        vec3 c = texture2D(uTex, suv).rgb;
                        vec3 lin = c * c;
                        float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                        if (lum > 0.36) {
                            lin *= (1.0 + (lum - 0.36) * uBloomGain);
                        }
                        // Slight prime-lens outer rim emphasis gives crisp circular specular orbs
                        float rimW = 0.88 + 0.24 * rNorm;
                        float w = bgW * rimW;
                        sumLin += lin * w;
                        sumW += w;
                    }
                }

                if (sumW > 0.02) {
                    vec3 avgLin = sumLin / sumW;
                    // Tone compress high specular orbs smoothly back to [0..1] gamma-encoded storage
                    vec3 mappedLin = avgLin / (1.0 + max(avgLin - 0.88, vec3(0.0)) * 0.45);
                    gl_FragColor = vec4(sqrt(clamp(mappedLin, 0.0, 1.0)), 1.0);
                } else {
                    gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);
                }
            }
        """

        private const val COMPOSITE_VS = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            varying vec2 vCamUv;
            varying vec2 vScreenUv;
            varying vec2 vMaskUv;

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
                vMaskUv = vec2(cropped.x, 1.0 - cropped.y);
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val COMPOSITE_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            uniform sampler2D uMidBlurTex;
            uniform sampler2D uFarBlurTex;
            uniform sampler2D uMaskTex;
            uniform float uLiveStrength;
            uniform float uPresenceAlpha;
            uniform vec2 uFocusGl;
            uniform float uViewAspect;
            uniform float uFocusTightness;
            uniform vec2 uTexelStep;

            varying vec2 vCamUv;
            varying vec2 vScreenUv;
            varying vec2 vMaskUv;

            void main() {
                vec3 sharp = texture2D(uCameraTex, vCamUv).rgb;
                if (uLiveStrength <= 0.01) {
                    gl_FragColor = vec4(sharp, 1.0);
                    return;
                }

                // Smooth optical AF focus field modulated dynamically by AF focus distance
                vec2 delta = (vScreenUv - uFocusGl) * vec2(uViewAspect, 0.78);
                float aboveBias = clamp((vScreenUv.y - uFocusGl.y) * 0.42, -0.05, 0.18);
                float afCoc = smoothstep(0.16 * uFocusTightness, 0.52 * uFocusTightness, length(delta) + aboveBias);

                float combinedCoc = afCoc * 0.80;
                if (uPresenceAlpha > 0.01) {
                    vec2 mask = texture2D(uMaskTex, vMaskUv).rg;
                    float bgMix = 1.0 - smoothstep(0.20, 0.80, mask.r);
                    float humanCoc = bgMix * (0.34 + 0.66 * mask.g);
                    combinedCoc = mix(combinedCoc, humanCoc, uPresenceAlpha);
                }

                float coc = clamp(combinedCoc * uLiveStrength, 0.0, 1.0);
                if (coc <= 0.08) {
                    // Subtle optical micro-clarity on focused subject / eyes without ringing
                    vec3 n0 = texture2D(uCameraTex, vCamUv + vec2(uTexelStep.x, 0.0)).rgb;
                    vec3 n1 = texture2D(uCameraTex, vCamUv - vec2(uTexelStep.x, 0.0)).rgb;
                    vec3 n2 = texture2D(uCameraTex, vCamUv + vec2(0.0, uTexelStep.y)).rgb;
                    vec3 n3 = texture2D(uCameraTex, vCamUv - vec2(0.0, uTexelStep.y)).rgb;
                    vec3 detail = sharp - 0.25 * (n0 + n1 + n2 + n3);
                    float clarityAmt = (1.0 - smoothstep(0.0, 0.08, coc)) * 0.16;
                    vec3 crisp = clamp(sharp + clamp(detail, vec3(-0.06), vec3(0.06)) * clarityAmt, 0.0, 1.0);
                    if (coc <= 0.008) {
                        gl_FragColor = vec4(crisp, 1.0);
                        return;
                    }
                    sharp = crisp;
                }

                vec3 midB = texture2D(uMidBlurTex, vScreenUv).rgb;
                vec3 farB = texture2D(uFarBlurTex, vScreenUv).rgb;

                // Blend in linear light so specular highlights remain luminous without dark grey halos
                vec3 linSharp = sharp * sharp;
                vec3 linMid = midB * midB;
                vec3 linFar = farB * farB;

                vec3 outLin;
                if (coc < 0.42) {
                    outLin = mix(linSharp, linMid, smoothstep(0.0, 0.42, coc));
                } else {
                    outLin = mix(linMid, linFar, smoothstep(0.42, 1.0, coc));
                }

                gl_FragColor = vec4(sqrt(clamp(outLin, 0.0, 1.0)), 1.0);
            }
        """
    }
}

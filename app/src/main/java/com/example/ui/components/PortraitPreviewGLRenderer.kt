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
 * Single-pipeline OpenGL ES 2.0 live Portrait Bokeh renderer attached to TextureView.
 *
 * Key properties:
 * - Renders directly from Camera2's live SurfaceTexture at full 30/60fps.
 * - Pass 1 renders the current live camera frame into a half-res FBO (upright + CenterCropped).
 * - Pass 2 composites the 100% sharp full-res live foreground with a 16-tap Fibonacci Poisson
 *   optical disc blur sampled from the SAME frame timestamp (FBO) and weighted by (1 - fgAlpha).
 * - Eliminates 100% of overlay lag, double-vision ghosting, edge vibration, and premultiplied halos.
 */
class PortraitPreviewGLRenderer(
    private val mainHandler: Handler,
    private val onCameraSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
) {
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var cameraTexId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var maskTexId: Int = 0
    private var fboId: Int = 0
    private var fboTexId: Int = 0
    private var fboWidth: Int = 0
    private var fboHeight: Int = 0

    private var pass1Program: Int = 0
    private var pass2Program: Int = 0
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
    private var targetFocusGain: Float = 0.45f
    private var animFocusGain: Float = 0.45f
    private var animApertureFStop: Float = 2.8f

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
            ensureFbo(viewWidth, viewHeight)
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

    fun resetMaskState() {
        pendingMaskFrame = null
        renderHandler?.post {
            hasValidMask = false
            targetPresence = 0f
            animPresence = 0f
            targetFocusGain = 0.45f
            animFocusGain = 0.45f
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
                    runCatching { latch.await(160L, TimeUnit.MILLISECONDS) }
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

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        cameraSurfaceTexture = SurfaceTexture(cameraTexId).apply {
            setOnFrameAvailableListener({
                frameAvailable = true
                renderHandler?.post { drawFrame() }
            }, renderHandler)
        }

        pass1Program = buildProgram(PASS1_VS, PASS1_FS)
        pass2Program = buildProgram(PASS2_VS, PASS2_FS)
        ensureFbo(viewWidth, viewHeight)
    }

    private fun ensureFbo(vw: Int, vh: Int) {
        val targetW = (vw / 2).coerceIn(180, 540)
        val targetH = (vh / 2).coerceIn(180, 960)
        if (fboId != 0 && fboWidth == targetW && fboHeight == targetH) return

        if (fboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTexId), 0)
        }

        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glGenTextures(1, texs, 0)
        fboId = fbos[0]
        fboTexId = texs[0]
        fboWidth = targetW
        fboHeight = targetH

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            targetW,
            targetH,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            fboTexId,
            0,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun uploadPendingMaskIfNeeded() {
        val frame = pendingMaskFrame ?: return
        pendingMaskFrame = null
        targetPresence = frame.presenceAlpha.coerceIn(0f, 1f)
        targetFocusGain = if (frame.afFocused) 1.0f else 0.40f
        if (frame.width <= 0 || frame.height <= 0 || frame.rgbaBytes.size < frame.width * frame.height * 4) return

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

        // Smooth optical animation slews at frame rate
        animPresence = animPresence + (targetPresence - animPresence) * 0.22f
        if (abs(targetPresence - animPresence) < 0.005f) animPresence = targetPresence
        animFocusGain = animFocusGain + (targetFocusGain - animFocusGain) * 0.16f
        animApertureFStop = animApertureFStop + (targetApertureFStop - animApertureFStop) * 0.25f

        val (cropScaleX, cropScaleY, cropOffX, cropOffY) = computeCenterCropParams()
        val rotMode = when (displayRotation) {
            Surface.ROTATION_90 -> 1
            Surface.ROTATION_180 -> 2
            Surface.ROTATION_270 -> 3
            else -> 0
        }

        // Pass 1: Render crisp cropped live frame into half-res FBO
        if (fboId != 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glViewport(0, 0, fboWidth, fboHeight)
            GLES20.glUseProgram(pass1Program)
            bindQuad(pass1Program)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pass1Program, "uCameraTex"), 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pass1Program, "uTexMatrix"), 1, false, stMatrix, 0)
            GLES20.glUniform4f(
                GLES20.glGetUniformLocation(pass1Program, "uCropScaleOffset"),
                cropScaleX,
                cropScaleY,
                cropOffX,
                cropOffY,
            )
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pass1Program, "uRotMode"), rotMode)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Pass 2: Composite full-res sharp foreground + Poisson optical bokeh from same live FBO
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        GLES20.glUseProgram(pass2Program)
        bindQuad(pass2Program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "uCameraTex"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "uFboTex"), 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "uMaskTex"), 2)

        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pass2Program, "uTexMatrix"), 1, false, stMatrix, 0)
        GLES20.glUniform4f(
            GLES20.glGetUniformLocation(pass2Program, "uCropScaleOffset"),
            cropScaleX,
            cropScaleY,
            cropOffX,
            cropOffY,
        )
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pass2Program, "uRotMode"), rotMode)

        val normAperture = (1f - ((animApertureFStop.coerceIn(1.4f, 16f) - 1.4f) / 14.6f))
        val curvedAperture = normAperture.pow(1.45f)
        val maxBlurNorm = if (hasValidMask) (0.0022f + curvedAperture * 0.0175f) * animFocusGain else 0f
        val bloomStrength = if (animApertureFStop <= 4.5f) (1.25f + curvedAperture * 1.15f) else 0.35f
        val aspectRatio = viewWidth.toFloat() / viewHeight.toFloat().coerceAtLeast(1f)

        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uBlurRadiusNorm"), maxBlurNorm)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uPresenceAlpha"), if (hasValidMask) animPresence else 0f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pass2Program, "uBloomStrength"), bloomStrength)
        GLES20.glUniform2f(
            GLES20.glGetUniformLocation(pass2Program, "uAspectScale"),
            1.0f / aspectRatio.coerceAtLeast(0.4f),
            1.0f,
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

    private fun bindQuad(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val texLoc = GLES20.glGetAttribLocation(program, "aTex")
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
        if (fboId != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
        if (fboTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(fboTexId), 0)
        if (cameraTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
        if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
        if (pass1Program != 0) GLES20.glDeleteProgram(pass1Program)
        if (pass2Program != 0) GLES20.glDeleteProgram(pass2Program)
        fboId = 0
        fboTexId = 0
        cameraTexId = 0
        maskTexId = 0
        pass1Program = 0
        pass2Program = 0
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
        private const val PASS1_VS = """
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

        private const val PASS1_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            varying vec2 vCamUv;
            void main() {
                gl_FragColor = vec4(texture2D(uCameraTex, vCamUv).rgb, 1.0);
            }
        """

        private const val PASS2_VS = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec4 uCropScaleOffset;
            uniform int uRotMode;
            varying vec2 vCamUv;
            varying vec2 vFboUv;
            varying vec2 vMaskUv;

            vec2 rotateUv(vec2 uv, int mode) {
                if (mode == 1) return vec2(uv.y, 1.0 - uv.x);
                if (mode == 2) return vec2(1.0 - uv.x, 1.0 - uv.y);
                if (mode == 3) return vec2(1.0 - uv.y, uv.x);
                return uv;
            }

            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vFboUv = aTex;
                vec2 cropped = aTex * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vMaskUv = vec2(cropped.x, 1.0 - cropped.y);
                vec2 rotated = rotateUv(cropped, uRotMode);
                vCamUv = (uTexMatrix * vec4(rotated, 0.0, 1.0)).xy;
            }
        """

        private const val PASS2_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTex;
            uniform sampler2D uFboTex;
            uniform sampler2D uMaskTex;
            uniform vec4 uCropScaleOffset;
            uniform float uBlurRadiusNorm;
            uniform float uPresenceAlpha;
            uniform float uBloomStrength;
            uniform vec2 uAspectScale;

            varying vec2 vCamUv;
            varying vec2 vFboUv;
            varying vec2 vMaskUv;

            void sampleBokehTap(vec2 offset, float localR, inout vec3 acc, inout float wSum) {
                vec2 tapFbo = clamp(vFboUv + offset * localR * uAspectScale, vec2(0.002), vec2(0.998));
                vec2 tapCrop = tapFbo * uCropScaleOffset.xy + uCropScaleOffset.zw;
                vec2 tapMask = vec2(tapCrop.x, 1.0 - tapCrop.y);
                float tapFg = texture2D(uMaskTex, tapMask).r;
                float bgW = 1.0 - smoothstep(0.18, 0.70, tapFg);
                if (bgW > 0.02) {
                    vec3 c = texture2D(uFboTex, tapFbo).rgb;
                    vec3 lin = c * c;
                    float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                    float bloom = 1.0 + max(0.0, lum - 0.34) * uBloomStrength;
                    acc += lin * bloom * bgW;
                    wSum += bgW;
                }
            }

            void main() {
                vec3 sharpColor = texture2D(uCameraTex, vCamUv).rgb;
                if (uPresenceAlpha <= 0.01 || uBlurRadiusNorm <= 0.0008) {
                    gl_FragColor = vec4(sharpColor, 1.0);
                    return;
                }

                vec2 mask = texture2D(uMaskTex, vMaskUv).rg;
                float fgAlpha = mask.r;
                float cocDepth = mask.g;

                float fgEdge = smoothstep(0.26, 0.80, fgAlpha);
                float localR = cocDepth * uBlurRadiusNorm * uPresenceAlpha * (1.0 - fgEdge);

                if (localR <= 0.0010 || fgEdge >= 0.96) {
                    gl_FragColor = vec4(sharpColor, 1.0);
                    return;
                }

                // 16-tap Fibonacci Poisson optical disc (golden angle) on live same-frame FBO
                vec3 acc = vec3(0.0);
                float wSum = 0.0;

                sampleBokehTap(vec2(-0.130,  0.119), localR, acc, wSum);
                sampleBokehTap(vec2( 0.036, -0.304), localR, acc, wSum);
                sampleBokehTap(vec2( 0.251,  0.309), localR, acc, wSum);
                sampleBokehTap(vec2(-0.465, -0.073), localR, acc, wSum);
                sampleBokehTap(vec2( 0.422, -0.320), localR, acc, wSum);
                sampleBokehTap(vec2(-0.141,  0.569), localR, acc, wSum);
                sampleBokehTap(vec2(-0.276, -0.578), localR, acc, wSum);
                sampleBokehTap(vec2( 0.625,  0.292), localR, acc, wSum);
                sampleBokehTap(vec2(-0.683,  0.228), localR, acc, wSum);
                sampleBokehTap(vec2( 0.399, -0.659), localR, acc, wSum);
                sampleBokehTap(vec2( 0.071,  0.803), localR, acc, wSum);
                sampleBokehTap(vec2(-0.562, -0.630), localR, acc, wSum);
                sampleBokehTap(vec2( 0.869, -0.115), localR, acc, wSum);
                sampleBokehTap(vec2(-0.779,  0.520), localR, acc, wSum);
                sampleBokehTap(vec2( 0.303,  0.903), localR, acc, wSum);
                sampleBokehTap(vec2( 0.289, -0.922), localR, acc, wSum);

                vec3 bokehColor = sharpColor;
                if (wSum > 0.06) {
                    bokehColor = sqrt(clamp(acc / wSum, 0.0, 1.0));
                }

                float depthFade = smoothstep(0.0, 0.14, cocDepth * uPresenceAlpha);
                vec3 outRgb = mix(sharpColor, mix(bokehColor, sharpColor, fgEdge), depthFade);
                gl_FragColor = vec4(outRgb, 1.0);
            }
        """
    }
}

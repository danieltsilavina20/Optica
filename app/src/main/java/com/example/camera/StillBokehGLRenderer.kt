package com.example.camera

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Offscreen OpenGL ES 3.0 FBO/PBuffer Optical Bokeh Renderer for high-resolution (up to 12 MP)
 * still captures and instant post-capture re-editing (f/1.4 to f/8.0 + tap-to-refocus).
 *
 * Pipeline:
 * 1) Uploads crisp source photo + RG8 alpha/depth segmentation mask.
 * 2) Pass 1 (1/2 res FBO): Pure-background isolation & multi-ring inward extrapolation so zero
 *    foreground skin/hair color ever leaks into background blur highlights.
 * 3) Pass 2 (1/2 res FBO): 40-tap Golden-Angle Optical Circle-of-Confusion (CoC) Disc shader
 *    with cat's-eye radial squeeze, specular bokeh highlight amplification, and filmic roll-off.
 * 4) Pass 3 (Full-res PBuffer): Composites crisp original foreground (alpha >= 0.80 untouched)
 *    with smooth organic edge transition, Subtle Summilux optical vignette, and readback to ARGB_8888.
 */
object StillBokehGLRenderer {

    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

    private data class FboTarget(
        val fboId: Int,
        val texId: Int,
        val width: Int,
        val height: Int,
    )

    fun renderOpticalBokeh(
        sharpBitmap: Bitmap,
        alphaMap: FloatArray,
        depthMap: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        lensProfile: PortraitOpticalLens,
        focusDistanceGain: Float,
    ): Bitmap? {
        if (sharpBitmap.isRecycled || sharpBitmap.width < 16 || sharpBitmap.height < 16) return null
        if (alphaMap.size < maskW * maskH || depthMap.size < maskW * maskH) return null

        return try {
            renderInternal(
                sharpBitmap = sharpBitmap,
                alphaMap = alphaMap,
                depthMap = depthMap,
                maskW = maskW,
                maskH = maskH,
                apertureFStop = apertureFStop,
                focusNormX = focusNormX,
                focusNormY = focusNormY,
                lensProfile = lensProfile,
                focusDistanceGain = focusDistanceGain,
            )
        } catch (t: Throwable) {
            Log.w("OpticaBokehGL", "renderOpticalBokeh failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun renderInternal(
        sharpBitmap: Bitmap,
        alphaMap: FloatArray,
        depthMap: FloatArray,
        maskW: Int,
        maskH: Int,
        apertureFStop: Float,
        focusNormX: Float,
        focusNormY: Float,
        lensProfile: PortraitOpticalLens,
        focusDistanceGain: Float,
    ): Bitmap? {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

        var sharpTexId = 0
        var maskTexId = 0
        var bgIsoFbo: FboTarget? = null
        var bgFillFbo: FboTarget? = null
        var nearBlurFbo: FboTarget? = null
        var discFbo: FboTarget? = null

        var isoProg = 0
        var fillProg = 0
        var discProg = 0
        var compProg = 0

        var workInput: Bitmap = sharpBitmap
        var recycledWorkInput = false

        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return null
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null

            val es3Config = chooseEglConfig(display, preferEs3 = true)
            val es2Config = es3Config ?: chooseEglConfig(display, preferEs3 = false) ?: return null

            var isEs3 = false
            if (es3Config != null) {
                val es3CtxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
                val ctx3 = EGL14.eglCreateContext(display, es3Config, EGL14.EGL_NO_CONTEXT, es3CtxAttribs, 0)
                if (ctx3 != EGL14.EGL_NO_CONTEXT) {
                    context = ctx3
                    isEs3 = true
                }
            }
            val activeConfig = if (isEs3) es3Config!! else es2Config
            if (context == EGL14.EGL_NO_CONTEXT) {
                val es2CtxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                context = EGL14.eglCreateContext(display, activeConfig, EGL14.EGL_NO_CONTEXT, es2CtxAttribs, 0)
            }
            if (context == EGL14.EGL_NO_CONTEXT) return null

            // Start with 1x1 PBuffer to query GL_MAX_TEXTURE_SIZE, then recreate target-sized PBuffer
            val tinyAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            pbuffer = EGL14.eglCreatePbufferSurface(display, activeConfig, tinyAttribs, 0)
            if (pbuffer == EGL14.EGL_NO_SURFACE) return null
            if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) return null

            val maxTexArr = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            val maxTex = maxTexArr[0].coerceIn(2048, 8192)

            // Guard against Adreno PBuffer + ByteBuffer.allocateDirect OOM (3x RGBA buffers!)
            val runtime = Runtime.getRuntime()
            val freeHeapBytes = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
            val heapCapLong = when {
                freeHeapBytes >= 240L * 1024L * 1024L -> 4096
                freeHeapBytes >= 140L * 1024L * 1024L -> 3264
                else -> 2560
            }
            val safeMaxDim = min(maxTex, heapCapLong)

            val srcW = sharpBitmap.width
            val srcH = sharpBitmap.height
            val maxDim = maxOf(srcW, srcH)
            if (maxDim > safeMaxDim) {
                val scale = safeMaxDim.toFloat() / maxDim.toFloat()
                val nw = (srcW * scale).roundToInt().coerceAtLeast(16)
                val nh = (srcH * scale).roundToInt().coerceAtLeast(16)
                workInput = Bitmap.createScaledBitmap(sharpBitmap, nw, nh, true)
                recycledWorkInput = workInput !== sharpBitmap
            }
            if (workInput.config != Bitmap.Config.ARGB_8888) {
                val converted = workInput.copy(Bitmap.Config.ARGB_8888, false) ?: return null
                if (recycledWorkInput) workInput.recycle()
                workInput = converted
                recycledWorkInput = true
            }

            val outW = workInput.width
            val outH = workInput.height

            // Recreate PBuffer at exact full output dimensions
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            val fullAttribs = intArrayOf(EGL14.EGL_WIDTH, outW, EGL14.EGL_HEIGHT, outH, EGL14.EGL_NONE)
            pbuffer = EGL14.eglCreatePbufferSurface(display, activeConfig, fullAttribs, 0)
            if (pbuffer == EGL14.EGL_NO_SURFACE) {
                Log.w("OpticaBokehGL", "eglCreatePbufferSurface(${outW}x${outH}) failed: err=0x${Integer.toHexString(EGL14.eglGetError())}")
                return null
            }
            if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                Log.w("OpticaBokehGL", "eglMakeCurrent(${outW}x${outH}) failed: err=0x${Integer.toHexString(EGL14.eglGetError())}")
                return null
            }

            val quadCoords = floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f,
            )
            val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(quadCoords).apply { position(0) }

            val texIds = IntArray(2)
            GLES20.glGenTextures(2, texIds, 0)
            sharpTexId = texIds[0]
            maskTexId = texIds[1]

            // Upload full-res sharp input
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sharpTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, workInput, 0)

            // Upload RG(BA) alpha + depth mask
            val maskBytes = ByteBuffer.allocateDirect(maskW * maskH * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until (maskW * maskH)) {
                maskBytes.put((alphaMap[i].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                maskBytes.put((depthMap[i].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                maskBytes.put(0)
                maskBytes.put(255.toByte())
            }
            maskBytes.position(0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, maskBytes,
            )

            // Higher-resolution optical bokeh buffers eliminate pixelation on high-res stills
            val workScale = min(0.5f, 2048f / maxOf(outW, outH).toFloat())
            val bw = (outW * workScale).roundToInt().coerceAtLeast(128)
            val bh = (outH * workScale).roundToInt().coerceAtLeast(128)

            bgIsoFbo = createFbo(bw, bh)
            bgFillFbo = createFbo(bw, bh)
            nearBlurFbo = createFbo(bw, bh)
            discFbo = createFbo(bw, bh)

            val vsSrc = if (isEs3) QUAD_VS_ES3 else QUAD_VS_ES2
            isoProg = buildProgram(vsSrc, if (isEs3) BG_ISO_FS_ES3 else BG_ISO_FS_ES2)
            fillProg = buildProgram(vsSrc, if (isEs3) BG_FILL_FS_ES3 else BG_FILL_FS_ES2)
            discProg = buildProgram(vsSrc, if (isEs3) DISC_BOKEH_FS_ES3 else DISC_BOKEH_FS_ES2)
            compProg = buildProgram(vsSrc, if (isEs3) COMPOSITE_FS_ES3 else COMPOSITE_FS_ES2)
            if (isoProg == 0 || fillProg == 0 || discProg == 0 || compProg == 0) return null

            val normAp = 1f - ((apertureFStop.coerceIn(1.4f, 8.0f) - 1.4f) / 6.6f)
            val curvedAp = normAp.pow(1.05f)
            val dofScale = (focusDistanceGain.coerceIn(0.75f, 1.32f) * lensProfile.bokehScale).coerceIn(0.72f, 1.55f)
            // Rich, unmistakable DSLR-grade Circle-of-Confusion radius calibrated for f/1.4..f/8.0
            val discRadiusPx = ((2.2f + curvedAp * 26.5f) * (bw / 768f).coerceIn(0.72f, 1.85f) * dofScale).coerceIn(1.8f, 48f)
            val bloomGain = if (apertureFStop <= 5.0f) 0.82f * (0.42f + 0.58f * curvedAp) else 0.16f
            val strength = (0.20f + 0.80f * (normAp * normAp * 0.35f + normAp * 0.65f)).coerceIn(0.20f, 1.0f)

            // Pass 1: Strict foreground-excluded pure background isolation
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgIsoFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(isoProg)
            bindQuad(isoProg, quadBuffer)
            bindTex(isoProg, "uSharpTex", 0, sharpTexId)
            bindTex(isoProg, "uMaskTex", 1, maskTexId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(isoProg, "uTexelStep"), 1f / bw, 1f / bh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2: Inward multi-ring pure-background extrapolation across subject interior
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgFillFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(fillProg)
            bindQuad(fillProg, quadBuffer)
            bindTex(fillProg, "uIsoTex", 0, bgIsoFbo.texId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(fillProg, "uTexelStep"), 1f / bw, 1f / bh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3a: Genuine mid-radius optical near-blur pass (eliminates unblurred halo seam!)
            val nearRadiusPx = (discRadiusPx * 0.36f).coerceIn(1.5f, 12.0f)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, nearBlurFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(discProg)
            bindQuad(discProg, quadBuffer)
            bindTex(discProg, "uBgTex", 0, bgFillFbo.texId)
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(discProg, "uTexelRadius"),
                nearRadiusPx / bw.toFloat(),
                nearRadiusPx / bh.toFloat(),
            )
            GLES20.glUniform1f(GLES20.glGetUniformLocation(discProg, "uBloomGain"), 0.0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3b: 64-tap Golden-Angle Optical Circle-of-Confusion Disc + highlight amplification
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, discFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(discProg)
            bindQuad(discProg, quadBuffer)
            bindTex(discProg, "uBgTex", 0, bgFillFbo.texId)
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(discProg, "uTexelRadius"),
                discRadiusPx / bw.toFloat(),
                discRadiusPx / bh.toFloat(),
            )
            GLES20.glUniform1f(GLES20.glGetUniformLocation(discProg, "uBloomGain"), bloomGain)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 4: Full-res composite onto PBuffer with smooth linear-light mid/far blur blend
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glUseProgram(compProg)
            bindQuad(compProg, quadBuffer)
            bindTex(compProg, "uSharpTex", 0, sharpTexId)
            bindTex(compProg, "uNearBlurTex", 1, nearBlurFbo.texId)
            bindTex(compProg, "uFarBlurTex", 2, discFbo.texId)
            bindTex(compProg, "uMaskTex", 3, maskTexId)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(compProg, "uStrength"), strength)
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(compProg, "uFocusUv"),
                focusNormX.coerceIn(0.08f, 0.92f),
                focusNormY.coerceIn(0.08f, 0.92f),
            )
            GLES20.glUniform1f(GLES20.glGetUniformLocation(compProg, "uAspect"), outW.toFloat() / outH.toFloat())
            GLES20.glUniform1f(GLES20.glGetUniformLocation(compProg, "uBgFloor"), lensProfile.bgFloor)
            GLES20.glUniform1f(
                GLES20.glGetUniformLocation(compProg, "uVignetteAmt"),
                lensProfile.vignetteStrength * (0.45f + 0.55f * curvedAp),
            )
            GLES20.glUniform2f(GLES20.glGetUniformLocation(compProg, "uSharpTexel"), 1f / outW, 1f / outH)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()

            // Read back RGBA bytes directly from PBuffer
            val pixelBuf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
            pixelBuf.rewind()
            val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            outBmp.copyPixelsFromBuffer(pixelBuf)
            outBmp
        } finally {
            if (recycledWorkInput && !workInput.isRecycled) workInput.recycle()
            if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) {
                runCatching {
                    deleteFbo(bgIsoFbo)
                    deleteFbo(bgFillFbo)
                    deleteFbo(nearBlurFbo)
                    deleteFbo(discFbo)
                    if (sharpTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(sharpTexId), 0)
                    if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
                    if (isoProg != 0) GLES20.glDeleteProgram(isoProg)
                    if (fillProg != 0) GLES20.glDeleteProgram(fillProg)
                    if (discProg != 0) GLES20.glDeleteProgram(discProg)
                    if (compProg != 0) GLES20.glDeleteProgram(compProg)
                }
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
    }

    private fun chooseEglConfig(display: EGLDisplay, preferEs3: Boolean): EGLConfig? {
        val renderType = if (preferEs3) {
            EGL14.EGL_OPENGL_ES2_BIT or EGL_OPENGL_ES3_BIT_KHR
        } else {
            EGL14.EGL_OPENGL_ES2_BIT
        }
        val attribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, renderType,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            return null
        }
        return configs[0]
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

    private fun bindQuad(program: Int, quadBuffer: FloatBuffer) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val texLoc = GLES20.glGetAttribLocation(program, "aTex")
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
    }

    private fun bindTex(program: Int, uniformName: String, unit: Int, texId: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, uniformName), unit)
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            Log.w("OpticaBokehGL", "Program link failed: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            Log.w("OpticaBokehGL", "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private const val QUAD_VS_ES3 = """#version 300 es
        in vec2 aPos;
        in vec2 aTex;
        out vec2 vUv;
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vUv = aTex;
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

    private const val BG_ISO_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uSharpTex;
        uniform sampler2D uMaskTex;
        uniform vec2 uTexelStep;
        in vec2 vUv;
        out vec4 fragColor;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 c0 = texture(uSharpTex, vUv).rgb;
            float fg0 = texture(uMaskTex, vUv).r;
            float bgW0 = 1.0 - smoothstep(0.22, 0.68, fg0);
            if (bgW0 >= 0.96) {
                fragColor = vec4(c0, 1.0);
                return;
            }
            vec3 sumLin = toLinear(c0) * bgW0;
            float sumW = bgW0;
            for (int i = 0; i < 8; i++) {
                float ang = float(i) * 0.78539816;
                vec2 dir = vec2(cos(ang), sin(ang));
                vec2 uv1 = clamp(vUv + dir * uTexelStep * 2.5, vec2(0.001), vec2(0.999));
                float w1 = 1.0 - smoothstep(0.22, 0.68, texture(uMaskTex, uv1).r);
                if (w1 > 0.02) {
                    sumLin += toLinear(texture(uSharpTex, uv1).rgb) * w1;
                    sumW += w1;
                }
                vec2 uv2 = clamp(vUv + dir * uTexelStep * 7.0, vec2(0.001), vec2(0.999));
                float w2 = (1.0 - smoothstep(0.22, 0.68, texture(uMaskTex, uv2).r)) * 0.72;
                if (w2 > 0.02) {
                    sumLin += toLinear(texture(uSharpTex, uv2).rgb) * w2;
                    sumW += w2;
                }
                vec2 uv3 = clamp(vUv + dir * uTexelStep * 16.0, vec2(0.001), vec2(0.999));
                float w3 = (1.0 - smoothstep(0.22, 0.68, texture(uMaskTex, uv3).r)) * 0.40;
                if (w3 > 0.02) {
                    sumLin += toLinear(texture(uSharpTex, uv3).rgb) * w3;
                    sumW += w3;
                }
            }
            if (sumW > 0.02) {
                fragColor = vec4(toSrgb(clamp(sumLin / sumW, 0.0, 1.0)), 1.0);
            } else {
                fragColor = vec4(c0, 0.0);
            }
        }
    """

    private const val BG_ISO_FS_ES2 = """
        precision highp float;
        uniform sampler2D uSharpTex;
        uniform sampler2D uMaskTex;
        uniform vec2 uTexelStep;
        varying vec2 vUv;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 c0 = texture2D(uSharpTex, vUv).rgb;
            float fg0 = texture2D(uMaskTex, vUv).r;
            float bgW0 = 1.0 - smoothstep(0.22, 0.68, fg0);
            if (bgW0 >= 0.96) {
                gl_FragColor = vec4(c0, 1.0);
                return;
            }
            vec3 sumLin = toLinear(c0) * bgW0;
            float sumW = bgW0;
            for (int i = 0; i < 8; i++) {
                float ang = float(i) * 0.78539816;
                vec2 dir = vec2(cos(ang), sin(ang));
                vec2 uv1 = clamp(vUv + dir * uTexelStep * 2.5, vec2(0.001), vec2(0.999));
                float w1 = 1.0 - smoothstep(0.22, 0.68, texture2D(uMaskTex, uv1).r);
                if (w1 > 0.02) {
                    sumLin += toLinear(texture2D(uSharpTex, uv1).rgb) * w1;
                    sumW += w1;
                }
                vec2 uv2 = clamp(vUv + dir * uTexelStep * 7.0, vec2(0.001), vec2(0.999));
                float w2 = (1.0 - smoothstep(0.22, 0.68, texture2D(uMaskTex, uv2).r)) * 0.72;
                if (w2 > 0.02) {
                    sumLin += toLinear(texture2D(uSharpTex, uv2).rgb) * w2;
                    sumW += w2;
                }
                vec2 uv3 = clamp(vUv + dir * uTexelStep * 16.0, vec2(0.001), vec2(0.999));
                float w3 = (1.0 - smoothstep(0.22, 0.68, texture2D(uMaskTex, uv3).r)) * 0.40;
                if (w3 > 0.02) {
                    sumLin += toLinear(texture2D(uSharpTex, uv3).rgb) * w3;
                    sumW += w3;
                }
            }
            if (sumW > 0.02) {
                gl_FragColor = vec4(toSrgb(clamp(sumLin / sumW, 0.0, 1.0)), 1.0);
            } else {
                gl_FragColor = vec4(c0, 0.0);
            }
        }
    """

    private const val BG_FILL_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uIsoTex;
        uniform vec2 uTexelStep;
        in vec2 vUv;
        out vec4 fragColor;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec4 c0 = texture(uIsoTex, vUv);
            if (c0.a >= 0.92) {
                fragColor = vec4(c0.rgb, 1.0);
                return;
            }
            vec3 accLin = toLinear(c0.rgb) * c0.a;
            float wSum = c0.a;
            for (int r = 1; r <= 4; r++) {
                float rad = (r == 1) ? 6.0 : (r == 2) ? 14.0 : (r == 3) ? 28.0 : 44.0;
                float ringW = 1.0 / (1.0 + rad * 0.08);
                for (int i = 0; i < 8; i++) {
                    float ang = float(i) * 0.78539816 + float(r) * 0.39;
                    vec2 suv = clamp(vUv + vec2(cos(ang), sin(ang)) * uTexelStep * rad, vec2(0.001), vec2(0.999));
                    vec4 s = texture(uIsoTex, suv);
                    float w = s.a * ringW;
                    accLin += toLinear(s.rgb) * w;
                    wSum += w;
                }
            }
            fragColor = (wSum > 0.002) ? vec4(toSrgb(clamp(accLin / wSum, 0.0, 1.0)), 1.0) : vec4(c0.rgb, 1.0);
        }
    """

    private const val BG_FILL_FS_ES2 = """
        precision highp float;
        uniform sampler2D uIsoTex;
        uniform vec2 uTexelStep;
        varying vec2 vUv;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec4 c0 = texture2D(uIsoTex, vUv);
            if (c0.a >= 0.92) {
                gl_FragColor = vec4(c0.rgb, 1.0);
                return;
            }
            vec3 accLin = toLinear(c0.rgb) * c0.a;
            float wSum = c0.a;
            for (int r = 1; r <= 4; r++) {
                float rad = (r == 1) ? 6.0 : (r == 2) ? 14.0 : (r == 3) ? 28.0 : 44.0;
                float ringW = 1.0 / (1.0 + rad * 0.08);
                for (int i = 0; i < 8; i++) {
                    float ang = float(i) * 0.78539816 + float(r) * 0.39;
                    vec2 suv = clamp(vUv + vec2(cos(ang), sin(ang)) * uTexelStep * rad, vec2(0.001), vec2(0.999));
                    vec4 s = texture2D(uIsoTex, suv);
                    float w = s.a * ringW;
                    accLin += toLinear(s.rgb) * w;
                    wSum += w;
                }
            }
            gl_FragColor = (wSum > 0.002) ? vec4(toSrgb(clamp(accLin / wSum, 0.0, 1.0)), 1.0) : vec4(c0.rgb, 1.0);
        }
    """

    private const val DISC_BOKEH_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uBgTex;
        uniform vec2 uTexelRadius;
        uniform float uBloomGain;
        in vec2 vUv;
        out vec4 fragColor;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec2 edgeVec = vUv - vec2(0.5);
            float edgeR2 = dot(edgeVec, edgeVec);
            float radialSq = smoothstep(0.05, 0.48, edgeR2);
            vec2 radialDir = (edgeR2 > 0.0005) ? normalize(edgeVec) : vec2(1.0, 0.0);
            float catSqueeze = 1.0 - 0.24 * radialSq;

            vec3 sumLin = vec3(0.0);
            float sumW = 0.0;
            const float GOLDEN_ANGLE = 2.39996323;

            for (int i = 0; i < 64; i++) {
                float fi = float(i);
                float rNorm = sqrt((fi + 0.5) / 64.0);
                float theta = fi * GOLDEN_ANGLE;
                vec2 offset = vec2(cos(theta), sin(theta)) * rNorm;
                float radProj = dot(offset, radialDir);
                vec2 shaped = offset - radialDir * radProj * (1.0 - catSqueeze);

                vec2 suv = clamp(vUv + shaped * uTexelRadius, vec2(0.001), vec2(0.999));
                vec3 lin = toLinear(texture(uBgTex, suv).rgb);
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                if (lum > 0.52) {
                    lin *= (1.0 + (lum - 0.52) * uBloomGain);
                }
                float rimW = 0.90 + 0.18 * rNorm;
                sumLin += lin * rimW;
                sumW += rimW;
            }
            vec3 avgLin = sumLin / max(sumW, 0.001);
            // Hue-preserving luminance shoulder prevents blown-out color splattering
            float outLum = dot(avgLin, vec3(0.2126, 0.7152, 0.0722));
            float shoulder = outLum / (1.0 + max(outLum - 0.72, 0.0) * 0.65);
            vec3 mapped = (outLum > 0.0001) ? avgLin * (shoulder / outLum) : avgLin;
            fragColor = vec4(toSrgb(clamp(mapped, 0.0, 1.0)), 1.0);
        }
    """

    private const val DISC_BOKEH_FS_ES2 = """
        precision highp float;
        uniform sampler2D uBgTex;
        uniform vec2 uTexelRadius;
        uniform float uBloomGain;
        varying vec2 vUv;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec2 edgeVec = vUv - vec2(0.5);
            float edgeR2 = dot(edgeVec, edgeVec);
            float radialSq = smoothstep(0.05, 0.48, edgeR2);
            vec2 radialDir = (edgeR2 > 0.0005) ? normalize(edgeVec) : vec2(1.0, 0.0);
            float catSqueeze = 1.0 - 0.24 * radialSq;

            vec3 sumLin = vec3(0.0);
            float sumW = 0.0;
            const float GOLDEN_ANGLE = 2.39996323;

            for (int i = 0; i < 64; i++) {
                float fi = float(i);
                float rNorm = sqrt((fi + 0.5) / 64.0);
                float theta = fi * GOLDEN_ANGLE;
                vec2 offset = vec2(cos(theta), sin(theta)) * rNorm;
                float radProj = dot(offset, radialDir);
                vec2 shaped = offset - radialDir * radProj * (1.0 - catSqueeze);

                vec2 suv = clamp(vUv + shaped * uTexelRadius, vec2(0.001), vec2(0.999));
                vec3 lin = toLinear(texture2D(uBgTex, suv).rgb);
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                if (lum > 0.52) {
                    lin *= (1.0 + (lum - 0.52) * uBloomGain);
                }
                float rimW = 0.90 + 0.18 * rNorm;
                sumLin += lin * rimW;
                sumW += rimW;
            }
            vec3 avgLin = sumLin / max(sumW, 0.001);
            float outLum = dot(avgLin, vec3(0.2126, 0.7152, 0.0722));
            float shoulder = outLum / (1.0 + max(outLum - 0.72, 0.0) * 0.65);
            vec3 mapped = (outLum > 0.0001) ? avgLin * (shoulder / outLum) : avgLin;
            gl_FragColor = vec4(toSrgb(clamp(mapped, 0.0, 1.0)), 1.0);
        }
    """

    private const val COMPOSITE_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uSharpTex;
        uniform sampler2D uNearBlurTex;
        uniform sampler2D uFarBlurTex;
        uniform sampler2D uMaskTex;
        uniform float uStrength;
        uniform vec2 uFocusUv;
        uniform float uAspect;
        uniform float uBgFloor;
        uniform float uVignetteAmt;
        uniform vec2 uSharpTexel;
        in vec2 vUv;
        out vec4 fragColor;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 sharp = texture(uSharpTex, vUv).rgb;
            vec2 mask = texture(uMaskTex, vUv).rg;

            // Halo-free subject-only luminance micro-clarity on solid subject core
            float fgCore = smoothstep(0.76, 0.96, mask.r);
            if (fgCore > 0.01) {
                float l0 = dot(sharp, vec3(0.2126, 0.7152, 0.0722));
                float lN = dot(texture(uSharpTex, clamp(vUv + vec2(0.0, -uSharpTexel.y), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lS = dot(texture(uSharpTex, clamp(vUv + vec2(0.0, uSharpTexel.y), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lE = dot(texture(uSharpTex, clamp(vUv + vec2(uSharpTexel.x, 0.0), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lW = dot(texture(uSharpTex, clamp(vUv + vec2(-uSharpTexel.x, 0.0), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float hp = clamp(l0 - 0.25 * (lN + lS + lE + lW), -0.075, 0.075);
                sharp = clamp(sharp + vec3(hp * 0.40 * fgCore), 0.0, 1.0);
            }

            float bgMix = 1.0 - smoothstep(0.14, 0.84, mask.r);
            float focusDist = smoothstep(0.0, 0.62, length((vUv - uFocusUv) * vec2(uAspect * 0.68, 0.85)));
            float depthRamp = clamp(max(mask.g, uBgFloor) * 0.94 + focusDist * 0.14, 0.0, 1.0);
            float coc = clamp(bgMix * smoothstep(0.01, 0.88, depthRamp) * uStrength, 0.0, 1.0);

            vec3 linSharp = toLinear(sharp);
            vec3 outLin;
            if (coc <= 0.008) {
                outLin = linSharp;
            } else {
                vec3 linNear = toLinear(texture(uNearBlurTex, vUv).rgb);
                vec3 linFar = toLinear(texture(uFarBlurTex, vUv).rgb);

                float nearT = smoothstep(0.008, 0.34, coc);
                float farT = smoothstep(0.22, 0.86, coc);
                vec3 stage1 = mix(linSharp, linNear, nearT);
                outLin = mix(stage1, linFar, farT);
            }

            // Apply Summilux optical vignette uniformly across the whole image (no contour pop seam)
            vec2 vCenter = (vUv - vec2(0.5)) * 2.0;
            float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.16);
            outLin *= vig;
            fragColor = vec4(toSrgb(clamp(outLin, 0.0, 1.0)), 1.0);
        }
    """

    private const val COMPOSITE_FS_ES2 = """
        precision highp float;
        uniform sampler2D uSharpTex;
        uniform sampler2D uNearBlurTex;
        uniform sampler2D uFarBlurTex;
        uniform sampler2D uMaskTex;
        uniform float uStrength;
        uniform vec2 uFocusUv;
        uniform float uAspect;
        uniform float uBgFloor;
        uniform float uVignetteAmt;
        uniform vec2 uSharpTexel;
        varying vec2 vUv;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 sharp = texture2D(uSharpTex, vUv).rgb;
            vec2 mask = texture2D(uMaskTex, vUv).rg;

            float fgCore = smoothstep(0.76, 0.96, mask.r);
            if (fgCore > 0.01) {
                float l0 = dot(sharp, vec3(0.2126, 0.7152, 0.0722));
                float lN = dot(texture2D(uSharpTex, clamp(vUv + vec2(0.0, -uSharpTexel.y), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lS = dot(texture2D(uSharpTex, clamp(vUv + vec2(0.0, uSharpTexel.y), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lE = dot(texture2D(uSharpTex, clamp(vUv + vec2(uSharpTexel.x, 0.0), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float lW = dot(texture2D(uSharpTex, clamp(vUv + vec2(-uSharpTexel.x, 0.0), vec2(0.001), vec2(0.999))).rgb, vec3(0.2126, 0.7152, 0.0722));
                float hp = clamp(l0 - 0.25 * (lN + lS + lE + lW), -0.075, 0.075);
                sharp = clamp(sharp + vec3(hp * 0.40 * fgCore), 0.0, 1.0);
            }

            float bgMix = 1.0 - smoothstep(0.14, 0.84, mask.r);
            float focusDist = smoothstep(0.0, 0.62, length((vUv - uFocusUv) * vec2(uAspect * 0.68, 0.85)));
            float depthRamp = clamp(max(mask.g, uBgFloor) * 0.94 + focusDist * 0.14, 0.0, 1.0);
            float coc = clamp(bgMix * smoothstep(0.01, 0.88, depthRamp) * uStrength, 0.0, 1.0);

            vec3 linSharp = toLinear(sharp);
            vec3 outLin;
            if (coc <= 0.008) {
                outLin = linSharp;
            } else {
                vec3 linNear = toLinear(texture2D(uNearBlurTex, vUv).rgb);
                vec3 linFar = toLinear(texture2D(uFarBlurTex, vUv).rgb);

                float nearT = smoothstep(0.008, 0.34, coc);
                float farT = smoothstep(0.22, 0.86, coc);
                vec3 stage1 = mix(linSharp, linNear, nearT);
                outLin = mix(stage1, linFar, farT);
            }

            vec2 vCenter = (vUv - vec2(0.5)) * 2.0;
            float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.16);
            outLin *= vig;
            gl_FragColor = vec4(toSrgb(clamp(outLin, 0.0, 1.0)), 1.0);
        }
    """
}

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
        var bgDown1Fbo: FboTarget? = null
        var bgDown2Fbo: FboTarget? = null
        var bgDown3Fbo: FboTarget? = null
        var bgFillFbo: FboTarget? = null
        var nearBlurFbo: FboTarget? = null
        var discFbo: FboTarget? = null

        var isoProg = 0
        var downProg = 0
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

            // Smooth optical bokeh buffers with premultiplied multi-scale pull-push background pyramid
            val workScale = min(0.5f, 1600f / maxOf(outW, outH).toFloat())
            val bw = (outW * workScale).roundToInt().coerceAtLeast(128)
            val bh = (outH * workScale).roundToInt().coerceAtLeast(128)
            val w2 = (bw / 2).coerceAtLeast(64)
            val h2 = (bh / 2).coerceAtLeast(64)
            val w4 = (w2 / 2).coerceAtLeast(32)
            val h4 = (h2 / 2).coerceAtLeast(32)
            val w8 = (w4 / 2).coerceAtLeast(16)
            val h8 = (h4 / 2).coerceAtLeast(16)

            bgIsoFbo = createFbo(bw, bh)
            bgDown1Fbo = createFbo(w2, h2)
            bgDown2Fbo = createFbo(w4, h4)
            bgDown3Fbo = createFbo(w8, h8)
            bgFillFbo = createFbo(bw, bh)
            nearBlurFbo = createFbo(bw, bh)
            discFbo = createFbo(bw, bh)

            val vsSrc = if (isEs3) QUAD_VS_ES3 else QUAD_VS_ES2
            isoProg = buildProgram(vsSrc, if (isEs3) BG_ISO_FS_ES3 else BG_ISO_FS_ES2)
            downProg = buildProgram(vsSrc, if (isEs3) PREMULT_BLUR_FS_ES3 else PREMULT_BLUR_FS_ES2)
            fillProg = buildProgram(vsSrc, if (isEs3) BG_FILL_FS_ES3 else BG_FILL_FS_ES2)
            discProg = buildProgram(vsSrc, if (isEs3) DISC_BOKEH_FS_ES3 else DISC_BOKEH_FS_ES2)
            compProg = buildProgram(vsSrc, if (isEs3) COMPOSITE_FS_ES3 else COMPOSITE_FS_ES2)
            if (isoProg == 0 || downProg == 0 || fillProg == 0 || discProg == 0 || compProg == 0) return null

            val normAp = 1f - ((apertureFStop.coerceIn(1.4f, 8.0f) - 1.4f) / 6.6f)
            val curvedAp = normAp.pow(1.08f)
            val dofScale = (focusDistanceGain.coerceIn(0.72f, 1.30f) * lensProfile.bokehScale).coerceIn(0.65f, 1.42f)
            val discRadiusPx = ((2.0f + curvedAp * 19.5f) * (bw / 768f).coerceIn(0.75f, 1.65f) * dofScale).coerceIn(1.8f, 38f)
            val bloomGain = if (apertureFStop <= 4.5f) 2.10f * (0.35f + 0.65f * curvedAp) else 0.30f
            val strength = (0.18f + 0.72f * (normAp * normAp * 0.35f + normAp * 0.65f)).coerceIn(0.14f, 0.90f)

            // Pass 1: Strict conservative foreground exclusion (1-texel erosion): 0% subject color enters pyramid
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgIsoFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(isoProg)
            bindQuad(isoProg, quadBuffer)
            bindTex(isoProg, "uSharpTex", 0, sharpTexId)
            bindTex(isoProg, "uMaskTex", 1, maskTexId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(isoProg, "uTexelStep"), 1.0f / bw, 1.0f / bh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2a/2b/2c: Smooth premultiplied Gaussian pyramid downsample (1/2 -> 1/4 -> 1/8 -> 1/16)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgDown1Fbo.fboId)
            GLES20.glViewport(0, 0, w2, h2)
            GLES20.glUseProgram(downProg)
            bindQuad(downProg, quadBuffer)
            bindTex(downProg, "uTex", 0, bgIsoFbo.texId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(downProg, "uStep"), 1.5f / bw, 1.5f / bh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgDown2Fbo.fboId)
            GLES20.glViewport(0, 0, w4, h4)
            GLES20.glUseProgram(downProg)
            bindQuad(downProg, quadBuffer)
            bindTex(downProg, "uTex", 0, bgDown1Fbo.texId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(downProg, "uStep"), 2.0f / w2, 2.0f / h2)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgDown3Fbo.fboId)
            GLES20.glViewport(0, 0, w8, h8)
            GLES20.glUseProgram(downProg)
            bindQuad(downProg, quadBuffer)
            bindTex(downProg, "uTex", 0, bgDown2Fbo.texId)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(downProg, "uStep"), 2.0f / w4, 2.0f / h4)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2d: Pure 4-level hierarchical pull-push (p3 -> p2 -> p1 -> p0);
            // uSharpTex enters strictly where p0.a >= 0.90 (100% pure unoccluded background!)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bgFillFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            GLES20.glUseProgram(fillProg)
            bindQuad(fillProg, quadBuffer)
            bindTex(fillProg, "uIso0", 0, bgIsoFbo.texId)
            bindTex(fillProg, "uIso1", 1, bgDown1Fbo.texId)
            bindTex(fillProg, "uIso2", 2, bgDown2Fbo.texId)
            bindTex(fillProg, "uIso3", 3, bgDown3Fbo.texId)
            bindTex(fillProg, "uSharpTex", 4, sharpTexId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 3a: Smooth mid-radius optical near-blur pass
            val nearRadiusPx = (discRadiusPx * 0.38f).coerceIn(1.5f, 11.0f)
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

            // Pass 3b: 64-tap Golden-Angle Optical Circle-of-Confusion Disc + gentle specular bloom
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

            // Pass 4: Full-res composite onto PBuffer with seamless feathered linear-light CoC blend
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
                    deleteFbo(bgDown1Fbo)
                    deleteFbo(bgDown2Fbo)
                    deleteFbo(bgDown3Fbo)
                    deleteFbo(bgFillFbo)
                    deleteFbo(nearBlurFbo)
                    deleteFbo(discFbo)
                    if (sharpTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(sharpTexId), 0)
                    if (maskTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTexId), 0)
                    if (isoProg != 0) GLES20.glDeleteProgram(isoProg)
                    if (downProg != 0) GLES20.glDeleteProgram(downProg)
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

        void main() {
            vec3 c0 = texture(uSharpTex, vUv).rgb;
            // Strict conservative foreground exclusion (4-neighbor max erosion):
            // 0% skin/hair/clothing color leaks into the background bokeh pyramid.
            float fg0 = texture(uMaskTex, vUv).r;
            float fgL = texture(uMaskTex, clamp(vUv - vec2(uTexelStep.x, 0.0), vec2(0.001), vec2(0.999))).r;
            float fgR = texture(uMaskTex, clamp(vUv + vec2(uTexelStep.x, 0.0), vec2(0.001), vec2(0.999))).r;
            float fgU = texture(uMaskTex, clamp(vUv + vec2(0.0, uTexelStep.y), vec2(0.001), vec2(0.999))).r;
            float fgD = texture(uMaskTex, clamp(vUv - vec2(0.0, uTexelStep.y), vec2(0.001), vec2(0.999))).r;
            float fgMax = max(fg0, max(max(fgL, fgR), max(fgU, fgD)));
            float bgW = 1.0 - smoothstep(0.02, 0.22, fgMax);
            fragColor = vec4(c0 * bgW, bgW);
        }
    """

    private const val BG_ISO_FS_ES2 = """
        precision highp float;
        uniform sampler2D uSharpTex;
        uniform sampler2D uMaskTex;
        uniform vec2 uTexelStep;
        varying vec2 vUv;

        void main() {
            vec3 c0 = texture2D(uSharpTex, vUv).rgb;
            float fg0 = texture2D(uMaskTex, vUv).r;
            float fgL = texture2D(uMaskTex, clamp(vUv - vec2(uTexelStep.x, 0.0), vec2(0.001), vec2(0.999))).r;
            float fgR = texture2D(uMaskTex, clamp(vUv + vec2(uTexelStep.x, 0.0), vec2(0.001), vec2(0.999))).r;
            float fgU = texture2D(uMaskTex, clamp(vUv + vec2(0.0, uTexelStep.y), vec2(0.001), vec2(0.999))).r;
            float fgD = texture2D(uMaskTex, clamp(vUv - vec2(0.0, uTexelStep.y), vec2(0.001), vec2(0.999))).r;
            float fgMax = max(fg0, max(max(fgL, fgR), max(fgU, fgD)));
            float bgW = 1.0 - smoothstep(0.02, 0.22, fgMax);
            gl_FragColor = vec4(c0 * bgW, bgW);
        }
    """

    private const val PREMULT_BLUR_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uTex;
        uniform vec2 uStep;
        in vec2 vUv;
        out vec4 fragColor;

        void main() {
            // Smooth 9-tap Gaussian tent filter in premultiplied space (zero discrete ring blotches)
            vec4 sum = texture(uTex, vUv) * 4.0;
            sum += texture(uTex, clamp(vUv + vec2( uStep.x,  0.0), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture(uTex, clamp(vUv + vec2(-uStep.x,  0.0), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture(uTex, clamp(vUv + vec2( 0.0,  uStep.y), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture(uTex, clamp(vUv + vec2( 0.0, -uStep.y), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture(uTex, clamp(vUv + vec2( uStep.x,  uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture(uTex, clamp(vUv + vec2(-uStep.x,  uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture(uTex, clamp(vUv + vec2( uStep.x, -uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture(uTex, clamp(vUv + vec2(-uStep.x, -uStep.y), vec2(0.001), vec2(0.999)));
            fragColor = sum * 0.0625;
        }
    """

    private const val PREMULT_BLUR_FS_ES2 = """
        precision highp float;
        uniform sampler2D uTex;
        uniform vec2 uStep;
        varying vec2 vUv;

        void main() {
            vec4 sum = texture2D(uTex, vUv) * 4.0;
            sum += texture2D(uTex, clamp(vUv + vec2( uStep.x,  0.0), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture2D(uTex, clamp(vUv + vec2(-uStep.x,  0.0), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture2D(uTex, clamp(vUv + vec2( 0.0,  uStep.y), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture2D(uTex, clamp(vUv + vec2( 0.0, -uStep.y), vec2(0.001), vec2(0.999))) * 2.0;
            sum += texture2D(uTex, clamp(vUv + vec2( uStep.x,  uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture2D(uTex, clamp(vUv + vec2(-uStep.x,  uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture2D(uTex, clamp(vUv + vec2( uStep.x, -uStep.y), vec2(0.001), vec2(0.999)));
            sum += texture2D(uTex, clamp(vUv + vec2(-uStep.x, -uStep.y), vec2(0.001), vec2(0.999)));
            gl_FragColor = sum * 0.0625;
        }
    """

    private const val BG_FILL_FS_ES3 = """#version 300 es
        precision highp float;
        uniform sampler2D uIso0;
        uniform sampler2D uIso1;
        uniform sampler2D uIso2;
        uniform sampler2D uIso3;
        uniform sampler2D uSharpTex;
        in vec2 vUv;
        out vec4 fragColor;

        void main() {
            vec4 p0 = texture(uIso0, vUv);
            vec4 p1 = texture(uIso1, vUv);
            vec4 p2 = texture(uIso2, vUv);
            vec4 p3 = texture(uIso3, vUv);
            vec3 sharp = texture(uSharpTex, vUv).rgb;

            // Pure 4-level hierarchical pull-push (p3 -> p2 -> p1 -> p0):
            // NEVER mix sharp pixels back inside occluded/halo regions (p0.a < 0.90).
            vec3 fill3 = (p3.a > 0.004) ? clamp(p3.rgb / p3.a, 0.0, 1.0) : vec3(0.5);
            vec3 fill2 = (p2.a > 0.012) ? mix(fill3, clamp(p2.rgb / p2.a, 0.0, 1.0), smoothstep(0.012, 0.42, p2.a)) : fill3;
            vec3 fill1 = (p1.a > 0.020) ? mix(fill2, clamp(p1.rgb / p1.a, 0.0, 1.0), smoothstep(0.020, 0.48, p1.a)) : fill2;
            vec3 outRgb = mix(fill1, sharp, smoothstep(0.90, 0.99, p0.a));
            fragColor = vec4(outRgb, 1.0);
        }
    """

    private const val BG_FILL_FS_ES2 = """
        precision highp float;
        uniform sampler2D uIso0;
        uniform sampler2D uIso1;
        uniform sampler2D uIso2;
        uniform sampler2D uIso3;
        uniform sampler2D uSharpTex;
        varying vec2 vUv;

        void main() {
            vec4 p0 = texture2D(uIso0, vUv);
            vec4 p1 = texture2D(uIso1, vUv);
            vec4 p2 = texture2D(uIso2, vUv);
            vec4 p3 = texture2D(uIso3, vUv);
            vec3 sharp = texture2D(uSharpTex, vUv).rgb;

            vec3 fill3 = (p3.a > 0.004) ? clamp(p3.rgb / p3.a, 0.0, 1.0) : vec3(0.5);
            vec3 fill2 = (p2.a > 0.012) ? mix(fill3, clamp(p2.rgb / p2.a, 0.0, 1.0), smoothstep(0.012, 0.42, p2.a)) : fill3;
            vec3 fill1 = (p1.a > 0.020) ? mix(fill2, clamp(p1.rgb / p1.a, 0.0, 1.0), smoothstep(0.020, 0.48, p1.a)) : fill2;
            vec3 outRgb = mix(fill1, sharp, smoothstep(0.90, 0.99, p0.a));
            gl_FragColor = vec4(outRgb, 1.0);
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
            float radialSq = smoothstep(0.05, 0.46, edgeR2);
            vec2 radialDir = (edgeR2 > 0.0005) ? normalize(edgeVec) : vec2(1.0, 0.0);
            float catSqueeze = 1.0 - 0.26 * radialSq;

            vec3 sumLin = vec3(0.0);
            float sumW = 0.0;
            const float GOLDEN_ANGLE = 2.39996323;

            for (int i = 0; i < 80; i++) {
                float fi = float(i);
                float rNorm = sqrt((fi + 0.5) / 80.0);
                float theta = fi * GOLDEN_ANGLE;
                vec2 offset = vec2(cos(theta), sin(theta)) * rNorm;
                float radProj = dot(offset, radialDir);
                vec2 shaped = offset - radialDir * radProj * (1.0 - catSqueeze);

                vec2 suv = clamp(vUv + shaped * uTexelRadius, vec2(0.001), vec2(0.999));
                vec3 lin = toLinear(texture(uBgTex, suv).rgb);
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                // Specular highlight lift strictly gated above 0.58 linear so matte white walls stay clean
                float hi = max(lum - 0.58, 0.0);
                float specBoost = (hi > 0.0) ? (1.0 + pow(hi / 0.42, 1.65) * uBloomGain) : 1.0;
                // Creamy Leica Summilux disc profile: soft luminous rim, feathered outer edge (no harsh onion ring)
                float rimW = (0.94 + 0.12 * smoothstep(0.62, 0.88, rNorm)) * (1.0 - 0.18 * smoothstep(0.90, 1.02, rNorm));
                float sampleW = rimW * specBoost;
                sumLin += lin * sampleW;
                sumW += rimW;
            }
            vec3 avgLin = sumLin / max(sumW, 0.001);
            float outLum = dot(avgLin, vec3(0.2126, 0.7152, 0.0722));
            float shoulder = outLum / (1.0 + max(outLum - 0.88, 0.0) * 0.24);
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
            float radialSq = smoothstep(0.05, 0.46, edgeR2);
            vec2 radialDir = (edgeR2 > 0.0005) ? normalize(edgeVec) : vec2(1.0, 0.0);
            float catSqueeze = 1.0 - 0.26 * radialSq;

            vec3 sumLin = vec3(0.0);
            float sumW = 0.0;
            const float GOLDEN_ANGLE = 2.39996323;

            for (int i = 0; i < 80; i++) {
                float fi = float(i);
                float rNorm = sqrt((fi + 0.5) / 80.0);
                float theta = fi * GOLDEN_ANGLE;
                vec2 offset = vec2(cos(theta), sin(theta)) * rNorm;
                float radProj = dot(offset, radialDir);
                vec2 shaped = offset - radialDir * radProj * (1.0 - catSqueeze);

                vec2 suv = clamp(vUv + shaped * uTexelRadius, vec2(0.001), vec2(0.999));
                vec3 lin = toLinear(texture2D(uBgTex, suv).rgb);
                float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
                float hi = max(lum - 0.58, 0.0);
                float specBoost = (hi > 0.0) ? (1.0 + pow(hi / 0.42, 1.65) * uBloomGain) : 1.0;
                float rimW = (0.94 + 0.12 * smoothstep(0.62, 0.88, rNorm)) * (1.0 - 0.18 * smoothstep(0.90, 1.02, rNorm));
                float sampleW = rimW * specBoost;
                sumLin += lin * sampleW;
                sumW += rimW;
            }
            vec3 avgLin = sumLin / max(sumW, 0.001);
            float outLum = dot(avgLin, vec3(0.2126, 0.7152, 0.0722));
            float shoulder = outLum / (1.0 + max(outLum - 0.88, 0.0) * 0.24);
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
        in vec2 vUv;
        out vec4 fragColor;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 sharp = texture(uSharpTex, vUv).rgb;
            vec2 mask = texture(uMaskTex, vUv).rg;

            // 1. Progressive optical blur strictly inside the pure background plane (zero foreground bleed)
            float focusDist = smoothstep(0.0, 0.72, length((vUv - uFocusUv) * vec2(uAspect * 0.64, 0.80)));
            float depthRamp = clamp(mix(uBgFloor * 0.45, 1.0, mask.g) + focusDist * 0.08, 0.0, 1.0);
            float bgCoc = clamp(smoothstep(0.04, 0.92, depthRamp) * uStrength, 0.0, 1.0);

            vec3 linSharp = toLinear(sharp);
            vec3 linNear = toLinear(texture(uNearBlurTex, vUv).rgb);
            vec3 linFar = toLinear(texture(uFarBlurTex, vUv).rgb);
            vec3 bgBase = (bgCoc < 0.26) ? mix(linSharp, linNear, smoothstep(0.03, 0.26, bgCoc)) : linNear;
            vec3 pureBgLin = mix(bgBase, linFar, smoothstep(0.18, 0.82, bgCoc));

            // 2. Exact Linear-Light Porter-Duff Over: clean crisp body, wispy hair, zero double-edge halo
            float fgMatte = smoothstep(0.24, 0.74, mask.r);
            vec3 outLin = mix(pureBgLin, linSharp, fgMatte);

            vec2 vCenter = (vUv - vec2(0.5)) * 2.0;
            float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.14);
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
        varying vec2 vUv;

        vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
        vec3 toSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(0.454545)); }

        void main() {
            vec3 sharp = texture2D(uSharpTex, vUv).rgb;
            vec2 mask = texture2D(uMaskTex, vUv).rg;

            float focusDist = smoothstep(0.0, 0.72, length((vUv - uFocusUv) * vec2(uAspect * 0.64, 0.80)));
            float depthRamp = clamp(mix(uBgFloor * 0.45, 1.0, mask.g) + focusDist * 0.08, 0.0, 1.0);
            float bgCoc = clamp(smoothstep(0.04, 0.92, depthRamp) * uStrength, 0.0, 1.0);

            vec3 linSharp = toLinear(sharp);
            vec3 linNear = toLinear(texture2D(uNearBlurTex, vUv).rgb);
            vec3 linFar = toLinear(texture2D(uFarBlurTex, vUv).rgb);
            vec3 bgBase = (bgCoc < 0.26) ? mix(linSharp, linNear, smoothstep(0.03, 0.26, bgCoc)) : linNear;
            vec3 pureBgLin = mix(bgBase, linFar, smoothstep(0.18, 0.82, bgCoc));

            float fgMatte = smoothstep(0.24, 0.74, mask.r);
            vec3 outLin = mix(pureBgLin, linSharp, fgMatte);

            vec2 vCenter = (vUv - vec2(0.5)) * 2.0;
            float vig = 1.0 - clamp(dot(vCenter, vCenter) * uVignetteAmt, 0.0, 0.14);
            outLin *= vig;
            gl_FragColor = vec4(toSrgb(clamp(outLin, 0.0, 1.0)), 1.0);
        }
    """
}

package com.example.camera

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Result of rigid translation estimation between two consecutive live viewfinder frames.
 */
data class RigidMaskShift(
    val dxNorm: Float,
    val dyNorm: Float,
    val confidence: Float,
)

/**
 * Normalized face bounding box `[left, top, right, bottom]` in `0..1` image coordinates.
 */
data class NormalizedFaceRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * Lightweight legacy placeholder kept only for API compatibility (live bokeh removed).
 */
data class LivePortraitMaskFrame(
    val width: Int = 0,
    val height: Int = 0,
    val rgbaBytes: ByteArray = ByteArray(0),
    val presenceAlpha: Float = 0f,
    val detectedEyeFocusNorm: Pair<Float, Float>? = null,
    val detectedSubjectBox: com.example.camera.model.SubjectBoxNorm? = null,
)

/**
 * Hybrid DSLR micro-texture + Google Pixel local-contrast HD mastering engine.
 *
 * Uses `liboptica_hd.so` (C++20 ARM64 NEON) at runtime on device and provides an identical
 * pure-Kotlin 3-band Laplacian reference for fallback and deterministic JVM unit testing.
 *
 * Active from 1x onward on still captures:
 * - Band 1 (macro): Pixel HDR++ tonal separation & 3D pop.
 * - Band 2 (mid): Edge-preserving clarity with soft anti-halo clamp.
 * - Band 3 (fine): Reflex organic micro-texture & skin-pore fidelity.
 * - Strictly masked off blurred bokeh backgrounds when `protectBokehBackground = true`.
 */
object HdMasteringEngine {

    fun applyMastering(
        source: Bitmap,
        subjectAlphaMask: FloatArray? = null,
        maskWidth: Int = 0,
        maskHeight: Int = 0,
        protectBokehBackground: Boolean = false,
        isPortrait: Boolean = false,
        zoomRatio: Float = 1.0f,
        strength: Float = 1.0f,
        allowKotlinFallback: Boolean = true,
    ): Bitmap {
        if (source.isRecycled || source.width < 16 || source.height < 16) return source
        val hasMask = subjectAlphaMask != null && maskWidth >= 8 && maskHeight >= 8 &&
            subjectAlphaMask.size >= maskWidth * maskHeight
        val alphaBytes = if (hasMask) {
            ByteArray(maskWidth * maskHeight) { idx ->
                (subjectAlphaMask!![idx].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            }
        } else {
            null
        }

        val mutable = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            runCatching { source.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull() ?: return source
        }

        val nativeOk = OpticaNativeEngine.applyHdMastering(
            bitmap = mutable,
            alphaBytes = alphaBytes,
            maskWidth = if (hasMask) maskWidth else 0,
            maskHeight = if (hasMask) maskHeight else 0,
            protectBokehBackground = protectBokehBackground && hasMask,
            isPortrait = isPortrait,
            zoomRatio = zoomRatio,
            strength = strength,
        )
        if (nativeOk) {
            return mutable
        }

        // Guard large 108 MP / 28 MP+ images from slow Kotlin per-pixel fallback
        if (!allowKotlinFallback || mutable.width.toLong() * mutable.height.toLong() > 16_000_000L) {
            if (mutable !== source && !mutable.isRecycled) mutable.recycle()
            return source
        }

        val w = mutable.width
        val h = mutable.height
        val pixels = IntArray(w * h)
        mutable.getPixels(pixels, 0, w, 0, 0, w, h)
        applyMasteringPixels(
            pixels = pixels,
            width = w,
            height = h,
            subjectAlphaMask = if (hasMask) subjectAlphaMask else null,
            maskWidth = if (hasMask) maskWidth else 0,
            maskHeight = if (hasMask) maskHeight else 0,
            protectBokehBackground = protectBokehBackground && hasMask,
            isPortrait = isPortrait,
            zoomRatio = zoomRatio,
            strength = strength,
        )
        mutable.setPixels(pixels, 0, w, 0, 0, w, h)
        return mutable
    }

    /**
     * Pure Kotlin 3-band Laplacian DSLR + Google Pixel mastering operating in-place on ARGB pixels.
     */
    fun applyMasteringPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        subjectAlphaMask: FloatArray? = null,
        maskWidth: Int = 0,
        maskHeight: Int = 0,
        protectBokehBackground: Boolean = false,
        isPortrait: Boolean = false,
        zoomRatio: Float = 1.0f,
        strength: Float = 1.0f,
    ) {
        val n = width * height
        if (width < 4 || height < 4 || pixels.size < n) return

        val luma = FloatArray(n) { i ->
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            ((77 * r + 150 * g + 29 * b) shr 8) / 255f
        }

        val tmp = FloatArray(n)
        val minDim = min(width, height)
        val rFine = 1
        val rMid = (minDim / 180).coerceIn(2, 7)
        val rMacro = (minDim / 48).coerceIn(4, 22)

        val bFine = FloatArray(n)
        val bMid = FloatArray(n)
        val bMacro = FloatArray(n)
        boxMean(luma, tmp, bFine, width, height, rFine)
        boxMean(luma, tmp, bMid, width, height, rMid)
        boxMean(luma, tmp, bMacro, width, height, rMacro)

        val z = zoomRatio.coerceIn(0.6f, 20f)
        val str = strength.coerceIn(0.15f, 1.45f)
        val zoomBoost = 1f + smoothStep(1.2f, 5.0f, z) * 0.22f
        val gMacro = (if (isPortrait) 0.24f else 0.30f) * str
        val gMid = (if (isPortrait) 0.30f else 0.38f) * str
        val gFine = (if (isPortrait) 0.42f else 0.56f) * str * zoomBoost

        val hasMask = subjectAlphaMask != null && maskWidth > 0 && maskHeight > 0 &&
            subjectAlphaMask.size >= maskWidth * maskHeight
        val fxM = if (hasMask) (maskWidth - 1).toFloat() / max(1, width - 1).toFloat() else 0f
        val fyM = if (hasMask) (maskHeight - 1).toFloat() / max(1, height - 1).toFloat() else 0f

        for (y in 0 until height) {
            val row = y * width
            val my = if (hasMask) (y * fyM + 0.5f).toInt().coerceIn(0, maskHeight - 1) else 0
            val mRow = my * maskWidth
            for (x in 0 until width) {
                val idx = row + x
                val l0 = luma[idx]
                val maskGain = if (protectBokehBackground && hasMask) {
                    val mx = (x * fxM + 0.5f).toInt().coerceIn(0, maskWidth - 1)
                    val a = subjectAlphaMask!![mRow + mx].coerceIn(0f, 1f)
                    0.08f + 0.92f * smoothStep(0.28f, 0.78f, a)
                } else {
                    1f
                }

                val c = pixels[idx]
                val alphaBits = c and -0x1000000
                val rU = (c ushr 16) and 0xFF
                val gU = (c ushr 8) and 0xFF
                val bU = c and 0xFF

                val dFine = l0 - bFine[idx]
                val dMid = bFine[idx] - bMid[idx]
                val dMacro = bMid[idx] - bMacro[idx]

                val coreFine = smoothStep(0.008f, 0.032f, abs(dFine))
                val coreMid = smoothStep(0.010f, 0.042f, abs(dMid))
                val shadowSafe = 0.25f + 0.75f * smoothStep(0.04f, 0.22f, l0)
                val hiSafe = 1f - 0.55f * smoothStep(0.84f, 0.98f, l0)

                val skinW = skinMaskWeight(rU, gU, bU, l0)
                val deltaFine = softClamp(dFine * gFine * coreFine * (1f - 0.36f * skinW), 0.085f)
                val deltaMid = softClamp(dMid * gMid * coreMid * (1f - 0.22f * skinW), 0.070f)
                val deltaMacro = softClamp(dMacro * gMacro, 0.055f)
                val totalD = (deltaFine + deltaMid + deltaMacro) * shadowSafe * hiSafe * maskGain

                val sRef = l0 * l0 * (3f - 2f * l0)
                val sGain = (0.09f * str) * maskGain * (1f - 0.35f * skinW)
                val lTarget = (l0 * (1f - sGain) + sRef * sGain + totalD).coerceIn(0f, 1f)

                val ratio = (lTarget / max(0.015f, l0)).coerceIn(0.55f, 1.48f)
                val nr = ((rU / 255f) * ratio).coerceIn(0f, 1f)
                val ng = ((gU / 255f) * ratio).coerceIn(0f, 1f)
                val nb = ((bU / 255f) * ratio).coerceIn(0f, 1f)

                val vib = 1f + (0.06f * str) * maskGain * (1f - 0.72f * skinW)
                val lo = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
                val outR = (lo + (nr - lo) * vib).coerceIn(0f, 1f)
                val outG = (lo + (ng - lo) * vib).coerceIn(0f, 1f)
                val outB = (lo + (nb - lo) * vib).coerceIn(0f, 1f)

                val r8 = (outR * 255f).roundToInt().coerceIn(0, 255)
                val g8 = (outG * 255f).roundToInt().coerceIn(0, 255)
                val b8 = (outB * 255f).roundToInt().coerceIn(0, 255)
                pixels[idx] = alphaBits or (r8 shl 16) or (g8 shl 8) or b8
            }
        }
    }

    private fun boxMean(src: FloatArray, tmp: FloatArray, dst: FloatArray, w: Int, h: Int, radius: Int) {
        val r = radius.coerceAtLeast(1)
        val win = 2 * r + 1
        val inv = 1f / win.toFloat()
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (k in -r..r) {
                sum += src[row + k.coerceIn(0, w - 1)]
            }
            for (x in 0 until w) {
                tmp[row + x] = sum * inv
                val subIdx = (x - r).coerceIn(0, w - 1)
                val addIdx = (x + r + 1).coerceIn(0, w - 1)
                sum += src[row + addIdx] - src[row + subIdx]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (k in -r..r) {
                sum += tmp[k.coerceIn(0, h - 1) * w + x]
            }
            for (y in 0 until h) {
                dst[y * w + x] = sum * inv
                val subY = (y - r).coerceIn(0, h - 1)
                val addY = (y + r + 1).coerceIn(0, h - 1)
                sum += tmp[addY * w + x] - tmp[subY * w + x]
            }
        }
    }

    private fun softClamp(v: Float, limit: Float): Float {
        if (limit <= 1e-5f) return 0f
        val x = v / limit
        return limit * (x / (1f + abs(x) * 0.62f))
    }

    private fun skinMaskWeight(r: Int, g: Int, b: Int, luma: Float): Float {
        if (r <= g || g <= b) return 0f
        val rg = r - g
        val rb = r - b
        if (rg !in 8..96 || rb < 16 || luma !in 0.14f..0.90f) return 0f
        val w1 = smoothStep(8f, 22f, rg.toFloat()) * (1f - smoothStep(74f, 96f, rg.toFloat()))
        val w2 = smoothStep(16f, 32f, rb.toFloat())
        return w1 * w2
    }
}

/**
 * Fast rigid translation estimator matching `liboptica_tracker.so` so live bokeh masks follow
 * handheld camera movement immediately without contour drift or lag.
 */
object LiveMaskTracker {

    private const val TRACK_W = 64
    private const val TRACK_H = 48

    @Volatile
    private var prevLuma: ByteArray? = null

    fun reset() {
        prevLuma = null
    }

    fun computeFrameShift(bitmap: Bitmap, maxShiftPx: Int = 6): RigidMaskShift {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return RigidMaskShift(0f, 0f, 0f)
        }
        val cur = extractDownsampledLuma(bitmap, TRACK_W, TRACK_H)
        val prev = prevLuma
        prevLuma = cur
        if (prev == null || prev.size != cur.size) {
            return RigidMaskShift(0f, 0f, 0f)
        }
        return estimateRigidShift(prev, cur, TRACK_W, TRACK_H, maxShiftPx)
    }

    fun extractDownsampledLuma(bitmap: Bitmap, targetW: Int = TRACK_W, targetH: Int = TRACK_H): ByteArray {
        val scaled = if (bitmap.width == targetW && bitmap.height == targetH) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, false)
        }
        val px = IntArray(targetW * targetH)
        scaled.getPixels(px, 0, targetW, 0, 0, targetW, targetH)
        if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        return ByteArray(px.size) { i ->
            val p = px[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255).toByte()
        }
    }

    fun estimateRigidShift(
        prevLuma: ByteArray,
        curLuma: ByteArray,
        width: Int,
        height: Int,
        maxShiftPx: Int = 6,
    ): RigidMaskShift {
        val n = width * height
        if (width < 16 || height < 16 || prevLuma.size < n || curLuma.size < n) {
            return RigidMaskShift(0f, 0f, 0f)
        }

        // Pure Kotlin implementation (optica_tracker native library removed with live bokeh)
        val maxS = maxShiftPx.coerceIn(2, min(width, height) / 6)
        var lSum = 0.0
        var lSq = 0.0
        var varCnt = 0
        var i = 0
        while (i < n) {
            val v = (curLuma[i].toInt() and 0xFF).toDouble()
            lSum += v
            lSq += v * v
            varCnt++
            i += 4
        }
        val mean = lSum / max(1, varCnt)
        val variance = max(0.0, lSq / max(1, varCnt) - mean * mean)
        if (variance < 36.0) {
            return RigidMaskShift(0f, 0f, 0f)
        }

        val padX = maxS + 2
        val padY = maxS + 2
        val zeroSad = sad(prevLuma, curLuma, width, height, 0, 0, padX, padY)
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE

        var dy = -maxS
        while (dy <= maxS) {
            var dx = -maxS
            while (dx <= maxS) {
                val s = sad(prevLuma, curLuma, width, height, dx, dy, padX, padY)
                if (s < bestSad) {
                    bestSad = s
                    bestDx = dx
                    bestDy = dy
                }
                dx += 2
            }
            dy += 2
        }

        val fCx = bestDx
        val fCy = bestDy
        for (ny in max(-maxS, fCy - 2)..min(maxS, fCy + 2)) {
            for (nx in max(-maxS, fCx - 2)..min(maxS, fCx + 2)) {
                val s = sad(prevLuma, curLuma, width, height, nx, ny, padX, padY)
                if (s < bestSad) {
                    bestSad = s
                    bestDx = nx
                    bestDy = ny
                }
            }
        }

        var subDx = bestDx.toFloat()
        var subDy = bestDy.toFloat()
        if (bestDx > -maxS && bestDx < maxS) {
            val sl = sad(prevLuma, curLuma, width, height, bestDx - 1, bestDy, padX, padY)
            val sr = sad(prevLuma, curLuma, width, height, bestDx + 1, bestDy, padX, padY)
            val denom = sl - 2f * bestSad + sr
            if (denom > 1e-4f) subDx += (0.5f * (sl - sr) / denom).coerceIn(-0.5f, 0.5f)
        }
        if (bestDy > -maxS && bestDy < maxS) {
            val su = sad(prevLuma, curLuma, width, height, bestDx, bestDy - 1, padX, padY)
            val sd = sad(prevLuma, curLuma, width, height, bestDx, bestDy + 1, padX, padY)
            val denom = su - 2f * bestSad + sd
            if (denom > 1e-4f) subDy += (0.5f * (su - sd) / denom).coerceIn(-0.5f, 0.5f)
        }

        val improve = max(0f, zeroSad - bestSad)
        val quality = (1f - bestSad / 48f).coerceIn(0f, 1f)
        val margin = (improve / 4.5f).coerceIn(0f, 1f)
        val conf = if (bestDx == 0 && bestDy == 0) {
            (0.45f + 0.55f * quality).coerceIn(0f, 1f)
        } else {
            (quality * 0.60f + margin * 0.40f).coerceIn(0f, 1f)
        }
        return RigidMaskShift(
            dxNorm = (subDx / width.toFloat()).coerceIn(-0.18f, 0.18f),
            dyNorm = (subDy / height.toFloat()).coerceIn(-0.18f, 0.18f),
            confidence = conf,
        )
    }

    private fun sad(
        prev: ByteArray,
        cur: ByteArray,
        w: Int,
        h: Int,
        dx: Int,
        dy: Int,
        padX: Int,
        padY: Int,
    ): Float {
        var sum = 0
        var cnt = 0
        var y = padY
        while (y < h - padY) {
            val pRow = y * w
            val cRow = (y + dy) * w
            var x = padX
            while (x < w - padX) {
                val pv = prev[pRow + x].toInt() and 0xFF
                val cv = cur[cRow + x + dx].toInt() and 0xFF
                sum += abs(pv - cv)
                cnt++
                x += 2
            }
            y += 2
        }
        return if (cnt > 0) sum.toFloat() / cnt.toFloat() else 255f
    }
}

/**
 * Pure Kotlin edge color decontamination reference matching `liboptica_matte.so`.
 * Removes bright sky/wall spill from semi-transparent wispy hair/ear rim pixels without modifying
 * solid interior foreground pixels (`alpha >= 0.86`).
 */
object MatteDecontaminator {

    fun decontaminateRimPixels(
        pixels: IntArray,
        alpha: FloatArray,
        width: Int,
        height: Int,
        strength: Float = 0.62f,
    ) {
        val n = width * height
        if (width < 3 || height < 3 || pixels.size < n || alpha.size < n) return
        val dStr = strength.coerceIn(0f, 0.85f)
        if (dStr <= 0.02f) return

        val copy = pixels.copyOf(n)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val idx = row + x
                val a = alpha[idx].coerceIn(0f, 1f)
                if (a <= 0.08f || a >= 0.86f) continue

                var fR = 0f; var fG = 0f; var fB = 0f; var fW = 0f
                var bR = 0f; var bG = 0f; var bB = 0f; var bW = 0f
                for (dy in -2..2) {
                    val ny = (y + dy).coerceIn(0, height - 1)
                    for (dx in -2..2) {
                        if (dx == 0 && dy == 0) continue
                        val nx = (x + dx).coerceIn(0, width - 1)
                        val nIdx = ny * width + nx
                        val na = alpha[nIdx].coerceIn(0f, 1f)
                        val spatial = 1f / (1f + (dx * dx + dy * dy) * 0.45f)
                        val c = copy[nIdx]
                        val r = ((c ushr 16) and 0xFF) / 255f
                        val g = ((c ushr 8) and 0xFF) / 255f
                        val b = (c and 0xFF) / 255f
                        if (na >= 0.88f) {
                            fR += r * spatial; fG += g * spatial; fB += b * spatial; fW += spatial
                        } else if (na <= 0.14f) {
                            bR += r * spatial; bG += g * spatial; bB += b * spatial; bW += spatial
                        }
                    }
                }
                if (fW < 1e-4f || bW < 1e-4f) continue
                fR /= fW; fG /= fW; fB /= fW
                bR /= bW; bG /= bW; bB /= bW

                val c = copy[idx]
                val alphaBits = c and -0x1000000
                val cr = ((c ushr 16) and 0xFF) / 255f
                val cg = ((c ushr 8) and 0xFF) / 255f
                val cb = (c and 0xFF) / 255f

                val bgL = 0.2126f * bR + 0.7152f * bG + 0.0722f * bB
                val fgL = 0.2126f * fR + 0.7152f * fG + 0.0722f * fB
                val curL = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                val spill = if (bgL > fgL + 0.10f) {
                    ((curL - fgL) / max(0.08f, bgL - fgL)).coerceIn(0f, 1f)
                } else 0f
                val rim = 1f - smoothStep(0.55f, 0.86f, a)
                val mixT = (dStr * rim * (0.35f + 0.65f * spill)).coerceIn(0f, 0.72f)

                val nr = ((cr * (1f - mixT) + fR * mixT) * 255f).roundToInt().coerceIn(0, 255)
                val ng = ((cg * (1f - mixT) + fG * mixT) * 255f).roundToInt().coerceIn(0, 255)
                val nb = ((cb * (1f - mixT) + fB * mixT) * 255f).roundToInt().coerceIn(0, 255)
                pixels[idx] = alphaBits or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }
}

/**
 * Guarantees ALL detected faces (e.g., parent + toddler in selfie) remain inviolably sharp
 * (`alpha >= minAlpha`, `CoC = 0`) both BEFORE and AFTER depth fusion.
 */
object MultiFaceMaskProtector {

    fun reinforceNormalizedFaces(
        mask: FloatArray,
        maskW: Int,
        maskH: Int,
        faces: List<NormalizedFaceRect>,
        minAlpha: Float = 0.98f,
        cocToZero: FloatArray? = null,
    ) {
        if (faces.isEmpty() || maskW <= 0 || maskH <= 0 || mask.size < maskW * maskH) return
        val clampedMin = minAlpha.coerceIn(0f, 1f)
        for (face in faces) {
            val fw = (face.right - face.left).coerceAtLeast(0.01f)
            val fh = (face.bottom - face.top).coerceAtLeast(0.01f)
            val cx = ((face.left + face.right) * 0.5f) * maskW
            val cy = (((face.top + face.bottom) * 0.5f) - fh * 0.04f) * maskH
            // Generous elliptical core covers ears, cheeks, chin, and forehead even when tilted.
            val rx = (fw * 0.62f * maskW).coerceAtLeast(3f)
            val ry = (fh * 0.68f * maskH).coerceAtLeast(4f)
            val x0 = (cx - rx).toInt().coerceIn(0, maskW - 1)
            val x1 = (cx + rx).toInt().coerceIn(0, maskW - 1)
            val y0 = (cy - ry).toInt().coerceIn(0, maskH - 1)
            val y1 = (cy + ry).toInt().coerceIn(0, maskH - 1)
            for (y in y0..y1) {
                val dy = (y - cy) / ry
                val row = y * maskW
                for (x in x0..x1) {
                    val dx = (x - cx) / rx
                    val r2 = dx * dx + dy * dy
                    if (r2 <= 1f) {
                        val boost = if (r2 <= 0.72f) {
                            clampedMin
                        } else {
                            clampedMin * (1f - smoothStep(0.72f, 1.0f, r2))
                        }
                        val idx = row + x
                        if (boost > mask[idx]) {
                            mask[idx] = boost
                        }
                        if (cocToZero != null && idx < cocToZero.size && r2 <= 0.80f) {
                            cocToZero[idx] = 0f
                        }
                    }
                }
            }
        }
    }
}

private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
    val denom = (edge1 - edge0).coerceAtLeast(1e-5f)
    val t = ((x - edge0) / denom).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

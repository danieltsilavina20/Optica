package com.example.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Scene-aware depth policies shared between Bokeh mode and the deeper AI Cam intelligence.
 * Controls sharp focal-plane bandwidth, co-planar protection, near-field softness, and
 * minimum depth separation required before any synthetic optical blur is allowed.
 */
enum class DepthScenePolicy(
    val backSharpBand: Float,
    val frontSharpBand: Float,
    val maxBlurRange: Float,
    val nearFieldCap: Float,
    val minDepthSpread: Float,
    val coPlanarRescueWeight: Float,
    val backgroundLeakRelease: Float,
    val allowBokeh: Boolean,
) {
    /** Single human portrait in Bokeh mode — crisp plane around person, rich progressive falloff. */
    BOKEH_PORTRAIT(
        backSharpBand = 0.085f,
        frontSharpBand = 0.095f,
        maxBlurRange = 0.44f,
        nearFieldCap = 0.72f,
        minDepthSpread = 0.08f,
        coPlanarRescueWeight = 0.86f,
        backgroundLeakRelease = 0.62f,
        allowBokeh = true,
    ),

    /** Multi-person group in Bokeh — widens focal plane so side-by-side people stay razor sharp. */
    BOKEH_GROUP(
        backSharpBand = 0.145f,
        frontSharpBand = 0.145f,
        maxBlurRange = 0.50f,
        nearFieldCap = 0.66f,
        minDepthSpread = 0.09f,
        coPlanarRescueWeight = 0.94f,
        backgroundLeakRelease = 0.52f,
        allowBokeh = true,
    ),

    /** Tapped object in Bokeh — preserves adjacent objects resting on the exact same plane. */
    BOKEH_OBJECT(
        backSharpBand = 0.095f,
        frontSharpBand = 0.105f,
        maxBlurRange = 0.42f,
        nearFieldCap = 0.70f,
        minDepthSpread = 0.11f,
        coPlanarRescueWeight = 0.92f,
        backgroundLeakRelease = 0.72f,
        allowBokeh = true,
    ),

    /** AI Cam portrait — balanced cinematic plane with strong co-planar fairness. */
    AI_CAM_PORTRAIT(
        backSharpBand = 0.105f,
        frontSharpBand = 0.115f,
        maxBlurRange = 0.48f,
        nearFieldCap = 0.68f,
        minDepthSpread = 0.10f,
        coPlanarRescueWeight = 0.90f,
        backgroundLeakRelease = 0.66f,
        allowBokeh = true,
    ),

    /** AI Cam group — guarantees everyone on the same plane stays sharp; blurs only far backdrop. */
    AI_CAM_GROUP(
        backSharpBand = 0.175f,
        frontSharpBand = 0.175f,
        maxBlurRange = 0.54f,
        nearFieldCap = 0.60f,
        minDepthSpread = 0.12f,
        coPlanarRescueWeight = 0.96f,
        backgroundLeakRelease = 0.54f,
        allowBokeh = true,
    ),

    /** AI Cam food — silky progressive tabletop falloff instead of a hard dish cutout. */
    AI_CAM_FOOD(
        backSharpBand = 0.125f,
        frontSharpBand = 0.115f,
        maxBlurRange = 0.46f,
        nearFieldCap = 0.62f,
        minDepthSpread = 0.12f,
        coPlanarRescueWeight = 0.94f,
        backgroundLeakRelease = 0.70f,
        allowBokeh = true,
    ),

    /** AI Cam macro — gentle real-distance roll-off respecting attached petals/stems. */
    AI_CAM_MACRO(
        backSharpBand = 0.085f,
        frontSharpBand = 0.085f,
        maxBlurRange = 0.40f,
        nearFieldCap = 0.68f,
        minDepthSpread = 0.11f,
        coPlanarRescueWeight = 0.92f,
        backgroundLeakRelease = 0.74f,
        allowBokeh = true,
    ),

    /** AI Cam landscape — keeps distant horizon & architecture sharp (no fake bokeh). */
    AI_CAM_LANDSCAPE(
        backSharpBand = 1.0f,
        frontSharpBand = 1.0f,
        maxBlurRange = 1.0f,
        nearFieldCap = 0.0f,
        minDepthSpread = 1.0f,
        coPlanarRescueWeight = 1.0f,
        backgroundLeakRelease = 0.0f,
        allowBokeh = false,
    ),

    /** AI Cam architecture — zero artificial blur; uses depth only for subject/sky micro-clarity. */
    AI_CAM_ARCHITECTURE(
        backSharpBand = 1.0f,
        frontSharpBand = 1.0f,
        maxBlurRange = 1.0f,
        nearFieldCap = 0.0f,
        minDepthSpread = 1.0f,
        coPlanarRescueWeight = 1.0f,
        backgroundLeakRelease = 0.0f,
        allowBokeh = false,
    ),

    /** AI Cam document — flat paper stays 100% tack sharp. */
    AI_CAM_DOCUMENT(
        backSharpBand = 1.0f,
        frontSharpBand = 1.0f,
        maxBlurRange = 1.0f,
        nearFieldCap = 0.0f,
        minDepthSpread = 1.0f,
        coPlanarRescueWeight = 1.0f,
        backgroundLeakRelease = 0.0f,
        allowBokeh = false,
    ),
}

/**
 * Normalized inverse-depth map produced offline by the local monocular depth AI.
 * Convention: `0.0f` = farthest background (infinity), `1.0f` = closest foreground to the lens.
 */
data class DepthMapData(
    val nearValues: FloatArray,
    val width: Int,
    val height: Int,
    val isNeuralModel: Boolean,
    val modelLabel: String,
    val generation: Int = 0,
    val timestampMs: Long = 0L,
)

/**
 * Output of fusing a real 3D depth map with a 2D semantic/hair segmentation mask.
 * - `refinedAlpha`: keeps hair/contour fidelity AND protects co-planar adjacent objects/subjects.
 * - `physicalDepthCoc`: optical Circle-of-Confusion in [0..1] (`0` = sharp on focal plane, `1` = max far blur).
 */
data class DepthFusionResult(
    val refinedAlpha: FloatArray,
    val physicalDepthCoc: FloatArray,
    val shouldApplyBokeh: Boolean,
    val focalDepth: Float,
    val depthSpread: Float,
    val sharpBand: Float,
    val coPlanarPreservedRatio: Float,
)

/**
 * Pure Kotlin 3D depth-plane fusion core — deterministic, fast, and 100% JVM unit-testable.
 *
 * Solves the core flaw of 2D-cutout bokeh:
 *  - Adjacent subjects/objects resting on the same real focal plane stay crisp TOGETHER.
 *  - Only genuinely distant backgrounds (or extreme near foregrounds) melt smoothly into bokeh.
 *  - Flat/all-distant scenes (walls, documents, landscapes) cleanly abort artificial blur.
 */
object DepthPlaneFusionEngine {

    /**
     * Robust outlier-trimmed median depth around the focus anchor `(focusNormX, focusNormY)`.
     * Falls back to weighting strong segmentation pixels nearby if the tap grazes an edge.
     */
    fun sampleFocalDepth(
        nearDepth: FloatArray,
        w: Int,
        h: Int,
        focusNormX: Float,
        focusNormY: Float,
        segAlpha: FloatArray? = null,
        segW: Int = w,
        segH: Int = h,
    ): Float {
        if (w <= 0 || h <= 0 || nearDepth.size < w * h) return 0.5f
        val cx = (focusNormX.coerceIn(0f, 1f) * (w - 1)).roundToInt().coerceIn(0, w - 1)
        val cy = (focusNormY.coerceIn(0f, 1f) * (h - 1)).roundToInt().coerceIn(0, h - 1)
        val rad = (min(w, h) / 28).coerceIn(2, 6)

        val fgSamples = ArrayList<Float>((2 * rad + 1) * (2 * rad + 1))
        val allSamples = ArrayList<Float>((2 * rad + 1) * (2 * rad + 1))
        for (dy in -rad..rad) {
            val y = (cy + dy).coerceIn(0, h - 1)
            for (dx in -rad..rad) {
                val x = (cx + dx).coerceIn(0, w - 1)
                val v = nearDepth[y * w + x].coerceIn(0f, 1f)
                allSamples.add(v)
                if (segAlpha != null && segW > 0 && segH > 0 && segAlpha.size >= segW * segH) {
                    val sx = ((x.toFloat() / (w - 1).coerceAtLeast(1)) * (segW - 1)).roundToInt().coerceIn(0, segW - 1)
                    val sy = ((y.toFloat() / (h - 1).coerceAtLeast(1)) * (segH - 1)).roundToInt().coerceIn(0, segH - 1)
                    if (segAlpha[sy * segW + sx] >= 0.58f) {
                        fgSamples.add(v)
                    }
                }
            }
        }
        val pool = if (fgSamples.size >= 4) fgSamples else allSamples
        if (pool.isEmpty()) return 0.5f
        pool.sort()
        // Trimmed median (middle 50% mean) resists both highlight glints and pinhole edge misses
        val lo = (pool.size * 0.25f).toInt().coerceIn(0, pool.size - 1)
        val hi = (pool.size * 0.75f).toInt().coerceIn(lo, pool.size - 1)
        var sum = 0f
        var cnt = 0
        for (i in lo..hi) {
            sum += pool[i]
            cnt++
        }
        return (if (cnt > 0) sum / cnt else pool[pool.size / 2]).coerceIn(0f, 1f)
    }

    /**
     * Measures `p90 - p10` relative depth separation across the frame to detect flat scenes.
     */
    fun measureDepthSpread(nearDepth: FloatArray, w: Int, h: Int): Float {
        val total = w * h
        if (total < 4 || nearDepth.size < total) return 0f
        val hist = IntArray(128)
        var cnt = 0
        val step = max(1, total / 4096)
        var i = 0
        while (i < total) {
            val bin = (nearDepth[i].coerceIn(0f, 1f) * 127f).roundToInt().coerceIn(0, 127)
            hist[bin]++
            cnt++
            i += step
        }
        if (cnt <= 0) return 0f
        val t10 = (cnt * 0.10f).toInt().coerceAtLeast(1)
        val t90 = (cnt * 0.90f).toInt().coerceAtLeast(t10)
        var acc = 0
        var p10 = 0
        var p90 = 127
        for (b in 0..127) {
            acc += hist[b]
            if (acc >= t10) { p10 = b; break }
        }
        acc = 0
        for (b in 0..127) {
            acc += hist[b]
            if (acc >= t90) { p90 = b; break }
        }
        return ((p90 - p10) / 127f).coerceIn(0f, 1f)
    }

    /**
     * Normalizes raw model inverse-depth output (disparity) into [0..1] using robust `p2..p98`
     * percentiles so specular highlights or sky pixels never crush depth gradation.
     */
    fun normalizeInverseDepth(raw: FloatArray, outWidth: Int, outHeight: Int): FloatArray {
        val n = outWidth * outHeight
        if (n <= 0 || raw.size < n) return FloatArray(max(0, n))
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        val step = max(1, n / 4096)
        val sample = ArrayList<Float>((n / step) + 2)
        var i = 0
        while (i < n) {
            val v = raw[i]
            if (v.isFinite()) {
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                sample.add(v)
            }
            i += step
        }
        if (sample.size < 4 || !minV.isFinite() || !maxV.isFinite() || maxV - minV < 1e-5f) {
            return FloatArray(n) { 0.5f }
        }
        sample.sort()
        val p2 = sample[(sample.size * 0.02f).toInt().coerceIn(0, sample.size - 1)]
        val p98 = sample[(sample.size * 0.98f).toInt().coerceIn(0, sample.size - 1)]
        val lo = if (p98 - p2 > 1e-4f) p2 else minV
        val span = (if (p98 - p2 > 1e-4f) (p98 - p2) else (maxV - minV)).coerceAtLeast(1e-5f)
        return FloatArray(n) { idx ->
            val v = raw[idx]
            if (v.isFinite()) ((v - lo) / span).coerceIn(0f, 1f) else 0.5f
        }
    }

    /**
     * Fuses a real 3D inverse-depth map (`0` = far, `1` = near) with a 2D segmentation mask
     * at the mask's resolution `(maskW, maskH)`.
     *
     * Key guarantees:
     *  - Adjacent subjects/objects whose depth lies inside the sharp band stay sharp (`refinedAlpha` raised, `coc = 0`).
     *  - Genuinely distant background planes blur monotonically proportional to `|zFocus - z|`.
     *  - Over-expanded 2D mask leaks into far walls/sky are released when depth confirms extreme distance,
     *    while keeping verified hair/human cores anchored via `protectCoreMask`.
     */
    fun fuseWithSegmentation(
        segAlpha: FloatArray,
        maskW: Int,
        maskH: Int,
        nearDepth: FloatArray,
        depthW: Int,
        depthH: Int,
        focusNormX: Float,
        focusNormY: Float,
        policy: DepthScenePolicy,
        apertureFStop: Float = 2.0f,
        hasMultipleFaces: Boolean = false,
        protectCoreMask: FloatArray? = null,
        allowCoPlanarExpansion: Boolean = true,
    ): DepthFusionResult {
        val n = maskW * maskH
        if (n <= 0 || segAlpha.size < n || depthW <= 0 || depthH <= 0 || nearDepth.size < depthW * depthH) {
            return DepthFusionResult(
                refinedAlpha = segAlpha.copyOf(),
                physicalDepthCoc = FloatArray(max(0, n)),
                shouldApplyBokeh = policy.allowBokeh,
                focalDepth = 0.5f,
                depthSpread = 0f,
                sharpBand = policy.backSharpBand,
                coPlanarPreservedRatio = 0f,
            )
        }

        val spread = measureDepthSpread(nearDepth, depthW, depthH)
        if (!policy.allowBokeh || spread < policy.minDepthSpread) {
            return DepthFusionResult(
                refinedAlpha = FloatArray(n) { 1f },
                physicalDepthCoc = FloatArray(n),
                shouldApplyBokeh = false,
                focalDepth = sampleFocalDepth(nearDepth, depthW, depthH, focusNormX, focusNormY, segAlpha, maskW, maskH),
                depthSpread = spread,
                sharpBand = 1f,
                coPlanarPreservedRatio = 1f,
            )
        }

        val upscaledDepth = if (depthW == maskW && depthH == maskH) {
            nearDepth
        } else {
            bilinearResize(nearDepth, depthW, depthH, maskW, maskH)
        }

        val focalDepth = sampleFocalDepth(
            nearDepth = upscaledDepth,
            w = maskW,
            h = maskH,
            focusNormX = focusNormX,
            focusNormY = focusNormY,
            segAlpha = segAlpha,
            segW = maskW,
            segH = maskH,
        )

        // Check if user focused on a distant horizon/wall with almost nothing behind it
        var behindCount = 0
        val step = max(1, n / 2048)
        var sampled = 0
        var si = 0
        while (si < n) {
            if (upscaledDepth[si] < focalDepth - policy.backSharpBand) behindCount++
            sampled++
            si += step
        }
        val behindRatio = behindCount.toFloat() / sampled.coerceAtLeast(1)

        // Wide apertures tighten the depth-of-field slightly; stopped-down f/5.6–f/8.0 widens it naturally
        val apertureNorm = ((apertureFStop.coerceIn(1.4f, 8.0f) - 1.4f) / 6.6f)
        val groupBoost = if (hasMultipleFaces) 1.48f else 1.0f
        val dofScale = (0.86f + apertureNorm * 0.85f) * groupBoost
        val backBand = (policy.backSharpBand * dofScale).coerceIn(0.055f, 0.36f)
        val frontBand = (policy.frontSharpBand * dofScale).coerceIn(0.06f, 0.34f)
        val blurSpan = (policy.maxBlurRange * (0.90f + apertureNorm * 0.32f)).coerceIn(0.24f, 0.82f)

        // If focusing on infinity where < 2% of pixels are truly behind the focal plane, avoid fake blur
        val validFarPlane = behindRatio >= 0.02f || policy == DepthScenePolicy.BOKEH_PORTRAIT || policy == DepthScenePolicy.AI_CAM_PORTRAIT
        if (!validFarPlane && spread < policy.minDepthSpread * 1.45f) {
            return DepthFusionResult(
                refinedAlpha = FloatArray(n) { 1f },
                physicalDepthCoc = FloatArray(n),
                shouldApplyBokeh = false,
                focalDepth = focalDepth,
                depthSpread = spread,
                sharpBand = backBand,
                coPlanarPreservedRatio = 1f,
            )
        }

        // Build a thin boundary halo-guard ring around the 2D/geodesic silhouette edge so low-res
        // neural depth bleed can NEVER paint a crisp unblurred wall halo right around the subject.
        // Separate co-planar objects/subjects OUTSIDE this rim are still rescued sharp!
        val guardRadius = (min(maskW, maskH) / 28).coerceIn(2, 6)
        val fgDilated = if (allowCoPlanarExpansion) {
            dilateBinaryMask(segAlpha, maskW, maskH, threshold = 0.48f, radius = guardRadius)
        } else {
            null
        }

        val refinedAlpha = FloatArray(n)
        val physicalCoc = FloatArray(n)
        var rescuedCount = 0

        val releaseFloor = backBand * 1.95f
        val releaseFull = backBand * 3.15f

        for (i in 0 until n) {
            val z = upscaledDepth[i].coerceIn(0f, 1f)
            val a = segAlpha[i].coerceIn(0f, 1f)
            val core = protectCoreMask?.getOrNull(i)?.coerceIn(0f, 1f) ?: 0f

            val delta = z - focalDepth
            // Real asymmetric physical optical Circle-of-Confusion:
            // - Within [focalDepth - backBand, focalDepth + frontBand] => sharp focal plane (CoC = 0)
            // - Farther behind => progressive monotonic optical blur to 1.0
            // - Closer in front => gentler near-field defocus capped at policy.nearFieldCap
            val rawCoc = when {
                delta < -backBand -> {
                    val dFar = (-delta - backBand) / blurSpan
                    smoothStep(0f, 1f, dFar)
                }
                delta > frontBand -> {
                    val dNear = (delta - frontBand) / (blurSpan * 1.15f)
                    smoothStep(0f, 1f, dNear) * policy.nearFieldCap
                }
                else -> 0f
            }

            // Co-planar preservation:
            // - Disabled in live preview (`allowCoPlanarExpansion = false`) so low-res live depth NEVER
            //   drifts or balloons the sharp contour outside the high-res subject mask.
            // - On still captures, gated outside the boundary halo-guard ring so adjacent separate
            //   objects/people on the same plane stay sharp WITHOUT inflating a wall rim around edges.
            val inPlaneTight = if (delta < 0f) {
                1f - smoothStep(backBand * 0.55f, backBand * 1.12f, -delta)
            } else {
                1f - smoothStep(frontBand * 0.55f, frontBand * 1.12f, delta)
            }
            val inBoundaryHaloRim = a < 0.34f && (fgDilated?.get(i) == true)
            var outA = if (allowCoPlanarExpansion && !inBoundaryHaloRim && inPlaneTight >= 0.65f) {
                val rescueBoost = inPlaneTight * policy.coPlanarRescueWeight
                val boosted = maxOf(a, rescueBoost)
                if (a < 0.45f && boosted >= 0.65f) rescuedCount++
                boosted
            } else {
                a
            }

            // Distant background leak release: if 2D segmentation accidentally spilled onto a truly
            // distant wall/horizon behind the focal plane (and pixel is not a protected hair/face core),
            // let depth pull it cleanly back into the optical blur field.
            if (delta < -releaseFloor && core < 0.45f && policy.backgroundLeakRelease > 0f) {
                val farLeakT = smoothStep(releaseFloor, releaseFull, -delta) * policy.backgroundLeakRelease
                outA *= (1f - farLeakT)
            }

            // Re-harmonize CoC cleanly with refined alpha (no hardcoded rimFloor hack)
            val fgSuppress = 1f - smoothStep(0.32f, 0.88f, outA)
            val finalCoc = (rawCoc * maxOf(fgSuppress, if (delta < -releaseFloor && core < 0.45f) 0.55f else 0f)).coerceIn(0f, 1f)

            refinedAlpha[i] = outA.coerceIn(0f, 1f)
            physicalCoc[i] = if (inPlaneTight >= 0.92f && !inBoundaryHaloRim && a >= 0.45f) 0f else finalCoc
        }

        // Propagate true surrounding background CoC into low-res neural depth bleed rims
        // (background pixels hugging the subject silhouette) so the blur matches the real wall/sky
        // seamlessly — zero sharp cutout rim AND zero artificial fixed-strength halo.
        if (fgDilated != null) {
            val bleedPatched = physicalCoc.copyOf()
            val searchR = (guardRadius + 2).coerceIn(3, 8)
            for (y in 0 until maskH) {
                val row = y * maskW
                for (x in 0 until maskW) {
                    val i = row + x
                    if (segAlpha[i] >= 0.25f || !fgDilated[i]) continue
                    var maxBgCoc = physicalCoc[i]
                    var bgSum = 0f
                    var bgCount = 0
                    val y0 = (y - searchR).coerceAtLeast(0)
                    val y1 = (y + searchR).coerceAtMost(maskH - 1)
                    val x0 = (x - searchR).coerceAtLeast(0)
                    val x1 = (x + searchR).coerceAtMost(maskW - 1)
                    for (ny in y0..y1) {
                        val nrow = ny * maskW
                        for (nx in x0..x1) {
                            val ni = nrow + nx
                            if (segAlpha[ni] < 0.15f && !fgDilated[ni]) {
                                bgSum += physicalCoc[ni]
                                bgCount++
                                if (physicalCoc[ni] > maxBgCoc) maxBgCoc = physicalCoc[ni]
                            }
                        }
                    }
                    if (bgCount > 0) {
                        val bgMean = bgSum / bgCount
                        bleedPatched[i] = maxOf(physicalCoc[i], bgMean)
                    }
                }
            }
            System.arraycopy(bleedPatched, 0, physicalCoc, 0, n)
        }

        // Minimal smoothing keeps background CoC continuous without bleeding across contours
        val smoothCoc = boxMean(physicalCoc, maskW, maskH, radius = 1)
        for (i in 0 until n) {
            if (refinedAlpha[i] >= 0.96f) {
                smoothCoc[i] = 0f
            } else {
                smoothCoc[i] = smoothCoc[i].coerceIn(0f, 1f)
            }
        }

        return DepthFusionResult(
            refinedAlpha = refinedAlpha,
            physicalDepthCoc = smoothCoc,
            shouldApplyBokeh = true,
            focalDepth = focalDepth,
            depthSpread = spread,
            sharpBand = backBand,
            coPlanarPreservedRatio = rescuedCount.toFloat() / n.coerceAtLeast(1),
        )
    }

    private fun dilateBinaryMask(
        src: FloatArray,
        w: Int,
        h: Int,
        threshold: Float,
        radius: Int,
    ): BooleanArray {
        val n = w * h
        val tmp = BooleanArray(n)
        val dst = BooleanArray(n)
        for (y in 0 until h) {
            val row = y * w
            var lastHit = -radius - 1
            for (x in 0 until w) {
                if (src[row + x] >= threshold) lastHit = x
                if (x - lastHit <= radius) tmp[row + x] = true
            }
            lastHit = w + radius + 1
            for (x in w - 1 downTo 0) {
                if (src[row + x] >= threshold) lastHit = x
                if (lastHit - x <= radius) tmp[row + x] = true
            }
        }
        for (x in 0 until w) {
            var lastHit = -radius - 1
            for (y in 0 until h) {
                if (tmp[y * w + x]) lastHit = y
                if (y - lastHit <= radius) dst[y * w + x] = true
            }
            lastHit = h + radius + 1
            for (y in h - 1 downTo 0) {
                if (tmp[y * w + x]) lastHit = y
                if (lastHit - y <= radius) dst[y * w + x] = true
            }
        }
        return dst
    }

    /**
     * Smoothly resizes a single-channel float field using bilinear interpolation.
     */
    fun bilinearResize(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val dst = FloatArray(dw * dh)
        if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return dst
        val xScale = (sw - 1).coerceAtLeast(0).toFloat() / (dw - 1).coerceAtLeast(1)
        val yScale = (sh - 1).coerceAtLeast(0).toFloat() / (dh - 1).coerceAtLeast(1)
        for (y in 0 until dh) {
            val fy = y * yScale
            val y0 = fy.toInt().coerceIn(0, sh - 1)
            val y1 = (y0 + 1).coerceAtMost(sh - 1)
            val ty = fy - y0
            val r0 = y0 * sw
            val r1 = y1 * sw
            val dstRow = y * dw
            for (x in 0 until dw) {
                val fx = x * xScale
                val x0 = fx.toInt().coerceIn(0, sw - 1)
                val x1 = (x0 + 1).coerceAtMost(sw - 1)
                val tx = fx - x0
                val top = src[r0 + x0] * (1f - tx) + src[r0 + x1] * tx
                val bot = src[r1 + x0] * (1f - tx) + src[r1 + x1] * tx
                dst[dstRow + x] = (top * (1f - ty) + bot * ty).coerceIn(0f, 1f)
            }
        }
        return dst
    }

    private fun boxMean(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        if (radius <= 0 || w < 3 || h < 3) return src.copyOf()
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        val rowPrefix = FloatArray(w + 1)
        for (y in 0 until h) {
            val off = y * w
            rowPrefix[0] = 0f
            for (x in 0 until w) rowPrefix[x + 1] = rowPrefix[x] + src[off + x]
            for (x in 0 until w) {
                val x0 = (x - radius).coerceAtLeast(0)
                val x1 = (x + radius).coerceAtMost(w - 1)
                tmp[off + x] = (rowPrefix[x1 + 1] - rowPrefix[x0]) / (x1 - x0 + 1).toFloat()
            }
        }
        val colPrefix = FloatArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0f
            for (y in 0 until h) colPrefix[y + 1] = colPrefix[y] + tmp[y * w + x]
            for (y in 0 until h) {
                val y0 = (y - radius).coerceAtLeast(0)
                val y1 = (y + radius).coerceAtMost(h - 1)
                dst[y * w + x] = (colPrefix[y1 + 1] - colPrefix[y0]) / (y1 - y0 + 1).toFloat()
            }
        }
        return dst
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val denom = (edge1 - edge0).coerceAtLeast(1e-5f)
        val t = ((x - edge0) / denom).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

/**
 * 100% offline local monocular 3D depth AI engine running on Optica's existing ONNX Runtime.
 *
 * Asset priority (zero internet required):
 *  1. `depth_anything_v2_vits_int8.onnx` (~26 MB INT8, Depth Anything V2 Small — crisp multi-subject depth)
 *  2. `midas_v21_small_256.onnx` (optional MiDaS v2.1 Small fallback)
 *
 * Snapdragon 730G budget:
 *  - Live preview: throttled async `224px` (multiple of 14) on a dedicated background thread;
 *    instant forced refresh on explicit tap-to-focus (masked smoothly behind the optical rack-focus veil).
 *  - Still capture (Bokeh & AI Cam): aspect-preserving `392px` (multiple of 14) fused with hair/edge matting.
 */
class OfflineDepthEstimator(
    private val context: Context?,
) {
    private val lock = Any()
    private val liveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpticaLiveDepth").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    @Volatile
    private var isClosed = false

    @Volatile
    private var sessionInitialized = false
    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private var inputName: String = "pixel_values"
    private var loadedModelLabel: String = "None"
    private var isDepthAnythingV2: Boolean = true

    @Volatile
    private var latestLiveDepth: DepthMapData? = null
    private val liveBusy = AtomicBoolean(false)
    private val lastLiveAttemptMs = AtomicLong(0L)
    private val generationCounter = AtomicInteger(0)

    val isCalibratingLive: Boolean
        get() = liveBusy.get()

    val currentLiveDepth: DepthMapData?
        get() = latestLiveDepth

    val isNeuralModelReady: Boolean
        get() = ensureSession() != null

    /**
     * Checks whether a fresh live depth map exists (or returns null if none computed yet).
     */
    fun getFreshLiveDepth(maxAgeMs: Long = 2200L): DepthMapData? {
        val cached = latestLiveDepth ?: return null
        return if (System.currentTimeMillis() - cached.timestampMs <= maxAgeMs) cached else null
    }

    /**
     * Non-blocking throttled refresh for the live viewfinder.
     * Runs immediately when `forceImmediate = true` (e.g. explicit user tap-to-focus),
     * otherwise throttles to ~420ms so Snapdragon 730G stays cool & responsive.
     */
    fun requestLiveDepthRefresh(sourceBitmap: Bitmap, forceImmediate: Boolean = false) {
        if (isClosed || sourceBitmap.isRecycled) return
        val now = System.currentTimeMillis()
        val last = lastLiveAttemptMs.get()
        if (!forceImmediate && (now - last < 1350L)) return
        if (!liveBusy.compareAndSet(false, true)) {
            if (!forceImmediate) return
            // If an explicit tap arrived while busy, allow the next immediate cycle after finish
            lastLiveAttemptMs.set(0L)
            return
        }
        lastLiveAttemptMs.set(now)

        val copy = runCatching {
            val target = resolveMultipleOf14Size(sourceBitmap.width, sourceBitmap.height, maxSide = 168)
            Bitmap.createScaledBitmap(sourceBitmap, target.first, target.second, true)
        }.getOrNull() ?: run {
            liveBusy.set(false)
            return
        }

        runCatching {
            liveExecutor.execute {
                try {
                    if (isClosed || copy.isRecycled) return@execute
                    val res = runNeuralInference(copy, targetMaxSide = 168)
                    if (res != null) {
                        val gen = generationCounter.incrementAndGet()
                        val prev = latestLiveDepth
                        val smoothed = if (!forceImmediate &&
                            prev != null &&
                            prev.width == res.width &&
                            prev.height == res.height &&
                            prev.nearValues.size == res.nearValues.size
                        ) {
                            FloatArray(res.nearValues.size) { i ->
                                val p = prev.nearValues[i]
                                val c = res.nearValues[i]
                                // Responsive temporal blend: holds steady on static scenes, snaps on real shifts
                                val diff = abs(c - p)
                                val w = (0.38f + ((diff - 0.04f) / 0.16f).coerceIn(0f, 0.56f)).coerceIn(0.38f, 0.94f)
                                (p * (1f - w) + c * w).coerceIn(0f, 1f)
                            }
                        } else {
                            res.nearValues
                        }
                        latestLiveDepth = res.copy(
                            nearValues = smoothed,
                            generation = gen,
                            timestampMs = System.currentTimeMillis(),
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Live offline depth pass failed: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    if (!copy.isRecycled) copy.recycle()
                    liveBusy.set(false)
                }
            }
        }.onFailure {
            if (!copy.isRecycled) copy.recycle()
            liveBusy.set(false)
        }
    }

    fun resetLiveDepthCache() {
        lastLiveAttemptMs.set(0L)
        latestLiveDepth = null
    }

    /**
     * Synchronous high-precision offline 3D depth estimation for Bokeh & AI Cam still captures.
     * Returns `null` only if no offline ONNX model asset is present or inference fails.
     */
    fun estimateStillDepth(bitmap: Bitmap, targetMaxSide: Int = 392): DepthMapData? {
        if (isClosed || bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) return null
        return runNeuralInference(bitmap, targetMaxSide = targetMaxSide)?.copy(
            generation = generationCounter.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
        )
    }

    private fun runNeuralInference(bitmap: Bitmap, targetMaxSide: Int): DepthMapData? {
        val pair = ensureSession() ?: return null
        val (env, session) = pair
        val (inW, inH) = resolveMultipleOf14Size(bitmap.width, bitmap.height, targetMaxSide)
        val scaled = if (bitmap.width != inW || bitmap.height != inH) {
            Bitmap.createScaledBitmap(bitmap, inW, inH, true)
        } else {
            bitmap
        }
        return try {
            synchronized(lock) {
                if (isClosed || scaled.isRecycled) return null
                val plane = inW * inH
                val pixels = IntArray(plane)
                scaled.getPixels(pixels, 0, inW, 0, 0, inW, inH)

                val nchw = FloatArray(3 * plane)
                val meanR = 0.485f
                val meanG = 0.456f
                val meanB = 0.406f
                val invStdR = 1f / 0.229f
                val invStdG = 1f / 0.224f
                val invStdB = 1f / 0.225f
                for (i in 0 until plane) {
                    val c = pixels[i]
                    val r = ((c shr 16) and 0xFF) / 255f
                    val g = ((c shr 8) and 0xFF) / 255f
                    val b = (c and 0xFF) / 255f
                    nchw[i] = (r - meanR) * invStdR
                    nchw[plane + i] = (g - meanG) * invStdG
                    nchw[plane * 2 + i] = (b - meanB) * invStdB
                }

                val shape = longArrayOf(1L, 3L, inH.toLong(), inW.toLong())
                OnnxTensor.createTensor(env, FloatBuffer.wrap(nchw), shape).use { tensor ->
                    session.run(mapOf(inputName to tensor)).use { result ->
                        val outTensor = result[0] as? OnnxTensor ?: return null
                        val outShape = outTensor.info.shape
                        val outH: Int
                        val outW: Int
                        when (outShape.size) {
                            3 -> {
                                outH = outShape[1].toInt().coerceAtLeast(1)
                                outW = outShape[2].toInt().coerceAtLeast(1)
                            }
                            4 -> {
                                outH = outShape[2].toInt().coerceAtLeast(1)
                                outW = outShape[3].toInt().coerceAtLeast(1)
                            }
                            else -> {
                                outH = inH
                                outW = inW
                            }
                        }
                        val outCount = outW * outH
                        val fb = outTensor.floatBuffer
                        fb.rewind()
                        val raw = FloatArray(outCount)
                        for (i in 0 until outCount) {
                            raw[i] = if (fb.hasRemaining()) fb.get() else 0f
                        }
                        val normalized = DepthPlaneFusionEngine.normalizeInverseDepth(raw, outW, outH)
                        DepthMapData(
                            nearValues = normalized,
                            width = outW,
                            height = outH,
                            isNeuralModel = true,
                            modelLabel = loadedModelLabel,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Offline depth inference failed ($loadedModelLabel): ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    private fun ensureSession(): Pair<OrtEnvironment, OrtSession>? {
        if (isClosed) return null
        if (sessionInitialized) {
            val e = ortEnv
            val s = ortSession
            return if (e != null && s != null) e to s else null
        }
        synchronized(lock) {
            if (isClosed) return null
            if (sessionInitialized) {
                val e = ortEnv
                val s = ortSession
                return if (e != null && s != null) e to s else null
            }
            sessionInitialized = true
            val ctx = context ?: return null
            val candidates = listOf(
                DEPTH_ANYTHING_ASSET to ("DepthAnythingV2-INT8" to true),
                MIDAS_SMALL_ASSET to ("MiDaS-v2.1-Small" to false),
            )
            for ((assetName, meta) in candidates) {
                val loaded = runCatching {
                    val bytes = ctx.assets.open(assetName).use { it.readBytes() }
                    if (bytes.size < 1_000_000) return@runCatching null
                    val env = OrtEnvironment.getEnvironment()
                    val opts = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(2)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    }
                    val session = env.createSession(bytes, opts)
                    inputName = session.inputNames.firstOrNull() ?: "pixel_values"
                    loadedModelLabel = meta.first
                    isDepthAnythingV2 = meta.second
                    ortEnv = env
                    ortSession = session
                    Log.i(TAG, "Loaded offline 3D depth AI: $assetName (${bytes.size / (1024 * 1024)} MB), input=$inputName")
                    env to session
                }.getOrNull()
                if (loaded != null) return loaded
            }
            Log.i(TAG, "No offline depth ONNX asset found; continuing with semantic/geodesic depth fallback.")
            return null
        }
    }

    private fun resolveMultipleOf14Size(srcW: Int, srcH: Int, maxSide: Int): Pair<Int, Int> {
        if (!isDepthAnythingV2) {
            return 256 to 256
        }
        val safeW = srcW.coerceAtLeast(1)
        val safeH = srcH.coerceAtLeast(1)
        val longSide = max(safeW, safeH).toFloat()
        val scale = maxSide.toFloat() / longSide
        val rawW = (safeW * scale).roundToInt().coerceAtLeast(140)
        val rawH = (safeH * scale).roundToInt().coerceAtLeast(140)
        val snappedW = (((rawW + 7) / 14) * 14).coerceIn(140, maxSide)
        val snappedH = (((rawH + 7) / 14) * 14).coerceIn(140, maxSide)
        return snappedW to snappedH
    }

    fun close() {
        isClosed = true
        synchronized(lock) {
            runCatching { ortSession?.close() }
            ortSession = null
            ortEnv = null
        }
        latestLiveDepth = null
        liveExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "OpticaDepthAI"
        const val DEPTH_ANYTHING_ASSET = "depth_anything_v2_vits_int8.onnx"
        const val MIDAS_SMALL_ASSET = "midas_v21_small_256.onnx"
    }
}

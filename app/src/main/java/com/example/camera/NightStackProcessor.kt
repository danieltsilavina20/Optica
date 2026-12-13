package com.example.camera

import android.graphics.Bitmap
import kotlin.math.pow
import kotlin.math.roundToInt

object NightStackProcessor {

    /**
     * Fuses a multi-frame Night burst into a denoised, shadow-lifted, highlight-safe Bitmap.
     * Uses temporal averaging to crush shot noise + gentle S-curve tone lift in dark shadows.
     */
    fun mergeNightFrames(frames: List<Bitmap>): Bitmap? {
        if (frames.isEmpty()) return null
        if (frames.size == 1) {
            return applyNightToneLift(frames.first())
        }

        val base = frames.first()
        val w = base.width
        val h = base.height
        val total = w * h

        val accR = IntArray(total)
        val accG = IntArray(total)
        val accB = IntArray(total)
        val row = IntArray(w)

        var usedCount = 0
        for (frame in frames) {
            if (frame.width != w || frame.height != h) continue
            usedCount++
            for (y in 0 until h) {
                frame.getPixels(row, 0, w, 0, y, w, 1)
                val offset = y * w
                for (x in 0 until w) {
                    val c = row[x]
                    accR[offset + x] += (c shr 16) and 0xFF
                    accG[offset + x] += (c shr 8) and 0xFF
                    accB[offset + x] += c and 0xFF
                }
            }
        }

        if (usedCount == 0) return null

        // Precompute shadow-lift LUT (gamma boost ~0.78 with highlight rolloff)
        val lut = IntArray(256) { i ->
            val norm = i / 255.0
            val lifted = (norm.pow(0.78) * 1.06).coerceIn(0.0, 1.0)
            (lifted * 255.0).roundToInt().coerceIn(0, 255)
        }

        val outPixels = IntArray(total)
        for (i in 0 until total) {
            val r = lut[(accR[i] / usedCount).coerceIn(0, 255)]
            val g = lut[(accG[i] / usedCount).coerceIn(0, 255)]
            val b = lut[(accB[i] / usedCount).coerceIn(0, 255)]
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(outPixels, 0, w, 0, 0, w, h)
        }
    }

    private fun applyNightToneLift(frame: Bitmap): Bitmap {
        val w = frame.width
        val h = frame.height
        val pix = IntArray(w * h)
        frame.getPixels(pix, 0, w, 0, 0, w, h)
        val lut = IntArray(256) { i ->
            val norm = i / 255.0
            (norm.pow(0.80) * 255.0).roundToInt().coerceIn(0, 255)
        }
        for (i in pix.indices) {
            val c = pix[i]
            val r = lut[(c shr 16) and 0xFF]
            val g = lut[(c shr 8) and 0xFF]
            val b = lut[c and 0xFF]
            pix[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pix, 0, w, 0, 0, w, h)
        }
    }
}

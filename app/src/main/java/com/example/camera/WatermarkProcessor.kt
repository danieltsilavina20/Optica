package com.example.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.example.camera.model.OpticaWatermarkStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Optional capture telemetry preserved for caller compatibility.
 * Minimalist transparent watermarks display strictly the brand emblem and model label.
 */
data class WatermarkMetadata(
    val focalLengthMm: Float? = null,
    val aperture: Float? = null,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val date: Date = Date(),
) {
    fun buildTelemetryLine(): String = buildList {
        focalLengthMm?.takeIf { it > 0.5f }?.let { add("${it.roundToInt()}mm") }
        aperture?.takeIf { it > 0.4f }?.let { add(String.format(Locale.US, "f/%.2f", it)) }
        exposureTimeNs?.takeIf { it > 0L }?.let { ns ->
            val sec = ns / 1_000_000_000.0
            if (sec >= 1.0) {
                add(String.format(Locale.US, "%.1fs", sec))
            } else {
                add("1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s")
            }
        }
        iso?.takeIf { it > 0 }?.let { add("ISO$it") }
    }.joinToString("  ")

    fun buildDateLine(): String =
        SimpleDateFormat("dd.MM.yyyy  HH:mm", Locale.US).format(date)
}

/**
 * Transparent, zero-clutter watermark renderer for Optica captures.
 * Draws only the crisp emblem and label directly over the photo with a 100% transparent
 * background (no footer bar, no border, no divider, no EXIF/date clutter).
 */
object WatermarkProcessor {

    /**
     * Resolves display title for a watermark style and optional custom text.
     */
    fun resolveTitle(style: OpticaWatermarkStyle, customText: String): String = when (style) {
        OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO -> "Xiaomi Note 10 Pro"
        OpticaWatermarkStyle.MI_CC9_PRO -> "Mi CC9 Pro"
        OpticaWatermarkStyle.OPTICA -> "OPTICA"
        OpticaWatermarkStyle.CUSTOM -> customText.trim().ifEmpty { "Optica" }
    }

    /**
     * Draws the chosen transparent watermark directly onto [source] at the bottom-left corner,
     * keeping exact original image dimensions with zero background fill.
     */
    fun applyWatermark(
        source: Bitmap,
        style: OpticaWatermarkStyle,
        customText: String,
        @Suppress("UNUSED_PARAMETER") metadata: WatermarkMetadata = WatermarkMetadata(),
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 120 || h < 120) return source

        return try {
            val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                // Avoid duplicating extreme >64MP canvases to stay OOM-safe
                if (w.toLong() * h.toLong() > 64_000_000L) return source
                source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
            }
            val canvas = Canvas(target)
            drawTransparentWatermark(
                canvas = canvas,
                width = w,
                height = h,
                style = style,
                customText = customText,
            )
            target
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        }
    }

    private fun drawTransparentWatermark(
        canvas: Canvas,
        width: Int,
        height: Int,
        style: OpticaWatermarkStyle,
        customText: String,
    ) {
        val shortSide = minOf(width, height).toFloat()
        val textSizePx = (shortSide * 0.0285f).coerceAtLeast(18f)
        val marginX = shortSide * 0.042f
        val marginBottom = shortSide * 0.038f
        val shadowRadius = max(2.5f, textSizePx * 0.22f)
        val shadowDy = max(1f, textSizePx * 0.06f)
        val shadowColor = Color.argb(145, 0, 0, 0)
        val accentRed = Color.rgb(218, 36, 36)

        val title = resolveTitle(style, customText)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 255, 255)
            textSize = textSizePx
            typeface = Typeface.create(
                Typeface.SANS_SERIF,
                if (style == OpticaWatermarkStyle.CUSTOM) Typeface.NORMAL else Typeface.BOLD,
            )
            letterSpacing = if (style == OpticaWatermarkStyle.OPTICA) 0.14f else 0.015f
            setShadowLayer(shadowRadius, 0f, shadowDy, shadowColor)
        }

        val fm = titlePaint.fontMetrics
        val baselineY = height - marginBottom - fm.descent
        val visualCenterY = baselineY + (fm.ascent + fm.descent) * 0.5f
        var cursorX = marginX

        when (style) {
            OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO -> {
                val emblemR = textSizePx * 0.46f
                val cx = cursorX + emblemR
                val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = accentRed
                    setShadowLayer(shadowRadius, 0f, shadowDy, shadowColor)
                }
                canvas.drawCircle(cx, visualCenterY, emblemR, badgePaint)
                val innerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    this.style = Paint.Style.STROKE
                    strokeWidth = max(1.2f, emblemR * 0.16f)
                }
                canvas.drawCircle(cx, visualCenterY, emblemR * 0.54f, innerRing)
                cursorX += emblemR * 2f + textSizePx * 0.44f
                canvas.drawText(title, cursorX, baselineY, titlePaint)
            }
            OpticaWatermarkStyle.MI_CC9_PRO -> {
                canvas.drawText(title, cursorX, baselineY, titlePaint)
            }
            OpticaWatermarkStyle.OPTICA -> {
                val emblemR = textSizePx * 0.54f
                drawOpticaLensLogo(
                    canvas = canvas,
                    cx = cursorX + emblemR,
                    cy = visualCenterY,
                    radius = emblemR,
                    accentColor = accentRed,
                    shadowRadius = shadowRadius,
                    shadowDy = shadowDy,
                    shadowColor = shadowColor,
                )
                cursorX += emblemR * 2f + textSizePx * 0.42f
                canvas.drawText(title, cursorX, baselineY, titlePaint)
            }
            OpticaWatermarkStyle.CUSTOM -> {
                canvas.drawText(title, cursorX, baselineY, titlePaint)
            }
        }
    }

    /**
     * Draws Optica's minimalist camera-lens "O" emblem directly over the image
     * with a soft drop shadow and zero background fill.
     */
    private fun drawOpticaLensLogo(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        accentColor: Int,
        shadowRadius: Float,
        shadowDy: Float,
        shadowColor: Int,
    ) {
        val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = max(1.8f, radius * 0.22f)
            setShadowLayer(shadowRadius, 0f, shadowDy, shadowColor)
        }
        canvas.drawCircle(cx, cy, radius * 0.84f, outerStroke)

        val irisArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = max(1.1f, radius * 0.10f)
            strokeCap = Paint.Cap.ROUND
            setShadowLayer(shadowRadius * 0.6f, 0f, shadowDy * 0.6f, shadowColor)
        }
        val innerRect = RectF(
            cx - radius * 0.48f,
            cy - radius * 0.48f,
            cx + radius * 0.48f,
            cy + radius * 0.48f,
        )
        canvas.drawArc(innerRect, -55f, 110f, false, irisArcPaint)
        canvas.drawArc(innerRect, 125f, 110f, false, irisArcPaint)

        val centerPupil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 255, 255)
            style = Paint.Style.FILL
            setShadowLayer(shadowRadius * 0.6f, 0f, shadowDy * 0.6f, shadowColor)
        }
        canvas.drawCircle(cx, cy, radius * 0.18f, centerPupil)

        val redDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
            setShadowLayer(shadowRadius * 0.6f, 0f, shadowDy * 0.6f, shadowColor)
        }
        canvas.drawCircle(cx + radius * 0.68f, cy - radius * 0.68f, radius * 0.16f, redDot)
    }
}

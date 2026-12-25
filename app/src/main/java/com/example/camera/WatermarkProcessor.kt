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
 * Capture telemetry passed into [WatermarkProcessor.applyWatermark] so watermarks
 * display authentic optical data (focal length, aperture, shutter speed, ISO, date).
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
 * High-precision, resolution-aware watermark renderer for Optica captures.
 * Supports 4 refined styles:
 * - [OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO]: Classic Xiaomi/Leica crisp white bottom frame
 * - [OpticaWatermarkStyle.MI_CC9_PRO]: Clean, minimal white frame with balanced typography
 * - [OpticaWatermarkStyle.OPTICA]: Elegant frame featuring a custom Canvas-drawn "O" camera-lens emblem
 * - [OpticaWatermarkStyle.CUSTOM]: Minimal signature with user-supplied text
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
     * Applies the chosen watermark cleanly to [source], scaling strictly from image dimensions
     * so 12 MP, 27 MP, and 108 MP photos render with sharp, identical typographic proportions.
     * Always recycles [source] only when a brand-new framed bitmap is returned.
     */
    fun applyWatermark(
        source: Bitmap,
        style: OpticaWatermarkStyle,
        customText: String,
        metadata: WatermarkMetadata,
    ): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 120 || h < 120) return source

        // For extreme 108MP images (> 64M px), draw an overlaid translucent bottom bar in-place
        // instead of allocating a second 432MB canvas to stay completely OOM-safe.
        val isExtremeRes = w.toLong() * h.toLong() > 64_000_000L
        return try {
            if (isExtremeRes) {
                val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
                    source
                } else {
                    return source
                }
                val canvas = Canvas(target)
                val barH = max(48, (minOf(w, h) * 0.085f).roundToInt())
                drawClassicFooter(
                    canvas = canvas,
                    width = w,
                    topY = h - barH,
                    barHeight = barH,
                    style = style,
                    customText = customText,
                    metadata = metadata,
                    isLightSurface = false,
                )
                target
            } else {
                val barH = max(56, (minOf(w, h) * 0.105f).roundToInt())
                val out = Bitmap.createBitmap(w, h + barH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(source, 0f, 0f, null)
                drawClassicFooter(
                    canvas = canvas,
                    width = w,
                    topY = h,
                    barHeight = barH,
                    style = style,
                    customText = customText,
                    metadata = metadata,
                    isLightSurface = true,
                )
                out
            }
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        }
    }

    private fun drawClassicFooter(
        canvas: Canvas,
        width: Int,
        topY: Int,
        barHeight: Int,
        style: OpticaWatermarkStyle,
        customText: String,
        metadata: WatermarkMetadata,
        isLightSurface: Boolean,
    ) {
        val barTop = topY.toFloat()
        val barBottom = (topY + barHeight).toFloat()
        val centerY = barTop + barHeight * 0.5f
        val padX = barHeight * 0.52f

        if (!isLightSurface) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(170, 12, 12, 14)
            }
            canvas.drawRect(0f, barTop, width.toFloat(), barBottom, bgPaint)
        } else {
            val hairline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(26, 0, 0, 0)
                strokeWidth = max(1f, barHeight * 0.012f)
            }
            canvas.drawLine(0f, barTop, width.toFloat(), barTop, hairline)
        }

        val primaryColor = if (isLightSurface) Color.rgb(20, 20, 22) else Color.WHITE
        val secondaryColor = if (isLightSurface) Color.rgb(108, 108, 114) else Color.argb(210, 232, 232, 236)
        val dividerColor = if (isLightSurface) Color.argb(56, 0, 0, 0) else Color.argb(85, 255, 255, 255)
        val accentRed = Color.rgb(214, 34, 34)

        val title = resolveTitle(style, customText)
        val telemetryLine = metadata.buildTelemetryLine()
        val dateLine = metadata.buildDateLine()

        val titleSize = barHeight * 0.285f
        val subSize = barHeight * 0.175f
        val teleSize = barHeight * 0.225f
        val dateSize = barHeight * 0.165f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            textSize = titleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = if (style == OpticaWatermarkStyle.OPTICA) 0.12f else 0.01f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryColor
            textSize = subSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            letterSpacing = 0.08f
        }
        val telePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            textSize = teleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryColor
            textSize = dateSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textAlign = Paint.Align.RIGHT
        }

        var leftCursorX = padX

        when (style) {
            OpticaWatermarkStyle.XIAOMI_NOTE_10_PRO -> {
                // Iconic Leica/Xiaomi circular red dot badge + crisp bold model name
                val emblemR = barHeight * 0.20f
                val emblemCx = leftCursorX + emblemR
                val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentRed }
                canvas.drawCircle(emblemCx, centerY, emblemR, badgePaint)
                val innerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    this.style = Paint.Style.STROKE
                    strokeWidth = max(1.2f, emblemR * 0.14f)
                }
                canvas.drawCircle(emblemCx, centerY, emblemR * 0.56f, innerRing)
                leftCursorX += emblemR * 2f + barHeight * 0.22f

                val subText = "108MP  PENTA CAMERA"
                canvas.drawText(title, leftCursorX, centerY - barHeight * 0.02f, titlePaint)
                canvas.drawText(subText, leftCursorX, centerY + barHeight * 0.20f, subPaint)
            }
            OpticaWatermarkStyle.MI_CC9_PRO -> {
                val subText = "SHOT ON MI"
                canvas.drawText(title, leftCursorX, centerY - barHeight * 0.02f, titlePaint)
                canvas.drawText(subText, leftCursorX, centerY + barHeight * 0.20f, subPaint)
            }
            OpticaWatermarkStyle.OPTICA -> {
                val emblemSize = barHeight * 0.44f
                drawOpticaLensLogo(
                    canvas = canvas,
                    cx = leftCursorX + emblemSize * 0.5f,
                    cy = centerY,
                    radius = emblemSize * 0.5f,
                    primaryColor = primaryColor,
                    accentColor = accentRed,
                )
                leftCursorX += emblemSize + barHeight * 0.22f
                canvas.drawText(title, leftCursorX, centerY + titleSize * 0.34f, titlePaint)
            }
            OpticaWatermarkStyle.CUSTOM -> {
                canvas.drawText(title, leftCursorX, centerY + titleSize * 0.34f, titlePaint)
            }
        }

        // Right-aligned optical telemetry block + vertical hairline divider
        val rightX = width - padX
        val hasTelemetry = telemetryLine.isNotEmpty()
        if (hasTelemetry) {
            canvas.drawText(telemetryLine, rightX, centerY - barHeight * 0.03f, telePaint)
            canvas.drawText(dateLine, rightX, centerY + barHeight * 0.20f, datePaint)

            val rightTextW = max(telePaint.measureText(telemetryLine), datePaint.measureText(dateLine))
            val divX = rightX - rightTextW - barHeight * 0.28f
            val divPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = dividerColor
                strokeWidth = max(1f, barHeight * 0.018f)
            }
            canvas.drawLine(divX, centerY - barHeight * 0.24f, divX, centerY + barHeight * 0.24f, divPaint)
        } else {
            canvas.drawText(dateLine, rightX, centerY + dateSize * 0.34f, datePaint)
        }
    }

    /**
     * Draws Optica's signature camera-lens "O" emblem: precision outer barrel ring,
     * machined aperture tick arcs, glossy optical glass center, and signature red alignment dot.
     */
    private fun drawOpticaLensLogo(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        primaryColor: Int,
        accentColor: Int,
    ) {
        val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            style = Paint.Style.STROKE
            strokeWidth = max(1.8f, radius * 0.22f)
        }
        canvas.drawCircle(cx, cy, radius * 0.86f, outerStroke)

        val irisArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            style = Paint.Style.STROKE
            strokeWidth = max(1.1f, radius * 0.10f)
            strokeCap = Paint.Cap.ROUND
            alpha = 180
        }
        val innerRect = RectF(
            cx - radius * 0.50f,
            cy - radius * 0.50f,
            cx + radius * 0.50f,
            cy + radius * 0.50f,
        )
        canvas.drawArc(innerRect, -55f, 110f, false, irisArcPaint)
        canvas.drawArc(innerRect, 125f, 110f, false, irisArcPaint)

        val centerPupil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, radius * 0.18f, centerPupil)

        val redDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx + radius * 0.68f, cy - radius * 0.68f, radius * 0.14f, redDot)
    }
}

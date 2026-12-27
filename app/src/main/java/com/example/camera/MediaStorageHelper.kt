package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

object MediaStorageHelper {

    suspend fun saveJpegCapture(
        context: Context,
        jpegBytes: ByteArray,
        cameraId: String,
        badge: String,
        suffix: String? = null,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val safeBadge = badge.replace(Regex("[^A-Za-z0-9_-]"), "")
            val extra = if (suffix.isNullOrBlank()) "" else "_$suffix"
            val fileName = "IMG_${timestamp}_OPTICA_ID${cameraId}_${safeBadge}${extra}.jpg"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OPTICA")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Impossible de créer l'entrée MediaStore")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(jpegBytes)
                        out.flush()
                    } ?: error("Flux MediaStore indisponible")
                    val updateValues = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, updateValues, null, null)
                    uri
                } catch (t: Throwable) {
                    resolver.delete(uri, null, null)
                    throw t
                }
            } else {
                val dcimDir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DCIM),
                    "OPTICA",
                ).apply { mkdirs() }
                val targetFile = File(dcimDir, fileName)
                targetFile.writeBytes(jpegBytes)
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    targetFile,
                )
            }
        }
    }

    suspend fun saveDngCapture(
        context: Context,
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult,
        rawImage: Image,
        orientationDegrees: Int,
        cameraId: String,
        badge: String,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val safeBadge = badge.replace(Regex("[^A-Za-z0-9_-]"), "")
            val fileName = "RAW_${timestamp}_OPTICA_ID${cameraId}_${safeBadge}.dng"

            val exifOrientation = when (((orientationDegrees % 360) + 360) % 360) {
                90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
                180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
                270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
                else -> android.media.ExifInterface.ORIENTATION_NORMAL
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OPTICA")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Impossible de créer l'entrée DNG MediaStore")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        DngCreator(characteristics, captureResult).use { dngCreator ->
                            dngCreator.setOrientation(exifOrientation)
                            dngCreator.writeImage(out, rawImage)
                        }
                        out.flush()
                    } ?: error("Flux DNG MediaStore indisponible")
                    val updateValues = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, updateValues, null, null)
                    uri
                } catch (t: Throwable) {
                    resolver.delete(uri, null, null)
                    throw t
                }
            } else {
                val dcimDir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DCIM),
                    "OPTICA",
                ).apply { mkdirs() }
                val targetFile = File(dcimDir, fileName)
                targetFile.outputStream().use { out ->
                    DngCreator(characteristics, captureResult).use { dngCreator ->
                        dngCreator.setOrientation(exifOrientation)
                        dngCreator.writeImage(out, rawImage)
                    }
                }
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    targetFile,
                )
            }
        }
    }

    fun createTempVideoFile(context: Context, cameraId: String): File {
        val dir = File(context.cacheDir, "videos").apply { mkdirs() }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return File(dir, "VID_${timestamp}_OPTICA_ID${cameraId}.mp4")
    }

    suspend fun publishVideoToGallery(
        context: Context,
        tempFile: File,
        cameraId: String,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = tempFile.name
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OPTICA")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Impossible de créer l'entrée vidéo MediaStore")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        tempFile.inputStream().use { input ->
                            input.copyTo(out)
                        }
                        out.flush()
                    } ?: error("Flux vidéo MediaStore indisponible")
                    val updateValues = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, updateValues, null, null)
                    tempFile.delete()
                    uri
                } catch (t: Throwable) {
                    resolver.delete(uri, null, null)
                    throw t
                }
            } else {
                val dcimDir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DCIM),
                    "OPTICA",
                ).apply { mkdirs() }
                val dest = File(dcimDir, fileName)
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    dest,
                )
            }
        }
    }

    fun postProcessBitmapForRatioAndResolution(
        bitmap: Bitmap,
        targetAspectWidthOverHeight: Float?,
        upscaleTargetLongSide: Int? = null,
    ): Bitmap {
        var working = bitmap
        if (targetAspectWidthOverHeight != null && targetAspectWidthOverHeight > 0f) {
            val w = working.width
            val h = working.height
            val currentRatio = w.toFloat() / h.toFloat().coerceAtLeast(1f)
            val desiredRatio = if (w >= h) {
                if (targetAspectWidthOverHeight >= 1f) targetAspectWidthOverHeight else 1f / targetAspectWidthOverHeight
            } else {
                if (targetAspectWidthOverHeight <= 1f) targetAspectWidthOverHeight else 1f / targetAspectWidthOverHeight
            }
            if (abs(currentRatio - desiredRatio) > 0.025f) {
                val cropW: Int
                val cropH: Int
                if (currentRatio > desiredRatio) {
                    cropH = h
                    cropW = (h * desiredRatio).roundToInt().coerceIn(1, w)
                } else {
                    cropW = w
                    cropH = (w / desiredRatio).roundToInt().coerceIn(1, h)
                }
                val x = ((w - cropW) / 2).coerceAtLeast(0)
                val y = ((h - cropH) / 2).coerceAtLeast(0)
                val cropped = Bitmap.createBitmap(working, x, y, cropW, cropH)
                if (cropped !== working && working !== bitmap) {
                    working.recycle()
                }
                working = cropped
            }
        }

        if (upscaleTargetLongSide != null) {
            val curLong = maxOf(working.width, working.height)
            if (curLong in 1 until upscaleTargetLongSide) {
                // In-place unsharp detail boost before 108 MP scale (avoids extra 108 MB allocation)
                val sharpened = runCatching { applyMildDetailSharpen(working) }.getOrNull()
                if (sharpened != null && sharpened !== working) {
                    if (working !== bitmap) working.recycle()
                    working = sharpened
                }

                val scale = upscaleTargetLongSide.toFloat() / curLong.toFloat()
                val newW = (working.width * scale).roundToInt().coerceAtLeast(1)
                val newH = (working.height * scale).roundToInt().coerceAtLeast(1)

                System.gc()
                val runtime = Runtime.getRuntime()
                val freeBytes = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
                val neededArgbBytes = newW.toLong() * newH.toLong() * 4L

                // Prefer ARGB_8888 if heap has generous headroom; otherwise use dithered RGB_565 (half RAM)
                // so full 12032x9024 (108 MP) succeeds reliably on 512 MB largeHeap devices instead of capping to 27 MP.
                val targetConfig = if (freeBytes > neededArgbBytes + 96L * 1024L * 1024L) {
                    Bitmap.Config.ARGB_8888
                } else {
                    Bitmap.Config.RGB_565
                }

                val upscaled = tryScaleBitmapWithCanvas(working, newW, newH, targetConfig)
                    ?: if (targetConfig != Bitmap.Config.RGB_565) {
                        tryScaleBitmapWithCanvas(working, newW, newH, Bitmap.Config.RGB_565)
                    } else {
                        null
                    }
                    ?: run {
                        // Last-resort safe fallback only if memory is critically constrained
                        val safeLong = 9024.coerceAtMost(upscaleTargetLongSide)
                        val safeScale = safeLong.toFloat() / curLong.toFloat()
                        val sw = (working.width * safeScale).roundToInt().coerceAtLeast(1)
                        val sh = (working.height * safeScale).roundToInt().coerceAtLeast(1)
                        tryScaleBitmapWithCanvas(working, sw, sh, Bitmap.Config.RGB_565)
                    }

                if (upscaled != null && upscaled !== working) {
                    if (working !== bitmap) {
                        working.recycle()
                    }
                    working = upscaled
                }
            }
        }
        return working
    }

    /**
     * Multi-frame 108 MP Super-Resolution reconstruction:
     * Decodes each burst JPEG one-by-one into native C++ heap (liboptica_mfsr.so) so Java heap
     * never spikes, aligns sub-pixel local tiles, reconstructs 12032x9024 via Catmull-Rom drizzle
     * + edge-directed deconvolution, then crops to requested aspect ratio cleanly.
     */
    fun reconstruct108MpFromBurst(
        burstJpegs: List<ByteArray>,
        rotationDegrees: Int,
        targetAspectWidthOverHeight: Float?,
        targetLongSide: Int = 12032,
        sceneProfile: Int = -1,
    ): Bitmap? {
        if (burstJpegs.isEmpty()) return null

        val safeBurst = if (burstJpegs.size > 3) burstJpegs.take(3) else burstJpegs

        if (OpticaNativeEngine.isMfsrLoaded && safeBurst.size >= 2) {
            val handle = runCatching { OpticaNativeEngine.createMfsrSession() }.getOrDefault(0L)
            if (handle > 0L) {
                var baseW = 0
                var baseH = 0
                try {
                    for (bytes in safeBurst) {
                        val bmp = try {
                            decodeOrientedBitmap(bytes, rotationDegrees, preferRgb565 = true)
                        } catch (_: OutOfMemoryError) {
                            null
                        } ?: continue
                        if (baseW == 0) {
                            baseW = bmp.width
                            baseH = bmp.height
                        }
                        if (bmp.width == baseW && bmp.height == baseH) {
                            runCatching { OpticaNativeEngine.pushMfsrFrame(handle, bmp) }
                        }
                        bmp.recycle()
                    }
                    if (baseW > 0 && baseH > 0) {
                        val curLong = maxOf(baseW, baseH)
                        System.gc()
                        val runtime = Runtime.getRuntime()
                        val freeBytes = (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())).coerceAtLeast(0L)
                        // Guard output size so a 434MB ARGB_8888 bitmap doesn't trigger Linux OOM kill or 18s+ GC stalls on Snapdragon 730G
                        val effectiveLongSide = when {
                            targetLongSide >= 12000 && freeBytes < 360L * 1024L * 1024L -> 8192
                            targetLongSide >= 12000 && freeBytes < 620L * 1024L * 1024L -> 9024
                            targetLongSide >= 10000 && freeBytes < 220L * 1024L * 1024L -> 7200
                            else -> targetLongSide
                        }
                        val scale = effectiveLongSide.toFloat() / curLong.coerceAtLeast(1).toFloat()
                        val outW = (baseW * scale).roundToInt().coerceAtLeast(1)
                        val outH = (baseH * scale).roundToInt().coerceAtLeast(1)

                        val neededArgbBytes = outW.toLong() * outH.toLong() * 4L
                        val cfg = if (freeBytes > neededArgbBytes + 140L * 1024L * 1024L) {
                            Bitmap.Config.ARGB_8888
                        } else {
                            Bitmap.Config.RGB_565
                        }

                        val outBmp = try {
                            Bitmap.createBitmap(outW, outH, cfg)
                        } catch (_: OutOfMemoryError) {
                            val fallbackW = (outW * 0.75f).roundToInt().coerceAtLeast(1)
                            val fallbackH = (outH * 0.75f).roundToInt().coerceAtLeast(1)
                            try {
                                Bitmap.createBitmap(fallbackW, fallbackH, Bitmap.Config.RGB_565)
                            } catch (_: OutOfMemoryError) {
                                null
                            }
                        }
                        val executed = if (outBmp != null) {
                            try {
                                if (sceneProfile >= 0) {
                                    OpticaNativeEngine.executeMfsrWithProfile(handle, outBmp, sceneProfile)
                                } else {
                                    OpticaNativeEngine.executeMfsr(handle, outBmp)
                                }
                            } catch (_: Throwable) {
                                false
                            }
                        } else {
                            false
                        }
                        if (outBmp != null && executed) {
                            if (targetAspectWidthOverHeight != null && targetAspectWidthOverHeight > 0f) {
                                val cropped = postProcessBitmapForRatioAndResolution(
                                    bitmap = outBmp,
                                    targetAspectWidthOverHeight = targetAspectWidthOverHeight,
                                    upscaleTargetLongSide = null,
                                )
                                if (cropped !== outBmp) {
                                    outBmp.recycle()
                                    return cropped
                                }
                            }
                            return outBmp
                        }
                        outBmp?.recycle()
                    }
                } catch (_: OutOfMemoryError) {
                    System.gc()
                } finally {
                    runCatching { OpticaNativeEngine.releaseMfsrSession(handle) }
                }
            }
        }

        // Single-frame Kotlin/Detail fallback if native MFSR unavailable or OOM
        val single = try {
            decodeOrientedBitmap(burstJpegs.first(), rotationDegrees, preferRgb565 = false)
                ?: decodeOrientedBitmap(burstJpegs.first(), rotationDegrees, preferRgb565 = true)
        } catch (_: OutOfMemoryError) {
            try {
                decodeOrientedBitmap(burstJpegs.first(), rotationDegrees, preferRgb565 = true)
            } catch (_: OutOfMemoryError) {
                return null
            }
        } ?: return null
        if (sceneProfile >= 0) {
            runCatching { OpticaNativeEngine.applyAiSceneGrading(single, sceneProfile) }
        }
        val processed = try {
            postProcessBitmapForRatioAndResolution(
                bitmap = single,
                targetAspectWidthOverHeight = targetAspectWidthOverHeight,
                upscaleTargetLongSide = targetLongSide.coerceAtMost(9024),
            )
        } catch (_: OutOfMemoryError) {
            single
        }
        if (processed !== single) {
            single.recycle()
        }
        applyAdaptiveHighResPolish(processed)
        return processed
    }

    /**
     * Heap-safe sliding-window dual-scale acutance polish with shadow-noise coring so
     * upscaled 108 MP fallback images resolve genuine micro-detail without grain or halos.
     */
    private fun applyAdaptiveHighResPolish(bitmap: Bitmap) {
        if (bitmap.isRecycled || bitmap.config != Bitmap.Config.ARGB_8888 || !bitmap.isMutable) return
        val w = bitmap.width
        val h = bitmap.height
        if (w < 16 || h < 16) return
        if (OpticaNativeEngine.isDetailLoaded &&
            OpticaNativeEngine.enhanceDetail(bitmap, 0.44f, 0.55f)
        ) {
            return
        }
        // Avoid 15-40s pure-Kotlin freeze on 27-61 MP fallback frames when native liboptica_detail.so isn't loaded
        if (w.toLong() * h.toLong() > 24_000_000L) return
        try {
            val stripH = 64.coerceAtMost(h - 4)
            val inBuf = IntArray(w * (stripH + 4))
            val outBuf = IntArray(w * stripH)
            var yBase = 2
            while (yBase < h - 2) {
                val rows = minOf(stripH, (h - 2) - yBase)
                bitmap.getPixels(inBuf, 0, w, 0, yBase - 2, w, rows + 4)
                for (ly in 0 until rows) {
                    val o0 = ly * w
                    val o1 = (ly + 1) * w
                    val o2 = (ly + 2) * w
                    val o3 = (ly + 3) * w
                    val o4 = (ly + 4) * w
                    val dstOff = ly * w
                    outBuf[dstOff] = inBuf[o2]
                    outBuf[dstOff + 1] = inBuf[o2 + 1]
                    outBuf[dstOff + w - 2] = inBuf[o2 + w - 2]
                    outBuf[dstOff + w - 1] = inBuf[o2 + w - 1]
                    for (x in 2 until w - 2) {
                        val c = inBuf[o2 + x]
                        val a = c and -0x1000000
                        val r = (c ushr 16) and 0xFF
                        val g = (c ushr 8) and 0xFF
                        val b = c and 0xFF
                        val lc = (77 * r + 150 * g + 29 * b) / 256f
                        val avg1 = (
                            pixelLuma(inBuf[o2 + x - 1]) + pixelLuma(inBuf[o2 + x + 1]) +
                                pixelLuma(inBuf[o1 + x]) + pixelLuma(inBuf[o3 + x])
                            ) * 0.25f
                        val avg2 = (
                            pixelLuma(inBuf[o2 + x - 2]) + pixelLuma(inBuf[o2 + x + 2]) +
                                pixelLuma(inBuf[o0 + x]) + pixelLuma(inBuf[o4 + x])
                            ) * 0.25f
                        val hf1 = lc - avg1
                        val hf2 = lc - avg2
                        val edgeE = maxOf(abs(hf1), abs(hf2))
                        val coring = if (lc < 42f) 4.8f else 2.2f
                        if (edgeE > coring) {
                            val mask = ((edgeE - coring) / 11f).coerceIn(0f, 1f)
                            val delta = ((hf1 * 0.54f + hf2 * 0.26f) * mask).coerceIn(-22f, 22f).roundToInt()
                            val rr = (r + delta).coerceIn(0, 255)
                            val gg = (g + delta).coerceIn(0, 255)
                            val bb = (b + delta).coerceIn(0, 255)
                            outBuf[dstOff + x] = a or (rr shl 16) or (gg shl 8) or bb
                        } else {
                            outBuf[dstOff + x] = c
                        }
                    }
                }
                bitmap.setPixels(outBuf, 0, w, 0, yBase, w, rows)
                yBase += rows
            }
        } catch (_: Throwable) {
            // Preserve bitmap untouched if memory is tight
        }
    }

    private fun pixelLuma(p: Int): Float =
        (77 * ((p ushr 16) and 0xFF) + 150 * ((p ushr 8) and 0xFF) + 29 * (p and 0xFF)) / 256f

    private fun tryScaleBitmapWithCanvas(
        src: Bitmap,
        dstW: Int,
        dstH: Int,
        config: Bitmap.Config,
    ): Bitmap? {
        return try {
            val dst = Bitmap.createBitmap(dstW, dstH, config)
            val canvas = android.graphics.Canvas(dst)
            val matrix = android.graphics.Matrix().apply {
                setScale(dstW.toFloat() / src.width.toFloat(), dstH.toFloat() / src.height.toFloat())
            }
            val paint = android.graphics.Paint().apply {
                isFilterBitmap = true
                isDither = true
            }
            canvas.drawBitmap(src, matrix, paint)
            dst
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun applyMildDetailSharpen(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 16 || h < 16) return src
        val rowPrev = IntArray(w)
        val rowCur = IntArray(w)
        val rowNext = IntArray(w)
        val outRow = IntArray(w)
        val out = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        src.getPixels(rowPrev, 0, w, 0, 0, w, 1)
        src.getPixels(rowCur, 0, w, 0, 1, w, 1)

        val amount = 0.28f
        for (y in 1 until h - 1) {
            src.getPixels(rowNext, 0, w, 0, y + 1, w, 1)
            outRow[0] = rowCur[0]
            outRow[w - 1] = rowCur[w - 1]
            for (x in 1 until w - 1) {
                val c = rowCur[x]
                val l = rowCur[x - 1]
                val r = rowCur[x + 1]
                val u = rowPrev[x]
                val d = rowNext[x]

                val cr = (c shr 16) and 0xFF
                val cg = (c shr 8) and 0xFF
                val cb = c and 0xFF

                val avgR = (((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) + ((u shr 16) and 0xFF) + ((d shr 16) and 0xFF)) * 0.25f
                val avgG = (((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) + ((u shr 8) and 0xFF) + ((d shr 8) and 0xFF)) * 0.25f
                val avgB = ((l and 0xFF) + (r and 0xFF) + (u and 0xFF) + (d and 0xFF)) * 0.25f

                val nr = (cr + (cr - avgR) * amount).roundToInt().coerceIn(0, 255)
                val ng = (cg + (cg - avgG) * amount).roundToInt().coerceIn(0, 255)
                val nb = (cb + (cb - avgB) * amount).roundToInt().coerceIn(0, 255)
                outRow[x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            out.setPixels(outRow, 0, w, 0, y, w, 1)
            rowCur.copyInto(rowPrev)
            rowNext.copyInto(rowCur)
        }
        return out
    }

    fun compressBitmapToJpeg(bitmap: Bitmap, quality: Int = 95): ByteArray {
        val estCapacity = ((bitmap.width.toLong() * bitmap.height.toLong()) / 8L)
            .coerceIn(256L * 1024L, 16L * 1024L * 1024L)
            .toInt()
        return ByteArrayOutputStream(estCapacity).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }
    }

    fun decodeOrientedBitmap(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        preferRgb565: Boolean = false,
    ): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inMutable = !preferRgb565
            inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
        val normRot = ((rotationDegrees % 360) + 360) % 360
        if (normRot == 0) return decoded
        val matrix = android.graphics.Matrix().apply { postRotate(normRot.toFloat()) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) {
            decoded.recycle()
        }
        return rotated
    }

    fun applyHorizontalMirror(source: Bitmap): Bitmap {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return source
        return try {
            val matrix = android.graphics.Matrix().apply {
                preScale(-1f, 1f)
            }
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, false)
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Throwable) {
            source
        }
    }

    suspend fun writeTempDiagnosticReport(
        context: Context,
        reportText: String,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val reportsDir = File(context.cacheDir, "reports").apply { mkdirs() }
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(reportsDir, "optica_tucana_report_$timestamp.txt")
            file.writeText(reportText)
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
        }
    }
}

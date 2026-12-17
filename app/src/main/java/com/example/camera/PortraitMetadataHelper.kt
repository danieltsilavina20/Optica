package com.example.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

data class PortraitXmpMetadata(
    val apertureFStop: Float,
    val focusNormX: Float,
    val focusNormY: Float,
    val lensId: String,
    val maskWidth: Int,
    val maskHeight: Int,
    val editId: String,
)

data class EditablePortraitBundle(
    val editId: String,
    val sharpBitmap: Bitmap,
    val alphaMap: FloatArray,
    val maskWidth: Int,
    val maskHeight: Int,
    val metadata: PortraitXmpMetadata,
)

/**
 * Non-destructive Portrait metadata & local refocus bundle manager:
 * 1. Embeds standard GDepth/GFocus + OpticaPortrait XMP XML directly inside saved JPEG APP1.
 * 2. Persists a compact lossless PNG alpha mask + crisp sharp base JPEG under filesDir/portrait_edits/
 *    so users can interactively change aperture (f/1.4..f/8.0) and tap-to-refocus after capture.
 */
object PortraitMetadataHelper {

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val EDITS_DIR = "portrait_edits"
    private const val INDEX_DIR = "uri_index"
    private const val MAX_CACHED_PORTRAITS = 20

    fun newEditId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    fun buildPortraitXmpXml(meta: PortraitXmpMetadata): String {
        val fStop = String.format(Locale.US, "%.2f", meta.apertureFStop.coerceIn(1.4f, 8.0f))
        val fx = String.format(Locale.US, "%.4f", meta.focusNormX.coerceIn(0f, 1f))
        val fy = String.format(Locale.US, "%.4f", meta.focusNormY.coerceIn(0f, 1f))
        val safeLens = xmlEscape(meta.lensId)
        val safeEditId = xmlEscape(meta.editId)
        return buildString {
            append("""<x:xmpmeta xmlns:x="adobe:ns:meta/">""")
            append("""<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""")
            append("""<rdf:Description rdf:about="" """)
            append("""xmlns:GDepth="http://ns.google.com/photos/1.0/depthmap/" """)
            append("""xmlns:GFocus="http://ns.google.com/photos/1.0/focus/" """)
            append("""xmlns:GImage="http://ns.google.com/photos/1.0/image/" """)
            append("""xmlns:OpticaPortrait="http://optica.camera/ns/portrait/1.0/" """)
            append("""GDepth:Format="RangeLinear" """)
            append("""GDepth:Mime="image/png" """)
            append("""GDepth:Near="0.35" """)
            append("""GDepth:Far="6.0" """)
            append("""GFocus:FocalPointX="$fx" """)
            append("""GFocus:FocalPointY="$fy" """)
            append("""GImage:Mime="image/jpeg" """)
            append("""OpticaPortrait:ApertureFStop="$fStop" """)
            append("""OpticaPortrait:LensId="$safeLens" """)
            append("""OpticaPortrait:MaskWidth="${meta.maskWidth}" """)
            append("""OpticaPortrait:MaskHeight="${meta.maskHeight}" """)
            append("""OpticaPortrait:EditId="$safeEditId"/>""")
            append("""</rdf:RDF>""")
            append("""</x:xmpmeta>""")
        }
    }

    fun injectXmpIntoJpeg(jpegBytes: ByteArray, xmpXml: String): ByteArray {
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return jpegBytes
        }
        val headerBytes = XMP_HEADER.toByteArray(StandardCharsets.US_ASCII)
        val xmlBytes = xmpXml.toByteArray(StandardCharsets.UTF_8)
        val payloadLen = headerBytes.size + xmlBytes.size
        val segmentLength = payloadLen + 2
        if (segmentLength > 65535) return jpegBytes

        val xmpSegment = ByteArray(4 + payloadLen)
        xmpSegment[0] = 0xFF.toByte()
        xmpSegment[1] = 0xE1.toByte()
        xmpSegment[2] = ((segmentLength shr 8) and 0xFF).toByte()
        xmpSegment[3] = (segmentLength and 0xFF).toByte()
        System.arraycopy(headerBytes, 0, xmpSegment, 4, headerBytes.size)
        System.arraycopy(xmlBytes, 0, xmpSegment, 4 + headerBytes.size, xmlBytes.size)

        val out = ByteArrayOutputStream(jpegBytes.size + xmpSegment.size)
        // Write SOI
        out.write(jpegBytes, 0, 2)
        // Insert XMP APP1 right after SOI (or after APP0/APP1 if desired; placing after SOI is standard & safe)
        out.write(xmpSegment)

        // Copy remaining segments, skipping any pre-existing XMP APP1 to prevent duplicates
        var pos = 2
        while (pos + 3 < jpegBytes.size) {
            if (jpegBytes[pos] != 0xFF.toByte()) {
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                pos = jpegBytes.size
                break
            }
            val marker = jpegBytes[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) { // SOS or EOI -> stream rest verbatim
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                pos = jpegBytes.size
                break
            }
            if (marker == 0x00 || (marker in 0xD0..0xD7) || marker == 0x01) {
                out.write(jpegBytes, pos, 2)
                pos += 2
                continue
            }
            val segLen = ((jpegBytes[pos + 2].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 3].toInt() and 0xFF)
            if (segLen < 2 || pos + 2 + segLen > jpegBytes.size) {
                out.write(jpegBytes, pos, jpegBytes.size - pos)
                pos = jpegBytes.size
                break
            }
            val isExistingXmp = marker == 0xE1 && segLen - 2 >= headerBytes.size &&
                matchesAsciiPrefix(jpegBytes, pos + 4, headerBytes)
            if (!isExistingXmp) {
                out.write(jpegBytes, pos, 2 + segLen)
            }
            pos += 2 + segLen
        }
        if (pos < jpegBytes.size) {
            out.write(jpegBytes, pos, jpegBytes.size - pos)
        }
        return out.toByteArray()
    }

    fun extractXmpFromJpeg(jpegBytes: ByteArray): String? {
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return null
        }
        val headerBytes = XMP_HEADER.toByteArray(StandardCharsets.US_ASCII)
        var pos = 2
        while (pos + 3 < jpegBytes.size) {
            if (jpegBytes[pos] != 0xFF.toByte()) break
            val marker = jpegBytes[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            if (marker == 0x00 || (marker in 0xD0..0xD7) || marker == 0x01) {
                pos += 2
                continue
            }
            val segLen = ((jpegBytes[pos + 2].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 3].toInt() and 0xFF)
            if (segLen < 2 || pos + 2 + segLen > jpegBytes.size) break
            if (marker == 0xE1 && segLen - 2 >= headerBytes.size && matchesAsciiPrefix(jpegBytes, pos + 4, headerBytes)) {
                val xmlStart = pos + 4 + headerBytes.size
                val xmlLen = (segLen - 2) - headerBytes.size
                return String(jpegBytes, xmlStart, xmlLen, StandardCharsets.UTF_8)
            }
            pos += 2 + segLen
        }
        return null
    }

    fun parsePortraitXmpMetadata(xmpXml: String?): PortraitXmpMetadata? {
        if (xmpXml.isNullOrBlank()) return null
        val editId = extractXmlAttr(xmpXml, "OpticaPortrait:EditId") ?: return null
        val fStop = extractXmlAttr(xmpXml, "OpticaPortrait:ApertureFStop")?.toFloatOrNull() ?: 2.8f
        val fx = extractXmlAttr(xmpXml, "GFocus:FocalPointX")?.toFloatOrNull() ?: 0.5f
        val fy = extractXmlAttr(xmpXml, "GFocus:FocalPointY")?.toFloatOrNull() ?: 0.45f
        val lensId = extractXmlAttr(xmpXml, "OpticaPortrait:LensId") ?: "2"
        val maskW = extractXmlAttr(xmpXml, "OpticaPortrait:MaskWidth")?.toIntOrNull() ?: 0
        val maskH = extractXmlAttr(xmpXml, "OpticaPortrait:MaskHeight")?.toIntOrNull() ?: 0
        return PortraitXmpMetadata(
            apertureFStop = fStop.coerceIn(1.4f, 8.0f),
            focusNormX = fx.coerceIn(0f, 1f),
            focusNormY = fy.coerceIn(0f, 1f),
            lensId = lensId,
            maskWidth = maskW,
            maskHeight = maskH,
            editId = editId,
        )
    }

    fun saveEditablePortraitBundle(
        context: Context,
        savedUri: Uri,
        sharpBaseBitmap: Bitmap,
        alphaMap: FloatArray,
        maskW: Int,
        maskH: Int,
        meta: PortraitXmpMetadata,
    ): Boolean = runCatching {
        if (maskW <= 0 || maskH <= 0 || alphaMap.size < maskW * maskH) return false
        val rootDir = File(context.filesDir, EDITS_DIR).apply { mkdirs() }
        val bundleDir = File(rootDir, meta.editId).apply { mkdirs() }

        // Save sharp base image cleanly (JPEG 95 preserves full sensor detail in ~2-4 MB)
        File(bundleDir, "sharp.jpg").outputStream().use { out ->
            sharpBaseBitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }

        // Save alpha mask losslessly as PNG
        val maskPixels = IntArray(maskW * maskH) { i ->
            val v = (alphaMap[i].coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val maskBmp = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ARGB_8888)
        maskBmp.setPixels(maskPixels, 0, maskW, 0, 0, maskW, maskH)
        File(bundleDir, "mask.png").outputStream().use { out ->
            maskBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        maskBmp.recycle()

        // Save companion metadata text
        File(bundleDir, "meta.txt").writeText(
            listOf(
                meta.editId,
                meta.apertureFStop.toString(),
                meta.focusNormX.toString(),
                meta.focusNormY.toString(),
                meta.lensId,
                maskW.toString(),
                maskH.toString(),
            ).joinToString("\n"),
        )

        // Bind URI -> editId index
        val idxDir = File(rootDir, INDEX_DIR).apply { mkdirs() }
        File(idxDir, hashUri(savedUri)).writeText(meta.editId)

        pruneOldBundles(rootDir)
        true
    }.getOrDefault(false)

    fun loadEditablePortraitBundle(context: Context, uri: Uri): EditablePortraitBundle? = runCatching {
        val rootDir = File(context.filesDir, EDITS_DIR)
        if (!rootDir.exists()) return null

        val idxFile = File(File(rootDir, INDEX_DIR), hashUri(uri))
        var editId = if (idxFile.exists()) idxFile.readText().trim() else ""

        // Fallback: inspect XMP directly inside the ContentResolver JPEG stream
        if (editId.isEmpty()) {
            val xmpMeta = context.contentResolver.openInputStream(uri)?.use { stream ->
                val head = ByteArray(minOf(131072, stream.available().coerceAtLeast(65536)))
                val n = stream.read(head)
                if (n > 4) parsePortraitXmpMetadata(extractXmpFromJpeg(head.copyOf(n))) else null
            }
            if (xmpMeta != null) editId = xmpMeta.editId
        }
        if (editId.isEmpty()) return null

        val bundleDir = File(rootDir, editId)
        val sharpFile = File(bundleDir, "sharp.jpg")
        val maskFile = File(bundleDir, "mask.png")
        val metaFile = File(bundleDir, "meta.txt")
        if (!sharpFile.exists() || !maskFile.exists() || !metaFile.exists()) return null

        val lines = metaFile.readLines()
        if (lines.size < 7) return null
        val meta = PortraitXmpMetadata(
            editId = lines[0],
            apertureFStop = lines[1].toFloatOrNull() ?: 2.8f,
            focusNormX = lines[2].toFloatOrNull() ?: 0.5f,
            focusNormY = lines[3].toFloatOrNull() ?: 0.45f,
            lensId = lines[4],
            maskWidth = lines[5].toIntOrNull() ?: 0,
            maskHeight = lines[6].toIntOrNull() ?: 0,
        )

        val sharpOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sharpBitmap = BitmapFactory.decodeFile(sharpFile.absolutePath, sharpOpts) ?: return null
        val maskBitmap = BitmapFactory.decodeFile(maskFile.absolutePath, sharpOpts) ?: run {
            sharpBitmap.recycle()
            return null
        }

        val mw = maskBitmap.width
        val mh = maskBitmap.height
        val maskPixels = IntArray(mw * mh)
        maskBitmap.getPixels(maskPixels, 0, mw, 0, 0, mw, mh)
        maskBitmap.recycle()

        val alphaMap = FloatArray(mw * mh) { i ->
            ((maskPixels[i] shr 16) and 0xFF) / 255f
        }

        EditablePortraitBundle(
            editId = editId,
            sharpBitmap = sharpBitmap,
            alphaMap = alphaMap,
            maskWidth = mw,
            maskHeight = mh,
            metadata = meta.copy(maskWidth = mw, maskHeight = mh),
        )
    }.getOrNull()

    private fun pruneOldBundles(rootDir: File) {
        val dirs = rootDir.listFiles { f -> f.isDirectory && f.name != INDEX_DIR } ?: return
        if (dirs.size <= MAX_CACHED_PORTRAITS) return
        dirs.sortedBy { it.lastModified() }
            .take(dirs.size - MAX_CACHED_PORTRAITS)
            .forEach { it.deleteRecursively() }
    }

    private fun hashUri(uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun matchesAsciiPrefix(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset + prefix.size > data.size) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun extractXmlAttr(xml: String, attrName: String): String? {
        val token = "$attrName=\""
        val start = xml.indexOf(token)
        if (start < 0) return null
        val valStart = start + token.length
        val end = xml.indexOf('"', valStart)
        if (end <= valStart) return null
        return xml.substring(valStart, end)
    }

    private fun xmlEscape(v: String): String =
        v.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}

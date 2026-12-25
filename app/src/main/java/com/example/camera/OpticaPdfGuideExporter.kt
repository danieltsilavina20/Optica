package com.example.camera

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.camera.model.CameraNodeInfo
import com.example.camera.model.TucanaHalCapabilities
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates a clean, multi-page A4 Leica-styled reproduction & technical specification PDF
 * directly on-device via Android's native PdfDocument API (zero external dependencies).
 */
object OpticaPdfGuideExporter {

    private const val PAGE_W = 595 // A4 width in pt (72 dpi)
    private const val PAGE_H = 842 // A4 height in pt
    private const val MARGIN_X = 42f
    private const val CONTENT_W = PAGE_W - MARGIN_X * 2f

    private const val LEICA_DARK = "#0E0E10"
    private const val LEICA_RED = "#D92B24"
    private const val INK_DARK = "#18181A"
    private const val INK_MUTED = "#686660"
    private const val RULE_COLOR = "#D8D5CF"
    private const val CARD_BG = "#F5F3EF"

    fun generateGuidePdf(
        context: Context,
        cameras: List<CameraNodeInfo>,
        halCapabilities: TucanaHalCapabilities,
    ): Result<Uri> = runCatching {
        val doc = PdfDocument()
        val dateStr = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).format(Date())

        val bgPaint = Paint().apply { color = Color.WHITE }
        val cardPaint = Paint().apply { color = Color.parseColor(CARD_BG) }
        val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(LEICA_RED) }
        val darkBannerPaint = Paint().apply { color = Color.parseColor(LEICA_DARK) }
        val rulePaint = Paint().apply {
            color = Color.parseColor(RULE_COLOR)
            strokeWidth = 0.75f
        }

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8C5BE")
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val kpiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(LEICA_RED)
            textSize = 8.5f
            letterSpacing = 0.14f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val h2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(INK_DARK)
            textSize = 14f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(INK_DARK)
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(INK_MUTED)
            textSize = 8.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(INK_DARK)
            textSize = 8.2f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }

        // ---- PAGE 1: Cover, Architecture & Tucana Sensors ----
        val p1 = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, 1).create())
        val c1 = p1.canvas
        c1.drawRect(0f, 0f, PAGE_W.toFloat(), PAGE_H.toFloat(), bgPaint)
        c1.drawRect(0f, 0f, PAGE_W.toFloat(), 148f, darkBannerPaint)
        c1.drawCircle(MARGIN_X + 6f, 44f, 6f, redPaint)
        c1.drawText("OPTICA · TUCANA", MARGIN_X + 20f, 47f, kpiPaint)
        c1.drawText("Guide de reproduction technique", MARGIN_X, 88f, titlePaint)
        c1.drawText(
            "APK autonome sans Magisk · Zoom rack-focus · Portrait optique · Leica UI · Généré le $dateStr",
            MARGIN_X,
            114f,
            subtitlePaint,
        )

        var y = 182f
        c1.drawText("01 / PRÉREQUIS & ARCHITECTURE AUTONOME", MARGIN_X, y, kpiPaint)
        y += 18f
        c1.drawText("Compilation APK autonome (sans module Magisk)", MARGIN_X, y, h2Paint)
        y += 14f
        c1.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f

        y = drawWrappedParagraph(
            c1,
            "Optica fonctionne désormais comme une application Android standard installable directement par APK, " +
                "sans privilèges système, sans root et sans module Magisk. Les capteurs physiques Camera2, " +
                "le moteur natif C++20/NEON et les modèles de segmentation embarqués fonctionnent 100 % hors-ligne " +
                "y compris sur les custom ROM sans Google Play Services.",
            MARGIN_X,
            y,
            CONTENT_W,
            bodyPaint,
            13.5f,
        )

        y += 10f
        c1.drawRoundRect(MARGIN_X, y, MARGIN_X + CONTENT_W, y + 72f, 8f, 8f, cardPaint)
        var cy = y + 18f
        c1.drawText("Outillage requis : JDK 21 · Android SDK · NDK r27 · CMake 3.22+", MARGIN_X + 12f, cy, bodyPaint)
        cy += 16f
        c1.drawText("./gradlew :app:testDebugUnitTest --no-daemon", MARGIN_X + 12f, cy, monoPaint)
        cy += 14f
        c1.drawText("./gradlew assembleDebug --no-daemon", MARGIN_X + 12f, cy, monoPaint)
        cy += 14f
        c1.drawText("APK produit : app/build/outputs/apk/debug/app-debug.apk", MARGIN_X + 12f, cy, mutedPaint)
        y += 94f

        c1.drawText("02 / CARTOGRAPHIE DES CAPTEURS TUCANA (MI NOTE 10)", MARGIN_X, y, kpiPaint)
        y += 18f
        c1.drawText("IDs Camera2 physiques exploités & profil détecté", MARGIN_X, y, h2Paint)
        y += 14f
        c1.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f

        val sensorLines = listOf(
            "ID 0 · Principal 108 MP (f/1.69, 27mm) — Photo, 108 MP, HDR+, Nuit, Portrait",
            "ID 1 · Frontal 32 MP (Selfie) — Portrait optique dédié & miroir aperçu",
            "ID 2 · Téléobjectif 2x 12 MP (f/2.0, 50mm, Dual Pixel AF) — Portrait Leica 50mm",
            "ID 3 · Ultra grand-angle 20 MP (0.6x) — Paysage & zoom continu",
            "ID 4 · Super Macro 2 MP (0.4x) — Mise au point rapprochée",
            "ID 5 · Périscope 5x OIS — Profil silencieux OPMODE_61444_LMC + repli automatique",
        )
        sensorLines.forEach { line ->
            c1.drawCircle(MARGIN_X + 4f, y - 3f, 2.2f, redPaint)
            c1.drawText(line, MARGIN_X + 14f, y, bodyPaint)
            y += 16f
        }

        y += 8f
        val detectedSummary = if (cameras.isNotEmpty()) {
            "Capteurs détectés sur cet appareil : ${cameras.joinToString { "ID ${it.id} (${it.shortBadge})" }} · " +
                "SAT logique : ${if (halCapabilities.canUseLogicalSatZoom()) "Actif" else "Fallback physique"}"
        } else {
            "Rôle autonome actif : bascule fluide sur les capteurs physiques standards."
        }
        y = drawWrappedParagraph(c1, detectedSummary, MARGIN_X, y, CONTENT_W, mutedPaint, 12.5f)

        y += 20f
        c1.drawText("03 / ZOOM CONTINU & TRANSITION RACK-FOCUS", MARGIN_X, y, kpiPaint)
        y += 18f
        c1.drawText("Transition optique naturelle sans coupure ni carte volante", MARGIN_X, y, h2Paint)
        y += 14f
        c1.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f
        y = drawWrappedParagraph(
            c1,
            "Lors du passage entre deux capteurs physiques (Macro 0.4x <-> 0.6x <-> 1x <-> 2x <-> 5x), " +
                "Optica remplace toute coupe franche par un tirage de point optique progressif (rack-focus) : " +
                "le flux sortant se défocalise brièvement (0 -> 20 dp sur Android 12+ via RenderEffect, " +
                "ou voile d'exposition doux + respiration focale 1.00 -> 1.032 sur les versions antérieures), " +
                "maintient la continuité d'échelle pendant l'ouverture du nouveau capteur, puis rétablit " +
                "une netteté franche en 280 ms. Hystérésis des seuils : Macro 0.48/0.52x, UW 0.94/0.99x, " +
                "Main 1.92/2.02x, Télé 2x 4.82/5.05x.",
            MARGIN_X,
            y,
            CONTENT_W,
            bodyPaint,
            13.5f,
        )

        drawFooter(c1, 1, 2)
        doc.finishPage(p1)

        // ---- PAGE 2: Portrait Pipeline, Leica UI, Assets & CI ----
        val p2 = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, 2).create())
        val c2 = p2.canvas
        c2.drawRect(0f, 0f, PAGE_W.toFloat(), PAGE_H.toFloat(), bgPaint)
        c2.drawRect(0f, 0f, PAGE_W.toFloat(), 58f, darkBannerPaint)
        c2.drawCircle(MARGIN_X + 5f, 29f, 4.5f, redPaint)
        c2.drawText("OPTICA · PIPELINE OPTIQUE, INTERFACE LEICA & CI/CD", MARGIN_X + 18f, 32f, kpiPaint)

        y = 92f
        c2.drawText("04 / MODE PORTRAIT & BOKEH OPTIQUE CORRIGÉ", MARGIN_X, y, kpiPaint)
        y += 18f
        c2.drawText("Dual-Kawase prémultiplié (Live) & FBO Disque 64-taps (Photo)", MARGIN_X, y, h2Paint)
        y += 14f
        c2.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f

        val portraitPoints = listOf(
            "Live 60 fps : masque asynchrone 320×240 (<= 15 fps) lissé par joint-bilateral doux " +
                "(exp(-dot(dc,dc)*12.0)), puis pyramide Dual-Kawase prémultipliée en lumière linéaire " +
                "sans double tonemap ni découpage dur sur les contours.",
            "Capture haute précision : remplissage morphologique des trous déplacé sur le masque " +
                "basse résolution (~25× plus rapide), transitions d'alpha continues via smoothStep.",
            "Rendu FBO hors-écran : ajout d'une vraie passe nearBlurFbo (rayon 0.34×) entre le sujet " +
                "net et le disque de confusion 64-taps (oeil-de-chat + hautes lumières), plus vignettage " +
                "Summilux appliqué uniformément sur toute l'image pour supprimer tout halo.",
            "Édition non destructive : sauvegarde du masque et de la photo nette permettant de " +
                "modifier l'ouverture (f/1.4 à f/8.0) et le point de netteté après la prise de vue.",
        )
        portraitPoints.forEach { pt ->
            y = drawWrappedParagraph(c2, "• $pt", MARGIN_X, y, CONTENT_W, bodyPaint, 13.5f)
            y += 6f
        }

        y += 14f
        c2.drawText("05 / MODÈLES IA EMBARQUÉS (100 % HORS-LIGNE)", MARGIN_X, y, kpiPaint)
        y += 18f
        c2.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f
        c2.drawRoundRect(MARGIN_X, y, MARGIN_X + CONTENT_W, y + 70f, 8f, 8f, cardPaint)
        var ay = y + 19f
        c2.drawText("app/src/main/assets/selfie_multiclass_256x256.tflite  (16.3 Mo — Portrait multi-classe)", MARGIN_X + 12f, ay, monoPaint)
        ay += 16f
        c2.drawText("app/src/main/assets/selfie_segmenter.tflite             (250 Ko — Live rapide)", MARGIN_X + 12f, ay, monoPaint)
        ay += 16f
        c2.drawText("app/src/main/assets/u2netp.onnx                         (4.6 Mo — Objets / AI Cam)", MARGIN_X + 12f, ay, monoPaint)
        y += 92f

        c2.drawText("06 / ESTHÉTIQUE LEICA & MODES PERSONNALISABLES", MARGIN_X, y, kpiPaint)
        y += 18f
        c2.drawText("Interface épurée, tiroir minimal et personnalisation DataStore", MARGIN_X, y, h2Paint)
        y += 14f
        c2.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f
        y = drawWrappedParagraph(
            c2,
            "Palette matte obsidienne (#0A0A0B), encre argent chaud (#F3F1EC), gris titane (#9A9790) " +
                "et accent rouge vermillon Leica (#D92B24) réservé aux repères essentiels. " +
                "La barre inférieure affiche par défaut uniquement 3 modes (Portrait, Photo, Vidéo). " +
                "Glisser la barre vers le haut élève les modes actifs dans un tiroir dépoli minimal " +
                "donnant accès aux objectifs rapides et au raccourci « Personnaliser les modes ». " +
                "Les préférences sont persistées via Jetpack DataStore (clé enabled_modes).",
            MARGIN_X,
            y,
            CONTENT_W,
            bodyPaint,
            13.5f,
        )

        y += 18f
        c2.drawText("07 / PIPELINE GITHUB ACTIONS & ARTEFACTS", MARGIN_X, y, kpiPaint)
        y += 18f
        c2.drawLine(MARGIN_X, y, MARGIN_X + CONTENT_W, y, rulePaint)
        y += 16f
        c2.drawRoundRect(MARGIN_X, y, MARGIN_X + CONTENT_W, y + 72f, 8f, 8f, cardPaint)
        var ciy = y + 19f
        c2.drawText("Workflow : .github/workflows/build.yml (déclenché à chaque push)", MARGIN_X + 12f, ciy, bodyPaint)
        ciy += 16f
        c2.drawText("1. Overlay ROM : Optica-MIO-Kitchen-Overlay.zip (org.lineageos.aperture)", MARGIN_X + 12f, ciy, mutedPaint)
        ciy += 14f
        c2.drawText("2. APK Test Dev : Optica-Standalone-Dev.apk (org.lineageos.aperture.dev)", MARGIN_X + 12f, ciy, mutedPaint)
        ciy += 14f
        c2.drawText("3. Guide PDF : Optica-Guide-Reproduction-PDF (OPTICA_GUIDE_REPRODUCTION.pdf)", MARGIN_X + 12f, ciy, mutedPaint)
        y += 96f

        y = drawWrappedParagraph(
            c2,
            "Dépannage rapide : si l'écran semble figé sur ID 5 (périscope), Optica bascule automatiquement " +
                "sur le profil OPMODE compatible. En mode Portrait sans sujet humain, l'aperçu reste " +
                "net jusqu'à ce qu'un visage entre dans le cadre ou qu'un objet soit touché à l'écran.",
            MARGIN_X,
            y,
            CONTENT_W,
            mutedPaint,
            12.5f,
        )

        drawFooter(c2, 2, 2)
        doc.finishPage(p2)

        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val file = File(dir, "OPTICA_GUIDE_REPRODUCTION.pdf")
        FileOutputStream(file).use { out ->
            doc.writeTo(out)
        }
        doc.close()

        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
    }

    private fun drawWrappedParagraph(
        canvas: android.graphics.Canvas,
        text: String,
        x: Float,
        startY: Float,
        maxWidth: Float,
        paint: Paint,
        lineHeight: Float,
    ): Float {
        var y = startY
        val words = text.split(" ")
        val line = StringBuilder()
        for (word in words) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (paint.measureText(candidate) <= maxWidth) {
                line.clear()
                line.append(candidate)
            } else {
                canvas.drawText(line.toString(), x, y, paint)
                y += lineHeight
                line.clear()
                line.append(word)
            }
        }
        if (line.isNotEmpty()) {
            canvas.drawText(line.toString(), x, y, paint)
            y += lineHeight
        }
        return y
    }

    private fun drawFooter(canvas: android.graphics.Canvas, page: Int, total: Int) {
        val rulePaint = Paint().apply {
            color = Color.parseColor(RULE_COLOR)
            strokeWidth = 0.6f
        }
        val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(INK_MUTED)
            textSize = 8f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        canvas.drawLine(MARGIN_X, PAGE_H - 36f, MARGIN_X + CONTENT_W, PAGE_H - 36f, rulePaint)
        canvas.drawText("OPTICA · Xiaomi Mi Note 10 (tucana) · Guide autonome", MARGIN_X, PAGE_H - 22f, footPaint)
        val pLabel = "$page / $total"
        canvas.drawText(pLabel, MARGIN_X + CONTENT_W - footPaint.measureText(pLabel), PAGE_H - 22f, footPaint)
    }
}

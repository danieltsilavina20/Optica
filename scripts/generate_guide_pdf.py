#!/usr/bin/env python3
"""
Generates docs/OPTICA_GUIDE_REPRODUCTION.pdf — a complete, Leica-styled A4
technical & reproduction guide for Optica (Mi Note 10 / tucana, standalone APK).

Zero external dependencies: pure Python 3 PDF 1.4 vector generator with
WinAnsiEncoding support for French accents and exact xref byte offsets.
"""

from pathlib import Path
from typing import List, Tuple

PAGE_W = 595.28  # A4 width in pt
PAGE_H = 841.89  # A4 height in pt
MARGIN_X = 42.0
CONTENT_W = PAGE_W - 2 * MARGIN_X

# Softened Leica Editorial Palette (0.0 - 1.0 RGB)
C_OBSIDIAN = (0.063, 0.063, 0.071)   # #101012
C_DARK_CARD = (0.082, 0.082, 0.094)  # #151518
C_RED = (0.761, 0.357, 0.329)        # #C25B54 (Soft Cinnabar Red)
C_INK = (0.086, 0.086, 0.094)        # #161618
C_MUTED = (0.373, 0.365, 0.345)      # #5F5D58
C_LIGHT_INK = (0.925, 0.914, 0.886)  # #ECE9E2
C_SILVER = (0.640, 0.625, 0.596)     # #A3A098
C_PARCHMENT = (0.961, 0.953, 0.937)  # #F5F3EF
C_WHITE = (1.0, 1.0, 1.0)
C_RULE = (0.847, 0.835, 0.812)       # #D8D5CF
C_CODE_BG = (0.933, 0.925, 0.910)    # #EEECE8
C_GREEN = (0.145, 0.486, 0.278)      # #257C47

WIN_ANSI_MAP = {
    "\u2014": "\x97",  # em dash
    "\u2013": "\x96",  # en dash
    "\u2018": "\x91",  # left single quote
    "\u2019": "\x92",  # right single quote
    "\u201c": "\x93",  # left double quote
    "\u201d": "\x94",  # right double quote
    "\u2026": "\x85",  # ellipsis
    "\u2022": "\x95",  # bullet
    "\u2192": "->",
    "\u2264": "<=",
    "\u2265": ">=",
    "\u00a0": " ",
}


def pdf_escape(text: str) -> bytes:
    """Encodes Unicode text into WinAnsiEncoding bytes safe for PDF string literals."""
    for src, dst in WIN_ANSI_MAP.items():
        text = text.replace(src, dst)
    raw = text.encode("latin-1", errors="replace")
    out = bytearray()
    for b in raw:
        if b in (ord("\\"), ord("("), ord(")")):
            out.append(ord("\\"))
            out.append(b)
        elif b < 0x20:
            out.append(ord(" "))
        else:
            out.append(b)
    return bytes(out)


def char_width_em(ch: str, font_key: str) -> float:
    """Conservative Helvetica / Courier width estimate in em units."""
    if font_key == "F3":  # Courier monospace
        return 0.60
    if ch in "ilIjtf.,:;!|'\"()[] ":
        return 0.28
    if ch in "mwMW@%":
        return 0.80 if font_key == "F2" else 0.75
    if ch.isupper():
        return 0.68 if font_key == "F2" else 0.62
    if ch.isdigit():
        return 0.56
    return 0.53 if font_key == "F2" else 0.49


def estimate_width(text: str, size: float, font_key: str) -> float:
    return sum(char_width_em(c, font_key) for c in text) * size


def wrap_text(text: str, max_w: float, size: float, font_key: str = "F1") -> List[str]:
    if not text:
        return [""]
    words = text.split(" ")
    lines: List[str] = []
    cur = ""
    for w in words:
        candidate = w if not cur else f"{cur} {w}"
        if estimate_width(candidate, size, font_key) <= max_w:
            cur = candidate
        else:
            if cur:
                lines.append(cur)
            cur = w
    if cur:
        lines.append(cur)
    return lines


class PageBuilder:
    def __init__(self, page_num: int, total_pages: int):
        self.page_num = page_num
        self.total_pages = total_pages
        self.ops: List[bytes] = []

    def _rgb_fill(self, c: Tuple[float, float, float]) -> None:
        self.ops.append(f"{c[0]:.3f} {c[1]:.3f} {c[2]:.3f} rg\n".encode("ascii"))

    def _rgb_stroke(self, c: Tuple[float, float, float]) -> None:
        self.ops.append(f"{c[0]:.3f} {c[1]:.3f} {c[2]:.3f} RG\n".encode("ascii"))

    def rect(self, x: float, y_top: float, w: float, h: float, fill=None, stroke=None, lw: float = 0.6) -> None:
        y = PAGE_H - y_top - h
        if fill is not None:
            self._rgb_fill(fill)
        if stroke is not None:
            self._rgb_stroke(stroke)
            self.ops.append(f"{lw:.2f} w\n".encode("ascii"))
        op = "B" if (fill and stroke) else ("f" if fill else "S")
        self.ops.append(f"{x:.2f} {y:.2f} {w:.2f} {h:.2f} re {op}\n".encode("ascii"))

    def circle(self, cx: float, cy_top: float, r: float, fill=None) -> None:
        cy = PAGE_H - cy_top
        k = 0.5522847498 * r
        if fill is not None:
            self._rgb_fill(fill)
        cmds = [
            f"{cx + r:.2f} {cy:.2f} m",
            f"{cx + r:.2f} {cy + k:.2f} {cx + k:.2f} {cy + r:.2f} {cx:.2f} {cy + r:.2f} c",
            f"{cx - k:.2f} {cy + r:.2f} {cx - r:.2f} {cy + k:.2f} {cx - r:.2f} {cy:.2f} c",
            f"{cx - r:.2f} {cy - k:.2f} {cx - k:.2f} {cy - r:.2f} {cx:.2f} {cy - r:.2f} c",
            f"{cx + k:.2f} {cy - r:.2f} {cx + r:.2f} {cy - k:.2f} {cx + r:.2f} {cy:.2f} c",
            "f",
        ]
        self.ops.append(("\n".join(cmds) + "\n").encode("ascii"))

    def line(self, x1: float, y1_top: float, x2: float, y2_top: float, color=C_RULE, lw: float = 0.6) -> None:
        y1 = PAGE_H - y1_top
        y2 = PAGE_H - y2_top
        self._rgb_stroke(color)
        self.ops.append(f"{lw:.2f} w {x1:.2f} {y1:.2f} m {x2:.2f} {y2:.2f} l S\n".encode("ascii"))

    def text(self, x: float, y_top: float, s: str, size: float = 9.5, font: str = "F1", color=C_INK) -> None:
        y = PAGE_H - y_top
        self._rgb_fill(color)
        esc = pdf_escape(s)
        self.ops.append(
            b"BT /" + font.encode("ascii") + f" {size:.2f} Tf 1 0 0 1 {x:.2f} {y:.2f} Tm (".encode("ascii")
            + esc
            + b") Tj ET\n"
        )

    def paragraph(
        self,
        x: float,
        y_top: float,
        s: str,
        max_w: float,
        size: float = 9.2,
        leading: float = 13.5,
        font: str = "F1",
        color=C_INK,
    ) -> float:
        lines = wrap_text(s, max_w, size, font)
        cy = y_top
        for ln in lines:
            self.text(x, cy, ln, size=size, font=font, color=color)
            cy += leading
        return cy

    def section_header(self, y_top: float, num: str, title: str) -> float:
        self.circle(MARGIN_X + 3.0, y_top - 3.0, 2.6, fill=C_RED)
        self.text(MARGIN_X + 11.0, y_top, f"{num}  ·  {title.upper()}", size=8.4, font="F2", color=C_RED)
        self.line(MARGIN_X, y_top + 6.0, PAGE_W - MARGIN_X, y_top + 6.0, color=C_RULE, lw=0.6)
        return y_top + 22.0

    def code_block(self, y_top: float, lines: List[str], font_size: float = 8.0) -> float:
        line_h = font_size + 4.2
        box_h = 16.0 + len(lines) * line_h
        self.rect(MARGIN_X, y_top, CONTENT_W, box_h, fill=C_CODE_BG, stroke=C_RULE, lw=0.5)
        self.rect(MARGIN_X, y_top, 2.6, box_h, fill=C_OBSIDIAN)
        cy = y_top + 14.0
        for ln in lines:
            self.text(MARGIN_X + 11.0, cy, ln, size=font_size, font="F3", color=C_INK)
            cy += line_h
        return y_top + box_h + 12.0

    def callout_card(self, y_top: float, title: str, body: str, accent=C_RED) -> float:
        body_lines = wrap_text(body, CONTENT_W - 28.0, 8.8, "F1")
        box_h = 28.0 + len(body_lines) * 12.8 + 8.0
        self.rect(MARGIN_X, y_top, CONTENT_W, box_h, fill=C_PARCHMENT, stroke=C_RULE, lw=0.5)
        self.rect(MARGIN_X, y_top, 3.0, box_h, fill=accent)
        self.text(MARGIN_X + 13.0, y_top + 17.0, title, size=9.2, font="F2", color=C_INK)
        cy = y_top + 31.0
        for ln in body_lines:
            self.text(MARGIN_X + 13.0, cy, ln, size=8.8, font="F1", color=C_MUTED)
            cy += 12.8
        return y_top + box_h + 12.0

    def draw_header_band(self, subtitle: str) -> float:
        self.rect(0, 0, PAGE_W, 44.0, fill=C_OBSIDIAN)
        self.circle(MARGIN_X + 4.0, 22.0, 3.5, fill=C_RED)
        self.text(MARGIN_X + 14.0, 25.5, "OPTICA  ·  MI NOTE 10 (TUCANA)", size=8.2, font="F2", color=C_LIGHT_INK)
        right_w = estimate_width(subtitle, 7.8, "F1")
        self.text(PAGE_W - MARGIN_X - right_w, 25.5, subtitle, size=7.8, font="F1", color=C_SILVER)
        return 70.0

    def draw_footer(self) -> None:
        self.line(MARGIN_X, PAGE_H - 34.0, PAGE_W - MARGIN_X, PAGE_H - 34.0, color=C_RULE, lw=0.5)
        self.text(
            MARGIN_X,
            PAGE_H - 21.0,
            "Optica — Application Android autonome (sans Magisk) · Guide technique de reproduction",
            size=7.4,
            font="F1",
            color=C_MUTED,
        )
        pg = f"Page {self.page_num} / {self.total_pages}"
        pg_w = estimate_width(pg, 7.4, "F2")
        self.text(PAGE_W - MARGIN_X - pg_w, PAGE_H - 21.0, pg, size=7.4, font="F2", color=C_INK)

    def stream_bytes(self) -> bytes:
        return b"".join(self.ops)


def build_pages() -> List[PageBuilder]:
    total = 4
    pages: List[PageBuilder] = []

    # ── PAGE 1: Couverture, architecture autonome & cartographie optique ─────────
    p1 = PageBuilder(1, total)
    # Matte obsidian hero banner
    p1.rect(0, 0, PAGE_W, 212.0, fill=C_OBSIDIAN)
    p1.rect(0, 212.0, PAGE_W, 2.5, fill=C_RED)

    p1.circle(MARGIN_X + 6.0, 48.0, 5.5, fill=C_RED)
    p1.text(MARGIN_X + 19.0, 52.0, "OPTICA  ·  GUIDE DE REPRODUCTION", size=9.2, font="F2", color=C_SILVER)
    p1.text(MARGIN_X, 98.0, "Optica pour Xiaomi Mi Note 10", size=24.5, font="F2", color=C_LIGHT_INK)
    p1.text(MARGIN_X, 126.0, "Plateforme tucana · Snapdragon 730G · Adreno 618", size=12.0, font="F1", color=C_SILVER)
    p1.paragraph(
        MARGIN_X,
        154.0,
        "Documentation complète permettant de compiler, installer et reproduire une application caméra "
        "autonome inspirée de Leica : APK standard installable sans Magisk, zoom continu par rack-focus, "
        "séparation Bokeh (optique live) / Portrait (100 % optique + GCam), suivi du sujet et modes 3+5.",
        max_w=CONTENT_W,
        size=9.2,
        leading=13.6,
        color=C_LIGHT_INK,
    )

    # Key metadata strip (4 metrics)
    strip_y = 228.0
    col_w = CONTENT_W / 4.0
    metrics = [
        ("DISTRIBUTION", "APK autonome", "Sans root / sans Magisk"),
        ("IDENTIFIANT", "org.lineageos.aperture.dev", "minSdk 24 · targetSdk 36"),
        ("CAPTEURS", "5 optiques arrière", "0.4x Macro à 50x"),
        ("MOTEUR IA", "100% hors-ligne", "Sans Google Play Services"),
    ]
    p1.rect(MARGIN_X, strip_y, CONTENT_W, 56.0, fill=C_PARCHMENT, stroke=C_RULE, lw=0.5)
    for i, (label, val, sub) in enumerate(metrics):
        cx = MARGIN_X + i * col_w + 10.0
        if i > 0:
            p1.line(MARGIN_X + i * col_w, strip_y + 8.0, MARGIN_X + i * col_w, strip_y + 48.0, color=C_RULE, lw=0.5)
        p1.text(cx, strip_y + 18.0, label, size=6.6, font="F2", color=C_RED)
        p1.text(cx, strip_y + 32.5, val, size=8.6, font="F2", color=C_INK)
        p1.text(cx, strip_y + 44.5, sub, size=7.2, font="F1", color=C_MUTED)

    y = 310.0
    y = p1.section_header(y, "01", "Compilation autonome sans module Magisk")
    y = p1.paragraph(
        MARGIN_X,
        y,
        "Optica fonctionne désormais comme un APK Android autonome installable directement sur toute ROM custom "
        "(LineageOS, PixelOS, crDroid, Evolution X) basée sur le vendor tucana. Les bibliothèques natives C++20/NEON "
        "et les modèles de segmentation hors-ligne sont intégrés dans l'APK lors de la compilation.",
        max_w=CONTENT_W,
        size=9.2,
        leading=13.5,
    )
    y += 8.0
    y = p1.code_block(
        y,
        [
            "# 1. Prérequis : JDK 21, Android SDK 36, NDK r27, CMake 3.22+, Python 3",
            "chmod +x ./gradlew",
            "./gradlew :app:testDebugUnitTest --no-daemon --no-configuration-cache",
            "./gradlew assembleDebug --no-daemon --no-configuration-cache",
            "python3 scripts/generate_guide_pdf.py",
            "# Artefact APK : app/build/outputs/apk/debug/app-debug.apk",
            "# Guide PDF    : docs/OPTICA_GUIDE_REPRODUCTION.pdf",
        ],
    )

    y = p1.section_header(y + 4.0, "02", "Cartographie optique Camera2 — Mi Note 10 (tucana)")
    y = p1.paragraph(
        MARGIN_X,
        y,
        "La sélection des optiques s'effectue via les identifiants physiques Camera2 exposés par le HAL "
        "camera.qcom.so. Le périscope 5x (ID 5) utilise un profil de session vendor silencieux avec repli "
        "automatique afin d'éviter toute fermeture inopinée selon la ROM.",
        max_w=CONTENT_W,
        size=9.0,
        leading=13.2,
    )
    y += 8.0

    # Clean Camera2 table
    tbl_y = y
    widths = [48.0, 126.0, 74.0, 263.28]
    headers = ["ID", "Optique physique", "Plage zoom", "Stratégie & rôle dans Optica"]
    p1.rect(MARGIN_X, tbl_y, CONTENT_W, 20.0, fill=C_OBSIDIAN)
    tx = MARGIN_X + 8.0
    for idx, h in enumerate(headers):
        p1.text(tx, tbl_y + 13.5, h, size=7.6, font="F2", color=C_LIGHT_INK)
        tx += widths[idx]
    tbl_y += 20.0

    sensors = [
        ("ID 4", "Macro 2 MP (f/2.4)", "0.4x – 0.52x", "Gros plan optique court ; seuil d'entrée 0.48x, sortie 0.52x."),
        ("ID 3", "Ultra grand-angle 20 MP", "0.6x – 0.99x", "Champ large ; transition naturelle vers 1x à 0.99x."),
        ("ID 0", "Principal 108 MP (OIS)", "1.0x – 2.02x", "Binning 27 MP, HDR+, Nuit C++20/NEON & vidéo principale."),
        ("ID 2", "Téléobjectif 12 MP 2x", "2.0x – 5.05x", "Focale 50 mm f/2.0 idéale pour Bokeh et Portrait optique."),
        ("ID 5", "Périscope 5x OIS", "5.0x – 50x", "Profil OPMODE_61444_LMC + repli OPMODE_61448 / 32776 / 32769."),
        ("ID 1", "Caméra frontale 32 MP", "1.0x Selfie", "Portrait frontal sans flash écran intrusif et segmentation live."),
    ]
    for r_idx, row in enumerate(sensors):
        bg = C_PARCHMENT if r_idx % 2 == 0 else C_WHITE
        p1.rect(MARGIN_X, tbl_y, CONTENT_W, 23.0, fill=bg, stroke=C_RULE, lw=0.4)
        tx = MARGIN_X + 8.0
        for c_idx, val in enumerate(row):
            fk = "F2" if c_idx == 0 else "F1"
            col = C_RED if c_idx == 0 else (C_INK if c_idx < 3 else C_MUTED)
            p1.text(tx, tbl_y + 15.0, val, size=7.8, font=fk, color=col)
            tx += widths[c_idx]
        tbl_y += 23.0

    y = tbl_y + 16.0
    p1.callout_card(
        y,
        "Compatibilité ROM sans privilèges système",
        "Les clés vendor tucana (ex. contrôle d'ouverture et profils opmode 5x) sont interrogées avec "
        "garde-fous try/catch et repli automatique sur une session Camera2 standard. L'identifiant "
        "org.lineageos.aperture.dev évite tout conflit avec Aperture tout en restant autorisé dans "
        "vendor.camera.aux.packagelist pour accéder aux capteurs auxiliaires sans root ni Magisk.",
        accent=C_GREEN,
    )

    p1.draw_footer()
    pages.append(p1)

    # ── PAGE 2: Transition de zoom continu Rack-Focus & hystérésis ───────────────
    p2 = PageBuilder(2, total)
    y = p2.draw_header_band("ZOOM CONTINU & TRANSITION RACK-FOCUS")

    y = p2.section_header(y, "03", "Transition optique par mise au point naturelle (Rack-Focus)")
    y = p2.paragraph(
        MARGIN_X,
        y,
        "Lorsqu'un changement de capteur physique intervient en zoom continu (ou lors d'un appui sur un "
        "palier d'objectif), l'écran ne doit jamais devenir noir ni afficher de « carte volante ». Optica "
        "simule une respiration de mise au point optique identique à une bague de focus Leica :",
        max_w=CONTENT_W,
        size=9.2,
        leading=13.5,
    )
    y += 10.0

    # Visual timeline diagram of the rack-focus handover
    diag_y = y
    p2.rect(MARGIN_X, diag_y, CONTENT_W, 114.0, fill=C_PARCHMENT, stroke=C_RULE, lw=0.5)
    p2.text(MARGIN_X + 14.0, diag_y + 18.0, "SÉQUENCE TEMPORELLE DU CHANGEMENT DE LENTILLE (TOTAL ~390 ms)", size=7.4, font="F2", color=C_RED)

    phases = [
        (0.0, 0.28, "PHASE 1 · 110 ms", "Défocalisation douce", "0 -> 20 dp (zoom) / 14 dp (lens)", "FastOutSlowInEasing", C_OBSIDIAN),
        (0.28, 0.64, "PHASE 2 · 220 ms", "Fondu enchaîné masqué", "Snapshot flouté + flux live 0.65x", "Scale 1.0 -> 1.032x", C_RED),
        (0.64, 1.0, "PHASE 3 · 280 ms", "Mise au point franche", "Retour net 20 -> 0 dp", "Voile sombre <= 0.08", C_GREEN),
    ]
    bar_x = MARGIN_X + 14.0
    bar_w = CONTENT_W - 28.0
    bar_y = diag_y + 34.0
    for start, end, tag, title, detail, extra, col in phases:
        px = bar_x + start * bar_w
        pw = (end - start) * bar_w - 6.0
        p2.rect(px, bar_y, pw, 62.0, fill=C_WHITE, stroke=C_RULE, lw=0.5)
        p2.rect(px, bar_y, pw, 4.0, fill=col)
        p2.text(px + 8.0, bar_y + 18.0, tag, size=6.6, font="F2", color=col)
        p2.text(px + 8.0, bar_y + 31.0, title, size=8.4, font="F2", color=C_INK)
        p2.text(px + 8.0, bar_y + 44.0, detail, size=7.2, font="F1", color=C_MUTED)
        p2.text(px + 8.0, bar_y + 55.0, extra, size=6.8, font="F3", color=C_MUTED)
    y = diag_y + 132.0

    y = p2.section_header(y, "04", "Détails d'implémentation — CameraPreviewSurface.kt")
    y = p2.paragraph(
        MARGIN_X,
        y,
        "Sur Android 12+ (API 31+, Build.VERSION_CODES.S), le flou est accéléré matériellement par GPU via "
        "Modifier.blur() appliqué simultanément sur la dernière trame figée de l'ancien capteur et sur le "
        "nouveau flux live (à 65 % du rayon de flou). Une respiration d'échelle très légère (1.032x) masque "
        "l'écart de parallaxe et de champ sans à-coup visuel.",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 8.0

    bullets = [
        ("API 31+ (Android 12–16)", "Flou matériel GPU via Modifier.blur(radius = rackBlurAnim.dp) + voile d'exposition doux (alpha max 0.08)."),
        ("API 24–30 (repli propre)", "Cross-dissolve doux + léger zoom optique + voile d'exposition discret (alpha max 0.16), sans écran noir."),
        ("Aucun saut de géométrie", "La vue conserve strictement le ratio de capture choisi (4:3, 16:9, Plein) pendant toute la bascule."),
        ("Nettoyage d'état Portrait", "switchCameraInternal() appelle clearPortraitObjectFocus() pour éviter de conserver une cible d'une autre focale."),
    ]
    for title, desc in bullets:
        p2.circle(MARGIN_X + 4.0, y - 3.0, 2.2, fill=C_RED)
        p2.text(MARGIN_X + 13.0, y, title, size=8.6, font="F2", color=C_INK)
        y = p2.paragraph(MARGIN_X + 13.0, y + 11.8, desc, max_w=CONTENT_W - 22.0, size=8.3, leading=11.8, color=C_MUTED)
        y += 5.0

    y += 10.0
    y = p2.section_header(y, "05", "Hystérésis des seuils de zoom continu (anti-oscillation)")
    y = p2.paragraph(
        MARGIN_X,
        y,
        "Pour empêcher le basculement répété entre deux capteurs lorsque le doigt stabilise le zoom autour "
        "d'une frontière optique, OpticaViewModel applique une hystérésis asymétrique sur chaque transition :",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 8.0

    hy_y = y
    hy_w = [110.0, 95.0, 95.0, 211.28]
    hy_h = ["Transition optique", "Seuil montée", "Seuil descente", "Effet perçu"]
    p2.rect(MARGIN_X, hy_y, CONTENT_W, 20.0, fill=C_OBSIDIAN)
    tx = MARGIN_X + 8.0
    for idx, h in enumerate(hy_h):
        p2.text(tx, hy_y + 13.5, h, size=7.6, font="F2", color=C_LIGHT_INK)
        tx += hy_w[idx]
    hy_y += 20.0

    hy_rows = [
        ("Macro (4) <-> UW (3)", "0.52x", "0.48x", "Maintient le piqué macro sans saccade au bord de 0.5x."),
        ("UW (3) <-> Main (0)", "0.99x", "0.94x", "Passage progressif vers le 108 MP principal."),
        ("Main (0) <-> Télé 2x (2)", "2.02x", "1.92x", "Verrouille le 50 mm f/2.0 pour les portraits stables."),
        ("Télé 2x (2) <-> 5x (5)", "5.05x", "4.82x", "Basculé silencieusement via OPMODE_61444_LMC."),
    ]
    for r_idx, row in enumerate(hy_rows):
        bg = C_PARCHMENT if r_idx % 2 == 0 else C_WHITE
        p2.rect(MARGIN_X, hy_y, CONTENT_W, 23.0, fill=bg, stroke=C_RULE, lw=0.4)
        tx = MARGIN_X + 8.0
        for c_idx, val in enumerate(row):
            p2.text(
                tx,
                hy_y + 15.0,
                val,
                size=7.9,
                font=("F2" if c_idx in (0, 1, 2) else "F1"),
                color=(C_RED if c_idx in (1, 2) else (C_INK if c_idx == 0 else C_MUTED)),
            )
            tx += hy_w[c_idx]
        hy_y += 23.0

    y = hy_y + 18.0
    p2.callout_card(
        y,
        "Pourquoi cette approche surpasse un simple fondu noir",
        "Un fondu noir rompt le rythme de cadrage et trahit le temps d'initialisation du capteur. "
        "L'enchaînement défocalisation -> cross-dissolve -> reprise de point trompe la persistance rétinienne "
        "et procure l'impression d'un objectif unique à focale variable continue.",
        accent=C_OBSIDIAN,
    )

    p2.draw_footer()
    pages.append(p2)

    # ── PAGE 3: Moteur Bokeh live & Portrait 100 % optique (GCam) ───────────────
    p3 = PageBuilder(3, total)
    y = p3.draw_header_band("MODES BOKEH, PORTRAIT GCAM & STABILITÉ")

    y = p3.section_header(y, "06", "Correction complète des contours & halos (Live GLES)")
    y = p3.paragraph(
        MARGIN_X,
        y,
        "L'ancien pipeline générait un double contour visible autour du sujet à cause d'une découpe binaire "
        "agressive sur le masque et d'un mélange non-prémultiplié des passes de flou. Le nouveau pipeline "
        "OpenGL ES 3.0 / ES 2.0 (PortraitPreviewGLRenderer.kt) adopte une physique optique propre en lumière linéaire :",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 10.0

    gl_steps = [
        ("1. Adoucissement MASK_SNAP_FS", "Atténuation gaussienne assouplie (exp(-dot(dc,dc) * 12.0), poids 0.72) pour préserver les mèches fines et les transitions de profondeur."),
        ("2. Isolation BG_ISOLATE_FS prémultipliée", "Remplacement du seuil brutal par bgW = 1.0 - smoothstep(0.14, 0.72, fg) ; la texture stocke vec4(rgb * bgW, bgW) pour éliminer tout saignement du sujet."),
        ("3. Pyramide Dual-Kawase linéaire", "Downsample propre (sum * 0.125) et upsample en tente (sum / 14.0) strictement prémultipliés — zéro double tonemapping, zéro halo lumineux."),
        ("4. Composite final & vignettage Summilux", "Dé-prémultiplication de nearP/farP, mélange en lumière linéaire avec légère courbe des hautes lumières et vignettage continu sans seuil brusque."),
    ]
    for title, desc in gl_steps:
        p3.rect(MARGIN_X, y, CONTENT_W, 43.0, fill=C_PARCHMENT, stroke=C_RULE, lw=0.45)
        p3.rect(MARGIN_X, y, 2.8, 43.0, fill=C_RED)
        p3.text(MARGIN_X + 12.0, y + 14.5, title, size=8.5, font="F2", color=C_INK)
        p3.paragraph(MARGIN_X + 12.0, y + 26.8, desc, max_w=CONTENT_W - 34.0, size=7.6, leading=10.6, color=C_MUTED)
        y += 49.0

    y += 8.0
    y = p3.section_header(y, "07", "Portrait 100 % optique & stabilité AI Cam / 108 MP")
    y = p3.paragraph(
        MARGIN_X,
        y,
        "Le mode Bokeh remplace l'ancien Portrait avec flou optique en direct (sans éditeur post-capture). "
        "Le nouveau mode Portrait n'applique aucun flou synthétique : toute la puissance sert au rendu photo GCam :",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 8.0

    still_fixes = [
        ("GcamPortraitPostProcessor.kt", "Traitement purement optique : relèvement adaptatif des ombres, roulement doux des hautes lumières, débruitage luminance préservant les contours, micro-contraste naturel, teintes peau équilibrées et vignettage discret."),
        ("AI Cam séquentiel & anti-crash", "Exécution séquentielle des détecteurs ML Kit (plus de concurrence parallèle) avec coupe-circuits individuels et copie de bitmap dédiée pour éviter toute race condition sur ROM custom."),
        ("108 MP sécurisé mémoire", "Capture rafale bornée à 2 images, ImageReader réduit à 2 buffers et mise à l'échelle dynamique (9024/7200 px) avec repli RGB_565 pour empêcher l'OOM kill sur Snapdragon 730G."),
        ("Sessions HAL tolérantes", "Repli automatique sans flux d'analyse secondaire et sessionParameters = null si le HAL Camera2 de la ROM rejette la configuration étendue."),
    ]
    for title, desc in still_fixes:
        p3.circle(MARGIN_X + 4.0, y - 3.0, 2.2, fill=C_OBSIDIAN)
        p3.text(MARGIN_X + 13.0, y, title, size=8.6, font="F2", color=C_INK)
        y = p3.paragraph(MARGIN_X + 13.0, y + 12.2, desc, max_w=CONTENT_W - 13.0, size=8.1, leading=11.8, color=C_MUTED)
        y += 6.0

    y += 6.0
    y = p3.section_header(y, "08", "Modèles IA embarqués (100 % hors-ligne, sans GMS)")
    y = p3.paragraph(
        MARGIN_X,
        y,
        "Pour garantir la compatibilité sur toute ROM custom sans Google Play Services, Optica embarque trois "
        "modèles de segmentation dans app/src/main/assets/ :",
        max_w=CONTENT_W,
        size=9.0,
        leading=13.2,
    )
    y += 8.0

    assets_tbl = [
        ("selfie_multiclass_256x256.tflite", "Segmentation multi-classes (cheveux, visage, corps, vêtements, fond) pour le Portrait précis."),
        ("selfie_segmenter.tflite", "Modèle léger temps réel pour la prévisualisation fluide en direct sans surchauffe."),
        ("u2netp.onnx", "Fallback de détection d'objet saillant lorsqu'aucun visage n'est présent dans le cadre."),
    ]
    for r_idx, (fname, role) in enumerate(assets_tbl):
        bg = C_PARCHMENT if r_idx % 2 == 0 else C_WHITE
        p3.rect(MARGIN_X, y, CONTENT_W, 25.0, fill=bg, stroke=C_RULE, lw=0.4)
        p3.text(MARGIN_X + 10.0, y + 15.8, fname, size=7.8, font="F3", color=C_RED)
        p3.text(MARGIN_X + 185.0, y + 15.8, role, size=7.7, font="F1", color=C_MUTED)
        y += 25.0

    p3.draw_footer()
    pages.append(p3)

    # ── PAGE 4: Interface Leica, modes personnalisables, CI & dépannage ──────────
    p4 = PageBuilder(4, total)
    y = p4.draw_header_band("INTERFACE LEICA, CI GITHUB & CHECKLIST")

    y = p4.section_header(y, "09", "Esthétique Leica matte, tiroir minimal & modes actifs")
    y = p4.paragraph(
        MARGIN_X,
        y,
        "L'interface privilégie des teintes douces et reposantes : charbon mat (#101012), ivoire adouci "
        "(#ECE9E2), pierre chaude (#9E9A92), rouge cinabre atténué (#C25B54) et laiton champagne (#C9A96E). "
        "Le mode sombre est activé par défaut sans aucune saturation agressive.",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 8.0

    ui_cards = [
        ("Barre 3+5 réordonnable", "Seuls Photo et Vidéo sont fixes. Tous les autres modes (Bokeh, Portrait, Nuit, AI Cam, 108 MP) s'activent et se réordonnent : max 3 sur la barre principale et 5 dans le tiroir étiré."),
        ("Molette zoom Leica animée", "Arc gradué à 72 repères usinés, équivalences 35 mm (14/24/50/120 mm), ressort fluide et retour haptique. Ouverture par défaut sur l'objectif principal 1x."),
        ("Cadre souple & suivi sujet", "Équerres arrondies fines entourant le sujet détecté, animées en position et en taille selon la perspective. Interrupteur Suivi du sujet dans les Paramètres + curseur solaire EV."),
        ("Export PDF sans éditeur flou", "Le réglage de flou après capture est retiré pour des clichés propres et immédiats. Export du guide A4 local via GUIDE & DIAGNOSTIC > Exporter le guide PDF."),
    ]
    cw = (CONTENT_W - 12.0) / 2.0
    for i, (t, d) in enumerate(ui_cards):
        col = i % 2
        row = i // 2
        cx = MARGIN_X + col * (cw + 12.0)
        cy = y + row * 68.0
        p4.rect(cx, cy, cw, 58.0, fill=C_PARCHMENT, stroke=C_RULE, lw=0.5)
        p4.rect(cx, cy, cw, 2.5, fill=(C_RED if i in (0, 2) else C_OBSIDIAN))
        p4.text(cx + 10.0, cy + 16.5, t, size=8.4, font="F2", color=C_INK)
        p4.paragraph(cx + 10.0, cy + 28.5, d, max_w=cw - 24.0, size=7.4, leading=10.4, color=C_MUTED)
    y += 146.0

    y = p4.section_header(y, "10", "Pipeline GitHub Actions — Push & artefacts téléchargeables")
    y = p4.paragraph(
        MARGIN_X,
        y,
        "À chaque push sur GitHub (.github/workflows/build.yml), la CI exécute la suite complète de tests "
        "unitaires, compile les deux versions complètes avec les 10 bibliothèques natives C++20/NEON, regénère ce guide PDF "
        "et publie trois artefacts prêts à télécharger :",
        max_w=CONTENT_W,
        size=9.1,
        leading=13.5,
    )
    y += 8.0
    y = p4.code_block(
        y,
        [
            "Tests unitaires  : ./gradlew :app:testDebugUnitTest --no-daemon --no-configuration-cache",
            "APK Système ROM  : ./gradlew assembleDebug (org.lineageos.aperture)",
            "APK Dev / Test   : ./gradlew assembleDebug -PopticaApplicationId=org.lineageos.aperture.dev",
            "Artefact 1       : Optica-MIO-Kitchen-Overlay (dist/Optica-MIO-Kitchen-Overlay.zip)",
            "Artefact 2       : Optica-Standalone-APK (dist/Optica-Standalone-Dev.apk)",
            "Artefact 3       : Optica-Guide-Reproduction-PDF (docs/OPTICA_GUIDE_REPRODUCTION.pdf)",
        ],
    )

    y = p4.section_header(y + 4.0, "11", "Fichiers clés du dépôt & checklist de validation")
    files_list = [
        ("app/src/main/java/com/example/ui/theme/{Color,Theme}.kt", "Palette Leica douce (charbon mat, ivoire, cinabre adouci)."),
        ("app/src/main/java/com/example/camera/model/CameraModels.kt", "BOKEH/PORTRAIT, MAX_PRIMARY/SECONDARY (3+5) & SubjectBoxNorm."),
        ("app/src/main/java/com/example/camera/OpticaPreferencesRepository.kt", "Ordre/activation des modes (Photo/Vidéo fixes) & suivi sujet."),
        ("app/src/main/java/com/example/camera/GcamPortraitPostProcessor.kt", "Traitement GCam purement optique pour le mode Portrait."),
        ("app/src/main/java/com/example/camera/AiCamAnalyzer.kt", "Pipeline ML Kit séquentiel avec coupe-circuits anti-crash."),
        ("app/src/main/java/com/example/camera/MediaStorageHelper.kt", "Reconstruction 108 MP sécurisée mémoire (OOM guards)."),
        ("app/src/main/java/com/example/ui/components/CameraPreviewSurface.kt", "Rack-focus continu & cadre de suivi sujet arrondi souple."),
        ("app/src/main/java/com/example/ui/components/PortraitPreviewGLRenderer.kt", "Dual-Kawase linéaire prémultiplié ES3/ES2 (mode Bokeh)."),
        ("app/src/main/java/com/example/ui/components/OpticaSettingsScreen.kt", "Paramètres 3+5 réordonnables, suivi du sujet & export PDF."),
        ("scripts/generate_guide_pdf.py", "Générateur Python 3 autonome (zéro dépendance externe)."),
    ]
    for r_idx, (path_txt, desc) in enumerate(files_list):
        bg = C_PARCHMENT if r_idx % 2 == 0 else C_WHITE
        p4.rect(MARGIN_X, y, CONTENT_W, 20.5, fill=bg, stroke=C_RULE, lw=0.35)
        p4.text(MARGIN_X + 7.0, y + 13.3, path_txt, size=5.7, font="F3", color=C_INK)
        p4.text(MARGIN_X + 268.0, y + 13.3, desc, size=6.8, font="F1", color=C_MUTED)
        y += 20.5

    y += 14.0
    p4.callout_card(
        y,
        "Checklist finale avant installation sur Mi Note 10 (tucana)",
        "1) Vérifier la réussite de ./gradlew :app:testDebugUnitTest et ./gradlew assembleDebug. "
        "2) Installer l'APK autonome et accorder la permission Caméra. 3) Tester le zoom continu 0.4x -> 50x "
        "pour valider la transition rack-focus. 4) Capturer un portrait frontal et dorsal afin de confirmer "
        "l'absence de halo. 5) Activer / désactiver des modes depuis Paramètres > MODES DE L'APPAREIL.",
        accent=C_RED,
    )

    p4.draw_footer()
    pages.append(p4)

    return pages


def write_pdf(pages: List[PageBuilder], output_path: Path) -> None:
    objects: List[bytes] = []

    def add_obj(body: bytes) -> int:
        objects.append(body)
        return len(objects)  # 1-indexed

    # Fonts (Type1 standard with WinAnsiEncoding for French accents)
    f1_id = add_obj(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    f2_id = add_obj(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    f3_id = add_obj(b"<< /Type /Font /Subtype /Type1 /BaseFont /Courier /Encoding /WinAnsiEncoding >>")

    # Reserve Pages tree id after we know page ids -> allocate placeholder now
    pages_id = add_obj(b"")  # placeholder
    page_ids: List[int] = []

    for pb in pages:
        stream = pb.stream_bytes()
        content_body = (
            f"<< /Length {len(stream)} >>\nstream\n".encode("ascii")
            + stream
            + b"endstream"
        )
        content_id = add_obj(content_body)
        page_dict = (
            f"<< /Type /Page /Parent {pages_id} 0 R "
            f"/MediaBox [0 0 {PAGE_W:.2f} {PAGE_H:.2f}] "
            f"/Resources << /Font << /F1 {f1_id} 0 R /F2 {f2_id} 0 R /F3 {f3_id} 0 R >> >> "
            f"/Contents {content_id} 0 R >>"
        ).encode("ascii")
        page_ids.append(add_obj(page_dict))

    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[pages_id - 1] = f"<< /Type /Pages /Kids [ {kids} ] /Count {len(page_ids)} >>".encode("ascii")

    catalog_id = add_obj(f"<< /Type /Catalog /Pages {pages_id} 0 R >>".encode("ascii"))
    info_id = add_obj(
        b"<< /Title ("
        + pdf_escape("Optica — Guide de reproduction (Mi Note 10 / tucana)")
        + b") /Author ("
        + pdf_escape("Optica Camera")
        + b") /Creator ("
        + pdf_escape("scripts/generate_guide_pdf.py")
        + b") >>"
    )

    out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: List[int] = [0]
    for idx, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out.extend(f"{idx} 0 obj\n".encode("ascii"))
        out.extend(body)
        out.extend(b"\nendobj\n")

    xref_pos = len(out)
    out.extend(f"xref\n0 {len(objects) + 1}\n".encode("ascii"))
    out.extend(b"0000000000 65535 f \n")
    for off in offsets[1:]:
        out.extend(f"{off:010d} 00000 n \n".encode("ascii"))

    out.extend(
        (
            f"trailer\n<< /Size {len(objects) + 1} /Root {catalog_id} 0 R /Info {info_id} 0 R >>\n"
            f"startxref\n{xref_pos}\n%%EOF\n"
        ).encode("ascii")
    )

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(bytes(out))


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    out_file = repo_root / "docs" / "OPTICA_GUIDE_REPRODUCTION.pdf"
    pages = build_pages()
    write_pdf(pages, out_file)
    size = out_file.stat().st_size
    print(f"Generated {out_file} ({len(pages)} pages, {size} bytes)")


if __name__ == "__main__":
    main()

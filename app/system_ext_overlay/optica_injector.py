#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Optica Halcyon 2.0 — Injecteur graphique intelligent pour MIO Kitchen (Ubuntu).

Zéro dépendance externe :
- Interface graphique Tkinter (style Leica sombre épuré)
- Repli automatique sur Zenity (boîtes de dialogue Ubuntu natives) si python3-tk est absent
- Mode CLI (--cli <dossier> [--dry-run] [--remove-aperture]) pour tests/automatisation

Ce script est 100 % autonome, ne modifie JAMAIS /vendor, effectue une sauvegarde
horodatée avant toute écriture et met à jour fs_config + file_contexts de façon idempotente.
"""

from __future__ import annotations

import argparse
import datetime as dt
import os
import re
import shutil
import subprocess
import sys
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, List, Optional, Tuple

EXPECTED_LIBS = [
    "liboptica_core.so",
    "liboptica_detail.so",
    "liboptica_bokeh.so",
    "liboptica_mfsr.so",
    "liboptica_night.so",
    "liboptica_flow.so",
    "liboptica_isp.so",
    "liboptica_lut3d.so",
    "liboptica_hdr.so",
    "liboptica_denoise.so",
]

OPTICA_MARKERS = (
    "priv-app/OpticaCamera",
    "privapp-permissions-optica",
    "default-permissions-optica",
    "optica-hiddenapi-package-whitelist",
    "optica-camera.xml",
)

SCRIPT_DIR = Path(__file__).resolve().parent


@dataclass
class SourceBundle:
    root: Path
    system_ext_dir: Path
    apk_path: Optional[Path]
    libs_found: List[str]
    libs_missing: List[str]
    xml_files: List[Path]
    fs_config_snippet: Optional[Path]
    file_contexts_snippet: Optional[Path]

    @property
    def is_ready(self) -> bool:
        return (
            self.apk_path is not None
            and self.apk_path.is_file()
            and self.fs_config_snippet is not None
            and self.file_contexts_snippet is not None
            and len(self.xml_files) >= 1
        )


@dataclass
class ProjectInspection:
    selected_dir: Path
    rom_root: Optional[Path] = None
    target_system_ext: Optional[Path] = None
    is_nested_under_system: bool = False
    partition_name: str = "system_ext"
    config_dir: Optional[Path] = None
    fs_config_file: Optional[Path] = None
    file_contexts_file: Optional[Path] = None
    aperture_paths: List[Path] = field(default_factory=list)
    existing_optica_dir: Optional[Path] = None
    notes: List[str] = field(default_factory=list)
    errors: List[str] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return self.target_system_ext is not None and not self.errors


def inspect_source_bundle(base_dir: Path = SCRIPT_DIR) -> SourceBundle:
    sys_ext = base_dir / "system_ext"
    apk = sys_ext / "priv-app" / "OpticaCamera" / "OpticaCamera.apk"
    lib_dir = sys_ext / "priv-app" / "OpticaCamera" / "lib" / "arm64"
    libs_found = [name for name in EXPECTED_LIBS if (lib_dir / name).is_file()]
    libs_missing = [name for name in EXPECTED_LIBS if name not in libs_found]

    xml_candidates = [
        sys_ext / "etc" / "permissions" / "privapp-permissions-optica.xml",
        sys_ext / "etc" / "default-permissions" / "default-permissions-optica.xml",
        sys_ext / "etc" / "sysconfig" / "optica-hiddenapi-package-whitelist.xml",
        sys_ext / "etc" / "preferred-apps" / "optica-camera.xml",
    ]
    xml_files = [p for p in xml_candidates if p.is_file()]

    fs_snip = base_dir / "fs_config_optica.txt"
    fc_snip = base_dir / "file_contexts_optica.txt"

    return SourceBundle(
        root=base_dir,
        system_ext_dir=sys_ext,
        apk_path=apk if apk.is_file() else None,
        libs_found=libs_found,
        libs_missing=libs_missing,
        xml_files=xml_files,
        fs_config_snippet=fs_snip if fs_snip.is_file() else None,
        file_contexts_snippet=fc_snip if fc_snip.is_file() else None,
    )


def _looks_like_rom_dir(path: Path) -> bool:
    if not path.is_dir():
        return False
    return (
        (path / "system_ext").is_dir()
        or (path / "system" / "system_ext").is_dir()
        or (path / "config").is_dir()
    )


def _find_best_system_ext(selected: Path) -> Tuple[Optional[Path], Optional[Path], bool]:
    """
    Returns (rom_root, target_system_ext, is_nested_under_system).
    Accepts:
      - direct system_ext/ folder
      - ROM unpacked folder containing system_ext/ or system/system_ext/
      - MIO Kitchen root folder containing projects/<name>/ or <name>/
    """
    # 1. User selected system_ext directly
    if selected.name == "system_ext" and selected.is_dir():
        parent = selected.parent
        if parent.name == "system" and parent.parent.is_dir():
            return parent.parent, selected, True
        return parent, selected, False

    # 2. Direct ROM folder
    if (selected / "system_ext").is_dir():
        return selected, selected / "system_ext", False
    if (selected / "system" / "system_ext").is_dir():
        return selected, selected / "system" / "system_ext", True

    # 3. MIO Kitchen workspace with projects/ or direct child folders (depth <= 2)
    candidates: List[Tuple[int, Path, Path, bool]] = []
    search_roots = [selected]
    if (selected / "projects").is_dir():
        search_roots.insert(0, selected / "projects")

    for sr in search_roots:
        try:
            children = sorted(p for p in sr.iterdir() if p.is_dir() and not p.name.startswith("."))
        except OSError:
            continue
        for child in children:
            if child.name == "system_ext":
                candidates.append((100, sr, child, False))
            elif (child / "system_ext").is_dir():
                score = 90 + (10 if (child / "config").is_dir() else 0)
                if "tucana" in child.name.lower():
                    score += 5
                candidates.append((score, child, child / "system_ext", False))
            elif (child / "system" / "system_ext").is_dir():
                score = 80 + (10 if (child / "config").is_dir() else 0)
                if "tucana" in child.name.lower():
                    score += 5
                candidates.append((score, child, child / "system" / "system_ext", True))

    if candidates:
        candidates.sort(key=lambda t: (-t[0], str(t[1])))
        _, rom_root, sys_ext, nested = candidates[0]
        return rom_root, sys_ext, nested

    return None, None, False


def _find_config_file(config_dir: Path, names: List[str]) -> Optional[Path]:
    for name in names:
        p = config_dir / name
        if p.is_file():
            return p
    return None


def _detect_aperture(rom_root: Path, target_system_ext: Path) -> List[Path]:
    found: List[Path] = []
    check_dirs = [
        target_system_ext / "priv-app",
        target_system_ext / "app",
        rom_root / "product" / "priv-app",
        rom_root / "product" / "app",
        rom_root / "system" / "priv-app",
        rom_root / "system" / "app",
        rom_root / "system" / "product" / "priv-app",
        rom_root / "system" / "product" / "app",
    ]
    seen = set()
    for base in check_dirs:
        if not base.is_dir():
            continue
        try:
            for item in base.iterdir():
                low = item.name.lower()
                if "aperture" in low:
                    rp = item.resolve()
                    if rp not in seen:
                        seen.add(rp)
                        found.append(item)
        except OSError:
            continue

    perm_candidates = [
        target_system_ext / "etc" / "permissions" / "privapp-permissions-aperture.xml",
        rom_root / "product" / "etc" / "permissions" / "privapp-permissions-aperture.xml",
    ]
    for pc in perm_candidates:
        if pc.is_file():
            rp = pc.resolve()
            if rp not in seen:
                seen.add(rp)
                found.append(pc)
    return found


def inspect_mio_project(selected_dir: Path) -> ProjectInspection:
    res = ProjectInspection(selected_dir=selected_dir)
    if not selected_dir.exists() or not selected_dir.is_dir():
        res.errors.append("Le dossier sélectionné n'existe pas ou n'est pas accessible.")
        return res

    rom_root, target_sys_ext, nested = _find_best_system_ext(selected_dir)
    if rom_root is None or target_sys_ext is None:
        res.errors.append(
            "Impossible de trouver le dossier « system_ext » dans ce répertoire. "
            "Sélectionnez votre projet MIO Kitchen (contenant system_ext/ et config/)."
        )
        return res

    res.rom_root = rom_root
    res.target_system_ext = target_sys_ext
    res.is_nested_under_system = nested
    res.partition_name = "system" if nested else "system_ext"

    # Locate config/ folder (MIO Kitchen stores fs_config/file_contexts in <rom_root>/config/)
    config_candidates = [rom_root / "config", selected_dir / "config", rom_root.parent / "config"]
    for cfg in config_candidates:
        if cfg.is_dir():
            res.config_dir = cfg
            break

    if res.config_dir is not None:
        if nested:
            fs_names = [
                "system_fs_config",
                "system_fs_config.txt",
                "system_ext_fs_config",
                "system_ext_fs_config.txt",
            ]
            fc_names = [
                "system_file_contexts",
                "system_file_contexts.txt",
                "system_ext_file_contexts",
                "system_ext_file_contexts.txt",
            ]
        else:
            fs_names = [
                "system_ext_fs_config",
                "system_ext_fs_config.txt",
            ]
            fc_names = [
                "system_ext_file_contexts",
                "system_ext_file_contexts.txt",
            ]
        res.fs_config_file = _find_config_file(res.config_dir, fs_names)
        res.file_contexts_file = _find_config_file(res.config_dir, fc_names)
        if res.fs_config_file is None:
            default_fs = f"{res.partition_name}_fs_config"
            res.notes.append(f"Fichier {default_fs} absent : il sera créé proprement.")
        if res.file_contexts_file is None:
            default_fc = f"{res.partition_name}_file_contexts"
            res.notes.append(f"Fichier {default_fc} absent : il sera créé proprement.")
    else:
        res.notes.append(
            "Dossier « config/ » introuvable : les fichiers fs_config/file_contexts seront créés dans config/."
        )

    existing_optica = target_sys_ext / "priv-app" / "OpticaCamera"
    if existing_optica.exists():
        res.existing_optica_dir = existing_optica
        res.notes.append("Installation OpticaCamera existante détectée : elle sera mise à jour proprement.")

    res.aperture_paths = _detect_aperture(rom_root, target_sys_ext)
    if res.aperture_paths:
        res.notes.append(
            f"Aperture détecté ({len(res.aperture_paths)} élément(s)) : retrait recommandé pour éviter tout conflit."
        )
    else:
        res.notes.append("Aucun Aperture résiduel détecté — aucune collision de package.")

    return res


def _is_optica_line(line: str) -> bool:
    return any(marker in line for marker in OPTICA_MARKERS)


def _adapt_fs_config_line(line: str, is_nested: bool) -> str:
    if is_nested and line.startswith("system_ext/"):
        return "system/" + line
    return line


def _detect_fc_leading_slash(existing_lines: List[str]) -> bool:
    non_empty = [ln.strip() for ln in existing_lines if ln.strip() and not ln.strip().startswith("#")]
    if not non_empty:
        return True
    slashes = sum(1 for ln in non_empty if ln.startswith("/"))
    return slashes >= len(non_empty) / 2


def _adapt_file_contexts_line(line: str, is_nested: bool, leading_slash: bool) -> str:
    out = line
    if is_nested:
        if out.startswith("/system_ext/"):
            out = "/system" + out
        elif out.startswith("system_ext/"):
            out = "system/" + out
    if leading_slash and not out.startswith("/"):
        out = "/" + out
    elif not leading_slash and out.startswith("/"):
        out = out[1:]
    return out


def _read_snippet_lines(path: Path) -> List[str]:
    text = path.read_text(encoding="utf-8", errors="replace")
    return [ln.strip() for ln in text.splitlines() if ln.strip() and not ln.strip().startswith("#")]


def _backup_item(src: Path, rom_root: Path, backup_dir: Path, log: Callable[[str], None]) -> None:
    if not src.exists():
        return
    try:
        rel = src.resolve().relative_to(rom_root.resolve())
    except ValueError:
        rel = Path(src.name)
    dst = backup_dir / rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    if src.is_dir():
        shutil.copytree(src, dst, symlinks=True, dirs_exist_ok=True)
    else:
        shutil.copy2(src, dst)
    log(f"  ↳ Sauvegarde : {rel}")


def _patch_config_file(
    target_file: Path,
    new_lines: List[str],
    backup_dir: Optional[Path],
    rom_root: Path,
    is_fc: bool,
    is_nested: bool,
    log: Callable[[str], None],
) -> Tuple[int, int]:
    """
    Idempotently replaces any previous Optica entries and appends the fresh ones.
    Returns (removed_count, added_count).
    """
    target_file.parent.mkdir(parents=True, exist_ok=True)
    if target_file.is_file():
        if backup_dir is not None:
            _backup_item(target_file, rom_root, backup_dir, log)
        existing_raw = target_file.read_text(encoding="utf-8", errors="replace")
        existing_lines = existing_raw.splitlines()
    else:
        existing_lines = []

    leading_slash = _detect_fc_leading_slash(existing_lines) if is_fc else False

    kept_lines: List[str] = []
    removed = 0
    for ln in existing_lines:
        if _is_optica_line(ln):
            removed += 1
        else:
            kept_lines.append(ln)

    adapted: List[str] = []
    for ln in new_lines:
        if is_fc:
            adapted.append(_adapt_file_contexts_line(ln, is_nested, leading_slash))
        else:
            adapted.append(_adapt_fs_config_line(ln, is_nested))

    # Avoid double blank lines at end
    while kept_lines and kept_lines[-1].strip() == "":
        kept_lines.pop()

    merged = kept_lines + ([""] if kept_lines else []) + adapted
    target_file.write_text("\n".join(merged) + "\n", encoding="utf-8", newline="\n")
    try:
        os.chmod(target_file, 0o644)
    except OSError:
        pass
    return removed, len(adapted)


def _copy_with_mode(src: Path, dst: Path, mode: int) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)
    try:
        os.chmod(dst, mode)
    except OSError:
        pass


def _ensure_dir_mode(path: Path, mode: int = 0o755) -> None:
    path.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path, mode)
    except OSError:
        pass


def perform_injection(
    bundle: SourceBundle,
    inspection: ProjectInspection,
    create_backup: bool = True,
    remove_aperture: bool = False,
    dry_run: bool = False,
    log: Callable[[str], None] = print,
    progress: Callable[[float], None] = lambda _: None,
) -> Optional[Path]:
    """
    Injects Optica Halcyon + 10 native ARM64 NEON libs + XML metadata + fs_config + file_contexts.
    Returns the backup directory path if a backup was created.
    """
    if not bundle.is_ready:
        raise RuntimeError("Le pack source Optica est incomplet (APK ou fichiers config manquants).")
    if not inspection.ok or inspection.target_system_ext is None or inspection.rom_root is None:
        raise RuntimeError("Projet MIO Kitchen invalide ou system_ext introuvable.")

    rom_root = inspection.rom_root
    target_sys_ext = inspection.target_system_ext
    backup_dir: Optional[Path] = None

    mode_label = " (simulation)" if dry_run else ""
    log(f"▶ Démarrage de l'injection Optica Halcyon 2.0{mode_label}")
    log(f"  Cible system_ext : {target_sys_ext}")
    progress(0.08)

    if create_backup and not dry_run:
        stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
        backup_dir = rom_root / f".optica_backup_{stamp}"
        backup_dir.mkdir(parents=True, exist_ok=True)
        log(f"• Dossier de sauvegarde : {backup_dir.name}")

    # 1. Optional removal of leftover Aperture
    if remove_aperture and inspection.aperture_paths:
        log("• Nettoyage d'Aperture résiduel…")
        for ap in inspection.aperture_paths:
            if dry_run:
                log(f"  [DRY-RUN] Supprimerait : {ap}")
            else:
                if backup_dir is not None:
                    _backup_item(ap, rom_root, backup_dir, log)
                if ap.is_dir():
                    shutil.rmtree(ap)
                elif ap.exists():
                    ap.unlink()
                log(f"  ✓ Retiré : {ap.name}")
    progress(0.22)

    # 2. Backup existing OpticaCamera if updating
    dst_app_dir = target_sys_ext / "priv-app" / "OpticaCamera"
    if dst_app_dir.exists() and backup_dir is not None and not dry_run:
        _backup_item(dst_app_dir, rom_root, backup_dir, log)

    # 3. Copy APK & 10 native .so libs
    log("• Copie de OpticaCamera.apk et des bibliothèques natives ARM64 NEON…")
    dst_apk = dst_app_dir / "OpticaCamera.apk"
    dst_lib_dir = dst_app_dir / "lib" / "arm64"
    if not dry_run:
        _ensure_dir_mode(target_sys_ext / "priv-app", 0o755)
        _ensure_dir_mode(dst_app_dir, 0o755)
        _ensure_dir_mode(dst_app_dir / "lib", 0o755)
        _ensure_dir_mode(dst_lib_dir, 0o755)
        assert bundle.apk_path is not None
        _copy_with_mode(bundle.apk_path, dst_apk, 0o644)
    log(f"  ✓ OpticaCamera.apk → {dst_apk.relative_to(rom_root)} (0644)")
    progress(0.42)

    src_lib_dir = bundle.system_ext_dir / "priv-app" / "OpticaCamera" / "lib" / "arm64"
    for idx, lib_name in enumerate(bundle.libs_found):
        src_so = src_lib_dir / lib_name
        dst_so = dst_lib_dir / lib_name
        if not dry_run:
            _copy_with_mode(src_so, dst_so, 0o644)
        log(f"  ✓ {lib_name} (0644)")
        progress(0.42 + 0.25 * ((idx + 1) / max(1, len(bundle.libs_found))))

    if bundle.libs_missing:
        log(f"  ⚠ Bibliothèques absentes ({len(bundle.libs_missing)}) : {', '.join(bundle.libs_missing)}")

    # 4. Copy XML metadata (strict 1:1 privapp-permissions, default-permissions, sysconfig, preferred-apps)
    log("• Installation des métadonnées XML système (anti-bootloop)…")
    for xml_src in bundle.xml_files:
        rel_xml = xml_src.relative_to(bundle.system_ext_dir)
        dst_xml = target_sys_ext / rel_xml
        if not dry_run:
            _ensure_dir_mode(dst_xml.parent, 0o755)
            _copy_with_mode(xml_src, dst_xml, 0o644)
        log(f"  ✓ {rel_xml} (0644)")
    progress(0.80)

    # 5. Patch fs_config & file_contexts idempotently
    config_dir = inspection.config_dir or (rom_root / "config")
    fs_target = inspection.fs_config_file or (config_dir / f"{inspection.partition_name}_fs_config")
    fc_target = inspection.file_contexts_file or (config_dir / f"{inspection.partition_name}_file_contexts")

    assert bundle.fs_config_snippet is not None
    assert bundle.file_contexts_snippet is not None
    fs_lines = _read_snippet_lines(bundle.fs_config_snippet)
    fc_lines = _read_snippet_lines(bundle.file_contexts_snippet)

    if dry_run:
        log(f"  [DRY-RUN] Mettrait à jour {fs_target} ({len(fs_lines)} entrées)")
        log(f"  [DRY-RUN] Mettrait à jour {fc_target} ({len(fc_lines)} entrées)")
    else:
        rem_fs, add_fs = _patch_config_file(
            target_file=fs_target,
            new_lines=fs_lines,
            backup_dir=backup_dir,
            rom_root=rom_root,
            is_fc=False,
            is_nested=inspection.is_nested_under_system,
            log=log,
        )
        log(f"  ✓ {fs_target.name} mis à jour ({add_fs} ajoutées, {rem_fs} anciennes remplacées)")

        rem_fc, add_fc = _patch_config_file(
            target_file=fc_target,
            new_lines=fc_lines,
            backup_dir=backup_dir,
            rom_root=rom_root,
            is_fc=True,
            is_nested=inspection.is_nested_under_system,
            log=log,
        )
        log(f"  ✓ {fc_target.name} mis à jour ({add_fc} ajoutées, {rem_fc} anciennes remplacées)")

    progress(1.0)
    log("")
    log("✅ Injection terminée avec succès !")
    log("   → Vous pouvez maintenant repacker la partition "
        f"« {inspection.partition_name} » dans MIO Kitchen puis flasher.")
    if backup_dir is not None:
        log(f"   → Sauvegarde disponible dans : {backup_dir}")
    return backup_dir


def restore_backup(backup_dir: Path, rom_root: Path, log: Callable[[str], None] = print) -> None:
    if not backup_dir.is_dir():
        raise RuntimeError(f"Dossier de sauvegarde introuvable : {backup_dir}")
    log(f"↺ Restauration depuis {backup_dir.name}…")
    for src in sorted(backup_dir.rglob("*")):
        if src.is_dir():
            continue
        rel = src.relative_to(backup_dir)
        dst = rom_root / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        log(f"  ✓ Restauré : {rel}")
    log("✅ Restauration terminée.")


# ──────────────────────────────────────────────────────────────────────────────
# Leica-matte Tkinter GUI
# ──────────────────────────────────────────────────────────────────────────────

def launch_tkinter_gui(bundle: SourceBundle) -> None:
    import tkinter as tk
    from tkinter import filedialog, messagebox, scrolledtext

    BG = "#101012"
    CARD = "#17171B"
    CARD_BORDER = "#2A2A30"
    INK = "#ECE9E2"
    MUTED = "#9E9A92"
    RED = "#C25B54"
    RED_HOVER = "#D16962"
    GREEN = "#48A86E"
    AMBER = "#D1A357"

    root = tk.Tk()
    root.title("Optica Halcyon — Injecteur MIO Kitchen")
    root.geometry("760x660")
    root.minsize(680, 580)
    root.configure(bg=BG)

    selected_var = tk.StringVar(value="")
    backup_var = tk.BooleanVar(value=True)
    remove_aperture_var = tk.BooleanVar(value=False)

    current_inspection: List[Optional[ProjectInspection]] = [None]
    last_backup: List[Optional[Path]] = [None]

    # Header band
    header = tk.Frame(root, bg=BG, padx=26, pady=20)
    header.pack(fill="x")

    title_row = tk.Frame(header, bg=BG)
    title_row.pack(fill="x")
    dot = tk.Canvas(title_row, width=12, height=12, bg=BG, highlightthickness=0)
    dot.create_oval(1, 1, 11, 11, fill=RED, outline="")
    dot.pack(side="left", padx=(0, 10), pady=2)
    tk.Label(
        title_row,
        text="OPTICA HALCYON 2.0",
        fg=RED,
        bg=BG,
        font=("DejaVu Sans", 9, "bold"),
    ).pack(side="left")
    tk.Label(
        title_row,
        text="org.lineageos.aperture  ·  DCIM/OPTICA",
        fg=MUTED,
        bg=BG,
        font=("DejaVu Sans", 9),
    ).pack(side="right")

    tk.Label(
        header,
        text="Injecteur automatique MIO Kitchen",
        fg=INK,
        bg=BG,
        font=("DejaVu Sans", 19, "bold"),
        anchor="w",
    ).pack(fill="x", pady=(6, 2))
    tk.Label(
        header,
        text="Sélectionnez le dossier du projet ROM décompressé : l'application configure l'APK, les 10 libs ARM64 NEON, les XML et les permissions SELinux automatiquement.",
        fg=MUTED,
        bg=BG,
        font=("DejaVu Sans", 9),
        wraplength=700,
        justify="left",
        anchor="w",
    ).pack(fill="x")

    # Source bundle status pill card
    src_card = tk.Frame(root, bg=CARD, highlightbackground=CARD_BORDER, highlightthickness=1, padx=16, pady=12)
    src_card.pack(fill="x", padx=26, pady=(0, 12))

    src_ok = bundle.is_ready and len(bundle.libs_missing) == 0
    src_color = GREEN if src_ok else (AMBER if bundle.is_ready else RED)
    src_text = (
        f"● Pack prêt : OpticaCamera.apk  ·  {len(bundle.libs_found)}/{len(EXPECTED_LIBS)} libs .so  ·  {len(bundle.xml_files)} XML  ·  fs_config & file_contexts"
        if bundle.is_ready
        else "● Pack incomplet : vérifiez que OpticaCamera.apk et les dossiers system_ext/ sont à côté de ce script."
    )
    tk.Label(src_card, text="SOURCE DU PACK", fg=MUTED, bg=CARD, font=("DejaVu Sans", 8, "bold"), anchor="w").pack(fill="x")
    tk.Label(src_card, text=src_text, fg=src_color, bg=CARD, font=("DejaVu Sans", 9, "bold"), anchor="w").pack(fill="x", pady=(4, 0))

    # Project folder picker card
    pick_card = tk.Frame(root, bg=CARD, highlightbackground=CARD_BORDER, highlightthickness=1, padx=16, pady=14)
    pick_card.pack(fill="x", padx=26, pady=(0, 12))

    tk.Label(
        pick_card,
        text="DOSSIER DU PROJET MIO KITCHEN",
        fg=MUTED,
        bg=CARD,
        font=("DejaVu Sans", 8, "bold"),
        anchor="w",
    ).pack(fill="x")

    pick_row = tk.Frame(pick_card, bg=CARD)
    pick_row.pack(fill="x", pady=(8, 0))

    path_entry = tk.Entry(
        pick_row,
        textvariable=selected_var,
        bg="#0D0D10",
        fg=INK,
        insertbackground=INK,
        relief="flat",
        font=("DejaVu Sans Mono", 9),
        highlightbackground=CARD_BORDER,
        highlightthickness=1,
    )
    path_entry.pack(side="left", fill="x", expand=True, ipady=8, padx=(0, 10))

    def choose_folder() -> None:
        initial = selected_var.get().strip() or str(Path.home())
        if not Path(initial).is_dir():
            initial = str(Path.home())
        chosen = filedialog.askdirectory(title="Sélectionner le dossier du projet MIO Kitchen", initialdir=initial)
        if chosen:
            selected_var.set(chosen)
            refresh_inspection(Path(chosen))

    browse_btn = tk.Button(
        pick_row,
        text="Parcourir…",
        command=choose_folder,
        bg="#26262C",
        fg=INK,
        activebackground="#34343C",
        activeforeground=INK,
        relief="flat",
        font=("DejaVu Sans", 9, "bold"),
        padx=18,
        pady=7,
        cursor="hand2",
    )
    browse_btn.pack(side="right")

    status_label = tk.Label(
        pick_card,
        text="En attente d'un répertoire (racine MIO Kitchen, projet tucana ou dossier system_ext).",
        fg=MUTED,
        bg=CARD,
        font=("DejaVu Sans", 9),
        wraplength=690,
        justify="left",
        anchor="w",
    )
    status_label.pack(fill="x", pady=(10, 0))

    # Options card
    opt_card = tk.Frame(root, bg=CARD, highlightbackground=CARD_BORDER, highlightthickness=1, padx=16, pady=10)
    opt_card.pack(fill="x", padx=26, pady=(0, 12))

    chk_style = dict(
        bg=CARD,
        fg=INK,
        selectcolor="#0D0D10",
        activebackground=CARD,
        activeforeground=INK,
        font=("DejaVu Sans", 9),
        anchor="w",
    )
    tk.Checkbutton(
        opt_card,
        text="Sauvegarder automatiquement les fichiers existants avant injection (.optica_backup_*)",
        variable=backup_var,
        **chk_style,
    ).pack(fill="x", pady=2)

    ap_chk = tk.Checkbutton(
        opt_card,
        text="Retirer Aperture résiduel s'il est détecté (avec sauvegarde préalable)",
        variable=remove_aperture_var,
        state="disabled",
        **chk_style,
    )
    ap_chk.pack(fill="x", pady=2)

    # Progress bar (custom Canvas for clean matte look)
    prog_canvas = tk.Canvas(root, height=4, bg="#1D1D22", highlightthickness=0)
    prog_canvas.pack(fill="x", padx=26, pady=(0, 8))
    prog_fill = prog_canvas.create_rectangle(0, 0, 0, 4, fill=RED, width=0)

    def set_progress(frac: float) -> None:
        def _upd() -> None:
            w = max(1, prog_canvas.winfo_width())
            prog_canvas.coords(prog_fill, 0, 0, int(w * max(0.0, min(1.0, frac))), 4)
        root.after(0, _upd)

    # Log area
    log_frame = tk.Frame(root, bg=CARD, highlightbackground=CARD_BORDER, highlightthickness=1)
    log_frame.pack(fill="both", expand=True, padx=26, pady=(0, 14))
    log_text = scrolledtext.ScrolledText(
        log_frame,
        bg="#0C0C0F",
        fg=INK,
        font=("DejaVu Sans Mono", 9),
        relief="flat",
        padx=12,
        pady=10,
        wrap="word",
        state="disabled",
    )
    log_text.pack(fill="both", expand=True)

    def append_log(msg: str) -> None:
        def _upd() -> None:
            log_text.configure(state="normal")
            log_text.insert("end", msg + "\n")
            log_text.see("end")
            log_text.configure(state="disabled")
        root.after(0, _upd)

    def clear_log() -> None:
        log_text.configure(state="normal")
        log_text.delete("1.0", "end")
        log_text.configure(state="disabled")

    # Footer actions
    footer = tk.Frame(root, bg=BG, padx=26, pady=(0, 20))
    footer.pack(fill="x")

    inject_btn = tk.Button(
        footer,
        text="Injecter dans le projet",
        bg=RED,
        fg="#FFFFFF",
        activebackground=RED_HOVER,
        activeforeground="#FFFFFF",
        disabledforeground="#CFC7C4",
        relief="flat",
        font=("DejaVu Sans", 10, "bold"),
        padx=24,
        pady=10,
        cursor="hand2",
        state="disabled",
    )
    inject_btn.pack(side="right")

    restore_btn = tk.Button(
        footer,
        text="Restaurer la sauvegarde",
        bg="#26262C",
        fg=INK,
        activebackground="#34343C",
        activeforeground=INK,
        relief="flat",
        font=("DejaVu Sans", 9),
        padx=16,
        pady=10,
        cursor="hand2",
        state="disabled",
    )
    restore_btn.pack(side="right", padx=(0, 10))

    open_btn = tk.Button(
        footer,
        text="Ouvrir le dossier cible",
        bg="#26262C",
        fg=INK,
        activebackground="#34343C",
        activeforeground=INK,
        relief="flat",
        font=("DejaVu Sans", 9),
        padx=14,
        pady=10,
        cursor="hand2",
        state="disabled",
    )
    open_btn.pack(side="left")

    def refresh_inspection(target: Path) -> None:
        clear_log()
        ins = inspect_mio_project(target)
        current_inspection[0] = ins
        set_progress(0.0)
        if ins.ok:
            summary = f"✓ Détecté : {ins.target_system_ext}  ·  partition « {ins.partition_name} »"
            if ins.fs_config_file:
                summary += f"  ·  {ins.fs_config_file.name}"
            if ins.file_contexts_file:
                summary += f"  ·  {ins.file_contexts_file.name}"
            status_label.configure(text=summary, fg=GREEN)
            append_log(f"Analyse réussie pour : {target}")
            append_log(f"  Racine ROM       : {ins.rom_root}")
            append_log(f"  system_ext cible : {ins.target_system_ext}")
            append_log(f"  fs_config        : {ins.fs_config_file or '(sera créé)'}")
            append_log(f"  file_contexts    : {ins.file_contexts_file or '(sera créé)'}")
            for note in ins.notes:
                append_log(f"  • {note}")
            if ins.aperture_paths:
                ap_chk.configure(state="normal")
                remove_aperture_var.set(True)
            else:
                ap_chk.configure(state="disabled")
                remove_aperture_var.set(False)
            inject_btn.configure(state=("normal" if bundle.is_ready else "disabled"))
            open_btn.configure(state="normal")
        else:
            status_label.configure(text="✕ " + " ".join(ins.errors), fg=RED)
            for err in ins.errors:
                append_log(f"✕ {err}")
            ap_chk.configure(state="disabled")
            remove_aperture_var.set(False)
            inject_btn.configure(state="disabled")
            open_btn.configure(state="disabled")

    def run_injection() -> None:
        ins = current_inspection[0]
        if ins is None or not ins.ok:
            return
        inject_btn.configure(state="disabled")
        browse_btn.configure(state="disabled")
        set_progress(0.02)

        def worker() -> None:
            try:
                bdir = perform_injection(
                    bundle=bundle,
                    inspection=ins,
                    create_backup=backup_var.get(),
                    remove_aperture=remove_aperture_var.get(),
                    dry_run=False,
                    log=append_log,
                    progress=set_progress,
                )
                last_backup[0] = bdir

                def done_ok() -> None:
                    browse_btn.configure(state="normal")
                    inject_btn.configure(state="normal")
                    if bdir is not None:
                        restore_btn.configure(state="normal")
                    messagebox.showinfo(
                        "Optica Halcyon",
                        "Injection terminée avec succès !\n\n"
                        f"Partition à repacker dans MIO Kitchen : {ins.partition_name}\n"
                        "Toutes les photos et vidéos iront dans DCIM/OPTICA.",
                    )
                root.after(0, done_ok)
            except Exception as exc:
                append_log(f"✕ Erreur : {exc}")

                def done_err() -> None:
                    browse_btn.configure(state="normal")
                    inject_btn.configure(state="normal")
                    messagebox.showerror("Erreur d'injection", str(exc))
                root.after(0, done_err)

        threading.Thread(target=worker, daemon=True).start()

    def run_restore() -> None:
        ins = current_inspection[0]
        bdir = last_backup[0]
        if ins is None or ins.rom_root is None or bdir is None:
            return
        if not messagebox.askyesno("Restaurer", f"Restaurer les fichiers depuis {bdir.name} ?"):
            return
        try:
            restore_backup(bdir, ins.rom_root, log=append_log)
            messagebox.showinfo("Optica Halcyon", "Sauvegarde restaurée avec succès.")
        except Exception as exc:
            append_log(f"✕ Erreur restauration : {exc}")
            messagebox.showerror("Erreur", str(exc))

    def open_target_dir() -> None:
        ins = current_inspection[0]
        if ins is None or ins.target_system_ext is None:
            return
        target = ins.target_system_ext / "priv-app" / "OpticaCamera"
        if not target.exists():
            target = ins.target_system_ext
        if shutil.which("xdg-open"):
            subprocess.Popen(["xdg-open", str(target)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    inject_btn.configure(command=run_injection)
    restore_btn.configure(command=run_restore)
    open_btn.configure(command=open_target_dir)

    path_entry.bind("<Return>", lambda _e: refresh_inspection(Path(selected_var.get().strip())) if selected_var.get().strip() else None)

    append_log("Bienvenue dans l'injecteur Optica Halcyon 2.0.")
    append_log("Cliquez sur « Parcourir… » pour ouvrir votre dossier projet MIO Kitchen.")
    if not bundle.is_ready:
        append_log("⚠ Attention : placez OpticaCamera.apk et les .so dans system_ext/priv-app/OpticaCamera/ avant injection.")

    # Auto-open file dialog shortly after launch for zero-friction UX
    root.after(280, choose_folder)
    root.mainloop()


# ──────────────────────────────────────────────────────────────────────────────
# Zenity GUI fallback (works when python3-tk is not installed on Ubuntu)
# ──────────────────────────────────────────────────────────────────────────────

def launch_zenity_gui(bundle: SourceBundle) -> int:
    def zrun(args: List[str]) -> subprocess.CompletedProcess[str]:
        return subprocess.run(["zenity"] + args, capture_output=True, text=True)

    if not bundle.is_ready:
        zrun(["--error", "--title=Optica Halcyon", "--text=Le pack source est incomplet (APK ou fichiers config manquants)."])
        return 1

    pick = zrun([
        "--file-selection",
        "--directory",
        "--title=Optica Halcyon — Sélectionnez votre dossier projet MIO Kitchen",
    ])
    if pick.returncode != 0 or not pick.stdout.strip():
        return 0

    target = Path(pick.stdout.strip())
    ins = inspect_mio_project(target)
    if not ins.ok:
        zrun(["--error", "--title=Optica Halcyon", "--text=" + "\n".join(ins.errors)])
        return 1

    msg = (
        f"Projet détecté :\n"
        f"• system_ext : {ins.target_system_ext}\n"
        f"• partition : {ins.partition_name}\n"
        f"• libs natives : {len(bundle.libs_found)}/{len(EXPECTED_LIBS)}\n"
        f"• fs_config : {ins.fs_config_file or '(sera créé)'}\n"
        f"• file_contexts : {ins.file_contexts_file or '(sera créé)'}\n\n"
    )
    remove_ap = False
    if ins.aperture_paths:
        msg += f"Aperture résiduel détecté ({len(ins.aperture_paths)} élément(s)) : il sera sauvegardé puis retiré.\n\n"
        remove_ap = True
    msg += "Lancer l'injection automatique ?"

    if zrun(["--question", "--title=Optica Halcyon", f"--text={msg}"]).returncode != 0:
        return 0

    logs: List[str] = []
    try:
        perform_injection(
            bundle=bundle,
            inspection=ins,
            create_backup=True,
            remove_aperture=remove_ap,
            dry_run=False,
            log=logs.append,
        )
    except Exception as exc:
        zrun(["--error", "--title=Optica Halcyon — Erreur", f"--text={exc}"])
        return 1

    zrun([
        "--info",
        "--title=Optica Halcyon — Succès",
        f"--text=Injection terminée !\nRepackez « {ins.partition_name} » dans MIO Kitchen puis flashez.",
    ])
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Injecteur Optica Halcyon pour MIO Kitchen")
    parser.add_argument("--cli", metavar="PROJECT_DIR", help="Exécuter en mode ligne de commande sans interface graphique")
    parser.add_argument("--dry-run", action="store_true", help="Simuler sans modifier aucun fichier")
    parser.add_argument("--no-backup", action="store_true", help="Ne pas créer de sauvegarde .optica_backup_*")
    parser.add_argument("--remove-aperture", action="store_true", help="Retirer Aperture résiduel s'il est présent")
    args = parser.parse_args(argv)

    bundle = inspect_source_bundle(SCRIPT_DIR)

    if args.cli:
        ins = inspect_mio_project(Path(args.cli).expanduser())
        if not ins.ok:
            for e in ins.errors:
                print(f"ERREUR: {e}", file=sys.stderr)
            return 1
        perform_injection(
            bundle=bundle,
            inspection=ins,
            create_backup=not args.no_backup,
            remove_aperture=args.remove_aperture,
            dry_run=args.dry_run,
            log=print,
        )
        return 0

    # GUI priority: Tkinter (styled Leica UI) -> Zenity -> terminal prompt
    try:
        import tkinter  # noqa: F401
        launch_tkinter_gui(bundle)
        return 0
    except Exception:
        if shutil.which("zenity"):
            return launch_zenity_gui(bundle)

    # Last-resort interactive terminal fallback
    print("=== Optica Halcyon 2.0 — Injecteur MIO Kitchen ===")
    print(f"Source : {len(bundle.libs_found)}/{len(EXPECTED_LIBS)} libs .so, APK={'OK' if bundle.apk_path else 'MANQUANT'}")
    raw = input("Chemin du dossier projet MIO Kitchen : ").strip().strip('"').strip("'")
    if not raw:
        return 0
    ins = inspect_mio_project(Path(raw).expanduser())
    if not ins.ok:
        for e in ins.errors:
            print(f"ERREUR: {e}")
        return 1
    perform_injection(
        bundle=bundle,
        inspection=ins,
        create_backup=True,
        remove_aperture=bool(ins.aperture_paths),
        dry_run=False,
        log=print,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

# Optica Halcyon 2.0 — Guide d'intégration Système (MIO Kitchen / `tucana`)

Ce dossier fournit tout ce qu'il faut pour intégrer **Optica Halcyon** (`org.lineageos.aperture`) comme caméra système privilégiée dans votre custom ROM pour **Xiaomi Mi Note 10 / CC9 Pro (`tucana`)**, **sans toucher à `/vendor`** et **sans risque de bootloop**.

---

## Ce qui est inclus

- **Package système** : `org.lineageos.aperture` (`versionCode = 2`, `versionName = "2.0-halcyon"`).
- **Namespace JNI / R conservé** : `com.example` (zéro régression sur le code ou le JNI).
- **Permission privilégiée unique** : `android.permission.SYSTEM_CAMERA`, strictement appairée 1:1 avec `privapp-permissions-optica.xml`.
- **Dossier de sortie unifié** : toutes les captures (JPG, RAW DNG, MP4) sont enregistrées dans **`DCIM/OPTICA`**.
- **Profils de calibration `tucana`** : `app/src/main/assets/optica_tucana_profiles.json` (IDs `0` 108MP HMX, `1` 32MP Front, `2` 2x Tele, `3` UW 0.6x, `4` Macro, `5` 5x Tele OIS + préfixes vendor `camera.qcom.so`).
- **10 bibliothèques natives C++20 / ARM64 NEON** (empaquetées dans `lib/arm64-v8a/`, jamais dans `/vendor`) :
  1. `liboptica_core.so` — LUT linéaires NEON, worker pool, guided filter
  2. `liboptica_detail.so` — Déconvolution edge-directed & suppression d'aberration chromatique
  3. `liboptica_bokeh.so` — Bokeh optique CoC (zéro halo / zéro voile)
  4. `liboptica_mfsr.so` — Super-résolution multi-images sub-pixel (108 MP)
  5. `liboptica_night.so` — Alignement pyramidal + fusion Nuit fréquentielle
  6. `liboptica_flow.so` — Alignement inter-lentilles & équilibrage photométrique en direct
  7. `liboptica_isp.so` — Mini-ISP linéaire calibré par capteur (courbe filmique Leica, vibrance peau)
  8. `liboptica_lut3d.so` — LUT 3D trilinéaire `33×33×33` pour les 10 effets éditoriaux + grain
  9. `liboptica_hdr.so` — Fusion HDR+ multi-images linéaire anti-ghosting + local tone map
  10. `liboptica_denoise.so` — Débruitage chroma YCbCr + luma ombres préservant les cheveux

---

## Installation automatique en 1 clic sur Ubuntu (recommandé)

L'artefact GitHub Actions **`Optica-MIO-Kitchen-Overlay.zip`** inclut un mini logiciel graphique autonome :

1. Extrayez `Optica-MIO-Kitchen-Overlay.zip`.
2. Double-cliquez sur **`Optica-Injector.desktop`** (clic droit → *Autoriser le lancement* si Ubuntu le demande) **ou** lancez :
   ```bash
   ./Lancer_Optica_Injector.sh
   ```
3. Sélectionnez le dossier de votre projet **MIO Kitchen** (racine, `projects/<nom>`, ou directement `system_ext/`).
4. Cliquez sur **« Injecter dans le projet »** : le logiciel détecte automatiquement la structure (`system_ext/` ou `system/system_ext/`), sauvegarde vos fichiers existants (`.optica_backup_*`), nettoie un éventuel `Aperture` résiduel si souhaité, copie l'APK + les 10 `.so` + les 4 XML avec les bons droits (`0755`/`0644`) et met à jour `fs_config` et `file_contexts` sans doublons.
5. Repackez simplement la partition dans MIO Kitchen et flashez !

> Astuce : si `python3-tk` n'est pas installé, l'injecteur bascule automatiquement sur Zenity (fenêtres natives Ubuntu) ou sur le terminal. Pour installer l'interface sombre complète : `sudo apt install python3-tk`.

---

## Installation manuelle dans MIO Kitchen (copier-coller)

### 1. Compiler l'APK
Exportez l'APK release (ou debug) depuis Android Studio / Gradle (`assembleRelease` ou `assembleDebug`).
Si vous utilisez un APK non signé ou resigné :
```bash
apksigner sign --ks votre_keystore.jks --v2-signing-enabled true --v3-signing-enabled true app-release.apk
```
> Ne touchez jamais à `debug.keystore` dans le dépôt source.

### 2. Copier l'arborescence `system_ext_overlay/`
Copiez le contenu de `system_ext_overlay/system_ext/` dans le dossier `system_ext/` extrait par MIO Kitchen :
```text
<ROM_UNPACK>/system_ext/
├── priv-app/
│   └── OpticaCamera/
│       ├── OpticaCamera.apk
│       └── lib/
│           └── arm64/
│               ├── liboptica_core.so
│               ├── liboptica_detail.so
│               ├── liboptica_bokeh.so
│               ├── liboptica_mfsr.so
│               ├── liboptica_night.so
│               ├── liboptica_flow.so
│               ├── liboptica_isp.so
│               ├── liboptica_lut3d.so
│               ├── liboptica_hdr.so
│               └── liboptica_denoise.so
└── etc/
    ├── permissions/
    │   └── privapp-permissions-optica.xml
    ├── default-permissions/
    │   └── default-permissions-optica.xml
    ├── sysconfig/
    │   └── optica-hiddenapi-package-whitelist.xml
    └── preferred-apps/
        └── optica-camera.xml
```
> Astuce : ouvrez `OpticaCamera.apk` comme un ZIP et copiez les `.so` de `lib/arm64-v8a/` vers `system_ext/priv-app/OpticaCamera/lib/arm64/`. Supprimez `README_PLACE_APK_HERE.txt` avant le repack.

### 3. Mettre à jour `fs_config` et `file_contexts`
- Copiez le contenu de `system_ext_overlay/fs_config_optica.txt` à la fin de `config/system_ext_fs_config.txt`.
- Copiez le contenu de `system_ext_overlay/file_contexts_optica.txt` à la fin de `config/system_ext_file_contexts.txt`.

### 4. Repack & flash
Repackez la partition `system_ext` dans MIO Kitchen (avec le même format EROFS/EXT4 que la ROM d'origine), puis flashez.

---

## Checklist anti-bootloop (vérifiée)

- [x] `sharedUserId` **absent** (évite tout conflit de signature avec `system_server`).
- [x] `android:persistent="true"` **absent**.
- [x] Correspondance **1:1 stricte** entre `AndroidManifest.xml` et `privapp-permissions-optica.xml` (`android.permission.SYSTEM_CAMERA` uniquement).
- [x] Aucune modification de `/vendor` ni des SEPolicy vendor.
- [x] Ancienne app `Aperture` déjà retirée de la ROM (pas de collision `org.lineageos.aperture`).
- [x] `lib/arm64/*.so` extraits avec permissions `0644` et contexte `u:object_r:system_file:s0`.
- [x] 3 modèles ML locaux embarqués dans `assets/` (fonctionne sans GApps).

---

## Vérification après premier démarrage

1. Ouvrez l'inspecteur interne Optica / `adb logcat -s OpticaCamera` et vérifiez la ligne :
   `Optica System: isSystem=true, SYSTEM_CAMERA=true, libs=10/10 (...)`
2. Prenez une photo, un portrait Bokeh et une courte vidéo : vérifiez que tous les fichiers apparaissent dans **`DCIM/OPTICA`**.
3. Verrouillez l'écran et double-cliquez sur Power (ou icône caméra écran verrouillé) : Optica doit s'ouvrir directement (`showWhenLocked="true"` + `turnScreenOn="true"`).

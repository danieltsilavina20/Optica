# Optica — Camera2 Diagnostic Lab pour Xiaomi Mi Note 10 (`tucana`)

**Optica (Étape 1)** est une application Camera2 de test matériel conçue pour énumérer, prévisualiser, capturer et diagnostiquer sans risque l'ensemble des identifiants caméra exposés par votre ROM custom sur **Xiaomi Mi Note 10 (`tucana`)** (`ID 0` à `14`).

## Caractéristiques Étape 1
- **Paquets** : `org.lineageos.aperture` (overlay système MIO Kitchen) et `org.lineageos.aperture.dev` (APK autonome de test, compilable via `-PopticaApplicationId=org.lineageos.aperture.dev`).
- **Découverte complète** : Combine `CameraManager.cameraIdList` avec une sonde sécurisée des IDs numériques `0..15`, et classe automatiquement les capteurs physiques (`Main`, `Front`, `Tele 2x`, `UltraWide`, `Macro`, `Tele 5x OIS`) et logiques (`SAT Zoom`, `Dual Bokeh`, `Type 6`).
- **Protection anti-crash HAL CamX** :
  - Sérialisation stricte ouverture/fermeture via verrou `Mutex` avec attente de `CameraDevice.onClosed()` avant bascule sur un autre ID (`Resource cost: 98`).
  - `CONTROL_ENABLE_ZSL = false` appliqué si supporté (aligné avec `camera.disable_zsl_mode=1`).
  - Sélection prudente des flux `SurfaceTexture` (`<= 1920x1440`) et `JPEG` standards (`4:3`) exposés par `SCALER_STREAM_CONFIGURATION_MAP`.
  - Validation des modes AF/AE/AWB contre `CameraCharacteristics` avant construction des `CaptureRequest`.
- **Inspecteur & Export** : Fiche technique complète par ID, télémétrie temps réel (`TotalCaptureResult`), journal horodaté des tests Pass/Fail et export `.txt` via Android Share Sheet ou Storage Access Framework (sans permission de stockage).

## Compilation automatique sur GitHub Actions
1. Poussez ce dépôt sur GitHub (`git push`).
2. Le workflow `.github/workflows/build.yml` exécute les tests unitaires puis compile les deux versions complètes avec les 10 bibliothèques natives C++20/ARM64 NEON et les profils `tucana`.
3. Téléchargez depuis l'onglet **Actions** :
   - **`Optica-MIO-Kitchen-Overlay`** (`Optica-MIO-Kitchen-Overlay.zip`, package `org.lineageos.aperture`) pour l'injection dans MIO Kitchen.
   - **`Optica-Standalone-APK`** (`Optica-Standalone-Dev.apk`, package `org.lineageos.aperture.dev`) pour le test autonome.
   - **`Optica-Guide-Reproduction-PDF`** (`OPTICA_GUIDE_REPRODUCTION.pdf`).

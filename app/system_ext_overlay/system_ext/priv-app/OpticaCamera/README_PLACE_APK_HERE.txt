Placez ici votre APK compilé renommé exactement :
  OpticaCamera.apk

Et extrayez depuis l'APK (dossier lib/arm64-v8a/) les 10 bibliothèques natives
dans le sous-dossier lib/arm64/ :
  lib/arm64/liboptica_core.so
  lib/arm64/liboptica_detail.so
  lib/arm64/liboptica_bokeh.so
  lib/arm64/liboptica_mfsr.so
  lib/arm64/liboptica_night.so
  lib/arm64/liboptica_flow.so
  lib/arm64/liboptica_isp.so
  lib/arm64/liboptica_lut3d.so
  lib/arm64/liboptica_hdr.so
  lib/arm64/liboptica_denoise.so

Notes :
- Ne modifiez PAS /vendor.
- Si vous utilisez un APK debug/testkey, signez-le avec apksigner (v2 + v3).
- Conservez les permissions 0755 pour les dossiers et 0644 pour l'APK et les .so.

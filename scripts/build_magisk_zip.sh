#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK_PATH="${1:-$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk}"
OUT_DIR="$ROOT_DIR/dist"
OUT_ZIP="$OUT_DIR/Optica-Tucana-Aperture-Magisk.zip"
STAGE_DIR="$(mktemp -d)"

cleanup() {
  rm -rf "$STAGE_DIR"
}
trap cleanup EXIT

if [ ! -f "$APK_PATH" ]; then
  echo "ERROR: APK introuvable: $APK_PATH" >&2
  exit 1
fi

echo "==> Assemblage du module Magisk depuis $APK_PATH"
cp -a "$ROOT_DIR/magisk/." "$STAGE_DIR/"

PRIV_APP_DIR="$STAGE_DIR/system/product/priv-app/Aperture"
LIB64_APP_DIR="$PRIV_APP_DIR/lib/arm64"
SYS_LIB64_DIR="$STAGE_DIR/system/lib64"

mkdir -p "$PRIV_APP_DIR" "$LIB64_APP_DIR" "$SYS_LIB64_DIR" "$OUT_DIR"
cp "$APK_PATH" "$PRIV_APP_DIR/Aperture.apk"

# Extraction des bibliotheques natives arm64-v8a (C++ NDK + ML Kit)
TMP_UNZIP="$STAGE_DIR/_apk_libs"
mkdir -p "$TMP_UNZIP"
unzip -q -o "$APK_PATH" "lib/arm64-v8a/*.so" -d "$TMP_UNZIP" || true

if [ -d "$TMP_UNZIP/lib/arm64-v8a" ]; then
  cp -f "$TMP_UNZIP/lib/arm64-v8a/"*.so "$LIB64_APP_DIR/" || true
  cp -f "$TMP_UNZIP/lib/arm64-v8a/"liboptica_*.so "$SYS_LIB64_DIR/" || true
fi
rm -rf "$TMP_UNZIP"

# Verification stricte des 10 bibliotheques natives Optica actives
REQUIRED_LIBS=(
  "liboptica_core.so"
  "liboptica_detail.so"
  "liboptica_mfsr.so"
  "liboptica_night.so"
  "liboptica_flow.so"
  "liboptica_isp.so"
  "liboptica_lut3d.so"
  "liboptica_hdr.so"
  "liboptica_denoise.so"
  "liboptica_hd.so"
)

for lib in "${REQUIRED_LIBS[@]}"; do
  if [ ! -f "$LIB64_APP_DIR/$lib" ] || [ ! -f "$SYS_LIB64_DIR/$lib" ]; then
    echo "ERROR: Bibliotheque native manquante dans le module: $lib" >&2
    exit 1
  fi
done

chmod 0755 "$STAGE_DIR/META-INF/com/google/android/update-binary" "$STAGE_DIR/customize.sh" "$STAGE_DIR/uninstall.sh"
find "$STAGE_DIR" -type d -exec chmod 0755 {} +

rm -f "$OUT_ZIP"
(
  cd "$STAGE_DIR"
  zip -r -9 -q "$OUT_ZIP" .
)

echo "==> Module Magisk genere : $OUT_ZIP ($(du -h "$OUT_ZIP" | cut -f1))"

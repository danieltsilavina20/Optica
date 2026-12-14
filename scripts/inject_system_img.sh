#!/usr/bin/env bash
set -euo pipefail

# Script d'integration directe dans une image system/product decompressee (Phase 2 apres test Magisk)
# Usage: sudo bash scripts/inject_system_img.sh /chemin/vers/system_root [/chemin/vers/product_root]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SYSTEM_ROOT="${1:-}"
PRODUCT_ROOT="${2:-$SYSTEM_ROOT/product}"
MAGISK_ZIP="${3:-$ROOT_DIR/dist/Optica-Tucana-Aperture-Magisk.zip}"

if [ -z "$SYSTEM_ROOT" ] || [ ! -d "$SYSTEM_ROOT" ]; then
  echo "Usage: $0 <unpacked_system_root> [unpacked_product_root] [magisk_zip]" >&2
  exit 1
fi

if [ ! -f "$MAGISK_ZIP" ]; then
  echo "ERROR: Archive Magisk introuvable: $MAGISK_ZIP" >&2
  exit 1
fi

TMP_EXTRACT="$(mktemp -d)"
trap 'rm -rf "$TMP_EXTRACT"' EXIT
unzip -q -o "$MAGISK_ZIP" -d "$TMP_EXTRACT"

# Suppression des anciennes copies d'Aperture dans l'image decompressee
for OLD_DIR in \
  "$SYSTEM_ROOT/priv-app/Aperture" \
  "$SYSTEM_ROOT/product/priv-app/Aperture" \
  "$SYSTEM_ROOT/system_ext/priv-app/Aperture" \
  "$PRODUCT_ROOT/priv-app/Aperture" \
  "$SYSTEM_ROOT/app/Aperture" \
  "$PRODUCT_ROOT/app/Aperture"
do
  if [ -d "$OLD_DIR" ]; then
    echo "==> Suppression ancienne camera: $OLD_DIR"
    rm -rf "$OLD_DIR"
  fi
done

TARGET_PRIV_APP="$PRODUCT_ROOT/priv-app/Aperture"
TARGET_ETC_PERM="$PRODUCT_ROOT/etc/permissions"
TARGET_ETC_DEF="$PRODUCT_ROOT/etc/default-permissions"
TARGET_SYS_LIB64="$SYSTEM_ROOT/lib64"

mkdir -p "$TARGET_PRIV_APP/lib/arm64" "$TARGET_ETC_PERM" "$TARGET_ETC_DEF" "$TARGET_SYS_LIB64"

cp -a "$TMP_EXTRACT/system/product/priv-app/Aperture/." "$TARGET_PRIV_APP/"
cp -f "$TMP_EXTRACT/system/product/etc/permissions/"*.xml "$TARGET_ETC_PERM/"
cp -f "$TMP_EXTRACT/system/product/etc/default-permissions/"*.xml "$TARGET_ETC_DEF/"
cp -f "$TMP_EXTRACT/system/lib64/"*.so "$TARGET_SYS_LIB64/"

chmod -R 0755 "$TARGET_PRIV_APP"
find "$TARGET_PRIV_APP" -type f -exec chmod 0644 {} +
chmod 0644 "$TARGET_ETC_PERM/privapp-permissions-org.lineageos.aperture.xml"
chmod 0644 "$TARGET_ETC_DEF/default-permissions-org.lineageos.aperture.xml"
chmod 0644 "$TARGET_SYS_LIB64/"liboptica_*.so

# Ajout des proprietes aux dans product/build.prop ou system/build.prop si absentes
PROP_FILE="$PRODUCT_ROOT/etc/build.prop"
[ -f "$PROP_FILE" ] || PROP_FILE="$PRODUCT_ROOT/build.prop"
[ -f "$PROP_FILE" ] || PROP_FILE="$SYSTEM_ROOT/build.prop"

if [ -f "$PROP_FILE" ]; then
  if ! grep -q "vendor.camera.aux.packagelist" "$PROP_FILE"; then
    echo "" >> "$PROP_FILE"
    cat "$TMP_EXTRACT/system.prop" >> "$PROP_FILE"
    echo "==> Proprietes camera ajoutees a $PROP_FILE"
  fi
fi

echo "==> Optica integre avec succes dans l'image systeme decompressee."

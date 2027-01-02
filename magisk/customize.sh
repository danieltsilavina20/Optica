#!/sbin/sh

ui_print "****************************************"
ui_print "  Optica System Camera (Xiaomi tucana)  "
ui_print "  Remplacement systeme d'Aperture       "
ui_print "****************************************"

[ "$ARCH" = "arm64" ] || abort "! Architecture non supportee ($ARCH). arm64 requis."

DEVICE=$(getprop ro.product.device)
ANDROID_VER=$(getprop ro.build.version.release)
ui_print "- Appareil detecte : $DEVICE (Android $ANDROID_VER)"

# Remplacement dynamique : masque toute copie existante d'Aperture sur la ROM
REPLACE_LIST="/system/product/priv-app/Aperture"

for CANDIDATE in \
  "/system/priv-app/Aperture" \
  "/system/system_ext/priv-app/Aperture" \
  "/system_ext/priv-app/Aperture" \
  "/system/product/app/Aperture" \
  "/product/app/Aperture" \
  "/system/app/Aperture"
do
  if [ -d "$CANDIDATE" ]; then
    ui_print "- Copie existante detectee : $CANDIDATE (neutralisation)"
    case "$CANDIDATE" in
      /product/*)
        MOD_TARGET="$MODPATH/system${CANDIDATE}"
        ;;
      /system_ext/*)
        MOD_TARGET="$MODPATH/system${CANDIDATE}"
        ;;
      *)
        MOD_TARGET="$MODPATH${CANDIDATE}"
        ;;
    esac
    if [ "$MOD_TARGET" != "$MODPATH/system/product/priv-app/Aperture" ]; then
      mkdir -p "$MOD_TARGET"
      touch "$MOD_TARGET/.replace"
    fi
  fi
done

REPLACE="$REPLACE_LIST"

ui_print "- Installation d'Optica dans /system/product/priv-app/Aperture"
ui_print "- Installation des 10 bibliotheques natives C++ dans /system/lib64"

# Permissions strictes requises pour priv-app + libs natives
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm_recursive "$MODPATH/system/product/priv-app/Aperture" 0 0 0755 0644
if [ -d "$MODPATH/system/product/priv-app/Aperture/lib/arm64" ]; then
  set_perm_recursive "$MODPATH/system/product/priv-app/Aperture/lib/arm64" 0 0 0755 0644
fi
if [ -d "$MODPATH/system/lib64" ]; then
  set_perm_recursive "$MODPATH/system/lib64" 0 0 0755 0644
fi

# Nettoyage du cache de paquets Android pour eviter tout conflit d'APK/signature au redemarrage
if [ -d /data/system/package_cache ]; then
  rm -rf /data/system/package_cache/*
  ui_print "- Cache PackageManager nettoye"
fi

ui_print "- Installation terminee. Redemarrez pour activer Optica."

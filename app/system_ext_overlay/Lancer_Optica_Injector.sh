#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$APP_DIR"

if ! command -v python3 >/dev/null 2>&1; then
  if command -v zenity >/dev/null 2>&1; then
    zenity --error --title="Optica Halcyon" --text="Python 3 n'est pas installé.\nInstallez-le avec : sudo apt install python3 python3-tk"
  else
    echo "ERREUR : python3 n'est pas installé. Lancez : sudo apt install python3 python3-tk" >&2
  fi
  exit 1
fi

exec python3 "$APP_DIR/optica_injector.py" "$@"

#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STAGE="${VAPK_WIN_STAGE:-$ROOT/build/win-stage}"
JRE_CACHE="${VAPK_JRE_CACHE:-$ROOT/build/jre-cache}"
# Pin a GitHub Release asset instead of the Adoptium API endpoint: GitHub Actions
# runners occasionally receive HTTP 403 from api.adoptium.net.
JRE_URL="${VAPK_JRE_URL:-https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/OpenJDK17U-jre_x64_windows_hotspot_17.0.21.1_2.zip}"

if [ ! -f "$ROOT/desktop/runtime/xray.exe" ] || [ ! -f "$ROOT/desktop/runtime/geosite.dat" ] || [ ! -f "$ROOT/desktop/runtime/geoip.dat" ]; then
  bash "$ROOT/scripts/fetch-xray-windows.sh"
fi
if [ ! -f "$ROOT/desktop/build/libs/vapk-desktop.jar" ]; then
  echo "Missing desktop/build/libs/vapk-desktop.jar; run gradle :desktop:fatJar first." >&2
  exit 1
fi

rm -rf "$STAGE"
mkdir -p "$STAGE/runtime" "$STAGE/jre" "$JRE_CACHE"
cp "$ROOT/desktop/build/libs/vapk-desktop.jar" "$STAGE/vapk-desktop.jar"
cp "$ROOT/desktop/runtime/xray.exe" "$STAGE/runtime/"
cp "$ROOT/desktop/runtime/geoip.dat" "$STAGE/runtime/"
cp "$ROOT/desktop/runtime/geosite.dat" "$STAGE/runtime/"
cp "$ROOT/desktop/runtime/gfwlist.txt" "$STAGE/runtime/"
cp "$ROOT/desktop/runtime/XRAY-LICENSE.txt" "$STAGE/runtime/"
cp "$ROOT/desktop/installer/Vapk.ico" "$STAGE/Vapk.ico"

JRE_ZIP="$JRE_CACHE/temurin-17-jre-windows-x64.zip"
if [ ! -s "$JRE_ZIP" ]; then
  echo "Downloading Temurin 17 JRE for Windows x64..."
  curl -fL --retry 4 --retry-all-errors --retry-delay 2 --connect-timeout 20 \
    -H "User-Agent: Vapk-Build" -o "$JRE_ZIP.part" "$JRE_URL"
  mv "$JRE_ZIP.part" "$JRE_ZIP"
fi

EXTRACT="${VAPK_JRE_EXTRACT:-$ROOT/build/jre-extract}"
rm -rf "$EXTRACT"
mkdir -p "$EXTRACT"
PYTHON_BIN="$(command -v python3 || command -v python || true)"
if [ -z "$PYTHON_BIN" ]; then
  echo "Python 3 is required to extract the Windows JRE archive" >&2
  exit 1
fi
"$PYTHON_BIN" - "$JRE_ZIP" "$EXTRACT" <<'PY'
import sys, zipfile
zip_path, dest = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(zip_path) as z:
    z.extractall(dest)
PY
JAVAW="$(find "$EXTRACT" -type f -iname javaw.exe | head -n 1 || true)"
if [ -z "$JAVAW" ]; then
  echo "javaw.exe not found in downloaded JRE" >&2
  exit 1
fi
JRE_HOME="$(dirname "$(dirname "$JAVAW")")"
cp -a "$JRE_HOME"/. "$STAGE/jre/"
rm -rf "$EXTRACT"
test -f "$STAGE/jre/bin/javaw.exe"
echo "Windows installer stage ready: $STAGE"

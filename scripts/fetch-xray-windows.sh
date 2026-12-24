#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/desktop/runtime"
XRAY_VERSION="${XRAY_VERSION:-v26.12.22}"
ZIP="$OUT/xray-windows-64.zip"
mkdir -p "$OUT"

if [ ! -s "$ZIP" ]; then
  echo "Downloading Xray-core ${XRAY_VERSION} for Windows x64..."
  curl -fL --retry 4 --retry-delay 2 --connect-timeout 20 \
    -o "$ZIP" \
    "https://github.com/XTLS/Xray-core/releases/download/${XRAY_VERSION}/Xray-windows-64.zip"
fi

PYTHON_BIN="$(command -v python3 || command -v python || true)"
if [ -z "$PYTHON_BIN" ]; then
  echo "Python 3 is required to extract the Xray Windows archive" >&2
  exit 1
fi
"$PYTHON_BIN" - "$ZIP" "$OUT" <<'PY'
import os, sys, zipfile
zip_path, out = sys.argv[1], sys.argv[2]
mapping = {
    "xray.exe": "xray.exe",
    "geoip.dat": "geoip.dat",
    "geosite.dat": "geosite.dat",
    "LICENSE": "XRAY-LICENSE.txt",
}
with zipfile.ZipFile(zip_path) as z:
    names = set(z.namelist())
    for src, dst in mapping.items():
        if src not in names:
            raise SystemExit(f"missing {src} in {zip_path}")
        with z.open(src) as r, open(os.path.join(out, dst), "wb") as w:
            w.write(r.read())
PY

if [ ! -s "$OUT/gfwlist.txt" ]; then
  echo "Downloading gfwlist..."
  if ! curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 \
    -o "$OUT/gfwlist.txt" \
    "https://cdn.jsdelivr.net/gh/gfwlist/gfwlist@master/gfwlist.txt"; then
    cp "$ROOT/app/src/main/assets/gfwlist.txt" "$OUT/gfwlist.txt"
  fi
fi

rm -f "$ZIP"
ls -lh "$OUT/xray.exe" "$OUT/geoip.dat" "$OUT/geosite.dat" "$OUT/gfwlist.txt"

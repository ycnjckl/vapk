#!/usr/bin/env bash
set -euo pipefail
VERSION="${1:-v26.12.22}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/libs/libv2ray.aar"
mkdir -p "$ROOT/app/libs"
if [ -f "$OUT" ] && [ "${FORCE:-0}" != "1" ]; then
  echo "Already exists: $OUT"
  exit 0
fi
curl -fL --retry 3 -o "$OUT" \
  "https://github.com/2dust/AndroidLibXrayLite/releases/download/${VERSION}/libv2ray.aar"
ls -lh "$OUT"

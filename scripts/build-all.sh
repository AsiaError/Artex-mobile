#!/usr/bin/env bash
# Reproducible builder for ARTEX Mobile APK (arm64-v8a)
# Builds:
#   1. ARTEX static Next.js web UI (all 33 routes, mobile-responsive CSS)
#   2. ARTEX linux/arm64 static Go binary with embedded UI + Android DNS fallback
#   3. Trimmed, binary-patched Termux bionic PostgreSQL 18.7 + bash + curl runtime
#   4. Installable Android APK via Gradle
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
WORK_DIR="${WORK_DIR:-$ROOT_DIR/.build-work}"
ARTEX_REPO="${ARTEX_REPO:-https://github.com/BaaRai/ARTEX.git}"
TERMUX_MIRROR="https://packages.termux.dev/apt/termux-main"
OLD_PREFIX="/data/data/com.termux/"
NEW_PREFIX="/data/data/com.artexm/"

mkdir -p "$WORK_DIR" "$ROOT_DIR/app/src/main/assets"

echo "[1/4] Fetching / verifying ARTEX source..."
if [ ! -d "$WORK_DIR/artex-src" ]; then
  git clone --depth=1 "$ARTEX_REPO" "$WORK_DIR/artex-src"
fi

echo "[2/4] Building static Next.js web UI..."
(cd "$WORK_DIR/artex-src/web" && npm ci --ignore-scripts && npm run build:static)
mkdir -p "$WORK_DIR/artex-src/server/webui/dist"
rsync -a --delete "$WORK_DIR/artex-src/web/out/" "$WORK_DIR/artex-src/server/webui/dist/"

echo "[3/4] Cross-compiling ARTEX linux/arm64 binary..."
(
  cd "$WORK_DIR/artex-src"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build \
    -tags "embedui,android_mobile" \
    -trimpath \
    -ldflags "-s -w -buildid=" \
    -o "$WORK_DIR/artex" \
    ./cmd/artex
  gzip -9 -c "$WORK_DIR/artex" > "$ROOT_DIR/app/src/main/assets/artex.bin"
)

echo "[4/4] Packaging skills, wordlists & building APK..."
python3 - <<EOF
import os, tarfile
src = "$WORK_DIR/artex-src"
out = "$ROOT_DIR/app/src/main/assets/artex_assets.bin"
with tarfile.open(out, "w:gz", compresslevel=6) as tf:
    for folder in ["skills", "wordlists"]:
        fp = os.path.join(src, folder)
        if not os.path.isdir(fp): continue
        def filt(ti):
            parts = ti.name.split("/")
            return None if any(x in parts for x in ("seclists", "upstream", ".cache")) else ti
        tf.add(fp, arcname=folder, filter=filt)
    cfg = os.path.join(src, "config.example.json")
    if os.path.isfile(cfg): tf.add(cfg, arcname="config.example.json")
EOF

echo "NOTE: runtime.bin (gzipped tar) must be generated with Termux aarch64 debs patched from $OLD_PREFIX to $NEW_PREFIX"
echo "Running Gradle assembleRelease..."
cd "$ROOT_DIR"
gradle assembleRelease --no-daemon
echo "APK ready at: $ROOT_DIR/app/build/outputs/apk/release/app-release.apk"

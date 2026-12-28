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
ARTEX_REF="${ARTEX_REF:-10acfe87c7cddaf46d98373726c32744036bea51}"
TERMUX_MIRROR="https://packages.termux.dev/apt/termux-main"
OLD_PREFIX="/data/data/com.termux/"
NEW_PREFIX="/data/data/com.artexm/"

mkdir -p "$WORK_DIR" "$ROOT_DIR/app/src/main/assets"

echo "[1/6] Fetching / verifying ARTEX source..."
if [ ! -d "$WORK_DIR/artex-src/.git" ]; then
  rm -rf "$WORK_DIR/artex-src"
  git clone --no-checkout "$ARTEX_REPO" "$WORK_DIR/artex-src"
fi
git -C "$WORK_DIR/artex-src" fetch --depth=1 origin "$ARTEX_REF"
git -C "$WORK_DIR/artex-src" checkout --detach FETCH_HEAD
git -C "$WORK_DIR/artex-src" reset --hard "$ARTEX_REF"
git -C "$WORK_DIR/artex-src" clean -fdx
echo "Pinned ARTEX upstream commit: $(git -C "$WORK_DIR/artex-src" rev-parse HEAD)"

echo "[2/6] Applying Android mobile patches..."
cp "$ROOT_DIR/patches/android_mobile.go" "$WORK_DIR/artex-src/cmd/artex/android_mobile.go"
python3 "$ROOT_DIR/scripts/patch-artex-auth.py" "$WORK_DIR/artex-src/server/auth.go"
gofmt -w "$WORK_DIR/artex-src/server/auth.go" "$WORK_DIR/artex-src/server/routes.go" "$WORK_DIR/artex-src/server/artex_mobile_auth_test.go"
git -C "$WORK_DIR/artex-src" apply --check "$ROOT_DIR/patches/artex-mobile.patch"
git -C "$WORK_DIR/artex-src" apply "$ROOT_DIR/patches/artex-mobile.patch"

echo "[3/6] Building static Next.js web UI..."
(cd "$WORK_DIR/artex-src/web" && npm ci --ignore-scripts && NEXT_PUBLIC_ARTEX_MOBILE=1 npm run build:static)
mkdir -p "$WORK_DIR/artex-src/server/webui/dist"
rsync -a --delete "$WORK_DIR/artex-src/web/out/" "$WORK_DIR/artex-src/server/webui/dist/"

echo "[4/6] Testing ARTEX server middleware and routes..."
(
  cd "$WORK_DIR/artex-src"
  CGO_ENABLED=0 go test ./server
)

echo "[5/6] Cross-compiling ARTEX linux/arm64 binary..."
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

echo "[6/6] Packaging runtime, skills, wordlists & building APK..."
if [ ! -f "$ROOT_DIR/app/src/main/assets/runtime.bin" ]; then
  python3 "$ROOT_DIR/scripts/build-runtime.py" "$ROOT_DIR/app/src/main/assets/runtime.bin"
fi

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

echo "Running Gradle assembleRelease..."
cd "$ROOT_DIR"
gradle assembleRelease --no-daemon
echo "APK ready at: $ROOT_DIR/app/build/outputs/apk/release/app-release.apk"

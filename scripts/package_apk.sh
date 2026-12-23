#!/usr/bin/env bash
# package_apk.sh — 定位产物、校验签名、计算摘要并输出到 dist/
#
# 用法: scripts/package_apk.sh <target>
# 环境变量: CHROMIUM_WORK_DIR, OUT_DIR, DIST_DIR(默认 ./dist), AURORA_ARCH(默认 arm64)
# 退出码: 0 找到并校验通过;3 未找到产物(例如预算用尽,目标未完成)
set -euo pipefail

AURORA_TARGET="${1:?usage: package_apk.sh <ninja_target>}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
OUT_DIR="${OUT_DIR:-out/aurora-arm64}"
AURORA_ARCH="${AURORA_ARCH:-arm64}"
DIST_DIR="${DIST_DIR:-$PWD/dist}"
SRC_DIR="$CHROMIUM_WORK_DIR/src"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[package] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

case "$AURORA_TARGET" in
  content_shell_apk) DEFAULT_APK="ContentShell.apk"; PRODUCT="core" ;;
  chrome_public_apk) DEFAULT_APK="ChromePublic.apk"; PRODUCT="chrome" ;;
  *) DEFAULT_APK=""; PRODUCT="core" ;;
esac

APK=""
if [ -n "$DEFAULT_APK" ] && [ -f "$SRC_DIR/$OUT_DIR/apks/$DEFAULT_APK" ]; then
  APK="$SRC_DIR/$OUT_DIR/apks/$DEFAULT_APK"
else
  # 兜底:在 out/apks 下找最新修改的 apk
  APK="$(find "$SRC_DIR/$OUT_DIR/apks" -maxdepth 1 -name '*.apk' -printf '%T@ %p\n' 2>/dev/null \
        | sort -nr | head -1 | cut -d' ' -f2- || true)"
fi

if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  say "no apk produced yet (target=$AURORA_TARGET)"
  exit 3
fi

mkdir -p "$DIST_DIR"
OUT_APK="$DIST_DIR/aurora-${PRODUCT}-${AURORA_ARCH}.apk"
cp "$APK" "$OUT_APK"

# 签名校验:优先用 Chromium 自带的 apksigner,其次 ANDROID_HOME,其次 PATH
APKSIGNER=""
for cand in \
  "$SRC_DIR/$OUT_DIR/bin/../../third_party/android_sdk/public/build-tools/"*/apksigner \
  "${ANDROID_HOME:-/nonexistent}/build-tools/"*/apksigner \
  "$(command -v apksigner 2>/dev/null || true)"; do
  if [ -x "$cand" ]; then APKSIGNER="$cand"; break; fi
done

if [ -n "$APKSIGNER" ]; then
  say "apksigner verify using $APKSIGNER"
  "$APKSIGNER" verify --verbose "$OUT_APK" | sed 's/^/    /'
else
  say "warn: apksigner not found, skip signature verification"
fi

SIZE="$(du -h "$OUT_APK" | awk '{print $1}')"
SHA="$(sha256sum "$OUT_APK" | awk '{print $1}')"
say "apk=$OUT_APK size=$SIZE sha256=$SHA"
summary ""
summary "### APK"
summary "- path: \`$OUT_APK\`"
summary "- size: $SIZE"
summary "- sha256: \`$SHA\`"
echo "$SHA" > "$DIST_DIR/aurora-${PRODUCT}-${AURORA_ARCH}.apk.sha256"

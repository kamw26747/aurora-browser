#!/usr/bin/env bash
# gn_gen.sh — 应用补丁队列并生成 GN 构建目录(带参数生效校验与体量记账)
#
# 用法: scripts/gn_gen.sh
# 环境变量:
#   CHROMIUM_WORK_DIR   Chromium 根目录(默认 $GITHUB_WORKSPACE/chromium)
#   AURORA_REPO_ROOT    本仓库根目录(默认脚本上两级)
#   OUT_DIR             gn 输出目录,相对 src(默认 out/aurora-arm64)
#   SKIP_PATCHES=1      跳过补丁(调试用)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AURORA_REPO_ROOT="${AURORA_REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
SRC_DIR="$CHROMIUM_WORK_DIR/src"
OUT_DIR="${OUT_DIR:-out/aurora-arm64}"
ARGS_FILE="$AURORA_REPO_ROOT/kernel/args/aurora_arm64.gn"
PATCH_DIR="$AURORA_REPO_ROOT/kernel/patches"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[gn] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

export PATH="$CHROMIUM_WORK_DIR/depot_tools:$PATH"
export DEPOT_TOOLS_UPDATE=0

cd "$SRC_DIR"

# 1. 打补丁(补丁队列 = kernel/patches/*.patch,按文件名排序 git am)
if [ "${SKIP_PATCHES:-0}" != "1" ] && [ -d "$PATCH_DIR" ]; then
  shopt -s nullglob
  patches=("$PATCH_DIR"/*.patch)
  shopt -u nullglob
  if [ "${#patches[@]}" -gt 0 ]; then
    say "applying ${#patches[@]} patch(es)"
    # 幂等:已经应用过的补丁(在 git log 中能找到 Subject)跳过
    for p in "${patches[@]}"; do
      subject="$(sed -n 's/^Subject: //p' "$p" | head -1)"
      if [ -n "$subject" ] && git log --oneline -200 | grep -qF "$subject"; then
        say "skip already-applied: $(basename "$p")"
        continue
      fi
      say "git am $p"
      git am --3way "$p"
    done
  else
    say "no patches in kernel/patches, skip"
  fi
fi

# 2. 写入 args.gn 并生成
mkdir -p "$OUT_DIR"
cp "$ARGS_FILE" "$OUT_DIR/args.gn"
say "args.gn:"
sed 's/^/    /' "$OUT_DIR/args.gn"

say "gn gen $OUT_DIR"
gn gen "$OUT_DIR"

# 3. 校验关键参数确实生效(上游改名时能第一时间发现)
effective="$(gn args "$OUT_DIR" --list --short 2>/dev/null || true)"
: > /tmp/.gn_args_effective
for key in target_os target_cpu is_debug is_official_build symbol_level use_thin_lto; do
  line="$(echo "$effective" | grep -E "^${key} = " | head -1 || true)"
  echo "$line" >> /tmp/.gn_args_effective
done
say "effective args:"
sed 's/^/    /' /tmp/.gn_args_effective
summary ""
summary "### GN args (effective)"
summary '```'
cat /tmp/.gn_args_effective >> "$SUMMARY" 2>/dev/null || true
summary '```'
summary "- out dir size after gen: $(du -sh "$OUT_DIR" 2>/dev/null | awk '{print $1}')"
summary "- disk free: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"

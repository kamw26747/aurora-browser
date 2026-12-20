#!/usr/bin/env bash
# build_with_budget.sh — 在 job 时限内"主动收工"的 ninja 构建
#
# 退出码:
#   0   目标已完成(或已是最新)
#   75  预算用尽,已停止(SIGINT,或被 kill-after 强杀),应上传 ccache 并由下一 stage 接力
#   其它 真实构建失败
#
# 用法: scripts/build_with_budget.sh <ninja_target>
# 环境变量:
#   BUDGET_SECONDS   本次 ninja 预算(默认 15000 秒 ≈ 4.17 小时)
#   CHROMIUM_WORK_DIR, OUT_DIR, NINJA_JOBS(默认 4)
set -uo pipefail

AURORA_TARGET="${1:?usage: build_with_budget.sh <ninja_target>}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
OUT_DIR="${OUT_DIR:-out/aurora-arm64}"
BUDGET_SECONDS="${BUDGET_SECONDS:-15000}"
NINJA_JOBS="${NINJA_JOBS:-4}"
BUILD_LOG="${BUILD_LOG:-/tmp/aurora-build.log}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[build] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

export PATH="$CHROMIUM_WORK_DIR/depot_tools:$PATH"
export DEPOT_TOOLS_UPDATE=0

cd "$CHROMIUM_WORK_DIR/src"

say "target=$AURORA_TARGET out=$OUT_DIR jobs=$NINJA_JOBS budget=${BUDGET_SECONDS}s"
say "disk free before: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"
start_ts=$(date +%s)

set +e
# 输出同时落盘:失败时由 workflow 截取尾部作为 build-failed.log 上传
# (Actions 页面的日志在移动端/长日志下不好定位,落盘后可直接下载)
timeout --signal=INT --kill-after=90s "${BUDGET_SECONDS}" \
  autoninja -C "$OUT_DIR" -j "$NINJA_JOBS" "$AURORA_TARGET" 2>&1 | tee "$BUILD_LOG"
rc="${PIPESTATUS[0]}"
set -e

elapsed=$(( $(date +%s) - start_ts ))
say "ninja rc=$rc elapsed=${elapsed}s"

# ccache 统计(命中率是本流水线最关键的观测指标)
ccache_stats="$(ccache -s -v 2>/dev/null || ccache -s 2>/dev/null || true)"
echo "$ccache_stats" | sed 's/^/    /' || true

summary ""
summary "### Build stage result"
summary "- target: \`$AURORA_TARGET\`"
summary "- ninja rc: \`$rc\`, elapsed: $(( elapsed / 60 )) min"
summary "- disk free after: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"
summary "- out size: $(du -sh "$OUT_DIR" 2>/dev/null | awk '{print $1}')"
summary '```'
echo "$ccache_stats" >> "$SUMMARY" 2>/dev/null || true
summary '```'

if [ "$rc" -eq 0 ]; then
  say "target complete"
  exit 0
fi
# 124(timeout)/130(SIGINT=128+2)/137(SIGKILL=128+9,siso 90s 内没退干净)/
# 143(SIGTERM=128+15) 都算「预算用尽」,不是编译失败。
# 曾因只认 124/130,siso 被 kill-after 强杀后 rc=137 被误判为真实编译失败,
# 还被写成 BUILD_FAILED 熔断标记,整条流水线白停了一轮。
if [ "$rc" -eq 124 ] || [ "$rc" -eq 130 ] || [ "$rc" -eq 137 ] || [ "$rc" -eq 143 ]; then
  say "budget exhausted -> graceful stop, hand off to next stage"
  exit 75
fi

say "build FAILED (rc=$rc)"
# 真实失败时尽量给出最后一次出错的日志上下文,便于 Actions 页面直接定位
if [ -f "$OUT_DIR/.ninja_log" ]; then
  tail -n 20 "$OUT_DIR/.ninja_log" >&2 || true
fi
exit "$rc"

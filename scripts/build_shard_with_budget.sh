#!/usr/bin/env bash
# build_shard_with_budget.sh — 分片模式:在预算内按目标清单分批调用 autoninja
#
# 与 build_with_budget.sh 互补:那里编"一个顶层目标",这里编"一份 .o 清单"
# (清单由 tools/shard_targets.py 生成)。分片之间靠各自的 ccache 车道汇总,
# 最后由 build/finalize 段合并车道后跑完整目标(命中缓存)+ 链接。
#
# 退出码与 build_with_budget.sh 一致:
#   0   清单内目标全部编完
#   75  预算用尽(已 SIGINT 优雅停止)
#   其它 真实构建失败
#
# 用法: scripts/build_shard_with_budget.sh <targets-file>
# 环境变量:
#   BUDGET_SECONDS / NINJA_JOBS / CHROMIUM_WORK_DIR / OUT_DIR / BUILD_LOG
#   BATCH_SIZE        每次 autoninja 传入的目标数(默认 3000;防 argv 过长)
set -uo pipefail

TARGETS_FILE="${1:?usage: build_shard_with_budget.sh <targets-file>}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
OUT_DIR="${OUT_DIR:-out/aurora-arm64}"
BUDGET_SECONDS="${BUDGET_SECONDS:-15000}"
NINJA_JOBS="${NINJA_JOBS:-4}"
BUILD_LOG="${BUILD_LOG:-/tmp/aurora-build.log}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"
BATCH_SIZE="${BATCH_SIZE:-3000}"

say() { echo "[shard] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

export PATH="$CHROMIUM_WORK_DIR/depot_tools:$PATH"
export DEPOT_TOOLS_UPDATE=0

if [ ! -s "$TARGETS_FILE" ]; then
  say "empty target slice ($TARGETS_FILE), nothing to do"
  exit 0
fi
mapfile -t TARGETS < "$TARGETS_FILE"
total="${#TARGETS[@]}"

cd "$CHROMIUM_WORK_DIR/src"
: > "$BUILD_LOG"
say "targets=$total out=$OUT_DIR jobs=$NINJA_JOBS batch=$BATCH_SIZE budget=${BUDGET_SECONDS}s"
say "disk free before: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"
start_ts=$(date +%s)
deadline=$(( start_ts + BUDGET_SECONDS ))
rc=0
batches=0
finished=0

for ((i=0; i<total; i+=BATCH_SIZE)); do
  now=$(date +%s)
  remain=$(( deadline - now ))
  if [ "$remain" -le 0 ]; then
    rc=124
    break
  fi
  batch=( "${TARGETS[@]:i:BATCH_SIZE}" )
  batches=$((batches + 1))
  say "batch $batches: ${#batch[@]} targets (offset $i/$total), remaining ${remain}s"
  set +e
  timeout --signal=INT --kill-after=90s "$remain" \
    autoninja -C "$OUT_DIR" -j "$NINJA_JOBS" "${batch[@]}" 2>&1 | tee -a "$BUILD_LOG"
  brc="${PIPESTATUS[0]}"
  set -e
  if [ "$brc" -ne 0 ]; then
    rc="$brc"
    break
  fi
  finished=$((finished + ${#batch[@]}))
done

elapsed=$(( $(date +%s) - start_ts ))
say "ninja rc=$rc elapsed=${elapsed}s batches=$batches requested=$total finished_batches_targets=$finished"

ccache_stats="$(ccache -s -v 2>/dev/null || ccache -s 2>/dev/null || true)"
echo "$ccache_stats" | sed 's/^/    /' || true

summary ""
summary "### Shard build result (${SHARD_LABEL:-shard})"
summary "- targets in slice: $total, batches run: $batches, elapsed: $(( elapsed / 60 )) min"
summary "- ninja rc: \`$rc\`"
summary "- disk free after: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"
summary "- out size: $(du -sh "$OUT_DIR" 2>/dev/null | awk '{print $1}')"
summary '```'
echo "$ccache_stats" >> "$SUMMARY" 2>/dev/null || true
summary '```'

if [ "$rc" -eq 0 ]; then
  say "shard slice complete"
  exit 0
fi
# 124(timeout)/130(SIGINT)/137(SIGKILL,kill-after 兜底)/143(SIGTERM) 都算预算用尽。
# siso 收到 SIGINT 后 90s 内没退干净会被 SIGKILL 成 137,旧代码只认 124/130,
# 于是把「正常收工」误判成真实编译失败并写 BUILD_FAILED 熔断,整轮白跑。
if [ "$rc" -eq 124 ] || [ "$rc" -eq 130 ] || [ "$rc" -eq 137 ] || [ "$rc" -eq 143 ]; then
  say "budget exhausted -> graceful stop, hand off to next run"
  exit 75
fi
say "build FAILED (rc=$rc)"
if [ -f "$OUT_DIR/.ninja_log" ]; then
  tail -n 20 "$OUT_DIR/.ninja_log" >&2 || true
fi
exit "$rc"

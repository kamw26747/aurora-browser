#!/usr/bin/env bash
# consolidate_ccache_lanes.sh — 把主车道 + s1..sK 合并成主车道的新 base(一次性去重迁移)
#
# 用法: CCACHE_RELEASE=ccache-<rev>[-x64] CHROMIUM_REV=<rev> MERGE_SHARDS=16 \
#         scripts/consolidate_ccache_lanes.sh
#
# 行为:
#   1) 逐条车道流式下载并解压到同一个 merged 目录(重复条目按路径覆盖,只保留一份),
#      每拉完一条立刻删除临时资产,磁盘峰值 ≈ merged(唯一内容) + 单车道资产。
#   2) relay consolidate 把 merged 打包成新的 base(分片 ≤1.8GiB),state.json 写
#      gen = max(各车道 gen)+1、deltas=[]、consolidated_lanes={lane: gen}。
#   3) 上传顺序:base 分片 → manifest → 旧 state 备份 → 最后才覆盖 state.json,
#      保证中途任何时刻读者看到的 state 引用的资产都已存在。
#   4) 上传前复核远端主车道 gen 未变;若期间有别的 run 推进了 gen 则中止,不覆盖。
#      旧主车道 delta/manifest 资产保留(仅几十 MB),用于回滚。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELAY="$REPO_ROOT/tools/ccache_relay.py"

: "${CCACHE_RELEASE:?CCACHE_RELEASE 未设置}"
: "${CHROMIUM_REV:?CHROMIUM_REV 未设置}"
MERGE_SHARDS="${MERGE_SHARDS:-0}"
RUNNER_TEMP="${RUNNER_TEMP:-/tmp}"

case "$MERGE_SHARDS" in
  ''|*[!0-9]*) echo "consolidate: MERGE_SHARDS 必须是整数(得到 '$MERGE_SHARDS')" >&2; exit 2 ;;
esac
if [ "$MERGE_SHARDS" -lt 1 ] || [ "$MERGE_SHARDS" -gt 16 ]; then
  echo "consolidate: MERGE_SHARDS 需在 1..16(得到 $MERGE_SHARDS)" >&2; exit 2
fi

WORK="$RUNNER_TEMP/consolidate"
rm -rf "$WORK"
mkdir -p "$WORK/merged" "$WORK/out" "$WORK/states" "$WORK/dl"

state_gen() {
  python3 -c 'import json,sys
try:
    print(int(json.load(open(sys.argv[1])).get("gen", 0)))
except Exception:
    print(0)' "$1"
}

download_state_to() {
  local release="$1" dst="$2" tmp
  tmp="$(mktemp -d "$WORK/state-probe.XXXXXX")"
  gh release view "$release" >/dev/null 2>&1 || { rm -rf "$tmp"; return 1; }
  if ! gh release download "$release" --pattern 'state.json' --dir "$tmp" --clobber 2>/dev/null; then
    rm -rf "$tmp"; return 1
  fi
  [ -f "$tmp/state.json" ] || { rm -rf "$tmp"; return 1; }
  mv "$tmp/state.json" "$dst"
  rm -rf "$tmp"
}

LANES=(main)
for i in $(seq 1 "$MERGE_SHARDS"); do
  LANES+=("s$i")
done

COVERED_ARGS=()
LANE_SUMMARY=""
MAX_GEN=0
EXTRACTED=0

for lane in "${LANES[@]}"; do
  if [ "$lane" = "main" ]; then
    release="$CCACHE_RELEASE"
  else
    release="${CCACHE_RELEASE}-${lane}"
  fi
  state_file="$WORK/states/$lane.json"
  if ! download_state_to "$release" "$state_file"; then
    echo "consolidate: lane $lane 跳过($release 不存在或无 state.json)"
    continue
  fi
  gen="$(state_gen "$state_file")"
  echo "consolidate: lane $lane gen=$gen 开始解压"
  mapfile -t ASSETS < <(python3 "$RELAY" plan --state "$state_file" \
    | python3 -c 'import json,sys; [print(a) for a in json.load(sys.stdin).get("assets", [])]')
  rm -rf "$WORK/dl"
  mkdir -p "$WORK/dl"
  for a in "${ASSETS[@]}"; do
    gh release download "$release" --pattern "$a" --dir "$WORK/dl" --clobber
  done
  if [ "${#ASSETS[@]}" -gt 0 ]; then
    python3 "$RELAY" extract --src-dir "$WORK/dl" --state "$state_file" \
      --dest "$WORK/merged" --verify > "$WORK/extract-$lane.json"
    echo "consolidate: lane $lane extracted ${#ASSETS[@]} asset(s)"
  else
    echo "consolidate: lane $lane 无资产"
  fi
  rm -rf "$WORK/dl"
  COVERED_ARGS+=(--covered-lane "$lane=$gen")
  LANE_SUMMARY+="$lane:$gen "
  if [ "$gen" -gt "$MAX_GEN" ]; then MAX_GEN="$gen"; fi
  EXTRACTED=$((EXTRACTED + 1))
done

if [ "$EXTRACTED" -eq 0 ]; then
  echo "consolidate: 没有任何可合并的车道" >&2
  exit 1
fi

MAIN_STATE="$WORK/states/main.json"
MAIN_GEN=0
if [ -f "$MAIN_STATE" ]; then MAIN_GEN="$(state_gen "$MAIN_STATE")"; fi
NEW_GEN=$((MAX_GEN + 1))
echo "consolidate: merged $EXTRACTED lane(s) [$LANE_SUMMARY] -> new gen=$NEW_GEN"

python3 "$RELAY" consolidate \
  --merged-dir "$WORK/merged" --out-dir "$WORK/out" \
  --gen "$NEW_GEN" --chromium-rev "$CHROMIUM_REV" \
  --compressor zstd "${COVERED_ARGS[@]}" | tee "$WORK/out/consolidate-result.json"

# 上传前复核:远端主车道 gen 必须仍是开始时读到的 MAIN_GEN,否则说明期间有
# 别的 run 推进了 gen,此时覆盖 state.json 会丢掉对方的 delta。
if ! download_state_to "$CCACHE_RELEASE" "$WORK/state-recheck.json"; then
  echo "::error::consolidate: 复核时读不到 $CCACHE_RELEASE 的 state.json,中止上传" >&2
  exit 1
fi
NOW_GEN="$(state_gen "$WORK/state-recheck.json")"
if [ "$NOW_GEN" -ne "$MAIN_GEN" ]; then
  echo "::error::consolidate: 合并期间远端 $CCACHE_RELEASE 的 gen 由 $MAIN_GEN 变为 $NOW_GEN,放弃上传以免覆盖" >&2
  exit 1
fi

cp "$MAIN_STATE" "$WORK/out/state-gen$(printf '%04d' "$MAIN_GEN").backup.json"

# 顺序很重要:先传分片与 manifest,再传 state.json(读者只有看到新 state 才会引用新资产)
gh release upload "$CCACHE_RELEASE" "$WORK"/out/base.tar.zst.part.* --clobber
gh release upload "$CCACHE_RELEASE" "$WORK"/out/manifest-*.json "$WORK"/out/state-gen*.backup.json --clobber
gh release upload "$CCACHE_RELEASE" "$WORK/out/state.json" --clobber

python3 - "$WORK/out/consolidate-result.json" "$MAIN_GEN" <<'PY'
import json, sys
res = json.load(open(sys.argv[1]))
print(
    "consolidate summary: gen={}->{} entries={} base_parts={} base_bytes={} lanes={}".format(
        sys.argv[2], res["gen"], res["entries"], res["parts"],
        res["base"]["size"], ",".join(f"{k}:{v}" for k, v in sorted(res["consolidated_lanes"].items())),
    )
)
PY

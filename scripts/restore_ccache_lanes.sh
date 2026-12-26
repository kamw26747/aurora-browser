#!/usr/bin/env bash
# restore_ccache_lanes.sh — 把 Release 上的 ccache 车道还原到 $CCACHE_DIR
#
# 用法: scripts/restore_ccache_lanes.sh main [s1 s2 ...]
#   tag 名与 Release 的对应:main -> $CCACHE_RELEASE; s<N> -> $CCACHE_RELEASE-s<N>
#   每条车道先只拉 state.json,按 plan 拉分片资产,extract --verify 后把 manifest
#   放到 $RUNNER_TEMP/manifests/<tag>.json(供后续 pack 做去重合并)。
#
# 合并车道(state.json 里带 consolidated_lanes: {lane: gen}):
#   主车道已把 s1..sK 合并进自己的 base 时,分片车道不再整条下载:
#     - 远端分片 gen <= consolidated_lanes[tag] → 完全跳过(0 资产,也不用 manifest)
#     - 远端分片 gen >  consolidated_lanes[tag] → 只增量拉 gen 更高的 delta
#       (plan/extract --min-gen),并拉该 gen 的 manifest 供主车道 pack 去重
#   旧 state(没有 consolidated_lanes 字段)走原逻辑,整条还原,向后兼容。
#
# 环境变量:
#   CCACHE_RELEASE  ccache 主车道 Release 名(必填,如 ccache-<rev>[-x64])
#   CCACHE_DIR      ccache 目录(默认 /home/runner/.ccache)
#   RUNNER_TEMP     临时目录(默认 /tmp)
#   GH_TOKEN        gh 鉴权(或已用 gh auth login 登录)
#
# 之所以抽成脚本:workflow 里要让它与 fetch_chromium.sh 并行跑(两步无依赖,
# 串行时 restore ~12min + fetch ~15min 叠加在关键路径上)。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELAY="$REPO_ROOT/tools/ccache_relay.py"

: "${CCACHE_RELEASE:?CCACHE_RELEASE 未设置}"
CCACHE_DIR="${CCACHE_DIR:-/home/runner/.ccache}"
RUNNER_TEMP="${RUNNER_TEMP:-/tmp}"

mkdir -p "$CCACHE_DIR" "$RUNNER_TEMP/manifests"

TOTAL_ASSETS=0
TOTAL_BYTES=0
FULL_LANES=0
INCR_LANES=0
SKIPPED_LANES=0

state_gen() {
  python3 -c 'import json,sys
try:
    print(int(json.load(open(sys.argv[1])).get("gen", 0)))
except Exception:
    print(0)' "$1"
}

# 读取主车道 state 中记录的"该分片车道已被覆盖到的 gen";没有则输出空串。
covered_gen_of() {
  python3 -c 'import json,sys
try:
    st = json.load(open(sys.argv[1]))
except Exception:
    sys.exit(0)
v = (st.get("consolidated_lanes") or {}).get(sys.argv[2])
if v is not None:
    print(int(v))' "$1" "$2"
}

download_state() {
  local release="$1" dl="$2"
  gh release view "$release" >/dev/null 2>&1 || return 1
  gh release download "$release" --pattern 'state.json' --dir "$dl" --clobber 2>/dev/null || return 1
  [ -f "$dl/state.json" ]
}

# restore_lane <release> <tag> [min_gen]
#   min_gen 为空 = 整条还原;非空 = 只还原 gen > min_gen 的归档(增量)
restore_lane() {
  local release="$1" tag="$2" min_gen="${3:-}"
  local dl="$RUNNER_TEMP/dl-$tag"
  local -a ASSETS=()
  local -a PLAN_ARGS=(--state "$dl/state.json")
  rm -rf "$dl"
  mkdir -p "$dl"
  if ! download_state "$release" "$dl"; then
    echo "lane $tag: release $release 不存在或无 state.json(空)"
    return 0
  fi
  local gen
  gen="$(state_gen "$dl/state.json")"
  if [ -n "$min_gen" ]; then
    PLAN_ARGS+=(--min-gen "$min_gen")
  fi
  local plan_json bytes
  plan_json="$(python3 "$RELAY" plan "${PLAN_ARGS[@]}")"
  mapfile -t ASSETS < <(python3 -c 'import json,sys; [print(a) for a in json.load(sys.stdin).get("assets", [])]' <<<"$plan_json")
  bytes="$(python3 -c 'import json,sys; print(int(json.load(sys.stdin).get("bytes", 0)))' <<<"$plan_json")"
  if [ "${#ASSETS[@]}" -eq 0 ]; then
    if [ -n "$min_gen" ]; then
      echo "lane $tag: gen=$gen 自 gen>$min_gen 起无新增资产"
    else
      echo "lane $tag: gen=$gen 无资产"
    fi
  else
    echo "lane $tag: restoring ${#ASSETS[@]} asset(s), gen=$gen, bytes=$bytes${min_gen:+, min_gen=$min_gen}"
    for a in "${ASSETS[@]}"; do
      gh release download "$release" --pattern "$a" --dir "$dl" --clobber
    done
    local -a EXTRACT_ARGS=(--src-dir "$dl" --state "$dl/state.json" --dest "$CCACHE_DIR" --verify)
    if [ -n "$min_gen" ]; then
      EXTRACT_ARGS+=(--min-gen "$min_gen")
    fi
    python3 "$RELAY" extract "${EXTRACT_ARGS[@]}" >/dev/null
    TOTAL_ASSETS=$((TOTAL_ASSETS + ${#ASSETS[@]}))
    TOTAL_BYTES=$((TOTAL_BYTES + bytes))
  fi
  local mname
  mname="manifest-$(printf '%04d' "$gen").json"
  if [ "$gen" -gt 0 ] && gh release download "$release" --pattern "$mname" \
      --dir "$RUNNER_TEMP/manifests" --clobber 2>/dev/null; then
    mv "$RUNNER_TEMP/manifests/$mname" "$RUNNER_TEMP/manifests/$tag.json"
    echo "lane $tag: manifest -> manifests/$tag.json"
  fi
  if [ -n "$min_gen" ]; then
    INCR_LANES=$((INCR_LANES + 1))
  else
    FULL_LANES=$((FULL_LANES + 1))
  fi
  return 0
}

WANT_MAIN=0
SHARD_TAGS=()
for tag in "$@"; do
  case "$tag" in
    main) WANT_MAIN=1 ;;
    s*) SHARD_TAGS+=("$tag") ;;
    *) echo "restore: 未知车道 tag: $tag(只接受 main / s<N>)" >&2; exit 2 ;;
  esac
done

MAIN_STATE=""
if [ "$WANT_MAIN" -eq 1 ]; then
  restore_lane "$CCACHE_RELEASE" main ""
  MAIN_STATE="$RUNNER_TEMP/dl-main/state.json"
fi

for tag in "${SHARD_TAGS[@]}"; do
  release="${CCACHE_RELEASE}-${tag}"
  covered=""
  if [ -n "$MAIN_STATE" ] && [ -f "$MAIN_STATE" ]; then
    covered="$(covered_gen_of "$MAIN_STATE" "$tag")"
  fi
  if [ -z "$covered" ]; then
    # 旧 state(无 consolidated_lanes)或主车道未合并该分片:整条还原
    restore_lane "$release" "$tag" ""
    continue
  fi

  probe="$RUNNER_TEMP/probe-$tag"
  rm -rf "$probe"
  mkdir -p "$probe"
  if ! download_state "$release" "$probe"; then
    echo "lane $tag: release $release 不存在或无 state.json(空),跳过"
    SKIPPED_LANES=$((SKIPPED_LANES + 1))
    continue
  fi
  remote_gen="$(state_gen "$probe/state.json")"
  if [ "$remote_gen" -le "$covered" ]; then
    echo "lane $tag: covered by main consolidated state (remote gen=$remote_gen <= covered_gen=$covered), skipped"
    SKIPPED_LANES=$((SKIPPED_LANES + 1))
    continue
  fi
  echo "lane $tag: incremental after consolidated gen=$covered (remote gen=$remote_gen)"
  restore_lane "$release" "$tag" "$covered"
done

echo "restore summary: full_lanes=$FULL_LANES incremental_lanes=$INCR_LANES skipped_lanes=$SKIPPED_LANES assets=$TOTAL_ASSETS bytes=$TOTAL_BYTES"

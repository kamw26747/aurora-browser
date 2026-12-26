#!/usr/bin/env bash
# publish_ccache_lane.sh — 打包并上传一条 ccache 车道的增量(delta)
#
# 用法: scripts/publish_ccache_lane.sh <main|sN> [extra-manifest ...]
#
# 环境变量(workflow 顶层已提供):
#   CCACHE_RELEASE  主车道 Release 名(如 ccache-<rev>[-x64]);sN 车道为 ${CCACHE_RELEASE}-sN
#   CCACHE_DIR      ccache 目录
#   RUNNER_TEMP     临时目录(默认 /tmp)
#   CHROMIUM_REV    Chromium 修订(写入 state.json)
#   GH_TOKEN        gh 鉴权
#
# 行为:
#   1) 打包前重读远端 state.json(~1KB):job 开头 restore 的基线可能已被别的 run
#      推进;若 gen 变了,改用远端最新 state 与 manifest 作为 diff 基线,避免把
#      已有条目重复打包进 delta,也避免用旧 state.json 覆盖别人的 delta 记录。
#   2) 把本车道当前 manifest 与 extra-manifest(主车道合并 s1..sK;分片车道合并 main)
#      求并集作为"已覆盖条目",只打包真正新增的 ccache 条目。
#      例外(主车道已合并分片后,state 带 consolidated_lanes):主车道把 extra-manifest
#      当作"待吸收的分片增量"而不是旧覆盖——只对比主车道自己的 manifest,把分片新增
#      条目一并打进主车道 delta;若该分片 manifest 的条目已全部被主车道新 manifest
#      覆盖,则把 consolidated_lanes[分片] 推进到该分片的 gen,下次 restore 直接跳过它。
#   3) added=0 时不写 manifest、不上传任何资产(不制造孤儿 manifest,不空改 state)。
#   4) 上传前再核对一次远端 state 的 gen 仍等于本次 pack 的基线;若期间被别的 run
#      推进,丢弃本次产物、基于新基线重打(最多 3 次),避免 --clobber 互相覆盖丢 delta。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELAY="$REPO_ROOT/tools/ccache_relay.py"

LANE="${1:?usage: publish_ccache_lane.sh <main|sN> [extra-manifest ...]}"
shift

CCACHE_DIR="${CCACHE_DIR:-/home/runner/.ccache}"
RUNNER_TEMP="${RUNNER_TEMP:-/tmp}"
: "${CCACHE_RELEASE:?CCACHE_RELEASE 未设置}"
: "${CHROMIUM_REV:?CHROMIUM_REV 未设置}"

case "$LANE" in
  main) RELEASE="$CCACHE_RELEASE" ;;
  s*)   RELEASE="${CCACHE_RELEASE}-${LANE}" ;;
  *) echo "publish_lane: 未知车道 '$LANE'(只接受 main / sN)" >&2; exit 2 ;;
esac

mkdir -p "$RUNNER_TEMP/manifests"
DL="$RUNNER_TEMP/dl-$LANE"
SYNC="$RUNNER_TEMP/sync-$LANE"
OUT="$RUNNER_TEMP/ccache-out-$LANE"
mkdir -p "$DL" "$SYNC"

state_gen() {
  python3 -c 'import json,sys
try:
    print(int(json.load(open(sys.argv[1])).get("gen", 0)))
except Exception:
    print(0)' "$1"
}

manifest_gen() {
  python3 -c 'import json,sys
try:
    print(int(json.load(open(sys.argv[1])).get("gen", -1)))
except Exception:
    print(-1)' "$1"
}

# 读取远端 state.json(Release 不存在时返回非零;状态文件 ~1KB,开销可忽略)
download_remote_state() {
  local dir="$1"
  rm -f "$dir/state.json"
  gh release view "$RELEASE" >/dev/null 2>&1 || return 1
  gh release download "$RELEASE" --pattern 'state.json' --dir "$dir" --clobber 2>/dev/null || return 1
  [ -f "$dir/state.json" ]
}

if download_remote_state "$SYNC"; then
  REMOTE_GEN="$(state_gen "$SYNC/state.json")"
  cp "$SYNC/state.json" "$DL/state.json"
else
  REMOTE_GEN=0
fi
PREV_GEN="$REMOTE_GEN"
GEN=$((PREV_GEN + 1))

# 主车道 state 是否已合并分片(带 consolidated_lanes):是则 extra-manifest 走吸收模式
is_absorb() {
  python3 -c 'import json,sys
try:
    st = json.load(open(sys.argv[1]))
except Exception:
    sys.exit(1)
sys.exit(0 if st.get("consolidated_lanes") else 1)' "$DL/state.json"
}

for attempt in 1 2 3; do
  ABSORB=0
  if [ "$LANE" = "main" ] && is_absorb; then
    ABSORB=1
    echo "lane $LANE: absorb mode(主车道 state 已 consolidated_lanes,分片 manifest 作为待吸收增量)"
  fi
  # ---- 选本车道的旧 manifest:优先用与 PREV_GEN 匹配的远端 manifest ----
  MANIFEST_IN=()
  ABSORB_MF=()
  LOCAL_MF="$RUNNER_TEMP/manifests/$LANE.json"
  if [ "$PREV_GEN" -gt 0 ]; then
    if [ ! -f "$LOCAL_MF" ] || [ "$(manifest_gen "$LOCAL_MF")" != "$PREV_GEN" ]; then
      MNAME="manifest-$(printf '%04d' "$PREV_GEN").json"
      rm -f "$SYNC/$MNAME"
      if gh release download "$RELEASE" --pattern "$MNAME" --dir "$SYNC" --clobber 2>/dev/null \
          && [ -f "$SYNC/$MNAME" ]; then
        LOCAL_MF="$SYNC/$MNAME"
      else
        echo "::warning::lane $LANE: 取不到 $RELEASE 的 $MNAME,沿用本地 manifest"
      fi
    fi
    [ -f "$LOCAL_MF" ] && MANIFEST_IN+=("$LOCAL_MF")
  fi
  for mf in "$@"; do
    [ -f "$mf" ] || continue
    if [ "$ABSORB" -eq 1 ]; then
      ABSORB_MF+=("$mf")
    else
      MANIFEST_IN+=("$mf")
    fi
  done

  OLD_MANIFEST=""
  if [ "${#MANIFEST_IN[@]}" -gt 0 ]; then
    python3 "$RELAY" merge-manifests --out "$SYNC/merged-old.json" "${MANIFEST_IN[@]}" >/dev/null
    OLD_MANIFEST="$SYNC/merged-old.json"
  fi
  echo "lane $LANE: prev_gen=$PREV_GEN -> gen=$GEN old_manifest=${OLD_MANIFEST:-none} (attempt $attempt/3)"

  rm -rf "$OUT"
  mkdir -p "$OUT"
  python3 "$RELAY" pack \
    --ccache-dir "$CCACHE_DIR" --out-dir "$OUT" --gen "$GEN" \
    --chromium-rev "$CHROMIUM_REV" --compressor zstd \
    ${OLD_MANIFEST:+--old-manifest "$OLD_MANIFEST"} \
    --prev-state "$DL/state.json" | tee "$OUT/pack-result.json"

  ADDED="$(python3 -c 'import json,sys; print(int(json.load(open(sys.argv[1])).get("added", 0)))' "$OUT/pack-result.json")"
  if [ "$ADDED" -eq 0 ]; then
    echo "lane $LANE: 没有新增 ccache 条目(added=0),跳过上传"
    exit 0
  fi

  # 吸收模式:若分片 manifest 的条目已全部被主车道新 manifest 覆盖,推进 consolidated_lanes
  if [ "$ABSORB" -eq 1 ] && [ "${#ABSORB_MF[@]}" -gt 0 ]; then
    ABSORBED="$(python3 - "$OUT/state.json" "$OUT/manifest-$(printf '%04d' "$GEN").json" "${ABSORB_MF[@]}" <<'PYABSORB'
import json, os, sys
state_path, manifest_path, *mfs = sys.argv[1:]
state = json.load(open(state_path))
cum = set(json.load(open(manifest_path)).get("entries", {}))
cl = state.setdefault("consolidated_lanes", {})
changed = []
for mf in mfs:
    try:
        m = json.load(open(mf))
    except Exception:
        continue
    lane = os.path.basename(mf)[:-5]
    gen = int(m.get("gen", 0))
    entries = set(m.get("entries", {}))
    if gen > int(cl.get(lane, 0)) and entries <= cum:
        cl[lane] = gen
        changed.append(f"{lane}={gen}")
if changed:
    with open(state_path, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2, sort_keys=True)
        f.write("\n")
print(",".join(changed))
PYABSORB
)"
    echo "lane $LANE: absorbed shard manifests: ${ABSORBED:-none}"
  fi

  # ---- 上传前核对:远端 state 的 gen 必须仍等于本次 pack 的基线 PREV_GEN ----
  # 若别的 run 刚推进了 gen,直接 --clobber 会用同名 delta-<gen>/manifest/state
  # 覆盖对方新增的记录。此时换成远端最新 state 重新打包(最多 3 次)。
  if download_remote_state "$SYNC"; then
    NOW_GEN="$(state_gen "$SYNC/state.json")"
  else
    NOW_GEN=0
  fi
  if [ "$NOW_GEN" -ne "$PREV_GEN" ]; then
    if [ "$attempt" -ge 3 ]; then
      echo "::error::lane $LANE: 远端 $RELEASE 的 state 连续变化(基线 $PREV_GEN -> 现在 $NOW_GEN),放弃本次上传以免覆盖"
      exit 1
    fi
    echo "::warning::lane $LANE: 打包期间远端 state 由 gen=$PREV_GEN 变为 $NOW_GEN,基于新基线重打(attempt $attempt/3)"
    cp "$SYNC/state.json" "$DL/state.json"
    PREV_GEN="$NOW_GEN"
    GEN=$((PREV_GEN + 1))
    continue
  fi

  if ! gh release view "$RELEASE" >/dev/null 2>&1; then
    if [ "$LANE" = "main" ]; then
      gh release create "$RELEASE" --prerelease \
        --title "ccache relay for $CHROMIUM_REV" \
        --notes "ccache 增量接力缓存(自动维护,请勿手工修改)。协议见 docs/03-内核构建流水线.md §3。"
    else
      gh release create "$RELEASE" --prerelease \
        --title "ccache relay lane $LANE for $CHROMIUM_REV" \
        --notes "并行分片 $LANE 的 ccache 车道(自动维护,请勿手工修改)。"
    fi
  fi
  gh release upload "$RELEASE" "$OUT"/* --clobber
  echo "lane $LANE: uploaded $(find "$OUT" -maxdepth 1 -type f | wc -l) asset(s) to $RELEASE (gen=$GEN, added=$ADDED)"
  exit 0
done

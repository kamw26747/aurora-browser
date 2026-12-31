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
# 容错与降级(restore 是纯优化,绝不该把整次构建拖死):
#   - 每次 gh 调用都套 `timeout -k`(state/manifest 默认 45s,资产默认 240s),
#     失败有限重试(默认 3 次,带退避);
#   - 整个 restore 有总时间预算 RESTORE_BUDGET_SEC(默认 3000s=50min);单次尝试的超时
#     会被剩余预算夹紧,预算耗尽立即停止后续拉取。预算应覆盖 fetch_chromium 的
#     并行窗口(25~30min):shards=-16 时要拉 17 条车道几十 GB,12min 会提前掐断
#     导致只拉回前几条车道、低命中裸编(2026-12-26 run 51880568642 教训);
#   - 任一步失败(state 拉不到、单资产重试耗尽、extract 失败等)只记录 WARNING,
#     跳过该车道,不中止脚本;脚本始终以 0 退出,由 workflow 读日志降级为
#     「部分/无缓存继续 ninja」。
#
# 环境变量:
#   CCACHE_RELEASE  ccache 主车道 Release 名(必填,如 ccache-<rev>[-x64])
#   CCACHE_DIR      ccache 目录(默认 /home/runner/.ccache)
#   RUNNER_TEMP     临时目录(默认 /tmp)
#   GH_TOKEN        gh 鉴权(或已用 gh auth login 登录)
#   RESTORE_BUDGET_SEC          总时间预算(秒,默认 3000;全量 17 车道 arm64 ~22GB 实测
#                               21~36min,需留出余量避免 judge 降级)
#   RESTORE_STATE_TIMEOUT_SEC   单次 state.json 操作超时(秒,默认 45)
#   RESTORE_ASSET_TIMEOUT_SEC   单次资产下载超时(秒,默认 240)
#   RESTORE_MANIFEST_TIMEOUT_SEC 单次 manifest 下载超时(秒,默认 45)
#   RESTORE_MAX_ATTEMPTS        单次操作最大尝试次数(默认 3)
#
# 之所以抽成脚本:workflow 里要让它与 fetch_chromium.sh 并行跑(两步无依赖,
# 串行时 restore ~12min + fetch ~15min 叠加在关键路径上)。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELAY="$REPO_ROOT/tools/ccache_relay.py"

: "${CCACHE_RELEASE:?CCACHE_RELEASE 未设置}"
CCACHE_DIR="${CCACHE_DIR:-/home/runner/.ccache}"
RUNNER_TEMP="${RUNNER_TEMP:-/tmp}"

is_uint() { case "${1:-}" in ''|*[!0-9]*) return 1 ;; *) return 0 ;; esac; }
RESTORE_BUDGET_SEC="${RESTORE_BUDGET_SEC:-3000}"
RESTORE_STATE_TIMEOUT_SEC="${RESTORE_STATE_TIMEOUT_SEC:-45}"
RESTORE_ASSET_TIMEOUT_SEC="${RESTORE_ASSET_TIMEOUT_SEC:-240}"
RESTORE_MANIFEST_TIMEOUT_SEC="${RESTORE_MANIFEST_TIMEOUT_SEC:-45}"
RESTORE_MAX_ATTEMPTS="${RESTORE_MAX_ATTEMPTS:-3}"
is_uint "$RESTORE_BUDGET_SEC" || RESTORE_BUDGET_SEC=3000
is_uint "$RESTORE_STATE_TIMEOUT_SEC" || RESTORE_STATE_TIMEOUT_SEC=45
is_uint "$RESTORE_ASSET_TIMEOUT_SEC" || RESTORE_ASSET_TIMEOUT_SEC=240
is_uint "$RESTORE_MANIFEST_TIMEOUT_SEC" || RESTORE_MANIFEST_TIMEOUT_SEC=45
is_uint "$RESTORE_MAX_ATTEMPTS" || RESTORE_MAX_ATTEMPTS=3
[ "$RESTORE_MAX_ATTEMPTS" -ge 1 ] || RESTORE_MAX_ATTEMPTS=1

export GH_PROMPT_DISABLED=1
RESTORE_START="$(date +%s)"

mkdir -p "$CCACHE_DIR" "$RUNNER_TEMP/manifests"

TOTAL_ASSETS=0
TOTAL_BYTES=0
FULL_LANES=0
INCR_LANES=0
SKIPPED_LANES=0
DEGRADED_LANES=0
DEGRADED_DETAIL=()

budget_remaining() {
  local elapsed=$(( $(date +%s) - RESTORE_START ))
  echo $(( RESTORE_BUDGET_SEC - elapsed ))
}

# gh_retry <timeout_sec> <attempts> <gh args...>
#   每次尝试套 `timeout -k 10`,超时取 min(timeout_sec, 剩余预算);
#   返回 0 = 成功;1 = 尝试耗尽/预算耗尽/"not found" 类确定性失败。
#   gh 的输出送往 $RUNNER_TEMP/restore-gh.out(便于诊断),stderr 同步一份。
gh_retry() {
  local t="$1" max="$2"; shift 2
  local i=1 rem eff rc out
  out="$RUNNER_TEMP/restore-gh.out"
  : > "$out"
  while :; do
    rem="$(budget_remaining)"
    if [ "$rem" -le 0 ]; then
      : > "$out"
      echo "WARNING: restore budget ${RESTORE_BUDGET_SEC}s exhausted before: gh $*" >&2
      return 1
    fi
    eff="$t"
    [ "$rem" -lt "$eff" ] && eff="$rem"
    [ "$eff" -lt 1 ] && eff=1
    rc=0
    timeout -k 10 "$eff" gh "$@" >"$out" 2>&1 || rc=$?
    if [ "$rc" -eq 0 ]; then
      return 0
    fi
    # 确定性失败(Release/资产不存在)不浪费重试
    if grep -qiE 'release not found|HTTP 404|not found' "$out" 2>/dev/null; then
      return 1
    fi
    echo "WARNING: gh $1 $2 attempt $i/$max failed rc=$rc (timeout=${eff}s)" >&2
    if [ "$i" -ge "$max" ]; then
      return 1
    fi
    i=$((i + 1))
    rem="$(budget_remaining)"
    [ "$rem" -le 0 ] && return 1
    sleep $(( i * 2 ))
  done
}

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

# download_state <release> <dl>
#   0 = 已拿到 state.json;1 = Release/state.json 不存在;2 = 网络/超时失败
download_state() {
  local release="$1" dl="$2" rc
  if ! gh_retry "$RESTORE_STATE_TIMEOUT_SEC" "$RESTORE_MAX_ATTEMPTS" release view "$release"; then
    if grep -qiE 'release not found|not found|404' "$RUNNER_TEMP/restore-gh.out" 2>/dev/null; then
      return 1
    fi
    return 2
  fi
  rm -f "$dl/state.json"
  if ! gh_retry "$RESTORE_STATE_TIMEOUT_SEC" "$RESTORE_MAX_ATTEMPTS" release download "$release" --pattern 'state.json' --dir "$dl" --clobber; then
    if grep -qiE 'no asset matching|not found|404' "$RUNNER_TEMP/restore-gh.out" 2>/dev/null; then
      return 1
    fi
    return 2
  fi
  [ -f "$dl/state.json" ] || return 1
  return 0
}

degrade_lane() {
  local tag="$1" reason="$2"
  DEGRADED_LANES=$((DEGRADED_LANES + 1))
  DEGRADED_DETAIL+=("$tag: $reason")
  echo "WARNING: lane $tag degraded ($reason); skipping rest of this lane, continue with partial/empty cache"
}

# restore_lane <release> <tag> [min_gen]
#   min_gen 为空 = 整条还原;非空 = 只还原 gen > min_gen 的归档(增量)
#   永不因网络/单个资产失败中止脚本;整体降级信息记入 DEGRADED_*。
restore_lane() {
  local release="$1" tag="$2" min_gen="${3:-}"
  local dl="$RUNNER_TEMP/dl-$tag"
  local -a ASSETS=()
  local -a PLAN_ARGS=(--state "$dl/state.json")
  rm -rf "$dl"
  mkdir -p "$dl"
  local ds_rc=0
  download_state "$release" "$dl" || ds_rc=$?
  if [ "$ds_rc" -eq 1 ]; then
    echo "lane $tag: release $release 不存在或无 state.json(空)"
    return 0
  elif [ "$ds_rc" -ne 0 ]; then
    degrade_lane "$tag" "state download failed (network/timeout/budget)"
    return 0
  fi
  local gen
  gen="$(state_gen "$dl/state.json")"
  if [ -n "$min_gen" ]; then
    PLAN_ARGS+=(--min-gen "$min_gen")
  fi
  local plan_json="" bytes=""
  if ! plan_json="$(python3 "$RELAY" plan "${PLAN_ARGS[@]}" 2>"$RUNNER_TEMP/restore-plan.err")"; then
    echo "WARNING: relay plan failed for lane $tag: $(tail -3 "$RUNNER_TEMP/restore-plan.err" | tr '\n' ' ')" >&2
    degrade_lane "$tag" "plan failed"
    return 0
  fi
  mapfile -t ASSETS < <(python3 -c 'import json,sys; [print(a) for a in json.load(sys.stdin).get("assets", [])]' <<<"$plan_json")
  bytes="$(python3 -c 'import json,sys; print(int(json.load(sys.stdin).get("bytes", 0)))' <<<"$plan_json")"
  local mname=""
  mname="manifest-$(printf '%04d' "$gen").json"
  if [ "${#ASSETS[@]}" -eq 0 ]; then
    if [ -n "$min_gen" ]; then
      echo "lane $tag: gen=$gen 自 gen>$min_gen 起无新增资产"
    else
      echo "lane $tag: gen=$gen 无资产"
    fi
  else
    echo "lane $tag: restoring ${#ASSETS[@]} asset(s), gen=$gen, bytes=$bytes${min_gen:+, min_gen=$min_gen}"
    local ok=1 a
    for a in "${ASSETS[@]}"; do
      if [ "$(budget_remaining)" -le 0 ]; then
        echo "WARNING: restore budget ${RESTORE_BUDGET_SEC}s exhausted mid-lane $tag at asset $a" >&2
        ok=0
        break
      fi
      local a_rc=0
      gh_retry "$RESTORE_ASSET_TIMEOUT_SEC" "$RESTORE_MAX_ATTEMPTS" release download "$release" --pattern "$a" --dir "$dl" --clobber || a_rc=$?
      if [ "$a_rc" -ne 0 ] || [ ! -f "$dl/$a" ]; then
        ok=0
        echo "WARNING: asset $a of lane $tag failed after retries/budget; skip lane extract" >&2
        break
      fi
    done
    if [ "$ok" -ne 1 ]; then
      degrade_lane "$tag" "asset download failed (timeout/retry exhausted/budget)"
      return 0
    fi
    local -a EXTRACT_ARGS=(--src-dir "$dl" --state "$dl/state.json" --dest "$CCACHE_DIR" --verify)
    if [ -n "$min_gen" ]; then
      EXTRACT_ARGS+=(--min-gen "$min_gen")
    fi
    if ! python3 "$RELAY" extract "${EXTRACT_ARGS[@]}" >/dev/null 2>"$RUNNER_TEMP/restore-extract.err"; then
      echo "WARNING: relay extract failed for lane $tag: $(tail -3 "$RUNNER_TEMP/restore-extract.err" | tr '\n' ' ')" >&2
      degrade_lane "$tag" "extract failed"
      return 0
    fi
    TOTAL_ASSETS=$((TOTAL_ASSETS + ${#ASSETS[@]}))
    TOTAL_BYTES=$((TOTAL_BYTES + bytes))
  fi
  local m_rc=0
  if [ "$gen" -gt 0 ]; then
    gh_retry "$RESTORE_MANIFEST_TIMEOUT_SEC" 2 release download "$release" --pattern "$mname" \
      --dir "$RUNNER_TEMP/manifests" --clobber || m_rc=$?
  fi
  if [ "$m_rc" -eq 0 ] && [ "$gen" -gt 0 ] && [ -f "$RUNNER_TEMP/manifests/$mname" ]; then
    mv "$RUNNER_TEMP/manifests/$mname" "$RUNNER_TEMP/manifests/$tag.json"
    echo "lane $tag: manifest -> manifests/$tag.json"
  elif [ "$gen" -gt 0 ]; then
    echo "WARNING: lane $tag: manifest $mname unavailable (timeout/retry/budget); pack 将少一份去重参考" >&2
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
  if [ "$(budget_remaining)" -le 0 ]; then
    echo "WARNING: restore budget ${RESTORE_BUDGET_SEC}s exhausted; skip remaining lane $tag"
    degrade_lane "$tag" "budget exhausted"
    continue
  fi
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
  ds_rc=0
  download_state "$release" "$probe" || ds_rc=$?
  if [ "$ds_rc" -eq 1 ]; then
    echo "lane $tag: release $release 不存在或无 state.json(空),跳过"
    SKIPPED_LANES=$((SKIPPED_LANES + 1))
    continue
  elif [ "$ds_rc" -ne 0 ]; then
    degrade_lane "$tag" "state probe failed (network/timeout/budget)"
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

ELAPSED=$(( $(date +%s) - RESTORE_START ))
STATUS="ok"
if [ "$DEGRADED_LANES" -gt 0 ]; then
  STATUS="degraded"
  echo "WARNING: restore degraded: $DEGRADED_LANES lane(s) missing/failed; continuing with partial/empty ccache"
  local_detail=""
  for local_detail in "${DEGRADED_DETAIL[@]}"; do
    echo "WARNING:   missing lane $local_detail"
  done
fi
echo "restore summary: full_lanes=$FULL_LANES incremental_lanes=$INCR_LANES skipped_lanes=$SKIPPED_LANES assets=$TOTAL_ASSETS bytes=$TOTAL_BYTES degraded_lanes=$DEGRADED_LANES elapsed_s=$ELAPSED budget_s=$RESTORE_BUDGET_SEC status=$STATUS"
exit 0

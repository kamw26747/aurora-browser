#!/usr/bin/env bash
# restore_ccache_lanes.sh — 把 Release 上的 ccache 车道还原到 $CCACHE_DIR
#
# 用法: scripts/restore_ccache_lanes.sh main [s1 s2 ...]
#   tag 名与 Release 的对应:main -> $CCACHE_RELEASE; s<N> -> $CCACHE_RELEASE-s<N>
#   每条车道先只拉 state.json,按 plan 拉分片资产,extract --verify 后把 manifest
#   放到 $RUNNER_TEMP/manifests/<tag>.json(供后续 pack 做去重合并)。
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

: "${CCACHE_RELEASE:?CCACHE_RELEASE 未设置}"
CCACHE_DIR="${CCACHE_DIR:-/home/runner/.ccache}"
RUNNER_TEMP="${RUNNER_TEMP:-/tmp}"

mkdir -p "$CCACHE_DIR" "$RUNNER_TEMP/manifests"

restore_lane() {
  local release="$1" tag="$2"
  local dl="$RUNNER_TEMP/dl-$tag"
  local -a ASSETS=()
  mkdir -p "$dl"
  if ! gh release view "$release" >/dev/null 2>&1; then
    echo "lane $tag: release $release 不存在(空)"
    return 0
  fi
  if ! gh release download "$release" --pattern 'state.json' --dir "$dl" --clobber 2>/dev/null; then
    echo "lane $tag: release $release 无 state.json(空)"
    return 0
  fi
  [ -f "$dl/state.json" ] || return 0
  mapfile -t ASSETS < <(python3 tools/ccache_relay.py plan --state "$dl/state.json" \
    | python3 -c 'import json,sys; [print(a) for a in json.load(sys.stdin).get("assets", [])]')
  local gen
  gen=$(python3 -c 'import json,sys; print(int(json.load(open(sys.argv[1])).get("gen", 0)))' "$dl/state.json")
  if [ "${#ASSETS[@]}" -eq 0 ]; then
    echo "lane $tag: gen=$gen 无资产"
  else
    echo "lane $tag: restoring ${#ASSETS[@]} asset(s), gen=$gen"
    for a in "${ASSETS[@]}"; do
      gh release download "$release" --pattern "$a" --dir "$dl" --clobber
    done
    python3 tools/ccache_relay.py extract --src-dir "$dl" --state "$dl/state.json" \
      --dest "$CCACHE_DIR" --verify
  fi
  local mname
  mname="manifest-$(printf '%04d' "$gen").json"
  if [ "$gen" -gt 0 ] && gh release download "$release" --pattern "$mname" \
      --dir "$RUNNER_TEMP/manifests" --clobber 2>/dev/null; then
    mv "$RUNNER_TEMP/manifests/$mname" "$RUNNER_TEMP/manifests/$tag.json"
    echo "lane $tag: manifest -> manifests/$tag.json"
  fi
  return 0
}

for tag in "$@"; do
  case "$tag" in
    main) release="$CCACHE_RELEASE" ;;
    s*) release="${CCACHE_RELEASE}-${tag}" ;;
    *) echo "restore: 未知车道 tag: $tag(只接受 main / s<N>)" >&2; exit 2 ;;
  esac
  restore_lane "$release" "$tag"
done

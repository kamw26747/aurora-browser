#!/usr/bin/env bash
# fetch_chromium.sh — 拉取并同步 Chromium 源码(Android 目标)
#
# 用法: scripts/fetch_chromium.sh
# 环境变量:
#   CHROMIUM_REV               main 或具体 tag/版本(如 158.0.7000.0);默认 main
#   CHROMIUM_WORK_DIR          checkout 根目录(默认 $GITHUB_WORKSPACE/chromium)
#   SKIP_BUILD_DEPS=1          跳过 install-build-deps.sh(自托管已装好依赖时)
#   DEPOT_TOOLS_DIR            depot_tools 目录(默认 $CHROMIUM_WORK_DIR/depot_tools)
#   FETCH_ATTEMPTS             git clone/fetch 与 gclient sync 的最大尝试次数(默认 3)
#   FETCH_RETRY_DELAY_SEC      重试退避基数秒(第 n 次失败后等 n×该值,默认 15)
#   FETCH_CLONE_TIMEOUT_SEC    单次克隆 depot_tools 超时(默认 600)
#   FETCH_FETCH_TIMEOUT_SEC    单次 `fetch android` / 恢复 sync 超时(默认 1800)
#   FETCH_DEPS_TIMEOUT_SEC     单次 install-build-deps.sh 超时(默认 900)
#   FETCH_SYNC_TIMEOUT_SEC     单次 `gclient sync` 超时(默认 1800)
#   FETCH_SYNC_JOBS            gclient sync 并发 job 数(默认 4,降低多机同时拉取时的带宽争抢)
#   GIT_STALL_LOW_SPEED_BPS    git 低速判定阈值 bytes/s(默认 1024)
#   GIT_STALL_TIME_SEC         git 持续低于阈值多少秒即判定卡死并中止(默认 120)
#
# 容错:任何一步网络卡死都会被 timeout 掐断并有限重试,不会像 2026-12-30 run 52758668661
# 的 shard 16 那样在 clone/sync 上静默挂 70 分钟;git 同时写入全局 lowSpeed 设置,
# 让 gclient 内部起的 git fetch 子进程也能快速失败重试。
set -euo pipefail

CHROMIUM_REV="${CHROMIUM_REV:-main}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
DEPOT_TOOLS_DIR="${DEPOT_TOOLS_DIR:-$CHROMIUM_WORK_DIR/depot_tools}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

FETCH_ATTEMPTS="${FETCH_ATTEMPTS:-3}"
FETCH_RETRY_DELAY_SEC="${FETCH_RETRY_DELAY_SEC:-15}"
FETCH_CLONE_TIMEOUT_SEC="${FETCH_CLONE_TIMEOUT_SEC:-600}"
FETCH_FETCH_TIMEOUT_SEC="${FETCH_FETCH_TIMEOUT_SEC:-1800}"
FETCH_DEPS_TIMEOUT_SEC="${FETCH_DEPS_TIMEOUT_SEC:-900}"
FETCH_SYNC_TIMEOUT_SEC="${FETCH_SYNC_TIMEOUT_SEC:-1800}"
FETCH_SYNC_JOBS="${FETCH_SYNC_JOBS:-4}"
GIT_STALL_LOW_SPEED_BPS="${GIT_STALL_LOW_SPEED_BPS:-1024}"
GIT_STALL_TIME_SEC="${GIT_STALL_TIME_SEC:-120}"
is_uint() { case "${1:-}" in ''|*[!0-9]*) return 1 ;; *) return 0 ;; esac; }
is_uint "$FETCH_ATTEMPTS" && [ "$FETCH_ATTEMPTS" -ge 1 ] || FETCH_ATTEMPTS=3
is_uint "$FETCH_RETRY_DELAY_SEC" || FETCH_RETRY_DELAY_SEC=15
is_uint "$FETCH_CLONE_TIMEOUT_SEC" && [ "$FETCH_CLONE_TIMEOUT_SEC" -ge 30 ] || FETCH_CLONE_TIMEOUT_SEC=600
is_uint "$FETCH_FETCH_TIMEOUT_SEC" && [ "$FETCH_FETCH_TIMEOUT_SEC" -ge 60 ] || FETCH_FETCH_TIMEOUT_SEC=1800
is_uint "$FETCH_DEPS_TIMEOUT_SEC" && [ "$FETCH_DEPS_TIMEOUT_SEC" -ge 60 ] || FETCH_DEPS_TIMEOUT_SEC=900
is_uint "$FETCH_SYNC_TIMEOUT_SEC" && [ "$FETCH_SYNC_TIMEOUT_SEC" -ge 60 ] || FETCH_SYNC_TIMEOUT_SEC=1800
is_uint "$FETCH_SYNC_JOBS" && [ "$FETCH_SYNC_JOBS" -ge 1 ] || FETCH_SYNC_JOBS=4

say() { echo "[fetch] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

# 跑一次带超时的命令;返回其退出码(124/137 表示超时被杀)
run_with_timeout() {
  local secs="$1"; shift
  timeout --signal=TERM --kill-after=30 "$secs" "$@"
}

# retry_step <label> <timeout_sec> <cmd...>
#   失败/超时按 FETCH_RETRY_DELAY_SEC×尝试次数 退避重试,最多 FETCH_ATTEMPTS 次。
retry_step() {
  local label="$1" t="$2"; shift 2
  local attempt=1 rc
  while :; do
    say "$label (attempt $attempt/$FETCH_ATTEMPTS, timeout=${t}s, $(date -u +%FT%TZ))"
    rc=0
    run_with_timeout "$t" "$@" || rc=$?
    if [ "$rc" -eq 0 ]; then
      return 0
    fi
    say "warn: $label failed rc=$rc (attempt $attempt/$FETCH_ATTEMPTS)"
    if [ "$attempt" -ge "$FETCH_ATTEMPTS" ]; then
      return "$rc"
    fi
    sleep $(( FETCH_RETRY_DELAY_SEC * attempt ))
    attempt=$((attempt + 1))
  done
}

mkdir -p "$CHROMIUM_WORK_DIR"

# 0. 让所有 git 网络操作(含 gclient 内部子进程)在传输停滞时快速失败,交给外层重试。
#    以前的 502/卡死会无限挂着;lowSpeed 阈值触发后 git 退出非零,重试即可恢复。
git config --global http.lowSpeedLimit "$GIT_STALL_LOW_SPEED_BPS"
git config --global http.lowSpeedTime "$GIT_STALL_TIME_SEC"

# 1. depot_tools(固定为浅克隆,避免每次 stage 拉全量历史)
if [ ! -d "$DEPOT_TOOLS_DIR/.git" ]; then
  say "cloning depot_tools"
  attempt=1
  while :; do
    # 清掉上次超时/中断留下的半成品,避免 git 在残缺 .git 上报错
    rm -rf "$DEPOT_TOOLS_DIR"
    rc=0
    run_with_timeout "$FETCH_CLONE_TIMEOUT_SEC" \
      git clone --depth 1 https://chromium.googlesource.com/chromium/tools/depot_tools.git "$DEPOT_TOOLS_DIR" || rc=$?
    [ "$rc" -eq 0 ] && break
    say "warn: depot_tools clone failed rc=$rc (attempt $attempt/$FETCH_ATTEMPTS)"
    if [ "$attempt" -ge "$FETCH_ATTEMPTS" ]; then
      say "ERROR: depot_tools clone failed after retries"
      exit 1
    fi
    sleep $(( FETCH_RETRY_DELAY_SEC * attempt ))
    attempt=$((attempt + 1))
  done
fi
# 全新克隆必须显式初始化:fetch/gn/autoninja 都经 python-bin/python3 调用,
# 而它依赖 ensure_bootstrap 下载的 hermetic CPython;下面又把 DEPOT_TOOLS_UPDATE 关掉了,
# 不初始化会直接报 "need to initialize depot_tools"。
if [ ! -f "$DEPOT_TOOLS_DIR/python3_bin_reldir.txt" ]; then
  say "bootstrapping depot_tools (ensure_bootstrap: hermetic python3 + cipd tools)"
  ( cd "$DEPOT_TOOLS_DIR" && ./ensure_bootstrap ) \
    || { say "ERROR: ensure_bootstrap failed"; exit 1; }
fi
export PATH="$DEPOT_TOOLS_DIR:$PATH"
# CI 环境关闭 depot_tools 自动更新,避免 stage 之间工具漂移导致 ccache 失效
export DEPOT_TOOLS_UPDATE=0
export DEPOT_TOOLS_WIN_TOOLCHAIN=0

cd "$CHROMIUM_WORK_DIR"

# 2. 首次 fetch(android 目标;--no-history 省掉大量 .git 历史,省 8~12GB 盘)
#    超时/失败后重试:若 .gclient 已生成,后续尝试直接用 gclient sync 续拉,
#    不再重复跑 fetch(它只负责首次配置解法 + sync)。
if [ ! -d "$CHROMIUM_WORK_DIR/src/.git" ]; then
  say "fetch android (nohooks, no-history) — 预计 15~30 分钟"
  attempt=1
  while :; do
    rc=0
    if [ ! -f "$CHROMIUM_WORK_DIR/.gclient" ]; then
      run_with_timeout "$FETCH_FETCH_TIMEOUT_SEC" \
        fetch --nohooks --no-history android || rc=$?
    else
      run_with_timeout "$FETCH_FETCH_TIMEOUT_SEC" \
        gclient sync --nohooks --no-history --shallow --force --reset -j "$FETCH_SYNC_JOBS" || rc=$?
    fi
    [ "$rc" -eq 0 ] && break
    say "warn: fetch android failed rc=$rc (attempt $attempt/$FETCH_ATTEMPTS, $(date -u +%FT%TZ))"
    if [ "$attempt" -ge "$FETCH_ATTEMPTS" ]; then
      say "ERROR: fetch android failed after $FETCH_ATTEMPTS attempts"
      exit "$rc"
    fi
    sleep $(( FETCH_RETRY_DELAY_SEC * attempt ))
    attempt=$((attempt + 1))
  done
fi

cd "$CHROMIUM_WORK_DIR/src"

# 3. 系统构建依赖(apt)。失败不直接吞掉,但允许自托管通过 SKIP_BUILD_DEPS 跳过
if [ "${SKIP_BUILD_DEPS:-0}" != "1" ]; then
  if [ ! -f "$CHROMIUM_WORK_DIR/.build_deps_installed" ] && [ ! -f /tmp/.build_deps_installed ]; then
    say "installing build deps (install-build-deps.sh)"
    if retry_step "install-build-deps.sh" "$FETCH_DEPS_TIMEOUT_SEC" \
        sudo build/install-build-deps.sh --no-prompt --no-chromeos-fonts; then
      touch "$CHROMIUM_WORK_DIR/.build_deps_installed" 2>/dev/null || touch /tmp/.build_deps_installed
    else
      say "warn: install-build-deps.sh failed/timed out after retries; continuing (inspect log if build fails)"
    fi
  else
    say "build deps already installed in this job"
  fi
else
  say "SKIP_BUILD_DEPS=1, skipping install-build-deps.sh"
fi

# 4. 同步依赖 + 钩子(下载 clang / rust / android sdk+ndk / node 等)
#    指定版本时用 --revision 固定 src;否则跟随 main tip。
#    注意:stage 之间必须钉死同一 commit,否则上游 main 移动会让 ccache 命中率骤降
#    (首轮 Phase 0 用 main 探路,拿到 HEAD 后应改传 40 位 SHA)。
GCLIENT_SYNC_ARGS=(--no-history --shallow --force --reset -j "$FETCH_SYNC_JOBS")
if [ "$CHROMIUM_REV" = "main" ]; then
  say "gclient sync (main tip)"
  retry_step "gclient sync (main tip)" "$FETCH_SYNC_TIMEOUT_SEC" \
    gclient sync "${GCLIENT_SYNC_ARGS[@]}"
elif printf '%s' "$CHROMIUM_REV" | grep -Eq '^[0-9a-f]{40}$'; then
  say "gclient sync --revision src@${CHROMIUM_REV} (pinned commit)"
  # 浅克隆里默认没有该 commit,先单独取一次(带超时+重试);全部失败也不中止,
  # gclient 会再尝试解析。
  if ! retry_step "git fetch pinned commit ${CHROMIUM_REV}" 300 \
      git fetch --depth 1 origin "$CHROMIUM_REV"; then
    say "warn: direct fetch of pinned commit failed after retries; relying on gclient"
  fi
  retry_step "gclient sync --revision src@${CHROMIUM_REV}" "$FETCH_SYNC_TIMEOUT_SEC" \
    gclient sync "${GCLIENT_SYNC_ARGS[@]}" --revision "src@${CHROMIUM_REV}"
else
  say "gclient sync --revision src@${CHROMIUM_REV}"
  retry_step "gclient sync --revision src@${CHROMIUM_REV}" "$FETCH_SYNC_TIMEOUT_SEC" \
    gclient sync "${GCLIENT_SYNC_ARGS[@]}" --revision "src@${CHROMIUM_REV}"
fi

# 5. 记录版本与体量(写入 step summary,供 Phase 0 磁盘账本核对)
REV="$(git rev-parse HEAD)"
say "chromium HEAD=$REV"
summary ""
summary "### Chromium checkout"
summary "- requested: \`${CHROMIUM_REV}\`"
summary "- HEAD: \`${REV}\`"
summary "- src size: $(du -sh "$CHROMIUM_WORK_DIR/src" 2>/dev/null | awk '{print $1}')"
summary "- work dir size: $(du -sh "$CHROMIUM_WORK_DIR" 2>/dev/null | awk '{print $1}')"
summary "- disk free: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"
summary "- fetch policy: attempts=${FETCH_ATTEMPTS} sync_timeout=${FETCH_SYNC_TIMEOUT_SEC}s sync_jobs=${FETCH_SYNC_JOBS} low_speed=${GIT_STALL_LOW_SPEED_BPS}B/s×${GIT_STALL_TIME_SEC}s"

echo "$REV" > "$CHROMIUM_WORK_DIR/.chromium_head"

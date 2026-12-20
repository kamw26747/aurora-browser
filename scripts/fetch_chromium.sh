#!/usr/bin/env bash
# fetch_chromium.sh — 拉取并同步 Chromium 源码(Android 目标)
#
# 用法: scripts/fetch_chromium.sh
# 环境变量:
#   CHROMIUM_REV         main 或具体 tag/版本(如 158.0.7000.0);默认 main
#   CHROMIUM_WORK_DIR    checkout 根目录(默认 $GITHUB_WORKSPACE/chromium)
#   SKIP_BUILD_DEPS=1    跳过 install-build-deps.sh(自托管已装好依赖时)
#   DEPOT_TOOLS_DIR      depot_tools 目录(默认 $CHROMIUM_WORK_DIR/depot_tools)
set -euo pipefail

CHROMIUM_REV="${CHROMIUM_REV:-main}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
DEPOT_TOOLS_DIR="${DEPOT_TOOLS_DIR:-$CHROMIUM_WORK_DIR/depot_tools}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[fetch] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

mkdir -p "$CHROMIUM_WORK_DIR"

# 1. depot_tools(固定为浅克隆,避免每次 stage 拉全量历史)
if [ ! -d "$DEPOT_TOOLS_DIR/.git" ]; then
  say "cloning depot_tools"
  git clone --depth 1 https://chromium.googlesource.com/chromium/tools/depot_tools.git "$DEPOT_TOOLS_DIR"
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
if [ ! -d "$CHROMIUM_WORK_DIR/src/.git" ]; then
  say "fetch android (nohooks, no-history) — 预计 15~30 分钟"
  fetch --nohooks --no-history android
fi

cd "$CHROMIUM_WORK_DIR/src"

# 3. 系统构建依赖(apt)。失败不直接吞掉,但允许自托管通过 SKIP_BUILD_DEPS 跳过
if [ "${SKIP_BUILD_DEPS:-0}" != "1" ]; then
  if [ ! -f "$CHROMIUM_WORK_DIR/.build_deps_installed" ] && [ ! -f /tmp/.build_deps_installed ]; then
    say "installing build deps (install-build-deps.sh)"
    sudo build/install-build-deps.sh --no-prompt --no-chromeos-fonts \
      || say "warn: install-build-deps.sh returned non-zero; continuing (inspect log if build fails)"
    touch "$CHROMIUM_WORK_DIR/.build_deps_installed" 2>/dev/null || touch /tmp/.build_deps_installed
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
if [ "$CHROMIUM_REV" = "main" ]; then
  say "gclient sync (main tip)"
  gclient sync --no-history --shallow --force --reset
elif printf '%s' "$CHROMIUM_REV" | grep -Eq '^[0-9a-f]{40}$'; then
  say "gclient sync --revision src@${CHROMIUM_REV} (pinned commit)"
  # 浅克隆里默认没有该 commit,先单独取一次;失败不中止,gclient 会再尝试解析
  git fetch --depth 1 origin "$CHROMIUM_REV" \
    || say "warn: direct fetch of pinned commit failed; relying on gclient"
  gclient sync --no-history --shallow --force --reset --revision "src@${CHROMIUM_REV}"
else
  say "gclient sync --revision src@${CHROMIUM_REV}"
  gclient sync --no-history --shallow --force --reset --revision "src@${CHROMIUM_REV}"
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

echo "$REV" > "$CHROMIUM_WORK_DIR/.chromium_head"

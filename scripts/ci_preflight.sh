#!/usr/bin/env bash
# ci_preflight.sh — runner 资源预检、磁盘回收、ccache 配置
#
# 用法:
#   scripts/ci_preflight.sh            # 只检测并打印预算(默认,不改动系统)
#   scripts/ci_preflight.sh --apply    # 实际删除预装工具、关闭 swap
# 环境变量:
#   MIN_FREE_GB=62        回收后仍低于此值则失败(避免跑到一半爆盘)
#   CCACHE_DIR=~/.ccache  写入 ccache.conf 的位置
#   CCACHE_BASE_DIR       参与 ccache 哈希的基准目录(默认 /home/runner/work)
set -euo pipefail

APPLY=0
for arg in "$@"; do
  case "$arg" in
    --apply) APPLY=1 ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

MIN_FREE_GB="${MIN_FREE_GB:-62}"
CCACHE_DIR="${CCACHE_DIR:-$HOME/.ccache}"
CCACHE_BASE_DIR="${CCACHE_BASE_DIR:-/home/runner/work}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[preflight] $*"; }
if command -v sudo >/dev/null 2>&1; then SUDO="sudo"; else SUDO=""; fi
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

free_gb() { df -BG --output=avail "$1" 2>/dev/null | tail -1 | tr -dc '0-9'; }

say "host=$(hostname) kernel=$(uname -r) cpus=$(nproc)"
say "mem: $(free -g | awk '/^Mem:/{print $2"GB total, "$7"GB available"}')"
say "disk /: $(df -h / | tail -1)"
if mountpoint -q /mnt 2>/dev/null; then
  say "disk /mnt: $(df -h /mnt | tail -1)"
fi

summary "## Preflight"
summary ""
summary "| item | value |"
summary "|---|---|"
summary "| vCPU | $(nproc) |"
summary "| Mem available | $(free -g | awk '/^Mem:/{print $7" GB"}') |"
summary "| Disk free (/), before | $(free_gb /) GB |"

# --------------------------------------------------------------------------- #
# 1. 回收预装工具(只删与本构建无关的目录;Chromium 使用自带的 android_sdk/ndk)
# --------------------------------------------------------------------------- #
CLEAN_PATHS=(
  /usr/local/lib/android          # 预装 Android SDK/NDK,约 10GB
  /usr/share/dotnet               # .NET,约 2GB
  /opt/ghc                        # Haskell
  /usr/local/.ghcup
  /opt/google/chrome              # 预装浏览器
  /usr/bin/google-chrome
  /usr/bin/google-chrome-stable
  /usr/bin/chromium-browser
  /usr/bin/firefox
  /opt/microsoft/msedge
  /usr/local/share/powershell
  /opt/microsoft/powershell
)
CLEAN_SWAP=(/mnt/swapfile /swapfile /mnt/swap.img)

reclaim_estimate=0
for p in "${CLEAN_PATHS[@]}"; do
  if [ -e "$p" ]; then
    size_kb=$($SUDO du -sk "$p" 2>/dev/null | awk '{print $1}' || echo 0)
    size_mb=$(( size_kb / 1024 ))
    reclaim_estimate=$(( reclaim_estimate + size_mb ))
    if [ "$APPLY" = "1" ]; then
      say "removing $p (${size_mb}MB)"
      $SUDO rm -rf --one-file-system "$p" || say "warn: failed to remove $p"
    else
      say "[dry-run] would remove $p (${size_mb}MB)"
    fi
  fi
done

if command -v docker >/dev/null 2>&1; then
  if [ "$APPLY" = "1" ]; then
    say "docker system prune"
    $SUDO docker system prune -af --volumes >/dev/null 2>&1 || true
  else
    say "[dry-run] would run: docker system prune -af --volumes"
  fi
fi

if [ "$APPLY" = "1" ]; then
  for s in "${CLEAN_SWAP[@]}"; do
    if [ -e "$s" ]; then
      say "disabling swap $s"
      $SUDO swapoff "$s" 2>/dev/null || $SUDO swapoff -a 2>/dev/null || true
      $SUDO rm -f "$s" || true
    fi
  done
fi

# --------------------------------------------------------------------------- #
# 2. ccache 配置(写入 $CCACHE_DIR/ccache.conf;GN 侧 cc_wrapper=ccache 生效)
# --------------------------------------------------------------------------- #
mkdir -p "$CCACHE_DIR"
cat > "$CCACHE_DIR/ccache.conf" <<EOF
compression = true
compression_level = 6
max_size = ${CCACHE_MAXSIZE:-14G}
base_dir = ${CCACHE_BASE_DIR}
hash_dir = false
sloppiness = clang_index_store,incbin,time_macros,include_file_ctime,include_file_mtime,locale
compiler_check = content
direct_mode = true
depend_mode = false
EOF
say "wrote $CCACHE_DIR/ccache.conf (base_dir=$CCACHE_BASE_DIR max_size=${CCACHE_MAXSIZE:-14G})"
if command -v ccache >/dev/null 2>&1; then
  ccache --version | head -1
  ccache -s | sed 's/^/  /' || true
else
  say "warn: ccache not found in PATH (install: apt-get install -y ccache)"
fi

# --------------------------------------------------------------------------- #
# 3. 预检判定
# --------------------------------------------------------------------------- #
after_gb=$(free_gb /)
# 若为 dry-run,估算回收后的可用空间
if [ "$APPLY" != "1" ]; then
  after_gb=$(( after_gb + reclaim_estimate / 1024 ))
fi
summary "| Disk free (/), after reclaim | ${after_gb} GB |"
summary "| MIN_FREE_GB threshold | ${MIN_FREE_GB} GB |"
say "disk free after reclaim ≈ ${after_gb}GB (threshold ${MIN_FREE_GB}GB)"

if [ "$after_gb" -lt "$MIN_FREE_GB" ]; then
  cat >&2 <<EOF
[preflight] FAIL: 可用磁盘 ${after_gb}GB < 阈值 ${MIN_FREE_GB}GB。
  Chromium for Android 官方要求 >=100GB;本流水线依赖公开仓库标准 runner 约 87~90GB 的可用空间
  (GitHub 仅承诺 14GB,其余为尽力而为)。请改用自托管 runner:
    runs-on: [self-hosted, linux, x64, aurora]
  或检查是否误在私有仓库运行(私有仓库标准 runner 仅约 14GB 可用)。
EOF
  exit 1
fi
say "preflight OK"

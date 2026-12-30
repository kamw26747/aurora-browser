#!/usr/bin/env bash
# gn_gen.sh — 应用补丁队列并生成 GN 构建目录(带参数生效校验与体量记账)
#
# 用法: scripts/gn_gen.sh
# 环境变量:
#   CHROMIUM_WORK_DIR   Chromium 根目录(默认 $GITHUB_WORKSPACE/chromium)
#   AURORA_REPO_ROOT    本仓库根目录(默认脚本上两级)
#   OUT_DIR             gn 输出目录,相对 src(默认 out/aurora-arm64)
#   AURORA_ARCH         目标架构 arm64(默认)/x64;决定用 kernel/args/aurora_<arch>.gn
#   SKIP_PATCHES=1      跳过补丁(调试用)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AURORA_REPO_ROOT="${AURORA_REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}"
CHROMIUM_WORK_DIR="${CHROMIUM_WORK_DIR:-${GITHUB_WORKSPACE:-$PWD}/chromium}"
SRC_DIR="$CHROMIUM_WORK_DIR/src"
OUT_DIR="${OUT_DIR:-out/aurora-arm64}"
AURORA_ARCH="${AURORA_ARCH:-arm64}"
ARGS_FILE="${AURORA_ARGS_FILE:-$AURORA_REPO_ROOT/kernel/args/aurora_${AURORA_ARCH}.gn}"
PATCH_DIR="$AURORA_REPO_ROOT/kernel/patches"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"

say() { echo "[gn] $*"; }
summary() { echo "$*" >> "$SUMMARY" 2>/dev/null || true; }

export PATH="$CHROMIUM_WORK_DIR/depot_tools:$PATH"
export DEPOT_TOOLS_UPDATE=0

# git am 要用到作者/提交者身份;GitHub runner 的全局 git 配置里没有,
# 这里给默认值(不覆盖调用方已设的值),避免 "Committer identity unknown" 直接 exit 128。
export GIT_AUTHOR_NAME="${GIT_AUTHOR_NAME:-Aurora Browser Authors}"
export GIT_AUTHOR_EMAIL="${GIT_AUTHOR_EMAIL:-aurora@users.noreply.github.com}"
export GIT_COMMITTER_NAME="${GIT_COMMITTER_NAME:-Aurora Browser Authors}"
export GIT_COMMITTER_EMAIL="${GIT_COMMITTER_EMAIL:-aurora@users.noreply.github.com}"

cd "$SRC_DIR"

# 1. 打补丁(补丁队列 = kernel/patches/*.patch,按文件名排序 git am)
if [ "${SKIP_PATCHES:-0}" != "1" ] && [ -d "$PATCH_DIR" ]; then
  shopt -s nullglob
  patches=("$PATCH_DIR"/*.patch)
  shopt -u nullglob
  if [ "${#patches[@]}" -gt 0 ]; then
    say "applying ${#patches[@]} patch(es)"
    # 幂等两道:① 反向能应用 = 改动已在树里(最可靠);② commit 主题命中。
    # 之所以不用 grep 补丁文件里的 "Subject:" 行:中文/长主题会被 format-patch
    # 做 RFC2047 编码或折行,提取结果与 git log 的主题不一致,会误判成"未应用"。
    for p in "${patches[@]}"; do
      if git apply --reverse --check "$p" >/dev/null 2>&1; then
        say "skip already-applied (reverse-check): $(basename "$p")"
        continue
      fi
      subject="$(python3 - "$p" <<'PY'
import email, email.header, sys
with open(sys.argv[1], "rb") as fh:
    raw = email.message_from_binary_file(fh).get("Subject", "")
s = str(email.header.make_header(email.header.decode_header(raw)))
if s.startswith("[PATCH"):
    s = s.split("]", 1)[1].strip()
print(" ".join(s.split()))
PY
)"
      if [ -n "$subject" ] && git log --format=%s -200 | grep -qxF "$subject"; then
        say "skip already-applied (subject): $(basename "$p")"
        continue
      fi
      say "git am $p"
      git am --3way "$p"
    done
  else
    say "no patches in kernel/patches, skip"
  fi
fi

# 1b. 落地 //aurora/fingerprint(0025 的 components/ungoogled 依赖它):
#     源码实体在仓库 kernel/aurora/fingerprint/,这里原样复制进 Chromium 树,
#     不把核心代码再复制一份进补丁(避免两处真值)。缺文件直接失败,免得
#     gn gen 报成莫名其妙的 "no BUILD.gn in //aurora/fingerprint"。
FP_SRC_DIR="$AURORA_REPO_ROOT/kernel/aurora/fingerprint"
FP_DST_DIR="$SRC_DIR/aurora/fingerprint"
if [ -d "$FP_SRC_DIR" ]; then
  say "staging //aurora/fingerprint from kernel/aurora/fingerprint"
  mkdir -p "$FP_DST_DIR"
  for f in BUILD.gn DEPS aurora_fingerprint.h aurora_fingerprint.cc; do
    if [ ! -f "$FP_SRC_DIR/$f" ]; then
      echo "::error::缺少 kernel/aurora/fingerprint/$f(0025 需要)" >&2
      exit 1
    fi
    install -m 0644 "$FP_SRC_DIR/$f" "$FP_DST_DIR/$f"
  done
else
  echo "::error::缺少 kernel/aurora/fingerprint 目录(0025 需要)" >&2
  exit 1
fi

# 1c. 落地内嵌精简管理台 Java(0060 的 chrome_java_sources.gni 引用):
#     源码实体在仓库 console-java/,这里复制进 Chromium 树,不把源码再复制
#     一份进补丁(避免两处真值)。缺文件直接失败,免得 gn gen 报找不到源文件。
CONSOLE_SRC_DIR="$AURORA_REPO_ROOT/console-java"
CONSOLE_DST_DIR="$SRC_DIR/chrome/android/java/src/org/chromium/chrome/browser/aurora"
CONSOLE_JAVA_FILES=(
  AuroraConsistencyValidator.java
  AuroraConsoleActivity.java
  AuroraEnvBridge.java
  AuroraEnvEditor.java
  AuroraEnvPaths.java
  AuroraEnvSeed.java
  AuroraEnvStatus.java
  AuroraEnvSwitches.java
  AuroraFieldSpecs.java
  AuroraMasterSeedVault.java
  AuroraProfileStore.java
)
if [ -d "$CONSOLE_SRC_DIR" ]; then
  say "staging embedded console Java from console-java/"
  mkdir -p "$CONSOLE_DST_DIR"
  for f in "${CONSOLE_JAVA_FILES[@]}"; do
    if [ ! -f "$CONSOLE_SRC_DIR/$f" ]; then
      echo "::error::缺少 console-java/$f(0060 需要)" >&2
      exit 1
    fi
    install -m 0644 "$CONSOLE_SRC_DIR/$f" "$CONSOLE_DST_DIR/$f"
  done
else
  echo "::error::缺少 console-java/ 目录(0060 需要)" >&2
  exit 1
fi

# 1c2. 落地 Polydact 启动图标与自适应图标资源(0107 的 manifest 引用):
#      源码实体在仓库 console-res/(xmtb.zip 中 SVG 的渲染产物 + 自适应背景 XML),
#      按限定清单复制进 Chromium 树,避免把二进制 PNG 再塞进补丁。
CONSOLE_RES_SRC_DIR="$AURORA_REPO_ROOT/console-res"
CONSOLE_RES_DST_DIR="$SRC_DIR/chrome/android/java/res"
CONSOLE_RES_FILES=(
  drawable/polydact_ic_launcher_background.xml
  mipmap-anydpi-v26/polydact_ic_launcher.xml
  mipmap-anydpi-v26/polydact_ic_launcher_round.xml
  mipmap-mdpi/polydact_ic_launcher.png
  mipmap-mdpi/polydact_ic_launcher_round.png
  mipmap-mdpi/polydact_ic_launcher_foreground.png
  mipmap-hdpi/polydact_ic_launcher.png
  mipmap-hdpi/polydact_ic_launcher_round.png
  mipmap-hdpi/polydact_ic_launcher_foreground.png
  mipmap-xhdpi/polydact_ic_launcher.png
  mipmap-xhdpi/polydact_ic_launcher_round.png
  mipmap-xhdpi/polydact_ic_launcher_foreground.png
  mipmap-xxhdpi/polydact_ic_launcher.png
  mipmap-xxhdpi/polydact_ic_launcher_round.png
  mipmap-xxhdpi/polydact_ic_launcher_foreground.png
  mipmap-xxxhdpi/polydact_ic_launcher.png
  mipmap-xxxhdpi/polydact_ic_launcher_round.png
  mipmap-xxxhdpi/polydact_ic_launcher_foreground.png
)
if [ -d "$CONSOLE_RES_SRC_DIR" ]; then
  say "staging Polydact launcher icons from console-res/"
  for f in "${CONSOLE_RES_FILES[@]}"; do
    if [ ! -f "$CONSOLE_RES_SRC_DIR/$f" ]; then
      echo "::error::缺少 console-res/$f(0107 需要)" >&2
      exit 1
    fi
    install -D -m 0644 "$CONSOLE_RES_SRC_DIR/$f" "$CONSOLE_RES_DST_DIR/$f"
  done
else
  echo "::error::缺少 console-res/ 目录(0107 需要)" >&2
  exit 1
fi

# 1d. 落地内核侧环境控制面 Java(0061 的 chrome_java_sources.gni 引用;0073/0074/0086 起含双槽
#     Activity AuroraEnv0Activity/AuroraEnv1Activity 与槽 0、槽 1 各 10+2 个子服务类):
#     源码实体在仓库 kernel/aurora/java/org/chromium/chrome/browser/aurora/,与
#     //aurora/fingerprint 同款:原样复制进 Chromium 树,不把源码再复制进补丁。
#     与管理台源码同包,但类名不重叠(新类统一 AuroraEnv*/AuroraPendingEnv)。
KERNEL_JAVA_SRC_DIR="$AURORA_REPO_ROOT/kernel/aurora/java/org/chromium/chrome/browser/aurora"
KERNEL_JAVA_DST_DIR="$SRC_DIR/chrome/android/java/src/org/chromium/chrome/browser/aurora"
KERNEL_JAVA_FILES=(
  AuroraEnv0Activity.java
  AuroraEnv1Activity.java
  AuroraEnv0PrivilegedProcessService0.java
  AuroraEnv0PrivilegedProcessService1.java
  AuroraEnv0PrivilegedProcessService2.java
  AuroraEnv0PrivilegedProcessService3.java
  AuroraEnv0PrivilegedProcessService4.java
  AuroraEnv0PrivilegedProcessService5.java
  AuroraEnv0PrivilegedProcessService6.java
  AuroraEnv0PrivilegedProcessService7.java
  AuroraEnv0PrivilegedProcessService8.java
  AuroraEnv0PrivilegedProcessService9.java
  AuroraEnv0SandboxedGpuProcessService0.java
  AuroraEnv0SandboxedGpuProcessService1.java
  AuroraEnv1PrivilegedProcessService0.java
  AuroraEnv1PrivilegedProcessService1.java
  AuroraEnv1PrivilegedProcessService2.java
  AuroraEnv1PrivilegedProcessService3.java
  AuroraEnv1PrivilegedProcessService4.java
  AuroraEnv1PrivilegedProcessService5.java
  AuroraEnv1PrivilegedProcessService6.java
  AuroraEnv1PrivilegedProcessService7.java
  AuroraEnv1PrivilegedProcessService8.java
  AuroraEnv1PrivilegedProcessService9.java
  AuroraEnv1SandboxedGpuProcessService0.java
  AuroraEnv1SandboxedGpuProcessService1.java
  AuroraEnvFiles.java
  AuroraPendingEnv.java
  AuroraEnvStatusStore.java
)
if [ -d "$KERNEL_JAVA_SRC_DIR" ]; then
  say "staging kernel aurora Java from kernel/aurora/java/"
  mkdir -p "$KERNEL_JAVA_DST_DIR"
  for f in "${KERNEL_JAVA_FILES[@]}"; do
    if [ ! -f "$KERNEL_JAVA_SRC_DIR/$f" ]; then
      echo "::error::缺少 kernel/aurora/java/.../$f(0061 需要)" >&2
      exit 1
    fi
    install -m 0644 "$KERNEL_JAVA_SRC_DIR/$f" "$KERNEL_JAVA_DST_DIR/$f"
  done
else
  echo "::error::缺少 kernel/aurora/java 目录(0061 需要)" >&2
  exit 1
fi

# 2. 写入 args.gn 并生成
mkdir -p "$OUT_DIR"
cp "$ARGS_FILE" "$OUT_DIR/args.gn"
say "args.gn:"
sed 's/^/    /' "$OUT_DIR/args.gn"

say "gn gen $OUT_DIR"
gn gen "$OUT_DIR"

# 3. 校验关键参数确实生效(上游改名时能第一时间发现)
effective="$(gn args "$OUT_DIR" --list --short 2>/dev/null || true)"
: > /tmp/.gn_args_effective
for key in target_os target_cpu is_debug is_official_build symbol_level use_thin_lto; do
  line="$(echo "$effective" | grep -E "^${key} = " | head -1 || true)"
  echo "$line" >> /tmp/.gn_args_effective
done
say "effective args:"
sed 's/^/    /' /tmp/.gn_args_effective
summary ""
summary "### GN args (effective)"
summary '```'
cat /tmp/.gn_args_effective >> "$SUMMARY" 2>/dev/null || true
summary '```'
summary "- out dir size after gen: $(du -sh "$OUT_DIR" 2>/dev/null | awk '{print $1}')"
summary "- disk free: $(df -BG --output=avail / | tail -1 | awk '{print $1}')"

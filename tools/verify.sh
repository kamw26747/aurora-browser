#!/usr/bin/env bash
# Aurora 统一验证入口 —— 一个命令跑完"本地秒级"门禁。
#
#   tools/verify.sh          # fast: 补丁静态规则 + C++ 核心单测 + 工具单测（离线，几秒）
#   tools/verify.sh full     # fast + 补丁可应用性（联网拉基线文件，几十秒）
#
# 约定:改了 kernel/patches/ 或 kernel/aurora/ 之后先跑 fast,通过再 git push——
# 一轮 CI 内核构建的固定开销是 50~70 分钟,不能拿去试这些本可以秒级发现的错误。
#
# 退出码:0 全部通过;1 有失败项。
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 2

MODE="${1:-fast}"
case "$MODE" in
  fast|full) ;;
  -h|--help)
    sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
    ;;
  *)
    echo "未知模式: $MODE (可用: fast | full)" >&2
    exit 2
    ;;
esac

FAILED=0
TMP_BIN="$(mktemp -t aurora_fp_test.XXXXXX)"
trap 'rm -f "$TMP_BIN"' EXIT

step() {
  local name="$1"; shift
  local t0 out rc dt
  t0=$(date +%s)
  out="$("$@" 2>&1)"; rc=$?
  dt=$(( $(date +%s) - t0 ))
  if [ "$rc" -eq 0 ]; then
    printf '  %-14s PASS (%ss)\n' "$name" "$dt"
  else
    printf '  %-14s FAIL (%ss, rc=%s)\n' "$name" "$dt" "$rc"
    printf '%s\n' "$out" | tail -30 | sed 's/^/      /'
    FAILED=1
  fi
}

echo "aurora verify ($MODE)"

step "patch-lint" python3 tools/patch_lint.py

step "cpp-core" bash -c \
  "g++ -std=c++17 -O2 -Wall -Wextra -Werror -I kernel/aurora/fingerprint \
    kernel/aurora/fingerprint/aurora_fingerprint.cc \
    kernel/aurora/fingerprint/aurora_fingerprint_test.cc \
    -o '$TMP_BIN' && '$TMP_BIN' >/dev/null"

step "tools-tests" python3 -m unittest discover -s tools/tests -q

if [ "$MODE" = "full" ]; then
  step "patches-apply" python3 tools/patches_check.py
fi

if [ "$FAILED" -ne 0 ]; then
  echo "结果: FAIL"
  exit 1
fi
echo "结果: PASS"
exit 0

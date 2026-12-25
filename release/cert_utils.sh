#!/usr/bin/env bash
# cert_utils.sh — 证书 SHA-256 指纹规范化/解析（供 release/ 下脚本 source）。

# 规范化一个 SHA-256 指纹：去掉空白/冒号并转小写，必须为 64 位 hex。
normalize_sha256() {
  local value="${1:-}"
  value="$(printf '%s' "$value" | tr -d '[:space:]:' | tr '[:upper:]' '[:lower:]')"
  if ! printf '%s' "$value" | grep -Eq '^[0-9a-f]{64}$'; then
    return 1
  fi
  printf '%s\n' "$value"
}

# 从 expected-cert 文件读取唯一一个 64 位 SHA-256 指纹（忽略 # 注释）。
# 接受 sha256=<64hex> 或裸 64hex / 带冒号格式；没有或不止一个都返回非零。
read_expected_cert_sha256() {
  local file="${1:-}" tokens count
  if [ -z "$file" ] || [ ! -f "$file" ]; then
    echo "expected cert file not found: ${file:-<empty>}" >&2
    return 1
  fi
  tokens="$(sed 's/#.*//' "$file" \
    | tr -d ':' \
    | grep -ioE '[0-9a-f]{64}' \
    | tr '[:upper:]' '[:lower:]' \
    | sort -u || true)"
  if [ -z "$tokens" ]; then
    echo "no 64-hex SHA-256 fingerprint in $file (placeholder not replaced?)" >&2
    return 1
  fi
  count="$(printf '%s\n' "$tokens" | sed '/^$/d' | wc -l | tr -d '[:space:]')"
  if [ "$count" -ne 1 ]; then
    echo "expected exactly one 64-hex fingerprint in $file (found $count)" >&2
    return 1
  fi
  printf '%s\n' "$tokens"
}

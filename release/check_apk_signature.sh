#!/usr/bin/env bash
# check_apk_signature.sh — 用 apksigner 验签并比对证书 SHA-256 指纹（R10/R11）。
#
# 用法：
#   release/check_apk_signature.sh <apk> <expected-cert-sha256.txt> [apksigner path]
#
# 校验：
#   - apksigner verify --min-sdk-version 24 --verbose --print-certs 退出码为 0；
#     （APK manifest 的 minSdkVersion=29，默认验签只验 v3 并把 v2 报为 false；
#     强制 min-sdk 24 才会同时验证 v2/v3 两个签名块）
#   - v2 与 v3 签名方案均验证通过（true）；
#   - 只有单个签名者，其证书 SHA-256 与登记文件一致（兼容 apksigner 新旧两种 --print-certs 输出格式）；
#   - 若环境变量 POLYDACT_CERT_SHA256 非空，还必须与其一致（防篡改）。
# 输出仅含公开证书指纹与校验状态，不含任何密码/keystore 内容。
# 失败退出码为 1。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=release/cert_utils.sh
. "$SCRIPT_DIR/cert_utils.sh"

APK="${1:-}"
EXPECTED_FILE="${2:-}"
APKSIGNER="${3:-${APKSIGNER:-}}"

if [ -z "$APK" ] || [ ! -f "$APK" ]; then
  echo "::error::apk not found: ${APK:-<empty>}" >&2
  exit 1
fi
if [ -z "$EXPECTED_FILE" ] || [ ! -f "$EXPECTED_FILE" ]; then
  echo "::error::expected cert file not found: ${EXPECTED_FILE:-<empty>}" >&2
  exit 1
fi

if ! EXPECTED="$(read_expected_cert_sha256 "$EXPECTED_FILE")"; then
  exit 1
fi

if [ -z "$APKSIGNER" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
  APKSIGNER="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name apksigner -perm -u+x 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "$APKSIGNER" ]; then
  APKSIGNER="$(command -v apksigner || true)"
fi
if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
  echo "::error::apksigner not found (set ANDROID_HOME/build-tools or pass path); got: ${APKSIGNER:-<empty>}" >&2
  exit 1
fi

VERIFY_OUT=""
if ! VERIFY_OUT="$("$APKSIGNER" verify --min-sdk-version 24 --verbose --print-certs "$APK" 2>&1)"; then
  echo "::error::apksigner verify failed for $APK" >&2
  printf '%s\n' "$VERIFY_OUT" >&2
  exit 1
fi

for scheme in v2 v3; do
  if ! printf '%s\n' "$VERIFY_OUT" | grep -Eq "Verified using ${scheme} scheme .*: true"; then
    echo "::error::APK is not verified with ${scheme} signature scheme" >&2
    exit 1
  fi
done

# 多签名者检测：旧格式 "Signer #2 ..."，build-tools 37+ 的 "V2 Signer #2: ..."
if printf '%s\n' "$VERIFY_OUT" | grep -Eq '(^| )Signer #2(:| )'; then
  echo "::error::multiple signers detected (expected exactly one release signer)" >&2
  exit 1
fi
SIGNER_COUNT="$(printf '%s\n' "$VERIFY_OUT" | sed -nE 's/^Number of signers: ([0-9]+)$/\1/p' | head -n 1)"
if [ -n "$SIGNER_COUNT" ] && [ "$SIGNER_COUNT" != "1" ]; then
  echo "::error::multiple signers detected (Number of signers: $SIGNER_COUNT; expected exactly one release signer)" >&2
  exit 1
fi

# 指纹行格式随 apksigner 版本变化，两种都接受：
#   build-tools <= 36: "Signer #1 certificate SHA-256 digest: <hex>"
#   build-tools 37+   : "V3.0 Signer: certificate SHA-256 digest: <hex>"
#                       （多签名者时为 "V2 Signer #1: certificate SHA-256 digest: <hex>"）
ACTUAL_RAW="$(printf '%s\n' "$VERIFY_OUT" | sed -nE 's/^(Signer #1|V[0-9]+(\.[0-9]+)? Signer( #1)?:?) certificate SHA-256 digest: //p' | head -n 1)"
ACTUAL="$(normalize_sha256 "$ACTUAL_RAW" || true)"
if [ "${#ACTUAL}" -ne 64 ]; then
  # 验签输出只含公开证书信息，失败时回显便于定位格式差异
  printf '%s\n' "$VERIFY_OUT" >&2
  echo "::error::could not parse signer certificate SHA-256 digest from apksigner output" >&2
  exit 1
fi

if [ "$ACTUAL" != "$EXPECTED" ]; then
  echo "::error::certificate SHA-256 mismatch: actual=$ACTUAL expected=$EXPECTED" >&2
  exit 1
fi

SECRET_FP="${POLYDACT_CERT_SHA256:-}"
if [ -n "$SECRET_FP" ]; then
  NORM_SECRET="$(normalize_sha256 "$SECRET_FP" || true)"
  if [ "${#NORM_SECRET}" -ne 64 ]; then
    echo "::error::POLYDACT_CERT_SHA256 is not a valid 64-hex SHA-256 fingerprint" >&2
    exit 1
  fi
  if [ "$NORM_SECRET" != "$ACTUAL" ]; then
    echo "::error::certificate SHA-256 does not match POLYDACT_CERT_SHA256 secret" >&2
    exit 1
  fi
fi

echo "v2_verified=true"
echo "v3_verified=true"
echo "cert_sha256=$ACTUAL"
echo "cert_expected=$EXPECTED"

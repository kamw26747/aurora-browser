#!/usr/bin/env bash
# gen_expected_cert_sha256.sh — 从 PEM/DER 证书或已签名 APK 打印 64 位小写 SHA-256 指纹。
#
# 用法：
#   release/gen_expected_cert_sha256.sh <cert.pem|cert.der|app.apk> [apksigner path]
# 输出可直接填入 release/expected-cert-sha256.txt。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=release/cert_utils.sh
. "$SCRIPT_DIR/cert_utils.sh"

SRC="${1:-}"
APKSIGNER="${2:-${APKSIGNER:-}}"

if [ -z "$SRC" ] || [ ! -f "$SRC" ]; then
  echo "error: input file not found: ${SRC:-<empty>}" >&2
  exit 1
fi

lower="$(printf '%s' "$SRC" | tr '[:upper:]' '[:lower:]')"
case "$lower" in
  *.apk)
    if [ -z "$APKSIGNER" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
      APKSIGNER="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name apksigner -perm -u+x 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
    if [ -z "$APKSIGNER" ]; then
      APKSIGNER="$(command -v apksigner || true)"
    fi
    if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
      echo "error: apksigner not found for APK fingerprint extraction" >&2
      exit 1
    fi
    out="$("$APKSIGNER" verify --min-sdk-version 24 --verbose --print-certs "$SRC" 2>&1)" || {
      printf '%s\n' "$out" >&2
      echo "error: apksigner verify failed for $SRC" >&2
      exit 1
    }
    # 兼容 build-tools <= 36（"Signer #1 certificate SHA-256 digest: "）与
    # build-tools 37+（"V3.0 Signer: certificate SHA-256 digest: "）
    raw="$(printf '%s\n' "$out" | sed -nE 's/^(Signer #1|V[0-9]+(\.[0-9]+)? Signer( #1)?:?) certificate SHA-256 digest: //p' | head -n 1)"
    ;;
  *)
    raw="$(openssl x509 -in "$SRC" -noout -fingerprint -sha256 2>/dev/null | sed 's/^.*=//')" || {
      echo "error: cannot read certificate with openssl x509: $SRC" >&2
      exit 1
    }
    ;;
esac

if ! fp="$(normalize_sha256 "$raw")"; then
  echo "error: could not extract a valid SHA-256 fingerprint from $SRC" >&2
  exit 1
fi
printf '%s\n' "$fp"

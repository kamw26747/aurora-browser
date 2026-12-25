#!/usr/bin/env bash
# publish_android.sh — Polydact x64 发布签名、证书指纹校验与发布资产生成（R9~R11）。
#
# 本地干跑（无需 secrets，不读密钥、不调 GitHub API、不推 tag、不写任何文件）：
#   release/publish_android.sh --dry-run
#
# 真实签名（由 .github/workflows/publish-android.yml 的 publish job 调用）：
#   release/publish_android.sh --apk <unsigned.apk> --chromium-rev <40hex> \
#     --out-dir dist --meta-out "$RUNNER_TEMP/publish-meta.env"
#
# 真实模式环境变量（仅来自 GitHub environment: release 的 secrets）：
#   POLYDACT_KEYSTORE_BASE64 / POLYDACT_KEYSTORE_PASSWORD /
#   POLYDACT_KEY_ALIAS / POLYDACT_KEY_PASSWORD
#   POLYDACT_CERT_SHA256（可选：额外防篡改指纹比对）
#
# 安全约定：
#   - keystore 只解码到临时目录（umask 077 + chmod 600），trap EXIT 立即清理；
#   - 绝不 echo / 打印 keystore、base64 或任何密码；不启用 set -x；
#   - apksigner 通过 env: 变量名读取密码，命令行只出现 alias 与路径；
#   - 日志与产物只出现公开的证书 SHA-256 指纹与版本/哈希信息。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# shellcheck source=release/cert_utils.sh
. "$SCRIPT_DIR/cert_utils.sh"

DRY_RUN=false
APK_PATH=""
CHROMIUM_REV="${POLYDACT_CHROMIUM_REV:-}"
VERSION_FILE="$ROOT/release/version.properties"
EXPECTED_CERT_FILE="$ROOT/release/expected-cert-sha256.txt"
OUT_DIR="$ROOT/dist"
REPO_COMMIT="${GITHUB_SHA:-unknown}"
RUN_ID="${GITHUB_RUN_ID:-local}"
SOURCE_RUN_ID="${POLYDACT_SOURCE_RUN_ID:-}"
SOURCE_DESC=""
APKSIGNER="${APKSIGNER:-}"
ZIPALIGN="${ZIPALIGN:-}"
META_OUT=""

usage() {
  cat <<'EOF'
Usage:
  release/publish_android.sh --dry-run [options]
  release/publish_android.sh --apk <path> --chromium-rev <40hex> [options]

Options:
  --dry-run               只打印将执行的动作；不读 secrets、不下载、不写文件
  --apk <path>            未签名的 x64 release APK（真实模式必填）
  --chromium-rev <sha>    40 位 Chromium commit SHA（缺省读 kernel/CHROMIUM_VERSION）
  --version-file <path>   release/version.properties 路径
  --expected-cert-file    release/expected-cert-sha256.txt 路径
  --out-dir <dir>         发布产物输出目录（默认 dist/）
  --repo-commit <sha>     写入 build-info 的 AURORA 仓库 commit
  --run-id <id>           写入 build-info 的发布 workflow run_id
  --source-run-id <id>    来源构建 run_id（可选，写入 build-info）
  --source-desc <text>    dry-run 显示的来源描述（可选）
  --apksigner <path>      apksigner 可执行文件（缺省从 ANDROID_HOME/PATH 查找）
  --zipalign <path>       zipalign 可执行文件（缺省从 ANDROID_HOME/PATH 查找）
  --meta-out <path>       写出公开的发布元数据（key=value，供 workflow 读取）
  -h, --help              显示帮助
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN=true; shift ;;
    --apk) APK_PATH="${2:?--apk requires a path}"; shift 2 ;;
    --chromium-rev) CHROMIUM_REV="${2:?--chromium-rev requires a value}"; shift 2 ;;
    --version-file) VERSION_FILE="${2:?--version-file requires a path}"; shift 2 ;;
    --expected-cert-file) EXPECTED_CERT_FILE="${2:?--expected-cert-file requires a path}"; shift 2 ;;
    --out-dir) OUT_DIR="${2:?--out-dir requires a path}"; shift 2 ;;
    --repo-commit) REPO_COMMIT="${2:?--repo-commit requires a value}"; shift 2 ;;
    --run-id) RUN_ID="${2:?--run-id requires a value}"; shift 2 ;;
    --source-run-id) SOURCE_RUN_ID="${2:-}"; shift 2 ;;
    --source-desc) SOURCE_DESC="${2:-}"; shift 2 ;;
    --apksigner) APKSIGNER="${2:?--apksigner requires a path}"; shift 2 ;;
    --zipalign) ZIPALIGN="${2:?--zipalign requires a path}"; shift 2 ;;
    --meta-out) META_OUT="${2:?--meta-out requires a path}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

# 解析并规范化 chromium_rev（缺省读取 kernel/CHROMIUM_VERSION）。
if [ -z "$CHROMIUM_REV" ]; then
  CHROMIUM_REV="$(grep -v '^[[:space:]]*#' "$ROOT/kernel/CHROMIUM_VERSION" \
    | grep -v '^[[:space:]]*$' | head -n 1 | tr -d '[:space:]')"
fi
CHROMIUM_REV="$(printf '%s' "$CHROMIUM_REV" | tr '[:upper:]' '[:lower:]')"
if ! printf '%s' "$CHROMIUM_REV" | grep -Eq '^[0-9a-f]{40}$'; then
  echo "::error::chromium_rev must be a 40-char hex commit SHA (got '$CHROMIUM_REV')" >&2
  exit 1
fi

# 版本计划：读取 version.properties 并派生 versionName。
PLAN_OUT="$(python3 "$SCRIPT_DIR/version_props.py" plan \
  --version-file "$VERSION_FILE" --chromium-rev "$CHROMIUM_REV")"
plan_get() {
  printf '%s\n' "$PLAN_OUT" | sed -n "s/^$1=//p" | head -n 1
}
VERSION_CODE="$(plan_get versionCode)"
VERSION_NAME="$(plan_get versionName)"
NEXT_VERSION_CODE="$(plan_get nextVersionCode)"
if [ -z "$VERSION_CODE" ] || [ -z "$VERSION_NAME" ] || [ -z "$NEXT_VERSION_CODE" ]; then
  echo "::error::failed to read version plan from $VERSION_FILE" >&2
  exit 1
fi

TAG="polydact-${CHROMIUM_REV:0:12}"
APK_ASSET="polydact-browser-x64.apk"
APK_SHA_ASSET="polydact-browser-x64.apk.sha256"
BUILD_INFO_ASSET="polydact-build-info-x64.txt"

# 来源描述（仅用于日志/dry-run；真实下载由 workflow 完成）。
if [ -z "$SOURCE_DESC" ]; then
  SRC_URL="${POLYDACT_SOURCE_URL:-}"
  SRC_RUN="${POLYDACT_SOURCE_RUN_ID:-}"
  SRC_ART="${POLYDACT_SOURCE_ARTIFACT:-}"
  SRC_TAG="${POLYDACT_SOURCE_RELEASE_TAG:-aurora-$CHROMIUM_REV}"
  SRC_ASSET="${POLYDACT_SOURCE_ASSET:-aurora-chrome-x64.apk}"
  if [ -n "$SRC_URL" ]; then
    SOURCE_DESC="url:$SRC_URL"
  elif [ -n "$SRC_RUN" ]; then
    SOURCE_DESC="run:$SRC_RUN artifact:${SRC_ART:-<all>}"
  else
    SOURCE_DESC="release:$SRC_TAG asset:$SRC_ASSET"
  fi
fi

if [ "$DRY_RUN" = "true" ]; then
  echo "[dry-run] Polydact x64 release publish plan"
  echo "  chromium_rev=$CHROMIUM_REV"
  echo "  versionCode=$VERSION_CODE"
  echo "  versionName=$VERSION_NAME"
  echo "  nextVersionCode=$NEXT_VERSION_CODE (write back to release/version.properties after publish)"
  echo "  tag=$TAG"
  echo "  assets=$APK_ASSET,$APK_SHA_ASSET,$BUILD_INFO_ASSET"
  echo "  source=$SOURCE_DESC"
  if EXPECTED_PREVIEW="$(read_expected_cert_sha256 "$EXPECTED_CERT_FILE" 2>/dev/null)"; then
    echo "  expected_cert_sha256=$EXPECTED_PREVIEW"
  else
    echo "  expected_cert_sha256=<placeholder or invalid; real publish will fail until filled>"
  fi
  for var in POLYDACT_KEYSTORE_BASE64 POLYDACT_KEYSTORE_PASSWORD \
    POLYDACT_KEY_ALIAS POLYDACT_KEY_PASSWORD POLYDACT_CERT_SHA256; do
    if [ -n "${!var:-}" ]; then
      echo "  env $var=set"
    else
      echo "  env $var=unset"
    fi
  done
  cat <<EOF
  would: decode POLYDACT_KEYSTORE_BASE64 to a temp file (chmod 600, trap cleanup)
  would: strip v1 META-INF signatures -> zipalign -p -f 4 -> apksigner sign (v1 off, v2/v3 on, v4 off)
  would: apksigner verify --print-certs and compare cert SHA-256 with release/expected-cert-sha256.txt
  would: write dist/$APK_ASSET + dist/$APK_SHA_ASSET + dist/$BUILD_INFO_ASSET
  would: create/update GitHub Release tag $TAG (assets above) and create tag
  would: bump release/version.properties versionCode to $NEXT_VERSION_CODE and commit to main
  dry-run: no secrets consumed, no GitHub API calls, no tags, no files modified
EOF
  exit 0
fi

# ---------------- 真实签名模式 ----------------
if [ -z "$APK_PATH" ] || [ ! -f "$APK_PATH" ]; then
  echo "::error::--apk <path> is required for real publish (file not found: ${APK_PATH:-<empty>})" >&2
  exit 1
fi

if ! EXPECTED_SHA="$(read_expected_cert_sha256 "$EXPECTED_CERT_FILE" 2>/dev/null)"; then
  echo "::error::release/expected-cert-sha256.txt has no valid fingerprint (placeholder?); fill it before publishing" >&2
  exit 1
fi
echo "[publish] expected cert SHA-256: $EXPECTED_SHA"

require_secret() {
  local name="$1"
  if [ -z "${!name:-}" ]; then
    echo "::error::missing required secret env: $name" >&2
    exit 1
  fi
}
require_secret POLYDACT_KEYSTORE_BASE64
require_secret POLYDACT_KEYSTORE_PASSWORD
require_secret POLYDACT_KEY_ALIAS
require_secret POLYDACT_KEY_PASSWORD

find_android_tool() {
  local tool="$1"
  if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
    find "$ANDROID_HOME/build-tools" -maxdepth 2 -type f -name "$tool" -perm -u+x 2>/dev/null | sort -V | tail -n 1 || true
  fi
}

if [ -z "$APKSIGNER" ]; then
  APKSIGNER="$(find_android_tool apksigner)"
fi
if [ -z "$APKSIGNER" ]; then
  APKSIGNER="$(command -v apksigner || true)"
fi
if [ -z "$ZIPALIGN" ]; then
  ZIPALIGN="$(find_android_tool zipalign)"
fi
if [ -z "$ZIPALIGN" ]; then
  ZIPALIGN="$(command -v zipalign || true)"
fi
if [ -z "$APKSIGNER" ] || [ ! -x "$APKSIGNER" ]; then
  echo "::error::apksigner not found (set ANDROID_HOME/build-tools or --apksigner)" >&2
  exit 1
fi
if [ -z "$ZIPALIGN" ] || [ ! -x "$ZIPALIGN" ]; then
  echo "::error::zipalign not found (set ANDROID_HOME/build-tools or --zipalign)" >&2
  exit 1
fi
if ! command -v zip >/dev/null 2>&1; then
  echo "::error::zip is required to strip old v1 signatures" >&2
  exit 1
fi
if ! command -v sha256sum >/dev/null 2>&1; then
  echo "::error::sha256sum is required" >&2
  exit 1
fi

TMP_BASE="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
mkdir -p "$TMP_BASE"
WORK="$(mktemp -d "$TMP_BASE/polydact-publish.XXXXXX")"
chmod 700 "$WORK"
cleanup() {
  rm -rf "$WORK"
}
trap cleanup EXIT INT TERM

KS="$WORK/keystore.p12"
if ! ( umask 077; printf '%s' "$POLYDACT_KEYSTORE_BASE64" | base64 -d > "$KS" ) 2>/dev/null; then
  echo "::error::failed to decode POLYDACT_KEYSTORE_BASE64" >&2
  exit 1
fi
chmod 600 "$KS"
if [ ! -s "$KS" ]; then
  echo "::error::decoded POLYDACT_KEYSTORE_BASE64 is empty" >&2
  exit 1
fi

SRC_SHA="$(sha256sum "$APK_PATH" | awk '{print $1}')"
cp "$APK_PATH" "$WORK/input.apk"
chmod u+w "$WORK/input.apk"

echo "[publish] strip old v1 signature files (if any)"
if ! zip -d -q "$WORK/input.apk" \
  'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/*.DSA' 'META-INF/*.EC' \
  'META-INF/MANIFEST.MF' >/dev/null 2>&1; then
  echo "[publish] note: nothing removed by zip (source may have no v1 signature)"
fi

echo "[publish] zipalign -p -f 4"
"$ZIPALIGN" -p -f 4 "$WORK/input.apk" "$WORK/aligned.apk"

echo "[publish] apksigner sign (v2/v3 enabled, v1/v4 disabled)"
"$APKSIGNER" sign \
  --ks "$KS" \
  --ks-type PKCS12 \
  --ks-key-alias "$POLYDACT_KEY_ALIAS" \
  --ks-pass env:POLYDACT_KEYSTORE_PASSWORD \
  --key-pass env:POLYDACT_KEY_PASSWORD \
  --min-sdk-version 29 \
  --v1-signing-enabled false \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --v4-signing-enabled false \
  --out "$WORK/signed.apk" "$WORK/aligned.apk"

if ! GUARD_OUT="$(bash "$SCRIPT_DIR/check_apk_signature.sh" \
  "$WORK/signed.apk" "$EXPECTED_CERT_FILE" "$APKSIGNER" 2>&1)"; then
  printf '%s\n' "$GUARD_OUT" >&2
  echo "::error::signature verification / certificate fingerprint guard failed" >&2
  exit 1
fi
printf '%s\n' "$GUARD_OUT" | sed 's/^/[verify] /'
CERT_SHA256="$(printf '%s\n' "$GUARD_OUT" | sed -n 's/^cert_sha256=//p' | head -n 1)"
if ! printf '%s' "$CERT_SHA256" | grep -Eq '^[0-9a-f]{64}$'; then
  echo "::error::could not extract verified certificate SHA-256" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
cp "$WORK/signed.apk" "$OUT_DIR/$APK_ASSET"
APK_SHA="$(sha256sum "$OUT_DIR/$APK_ASSET" | awk '{print $1}')"
printf '%s\n' "$APK_SHA" > "$OUT_DIR/$APK_SHA_ASSET"

{
  echo "versionCode=$VERSION_CODE"
  echo "versionName=$VERSION_NAME"
  echo "chromium_rev=$CHROMIUM_REV"
  echo "commit=$REPO_COMMIT"
  echo "run_id=$RUN_ID"
  if [ -n "$SOURCE_RUN_ID" ]; then
    echo "source_run_id=$SOURCE_RUN_ID"
  fi
  echo "target=x64"
  echo "artifact=$APK_ASSET"
  echo "sha256=$APK_SHA"
  echo "source_apk_sha256=$SRC_SHA"
  echo "cert_sha256=$CERT_SHA256"
  echo "signing=release"
  echo "built_at=$(date -u +%FT%TZ)"
} > "$OUT_DIR/$BUILD_INFO_ASSET"

if [ -n "$META_OUT" ]; then
  mkdir -p "$(dirname "$META_OUT")"
  cat > "$META_OUT" <<EOF
chromium_rev=$CHROMIUM_REV
version_code=$VERSION_CODE
version_name=$VERSION_NAME
tag=$TAG
apk_asset=$APK_ASSET
apk_sha_asset=$APK_SHA_ASSET
build_info_asset=$BUILD_INFO_ASSET
apk_sha256=$APK_SHA
cert_sha256=$CERT_SHA256
EOF
fi

echo "[publish] staged $APK_ASSET versionCode=$VERSION_CODE versionName=$VERSION_NAME sha256=$APK_SHA cert_sha256=$CERT_SHA256 tag=$TAG"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### Polydact x64 release staged"
    echo ""
    echo "- versionCode: \`$VERSION_CODE\`"
    echo "- versionName: \`$VERSION_NAME\`"
    echo "- chromium_rev: \`$CHROMIUM_REV\`"
    echo "- tag: \`$TAG\`"
    echo "- apk sha256: \`$APK_SHA\`"
    echo "- cert sha256: \`$CERT_SHA256\`"
    echo "- assets: \`$APK_ASSET\`, \`$APK_SHA_ASSET\`, \`$BUILD_INFO_ASSET\`"
  } >> "$GITHUB_STEP_SUMMARY"
fi

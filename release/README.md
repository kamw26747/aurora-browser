# Polydact x64 发布签名与版本登记

本目录实现单 APK 计划的 R9~R11：独立于构建的发布签名流水线、证书指纹校验、版本登记、发布资产命名与文档。
**构建 job 不接触任何签名密钥**；所有签名相关 secrets 只在 `.github/workflows/publish-android.yml` 的 `publish` job（`environment: release`）中读取。

> 当前状态：`release/expected-cert-sha256.txt` 仍是占位符，keystore 尚未生成/上传。
> 在填好指纹并配置 secrets 之前，真实发布（`dry_run=false`）会在读取 expected 指纹处直接失败；`dry_run=true` 可正常运行。

## 文件一览

| 文件 | 作用 |
| --- | --- |
| `.github/workflows/publish-android.yml` | 独立发布 workflow：`dry-run` job（不取 secrets）与 `publish` job（`environment: release`） |
| `release/publish_android.sh` | 发布主脚本：来源校验 → 去 v1 旧签名 → zipalign → apksigner 签名（v2/v3）→ 验签+指纹比对 → 生成资产与 build-info；`--dry-run` 不读 secrets、不写文件 |
| `release/check_apk_signature.sh` | 用 `apksigner verify --min-sdk-version 24 --verbose --print-certs` 验签，确认 v2/v3=true、单一签名者，并比对证书 SHA-256 |
| `release/cert_utils.sh` | 指纹规范化与 expected 文件解析（被上面脚本 source） |
| `release/gen_expected_cert_sha256.sh` | 从 PEM/DER 证书或已签名 APK 生成 64 位小写 SHA-256 指纹 |
| `release/version_props.py` | `release/version.properties` 的读取/校验/`plan`/`bump` |
| `release/version.properties` | 版本登记（存"下一次发布"的 versionCode/versionName） |
| `release/expected-cert-sha256.txt` | 发布证书 SHA-256 公开指纹（**仅公开信息**） |
| `tools/tests/test_release_pipeline.py` | 本地单测：版本递增/回写、指纹比对正反用例、mock 端到端、语法/shellcheck |

## Secrets 清单与保护

全部 5 个 secrets 配在 GitHub 仓库的 **`release` environment**（Settings → Environments → 新建 `release`），不要配成仓库级 Actions secrets，这样只有 `publish` job 能读取，PR/fork 触发的 workflow 读不到。

| Secret | 必需 | 内容 |
| --- | --- | --- |
| `POLYDACT_KEYSTORE_BASE64` | 是 | 离线生成的 PKCS12/JKS keystore 的 base64（单行，`base64 -w0 polydact-release.jks`） |
| `POLYDACT_KEYSTORE_PASSWORD` | 是 | keystore 口令 |
| `POLYDACT_KEY_ALIAS` | 是 | 签名 key alias（建议 `polydact-release`） |
| `POLYDACT_KEY_PASSWORD` | 是 | key 口令 |
| `POLYDACT_CERT_SHA256` | 建议 | 证书 SHA-256 指纹（64 位 hex），作为 `release/expected-cert-sha256.txt` 之外的第二道防篡改比对 |

保护要求：

- **environment 保护规则**（Settings → Environments → `release`）：
  - Deployment branches: 仅 `main`（与 workflow 内 `GITHUB_REF == refs/heads/main` 检查互为双保险）；
  - Required reviewers: 至少 1 人（即你自己），真实发布需要手动批准；
  - 不要开启允许管理员绕过，除非你明确需要。
- **最小权限**：workflow 顶层 `permissions: contents: read`；仅 `publish` job 提升为 `contents: write` + `actions: read`（下载构建 artifact、创建 release/tag、推送版本回写）。`dry-run` job 只有 `contents: read`。
- **密钥只在内存/临时文件**：workflow 把 5 个值通过 step 级 `env:` 只传给签名 step；脚本把 `POLYDACT_KEYSTORE_BASE64` 解码到 `$RUNNER_TEMP/polydact-publish.XXXXXX/keystore.p12`（目录 `chmod 700`、文件 `chmod 600`），`trap cleanup EXIT INT TERM` 在结束/失败/中断时 `rm -rf`；不 `set -x`，不 `echo` 任何密钥/base64/口令，密码只以 `env:POLYDACT_KEYSTORE_PASSWORD` / `env:POLYDACT_KEY_PASSWORD` 引用传给 `apksigner`。日志和产物只包含公开的证书指纹、版本号与 APK 哈希。
- **GitHub 侧**：secrets 值不要写进 issue/PR/commit；如果怀疑泄露，立即在 environment 中删除/轮换并检查 Actions 日志，keystore 泄露则按"回滚"一节处理。
- **本地**：`polydact-release.jks`、口令、base64 文件不要放进仓库任何目录（包括未跟踪文件也不建议放在仓库工作树里）；离线备份 keystore 与口令（丢失 keystore 将无法给已安装用户升级同包名应用）。
- **不要**在 PR 或其它分支上跑 `dry_run=false`：workflow 会直接报错；`dry_run=true` 不读取任何 secrets。

## 生成 `release/expected-cert-sha256.txt`

先离线生成 keystore（只做一次），例如：

```bash
keytool -genkeypair -storetype PKCS12 -keystore polydact-release.jks \
  -alias polydact-release -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=Polydact, OU=Android, O=Polydact, C=CN"
# 按提示输入口令；PKCS12 下 storepass 与 keypass 通常一致
```

取指纹（任选其一，输出为 64 位小写 hex）：

```bash
# 1) 直接从 keystore 读（把输出里的冒号去掉并转小写）
keytool -list -v -keystore polydact-release.jks -alias polydact-release \
  | grep 'SHA256:' | sed 's/.*SHA256: //; s/://g' | tr 'A-Z' 'a-z'

# 2) 先导出证书 PEM，再用脚本
keytool -exportcert -rfc -keystore polydact-release.jks -alias polydact-release -file polydact-release.pem
release/gen_expected_cert_sha256.sh polydact-release.pem

# 3) 从已用该 key 签名的 APK 反查
release/gen_expected_cert_sha256.sh some-signed.apk
```

然后编辑 `release/expected-cert-sha256.txt`：把占位行 `REPLACE_WITH_64_HEX_SHA256_FROM_KEYTOOL` 替换为这一行 64 位指纹（可保留 `#` 注释，但文件里必须**恰好一个** 64 位 hex；`sha256=<指纹>` 或裸指纹都接受），提交到 `main`。该文件只含公开证书指纹，绝不含 keystore/口令。

## 版本登记规则（`release/version.properties`）

- 文件保存**下一次发布**要使用的版本：`versionCode` 从 `10000` 起，每次成功发布 `+1`（单调递增，不回收）；`versionName` 为 `1.0.0-<chromium_rev 前 8 位小写 hex>`。
- 发布 workflow 流程：`plan` 读取当前 `versionCode` 作为本次发布版本 → 签名/校验/发布 Release 成功后 → `bump` 把 `versionCode` 加 1（`versionName` 按本次 `chromium_rev` 重写）→ 提交 `release/version.properties` 并推送 `main`。若发布前任何一步失败，不会改版本文件。
- 本地查看/预演：

```bash
python3 release/version_props.py plan --chromium-rev b31e66e88d4469faff21e27111387f2879f31d89
# versionCode=10000
# versionName=1.0.0-b31e66e8
# nextVersionCode=10001
```

- `bump` 子命令会原子回写文件（临时文件 + `os.replace`）；单测覆盖从 `10000` 递增与非法输入拒绝。
- 注意：`publish` job 用 `GITHUB_TOKEN` 推 `main`。如果 `main` 开了分支保护（要求 PR/审核），需要给该 bot 放行，或者改为由人把 bump 提交开 PR 合入；否则发布后"回写版本"这一步会失败（此时 Release 已发布，处理见"回滚"）。

## Workflow 输入（`workflow_dispatch`）

| 输入 | 默认 | 说明 |
| --- | --- | --- |
| `dry_run` | `true` | `true`：只跑 dry-run job 打印计划（不读 secrets、不下载、不签名、不调 Release API、不推 tag、不改版本）；`false`：真实签名发布，仅允许从 `main` 触发 |
| `chromium_rev` | 空 | 40 位 Chromium commit SHA；留空读 `kernel/CHROMIUM_VERSION` |
| `apk_url` | 空 | 未签 x64 APK 的直接下载 URL（仅 `https://`），优先级最高 |
| `run_id` | 空 | 已有构建 run 的 run_id，从该 run 的 artifact 下载 `.apk`（可配合 `artifact_name`；未指定 artifact 时要求该 run 只有一个 `.apk`） |
| `artifact_name` | 空 | `run_id` 模式下指定 artifact 名 |
| `source_release_tag` | 空 | Release 资产来源 tag；留空默认 `aurora-<chromium_rev>` |
| `source_asset` | `aurora-chrome-x64.apk` | Release 资产来源的 APK 文件名 |

来源优先级：`apk_url` > `run_id`（artifact）> Release 资产（默认 `aurora-<chromium_rev>` 的 `aurora-chrome-x64.apk`）。若都不提供，真实发布走默认 Release 资产；dry-run 只打印这个计划。

签名参数：先删除旧 v1 签名文件（`META-INF/*.SF|*.RSA|*.DSA|*.EC` 与 `MANIFEST.MF`）→ `zipalign -p -f 4` → `apksigner sign --min-sdk-version 29 --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false` → `apksigner verify --min-sdk-version 24 --verbose --print-certs`（APK manifest minSdk=29，默认验签只验 v3 并把 v2 报 false，必须显式压到 24 才能同时验证 v2/v3 签名块）检查 v2/v3、单一签名者、证书 SHA-256 与 `release/expected-cert-sha256.txt`（及非空的 `POLYDACT_CERT_SHA256`）一致；任何不一致立即失败且不发布。

工具版本：workflow 显式使用上一步安装的 build-tools 35.0.0 的 `apksigner`/`zipalign`（通过 `--apksigner`/`--zipalign` 传入），不自动挑 runner 镜像上预装的更高版本。`apksigner --print-certs` 的指纹行格式随版本变化：build-tools ≤36 为 `Signer #1 certificate SHA-256 digest: …`，37+ 为 `V3.0 Signer: certificate SHA-256 digest: …`（多签名者 `Signer #2` / `V2 Signer #2:`）；`check_apk_signature.sh` 与 `gen_expected_cert_sha256.sh` 两种都接受，并用 `Number of signers` 与 `Signer #2` 双重拒绝多签名者。

发布产物（Release tag `polydact-<chromium_rev 前 12 位>`，如 `polydact-b31e66e88d44`）：

- `polydact-browser-x64.apk` — 已签名 x64 release APK
- `polydact-browser-x64.apk.sha256` — 上述 APK 的 sha256（单行）
- `polydact-build-info-x64.txt` — `versionCode` / `versionName` / `chromium_rev` / `commit` / `run_id` / `source_run_id` / `target` / `artifact` / `sha256` / `source_apk_sha256` / `cert_sha256` / `signing=release` / `built_at`

## 本地自检（无 secrets）

```bash
# dry-run（离线，不读 secrets、不写文件）
release/publish_android.sh --dry-run
release/publish_android.sh --dry-run --chromium-rev b31e66e88d4469faff21e27111387f2879f31d89

# 语法 / lint（actionlint 需已安装；shellcheck 用 -x 允许 source 相对文件）
bash -n release/*.sh
shellcheck -x release/*.sh
actionlint

# 单测（版本递增/回写、证书指纹正反用例、mock apksigner/zipalign 端到端、无凭据泄漏）
python3 -m unittest discover -s tools/tests -v
```

本地没有 `apksigner`/Android SDK 也能跑上述自检：单测用 openssl/keytool 生成自签证书，并用 mock `apksigner`/`zipalign` 驱动真实路径，验证 keystore 权限 600、trap 清理、密码不进 argv/日志/产物、指纹不一致即失败。

## 首次发布步骤（待你上传 secrets 后）

1. **离线生成并备份 keystore**（上一节 `keytool -genkeypair` 命令）；把 keystore 与口令存入密码管理器/离线备份。
2. **填写证书指纹**：按"生成 `release/expected-cert-sha256.txt`"得到 64 位指纹，替换占位行并提交/合并到 `main`。
3. **配置 `release` environment 与 secrets**：Settings → Environments 新建 `release`，限制部署分支为 `main`、加 Required reviewers；添加 5 个 secrets（`POLYDACT_KEYSTORE_BASE64` 用 `base64 -w0 polydact-release.jks` 的输出）。
4. **确认源 APK 存在**：`kernel-build.yml` 的 `chrome_public_apk` 目标已产出 x64 包并上传到 Release `aurora-<chromium_rev>` 的 `aurora-chrome-x64.apk`；或准备好构建 `run_id` / `apk_url`。
5. **先干跑**：Actions → `publish-android` → Run workflow，分支 `main`，保持 `dry_run=true`，检查日志里的 `versionCode`、`versionName`、`tag`、`assets` 与指纹是否已识别。
6. **真实发布**：再次 Run workflow，`dry_run=false`，等待 `release` environment 审批通过。job 会依次：校验分支/rev → 下载未签 APK → 安装 Android build-tools 35.0.0 → 签名并验签/比对指纹 → 创建 tag 与 Release 并上传 3 个资产 → 回写 `release/version.properties` 并 push 到 `main`。
7. **发布后验收**：
   - Release 页面 `polydact-<rev12>` 下存在 3 个资产；`polydact-build-info-x64.txt` 中 `versionCode` 为本次版本、`cert_sha256` 与登记一致；
   - 下载 APK 后本地验签：`apksigner verify --min-sdk-version 24 --verbose --print-certs polydact-browser-x64.apk`，v2/v3 为 `true`、证书 SHA-256 行（`Signer #1 certificate SHA-256 digest` 或 build-tools 37+ 的 `V3.0 Signer: certificate SHA-256 digest`）等于登记指纹；或 `release/check_apk_signature.sh polydact-browser-x64.apk release/expected-cert-sha256.txt`；
   - 确认 `main` 上 `release/version.properties` 的 `versionCode` 已 +1，提交信息为 `chore(release): bump versionCode after polydact-<rev12>`；
   - 如需更新 `aurora` 发布说明/下载链接，另行处理（本流水线不改 `test-android.yml` 或 `kernel-build.yml`）。

## 回滚说明

- **发布前失败**（下载/安装工具/签名/验签/指纹比对任一失败）：不会创建 Release/tag，也不会改 `release/version.properties`；日志定位根因后重跑即可。若指纹不一致，先确认 keystore/alias 是否正确，**不要**为了让流水线通过而改 expected 指纹（除非确实要更换签名证书）。
- **Release 资产有问题但尚未对外分发**：手动删除 Release 与 tag（需要 `contents: write`，属破坏性操作，先确认）：
  ```bash
  gh release delete polydact-<rev12> --repo kamw26747/aurora-browser --cleanup-tag --yes
  ```
  若 `version.properties` 的 bump 提交已推到 `main` 且该版本从未分发，可 `git revert <bump-commit>`（或手动把 `versionCode` 调回）后再重新发布；**一旦有用户安装过该 versionCode，就不要再回退 versionCode**，应保持单调并发布更高 versionCode 的修复版（Android 不允许同包名降级安装）。
- **Release 已创建但 bump 步骤失败**（例如 `main` 分支保护挡住 bot 推送）：Release 与资产已存在、`version.properties` 仍旧值。处理：人工把 `release/version.properties` 的 `versionCode` 更新为本次 +1（并写入本次 `versionName`）后提交 PR 合入，或修好推送权限后补跑 bump；在补完之前不要再次触发真实发布，否则会复用同一 versionCode。
- **secrets 泄露或 keystore 泄露**：立即删除/轮换对应 environment secrets，检查 Actions 日志与 PR；若 keystore 或口令泄露，视为签名密钥泄露——用旧 key 发布一个迁移版本已不可靠，需要在新 keystore 下更换 applicationId（0059 包名切换后可配合新包名/新 key）或通知用户卸载重装，并把 `expected-cert-sha256.txt` 更新为新证书指纹（通过 PR 审核）。
- **版本回写提交异常**：`git log --oneline -- release/version.properties` 查看历史，只允许通过 revert/新提交修正，不对 `main` force push。

## 局限与说明

- 本次未实际上传 keystore，也没有在真实 Android build-tools 上跑过签名；已用 openssl/keytool 自签证书 + mock `apksigner`/`zipalign` 完成本地校验，并将在 PR checks 中跑 workspace dry-run 与单测。首次真实发布时请按"发布后验收"逐项确认（尤其 `apksigner sign` 对既有 debug 签名 APK 的重签结果与 `apksigner verify` 的 v2/v3 输出）。
- `publish` workflow 假定 `ubuntu-latest` 上 `sdkmanager` 可安装 `build-tools;35.0.0`；如果 runner 镜像变化导致 `sdkmanager` 不可用，日志会直接打印原因并失败。
- 仅覆盖 x64（`aurora-chrome-x64.apk` → `polydact-browser-x64.apk`）；arm64/其它目标与包名切换（0059）不在本次范围。

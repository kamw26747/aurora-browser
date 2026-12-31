# Aurora Browser / Polydact

基于 Chromium 的 Android 指纹浏览器：每个环境拥有独立的指纹配置、持久化 Profile 与开关清单，应用内嵌环境控制台，以单个 APK 交付。

- **应用名**：Polydact（包名 `com.polydact.browser`）
- **内核基线**：Chromium 162.0.8228.0 @ `b31e66e88d4469faff21e27111387f2879f31d89`（锁定在 [`kernel/CHROMIUM_VERSION`](kernel/CHROMIUM_VERSION)）
- **许可**：GPL-3.0-or-later；上游代码来源与分发义务见 [THIRD_PARTY.md](THIRD_PARTY.md)

> 当前开发分支为 `m/m2b-dual-slot`（M2b 双槽形态：单 APK、内嵌 `console-java/` 环境控制台、单进程多 Profile），默认分支 `main` 保留较早的单槽版本。补丁队列共 108 条（编号 `0001`~`0107`，其中 `0104` 已退休，见 [kernel/patches/README.md](kernel/patches/README.md)）。

## 仓库结构

| 路径 | 内容 |
|---|---|
| `kernel/patches/` | 内核补丁队列（`NNNN-<slug>.patch`，按文件名顺序由 `scripts/gn_gen.sh` 依次 `git am --3way`）；补丁清单与验证状态见 [kernel/patches/README.md](kernel/patches/README.md) |
| `kernel/aurora/fingerprint/` | 无第三方依赖的 C++17 指纹运行时核心（确定性噪声流、子密钥派生、一致性校验）及独立单测 |
| `kernel/aurora/java/` | 内核侧 Java 辅助类源码（编译进 Chromium Android 目标） |
| `kernel/args/` | `aurora_arm64.gn` / `aurora_x64.gn` 内核 GN 参数 |
| `kernel/CHROMIUM_VERSION` | 锁定的 Chromium revision，补丁上下文与 `tools/patches_check.py` 的检出基准 |
| `console-java/` | 随 APK 发布的原生环境控制台源码（`org.chromium.chrome.browser.aurora`，由 `scripts/gn_gen.sh` 复制进 Chromium 树） |
| `console-res/` | 控制台与应用的资源（图标、drawable、mipmap） |
| `console/` | 早期独立控制端 Kotlin/Compose 工程（`com.aurora.console`），保留作实现参考与单测对象；现行控制台为 `console-java/`（见 [console/README.md](console/README.md)） |
| `schema/` | 指纹配置 JSON Schema 与三套示例 Profile（`android-pixel8`、`android-tablet`、`desktop-windows`） |
| `scripts/` | 内核构建脚本：Chromium 拉取、`gn_gen.sh` 补丁应用与 GN 生成、分片编译与 ccache 接力、APK 打包 |
| `tools/` | 校验与回归工具，入口说明见 [tools/README.md](tools/README.md) |
| `release/` | Android 签名与发布流水线脚本、版本号与证书指纹登记（见 [release/README.md](release/README.md)） |
| `docs/` | 设计文档与归档记录，索引见 [docs/README.md](docs/README.md) |
| `.github/workflows/` | CI：`checks.yml`（轻量单测/静态检查/Schema）、`test-android.yml`（单 APK 控制台与模拟器冒烟）、`kernel-build.yml`（内核分段接力构建，arm64/x64）、`publish-android.yml`（签名发布）、`kernel-ccache-gc.yml`（缓存回收） |

## 文档索引

| 文档 | 内容 |
|---|---|
| [docs/01-调研报告.md](docs/01-调研报告.md) | 背景调研：指纹面、竞品与上游方案 |
| [docs/02-架构设计.md](docs/02-架构设计.md) | 模块边界、数据模型、补丁注入点与仓库结构约定 |
| [docs/03-内核构建流水线.md](docs/03-内核构建流水线.md) | 免费 Runner 上的 ccache 分段接力、分片策略与成本分析 |
| [docs/04-开源补丁移植评估.md](docs/04-开源补丁移植评估.md) | fingerprint-chromium / Cromite / ungoogled-chromium 补丁映射与移植结论 |
| [docs/05-移动端UI设计.md](docs/05-移动端UI设计.md) | 控制台界面设计；§9 记录原生 Java 控制台的落地现状 |
| [docs/archive/06-待办清单.md](docs/archive/06-待办清单.md) | 历史待办与缺口字典（归档） |
| [docs/archive/07-剩余路线图.md](docs/archive/07-剩余路线图.md) | R1~R6 分轮路线图与完成记录（归档） |
| [docs/archive/08-形态决策.md](docs/archive/08-形态决策.md) | 形态决策与 M2 执行记录（归档） |
| [kernel/patches/README.md](kernel/patches/README.md) | 补丁队列表格：每条补丁的改动、验证方式与状态 |
| [kernel/aurora/fingerprint/README.md](kernel/aurora/fingerprint/README.md) | 指纹运行时核心设计说明与单独编译命令 |
| [console/README.md](console/README.md) | 早期 Compose 控制端结构、开关清单与种子派生约定 |
| [tools/README.md](tools/README.md) | 校验工具、回归页与测试目录说明 |
| [tools/regression/README.md](tools/regression/README.md) | 实机指纹回归页（`aurora-report.html`、`r4-probe.html`、`smoke.html`）与采集脚本 |
| [release/README.md](release/README.md) | 签名密钥、证书指纹登记与发布流程 |

## 本地校验

离线校验入口（改动 `kernel/patches/`、`kernel/aurora/`、`tools/` 后先跑，秒级完成）：

```bash
tools/verify.sh fast        # patch_lint + fingerprint C++ 单测 + tools/tests 单测
tools/verify.sh full        # 追加 patches_check（联网拉取 Chromium 基线文件）
python3 tools/patch_lint.py # 仅补丁静态规则
```

控制台相关检查：

```bash
bash tools/console-smoke/console_ui_audit_asserts.sh   # 控制台 UI 审计断言（源码锚点）
# FieldSpecCheck：纯 JVM 单测，命令见 tools/console-smoke/FieldSpecCheck.java 文件头
```

CI 的 `checks.yml` 另外校验工作流 YAML（actionlint）、`schema/` 下 JSON Schema 与示例 Profile，以及 `console/` 的 Gradle JVM 单测与 lint。

## 构建与发布入口

- 内核构建由 `.github/workflows/kernel-build.yml`（`workflow_dispatch`）触发，入口脚本为 `scripts/fetch_chromium.sh`、`scripts/gn_gen.sh` 与分片编译脚本；参数在 `kernel/args/aurora_arm64.gn` 与 `kernel/args/aurora_x64.gn`。
- 单 APK 冒烟由 `.github/workflows/test-android.yml` 驱动，断言控件与流程位于该工作流及 `tools/console-smoke/`。
- 签名发布由 `.github/workflows/publish-android.yml` 调用 `release/publish_android.sh` 完成，配置步骤见 [release/README.md](release/README.md)。

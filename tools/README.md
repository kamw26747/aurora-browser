# tools/

离线校验、补丁检查、控制台冒烟与实机回归工具。构建流水线的入口路径（`tools/verify.sh`、`tools/patch_lint.py`、`tools/patches_check.py`、`tools/ccache_relay.py`、`tools/shard_targets.py`）被 `.github/workflows/` 与 `scripts/` 直接引用，移动或重命名前需同步更新引用。

| 路径 | 用途 |
|---|---|
| `verify.sh` | 统一验证入口：`fast` 跑 `patch_lint.py` + 指纹核心 C++ 单测 + `tools/tests` 单测；`full` 追加 `patches_check.py` |
| `patch_lint.py` | 补丁静态规则检查（历史编译坑规则化、README 与补丁集合一致性等） |
| `patches_check.py` | 联网按锁定 Chromium revision 拉取补丁触及的文件并顺序 `git am`，验证可应用性 |
| `ccache_relay.py` | ccache 分片上传/下载协议与校验，供 `scripts/` 与 `kernel-build.yml` 调用 |
| `shard_targets.py` | 内核编译目标分片计算，供分片构建脚本调用 |
| `console-smoke/` | 控制台冒烟：`console_ui_audit_asserts.sh`（源码锚点 UI 审计）、`FieldSpecCheck.java`（`AuroraFieldSpecs` 纯 JVM 单测）、`export_package_smoke.py`（出包校验） |
| `regression/` | 实机指纹回归页与采集/比对脚本，说明见 `regression/README.md` |
| `tests/` | Python `unittest` 用例，覆盖补丁 mbox 格式、补丁逻辑开关、ccache relay、发布流水线等，由 `verify.sh` 与 CI 执行 |

根目录不再放置测试页面：原 `smoke.html` 已归位到 `tools/regression/smoke.html`。

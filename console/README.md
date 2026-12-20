# Aurora Console(控制端骨架)

独立于 Chromium 内核的 Kotlin 应用,负责环境的增删改查、代理池、模板、审计,以及通过契约启动 Core。

## 现状(骨架)

- `MainActivity.kt`:用平台 API 程序化构建的极简界面(列表 / 新建示例环境 / 点击启动 Core)。
- `model/FingerprintProfile.kt`:与 `schema/fingerprint_profile.schema.json` 对齐的数据类,含 `toJson/fromJson`。
- `data/ProfileStore.kt`:每环境一个 JSON 文件,目录 0700(正式版替换 Room + SQLCipher)。
- `control/ControlClient.kt`:与 Core 的启动契约(Intent action/extras),阶段 1 替换为 AIDL。

## 未完成 / 下一步

- [ ] 未在 CI 构建(本仓库当前只对内核流水线与纯逻辑模块做自动校验);首次本地构建需 Android SDK 35 + JDK 17。
- [ ] Compose UI、模板选择器、一致性校验的前端提示(校验逻辑以内核 `ValidateCoherence` 为准)。
- [ ] 代理池与出口探测、地理对齐写回。
- [ ] KeystoreVault(种子与代理凭据)、环境导入导出加密包。
- [ ] 本地自动化 API 与 RPA 桥接。

构建(需本机 Android SDK):

```bash
cd console
gradle :app:assembleDebug
```

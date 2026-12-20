# Aurora Console(控制端)

独立于 Chromium 内核的 Kotlin 应用,负责环境的增删改查、代理池、模板、审计,以及通过契约启动 Core。
界面为 Compose + Material 3,设计见 [docs/05-移动端UI设计.md](../docs/05-移动端UI设计.md)。

## 结构

```
app/src/main/java/com/aurora/console/
├── MainActivity.kt            # 只做宿主:enableEdgeToEdge + setContent
├── ui/
│   ├── AuroraApp.kt           # 显式返回栈 + 4 个目标的 when 分发
│   ├── ProfileListScreen.kt   # S1 列表:搜索/筛选/多选批量/模板选择/空态
│   ├── ProfileDetailScreen.kt # S2 详情:分组信息、校验问题、启动
│   ├── ProfileEditorScreen.kt # S3 新建/编辑:模板条、字段校验、未保存确认
│   ├── SettingsScreen.kt      # S4 设置:内核/存储/关于
│   ├── Templates.kt           # 3 个模板(与 schema/profiles 同值)+ envId 生成
│   ├── components/Common.kt   # SectionCard/InfoRow/StatusPill/TagChip/Banner/ConfirmDialog/LabeledField
│   └── theme/Theme.kt         # 色板/字阶/形状 + StatusColors
├── model/FingerprintProfile.kt # 与 schema/fingerprint_profile.schema.json 对齐,含 toJson/fromJson
├── data/ProfileStore.kt        # 每环境一个 JSON 文件,0700(正式版替换 Room + SQLCipher)
└── control/ControlClient.kt    # 与 Core 的启动契约(Intent action/extras),阶段 1 替换为 AIDL
```

## 构建(已验证)

需要一个 Android SDK(platform 35 + build-tools 35)和 JDK 17+:

```bash
cd console
./gradlew :app:assembleDebug        # → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug
```

实测(2026-12-20,JDK 20 + Android SDK 35 + Gradle 8.11.1 + AGP 8.7.2):

| 项 | 结果 |
|---|---|
| `:app:assembleDebug` | **BUILD SUCCESSFUL**,产出 `app-debug.apk` 24MB(debug 含 Compose tooling) |
| APK 清单 | `package=com.aurora.console`,versionName 0.2.0,minSdk 29 / target 35 |
| 环境坑 | 沙箱里 `/root/.gradle/init.gradle` 本身是坏脚本(`url https://…` 无引号),用 `gradle -g <空目录>` 绕开;工程侧只需补 `gradle.properties` 的 `android.useAndroidX=true`(骨架期没用 AndroidX,所以之前缺这个文件) |
| 未验证 | **未在真机/模拟器运行过**(沙箱无 emulator),交互与视觉需人工过一遍;CI 也不构建 Android |

## 未完成 / 下一步

- [x] Compose UI:列表 / 详情 / 编辑 / 设置 + 模板选择 + 未保存确认
- [ ] 真机验证与交互打磨(折叠屏/平板横向、200% 字号实际观感)
- [ ] Core 回传的 `issues` 接到详情页的"校验阻断"态(现在固定传 `emptyList()`)
- [ ] 代理池页面与出口探测、`geo_align` 写回
- [ ] 编辑器的媒体(摄像头/麦克风)与噪声幅度细项
- [ ] KeystoreVault(种子与代理凭据)、环境导入导出加密包
- [ ] AIDL 绑定替换 Intent 壳;`onProfileEvent` 驱动运行状态圆点
- [ ] 本地自动化 API 与 RPA 桥接

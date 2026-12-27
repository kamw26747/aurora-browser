# Aurora Console(控制端)

M2 单 APK 形态的管理台源码在仓库根目录 `console-java/`(包名 `org.chromium.chrome.browser.aurora`,由 `scripts/gn_gen.sh` 编入内核 APK,随 `com.polydact.browser` 一起安装)。
本目录的 Kotlin 应用是早期独立控制端(`com.aurora.console`)的实现与参考,其旧双包启动协议(旧 extras / `STOP_ENV`)已被单 APK 管理台取代。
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
├── data/ProfileStore.kt        # 每环境一个 JSON 文件,0700;保存/删除时联动写清单(正式版替换 Room + SQLCipher)
├── env/
│   ├── AuroraEnvPaths.kt       # <filesDir>/AuroraEnvs/<envId>/aurora-env.switches 路径契约 + envId 校验
│   ├── EnvSwitches.kt          # Profile -> 逐行开关清单(纯函数,对齐内核白名单 18+1;含 form-factors/webrtc-policy)
│   └── EnvWriter.kt            # 派生环境种子 -> 渲染 -> 原子写(temp+rename,0700/0600)
├── seed/EnvSeed.kt             # HMAC-SHA256(master, "aurora:v1:env|"+envId) -> 64 hex(纯函数)
├── vault/MasterSeedVault.kt    # 32B 主种子,Android Keystore AES-256-GCM 包裹后落盘(备选:重新生成)
├── control/ControlClient.kt    # 与 Core 的启动契约(Intent action/extras),阶段 1 替换为 AIDL
└── control/ShellLauncher.kt    # 启动桥:优先 Aurora Chrome(M2a 单槽),回退 Content Shell;注入 aurora.envId/envSwitches(+commandLineArgs)
```

## 开关清单与种子派生

内核只读 `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches`(逐行 `--name=value`,白名单在
`content/browser/renderer_host/aurora_env_switches.cc`)。Console 侧:

- **种子两级派生**:主种子 32B 随机只存 Keystore 包裹的 Vault(`vault/master_seed.bin`,
  `[ver=1][12B IV][AES-GCM 密文]`);写进 `--fingerprint=` 的是
  `HMAC-SHA256(master, "aurora:v1:env|" + envId)` 的 64 位 hex —— 环境级派生值,不是主种子,
  JSON 里仍只有 `seed_ref`。
- **屏幕字段换算**:Profile 的 `screen.width/height` 是物理像素,内核 0018 要 CSS px,写出时
  除以 dpr 四舍五入(Pixel 8 Pro 1344×2992@3x → 448×997)。
- **平台版本规范化**:Android/macOS/Linux 补成三段(`15` → `15.0.0`);Windows `10`/`11` 映射到
  UA-CH 的 UniversalApiContract 版本 `19.0.0`。
- **形态位**:`android_phone` → `--fingerprint-form-factors=mobile`、`android_tablet` → `tablet`、
  `desktop_emulated` → `desktop`(内核 0018b:同时决定 `Sec-CH-UA-Form-Factors` 与 `Sec-CH-UA-Mobile`)。
- **WebRTC 策略**:`network.webrtc_policy` 原样写出 `--fingerprint-webrtc-policy=...`(内核 0019;schema 三个取值
  加 `relay`;空串按 `default`)。
- **噪声启停**:0011~0016 以 `--fingerprint` + `--disable-spoofing=<面>` 为准,Console 把关掉的
  面写成逗号列表(如 `--disable-spoofing=canvas,gpu,audio,sensors`),同时仍写上游三个
  `--fingerprinting-*-noise` flag 保持一致;值里的换行/制表符会被清洗,防止注入额外开关行。

## 构建(已验证)

需要一个 Android SDK(platform 35 + build-tools 35)和 JDK 17+:

```bash
cd console
./gradlew :app:assembleDebug        # → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug
./gradlew :app:testDebugUnitTest    # JVM 单测(清单渲染 10 项 + 种子派生 5 项)
```

实测(2026-12-20,JDK 20 + Android SDK 35 + Gradle 8.11.1 + AGP 8.7.2):

| 项 | 结果 |
|---|---|
| `:app:assembleDebug` | **BUILD SUCCESSFUL**,产出 `app-debug.apk` 24MB(debug 含 Compose tooling) |
| APK 清单 | `package=com.aurora.console`,versionName 0.2.0,minSdk 29 / target 35 |
| 环境坑 | 沙箱里 `/root/.gradle/init.gradle` 本身是坏脚本(`url https://…` 无引号),用 `gradle -g <空目录>` 绕开;工程侧只需补 `gradle.properties` 的 `android.useAndroidX=true`(骨架期没用 AndroidX,所以之前缺这个文件) |
| 未验证 | **未在真机/模拟器运行过**(沙箱无 emulator),交互与视觉需人工过一遍;CI 也不构建 Android |
| `:app:testDebugUnitTest` | **BUILD SUCCESSFUL**(2026-12-20,`gradle -g /tmp/gh`):`EnvSwitchesTest` 10 项 + `EnvSeedTest` 5 项全绿;`:app:assembleDebug` + `:app:lintDebug` 同步通过,APK 24.6MB |

## 未完成 / 下一步

- [x] Compose UI:列表 / 详情 / 编辑 / 设置 + 模板选择 + 未保存确认
- [ ] 真机验证与交互打磨(折叠屏/平板横向、200% 字号实际观感)
- [ ] Core 回传的 `issues` 接到详情页的"校验阻断"态(现在固定传 `emptyList()`)
- [ ] 代理池页面与出口探测、`geo_align` 写回
- [ ] 编辑器的媒体(摄像头/麦克风)与噪声幅度细项
- [x] 写 `aurora-env.switches`:字段映射 + `--disable-spoofing` 面列表 + `--fingerprint-webrtc-policy` + 原子写(单测 10 项);`AuroraEnvs/<envId>/` 目录契约
- [x] 种子派生 `HMAC-SHA256(master, env|envId)` + Keystore AES-GCM Vault(主种子不落明文;单测含 RFC 4231 向量)
- [ ] 真机验证 Keystore 路径(AES-GCM 包裹/解密失败重建)与内核读清单联动(沙箱无设备)
- [ ] KeystoreVault 代理凭据部分、环境导入导出加密包
- [ ] AIDL 绑定替换 Intent 壳;`onProfileEvent` 驱动运行状态圆点
- [ ] 本地自动化 API 与 RPA 桥接

## 单 APK 内置管理台(M2 现状)

单 APK 只安装一个 `aurora-chrome-<arch>.apk`(包名 `com.polydact.browser`):

- 唯一 LAUNCHER 是内置管理台 `org.chromium.chrome.browser.aurora.AuroraConsoleActivity`
  (`android:process=":aurora_console"`、`exported=true`),界面由仓库根目录 `console-java/` 编译进内核;
- 浏览器窗口 `ChromeTabbedActivity` 与别名 `com.google.android.apps.chrome.Main` 均 `exported=false`,
  外部 App / adb 不能带旧 extras 或 `commandLineArgs` 直接启动内核;
- 管理台写自己的 `profiles/<envId>.json`、`AuroraEnvs/registry.json` 与内核运行期唯一读取的
  `AuroraProfiles/<envId>/aurora-env.switches`;打开/聚焦/关闭只通过同包私有通道完成:
  1. 原子写 `<filesDir>/aurora/pending_env.json`:
     `{version:1, requestId, action:"open"|"focus"|"close", envId, url?, requestedAt, source:"aurora_console"}`;
     `envId` 必须是 `env_` + 26 位 Crockford Base32(`[0-9A-HJKMNP-TV-Z]`);
  2. 用不带任何 extras 的 `Intent(ACTION_VIEW)` 显式唤醒同包 `ChromeTabbedActivity`;
  3. 内核读后即删 `pending_env.json`,按 `action` 冷启 open / 刷新 focus / 收尾 close;
- 旧路径 `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches` 只在启动前作只读兜底:
  内核首开环境且新路径不存在时一次性迁移到 `<filesDir>/AuroraProfiles/<envId>/aurora-env.switches`,
  之后只读新路径、不再比较旧文件;管理台编辑环境也只更新新路径;
- 内核写 `<filesDir>/aurora/status/<envId>.json`(`version/envId/pid/running/state/windowCount/updatedAt/lastError`,
  以及 `bootId`、`bootstrap{ok,switchCount,proxyConfigured,at}` 与 `selfTest{reported,result?,ok?,detail?,at?}`);
- 管理台读状态不只看 `running:true`:校验 `pid` 在 `/proc` 存活且非僵尸,状态带 `bootId` 时校验与本次开机一致
  (管理台读取 `/proc/sys/kernel/random/boot_id` 按 256 字节上限读到 EOF 再 trim,不依赖 procfs 恒为 0 的 `st_size`);
  `windowCount` 在单窗口模型下恒为 `running?1:0`;只有 `selfTest.reported==true` 才算自检已回报;
- 删除环境要求先关闭(运行中的卡片会提示先点「关闭」),确认删除后同步清理 registry、profile JSON、
  `AuroraEnvs/<envId>`、`AuroraProfiles/<envId>` 与状态文件;内核冷启时按 registry 再兜底清理孤儿目录/状态。

旧路径 `AuroraEnvs/<envId>/aurora-env.switches` 仅保留给迁移前兼容,管理台不再写入。
旧双包协议(外部 `com.aurora.console`、`aurora.envId`/`aurora.envSwitches` extras、
`commandLineArgs`、`org.aurora.action.STOP_ENV`、`org.aurora.action.ENV_SWITCH_KILLED` 广播)已删除,不要再使用。

## 校验

单 APK 管理台 Java 源码可用 JDK 17 + Android SDK `android.jar` 做最小编译检查(无 Android 构建产物):

```bash
javac -encoding UTF-8 -cp "$ANDROID_HOME/platforms/android-34/android.jar" -d /tmp/console-java-classes console-java/*.java
```

GitHub Actions 的 `.github/workflows/test-android.yml` 会在 `console-java-compile` job 跑同一检查,
并用单个 `aurora-chrome-<arch>.apk` 在 API 34 模拟器跑单 APK 管理台流程(M1 UI + M2 控制面/锁定断言,
含暖进程 `!sAuroraEnvApplied` 时管理台 open 触发 0067 守卫重新拉起并应用环境的真实设备用例)。

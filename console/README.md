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

## 启动桥(无 adb 启动内核)

手机上没有 adb/root 时,用 Console 按环境启动内核(`0.4.0` 起 main 主线为 **Aurora Chrome**):

1. 装 Console(`aurora-console-debug.apk`)与内核包 `aurora-chrome-<arch>.apk`(`org.chromium.chrome`,
   含 Aurora 标记);回退形态 `aurora-core-<arch>.apk`(`org.chromium.content_shell_apk`)仍兼容;
2. Console 里新建/编辑环境 → 保存(`ProfileStore.save` 会把清单写进 Console 自己的
   `files/AuroraEnvs/<envId>/aurora-env.switches`);
3. 点「启动环境」→ `ControlClient.launch()` 发现未装 Core → `ShellLauncher.launch()`:
   - 优先检测带 `AuroraChrome` 标记的 Chrome(扫描 APK `classes*.dex`,按更新时间+大小缓存),
     没有才回退 Content Shell(0.3.8 行为保留);
   - **Aurora Chrome(0040~0046,单槽)**:`EnvWriter.write(profile)` 重写清单 →
     `Intent(ACTION_VIEW)` 显式指向 `org.chromium.chrome.browser.ChromeTabbedActivity`,传
     - `aurora.envId` / `aurora.envSwitches`(内核 0040 写自己的副本、`--user-data-dir=<envId>/profile`、`--disable-fre`,`--disable-*` 遥测默认关);
     - `commandLineArgs`(仅一次性开关:假媒体自测等,0043);
     - 换环境:Android 14+ 禁止跨包 `killBackgroundProcesses`,由内核 0044 守卫在旧进程收到新 envId
       时广播 `org.aurora.action.ENV_SWITCH_KILLED` 后自杀,Console 动态接收器延迟 700ms 冷启新环境
       (旧进程已退出时首次启动直接成功,不重复启动);
     - 同环境带一次性开关:先发 `org.aurora.action.STOP_ENV` 结束旧进程再冷启;
     - 停止:发 `STOP_ENV`,内核 `finishAndRemoveTask` + 杀进程(0044),进程已死时冷启动 STOP_ENV 只结束任务不杀进程,避免系统重试循环(0046);标签会话/缩略图按环境隔离(0045)。
   - **Content Shell(0034~0039 回退形态,双槽)**:保留原逻辑 ——
   - `killBackgroundProcesses("org.chromium.content_shell_apk")`:Content Shell 是 `singleTask`
     且 `CommandLine` 进程内只初始化一次,不杀进程切环境不会生效;
   - `Intent(ACTION_VIEW)` 显式指向 `ContentShellActivity`/`AuroraEnv<slot>Activity`,传 3 个 extra:
     - `aurora.envId`(环境 ID)、`aurora.envSwitches`(清单逐行解析出的 `String[]`);
     - `commandLineArgs`(同值 `String[]`,兼容未含 0030 的旧内核/M1 形态);
     并 `NEW_TASK | CLEAR_TASK`,data 默认 `about:blank`;
4. **含 0030 的内核**(R2 起):`ContentShellActivity` 把 `aurora.envSwitches` 写到**内核自己**的
   `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches`,并追加
   `--user-data-dir=<filesDir>/AuroraEnvs/<envId>/profile` —— 每个环境独立持久 Profile
   (Cookie/LocalStorage/IndexedDB/缓存互不可见),0003/0004b 的清单通道在浏览器进程与渲染进程
   同时生效(0020/0021/0027 不再依赖命令行回退);
5. Content Shell 打开后即可在地址栏输入要访问的页面(或 `file://` 回归页)验证该环境指纹。

限制:这条桥只服务 `content_shell_apk` 形态(单环境顺序切换:切环境前杀后台内核进程;
**不支持两个环境同时存活**,那是 R3/正式 Core 的活。也不提供"清空某环境数据"入口 ——
内核私有目录 Console 无权删除,需要内核侧后续加 reset extra)。正式 Core(M2:同签名 AIDL、
多 Profile 并行)仍待 Core 壳落地。

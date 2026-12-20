# 内核补丁队列(v2:已落地 3 条,后续按能力编号)

> 路线(见 docs/04):以移植 [fingerprint-chromium](https://github.com/adryfish/fingerprint-chromium) 的
> 18 条(BSD-3)为主,缺口取 Cromite(GPL-3,本项目整体已 GPL-3.0),剩余自研。
> 本文件是**实际队列**;每条落地后在这里改状态。

## 维护规则

1. **一个能力一个补丁**,文件名 `NNNN-<slug>.patch`,`git format-patch` 生成,`scripts/gn_gen.sh` 按文件名顺序 `git am --3way`。
2. **幂等**:`gn_gen.sh` 先试 `git apply --reverse --check`(改动已在树里)再比对解码后的 Subject。不要用 `sed` 抠 `Subject:`——长主题会折行、中文会被 RFC2047 编码。
3. **不扩结构**:`0001`/`0002` 已经打通"开关定义 → 透传 → 按环境追加";之后所有补丁只做"读开关 + 改返回值",不再改公共结构体。这是把 rebase 冲突面压住的关键。
4. 每个补丁写清"注入点 / 依赖字段 / 怎么验证";不夹带无关格式化。
5. 基线固定在 `kernel/CHROMIUM_VERSION`(`b31e66e` = 162.0.8228.0);升级主线后逐条 `git am --3way` 重放。
6. 每条合入前必须过 `tools/patches_check.py`(只取补丁触及的文件,`git am` 重放;CI 的 `patches` job 跑同一脚本)。

## 已落地

| # | 文件 | 改动 | 验证 |
|---|---|---|---|
| 0001 | `0001-add-ungoogled-switch-component.patch` | 新增 `components/ungoogled/{BUILD.gn,ungoogled_switches.h,ungoogled_switches.cc}`:3 个 ungoogled 开关 + 12 个 `--fingerprint-*` 开关。保留上游路径,13 条上游补丁可零改名移植 | 纯新增文件,任意 revision 可应用 |
| 0002 | `0002-propagate-switches-and-link-component.patch` | `render_process_host_impl.cc` 的 `kSwitchNames` 加 15 个开关(0004 增至 16)(插入点在条件编译块外,Android 生效);`content/browser/BUILD.gn` 加 `//components/ungoogled` 依赖(否则 component 的 `.cc` 没人依赖、不编译、链接缺符号) | `patches_check` 通过;插入点按基线逐行核对 |
| 0003 | `0003-per-env-renderer-switches.patch` | 新增 `content/browser/renderer_host/aurora_env_switches.{h,cc}`;在 `AppendRendererCommandLine` 里按本 renderer 所属 `StoragePartition::GetPath()` 向上找 `aurora-env.switches`,把其中开关追加到该渲染进程命令行。白名单只收这 15 个名字(0004 补到 16),超过 16KB 拒读 | `patches_check` 通过;待下一轮 stage 编过 |
| 0004 | `0004-user-agent-client-hints.patch` | 移植上游 `002`:新增 `components/ungoogled/fingerprint_{data,seed}.{h,cc}`(版本池刷新到 162 + Android 平台池 + FNV 种子选池,替代上游十进制 int 种子);`user_agent_metadata.{h,cc}` 里实现 `UpdateUserAgentMetadataFingerprint` / `GetUserAgentFingerprintBrandInfo`;`user_agent_utils.cc` 覆盖 UA 串平台与品牌后缀(含 Android 宿主仿真桌面时去掉 `Mobile`);`navigator.cc`/`navigator_base.cc` 覆盖 `navigator.platform`;`navigator_ua.cc`/`frame_fetch_context.cc`/`client_hints.cc` 三处调用点;新开关 `--fingerprint-device-model`(0001/0002/0003 各一行,共 16 个);blink/embedder_support/content 的 BUILD.gn 依赖与 DEPS 放行 | `patches_check` 4 条顺序重放通过;`SeedSelect` 与元数据覆盖在 mock base 上用 g++ 编译断言通过(android / windows+edge / 无开关) |
| 0005 | `0005-timezone-per-env.patch` | 移植上游 `018`(162 基线无冲突,但只取语义未照抄实现):`core/timezone/timezone_controller.cc` 里 ① `GetCurrentTimezoneId()` 返回开关值(构造时 `host_timezone_id_` 落成环境时区,`SetTimeZoneOverride`/`ClearTimeZoneOverride` 语义不变);② `Init()` 里 `SetIcuTimeZoneAndNotifyV8(开关值)`(换 ICU 默认时区 + 刷新 V8 DateCache/Worker);③ `OnTimeZoneChange()` 里忽略宿主下发的真机时区。ICU 未知 id 用探针判合法性,非法值按未设置处理 | `patches_check` 5 条顺序重放通过;待真实编译 |
| 0006 | `0006-automation-signals.patch` | 移植上游 `009`+`010`(162 基线 `git apply` 无冲突原样落上):`Navigator::webdriver()` 去掉 `AutomationControlledEnabled()` 短路(只留 `probe::ApplyAutomationOverride` 结果);`headless` 的 `kHeadlessProductName` 由 `HeadlessChrome` 改 `Chrome`。上游 `007`(Element 加非标准 `fakeShadowRoot`)**暂不采用**:新增可被特征枚举的 JS 表面,收益不抵暴露风险 | `patches_check` 7 条顺序重放通过 |
| 0007 | `0007-hardware-and-memory.patch` | 移植上游 `005`+`021` 合并: `hardwareConcurrency()` 显式开关优先(`base::StringToUint`,非法值按未设置),否则按种子从 `{4,6,8,10,12,16,24}` 选(标签 `hw:concurrency`);`deviceMemory()` 按种子从 `{8,16,32}` 选(标签 `hw:device-memory`)。**改了上游的种子解析**:`std::stoull(十六进制种子)` 会抛 `std::invalid_argument` 崩渲染进程,统一换 `SeedSelect`;`core/DEPS` 放行 `+base/strings/string_number_conversions.h` | `patches_check` 通过;种子选池同 0004 的 mock 单测 |

### `aurora-env.switches`(环境开关清单,0003 的输入)

```
# 每行一个开关,# 开头为注释;放在该环境的 Profile 目录下
--fingerprint=<由 seed 派生的 32 hex 字符,不写种子本身>
--fingerprint-platform=android
--fingerprint-platform-version=15.0.0
--fingerprint-brand=chrome
--fingerprint-brand-version=162.0.8228.0
--fingerprint-device-model=Pixel 8 Pro
--fingerprint-screen-width=412
--fingerprint-screen-height=915
--fingerprint-device-scale-factor=2.625
--fingerprint-hardware-concurrency=8
--timezone=Asia/Shanghai
--timezone=Asia/Shanghai
--fingerprinting-canvas-image-data-noise
--fingerprinting-canvas-measuretext-noise
--fingerprinting-client-rects-noise
```

- **谁来写**:Console/Core 的 Java 层在创建或修改环境时生成,内核只读。格式故意用"逐行开关"而不是 JSON:内核侧不需要 JSON 解析器,语义集中在 Console 一处。
- **brand 取值**:`chrome` / `edge` / `opera` / `vivaldi`(上游语义)。Android 上用 `chrome`(UA-CH 里的显示名本来就是 `Google Chrome`);不写种子本身、只写派生 hex 是为了命令行/`ps` 不泄露主种子。
- **为什么后写覆盖先写**:`base::CommandLine` 同名开关是 map 赋值。`0002` 的全局透传因此退化成"默认值",环境清单是"该环境的真实值"。
- **为什么要有白名单**:能写 Profile 目录就能写这个文件,若不筛名字,等于能往渲染进程塞 `--no-sandbox`。

## 下一步队列

**2026-12-20 重排**:旧的 0006~0023 编号作废(以本表为准)。重排的原因是把 14 条
上游补丁先整批试打了一遍(见下"批量试打结果"),按"能自动落的先落、有依赖的排在
依赖之后、要人工修的往后放"排。

| # | Slug | 上游来源 | 注入点 | 依赖字段 | 状态 / 要改什么 |
|---|---|---|---|---|---|
| 0004b | `ua-browser-side-env` | 自研(补 0004 缺口) | 按 `BrowserContext`/`StoragePartition` 路径读环境清单:导航请求头(`client_hints.cc`)、WebContents 级 UA 串 / UA-CH 覆盖(与 0020 同机制) | 品牌/版本/platform/机型(浏览器进程侧) | 待做 |
| 0008 | `webgl-gpu-info` | 011(122KB) | `webgl_rendering_context_base.cc`、`webgl2_rendering_context_base.cc`、新增 `webgl_fingerprint.{h,cc}`、`components/ungoogled/webgl_config_data.h` | gpu | 自动打上(`-F3`),但三处要改:① `StringToUint64(种子)` → `SeedSelect`,否则恒选 config[0];② fuzz 把 `GL_VENDOR` 分支的指纹块插到了 `return` 之后(死代码),要挪回 `return` 前;③ `platform=android` 目前直接 `return nullptr`(只有 windows/macos 配置表)→ 要么补 Android GPU 配置池,要么先接受"Android 人格不伪装 GPU"(缺口) |
| 0009 | `webgl-read-pixels` | 016 | 同上 | 种子 | 自动打上(`-F3`),依赖 0008(include 其头)与 0011(`ShuffleSubchannelColorData`) |
| 0010 | `webgl-getparameter-timing` | 020 | `webgl_fingerprint.{h,cc}` + `webgl_rendering_context_base.cc` | 种子 | 自动打上(`-F3`),依赖 0008;需过一遍种子用法 |
| 0011 | `canvas-base-noise` | Cromite `Multiple-fingerprinting-mitigations`(GPL-3,自研适配) | `static_bitmap_image.{h,cc}`、`image_data_buffer.cc`、`base_rendering_context_2d.cc`、`canvas_async_blob_creator.cc`、`runtime_enabled_features.json5` 等 | 种子 | **新增**:上游 `012` 假定 148 树里已有 Bromite 的 `ShuffleSubchannelColorData(const void*, const SkImageInfo&, int, int)`,我们基线没有;Cromite 那份签名是 `(const SkPixmap&, int, int)`,要按 162 基线重写成上游 012/013/016 认的签名 |
| 0012 | `canvas-image-data` | 012 | `base_rendering_context_2d.cc`、`image_data_buffer.cc`、`static_bitmap_image.cc` | 种子 | 6 个 hunk 冲突;依赖 0011 |
| 0013 | `canvas-to-data-url` | 013 | `html_canvas_element.cc` | 种子 | 自动打上(`-F3`);依赖 0011 的函数签名 |
| 0014 | `canvas-measure-text` | 015 | `base_rendering_context_2d.cc` | 种子 | 1 个 hunk 冲突;依赖 0012(同一函数上游改两次) |
| 0015 | `client-rects` | 014 | `document.cc`、`element.{cc,h}`、`range.cc`、`quad_f.{cc,h}` | 种子 | 5 个 hunk 冲突(`element.*` 那部分与 007 相关,而 007 暂不采用 → 只取 DOMRect/QuadF 侧) |
| 0016 | `audio` | 003 | `offline_audio_context.cc` | 种子 | 2 个 hunk 冲突 |
| 0017 | `fonts` | 006(或 Cromite Android 字体补丁) | `font_cache.cc` / `font_cache_android.cc` | fonts | 1 个 hunk 冲突 |
| 0018 | `screen-and-viewport` | 自研(上游只定义开关无消费点) | `core/frame/screen.cc`、`window.cc`、`visual_viewport.cc` | 分辨率/DPR/orientation | 待做 |
| 0019 | `webrtc-leak-guard` | Cromite `webRTC-do-not-expose-local-IP-addresses` | `content/browser/media/webrtc/*`、`peerconnection/*` | 策略/代理 | 待做 |
| 0020 | `per-profile-network` | 自研 + Cromite `DoH-improvements` | `network_context_impl.cc`、`net/proxy_resolution/*` | 代理/DoH/QUIC | 待做 |
| 0021 | `media-devices` | 自研 | `modules/mediastream/media_devices.cc`、`content/browser/renderer_host/media/*` | media.* | 待做 |
| 0022 | `sensors` | 自研 | `modules/sensors/*`、`device_orientation/*` | 种子 | 待做 |
| 0023 | `telemetry-off` | ungoogled core 选摘 | `chrome/browser/*`、组件开关 | — | 待做 |
| 0024 | `tls-http2-coherence` | 自研(高风险) | `net/spdy/*`、`net/http/*` | 版本 | 待做 |

### 批量试打结果(14 条上游补丁 × 162.0.8228.0,在 0001~0005 之上)

做法:每条上游补丁**各自**在干净树上试 `git apply`(精确),不行再用 GNU
`patch -F3`(容许 3 行模糊);能打上的就留下,统计落不下的 hunk。

| 结果 | 上游补丁 |
|---|---|
| `git apply` 精确落上(4) | 005、009、010、021(已合入为 0006/0007) |
| 需 `-F3` 模糊才落上(5) | 007、011、013、016、020 |
| 落不下(5) | 003(2 hunk)、006(1)、012(6)、014(5)、015(1) |

**"能打上"不等于"能用"**,逐条看下来三类问题:

1. **种子模型**(系统性,已在前两条合入时改掉):`std::stoull(--fingerprint)` 在
   我们的 32 位 hex 种子下**抛异常崩渲染进程**(005×2 / 021),`StringToUint64`
   静默得 0 恒选第一项(011)。凡是按十进制取模选池的地方都要换 `SeedSelect`。
2. **-F3 落点错位**:011 的 `GL_VENDOR` 分支被插到 `return` 之后(死代码);模糊匹配
   在 162 基线改过的函数里会挑错锚点,这类必须人眼过 diff。
3. **隐藏依赖**:012 家族(012/013/015/016)依赖 Bromite 的 `ShuffleSubchannelColorData`
   底座,上游 148 树里有、我们 162 基线没有 → 先补 0011。

## 已知缺口(0004 收尾后仍存在,按编号记)

| 缺口 | 现象 | 归口 |
|---|---|---|
| 浏览器进程读不到 per-env 开关 | 0003 只把 `aurora-env.switches` 追加到**渲染进程**命令行;浏览器进程里 `client_hints.cc`(导航请求头 `Sec-CH-UA-*`)、`WebContents` 级 UA 串仍读浏览器进程命令行,per-env 下是空转(不产生错误值,但也不伪装)。Android 上 JS 的 `navigator.userAgent` 也来源于浏览器进程下发的 UA 串 | 0004b(与 0019 的 per-profile 网络同机制:按 `BrowserContext::GetPath()` 读清单) |
| Android 平板 `mobile` 位 | `platform=android` 时 `metadata->mobile` 固定为 `true`;平板人格(默认请求桌面版)应可为 `false`,需要单独的形态位 | 0004b 或 0017(屏幕/视口) |
| `form_factors` | 未覆盖(UA-CH 的 `Sec-CH-UA-Form-Factors`) | 0017 |
| 只改时区不改时钟 | `--timezone` 只换 ICU 默认时区;`Date.now()` / `performance.now()` 仍是真实 UTC 时间,不改时钟偏移与时间加速 | 不做(指纹面只要求时区一致) |
| WebGL 配置表只覆盖桌面 | 上游 011 的 `webgl_config_data.h` 只有 windows/macos 机型,`platform=android` 时 `GetActiveWebGLConfig()` 返回 nullptr(不伪装 `UNMASKED_VENDOR/RENDERER_WEBGL` 等) | 0008 补 Android 配置池(Adreno/Mali)或另立 0008b |
| 闭影子根 | 上游 007 的 `fakeShadowRoot` 未采用,闭模式 `attachShadow` 的 root 仍拿不到 | 不做(不做增表面的补丁) |
| 版本池是静态表 | `fingerprint_data.h` 里 Chromium/Edge/Android 版本号随基线手动刷新 | 升内核时随 `CHROMIUM_VERSION` 一起改 |

## 验证方式

- **纯逻辑**:`kernel/aurora/fingerprint/` 的 C++ 单测(派生、噪声、6 条一致性规则)在 `checks` 里跑。
- **能不能打上**:`tools/patches_check.py`(十几秒,不用 4 小时编译),`checks` 的 `patches` job。
- **设备侧回归页**(M1 之后):同环境两次启动读数哈希一致;主线程 / Worker / iframe 三处一致;JS 的 UA-CH 与抓包一致;`Function.prototype.toString` 仍是 native;`Object.getOwnPropertyNames` 集合与原生一致。

## 当前状态

- [x] 补丁框架 `scripts/gn_gen.sh` / `tools/patches_check.py`(CI `patches` job)
- [x] 指纹核心 `kernel/aurora/fingerprint/`(65569 项断言通过,尚未接进 GN)
- [x] 0001 开关组件、0002 透传 + 依赖、0003 按环境追加
- [x] 0004 UA/UA-CH(渲染进程侧:UA-CH、navigator.platform、UA 串品牌/平台;上游 002 适配 162 基线 + 种子模型 + Android)
- [ ] 0004b 浏览器进程侧按 BrowserContext 注入(导航请求头与 WebContents 级 UA,见下"已知缺口")
- [x] 0005 时区(per-env,`--timezone`;上游 018 语义,实现改为 `Init()` 装一次 + 忽略宿主变更,不破坏 DevTools override)
- [x] 0006 自动化信号(webdriver / headless UA)、0007 硬件并发与设备内存(种子选池)
- [ ] 0008~0010 WebGL 三条(0008 要改种子 + 修 fuzz 落点 + 补 Android GPU 配置)
- [ ] 0011~0017 canvas 家族(先补 0011 Bromite/Cromite 噪声底座,再落 012/013/014/015/003/006)
- [ ] 0018~0022 自研缺口(屏幕、WebRTC、网络、媒体设备、传感器)
- [ ] 0023 摘 ungoogled core(去遥测)

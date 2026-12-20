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
| 0002 | `0002-propagate-switches-and-link-component.patch` | `render_process_host_impl.cc` 的 `kSwitchNames` 加 15 个开关(插入点在条件编译块外,Android 生效);`content/browser/BUILD.gn` 加 `//components/ungoogled` 依赖(否则 component 的 `.cc` 没人依赖、不编译、链接缺符号) | `patches_check` 通过;插入点按基线逐行核对 |
| 0003 | `0003-per-env-renderer-switches.patch` | 新增 `content/browser/renderer_host/aurora_env_switches.{h,cc}`;在 `AppendRendererCommandLine` 里按本 renderer 所属 `StoragePartition::GetPath()` 向上找 `aurora-env.switches`,把其中开关追加到该渲染进程命令行。白名单只收这 15 个名字,超过 16KB 拒读 | `patches_check` 通过;待下一轮 stage 编过 |

### `aurora-env.switches`(环境开关清单,0003 的输入)

```
# 每行一个开关,# 开头为注释;放在该环境的 Profile 目录下
--fingerprint=<由 seed 派生的 32 hex 字符,不写种子本身>
--fingerprint-platform=android
--fingerprint-platform-version=15.0.0
--fingerprint-brand=Android
--fingerprint-brand-version=162.0.8228.0
--fingerprint-screen-width=412
--fingerprint-screen-height=915
--fingerprint-device-scale-factor=2.625
--fingerprint-hardware-concurrency=8
--timezone=Asia/Shanghai
--fingerprinting-canvas-image-data-noise
--fingerprinting-canvas-measuretext-noise
--fingerprinting-client-rects-noise
```

- **谁来写**:Console/Core 的 Java 层在创建或修改环境时生成,内核只读。格式故意用"逐行开关"而不是 JSON:内核侧不需要 JSON 解析器,语义集中在 Console 一处。
- **为什么后写覆盖先写**:`base::CommandLine` 同名开关是 map 赋值。`0002` 的全局透传因此退化成"默认值",环境清单是"该环境的真实值"。
- **为什么要有白名单**:能写 Profile 目录就能写这个文件,若不筛名字,等于能往渲染进程塞 `--no-sandbox`。

## 下一步队列

编号接在 0003 之后;左列是本仓库编号,右列是上游来源(均为 `148.0.7778.215` tag)。

| # | Slug | 上游来源 | 注入点 | 依赖字段 |
|---|---|---|---|---|
| 0004 | `user-agent-client-hints` | 002 | `components/embedder_support/user_agent_utils.cc`、`content/browser/client_hints/client_hints.cc`、`navigator_ua*.cc` | 品牌/版本/platform |
| 0005 | `timezone` | 018(对照 Cromite `Timezone-customization`) | `core/timezone/timezone_controller.cc` | `--timezone` |
| 0006 | `canvas-image-data` | 012 | `StaticBitmapImage::ShuffleSubchannelColorData` 等 3 文件 | 种子 |
| 0007 | `canvas-to-data-url` | 013 | `html_canvas_element.cc` | 种子 |
| 0008 | `canvas-measure-text` | 015 | `canvas_rendering_context_2d.cc` | 种子 |
| 0009 | `client-rects` | 014 | `document.cc` / `element.cc` / `range.cc` / `quad_f.cc` | 种子 |
| 0010 | `webgl-gpu-info` | 011(122KB) | `webgl_rendering_context_base.cc` + 厂商/型号表 | gpu |
| 0011 | `webgl-read-pixels` | 016 | `webgl_rendering_context_base.cc` | 种子 |
| 0012 | `webgl-getparameter-timing` | 020 | 同上 | 种子 |
| 0013 | `audio` | 003 | `offline_audio_context.cc` / `audio_buffer.cc` | 种子 |
| 0014 | `fonts` | 006(或 Cromite Android 字体补丁) | `font_cache.cc` / `font_cache_android.cc` | fonts |
| 0015 | `hardware-and-memory` | 005 + 021 | `navigator_concurrent_hardware.cc`、`navigator_device_memory.cc` | 并发/内存 |
| 0016 | `automation-signals` | 009/010/007 | `navigator.webdriver`、headless、shadow root | — |
| 0017 | `screen-and-viewport` | 自研(上游只定义开关无消费点) | `core/frame/screen.cc`、`window.cc`、`visual_viewport.cc` | 分辨率/DPR/orientation |
| 0018 | `webrtc-leak-guard` | Cromite `webRTC-do-not-expose-local-IP-addresses` | `content/browser/media/webrtc/*`、`peerconnection/*` | 策略/代理 |
| 0019 | `per-profile-network` | 自研 + Cromite `DoH-improvements` | `network_context_impl.cc`、`net/proxy_resolution/*` | 代理/DoH/QUIC |
| 0020 | `media-devices` | 自研 | `modules/mediastream/media_devices.cc`、`content/browser/renderer_host/media/*` | media.* |
| 0021 | `sensors` | 自研 | `modules/sensors/*`、`device_orientation/*` | 种子 |
| 0022 | `telemetry-off` | ungoogled core 选摘 | `chrome/browser/*`、组件开关 | — |
| 0023 | `tls-http2-coherence` | 自研(高风险) | `net/spdy/*`、`net/http/*` | 版本 |

## 验证方式

- **纯逻辑**:`kernel/aurora/fingerprint/` 的 C++ 单测(派生、噪声、6 条一致性规则)在 `checks` 里跑。
- **能不能打上**:`tools/patches_check.py`(十几秒,不用 4 小时编译),`checks` 的 `patches` job。
- **设备侧回归页**(M1 之后):同环境两次启动读数哈希一致;主线程 / Worker / iframe 三处一致;JS 的 UA-CH 与抓包一致;`Function.prototype.toString` 仍是 native;`Object.getOwnPropertyNames` 集合与原生一致。

## 当前状态

- [x] 补丁框架 `scripts/gn_gen.sh` / `tools/patches_check.py`(CI `patches` job)
- [x] 指纹核心 `kernel/aurora/fingerprint/`(65569 项断言通过,尚未接进 GN)
- [x] 0001 开关组件、0002 透传 + 依赖、0003 按环境追加
- [ ] 0004 UA/UA-CH、0005 时区 ← 下一步
- [ ] 0006~0016 移植指纹面主干
- [ ] 0017~0021 自研缺口(屏幕、WebRTC、网络、媒体设备、传感器)
- [ ] 0022 摘 ungoogled core(去遥测)

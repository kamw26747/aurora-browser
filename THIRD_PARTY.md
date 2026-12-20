# 第三方代码与来源声明

本仓库整体以 **GPL-3.0-or-later** 发布(见 [LICENSE](LICENSE))。
内核补丁大量移植自上游项目,按各自原许可证(**BSD-3-Clause** / **GPL-3.0**)保留声明。

## 已取用

| 项目 | 许可证 | 取用版本 | 取用内容 | 落点 | 状态 |
|---|---|---|---|---|---|
| [ungoogled-chromium](https://github.com/ungoogled-software/ungoogled-chromium) | BSD-3-Clause | master(2026-12 抓取) | `patches/extra/ungoogled-chromium/add-components-ungoogled.patch`:`components/ungoogled` 组件骨架(BUILD.gn + 开关 3 个) | `kernel/patches/0001-add-ungoogled-switch-component.patch` | ✅ 已合入 |
| [adryfish/fingerprint-chromium](https://github.com/adryfish/fingerprint-chromium) | BSD-3-Clause | tag `148.0.7778.215` | `000` 中 12 个 `--fingerprint-*` 开关定义(并入 0001);其余 17 条全部评估完毕并落地:`002`→0004(UA/UA-CH)、`018`→0005(时区)、`009`+`010`→0006(自动化信号)、`005`+`021`→0007(硬件并发/设备内存)、`011`→0008(WebGL GPU 信息,补 Android 池)、`016`→0009(WebGL readPixels)、`020`→0010(WebGL 时序)、`012`→0012(canvas getImageData)、`013`→0013(toDataURL,换实现)、`015`→0014(measureText)、`014`→0015(ClientRects)、`003`→0016(audio,换实现)、`006`→0017(fonts,仅 Android 白名单);`007`(Element.fakeShadowRoot)**不采用**(新增可枚举 JS 表面)。多数补丁按 162 基线重写并统一改本仓库种子模型(`SeedSelect`) | `kernel/patches/0004`~`0017` | ✅ 已全部处理(1 条不采用) |
| [Bromite / uazo/cromite](https://github.com/uazo/cromite) | GPL-3.0 | 语义参考(未拷贝代码) | `Multiple-fingerprinting-mitigations` 的 canvas 子通道扰动 / 文本度量噪声思路;按 162 基线以自研代码重写为 `StaticBitmapImage::ShuffleSubchannelColorData`(种子派生替代 `RandDouble`、只翻 RGB 最低位);`webRTC-do-not-expose-local-IP-addresses` 的策略语义(`--fingerprint-webrtc-policy`,0019)与 `DoH-improvements` 的独立 resolver 思路(0020)同按 162 基线重写 | `kernel/patches/0011`、`0012`、`0013`、`0014`、`0019`、`0020` | ✅ 已参考并重写 |
| [brave/brave-core](https://github.com/brave/brave-core) | MPL-2.0 | 语义参考(未拷贝代码) | `chromium_src/third_party/blink/renderer/modules/mediastream/media_devices.cc` 的 media devices farbling:Brave 只在渲染层打乱设备顺序、不动 ID/标签(避免破坏 getUserMedia);Aurora 0021 选更强方案 —— 复用 Chromium 原生设备 ID 盐管线按环境种子派生盐 + 数量截断 + 标签合成,Brave 的"最小侵入"取舍写进 0021 设计说明 | `kernel/patches/0021-media-devices.patch` | ✅ 已参考并重写 |
| [ungoogled-chromium](https://github.com/ungoogled-software/ungoogled-chromium) | BSD-3-Clause | 跟随上线基线 | `patches/core/ungoogled-chromium/` 中关遥测 / 关字段试验 / 关崩溃上报 / 隐私沙盒 / DoH 的选摘 | `kernel/patches/` | ⏳ 计划 |

## 待评估取用(GPL-3.0 来源,项目开源后可合法合入)

| 项目 | 许可证 | 候选内容(规模) | 对应我们的缺口 |
|---|---|---|---|
| [uazo/cromite](https://github.com/uazo/cromite) | GPL-3.0 | `webRTC-do-not-expose-local-IP-addresses`(57 行 / 3 文件)、`Timezone-customization`(1174 行 / 27 文件)、`Multiple-fingerprinting-mitigations`(788 行 / 25 文件)、`Android-fonts-fingerprinting-mitigation`(3300 行 / 40 文件)、`DoH-improvements`(175 行 / 9 文件)、`Replace-DoH-probe-domain-with-RIPE-domain` | WebRTC 本地 IP 泄漏、时区覆写、Android 字体枚举、DoH 探测域名 |
| [ungoogled-software/ungoogled-chromium-android](https://github.com/ungoogled-software/ungoogled-chromium-android) | GPL-3.0 | `patches/{ungoogled-chromium-android,Cromite,Bromite,Other,Own,src-fix}/` 下的 Android 构建修正、`android_flags.gn`、`pruning_2.list` | 桌面补丁在 Android 上编不过的修正(移植 ungoogled 前置) |

## 许可证策略

| 情形 | 处理 |
|---|---|
| 本仓库自研代码与文档 | GPL-3.0-or-later |
| 取用 BSD-3 代码 | 保留 BSD-3;BSD-3 与 GPL-3 兼容,可同作品并存 |
| 取用 GPL-3.0 代码 | 以原许可证合入;因整体已是 GPL-3.0,不再产生额外许可扩张 |
| **仍然不能引入** | GPL-2.0-only、AGPL-3.0、SSPL、BUSL、无许可证/仅 "All rights reserved" 的代码(含个别 fork 的私有补丁) |
| 分发义务 | GPL-3.0 §6:分发 APK 必须提供对应源码(含我们对 Chromium 的修改)。本仓库即源码;构建产物中 Chromium 部分仍受其 BSD-3 约束,保留版权声明 |

> 明确不取用(此前一版遗留条目已作废):没有"只读思路不拷贝代码"的限制了。原"不引入 GPL"的规则由本节替代。

## 名称与商标

Chromium 是 Google LLC 的商标。本项目不以其命名,不借用其徽标;发行版名称与包名见 `Console` 与 `kernel/args`。

## 规则

1. 新增移植补丁时,在补丁头部或 commit message 注明:**来源项目 + tag/commit + 原补丁文件名 + 许可证**,并同步更新本表。
2. 保留上游 `Copyright` 行;我们的改动写清"改了什么、为什么"。
3. 不为了"规避许可"而重写上游代码(开源项目下无意义,且会引入新 bug)。
4. 新增 GPL 来源只需登记,不需要额外隔离动作;但需确认其许可证确实是 GPL-3.0/GPL-3.0-or-later(而非 GPL-2.0-only)。

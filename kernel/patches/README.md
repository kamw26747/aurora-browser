# 内核补丁队列(v1:移植为主,尚未落地源码补丁)

> 路线调整(见 docs/04):原 18 条自研计划改为**移植 fingerprint-chromium(BSD-3)的 18 条 + ungoogled 选摘**,
> 自研只保留 per-env 配置下发、屏幕/定位、WebRTC/网络/媒体设备/传感器。下表的"注入点"仍有效,可作为移植后的对账表。

## 维护规则

1. **一个能力一个补丁**,文件名 `NNNN-<slug>.patch`,由 `git format-patch` 生成,`scripts/gn_gen.sh` 按文件名顺序 `git am --3way` 应用。
2. 补丁头 `Subject:` 写入提交信息;`gn_gen.sh` 通过 Subject 判断是否已应用,因此重复执行是幂等的。
3. `0001` 只负责引入 `FingerprintConfig` / `WebPreferences.fingerprint` / 运行时骨架;后续补丁只读不扩结构,避免 rebase 时大面积冲突。
4. 每个补丁必须自带"注入点 / 依赖配置字段 / 回归验证页"三项说明;禁止在补丁中夹带无关格式化。
5. 基线版本记录在 `kernel/CHROMIUM_VERSION`;升级主线时在 `src` 内 `git rebase-update` 后逐个 `git am --3way` 重放,冲突处理完重新导出补丁。

## 规划清单

| # | Slug | 注入点(以 Chromium main 为准) | 依赖字段 | 备注 |
|---|---|---|---|---|
| 0001 | `fingerprint-config` | `third_party/blink/public/common/web_preferences/web_preferences.h/mojom`、`content/public/browser/*`、`chrome/browser/profiles/*`、`//aurora/fingerprint/BUILD.gn` | 全部 | 配置结构 + 子密钥下发 + 环境目录参数 `--aurora-env-dir` |
| 0002 | `env-profile-boot` | `chrome/browser/profiles/profile_manager.cc`、`chrome/android/java/src/org/chromium/chrome/browser/*`、新增 `EnvironmentManagerService` | env_id/seed_ref | 按 envId 打开/创建独立 Profile 与存储分区 |
| 0003 | `user-agent-client-hints` | `components/embedder_support/user_agent_utils.cc`、`content/browser/client_hints/client_hints.cc`、`third_party/blink/renderer/core/frame/navigator_ua*.cc` | ua / ua_ch_* | 请求头与 JS 同源;关闭版本自动升级导致的漂移 |
| 0004 | `screen-and-viewport` | `third_party/blink/renderer/core/frame/screen.cc`、`window.cc`、`visual_viewport.cc` | screen / dpr / orientation | 首屏 `matchMedia` 也需一致 |
| 0005 | `hardware-and-connection` | `navigator_concurrent_hardware.cc`、`device_memory.cc`、`navigator_connection.cc`、`battery_status.cc` | cpu_cores / memory_gb | |
| 0006 | `canvas2d-noise` | `modules/canvas/canvas2d/canvas_rendering_context_2d.cc`、`canvas_async_blob_creator.cc`、`core/html/canvas/html_canvas_element.cc` | noise.canvas2d | 出口统一加噪;覆盖 OffscreenCanvas |
| 0007 | `canvas-path-noise` | `modules/canvas/canvas2d/canvas_rendering_context_2d.cc`(`isPointInPath/isPointInStroke`) | noise.canvas2d | 可合并入 0006,视冲突面决定 |
| 0008 | `webgl-spoof` | `modules/webgl/webgl_rendering_context_base.cc`、`webgl2_rendering_context.cc`、`gpu/config/gpu_info_collector*` | gpu / noise.webgl | `WEBGL_debug_renderer_info`、`getParameter` 表、`readPixels` 噪声、扩展裁剪 |
| 0009 | `webgpu-spoof` | `modules/webgpu/*`、`gpu/webgpu/*` | noise.webgpu / gpu | `GPUAdapterInfo` + `limits` 夹取 |
| 0010 | `audio-noise` | `modules/webaudio/analyser_node.cc`、`audio_buffer.cc`、`offline_audio_context.cc` | noise.audio | 覆盖 `OfflineAudioContext` 与 `AudioWorklet` 路径 |
| 0011 | `fonts-and-text-metrics` | `platform/fonts/android/font_cache_android.cc`、`platform/fonts/font_cache.cc`、`modules/fontaccess/*` | fonts.profile / noise.text_metrics | 字体集按人格注入;`measureText` ppm 扰动 |
| 0012 | `timezone-and-locale` | `core/timezone/timezone_controller.cc`、`platform/text/platform_locale.cc`、`core/frame/navigator_language.cc` | timezone / languages / accept_language / locale | 进程启动即生效,避免"先真实后覆盖" |
| 0013 | `webrtc-leak-guard` | `content/browser/media/webrtc/*`、`third_party/blink/renderer/modules/peerconnection/*` | network.webrtc_policy / 代理 | 强制策略、mDNS 混淆、SDP host 候选剔除 |
| 0014 | `sensors-noise` | `modules/sensors/sensor_proxy_impl.cc`、`modules/device_orientation/*`、`modules/device_motion/*` | noise.sensors | |
| 0015 | `media-devices-virtual` | `modules/mediastream/media_devices.cc`、`content/browser/renderer_host/media/*` | media.* | `enumerateDevices` 虚拟表 + 虚拟摄像头/麦克风源 |
| 0016 | `per-profile-network` | `content/browser/network_service_instance_impl.cc`、`services/network/public/mojom/network_context.mojom`、`net/proxy_resolution/*` | network.proxy / doh / quic | 每 Profile 独立 `NetworkContext` 注入 `ProxyConfig` 与 DoH;禁 QUIC |
| 0017 | `privacy-telemetry-off` | `chrome/browser/*`(Safe Browsing 上报、Crash、Field Trials、Privacy Sandbox、预连接) | — | 编译开关优先,补丁兜底;防止后台流量泄漏真实环境 |
| 0018 | `tls-http2-coherence` | `third_party/boringssl/*`、`net/spdy/*`、`net/http/http_request_headers.cc` | browser.major | **高风险,Phase 3 评估**;仅做与版本匹配的稳定化,不做激进指纹定制 |

## 验证方式(每个补丁的验收)

- **本地/CI 纯逻辑测试**:`aurora/fingerprint` 的 C++ 单测覆盖派生、噪声、校验(`checks` workflow)。
- **设备侧回归页**:自建静态页面 + 公开指纹检测页,断言:
  - 同环境两次启动(`重启`与`新建标签`)读数哈希一致;
  - 主线程 / Worker / iframe 三处读数一致;
  - JS 读到的 UA-CH 与请求头抓包一致;
  - `performance` 上无 JS hook 痕迹(`Function.prototype.toString.call(navigator.userAgentData.getHighEntropyValues)` 为 native)。
- **不引入新特征**:对比打补丁前后的 `Object.getOwnPropertyNames(globalThis)` 与 `navigator` 属性列表,集合必须完全相同。

## 当前状态

- [x] 补丁框架:`scripts/gn_gen.sh`(顺序应用、幂等跳过、失败即停)
- [x] 配置与派生核心:`kernel/aurora/fingerprint/`
- [x] 移植评估:docs/04(逐条映射、版本漂移分析、GPL-3.0 后的可取用清单)
- [x] `0001` 开关组件:`components/ungoogled/`(3 个 ungoogled + 12 个 fingerprint 开关,纯新增文件)
- [ ] `0002` per-env 注入:15 个开关按 env 写入渲染进程命令行 ← 当前这一步
- [ ] 移植 UA/UA-CH、时区、Canvas×3、WebGL×3、Audio、字体、硬件×2、几何
- [ ] 取 Cromite:`webRTC` 本地 IP、`DoH-improvements`、`Multiple-fingerprinting-mitigations`、Android 字体
- [ ] 自研:屏幕/DPR、per-env 代理与网络上下文、媒体设备、传感器
- [ ] 选摘 ungoogled core 补丁(关遥测 / 字段试验 / 崩溃上报)

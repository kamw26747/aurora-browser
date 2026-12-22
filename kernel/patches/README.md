# 内核补丁队列(v2:已落地 38 条,后续按能力编号)

> 路线(见 docs/04):以移植 [fingerprint-chromium](https://github.com/adryfish/fingerprint-chromium) 的
> 18 条(BSD-3)为主,缺口取 Cromite(GPL-3,本项目整体已 GPL-3.0),剩余自研。
> 本文件是**实际队列**;每条落地后在这里改状态。

## 维护规则

1. **一个能力一个补丁**,文件名 `NNNN-<slug>.patch`,`git format-patch` 生成,`scripts/gn_gen.sh` 按文件名顺序 `git am --3way`。
2. **幂等**:`gn_gen.sh` 先试 `git apply --reverse --check`(改动已在树里)再比对解码后的 Subject。不要用 `sed` 抠 `Subject:`——长主题会折行、中文会被 RFC2047 编码。
3. **不扩结构**:`0001`/`0002` 已经打通"开关定义 → 透传 → 按环境追加";之后所有补丁只做"读开关 + 改返回值",不再改公共结构体。这是把 rebase 冲突面压住的关键。
4. 每个补丁写清"注入点 / 依赖字段 / 怎么验证";不夹带无关格式化。
5. 基线固定在 `kernel/CHROMIUM_VERSION`(`b31e66e` = 162.0.8228.0);升级主线后逐条 `git am --3way` 重放。
6. 每条合入前必须过 `tools/patches_check.py`(只取补丁触及的文件,`git am` 重放;CI 的 `patches` job 跑同一脚本)和 `tools/patch_lint.py`(把历史 6 类编译坑固化成规则:未限定的 `switches::`、不存在的 `InSecondsFS()`、`->Style()` 当指针、头文件 `MediaDeviceType` 未加 `blink::mojom::`、漏 include、README 与补丁集合不一致)。
7. **本地先跑 `tools/verify.sh`(几秒,离线)再 push**:它依次跑 `patch_lint` → `kernel/aurora/fingerprint` 的 g++ 单测 → `tools/tests` 单测;`tools/verify.sh full` 再联网跑 `patches_check`。CI 一轮内核构建固定开销 50~70 分钟,不能用来试这些几秒就能发现的错误。

## 已落地

| # | 文件 | 改动 | 验证 |
|---|---|---|---|
| 0001 | `0001-add-ungoogled-switch-component.patch` | 新增 `components/ungoogled/{BUILD.gn,ungoogled_switches.h,ungoogled_switches.cc}`:3 个 ungoogled 开关 + 12 个 `--fingerprint-*` 开关。保留上游路径,13 条上游补丁可零改名移植 | 纯新增文件,任意 revision 可应用 |
| 0002 | `0002-propagate-switches-and-link-component.patch` | `render_process_host_impl.cc` 的 `kSwitchNames` 加 15 个开关(0004 增至 16)(插入点在条件编译块外,Android 生效);`content/browser/BUILD.gn` 加 `//components/ungoogled` 依赖(否则 component 的 `.cc` 没人依赖、不编译、链接缺符号) | `patches_check` 通过;插入点按基线逐行核对 |
| 0003 | `0003-per-env-renderer-switches.patch` | 新增 `content/browser/renderer_host/aurora_env_switches.{h,cc}`;在 `AppendRendererCommandLine` 里按本 renderer 所属 `StoragePartition::GetPath()` 向上找 `aurora-env.switches`,把其中开关追加到该渲染进程命令行。白名单只收这 15 个名字(0004 补到 16),超过 16KB 拒读 | `patches_check` 通过;待下一轮 stage 编过 |
| 0004 | `0004-user-agent-client-hints.patch` | 移植上游 `002`:新增 `components/ungoogled/fingerprint_{data,seed}.{h,cc}`(版本池刷新到 162 + Android 平台池 + FNV 种子选池,替代上游十进制 int 种子);`user_agent_metadata.{h,cc}` 里实现 `UpdateUserAgentMetadataFingerprint` / `GetUserAgentFingerprintBrandInfo`;`user_agent_utils.cc` 覆盖 UA 串平台与品牌后缀(含 Android 宿主仿真桌面时去掉 `Mobile`);`navigator.cc`/`navigator_base.cc` 覆盖 `navigator.platform`;`navigator_ua.cc`/`frame_fetch_context.cc`/`client_hints.cc` 三处调用点;新开关 `--fingerprint-device-model`(0001/0002/0003 各一行,共 16 个);blink/embedder_support/content 的 BUILD.gn 依赖与 DEPS 放行 | `patches_check` 4 条顺序重放通过;`SeedSelect` 与元数据覆盖在 mock base 上用 g++ 编译断言通过(android / windows+edge / 无开关) |
| 0004b | `0004b-ua-browser-side-env.patch` | 补 0004 缺口:`components/ungoogled/ungoogled_switches.{h,cc}` 新增 `HasFingerprintSwitch()`/`GetFingerprintSwitchValue()` + 线程局部 `ScopedFingerprintSwitchOverrides`(有覆盖先查覆盖表,查不到回退 `base::CommandLine`,与 0003「全局默认 + 环境后写覆盖」一致);`fingerprint_seed.cc` 与 `user_agent_metadata.cc`、`user_agent_utils.cc` 改走助手;`content/browser/renderer_host/aurora_env_switches.{h,cc}` 新增 `ReadEnvSwitchesForPartition()`(白名单解析 + 按路径/mtime 缓存);`client_hints.cc` 与 `navigation_request.cc`(三处导航 UA 头)按 frame 所属 `BrowserContext::GetPath()` 读清单并装作用域 | 开关覆盖(优先/回退/嵌套/无值)桩测试通过;`patches_check` 19 条顺序重放通过 |
| 0005 | `0005-timezone-per-env.patch` | 移植上游 `018`(162 基线无冲突,但只取语义未照抄实现):`core/timezone/timezone_controller.cc` 里 ① `GetCurrentTimezoneId()` 返回开关值(构造时 `host_timezone_id_` 落成环境时区,`SetTimeZoneOverride`/`ClearTimeZoneOverride` 语义不变);② `Init()` 里 `SetIcuTimeZoneAndNotifyV8(开关值)`(换 ICU 默认时区 + 刷新 V8 DateCache/Worker);③ `OnTimeZoneChange()` 里忽略宿主下发的真机时区。ICU 未知 id 用探针判合法性,非法值按未设置处理 | `patches_check` 5 条顺序重放通过;待真实编译 |
| 0006 | `0006-automation-signals.patch` | 移植上游 `009`+`010`(162 基线 `git apply` 无冲突原样落上):`Navigator::webdriver()` 去掉 `AutomationControlledEnabled()` 短路(只留 `probe::ApplyAutomationOverride` 结果);`headless` 的 `kHeadlessProductName` 由 `HeadlessChrome` 改 `Chrome`。上游 `007`(Element 加非标准 `fakeShadowRoot`)**暂不采用**:新增可被特征枚举的 JS 表面,收益不抵暴露风险 | `patches_check` 7 条顺序重放通过 |
| 0007 | `0007-hardware-and-memory.patch` | 移植上游 `005`+`021` 合并: `hardwareConcurrency()` 显式开关优先(`base::StringToUint`,非法值按未设置),否则按种子从 `{4,6,8,10,12,16,24}` 选(标签 `hw:concurrency`);`deviceMemory()` 按种子从 `{8,16,32}` 选(标签 `hw:device-memory`)。**改了上游的种子解析**:`std::stoull(十六进制种子)` 会抛 `std::invalid_argument` 崩渲染进程,统一换 `SeedSelect`;`core/DEPS` 放行 `+base/strings/string_number_conversions.h` | `patches_check` 通过;种子选池同 0004 的 mock 单测 |

| 0008 | `0008-webgl-gpu-info.patch` | 移植上游 `011` 重写:`components/ungoogled/webgl_config_data.h`(Windows 13 款 + macOS 2 款原样 + **Aurora 新增 Android 5 款**:Adreno 740/730、Mali-G715/G610、Xclipse 920,原生 GLES 字符串风格);`modules/webgl/webgl_fingerprint.{h,cc}`(getParameter / UNMASKED_* / getShaderPrecisionFormat / getContextAttributes.antialias);种子改 `SeedSelect("gpu:webgl", N)`;修正上游 `-F3` 把 UNMASKED 块插到 return 后的死代码;`modules/webgl/DEPS` 放行、BUILD.gn 加 deps `//components/ungoogled` | 配置表 mock 编译 `static_assert`(Android 5 / Windows 13 / macOS 2)通过;`patches_check` 通过 |
| 0009 | `0009-webgl-read-pixels.patch` | 移植上游 `016`:ReadPixelsHelper 里 GL_RGBA/GL_RGB+UNSIGNED_BYTE 读回后走 `ShuffleSubchannelColorData`;其余 format/type 透传(上游"其他格式假设 RGBA"会越界写) | `patches_check` 通过 |
| 0010 | `0010-webgl-getparameter-timing.patch` | 移植上游 `020`:UNMASKED_* 覆盖返回前忙等 ~16µs(防时序侧信道),仅 `IsWebGLFingerprintEnabled()` 时生效 | `patches_check` 通过 |
| 0011 | `0011-canvas-base-noise.patch` | **底座**(Bromite `ShuffleSubchannelColorData` 的 162 重写,种子派生替代 `RandDouble`):`StaticBitmapImage::ShuffleSubchannelColorData(const void*, const SkImageInfo&, int, int)` + `IsCanvasFingerprintNoiseEnabled()`;预算 (w*h)/128 取 2..10 像素,只翻 RGB 最低位、alpha 不动,跳过纯黑/纯白,支持 RGBA/BGRA/RGB_888x/565/4444/Gray8;platform graphics DEPS/BUILD.gn 接线 | 桩测试断言确定性/异种子/禁用/退化画布通过;`patches_check` 通过 |
| 0012 | `0012-canvas-image-data.patch` | 移植上游 `012` 语义:getImageDataInternal 读回成功后扰动 ImageData 的 pixmap;`ImageDataBuffer::EncodeImage()` 开头扰动(覆盖 toBlob / convertToBlob) | `patches_check` 通过 |
| 0013 | `0013-canvas-to-data-url.patch` | 移植上游 `013` 语义但换实现:`ImageDataBuffer::ToDataURL()` 开头扰动(该路径不走 EncodeImage);不复制整图、不重建 SkImage | `patches_check` 通过 |
| 0014 | `0014-canvas-measure-text.patch` | 移植上游 `015` 语义:`TextMetrics::Shuffle(double factor)` + measureText 里按 `SeedSelect("canvas:measuretext", 1000001)` 取 per-env 因子 `1±1e-5`(上游把 1e-5 绝对值当乘法因子,宽度会被乘成近 0) | `patches_check` 通过 |
| 0015 | `0015-client-rects.patch` | 移植上游 `014` 语义:`Document` 新增 `ClientRectsNoiseEnabled/Dx/Dy`(构造期 `SeedSelect("clientrects:x|y", 2001)`,±0.001px);element.cc `getClientRects`/`GetBoundingClientRectNoLifecycleUpdate` + `ShouldSkipClientRectsOffset()`(绝对定位且 top/left 固定时跳过);range.cc 两处;`QuadF::Offset`(退化四边形不动) | `patches_check` 通过 |
| 0016 | `0016-audio.patch` | 上游 `003` 重写:`AudioBuffer::AddFingerprintNoise()` 在 OfflineAudioContext 结果 resolve 前给非零样本叠加 ±1e-6 确定性扰动(低于 16bit 量化步长,改 float32 位模式);上游只改采样率 ±0.01Hz(≈无效)且有死代码 | `patches_check` 通过 |
| 0017 | `0017-fonts.patch` | 上游 `006` 重写:`platform=android` 时 `FontCache::GetFontPlatformData()` 只放行 AOSP 字体前缀(roboto/noto/droid/cutive/coming soon + CSS 通用族名),OEM 字体返回 nullptr 走 fallback;不做跨平台字体替换 | `patches_check` 通过 |
| 0018 | `0018-screen-and-viewport.patch` | 自研:`Screen::GetRect` 覆盖 width/height/avail*(`--fingerprint-screen-width/-height`,CSS px,availLeft/Top=0);`LocalDOMWindow::devicePixelRatio()` 覆盖(`--fingerprint-device-scale-factor`) | `patches_check` 通过 |
| 0018b | `0018b-form-factors.patch` | 自研(0004 缺口):新增 `--fingerprint-form-factors=mobile|tablet|desktop`(`components/ungoogled` 开关表 + 0002 透传名单 + 0003/0004b 白名单共 17 个);`user_agent_metadata.cc` 的 `UpdateUserAgentMetadataFingerprint` 末尾映射:`mobile`→`{"Mobile"}`+mobile=true、`tablet`→`{"Tablet"}`+mobile=false、`desktop`→`{"Desktop"}`+mobile=false,非法/空值不覆盖保留原生;渲染进程(UA-CH JS 高熵)与浏览器进程(导航请求头)共用同一计算 | `patches_check` 22 条顺序重放通过;Console 侧输出与映射单测通过 |
| 0018c | `0018c-viewport-emulation.patch` | 自研(补 0018 视口缺口):`WebFrameWidgetImpl::ApplyVisualPropertiesSizing()` 在首个主 frame widget 上按环境开关调用 `EnableDeviceEmulation()`(复用 Chromium 自带的 `ScreenMetricsEmulator`/`DevToolsEmulator`,即 Android 远端 DevTools 设备仿真同一栈):`view_size`/`screen_size` = `--fingerprint-screen-width`×`-height`(CSS px),`device_scale_factor` = `--fingerprint-device-scale-factor`(非法/缺省保持真实值),`--fingerprint-form-factors=desktop` → 桌面视口 profile / mobile·tablet → 移动视口 profile,`scale = min(1, 真实窗口 DIP / 仿真尺寸)` 自适应不裁切;之后每次 VisualProperties 走既有 `ScreenMetricsEmulator` 分支。一次注入让 `innerWidth/innerHeight`、`documentElement.clientWidth/clientHeight`、`outerWidth/outerHeight`、`@media (width)/(device-width)/(resolution)`、`matchMedia` 与 `screen.*`/`devicePixelRatio` 全部同源;`--disable-spoofing` 含 `screen`/`viewport` 或宽高非法/缺失时不启用(0018 的 JS 覆盖仍为回退) | `patches_check` 29 条顺序重放通过;✅ ReDroid x64 回归(2026-12-22):A/B 的 `innerEqualsScreenWidth`/`clientWidthEqualsInner`/`resolutionMatchesDpr` 均 true,`viewport` 四项与 `screen` 同值 |
| 0019 | `0019-webrtc-leak-guard.patch` | 自研(参考 Cromite `webRTC-do-not-expose-local-IP-addresses` 语义,未拷贝代码):新增 `--fingerprint-webrtc-policy=default|default_public_interface_only|disable_non_proxied_udp|relay`(开关表 + 0002 透传 + 0003/0004b 白名单共 18 个),与 schema `network.webrtc_policy` 对齐并支持 `relay`;`ungoogled::GetFingerprintWebrtcPolicy()` 统一解析(未知值/`--disable-spoofing` 含 `webrtc` 视为未设置);`peer_connection_dependency_factory.cc` 的 `CreatePortAllocator()` 覆盖 `port_config`(多路由/直连 UDP/默认本地候选);`rtc_peer_connection.cc` 的 `ParseConfiguration()` 在 relay 模式强制 `iceTransportPolicy=kRelay`(host/srflx 不进候选/SDP/getStats,无 TURN 则 fail-closed) | `patches_check` 22 条顺序重放通过;策略解析桩测试(各取值/未知值/面关闭/作用域覆盖与嵌套还原)通过;Console 输出与映射单测通过 |
| 0020 | `0020-per-profile-network.patch` | 自研 + Cromite `DoH-improvements` 参考:新增 `--fingerprint-proxy=<scheme://host:port>` / `--fingerprint-doh-template=<https://...>` / `--fingerprint-disable-quic`(开关表 + 0003 白名单,共 21 个;浏览器进程专用,不进 0002 渲染透传);`NetworkContextParams` 新增 `aurora_disable_quic` 与 `aurora_dns_config_overrides`(mojom);`StoragePartitionImpl::InitNetworkContext()` 用 0004b 的 `ReadEnvSwitchesForPartition` 读清单后调 `ApplyAuroraNetworkSwitches` 写入 params(代理走 `net::ProxyConfigWithAnnotation`,与 `--proxy-server` 同一解析路径);`NetworkContext::MakeURLRequestContext()` 在 DoH 覆盖时安装独立 standalone resolver(`SecureDnsMode::kSecure`,DNS 不回落宿主)并在 `aurora_disable_quic` 时关 `session_params.enable_quic` | `patches_check` 23 条顺序重放通过;Console 输出与代理/DoH/QUIC 单测通过 |
| 0021 | `0021-media-devices.patch` | 自研 + Brave media devices farbling 参考(MPL-2.0,仅参考语义未拷贝代码):新增 `--fingerprint-media-video-count=<0..8>` / `--fingerprint-media-audio-count=<0..8>`(开关表 + 0003 白名单共 23 个;浏览器进程专用,不进 0002 渲染透传);默认 `ContentBrowserClient::GetMediaDeviceIDSalt()` 覆盖:环境清单配置了任一开关(且 `--disable-spoofing` 不含 `media`)时返回 `aurora:<HMAC-SHA256(seed)>[:v<n>][:a<n>]"` 派生盐并声明 persistent(原生默认 `(false, BrowserContext::UniqueId())` 连同环境重启一致都不满足);`GotSalt()` 解析盐并把数量上限/标签伪装标志放进 `MediaDeviceSaltAndOrigin`;`OnDevicesEnumeratedAndRanked()`(枚举→Blink 唯一咽喉点)按上限截断(只截断不填充,保 getUserMedia 自洽);`TranslateMediaDeviceInfo()` 新增带 `MediaDeviceType` 的重载,授权可见标签替换为按已 HMAC 设备 ID 确定性合成的 Android 风格通用标签 | `patches_check` 24 条顺序重放通过;Console media 块输出与 mediaCountsOf 单测通过;ReDroid 回归(2026-12-22)未授权 enumerateDevices 仅返回 audioin/audioout 且 deviceId/label 为空,截断与盐派生未在该场景体现(待授权/虚拟填充场景再验) |
| 0022 | `0022-sensors.patch` | 自研(Brave/Cromite 只读思路参考):新增 `--fingerprint-sensors`(0002 透传 + 0003 白名单共 24 个;渲染进程消费);`components/ungoogled/aurora_sensor_spoof.h`(纯头文件):Generic Sensor 与 DeviceOrientation/DeviceMotion 读数替换为"种子子密钥+墙钟时间"确定性合成流(`SensorProxy::GetReading` 全类别唯一出口 + 两个 pump 单点);同环境重放一致、跨环境不可关联、随时间平滑变化;`--disable-spoofing=sensors` 整面关闭 | `patches_check` 25 条顺序重放通过;Console 输出与单测通过;ReDroid 回归(2026-12-22):`deviceorientation` 读数随环境变化(A/B 的 alpha/beta/gamma 不同);Generic Sensor 在无硬件模拟器报 NotReadableError 未验 |
| 0023 | `0023-telemetry-off.patch` | ungoogled-chromium core 去遥测思路选摘,按 162 + M1(content_shell)重新裁剪:审计后唯一动手项是 **Origin Trials**(`ShellOriginTrialPolicy::IsOriginTrialsSupported()` 原生恒 true,服务端可用 `Origin-Trial` 响应头远程启用实验特性,是包内唯一"远程可控"默认开启面)→ 默认禁用,debug 用普通命令行 switch `--aurora-enable-origin-trials` 回开(不进 0003 白名单);其余面天然安全:metrics 有 `TestEnabledStateProvider(consent=false)` 且无上传器、Finch 只走本地 testing config(`URLLoaderFactory=null` 不联网)、crashpad 需显式 `--enable-crash-reporter`(白名单外传不进)且无上传 URL、FLEDGE/Topics 由 `kPrivacySandboxAdsAPIsOverride`(默认 disabled)控制 | `patches_check` 26 条顺序重放通过;chrome 层遥测(组件更新器/Safe Browsing/UKM/Pings/Domain Reliability)不进包,M2 切 chrome_public_apk 需重审(缺口表) |
| 0026 | `0026-canvas-toblob.patch` | 自研(补 0012 遗漏):实测 A/B 的 `canvasBlob` 段哈希两次完全相同 —— 主线程 `canvas.toBlob()`/`OffscreenCanvas.convertToBlob()` 的渐进编码路径(`CanvasAsyncBlobCreator::InitializeEncoder` + `encoder_->encodeRows`)直接编码 `src_data_` 的 SkPixmap,不经过 `ImageDataBuffer::EncodeImage()`,0012 钩子只在 worker 线程/WebP 非渐进路径命中,等于 toBlob 可绕过全部画布噪声;修复:在 `InitializeEncoder()` 开头、`ImageEncoder::Create()` 读取 `src_data_` 前,按 0011 的开关与种子对 `src_data_` 做一次扰动(该路径与 ImageDataBuffer 路径在 `ScheduleAsyncBlobCreation()` 互斥,不会重复扰动而抵消) | `patches_check` 27 条顺序重放通过;✅ ReDroid x64 回归:canvasBlob A 26933/68127959、B 27077/3cdabd0a,各两次稳定且 A/B 不同 |
| 0027 | `0027-locale.patch` | 自研(A/B 实测缺口:时区已按环境切换,语言恒 en-US):新增 `--fingerprint-language=<tag 或逗号列表>`(0001 开关表 + 0002 透传 + 0003/0004b 白名单共 28 个);三处同源:① `Navigator::GetAcceptLanguages()`/`WorkerNavigator::GetAcceptLanguages()` 优先返回开关值(`navigator.language` 取首项、`languages` 取全列表);② `content::RendererMain` 里按首标签调用 `base::i18n::SetDefaultIcuLocale`(162 的 pass-key API;上游只在 ChromeOS 分支给 renderer 设,Android 的 ICU 默认因此停在 en-US,`Intl.*` 忽略 `navigator.language`),`RenderThreadImpl::GetLocale()` 同步优先开关(`Platform::DefaultLocale`/`Locale::DefaultLocale` 一致);③ `StoragePartitionImpl::InitNetworkContext()` 里按 Profile 读清单(0020 同一通道)把开关值展开成 Chrome 风格 q 列表写入 `NetworkContextParams::accept_language`(本环境网络上下文的所有请求带一致的 `Accept-Language`) | 缺口已补:Console `EnvSwitches` 自 0032 起下发 `--fingerprint-language=<languages 逗号列表>`(此前从未下发,页面语言一直跟宿主 en-US)。`patches_check` 28 条顺序重放通过;✅ ReDroid x64 回归:env 的 `language`/`languages`/`locale` A=en-SG、B=ja-JP,`languageMatchesLocale=true`,各两次稳定;✅ `Accept-Language` 请求头抓包(2026-12-22,经 0028 修复):A=`en-SG,en;q=0.9,en-US;q=0.8`、B=`ja-JP,ja;q=0.9,en-US;q=0.8,en;q=0.7` |
| 0025 | `0025-aurora-fingerprint-gn.patch` | M1 接线(自研):`components/ungoogled/aurora_fingerprint_bridge.{h,cc}`(读当前作用域 `--fingerprint` → `aurora::fp::Seed::FromPassphrase` → `DeriveSubkey(label)` → 64 hex;走 0004b 覆盖表,浏览器进程 per-env 生效);`components/ungoogled/BUILD.gn` 加桥的两个 source 与 `//aurora/fingerprint` 依赖;`kernel/aurora/fingerprint/{BUILD.gn,DEPS}` 随源码由 `scripts/gn_gen.sh` 复制进 `src/aurora/fingerprint` | 桥接桩测试(无语义/有种子/与核心逐字节一致/空 label/域隔离/0004b 作用域覆盖与恢复)通过;`patches_check` 26 条顺序重放通过 |
| 0028 | `0028-aurora-env-cmdline-fallback.patch` | 自研(实测根因:content_shell 的 M1 启动路径 `am start --esa commandLineArgs` 只把开关放在命令行,调试启动形态下 `ShellBrowserContext::GetPath()` 指向的 `content_shell` 目录里没有 `aurora-env.switches` 清单文件可读(该目录是持久化的,并非 in-memory) → 浏览器进程侧消费点(0020 代理/DoH/QUIC、0021 media 盐、0027 `Accept-Language` 头)在命令行/调试启动形态下全部落空,恒为原生值):① `content/browser/renderer_host/aurora_env_switches.cc` 新增 `ReadEnvSwitchesFromCommandLine()`(按同一白名单从 `base::CommandLine` 收集开关,仅当命令行带 `--fingerprint` 时返回,**正式壳有清单文件时不受影响**),`ReadEnvSwitchesForPartition()` 找不到清单且路径为空/无文件时回退它;② `AuroraMediaDeviceIDSaltForContext()` 删掉 `path.empty()` 提前 return(改为直接调 `ReadEnvSwitchesForPartition(path)` 走回退),否则 M1 永远拿不到派生盐;③ 白名单补上 0022 遗漏的 `switches::kFingerprintSensors`(此前传感器开关在渲染进程靠 0002 直达,浏览器进程侧白名单缺席);`kAllowedEnvSwitches` 去 `constexpr`(元素是外部 `const char[]` 地址,天然非常量表达式) | `patches_check` 30 条顺序重放通过;✅ ReDroid x64 回归(2026-12-22,31 补丁包):`Accept-Language` A=`en-SG,en;q=0.9,en-US;q=0.8` / B=`ja-JP,ja;q=0.9,en-US;q=0.8,en;q=0.7`;media 权限枚举生效:A=3 audioinput/0 videoinput/3 audiooutput、B=1/1/3(video-count=0 截断命中),deviceId 同环境两次冷启动一致、非 default 的哈希跨环境不同,标签合成(不再出现 `Fake ...` 原值);首次上机同时暴露 0021 截断崩溃 → 0029 |
| 0029 | `0029-media-truncation-raw-consistency.patch` | 自研(x64 30 补丁包实测崩溃:0028 让盐/上限在 content_shell 生效后,场景 A 的 `--fingerprint-media-video-count=0` 触发 `media_devices_manager.cc:1503` `Check failed: raw_device_infos.size() == translated_device_infos.size() (1 vs. 0)`):0021 只截断翻译后的 `translation[i]`、原始枚举 `enumeration` 原样下传,而 `ComputeVideoInputCapabilities()`/`GetAudioInputCapabilities()` 都有 `CHECK_EQ(raw.size(), hashed.size())`(162 基线为硬 CHECK)。修复:`OnDevicesEnumeratedAndRanked()` 拷贝 `raw_enumeration`,截断 `translation[i]` 时同步截断 `raw_enumeration[i]`,并把 `raw_enumeration` 传给 `GetAudioInputCapabilities()`;仅影响 video-input/audio-input,与上限同一判定 | `patches_check` 31 条顺序重放通过;✅ ReDroid x64 回归(2026-12-22):不再崩,`overall_hash` A=`7c8a30be`×2、B=`462721a4`×2 稳定且互异;差异段 env/hardware/canvas/canvasBlob/webgl/geometry/audio/fonts/media(9 段),webrtc/sensors/hygiene 一致;arm64 同补丁包由 run 50935975112 `build (2)` 发布(sha256 `b8b61073…`);2026-12-22 R1 回归页新增 `persistence`/`threads` 观察字段(hygiene 全局属性计数变化)后新基线 A=`b03bafea`/B=`9bf8da58`,差异段集合不变 |
| 0030 | `0030-aurora-persistent-profile.patch` | 自研(R1 实测暴露两个问题:所有环境共用 content_shell 默认目录 → 跨环境 localStorage/IndexedDB 共享;`ShellContentBrowserClient` 未给 NetworkContext 配置 `file_paths` → cookie 是 in-memory,`document.cookie` 不跨 force-stop 保留、profile 下无 `Cookies` 文件):① `ContentShellActivity.java` 新增 extra `aurora.envId` + `aurora.envSwitches`(String[]),onCreate 在 CommandLine 初始化阶段先追加 `commandLineArgs`(调试端口/旧 Console 兼容)、再把开关清单原子写到内核自己的 `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches` 并追加 `--user-data-dir=<envId>/profile`(envId 限 `[A-Za-z0-9._-]{1,64}`;无 aurora extras 时 no-op);onNewIntent 收到不同 envId 时提示重新从 Console 启动并 finish(进程内 CommandLine 只初始化一次);② `ConfigureNetworkContextParams()` 为非 OTR 非内存 Profile 配置持久化网络路径(`data_directory=<profile>/Network`、`cookie_database_name=Cookies`、`http_cache_directory=Network/Cache`、`http_server_properties_file_name`、`transport_security_persister_file_name`) | `patches_check` 32 条顺序重放通过;x64 32 补丁包(run 50951036698,sha256 `67de188c…`)+ ReDroid `device-regress --env-extras --clear-data --settle-ms 32000` 实测:PASS —— 同环境冷重启 cookie/localStorage/IndexedDB 三项全部读回(Cookies SQLite 行 `aurora_persist, is_persistent=1`,需停留 ≥32s 因为 Chromium cookie 批量提交间隔 30s,force-stop 是 SIGKILL),A→B 零泄漏,各环境 `files/AuroraEnvs/<envId>/profile/` 独立;9 段差异不变;新基线 hash A=`50686e49`/B=`28fb6569`(与 R1 基线仅 `env.reducedMotion` 与 `geometry.g2` 差异,ReDroid 重建后渲染基线变化) |
| 0031 | `0031-fix-doh-stale-resolver-crash.patch` | 自研(真机冒烟暴露:x64/arm64 32 补丁包经 Console 启动内核**必闪退**,`Fatal signal 11 (SIGSEGV) fault addr 0x0 in tid NetworkService`,而只带 `--fingerprint-proxy` 或纯指纹开关不崩):0020 在 `MakeURLRequestContext()` 为 DoH 覆写新建 standalone resolver 时传了 `enable_stale=true`,被包成上游 `StaleHostResolver`;其 `CreateServiceEndpointRequest()` 是 `NOTIMPLEMENTED()+return nullptr`,Happy Eyeballs v3 / 连接路径对返回的 `ServiceEndpointRequest` 直接 `->Start()`(不判空) → 启动期空指针崩溃。Console 默认清单恒带 `--fingerprint-doh-template`,故经 Console 启动必崩;x64 回归场景此前从不带 DoH/代理开关所以从未暴露(0031 起回归场景 A/B 都加 DoH+禁 QUIC)。修复:① `network_context.cc` DoH 覆写分支 `CreateStandaloneResolver` 改 `enable_stale=false`(与上游 `CreateHostResolver` 一致,保留 `enable_caching` 按环境缓存);② `net/dns/stale_host_resolver.cc` 把 `CreateServiceEndpointRequest` 改为转发内层 resolver,消除同类潜在空指针 | `patches_check` 33 条顺序重放通过;✅ x64 33 补丁包(run 50980271996,sha256 `fa5b00a2…`)ReDroid:旧 Console 21 开关清单(含死代理+DoH)启动存活 >10s,`device-regress --env-extras --clear-data --repeat 2 --settle-ms 32000` 通过且基线不变(A=`50686e49`×2 / B=`28fb6569`×2,9 段差异);新 Console 模板直连环境 19 开关启动存活;arm64 同补丁包(run 50980281133,sha256 `75b65448…`)已发 Release |
| 0032 | `0032-aurora-ua-version-and-tablet-mobile.patch` | 自研(真机冒烟截图暴露的两处 UA 自相矛盾):① `navigator.userAgent`/`User-Agent` 头是 content_shell 的非正式版本号 `Chrome/999.0.0.0`,而 UA-CH(`Sec-CH-UA`/`fullVersionList`/`uaFullVersion`)是 0004 换过的 `162.0.8228.27` —— 两者一比即判定假浏览器;`GetProductAndVersion()` 在 `--fingerprint-brand-version` 存在时改用其主版本拼 `major.0.0.0`(`Chrome/162.0.0.0`,UA Reduction 规范格式),经 `ungoogled::HasFingerprintSwitch` 读取(浏览器进程按 Profile 范围同样生效)。② 平板/桌面形态(`--fingerprint-form-factors=tablet|desktop`)UA-CH 是 `Sec-CH-UA-Mobile:?0` / `formFactors=[Tablet]`,UA 串却还带 ` Mobile`(真实 Android 平板 UA 无此后缀);`GetUserAgentInternal()` 在 tablet/desktop 形态不再追加。Console 同步补 `--fingerprint-language` 下发。⚠️ 34 补丁实测发现 content_shell 的浏览器进程 UA 由 `ShellContentBrowserClient::GetUserAgent()` 自己拼(不走 embedder_support),0032 对 content_shell 不生效 → 由 0033 补上 | `patches_check` 34 条顺序重放通过;x64/arm64 34 补丁包构建 + ReDroid/真机复测(见 docs/07 0032 记录) |
| 0033 | `0033-aurora-content-shell-ua.patch` | 自研(34 补丁包实测:0032 未改到 content_shell 的 UA 串):`ShellContentBrowserClient::GetUserAgent()` 自己用 `CONTENT_SHELL_MAJOR_VERSION` 拼 `Chrome/999.0.0.0` + ` kUseMobileUserAgent` 加 ` Mobile`,不走 embedder_support。修复:用 `content::aurora::ReadEnvSwitchesForPartition(browser_context()->GetPath())` 读环境清单(R2 起开关在 `<envId>/aurora-env.switches` 文件里,浏览器进程 CommandLine 上没有,第一版改法读 CommandLine 实测仍 999),按 `fingerprint-brand-version` 主版本拼 `Chrome/<major>.0.0.0`,`fingerprint-form-factors=tablet|desktop` 时不加 ` Mobile` | ✅ x64 36 补丁包(run 51010217470,sha `82d92e80…`)/arm64 run 51010228952(`e45b81bf…`)已发 Release;ReDroid:手机 UA=`Chrome/162.0.0.0 Mobile Safari`、平板 UA=`Chrome/162.0.0.0 Safari`(无 Mobile),经 Console 完整清单启动 UA 一致且 languages/Accept-Language 正确;R2 回归通过(见 docs/07) |
| 0034 | `0034-aurora-parallel-env-slots.patch` | 自研(R3 第 1 步:两个环境可同时存活、互不可见):① manifest 新增 `AuroraEnv0Activity`/`AuroraEnv1Activity`,分别 `android:process=":env0"/":env1"`、独立 `taskAffinity`、`launchMode=singleTask`、`exported=true`(显式组件启动,不声明 intent-filter);② 新增两个空子类 Activity,仅覆写 `getAuroraEnvSlot()` 返回 0/1;③ `ContentShellActivity`:新增 `getAuroraEnvSlot()`(基类 -1 保持老入口)、`AURORA_ACTION_STOP("org.aurora.action.STOP_ENV")`(Console"停止环境":显式组件 + 该 action,onCreate/onNewIntent 立即 finishAndRemoveTask+killProcess 结束本槽进程)、onNewIntent 收到不同 envId 时也结束整个进程(只 finish 会让下次启动沿用旧 CommandLine)、日志补 slot;④ `ContentShellApplication`:把进程名 `:envN`(纯数字后缀)也判为浏览器进程(否则被当子进程 → LibraryLoader=PROCESS_CHILD、不设 PathUtils 前缀、不初始化 ApplicationStatus/NetworkChangeNotifier)。服务槽无需分区:内容子进程用 `bindIsolatedService(instanceName)`(instanceName 含 pid),同一 isolated 服务组件可多实例(Chrome 单浏览器多 renderer 即如此)。**⚠️ 后续实测修正(0035):该结论只对 isolated 的 renderer 服务成立;privileged/GPU 服务是固定进程且单客户端绑定,双槽并行时槽 1 会卡在 GPU 通道超时 → 见 0035** ✅ x64 37 补丁包(run `51035651990`,sha256 `e2284dfc…`)ReDroid:双槽(槽0 A/槽1 B)同时存活且各有独立 renderer,同站读写 cookie/localStorage 互不可见(各读回自己的 nonce),UA/Accept-Language/时区/语言各自正确;`STOP_ENV` 只结束目标槽;同槽换 envId 结束旧进程不加载新页,再启为全新环境;老入口 `ContentShellActivity` 兼容;R2 回归 PASS(基线 A=`11ec36da`/B=`72c3b42c` 不变) |
| 0035 | `0035-aurora-slot1-child-services.patch` | 自研(R3 修双槽并行致命缺陷):槽 1(`:env1`)专用 privileged/GPU 子进程服务,修 `FATAL browser_gpu_channel_host_factory.cc:51 Timed out waiting for GPU channel`(槽 1 窗口白屏/黑屏、自检不回报、Console 空包)。根因:上游 `PrivilegedProcessService0..4` 是固定进程 `:privileged_process0..4` 且 `ChildProcessService` 单客户端,两个浏览器进程都从 slot 0 分配 → 槽 1 绑定到槽 0 的 GPU 进程却收不到响应。改动:① 新增 `AuroraEnv1PrivilegedProcessService0..4`(extends `PrivilegedProcessService`)与 `AuroraEnv1SandboxedGpuProcessService0..1`(extends `SandboxedGpuProcessService`)共 7 个类;② manifest 声明为独立进程 `:env1_privileged_process0..4`/`:env1_sandboxed_gpu_process0..1`;③ `ChildProcessCreationParamsImpl.getPrivilegedServicesName()`/`getSandboxedGpuServicesName()` 在进程名以 `:env1` 结尾时返回槽 1 前缀(槽 0/主进程不变);④ BUILD.gn 补 7 个 sources | ✅ x64 38 补丁包(run `51065891406`,sha256 `036ab282…`)ReDroid 实测:槽 0 手机(Pixel 8 Pro/Android 15,`en-SG`/`Asia/Singapore`,screen `448x997`)+ 槽 1 桌面(Windows 11,`en-US`/`America/Los_Angeles`,screen `1920x1080`,UA-CH 品牌/机型/平台版本/形态/架构全桌面)同时存活,`ps` 见 `:privileged_process0` 与 `:env1_privileged_process0` 两套独立 privileged 进程 + 各自 renderer,两环境均 1s 内自检回报(`reportedAt>0`),logcat 无 `Timed out waiting for GPU channel`/SIGABRT;Console 0.3.1 详情页双槽均「已启动 · 自检通过」。arm64 38 补丁包见下条构建记录 | 


### `aurora-env.switches`(环境开关清单,0003 的输入)

```
# 每行一个开关,# 开头为注释;放在该环境的 Profile 目录下
--fingerprint=<由 seed 派生的 32 hex 字符,不写种子本身>
--fingerprint-platform=android
--fingerprint-platform-version=15.0.0
--fingerprint-brand=chrome
--fingerprint-brand-version=162.0.8228.0
--fingerprint-device-model=Pixel 8 Pro
--fingerprint-form-factors=mobile
--fingerprint-webrtc-policy=disable_non_proxied_udp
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
- **现状(Console 已实现)**:`console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt` 负责渲染、`EnvWriter.kt` 原子写(目录 0700/文件 0600)、`seed/EnvSeed.kt` 派生(`HMAC-SHA256(master, "aurora:v1:env|"+envId)` 的 hex)、`vault/MasterSeedVault.kt` 用 Android Keystore AES-GCM 包裹主种子;`ProfileStore.save/delete` 已联动。注意:`--fingerprint-screen-width/-height` 是 CSS px,而 Profile 存物理像素,Console 除以 dpr 后四舍五入写出(1344×2992@3x → 448×997)。
- **brand 取值**:`chrome` / `edge` / `opera` / `vivaldi`(上游语义)。Android 上用 `chrome`(UA-CH 里的显示名本来就是 `Google Chrome`);不写种子本身、只写派生 hex 是为了命令行/`ps` 不泄露主种子。
- **为什么后写覆盖先写**:`base::CommandLine` 同名开关是 map 赋值。`0002` 的全局透传因此退化成"默认值",环境清单是"该环境的真实值"。
- **为什么要有白名单**:能写 Profile 目录就能写这个文件,若不筛名字,等于能往渲染进程塞 `--no-sandbox`。

## 下一步队列

**2026-12-20 重排**:旧的 0006~0023 编号作废(以本表为准)。0008~0018、0004b、0018b 与 0019~0023 已全部落地(明细见上表),表中保留原评估备注备查;剩余 0017b / 0011b 待做(0018c 视口联动已落地,见上表)。**0024**(tls-http2-coherence)评估后**不做**,编号留空不补(零补丁文件);**0025**(M1 GN 接线,编号取在不占 0019~0024 预留位之后)已落地,见上表。重排的原因是把 14 条
上游补丁先整批试打了一遍(见下"批量试打结果"),按"能自动落的先落、有依赖的排在
依赖之后、要人工修的往后放"排。

| # | Slug | 上游来源 | 注入点 | 依赖字段 | 状态 / 要改什么 |
|---|---|---|---|---|---|
| 0004b | `ua-browser-side-env` | 自研(补 0004 缺口) | 按 `BrowserContext`/`StoragePartition` 路径读环境清单:导航请求头(`client_hints.cc`)、WebContents 级 UA 串 / UA-CH 覆盖(与 0020 同机制) | 品牌/版本/platform/机型(浏览器进程侧) | ✅ **已合入**(见上表):导航 UA 与 UA-CH 请求头已按 Profile 读 `aurora-env.switches`;WebContents 级 override 仍走 DevTools 语义 |
| 0008 | `webgl-gpu-info` | 011(122KB) | `webgl_rendering_context_base.cc`、`webgl2_rendering_context_base.cc`、新增 `webgl_fingerprint.{h,cc}`、`components/ungoogled/webgl_config_data.h` | gpu | ✅ **已合入**(见上表;原评估备注保留) 自动打上(`-F3`),但三处要改:① `StringToUint64(种子)` → `SeedSelect`,否则恒选 config[0];② fuzz 把 `GL_VENDOR` 分支的指纹块插到了 `return` 之后(死代码),要挪回 `return` 前;③ `platform=android` 目前直接 `return nullptr`(只有 windows/macos 配置表)→ 要么补 Android GPU 配置池,要么先接受"Android 人格不伪装 GPU"(缺口) |
| 0009 | `webgl-read-pixels` | 016 | 同上 | 种子 | ✅ **已合入**(见上表;原评估备注保留) 自动打上(`-F3`),依赖 0008(include 其头)与 0011(`ShuffleSubchannelColorData`) |
| 0010 | `webgl-getparameter-timing` | 020 | `webgl_fingerprint.{h,cc}` + `webgl_rendering_context_base.cc` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 自动打上(`-F3`),依赖 0008;需过一遍种子用法 |
| 0011 | `canvas-base-noise` | Cromite `Multiple-fingerprinting-mitigations`(GPL-3,自研适配) | `static_bitmap_image.{h,cc}`、`image_data_buffer.cc`、`base_rendering_context_2d.cc`、`canvas_async_blob_creator.cc`、`runtime_enabled_features.json5` 等 | 种子 | ✅ **已合入**(见上表;原评估备注保留) **新增**:上游 `012` 假定 148 树里已有 Bromite 的 `ShuffleSubchannelColorData(const void*, const SkImageInfo&, int, int)`,我们基线没有;Cromite 那份签名是 `(const SkPixmap&, int, int)`,要按 162 基线重写成上游 012/013/016 认的签名 |
| 0012 | `canvas-image-data` | 012 | `base_rendering_context_2d.cc`、`image_data_buffer.cc`、`static_bitmap_image.cc` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 6 个 hunk 冲突;依赖 0011 |
| 0013 | `canvas-to-data-url` | 013 | `html_canvas_element.cc` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 自动打上(`-F3`);依赖 0011 的函数签名 |
| 0014 | `canvas-measure-text` | 015 | `base_rendering_context_2d.cc` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 1 个 hunk 冲突;依赖 0012(同一函数上游改两次) |
| 0015 | `client-rects` | 014 | `document.cc`、`element.{cc,h}`、`range.cc`、`quad_f.{cc,h}` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 5 个 hunk 冲突(`element.*` 那部分与 007 相关,而 007 暂不采用 → 只取 DOMRect/QuadF 侧) |
| 0016 | `audio` | 003 | `offline_audio_context.cc` | 种子 | ✅ **已合入**(见上表;原评估备注保留) 2 个 hunk 冲突 |
| 0017 | `fonts` | 006(或 Cromite Android 字体补丁) | `font_cache.cc` / `font_cache_android.cc` | fonts | ✅ **已合入**(见上表;原评估备注保留) 1 个 hunk 冲突 |
| 0018 | `screen-and-viewport` | 自研(上游只定义开关无消费点) | `core/frame/screen.cc`、`window.cc`、`visual_viewport.cc` | 分辨率/DPR/orientation | ✅ **已合入**(见上表;原评估备注保留) |
| 0019 | `webrtc-leak-guard` | Cromite `webRTC-do-not-expose-local-IP-addresses` | `modules/peerconnection/*`、`ungoogled_switches.*` | 策略/代理 | ✅ **已合入**(见上表):环境清单 `--fingerprint-webrtc-policy` → port allocator 配置与 relay 强制 |
| 0020 | `per-profile-network` | 自研 + Cromite `DoH-improvements` | `network_context_impl.cc`、`net/proxy_resolution/*` | 代理/DoH/QUIC | ✅ **已合入**(见上表):代理/DoH/QUIC 三个浏览器进程开关 + `InitNetworkContext` 注入 + standalone resolver;代理认证记缺口;⚠️ 初版 `enable_stale=true` 致 DoH 环境启动崩溃,已由 0031 修复 |
| 0021 | `media-devices` | 自研 + Brave farbling 参考 | `content/public/browser/content_browser_client.cc`(默认盐)、`content/browser/media/media_devices_util.*`、`content/browser/renderer_host/media/media_devices_manager.cc` | media.* | ✅ **已合入**(见上表):环境盐派生 + 数量截断 + 标签合成;缺口见下表 |
| 0022 | `sensors` | 自研 | `modules/sensor/sensor_proxy.cc`、`modules/device_orientation/{device_orientation,device_motion}_event_pump.cc` | 种子 | ✅ **已合入**(见上表) |
| 0023 | `telemetry-off` | ungoogled core 选摘 | `content/shell/common/shell_origin_trial_policy.cc`(唯一远程可控面) | — | ✅ **已合入**(见上表) |
| 0024 | `tls-http2-coherence` | 自研评估(零代码改动) | `net/http2`、`boringssl`(不动) | 版本 | ✅ **评估完成:不做**(2026-12-21)。TLS/HTTP2 指纹由内核编译期决定且版本池已锁内核同期 162,天然自洽;QUIC 默认禁用(0020)少暴露 HTTP/3 面;仅未来跨大版本伪装才需要动网络栈(评估记录见 docs/06 §1.7) |

### 批量试打结果(14 条上游补丁 × 162.0.8228.0,在 0001~0005 之上)

做法:每条上游补丁**各自**在干净树上试 `git apply`(精确),不行再用 GNU
`patch -F3`(容许 3 行模糊);能打上的就留下,统计落不下的 hunk。

| 结果 | 上游补丁 |
|---|---|
| `git apply` 精确落上(4) | 005、009、010、021(已合入为 0006/0007) |
| 需 `-F3` 模糊才落上(5) | 007、011、013、016、020 |
| 落不下(5) | 003(2 hunk)、006(1)、012(6)、014(5)、015(1) |

**"能打上"不等于"能用"**,逐条看下来三类问题(0008~0017 已把 14 条全部消化:能自动落的重放、落不下的按语义重写;结论见上表):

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
| 浏览器进程其余 per-env 消费点 | 0004b 已接上导航 UA 与 UA-CH 请求头(按 `BrowserContext::GetPath()` 读清单 + `ScopedFingerprintSwitchOverrides`);浏览器进程里其它读 `--fingerprint-*` 的地方(如后续 0019~0022 的网络/WebRTC/媒体策略)仍需各自装作用域,否则拿到的是全局默认值。开启 `is_overriding_user_agent`(DevTools)的导航按显式 override 优先,不走环境 UA | 在各补丁内按需接(用 0004b 的同一个作用域助手);同机制归 0020 |
| 三个上游噪声 flag 未被消费 | `--fingerprinting-canvas-image-data-noise` / `-measuretext-noise` / `-clientrects-noise` 仍在 0001 定义、0002/0003 白名单里,但 0011~0016 的实际启停改成了 `--fingerprint` + `--disable-spoofing=<面>`(面:canvas/gpu/audio/sensors…);也就是说只写 flag 关不掉某一面,Console 已改为同时写 `--disable-spoofing` | 若要与上游语义完全兼容,在 0011b 统一让 flag 参与判定;在此之前以 disable-spoofing 为准 |
| Android 平板 `mobile` 位 | ✅ 已由 0018b 解决:`--fingerprint-form-factors=tablet` 置 `mobile=false` + `form_factors={"Tablet"}`;不给开关时仍是 0004 的 `mobile=true` | 0018b |
| `form_factors` | ✅ 已由 0018b 覆盖(`--fingerprint-form-factors`);不给开关时保留原生值 | 0018b |
| WebRTC 策略覆盖面 | 0019 只作用于渲染进程创建的 `RTCPeerConnection`(port allocator + 配置转换);`relay` 要求页面自带 TURN,否则 fail-closed 连接失败;`getConfiguration().iceTransportPolicy` 仍回显页面请求值;应用内置的 WebRTC/WebTransport 等非 Blink 路径不在覆盖内 | 0019 覆盖常规路径,其余按需扩展 |
| 只改时区不改时钟 | `--timezone` 只换 ICU 默认时区;`Date.now()` / `performance.now()` 仍是真实 UTC 时间,不改时钟偏移与时间加速 | 不做(指纹面只要求时区一致) |
| Android GPU 池是典型值 | 0008 新增的 5 款 Android 配置(Adreno 740/730、Mali-G715/G610、Xclipse 920)参数取公开 WebGL report 的移动 GLES 典型值(纹理 16384、varying 60 分量、片元 uniform 224 向量、MSAA 4x),不是逐机型真机采样;真机换数据只改 `webgl_config_data.h` 数组 | 后续真机采样校准;linux 平台仍不伪装(无池) |
| 视口联动的剩余缺口 | ✅ 屏幕/视口/DPR/媒体查询一致性已由 0018c 解决(`innerWidth`、`clientWidth`、`outer*`、`@media (width)/(resolution)`、`matchMedia` 与 `screen.*`/`devicePixelRatio` 同源);剩余:不仿真屏幕方向(orientation/angle 保持真实值,与 0018 一致);桌面人格下 `outer*` 仍按原窗口尺寸;合成器仍按真实 DPR 栅格化(JS/媒体查询看到的是仿真 DPR,上游 DevTools 设计) | 方向/桌面 outer 按需另立补丁 |
| 媒体设备数量只截断不填充 | 0021 的 `--fingerprint-media-*-count` 是上限语义:真实设备数少于配置值时按真实数呈现,不填假设备(填充会破坏 getUserMedia 按 ID 打开的自洽);audiooutput 数量未收敛;`camera/microphone=virtual:*` 的采集注入属 M2 | M2 虚拟源时一并做填充与 audiooutput |
| getUserMedia/track.label 不在枚举层覆盖内 | 0021 只覆盖 `enumerateDevices()` 的返回(盐派生 ID/groupId、数量、合成标签);`getUserMedia` 返回的流设备 `label`(`MediaStreamTrack.label`)与打开被隐藏设备的请求仍走原生(枚举层已隐藏的设备页面拿不到 ID,常规无法引用) | M2 在 MediaStreamManager 请求路径按 persona 拦截 |
| chrome 层遥测不进包但 M2 会进 | 组件更新器/Safe Browsing/UKM/Pings/Domain Reliability 都在 chrome 层,当前 content_shell_apk 不含这些代码,M1 抓包无 telemetry 域名;M2 切 `chrome_public_apk` 时必须重做 0023 式审计(参考 ungoogled core 的 disable-crash-reporter / disable-domain-reliability 等)并补 0003 白名单外的强制关闭 | M2 切包时做,登记为 M2 硬性验收项 |
| Origin-Trial 回开开关不进环境清单 | `--aurora-enable-origin-trials` 是 debug 用普通命令行 switch,浏览器/渲染进程都要传;若 M2 需要 per-env 控制(某些环境允许实验特性),要把它加进 0003 白名单 + Console 输出 | 按真机需求评估 |
| 代理认证未接 | 0020 的 `--fingerprint-proxy` 只支持无凭据的 `scheme://host:port`(`net::ProxyConfig` 没有凭据字段);Console 的 `proxy.auth_ref`(`vault://proxy/...`)只存储不生效,遇到 407 代理认证的出口会弹原生认证框或失败 | M2 切 `chrome_public_apk` 时在 NetworkDelegate/认证缓存层接入 |
| 字体只伪装 android 人格 | 0017 仅在 `platform=android` 时把字体集合收敛到 AOSP 白名单;`platform=windows/macos` 时 Android 宿主上既没有桌面字体也不能替换,字体面不自洽 | 0017b(随附字体包)或桌面版内核 |
| 音频只覆盖离屏渲染 | 0016 扰动 `OfflineAudioContext` 结果样本(音频指纹主入口);实时 `AudioContext` 的 `AnalyserNode` 读回未处理(实时数据本身随时间变,无稳定指纹) | 不做(除非发现稳定用法) |
| 画布噪声入口不全 | 0012/0013/0009 覆盖 getImageData / toDataURL / toBlob / convertToBlob / WebGL readPixels;`drawImage(canvas)` → WebGL `texImage2D(canvas)` / `OffscreenCanvas` 转 `VideoFrame` / WebGPU 读回尚未覆盖 | 0011b 扩展(若真机回归页出现差异) |
| 闭影子根 | 上游 007 的 `fakeShadowRoot` 未采用,闭模式 `attachShadow` 的 root 仍拿不到 | 不做(不做增表面的补丁) |
| 版本池是静态表 | `fingerprint_data.h` 里 Chromium/Edge/Android 版本号随基线手动刷新 | 升内核时随 `CHROMIUM_VERSION` 一起改 |

## 验证方式

- **纯逻辑**:`kernel/aurora/fingerprint/` 的 C++ 单测(派生、噪声、6 条一致性规则)在 `checks` 里跑。
- **能不能打上**:`tools/patches_check.py`(十几秒,不用 4 小时编译),`checks` 的 `patches` job。
- **设备侧回归页**(M1 之后):同环境两次启动读数哈希一致;主线程 / Worker / iframe 三处一致;JS 的 UA-CH 与抓包一致;`Function.prototype.toString` 仍是 native;`Object.getOwnPropertyNames` 集合与原生一致。

## 当前状态

- [x] 补丁框架 `scripts/gn_gen.sh` / `tools/patches_check.py`(CI `patches` job)
- [x] 指纹核心 `kernel/aurora/fingerprint/`(65569 项断言通过;0025 起随 `gn_gen.sh` 进 `//aurora/fingerprint` 并链接,实编验证见 CI `kernel-build` 16 分片)
- [x] 0001 开关组件、0002 透传 + 依赖、0003 按环境追加
- [x] 0004 UA/UA-CH(渲染进程侧:UA-CH、navigator.platform、UA 串品牌/平台;上游 002 适配 162 基线 + 种子模型 + Android)
- [x] 0004b 浏览器进程侧按 BrowserContext 注入(导航请求头 UA 与 UA-CH;`ScopedFingerprintSwitchOverrides` + `ReadEnvSwitchesForPartition` 缓存,见上表)
- [x] 0005 时区(per-env,`--timezone`;上游 018 语义,实现改为 `Init()` 装一次 + 忽略宿主变更,不破坏 DevTools override)
- [x] 0006 自动化信号(webdriver / headless UA)、0007 硬件并发与设备内存(种子选池)
- [x] 0008~0010 WebGL 三条(种子改 SeedSelect、修 fuzz 落点、补 Android GPU 池 5 款、readPixels、时序)
- [x] 0011~0014 canvas 家族(自研噪声底座 + getImageData/EncodeImage + toDataURL + measureText)
- [x] 0015~0018 client rects、audio、fonts(Android 白名单)、screen/DPR
- [x] 0018b UA-CH 形态位(`--fingerprint-form-factors=mobile|tablet|desktop` → form_factors + mobile)
- [x] 0019 WebRTC 出口策略(`--fingerprint-webrtc-policy`:port allocator 配置 + relay 强制 `kRelay`,含 `--disable-spoofing=webrtc`)
- [x] 0020 每环境网络出口(`--fingerprint-proxy/-doh-template/-disable-quic` + standalone resolver;代理认证记缺口)
- [x] 0021 媒体设备枚举伪装(种子派生盐 + 数量截断 + 标签合成;不填充/track.label 记缺口)
- [x] 0022 传感器读数合成(Generic Sensor 唯一出口 + 两个 pump)
- [x] 0023 摘 ungoogled core(去遥测,收敛为 Origin Trials 默认禁用)
- [x] 0024 TLS/HTTP2 一致性评估 —— **评估完成:不做**(零代码;约束见 docs/06 §1.7)
- [x] 0025 GN 接线(`//aurora/fingerprint` + `components/ungoogled` 桥接)

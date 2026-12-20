# 指纹回归页(M1 实机验证用)

`aurora-report.html` 是单文件、无外部资源、无第三方请求的指纹读数页:在 Aurora Core(或任意
Chromium 内核)里打开,点「采集」得到各指纹面的读数与**稳定性哈希**;URL 加 `?auto=1` 会自动
采集并写入页面底部的 `<pre id="out">`,方便 `adb` / 无头浏览器抓取。

## 页面采集的面(与内核补丁对应)

| 段 | 内容 | 对应补丁 |
|---|---|---|
| `env` | UA、`navigator.platform`、UA-CH 高熵(`model`/`platformVersion`/`formFactors`/`fullVersionList`…)、时区/语言、`screen.*`、`devicePixelRatio`、`inner/outer/clientWidth`、媒体查询(分辨率/DPR/指针) | 0004 / 0004b / 0005 / 0018 / 0018b |
| `hardware` | `hardwareConcurrency`、`deviceMemory`、`maxTouchPoints` | 0007 |
| `canvas` | 固定场景的 `getImageData` 像素哈希、`toDataURL` 哈希、`measureText` 多字体度量、单字符宽度 | 0011 / 0012 / 0013 / 0014 |
| `canvasBlob` | `toBlob` 产出的 PNG 字节哈希 | 0012 |
| `webgl` | `getParameter`(能力/限制/UNMASKED)、`getShaderPrecisionFormat`、`getContextAttributes`、扩展列表、渲染后 `readPixels` 哈希 | 0008 / 0009 / 0010 |
| `geometry` | 固定元素 `getBoundingClientRect` / `getClientRects` / `offset*` | 0015 |
| `audio` | `OfflineAudioContext` 渲染的 `Float32Array` 字节哈希与统计 | 0016 |
| `fonts` | 通用族宽度 + 30 个常见/厂商字体存在性探测 | 0017 |
| `media` | `enumerateDevices()` 数量、标签、`deviceId`/`groupId` 哈希 | 0021(待做) |
| `webrtc` | 本地 ICE 候选、mDNS 比例、SDP 是否含私网 IP(只做本地收集,不连 STUN) | 0019(待做) |
| `sensors` | 传感器/方向接口存在性(仅探测) | 0022(待做) |
| `hygiene` | 关键原型方法 `Function.prototype.toString` 是否仍 `[native code]`、`fakeShadowRoot`、`navigator` 属性集合、全局属性集合哈希 | 反检测纪律 |

## 哈希口径(为什么能跨重启比对)

- 每段有一个**稳定性哈希** `hashes.<段>`,只由该段的指纹读数算出:
  - `hardware` 排除 `navigator.connection`(downlink/rtt 是网络实时估计);
  - `webrtc` 排除 SDP/ufrag/mDNS 主机名(每次会话随机),只看是否暴露真实内网 IP、是否全 mDNS;
  - `fonts` 的字体存在性与宽度、`audio` 的采样位模式、`canvas` 的像素/编码哈希都是确定性的。
- `overall_hash` 只由 `hashes` 这 12 个值串联哈希;原始字段里的会话易变值(如 `collected_at`、
  `connection.downlink`、SDP)不进哈希,但保留在完整 JSON 里供排查。
- 判定:**同环境两次冷启动 `overall_hash` 应相同;不同环境应不同**;某一段异常(如真机 WebGL
  不可用)记为 `{"error": ...}` 并在 `hashes` 里记 `error`,不影响其余段。

已在本地无头 Chrome(156,无 GPU / 无音频设备的 Linux 容器)验证:CDP 实时模式连续两次采集
11 段正常、`webgl` 段为 `webgl unavailable`,`overall_hash` 两次一致(`b3a90e0e`)。

## 在 M1 的 `content_shell_apk` 上手动验证(无需 Core 壳)

`ContentShellActivity` 原生支持 Intent extra `commandLineArgs`(String[]),会追加到命令行,
正好用来在 Core 壳落地前验证全部补丁与 per-env 开关:

```bash
# 1) 起一个本地 HTTP 服务并在设备上反代(或直接把 html push 到 /sdcard 用 file:// 打开)
python3 -m http.server 8000 --directory tools/regression &
adb reverse tcp:8000 tcp:8000

# 2) 每次换环境前先杀进程(ContentShellActivity 的 onNewIntent 会忽略 commandLineArgs)
adb shell am force-stop org.chromium.content_shell_apk

# 3) 用环境 A 的开关启动(--esa 是逗号分隔的 String[]:每项一个开关;
#    这里有 16 个开关,足以覆盖 0001~0018b;屏幕宽高是 CSS px = 物理 1344x2992 / dpr 3)
adb shell am start -n org.chromium.content_shell_apk/.ContentShellActivity \
  -a android.intent.action.VIEW \
  -d 'http://localhost:8000/aurora-report.html?auto=1' \
  --esa commandLineArgs \
'--fingerprint=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef,--fingerprint-platform=android,--fingerprint-platform-version=15.0.0,--fingerprint-brand=chrome,--fingerprint-brand-version=162.0.8228.0,--fingerprint-device-model=Pixel 8 Pro,--fingerprint-form-factors=mobile,--fingerprint-screen-width=448,--fingerprint-screen-height=997,--fingerprint-device-scale-factor=3,--fingerprint-hardware-concurrency=9,--timezone=Asia/Singapore,--fingerprinting-canvas-image-data-noise,--fingerprinting-canvas-measuretext-noise,--fingerprinting-client-rects-noise'

# 4) 读数在设备页面上直接显示(点「复制 JSON」拿走);也可以 `adb forward` + chrome://inspect
#    连 DevTools 在 Console 里跑 collectAll() 取 JSON。
#    换环境 B 时重复 step 2 的 force-stop,再换种子/机型/屏幕开关启动。

> 注:`commandLineArgs` 走的是**命令行开关**路径(0001/0002),不经过 0003/0004b 的
> `aurora-env.switches` 文件读取;文件读取要等 Core 壳把环境目录建出来后由 `ProfileStore`
> 写入并用 `com.aurora.core` 启动。两条路径读的是同一批开关,所以补丁行为在这里都能验。
> 后续 Console 的 `ControlClient` 也会在阶段 0 兼容 `content_shell_apk` 的调试启动。

## 真机回归步骤(首批)

1. 安装流水线产出的 `content_shell_apk`(Release 资产 `aurora-<rev>` 里自带 APK)。
2. 按上面的方式给环境 A 的开关启动,记录 `overall_hash` 与 12 段哈希。
3. **重启后**同环境再采一次:`overall_hash` 必须一致。
4. 换环境 B 的种子/机型/屏幕再采:`overall_hash` 必须不同,且 `env`/`canvas`/`webgl`/`audio`/
   `geometry`/`fonts` 段至少各自有差异(不是只有 `env` 变)。
5. 用 `tools/patches_check.py` 之外再看两件事:
   - `hygiene` 段:关键方法 `toString` 仍是 `[native code]`,`fakeShadowRoot` 不存在;
   - `webrtc` 段:`rawLocalIps` 为空(或仅 mDNS),不出现 `192.168.*` / `10.*`。

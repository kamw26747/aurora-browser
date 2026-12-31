# 指纹回归页(M1 实机验证用)

`aurora-report.html` 是单文件、无外部资源、无第三方请求的指纹读数页:在 Aurora Core(或任意
Chromium 内核)里打开,点「采集」得到各指纹面的读数与**稳定性哈希**;URL 加 `?auto=1` 会自动
采集并写入页面底部的 `<pre id="out">`,方便 `adb` / 无头浏览器抓取。

## 附带页面

- `smoke.html`:Aurora 环境自测页(早期快速自检用,无外部依赖),直接在设备浏览器打开或经本地静态服务访问。

## 页面采集的面(与内核补丁对应)

| 段 | 内容 | 对应补丁 |
|---|---|---|
| `env` | UA、`navigator.platform`、UA-CH 高熵(`model`/`platformVersion`/`formFactors`/`fullVersionList`…)、时区/语言(`navigator.language/languages`、`Intl` locale)、`screen.*`、`devicePixelRatio`、`inner/outer/clientWidth`、媒体查询(分辨率/DPR/指针)、一致性检查 | 0004 / 0004b / 0005 / 0018 / 0018b / 0018c / 0027 |
| `hardware` | `hardwareConcurrency`、`deviceMemory`、`maxTouchPoints` | 0007 |
| `canvas` | 固定场景的 `getImageData` 像素哈希、`toDataURL` 哈希、`measureText` 多字体度量、单字符宽度 | 0011 / 0012 / 0013 / 0014 |
| `canvasBlob` | `toBlob` 产出的 PNG 字节哈希 | 0012 |
| `webgl` | `getParameter`(能力/限制/UNMASKED)、`getShaderPrecisionFormat`、`getContextAttributes`、扩展列表、渲染后 `readPixels` 哈希 | 0008 / 0009 / 0010 |
| `geometry` | 固定元素 `getBoundingClientRect` / `getClientRects` / `offset*` | 0015 |
| `audio` | `OfflineAudioContext` 渲染的 `Float32Array` 字节哈希与统计 | 0016 |
| `fonts` | 通用族宽度 + 30 个常见/厂商字体存在性探测 | 0017 |
| `media` | `enumerateDevices()` 数量、标签、`deviceId`/`groupId` 哈希(`groupId` 是 per-document 盐,随页面加载变化,不进稳定性哈希) | 0021 / 0029 |
| `webrtc` | 本地 ICE 候选、mDNS 比例、SDP 是否含私网 IP(只做本地收集,不连 STUN) | 0019 |
| `sensors` | 传感器/方向接口存在性(进哈希)+ 主动取样读数(原始 JSON 取证) | 0022 |
| `hygiene` | 关键原型方法 `Function.prototype.toString` 是否仍 `[native code]`、`fakeShadowRoot`、`navigator` 属性集合、全局属性集合哈希 | 反检测纪律 |
| `persistence` | 每次写一个新的随机 nonce 到 cookie / localStorage / IndexedDB,并读回上一次冷启动留下值;只做取证与跨重启对比,不进稳定性哈希 | R1 探针(R2 持久化验收) |
| `threads` | 主线程 / Blob Web Worker / 同源 about:blank iframe 执行同一段探针(UA、platform、language(s)、hardwareConcurrency、画布 `getImageData` 哈希);报告三处一致性,不进稳定性哈希 | R1 探针(0011b/0007 覆盖检查) |

## 哈希口径(为什么能跨重启比对)

- 每段有一个**稳定性哈希** `hashes.<段>`,只由该段的指纹读数算出:
  - `hardware` 排除 `navigator.connection`(downlink/rtt 是网络实时估计);
  - `webrtc` 排除 SDP/ufrag/mDNS 主机名(每次会话随机),只看是否暴露真实内网 IP、是否全 mDNS;
  - `fonts` 的字体存在性与宽度、`audio` 的采样位模式、`canvas` 的像素/编码哈希都是确定性的;
  - `media` 只哈希 `kind`/`label`/`deviceIdHash`(0021 的 persistent 盐使其跨冷启动稳定);
    `groupIdHash` 的盐按 Chromium 原生设计是 per-document,随页面加载变化,只留在原始 JSON 取证。
- `overall_hash` 只由 `hashes` 这 12 个值串联哈希;原始字段里的会话易变值(如 `collected_at`、
  `connection.downlink`、SDP、`viewport.outerWidth/outerHeight`)不进哈希,但保留在完整 JSON
  里供排查。`outer*` 在 WebView/无头容器里冷启动时可能尚未布局(实测 Android WebView 两次
  冷启动 360/495 → 0/0),不属于设备指纹,因此不进稳定性哈希。
- 判定:**同环境两次冷启动 `overall_hash` 应相同;不同环境应不同**;某一段异常(如真机 WebGL
  不可用)记为 `{"error": ...}` 并在 `hashes` 里记 `error`,不影响其余段。

已在本地无头 Chrome(156,无 GPU / 无音频设备的 Linux 容器)与 Android 14 ReDroid 的
System WebView(125,SwiftShader 软件渲染)上验证:
- 无头 Chrome:CDP 实时模式连续两次采集 11 段正常、`webgl` 段为 `webgl unavailable`,
  `overall_hash` 两次一致(2026-12-20 实测 `49ab10c6`);
- ReDroid WebView:12 段全部正常、两次冷启动 `overall_hash` 均为 `fcd7b2e1`
  (含 WebGL/OfflineAudioContext/字体/WebRTC 段)。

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

> 注:`commandLineArgs` 走的是**命令行开关**路径(0001/0002);正式壳由 Core 把
> `aurora-env.switches` 写到环境目录、内核按 `StoragePartition::GetPath()` 向上读(0003/0004b)。
> 注:`ShellBrowserContext::GetPath()` 返回应用私有的
> `DIR_ANDROID_APP_DATA/content_shell`(持久化目录,支持 `--user-data-dir`),并非 in-memory;
> 调试启动形态下浏览器进程侧落空的真正原因是没有 `aurora-env.switches` 清单文件在目录树里。
> **0028** 因此让 `ReadEnvSwitchesForPartition()` 在无清单时回退到 `ReadEnvSwitchesFromCommandLine()`
> (仅命令行带 `--fingerprint` 时生效),浏览器进程侧消费点(0020 网络/0021 media 盐/0027
> `Accept-Language` 头)在调试启动形态下同样生效。两条路径读的是同一批开关。

## 真机回归步骤(首批)

1. 安装流水线产出的 `content_shell_apk`(Release 资产 `aurora-<rev>` 里自带 APK)。
2. 按上面的方式给环境 A 的开关启动,记录 `overall_hash` 与 12 段哈希。
3. **重启后**同环境再采一次:`overall_hash` 必须一致。
4. 换环境 B 的种子/机型/屏幕再采:`overall_hash` 必须不同,且 `env`/`canvas`/`webgl`/`audio`/
   `geometry`/`fonts` 段至少各自有差异(不是只有 `env` 变)。
5. 用 `tools/patches_check.py` 之外再看两件事:
   - `hygiene` 段:关键方法 `toString` 仍是 `[native code]`,`fakeShadowRoot` 不存在;
   - `webrtc` 段:`rawLocalIps` 为空(或仅 mDNS),不出现 `192.168.*` / `10.*`。

## 自动回归(一条命令)

`device-regress.mjs` 把上面的手动步骤自动化(无 npm 依赖,Node ≥ 22):

1. 起本地静态服务 + `adb reverse`,让设备访问 `aurora-report.html?auto=1`;
2. 每个场景 `am force-stop` 后带 `--esa commandLineArgs` 冷启动
   (`--remote-debugging-port` 由工具自动追加,不需要写进场景);
3. 经 DevTools 协议等 `#out` 出结果(不依赖手动点/复制),存原始 JSON 与截图;
4. 同一场景跨冷启动比 `overall_hash`(失败会指出哪些段不稳定),不同场景比 `overall_hash`
   与段级差异。

```bash
# 已连好设备后的常规回归(可选 --apk 先安装)
node tools/regression/device-regress.mjs --serial 127.0.0.1:5555 \
  --apk dist/aurora-core-arm64.apk --out tools/regression/device-out

# 只跑一个场景 / 只跑一次 / 换目标包(M2 的 chrome_public_apk)
node tools/regression/device-regress.mjs --only A-pixel8-android15 --repeat 1
node tools/regression/device-regress.mjs \
  --package com.android.chrome --activity com.google.android.apps.chrome.Main
```

- 场景定义在 `scenarios.json`(A:Pixel 8 Pro/Android 15/新加坡;B:Pixel 9/Android 14/东京)。
  0031 起 A/B 都带 `--fingerprint-doh-template=https://dns.google/dns-query` 与
  `--fingerprint-disable-quic`(对齐 Console 默认清单;没有 DoH 就覆盖不到 0020 的启动崩溃路径,
  代理开关因回归页走 adb reverse 本地 HTTP 不加入场景,另做 Console 启动稳定性手测)。
  每个开关值里**不能有逗号**(`--esa` 是逗号分隔的 `String[]`);改了机型/种子/屏幕请成对
  更新两组,否则跨场景对比可能只有 `env` 一段不同。两个场景都带
  `--use-fake-device-for-media-stream --use-fake-ui-for-media-stream`(让 ReDroid 有可枚举的
  假摄像头/麦克风,否则 0021 的计数截断与合成标签无从体现),A 的
  `--fingerprint-media-video-count=0`(只留音频输入)与 B 的默认计数形成对照。
- 每次运行还会把回归页那次请求的**请求头**记进结果 JSON 的 `net` 字段
  (`userAgent`/`acceptLanguage`/`secChUa`/`secChUaMobile`/`secChUaPlatform`),并在终端摘要打印
  `Accept-Language=... | UA-CH=...`:用来核对 0004/0004b/0018b 的请求头与 JS 侧 UA-CH 一致、
  0027 的 `Accept-Language` 按环境切换(0028 修复后才会在调试启动形态出现)。
- **R1 扩展判定(2026-12-22)**:`device-regress.mjs` 会自动校验并用 `compare.py` 复算:
  - `net`:UA 请求头 == JS `navigator.userAgent`;同环境两次请求头一致;`Accept-Language`
    随环境语言切换;
  - `persistence`:同环境冷重启读回上一次 nonce;跨环境读回上一场景标记时报"泄漏"
    (M1 共用一个 `content_shell` 目录,现状确实泄漏 localStorage/IndexedDB,待 R2 修复;
    `compare.py --strict-isolation` 可把泄漏判 FAIL);
  - `threads`:主线程/iframe/Worker 读数一致(现状全一致,含 OffscreenCanvas 画布噪声)。
  - `--clear-data` 开始前 `pm clear` 目标包(做持久化/隔离对比时需要干净起点);
    `--settle-ms <ms>` 采集后停留再 force-stop(排查 cookie 落盘/定时 flush 时用)。
- **R2 验收(内核 0030,`--env-extras`)**:
  - `--env-extras`:指纹开关走 Intent extra `aurora.envSwitches` + `aurora.envId`,内核
    `ContentShellActivity` 把它们写到**内核自己**的 `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches`
    并追加 `--user-data-dir=<envId>/profile`;**非指纹开关**(devtools 端口、测试夹具
    `--use-fake-device-for-media-stream`/`--use-fake-ui-for-media-stream`)走 `commandLineArgs`
    ——内核 0028 的 `kAllowedEnvSwitches` 只收指纹开关,夹具开关放进清单会被白名单丢弃
    (media 段会退化成真实设备枚举)。不传该选项时仍是 M1 的命令行全量直传(默认,保证旧路径可回归)。
  - `scenarios.json` 给每个场景固定 `envId`(A=`env_r2_pixel8_a`、B=`env_r2_pixel9_b`):
    同环境跨冷重启复用同一 Profile 目录(验持久化),A/B 落到不同目录(验隔离)。
  - 典型命令(先干净起点,四轮 A1,A2,B1,B2;注意 `--settle-ms 32000` 见下):
    ```bash
    node tools/regression/device-regress.mjs --serial 127.0.0.1:5555 \
      --apk aurora-core-x64.apk --out /tmp/device-out-r2 --clear-data --env-extras \
      --repeat 2 --settle-ms 32000 --no-screenshot
    python3 tools/regression/compare.py --strict-isolation --labels A1,A2,B \
      /tmp/device-out-r2/A-pixel8-android15.1.json /tmp/device-out-r2/A-pixel8-android15.2.json \
      /tmp/device-out-r2/B-pixel9-android14.1.json
    ```
    (`compare.py` 取 3 个文件:`A1,A2` 同环境 + `B` 另一环境;B 的第二轮重复性看 regress 汇总)
  - 判定要点:同环境冷重启 `cookie`/`localStorage`/`idb` 三个都读回(`--strict-isolation` 下
    要求三项全读回,缺一即 FAIL);A→B 无泄漏;`--settle-ms` 不能省:
    - Chromium `SQLitePersistentCookieStore` **每 30 秒批量提交**一次(`kCommitInterval=30s`),
      `am force-stop` 是 SIGKILL,会丢掉未提交窗口内的 cookie 写;停留 ≥32 秒才落盘
      (实测:5 秒后 `Cookies` 表仍为空,32 秒后出现 `aurora_persist` 行,`is_persistent=1`)。
    - `localStorage` leveldb 也有秒级提交延迟(5 秒停留即可,32 秒更稳)。
    - 这是 Chromium 自身行为(正常退出/后台 flush 才即时);Console 切换环境用 force-stop 时
      最近 ≤30s 的 cookie 变更会丢,记入产品限制(后续可在切环境前优雅退出或缩短提交间隔)。
- **R2 实测结论(32 补丁 x64 包,ReDroid;`--env-extras --clear-data --repeat 2 --settle-ms 32000`)**:
  - 同环境冷重启三项全读回(A1→A2 cookie/localStorage/idb 均为 A1 nonce),A→B 零泄漏;
  - 文本输出新基线 hash:A=`50686e49`×2、B=`28fb6569`×2(12 段中 9 段环境差异;与 R1 基线
    `b03bafea`/`9bf8da58` 只差 `env.media.reducedMotion` 与 `geometry.g2`,前者是 ReDroid
    容器重建后系统设置重置、后者是内联 span 字体度量量化差异,均与清单通道无关);
  - **33 补丁包(0031,DoH/禁 QUIC 已进 A/B 场景)复跑同一命令:结果完全一致**
    (A=`50686e49`×2 / B=`28fb6569`×2、三项全读回、零泄漏、`--strict-isolation` PASS) ——
    既验证 DoH 场景启动不崩,也证明 0031 不影响任何指纹面;
  - **36 补丁包(0033,UA 串对齐 UA-CH)**:A=`11ec36da`×2 / B=`72c3b42c`×2(9 段差异),
    三项持久化/零泄漏/`--strict-isolation` 全部 PASS;UA 由 `Chrome/999.0.0.0` 变为
    `Chrome/162.0.0.0`(A 手机带 ` Mobile`,B 平板形态不带),UA-CH 与其余 8 段不变。
  - `cmdline_seen` 在未 root 的设备上只能读到进程名(读 `/proc/<pid>/cmdline` 需要 `adb root`);
    验 0030 是否生效直接看设备 `files/AuroraEnvs/<envId>/profile/` 下的 `Network/Cookies`、
    `LocalStorage`、`IndexedDB` 是否各自独立,或 `adb logcat -s ContentShellActivity` 看
    `Aurora: env=... switches=... profile=...`。
- **R1 实测现状(31 补丁 x64 包,ReDroid)**:
  - `Sec-CH-UA-*` 请求头恒为空的原因已查明:content_shell 的 `ShellBrowserContext` 从未
    `SetClientHintsControllerDelegate`,`GetClientHintsControllerDelegate()` 返回 nullptr,
    `navigation_request.cc` 的 UA-CH 头注入分支因此整体跳过——是 content_shell 的缺口,
    不是 0004b 缺陷(JS 侧 `navigator.userAgentData` 正常:Android/162/model/formFactors 均按环境);
    切 `chrome_public_apk` 后才有真实 delegate,届时需重新抓包验收 0004b 的 `client_hints.cc` 覆盖;
  - `document.cookie` 未跨 `am force-stop` 冷启动保留(localStorage/IndexedDB 正常,停留 40s
    也不落盘,profile 目录下无 `Cookies` 文件)→ **R2 持久化验收风险项**,需在 R2 确认
    `--user-data-dir` 后是否仍是 in-memory cookie store,必要时在 0030 处理;
  - 新探针让 `hygiene` 段的 `windowKeysCount`/`globalPropsHash` 变了(顶层函数成为 window 属性),
    `overall_hash` 基线由 A=`7c8a30be`/B=`462721a4` 变为 **A=`b03bafea`/B=`9bf8da58`**
    (仍各两次稳定,9 个差异段不变)。
- 输出在 `device-out/`:每次的原始 JSON、截图、汇总 `summary.json`(`device-out/` 已被
  `.gitignore` 忽略,里面含测试种子)。
- 退出码:0 全部通过;1 判定不通过(不稳定或跨场景 `overall_hash` 相同);2 环境/参数错误。
- 启动 10s 后连续查不到目标进程会直接抓 logcat 崩溃行报错(如 ABI 不匹配的
  `UnsatisfiedLinkError`),不用等满 `--timeout`。
- `device-regress.mjs --help` 查看全部选项。

## 离线判定(不给设备也能跑)

`compare.py` 对任意 2~3 份采集 JSON 做同样口径的判定,适合:手动点页面导出的结果、
Prompts 之外的复采、或把两轮 APK 的结果放在一起比。

```bash
# A vs B:检查 8 个"应随环境变化"的段是否真的变了(未变会指出对应补丁/回归页原因)
python3 tools/regression/compare.py a.json b.json

# A1 vs A2(同环境稳定性) + A vs B(环境差异)
python3 tools/regression/compare.py a1.json a2.json b.json
```

输出:12 段判定表、未变化段的补丁提示(如 `canvasBlob` 未变 → 0026 未生效;
`geometry` 未变且无 `g4` → 旧回归页)、字段级差异采样;有扩展字段时再打印
「协议层请求头(net)」「持久化与隔离(persistence)」「Worker/iframe 一致性(threads)」三节。
`compare.py` 现在也直接接受 `device-regress` 的原始结果文件(带 `{result, net}` 包装,会自动解包)。
退出码 0=全部通过。

### 在沙箱里起一台安卓(ReDroid,无需 KVM)

沙箱没有 `/dev/kvm`,官方模拟器起不来;用容器化的 ReDroid(Android 14,x86_64 宿主 +
`libndk_translation` 转译 arm64,SwiftShader 软件渲染):

```bash
docker run -d --rm --privileged --name redroid -p 5555:5555 \
  -v /root/redroid-data:/data redroid/redroid:14.0.0-latest \
  androidboot.redroid_width=720 androidboot.redroid_height=1280 \
  androidboot.redroid_dpi=320 androidboot.redroid_fps=30 \
  androidboot.redroid_gpu_mode=guest androidboot.use_memfd=1
adb connect 127.0.0.1:5555
adb install -r dist/aurora-core-arm64.apk
```

- `14.0.0_64only-latest` 的 `abilist` 是 `x86_64,arm64-v8a`(装不了 32 位 APK);
  `14.0.0-latest` 带 `armeabi-v7a`。arm64 APK 两个镜像都能跑(走
  `ndk_translation(aarch64)`;Kiwi 137 arm64 的 Chromium 实测能冷启动)。
- 图形是 guest 软件渲染(720×1280@320 约 30fps),Chromium 冷启动比真机慢;WebGL 的
  `UNMASKED_RENDERER` 等读数是 SwiftShader 的值,与真机不可比。**可复现性判定**(同环境
  两次冷启动一致、不同环境不同)与补丁行为验证有效。
- 首次启动后建议关掉系统动画(减少软件渲染开销):
  `adb shell settings put global window_animation_scale 0`(另两个 `*_animation_scale` 同理)。

## 并行环境槽(0034)手动验证

0034 起内核 manifest 有 `AuroraEnv0Activity` / `AuroraEnv1Activity`(独立进程 `:env0`/`:env1`、
独立 taskAffinity)。两个环境可同时在两个槽里存活,互不可见;`STOP_ENV` 只结束指定槽。

```bash
# 槽 0 启环境 A(用 scenarios.json 里的开关,逗号分隔 --esa;值里不要有逗号)
adb shell am start -n org.chromium.content_shell_apk/.AuroraEnv0Activity \
  -a android.intent.action.VIEW -d 'http://localhost:8099/report?env=A&nonce=A1' \
  --es aurora.envId env_r2_pixel8_a --esa aurora.envSwitches "$(paste -sd, <<< "$SWITCHES_A")"
# 不 force-stop,直接在槽 1 启环境 B
adb shell am start -n org.chromium.content_shell_apk/.AuroraEnv1Activity \
  -a android.intent.action.VIEW -d 'http://localhost:8099/report?env=B&nonce=B1' \
  --es aurora.envId env_r2_pixel9_b --esa aurora.envSwitches "$(paste -sd, <<< "$SWITCHES_B")"

adb shell 'ps -A | grep content_shell'      # 期望 :env0 与 :env1 两个浏览器进程 + 各自 sandboxed renderer

# 只停止槽 1(槽 0 继续存活)
adb shell am start -n org.chromium.content_shell_apk/.AuroraEnv1Activity \
  -a org.aurora.action.STOP_ENV
```

验收点(2026-12-22 x64 37 补丁包实测):两槽同 URL 各自写 cookie/localStorage 后复访互不可见;
UA/Accept-Language/时区/语言随所在进程各自正确;`STOP_ENV` 只结束目标槽;同槽直接换 envId 会
结束旧进程且不加载新页,再启动得到全新环境;老入口 `ContentShellActivity`(主进程)仍兼容。
注意:停止/换环境走 `killProcess(SIGKILL)`,最近 ≤30s 的 cookie 变更可能未落盘。


## Console 自检页(0.3.0,无 root 验证)

Console 0.3.0 起,点「启动环境」会把内核窗口指向 Console 进程内的 127.0.0.1 临时 HTTP 自检页;
内核里的页面采集 UA / UA-CH / 语言 / 时区 / 屏幕 / GPU 并回报 Console,详情页状态从
「启动中…」变为「已启动 · 自检通过」并列出实际读数。设置页可关闭「启动时打开指纹自检页」。
自检页与回报只在本机回环,不访问外网;不需要 adb/root。

**Console 0.3.1 / 内核 0035 起(双槽并行必装,缺一不可)**
- 两个槽并行启动前,确认内核是 **38 补丁及以后**(含 0035)。旧内核双槽并行时槽 1 约 30s 后
  `FATAL browser_gpu_channel_host_factory.cc:51 Timed out waiting for GPU channel`,表现为
  槽 1 白屏/黑屏、不回报、Console 一直「启动中…」或记录为空。0035 后 `ps -A | grep content_shell`
  应同时看到 `:privileged_process0`(槽 0)与 `:env1_privileged_process0`(槽 1)。
- 同槽切换环境(例如槽 0 已有环境 A,又把环境 B 指到槽 0)由 Console 0.3.1 负责:先发 `STOP_ENV`,
  400ms 后启动并在 1600ms 再补发一次(第一次可能撞上 STOP 拉起的过渡进程);若第一次已成功,
  第二次只会 `onNewIntent` 重载同页,不会重启。看到「已启动 · 自检通过」即成功。
- 自检页 `http://127.0.0.1:<port>/selftest` 是回环地址,Chromium 对 `127.0.0.1/8`/`localhost`/
  `[::1]` 隐式绕过代理:环境配直连还是代理都能打开自检页;配了失效代理只影响外站,不影响自检。
- 若 Console 长时间在后台被系统回收:0.3.1 用前台服务 `SelfTestService` 保活(通知栏常驻
  「Aurora Console 自检服务」),端口写入 `selftest_port` 复用;杀进程后重开 Console 端口不变。

**Console 0.3.2**
- 自检页改为首帧渲染全部 11 张卡片(同步字段立即填值,UA-CH 高熵值异步回填只改文本并预留高度),
  进入页面不再"先空页再整批插入"导致闪动/布局跳变。
- 启动环境时,若槽位 owner 未知(清过 Console 数据/重装,但槽里还有上次的内核进程),也会先发
  `STOP_ENV`、400ms 后启动、1600ms 再补发一次,避免旧进程按"换环境"吃掉首次启动导致黑屏/空包。


## R4 内核长尾(0036/0037/0038 + Console 0.3.3~0.3.5)手动验证

`r4-probe.html` 是 R4 探针页(单文件):采集 `enumerateDevices()` 各类数量、`getUserMedia`
返回 track 的 `label` / `getSettings().deviceId`(并与 enumerateDevices 同设备标签对照)、
以及 `new VideoFrame(canvas)` → `copyTo()` 的 RGBA 字节哈希(同环境两次一致)。结果既渲染在
页面上,也会 `POST /result`(同源;用下面的小服务收集)写到文件。

```bash
# 1) 起探针服务(建议带 POST 落盘;简单起见可用 python -m http.server 读页面后看页面文本)
adb reverse tcp:8099 tcp:8099
# 2) 媒体探针需要假采集设备(ReDroid 没有真实相机/麦克风);带上 0036 的 audio-output 开关
adb shell am force-stop org.chromium.content_shell_apk
adb shell am start -n org.chromium.content_shell_apk/.ContentShellActivity \
  -a android.intent.action.VIEW -d 'http://localhost:8099/r4-probe.html' \
  --esa commandLineArgs '--fingerprint=<64hex>,--fingerprint-platform=android,--fingerprint-media-video-count=2,--fingerprint-media-audio-count=2,--fingerprint-media-audio-output-count=2,--use-fake-device-for-media-stream,--use-fake-ui-for-media-stream'
```

验收点:
- `media.counts.audiooutput <= 2`(ReDroid 原生 3 → 被 0036 截断为 2;`--fingerprint-media-audio-output-count=0` 时恒为 0);
- `media.tracks.audio[0].label` / `media.tracks.video[0].label` 不再是 `Fake Default Audio Input` /
  `fake_device_0`,而是与 `matchesEnumerateLabel` 相同的合成标签(0036 用 `Source()->Id()` 即盐后
  device_id,`default`/`communications` 按 index 0 处理);换环境(不同种子)标签按各自盐独立取池;
- `videoFrame.run1.hash == videoFrame.run2.hash`(同环境稳定),且与无 0037 时的哈希不同;换环境不同;
  `--disable-spoofing=canvas` 时回到未扰动值。

### 0038 代理账密(407 自动应答)

本地起需要 Basic 鉴权的 HTTP 代理:直接用仓库自带 `tools/regression/aurora_proxy_auth_test.py`
(单文件、Python 3 零依赖,`python3 tools/regression/aurora_proxy_auth_test.py --port 8888 --user demo --pass secret123`;
启动时打印本机局域网 IP,日志逐条标「无凭据/密码错误/鉴权通过」并累计计数,
同时支持 HTTP 绝对 URI 转发与 HTTPS `CONNECT` 隧道)。

- ReDroid/CI 路径:用 `adb reverse tcp:8888 tcp:8888` 暴露给设备;
- 真机(无 adb/root)路径:手机与电脑连同一个 Wi-Fi,Console 里代理 host 填脚本打印的电脑 LAN IP
  (Windows 首次运行需允许防火墙入网);代理类型选 HTTP(选 SOCKS5 时 Console 提示不支持账密);

Console 0.3.3 编辑器「网络」卡片里选 HTTP 代理,
填 host/端口/代理用户名/密码 → 保存。凭据不进 profile JSON,加密存
`<filesDir>/vault/proxy_creds.bin`(Keystore AES-256-GCM,别名 `aurora_proxy_creds_v1`),
清单里出现 `--fingerprint-proxy=http://user:pass@host:port`(userinfo 百分号编码)。

```bash
# 环境 A/B 分别配 http://user:secret123@localhost:8888 与 http://user2:secret456@localhost:8889
# 用各自清单直接启槽 0/槽 1,访问经代理的测试页(或 Console 里启动后在内核地址栏输入 URL)
adb shell am start -n org.chromium.content_shell_apk/.AuroraEnv0Activity \
  -a android.intent.action.VIEW -d 'http://172.17.0.1:8097/proxy-ok' \
  --es aurora.envId <envA> --esa aurora.envSwitches "$(paste -sd, <<< "$SWITCHES_A")"
adb shell am start -n org.chromium.content_shell_apk/.AuroraEnv1Activity \
  -a android.intent.action.VIEW -d 'http://172.17.0.1:8097/proxy-ok' \
  --es aurora.envId <envB> --esa aurora.envSwitches "$(paste -sd, <<< "$SWITCHES_B")"
```

验收点:代理日志先收到 407 挑战后的带 `Proxy-Authorization` 重发且鉴权成功(A/B 各自代理账号);
目标页正常打开、无登录框;两环境并行时出口互不影响;未配凭据的代理仍按原生 407 行为;
SOCKS5 不下发 userinfo(0038 只覆盖 HTTP/HTTPS)。

**实测结果(2026-12-23,x64 40 补丁包 run `51237382177`,sha256 `356baa7b…`,ReDroid 14)**:
- 媒体/画布:带 `--use-fake-device-for-media-stream --use-fake-ui-for-media-stream` 与
  `--fingerprint-media-audio-output-count=2 --fingerprint-media-audio-count=2` 时,
  `counts={total:5,audioinput:2,audiooutput:2,videoinput:1}`(原生 audiooutput=3);
  `tracks.audio[0].label="Built-in microphone"`(deviceId=`default` 7 字符)、
  `tracks.video[0].label="camera1 0, facing front, orientation 270"`,两者 `matchesEnumerateLabel`
  均命中;`videoFrame.run1.hash == run2.hash == "51831288"`,`changedVsCanvas=true`(旧 38 补丁为 `da907ed5`)。
  `--disable-spoofing=canvas` 得到 `canvasPixelHash=51cd49c8`、`videoFrame` 回到 `da907ed5`;
  注意 `am --esa` 会按逗号切数组,单值里带逗号(如 `--disable-spoofing=media,canvas`)会被拆坏,
  测多个禁项请用 Console 清单或分次测试。
- 代理:错密码 `--fingerprint-proxy=http://user:wrongpass@localhost:8888` 只产生 1 条无
  `Proxy-Authorization` + 1 条错误 Basic 共 2 条请求后停止(修复前会重试到 `kMaxRestarts=32`);
  正确凭据先 407 再无感重发 200,GET 与 HTTPS CONNECT 均 `auth_ok=true`,页面显示 `origin-ok`/白页正常渲染。
- Console 0.3.3 版本闸门:装 40 补丁内核后 `shared_prefs/aurora_console_slots.xml` 中
  `r4_probe_supported=true`(旧 38 补丁包为 `false`),经 Console 启动槽 0 环境后
  `ps` 见 `:env0` 与 `:privileged_process0`。
- Console 0.3.4 自检页(真机无 adb 可自测 R4):启动环境后自检页首屏即见
  「媒体设备计数 / 媒体轨道标签 / VideoFrame 读回」与顶部按钮;ReDroid 40 补丁 x64 实测
  `audioin=1 audioout=1 videoin=0 total=2`(未授权占位)、
  `vf1=fb5fe120 vf2=fb5fe120 canvas=f03b8c44 · PASS(0037 生效)`;点「测麦克风/摄像头标签」
  后无设备环境显示 `audio 失败: Not supported | video 失败: Requested device not found`。
  真机允许权限后该行应显示合成标签并与 `enumerateDevices` 标签「一致」;Console 详情页
  「自检结果」也显示这三行读数。
  **真机补充(重要)**:`content_shell` 在 Android 上不接原生摄像头/麦克风采集,即使系统已授权
  `getUserMedia` 也直接返回 `NotSupportedError: Not supported`(不是 0036 失败)。要验证 0036
  轨道标签/设备计数,改用 Console 0.3.5 环境详情页的「R4 自测启动(假媒体设备)」按钮
  (仅本次启动追加 `--use-fake-device-for-media-stream --use-fake-ui-for-media-stream` 到
  `commandLineArgs`,不写环境清单;同槽同环境会强制重启进程),启动后再点「测麦克风/摄像头标签」。
  ReDroid 实测该路径:`audioin=2 audioout=2 videoin=1 total=5`、
  `audio="Built-in microphone" 一致 | video="camera 1, facing back, orientation 90" 一致`、
  `canvas=f03b8c44 vf1=fb5fe120 vf2=fb5fe120 · PASS(0037 生效)`;真机 arm64 上 0.3.4 自检页
  已实测 0037 PASS(手机 `canvas=6bfb1243 vf=bfbaec0c`、平板 `canvas=66905ff0 vf=d0f70dfd`,
  同环境两次一致且两环境不同)。
  **真机 0.3.5 自测启动结果(arm64)**:手机环境 `audioin=2 audioout=2 videoin=1 total=5`、
  `audio="Built-in microphone" 一致 | video="External camera 0" 一致`(0036 通过);平板环境
  `audioin=1 audioout=1 videoin=0 total=2`、`audio="Built-in microphone" 一致 | video="camera2 1,
  facing back, orientation 90" 未匹配` —— 平板模板 `camera=none` → `--fingerprint-media-video-count=0`,
  枚举里本来就没有摄像头可对比,轨道标签仍是 0036 的合成池名(不含真机相机名),属预期。
  Console 0.3.6 起该情况显示为 `未匹配(枚举 videoinput=0:模板 camera/microphone=none 或上限 0,标签已合成,属预期)`。

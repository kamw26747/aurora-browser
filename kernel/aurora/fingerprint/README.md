# aurora/fingerprint — 内核侧指纹运行时核心

> 无第三方依赖的 C++17 实现:确定性噪声流 + 人格一致性校验。
> 进入 Chromium 后作为 `//aurora/fingerprint` 目标被 Blink 各 patcher 调用;当前可独立编译做单测。

## 文件

| 文件 | 内容 |
|---|---|
| `aurora_fingerprint.h/.cc` | SHA-256 / HMAC-SHA256、`Seed`、`NoiseStream`、`ApplyCanvasNoise`、`ApplyAudioNoise`、`FingerprintConfig`、`ValidateCoherence` |
| `aurora_fingerprint_test.cc` | 已知向量(SHA-256/HMAC RFC 4231)、派生确定性、域隔离、噪声幅度/Alpha/均值、校验规则 R1/R2/R5/R6/N1 |

## 运行测试

```bash
g++ -std=c++17 -O2 -Wall -Wextra -Werror -I kernel/aurora/fingerprint \
    kernel/aurora/fingerprint/aurora_fingerprint.cc \
    kernel/aurora/fingerprint/aurora_fingerprint_test.cc \
    -o /tmp/aurora_fp_test && /tmp/aurora_fp_test
# 期望输出:checks=65569 failures=0
```

## 设计要点

- **纯函数**:输出只由 `(seed, label, index)` 决定 → 重启后逐字节一致,浏览器进程与 renderer 可独立计算。
- **域隔离**:`canvas2d:raster`、`webgl:readpixels`、`audio:samples`、`sensors:accel` 等标签各自独立派生。
- **噪声批量生成**:`NoiseStream` 用 HMAC 输出做 xoshiro128** 状态,每 64 个 32 位字重播种;全屏 4M 像素加噪约几十毫秒量级(实测范围见 Phase 0/Phase 1 基准)。
- **种子分级**:主种子只在浏览器进程;下发 renderer 的是 `DeriveSubkey(...)` 子密钥;配置 JSON 只存 `seed_ref`。
- **幅度边界**:Canvas ±2/255、音频 ~1.5e-6、文本宽度 150ppm —— 人眼/人耳不可辨,但足以改变指纹哈希;`ValidateCoherence` 对越界值直接拒绝。

## 移植到 Chromium 时的替换点

| 本文件实现 | Chromium 内替代 |
|---|---|
| `Sha256/HmacSha256` | `base::SHA256` / `crypto::hmac::SignSha256`(或保留,零依赖且可单测) |
| `std::string` / `std::vector` | `std::string` / `base::span`(避免拷贝) |
| `FingerprintConfig` 字段 | 与 `WebPreferences.fingerprint` 的 mojom 结构一一对应 |

## 尚未实现(Phase 1 任务)

- `ApplyWebGLNoise`(readPixels 的 4 通道布局)/ `ClampWebGPLimits` / `ScaleTextWidth`
- 传感器噪声的时间分桶与平滑(避免高频抖动被识别为"人工噪声")
- 配置 JSON 解析(Chromium 侧用 `base::JSONReader`),以及 `seed_ref` → 子密钥的解析

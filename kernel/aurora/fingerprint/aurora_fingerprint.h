// Aurora Fingerprint Runtime — 内核侧确定性噪声与人格校验核心(无外部依赖)
//
// 设计约束(见 docs/02-架构设计.md §4.2/§4.4):
//   1. 纯函数:输出只由 (seed, label, index) 决定,与进程、时间、地址无关 ->
//      "重启后逐字节一致"且浏览器进程与 renderer 可独立算出同一结果。
//   2. 域隔离:每个伪装面使用独立 label,互不可推。
//   3. 种子分级:主种子只留在浏览器进程;下发给 renderer 的是 HMAC 派生的子密钥。
//
// 本文件可在 Chromium 构建里作为独立 target 编译,也可用 g++ 直接编译做单测。

#ifndef AURORA_FINGERPRINT_H_
#define AURORA_FINGERPRINT_H_

#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace aurora::fp {

struct Sha256Digest {
  uint8_t bytes[32] = {};
};

// SHA-256 / HMAC-SHA256(自包含实现,避免核心逻辑依赖 BoringSSL 便于独立测试;
// 进入 Chromium 后可由编译开关替换为 base::SHA256 / crypto::hmac)
Sha256Digest Sha256(std::string_view data);
Sha256Digest HmacSha256(std::string_view key, std::string_view data);

// 32 字节主种子。
struct Seed {
  uint8_t bytes[32] = {};

  // 仅用于测试与本地复现;生产环境种子必须由 CSPRNG 生成后写入 KeystoreVault。
  static Seed FromPassphrase(std::string_view passphrase);

  // 从主种子派生给某个子系统/渲染进程的子密钥(单向)。
  Seed DeriveSubkey(std::string_view label) const;

  // 由 (label, index) 直接取 1 字节(用于标量型伪装参数的确定性抖动/选择)。
  uint8_t DerivedByte(std::string_view label, uint64_t index) const;
};

// 计数器模式的确定性伪随机流:HMAC 输出作为 xoshiro128** 状态,每 64 个 32 位字重播种。
// 标签格式约定:"<表面>:<子域>",例如 "canvas2d:raster"、"audio:samples"。
class NoiseStream {
 public:
  NoiseStream(const Seed& seed, std::string_view label);
  ~NoiseStream();

  NoiseStream(const NoiseStream&) = delete;
  NoiseStream& operator=(const NoiseStream&) = delete;

  uint32_t NextUint32();
  // [0, 1)
  double NextUnit();
  // [-1, 1)
  double NextSignedUnit();

  const std::string& label() const { return label_; }

 private:
  void Refill();
  static uint32_t Rotl(uint32_t x, int k);

  Seed key_;
  std::string label_;
  uint64_t counter_ = 0;
  uint32_t state_[4] = {1, 2, 3, 4};
  uint32_t outputs_left_ = 0;
};

// 向 RGBA8888 像素缓冲加入确定性噪声:每个像素 R/G/B 各叠加 [-amplitude, +amplitude],A 不变。
// salt 用于区分同一环境内的不同 canvas(由页面内稳定的画布序号派生,保证跨重启一致)。
// amplitude <= 0 时为空操作。
void ApplyCanvasNoise(const Seed& seed,
                      std::string_view label,
                      uint64_t salt,
                      uint8_t* rgba,
                      size_t width,
                      size_t height,
                      int amplitude);

// 向浮点音频样本加入确定性扰动:每个样本叠加 [-amplitude, +amplitude] 的均匀噪声并夹到 [-1, 1]。
// amplitude 为绝对幅度(1e-6 量级,人耳不可分辨,但足以改变 AudioContext 指纹)。
void ApplyAudioNoise(const Seed& seed,
                     std::string_view label,
                     uint64_t salt,
                     float* samples,
                     size_t count,
                     double amplitude);

// 机型人格类别。
enum class PersonaClass {
  kAndroidPhone,
  kAndroidTablet,
  kDesktopEmulated,
};

const char* ToString(PersonaClass c);

struct Persona {
  PersonaClass cls = PersonaClass::kAndroidPhone;

  std::string os_name;     // "Android" / "Windows"
  std::string os_version;  // "15" / "11"

  std::string device_brand;  // "Google"
  std::string device_model;  // "Pixel 8 Pro"

  int cpu_cores = 8;
  double memory_gb = 8.0;

  int screen_width = 1080;
  int screen_height = 2400;
  double dpr = 2.625;
  int color_depth = 24;  // 24 或 30(R3);缺省 24

  int max_touch_points = 5;  // 桌面仿真人格为 0

  // 浏览器身份
  int browser_major = 158;
  std::string browser_full_version = "158.0.0.0";
  std::string user_agent;  // 完整 UA 字符串
  std::string ua_ch_platform;          // "Android" / "Windows"
  std::string ua_ch_platform_version;  // "15.0.0" / "15.0.0"(Win11 的 UA-CH 约定值)
  std::string ua_ch_model;             // "Pixel 8 Pro" / ""
  bool ua_ch_mobile = true;

  std::string gpu_vendor;    // "Qualcomm"
  std::string gpu_renderer;  // "Adreno (TM) 750"

  std::string timezone;                 // IANA,如 "Asia/Singapore"
  std::vector<std::string> languages;    // [0] 为主语言
  std::string accept_language;           // 请求头值,应与 languages 顺序一致
};

struct NoiseSettings {
  bool canvas_enabled = true;
  int canvas_amplitude = 2;  // ±2/255,人眼不可辨

  bool webgl_enabled = true;
  int webgl_amplitude = 1;

  bool webgpu_enabled = true;

  bool audio_enabled = true;
  double audio_amplitude = 1.5e-6;

  bool sensors_enabled = true;
  double sensor_jitter = 0.02;

  bool text_metrics_enabled = true;
  double text_width_scale_ppm = 150.0;  // 150ppm ≈ 0.015%
};

// 一个环境的完整指纹配置(浏览器进程持有;renderer 只拿子密钥 + 视图)。
struct FingerprintConfig {
  Persona persona;
  NoiseSettings noise;
};

// 一致性校验:返回问题列表(空 = 通过)。规则编号与 docs/02 §4.5 对应。
// 启动前和保存前各执行一次;违反阻断级规则的环境拒绝启动。
std::vector<std::string> ValidateCoherence(const FingerprintConfig& cfg);

// 把问题列表格式化为多行文本(便于日志/错误提示,不含任何 "aurora" 字样以外的实现细节)。
std::string FormatIssues(const std::vector<std::string>& issues);

}  // namespace aurora::fp

#endif  // AURORA_FINGERPRINT_H_

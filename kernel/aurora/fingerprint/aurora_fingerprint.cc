#include "aurora_fingerprint.h"

#include <algorithm>
#include <cstring>

namespace aurora::fp {
namespace {

constexpr uint32_t kSha256K[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
    0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
    0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
    0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
    0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
    0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};

inline uint32_t Rotr(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }

class Sha256Ctx {
 public:
  void Update(const uint8_t* data, size_t len) {
    total_bytes_ += len;
    while (len > 0) {
      const size_t take = std::min<size_t>(len, 64 - buf_len_);
      std::memcpy(buf_ + buf_len_, data, take);
      buf_len_ += take;
      data += take;
      len -= take;
      if (buf_len_ == 64) {
        Transform(buf_);
        buf_len_ = 0;
      }
    }
  }

  Sha256Digest Final() {
    const uint64_t bit_len = total_bytes_ * 8;
    const uint8_t one = 0x80;
    Update(&one, 1);
    const uint8_t zero = 0x00;
    while (buf_len_ != 56) {
      Update(&zero, 1);
    }
    uint8_t len_be[8];
    for (int i = 0; i < 8; ++i) {
      len_be[i] = static_cast<uint8_t>((bit_len >> (56 - 8 * i)) & 0xff);
    }
    Update(len_be, 8);

    Sha256Digest out;
    for (int i = 0; i < 8; ++i) {
      out.bytes[4 * i + 0] = static_cast<uint8_t>((h_[i] >> 24) & 0xff);
      out.bytes[4 * i + 1] = static_cast<uint8_t>((h_[i] >> 16) & 0xff);
      out.bytes[4 * i + 2] = static_cast<uint8_t>((h_[i] >> 8) & 0xff);
      out.bytes[4 * i + 3] = static_cast<uint8_t>(h_[i] & 0xff);
    }
    return out;
  }

 private:
  void Transform(const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
      w[i] = (static_cast<uint32_t>(block[4 * i]) << 24) |
             (static_cast<uint32_t>(block[4 * i + 1]) << 16) |
             (static_cast<uint32_t>(block[4 * i + 2]) << 8) |
             static_cast<uint32_t>(block[4 * i + 3]);
    }
    for (int i = 16; i < 64; ++i) {
      const uint32_t s0 =
          Rotr(w[i - 15], 7) ^ Rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
      const uint32_t s1 =
          Rotr(w[i - 2], 17) ^ Rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
      w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = h_[0], b = h_[1], c = h_[2], d = h_[3];
    uint32_t e = h_[4], f = h_[5], g = h_[6], h = h_[7];
    for (int i = 0; i < 64; ++i) {
      const uint32_t S1 = Rotr(e, 6) ^ Rotr(e, 11) ^ Rotr(e, 25);
      const uint32_t ch = (e & f) ^ (~e & g);
      const uint32_t temp1 = h + S1 + ch + kSha256K[i] + w[i];
      const uint32_t S0 = Rotr(a, 2) ^ Rotr(a, 13) ^ Rotr(a, 22);
      const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
      const uint32_t temp2 = S0 + maj;
      h = g;
      g = f;
      f = e;
      e = d + temp1;
      d = c;
      c = b;
      b = a;
      a = temp1 + temp2;
    }
    h_[0] += a;
    h_[1] += b;
    h_[2] += c;
    h_[3] += d;
    h_[4] += e;
    h_[5] += f;
    h_[6] += g;
    h_[7] += h;
  }

  uint32_t h_[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
  uint8_t buf_[64] = {};
  size_t buf_len_ = 0;
  uint64_t total_bytes_ = 0;
};

std::string ToBytes(const uint8_t* p, size_t n) {
  return std::string(reinterpret_cast<const char*>(p), n);
}

std::string EncodeUint64Le(uint64_t v) {
  std::string s(8, '\0');
  for (int i = 0; i < 8; ++i) {
    s[i] = static_cast<char>((v >> (8 * i)) & 0xff);
  }
  return s;
}

}  // namespace

Sha256Digest Sha256(std::string_view data) {
  Sha256Ctx ctx;
  ctx.Update(reinterpret_cast<const uint8_t*>(data.data()), data.size());
  return ctx.Final();
}

Sha256Digest HmacSha256(std::string_view key, std::string_view data) {
  uint8_t key_block[64] = {};
  if (key.size() > 64) {
    const Sha256Digest kh = Sha256(key);
    std::memcpy(key_block, kh.bytes, 32);
  } else {
    std::memcpy(key_block, key.data(), key.size());
  }

  uint8_t ipad[64], opad[64];
  for (int i = 0; i < 64; ++i) {
    ipad[i] = static_cast<uint8_t>(key_block[i] ^ 0x36);
    opad[i] = static_cast<uint8_t>(key_block[i] ^ 0x5c);
  }

  Sha256Ctx inner;
  inner.Update(ipad, 64);
  inner.Update(reinterpret_cast<const uint8_t*>(data.data()), data.size());
  const Sha256Digest inner_digest = inner.Final();

  Sha256Ctx outer;
  outer.Update(opad, 64);
  outer.Update(inner_digest.bytes, 32);
  return outer.Final();
}

Seed Seed::FromPassphrase(std::string_view passphrase) {
  const Sha256Digest d = Sha256(passphrase);
  Seed s;
  std::memcpy(s.bytes, d.bytes, 32);
  return s;
}

Seed Seed::DeriveSubkey(std::string_view label) const {
  const Sha256Digest d =
      HmacSha256(std::string_view(ToBytes(bytes, 32)), label);
  Seed s;
  std::memcpy(s.bytes, d.bytes, 32);
  return s;
}

uint8_t Seed::DerivedByte(std::string_view label, uint64_t index) const {
  std::string msg;
  msg.reserve(label.size() + 10);
  msg.append("d|");
  msg.append(label);
  msg.append(EncodeUint64Le(index));
  const Sha256Digest d =
      HmacSha256(std::string_view(ToBytes(bytes, 32)), msg);
  return d.bytes[0];
}

NoiseStream::NoiseStream(const Seed& seed, std::string_view label)
    : key_(seed.DeriveSubkey(label)), label_(label) {
  Refill();
}

NoiseStream::~NoiseStream() = default;

uint32_t NoiseStream::Rotl(uint32_t x, int k) {
  return (x << k) | (x >> (32 - k));
}

void NoiseStream::Refill() {
  // 域分隔字符串：固定前缀 + 计数器大端序。
  const char kDomain[] = "aurora:v1:";
  uint8_t msg[10 + 8];
  static_assert(sizeof(kDomain) - 1 == 10, "domain prefix length");
  std::memcpy(msg, kDomain, 10);
  for (int i = 0; i < 8; ++i) {
    msg[10 + i] = static_cast<uint8_t>((counter_ >> (56 - 8 * i)) & 0xff);
  }
  const Sha256Digest d =
      HmacSha256(std::string_view(ToBytes(key_.bytes, 32)),
                 std::string_view(reinterpret_cast<const char*>(msg), sizeof(msg)));
  for (int i = 0; i < 4; ++i) {
    state_[i] = static_cast<uint32_t>(d.bytes[4 * i]) |
                (static_cast<uint32_t>(d.bytes[4 * i + 1]) << 8) |
                (static_cast<uint32_t>(d.bytes[4 * i + 2]) << 16) |
                (static_cast<uint32_t>(d.bytes[4 * i + 3]) << 24);
  }
  if ((state_[0] | state_[1] | state_[2] | state_[3]) == 0) {
    state_[0] = 0x9e3779b9u;
  }
  ++counter_;
  outputs_left_ = 64;
}

uint32_t NoiseStream::NextUint32() {
  if (outputs_left_ == 0) {
    Refill();
  }
  --outputs_left_;
  // xoshiro128**
  const uint32_t result = Rotl(state_[1] * 5u, 7) * 9u;
  const uint32_t t = state_[1] << 9;
  state_[2] ^= state_[0];
  state_[3] ^= state_[1];
  state_[1] ^= state_[2];
  state_[0] ^= state_[3];
  state_[2] ^= t;
  state_[3] = Rotl(state_[3], 11);
  return result;
}

double NoiseStream::NextUnit() {
  return static_cast<double>(NextUint32()) / 4294967296.0;
}

double NoiseStream::NextSignedUnit() { return NextUnit() * 2.0 - 1.0; }

void ApplyCanvasNoise(const Seed& seed,
                      std::string_view label,
                      uint64_t salt,
                      uint8_t* rgba,
                      size_t width,
                      size_t height,
                      int amplitude) {
  if (rgba == nullptr || amplitude <= 0 || width == 0 || height == 0) {
    return;
  }
  std::string stream_label;
  stream_label.reserve(label.size() + 24);
  stream_label.append(label);
  stream_label.append("#");
  stream_label.append(std::to_string(salt));

  NoiseStream stream(seed, stream_label);
  const uint32_t span = static_cast<uint32_t>(2 * amplitude + 1);
  const size_t pixels = width * height;

  for (size_t p = 0; p < pixels; ++p) {
    uint8_t* px = rgba + p * 4;
    for (int c = 0; c < 3; ++c) {
      const int delta = static_cast<int>(stream.NextUint32() % span) - amplitude;
      const int v = static_cast<int>(px[c]) + delta;
      px[c] = static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
    }
    // px[3] (alpha) 保持不变。
  }
}

void ApplyAudioNoise(const Seed& seed,
                     std::string_view label,
                     uint64_t salt,
                     float* samples,
                     size_t count,
                     double amplitude) {
  if (samples == nullptr || amplitude <= 0.0 || count == 0) {
    return;
  }
  std::string stream_label;
  stream_label.reserve(label.size() + 24);
  stream_label.append(label);
  stream_label.append("#");
  stream_label.append(std::to_string(salt));

  NoiseStream stream(seed, stream_label);
  for (size_t i = 0; i < count; ++i) {
    const double v =
        static_cast<double>(samples[i]) + stream.NextSignedUnit() * amplitude;
    samples[i] = static_cast<float>(std::max(-1.0, std::min(1.0, v)));
  }
}

const char* ToString(PersonaClass c) {
  switch (c) {
    case PersonaClass::kAndroidPhone:
      return "android_phone";
    case PersonaClass::kAndroidTablet:
      return "android_tablet";
    case PersonaClass::kDesktopEmulated:
      return "desktop_emulated";
  }
  return "unknown";
}

namespace {

bool StartsWith(std::string_view s, std::string_view prefix) {
  return s.size() >= prefix.size() && s.substr(0, prefix.size()) == prefix;
}

bool Contains(std::string_view s, std::string_view needle) {
  return s.find(needle) != std::string_view::npos;
}

bool IsValidLanguageTag(std::string_view tag) {
  // 宽松校验:xx 或 xx-YY / xx-YYY(如 zh-Hans)
  if (tag.size() < 2 || tag.size() > 7) return false;
  if (tag[0] < 'a' || tag[0] > 'z') return false;
  if (tag[1] < 'a' || tag[1] > 'z') return false;
  if (tag.size() == 2) return true;
  if (tag[2] != '-') return false;
  for (size_t i = 3; i < tag.size(); ++i) {
    const char c = tag[i];
    const bool ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    if (!ok) return false;
  }
  return true;
}

}  // namespace

std::vector<std::string> ValidateCoherence(const FingerprintConfig& cfg) {
  std::vector<std::string> issues;
  const Persona& p = cfg.persona;
  const std::string major = std::to_string(p.browser_major);

  const bool is_android = p.cls == PersonaClass::kAndroidPhone ||
                          p.cls == PersonaClass::kAndroidTablet;
  const bool is_desktop = p.cls == PersonaClass::kDesktopEmulated;

  // ---- R1/R6:平台自洽 ----
  if (is_android) {
    if (p.os_name != "Android") {
      issues.push_back("R1: Android 人格的 os_name 必须为 Android,当前 " +
                       p.os_name);
    }
    if (p.ua_ch_platform != "Android") {
      issues.push_back("R1: Android 人格的 ua_ch_platform 必须为 Android,当前 " +
                       p.ua_ch_platform);
    }
    if (!Contains(p.user_agent, "Android")) {
      issues.push_back("R1: Android 人格的 UA 缺少 Android 标记");
    }
    if (p.ua_ch_platform_version.empty()) {
      issues.push_back("R1: Android 人格缺少 ua_ch_platform_version(高熵提示必需)");
    }
    if (p.ua_ch_model.empty()) {
      issues.push_back("R1: Android 人格缺少 ua_ch_model(高熵提示必需)");
    }
    if (p.max_touch_points <= 0) {
      issues.push_back("R1: Android 人格的 max_touch_points 必须 > 0");
    }
    if (!p.ua_ch_mobile) {
      issues.push_back("R1: Android 人格的 ua_ch_mobile 必须为 true");
    }
    if (p.cls == PersonaClass::kAndroidTablet && p.max_touch_points < 5) {
      issues.push_back("R1: Android 平板人格的 max_touch_points 通常 >= 5");
    }
  }

  if (is_desktop) {
    const bool platform_ok = p.ua_ch_platform == "Windows" ||
                             p.ua_ch_platform == "macOS" ||
                             p.ua_ch_platform == "Linux" ||
                             p.ua_ch_platform == "Chrome OS";
    if (!platform_ok) {
      issues.push_back("R6: 桌面仿真人格的 ua_ch_platform 非法,当前 " +
                       p.ua_ch_platform);
    }
    if (Contains(p.user_agent, "Android") || Contains(p.user_agent, "Mobile")) {
      issues.push_back("R6: 桌面仿真人格的 UA 不得包含 Android/Mobile");
    }
    if (p.max_touch_points != 0) {
      issues.push_back("R6: 桌面仿真人格的 max_touch_points 必须为 0");
    }
    if (p.ua_ch_mobile) {
      issues.push_back("R6: 桌面仿真人格的 ua_ch_mobile 必须为 false");
    }
    if (p.ua_ch_platform == "Windows" &&
        !Contains(p.user_agent, "Windows NT")) {
      issues.push_back("R6: Windows 人格的 UA 缺少 Windows NT 标记");
    }
  }

  if (!is_android && !is_desktop) {
    issues.push_back("R1: 未知的 persona class");
  }

  // ---- R2:浏览器版本自洽 ----
  if (p.browser_major <= 0) {
    issues.push_back("R2: browser_major 非法");
  }
  if (!StartsWith(p.browser_full_version, major + ".")) {
    issues.push_back("R2: browser_full_version 与 browser_major 不一致(" +
                     p.browser_full_version + " vs " + major + ")");
  }
  if (!Contains(p.user_agent, "Chrome/" + major + ".")) {
    issues.push_back("R2: UA 中的 Chrome 主版本与 browser_major 不一致");
  }
  if (!Contains(p.user_agent, "AppleWebKit/537.36")) {
    issues.push_back("R2: UA 缺少 AppleWebKit/537.36(Chromium 系 UA 固定 token)");
  }

  // ---- R3:设备与显示自洽 ----
  if (is_android && (p.device_brand.empty() || p.device_model.empty())) {
    issues.push_back("R3: Android 人格缺少 device_brand / device_model");
  }
  if (p.cpu_cores < 2 || p.cpu_cores > 32) {
    issues.push_back("R3: cpu_cores 超出合理范围(2~32),当前 " +
                     std::to_string(p.cpu_cores));
  }
  if (p.memory_gb < 1.0 || p.memory_gb > 32.0) {
    issues.push_back("R3: memory_gb 超出合理范围(1~32),当前 " +
                     std::to_string(p.memory_gb));
  }
  if (p.screen_width < 320 || p.screen_width > 4000 || p.screen_height < 320 ||
      p.screen_height > 4500) {
    issues.push_back("R3: 屏幕分辨率超出合理范围");
  }
  if (p.dpr < 1.0 || p.dpr > 5.0) {
    issues.push_back("R3: devicePixelRatio 超出合理范围(1~5)");
  }
  if (p.color_depth != 24 && p.color_depth != 30) {
    issues.push_back("R3: color_depth 应为 24 或 30(移动/桌面设备常见值),当前 " +
                     std::to_string(p.color_depth));
  }
  if (p.gpu_vendor.empty() || p.gpu_renderer.empty()) {
    issues.push_back("R3: 缺少 GPU vendor/renderer");
  }

  // ---- R5:地理与语言自洽 ----
  if (p.timezone.empty() ||
      (p.timezone != "UTC" && p.timezone.find('/') == std::string::npos)) {
    issues.push_back("R5: timezone 必须是合法的 IANA 时区名");
  }
  if (p.languages.empty()) {
    issues.push_back("R5: languages 不能为空");
  } else {
    if (!IsValidLanguageTag(p.languages[0])) {
      issues.push_back("R5: 主语言标签非法:" + p.languages[0]);
    }
    for (size_t i = 1; i < p.languages.size(); ++i) {
      if (p.languages[i] == p.languages[i - 1]) {
        issues.push_back("R5: languages 存在重复项:" + p.languages[i]);
      }
    }
    if (p.accept_language.empty()) {
      issues.push_back("R5: accept_language 不能为空");
    } else if (!StartsWith(p.accept_language, p.languages[0])) {
      issues.push_back("R5: accept_language 必须与 languages[0] 对齐(" +
                       p.accept_language + " vs " + p.languages[0] + ")");
    }
  }

  // ---- 噪声参数合法性 ----
  if (cfg.noise.canvas_amplitude < 0 || cfg.noise.canvas_amplitude > 8) {
    issues.push_back("N1: canvas 噪声幅度应在 0~8 之间");
  }
  if (cfg.noise.audio_amplitude < 0.0 || cfg.noise.audio_amplitude > 1e-3) {
    issues.push_back("N2: 音频噪声幅度应在 0~1e-3 之间");
  }
  if (cfg.noise.text_width_scale_ppm < 0.0 ||
      cfg.noise.text_width_scale_ppm > 2000.0) {
    issues.push_back("N3: 文本宽度扰动应在 0~2000ppm 之间");
  }

  return issues;
}

std::string FormatIssues(const std::vector<std::string>& issues) {
  if (issues.empty()) return "OK";
  std::string out;
  for (const std::string& s : issues) {
    out.append("- ");
    out.append(s);
    out.append("\n");
  }
  return out;
}

}  // namespace aurora::fp

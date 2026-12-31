// Aurora Fingerprint Runtime 单元测试(无框架,失败即非零退出)
// 编译(在仓库根目录):
//   g++ -std=c++17 -O2 -Wall -Wextra -I kernel/aurora/fingerprint
//       kernel/aurora/fingerprint/aurora_fingerprint.cc
//       kernel/aurora/fingerprint/aurora_fingerprint_test.cc
//       -o /tmp/aurora_fp_test && /tmp/aurora_fp_test

#include "aurora_fingerprint.h"

#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

int g_failures = 0;
int g_checks = 0;

#define CHECK(cond)                                                     \
  do {                                                                  \
    ++g_checks;                                                         \
    if (!(cond)) {                                                      \
      std::printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond);       \
      ++g_failures;                                                     \
    }                                                                   \
  } while (0)

std::string Hex(const uint8_t* p, size_t n) {
  static const char* kHex = "0123456789abcdef";
  std::string out;
  out.reserve(n * 2);
  for (size_t i = 0; i < n; ++i) {
    out.push_back(kHex[p[i] >> 4]);
    out.push_back(kHex[p[i] & 0xf]);
  }
  return out;
}

aurora::fp::FingerprintConfig ValidAndroidConfig() {
  using namespace aurora::fp;
  FingerprintConfig c;
  c.persona.cls = PersonaClass::kAndroidPhone;
  c.persona.os_name = "Android";
  c.persona.os_version = "15";
  c.persona.device_brand = "Google";
  c.persona.device_model = "Pixel 8 Pro";
  c.persona.cpu_cores = 9;
  c.persona.memory_gb = 12.0;
  c.persona.screen_width = 1344;
  c.persona.screen_height = 2992;
  c.persona.dpr = 3.0;
  c.persona.color_depth = 24;
  c.persona.max_touch_points = 5;
  c.persona.browser_major = 158;
  c.persona.browser_full_version = "158.0.0.0";
  c.persona.user_agent =
      "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like "
      "Gecko) Chrome/158.0.0.0 Mobile Safari/537.36";
  c.persona.ua_ch_platform = "Android";
  c.persona.ua_ch_platform_version = "15.0.0";
  c.persona.ua_ch_model = "Pixel 8 Pro";
  c.persona.ua_ch_mobile = true;
  c.persona.gpu_vendor = "Qualcomm";
  c.persona.gpu_renderer = "Adreno (TM) 750";
  c.persona.timezone = "Asia/Singapore";
  c.persona.languages = {"en-SG", "en-US", "zh-CN"};
  c.persona.accept_language = "en-SG,en-US;q=0.9,zh-CN;q=0.8";
  return c;
}

aurora::fp::FingerprintConfig ValidDesktopConfig() {
  using namespace aurora::fp;
  FingerprintConfig c = ValidAndroidConfig();
  c.persona.cls = PersonaClass::kDesktopEmulated;
  c.persona.os_name = "Windows";
  c.persona.os_version = "11";
  c.persona.device_brand = "";
  c.persona.device_model = "";
  c.persona.cpu_cores = 16;
  c.persona.memory_gb = 16.0;
  c.persona.screen_width = 1920;
  c.persona.screen_height = 1080;
  c.persona.dpr = 1.0;
  c.persona.max_touch_points = 0;
  c.persona.user_agent =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, "
      "like Gecko) Chrome/158.0.0.0 Safari/537.36";
  c.persona.ua_ch_platform = "Windows";
  c.persona.ua_ch_platform_version = "15.0.0";
  c.persona.ua_ch_model = "";
  c.persona.ua_ch_mobile = false;
  c.persona.gpu_vendor = "Google Inc. (NVIDIA)";
  c.persona.gpu_renderer = "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Direct3D11)";
  c.persona.timezone = "America/Los_Angeles";
  c.persona.languages = {"en-US", "en"};
  c.persona.accept_language = "en-US,en;q=0.9";
  return c;
}

void TestSha256KnownVectors() {
  using namespace aurora::fp;
  const Sha256Digest empty = Sha256("");
  CHECK(Hex(empty.bytes, 32) ==
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  const Sha256Digest abc = Sha256("abc");
  CHECK(Hex(abc.bytes, 32) ==
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  // 跨 64 字节块边界
  const Sha256Digest long_msg = Sha256(
      "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq");
  CHECK(Hex(long_msg.bytes, 32) ==
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1");
}

void TestHmacKnownVector() {
  using namespace aurora::fp;
  // RFC 4231 Test Case 2
  const Sha256Digest d = HmacSha256("Jefe", "what do ya want for nothing?");
  CHECK(Hex(d.bytes, 32) ==
        "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
}

void TestSeedDerivationAndDomainSeparation() {
  using namespace aurora::fp;
  const Seed a = Seed::FromPassphrase("env-alpha");
  const Seed b = Seed::FromPassphrase("env-beta");
  CHECK(std::memcmp(a.bytes, b.bytes, 32) != 0);

  // 派生是纯函数:重复调用结果一致
  const Seed sub1 = a.DeriveSubkey("canvas2d:raster");
  const Seed sub2 = a.DeriveSubkey("canvas2d:raster");
  CHECK(std::memcmp(sub1.bytes, sub2.bytes, 32) == 0);

  // 不同标签得到不同子密钥
  const Seed other = a.DeriveSubkey("audio:samples");
  CHECK(std::memcmp(sub1.bytes, other.bytes, 32) != 0);

  // 不同主种子得到不同子密钥
  const Seed bs = b.DeriveSubkey("canvas2d:raster");
  CHECK(std::memcmp(sub1.bytes, bs.bytes, 32) != 0);

  // 标量派生对 (label, index) 稳定
  CHECK(a.DerivedByte("device:pick", 0) == a.DerivedByte("device:pick", 0));
  CHECK(a.DerivedByte("device:pick", 0) != a.DerivedByte("device:pick", 1));
}

void TestNoiseStreamProperties() {
  using namespace aurora::fp;
  const Seed seed = Seed::FromPassphrase("env-alpha");

  NoiseStream s1(seed, "canvas2d:raster");
  NoiseStream s2(seed, "canvas2d:raster");
  NoiseStream s3(seed, "webgl:readpixels");

  std::vector<uint32_t> v1, v2, v3;
  for (int i = 0; i < 500; ++i) {
    v1.push_back(s1.NextUint32());
    v2.push_back(s2.NextUint32());
    v3.push_back(s3.NextUint32());
  }
  CHECK(v1 == v2);  // 同输入完全可复现
  CHECK(v1 != v3);  // 域隔离

  // 均匀性粗检:500 个样本落在一半以上桶内,均值接近 0.5
  int buckets[16] = {0};
  double sum = 0.0;
  for (uint32_t v : v1) {
    ++buckets[v >> 28];
    sum += static_cast<double>(v) / 4294967296.0;
  }
  int non_empty = 0;
  for (int b : buckets) {
    if (b > 0) ++non_empty;
  }
  CHECK(non_empty >= 14);
  const double mean = sum / static_cast<double>(v1.size());
  CHECK(mean > 0.4 && mean < 0.6);
}

void TestCanvasNoise() {
  using namespace aurora::fp;
  const Seed seed = Seed::FromPassphrase("env-alpha");
  const size_t w = 256, h = 256;
  std::vector<uint8_t> base(w * h * 4);
  for (size_t i = 0; i < base.size(); ++i) {
    base[i] = static_cast<uint8_t>((i * 37 + 11) & 0xff);
  }

  std::vector<uint8_t> a = base;
  std::vector<uint8_t> b = base;
  ApplyCanvasNoise(seed, "canvas2d:raster", /*salt=*/7, a.data(), w, h, 2);
  ApplyCanvasNoise(seed, "canvas2d:raster", /*salt=*/7, b.data(), w, h, 2);
  CHECK(a == b);  // 确定性

  // Alpha 不变;RGB 变化量在 ±2 内,且缓冲区确实发生了改变
  size_t changed = 0;
  int max_abs_delta = 0;
  for (size_t p = 0; p < w * h; ++p) {
    CHECK(a[p * 4 + 3] == base[p * 4 + 3]);
    for (int c = 0; c < 3; ++c) {
      const int d = static_cast<int>(a[p * 4 + c]) - static_cast<int>(base[p * 4 + c]);
      const int ad = d < 0 ? -d : d;
      if (ad > max_abs_delta) max_abs_delta = ad;
      if (d != 0) ++changed;
    }
  }
  CHECK(max_abs_delta <= 2);
  CHECK(changed > (w * h * 3) / 2);  // 多数通道发生变化

  // 均值偏移应接近 0(不整体调亮/调暗)
  double delta_sum = 0.0;
  size_t delta_count = 0;
  for (size_t p = 0; p < w * h; ++p) {
    for (int c = 0; c < 3; ++c) {
      delta_sum += static_cast<double>(a[p * 4 + c]) - static_cast<double>(base[p * 4 + c]);
      ++delta_count;
    }
  }
  const double mean_delta = delta_sum / static_cast<double>(delta_count);
  CHECK(mean_delta > -0.25 && mean_delta < 0.25);

  // 不同 salt(同页第二个 canvas)产生不同噪声
  std::vector<uint8_t> c = base;
  ApplyCanvasNoise(seed, "canvas2d:raster", /*salt=*/8, c.data(), w, h, 2);
  CHECK(a != c);

  // amplitude=0 为空操作
  std::vector<uint8_t> d = base;
  ApplyCanvasNoise(seed, "canvas2d:raster", 7, d.data(), w, h, 0);
  CHECK(d == base);

  // 不同环境种子 → 不同噪声
  const Seed other = Seed::FromPassphrase("env-beta");
  std::vector<uint8_t> e = base;
  ApplyCanvasNoise(other, "canvas2d:raster", 7, e.data(), w, h, 2);
  CHECK(a != e);
}

void TestAudioNoise() {
  using namespace aurora::fp;
  const Seed seed = Seed::FromPassphrase("env-alpha");
  std::vector<float> base(4800, 0.25f);
  std::vector<float> a = base;
  std::vector<float> b = base;
  ApplyAudioNoise(seed, "audio:samples", /*salt=*/1, a.data(), a.size(), 1.5e-6);
  ApplyAudioNoise(seed, "audio:samples", /*salt=*/1, b.data(), b.size(), 1.5e-6);
  CHECK(a == b);

  bool any_changed = false;
  bool in_bound = true;
  for (size_t i = 0; i < a.size(); ++i) {
    const double d = static_cast<double>(a[i]) - static_cast<double>(base[i]);
    if (d != 0.0) any_changed = true;
    if (d > 2e-6 || d < -2e-6) in_bound = false;
  }
  CHECK(any_changed);
  CHECK(in_bound);

  // 夹取到 [-1, 1]
  std::vector<float> edge = {1.0f, -1.0f, 0.0f};
  ApplyAudioNoise(seed, "audio:samples", 2, edge.data(), edge.size(), 1e-4);
  CHECK(edge[0] <= 1.0f && edge[0] >= 0.999f);
  CHECK(edge[1] >= -1.0f && edge[1] <= -0.999f);
}

void TestCoherenceValidation() {
  using namespace aurora::fp;
  {
    const auto issues = ValidateCoherence(ValidAndroidConfig());
    if (!issues.empty()) std::printf("%s\n", FormatIssues(issues).c_str());
    CHECK(issues.empty());
  }
  {
    // 桌面仿真人格:允许 device_brand/model 为空,其余规则必须通过
    const auto issues = ValidateCoherence(ValidDesktopConfig());
    if (!issues.empty()) std::printf("%s\n", FormatIssues(issues).c_str());
    CHECK(issues.empty());
  }
  {
    // 0098:30-bit 面板也是合法值
    FingerprintConfig c = ValidAndroidConfig();
    c.persona.color_depth = 30;
    const auto issues = ValidateCoherence(c);
    if (!issues.empty()) std::printf("%s\n", FormatIssues(issues).c_str());
    CHECK(issues.empty());
  }
  {
    // 违反 R3:color_depth 只接受 24/30(16 为非法值)
    FingerprintConfig c = ValidAndroidConfig();
    c.persona.color_depth = 16;
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("R3:", 0) == 0 && s.find("color_depth") != std::string::npos) found = true;
    }
    CHECK(found);
  }
  {
    // 违反 R1:Android 人格却把 UA-CH 平台写成 Windows
    FingerprintConfig c = ValidAndroidConfig();
    c.persona.ua_ch_platform = "Windows";
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("R1:", 0) == 0 && s.find("ua_ch_platform") != std::string::npos) found = true;
    }
    CHECK(found);
  }
  {
    // 违反 R2:UA 主版本与 browser_major 不一致
    FingerprintConfig c = ValidAndroidConfig();
    c.persona.browser_major = 159;
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("R2:", 0) == 0) found = true;
    }
    CHECK(found);
  }
  {
    // 违反 R5:accept_language 与主语言不一致
    FingerprintConfig c = ValidAndroidConfig();
    c.persona.accept_language = "zh-CN,zh;q=0.9";
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("R5:", 0) == 0 && s.find("accept_language") != std::string::npos) found = true;
    }
    CHECK(found);
  }
  {
    // 违反 R6:桌面人格保留触摸点
    FingerprintConfig c = ValidDesktopConfig();
    c.persona.device_brand = "Generic";
    c.persona.device_model = "Desktop";
    c.persona.max_touch_points = 5;
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("R6:", 0) == 0 && s.find("max_touch_points") != std::string::npos) found = true;
    }
    CHECK(found);
  }
  {
    // 违反 N1:Canvas 幅度过大(会被人眼看出来)
    FingerprintConfig c = ValidAndroidConfig();
    c.noise.canvas_amplitude = 32;
    const auto issues = ValidateCoherence(c);
    bool found = false;
    for (const auto& s : issues) {
      if (s.rfind("N1:", 0) == 0) found = true;
    }
    CHECK(found);
  }
}

}  // namespace

int main() {
  TestSha256KnownVectors();
  TestHmacKnownVector();
  TestSeedDerivationAndDomainSeparation();
  TestNoiseStreamProperties();
  TestCanvasNoise();
  TestAudioNoise();
  TestCoherenceValidation();

  std::printf("checks=%d failures=%d\n", g_checks, g_failures);
  return g_failures == 0 ? 0 : 1;
}

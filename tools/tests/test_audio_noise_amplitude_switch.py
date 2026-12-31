#!/usr/bin/env python3
"""0094 回归:--fingerprint-audio-noise 的注册链与 AudioBuffer 噪声幅度消费。"""
from __future__ import annotations
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

class AudioNoiseAmplitudeSwitchTest(unittest.TestCase):
    def setUp(self):
        patches = sorted(PATCH_DIR.glob("0094-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0094 音频噪声幅度补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(l[1:] for l in self.text.splitlines() if l.startswith("+") and not l.startswith("+++"))

    def test_switch_defined(self):
        self.assertIn('const char kFingerprintAudioNoise[] = "fingerprint-audio-noise";', self.added)
        self.assertIn("extern const char kFingerprintAudioNoise[];", self.added)

    def test_registered_in_allowlist_and_propagation(self):
        for expected in ("content/browser/renderer_host/aurora_env_switches.cc",
                         "content/browser/renderer_host/render_process_host_impl.cc"):
            sec = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            self.assertIn("switches::kFingerprintAudioNoise", sec, expected)

    def test_consumer_bounds_and_legacy_default(self):
        self.assertIn("third_party/blink/renderer/modules/webaudio/audio_buffer.cc", self.text)
        for snippet in (
            "constexpr double kMaxAudioNoisePpm = 1000.0;",
            "switches::kFingerprintAudioNoise",
            "const float delta_scale = static_cast<float>(amplitude_ppm * 1e-6);",
            "if (amplitude_ppm <= 0.0) {",
            "delta_scale;",
        ):
            self.assertIn(snippet, self.added, snippet)

if __name__ == "__main__":
    unittest.main()

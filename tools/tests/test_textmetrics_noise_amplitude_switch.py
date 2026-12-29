#!/usr/bin/env python3
"""0096 回归:--fingerprint-textmetrics-noise 的注册链与 measureText 幅度消费。"""
from __future__ import annotations
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

class TextMetricsNoiseAmplitudeSwitchTest(unittest.TestCase):
    def setUp(self):
        patches = sorted(PATCH_DIR.glob("0096-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0096 measureText 噪声幅度补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(l[1:] for l in self.text.splitlines() if l.startswith("+") and not l.startswith("+++"))

    def test_switch_defined(self):
        self.assertIn('const char kFingerprintTextMetricsNoise[] = "fingerprint-textmetrics-noise";', self.added)
        self.assertIn("extern const char kFingerprintTextMetricsNoise[];", self.added)

    def test_registered_in_allowlist_and_propagation(self):
        for expected in ("content/browser/renderer_host/aurora_env_switches.cc",
                         "content/browser/renderer_host/render_process_host_impl.cc"):
            sec = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            self.assertIn("switches::kFingerprintTextMetricsNoise", sec, expected)

    def test_consumer_bounds_and_legacy_default(self):
        self.assertIn("third_party/blink/renderer/modules/canvas/canvas2d/base_rendering_context_2d.cc", self.text)
        for snippet in (
            "constexpr double kMaxTextMetricsNoisePpm = 2000.0;",
            "switches::kFingerprintTextMetricsNoise",
            "double amplitude_ppm = 10.0;",
            "amplitude_ppm / 1000000.0);",
            "if (amplitude_ppm > 0.0) {",
        ):
            self.assertIn(snippet, self.added, snippet)

if __name__ == "__main__":
    unittest.main()

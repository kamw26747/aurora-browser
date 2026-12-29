#!/usr/bin/env python3
"""0093 回归:--fingerprint-webgl-noise 的注册链与 WebGL readPixels 消费。"""
from __future__ import annotations
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

class WebglNoiseAmplitudeSwitchTest(unittest.TestCase):
    def setUp(self):
        patches = sorted(PATCH_DIR.glob("0093-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0093 WebGL 噪声幅度补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(l[1:] for l in self.text.splitlines() if l.startswith("+") and not l.startswith("+++"))

    def test_switch_defined(self):
        self.assertIn('const char kFingerprintWebglNoise[] = "fingerprint-webgl-noise";', self.added)
        self.assertIn("extern const char kFingerprintWebglNoise[];", self.added)

    def test_registered_in_allowlist_and_propagation(self):
        for expected in ("content/browser/renderer_host/aurora_env_switches.cc",
                         "content/browser/renderer_host/render_process_host_impl.cc"):
            sec = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            self.assertIn("switches::kFingerprintWebglNoise", sec, expected)

    def test_shared_core_and_webgl_entry(self):
        for snippet in (
            "constexpr int kMaxWebglNoiseAmplitude = 4;",
            "ShuffleSubchannelColorDataImpl(addr, info, GetWebglNoiseAmplitude());",
            "void StaticBitmapImage::ShuffleWebglSubchannelColorData(",
        ):
            self.assertIn(snippet, self.added, snippet)
        self.assertIn("StaticBitmapImage::ShuffleWebglSubchannelColorData(data, image_info, 0,", self.added)

if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""0092 回归:--fingerprint-canvas-noise 的注册链与 Canvas 噪声幅度消费。"""
from __future__ import annotations
import re, unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

class CanvasNoiseAmplitudeSwitchTest(unittest.TestCase):
    def setUp(self):
        patches = sorted(PATCH_DIR.glob("0092-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0092 Canvas 噪声幅度补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(l[1:] for l in self.text.splitlines() if l.startswith("+") and not l.startswith("+++"))

    def test_switch_defined(self):
        self.assertIn('const char kFingerprintCanvasNoise[] = "fingerprint-canvas-noise";', self.added)
        self.assertIn("extern const char kFingerprintCanvasNoise[];", self.added)

    def test_registered_in_allowlist_and_propagation(self):
        for expected in ("content/browser/renderer_host/aurora_env_switches.cc",
                         "content/browser/renderer_host/render_process_host_impl.cc"):
            sec = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            self.assertIn("switches::kFingerprintCanvasNoise", sec, expected)

    def test_consumer_bounds_and_legacy_default(self):
        self.assertIn("third_party/blink/renderer/platform/graphics/static_bitmap_image.cc", self.text)
        for snippet in (
            "constexpr int kMaxCanvasNoiseAmplitude = 8;",
            "int GetCanvasNoiseAmplitude() {",
            "if (amplitude < 0) {\n    return 0;",
            "if (amplitude == 1) {",
            "AdjustChannel(&pixel[0], pixel_hash, amplitude);",
        ):
            self.assertIn(snippet, self.added, snippet)

if __name__ == "__main__":
    unittest.main()

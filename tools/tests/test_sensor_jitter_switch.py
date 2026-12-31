#!/usr/bin/env python3
"""0095 回归:--fingerprint-sensor-jitter 的注册链与传感器 Wave 幅度缩放。"""
from __future__ import annotations
import unittest
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

class SensorJitterSwitchTest(unittest.TestCase):
    def setUp(self):
        patches = sorted(PATCH_DIR.glob("0095-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0095 传感器抖动补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(l[1:] for l in self.text.splitlines() if l.startswith("+") and not l.startswith("+++"))

    def test_switch_defined(self):
        self.assertIn('const char kFingerprintSensorJitter[] = "fingerprint-sensor-jitter";', self.added)
        self.assertIn("extern const char kFingerprintSensorJitter[];", self.added)

    def test_registered_in_allowlist_and_propagation(self):
        for expected in ("content/browser/renderer_host/aurora_env_switches.cc",
                         "content/browser/renderer_host/render_process_host_impl.cc"):
            sec = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            self.assertIn("switches::kFingerprintSensorJitter", sec, expected)

    def test_consumer_scales_wave_amplitudes(self):
        self.assertIn("components/ungoogled/aurora_sensor_spoof.h", self.text)
        for snippet in (
            "inline double SensorJitterScale() {",
            "switches::kFingerprintSensorJitter",
            "return jitter / 0.02;",
            "if (jitter <= 0.0) {\n    return 0.0;",
            "amplitude * SensorJitterScale()",
        ):
            self.assertIn(snippet, self.added, snippet)

if __name__ == "__main__":
    unittest.main()

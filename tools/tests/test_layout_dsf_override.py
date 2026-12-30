#!/usr/bin/env python3
"""0105 回归:布局 DSF 覆盖与合成/栅格 DSF 解耦,修桌面 getClientRects 几何漂移。"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"


class LayoutDsfOverridePatchTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0105-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0105 layout-dsf-override 补丁")
        self.path = patches[0]
        self.text = self.path.read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines()
            if line.startswith("+") and not line.startswith("+++")
        )

    def test_mbox_headers_and_targets(self) -> None:
        lines = self.text.splitlines()
        self.assertRegex(lines[0], r"^From [0-9a-f]{40} Mon Sep 17 00:00:00 2001$")
        head = "\n".join(lines[:12])
        self.assertIn("From: Aurora Browser Authors", head)
        self.assertRegex(head, r"(?m)^Date: .+ \d{4} \d{2}:\d{2}:\d{2} [+-]\d{4}$")
        self.assertRegex(head, r"(?m)^Subject: \[PATCH\] Aurora\(0105\):")
        files = re.findall(r"^diff --git a/\S+ b/(\S+)$", self.text, re.M)
        self.assertEqual(files, [
            "third_party/blink/renderer/core/exported/web_view_impl.cc",
            "third_party/blink/renderer/core/exported/web_view_impl.h",
            "third_party/blink/renderer/core/frame/web_frame_widget_impl.cc",
        ])
        self.assertNotIn("ungoogled_switches", self.text)

    def test_layout_override_and_inspector(self) -> None:
        for snippet in (
            "SetLayoutDeviceScaleFactorOverride",
            "layout_device_scale_factor_override_",
            "layout_device_scale_factor_override_) {\n      return layout_device_scale_factor_override_;",
            "SetInspectorDeviceScaleFactorOverride",
            "zoom_factor_for_device_scale_factor_ /\n        layout_device_scale_factor_override_",
            "::switches::kFingerprint",
            "GetOriginalDeviceScaleFactor()",
            "gfx::ScaleToCeiledSize(widget_size_in_dips,",
        ):
            self.assertIn(snippet, self.added)

    def test_0104_retired_and_readme_gpl(self) -> None:
        self.assertEqual(list(PATCH_DIR.glob("0104-*.patch")), [])
        readme = (PATCH_DIR / "README.md").read_text(encoding="utf-8")
        rows = [l for l in readme.splitlines() if l.startswith("| 0105 |")]
        self.assertEqual(len(rows), 1)
        row = rows[0]
        for s in ("0105-aurora-kernel-layout-dsf-override.patch", "GPL-3.0", "getClientRects", "--fingerprint", "0104"):
            self.assertIn(s, row)
        self.assertIn("已退休补丁", readme)
        self.assertIn("0104", readme)


if __name__ == "__main__":
    unittest.main()

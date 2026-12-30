#!/usr/bin/env python3
"""0104 回归:仿真 ScreenInfo 后同步 zoom-for-DSF,修桌面 getClientRects 几何漂移。

0104 必须:1) 是标准 mbox 补丁(From/Date/Subject + diff --git);
2) 只改 WebFrameWidgetImpl::SetScreenInfoAndSize 一处,在 UpdateScreenInfo
之后、Resize 之前;3) 仅在 --fingerprint 下用 effective(仿真) ScreenInfo 的
device_scale_factor 与 text_scale_multiplier 调
View()->SetZoomFactorForDeviceScaleFactor(...);4) 不新增开关、不改 0090
方向逻辑、不改 Console/schema;5) README 有登记与 GPL 署名。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"
TARGET = "third_party/blink/renderer/core/frame/web_frame_widget_impl.cc"


class ClientRectsZoomSyncPatchTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0104-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0104 clientrects zoom-sync 补丁")
        self.path = patches[0]
        self.text = self.path.read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:]
            for line in self.text.splitlines()
            if line.startswith("+") and not line.startswith("+++")
        )

    def test_mbox_headers(self) -> None:
        lines = self.text.splitlines()
        self.assertRegex(
            lines[0],
            r"^From [0-9a-f]{40} Mon Sep 17 00:00:00 2001$",
            "缺 mbox 起始 From 行",
        )
        head = "\n".join(lines[:12])
        self.assertIn("From: Aurora Browser Authors", head)
        self.assertRegex(head, r"(?m)^Date: .+ \d{4} \d{2}:\d{2}:\d{2} [+-]\d{4}$")
        self.assertRegex(head, r"(?m)^Subject: \[PATCH\] Aurora\(0104\):")
        diff_at = self.text.find("\ndiff --git ")
        self.assertGreater(diff_at, 0, "diff --git 必须在 mbox 头之后")

    def test_only_target_file_touched(self) -> None:
        files = re.findall(r"^diff --git a/\S+ b/(\S+)$", self.text, re.M)
        self.assertEqual(files, [TARGET])
        self.assertNotIn("ungoogled_switches", self.text)
        self.assertNotIn("screen_orientation.cc", self.text)
        self.assertNotIn("AuroraEnvSwitches", self.text)
        self.assertNotIn("fingerprint_profile.schema.json", self.text)

    def test_zoom_sync_call_site_and_order(self) -> None:
        for snippet in (
            "base::CommandLine::ForCurrentProcess()->HasSwitch(",
            "::switches::kFingerprint",
            "View()->SetZoomFactorForDeviceScaleFactor(",
            "const display::ScreenInfo& effective_screen_info =",
            "widget_base_->GetScreenInfo();",
            "effective_screen_info.device_scale_factor,",
            "effective_screen_info.text_scale_multiplier);",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 必须是 UpdateScreenInfo 之后、Resize 之前。
        lines = self.text.splitlines()
        i_update = next(i for i, l in enumerate(lines) if "UpdateScreenInfo(screen_infos);" in l)
        i_zoom = next(i for i, l in enumerate(lines) if "View()->SetZoomFactorForDeviceScaleFactor(" in l and l.startswith("+"))
        i_resize = next(i for i, l in enumerate(lines) if "Resize(widget_base_->DIPsToCeiledBlinkSpace(widget_size_in_dips));" in l)
        self.assertLess(i_update, i_zoom)
        self.assertLess(i_zoom, i_resize)
        # 只在 --fingerprint 且 View() 非空时触发。
        zoom_block = "\n".join(lines[i_update:i_zoom])
        self.assertIn("HasSwitch(", zoom_block)
        self.assertIn("::switches::kFingerprint", zoom_block)
        self.assertIn("&&\n+      View())", zoom_block)

    def test_readme_row_and_gpl_attribution(self) -> None:
        readme = (PATCH_DIR / "README.md").read_text(encoding="utf-8")
        rows = [line for line in readme.splitlines() if line.startswith("| 0104 |")]
        self.assertEqual(len(rows), 1, "README 应有且仅有一行 0104")
        row = rows[0]
        self.assertIn(self.path.name, row)
        self.assertIn("GPL-3.0", row)
        self.assertIn("SetZoomFactorForDeviceScaleFactor", row)
        self.assertIn("getClientRects", row)
        self.assertIn("--fingerprint", row)
        # 既有 0018c 视口仿真行保持原位不动。
        self.assertIn("0018c-viewport-emulation.patch", readme)


if __name__ == "__main__":
    unittest.main()

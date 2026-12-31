#!/usr/bin/env python3
"""0090 回归:--fingerprint-screen-orientation 的注册链与取值表。

内核必须 1) 定义并导出开关;2) 在 aurora_env_switches 白名单与
render_process_host_impl 的 browser→renderer 透传列表里都出现;3) 在
screen_orientation.cc 里把四个 schema 方向映射到正确 angle,桌面保持
0/180 并保留 0051 的 landscape-primary/0 兜底。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"


class ScreenOrientationSwitchTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0090-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0090 屏幕方向补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_switch_defined_in_both_ungoogled_switches(self) -> None:
        self.assertIn(
            'const char kFingerprintScreenOrientation[] = "fingerprint-screen-orientation";',
            self.added,
        )
        self.assertIn(
            "extern const char kFingerprintScreenOrientation[];",
            self.added,
        )

    def test_switch_registered_in_allowlist_and_propagation(self) -> None:
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
        ):
            self.assertIn(expected, files)
            section = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            added = "\n".join(
                line[1:] for line in section.splitlines() if line.startswith("+") and not line.startswith("+++")
            )
            self.assertIn("switches::kFingerprintScreenOrientation", added, expected)

    def test_screen_orientation_switch_file_in_patch(self) -> None:
        self.assertIn(
            "+++ b/third_party/blink/renderer/modules/screen_orientation/screen_orientation.cc",
            self.text,
        )

    def test_explicit_orientation_values_and_desktop_fallback(self) -> None:
        for snippet in (
            'value == "portrait-primary" || value == "portrait-secondary"',
            'value == "landscape-primary" || value == "landscape-secondary"',
            'if (masked == "portrait-primary")',
            'if (masked == "portrait-secondary")',
            'if (masked == "landscape-primary")',
            'if (masked == "landscape-secondary")',
            "return desktop ? 0 : 90;",
            "return desktop ? 180 : 270;",
            'if (value == "portrait-primary" || value == "portrait-secondary") {\n    return desktop ? std::string() : value;',
        ):
            self.assertIn(snippet, self.added, snippet)
        # 0051 的桌面兜底(上下文行保留):portrait 在桌面被忽略 → landscape-primary/0
        plus_and_context = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith((" ", "+"))
        )
        self.assertIn(
            "if (desktop) {\n    return V8OrientationType(V8OrientationType::Enum::kLandscapePrimary);",
            plus_and_context,
        )
        self.assertIn("if (desktop) {\n    return 0;\n  }\n  return angle_;", plus_and_context)
        # 明确不再写 desktop ? 180 : 180 这种恒等于 180 的残留
        self.assertNotIn("desktop ? 180 : 180", self.text)


if __name__ == "__main__":
    unittest.main()

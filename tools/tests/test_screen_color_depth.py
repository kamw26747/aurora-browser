#!/usr/bin/env python3
"""0098 回归:persona.screen.color_depth 24/30 的内核与 Console 消费链。"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"


class ScreenColorDepthTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0098-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0098 屏幕色深补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_switch_defined_and_registered(self) -> None:
        self.assertIn(
            'const char kFingerprintScreenColorDepth[] = "fingerprint-screen-color-depth";',
            self.added,
        )
        self.assertIn("extern const char kFingerprintScreenColorDepth[];", self.added)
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
            self.assertIn("switches::kFingerprintScreenColorDepth", added, expected)

    def test_blink_screen_reads_only_24_or_30(self) -> None:
        self.assertIn("+++ b/third_party/blink/renderer/core/frame/screen.cc", self.text)
        for snippet in (
            "unsigned GetFingerprintColorDepth()",
            "(depth != 24 && depth != 30)",
            "if (!command_line->HasSwitch(::switches::kFingerprint) ||",
            'find("screen") != std::string::npos',
            "const unsigned fingerprint_depth = GetFingerprintColorDepth();",
            "return fingerprint_depth;",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 仍保留宿主 ScreenInfo 兜底
        plus_and_context = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith((" ", "+"))
        )
        self.assertIn("return GetScreenInfo().depth == 0", plus_and_context)

    def test_schema_allows_24_and_30_default_24(self) -> None:
        schema = json.loads((ROOT / "schema" / "fingerprint_profile.schema.json").read_text())
        prop = schema["properties"]["persona"]["properties"]["screen"]["properties"]["color_depth"]
        self.assertEqual(prop.get("enum"), [24, 30])
        self.assertEqual(prop.get("default"), 24)

    def test_console_java_emits_and_validates(self) -> None:
        env = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text()
        self.assertIn('"--fingerprint-screen-color-depth=" + colorDepthOf(screen)', env)
        self.assertIn("static int colorDepthOf(JSONObject screen)", env)
        self.assertIn("raw == 24 || raw == 30", env)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text()
        self.assertIn('radioInt("persona.screen.color_depth"', specs)
        self.assertIn("0098 已生效", specs)
        self.assertNotIn('stored("persona.screen.color_depth"', specs)
        editor = (ROOT / "console-java" / "AuroraEnvEditor.java").read_text()
        self.assertIn("if (spec.input == AuroraFieldSpecs.Input.INTEGER) {", editor)

    def test_console_kotlin_emits_and_models(self) -> None:
        env = (ROOT / "console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt").read_text()
        self.assertIn('lines += "--fingerprint-screen-color-depth=${colorDepthOf(p.colorDepth)}"', env)
        self.assertIn("fun colorDepthOf(raw: Int): Int", env)
        self.assertIn("raw == 24 || raw == 30", env)
        model = (ROOT / "console/app/src/main/java/com/aurora/console/model/FingerprintProfile.kt").read_text()
        self.assertIn("val colorDepth: Int = 24,", model)
        self.assertIn('put("color_depth", colorDepth)', model)
        self.assertIn('colorDepth = screen.optInt("color_depth", 24),', model)

    def test_r3_validation_allows_30_and_rejects_16(self) -> None:
        cc = (ROOT / "kernel/aurora/fingerprint/aurora_fingerprint.cc").read_text()
        self.assertIn("if (p.color_depth != 24 && p.color_depth != 30)", cc)
        test = (ROOT / "kernel/aurora/fingerprint/aurora_fingerprint_test.cc").read_text()
        self.assertIn("c.persona.color_depth = 30;", test)
        self.assertIn("c.persona.color_depth = 16;", test)


if __name__ == "__main__":
    unittest.main()

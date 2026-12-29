#!/usr/bin/env python3
"""0101 回归:persona.locale.hour_cycle 通过默认 ICU locale 扩展被 Intl 消费。"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class LocaleHourCycleTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted((ROOT / "kernel" / "patches").glob("0101-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0101 小时制补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_kernel_switch_and_forwarding(self) -> None:
        self.assertIn('kFingerprintLocaleHourCycle[] = "fingerprint-locale-hour-cycle";', self.added)
        self.assertIn("kFingerprintLocaleHourCycle[];", self.added)
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
            "content/renderer/renderer_main.cc",
        ):
            self.assertIn(expected, files)
        self.assertGreaterEqual(self.added.count("switches::kFingerprintLocaleHourCycle"), 3)

    def test_renderer_appends_hc_into_shared_unicode_extension(self) -> None:
        for snippet in (
            'hour_cycle == "h12"',
            'hour_cycle == "h23"',
            'unicode_extension += "-hc-" + hour_cycle;',
            "ignoring invalid",
        ):
            self.assertIn(snippet, self.added, snippet)
        self.assertEqual(self.added.count("unicode_extension += "), 1)
        self.assertIn('primary += "-u" + unicode_extension;', self.text)
        self.assertNotIn('primary += "-u" + unicode_extension;', self.added)

    def test_schema_console_and_model(self) -> None:
        schema = json.loads((ROOT / "schema" / "fingerprint_profile.schema.json").read_text())
        prop = schema["properties"]["persona"]["properties"]["locale"]["properties"]["hour_cycle"]
        self.assertEqual(prop["enum"], ["h12", "h23"])
        self.assertEqual(prop.get("default"), "h23")
        env_java = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text()
        self.assertIn('"--fingerprint-locale-hour-cycle=" + localeHourCycleOf(locale)', env_java)
        self.assertIn("static String localeHourCycleOf(JSONObject locale)", env_java)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text()
        self.assertIn('radio("persona.locale.hour_cycle", "小时制", "小时制", new String[] {"h23", "h12"},', specs)
        self.assertIn("0101 已生效", specs)
        self.assertNotIn("Support.STORED_ONLY, false,\n                true, \"内核未消费(小时制随 ICU 默认 locale)", specs)
        env_kt = (ROOT / "console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt").read_text()
        self.assertIn("--fingerprint-locale-hour-cycle=${hourCycleOf(p.hourCycle)}", env_kt)
        self.assertIn("fun hourCycleOf(raw: String): String", env_kt)
        field_check = (ROOT / "tools" / "console-smoke" / "FieldSpecCheck.java").read_text()
        self.assertNotIn('disabledExpected.add("persona.locale.hour_cycle")', field_check)
        self.assertIn("hour_cycle 0101 KERNEL radio", field_check)


if __name__ == "__main__":
    unittest.main()

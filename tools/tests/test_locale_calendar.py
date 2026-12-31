#!/usr/bin/env python3
"""0099 回归:persona.locale.calendar 通过默认 ICU locale 扩展被 Intl 消费。"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class LocaleCalendarTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted((ROOT / "kernel" / "patches").glob("0099-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0099 日历系统补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_kernel_switch_and_forwarding(self) -> None:
        self.assertIn('kFingerprintLocaleCalendar[] = "fingerprint-locale-calendar";', self.added)
        self.assertIn("kFingerprintLocaleCalendar[];", self.added)
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
            "content/renderer/renderer_main.cc",
        ):
            self.assertIn(expected, files)
        self.assertGreaterEqual(self.added.count("switches::kFingerprintLocaleCalendar"), 3)

    def test_renderer_builds_single_valid_unicode_extension(self) -> None:
        for snippet in (
            "std::string unicode_extension;",
            'calendar == "gregory"',
            'calendar == "buddhist"',
            'calendar == "japanese"',
            'calendar == "roc"',
            'calendar == "islamic"',
            'unicode_extension += "-ca-" + calendar;',
            'primary += "-u" + unicode_extension;',
        ):
            self.assertIn(snippet, self.added, snippet)
        self.assertIn("GetLanguageTagFromString(primary)", self.text)
        # 非法值只记日志,不拼出坏扩展,也不阻止原有 0027 语言设置
        self.assertIn("ignoring invalid", self.added)
        self.assertNotIn('primary += "-u-ca-"', self.added)

    def test_schema_console_and_model(self) -> None:
        schema = json.loads((ROOT / "schema" / "fingerprint_profile.schema.json").read_text())
        prop = schema["properties"]["persona"]["properties"]["locale"]["properties"]["calendar"]
        self.assertEqual(prop["enum"], ["gregory", "buddhist", "japanese", "roc", "islamic"])
        self.assertEqual(prop.get("default"), "gregory")
        env_java = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text()
        self.assertIn('"--fingerprint-locale-calendar=" + localeCalendarOf(locale)', env_java)
        self.assertIn("static String localeCalendarOf(JSONObject locale)", env_java)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text()
        self.assertIn('radio("persona.locale.calendar"', specs)
        self.assertIn("0099 已生效", specs)
        env_kt = (ROOT / "console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt").read_text()
        self.assertIn('--fingerprint-locale-calendar=${calendarOf(p.calendar)}', env_kt)
        self.assertIn("fun calendarOf(raw: String): String", env_kt)
        model = (ROOT / "console/app/src/main/java/com/aurora/console/model/FingerprintProfile.kt").read_text()
        self.assertIn('val calendar: String = "gregory",', model)
        self.assertIn('put("calendar", calendar)', model)
        self.assertIn('calendar = locale.optString("calendar", "gregory"),', model)


if __name__ == "__main__":
    unittest.main()

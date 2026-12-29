#!/usr/bin/env python3
"""0100 回归:persona.locale.numbering_system 通过默认 ICU locale 扩展被 Intl 消费。"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


class LocaleNumberingSystemTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted((ROOT / "kernel" / "patches").glob("0100-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0100 数字系统补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_kernel_switch_and_forwarding(self) -> None:
        self.assertIn(
            'kFingerprintLocaleNumberingSystem[] = "fingerprint-locale-numbering-system";',
            self.added,
        )
        self.assertIn("kFingerprintLocaleNumberingSystem[];", self.added)
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
            "content/renderer/renderer_main.cc",
        ):
            self.assertIn(expected, files)
        self.assertGreaterEqual(self.added.count("switches::kFingerprintLocaleNumberingSystem"), 3)

    def test_renderer_appends_nu_into_shared_unicode_extension(self) -> None:
        for snippet in (
            'numbering_system == "latn"',
            'numbering_system == "arab"',
            'numbering_system == "deva"',
            'unicode_extension += "-nu-" + numbering_system;',
            "ignoring invalid",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 不另拼第二个 -u- 段:复用 0099 引入的同一个 unicode_extension
        self.assertEqual(self.added.count("unicode_extension += "), 1)
        self.assertIn('primary += "-u" + unicode_extension;', self.text)
        self.assertNotIn('primary += "-u" + unicode_extension;', self.added)

    def test_schema_console_and_model(self) -> None:
        schema = json.loads((ROOT / "schema" / "fingerprint_profile.schema.json").read_text())
        prop = schema["properties"]["persona"]["properties"]["locale"]["properties"]["numbering_system"]
        self.assertEqual(prop["enum"], ["latn", "arab", "deva"])
        self.assertEqual(prop.get("default"), "latn")
        env_java = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text()
        self.assertIn(
            '"--fingerprint-locale-numbering-system=" + localeNumberingSystemOf(locale)', env_java
        )
        self.assertIn("static String localeNumberingSystemOf(JSONObject locale)", env_java)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text()
        self.assertIn('radio("persona.locale.numbering_system"', specs)
        self.assertIn("0100 已生效", specs)
        self.assertNotIn('stored("persona.locale.numbering_system"', specs)
        env_kt = (ROOT / "console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt").read_text()
        self.assertIn("--fingerprint-locale-numbering-system=${numberingSystemOf(p.numberingSystem)}", env_kt)
        self.assertIn("fun numberingSystemOf(raw: String): String", env_kt)
        model = (ROOT / "console/app/src/main/java/com/aurora/console/model/FingerprintProfile.kt").read_text()
        self.assertIn('val numberingSystem: String = "latn",', model)
        # 0099 遗留的硬编码重复 put 已在 0100 清理,只保留读字段的两行
        self.assertEqual(model.count('put("numbering_system"'), 1)
        self.assertEqual(model.count('put("calendar"'), 1)
        self.assertIn('numberingSystem = locale.optString("numbering_system", "latn"),', model)
        editor = (ROOT / "console/app/src/main/java/com/aurora/console/ui/ProfileEditorScreen.kt").read_text()
        self.assertIn('label = "数字系统",', editor)
        self.assertIn("draft.persona.copy(numberingSystem = it)", editor)


if __name__ == "__main__":
    unittest.main()

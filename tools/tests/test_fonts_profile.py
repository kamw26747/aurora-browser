#!/usr/bin/env python3
"""0102 回归:persona.fonts.profile 通过 --fingerprint-fonts-profile 选择字体集。"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"


class FontsProfileTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0102-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0102 字体配置补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith("+") and not line.startswith("+++")
        )

    def test_switch_defined_and_registered(self) -> None:
        self.assertIn(
            'const char kFingerprintFontsProfile[] = "fingerprint-fonts-profile";',
            self.added,
        )
        self.assertIn("extern const char kFingerprintFontsProfile[];", self.added)
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        for expected in (
            "components/ungoogled/ungoogled_switches.h",
            "components/ungoogled/ungoogled_switches.cc",
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
            "third_party/blink/renderer/platform/fonts/font_cache.cc",
        ):
            self.assertIn(expected, files)
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
        ):
            section = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            added = "\n".join(
                line[1:] for line in section.splitlines() if line.startswith("+") and not line.startswith("+++")
            )
            self.assertIn("switches::kFingerprintFontsProfile", added, expected)

    def test_font_cache_selects_existing_whitelists_by_token(self) -> None:
        self.assertIn("+++ b/third_party/blink/renderer/platform/fonts/font_cache.cc", self.text)
        for snippet in (
            "enum class FontProfile { kNone, kAosp, kSamsung, kWindows };",
            "bool FontProfileHasToken(const std::string& profile, const char* token)",
            "FontProfile GetFingerprintFontProfile()",
            "if (!command_line->HasSwitch(switches::kFingerprint) ||",
            "command_line->HasSwitch(switches::kFingerprintFontsProfile))",
            "profile.size() > 48",
            'FontProfileHasToken(profile, "windows")',
            'FontProfileHasToken(profile, "samsung")',
            'FontProfileHasToken(profile, "aosp")',
            "bool IsSamsungVendorFontFamily(const std::string& lower)",
            'base::StartsWith(lower, "samsung")',
            "const FontProfile font_profile = GetFingerprintFontProfile();",
            "font_profile == FontProfile::kWindows",
            "font_profile == FontProfile::kSamsung",
            "font_profile == FontProfile::kAosp",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 复用既有白名单而不是新增一套:Windows 走 0080 表,AOSP/Samsung 走 0017/0088 表。
        self.assertIn("IsDesktopCommonFontFamily(lower)", self.added)
        self.assertIn("IsCssGenericFamily(lower)", self.added)
        self.assertIn("IsStockAndroidFontFamily(family)", self.added)
        # 缺省/未知取值仍按原平台过滤(新增行里保留旧的 hint 小写化分支)。
        self.assertIn("base::ToLowerASCII(family)", self.added)

    def test_schema_description_and_shape_unchanged(self) -> None:
        schema = json.loads((ROOT / "schema" / "fingerprint_profile.schema.json").read_text())
        prop = schema["properties"]["persona"]["properties"]["fonts"]["properties"]["profile"]
        self.assertEqual(prop["type"], "string")
        self.assertEqual(prop["pattern"], "^[a-z0-9_]+$")
        self.assertEqual(prop["maxLength"], 48)
        self.assertIn("--fingerprint-fonts-profile", prop.get("description", ""))
        # 内置模板值必须能被内核词元解析命中,不引入未落地语义。
        for name, token in (
            ("android-pixel8.json", "aosp"),
            ("android-tablet.json", "samsung"),
            ("desktop-windows.json", "windows"),
        ):
            data = json.loads((ROOT / "schema" / "profiles" / name).read_text())
            profile = data["persona"]["fonts"]["profile"]
            self.assertRegex(profile, r"^[a-z0-9_]+$")
            self.assertIn(token, profile.split("_"), f"{name}: {profile}")

    def test_console_java_emits_and_validates(self) -> None:
        env = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text()
        self.assertIn('"--fingerprint-fonts-profile=" + fontsProfileOf(fonts)', env)
        self.assertIn('JSONObject fonts = optObject(persona, "fonts");', env)
        self.assertIn("static String fontsProfileOf(JSONObject fonts)", env)
        self.assertIn('raw.length() > 48 || !raw.matches("[a-z0-9_]+")', env)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text()
        self.assertIn('text("persona.fonts.profile", "字体配置 fonts.profile", "字体配置",', specs)
        self.assertIn("0102 已生效", specs)
        self.assertNotIn('stored("persona.fonts.profile"', specs)
        field_check = (ROOT / "tools" / "console-smoke" / "FieldSpecCheck.java").read_text()
        self.assertNotIn('disabledExpected.add("persona.fonts.profile")', field_check)
        self.assertIn("fonts.profile 0102 KERNEL editable text", field_check)
        # allow_local_font_access 仍是 NO_KERNEL 禁用。
        self.assertIn('disabledExpected.add("persona.fonts.allow_local_font_access")', field_check)

    def test_console_kotlin_emits_and_validates(self) -> None:
        env = (ROOT / "console/app/src/main/java/com/aurora/console/env/EnvSwitches.kt").read_text()
        self.assertIn("--fingerprint-fonts-profile=${fontProfileOf(p.fontProfile)}", env)
        self.assertIn("fun fontProfileOf(raw: String): String", env)
        self.assertIn('Regex("^[a-z0-9_]{1,48}$")', env)
        kt_test = (
            ROOT / "console" / "app" / "src" / "test" / "java" / "com" / "aurora" / "console"
            / "env" / "EnvSwitchesTest.kt"
        ).read_text()
        self.assertIn("fun fontProfileSwitchFollowsStoredValue()", kt_test)
        self.assertIn("--fingerprint-fonts-profile=android_14_samsung", kt_test)

    def test_readme_and_audit_anchors(self) -> None:
        readme = (ROOT / "kernel" / "patches" / "README.md").read_text()
        self.assertIn("0102-aurora-kernel-fonts-profile.patch", readme)
        audit = (ROOT / "tools" / "console-smoke" / "console_ui_audit_asserts.sh").read_text()
        self.assertIn("F_KERNEL102=", audit)
        self.assertIn("GetFingerprintFontProfile", audit)


if __name__ == "__main__":
    unittest.main()

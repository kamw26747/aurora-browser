#!/usr/bin/env python3
"""0097 回归:--fingerprint-webgl-vendor 的注册链与选池语义。

0097 必须 1) 定义并导出开关 kFingerprintWebglVendor;2) 在
aurora_env_switches 白名单与 render_process_host_impl 的 browser→renderer
透传列表里都出现;3) 在 webgl_fingerprint.cc 的 GetActiveWebGLConfig() 里
按 0x9245(UNMASKED_VENDOR_WEBGL)精确匹配平台池并返回整份 WebGLConfig,
位置在 0084 renderer 匹配之后、种子回落之前;4) 不改 webgl_config_data.h,
保证 0089 的 masked(0x1F00)==unmasked(0x9245)对齐不被破坏;5) Console
render() 下发 persona.gpu.vendor 且字段标注为已生效可编辑。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

KERNEL_FILES = [
    "components/ungoogled/ungoogled_switches.cc",
    "components/ungoogled/ungoogled_switches.h",
    "content/browser/renderer_host/aurora_env_switches.cc",
    "content/browser/renderer_host/render_process_host_impl.cc",
    "third_party/blink/renderer/modules/webgl/webgl_fingerprint.cc",
]


class WebglVendorOverrideTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0097-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0097 WebGL vendor 补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = "\n".join(
            line[1:]
            for line in self.text.splitlines()
            if line.startswith("+") and not line.startswith("+++")
        )
        plus_and_context = "\n".join(
            line[1:] for line in self.text.splitlines() if line.startswith((" ", "+"))
        )
        self.plus_and_context = plus_and_context

    def test_only_expected_files(self) -> None:
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        self.assertEqual(files, KERNEL_FILES)
        # 不碰配置表:0089 的 0x1F00 == 0x9245 对齐原样保留
        self.assertNotIn("webgl_config_data.h", self.text)

    def test_switch_defined_in_both_ungoogled_switches(self) -> None:
        self.assertIn(
            'const char kFingerprintWebglVendor[] = "fingerprint-webgl-vendor";',
            self.added,
        )
        self.assertIn(
            "extern const char kFingerprintWebglVendor[];",
            self.added,
        )

    def test_switch_registered_in_allowlist_and_propagation(self) -> None:
        for expected in (
            "content/browser/renderer_host/aurora_env_switches.cc",
            "content/browser/renderer_host/render_process_host_impl.cc",
        ):
            section = self.text.split(f"+++ b/{expected}", 1)[1].split("diff --git ", 1)[0]
            added = "\n".join(
                line[1:]
                for line in section.splitlines()
                if line.startswith("+") and not line.startswith("+++")
            )
            self.assertIn("switches::kFingerprintWebglVendor", added, expected)

    def test_vendor_match_picks_whole_config_by_unmasked_vendor(self) -> None:
        for snippet in (
            "command_line->HasSwitch(::switches::kFingerprintWebglVendor)",
            "::switches::kFingerprintWebglVendor);",
            "entry.pname == 0x9245 && vendor == entry.value",
            "return &config;",
        ):
            self.assertIn(snippet, self.added, snippet)
        # 只选整份配置,不改写字符串表项(否则会破坏 0089 masked==unmasked)
        code_only = "\n".join(
            line.split("//", 1)[0] for line in self.added.splitlines()
        )
        self.assertNotIn("entry.value =", code_only)
        self.assertNotIn("0x1F00", code_only)

    def test_vendor_match_runs_after_renderer_match_before_seed_pick(self) -> None:
        # 0084 的 renderer 匹配块在 webgl_fingerprint.cc 约 79-97 行;0097 的
        # vendor 块必须落在这之后、种子回落注释之前。
        renderer_patch = sorted(PATCH_DIR.glob("0084-*.patch"))
        self.assertEqual(len(renderer_patch), 1, "缺 0084 WebGL renderer 补丁")
        self.assertIn(
            "entry.pname == 0x9246 && renderer == entry.value",
            renderer_patch[0].read_text(encoding="utf-8"),
        )
        section = self.text.split(
            "+++ b/third_party/blink/renderer/modules/webgl/webgl_fingerprint.cc", 1
        )[1]
        header = re.search(r"^@@ -(\d+),(\d+) \+(\d+),(\d+) @@", section, re.M)
        self.assertIsNotNone(header)
        # 0084 新增块起于 79 行,覆盖 20 行到约 98 行;0097 插入点必须在其后。
        self.assertGreaterEqual(int(header.group(1)), 95)
        before_add, after_add = section.split("\n+", 1)
        # 插入点前是 renderer 匹配块尾部,插入点后紧接着种子回落注释。
        self.assertTrue(before_add.rstrip().endswith("  }"), "vendor 块应紧跟 renderer 匹配块")
        self.assertIn(
            "  // Aurora: the seed is a hex string derived by the Console",
            after_add,
        )
        self.assertNotIn("0x9246", self.added)

    def test_console_wires_vendor_switch_and_marks_gpu_fields_live(self) -> None:
        java_switches = (ROOT / "console-java" / "AuroraEnvSwitches.java").read_text(
            encoding="utf-8"
        )
        self.assertIn('gpu.optString("vendor", "")', java_switches)
        self.assertIn('"--fingerprint-webgl-vendor=" + gpuVendor', java_switches)
        kt_switches = (
            ROOT / "console" / "app" / "src" / "main" / "java" / "com" / "aurora"
            / "console" / "env" / "EnvSwitches.kt"
        ).read_text(encoding="utf-8")
        self.assertIn("--fingerprint-webgl-vendor=$it", kt_switches)
        self.assertIn("clean(p.gpuVendor)", kt_switches)
        specs = (ROOT / "console-java" / "AuroraFieldSpecs.java").read_text(encoding="utf-8")
        for path in ("persona.gpu.vendor", "persona.gpu.renderer"):
            block = specs.split(f'"{path}"', 1)[1][:400]
            self.assertIn("Support.KERNEL, true, true", block, path)
            self.assertNotIn("仅记录", block, path)
        field_check = (
            ROOT / "tools" / "console-smoke" / "FieldSpecCheck.java"
        ).read_text(encoding="utf-8")
        self.assertNotIn('disabledExpected.add("persona.gpu.vendor")', field_check)
        self.assertNotIn('disabledExpected.add("persona.gpu.renderer")', field_check)


if __name__ == "__main__":
    unittest.main()

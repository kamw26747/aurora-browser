#!/usr/bin/env python3
"""0089 回归:每个 WebGL 配置的 masked vendor 必须与 unmasked vendor 一致。

CreepJS 的 masked/unmasked vendor lie:配置表里 masked GL_VENDOR (0x1F00)
一直是 "WebKit",而同数组 UNMASKED_VENDOR_WEBGL (0x9245) 才是真实厂牌。
这里解析 0089 补丁的 hunk,要求 40 处改动都把 0x1F00 改成同一配置里
0x9245 的值,且 masked renderer 仍是 "WebKit WebGL"。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

VENDOR_RE = re.compile(r'^\s*[+ ]\s*\{0x1F00, "([^"]*)"\},')
UNMASKED_RE = re.compile(r'^\s*[+]?\s*\{0x9245, "([^"]*)"\},')
RENDERER_RE = re.compile(r'^\s*[+]?\s*\{0x1F01, "([^"]*)"\},')


class WebglMaskedVendorTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0089-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0089 WebGL vendor 补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.hunks: list[list[str]] = []
        current: list[str] = []
        for line in self.text.splitlines():
            if line.startswith("@@ "):
                if current:
                    self.hunks.append(current)
                current = [line]
            elif current and line[:1] in (" ", "+", "-"):
                current.append(line)
        if current:
            self.hunks.append(current)

    def test_only_targets_webgl_config_data(self) -> None:
        files = re.findall(r"^\+\+\+ b/(\S+)", self.text, re.M)
        self.assertEqual(files, ["components/ungoogled/webgl_config_data.h"])

    def test_every_config_masked_vendor_matches_unmasked(self) -> None:
        changed = 0
        for hunk in self.hunks:
            added = [
                m.group(1)
                for line in hunk
                if line.startswith("+")
                for m in [VENDOR_RE.match(line)]
                if m
            ]
            removed = [
                line for line in hunk if line.startswith("-") and "0x1F00" in line
            ]
            if not added and not removed:
                continue  # 文件头注释 hunk
            self.assertEqual(len(added), 1, hunk[0])
            unmasked = [
                m.group(1)
                for line in hunk
                if not line.startswith("-")
                for m in [UNMASKED_RE.match(line)]
                if m
            ]
            self.assertEqual(len(unmasked), 1, hunk[0])
            self.assertEqual(len(removed), 1, hunk[0])
            self.assertEqual(added[0], unmasked[0], hunk[0])
            self.assertNotIn('"WebKit"', added[0], hunk[0])
            changed += 1
        self.assertEqual(changed, 40, "应覆盖全部 40 个 WebGL 配置")

    def test_masked_renderer_stays_webkit_webgl(self) -> None:
        renderers = {
            m.group(1)
            for hunk in self.hunks
            for line in hunk
            if not line.startswith("-")
            for m in [RENDERER_RE.match(line)]
            if m
        }
        self.assertEqual(renderers, {"WebKit WebGL"})
        self.assertNotIn('{0x1F01, "WebKit WebGL"}', "\n".join(
            line for line in self.text.splitlines() if line.startswith("+")
        ))


if __name__ == "__main__":
    unittest.main()

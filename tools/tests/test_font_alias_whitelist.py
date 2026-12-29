#!/usr/bin/env python3
"""0088 回归:Android 字体白名单必须覆盖 AOSP fonts.xml 的桌面别名。

CreepJS 用桌面字体名与 monospace 比宽度来数字体;0017 的前缀白名单拒绝了
这些名字(真机 count=0)。0088 放行的正是 AOSP fonts.xml 里的 alias 族名,
且必须保持精确匹配,不能连带放开 OEM 字体前缀。这里直接解析最终补丁的
新增行,防止以后改写别名表时漏项或误加通配。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCH_DIR = ROOT / "kernel" / "patches"

# AOSP fonts.xml 的桌面别名(aliases -> sans-serif/serif/monospace/serif-monospace)
AOSP_ALIASES = {
    "arial",
    "helvetica",
    "tahoma",
    "verdana",
    "times",
    "times new roman",
    "georgia",
    "palatino",
    "monaco",
    "courier",
    "courier new",
}


class AospFontAliasWhitelistTest(unittest.TestCase):
    def setUp(self) -> None:
        patches = sorted(PATCH_DIR.glob("0088-*.patch"))
        self.assertEqual(len(patches), 1, "缺 0088 字体别名补丁")
        self.text = patches[0].read_text(encoding="utf-8")
        self.added = [
            line[1:]
            for line in self.text.splitlines()
            if line.startswith("+") and not line.startswith("+++")
        ]

    def _aliases(self) -> list[str]:
        body: list[str] = []
        inside = False
        for line in self.added:
            if "kAospAliases[] = {" in line:
                inside = True
                continue
            if inside:
                if line.strip().startswith("};"):
                    return re.findall(r'"([^"]+)"', "\n".join(body))
                body.append(line)
        self.fail("补丁里找不到 kAospAliases 数组")

    def test_patch_targets_android_stock_font_filter(self) -> None:
        self.assertIn(
            "third_party/blink/renderer/platform/fonts/font_cache.cc",
            self.text,
        )
        # 新名单必须位于 IsStockAndroidFontFamily 的 return false 之前(和
        # 0017/0080 的前缀表在同一函数里生效)。
        self.assertIn("IsStockAndroidFontFamily", self.text)
        self.assertIn("return false;", self.text)

    def test_covers_every_aosp_alias(self) -> None:
        self.assertEqual(sorted(self._aliases()), sorted(AOSP_ALIASES))

    def test_creepjs_desktop_probes_hit_enough_aliases(self) -> None:
        aliases = {a.lower() for a in self._aliases()}
        probes = [
            "Arial",
            "Helvetica",
            "Tahoma",
            "Verdana",
            "Times",
            "Times New Roman",
            "Georgia",
            "Palatino",
            "Monaco",
            "Courier",
            "Courier New",
        ]
        hits = [p for p in probes if p.lower() in aliases]
        self.assertGreaterEqual(len(hits), 5, hits)

    def test_alias_match_is_exact_and_case_insensitive(self) -> None:
        # 代码用 lower == alias 精确匹配:大小写归一后命中;OEM 字体与
        # "arial black" 这类扩展族名不会因为前缀被放行。
        self.assertIn("if (lower == alias)", "\n".join(self.added))
        aliases = {a.lower() for a in self._aliases()}
        for vendor in ("SamsungOne", "MiSans", "HarmonyOS Sans", "OPPO Sans"):
            self.assertNotIn(vendor.lower(), aliases)
        self.assertNotIn("arial black", aliases)


if __name__ == "__main__":
    unittest.main()

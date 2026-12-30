#!/usr/bin/env python3
"""所有 kernel 补丁必须是 git format-patch 的 mbox 格式。

checks.yml 与 scripts/gn_gen.sh 都用 `git am --3way` 顺序应用补丁;裸
`diff --git` 文件会被 git am 判为 "Patch format detection failed",
而且会连带后面的补丁上下文失配。这里提前把这类错误挡在 push 前。
"""

from __future__ import annotations

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PATCHES = ROOT / "kernel" / "patches"


class PatchMboxFormatTest(unittest.TestCase):
    def test_every_patch_is_an_mbox_message(self) -> None:
        files = sorted(PATCHES.glob("*.patch"))
        self.assertGreater(len(files), 0)
        bad = []
        for p in files:
            head = p.read_text(encoding="utf-8", errors="replace").splitlines()[:8]
            if not head or not head[0].startswith("From "):
                bad.append((p.name, "缺少 'From <sha> Mon Sep 17 00:00:00 2001' 头"))
                continue
            if not any(line.startswith("Subject:") for line in head):
                bad.append((p.name, "缺少 Subject:"))
            if "diff --git " not in p.read_text(encoding="utf-8", errors="replace"):
                bad.append((p.name, "缺少 diff --git"))
        self.assertEqual(bad, [], f"非 mbox 格式的补丁: {bad}")

    def test_diff_follows_headers(self) -> None:
        # diff 必须出现在邮件头之后,且 patch 文件里存在真正的 diff --git 段。
        for p in sorted(PATCHES.glob("*.patch")):
            text = p.read_text(encoding="utf-8", errors="replace")
            diff = text.find("\ndiff --git ")
            self.assertNotEqual(diff, -1, f"{p.name}: 缺少 diff --git")
            self.assertGreater(diff, 0, f"{p.name}: diff 出现在文件开头(缺 mbox 头)")


if __name__ == "__main__":
    unittest.main()

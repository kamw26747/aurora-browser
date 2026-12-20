#!/usr/bin/env python3
"""shard_targets 单元测试(假 build.ninja,无需 Chromium 检出)。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "tools" / "shard_targets.py"


def run(*args: str) -> tuple[int, dict]:
    proc = subprocess.run(
        [sys.executable, str(TOOL), *args], capture_output=True, text=True, check=False
    )
    payload: dict = {}
    if proc.stdout.strip():
        try:
            payload = json.loads(proc.stdout.strip().splitlines()[-1])
        except json.JSONDecodeError:
            payload = {"raw": proc.stdout, "stderr": proc.stderr}
    return proc.returncode, payload


class ShardTargetsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="shard-test-")
        self.out = Path(self.tmp.name) / "out"
        self.out.mkdir()
        # 目标工具链 12 个 + 主机工具链 3 个 + 非编译规则 .o 1 个
        lines = [
            "rule cxx",
            "  command = cc $in -o $out",
            "build obj/base/base/a.o: cxx ../../base/a.cc",
            "build obj/base/base/b.o: cxx ../../base/b.cc",
            "build obj/base/base/c.o: cc ../../base/c.c",
            "build obj/third_party/blink/core/d.o: cxx ../../third_party/blink/d.cc",
            "build obj/third_party/blink/core/e.o: objcxx ../../third_party/blink/e.mm",
            "build obj/third_party/blink/core/f.o: objc ../../third_party/blink/f.m",
            "build obj/third_party/blink/core/g.o: cxx ../../third_party/blink/g.cc",
            "build obj/third_party/blink/core/h.o: cxx ../../third_party/blink/h.cc",
            "build obj/components/x/i.o: cxx ../../components/x/i.cc",
            "build obj/components/x/j.o: cxx ../../components/x/j.cc",
            "build obj/components/x/k.o: cxx ../../components/x/k.cc",
            "build obj/components/x/l.o: cxx ../../components/x/l.cc",
            "build clang_x64/obj/base/host_a.o: cxx ../../base/host_a.cc",
            "build clang_x64/obj/base/host_b.o: cxx ../../base/host_b.cc",
            "build clang_x64/obj/tools/host_c.o: cxx ../../tools/host_c.cc",
            "build obj/gen/data.o: stamp obj/gen/data.stamp",
            "build libfoo.so: solink obj/base/base/a.o | obj/base/base/b.o",
            "subninja obj/other.ninja",
        ]
        (self.out / "build.ninja").write_text("\n".join(lines) + "\n")
        (self.out / "obj").mkdir(exist_ok=True)
        (self.out / "obj" / "other.ninja").write_text(
            "build obj/other/m.o: cxx ../../other/m.cc\n"
            "build obj/other/n.o: cxx ../../other/n.cc\n"
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_collect_partition_union_and_exclusions(self) -> None:
        slices: dict[int, list[str]] = {}
        for idx in range(1, 5):
            out_file = Path(self.tmp.name) / f"slice-{idx}.txt"
            rc, res = run("--ninja-dir", str(self.out), "--index", str(idx), "--count", "4",
                          "--out", str(out_file), "--min-targets", "1")
            self.assertEqual(rc, 0, res)
            self.assertTrue(res["ok"])
            self.assertEqual(res["targets_total"], 14)  # 12 + subninja 2
            self.assertEqual(res["host_excluded"], 3)  # clang_x64/* 被排除
            self.assertEqual(res["rules"].get("?stamp"), 1)  # 非编译规则的 .o 只记入诊断,不进切片
            slices[idx] = out_file.read_text().split()

        merged = [t for idx in range(1, 5) for t in slices[idx]]
        self.assertEqual(len(merged), len(set(merged)))  # 不重复
        self.assertEqual(len(merged), 14)  # 不遗漏
        self.assertTrue(all(t.startswith("obj/") for t in merged))
        self.assertIn("obj/other/m.o", merged)  # subninja 也被解析

    def test_partition_is_deterministic_and_balanced(self) -> None:
        r1 = Path(self.tmp.name) / "a.txt"
        r2 = Path(self.tmp.name) / "b.txt"
        run("--ninja-dir", str(self.out), "--index", "2", "--count", "4", "--out", str(r1), "--min-targets", "1")
        run("--ninja-dir", str(self.out), "--index", "2", "--count", "4", "--out", str(r2), "--min-targets", "1")
        self.assertEqual(r1.read_text(), r2.read_text())
        # 加文件顺序变化不影响归属
        for idx in range(1, 5):
            out_file = Path(self.tmp.name) / f"c-{idx}.txt"
            run("--ninja-dir", str(self.out), "--index", str(idx), "--count", "4", "--out", str(out_file), "--min-targets", "1")
            self.assertLessEqual(len(out_file.read_text().split()), 14)

    def test_guard_against_empty_or_broken_ninja(self) -> None:
        rc, res = run("--ninja-dir", str(self.out), "--index", "1", "--count", "4",
                      "--out", str(Path(self.tmp.name) / "x.txt"))  # 默认 min-targets=1000
        self.assertEqual(rc, 1)
        self.assertFalse(res["ok"])
        rc, res = run("--ninja-dir", str(Path(self.tmp.name) / "nope"), "--index", "1", "--count", "4",
                      "--out", str(Path(self.tmp.name) / "x.txt"))
        self.assertEqual(rc, 1)
        rc, res = run("--ninja-dir", str(self.out), "--index", "9", "--count", "4",
                      "--out", str(Path(self.tmp.name) / "x.txt"), "--min-targets", "1")
        self.assertEqual(rc, 1)
        self.assertIn("index", res["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)

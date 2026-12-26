#!/usr/bin/env python3
"""ccache_relay 单元测试(仅用标准库,compressor=none 跑完整流程)。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RELAY = ROOT / "tools" / "ccache_relay.py"


def run(*args: str) -> tuple[int, dict]:
    proc = subprocess.run(
        [sys.executable, str(RELAY), *args], capture_output=True, text=True, check=False
    )
    try:
        payload = json.loads(proc.stdout.strip().splitlines()[-1]) if proc.stdout.strip() else {}
    except json.JSONDecodeError:
        payload = {"raw": proc.stdout, "stderr": proc.stderr}
    return proc.returncode, payload


def make_entry(ccache_dir: Path, name_hash: str, kind: str, payload: bytes) -> None:
    d = ccache_dir / name_hash[0] / name_hash[1]
    d.mkdir(parents=True, exist_ok=True)
    (d / f"{name_hash}{kind}").write_bytes(payload)


class RelayTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="relay-test-")
        self.root = Path(self.tmp.name)
        self.ccache = self.root / "ccache"
        self.ccache.mkdir()
        self.out = self.root / "out"
        self.out.mkdir()

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_end_to_end_relay_and_compact(self) -> None:
        # ---- stage 1: 10 个条目,分片大小 256 字节 -> 强制多分片 ----
        for i in range(10):
            make_entry(self.ccache, f"hash{i:012d}", "R", bytes([i]) * 300)
            make_entry(self.ccache, f"hash{i:012d}", "M", bytes([i]) * 20)
        (self.ccache / "ccache.conf").write_text("max_size = 14G\n")
        (self.ccache / "tmp").mkdir()
        (self.ccache / "tmp" / "junkR").write_bytes(b"should be ignored")

        rc, res = run(
            "pack", "--ccache-dir", str(self.ccache), "--out-dir", str(self.out),
            "--gen", "1", "--chunk-bytes", "256", "--compressor", "none",
        )
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 20)  # ccache.conf / tmp 被忽略
        self.assertEqual(res["total_entries"], 20)
        self.assertGreater(res["parts"], 1)

        state = json.loads((self.out / "state.json").read_text())
        self.assertEqual(state["gen"], 1)
        self.assertEqual(len(state["deltas"]), 1)
        self.assertEqual(len(state["deltas"][0]["parts"]), res["parts"])
        manifest1 = json.loads((self.out / "manifest-0001.json").read_text())
        self.assertEqual(manifest1["entry_count"], 20)

        # ---- 还原到全新目录 ----
        dest1 = self.root / "restored-ccache"
        rc, res = run("extract", "--src-dir", str(self.out), "--state", str(self.out / "state.json"),
                      "--dest", str(dest1), "--verify")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["files"], 20)
        self.assertTrue((dest1 / "h" / "a" / "hash000000000000R").exists())

        # 还原后的内容与源逐字节一致
        restored = dest1 / "h" / "a" / "hash000000000000R"
        self.assertEqual(restored.read_bytes(), bytes([0]) * 300)

        # ---- stage 2: 新增 3 个文件,旧文件不重复入包 ----
        for i in range(10, 13):
            make_entry(self.ccache, f"hash{i:012d}", "R", bytes([i]) * 128)
        rc, res = run(
            "pack", "--ccache-dir", str(self.ccache),
            "--old-manifest", str(self.out / "manifest-0001.json"),
            "--prev-state", str(self.out / "state.json"),
            "--out-dir", str(self.out), "--gen", "2",
            "--chunk-bytes", "256", "--compressor", "none",
        )
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 3)
        self.assertEqual(res["total_entries"], 23)

        # ---- plan: base -> delta 升序 ----
        rc, plan = run("plan", "--state", str(self.out / "state.json"))
        self.assertEqual(rc, 0, plan)
        names = plan["assets"]
        self.assertTrue(names[0].startswith("delta-0001"))
        self.assertTrue(any(n.startswith("delta-0002") for n in names))

        # ---- stage 2 的增量还原:先 1 再 2,得到 23 个条目 ----
        dest2 = self.root / "restored-ccache-2"
        rc, res = run("extract", "--src-dir", str(self.out), "--state", str(self.out / "state.json"),
                      "--dest", str(dest2), "--verify")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["files"], 23)
        self.assertEqual(res["archives"], 2)

        # ---- verify:损坏分片能被检出 ----
        first_part = self.out / names[0]
        original = first_part.read_bytes()
        first_part.write_bytes(original[:-1] + bytes([original[-1] ^ 0xFF]))
        rc, res = run("verify", "--dir", str(self.out), "--state", str(self.out / "state.json"))
        self.assertEqual(rc, 1)
        self.assertFalse(res["ok"])
        self.assertTrue(any("sha256" in e or "大小" in e for e in res["errors"]))
        first_part.write_bytes(original)

        # ---- compact:合并为 base,清空 delta ----
        compact_out = self.root / "compact-out"
        rc, res = run("compact", "--dir", str(self.out), "--state", str(self.out / "state.json"),
                      "--out-dir", str(compact_out), "--chunk-bytes", "512", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["entries"], 23)
        cstate = json.loads((compact_out / "state.json").read_text())
        self.assertIsNotNone(cstate["base"])
        self.assertEqual(cstate["deltas"], [])
        self.assertEqual(cstate["gen"], 2)

        # 只用 base 还原也能得到 23 个条目
        dest3 = self.root / "restored-ccache-3"
        rc, res = run("extract", "--src-dir", str(compact_out), "--state", str(compact_out / "state.json"),
                      "--dest", str(dest3), "--verify")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["files"], 23)
        self.assertEqual(res["archives"], 1)
        self.assertTrue((dest3 / "h" / "a" / "hash000000000012R").exists())

    def test_pack_no_new_entries_is_noop(self) -> None:
        make_entry(self.ccache, "aaaaaaaaaaaaaaaa", "R", b"x" * 64)
        rc, res = run("pack", "--ccache-dir", str(self.ccache), "--out-dir", str(self.out),
                      "--gen", "1", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 1)
        rc, res = run("pack", "--ccache-dir", str(self.ccache),
                      "--old-manifest", str(self.out / "manifest-0001.json"),
                      "--prev-state", str(self.out / "state.json"),
                      "--out-dir", str(self.out), "--gen", "2", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 0)
        self.assertIsNone(res["archive"])
        state = json.loads((self.out / "state.json").read_text())
        self.assertEqual(len(state["deltas"]), 1)  # 没有新增 delta 资产
        self.assertEqual(state["gen"], 1)  # gen 不前进
        self.assertIsNone(res["manifest"])  # 空跑不写新 manifest
        self.assertFalse((self.out / "manifest-0002.json").exists())  # 不留孤儿 manifest

    def test_empty_cache_rejected(self) -> None:
        rc, res = run("pack", "--ccache-dir", str(self.ccache), "--out-dir", str(self.out),
                      "--gen", "1", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 0)
        self.assertIsNone(res["archive"])

    def test_merge_manifests_union_and_missing_input(self) -> None:
        """分片车道:主车道 + 自己车道的 manifest 求并集,缺文件时跳过而不报错。"""
        m1 = self.root / "m1.json"
        m2 = self.root / "m2.json"
        m1.write_text(json.dumps({"version": 1, "gen": 1, "entry_count": 1, "entries": {"a/baR": 10, "c/dcM": 5}}))
        m2.write_text(json.dumps({"version": 1, "gen": 2, "entry_count": 2, "entries": {"c/dcM": 5, "e/feR": 7}}))
        merged = self.root / "merged.json"
        rc, res = run("merge-manifests", "--out", str(merged), "--gen", "9",
                      str(m1), str(self.root / "missing.json"), str(m2))
        self.assertEqual(rc, 0, res)
        data = json.loads(merged.read_text())
        self.assertEqual(data["entries"], {"a/baR": 10, "c/dcM": 5, "e/feR": 7})
        self.assertEqual(data["entry_count"], 3)
        self.assertEqual(data["gen"], 9)  # 仅记录,不参与 diff
        self.assertEqual(res["used"], [str(m1), str(m2)])

    def test_consolidate_dedup_and_min_gen(self) -> None:
        """consolidate: 多车道重复条目只留一份;plan/extract --min-gen 只取增量。"""
        # 主车道 gen=2(base 含 a,b + delta 含 c),分片车道 s1 gen=1(含 b,c)
        lane_main = self.root / "lane-main"
        make_entry(lane_main, "aaaaaaaaaaaaaaaa", "R", b"a" * 64)
        make_entry(lane_main, "bbbbbbbbbbbbbbbb", "R", b"b" * 64)
        out_main = self.root / "out-main"
        rc, res = run("pack", "--ccache-dir", str(lane_main), "--out-dir", str(out_main),
                      "--gen", "1", "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        make_entry(lane_main, "cccccccccccccccc", "R", b"c" * 64)
        rc, res = run("pack", "--ccache-dir", str(lane_main),
                      "--old-manifest", str(out_main / "manifest-0001.json"),
                      "--prev-state", str(out_main / "state.json"),
                      "--out-dir", str(out_main), "--gen", "2",
                      "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 1)

        lane_s1 = self.root / "lane-s1"
        make_entry(lane_s1, "bbbbbbbbbbbbbbbb", "R", b"b" * 64)
        make_entry(lane_s1, "cccccccccccccccc", "R", b"c" * 64)
        out_s1 = self.root / "out-s1"
        rc, res = run("pack", "--ccache-dir", str(lane_s1), "--out-dir", str(out_s1),
                      "--gen", "1", "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)

        # 两条车道解压进同一 merged 目录(模拟 consolidate_ccache_lanes.sh)
        merged = self.root / "merged"
        for src, st in ((out_main, out_main), (out_s1, out_s1)):
            rc, res = run("extract", "--src-dir", str(src), "--state", str(st / "state.json"),
                          "--dest", str(merged), "--verify")
            self.assertEqual(rc, 0, res)

        cons_out = self.root / "cons-out"
        rc, res = run("consolidate", "--merged-dir", str(merged), "--out-dir", str(cons_out),
                      "--gen", "5", "--chromium-rev", "rev-x",
                      "--covered-lane", "main=2", "--covered-lane", "s1=1",
                      "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["entries"], 3)  # 去重后只有 a,b,c
        self.assertEqual(res["gen"], 5)
        self.assertGreater(res["parts"], 1)
        cstate = json.loads((cons_out / "state.json").read_text())
        self.assertEqual(cstate["gen"], 5)
        self.assertEqual(cstate["base"]["gen"], 5)
        self.assertEqual(cstate["deltas"], [])
        self.assertEqual(cstate["consolidated_lanes"], {"main": 2, "s1": 1})
        cman = json.loads((cons_out / "manifest-0005.json").read_text())
        self.assertEqual(cman["entry_count"], 3)
        self.assertEqual(len(cman["entries"]), 3)
        self.assertEqual(cman["gen"], 5)

        # 分片车道之后又推进了一代(gen=2 delta 新增 d),主车道也推进(gen=6 新增 e)
        make_entry(lane_s1, "dddddddddddddddd", "R", b"d" * 64)
        rc, res = run("pack", "--ccache-dir", str(lane_s1),
                      "--old-manifest", str(out_s1 / "manifest-0001.json"),
                      "--prev-state", str(out_s1 / "state.json"),
                      "--out-dir", str(out_s1), "--gen", "2",
                      "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 1)
        make_entry(lane_main, "eeeeeeeeeeeeeeee", "R", b"e" * 64)
        rc, res = run("pack", "--ccache-dir", str(lane_main),
                      "--old-manifest", str(cons_out / "manifest-0005.json"),
                      "--prev-state", str(cons_out / "state.json"),
                      "--out-dir", str(cons_out), "--gen", "6",
                      "--chunk-bytes", "128", "--compressor", "none")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["added"], 1)
        state6 = json.loads((cons_out / "state.json").read_text())
        self.assertEqual(state6["consolidated_lanes"], {"main": 2, "s1": 1})  # pack 保留字段

        # plan --min-gen 1:只列分片 gen>1 的 delta,不再列 gen=1 的 base
        rc, plan = run("plan", "--state", str(out_s1 / "state.json"), "--min-gen", "1")
        self.assertEqual(rc, 0, plan)
        self.assertEqual(plan["count"], len(plan["assets"]))
        self.assertTrue(plan["assets"])
        self.assertTrue(all(a.startswith("delta-0002") for a in plan["assets"]))
        s1_state = json.loads((out_s1 / "state.json").read_text())
        expected_bytes = sum(p["size"] for p in s1_state["deltas"][-1]["parts"])
        self.assertEqual(plan["bytes"], expected_bytes)

        # 主车道 --min-gen 5:只取 gen>5 的 delta-0006(不含 gen=5 的 consolidated base)
        rc, plan6 = run("plan", "--state", str(cons_out / "state.json"), "--min-gen", "5")
        self.assertEqual(rc, 0, plan6)
        self.assertTrue(all(a.startswith("delta-0006") for a in plan6["assets"]))
        self.assertFalse(any(a.startswith("base.tar") for a in plan6["assets"]))
        # --min-gen 0:base(gen5) 与 delta6 都要
        rc, plan_all = run("plan", "--state", str(cons_out / "state.json"), "--min-gen", "0")
        self.assertEqual(rc, 0, plan_all)
        self.assertTrue(any(a.startswith("base.tar") for a in plan_all["assets"]))
        self.assertTrue(any(a.startswith("delta-0006") for a in plan_all["assets"]))

        # 增量还原:主车道 base+delta6 再叠加分片 delta2,得到 a,b,c,d,e
        dest = self.root / "restored-cons"
        rc, res = run("extract", "--src-dir", str(cons_out), "--state", str(cons_out / "state.json"),
                      "--dest", str(dest), "--verify")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["files"], 4)
        rc, res = run("extract", "--src-dir", str(out_s1), "--state", str(out_s1 / "state.json"),
                      "--dest", str(dest), "--verify", "--min-gen", "1")
        self.assertEqual(rc, 0, res)
        self.assertEqual(res["files"], 1)
        self.assertEqual(res["archives"], 1)
        self.assertTrue((dest / "d" / "d" / "ddddddddddddddddR").exists())
        self.assertEqual((dest / "d" / "d" / "ddddddddddddddddR").read_bytes(), b"d" * 64)
        self.assertEqual(len(list(dest.rglob("*R"))), 5)

    def test_consolidate_empty_merged_rejected(self) -> None:
        empty = self.root / "empty"
        empty.mkdir()
        rc, res = run("consolidate", "--merged-dir", str(empty), "--out-dir", str(self.out),
                      "--gen", "1", "--compressor", "none")
        self.assertEqual(rc, 1)
        self.assertFalse(res["ok"])
        self.assertIn("没有 ccache 条目", res["error"])


if __name__ == "__main__":
    unittest.main(verbosity=2)

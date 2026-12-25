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


if __name__ == "__main__":
    unittest.main(verbosity=2)

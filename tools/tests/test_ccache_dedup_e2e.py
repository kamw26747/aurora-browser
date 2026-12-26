#!/usr/bin/env python3
"""ccache 车道去重 / 增量恢复的端到端测试。

用 fake-gh(把 Release 映射为本地目录)驱动真实脚本:
  scripts/restore_ccache_lanes.sh
  scripts/publish_ccache_lane.sh
  scripts/consolidate_ccache_lanes.sh
  tools/ccache_relay.py
覆盖:全量冷启、旧 state 兼容、consolidate 去重、hot 热启跳过分片、分片增量还原、
主车道吸收分片增量、added=0 noop、并发推进 gen 重试、consolidate 复核中止、回滚、
shards=-16 全车道路径。
"""

from __future__ import annotations

import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RELAY = ROOT / "tools" / "ccache_relay.py"
RESTORE = ROOT / "scripts" / "restore_ccache_lanes.sh"
PUBLISH = ROOT / "scripts" / "publish_ccache_lane.sh"
CONSOLIDATE = ROOT / "scripts" / "consolidate_ccache_lanes.sh"
MAIN_RELEASE = "ccache-testrev-x64"
REV = "testrev"

FAKE_GH = r'''#!/usr/bin/env python3
import fnmatch, json, os, shutil, subprocess, sys
from pathlib import Path

ROOT = Path(os.environ["FAKE_GH_ROOT"])
LOG = Path(os.environ["FAKE_GH_LOG"])
args = sys.argv[1:]
with LOG.open("a", encoding="utf-8") as fh:
    fh.write(" ".join(args) + "\n")


def fail(msg: str) -> None:
    print(msg, file=sys.stderr)
    sys.exit(1)


if not args or args[0] != "release":
    fail("fake gh: unsupported command")
sub = args[1] if len(args) > 1 else ""

if sub == "view":
    tag = args[2]
    d = ROOT / tag
    if not d.is_dir():
        fail(f"release not found: {tag}")
    if "--json" in args:
        names = sorted(p.name for p in d.iterdir() if p.is_file())
        if "--jq" in args and ".assets[].name" in " ".join(args):
            print("\n".join(names))
        else:
            print(json.dumps({"assets": [{"name": n} for n in names]}))
    else:
        print(f"tag: {tag}")
    sys.exit(0)

if sub == "download":
    tag = args[2]
    d = ROOT / tag
    if not d.is_dir():
        fail(f"release not found: {tag}")
    pattern, dest = "*", None
    i = 3
    while i < len(args):
        if args[i] == "--pattern":
            pattern, i = args[i + 1], i + 2
        elif args[i] == "--dir":
            dest, i = args[i + 1], i + 2
        elif args[i] == "--clobber":
            i += 1
        else:
            i += 1
    if dest is None:
        fail("fake gh: --dir required")
    hang_pattern = os.environ.get("FAKE_GH_HANG_PATTERN", "")
    if hang_pattern and hang_pattern in pattern:
        import time
        time.sleep(600)
    fail_pattern = os.environ.get("FAKE_GH_FAIL_PATTERN", "")
    fail_tag = os.environ.get("FAKE_GH_FAIL_TAG", "")
    if fail_pattern and fail_pattern in pattern and (not fail_tag or fail_tag in tag):
        fail_times = int(os.environ.get("FAKE_GH_FAIL_TIMES", "1"))
        cnt_file = ROOT / ".fail_count"
        n = int(cnt_file.read_text()) + 1 if cnt_file.exists() else 1
        cnt_file.write_text(str(n))
        if n <= fail_times:
            fail(f"simulated network failure for pattern {pattern} (attempt {n})")
    if pattern == "state.json":
        counter = ROOT / ".state_dl_count"
        n = int(counter.read_text()) + 1 if counter.exists() else 1
        counter.write_text(str(n))
        hook = os.environ.get("FAKE_GH_HOOK_CMD", "")
        hook_at = int(os.environ.get("FAKE_GH_HOOK_COUNT", "1"))
        fired = ROOT / ".hook_fired"
        if hook and n == hook_at and not fired.exists():
            fired.write_text("1")
            subprocess.run(hook, shell=True, check=True)
    matched = [p for p in sorted(d.iterdir()) if p.is_file() and fnmatch.fnmatch(p.name, pattern)]
    if not matched:
        fail(f"no asset matching {pattern} in {tag}")
    Path(dest).mkdir(parents=True, exist_ok=True)
    for p in matched:
        shutil.copy2(p, Path(dest) / p.name)
    sys.exit(0)

if sub == "upload":
    tag = args[2]
    d = ROOT / tag
    d.mkdir(parents=True, exist_ok=True)
    for f in args[3:]:
        if f == "--clobber":
            continue
        shutil.copy2(f, d / Path(f).name)
    sys.exit(0)

if sub == "create":
    (ROOT / args[2]).mkdir(parents=True, exist_ok=True)
    sys.exit(0)

if sub == "delete-asset":
    tag, name = args[2], args[3]
    p = ROOT / tag / name
    if p.exists():
        p.unlink()
    sys.exit(0)

fail(f"fake gh: unsupported release subcommand {sub}")
'''

BUMP_HELPER = r'''#!/usr/bin/env python3
"""模拟另一个 run 抢先推进某条车道:用 relay pack 生成 gen+1 并写入 fake release 目录。"""
import json, shutil, subprocess, sys, tempfile
from pathlib import Path

release, ccache_dir, relay = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
state = json.load(open(release / "state.json"))
gen = int(state.get("gen", 0))
tmp = Path(tempfile.mkdtemp(prefix="bump-out-"))
cmd = [sys.executable, str(relay), "pack", "--ccache-dir", str(ccache_dir),
       "--out-dir", str(tmp), "--gen", str(gen + 1), "--chromium-rev", "testrev",
       "--prev-state", str(release / "state.json"), "--compressor", "zstd"]
old_manifest = release / f"manifest-{gen:04d}.json"
if gen > 0 and old_manifest.exists():
    cmd += ["--old-manifest", str(old_manifest)]
proc = subprocess.run(cmd, capture_output=True, text=True)
if proc.returncode != 0:
    raise SystemExit(f"bump pack failed: {proc.stdout}\n{proc.stderr}")
for f in tmp.iterdir():
    shutil.copy2(f, release / f.name)
'''


def make_entry(ccache_dir: Path, name_hash: str, payload: bytes) -> None:
    d = ccache_dir / name_hash[0] / name_hash[1]
    d.mkdir(parents=True, exist_ok=True)
    (d / f"{name_hash}R").write_bytes(payload)


class CcacheDedupE2ETest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="ccache-e2e-")
        self.root = Path(self.tmp.name)
        self.fake_root = self.root / "releases"
        self.fake_root.mkdir()
        self.bindir = self.root / "bin"
        self.bindir.mkdir()
        gh = self.bindir / "gh"
        gh.write_text(FAKE_GH)
        gh.chmod(gh.stat().st_mode | stat.S_IEXEC)
        self.log = self.root / "gh.log"
        self.log.write_text("")
        self.bump_helper = self.root / "bump_helper.py"
        self.bump_helper.write_text(BUMP_HELPER)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    # ---- helpers ----
    def base_env(self, runner_temp: Path, ccache_dir: Path) -> dict[str, str]:
        env = dict(os.environ)
        env.update({
            "PATH": f"{self.bindir}:{env['PATH']}",
            "GH_TOKEN": "fake-token",
            "FAKE_GH_ROOT": str(self.fake_root),
            "FAKE_GH_LOG": str(self.log),
            "CCACHE_RELEASE": MAIN_RELEASE,
            "CHROMIUM_REV": REV,
            "CCACHE_DIR": str(ccache_dir),
            "RUNNER_TEMP": str(runner_temp),
        })
        for key in ("FAKE_GH_HOOK_CMD", "FAKE_GH_HOOK_COUNT", "FAKE_GH_FAIL_PATTERN",
                    "FAKE_GH_FAIL_TIMES", "FAKE_GH_FAIL_TAG", "FAKE_GH_HANG_PATTERN"):
            env.pop(key, None)
        return env

    def reset_gh_log(self) -> None:
        self.log.write_text("")
        for name in (".state_dl_count", ".hook_fired", ".fail_count"):
            p = self.fake_root / name
            if p.exists():
                p.unlink()

    def restore(self, tags: list[str], ccache_dir: Path, runner_temp: Path) -> subprocess.CompletedProcess:
        proc = subprocess.run(
            ["bash", str(RESTORE), *tags], env=self.base_env(runner_temp, ccache_dir),
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        return proc

    def publish(self, lane: str, ccache_dir: Path, runner_temp: Path,
                extras: list[Path] | None = None, env_extra: dict[str, str] | None = None) -> subprocess.CompletedProcess:
        env = self.base_env(runner_temp, ccache_dir)
        if env_extra:
            env.update(env_extra)
        proc = subprocess.run(
            ["bash", str(PUBLISH), lane, *[str(e) for e in (extras or [])]], env=env,
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        return proc

    def consolidate(self, k: int, runner_temp: Path) -> subprocess.CompletedProcess:
        env = self.base_env(runner_temp, self.root / "unused-ccache")
        env["MERGE_SHARDS"] = str(k)
        proc = subprocess.run(
            ["bash", str(CONSOLIDATE)], env=env, capture_output=True, text=True, check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        return proc

    def release_dir(self, tag: str) -> Path:
        return self.fake_root / tag

    def state(self, tag: str) -> dict:
        return json.loads((self.release_dir(tag) / "state.json").read_text())

    def manifest(self, tag: str, gen: int) -> dict:
        return json.loads((self.release_dir(tag) / f"manifest-{gen:04d}.json").read_text())

    def r_files(self, ccache_dir: Path) -> set[str]:
        return {p.name for p in ccache_dir.rglob("*R")}

    def build_legacy_lanes(self) -> None:
        """搭一个合并前的旧世界:主车道 gen=2(a,b,c)+ s1 gen=1(d)+ s2 gen=1(e)。"""
        main_cc = self.root / "legacy-main"
        main_cc.mkdir()
        rt = self.root / "legacy-rt-main"
        for name in ("a", "b"):
            make_entry(main_cc, name * 16, name.encode() * 32)
        self.publish("main", main_cc, rt)
        self.assertEqual(self.state(MAIN_RELEASE)["gen"], 1)
        make_entry(main_cc, "c" * 16, b"c" * 32)
        self.publish("main", main_cc, rt)
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 2)
        self.assertNotIn("consolidated_lanes", st)
        for lane, extra in (("s1", "d"), ("s2", "e")):
            cc = self.root / f"legacy-{lane}"
            cc.mkdir()
            rt_lane = self.root / f"legacy-rt-{lane}"
            # 分片 job 先还原主车道,再编译出本分片新条目
            self.restore(["main"], cc, rt_lane)
            make_entry(cc, extra * 16, extra.encode() * 32)
            self.publish(lane, cc, rt_lane, extras=[rt_lane / "manifests" / "main.json"])
            self.assertEqual(self.state(f"{MAIN_RELEASE}-{lane}")["gen"], 1)

    # ---- tests ----
    def test_legacy_full_restore_and_old_state_compat(self) -> None:
        self.build_legacy_lanes()
        cc = self.root / "restore-legacy"
        rt = self.root / "rt-legacy"
        proc = self.restore(["main", "s1", "s2"], cc, rt)
        self.assertIn("restore summary: full_lanes=3 incremental_lanes=0 skipped_lanes=0", proc.stdout)
        self.assertEqual(self.r_files(cc), {"a" * 16 + "R", "b" * 16 + "R", "c" * 16 + "R",
                                            "d" * 16 + "R", "e" * 16 + "R"})
        for tag in ("main", "s1", "s2"):
            self.assertTrue((rt / "manifests" / f"{tag}.json").exists(), tag)
        # 旧世界仍整条还原分片车道
        log = self.log.read_text()
        self.assertIn(f"release download {MAIN_RELEASE}-s1 --pattern delta-0001", log)

    def test_consolidate_skip_incremental_absorb_noop_rollback(self) -> None:
        self.build_legacy_lanes()
        old_main_state = self.state(MAIN_RELEASE)
        old_main_assets = {p.name for p in self.release_dir(MAIN_RELEASE).iterdir()}

        proc = self.consolidate(2, self.root / "rt-cons")
        self.assertIn("consolidate summary:", proc.stdout)
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 3)  # max(2,1,1)+1
        self.assertEqual(st["base"]["entry_count"], 5)  # 去重后只有 a,b,c,d,e
        self.assertEqual(st["deltas"], [])
        self.assertEqual(st["consolidated_lanes"], {"main": 2, "s1": 1, "s2": 1})
        self.assertEqual(self.manifest(MAIN_RELEASE, 3)["entry_count"], 5)
        # 回滚备份与旧资产都保留
        self.assertTrue((self.release_dir(MAIN_RELEASE) / "state-gen0002.backup.json").exists())
        self.assertTrue(old_main_assets <= {p.name for p in self.release_dir(MAIN_RELEASE).iterdir()})

        # ---- hot 热启:只拉主车道 base,s1/s2 完全跳过 ----
        self.reset_gh_log()
        cc = self.root / "hot-1"
        rt = self.root / "rt-hot-1"
        proc = self.restore(["main", "s1", "s2"], cc, rt)
        self.assertIn("restore summary: full_lanes=1 incremental_lanes=0 skipped_lanes=2", proc.stdout)
        self.assertIn(f"bytes={st['base']['size']}", proc.stdout)
        self.assertEqual(self.r_files(cc), {n * 16 + "R" for n in "abcde"})
        log = self.log.read_text()
        self.assertIn(f"release download {MAIN_RELEASE}-s1 --pattern state.json", log)
        self.assertNotIn(f"release download {MAIN_RELEASE}-s1 --pattern delta", log)
        self.assertNotIn(f"release download {MAIN_RELEASE}-s2 --pattern delta", log)
        self.assertNotIn(f"release download {MAIN_RELEASE}-s1 --pattern manifest", log)
        self.assertEqual(sorted(p.name for p in (rt / "manifests").iterdir()), ["main.json"])

        # ---- 主车道新增 f:吸收模式下普通增量 ----
        make_entry(cc, "f" * 16, b"f" * 32)
        proc = self.publish("main", cc, rt)
        self.assertIn("absorb mode", proc.stdout)
        self.assertNotIn("absorbed shard manifests:", proc.stdout)  # 没传分片 manifest
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 4)
        self.assertEqual(st["consolidated_lanes"], {"main": 2, "s1": 1, "s2": 1})
        self.assertEqual(self.manifest(MAIN_RELEASE, 4)["entry_count"], 6)

        # ---- 分片车道 s1 后来推进 gen=2(新增 g):restore 只增量拉 s1 delta-0002 ----
        s1_cc = self.root / "s1-cold"
        s1_rt = self.root / "rt-s1-cold"
        self.restore(["main", "s1"], s1_cc, s1_rt)
        self.assertEqual(self.r_files(s1_cc), {n * 16 + "R" for n in "abcdef"})
        make_entry(s1_cc, "g" * 16, b"g" * 32)
        self.publish("s1", s1_cc, s1_rt, extras=[s1_rt / "manifests" / "main.json"])
        self.assertEqual(self.state(f"{MAIN_RELEASE}-s1")["gen"], 2)
        self.assertEqual(self.manifest(f"{MAIN_RELEASE}-s1", 2)["entry_count"], 7)

        self.reset_gh_log()
        cc2 = self.root / "hot-2"
        rt2 = self.root / "rt-hot-2"
        proc = self.restore(["main", "s1", "s2"], cc2, rt2)
        self.assertIn("lane s1: incremental after consolidated gen=1 (remote gen=2)", proc.stdout)
        self.assertIn("restore summary: full_lanes=1 incremental_lanes=1 skipped_lanes=1", proc.stdout)
        self.assertEqual(self.r_files(cc2), {n * 16 + "R" for n in "abcdefg"})
        log = self.log.read_text()
        self.assertIn(f"release download {MAIN_RELEASE}-s1 --pattern delta-0002", log)
        self.assertNotIn(f"release download {MAIN_RELEASE}-s1 --pattern delta-0001", log)
        self.assertIn(f"release download {MAIN_RELEASE}-s1 --pattern manifest-0002", log)

        # ---- build 段主车道吸收 s1 增量:打包 g(+h),推进 consolidated_lanes[s1]=2 ----
        make_entry(cc2, "h" * 16, b"h" * 32)
        proc = self.publish("main", cc2, rt2, extras=[rt2 / "manifests" / "s1.json"])
        self.assertIn("absorbed shard manifests: s1=2", proc.stdout)
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 5)
        self.assertEqual(st["consolidated_lanes"], {"main": 2, "s1": 2, "s2": 1})
        self.assertEqual(self.manifest(MAIN_RELEASE, 5)["entry_count"], 8)  # a..h 全在主车道

        # ---- 下一次热启:s1 也被跳过,不再下载 s1 delta ----
        self.reset_gh_log()
        cc3 = self.root / "hot-3"
        rt3 = self.root / "rt-hot-3"
        proc = self.restore(["main", "s1", "s2"], cc3, rt3)
        self.assertIn("restore summary: full_lanes=1 incremental_lanes=0 skipped_lanes=2", proc.stdout)
        self.assertEqual(self.r_files(cc3), {n * 16 + "R" for n in "abcdefgh"})
        log = self.log.read_text()
        self.assertNotIn(f"release download {MAIN_RELEASE}-s1 --pattern delta", log)
        self.assertNotIn(f"release download {MAIN_RELEASE}-s1 --pattern manifest", log)

        # ---- added=0 noop:不写 manifest、不改 state、不上传 ----
        before = {p.name for p in self.release_dir(MAIN_RELEASE).iterdir()}
        proc = self.publish("main", cc3, rt3, extras=[rt3 / "manifests" / "s1.json"])
        self.assertIn("added=0", proc.stdout)
        self.assertEqual(self.state(MAIN_RELEASE)["gen"], 5)
        self.assertFalse((self.release_dir(MAIN_RELEASE) / "manifest-0006.json").exists())
        self.assertEqual({p.name for p in self.release_dir(MAIN_RELEASE).iterdir()}, before)

        # ---- 分片 Release 被删(已被主车道覆盖)也能正常还原 ----
        import shutil
        shutil.rmtree(self.release_dir(f"{MAIN_RELEASE}-s2"))
        cc4 = self.root / "hot-4"
        proc = self.restore(["main", "s1", "s2"], cc4, self.root / "rt-hot-4")
        self.assertIn("restore summary: full_lanes=1 incremental_lanes=0 skipped_lanes=2", proc.stdout)
        self.assertEqual(self.r_files(cc4), {n * 16 + "R" for n in "abcdefgh"})

        # ---- 回滚:把备份的旧 state.json 传回去,旧逻辑整条还原仍可用 ----
        backup = self.release_dir(MAIN_RELEASE) / "state-gen0002.backup.json"
        import shutil as sh
        sh.copy2(backup, self.release_dir(MAIN_RELEASE) / "state.json")
        self.assertEqual(self.state(MAIN_RELEASE), old_main_state)
        cc5 = self.root / "rollback"
        proc = self.restore(["main", "s1", "s2"], cc5, self.root / "rt-rollback")
        # 旧 state 没有 consolidated_lanes:main、s1 整条还原;s2 Release 已删(旧逻辑下确实拿不到)
        self.assertIn("restore summary: full_lanes=2 incremental_lanes=0 skipped_lanes=0", proc.stdout)
        self.assertIn(f"lane s2: release {MAIN_RELEASE}-s2 不存在", proc.stdout)
        self.assertEqual(self.r_files(cc5), {n * 16 + "R" for n in "abcdg"})

    def restore_env(self, tags: list[str], ccache_dir: Path, runner_temp: Path,
                    env_extra: dict[str, str], timeout: int = 120) -> subprocess.CompletedProcess:
        env = self.base_env(runner_temp, ccache_dir)
        env.update(env_extra)
        return subprocess.run(
            ["bash", str(RESTORE), *tags], env=env,
            capture_output=True, text=True, check=False, timeout=timeout,
        )

    def _assert_degrade_contract(self, proc: subprocess.CompletedProcess) -> None:
        """restore 是纯优化:无论多惨都 rc=0、打印 summary+WARNING、带耗时。"""
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("restore summary:", proc.stdout)
        self.assertRegex(proc.stdout, r"elapsed_s=\d+ budget_s=\d+ status=(ok|degraded)")
        self.assertIn("status=degraded", proc.stdout)
        self.assertIn("WARNING:", proc.stdout + proc.stderr)

    def test_restore_asset_retry_then_success(self) -> None:
        """单个资产下载失败 2 次后第 3 次成功:重试生效,状态仍为 ok。"""
        main_cc = self.root / "retry-main"
        main_cc.mkdir()
        rt = self.root / "rt-retry"
        make_entry(main_cc, "a" * 16, b"a" * 32)
        self.publish("main", main_cc, rt)
        self.reset_gh_log()
        cc = self.root / "retry-restored"
        proc = self.restore_env(
            ["main"], cc, self.root / "rt-retry-restore",
            {"FAKE_GH_FAIL_PATTERN": "delta-0001", "FAKE_GH_FAIL_TIMES": "2",
             "RESTORE_MAX_ATTEMPTS": "3"},
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("attempt 1/3 failed", proc.stderr)
        self.assertIn("attempt 2/3 failed", proc.stderr)
        self.assertIn("degraded_lanes=0", proc.stdout)
        self.assertIn("status=ok", proc.stdout)
        self.assertEqual(self.r_files(cc), {"a" * 16 + "R"})
        self.assertTrue((self.root / "rt-retry-restore" / "manifests" / "main.json").exists())

    def test_restore_single_lane_failure_degrades_but_keeps_others(self) -> None:
        """主车道+s1 正常、s2 的 delta 资产重试耗尽:只丢 s2,主车道与 s1 照常还原。"""
        self.build_legacy_lanes()
        self.reset_gh_log()
        cc = self.root / "partial"
        proc = self.restore_env(
            ["main", "s1", "s2"], cc, self.root / "rt-partial",
            {"FAKE_GH_FAIL_TAG": "-s2", "FAKE_GH_FAIL_PATTERN": "delta-0001",
             "FAKE_GH_FAIL_TIMES": "99", "RESTORE_MAX_ATTEMPTS": "2"},
        )
        self._assert_degrade_contract(proc)
        self.assertIn("degraded_lanes=1", proc.stdout)
        self.assertIn("missing lane s2:", proc.stdout)
        self.assertEqual(self.r_files(cc), {"a" * 16 + "R", "b" * 16 + "R",
                                            "c" * 16 + "R", "d" * 16 + "R"})

    def test_restore_hung_download_times_out_and_degrades_fast(self) -> None:
        """gh 下载卡死(state.json):单次超时生效,整脚本在预算内退出并降级,绝不挂 22 分钟。"""
        self.build_legacy_lanes()
        self.reset_gh_log()
        cc = self.root / "timeout"
        proc = self.restore_env(
            ["main", "s1"], cc, self.root / "rt-timeout",
            {"FAKE_GH_HANG_PATTERN": "state.json", "RESTORE_STATE_TIMEOUT_SEC": "1",
             "RESTORE_MAX_ATTEMPTS": "2", "RESTORE_BUDGET_SEC": "4"},
            timeout=40,
        )
        self._assert_degrade_contract(proc)
        self.assertIn("degraded_lanes=", proc.stdout)
        self.assertEqual(self.r_files(cc), set())
        elapsed = int(proc.stdout.split("elapsed_s=")[1].split()[0])
        self.assertLess(elapsed, 25)

    def test_restore_budget_exhausted_skips_remaining_lanes(self) -> None:
        """总预算用尽:不再尝试任何 gh 调用,剩余车道全部降级跳过。"""
        self.build_legacy_lanes()
        self.reset_gh_log()
        cc = self.root / "budget"
        proc = self.restore_env(
            ["main", "s1", "s2"], cc, self.root / "rt-budget",
            {"RESTORE_BUDGET_SEC": "0"},
        )
        self._assert_degrade_contract(proc)
        self.assertIn("degraded_lanes=3", proc.stdout)
        self.assertEqual(self.r_files(cc), set())

    def test_shards_minus16_path(self) -> None:
        """shards=-16 的 build 段:restore main s1..s16,合并后 16 条分片全部跳过。"""
        main_cc = self.root / "m16"
        main_cc.mkdir()
        rt = self.root / "rt-m16"
        make_entry(main_cc, "a" * 16, b"a" * 32)
        self.publish("main", main_cc, rt)
        for i in range(1, 17):
            lane = f"s{i}"
            cc = self.root / f"lane-{lane}"
            cc.mkdir()
            rt_lane = self.root / f"rt-{lane}"
            self.restore(["main"], cc, rt_lane)
            make_entry(cc, f"{i:016x}", f"u{i}".encode() * 8)
            self.publish(lane, cc, rt_lane, extras=[rt_lane / "manifests" / "main.json"])
        self.assertEqual(self.state(f"{MAIN_RELEASE}-s16")["gen"], 1)

        self.consolidate(16, self.root / "rt-cons16")
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 2)
        self.assertEqual(st["base"]["entry_count"], 17)
        self.assertEqual(len(st["consolidated_lanes"]), 17)
        self.assertEqual(st["consolidated_lanes"]["s16"], 1)

        self.reset_gh_log()
        lanes = ["main"] + [f"s{i}" for i in range(1, 17)]
        cc = self.root / "hot16"
        proc = self.restore(lanes, cc, self.root / "rt-hot16")
        self.assertIn("restore summary: full_lanes=1 incremental_lanes=0 skipped_lanes=16", proc.stdout)
        self.assertEqual(len(self.r_files(cc)), 17)
        self.assertIn(f"bytes={st['base']['size']}", proc.stdout)
        log = self.log.read_text()
        self.assertNotIn("--pattern delta-", log)
        self.assertIn(f"release download {MAIN_RELEASE} --pattern manifest-0002.json", log)  # 主车道 manifest 照常拉
        for i in range(1, 17):
            self.assertNotIn(f"{MAIN_RELEASE}-s{i} --pattern manifest-", log)

    def test_concurrent_gen_bump_retries_with_new_baseline(self) -> None:
        main_cc = self.root / "conc"
        main_cc.mkdir()
        rt = self.root / "rt-conc"
        make_entry(main_cc, "a" * 16, b"a" * 32)
        self.publish("main", main_cc, rt)
        make_entry(main_cc, "b" * 16, b"b" * 32)

        # 另一个 run 抢先推进 gen=2(新增 x):hook 在打包后复核 state 时触发
        bump_cc = self.root / "bump"
        bump_cc.mkdir()
        make_entry(bump_cc, "9" * 16, b"x" * 32)
        self.reset_gh_log()
        hook = f"{sys.executable} {self.bump_helper} {self.release_dir(MAIN_RELEASE)} {bump_cc} {RELAY}"
        proc = self.publish("main", main_cc, rt,
                            env_extra={"FAKE_GH_HOOK_CMD": hook, "FAKE_GH_HOOK_COUNT": "2"})
        self.assertIn("打包期间远端 state 由 gen=1 变为 2", proc.stdout)
        self.assertIn("attempt 1/3", proc.stdout)
        self.assertIn("attempt 2/3", proc.stdout)
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 3)
        entries = self.manifest(MAIN_RELEASE, 3)["entries"]
        self.assertEqual(len(entries), 3)  # a,b,x
        delta3_parts = [p["name"] for d in st["deltas"] if d["gen"] == 3 for p in d["parts"]]
        self.assertTrue(delta3_parts)
        self.assertEqual(st["deltas"][-1]["gen"], 3)

    def test_consolidate_aborts_if_remote_gen_moves(self) -> None:
        self.build_legacy_lanes()
        before = {p.name for p in self.release_dir(MAIN_RELEASE).iterdir()}
        bump_cc = self.root / "bump-cons"
        bump_cc.mkdir()
        make_entry(bump_cc, "9" * 16, b"z" * 32)
        self.reset_gh_log()
        hook = f"{sys.executable} {self.bump_helper} {self.release_dir(MAIN_RELEASE)} {bump_cc} {RELAY}"
        env = self.base_env(self.root / "rt-abort", self.root / "unused-ccache")
        env.update({"MERGE_SHARDS": "2", "FAKE_GH_HOOK_CMD": hook, "FAKE_GH_HOOK_COUNT": "4"})
        proc = subprocess.run(["bash", str(CONSOLIDATE)], env=env, capture_output=True, text=True, check=False)
        self.assertNotEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("放弃上传以免覆盖", proc.stderr)
        st = self.state(MAIN_RELEASE)
        self.assertEqual(st["gen"], 3)  # 被 hook 推进后的 gen,consolidate 没有覆盖它
        after = {p.name for p in self.release_dir(MAIN_RELEASE).iterdir()}
        self.assertFalse(any(n.startswith("base.tar") for n in after))
        self.assertTrue(before <= after)
        # manifest-0003 是 hook 的 bump 产物(4 条 a,b,c,z),不是 consolidate 的 5 条合并结果
        self.assertEqual(self.manifest(MAIN_RELEASE, 3)["entry_count"], 4)


if __name__ == "__main__":
    unittest.main(verbosity=2)

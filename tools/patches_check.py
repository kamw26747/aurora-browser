#!/usr/bin/env python3
"""校验 kernel/patches/*.patch 能否按顺序应用到指定基线 revision。

只向 gitiles 逐个拉取"补丁触及的文件"(通常几个到几十个),不克隆 Chromium,
几十秒内给出"打得上/打不上"的结论 —— 避免等 25 分钟拉完源码 + 4 小时编译才失败。

用法:
    python3 tools/patches_check.py            # 用 kernel/CHROMIUM_VERSION 里的锁定 revision
    python3 tools/patches_check.py --rev 162.0.8228.0
    python3 tools/patches_check.py --keep     # 保留临时仓库,便于看冲突现场

退出码: 0 全部可应用;1 有补丁打不上;2 参数/网络问题。
"""

from __future__ import annotations

import argparse
import base64
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GITILES = "https://chromium.googlesource.com/chromium/src/+/{rev}/{path}?format=TEXT"


def read_pinned_rev() -> str:
    """从 kernel/CHROMIUM_VERSION 取第一个非注释 token 作为 revision。"""
    p = ROOT / "kernel" / "CHROMIUM_VERSION"
    for raw in p.read_text().splitlines():
        line = raw.split("#", 1)[0].strip()
        if line:
            return line.split()[0]
    raise SystemExit(f"无法从 {p} 解析 revision")


def parse_patch(text: str) -> list[tuple[str, str]]:
    """返回 [(路径, 状态)];状态为 new / deleted / modify。"""
    out: list[tuple[str, str]] = []
    cur = None
    idx = -1
    for line in text.splitlines():
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(.+?) b/(.+?)\s*$", line)
            if not m:
                raise SystemExit(f"无法解析 diff 头: {line[:120]}")
            cur = m.group(2)
            out.append((cur, "modify"))
            idx = len(out) - 1
        elif line.startswith("new file mode") and idx >= 0:
            out[idx] = (cur, "new")
        elif line.startswith("deleted file mode") and idx >= 0:
            out[idx] = (cur, "deleted")
    return out


def fetch(rev: str, path: str, attempts: int = 3) -> bytes:
    url = GITILES.format(rev=rev, path=path)
    last: Exception | None = None
    for i in range(attempts):
        try:
            with urllib.request.urlopen(url, timeout=60) as resp:
                return base64.b64decode(resp.read())
        except (urllib.error.URLError, TimeoutError, OSError) as exc:  # 网络抖动
            last = exc
            time.sleep(2 * (i + 1))
    raise SystemExit(f"fetch 失败 {path} @ {rev}: {last}")


def run(cmd: list[str], cwd: Path) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--rev", default="")
    ap.add_argument("--patch-dir", default=str(ROOT / "kernel" / "patches"))
    ap.add_argument("--keep", action="store_true")
    args = ap.parse_args()

    rev = args.rev or read_pinned_rev()
    patches = sorted(Path(args.patch_dir).glob("*.patch"))
    if not patches:
        print("没有补丁文件,跳过")
        return 0

    # 1. 汇总所有需要从基线取的文件(排除补丁队列里自己新增的:
    #    0001 新建 components/ungoogled/*,0004 又会改它,这类文件基线里不存在)
    parsed = [(p, parse_patch(p.read_text(errors="replace"))) for p in patches]
    created = {path for _, entries in parsed for path, state in entries if state == "new"}
    needed: dict[str, str] = {}
    total = 0
    for _, entries in parsed:
        for path, state in entries:
            total += 1
            if state == "new" or path in created:
                continue
            needed[path] = state
    print(f"revision={rev} patches={len(patches)} 文件条目={total} 需取基线文件={len(needed)}")

    work = Path(tempfile.mkdtemp(prefix="aurora-patches-"))
    # 2. 拉基线文件
    for i, (path, state) in enumerate(sorted(needed.items()), 1):
        if state == "deleted":
            continue
        dst = work / path
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_bytes(fetch(rev, path))
        if i % 10 == 0 or i == len(needed):
            print(f"  已取 {i}/{len(needed)}")

    # 3. 建仓库并顺序 git am
    for cmd in (
        ["git", "init", "-q", "-b", "main"],
        ["git", "config", "user.email", "patches-check@aurora.invalid"],
        ["git", "config", "user.name", "patches-check"],
    ):
        r = run(cmd, work)
        if r.returncode != 0:
            print(r.stderr)
            return 2
    # 空提交作基线,避免"没有文件"时 git am 报错
    run(["git", "commit", "-q", "--allow-empty", "-m", "baseline"], work)
    if needed:
        r = run(["git", "add", "-A"], work)
        if r.returncode != 0:
            print(r.stderr)
            return 2
        r = run(["git", "commit", "-q", "-m", "baseline files"], work)
        if r.returncode != 0:
            print(r.stderr)
            return 2

    failed = []
    for p in patches:
        r = run(["git", "am", "--3way", str(p)], work)
        if r.returncode == 0:
            print(f"OK   {p.name}")
            continue
        print(f"FAIL {p.name}")
        tail = "\n".join((r.stdout + r.stderr).splitlines()[-15:])
        print("  " + tail.replace("\n", "\n  "))
        failed.append(p.name)
        run(["git", "am", "--abort"], work)

    if args.keep:
        print(f"保留工作树: {work}")
    else:
        import shutil

        shutil.rmtree(work, ignore_errors=True)

    if failed:
        print(f"\n{len(failed)} 条补丁无法应用(基于 {rev}): {', '.join(failed)}")
        print("处置:在本地 src 里 git am --3way 解冲突 → git format-patch 重新导出;"
              "或把 baseline 调到补丁对应的 revision。")
        return 1
    print(f"\n全部 {len(patches)} 条补丁可在 {rev} 上按序应用")
    return 0


if __name__ == "__main__":
    sys.exit(main())

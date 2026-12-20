#!/usr/bin/env python3
"""把 GN 生成的 build.ninja 里的目标工具链编译单元按路径哈希分片。

用于 kernel-relay 的并行分片模式(inputs.shards > 1):
  * 每个 shard job 只编译自己那一份 .o(各写各的 ccache 车道);
  * 最后的 build/finalize 段合并所有车道后跑完整目标(命中缓存)+ 链接打包。

设计取舍:
  - 只解析 build.ninja 文本,不调用 siso/ninja 可执行文件 —— 这样本地有假
    build.ninja 就能单测,不用拉 40GB 的 Chromium;
  - 只切"目标工具链"的对象(输出以 obj/ 开头)。主机工具链(clang_x64/...)
    是生成头文件用的构建期工具,让 ninja 在各自分片里按依赖按需拉取即可;
    实测这些对象只占总量 ~5% 且集中在编译初期,重复代价可控;
  - 哈希用 sha1(路径) % count,与文件顺序无关,任何机器上分片结果一致。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path
from typing import Iterator

# GN 给 C/C++/ObjC 编译边用的 ninja 规则名(GN 侧固定小写)
COMPILE_RULES = {"cxx", "cc", "objcxx", "objc"}
# 目标工具链的输出前缀(相对 out 目录);主机工具链是 clang_x64/ 等
TARGET_PREFIX = "obj/"


def iter_ninja_files(out_dir: Path) -> Iterator[Path]:
    """按 subninja/include 递归展开,返回所有参与构建的 .ninja 文件(去重保序)。"""
    seen: set[Path] = set()
    stack = [out_dir / "build.ninja"]
    while stack:
        path = stack.pop()
        try:
            real = path.resolve()
        except OSError:
            continue
        if real in seen or not path.is_file():
            continue
        seen.add(real)
        yield path
        try:
            text = path.read_text(errors="replace")
        except OSError:
            continue
        children = []
        for line in text.splitlines():
            stripped = line.strip()
            for kw in ("subninja ", "include "):
                if stripped.startswith(kw):
                    child = (path.parent / stripped[len(kw):].strip()).resolve()
                    children.append(child)
        # module 文件很小,直接递归进栈;大 build.ninja 的子文件顺序不影响结果
        stack.extend(reversed(children))


def collect_compile_targets(out_dir: Path, include_host: bool = False) -> tuple[list[str], dict[str, int], int]:
    """扫描 ninja 文件,返回 (目标列表, 规则直方图, 被排除的主机工具链对象数)。"""
    targets: set[str] = set()
    rules: dict[str, int] = {}
    excluded_host: set[str] = set()
    for nf in iter_ninja_files(out_dir):
        with nf.open(errors="replace") as fh:
            for line in fh:
                if not line.startswith("build "):
                    continue
                head, sep, tail = line[6:].partition(":")
                if not sep:
                    continue
                outputs = [tok for tok in head.split() if not tok.startswith("|")]
                tail_toks = tail.split()
                if not tail_toks:
                    continue
                rule = tail_toks[0]
                for out in outputs:
                    if not out.endswith(".o"):
                        continue
                    if rule not in COMPILE_RULES:
                        rules[f"?{rule}"] = rules.get(f"?{rule}", 0) + 1
                        continue
                    if not include_host and not out.startswith(TARGET_PREFIX):
                        excluded_host.add(out)
                        continue
                    targets.add(out)
                    rules[rule] = rules.get(rule, 0) + 1
    return sorted(targets), dict(sorted(rules.items())), len(excluded_host)


def shard_of(target: str, count: int) -> int:
    """返回 1..count 的分片号(sha1 前 8 字节取模)。"""
    digest = hashlib.sha1(target.encode("utf-8")).digest()
    return int.from_bytes(digest[:8], "big") % count + 1


def partition(targets: list[str], index: int, count: int) -> list[str]:
    return [t for t in targets if shard_of(t, count) == index]


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="按路径哈希切分 GN 生成的编译目标")
    p.add_argument("--ninja-dir", required=True, help="gn 输出目录(含 build.ninja)")
    p.add_argument("--index", type=int, required=True, help="当前分片号 1..count")
    p.add_argument("--count", type=int, required=True, help="分片总数")
    p.add_argument("--out", required=True, help="输出目标清单(每行一个 ninja 目标)")
    p.add_argument("--include-host", action="store_true", help="连主机工具链对象一起切(默认只切 obj/)")
    p.add_argument("--min-targets", type=int, default=1000, help="低于该总数视为解析失败(防呆)")
    args = p.parse_args(argv)

    if not (1 <= args.count <= 64):
        print(json.dumps({"ok": False, "error": f"count 必须在 1..64(得到 {args.count})"}))
        return 1
    if not (1 <= args.index <= args.count):
        print(json.dumps({"ok": False, "error": f"index 必须在 1..{args.count}(得到 {args.index})"}))
        return 1

    out_dir = Path(args.ninja_dir)
    if not (out_dir / "build.ninja").is_file():
        print(json.dumps({"ok": False, "error": f"{out_dir}/build.ninja 不存在(gn gen 没跑?)"}))
        return 1

    all_targets, rules, excluded_host = collect_compile_targets(out_dir, args.include_host)
    total = len(all_targets)
    if total < args.min_targets:
        print(json.dumps({"ok": False, "error": f"只解析到 {total} 个编译目标(< {args.min_targets}),疑似 build.ninja 结构变化", "rules": rules}, ensure_ascii=False))
        return 1

    slice_targets = partition(all_targets, args.index, args.count)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(slice_targets) + ("\n" if slice_targets else ""), encoding="utf-8")

    summary = {
        "ok": True,
        "index": args.index,
        "count": args.count,
        "targets_total": total,
        "targets_in_slice": len(slice_targets),
        "host_excluded": excluded_host,
        "rules": rules,
        "out": os.fspath(out_path),
    }
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())

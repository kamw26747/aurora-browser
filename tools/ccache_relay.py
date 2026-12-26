#!/usr/bin/env python3
"""ccache Relay:用 GitHub Release 资产做持久层,实现"分段接力"的缓存协议。

背景(见 docs/03-内核构建流水线.md):
  - GitHub Actions Cache 只有 10GB/仓库且 7 天逐出,放不下 Chromium 的 ccache(8~12GB);
  - Actions Artifact 免费额度 500MB,更放不下;
  - Release 资产:单文件 <= 2GiB、公开仓库无带宽费、可长期保存 —— 因此把 ccache
    按"增量(delta)"打包、分片、上传为 Release 资产,下一个 stage 全量还原后继续编译。

子命令:
  index        扫描 ccache 目录,生成索引(路径 -> 大小)
  pack         对比旧索引,只打包新增缓存条目 -> delta-<gen>.tar.<ext>.part.NNN
  plan         根据 state.json 输出还原时需要下载的资产名(按 base -> delta 升序)
  verify       校验某个 gen 的分片大小与 sha256
  extract      按 state.json 顺序解压 base 与所有 delta 到目标 ccache 目录
  compact      把 base + 所有 delta 合并为新的 base,清空 delta
  consolidate  把多条车道合并后的目录打包成主车道的新 base,并记录 consolidated_lanes

本模块不做任何网络请求,便于本地与 CI 复用、单元测试。
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
from pathlib import Path
from typing import Any

STATE_VERSION = 1
DEFAULT_CHUNK_BYTES = 1_800 * 1024 * 1024  # 1.8GiB < GitHub Release 单文件 2GiB 上限
# ccache 4.x 布局:<dir>/<x>/<y>/<hash>R(结果)、<hash>M(direct mode 清单)
CACHE_SUFFIXES = ("R", "M")
MIN_HASH_NAME_LEN = 10  # 实际 ccache 4.x 为 40 位十六进制哈希 + 后缀;此处只用于排除 stats 等杂项


# --------------------------------------------------------------------------- #
# 基础工具
# --------------------------------------------------------------------------- #
def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def log(msg: str) -> None:
    print(f"[relay] {msg}", file=sys.stderr)


def ccache_entries(ccache_dir: Path) -> dict[str, int]:
    """返回当前 ccache 目录中所有缓存条目:{相对路径: 字节数}。"""
    entries: dict[str, int] = {}
    if not ccache_dir.exists():
        return entries
    for root, dirs, files in os.walk(ccache_dir):
        dirs[:] = [d for d in dirs if d not in ("tmp", "ccache.conf.d")]
        for name in files:
            if len(name) < MIN_HASH_NAME_LEN or not name.endswith(CACHE_SUFFIXES):
                continue
            path = Path(root) / name
            if path.is_symlink() or not path.is_file():
                continue
            rel = path.relative_to(ccache_dir).as_posix()
            entries[rel] = path.stat().st_size
    return dict(sorted(entries.items()))


def _compress(src: Path, dst: Path, compressor: str) -> None:
    if compressor == "none":
        shutil.copyfile(src, dst)
    elif compressor == "gzip":
        with src.open("rb") as fin, gzip.open(dst, "wb", compresslevel=6) as fout:
            shutil.copyfileobj(fin, fout, 1024 * 1024)
    elif compressor == "zstd":
        exe = shutil.which("zstd")
        if exe is None:
            raise RuntimeError("zstd 未安装(apt-get install -y zstd),或改用 --compressor gzip")
        subprocess.run([exe, "-T0", "-6", "-q", "-f", str(src), "-o", str(dst)], check=True)
    else:
        raise ValueError(f"未知压缩器: {compressor}")


def _decompress(src: Path, dst: Path, compressor: str) -> None:
    if compressor == "none":
        if src != dst:
            shutil.copyfile(src, dst)
    elif compressor == "gzip":
        with gzip.open(src, "rb") as fin, dst.open("wb") as fout:
            shutil.copyfileobj(fin, fout, 1024 * 1024)
    elif compressor == "zstd":
        exe = shutil.which("zstd")
        if exe is None:
            raise RuntimeError("zstd 未安装")
        with dst.open("wb") as fout:
            subprocess.run([exe, "-d", "-q", "-c", str(src)], check=True, stdout=fout)
    else:
        raise ValueError(f"未知压缩器: {compressor}")


def archive_ext(compressor: str) -> str:
    return {"none": "", "gzip": ".gz", "zstd": ".zst"}[compressor]


def suffix_compressor(name: str) -> str:
    if name.endswith(".zst"):
        return "zstd"
    if name.endswith(".gz"):
        return "gzip"
    return "none"


def split_file(src: Path, out_dir: Path, base_name: str, chunk_bytes: int) -> list[dict[str, Any]]:
    """把 src 切成 <= chunk_bytes 的分片,返回 [{name,size,sha256}]。"""
    parts: list[dict[str, Any]] = []
    total = src.stat().st_size
    if total == 0:
        raise ValueError("拒绝打包空归档")
    with src.open("rb") as f:
        index = 0
        while True:
            chunk = f.read(chunk_bytes)
            if not chunk:
                break
            part_path = out_dir / f"{base_name}.part.{index:03d}"
            part_path.write_bytes(chunk)
            parts.append({"name": part_path.name, "size": len(chunk), "sha256": sha256_file(part_path)})
            index += 1
    if not parts:
        raise ValueError("拒绝打包空归档")
    return parts


def _safe_extract_tar(tar_path: Path, dest: Path) -> int:
    """安全解压:拒绝绝对路径与 .. 穿越,只接受普通文件与目录;返回文件数。"""
    count = 0
    dest_resolved = dest.resolve()
    with tarfile.open(tar_path, "r:") as tf:
        for member in tf.getmembers():
            if not (member.isfile() or member.isdir()):
                continue
            target = (dest / member.name).resolve()
            if target != dest_resolved and dest_resolved not in target.parents:
                raise RuntimeError(f"归档条目越界: {member.name}")
            if member.isdir():
                target.mkdir(parents=True, exist_ok=True)
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            src = tf.extractfile(member)
            if src is None:
                continue
            with src, target.open("wb") as fout:
                shutil.copyfileobj(src, fout, 1024 * 1024)
            count += 1
    return count


def write_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def read_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def empty_state(chromium_rev: str) -> dict[str, Any]:
    return {
        "version": STATE_VERSION,
        "chromium_rev": chromium_rev,
        "gen": 0,
        "updated_at": None,
        "base": None,
        "deltas": [],
    }


# --------------------------------------------------------------------------- #
# 子命令实现
# --------------------------------------------------------------------------- #
def cmd_index(args: argparse.Namespace) -> dict[str, Any]:
    ccache_dir = Path(args.ccache_dir)
    entries = ccache_entries(ccache_dir)
    total_size = sum(entries.values())
    idx = {"version": STATE_VERSION, "entry_count": len(entries), "total_size": total_size, "entries": entries}
    if args.out:
        write_json(Path(args.out), idx)
    return {"entry_count": len(entries), "total_size": total_size}


def _build_tar(ccache_dir: Path, rel_paths: list[str], tar_path: Path) -> None:
    """生成确定性的 tar:mtime=0、uid/gid=0、路径排序,便于复现与去重。"""
    with tarfile.open(tar_path, "w", format=tarfile.PAX_FORMAT) as tf:
        for rel in sorted(rel_paths):
            src = ccache_dir / rel
            info = tf.gettarinfo(str(src), arcname=rel)
            info.mtime = 0
            info.uid = 0
            info.gid = 0
            info.uname = ""
            info.gname = ""
            info.mode = 0o644
            with src.open("rb") as f:
                tf.addfile(info, f)


def cmd_pack(args: argparse.Namespace) -> dict[str, Any]:
    ccache_dir = Path(args.ccache_dir)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    compressor = args.compressor

    old_manifest: dict[str, Any] = {"entries": {}}
    if args.old_manifest:
        old_path = Path(args.old_manifest)
        if old_path.exists():
            old_manifest = read_json(old_path)
    old_entries: dict[str, int] = old_manifest.get("entries", {})

    state: dict[str, Any] = empty_state(args.chromium_rev or "")
    if args.prev_state:
        prev_path = Path(args.prev_state)
        if prev_path.exists():
            state = read_json(prev_path)

    current = ccache_entries(ccache_dir)
    new_paths = [p for p in current if p not in old_entries]
    cumulative = dict(old_entries)
    cumulative.update({p: current[p] for p in new_paths})

    gen = int(args.gen)
    result: dict[str, Any] = {
        "gen": gen,
        "added": len(new_paths),
        "added_bytes": sum(current[p] for p in new_paths),
        "total_entries": len(cumulative),
        "archive": None,
    }

    if new_paths:
        with tempfile.TemporaryDirectory(prefix="relay-pack-") as tmp:
            tar_path = Path(tmp) / "delta.tar"
            _build_tar(ccache_dir, new_paths, tar_path)
            archive_name = f"delta-{gen:04d}.tar{archive_ext(compressor)}"
            archive_path = Path(tmp) / archive_name
            _compress(tar_path, archive_path, compressor)
            parts = split_file(archive_path, out_dir, archive_name, args.chunk_bytes)

        delta = {
            "gen": gen,
            "archive": archive_name,
            "size": sum(p["size"] for p in parts),
            "entry_count": len(new_paths),
            "parts": parts,
        }
        state["deltas"] = [d for d in state.get("deltas", []) if int(d["gen"]) != gen] + [delta]
        state["deltas"].sort(key=lambda d: int(d["gen"]))
        state["gen"] = max(int(state.get("gen", 0)), gen)
        state["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        if args.chromium_rev:
            state["chromium_rev"] = args.chromium_rev
        result["archive"] = delta
        result["parts"] = len(parts)

    if new_paths:
        manifest_name = f"manifest-{gen:04d}.json"
        manifest = {
            "version": STATE_VERSION,
            "gen": gen,
            "entry_count": len(cumulative),
            "entries": cumulative,
        }
        write_json(out_dir / manifest_name, manifest)
        write_json(out_dir / "state.json", state)
        result["manifest"] = manifest_name
    else:
        # 没有新增条目:不推进 state、不写新的 manifest-<gen>.json。
        # 旧实现每次都写 manifest,导致 state 不引用它的孤儿 manifest 越积越多
        # (例如远端主车道 state 停在 gen=3,却残留 manifest-0004.json)。
        result["manifest"] = None
    result["manifest_entries"] = len(cumulative)
    return result


def _select_archives(state: dict[str, Any], min_gen: int | None) -> list[dict[str, Any]]:
    """按 gen 升序返回需要还原的归档;min_gen 给定时只保留 gen > min_gen 的归档。"""
    archives: list[dict[str, Any]] = []
    base = state.get("base")
    if base and (min_gen is None or int(base.get("gen", 0)) > min_gen):
        archives.append(base)
    for delta in sorted(state.get("deltas", []), key=lambda d: int(d["gen"])):
        if min_gen is not None and int(delta["gen"]) <= min_gen:
            continue
        archives.append(delta)
    return archives


def cmd_plan(args: argparse.Namespace) -> dict[str, Any]:
    state = read_json(Path(args.state))
    min_gen = getattr(args, "min_gen", None)
    assets: list[str] = []
    total_bytes = 0
    for archive in _select_archives(state, min_gen):
        for part in archive["parts"]:
            assets.append(part["name"])
            total_bytes += int(part.get("size", 0))
    return {
        "gen": state.get("gen"),
        "assets": assets,
        "count": len(assets),
        "bytes": total_bytes,
        "min_gen": min_gen,
    }


def cmd_merge_manifests(args: argparse.Namespace) -> dict[str, Any]:
    """合并多份 manifest 的 entries(分片车道用:pack 前求"已覆盖条目"的并集)。"""
    entries: dict[str, int] = {}
    used: list[str] = []
    for raw in args.inputs:
        path = Path(raw)
        if not path.exists():
            continue
        data = read_json(path)
        entries.update(data.get("entries", {}))
        used.append(raw)
    out = {
        "version": STATE_VERSION,
        "gen": args.gen,
        "entry_count": len(entries),
        "entries": dict(sorted(entries.items())),
    }
    write_json(Path(args.out), out)
    return {"ok": True, "entry_count": len(entries), "used": used, "out": args.out}


def cmd_verify(args: argparse.Namespace) -> dict[str, Any]:
    state = read_json(Path(args.state))
    src_dir = Path(args.dir)
    archives: list[dict[str, Any]] = []
    if state.get("base"):
        archives.append(state["base"])
    archives.extend(state.get("deltas", []))
    if args.gen is not None:
        archives = [a for a in archives if int(a.get("gen", state.get("gen", 0))) == args.gen]

    bad: list[str] = []
    checked = 0
    for archive in archives:
        for part in archive["parts"]:
            path = src_dir / part["name"]
            if not path.exists():
                bad.append(f"缺失: {part['name']}")
                continue
            if path.stat().st_size != part["size"]:
                bad.append(f"大小不符: {part['name']}")
                continue
            if sha256_file(path) != part["sha256"]:
                bad.append(f"sha256 不符: {part['name']}")
                continue
            checked += 1
    return {"ok": not bad, "checked_parts": checked, "errors": bad}


def _concat_parts(parts: list[dict[str, Any]], src_dir: Path, dst: Path) -> None:
    with dst.open("wb") as fout:
        for part in parts:
            with (src_dir / part["name"]).open("rb") as fin:
                shutil.copyfileobj(fin, fout, 1024 * 1024)


def cmd_extract(args: argparse.Namespace) -> dict[str, Any]:
    state = read_json(Path(args.state))
    src_dir = Path(args.src_dir)
    dest = Path(args.dest)
    dest.mkdir(parents=True, exist_ok=True)

    archives = _select_archives(state, getattr(args, "min_gen", None))

    extracted_files = 0
    archives_done = 0
    with tempfile.TemporaryDirectory(prefix="relay-extract-") as tmp:
        tmp_path = Path(tmp)
        for archive in archives:
            parts = archive["parts"]
            if args.verify:
                for part in parts:
                    path = src_dir / part["name"]
                    if not path.exists() or sha256_file(path) != part["sha256"]:
                        raise RuntimeError(f"分片校验失败: {part['name']}")
            joined = tmp_path / "joined.bin"
            _concat_parts(parts, src_dir, joined)
            compressor = suffix_compressor(archive["archive"])
            tar_path = tmp_path / "archive.tar"
            _decompress(joined, tar_path, compressor)
            extracted_files += _safe_extract_tar(tar_path, dest)
            joined.unlink(missing_ok=True)
            tar_path.unlink(missing_ok=True)
            archives_done += 1
    return {"ok": True, "archives": archives_done, "files": extracted_files, "gen": state.get("gen")}


def cmd_compact(args: argparse.Namespace) -> dict[str, Any]:
    """把 base + 所有 delta 合并为新的 base。CI 中由 gc workflow 定期执行。"""
    state_path = Path(args.state)
    state = read_json(state_path)
    src_dir = Path(args.dir)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    compressor = args.compressor

    with tempfile.TemporaryDirectory(prefix="relay-compact-") as tmp:
        merged = Path(tmp) / "merged"
        merged.mkdir(parents=True, exist_ok=True)
        archives: list[dict[str, Any]] = []
        if state.get("base"):
            archives.append(state["base"])
        archives.extend(sorted(state.get("deltas", []), key=lambda d: int(d["gen"])))
        if not archives:
            return {"ok": True, "noop": True, "entries": 0}
        for archive in archives:
            joined = Path(tmp) / "joined.bin"
            _concat_parts(archive["parts"], src_dir, joined)
            tar_path = Path(tmp) / "archive.tar"
            _decompress(joined, tar_path, suffix_compressor(archive["archive"]))
            _safe_extract_tar(tar_path, merged)
            joined.unlink(missing_ok=True)
            tar_path.unlink(missing_ok=True)

        entries = ccache_entries(merged)
        all_paths = list(entries.keys())
        tar_path = Path(tmp) / "base.tar"
        _build_tar(merged, all_paths, tar_path)
        archive_name = f"base.tar{archive_ext(compressor)}"
        archive_path = Path(tmp) / f"out_{archive_name}"
        _compress(tar_path, archive_path, compressor)
        parts = split_file(archive_path, out_dir, archive_name, args.chunk_bytes)

    new_base = {
        "gen": state.get("gen", 0),
        "archive": archive_name,
        "size": sum(p["size"] for p in parts),
        "entry_count": len(entries),
        "parts": parts,
    }
    new_state = dict(state)
    new_state["base"] = new_base
    new_state["deltas"] = []
    new_state["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    write_json(out_dir / "state.json", new_state)
    write_json(
        out_dir / f"manifest-{int(state.get('gen', 0)):04d}.json",
        {"version": STATE_VERSION, "gen": state.get("gen", 0), "entry_count": len(entries), "entries": entries},
    )
    return {"ok": True, "entries": len(entries), "parts": len(parts), "base": new_base}


def cmd_consolidate(args: argparse.Namespace) -> dict[str, Any]:
    """把多条车道已解压合并的目录打包成主车道的新 base(单次迁移 / 车道合并)。

    生成 state.json 时写入 ``consolidated_lanes: {lane: gen}``,记录每条车道
    已被本 base 覆盖到的 gen;restore 脚本据此跳过已覆盖的旧车道,只增量拉取
    gen 更高的 delta。manifest 只列实际存在于 merged 目录里的条目。
    """
    merged = Path(args.merged_dir)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    compressor = args.compressor
    gen = int(args.gen)

    entries = ccache_entries(merged)
    if not entries:
        raise ValueError(f"merged 目录没有 ccache 条目: {merged}")
    all_paths = list(entries.keys())

    with tempfile.TemporaryDirectory(prefix="relay-consolidate-") as tmp:
        tar_path = Path(tmp) / "base.tar"
        _build_tar(merged, all_paths, tar_path)
        archive_name = f"base.tar{archive_ext(compressor)}"
        archive_path = Path(tmp) / f"out_{archive_name}"
        _compress(tar_path, archive_path, compressor)
        parts = split_file(archive_path, out_dir, archive_name, args.chunk_bytes)

    covered: dict[str, int] = {}
    for item in args.covered_lane or []:
        if "=" not in item:
            raise ValueError(f"--covered-lane 需要 lane=gen 格式: {item}")
        lane, raw_gen = item.split("=", 1)
        covered[lane] = int(raw_gen)

    new_base = {
        "gen": gen,
        "archive": archive_name,
        "size": sum(p["size"] for p in parts),
        "entry_count": len(entries),
        "parts": parts,
    }
    state = empty_state(args.chromium_rev or "")
    state["gen"] = gen
    state["base"] = new_base
    state["deltas"] = []
    state["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    if covered:
        state["consolidated_lanes"] = dict(sorted(covered.items()))
    write_json(out_dir / "state.json", state)
    write_json(
        out_dir / f"manifest-{gen:04d}.json",
        {"version": STATE_VERSION, "gen": gen, "entry_count": len(entries), "entries": entries},
    )
    return {
        "ok": True,
        "gen": gen,
        "entries": len(entries),
        "parts": len(parts),
        "base": new_base,
        "consolidated_lanes": state.get("consolidated_lanes", {}),
    }


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="ccache Relay:Release 资产分片增量缓存协议")
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("index")
    s.add_argument("--ccache-dir", required=True)
    s.add_argument("--out")
    s.set_defaults(func=cmd_index)

    s = sub.add_parser("pack")
    s.add_argument("--ccache-dir", required=True)
    s.add_argument("--old-manifest")
    s.add_argument("--prev-state")
    s.add_argument("--out-dir", required=True)
    s.add_argument("--gen", type=int, required=True)
    s.add_argument("--chromium-rev", default="")
    s.add_argument("--chunk-bytes", type=int, default=DEFAULT_CHUNK_BYTES)
    s.add_argument("--compressor", choices=["none", "gzip", "zstd"], default="zstd")
    s.set_defaults(func=cmd_pack)

    s = sub.add_parser("plan")
    s.add_argument("--state", required=True)
    s.add_argument("--min-gen", type=int, default=None,
                   help="只列出 gen 大于该值的归档(已由主车道 base 覆盖的旧 delta 跳过)")
    s.set_defaults(func=cmd_plan)

    s = sub.add_parser("merge-manifests")
    s.add_argument("--out", required=True)
    s.add_argument("--gen", type=int, default=0)
    s.add_argument("inputs", nargs="*")
    s.set_defaults(func=cmd_merge_manifests)

    s = sub.add_parser("verify")
    s.add_argument("--dir", required=True)
    s.add_argument("--state", required=True)
    s.add_argument("--gen", type=int)
    s.set_defaults(func=cmd_verify)

    s = sub.add_parser("extract")
    s.add_argument("--src-dir", required=True)
    s.add_argument("--state", required=True)
    s.add_argument("--dest", required=True)
    s.add_argument("--verify", action="store_true")
    s.add_argument("--min-gen", type=int, default=None,
                   help="只解压 gen 大于该值的归档(用于增量车道)")
    s.set_defaults(func=cmd_extract)

    s = sub.add_parser("compact")
    s.add_argument("--dir", required=True)
    s.add_argument("--state", required=True)
    s.add_argument("--out-dir", required=True)
    s.add_argument("--chunk-bytes", type=int, default=DEFAULT_CHUNK_BYTES)
    s.add_argument("--compressor", choices=["none", "gzip", "zstd"], default="zstd")
    s.set_defaults(func=cmd_compact)

    s = sub.add_parser("consolidate")
    s.add_argument("--merged-dir", required=True)
    s.add_argument("--out-dir", required=True)
    s.add_argument("--gen", type=int, required=True)
    s.add_argument("--chromium-rev", default="")
    s.add_argument("--covered-lane", action="append", default=[],
                   metavar="LANE=GEN", help="记录已被新 base 覆盖到的车道 gen,可重复")
    s.add_argument("--chunk-bytes", type=int, default=DEFAULT_CHUNK_BYTES)
    s.add_argument("--compressor", choices=["none", "gzip", "zstd"], default="zstd")
    s.set_defaults(func=cmd_consolidate)
    return p


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        result = args.func(args)
    except Exception as exc:  # noqa: BLE001 - CLI 统一错误出口
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False), file=sys.stdout)
        return 1
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    if result.get("ok") is False:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

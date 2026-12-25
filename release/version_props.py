#!/usr/bin/env python3
"""Polydact 发布版本登记工具（R11）。

规则：
- versionCode 从 10000 起，每次成功发布 +1（单调递增）；
- versionName 固定为 1.0.0-<chromium_rev 前 8 位小写 hex>；
- release/version.properties 保存"下一次发布要用的版本"：发布流水线用 plan
  读取并校验，真实发布成功后再由 bump 子命令回写 versionCode+1。
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import tempfile
from pathlib import Path

VERSION_CODE_MIN = 10000
REV_RE = re.compile(r"^[0-9a-f]{40}$")
VERSION_NAME_RE = re.compile(r"^1\.0\.0-[0-9a-f]{8}$")
DEFAULT_VERSION_FILE = Path(__file__).resolve().parent / "version.properties"

FILE_HEADER = """# Polydact release version registry (single source of truth).
# versionCode starts at 10000 and increments by 1 after each successful publish.
# versionName follows 1.0.0-<chromium_rev first 8 hex>.
# Stores the NEXT release version; publish reads it, then bumps versionCode.
"""


class VersionPropsError(ValueError):
    """版本登记文件或输入参数无效。"""


def normalize_rev(rev: str) -> str:
    value = (rev or "").strip().lower()
    if not REV_RE.match(value):
        raise VersionPropsError(
            f"chromium_rev must be a 40-char hex commit SHA, got {rev!r}"
        )
    return value


def derive_version_name(rev: str) -> str:
    return f"1.0.0-{normalize_rev(rev)[:8]}"


def read_props(path: Path) -> dict[str, object]:
    if not path.is_file():
        raise VersionPropsError(f"version properties file not found: {path}")

    props: dict[str, str] = {}
    for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise VersionPropsError(f"{path}:{lineno}: expected key=value")
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
        if key not in ("versionCode", "versionName"):
            raise VersionPropsError(f"{path}:{lineno}: unknown key {key!r}")
        if key in props:
            raise VersionPropsError(f"{path}:{lineno}: duplicate key {key!r}")
        if not value:
            raise VersionPropsError(f"{path}:{lineno}: empty value for {key}")
        props[key] = value

    for key in ("versionCode", "versionName"):
        if key not in props:
            raise VersionPropsError(f"{path}: missing key {key}")

    code_raw = props["versionCode"]
    if not re.fullmatch(r"[0-9]+", code_raw):
        raise VersionPropsError(f"{path}: versionCode must be an integer, got {code_raw!r}")
    version_code = int(code_raw)
    if version_code < VERSION_CODE_MIN:
        raise VersionPropsError(
            f"{path}: versionCode must be >= {VERSION_CODE_MIN}, got {version_code}"
        )

    version_name = props["versionName"]
    if not VERSION_NAME_RE.match(version_name):
        raise VersionPropsError(
            f"{path}: versionName must match 1.0.0-<8 hex>, got {version_name!r}"
        )

    return {"versionCode": version_code, "versionName": version_name}


def compute_plan(path: Path, rev: str) -> dict[str, object]:
    props = read_props(path)
    version_code = int(props["versionCode"])
    version_name = derive_version_name(rev)
    return {
        "versionCode": version_code,
        "versionName": version_name,
        "nextVersionCode": version_code + 1,
    }


def write_props_atomic(path: Path, version_code: int, version_name: str) -> None:
    if version_code < VERSION_CODE_MIN:
        raise VersionPropsError(f"refusing to write versionCode < {VERSION_CODE_MIN}")
    if not VERSION_NAME_RE.match(version_name):
        raise VersionPropsError(f"refusing to write invalid versionName {version_name!r}")

    path.parent.mkdir(parents=True, exist_ok=True)
    content = f"{FILE_HEADER}versionCode={version_code}\nversionName={version_name}\n"

    fd, tmp_name = tempfile.mkstemp(prefix=".version.properties.", dir=str(path.parent))
    tmp_path = Path(tmp_name)
    try:
        os.fchmod(fd, 0o644)
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(content)
        os.replace(tmp_path, path)
    except BaseException:
        if tmp_path.exists():
            tmp_path.unlink()
        raise


def bump(path: Path, rev: str) -> dict[str, object]:
    props = read_props(path)
    current_code = int(props["versionCode"])
    version_name = derive_version_name(rev)
    next_code = current_code + 1
    write_props_atomic(path, next_code, version_name)
    return {
        "publishedVersionCode": current_code,
        "publishedVersionName": version_name,
        "nextVersionCode": next_code,
        "nextVersionName": version_name,
    }


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Read/bump Polydact release/version.properties"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    for name in ("plan", "bump"):
        cmd = sub.add_parser(name)
        cmd.add_argument(
            "--version-file",
            type=Path,
            default=DEFAULT_VERSION_FILE,
            help="path to release/version.properties",
        )
        cmd.add_argument(
            "--chromium-rev",
            required=True,
            help="40-char Chromium commit SHA (versionName uses first 8 hex)",
        )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.command == "plan":
            result = compute_plan(args.version_file, args.chromium_rev)
        else:
            result = bump(args.version_file, args.chromium_rev)
    except (VersionPropsError, OSError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    for key, value in result.items():
        print(f"{key}={value}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

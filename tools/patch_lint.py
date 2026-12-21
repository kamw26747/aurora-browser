#!/usr/bin/env python3
"""补丁静态门禁:把历史踩过的编译坑固化为规则,几秒内拦截同类错误。

背景(见 docs/03 §7 复盘):内核每轮构建固定开销 50~70 分钟,而 6 轮失败全部
是补丁里的低级编译错误(命名空间、API 改签名、缺 include、指针/引用误用)。
这些错误在本地没有 Chromium 源码树时无法靠编译器发现,但都可以用文本规则拦住,
而且只在补丁文本上跑,不依赖网络、不依赖源码树。

用法:
    python3 tools/patch_lint.py              # 检查 kernel/patches/*.patch
    python3 tools/patch_lint.py a.patch ...  # 只检查指定补丁
    python3 tools/patch_lint.py --warn-only  # 警告不失败(退出码 0)

退出码: 0 无 ERROR;1 有 ERROR;2 参数错误。
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PATCH_DIR = ROOT / "kernel" / "patches"

# --------------------------------------------------------------------------- #
# 补丁解析:按 diff --git 切成文件块,保留新增行与行号(补丁内行号)
# --------------------------------------------------------------------------- #


class FileBlock:
    def __init__(self, path: str, start_line: int):
        self.path = path
        self.start_line = start_line
        self.is_new = False
        self.adds: list[tuple[int, str]] = []   # (补丁内行号, 去掉 '+' 的文本)
        self.contexts: list[str] = []           # 上下文行(用来识别 using / include)


def parse_patch(text: str) -> list[FileBlock]:
    blocks: list[FileBlock] = []
    cur: FileBlock | None = None
    for idx, line in enumerate(text.splitlines(), 1):
        if line.startswith("diff --git "):
            m = re.match(r"diff --git a/(.+?) b/(.+?)\s*$", line)
            if not m:
                cur = None
                continue
            cur = FileBlock(m.group(2), idx)
            blocks.append(cur)
        elif cur is None:
            continue
        elif line.startswith("new file mode"):
            cur.is_new = True
        elif line.startswith(("+++ ", "--- ", "@@", "index ", "similarity ", "rename ")):
            continue
        elif line.startswith("+"):
            cur.adds.append((idx, line[1:]))
        elif line.startswith(" "):
            cur.contexts.append(line[1:])
    return blocks


def strip_comment(code: str) -> str:
    """去掉行尾 // 注释,避免注释里的示例代码误报;保留字符串里的 // 不可靠,
    但补丁里这类行极少,宁可漏报不误报。"""
    s = code.strip()
    if s.startswith("//") or s.startswith("/*") or s.startswith("*"):
        return ""
    i = s.find("//")
    return s if i < 0 else s[:i]


# --------------------------------------------------------------------------- #
# 规则
# --------------------------------------------------------------------------- #


def check_bad_api_names(blk: FileBlock) -> list[tuple[str, str, int, str]]:
    """E002: 不存在/已改名 API 黑名单。

    坑:0022 用 base::Time::InSecondsFS()(不存在,正确名 InSecondsFSinceUnixEpoch)。
    """
    out = []
    for ln, raw in blk.adds:
        code = strip_comment(raw)
        if not code:
            continue
        if ".InSecondsFS(" in code:
            out.append((
                "ERROR", "E002", ln,
                "base::Time 没有 InSecondsFS()——按基线 162 应为 InSecondsF() / "
                "InSecondsFSinceUnixEpoch()",
            ))
    return out


def check_style_reference(blk: FileBlock) -> list[tuple[str, str, int, str]]:
    """E003: 162 的 LayoutObject::Style() 返回 const ComputedStyle&,不是指针。

    坑:0015 写 `if (!GetLayoutObject()->Style())` 和 `*GetLayoutObject()->Style()`。
    """
    out = []
    if not blk.path.startswith("third_party/blink/"):
        return out
    pat_deref = re.compile(r"\*\s*[\w>.:()\[\]-]*->Style\(\)")
    pat_bool = re.compile(r"!\s*[\w>.:()\[\]-]*->Style\(\)")
    for ln, raw in blk.adds:
        code = strip_comment(raw)
        if not code:
            continue
        if pat_deref.search(code) or pat_bool.search(code):
            out.append((
                "ERROR", "E003", ln,
                f"把 ->Style() 当指针/布尔用（{code.strip()[:60]}）"
                "——162 返回 const ComputedStyle&",
            ))
    return out


def check_header_media_device_type(blk: FileBlock) -> list[tuple[str, str, int, str]]:
    """E004: 头文件里声明 MediaDeviceType 必须带 blink::mojom::。

    坑:0021 在 content 命名空间的头文件里直接写 MediaDeviceType(只有 .cc 才有
    using),编译报 unknown type name。
    """
    out = []
    if not blk.path.endswith(".h"):
        return out
    has_using = any("using blink::mojom::MediaDeviceType" in c for c in blk.contexts)
    if has_using:
        return out
    for ln, raw in blk.adds:
        code = strip_comment(raw)
        if not code or "MediaDeviceType" not in code:
            continue
        if "blink::mojom::" in code or "using " in code:
            continue
        out.append((
            "ERROR", "E004", ln,
            f"头文件里 MediaDeviceType 未加 blink::mojom::（{code.strip()[:60]}）",
        ))
    return out


def check_smart_ptr_address(blk: FileBlock) -> list[tuple[str, str, int, str]]:
    """E005: 对 mojo/智能指针取地址传给需要裸指针的函数。

    坑:0020 把 NetworkContextParamsPtr 以 &context_params 传给
    ApplyAuroraNetworkSwitches(..., NetworkContextParams*),应传 .get()。
    """
    out = []
    pat = re.compile(r"&\s*(context_params|network_context_params)\b")
    for ln, raw in blk.adds:
        code = strip_comment(raw)
        if code and pat.search(code) and "Pointer" not in code and "=" in code:
            out.append((
                "WARN", "E005", ln,
                f"对 ParamsPtr 取地址?（{code.strip()[:60]}）——智能指针请用 .get()",
            ))
    return out


def check_new_file_includes(blk: FileBlock) -> list[tuple[str, str, int, str]]:
    """E006: 新增文件里用到的 Chromium/base 头必须 self-contained include。

    坑:0022 新增 aurora_sensor_spoof.h 漏 base/time/time.h、
    base/strings/string_number_conversions.h。
    """
    out = []
    if not blk.is_new or not blk.path.endswith((".h", ".cc")):
        return out
    text = "\n".join(c for c in (strip_comment(l) for _, l in blk.adds) if c)
    rules = [
        ("base::Time", ('"base/time/time.h"',), "base/time/time.h"),
        ("base::TimeTicks", ('"base/time/time.h"',), "base/time/time.h"),
        ("StringToInt", ('"base/strings/string_number_conversions.h"',),
         "base/strings/string_number_conversions.h"),
        ("StringToDouble", ('"base/strings/string_number_conversions.h"',),
         "base/strings/string_number_conversions.h"),
        ("HexStringToUInt", ('"base/strings/string_number_conversions.h"',),
         "base/strings/string_number_conversions.h"),
    ]
    for needle, includes, inc_name in rules:
        if needle in text and not any(inc in text for inc in includes):
            out.append((
                "ERROR", "E006", blk.start_line,
                f"新增文件 {blk.path} 用到 {needle} 却未 include {inc_name}",
            ))
    return out


def check_conflict_markers(text: str) -> list[tuple[str, str, int, str]]:
    out = []
    for idx, line in enumerate(text.splitlines(), 1):
        if line.startswith(("<<<<<<<", ">>>>>>>")):
            out.append(("ERROR", "E007", idx, "补丁里残留冲突标记"))
    return out


def check_readme_coverage(patches: list[Path]) -> list[tuple[str, str, int, str]]:
    """E008: README 与补丁集合必须一致(条数/文件名),避免文档漂移。"""
    readme = PATCH_DIR / "README.md"
    if not readme.exists():
        return []
    text = readme.read_text(errors="replace")
    names = {p.name for p in patches}
    out: list[tuple[str, str, int, str]] = []
    for n in sorted(names):
        if n not in text:
            out.append(("ERROR", "E008", 0,
                        f"补丁 {n} 未登记在 kernel/patches/README.md"))
    referenced = set(re.findall(r"\b\d{4}-[\w.-]+\.patch\b", text))
    for n in sorted(referenced - names):
        out.append(("ERROR", "E008", 0,
                    f"README 登记了 {n},但 kernel/patches/ 下不存在"))
    return out


def lint_file(path: Path) -> list[tuple[str, str, int, str]]:
    text = path.read_text(errors="replace")
    issues = check_conflict_markers(text)
    for blk in parse_patch(text):
        issues += check_bad_api_names(blk)
        issues += check_style_reference(blk)
        issues += check_header_media_device_type(blk)
        issues += check_smart_ptr_address(blk)
        issues += check_new_file_includes(blk)
    return issues


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("patches", nargs="*", type=Path)
    ap.add_argument("--warn-only", action="store_true")
    args = ap.parse_args()

    patches = sorted(args.patches) if args.patches else sorted(PATCH_DIR.glob("*.patch"))
    if not patches:
        print("没有补丁文件,跳过")
        return 0

    errors = 0
    warns = 0
    for p in patches:
        for level, code, ln, msg in lint_file(p):
            loc = f"{p.name}:{ln}" if ln else p.name
            print(f"{level} [{code}] {loc}: {msg}")
            if level == "ERROR":
                errors += 1
            else:
                warns += 1
    if not args.patches:
        for level, code, ln, msg in check_readme_coverage(patches):
            print(f"{level} [{code}] {msg}")
            errors += 1

    total = len(patches)
    if errors == 0:
        print(f"patch-lint: {total} 条补丁通过,0 error,{warns} warn")
        return 0
    print(f"patch-lint: {total} 条补丁,{errors} error,{warns} warn")
    return 0 if args.warn_only else 1


if __name__ == "__main__":
    sys.exit(main())

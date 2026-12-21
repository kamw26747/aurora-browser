#!/usr/bin/env python3
"""对比 aurora-report.html 采集的 JSON,自动给出"补丁是否生效"的判定。

背景:A/B 两套环境的指纹采集结果此前靠人工逐段 diff(几百个字段),
既慢又容易漏。这个脚本把判定口径固化成代码,三种用法:

    # 1) 只看环境差异(A vs B)
    python3 tools/regression/compare.py a.json b.json

    # 2) 同环境稳定性 + 环境差异(A1 vs A2 应完全一致,A vs B 应有差异)
    python3 tools/regression/compare.py a1.json a2.json b.json

    # 3) 指定标签
    python3 tools/regression/compare.py --labels A1,A2,B a1.json a2.json b.json

判定规则:
  * 同一环境两次冷启动:overall_hash 与 12 段哈希必须完全一致;
  * 不同环境:overall_hash 必须不同,且"应随环境变化"的 8 段必须至少变一段;
  * 其余段(media/webrtc/sensors)当前回归页覆盖不到/待验证,只报告不判失败;
  * hygiene 段是反检测纪律的对照,应保持稳定。

退出码: 0 全部判定通过;1 有失败项;2 参数/文件错误。
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

SECTIONS = [
    "env", "hardware", "canvas", "canvasBlob", "webgl", "geometry",
    "audio", "fonts", "media", "webrtc", "sensors", "hygiene",
]

# 应随环境(种子)变化的段 -> 对应补丁
EXPECT_DIFF = {
    "env": "screen/DPR/时区/UA-CH/形态位/语言 (0004/0004b/0005/0018/0018b/0027)",
    "hardware": "hardwareConcurrency/deviceMemory (0007)",
    "canvas": "getImageData/toDataURL/measureText (0011-0014)",
    "canvasBlob": "toBlob 噪声 (0012/0026)",
    "webgl": "WebGL 参数/readPixels (0008/0009/0010)",
    "geometry": "clientRects 噪声 (0015, 需要新回归页的 g4)",
    "audio": "OfflineAudioContext (0016)",
    "fonts": "字体探测 (0017)",
}

# 尚不能稳定验证的段:只报告
INFO_ONLY = {
    "media": "0021 媒体枚举数量/标签(场景开关已配,计数应随环境变)",
    "webrtc": "0019 WebRTC 策略(无候选时哈希恒定)",
    "sensors": "0022 传感器合成流(接口存在性进哈希;readings 在原始 JSON 取证)",
}

CONTROL = {"hygiene": "反检测对照段,应跨环境保持一致"}

MAX_FIELD_DIFF = 6


def load(path: str) -> dict:
    try:
        return json.loads(Path(path).read_text())
    except Exception as exc:  # noqa: BLE001
        raise SystemExit(f"读取失败 {path}: {exc}")


def short(v, n: int = 60) -> str:
    s = json.dumps(v, ensure_ascii=False, sort_keys=True)
    return s if len(s) <= n else s[: n - 1] + "…"


def field_diffs(a, b, prefix: str = "") -> list[str]:
    """递归找出两份结果里不同的叶子字段(最多 MAX_FIELD_DIFF 条)。"""
    out: list[str] = []
    if isinstance(a, dict) and isinstance(b, dict):
        for k in sorted(set(a) | set(b)):
            out += field_diffs(a.get(k), b.get(k), f"{prefix}.{k}" if prefix else k)
            if len(out) >= MAX_FIELD_DIFF:
                return out
    elif isinstance(a, list) and isinstance(b, list):
        if a != b:
            out.append(f"{prefix}: {short(a)} != {short(b)}")
    elif a != b:
        out.append(f"{prefix}: {short(a)} != {short(b)}")
    return out[:MAX_FIELD_DIFF]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+", type=Path, help="2 个=A/B;3 个=A1(基准)/A2(重复)/B")
    ap.add_argument("--labels", default="", help="逗号分隔的标签,如 A1,A2,B")
    args = ap.parse_args()
    files = args.files
    if len(files) not in (2, 3):
        ap.error("需要 2 个或 3 个 JSON 文件")

    if args.labels:
        labels = [s.strip() for s in args.labels.split(",")]
        if len(labels) != len(files):
            ap.error(f"--labels 数量({len(labels)})与文件数({len(files)})不一致")
    else:
        labels = ["A1", "A2", "B"] if len(files) == 3 else ["A", "B"]

    runs = {lab: load(str(f)) for lab, f in zip(labels, files)}
    fails: list[str] = []

    if len(files) == 3:
        a1, a2, b = labels
        print(f"== 稳定性:同环境两次冷启动 ({a1} vs {a2}) ==")
        same_overall = runs[a1].get("overall_hash") == runs[a2].get("overall_hash")
        print(f"  overall_hash: {runs[a1].get('overall_hash')} {'==' if same_overall else '!='} "
              f"{runs[a2].get('overall_hash')}   {'PASS' if same_overall else 'FAIL'}")
        if not same_overall:
            fails.append("同环境两次 overall_hash 不一致")
        h1, h2 = runs[a1].get("hashes", {}), runs[a2].get("hashes", {})
        changed = [s for s in SECTIONS if h1.get(s) != h2.get(s)]
        if changed:
            for s in changed:
                print(f"  [{s}] {h1.get(s)} != {h2.get(s)}")
                fails.append(f"同环境 {s} 段哈希不一致")
        else:
            print(f"  12 段哈希全部一致   PASS")
        print()

    base, other = labels[0], labels[-1]
    ra, rb = runs[base], runs[other]

    print(f"== 环境差异 ({base} vs {other}) ==")
    diff_overall = ra.get("overall_hash") != rb.get("overall_hash")
    print(f"  overall_hash: {ra.get('overall_hash')} {'!=' if diff_overall else '=='} "
          f"{rb.get('overall_hash')}   {'PASS' if diff_overall else 'FAIL'}")
    if not diff_overall:
        fails.append("不同环境 overall_hash 相同")

    ha, hb = ra.get("hashes", {}), rb.get("hashes", {})
    print()
    print("  | 段 | 期望 | 判定 | 基准 -> 另一环境 |")
    print("  |---|---|---|---|")
    for s in SECTIONS:
        if s in EXPECT_DIFF:
            exp = "必须不同"
            ok = ha.get(s) != hb.get(s)
            verdict = "PASS" if ok else "FAIL"
            if not ok:
                fails.append(f"{s} 段未随环境变化（{EXPECT_DIFF[s]}）")
        elif s in INFO_ONLY:
            exp = "仅参考"
            ok = ha.get(s) != hb.get(s)
            verdict = "变化" if ok else "相同"
        elif s in CONTROL:
            exp = "应一致"
            ok = ha.get(s) == hb.get(s)
            verdict = "PASS" if ok else "WARN"
        else:
            exp, ok, verdict = "?", ha.get(s) != hb.get(s), "?"
        print(f"  | {s} | {exp} | {verdict} | {ha.get(s)} -> {hb.get(s)} |")
    print()

    # 未变化段的解释 + 字段级差异,方便定位到底哪里生效
    unchanged = [s for s in EXPECT_DIFF if ha.get(s) == hb.get(s)]
    if unchanged:
        print("== 未变化的段(需要修) ==")
        for s in unchanged:
            print(f"  [{s}] {EXPECT_DIFF[s]}")
            if s == "canvasBlob":
                print("    提示:当前 APK 若不含 0026,toBlob 仍走 CanvasAsyncBlobCreator 渐进路径,"
                      "噪声不生效;确认 APK 内置补丁清单是否含 0026-canvas-toblob.patch。")
            if s == "geometry":
                ga = ra.get("geometry", {})
                if isinstance(ga, dict) and "g4" not in ga:
                    print("    提示:该结果来自旧回归页(geometry 无 g4);g1~g3 是绝对定位,"
                          "0015 有意跳过它们,请用新版 aurora-report.html 重采。")
        print()

    print("== 字段级差异采样 ==")
    for s in SECTIONS:
        va, vb = ra.get(s), rb.get(s)
        if va == vb:
            continue
        diffs = field_diffs(va, vb)
        if not diffs:
            continue
        print(f"  [{s}]")
        for d in diffs[:MAX_FIELD_DIFF]:
            print(f"    - {d}")
    print()

    if fails:
        print("判定: FAIL")
        for f in fails:
            print(f"  * {f}")
        return 1
    print(f"判定: PASS ({len(EXPECT_DIFF)} 个应差异段全部随环境变化)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

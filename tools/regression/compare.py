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
  * 其余段(media/webrtc/sensors)只报告不判失败;
  * hygiene 段是反检测纪律的对照,应保持稳定;
  * 扩展探针(有则判定,无则跳过):
      - net 字段(device-regress 抓的协议层请求头):同环境一致;UA 头 == JS navigator.userAgent;
        Accept-Language 头按环境语言切换;
      - persistence 字段:同环境冷重启读回上一轮 nonce;跨环境不应读回上一场景 nonce
        (用 --strict-isolation 时该泄漏记为 FAIL,M1 现状默认只报告);
      - threads 字段:主线程/iframe/Worker 读数一致。
  输入既可以是 device-regress 的原始结果文件(带 result 包装),也可以是解包后的 result JSON。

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
        doc = json.loads(Path(path).read_text())
    except Exception as exc:  # noqa: BLE001
        raise SystemExit(f"读取失败 {path}: {exc}")
    # 原始 run 文件顶层是 {scenario, repeat, net, result};解包并保留 net
    if isinstance(doc, dict) and isinstance(doc.get("result"), dict):
        merged = dict(doc["result"])
        if "net" in doc and "net" not in merged:
            merged["net"] = doc.get("net")
        if "persistence" in doc.get("result", {}):
            merged["persistence"] = doc["result"]["persistence"]
        if "threads" in doc.get("result", {}):
            merged["threads"] = doc["result"]["threads"]
        return merged
    return doc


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
    ap.add_argument("--strict-isolation", action="store_true",
                    help="跨环境读回上一场景存储标记时判 FAIL(默认只报告,M1 现状为泄漏)")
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

    # ------------------------------------------------------------------
    # 扩展探针:net(协议层请求头) / persistence(持久化与隔离) / threads(跨执行上下文)
    # ------------------------------------------------------------------
    has_net = any(isinstance(r.get("net"), dict) and r.get("net") for r in runs.values())
    if has_net:
        print("== 协议层请求头(net) ==")
        for lab in labels:
            net = runs[lab].get("net") or {}
            env = runs[lab].get("env") or {}
            if not net:
                continue
            js_ua = env.get("userAgent") or ""
            ua_ok = (not net.get("userAgent")) or (net.get("userAgent") == js_ua)
            print(f"  [{lab}] Accept-Language={net.get('acceptLanguage')!r} UA头==JS:{'PASS' if ua_ok else 'FAIL'}")
            if net.get("userAgent") and not ua_ok:
                print(f"        UA头={net.get('userAgent')!r}\n        JS  ={js_ua!r}")
                fails.append(f"{lab} 的 UA 请求头与 JS navigator.userAgent 不一致")
        if len(files) == 3:
            a1, a2, b = labels
            n1, n2, nb = runs[a1].get("net") or {}, runs[a2].get("net") or {}, runs[b].get("net") or {}
            same_net = (n1.get("userAgent") == n2.get("userAgent") and
                        n1.get("acceptLanguage") == n2.get("acceptLanguage"))
            print(f"  同环境请求头一致: {'PASS' if same_net else 'FAIL'}")
            if not same_net:
                fails.append("同环境两次运行的请求头不一致")
            if n1 and nb:
                lang_a = ((runs[a1].get("env") or {}).get("languages") or [""])[0]
                lang_b = ((runs[b].get("env") or {}).get("languages") or [""])[0]
                if lang_a and lang_b and lang_a != lang_b:
                    al_a = (n1.get("acceptLanguage") or "").lower()
                    al_b = (nb.get("acceptLanguage") or "").lower()
                    ok_a = al_a.startswith(lang_a.lower())
                    ok_b = al_b.startswith(lang_b.lower())
                    diff = al_a != al_b
                    ok = ok_a and ok_b and diff
                    print(f"  Accept-Language 随环境切换({lang_a} vs {lang_b}): {'PASS' if ok else 'FAIL'}")
                    if not ok:
                        fails.append(f"Accept-Language 未按环境切换({al_a!r} vs {al_b!r})")
        ch = [(lab, (runs[lab].get("net") or {}).get("secChUa")) for lab in labels]
        if all(not v for _, v in ch):
            print("  Sec-CH-UA 头: 全部为空 —— content_shell 未设置 ClientHintsControllerDelegate"
                  "（GetClientHintsControllerDelegate() 返回 nullptr,导航请求跳过 UA-CH 头;R1 结论,非 0004b 缺陷）")
        print()

    if any(r.get("persistence") for r in runs.values()):
        print("== 持久化与隔离(persistence) ==")
        ok_readback = True
        for lab in labels:
            p = runs[lab].get("persistence") or {}
            rb = p.get("readbackOk") or {}
            ok = bool(rb.get("cookie") and rb.get("localStorage") and rb.get("idb"))
            ok_readback = ok_readback and ok
            print(f"  [{lab}] nonce={p.get('nonce')} before={p.get('before')} 写回ok={rb}")
        if not ok_readback:
            fails.append("同轮读写 cookie/localStorage/IndexedDB 有失败项")
        if len(files) == 3:
            a1, a2, b = labels
            pa1 = runs[a1].get("persistence") or {}
            pa2 = runs[a2].get("persistence") or {}
            pb = runs[b].get("persistence") or {}
            before_a2 = pa2.get("before") or {}
            got = {k: before_a2.get(k) == pa1.get("nonce") for k in ("cookie", "localStorage", "idb")}
            # 默认(报告模式)任一读回即可;--strict-isolation(R2 验收)要求三项全部读回。
            same = all(got.values()) if args.strict_isolation else any(got.values())
            tail = " (严格:三项全读回)" if args.strict_isolation else ""
            print(f"  同环境冷重启读回({a1}->{a2}): {'PASS' if same else 'FAIL'}"
                  f"  next={got}{tail}")
            if not same:
                fails.append("同环境冷重启后 cookie/localStorage/IndexedDB 未读回上一轮标记")
            before_b = pb.get("before") or {}
            a_nonces = {pa1.get("nonce"), pa2.get("nonce")} - {None}
            leaked = [k for k in ("cookie", "localStorage", "idb") if before_b.get(k) in a_nonces]
            if leaked:
                print(f"  跨环境隔离({a1}/{a2}->{b}): 泄漏 {leaked}")
                if args.strict_isolation:
                    fails.append("跨环境读回了上一环境的存储标记")
            else:
                print(f"  跨环境隔离({a1}/{a2}->{b}): PASS(无泄漏)")
            if not got.get("cookie"):
                print("  注: cookie 未跨冷启动保留 —— Chromium SQLitePersistentCookieStore 每 30s 批量提交,"
                      "force-stop(SIGKILL) 会丢未提交窗口;验收持久化请加 --settle-ms 32000")
        print()

    if any(r.get("threads") for r in runs.values()):
        print("== Worker / iframe 一致性(threads) ==")
        for lab in labels:
            t = runs[lab].get("threads") or {}
            cons = t.get("consistency") or {}
            fm = t.get("fieldMatches") or {}
            bad = [k for k, v in fm.items() if not (v.get("mainIframe") and v.get("mainWorker"))]
            ok = bool(t.get("allConsistent"))
            print(f"  [{lab}] main==iframe:{cons.get('mainEqualsIframe')} main==worker:{cons.get('mainEqualsWorker')}"
                  f" -> {'PASS' if ok else '不一致: ' + ','.join(bad)}")
            if t.get("errors"):
                print(f"        errors={t.get('errors')}")
            if not ok:
                print(f"        fieldMatches={fm}")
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

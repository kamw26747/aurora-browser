#!/usr/bin/env python3
"""Summarize harvested upstream CreepJS results (window.Fingerprint / window.Creep)
for the three Aurora default templates and compare with 0088/0089/0090 expectations."""
import json
import os
import sys

OUT = sys.argv[1] if len(sys.argv) > 1 else "/tmp/creepjs-out"

SCENARIOS = [
    ("phone", dict(label="默认手机 android_phone", w=448, h=997, dpr=3, otype="portrait-primary", oangle=0,
                   platform="android", form="mobile", model="Pixel 8 Pro", renderer="Mali-G715")),
    ("tablet", dict(label="默认平板 android_tablet", w=1280, h=800, dpr=1.5, otype="landscape-primary", oangle=90,
                    platform="android", form="tablet", model="SM-X110", renderer="Mali-G610")),
    ("desktop", dict(label="桌面仿真/Windows desktop_emulated", w=1920, h=1080, dpr=1, otype="landscape-primary", oangle=0,
                     platform="windows", form="desktop", model="Desktop PC", renderer="RTX 4060 (ANGLE/D3D11)")),
]


def g(obj, *path, default=None):
    cur = obj
    for k in path:
        if isinstance(cur, dict):
            cur = cur.get(k)
        elif isinstance(cur, list) and isinstance(k, int) and -len(cur) <= k < len(cur):
            cur = cur[k]
        else:
            return default
        if cur is None:
            return default
    return cur


def headless_view(h):
    if not isinstance(h, dict):
        return None
    keys = ["likeHeadlessRating", "headlessRating", "stealthRating"]
    out = {k: h.get(k) for k in keys if k in h}
    for k in ("chromium", "likeHeadless", "headless", "stealth"):
        if isinstance(h.get(k), dict):
            out[k] = {kk: vv for kk, vv in h[k].items() if isinstance(vv, (int, float, str, bool))}
        elif k in h:
            out[k] = h.get(k)
    out["systemFonts"] = h.get("systemFonts")
    out["platformEstimate"] = h.get("platformEstimate")
    out["keys"] = sorted(h.keys())
    return out


def lies_view(l):
    if not isinstance(l, dict):
        return None
    data = l.get("data") or {}
    out = {"totalLies": l.get("totalLies"), "keys": sorted(data.keys()) if isinstance(data, dict) else None, "data": {}}
    if isinstance(data, dict):
        for k, v in data.items():
            if isinstance(v, list):
                out["data"][k] = [str(x)[:200] for x in v[:12]]
            else:
                out["data"][k] = str(v)[:300]
    return out


def main():
    metrics = {}
    lines = []
    checks = []
    all_pass = True
    for name, sc in SCENARIOS:
        p = os.path.join(OUT, "creep_%s_final.json" % name)
        p2 = os.path.join(OUT, "creep_%s_final2.json" % name)
        if not os.path.exists(p) or os.path.getsize(p) < 500:
            lines.append("CHECK %s page_result FAIL (window.Fingerprint/window.Creep never posted within timeout)" % name)
            checks.append({"scenario": name, "name": "page_result", "pass": False})
            all_pass = False
            lines.append("\n[%s] %s — NO RESULT" % (name, sc["label"]))
            continue
        r = json.load(open(p, encoding="utf-8"))
        fp = r.get("fp") or {}
        cr = r.get("creep") or {}
        if os.path.exists(p2) and os.path.getsize(p2) > 500:
            try:
                r2 = json.load(open(p2, encoding="utf-8"))
                if r2.get("text") and len(r2.get("text") or "") > len(r.get("text") or ""):
                    r["text"] = r2["text"]
                    r["ts_late"] = r2.get("ts")
            except Exception:
                pass
        hs = r.get("screen") or {}
        view = r.get("view") or {}
        fps = fp.get("screen") or {}
        cw = fp.get("canvasWebgl") or {}
        params = cw.get("parameters") or {}
        fonts = fp.get("fonts") or {}
        nav = fp.get("navigator") or {}
        lies = fp.get("lies") or {}
        hl = fp.get("headless") or {}
        e = {
            "label": sc["label"], "url": r.get("href"), "title": r.get("title"), "elapsedMs": r.get("elapsedMs"),
            "ua": r.get("ua"), "isSecureContext": r.get("isSecureContext"),
            "harvest_screen": hs, "view": view,
            "fp_screen": fps,
            "screen_lied": fps.get("lied"),
            "lies": lies_view(lies),
            "headless": headless_view(hl),
            "webgl": {
                "lied": cw.get("lied"), "parameterOrExtensionLie": cw.get("parameterOrExtensionLie"),
                "VENDOR": params.get("VENDOR"), "RENDERER": params.get("RENDERER"),
                "UNMASKED_VENDOR_WEBGL": params.get("UNMASKED_VENDOR_WEBGL"),
                "UNMASKED_RENDERER_WEBGL": params.get("UNMASKED_RENDERER_WEBGL"),
                "VERSION": params.get("VERSION"), "SHADING_LANGUAGE_VERSION": params.get("SHADING_LANGUAGE_VERSION"),
                "gpu": cw.get("gpu"), "keys": sorted(cw.keys()),
            },
            "fonts": {
                "lied": fonts.get("lied"), "count": len(fonts.get("fontFaceLoadFonts") or []),
                "fontFaceLoadFonts": fonts.get("fontFaceLoadFonts"),
                "platformVersion": fonts.get("platformVersion"), "apps": fonts.get("apps"),
                "emojiSetCount": len(fonts.get("emojiSet") or []), "pixelSizeSystemSum": fonts.get("pixelSizeSystemSum"),
            },
            "navigator": {
                "platform": nav.get("platform"), "vendor": nav.get("vendor"),
                "languages": nav.get("languages"), "hardwareConcurrency": nav.get("hardwareConcurrency"),
                "deviceMemory": nav.get("deviceMemory"), "maxTouchPoints": nav.get("maxTouchPoints"),
                "lied": nav.get("lied"), "uaData": nav.get("userAgentData") if isinstance(nav.get("userAgentData"), dict) else nav.get("uad"),
                "keys": sorted(nav.keys()),
            },
            "timezone": fp.get("timezone"), "canvas2d_lied": g(fp, "canvas2d", "lied"),
            "workerScope": {k: g(fp, "workerScope", k) for k in ("platform", "webglVendor", "userAgentData", "model", "zone", "width", "height")},
            "errors": r.get("errors"),
            "fp_keys": sorted(fp.keys()),
            "creep_fonts": cr.get("fonts"),
            "text_head": (r.get("text") or "")[:4000],
        }
        metrics[name] = e

        # ---- CHECKs ----
        w_pass = fps.get("width") == sc["w"] and fps.get("height") == sc["h"] and hs.get("width") == sc["w"] and hs.get("height") == sc["h"]
        otype = hs.get("orientationType")
        oangle = hs.get("orientationAngle")
        o_pass = otype == sc["otype"] and oangle == sc["oangle"]
        try:
            d_pass = abs(float(view.get("devicePixelRatio") or 0) - float(sc["dpr"])) < 1e-6
        except Exception:
            d_pass = False
        mv, uv = params.get("VENDOR"), params.get("UNMASKED_VENDOR_WEBGL")
        v_pass = mv is not None and mv == uv
        checks += [
            {"scenario": name, "name": "screen_geometry", "pass": bool(w_pass), "got": [fps.get("width"), fps.get("height"), hs.get("width"), hs.get("height")], "expect": [sc["w"], sc["h"]]},
            {"scenario": name, "name": "orientation", "pass": bool(o_pass), "got": [otype, oangle], "expect": [sc["otype"], sc["oangle"]]},
            {"scenario": name, "name": "devicePixelRatio", "pass": bool(d_pass), "got": view.get("devicePixelRatio"), "expect": sc["dpr"]},
            {"scenario": name, "name": "webgl_vendor_masked_eq_unmasked", "pass": bool(v_pass), "got": [mv, uv]},
        ]
        all_pass = all_pass and w_pass and o_pass and d_pass and v_pass

        lines.append("\n===== [%s] %s =====" % (name, sc["label"]))
        lines.append("url=%r title=%r elapsed=%s ms ua=%r" % (e["url"], e["title"], e["elapsedMs"], e["ua"]))
        lines.append("harvest screen=%s" % json.dumps(hs, ensure_ascii=False))
        lines.append("window view=%s" % json.dumps(view, ensure_ascii=False))
        lines.append("fp.screen=%s" % json.dumps(fps, ensure_ascii=False))
        lines.append("fp.webgl params: VENDOR=%r RENDERER=%r UNMASKED_VENDOR=%r UNMASKED_RENDERER=%r VERSION=%r GLSL=%r" % (
            params.get("VENDOR"), params.get("RENDERER"), params.get("UNMASKED_VENDOR_WEBGL"), params.get("UNMASKED_RENDERER_WEBGL"),
            params.get("VERSION"), params.get("SHADING_LANGUAGE_VERSION")))
        lines.append("fp.webgl lied=%r parameterOrExtensionLie=%r gpu=%s" % (cw.get("lied"), cw.get("parameterOrExtensionLie"), json.dumps(cw.get("gpu"), ensure_ascii=False)[:600]))
        lines.append("fp.fonts lied=%r count=%d list=%s" % (fonts.get("lied"), e["fonts"]["count"], json.dumps(e["fonts"]["fontFaceLoadFonts"], ensure_ascii=False)))
        lines.append("fp.fonts platformVersion=%r apps=%s emojiSet=%d pixelSizeSystemSum=%r" % (
            fonts.get("platformVersion"), json.dumps(fonts.get("apps")), e["fonts"]["emojiSetCount"], fonts.get("pixelSizeSystemSum")))
        lines.append("fp.lies totalLies=%r data=%s" % (lies.get("totalLies"), json.dumps(e["lies"].get("data") if e["lies"] else None, ensure_ascii=False)[:2500]))
        lines.append("fp.headless=%s" % json.dumps(e["headless"], ensure_ascii=False)[:2500])
        lines.append("fp.navigator platform=%r vendor=%r languages=%r hc=%r dm=%r touch=%r lied=%r" % (
            nav.get("platform"), nav.get("vendor"), json.dumps(nav.get("languages")), nav.get("hardwareConcurrency"), nav.get("deviceMemory"), nav.get("maxTouchPoints"), nav.get("lied")))
        lines.append("fp.navigator uaData=%s" % json.dumps(e["navigator"]["uaData"], ensure_ascii=False)[:1500])
        lines.append("fp.timezone=%s" % json.dumps(fp.get("timezone"), ensure_ascii=False)[:600])
        lines.append("fp.workerScope=%s" % json.dumps(e["workerScope"], ensure_ascii=False)[:1200])
        lines.append("fp.keys=%s" % ",".join(e["fp_keys"]))
        lines.append("harvest errors=%s" % json.dumps(r.get("errors"), ensure_ascii=False)[:600])

    lines.append("\n===== CHECKS (creepjs observed vs 0088/0089/0090 env expectations) =====")
    for c in checks:
        st = "PASS" if c["pass"] else "FAIL"
        extra = ""
        if c.get("got") is not None:
            extra = " got=%s" % json.dumps(c["got"], ensure_ascii=False)
        if c.get("expect") is not None:
            extra += " expect=%s" % json.dumps(c["expect"], ensure_ascii=False)
        lines.append("CHECK %s %s %s%s" % (c["scenario"], c["name"], st, extra))
    lines.append("CHECKS_ALL_PASS=%s" % ("true" if all_pass else "false"))

    with open(os.path.join(OUT, "creepjs_metrics.json"), "w", encoding="utf-8") as f:
        json.dump({"checks": checks, "checks_all_pass": all_pass, "scenarios": metrics}, f, ensure_ascii=False, indent=1)
    with open(os.path.join(OUT, "creepjs_summary.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(l for l in lines if l.startswith("CHECK ") or l.startswith("CHECKS_ALL_PASS")))


if __name__ == "__main__":
    main()

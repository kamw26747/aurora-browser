#!/usr/bin/env python3
"""Drive the Aurora x64 APK on the GHA emulator and collect 0079~0085 probe results.

Emulator: API 34 google_apis x86_64 (started by reactivecircus/android-emulator-runner).
Slot: :env0 (AuroraEnv0Activity), envId env_01JQZPRBANDRD000000000000A, slot 0.
Probe page is served by server.py on the host 127.0.0.1:18079 and reached from the
emulator through `adb reverse tcp:18079 tcp:18079` (http://localhost:18079 = secure context).

fp-verify-8 (build #106, 0088/0089/0090): adds S10-S14 (screen orientation:
portrait-primary/landscape-primary/landscape-secondary on tablet + desktop) and
pass/fail CHECKS for the 11 AOSP desktop font aliases (0088), masked vs unmasked
WebGL vendor (0089) and screen.orientation type/angle vs screen width/height (0090).
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.environ.get("FP_OUT", "/tmp/fp-verify-out")
APK = os.environ.get("FP_APK", "/tmp/fp-apk/aurora-chrome-x64.apk")
APK_TAG = os.environ.get("APK_TAG", "")
PKG = "com.polydact.browser"
ACT = "org.chromium.chrome.browser.aurora.AuroraEnv0Activity"
ENV_ID = "env_01JQZPRBANDRD000000000000A"
FILES = "/data/data/%s/files" % PKG
SEED = hashlib.sha256(b"fp-verify-seed-0079-0085").hexdigest()
RTX = ("ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Laptop GPU (0x000028E0) "
       "Direct3D11 vs_5_0 ps_5_0, D3D11)")
PORT = 18079
URL_BASE = "http://localhost:%d/probe.html" % PORT
WORK = "/tmp/fp-verify-work"
LOG = []


def log(msg):
    line = "[%s] %s" % (time.strftime("%H:%M:%S"), msg)
    print(line, flush=True)
    LOG.append(line)


def adb(*args, timeout=180, check=False):
    p = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise RuntimeError("adb %s rc=%d out=%s err=%s" % (
            " ".join(args[:4]), p.returncode, p.stdout[-400:], p.stderr[-400:]))
    return p


def sh(cmd, timeout=180, check=False):
    return adb("shell", cmd, timeout=timeout, check=check)


def fnv1a(label, seed):
    h = 0xcbf29ce484222325
    for b in (label + "|" + seed).encode():
        h ^= b
        h = (h * 0x100000001b3) & 0xFFFFFFFFFFFFFFFF
    return h


def expected_measure_factor():
    step = fnv1a("canvas:measuretext", SEED) % 1000001
    return step, 1.0 + (step / 1000000.0 - 0.5) * 2e-5


def accept_language_of(tags):
    tags = [t for t in tags if t][:4]
    seen = []

    def append(tok, q, out):
        if tok in seen:
            return q
        seen.append(tok)
        if not out:
            out.append(tok)
            return q
        out.append("%s;q=0.%d" % (tok, q))
        return q - 1 if q > 2 else q

    out = []
    q = 9
    for t in tags:
        q = append(t, q, out)
    for t in tags:
        if "-" in t and t.index("-") > 0:
            q = append(t[:t.index("-")], q, out)
    q = append("en-US", q, out)
    append("en", q, out)
    return ",".join(out)


def build_switches(**k):
    lines = [
        "# Aurora env switches — fp-verify generated",
        "# env_id=%s revision=1" % ENV_ID,
        "",
        "--fingerprint=%s" % SEED,
        "--fingerprint-platform=%s" % k.get("platform", "windows"),
        "--fingerprint-platform-version=%s" % k.get("platform_version", "19.0.0"),
        "--fingerprint-form-factors=%s" % k.get("form_factors", "desktop"),
        "--fingerprint-brand=chrome",
        "--fingerprint-brand-version=%s" % k.get("brand_version", "162.0.8228.27"),
        "--fingerprint-device-model=%s" % k.get("model", "Desktop PC"),
        "--fingerprint-webgl-renderer=%s" % k.get("webgl_renderer", RTX),
        "--fingerprint-screen-width=%d" % k.get("screen_w", 1920),
        "--fingerprint-screen-height=%d" % k.get("screen_h", 1080),
        "--fingerprint-device-scale-factor=%s" % k.get("dpr", "1"),
    ]
    if k.get("orientation"):
        # Aurora(0090): explicit screen.orientation for the renderer.
        lines.append("--fingerprint-screen-orientation=%s" % k["orientation"])
    lines += [
        "--fingerprint-hardware-concurrency=%d" % k.get("cpu", 16),
        "--fingerprint-device-memory=%s" % k.get("memory", "8"),
        "--timezone=%s" % k.get("timezone", "America/Los_Angeles"),
        "--fingerprint-language=%s" % k.get("languages", "en-US,en"),
        "--fingerprint-webrtc-policy=disable_non_proxied_udp",
        "--fingerprint-disable-quic",
        "--fingerprint-media-video-count=%d" % k.get("video", 0),
        "--fingerprint-media-audio-count=%d" % k.get("audio", 1),
        "--fingerprint-media-audio-output-count=%d" % k.get("audio_out", 1),
    ]
    disabled = list(k.get("disable_spoofing", []))
    if k.get("text_metrics", True):
        lines.append("--fingerprinting-canvas-measuretext-noise")
    if k.get("canvas_image", True):
        lines.append("--fingerprinting-canvas-image-data-noise")
    else:
        disabled.append("canvas")
    if k.get("fake_ui"):
        # fp-verify-3: deterministic fallback for post-authorization checks only.
        # Auto-accepts Chrome's site permission prompt; Android runtime permission is
        # still granted via `pm grant`. Does NOT fake or add capture devices.
        lines.append("--use-fake-ui-for-media-stream")
    if k.get("sensors", True):
        lines.append("--fingerprint-sensors")
    else:
        disabled.append("sensors")
    if disabled:
        lines.append("--disable-spoofing=" + ",".join(disabled))
    return "\n".join(lines) + "\n"


MOBILE = dict(platform="android", platform_version="15.0.0", form_factors="mobile",
              webgl_renderer=RTX, cpu=8, memory="8", timezone="America/Los_Angeles",
              languages="en-US,en", video=1, audio=1, audio_out=1)

SCENARIOS = [
    ("S0", dict(), {}),
    ("S1", dict(), {"gum": True, "grant": True}),
    ("S1b", dict(), {"gum": True, "grant": True, "fake_ui": True}),
    ("S2", dict(text_metrics=False), {}),
    ("S3", dict(sensors=False), {}),
    ("S4a", dict(languages="fr-FR,fr,en"), {}),
    ("S4b", dict(languages="zh-CN,zh,en-US,en"), {}),
    ("S5", dict(MOBILE, model="Pixel 8", screen_w=412, screen_h=915, dpr="2.625"), {}),
    ("S6", dict(MOBILE, model="SM-X110", screen_w=800, screen_h=1280, dpr="1.5"), {}),
    ("S7", dict(MOBILE, model="Pixel 7", screen_w=412, screen_h=915, dpr="2.625"), {}),
    ("S8", dict(video=0, audio=0, audio_out=1), {}),
    ("S9", dict(screen_w=2560, screen_h=1440, dpr="1.25"), {}),
    # Aurora(0090): screen orientation scenarios. "orient" = expected
    # [type, angle, screen.width, screen.height].
    ("S10", dict(MOBILE, model="SM-X110", screen_w=1920, screen_h=1200, dpr="1.5", orientation="landscape-primary"),
     {"orient": ["landscape-primary", 90, 1920, 1200]}),
    ("S11", dict(MOBILE, model="SM-X110", screen_w=1200, screen_h=1920, dpr="1.5", orientation="portrait-primary"),
     {"orient": ["portrait-primary", 0, 1200, 1920]}),
    ("S12", dict(MOBILE, model="SM-X110", screen_w=1920, screen_h=1200, dpr="1.5", orientation="landscape-secondary"),
     {"orient": ["landscape-secondary", 270, 1920, 1200]}),
    ("S13", dict(screen_w=1920, screen_h=1080, dpr="1", orientation="landscape-primary"),
     {"orient": ["landscape-primary", 0, 1920, 1080]}),
    ("S14", dict(screen_w=1920, screen_h=1080, dpr="1", orientation="landscape-secondary"),
     {"orient": ["landscape-secondary", 180, 1920, 1080]}),
]

# Aurora(0088): AOSP desktop font aliases whitelisted on Android
# (kernel/patches/0088-aurora-kernel-font-android-aosp-aliases.patch).
AOSP_FONT_ALIASES = [
    "Arial", "Helvetica", "Tahoma", "Verdana", "Times", "Times New Roman",
    "Georgia", "Palatino", "Monaco", "Courier", "Courier New",
]

ALLOW_TEXTS = (
    "Allow while visiting the site", "Allow this time",
    "Allow", "ALLOW", "While using the app", "Only this time",
    "Allow all", "Allow on every visit",
    "\u5141\u8bb8", "\u4ec5\u5728\u4f7f\u7528\u8be5\u5e94\u7528\u65f6\u5141\u8bb8", "\u4ec5\u9650\u8fd9\u4e00\u6b21",
)
# fp-verify-4: system ANR dialog ("Pixel Launcher isn't responding") can sit on top
# of the Chrome window on a loaded runner and hold focus. Dismiss it by tapping Wait.
ANR_BUTTONS = ("Wait", "\u7b49\u5f85", "Close app", "\u5173\u95ed\u5e94\u7528")
ANR_MARK = ("isn't responding", "isn\u2019t responding", "not responding", "keeps stopping", "\u65e0\u54cd\u5e94")
# fp-verify-6: Chrome first-run promos (e.g. "Chrome notifications make things easier"
# with "No thanks"/"Continue") are the top window right after a fresh install and block
# the site permission prompt. Tap the decline button.
FRE_BUTTONS = ("No thanks", "No, thanks", "Not now", "Use without an account", "Skip", "Continue")


def dismiss_anr(max_tries=8):
    """Tap Wait/Close app on a system ANR dialog if one is covering the screen."""
    for _ in range(max_tries):
        try:
            hit = accept_permission()
        except Exception as e:
            return "err:%r" % e
        if hit and (str(hit[0]).startswith("ANR:") or str(hit[0]).startswith("FRE:")):
            log("pre-launch dismiss: tapped %r at (%d,%d) texts=%s" % (hit[0], hit[1], hit[2], json.dumps(hit[3][:6], ensure_ascii=False)))
            time.sleep(1.5)
            continue
        return hit[0] if hit else ""
    return "still-there"


def focused_window():
    w = sh("dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -3").stdout.strip()
    return w.replace("\n", " | ")[:300]


def accept_permission():
    """Dump the current UI and tap an Allow-style button if a permission dialog is up."""
    p = sh("uiautomator dump /sdcard/fp_ui.xml 2>&1; echo '---'; cat /sdcard/fp_ui.xml 2>/dev/null", timeout=45)
    raw = p.stdout or ""
    d = raw.split("---", 1)[1] if "---" in raw else raw
    if not d or "<node" not in d:
        return ("", None, None, ["<dump-empty> " + raw.split("---", 1)[0].strip()[:120]])
    i = d.find("<?xml")
    if i < 0:
        i = d.find("<hierarchy")
    try:
        root = ET.fromstring(d[i:])
    except Exception:
        return ("", None, None, [])
    texts = []
    cand = None
    anr_nodes = {}
    for n in root.iter("node"):
        t = (n.get("text") or "").strip()
        rid = n.get("resource-id") or ""
        if t:
            texts.append(t)
        if t in ANR_BUTTONS and t not in anr_nodes:
            anr_nodes[t] = n
        if cand is None and t in ALLOW_TEXTS:
            cand = (t, n)
        elif cand is None and "permission_allow" in rid:
            cand = (rid, n)
    is_anr = any(any(m in t for m in ANR_MARK) for t in texts)
    if is_anr or ("Wait" in anr_nodes):
        # Prefer "Wait" (keeps launcher alive) over "Close app".
        for bt in ANR_BUTTONS:
            if bt in anr_nodes:
                m2 = re.search(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", anr_nodes[bt].get("bounds") or "")
                if m2:
                    x = (int(m2.group(1)) + int(m2.group(3))) // 2
                    y = (int(m2.group(2)) + int(m2.group(4))) // 2
                    sh("input tap %d %d" % (x, y))
                    return ("ANR:" + bt, x, y, texts)
    for fb in FRE_BUTTONS:
        for n in root.iter("node"):
            if (n.get("text") or "").strip() == fb:
                m3 = re.search(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
                if m3 and fb in ("No thanks", "No, thanks", "Not now", "Use without an account", "Skip", "Continue"):
                    x = (int(m3.group(1)) + int(m3.group(3))) // 2
                    y = (int(m3.group(2)) + int(m3.group(4))) // 2
                    # Only treat as FRE if the screen also shows Chrome-onboarding copy.
                    joined = " ".join(texts).lower()
                    if ("chrome" in joined or "notification" in joined or "sync" in joined or "account" in joined
                            or "\u901a\u77e5" in joined or "\u540c\u6b65" in joined):
                        sh("input tap %d %d" % (x, y))
                        return ("FRE:" + fb, x, y, texts)
    if cand is None:
        return ("", None, None, texts)
    m = re.search(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", cand[1].get("bounds") or "")
    if not m:
        return ("", None, None, texts)
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    sh("input tap %d %d" % (x, y))
    return (cand[0], x, y, texts)


def write_dev(rel_remote, content, uid, mode="600"):
    os.makedirs(WORK, exist_ok=True)
    lp = os.path.join(WORK, "push.tmp")
    with open(lp, "w") as f:
        f.write(content)
    adb("push", lp, "/data/local/tmp/fp_push.tmp", timeout=60, check=True)
    remote_dir = os.path.dirname(rel_remote)
    cmd = ("mkdir -p '%s' && cp /data/local/tmp/fp_push.tmp '%s' && chown %s:%s '%s' && chmod %s '%s'" %
           (remote_dir, rel_remote, uid, uid, rel_remote, mode, rel_remote))
    sh(cmd, check=True)


def wait_boot():
    adb("wait-for-device", timeout=300)
    for _ in range(150):
        try:
            if sh("getprop sys.boot_completed", timeout=30).stdout.strip() == "1":
                break
        except Exception:
            pass
        time.sleep(2)
    else:
        raise RuntimeError("emulator did not finish booting")
    time.sleep(3)
    sh("settings put global window_animation_scale 0")
    sh("settings put global transition_animation_scale 0")
    sh("settings put global animator_duration_scale 0")
    sh("settings put system screen_off_timeout 1800000")
    sh("svc power stayon true")
    # fp-verify-3: keep system ANR/crash dialogs ("Pixel Launcher isn't responding")
    # from covering the Chrome permission dialog on a loaded runner.
    sh("settings put global hide_error_dialogs 1")
    sh("settings put secure anr_show_background 0")
    sh("settings put global show_first_crash_dialog 0")
    log("error dialogs hidden: hide_error_dialogs=" + sh("settings get global hide_error_dialogs").stdout.strip())


def main():
    os.makedirs(OUT, exist_ok=True)
    os.makedirs(WORK, exist_ok=True)
    log("apk=%s tag=%s" % (APK, APK_TAG))
    if not os.path.isfile(APK):
        raise RuntimeError("APK missing: " + APK)
    with open(APK, "rb") as f:
        h = hashlib.sha256()
        while True:
            b = f.read(8 * 1024 * 1024)
            if not b:
                break
            h.update(b)
    log("apk size=%d sha256=%s" % (os.path.getsize(APK), h.hexdigest()))

    srv = subprocess.Popen([sys.executable, os.path.join(HERE, "server.py"), OUT, str(PORT)])
    time.sleep(1)
    try:
        wait_boot()
        adb("root", timeout=60)
        time.sleep(3)
        adb("wait-for-device", timeout=120)
        log("adb root done, whoami=" + sh("id -u").stdout.strip())

        p = adb("install", "-r", "-d", APK, timeout=900)
        log("install rc=%d out=%s err=%s" % (p.returncode, p.stdout.strip()[-200:], p.stderr.strip()[-200:]))
        if "Success" not in (p.stdout + p.stderr):
            raise RuntimeError("install failed")
        uid = ""
        st = sh("stat -c %%u %s" % FILES).stdout.strip()
        if st.isdigit():
            uid = st
        if not uid:
            cand = sh("cmd package list packages -U | grep 'package:%s ' | grep -oE 'uid:[0-9]+'" % PKG).stdout.strip()
            m = re.search(r"uid:(\d+)", cand)
            if m:
                uid = m.group(1)
        if not uid:
            d = sh("dumpsys package %s | grep -m1 -E 'userId=|appId='" % PKG).stdout
            m = re.search(r"(?:userId|appId)=(\d+)", d)
            if m:
                uid = m.group(1)
        if not uid:
            raise RuntimeError("cannot get uid for " + PKG)
        log("app uid=" + uid)
        adb("reverse", "tcp:%d" % PORT, "tcp:%d" % PORT, check=True)
        log("adb reverse set")
        try:
            with open(os.path.join(OUT, "device_prefs_list.txt"), "w") as f:
                f.write(sh("find /data/data/%s -maxdepth 7 \\( -name Preferences -o -name 'Local State' \\) -ls 2>/dev/null | head -40" % PKG, timeout=60).stdout)
        except Exception as e:
            log("prefs list failed %r" % e)
        # fp-verify-3: record the emulator's Android font config to explain which
        # whitelisted Windows family names FontConfig can actually resolve.
        try:
            fx = sh("cat /system/etc/fonts.xml 2>/dev/null || cat /system/etc/fonts.xml", timeout=60).stdout
            with open(os.path.join(OUT, "device_fonts.xml"), "w") as f:
                f.write(fx)
            with open(os.path.join(OUT, "device_fonts_aliases.txt"), "w") as f:
                for line in fx.splitlines():
                    if "<alias" in line or "<family" in line:
                        f.write(line.strip() + "\n")
            with open(os.path.join(OUT, "device_fonts_dir.txt"), "w") as f:
                f.write(sh("ls -l /system/fonts /product/fonts 2>&1", timeout=60).stdout)
            log("device fonts.xml bytes=%d" % len(fx))
        except Exception as e:
            log("device fonts dump failed %r" % e)

        sh("am force-stop " + PKG)
        time.sleep(1)
        sh("pm revoke %s android.permission.CAMERA" % PKG)
        sh("pm revoke %s android.permission.RECORD_AUDIO" % PKG)
        time.sleep(1)

        registry = {
            "version": 1,
            "environments": [{
                "envId": ENV_ID, "name": "fp-verify-slot0", "slot": 0,
                "template": "desktop_emulated", "revision": 1,
                "createdAt": int(time.time() * 1000), "updatedAt": int(time.time() * 1000)
            }],
            "activeEnvId": ENV_ID,
        }
        write_dev(FILES + "/AuroraEnvs/registry.json", json.dumps(registry, indent=1), uid)

        only = [x for x in (os.environ.get("FP_ONLY") or "").split(",") if x]
        scen = [x for x in SCENARIOS if x[0] in only] if only else SCENARIOS
        log("scenarios: " + ",".join(x[0] for x in scen))
        for name, opts, extra in scen:
            run_one(name, opts, extra, uid)

        sh("pm revoke %s android.permission.CAMERA" % PKG)
        sh("pm revoke %s android.permission.RECORD_AUDIO" % PKG)
    finally:
        try:
            srv.terminate()
            srv.wait(timeout=5)
        except Exception:
            pass
        with open(os.path.join(OUT, "driver.log"), "w") as f:
            f.write("\n".join(LOG) + "\n")
        write_summary()


def run_one(name, opts, extra, uid):
    res_path = os.path.join(OUT, name + ".json")
    if os.path.exists(res_path):
        os.remove(res_path)
    log("=== scenario %s opts=%s extra=%s" % (name, opts, extra))
    if extra.get("grant"):
        log("grant: " + sh("pm grant %s android.permission.CAMERA" % PKG).stderr.strip() +
            " " + sh("pm grant %s android.permission.RECORD_AUDIO" % PKG).stderr.strip())
        log("perms: " + sh("dumpsys package %s | grep -E 'android.permission.(CAMERA|RECORD_AUDIO): granted'" % PKG).stdout.strip().replace("\n", " | "))
    elif name in ("S0", "S2"):
        sh("pm revoke %s android.permission.CAMERA" % PKG)
        sh("pm revoke %s android.permission.RECORD_AUDIO" % PKG)

    sh("am force-stop " + PKG)
    time.sleep(1.5)
    dismiss_anr()
    sh("rm -f '%s/aurora/status/%s.json'" % (FILES, ENV_ID))

    opts = dict(opts)
    if extra.get("fake_ui"):
        opts["fake_ui"] = True
    sw = build_switches(**opts)
    with open(os.path.join(OUT, "switches_%s.txt" % name), "w") as f:
        f.write(sw)
    write_dev(FILES + "/AuroraProfiles/%s/aurora-env.switches" % ENV_ID, sw, uid)

    dev_sec = int(sh("date +%s").stdout.strip() or time.time())
    url = URL_BASE + "?name=" + name + ("&gum=1" if extra.get("gum") else "")
    pending = {
        "version": 1, "requestId": "fp-%s-%d" % (name, dev_sec),
        "action": "open", "envId": ENV_ID, "url": url,
        "requestedAt": dev_sec * 1000, "source": "fp_verify",
    }
    write_dev(FILES + "/aurora/pending_env_0.json", json.dumps(pending), uid)
    sh("chown -R %s:%s '%s/AuroraEnvs' '%s/AuroraProfiles/%s' '%s/aurora/pending_env_0.json'" %
       (uid, uid, FILES, FILES, ENV_ID, FILES))

    sh("logcat -c")
    st = sh("am start -W -a android.intent.action.VIEW -d '%s' -n %s/%s -f 0x10000000" % (url, PKG, ACT), timeout=120)
    with open(os.path.join(OUT, "start_%s.txt" % name), "w") as f:
        f.write(st.stdout + "\n--- stderr ---\n" + st.stderr)
    log("am start rc=%d: %s" % (st.returncode, (st.stdout + st.stderr).strip().replace("\n", " | ")[:400]))

    t0 = time.time()
    got = False
    tapped = 0
    shot = False
    last_tap = 0.0
    last_texts = None
    last_focus = None
    while time.time() - t0 < 170:
        if os.path.exists(res_path) and os.path.getsize(res_path) > 100:
            time.sleep(0.5)
            got = True
            break
        elapsed = time.time() - t0
        if extra.get("gum") and time.time() - last_tap > 1.6:
            try:
                hit = accept_permission()
            except Exception as e:
                hit = ("err:%r" % e, None, None, [])
            txt = json.dumps((hit[3] if hit else [])[:12], ensure_ascii=False)
            fw = focused_window()
            if txt != last_texts or fw != last_focus:
                last_texts, last_focus = txt, fw
                log("  poll t=%.1fs focus=%s ui=%s" % (elapsed, fw, txt))
            if hit and hit[1] is not None:
                tapped += 1
                last_tap = time.time()
                try:
                    sp = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=40)
                    if sp.returncode == 0 and len(sp.stdout) > 1000:
                        with open(os.path.join(OUT, "dialog_%s_%d.png" % (name, tapped)), "wb") as f:
                            f.write(sp.stdout)
                except Exception as e:
                    log("dialog screenshot failed %r" % e)
                log("tap#%d button=%r at (%d,%d) t=%.1fs texts=%s focus=%s" % (
                    tapped, hit[0], hit[1], hit[2], elapsed,
                    json.dumps(hit[3][:15], ensure_ascii=False), focused_window()))
                time.sleep(1.0)
                continue
            if elapsed > 5 and not shot:
                shot = True
                try:
                    sp = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=40)
                    if sp.returncode == 0 and len(sp.stdout) > 1000:
                        with open(os.path.join(OUT, "screen_%s.png" % name), "wb") as f:
                            f.write(sp.stdout)
                    log("screenshot bytes=%d ui_texts=%s focus=%s" % (
                        len(sp.stdout), json.dumps((hit[3] if hit else [])[:30], ensure_ascii=False), focused_window()))
                except Exception as e:
                    log("screenshot failed %r" % e)
        time.sleep(1.2)
    log("result %s after %.1fs (taps=%d)" % ("OK" if got else "MISSING", time.time() - t0, tapped))

    try:
        lc = adb("logcat", "-d", "-v", "time", "-t", "4000", timeout=60).stdout
    except Exception as e:
        lc = "logcat failed: %s" % e
    keep = []
    pat = re.compile(r"AuroraChrome|AuroraEnv|FATAL EXCEPTION|Fatal signal|chromium|crbug|fingerprint|Console|BrowserRestart", re.I)
    for line in lc.splitlines():
        if pat.search(line):
            keep.append(line)
    with open(os.path.join(OUT, "logcat_%s.txt" % name), "w") as f:
        f.write("\n".join(keep[-400:]) + "\n")

    sh("am force-stop " + PKG)
    time.sleep(1.5)


def _hget(headers, key):
    for k, v in (headers or {}).items():
        if k.lower() == key.lower():
            return v
    return None


def write_summary():
    summary = {"expected": {}, "scenarios": {}, "checks": {}}
    step, factor = expected_measure_factor()
    summary["expected"]["measuretext_step"] = step
    summary["expected"]["measuretext_factor"] = factor
    summary["expected"]["accept_language"] = {
        "en-US,en": accept_language_of(["en-US", "en"]),
        "fr-FR,fr,en": accept_language_of(["fr-FR", "fr", "en"]),
        "zh-CN,zh,en-US,en": accept_language_of(["zh-CN", "zh", "en-US", "en"]),
    }
    lines = []
    lines.append("# fp-verify 0079~0085 raw digest")
    lines.append("seed=%s" % SEED)
    lines.append("expected measureText step=%d factor=%.10f" % (step, factor))
    lines.append("expected accept-language: %s" % json.dumps(summary["expected"]["accept_language"]))
    for name, opts, extra in SCENARIOS:
        p = os.path.join(OUT, name + ".json")
        if not os.path.isfile(p):
            lines.append("\n[%s] RESULT MISSING" % name)
            summary["scenarios"][name] = {"missing": True}
            continue
        try:
            with open(p) as f:
                r = json.load(f)
        except Exception as e:
            lines.append("\n[%s] RESULT UNREADABLE: %s" % (name, e))
            continue
        b = r.get("basics") or {}
        u = r.get("uach") or {}
        sc = r.get("screen") or {}
        fm = r.get("fonts") or {}
        md = r.get("media") or {}
        en = md.get("enumerate") or {}
        wg = r.get("webgl") or {}
        tm = r.get("textMetrics") or {}
        se = r.get("sensors") or {}
        hev = u.get("hev") or {}
        rh = b.get("requestHeaders") or {}
        entry = {
            "accept_language_header": _hget(rh, "accept-language"),
            "languages": b.get("languages"), "ua": b.get("ua"), "platform": b.get("platform"),
            "uach_model": hev.get("model"), "uach_platform": u.get("platform"),
            "uach_platformVersion": hev.get("platformVersion"), "uach_mobile": u.get("mobile"),
            "uach_uaFullVersion": hev.get("uaFullVersion"), "uach_arch": hev.get("architecture"),
            "uach_bitness": hev.get("bitness"),
            "screen": sc, "perm": r.get("permissions"),
            "media_counts": en.get("counts"), "media_devices": en.get("devices"),
            "gumAudio": md.get("gumAudio"), "gumVideo": md.get("gumVideo"),
            "webgl1": wg.get("webgl"), "webgl2": wg.get("webgl2"),
            "fonts_check": fm.get("check"), "fonts_width": fm.get("width"),
            "fonts_render": fm.get("render"), "fonts_baseline": fm.get("baseline"),
            "text_sum": tm.get("sum"), "text_widths": tm.get("widths"),
            "canvasImageHash": tm.get("canvasImageHash"),
            "sensor_events": se.get("events"), "sensor_generic": se.get("generic"),
            "sensor_supported": se.get("supported"),
            "fonts_fallback": fm.get("fallback"), "fonts_nz": fm.get("nz"),
            "fonts_render_baseline": fm.get("renderBaseline"),
            "fonts_local": fm.get("local"),
            "perms_after_audio": r.get("permissionsAfterAudio"),
            "perms_after_video": r.get("permissionsAfterVideo"),
            "media_devices_after": (md.get("enumerateAfter") or {}).get("devices"),
            "media_devices_final": (md.get("enumerateFinal") or {}).get("devices"),
        }
        summary["scenarios"][name] = entry
        # ---- fp-verify-8 CHECKS (0088/0089/0090) ----
        wchecks = []
        for api in ("webgl1", "webgl2"):
            w = entry.get(api) or {}
            mv, uv = w.get("VENDOR"), w.get("UNMASKED_VENDOR_WEBGL")
            wchecks.append({
                "api": api, "available": bool(w.get("available")),
                "masked_vendor": mv, "unmasked_vendor": uv,
                "masked_renderer": w.get("RENDERER"),
                "unmasked_renderer": w.get("UNMASKED_RENDERER_WEBGL"),
                "vendor_equal": bool(w.get("available")) and mv is not None and mv == uv,
            })
        ocheck = None
        exp = extra.get("orient")
        if exp:
            ocheck = {
                "expect_type": exp[0], "expect_angle": exp[1],
                "expect_width": exp[2], "expect_height": exp[3],
                "got_type": sc.get("orientationType"), "got_angle": sc.get("orientationAngle"),
                "got_width": sc.get("width"), "got_height": sc.get("height"),
                "pass": (sc.get("orientationType") == exp[0] and sc.get("orientationAngle") == exp[1]
                         and sc.get("width") == exp[2] and sc.get("height") == exp[3]),
            }
        fcheck = None
        if opts.get("platform") == "android":
            fb = fm.get("fallback") or {}
            lc = fm.get("local") or {}
            hits = [f for f in AOSP_FONT_ALIASES if isinstance(fb.get(f), dict) and fb[f].get("detected")]
            lhits = [f for f in AOSP_FONT_ALIASES if isinstance(lc.get(f), dict) and lc[f].get("status") == "loaded"]
            fcheck = {
                "detected": hits, "detected_count": len(hits),
                "local_loaded": lhits, "local_loaded_count": len(lhits),
                "pass": len(hits) >= 5,
            }
        summary["checks"][name] = {"webgl": wchecks, "orientation": ocheck, "fonts_0088": fcheck}
        lines.append("\n[%s]" % name)
        lines.append("  accept-language header=%r languages=%r" % (entry["accept_language_header"], entry["languages"]))
        lines.append("  ua=%r" % entry["ua"])
        lines.append("  uach model=%r platform=%r pv=%r mobile=%r full=%r" % (
            entry["uach_model"], entry["uach_platform"], entry["uach_platformVersion"], entry["uach_mobile"], entry["uach_uaFullVersion"]))
        lines.append("  screen=%s" % json.dumps(sc))
        lines.append("  media counts=%s" % json.dumps(entry["media_counts"]))
        lines.append("  media labels=%s" % json.dumps([(d.get("kind"), d.get("label")) for d in (en.get("devices") or [])]))
        if md.get("gumAudio") is not None:
            lines.append("  gumAudio=%s" % json.dumps(md.get("gumAudio"))[:1200])
            lines.append("  gumVideo=%s" % json.dumps(md.get("gumVideo"))[:500])
        lines.append("  webgl1=%s" % json.dumps(wg.get("webgl")))
        lines.append("  webgl2=%s" % json.dumps(wg.get("webgl2")))
        chk = fm.get("check") or {}
        lines.append("  fonts check true=%s" % json.dumps(sorted([k for k, v in chk.items() if v is True])))
        lines.append("  fonts check false=%s" % json.dumps(sorted([k for k, v in chk.items() if v is False])))
        lines.append("  fonts width=%s" % json.dumps(fm.get("width")))
        lines.append("  fonts render=%s" % json.dumps(fm.get("render")))
        lines.append("  fonts baseline=%s" % json.dumps(fm.get("baseline")))
        lines.append("  text sum=%r widths=%s img=%s" % (tm.get("sum"), json.dumps(tm.get("widths")), tm.get("canvasImageHash")))
        lines.append("  sensors events=%s generic=%s" % (json.dumps(se.get("events")), json.dumps(se.get("generic"))))
        fb = fm.get("fallback") or {}
        lines.append("  fonts detected=%s" % json.dumps(sorted([k for k, v in fb.items() if isinstance(v, dict) and v.get("detected")])))
        lines.append("  fonts fallback=%s" % json.dumps(fb))
        lc = fm.get("local") or {}
        lines.append("  fonts local-ok=%s local-err=%s" % (
            json.dumps(sorted([k for k, v in lc.items() if isinstance(v, dict) and v.get("status") == "loaded"])),
            json.dumps(sorted([k for k, v in lc.items() if isinstance(v, dict) and v.get("status") != "loaded"]))))
        lines.append("  fonts render=%s nz=%s renderBaseline=%s" % (json.dumps(fm.get("render")), json.dumps(fm.get("nz")), json.dumps(fm.get("renderBaseline"))))
        lines.append("  CHECKS webgl vendor=%s" % json.dumps(
            [(c["api"], c["masked_vendor"], c["unmasked_vendor"], c["vendor_equal"]) for c in wchecks], ensure_ascii=False))
        lines.append("  CHECKS webgl renderer=%s" % json.dumps(
            [(c["api"], c["masked_renderer"], c["unmasked_renderer"]) for c in wchecks], ensure_ascii=False))
        if ocheck is not None:
            lines.append("  CHECKS orientation %s %s" % ("PASS" if ocheck["pass"] else "FAIL", json.dumps(ocheck, ensure_ascii=False)))
        if fcheck is not None:
            lines.append("  CHECKS fonts_0088 %s detected=%d %s local_loaded=%d %s" % (
                "PASS" if fcheck["pass"] else "FAIL", fcheck["detected_count"], json.dumps(fcheck["detected"]),
                fcheck["local_loaded_count"], json.dumps(fcheck["local_loaded"])))
        if md.get("gumAudio") is not None:
            lines.append("  perms afterAudio=%s afterVideo=%s" % (json.dumps(r.get("permissionsAfterAudio")), json.dumps(r.get("permissionsAfterVideo"))))
            lines.append("  media devices after=%s" % json.dumps([(d.get("kind"), d.get("label"), d.get("deviceIdLen")) for d in ((md.get("enumerateAfter") or {}).get("devices") or [])]))
            lines.append("  media devices final=%s" % json.dumps([(d.get("kind"), d.get("label"), d.get("deviceIdLen")) for d in ((md.get("enumerateFinal") or {}).get("devices") or [])]))
    lines.append("\n===== CHECKS (0088 fonts / 0089 webgl vendor / 0090 orientation) =====")
    all_pass = True
    for name, ch in summary["checks"].items():
        for c in ch["webgl"]:
            st = "PASS" if c["vendor_equal"] else "FAIL"
            all_pass = all_pass and bool(c["vendor_equal"])
            lines.append("CHECK %s webgl_vendor_%s %s masked=%r unmasked=%r" % (name, c["api"], st, c["masked_vendor"], c["unmasked_vendor"]))
        oc = ch.get("orientation")
        if oc is not None:
            st = "PASS" if oc["pass"] else "FAIL"
            all_pass = all_pass and bool(oc["pass"])
            lines.append("CHECK %s orientation %s got=%s/%s %sx%s expect=%s/%s %sx%s" % (
                name, st, oc["got_type"], oc["got_angle"], oc["got_width"], oc["got_height"],
                oc["expect_type"], oc["expect_angle"], oc["expect_width"], oc["expect_height"]))
        fc = ch.get("fonts_0088")
        if fc is not None:
            st = "PASS" if fc["pass"] else "FAIL"
            all_pass = all_pass and bool(fc["pass"])
            lines.append("CHECK %s fonts_0088 %s detected=%d/11 (%s)" % (name, st, fc["detected_count"], ",".join(fc["detected"])))
    summary["checks_all_pass"] = all_pass
    lines.append("CHECKS_ALL_PASS=%s" % ("true" if all_pass else "false"))
    with open(os.path.join(OUT, "summary.json"), "w") as f:
        json.dump(summary, f, indent=1)
    with open(os.path.join(OUT, "verify_summary.txt"), "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines), flush=True)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        log("FATAL: %r" % e)
        try:
            with open(os.path.join(OUT, "driver.log"), "w") as f:
                f.write("\n".join(LOG) + "\n")
            with open(os.path.join(OUT, "verify_summary.txt"), "w") as f:
                f.write("\n".join(LOG) + "\nfatal=%r\n" % e)
        except Exception:
            pass
        raise

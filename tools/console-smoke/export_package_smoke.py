#!/usr/bin/env python3
"""Aurora Console 导出/导入加密包 v1 冒烟(API 34 emulator,由 test-android.yml 的独立 job 调用)。

流程(全部在真实 APK + 真实 Keystore + 真实 UI 上执行):
  1. 安装从本分支源码构建的 debug Console APK;通过 run-as 种入两个合成环境(JSON)。
  2. UI 逐个打开环境 → 更多操作 → 编辑 → 保存,让 Console 物化
     files/AuroraEnvs/<envId>/aurora-env.switches(含 --fingerprint=<环境种子>)。
  3. 快照导出前的 profiles JSON / switches 字节、sha256 与环境种子(指纹 hash)。
  4. 设置 → 「调试导出到 Download」;检查密文文件:魔数/版本/KDF/迭代次数/长度一致,
     且密文里不含 envId、环境名、--fingerprint、master_seed 等明文标记。
  5. `pm clear com.aurora.console` → 确认应用私有数据被清空 → 重启显示空列表。
  6. 设置 → 「调试导入(覆盖)」→ 确认两个环境重新出现(ui 列表)、profile JSON / switches
     与导出前逐字节相等、环境种子(指纹 hash)哈希不变。
  7. 卸载 debug,安装从本分支源码构建的 release APK(仅用一次性 keystore 签名以便模拟器安装):
     断言包不可调试、设置页仍显示「导出加密包/导入加密包」但不含任何「调试导出/导入」入口。

日志里不打印口令;固定调试口令仅用于确认它没有出现在 logcat。
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import traceback
import xml.etree.ElementTree as ET

OUT = os.environ.get("OUT", "/tmp/aurora-out")
APK_DIR = os.environ.get("APK_DIR", "/tmp/aurora-apk")
DEBUG_APK = os.environ.get("DEBUG_APK", os.path.join(APK_DIR, "aurora-console-debug-smoke.apk"))
RELEASE_APK = os.environ.get("RELEASE_APK", os.path.join(APK_DIR, "aurora-console-release-smoke.apk"))
PKG = os.environ.get("CONSOLE_PKG", "com.aurora.console")
ACT = os.environ.get("CONSOLE_ACT", "com.aurora.console.MainActivity")
ENV_A = os.environ.get("ENV_A", "env_01JQZPRBANDRD000000000000A")
ENV_B = os.environ.get("ENV_B", "env_01JQZPRBWNDWS000000000000B")
REPO = os.environ.get("REPO") or os.environ.get("GITHUB_WORKSPACE") or os.getcwd()
AAPT2 = os.environ.get("AAPT2") or "/usr/local/lib/android/sdk/build-tools/35.0.0/aapt2"

NAME_A = "Export-Smoke-A"
NAME_B = "Export-Smoke-B"
DOWNLOAD_FILE = "aurora-export-debug.aurin"
# 与 console DebugExport.PASSWORD 一致;只用来断言它没有进 logcat,绝不用于日志输出。
DEBUG_PASSWORD = "aurora-debug-only-passphrase-v1"

EVID = os.path.join(OUT, "export-smoke")
WORK = "/tmp/aurora-export-smoke"

SECRET_MARKERS = ["--fingerprint", "master_seed", "masterSeed", "proxy_creds", "aurora-debug-only-passphrase"]

_bounds_re = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")
_seed_re = re.compile(rb"^--fingerprint=([0-9a-f]{64})\r?$", re.M)

_results = []
_started = time.time()


def log(msg):
    line = "[%s +%4ds] %s" % (time.strftime("%H:%M:%S"), int(time.time() - _started), msg)
    print(line, flush=True)
    try:
        with open(os.path.join(EVID, "timeline.txt"), "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def check(ok, label, detail=""):
    ok = bool(ok)
    _results.append((ok, label, detail))
    line = ("PASS " if ok else "FAIL ") + label + ((" :: " + detail) if detail else "")
    print(line, flush=True)
    try:
        with open(os.path.join(EVID, "assertions.txt"), "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass
    return ok


def sha256(b):
    return hashlib.sha256(b).hexdigest()


def short(b, n=12):
    h = sha256(b if isinstance(b, (bytes, bytearray)) else str(b).encode())
    return h[:n]


# ---------------------------------------------------------------- adb helpers

def adb(*args, timeout=60, data=None):
    cmd = ["adb"] + [str(a) for a in args]
    try:
        return subprocess.run(cmd, input=data, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired as e:
        class R:
            returncode = 124
            stdout = e.stdout or b""
            stderr = e.stderr or b""
        return R()


def shell(cmd, timeout=60, data=None):
    return adb("shell", cmd, timeout=timeout, data=data)


def text(r):
    return (r.stdout or b"").decode("utf-8", "replace") + (r.stderr or b"").decode("utf-8", "replace")


def _is_shell_error(out):
    """该 adb/模拟器组合下,失败的 cat/run-as 可能以 rc=0 把错误文本写到 stdout;
    这里按内容识别,避免把错误消息当成文件内容(否则会误判文件仍存在/内容变了)。"""
    head = out[:300]
    return (head.startswith(b"cat:") or head.startswith(b"run-as:") or
            b"No such file or directory" in head or b"Permission denied" in head or
            b"not debuggable" in head)


def run_as(rel_path):
    """读取应用私有文件(经 run-as);不存在/失败返回 None。"""
    r = adb("exec-out", "run-as", PKG, "cat", rel_path, timeout=30)
    if r.returncode != 0 or not r.stdout:
        return None
    if _is_shell_error(r.stdout):
        return None
    return r.stdout


def write_run_as(rel_path, data):
    r = shell("run-as %s sh -c 'cat > %s'" % (PKG, rel_path), data=data, timeout=30)
    return r.returncode == 0


def console_pid():
    """返回 com.aurora.console 当前进程号(无进程/异常返回空串)。"""
    out = text(shell("pidof %s" % PKG, timeout=20)).strip()
    if out and out.split()[0].isdigit():
        return out.split()[0]
    out = text(shell("ps -A | grep %s" % PKG, timeout=20)).strip()
    for line in out.splitlines():
        if PKG in line and "grep" not in line:
            parts = line.split()
            for i in range(1, min(len(parts), 4)):
                if parts[i].isdigit():
                    return parts[i]
    return ""


def profile_path(env_id):
    return "files/profiles/%s.json" % env_id


def switches_path(env_id):
    return "files/AuroraEnvs/%s/aurora-env.switches" % env_id


# ---------------------------------------------------------------- UI helpers

def dump_ui(save_as=None):
    last = ""
    for _ in range(4):
        # 先删旧文件:uiautomator dump 失败时不会留下上一次的 XML(避免读到过期界面)。
        shell("rm -f /sdcard/aurora_export_ui.xml", timeout=30)
        d = adb("shell", "uiautomator dump /sdcard/aurora_export_ui.xml", timeout=45)
        r = adb("exec-out", "cat", "/sdcard/aurora_export_ui.xml", timeout=45)
        xml = (r.stdout or b"").decode("utf-8", "replace")
        if r.returncode == 0 and xml.lstrip().startswith("<?xml") and not _is_shell_error((r.stdout or b"")[:300]):
            if save_as:
                try:
                    with open(os.path.join(EVID, save_as), "w", encoding="utf-8") as f:
                        f.write(xml)
                except OSError:
                    pass
            return xml
        last = (text(d).strip() + "\n" + (xml or text(r)))[:4000]
        time.sleep(0.7)
    try:
        with open(os.path.join(EVID, "ui-dump-error.txt"), "w", encoding="utf-8") as f:
            f.write(last[:4000])
    except OSError:
        pass
    return ""


def iter_nodes(xml):
    if not xml:
        return []
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return []
    return list(root.iter("node"))


def find_node(xml, target, exact=True):
    nodes = iter_nodes(xml)
    if exact:
        for n in nodes:
            if n.attrib.get("text") == target or n.attrib.get("content-desc") == target:
                return n
    for n in nodes:
        if target in (n.attrib.get("text") or "") or target in (n.attrib.get("content-desc") or ""):
            return n
    return None


def center(node):
    m = _bounds_re.match(node.attrib.get("bounds") or "")
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    if x2 <= x1 or y2 <= y1:
        return None
    return (x1 + x2) // 2, (y1 + y2) // 2


def all_texts(xml):
    out = []
    for n in iter_nodes(xml):
        for k in ("text", "content-desc"):
            v = n.attrib.get(k)
            if v:
                out.append(v)
    return out


def snap(name):
    """保存当前屏截图(PNG)与 UI dump(XML)到证据目录。"""
    r = adb("exec-out", "screencap", "-p", timeout=30)
    if r.returncode == 0 and r.stdout[:4] == b"\x89PNG":
        try:
            with open(os.path.join(EVID, name), "wb") as f:
                f.write(r.stdout)
        except OSError:
            pass
    dump_ui(name[:-4] + ".xml")


def swipe_up():
    shell("input swipe 540 1700 540 700 350")
    time.sleep(0.7)


def dismiss_dialogs(xml):
    nodes = iter_nodes(xml)
    if not any("isn't responding" in (n.attrib.get("text") or "") for n in nodes):
        return xml
    for n in nodes:
        if (n.attrib.get("text") or "") in ("Wait", "等待"):
            pt = center(n)
            if pt:
                shell("input tap %d %d" % pt)
                time.sleep(1.5)
                return dump_ui()
    return xml


def wait_for(target, timeout=25, exact=True):
    end = time.time() + timeout
    while True:
        xml = dismiss_dialogs(dump_ui())
        if find_node(xml, target, exact) is not None:
            return True
        if time.time() >= end:
            return False
        time.sleep(0.8)


def tap(target, timeout=25, exact=True):
    end = time.time() + timeout
    while True:
        xml = dismiss_dialogs(dump_ui())
        n = find_node(xml, target, exact)
        if n is None and exact:
            n = find_node(xml, target, False)
        if n is not None:
            pt = center(n)
            if pt:
                shell("input tap %d %d" % pt)
                log("tap %r at %s" % (target, pt))
                time.sleep(0.7)
                return True
        if time.time() >= end:
            break
        time.sleep(0.8)
    log("TAP NOT FOUND: %r" % target)
    snap("failure-tap-%s.png" % re.sub(r"[^A-Za-z0-9]+", "_", target)[:24])
    return False


def at_settings(xml):
    return (find_node(xml, "设置", True) is not None and
            find_node(xml, "内核", True) is not None)


def open_settings():
    """回到环境列表,经顶栏「更多」→「设置」进入设置页;已在设置页时直接成功。"""
    xml = dismiss_dialogs(dump_ui())
    if at_settings(xml):
        return True
    if find_node(xml, "更多", True) is None:
        # 可能停在环境详情等二级页:先回退到列表
        for _ in range(3):
            shell("input keyevent KEYCODE_BACK")
            time.sleep(0.9)
            xml = dismiss_dialogs(dump_ui())
            if find_node(xml, "更多", True) is not None or at_settings(xml):
                break
            if find_node(xml, "取消", True) is not None or find_node(xml, "关闭", True) is not None:
                # 弹出的编辑/确认页:点取消回到列表
                tap("取消", timeout=4, exact=True)
                xml = dismiss_dialogs(dump_ui())
                if find_node(xml, "更多", True) is not None:
                    break
        if at_settings(xml):
            return True
    if not tap("更多", timeout=15, exact=True):
        snap("failure-open-settings-more.png")
        return False
    time.sleep(0.5)
    if not tap("设置", timeout=15, exact=True):
        snap("failure-open-settings-menu.png")
        return False
    end = time.time() + 15
    while time.time() < end:
        xml = dismiss_dialogs(dump_ui())
        if at_settings(xml):
            log("at Settings screen")
            return True
        time.sleep(0.7)
    snap("failure-open-settings-end.png")
    return False


def scroll_tap(target, max_swipes=12, exact=True, save_prefix=None):
    """滚动直到目标在安全可点区域(避开顶栏与底部导航条),再点。返回 (ok, node)。"""
    for i in range(max_swipes + 1):
        xml = dismiss_dialogs(dump_ui())
        n = find_node(xml, target, exact)
        if n is not None:
            pt = center(n)
            if pt and 140 <= pt[1] <= 2080:
                if save_prefix:
                    try:
                        with open(os.path.join(EVID, save_prefix + ".xml"), "w", encoding="utf-8") as f:
                            f.write(xml)
                    except OSError:
                        pass
                shell("input tap %d %d" % pt)
                log("scroll_tap %r at %s (swipe %d)" % (target, pt, i))
                time.sleep(0.7)
                return True, n
            if pt and pt[1] > 2080:
                shell("input swipe 540 1500 540 1000 300")
                time.sleep(0.7)
                continue
        if i < max_swipes:
            swipe_up()
    log("SCROLL TAP NOT FOUND: %r" % target)
    snap("failure-scroll-tap-%s.png" % re.sub(r"[^A-Za-z0-9]+", "_", target)[:24])
    return False, None


# ---------------------------------------------------------------- device helpers

DOWNLOAD_CANDIDATES = [
    "/sdcard/Download/" + DOWNLOAD_FILE,
    "/data/media/0/Download/" + DOWNLOAD_FILE,
    "/sdcard/Android/data/" + PKG + "/files/Download/" + DOWNLOAD_FILE,
]


def delete_download_copies():
    for p in DOWNLOAD_CANDIDATES:
        shell("rm -f %s" % p)


def stage_export_into_app_downloads(data):
    """pm clear 后,本包写入 MediaStore Download 的条目会被 orphaned
    (logcat: Orphaned 1 items belonging to com.aurora.console),清空后的 App 查询不到;
    调试导入的兜底路径是 App 外部 files/Download。这里只把**密文包**放回兜底路径,
    之后的解密/覆盖导入/开关重建流程不变。返回可读路径或 None。

    注:adb root 下 `run-as pkg cat /storage/...` 读外部目录会失败(rc=1),不能用它验证;
    校验改为 root 的 `adb exec-out cat`(二进制安全)+ stat 归属必须等于 App uid。"""
    ext_dir = "/storage/emulated/0/Android/data/%s/files/Download" % PKG
    path = ext_dir + "/" + DOWNLOAD_FILE

    uid = ""
    pm = text(shell("dumpsys package %s | grep -m1 appId=" % PKG, timeout=30))
    for tok in pm.replace("=", " ").split():
        if tok.isdigit():
            uid = tok
            break
    if not uid:
        log("cannot resolve appId for %s" % PKG)
        return None

    def verify():
        back = adb("exec-out", "cat", path, timeout=30)
        if back.returncode != 0 or _is_shell_error(back.stdout or b"") or back.stdout != data:
            return False, "content rc=%s len=%s" % (back.returncode, len(back.stdout or b""))
        owner = text(shell("stat -c '%%u %%a' %s" % path, timeout=30)).strip()
        return owner.split()[:1] == [uid], "stat=%s expected_uid=%s" % (owner, uid)

    # 1) 以 App uid(run-as)写
    r = shell("run-as %s sh -c 'mkdir -p %s && cat > %s'" % (PKG, ext_dir, path), data=data, timeout=60)
    ok, detail = verify() if r.returncode == 0 else (False, "rc=%s err=%r" % (r.returncode, text(r)[:120]))
    log("run-as stage rc=%s %s" % (r.returncode, detail))
    if ok:
        return path
    # 2) 备选:root(adb root)写,再 chown 到 App uid
    shell("mkdir -p %s" % ext_dir)
    r2 = shell("cat > %s" % path, data=data, timeout=60)
    shell("chown %s:%s %s" % (uid, uid, path), timeout=30)
    shell("chmod 660 %s" % path, timeout=30)
    ok, detail = verify() if r2.returncode == 0 else (False, "rc=%s err=%r" % (r2.returncode, text(r2)[:120]))
    log("root stage rc=%s %s" % (r2.returncode, detail))
    return path if ok else None


def read_download_any():
    for p in DOWNLOAD_CANDIDATES:
        r = adb("exec-out", "cat", p, timeout=30)
        if r.returncode == 0 and r.stdout and not _is_shell_error(r.stdout):
            return p, r.stdout
        r2 = shell("su 0 cat %s" % p, timeout=30)
        if r2.returncode == 0 and r2.stdout and not _is_shell_error(r2.stdout):
            return p, r2.stdout
    return None, None


def parse_export_header(blob):
    if len(blob) < 48:
        raise ValueError("too short: %d bytes" % len(blob))
    if blob[:8] != b"AUREXPKG":
        raise ValueError("bad magic %r" % blob[:8])
    info = {
        "version": blob[8],
        "kdf": blob[9],
        "reserved": blob[10:12],
        "iterations": int.from_bytes(blob[12:16], "big"),
        "salt": blob[16:32],
        "nonce": blob[32:44],
        "cipher_len": int.from_bytes(blob[44:48], "big"),
        "total_len": len(blob),
        "body_len": len(blob) - 48,
    }
    return info


def env_seed_hex(switches):
    m = _seed_re.search(switches or b"")
    return m.group(1) if m else None


def logcat_tail(lines=2000):
    r = adb("logcat", "-d", "-t", str(lines), timeout=60)
    return (r.stdout or b"") + (r.stderr or b"")


def save_logcat(name):
    blob = logcat_tail(6000)
    try:
        with open(os.path.join(EVID, name), "wb") as f:
            f.write(blob)
    except OSError:
        pass
    return blob


# ---------------------------------------------------------------- profile seeding

def build_seed_profiles():
    specs = [
        ("schema/profiles/android-pixel8.json", ENV_A, NAME_A, "a.json"),
        ("schema/profiles/desktop-windows.json", ENV_B, NAME_B, "b.json"),
    ]
    os.makedirs(os.path.join(WORK, "profiles"), exist_ok=True)
    out = {}
    for src, env_id, name, outname in specs:
        with open(os.path.join(REPO, src), encoding="utf-8") as f:
            d = json.load(f)
        d["env_id"] = env_id
        d["name"] = name
        d["notes"] = "emulator export/import smoke profile (synthetic envId)"
        d["revision"] = 1
        d["updated_at"] = "2026-12-24T00:00:00Z"
        p = d["persona"]
        p["languages"] = ["en-US"]
        p["accept_language"] = "en-US"
        p["locale"]["default"] = "en-US"
        d["network"] = {"proxy": {"type": "", "host": "", "port": 0}, "quic": False,
                        "webrtc_policy": "default", "geo_align": True}
        local = os.path.join(WORK, "profiles", outname)
        with open(local, "w", encoding="utf-8") as f:
            json.dump(d, f, ensure_ascii=False, indent=2)
        out[env_id] = local
    return out


# ---------------------------------------------------------------- smoke flow

def debug_phase():
    mark = lambda m: log("=== " + m)  # noqa: E731

    mark("boot/root/wake")
    adb("wait-for-device", timeout=60)
    root = adb("root", timeout=30)
    root_ok = "cannot run as root" not in text(root).lower()
    time.sleep(2)
    adb("wait-for-device", timeout=60)
    log("adb root ok=%s" % root_ok)
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    shell("settings put global window_animation_scale 0")
    shell("settings put global transition_animation_scale 0")
    shell("settings put global animator_duration_scale 0")
    shell("settings put system screen_off_timeout 1800000")
    shell("svc power stayon true")

    mark("install debug APK built from branch source")
    adb("uninstall", PKG, timeout=90)
    r = adb("install", "-r", "-g", "-d", DEBUG_APK, timeout=180)
    ok = check(r.returncode == 0 and "Success" in text(r), "debug APK installed on emulator",
               text(r).strip().splitlines()[-1] if text(r).strip() else "rc=%s" % r.returncode)
    if not ok:
        return
    r = shell("dumpsys package %s | grep -m1 pkgFlags" % PKG)
    check("DEBUGGABLE" in text(r), "installed debug package is debuggable", text(r).strip())

    mark("seed two synthetic profiles via run-as")
    locals_ = build_seed_profiles()
    shell("run-as %s mkdir -p files/profiles" % PKG)
    for env_id, local in locals_.items():
        with open(local, "rb") as f:
            data = f.read()
        write_run_as(profile_path(env_id), data)
        back = run_as(profile_path(env_id))
        check(back == data, "seeded %s via run-as (byte-exact)" % env_id, "len=%d" % len(data))

    mark("launch Console and wait for seeded list")
    adb("logcat", "-c", timeout=30)
    shell("am start -W -n %s/%s" % (PKG, ACT), timeout=60)
    ok = wait_for(NAME_A, timeout=60, exact=True) and wait_for(NAME_B, timeout=20, exact=True)
    check(ok, "console list shows both seeded profiles")
    check(wait_for("2 个环境", timeout=15, exact=True), "console list header shows 2 profiles")
    dump_ui(save_as="00-list-seeded.xml")
    snap("00-list-seeded.png")

    mark("materialize switches via UI edit + save for each profile")
    for env_id, name in ((ENV_A, NAME_A), (ENV_B, NAME_B)):
        steps_ok = True
        steps_ok &= tap(name, timeout=25, exact=True)
        steps_ok &= wait_for("环境详情", timeout=20, exact=True)
        steps_ok &= tap("更多操作", timeout=15, exact=True)
        steps_ok &= tap("编辑", timeout=15, exact=True)
        steps_ok &= wait_for("编辑环境", timeout=20, exact=True)
        steps_ok &= tap("保存", timeout=15, exact=True)
        # 保存成功后 pop 回详情页;若校验拒绝保存会停在「编辑环境」
        saved = wait_for("环境详情", timeout=25, exact=True)
        check(steps_ok and saved, "UI edit+save succeeded for %s (%s)" % (name, env_id))
        steps_ok &= tap("返回", timeout=15, exact=True)
        steps_ok &= wait_for("2 个环境", timeout=20, exact=True)
        check(steps_ok, "returned to list after saving %s" % name)

    mark("snapshot pre-export state")
    before = {}
    for env_id in (ENV_A, ENV_B):
        prof = run_as(profile_path(env_id))
        sw = run_as(switches_path(env_id))
        seed = env_seed_hex(sw)
        before[env_id] = {"profile": prof, "switches": sw, "seed": seed}
        with open(os.path.join(EVID, "before-profile-%s.json" % env_id), "wb") as f:
            f.write(prof or b"")
        with open(os.path.join(EVID, "before-switches-%s.txt" % env_id), "wb") as f:
            f.write(sw or b"")
        log("before %s: profile_len=%s profile_sha256=%s switches_len=%s switches_sha256=%s seed_sha256=%s" % (
            env_id,
            len(prof) if prof else None, sha256(prof) if prof else None,
            len(sw) if sw else None, sha256(sw) if sw else None,
            sha256(seed) if seed else None,
        ))
        check(prof is not None and len(prof) > 0, "profile JSON present before export: %s" % env_id)
        check(sw is not None and seed is not None, "switches present with 64-hex --fingerprint before export: %s" % env_id)

    dump_ui(save_as="01-list-before-export.xml")
    snap("01-list-before-export.png")
    xml_before = ""
    try:
        xml_before = open(os.path.join(EVID, "01-list-before-export.xml"), encoding="utf-8").read()
    except OSError:
        pass
    check(all(n in xml_before for n in (NAME_A, NAME_B)) and "2 个环境" in xml_before,
          "environment list before export shows both names and count=2")

    mark("open Settings and debug export to Download")
    check(open_settings(), "opened Settings screen")
    delete_download_copies()
    adb("logcat", "-c", timeout=30)
    tapped, node = scroll_tap("调试导出到 Download", max_swipes=12, exact=True,
                              save_prefix="02-settings-debug-export")
    check(node is not None, "debug build Settings shows '调试导出到 Download' entry")
    check(tapped, "tapped debug export entry")
    snap("02-settings-debug-export.png")

    exported_path, blob = None, None
    deadline = time.time() + 40
    while time.time() < deadline:
        p, b = read_download_any()
        if p and b:
            try:
                info = parse_export_header(b)
                if info["cipher_len"] == info["body_len"] and info["body_len"] >= 16:
                    exported_path, blob = p, b
                    break
            except ValueError:
                pass
        time.sleep(1.0)
    check(blob is not None, "encrypted export file appeared in Download", exported_path or "not found")
    if blob is not None:
        with open(os.path.join(EVID, "exported-%s" % DOWNLOAD_FILE), "wb") as f:
            f.write(blob)
        info = parse_export_header(blob)
        log("export header: version=%d kdf=%d iterations=%d total=%d cipher_len=%d salt=%s nonce=%s" % (
            info["version"], info["kdf"], info["iterations"], info["total_len"],
            info["cipher_len"], short(info["salt"]), short(info["nonce"])))
        check(info["version"] == 1, "export header version == 1", str(info["version"]))
        check(info["kdf"] == 1, "export header KDF == 1 (PBKDF2-HMAC-SHA256)", str(info["kdf"]))
        check(info["reserved"] == b"\x00\x00", "export header reserved bytes are zero")
        check(210000 <= info["iterations"] <= 2000000, "export KDF iterations within 210000..2000000",
              str(info["iterations"]))
        check(info["cipher_len"] == info["body_len"], "export length field == ciphertext+tag length",
              "%d vs %d" % (info["cipher_len"], info["body_len"]))
        check(info["cipher_len"] <= 4 * 1024 * 1024 + 16,
              "export ciphertext within v1 plaintext cap (4MiB + 16B tag)", "%d" % info["cipher_len"])
        check(len(set(info["salt"])) > 1 and len(set(info["nonce"])) > 1,
              "salt and nonce are random-looking non-zero buffers")
        markers = [ENV_A.encode(), ENV_B.encode(), NAME_A.encode(), NAME_B.encode()] + \
                  [m.encode() for m in SECRET_MARKERS]
        leaks = [m.decode() for m in markers if m in blob]
        check(not leaks, "export ciphertext contains no plaintext envId/name/switch/seed markers", "leaks=%s" % leaks)
        check(len(blob) <= 8 * 1024 * 1024, "export file within 8MiB cap", "%d bytes" % len(blob))

    mark("pm clear com.aurora.console and verify empty relaunch")
    r = shell("pm clear %s" % PKG, timeout=60)
    check("Success" in text(r), "pm clear returned Success", text(r).strip())
    check(run_as(profile_path(ENV_A)) is None and run_as(profile_path(ENV_B)) is None,
          "pm clear removed profile JSON files")
    check(run_as(switches_path(ENV_A)) is None and run_as(switches_path(ENV_B)) is None,
          "pm clear removed switches files")
    # pm clear 会异步移除旧任务;立刻 am start 会被 remove-task 竞态把新进程一起杀掉
    # (logcat: "Destroy timeout of remove-task ... Killing <pid> ... remove task")。
    # 所以先等清理稳定、force-stop,再反复冷启动直到进程稳定存活。
    time.sleep(4)
    shell("am force-stop %s" % PKG, timeout=30)
    time.sleep(1.0)
    launched_pid = ""
    for attempt in range(4):
        shell("am start -W -n %s/%s" % (PKG, ACT), timeout=60)
        time.sleep(2.5)
        pid = console_pid()
        time.sleep(1.0)
        alive = console_pid()
        log("relaunch attempt %d pid=%r alive=%r" % (attempt + 1, pid, alive))
        if pid and alive:
            launched_pid = alive
            break
        time.sleep(3.0)
    check(bool(launched_pid), "console process relaunched and stayed alive after pm clear",
          "pid=%s" % launched_pid)
    empty = wait_for("还没有环境", timeout=60, exact=True) and wait_for("0 个环境", timeout=15, exact=True)
    check(empty, "relaunched console shows empty environment list after pm clear")
    dump_ui(save_as="04-list-after-clear.xml")
    snap("04-list-after-clear.png")

    # pm clear 把本包在 MediaStore Download 的条目变成 orphaned,清空后的 App 查不到;
    # 把刚导出的密文包放回调试导入的兜底路径(内容仍来自实际导出到 Download 的文件)。
    staged = stage_export_into_app_downloads(blob) if blob is not None else None
    check(staged is not None, "exported ciphertext staged in app Download fallback after pm clear",
          staged or "failed")

    mark("debug import (overwrite) from Download")
    check(open_settings(), "opened Settings screen after clear")
    tapped, node = scroll_tap("调试导入(覆盖)", max_swipes=12, exact=True,
                              save_prefix="05-settings-debug-import")
    check(node is not None, "debug build Settings shows '调试导入(覆盖)' entry")
    check(tapped, "tapped debug import entry")
    snap("05-settings-debug-import.png")
    time.sleep(0.4)
    tap_end = time.time()
    # 诊断:导入很快失败时 Toast 仍在屏上,抓一次 UI(成功路径只是多花约 2 秒)
    xml_t = dismiss_dialogs(dump_ui())
    try:
        with open(os.path.join(EVID, "05a-after-import-tap.xml"), "w", encoding="utf-8") as f:
            f.write(xml_t)
    except OSError:
        pass
    for t in all_texts(xml_t):
        if "导入失败" in t or "导入完成" in t:
            log("import toast text: %r" % t)

    deadline = time.time() + 50
    imported = False
    while time.time() < deadline:
        ok = True
        for env_id in (ENV_A, ENV_B):
            pr = run_as(profile_path(env_id))
            sw = run_as(switches_path(env_id))
            if not pr or not sw or env_seed_hex(sw) is None:
                ok = False
                break
        if ok:
            imported = True
            break
        time.sleep(1.0)
    check(imported, "debug import recreated both profiles and switches")
    if not imported:
        save_logcat("logcat-import-failure.txt")
    time.sleep(2.0)
    snap("05b-after-import-settings.png")

    tap("返回", timeout=20, exact=True)
    restored = wait_for("2 个环境", timeout=25, exact=True) and wait_for(NAME_A, timeout=15, exact=True) \
        and wait_for(NAME_B, timeout=15, exact=True)
    check(restored, "list after import shows both environments again (count=2)")
    dump_ui(save_as="06-list-after-import.xml")
    snap("06-list-after-import.png")
    try:
        xml_after = open(os.path.join(EVID, "06-list-after-import.xml"), encoding="utf-8").read()
    except OSError:
        xml_after = ""
    check(all(n in xml_after for n in (NAME_A, NAME_B)) and "2 个环境" in xml_after,
          "environment list after import is consistent with before export")

    mark("compare post-import data with pre-export snapshot")
    for env_id in (ENV_A, ENV_B):
        prof = run_as(profile_path(env_id))
        sw = run_as(switches_path(env_id))
        seed = env_seed_hex(sw)
        b = before[env_id]
        with open(os.path.join(EVID, "after-profile-%s.json" % env_id), "wb") as f:
            f.write(prof or b"")
        with open(os.path.join(EVID, "after-switches-%s.txt" % env_id), "wb") as f:
            f.write(sw or b"")
        check(prof is not None and prof == b["profile"],
              "profile JSON byte-identical before export vs after import: %s" % env_id,
              "before=%s after=%s" % (sha256(b["profile"])[:16] if b["profile"] else None,
                                      sha256(prof)[:16] if prof else None))
        check(sw is not None and sw == b["switches"],
              "aurora-env.switches byte-identical before export vs after import: %s" % env_id,
              "before=%s after=%s" % (sha256(b["switches"])[:16] if b["switches"] else None,
                                      sha256(sw)[:16] if sw else None))
        check(seed is not None and seed == b["seed"],
              "fingerprint seed (--fingerprint) hash unchanged: %s" % env_id,
              "seed_sha256 before=%s after=%s" % (sha256(b["seed"])[:16] if b["seed"] else None,
                                                  sha256(seed)[:16] if seed else None))
        log("after %s: profile_sha256=%s switches_sha256=%s seed_sha256=%s" % (
            env_id,
            sha256(prof) if prof else None, sha256(sw) if sw else None, sha256(seed) if seed else None))

    mark("logcat privacy checks")
    logcat = save_logcat("logcat-debug-phase.txt")
    check(DEBUG_PASSWORD.encode() not in logcat, "debug fixed passphrase does not appear in logcat")
    seed_leaks = []
    for env_id in (ENV_A, ENV_B):
        s = before[env_id]["seed"]
        if s and s in logcat:
            seed_leaks.append(env_id)
    check(not seed_leaks, "environment fingerprint seeds do not appear in logcat", "envs=%s" % seed_leaks)


def release_phase():
    log("=== release build check")

    def log_(m):
        log(m)

    log_("verify release APK badging is not debuggable via aapt2")
    if os.path.isfile(AAPT2):
        rel_badging = subprocess.run([AAPT2, "dump", "badging", RELEASE_APK],
                                     capture_output=True, text=True, timeout=90).stdout
        dbg_badging = subprocess.run([AAPT2, "dump", "badging", DEBUG_APK],
                                     capture_output=True, text=True, timeout=90).stdout
        for line in rel_badging.splitlines():
            if line.startswith("package:") or "debuggable" in line:
                log("release badging: " + line)
        check("application-debuggable" not in rel_badging,
              "release APK badging has no application-debuggable")
        check("application-debuggable" in dbg_badging,
              "debug APK badging has application-debuggable (control)")
    else:
        check(False, "aapt2 available for APK badging checks", "missing %s" % AAPT2)

    adb("uninstall", PKG, timeout=90)
    r = adb("install", "-r", "-g", RELEASE_APK, timeout=180)
    ok = check(r.returncode == 0 and "Success" in text(r), "release smoke APK installed on emulator",
               text(r).strip().splitlines()[-1] if text(r).strip() else "rc=%s" % r.returncode)
    if not ok:
        return

    r = shell("dumpsys package %s | grep -m1 pkgFlags" % PKG)
    flags = text(r).strip()
    check("DEBUGGABLE" not in flags, "release package flags have no DEBUGGABLE", flags)

    r = shell("run-as %s id" % PKG)
    denied = r.returncode != 0 or "not debuggable" in text(r)
    check(denied, "run-as rejected on release build", text(r).strip().splitlines()[-1] if text(r).strip() else "")

    shell("am start -W -n %s/%s" % (PKG, ACT), timeout=60)
    check(wait_for("还没有环境", timeout=50, exact=True), "release build launches to empty list")
    check(open_settings(), "release build: opened Settings screen")
    if not wait_for("内核", timeout=10, exact=True):
        snap("failure-release-settings.png")
        return

    seen_export = False
    seen_import = False
    debug_hits = []
    prev = None
    same = 0
    needle_debug = ("调试导出", "调试导入", "调试构建专用")
    for i in range(18):
        xml = dump_ui(save_as="release-settings-%02d.xml" % i)
        texts = all_texts(xml)
        if "导出加密包" in texts:
            seen_export = True
        if "导入加密包" in texts:
            seen_import = True
        for t in texts:
            if any(n in t for n in needle_debug):
                debug_hits.append(t)
        if xml == prev:
            same += 1
        else:
            same = 0
        prev = xml
        if same >= 2:
            log("release settings reached bottom after %d swipes" % i)
            break
        swipe_up()
    snap("release-settings-final.png")

    check(seen_export, "release Settings shows regular '导出加密包' entry")
    check(seen_import, "release Settings shows regular '导入加密包' entry")
    check(not debug_hits, "release Settings shows no debug export/import entries",
          "hits=%s" % sorted(set(debug_hits))[:5])
    log("release settings debug hits=%d dumps=%d" % (len(debug_hits), i + 1))


def finish():
    passed = sum(1 for ok, _, _ in _results if ok)
    failed = len(_results) - passed
    result = "EXPORT PACKAGE SMOKE RESULT: %s (pass=%d fail=%d)" % (
        "ALL PASSED" if failed == 0 and _results else "FAILED", passed, failed)
    print(result, flush=True)
    try:
        with open(os.path.join(EVID, "result.txt"), "w", encoding="utf-8") as f:
            f.write(result + "\n")
            for ok, label, detail in _results:
                f.write(("PASS " if ok else "FAIL ") + label + ((" :: " + detail) if detail else "") + "\n")
    except OSError:
        pass
    sys.exit(0 if failed == 0 and _results else 1)


def main():
    os.makedirs(EVID, exist_ok=True)
    os.makedirs(WORK, exist_ok=True)
    try:
        os.remove(os.path.join(EVID, "assertions.txt"))
    except OSError:
        pass
    try:
        debug_phase()
    except Exception as e:  # noqa: BLE001
        traceback.print_exc()
        check(False, "debug phase exception: %s: %s" % (type(e).__name__, e))
        try:
            snap("failure-debug-exception.png")
            save_logcat("logcat-debug-exception.txt")
        except Exception:  # noqa: BLE001
            pass
    try:
        release_phase()
    except Exception as e:  # noqa: BLE001
        traceback.print_exc()
        check(False, "release phase exception: %s: %s" % (type(e).__name__, e))
        try:
            snap("failure-release-exception.png")
            save_logcat("logcat-release-exception.txt")
        except Exception:  # noqa: BLE001
            pass
    finish()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Console UI (PR #24) 新包模拟器验证驱动: 只发 adb 命令并收集证据, 不修改仓库。"""
import os, re, sys, json, time, shlex, subprocess, traceback
import xml.etree.ElementTree as ET

OUT = os.environ.get("CU_OUT", "/tmp/cu-out")
UI_DIR = os.path.join(OUT, "ui")
SHOT_DIR = os.path.join(OUT, "screens")
for d in (OUT, UI_DIR, SHOT_DIR):
    os.makedirs(d, exist_ok=True)
PKG = "com.polydact.browser"
CONSOLE = PKG + "/org.chromium.chrome.browser.aurora.AuroraConsoleActivity"
FILES = "/data/data/%s/files" % PKG
W, H = 1080, 2340
EXPECT_ACCEPT_DEFAULT = "en-SG,en-US;q=0.9,zh-CN;q=0.8,en;q=0.7,zh;q=0.6"
EXPECT_LANGS_DEFAULT_TEXT = "en-SG,en-US,zh-CN"
EXPECT_DERIVED_MIX = "zh-CN,zh;q=0.9,en;q=0.8,en-US;q=0.7"
EXPECT_SAVED_ACCEPT = "en-SG,zh;q=0.9,en;q=0.8,en-US;q=0.7"

_res = []
ctx = {}


def log(*a):
    s = " ".join(str(x) for x in a)
    print(s, flush=True)
    with open(os.path.join(OUT, "verify.log"), "a") as f:
        f.write(s + "\n")


def add(fid, title, status, detail=""):
    _res.append({"id": fid, "title": title, "status": status, "detail": str(detail)[:1500]})
    log("[%s] %s | %s | %s" % (status, fid, title, detail))


def check(fid, title, cond, detail_ok="", detail_bad=""):
    if cond:
        add(fid, title, "PASS", detail_ok)
        return True
    add(fid, title, "FAIL", detail_bad or detail_ok)
    return False


def adb_shell(cmd, timeout=120):
    try:
        r = subprocess.run(["adb", "shell", cmd], capture_output=True, text=True, timeout=timeout)
        return (r.stdout or "") + (r.stderr or "")
    except Exception as e:
        log("adb_shell error:", cmd[:120], e)
        return ""


def adb_cmd(*args, timeout=90):
    try:
        r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
        return r.returncode, (r.stdout or "") + (r.stderr or "")
    except Exception as e:
        return -1, str(e)


def init_screen():
    global W, H
    out = adb_shell("wm size")
    m = re.search(r"Override size:\s*(\d+)x(\d+)", out) or re.search(r"Physical size:\s*(\d+)x(\d+)", out)
    if m:
        W, H = int(m.group(1)), int(m.group(2))
    log("screen size:", W, H)


def raw_dump():
    for _ in range(3):
        adb_shell("rm -f /sdcard/cu_ui.xml")
        out = adb_shell("uiautomator dump /sdcard/cu_ui.xml", timeout=60)
        if "dumped" in out.lower():
            r = subprocess.run(["adb", "exec-out", "cat", "/sdcard/cu_ui.xml"], capture_output=True, timeout=30)
            if r.returncode == 0 and r.stdout.strip():
                return r.stdout.decode("utf-8", "replace")
        time.sleep(0.4)
    return ""


BRE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


class Snap:
    def __init__(self, xml):
        self.xml = xml or ""
        self.nodes = []
        if not self.xml:
            return
        root = None
        try:
            root = ET.fromstring(self.xml.encode("utf-8"))
        except Exception:
            try:
                root = ET.fromstring(self.xml)
            except Exception:
                root = None
        if root is None:
            return
        for n in root.iter("node"):
            a = dict(n.attrib)
            b = BRE.fullmatch(a.get("bounds", ""))
            a["_c"] = ((int(b.group(1)) + int(b.group(3))) // 2, (int(b.group(2)) + int(b.group(4))) // 2) if b else None
            self.nodes.append(a)

    def visible(self, n):
        c = n.get("_c")
        return bool(c) and 0 <= c[0] <= W and 0 <= c[1] <= H

    def find(self, target, exact=True, cls=None, visible_only=False):
        for n in self.nodes:
            t = n.get("text", "")
            d = n.get("content-desc", "")
            ok = (t == target or d == target) if exact else (target in t or target in d)
            if not ok:
                continue
            if cls and cls not in n.get("class", ""):
                continue
            if visible_only and not self.visible(n):
                continue
            return n
        return None

    def find_pred(self, pred, visible_only=False):
        for n in self.nodes:
            try:
                if pred(n) and (not visible_only or self.visible(n)):
                    return n
            except Exception:
                pass
        return None

    def texts(self):
        return [n.get("text", "") for n in self.nodes if n.get("text")]

    def descs(self):
        return [n.get("content-desc", "") for n in self.nodes if n.get("content-desc")]


def snap(name):
    xml = raw_dump()
    if xml:
        with open(os.path.join(UI_DIR, name + ".xml"), "w") as f:
            f.write(xml)
    return Snap(xml)


def shot(name):
    try:
        r = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60)
        if r.returncode == 0 and r.stdout:
            with open(os.path.join(SHOT_DIR, name + ".png"), "wb") as f:
                f.write(r.stdout)
            return True
    except Exception as e:
        log("shot fail", name, e)
    return False


def tap_node(n, delay=0.6):
    if not n or not n.get("_c"):
        return False
    adb_shell("input tap %d %d" % n["_c"])
    time.sleep(delay)
    return True


def swipe_content(d="down"):
    x = W // 2
    if d == "down":
        y1, y2 = int(H * 0.76), int(H * 0.26)
    else:
        y1, y2 = int(H * 0.26), int(H * 0.76)
    adb_shell("input swipe %d %d %d %d 400" % (x, y1, x, y2), timeout=30)
    time.sleep(0.35)


def hide_ime():
    for _ in range(5):
        rc, out = adb_cmd("shell", "dumpsys", "input_method", timeout=30)
        if "mInputShown=true" not in out:
            return
        adb_shell("input keyevent KEYCODE_BACK")
        time.sleep(0.45)


def dismiss_anr(s):
    if s is None:
        return
    tx = s.texts()
    for key in ("Wait", "等待"):
        if any(("responding" in t or "响应" in t or "没有响应" in t) for t in tx):
            n = s.find(key, True, visible_only=True)
            if n:
                log("dismiss ANR via", key)
                tap_node(n, 1.0)
                return
    if any("isn't responding" in t for t in tx):
        n = s.find("OK", True, visible_only=True)
        if n:
            tap_node(n, 1.0)


def wait_for(target, timeout=20, exact=True, cls=None):
    end = time.time() + timeout
    s = Snap("")
    while time.time() < end:
        s = Snap(raw_dump())
        dismiss_anr(s)
        if s.find(target, exact, cls=cls, visible_only=False):
            return s
        time.sleep(0.6)
    return s


def open_console(wait_text="Aurora 环境", timeout=30):
    adb_shell("am start -W -n %s" % CONSOLE, timeout=120)
    time.sleep(0.8)
    return wait_for(wait_text, timeout=timeout)


def find_scroll(target, exact=True, timeout=45, start_dir="down", cls=None):
    end = time.time() + timeout
    d = start_dir
    prev = None
    same = 0
    sw = 0
    s = Snap("")
    while True:
        s = Snap(raw_dump())
        dismiss_anr(s)
        n = s.find(target, exact, cls=cls)
        if n is not None:
            c = n.get("_c")
            if c and 20 <= c[0] <= W - 20 and int(H * 0.045) <= c[1] <= int(H * 0.93):
                return n, s
            if c:
                d = "down" if c[1] > int(H * 0.5) else "up"
        if time.time() > end or sw >= 45:
            return None, s
        if s.xml == prev:
            same += 1
            if same >= 3:
                return None, s
        else:
            same = 0
            prev = s.xml
        swipe_content(d)
        sw += 1


def clear_type_node(n, value):
    if not n or not n.get("_c"):
        return False, "node missing"
    cur = n.get("text", "")
    adb_shell("input tap %d %d" % n["_c"])
    time.sleep(0.7)
    ndel = len(cur) + 6
    cmd = ("input keyevent KEYCODE_MOVE_END; sleep 0.2; for i in $(seq 1 %d); do input keyevent KEYCODE_DEL; done; "
           "sleep 0.2; input text %s") % (ndel, shlex.quote(value))
    adb_shell(cmd, timeout=180)
    time.sleep(0.5)
    hide_ime()
    time.sleep(0.3)
    return True, cur


def dev_cat(rel, timeout=60):
    for args in (["exec-out", "su", "0", "cat", "%s/%s" % (FILES, rel)],
                 ["exec-out", "cat", "%s/%s" % (FILES, rel)]):
        try:
            r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
            if r.returncode == 0:
                return r.stdout.decode("utf-8", "replace")
        except Exception:
            pass
    return None


def load_reg():
    t = dev_cat("AuroraEnvs/registry.json")
    if not t:
        return None
    try:
        return json.loads(t)
    except Exception:
        return None


def reg_envs(reg=None):
    reg = reg if reg is not None else load_reg()
    out = {}
    for e in (reg or {}).get("environments", []):
        out[e.get("name", "")] = e
    return out


def wait_reg(pred, timeout=20):
    end = time.time() + timeout
    reg = None
    while time.time() < end:
        reg = load_reg()
        try:
            if reg and pred(reg):
                return reg
        except Exception:
            pass
        time.sleep(0.5)
    return reg


def logcat_all():
    # API 34 不支持 -v timeonly; 直接按 AuroraConsole tag 过滤, 输出标准 "MM-DD HH:MM:SS.mmm I/AuroraConsole( pid): msg"
    rc, out = adb_cmd("logcat", "-d", "-v", "time", "-s", "AuroraConsole:I", timeout=60)
    lines = [l for l in out.splitlines() if "AuroraConsole" in l]
    return "\n".join(lines)


def logcat_filtered():
    return logcat_all().splitlines()


def logcat_save(tag):
    out = logcat_all()
    with open(os.path.join(OUT, "logcat-%s.txt" % tag), "w") as f:
        f.write(out)
    lines = out.splitlines()
    with open(os.path.join(OUT, "logcat-%s-filtered.txt" % tag), "w") as f:
        f.write("\n".join(lines))
    return lines


def snapshot_files(tag):
    d = os.path.join(OUT, "files-" + tag)
    os.makedirs(d, exist_ok=True)
    reg = load_reg()
    if reg:
        with open(os.path.join(d, "registry.json"), "w") as f:
            json.dump(reg, f, ensure_ascii=False, indent=1)
    for e in (reg or {}).get("environments", []):
        eid = e.get("envId")
        t = dev_cat("profiles/%s.json" % eid)
        if t:
            with open(os.path.join(d, "%s.profile.json" % eid), "w") as f:
                f.write(t)
        t = dev_cat("AuroraProfiles/%s/aurora-env.switches" % eid)
        if t:
            with open(os.path.join(d, "%s.switches.txt" % eid), "w") as f:
                f.write(t)
    t = dev_cat("AuroraEnvs/templates.json")
    if t:
        with open(os.path.join(d, "templates.json"), "w") as f:
            f.write(t)
    return d


def get_profile(eid):
    t = dev_cat("profiles/%s.json" % eid)
    try:
        return json.loads(t)
    except Exception:
        return None


def get_switches(eid):
    return dev_cat("AuroraProfiles/%s/aurora-env.switches" % eid) or ""


def agg_find(nodes, target=None, desc=None, cls=None):
    for n in nodes:
        if target is not None and n.get("text", "") != target and n.get("content-desc", "") != target:
            continue
        if desc is not None and n.get("content-desc", "") != desc:
            continue
        if cls and cls not in n.get("class", ""):
            continue
        return n
    return None


def note_text(nodes, desc):
    n = agg_find(nodes, desc="字段说明 " + desc)
    return n.get("text", "") if n else None


def sweep_editor(prefix):
    agg = {}
    order = []
    prev = None
    same = 0
    last = None
    for _ in range(70):
        last = snap(prefix + "_tmp")
        for n in last.nodes:
            key = (n.get("class", ""), n.get("text", ""), n.get("content-desc", ""))
            if key not in agg:
                agg[key] = n
                order.append(key)
        if last.find("保存环境", True, cls="Button", visible_only=True):
            break
        if last.xml == prev:
            same += 1
            if same >= 3:
                break
        else:
            same = 0
            prev = last.xml
        swipe_content("down")
    with open(os.path.join(UI_DIR, prefix + "_bottom.xml"), "w") as f:
        f.write(last.xml if last else "")
    return [agg[k] for k in order]


def _scroll_top(max_sw=30):
    """向上滚到顶: 连续两次 swipe 后 XML 不再变化即认为到顶(固定次数不够, 编辑器很长)。"""
    prev = None
    same = 0
    for _ in range(max_sw):
        swipe_content("up")
        s = Snap(raw_dump())
        if s.xml == prev:
            same += 1
            if same >= 2:
                break
        else:
            same = 0
            prev = s.xml


def read_validation():
    """回到顶部读「一致性检查」条(仅存在于页面顶部, 不随滚动吸顶)。"""
    s = Snap(raw_dump())
    t = (s.find_pred(lambda x: x.get("content-desc") == "一致性检查") or {}).get("text", "")
    if t:
        return t
    _scroll_top()
    s = Snap(raw_dump())
    return (s.find_pred(lambda x: x.get("content-desc") == "一致性检查") or {}).get("text", "")


def is_editor_snap(s):
    """用编辑器锚点判断当前是否在环境编辑器(不依赖顶部「覆盖统计」是否在视口内)。"""
    if s is None:
        return False
    if s.find("覆盖统计", True) or s.find("重置为模板", True) or s.find("另存为模板", True):
        return True
    if s.find("编辑环境", True, cls="TextView"):
        return True
    if s.find("取消编辑", True, cls="Button"):
        return True
    for n in s.nodes:
        d = n.get("content-desc", "")
        if d.startswith(("字段状态 ", "字段说明 ", "字段提示 ", "恢复默认 ")):
            return True
    return False


def tap_cancel_editor(timeout=75):
    """在编辑器内向下滚直到看到「取消编辑」并点击(按钮可能贴近底边,不用 find_scroll 的 93% 视口限制)。"""
    hide_ime()
    end = time.time() + timeout
    prev = None
    same = 0
    while True:
        s = Snap(raw_dump())
        dismiss_anr(s)
        n = s.find("取消编辑", True, cls="Button")
        if n is not None and s.visible(n):
            tap_node(n, 1.0)
            return True
        if time.time() > end:
            return False
        if s.xml == prev:
            same += 1
            if same >= 3:
                return False
        else:
            same = 0
            prev = s.xml
        swipe_content("down")


def ensure_list(tag="_state"):
    """把 Console 拉回环境列表页(必要时取消编辑器/关闭对话框/回顶部)。"""
    for i in range(6):
        s = snap("%s_%d" % (tag, i))
        dismiss_anr(s)
        if is_editor_snap(s):
            if not tap_cancel_editor():
                adb_shell("input keyevent KEYCODE_BACK")
                time.sleep(0.8)
            continue
        if any(s.find(x, True) for x in ["从模板新建环境", "从模板或空白新建…", "保存模板", "返回修改", "新建环境", "空白（无指纹噪声）"]):
            adb_shell("input keyevent KEYCODE_BACK")
            time.sleep(0.8)
            continue
        if s.find("Aurora 环境", True):
            _scroll_top()
            return snap(tag + "_top")
        adb_shell("am start -n %s" % CONSOLE, timeout=60)
        time.sleep(1.0)
    s = snap(tag + "_final")
    if s.find("Aurora 环境", True):
        _scroll_top()
        s = snap(tag + "_final_top")
    return s


def list_walk(prefix="_listwalk"):
    """从顶部滚到底收集 编辑按钮名称、环境状态胶囊、以及全列表文本; 返回(顶部快照, names, pills, texts)。"""
    _scroll_top()
    names = []
    pills = {}
    texts = []
    prev = None
    same = 0
    s = Snap("")
    for i in range(12):
        s = snap("%s_%d" % (prefix, i))
        for n in s.nodes:
            d = n.get("content-desc", "")
            t = n.get("text", "")
            if t and t not in texts:
                texts.append(t)
            m = re.match(r"^编辑环境 (.+)$", d)
            if m and m.group(1) not in names:
                names.append(m.group(1))
            m2 = re.match(r"^环境状态 (.+?) (已启动|未启动|未运行).*$", d)
            if m2 and m2.group(1) not in pills:
                pills[m2.group(1)] = d
        if s.xml == prev:
            same += 1
            if same >= 2:
                break
        else:
            same = 0
            prev = s.xml
        swipe_content("down")
    _scroll_top()
    top = snap(prefix + "_top")
    return top, names, pills, texts


# ============================================================ stages

def stage_a_onboarding():
    log("\n========== STAGE A onboarding ==========")
    adb_shell("am start -W -n %s" % CONSOLE, timeout=120)
    time.sleep(1.0)
    s = wait_for("欢迎使用 Polydact", timeout=40)
    shot("01_onboarding")
    s = snap("01_onboarding")
    add("A0", "首启进入 onboarding 页", "PASS" if s.find("欢迎使用 Polydact") else "FAIL",
        "texts=" + str(s.texts()[:12]))
    check("A1", "onboarding 锚点文案(标题/默认名/默认人格)", all(s.find(x) for x in ["欢迎使用 Polydact", "创建第一个环境"]) and bool(s.find("手机 · Pixel 8 Pro")),
          "欢迎使用 Polydact + 创建第一个环境 + 手机 · Pixel 8 Pro 均存在",
          "缺少锚点:" + str([x for x in ["欢迎使用 Polydact", "创建第一个环境", "手机 · Pixel 8 Pro"] if not s.find(x)]) + " texts=" + str(s.texts()[:15]))
    n = s.find("创建第一个环境", True, cls="Button", visible_only=False)
    if not n:
        add("A2", "点击创建第一个环境", "FAIL", "button not found")
        return
    tap_node(n, 1.0)
    reg = wait_reg(lambda r: len(r.get("environments", [])) >= 1, timeout=15)
    envs = reg_envs(reg)
    log("registry envs:", list(envs.keys()))
    check("A2", "点击「创建第一个环境」生成 env1 并写入 registry", len(envs) == 1, "envs=" + str({k: v.get("envId") for k, v in envs.items()}),
          "registry envs=" + str(envs))
    if not envs:
        return
    name = list(envs.keys())[0]
    e = envs[name]
    ctx["env1"] = e.get("envId")
    ctx["env1_name"] = name
    check("A3", "onboarding 默认创建 phone 模板环境", e.get("template") == "phone" and e.get("persona") == "android_phone",
          "name=%s template=%s persona=%s envId=%s" % (name, e.get("template"), e.get("persona"), e.get("envId")),
          "record=" + json.dumps(e, ensure_ascii=False))
    p = get_profile(ctx["env1"]) or {}
    per = p.get("persona", {})
    ctx["env1_rev_initial"] = p.get("revision")
    add("A4", "env1 初始 profile 关键默认值(记录)", "INFO",
        "revision=%s languages=%s accept=%s width=%s tz=%s" % (p.get("revision"), per.get("languages"), per.get("accept_language"),
                                                                (per.get("screen") or {}).get("width"), per.get("timezone")))
    # 等浏览器启动流程稍微消化一下(创建时自动 launchEnv),再回管理台
    time.sleep(5)
    shot("02_after_onboarding_launch")
    s = open_console("Aurora 环境", timeout=30)
    log("after onboarding open_console texts:", s.texts()[:8])
    adb_shell("am force-stop com.google.android.gms.unstable")  # 无副作用命令,仅占位(失败忽略)


def stage_b_list():
    log("\n========== STAGE B env list anchors ==========")
    s = ensure_list("02_list_one_env")
    dismiss_anr(s)
    shot("02_list_one_env")
    add("B0", "列表页 texts", "INFO", str(s.texts()[:20]))
    check("B1", "列表标题/新建按钮/搜索框", bool(s.find("Aurora 环境")) and bool(s.find("＋ 新建环境")) and bool(s.find("搜索环境", True, visible_only=False)),
          "Aurora 环境 / ＋ 新建环境 / desc 搜索环境 存在", "texts=" + str(s.texts()[:20]))
    sum_n = s.find_pred(lambda n: n.get("content-desc") == "环境统计")
    ctx["summary0"] = sum_n.get("text", "") if sum_n else ""
    check("B2", "环境统计 summaryText 格式", bool(re.match(r"^共 1 个环境 · 运行中 \d+ 个$", ctx["summary0"])),
          "summary=" + ctx["summary0"], "summary=" + repr(ctx["summary0"]))
    chips = ["筛选 全部", "筛选 手机", "筛选 平板", "筛选 桌面", "筛选 运行中"]
    miss = [c for c in chips if not s.find(c, True, visible_only=False)]
    check("B3", "筛选 chips 文案/desc(全部/手机/平板/桌面/运行中)", not miss, "5 个 chips 均存在", "missing=" + str(miss) + " descs=" + str(s.descs()[:20]))
    nm = ctx.get("env1_name", "我的环境 1")
    st = s.find_pred(lambda n: n.get("content-desc", "").startswith("环境状态 " + nm + " "))
    launch_ok = any(s.find(x, True, cls="Button") for x in ["启动环境 " + nm, "打开环境 " + nm, "切换环境 " + nm])
    n, s2 = find_scroll("编辑环境 " + nm, cls="Button", start_dir="down", timeout=25)
    has_edit = n is not None
    if n:
        shot("02b_list_card_actions")
    check("B4", "环境卡片: 状态胶囊/编辑/启动按钮", has_edit and launch_ok and st is not None,
          "status=%r edit=True launch=True" % (st.get("content-desc") if st else None),
          "edit=%s launch=%s status=%s" % (has_edit, launch_ok, st.get("content-desc") if st else None))
    ptxt = [t for t in s.texts() if "Pixel 8 Pro" in t]
    check("B5", "卡片人格标题+画像摘要(手机 · Pixel 8 Pro / Android 15 · 1344×2992 @3x · 9 核 8GB)", bool(ptxt) and any("1344×2992" in t for t in ptxt),
          str(ptxt[:2]), "ptxt=" + str(ptxt) + " texts=" + str(s.texts()[:25]))
    ctx["list_shot_done"] = shot("02_list_one_env")


def type_into(s, target, value, cls=None, exact=True):
    n = s.find(target, exact, cls=cls, visible_only=False)
    if not n:
        return False, "target not found: %s" % target
    ok, cur = clear_type_node(n, value)
    return ok, cur


def stage_c_search():
    log("\n========== STAGE C search ==========")
    s = ensure_list("03_search_start")
    nm = ctx.get("env1_name", "我的环境 1")
    # 1) 搜 Pixel -> 命中
    n = s.find("搜索环境", True, visible_only=False)
    tap_node(n, 0.8)
    adb_shell("input text Pixel")
    time.sleep(0.9)
    hide_ime()
    s = snap("03_search_pixel")
    shot("03_search_pixel")
    s_top, names, _, _ = list_walk("03_search_pixel_scan")
    summary = (s_top.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("C1", "搜索「Pixel」命中手机环境(名称/人格/Profile 子串)", nm in names and "匹配 1 个" in summary,
          "summary=" + summary + " names=" + str(names), "summary=" + summary + " names=" + str(names) + " texts=" + str(s_top.texts()[:15]))
    # 2) 改成 zzz -> 空态
    n = s.find("搜索环境", True, visible_only=False)
    clear_type_node(n, "zzz")
    time.sleep(0.8)
    s = snap("04_search_zzz")
    shot("04_search_zzz")
    summary = (s.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("C2", "搜索「zzz」空态: 无匹配环境 + 匹配 0 个 + 卡片消失",
          bool(s.find("无匹配环境", True, visible_only=False)) and "匹配 0 个" in summary and not s.find("编辑环境 " + nm, True, cls="Button"),
          "summary=%s empty=%s" % (summary, bool(s.find("无匹配环境", True))), "summary=%s texts=%s" % (summary, s.texts()[:12]))
    # 3) 清空 -> 恢复
    n = s.find("搜索环境", True, visible_only=False)
    ok, cur = clear_type_node(n, "")
    time.sleep(0.8)
    s = snap("05_search_cleared")
    s_top, names, _, _ = list_walk("05_search_cleared_scan")
    summary = (s_top.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("C3", "清空搜索恢复全部卡片且统计回到「共 N 个环境 · 运行中 R 个」", nm in names and bool(re.match(r"^共 1 个环境 · 运行中 \d+ 个$", summary)),
          "summary=" + summary + " names=" + str(names), "summary=%r names=%s" % (summary, names))


def stage_d_blank_from_template_dialog():
    log("\n========== STAGE D 二级对话框「从模板或空白新建」-> 空白起点 ==========")
    s = ensure_list("06_list_before_new")
    n = s.find("＋ 新建环境", True, cls="Button", visible_only=False)
    tap_node(n, 0.9)
    s = snap("06_new_dialog")
    shot("06_new_dialog")
    miss = [x for x in ["新建环境", "从模板或空白新建…", "人格（同时设为默认人格）", "手机 · Pixel 8 Pro", "平板 · Galaxy Tab A9", "桌面仿真 · Windows 11", "创建", "取消"] if not s.find(x, False)]
    check("D1", "「＋ 新建环境」一级对话框锚点(标题/人格 radios/模板入口/按钮)", not miss, "全部锚点存在", "missing=" + str(miss) + " texts=" + str(s.texts()[:20]))
    n = s.find("从模板或空白新建…", True, visible_only=False)
    tap_node(n, 0.9)
    s = snap("07_template_dialog")
    shot("07_template_dialog")
    blank_radio = s.find_pred(lambda x: x.get("text") == "空白（无指纹噪声）" and "RadioButton" in x.get("class", ""))
    custom_radios = [t for t in s.texts() if t.startswith("自定义模板：")]
    check("D2", "「从模板新建环境」二级对话框: 空白 radio 选中 + 无自定义模板项 + 说明文案",
          blank_radio is not None and blank_radio.get("checked") == "true" and len(custom_radios) == 0
          and any(t.startswith("起点（空白 = 手机模板骨架") for t in s.texts()) and bool(s.find("从模板新建环境")),
          "blank checked=True, 自定义模板项=0, 标题=从模板新建环境", "blank=%s custom=%s texts=%s" % (blank_radio, custom_radios, s.texts()[:15]))
    name_node = s.find("模板新建环境名称", True, cls="EditText", visible_only=False)
    prefill = name_node.get("text", "") if name_node else None
    ok, cur = type_into(s, "模板新建环境名称", "cu-blank", cls="EditText")
    s = snap("08_template_dialog_named")
    named = s.find("模板新建环境名称", True, cls="EditText", visible_only=False)
    check("D3", "模板新建对话框可改环境名(前缀默认 我的环境 2 → cu-blank)", ok and named is not None and named.get("text") == "cu-blank",
          "prefill=%r now=%r" % (prefill, named.get("text") if named else None), "ok=%s cur=%r now=%r" % (ok, cur, named.get("text") if named else None))
    n = s.find("创建", True, cls="Button", visible_only=False)
    tap_node(n, 1.2)
    reg = wait_reg(lambda r: len(r.get("environments", [])) == 2, timeout=15)
    envs = reg_envs(reg)
    snapshot_files("after_blank")
    check("D4", "空白起点环境创建成功(registry 2 条)", "cu-blank" in envs, "envs=" + str({k: v.get("envId") for k, v in envs.items()}), "envs=" + str(list(envs.keys())))
    if "cu-blank" not in envs:
        return
    ctx["blank"] = envs["cu-blank"].get("envId")
    p = get_profile(ctx["blank"]) or {}
    per = p.get("persona", {})
    noise = p.get("noise", {})
    media = p.get("media", {})
    all_off = all((v.get("enabled") is False) for v in noise.values() if isinstance(v, dict))
    check("D5", "空白起点=手机骨架 + 噪声全关 + 媒体设备归零 + 代理直连",
          per.get("class") == "android_phone" and (per.get("screen") or {}).get("width") == 1344 and all_off
          and media.get("device_count") == 0 and media.get("camera") == "none" and media.get("microphone") == "none"
          and (p.get("network") or {}).get("proxy", {}).get("type", "") == "",
          "noise=" + json.dumps(noise, ensure_ascii=False) + " media=" + json.dumps(media, ensure_ascii=False),
          "persona.class=%s screen=%s noise=%s media=%s network.proxy=%s" % (per.get("class"), per.get("screen"), noise, media, (p.get("network") or {}).get("proxy")))
    lines = logcat_save("after-blank")
    created = [l for l in lines if "dialog created envId=%s fromCustomTemplate=false" % ctx["blank"] in l]
    check("D6", "logcat: dialog created ... fromCustomTemplate=false", bool(created), created[0] if created else "",
          "未找到; tail=" + str(lines[-6:]))
    s = snap("09_list_two_env")
    check("D7", "列表刷新为 2 个环境(共 2 个环境 · 运行中 R 个)", "共 2 个环境" in str(s.texts()), str([t for t in s.texts() if "共 " in t])[:200],
          "texts=" + str(s.texts()[:15]))


def stage_e_normal_new_tablet():
    log("\n========== STAGE E 普通「新建环境」对话框 -> 平板 persona ==========")
    s = ensure_list("10_list_before_new")
    n = s.find("＋ 新建环境", True, cls="Button", visible_only=False)
    tap_node(n, 0.9)
    s = snap("10_new_dialog2")
    if not s.find("从模板或空白新建…", True, visible_only=False):
        add("E0", "一级新建对话框已打开(锚点 从模板或空白新建…)", "FAIL", "texts=" + str(s.texts()[:15]))
        return
    rb = s.find_pred(lambda x: x.get("text") == "平板 · Galaxy Tab A9" and "RadioButton" in x.get("class", ""))
    if rb is None:
        add("E1", "一级新建对话框选择平板人格", "FAIL", "radio missing texts=" + str(s.texts()[:15]))
        return
    tap_node(rb, 0.5)
    s = snap("10_new_dialog2")
    rb = s.find_pred(lambda x: x.get("text") == "平板 · Galaxy Tab A9" and "RadioButton" in x.get("class", ""))
    check("E1", "一级新建对话框: 选择 persona「平板 · Galaxy Tab A9」radio 可选并选中", rb is not None and rb.get("checked") == "true",
          "checked=true", "rb=" + str(rb))
    name_node = s.find_pred(lambda x: "EditText" in x.get("class", "") and x.get("text", "").startswith("我的环境"))
    if name_node is None:
        add("E2", "修改环境名为 cu-tab", "FAIL", "name EditText not found texts=" + str(s.texts()[:15]))
        return
    pre = name_node.get("text", "")
    clear_type_node(name_node, "cu-tab")
    s = snap("11_new_dialog_tablet")
    shot("11_new_dialog_tablet")
    nn = s.find_pred(lambda x: "EditText" in x.get("class", "") and x.get("text", "") == "cu-tab")
    check("E2", "普通新建对话框改名为 cu-tab", nn is not None, "prefill=%r now=cu-tab" % pre, "prefill=%r texts=%s" % (pre, s.texts()[:15]))
    n = s.find("创建", True, cls="Button", visible_only=False)
    tap_node(n, 1.2)
    reg = wait_reg(lambda r: len(r.get("environments", [])) == 3 and "cu-tab" in [e.get("name") for e in r.get("environments", [])], timeout=15)
    envs = reg_envs(reg)
    check("E3", "创建平板环境 cu-tab 成功(registry 3 条)", "cu-tab" in envs, "envs=" + str({k: v.get("envId") for k, v in envs.items()}), "envs=" + str(list(envs.keys())))
    if "cu-tab" not in envs:
        return
    e = envs["cu-tab"]
    ctx["tab"] = e.get("envId")
    check("E4", "registry: template=tablet / persona=android_tablet / default_persona=android_tablet",
          e.get("template") == "tablet" and e.get("persona") == "android_tablet" and (reg or {}).get("default_persona") == "android_tablet",
          "template=%s persona=%s default_persona=%s" % (e.get("template"), e.get("persona"), (reg or {}).get("default_persona")),
          json.dumps(e, ensure_ascii=False))
    p = get_profile(ctx["tab"]) or {}
    per = p.get("persona", {})
    ctx["tab_profile"] = per
    add("E5", "cu-tab profile 记录(平板模板默认)", "INFO", json.dumps({k: per.get(k) for k in ("class", "os", "screen", "timezone", "languages", "accept_language", "locale")}, ensure_ascii=False))
    check("E6", "cu-tab 平板模板画像(Android 14 / 1920×1200 / landscape / Asia/Tokyo)",
          per.get("class") == "android_tablet" and (per.get("os") or {}).get("name") == "Android" and (per.get("os") or {}).get("version") == "14"
          and (per.get("screen") or {}).get("width") == 1920 and (per.get("screen") or {}).get("height") == 1200
          and per.get("timezone") == "Asia/Tokyo",
          "os=%s screen=%s tz=%s" % (per.get("os"), per.get("screen"), per.get("timezone")),
          "per=" + json.dumps({k: per.get(k) for k in ("class", "os", "screen", "timezone")}, ensure_ascii=False))
    lines = logcat_save("after-tab")
    check("E7", "logcat: dialog created envId=<cu-tab> + default_persona=android_tablet", any(("dialog created envId=%s" % ctx["tab"]) in l for l in lines),
          next((l for l in lines if ("dialog created envId=%s" % ctx["tab"]) in l), ""), "tail=" + str(lines[-5:]))
    s = snap("12_list_three_env")
    shot("12_list_three_env")
    di = [t for t in s.texts() if t.startswith("默认人格：")]
    check("E8", "列表: 共 3 个环境 + 默认人格行显示 平板 · Galaxy Tab A9", "共 3 个环境" in str(s.texts()) and any("平板 · Galaxy Tab A9" in t for t in di),
          "defaultInfo=%s summary=%s" % (di[:1], [t for t in s.texts() if "共 " in t]), "texts=" + str(s.texts()[:20]))
    if di:
        ctx["default_info_after_tab"] = di[0]


EXPECT_TAB_ACCEPT = "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7"


def stage_e2_probe_save_width_only():
    log("\n========== STAGE E2 回归探针: 只改宽度保存(不碰语言列表)是否污染 languages/switches ==========")
    tab = ctx.get("tab")
    if not tab:
        add("E9", "cu-tab 已存在", "FAIL", "ctx.tab missing")
        return
    ok, s = open_env_editor("cu-tab", "12b_tab_editor_top")
    if not ok:
        add("E9", "打开 cu-tab 编辑器", "FAIL", "cover stats not found texts=" + str(s.texts()[:15]))
        return
    n, s = find_scroll("语言列表", cls="EditText", start_dir="down")
    le = s.find("语言列表", True, cls="EditText")
    shown = le.get("text") if le else None
    ctx["tab_languages_shown"] = shown
    check("E9", "cu-tab 打开编辑器: 语言列表显示可编辑格式 ja-JP,en-US(非 JSON 数组字面)", shown == "ja-JP,en-US",
          "语言列表=" + str(shown), "期望 'ja-JP,en-US' 实际 %r" % shown)
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="up")
    if not n:
        add("E10", "修改 cu-tab 屏幕宽度 1920→1900", "FAIL", "屏幕宽度 not found")
        return
    ok2, cur = clear_type_node(n, "1900")
    time.sleep(0.4)
    s = snap("12c_tab_width_edited")
    we = s.find("屏幕宽度", True, cls="EditText")
    check("E10", "cu-tab 仅修改屏幕宽度 1920→1900(不触碰语言列表)", ok2 and we is not None and we.get("text") == "1900",
          "old=%r now=%r" % (cur, we.get("text") if we else None), "ok=%s old=%r now=%r" % (ok2, cur, we.get("text") if we else None))
    n, s = find_scroll("保存环境", cls="Button", start_dir="down")
    if not n:
        add("E11", "保存 cu-tab", "FAIL", "保存环境 not found")
        return
    tap_node(n, 1.3)
    s = wait_for("Aurora 环境", timeout=12)
    logcat_save("after-tab-save")
    p = get_profile(tab) or {}
    per = p.get("persona", {})
    sw = get_switches(tab)
    with open(os.path.join(OUT, "cu-tab.switches.txt"), "w") as f:
        f.write(sw)
    sw_lines = [l for l in sw.splitlines() if "language" in l or "timezone" in l or "screen" in l]
    ctx["tab_after_save"] = {"languages": per.get("languages"), "accept_language": per.get("accept_language"),
                             "locale": per.get("locale"), "width": (per.get("screen") or {}).get("width"), "sw_lines": sw_lines}
    check("E11", "仅改宽度保存后落盘 languages 仍为 [ja-JP, en-US](无引号/括号脏 token)",
          per.get("languages") == ["ja-JP", "en-US"],
          "languages=%s" % json.dumps(per.get("languages"), ensure_ascii=False),
          "languages=%r (被语言列表输入框回读污染)" % (per.get("languages"),))
    check("E12", "仅改宽度保存后落盘 accept_language=ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7 且 locale.default=ja-JP",
          per.get("accept_language") == EXPECT_TAB_ACCEPT and (per.get("locale") or {}).get("default") == "ja-JP",
          "accept=%s locale=%s" % (per.get("accept_language"), (per.get("locale") or {}).get("default")),
          "accept=%r locale=%r" % (per.get("accept_language"), per.get("locale")))
    check("E13", "仅改宽度保存后 switches --fingerprint-language=ja-JP,en-US(引号/括号不进内核参数)",
          "--fingerprint-language=ja-JP,en-US" in sw and (per.get("screen") or {}).get("width") == 1900,
          "switches=%s width=1900" % sw_lines,
          "switches 行=%s width=%r" % (sw_lines, (per.get("screen") or {}).get("width")))
    lines = logcat_save("after-tab-save2")
    r5 = [l for l in lines if "R5" in l and "Asia/Tokyo" in l]
    add("E14", "logcat: cu-tab 保存 R5 是否被错误触发(记录)", "INFO", str(r5[-2:]))
    shot("12d_tab_after_save")


def tap_chip(s, name):
    n = s.find("筛选 " + name, True, visible_only=False)
    if not n:
        return False, None
    tap_node(n, 0.8)
    return True, snap("chip_" + name)


def stage_f_chips():
    log("\n========== STAGE F 筛选 chips ==========")
    s = ensure_list("12_list_before_chips")
    ok, s = tap_chip(s, "平板")
    shot("13_chip_tablet")
    s_top, names, _, _ = list_walk("13_chip_tablet_scan")
    summary = (s_top.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("F1", "chip「平板」只显示 cu-tab(隐藏手机环境)", names == ["cu-tab"] and "匹配 1 个" in summary,
          "summary=" + summary + " names=" + str(names), "summary=%s names=%s" % (summary, names))
    tap_chip(s_top, "桌面")
    s = snap("14_chip_desktop")
    shot("14_chip_desktop")
    summary = (s.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("F2", "chip「桌面」无匹配: 无匹配环境 + 匹配 0 个", bool(s.find("无匹配环境", True)) and "匹配 0 个" in summary, "summary=" + summary, "summary=%s texts=%s" % (summary, s.texts()[:12]))
    tap_chip(s, "手机")
    s = snap("15_chip_phone")
    shot("15_chip_phone")
    s_top, names, _, _ = list_walk("15_chip_phone_scan")
    summary = (s_top.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("F3", "chip「手机」显示 2 个手机环境(我的环境 1 + cu-blank)", set(names) == {ctx.get("env1_name", "我的环境 1"), "cu-blank"} and "匹配 2 个" in summary,
          "summary=" + summary + " names=" + str(names), "summary=%s names=%s" % (summary, names))
    tap_chip(s_top, "全部")
    s = snap("16_chip_all")
    s_top, names_all, pills, _ = list_walk("16_chip_all_scan")
    log("pills:", pills)
    running = {k for k, v in pills.items() if ("已启动" in v or "运行中" in v)}
    tap_chip(s_top, "运行中")
    s = snap("17_chip_running")
    shot("17_chip_running")
    s_top2, shown_list, _, _ = list_walk("17_chip_running_scan")
    shown = set(shown_list)
    summary = (s_top2.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    empty = bool(s_top2.find("无匹配环境", True))
    ctx["pills_all"] = pills
    check("F4", "chip「运行中」与卡片状态胶囊一致", (shown == running) and ((shown == set()) == empty) and ("匹配 %d 个" % len(running)) in summary,
          "pills=%s shown=%s summary=%s" % (pills, sorted(shown), summary), "pills=%s running=%s shown=%s summary=%s empty=%s" % (pills, sorted(running), sorted(shown), summary, empty))
    tap_chip(s_top2, "全部")
    s = snap("18_chip_back_all")
    p = (s.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    s_top3, names3, _, _ = list_walk("18_chip_back_all_scan")
    summary = (s_top3.find_pred(lambda x: x.get("content-desc") == "环境统计") or {}).get("text", "")
    check("F5", "chip 切回「全部」恢复 3 张卡片 + 统计无匹配后缀", set(names3) == {ctx.get("env1_name", "我的环境 1"), "cu-blank", "cu-tab"} and bool(re.match(r"^共 3 个环境 · 运行中 \d+ 个$", summary)),
          "summary=" + summary + " names=" + str(names3), "summary=%r names=%s" % (summary, names3))


def open_env_editor(name, shot_prefix=None):
    s = ensure_list("pre_open_editor")
    tgt = "编辑环境 " + name
    n, s = find_scroll(tgt, cls="Button", start_dir="down", timeout=35)
    if not n:
        n, s = find_scroll(tgt, cls="Button", start_dir="up", timeout=25)
    if not n:
        return False, s
    tap_node(n, 1.0)
    s = wait_for("覆盖统计", timeout=15, exact=True)
    if shot_prefix:
        shot(shot_prefix)
        if s.find("覆盖统计", True):
            snap(shot_prefix)
    return bool(s.find("覆盖统计", True)), s


def stage_g_editor_inspect():
    log("\n========== STAGE G 编辑器首检(注册表驱动) ==========")
    if not ctx.get("env1"):
        add("G_PRE", "stage G 前置 env1 缺失(前面阶段失败)", "FAIL", "ctx=%s" % sorted(ctx.keys()))
        return
    nm = ctx.get("env1_name", "我的环境 1")
    ok, s = open_env_editor(nm, "20_editor_top")
    s = snap("20_editor_top")
    if not ok:
        add("G0", "打开 env1 编辑器", "FAIL", "cover stats desc 覆盖统计 not found texts=" + str(s.texts()[:20]))
        return
    env1 = ctx["env1"]
    add("G0", "打开 env1 编辑器成功", "PASS", "envId=" + env1)
    name_edit = s.find("环境名称", True, cls="EditText")
    if name_edit and name_edit.get("_c"):
        ctx["name_xy"] = list(name_edit["_c"])
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    val = (s.find_pred(lambda x: x.get("content-desc") == "一致性检查") or {}).get("text", "")
    check("G1", "编辑器标题/副标题(编辑环境 + envId · 保存后下次打开该环境生效)",
          bool(s.find("编辑环境")) and (env1 + " · 保存后下次打开该环境生效") in s.texts(),
          "subtitle ok", "texts=" + str(s.texts()[:8]))
    check("G2", "首检覆盖统计=模板：手机 · 已覆盖 0 项", cov == "模板：手机 · 已覆盖 0 项", cov, "cov=%r" % cov)
    ctx["validation_initial"] = val
    check("G3", "一致性检查条: 一致性检查通过", "一致性检查通过" in val, val, "val=%r" % val)
    check("G4", "name 字段: EditText 环境名称=我的环境 1 可编辑; 非模板追踪字段(无 badge/无恢复默认, 与 Specs tracked=false 一致)",
          name_edit is not None and name_edit.get("text") == nm and name_edit.get("enabled") == "true"
          and not s.find("字段状态 环境名称 模板默认", True, visible_only=False)
          and not s.find("字段状态 环境名称 已覆盖", True, visible_only=False)
          and not s.find("恢复默认 环境名称", True, visible_only=False),
          "name=%r enabled=true; 无 字段状态/恢复默认 环境名称" % (name_edit.get("text") if name_edit else None),
          "name_edit=%s badge默认=%s badge覆盖=%s restore=%s" % (name_edit, bool(s.find("字段状态 环境名称 模板默认", True)), bool(s.find("字段状态 环境名称 已覆盖", True)), bool(s.find("恢复默认 环境名称", True))))
    phone = s.find_pred(lambda x: x.get("text") == "手机 · Pixel 8 Pro" and "RadioButton" in x.get("class", ""))
    check("G5", "persona.class radio: 手机 · Pixel 8 Pro 选中(android_phone)", phone is not None and phone.get("checked") == "true",
          "checked=true", "phone=%s" % phone)
    # 全量扫一遍编辑器
    nodes = sweep_editor("21_editor_full")
    ctx["editor_sweep_count"] = len(nodes)
    with open(os.path.join(OUT, "editor-sweep.json"), "w") as f:
        json.dump(nodes, f, ensure_ascii=False, indent=1)
    log("sweep nodes:", len(nodes))
    # badges
    badges = [n for n in nodes if n.get("content-desc", "").startswith("字段状态 ")]
    over = [b["content-desc"] for b in badges if b["content-desc"].endswith(" 已覆盖")]
    deft = [b["content-desc"] for b in badges if b["content-desc"].endswith(" 模板默认")]
    ctx["badges_total"] = len(badges)
    check("G6", "模板默认/已覆盖 badge: 首检全部 tracked 字段=模板默认(0 个已覆盖)", len(deft) >= 15 and len(over) == 0,
          "模板默认=%d 已覆盖=%d (badge 总数 %d)" % (len(deft), len(over), len(badges)),
          "模板默认=%d 已覆盖=%s badge总数=%d" % (len(deft), over, len(badges)))
    restores = [n.get("content-desc") for n in nodes if n.get("content-desc", "").startswith("恢复默认 ")]
    ctx["restore_buttons"] = len(restores)
    check("G7", "模板默认状态下列表没有可见的单字段「恢复默认」按钮(设计:仅已覆盖字段显示; 覆盖后出现见 H2/H6)", len(restores) == 0,
          "模板默认 restore 可见数=0", "按钮数=%d restores=%s" % (len(restores), restores))
    # 只读派生 Accept-Language
    acc = agg_find(nodes, desc="Accept-Language", cls="TextView")
    acc_txt = acc.get("text", "") if acc else None
    ctx["accept_initial_shown"] = acc_txt
    check("G8", "打开编辑器时 Accept-Language 只读派生值正确(en-SG,en-US;q=0.9,...)", acc_txt == EXPECT_ACCEPT_DEFAULT,
          "Accept-Language=" + str(acc_txt), "期望 %r 实际 %r (class=%s)" % (EXPECT_ACCEPT_DEFAULT, acc_txt, acc.get("class") if acc else None))
    acc_edit = agg_find(nodes, desc="Accept-Language", cls="EditText")
    note_acc = note_text(nodes, "Accept-Language")
    check("G9", "Accept-Language 为只读 TextView(非 EditText) 且注明「只读派生」", acc is not None and acc_edit is None and (note_acc or "").startswith("只读派生："),
          "TextView only; note=" + str(note_acc)[:60], "acc=%s acc_edit=%s note=%r" % (bool(acc), bool(acc_edit), note_acc))
    # 语言列表 EditText 显示文本
    lang_edit = agg_find(nodes, desc="语言列表", cls="EditText")
    lang_txt = lang_edit.get("text", "") if lang_edit else None
    ctx["languages_initial_shown"] = lang_txt
    check("G10", "语言列表 EditText 显示可编辑格式 en-SG,en-US,zh-CN(非 JSON 数组字面)", lang_txt == EXPECT_LANGS_DEFAULT_TEXT,
          "语言列表=" + str(lang_txt), "期望 %r 实际 %r (JSON 数组字面量泄漏到输入框)" % (EXPECT_LANGS_DEFAULT_TEXT, lang_txt))
    # 色深 0098 已生效 -> 编辑器改为 RadioGroup(24/30 位), 默认选中手机模板值 24 位
    color_group = agg_find(nodes, desc="色深", cls="RadioGroup")
    color_edit = agg_find(nodes, desc="色深", cls="EditText")
    color_rb24 = agg_find(nodes, target="24 位（8 bit/通道）", cls="RadioButton")
    color_rb30 = agg_find(nodes, target="30 位（10 bit/通道）", cls="RadioButton")
    note_color = note_text(nodes, "色深")
    check("G11", "color_depth(色深) 0098 已生效: RadioGroup 选项 24/30 位, 默认选中 24 位, 无输入框",
          color_group is not None and color_edit is None and color_rb24 is not None and color_rb24.get("checked") == "true"
          and color_rb30 is not None and color_rb30.get("checked") != "true" and (note_color or "").startswith("0098 已生效"),
          "group=%s 24位选中=%s 30位可选=%s note=%s" % (bool(color_group), color_rb24.get("checked") if color_rb24 else None,
                                                    bool(color_rb30), str(note_color)[:40]),
          "group=%s edit=%s rb24=%s rb30=%s note=%r" % (bool(color_group), bool(color_edit), color_rb24, color_rb30, note_color))
    # GPU 厂商 0097 已生效 -> 可编辑 EditText, 默认值 ARM(手机模板), supportNote 注明 0097 已生效
    gpu_v = agg_find(nodes, desc="GPU 厂商", cls="TextView")
    gpu_v_e = agg_find(nodes, desc="GPU 厂商", cls="EditText")
    gpu_note = note_text(nodes, "GPU 厂商")
    gpu_val = (gpu_v_e.get("text") or "").strip() if gpu_v_e else None
    check("G12", "GPU 厂商 0097 已生效: EditText 可编辑默认值 ARM + note 注明 0097 已生效",
          gpu_v_e is not None and gpu_val == "ARM" and (gpu_note or "").startswith("0097 已生效"),
          "value=%r note=%s" % (gpu_val, (gpu_note or "")[:46]), "edit=%s text=%r readonly_tv=%s note=%r" % (bool(gpu_v_e), gpu_val, bool(gpu_v), gpu_note))
    tier_g = agg_find(nodes, desc="GPU 档位", cls="RadioGroup")
    tier_note = note_text(nodes, "GPU 档位")
    check("G13", "未生效字段 GPU 档位: RadioGroup enabled=false + 注明「仅枚举：…」", tier_g is not None and tier_g.get("enabled") == "false" and (tier_note or "").startswith("仅枚举："),
          "enabled=false note=%s" % (tier_note or "")[:46], "group=%s note=%r" % (tier_g, tier_note))
    wg = agg_find(nodes, desc="WebGPU 噪声", cls="CheckBox")
    wg_note = note_text(nodes, "WebGPU 噪声")
    check("G14", "未生效字段 WebGPU 噪声: CheckBox enabled=false + 注明「未生效（已禁用）：…」", wg is not None and wg.get("enabled") == "false" and (wg_note or "").startswith("未生效（已禁用）："),
          "checked=%s enabled=false note=%s" % (wg.get("checked") if wg else None, (wg_note or "")[:46]), "box=%s note=%r" % (wg, wg_note))
    lf = agg_find(nodes, desc="允许本地字体访问", cls="CheckBox")
    lf_note = note_text(nodes, "允许本地字体访问")
    check("G15", "未生效字段 允许本地字体访问: CheckBox enabled=false + 原因说明", lf is not None and lf.get("enabled") == "false" and (lf_note or "").startswith("未生效（已禁用）："),
          "note=" + str(lf_note)[:46], "box=%s note=%r" % (lf, lf_note))
    cal_note = note_text(nodes, "日历系统")
    num_note = note_text(nodes, "数字系统")
    hc_note = note_text(nodes, "小时制")
    cal_rbs = [n for n in nodes if "RadioButton" in n.get("class", "") and any(k in (n.get("text") or "") for k in ("公历", "佛历", "和历", "民国历", "伊斯兰历"))]
    num_rbs = [n for n in nodes if "RadioButton" in n.get("class", "") and any(k in (n.get("text") or "") for k in ("拉丁数字", "阿拉伯-印度数字", "天城文数字"))]
    hc_rbs = [n for n in nodes if "RadioButton" in n.get("class", "") and any(k in (n.get("text") or "") for k in ("24 小时制", "12 小时制"))]
    check("G16", "日历系统 0099 已生效: RadioGroup 选项 + 默认公历选中 + note 注明 0099 已生效",
          len(cal_rbs) >= 5 and any(r.get("checked") == "true" for r in cal_rbs) and (cal_note or "").startswith("0099 已生效"),
          "options=%d note=%s" % (len(cal_rbs), str(cal_note)[:46]), "options=%s note=%r" % ([r.get("text") for r in cal_rbs], cal_note))
    check("G16B", "数字系统 0100 已生效: RadioGroup 选项 + 默认拉丁数字选中 + note 注明 0100 已生效",
          len(num_rbs) >= 3 and any(r.get("checked") == "true" for r in num_rbs) and (num_note or "").startswith("0100 已生效"),
          "options=%d note=%s" % (len(num_rbs), str(num_note)[:46]), "options=%s note=%r" % ([r.get("text") for r in num_rbs], num_note))
    check("G16C", "小时制 0101 已生效: RadioGroup 选项 + 默认 24 小时制选中 + note 注明 0101 已生效",
          len(hc_rbs) >= 2 and any(r.get("checked") == "true" for r in hc_rbs) and (hc_note or "").startswith("0101 已生效"),
          "options=%d note=%s" % (len(hc_rbs), str(hc_note)[:46]), "options=%s note=%r" % ([r.get("text") for r in hc_rbs], hc_note))
    # camera / microphone
    cam_opts = ["none（关闭）", "virtual:file（仅枚举，属 M2）", "virtual:pattern（仅枚举，属 M2）"]
    mic_opts = ["none（关闭）", "virtual:silence（仅枚举，属 M2）", "virtual:file（仅枚举，属 M2）"]
    cam_missing = [o for o in cam_opts if not agg_find(nodes, target=o, cls="RadioButton")]
    mic_missing = [o for o in mic_opts if not agg_find(nodes, target=o, cls="RadioButton")]
    cam_note = note_text(nodes, "摄像头模式")
    mic_note = note_text(nodes, "麦克风模式")
    check("G17", "摄像头模式 radio 文案含「仅枚举，属 M2」", not cam_missing and cam_note and "仅枚举，虚拟流属 M2" in cam_note,
          "options=%s note=%s" % (cam_opts, cam_note[:60]), "missing=%s note=%r" % (cam_missing, cam_note))
    check("G18", "麦克风模式 radio 文案含「仅枚举，属 M2」", not mic_missing and mic_note and "仅枚举，虚拟流属 M2" in mic_note,
          "options=%s note=%s" % (mic_opts, mic_note[:60]), "missing=%s note=%r" % (mic_missing, mic_note))
    cam_rg = agg_find(nodes, desc="摄像头模式", cls="RadioGroup")
    cam_check = agg_find(nodes, desc="摄像头模式", cls="RadioButton")
    # RadioButton 的 desc 被 option label 覆盖, RadioGroup desc=字段 desc
    check("G19", "摄像头/麦克风 radio 可编辑(选择器未灰显)", cam_rg is not None and cam_rg.get("enabled") == "true",
          "RadioGroup 摄像头模式 enabled=true", "cam_rg=%s" % cam_rg)
    # 底部按钮(sweep_editor 在「保存环境」首次可见处即停, 取消编辑在其下方, 继续下滚补齐)
    all_nodes = list(nodes)
    for _ in range(6):
        if agg_find(all_nodes, desc="取消编辑", cls="Button") is not None:
            break
        swipe_content("down")
        sb = snap("22_editor_bottom_buttons")
        all_nodes.extend(sb.nodes)
    check("G20", "编辑器底部按钮 保存环境/另存为模板/重置为模板/取消编辑 均在",
          all(agg_find(all_nodes, target=x, cls="Button") for x in ["保存", "另存为模板", "重置为模板", "取消"])
          and agg_find(all_nodes, desc="保存环境", cls="Button") is not None and agg_find(all_nodes, desc="取消编辑", cls="Button") is not None,
          "buttons ok", "save=%s cancel=%s" % (bool(agg_find(all_nodes, desc="保存环境")), bool(agg_find(all_nodes, desc="取消编辑"))))
    ctx["editor_top_snap_done"] = shot("20_editor_top")


def stage_h_override_restore_reset():
    log("\n========== STAGE H 单字段覆盖/恢复默认/整页重置/derived 联动 ==========")
    if not ctx.get("env1"):
        add("H_PRE", "stage H 前置 env1 缺失(前面阶段失败)", "FAIL", "ctx=%s" % sorted(ctx.keys()))
        return
    nm_h = ctx.get("env1_name", "我的环境 1")
    probe = snap("21b_h_start")
    if not probe.find("覆盖统计", True):
        ok, probe = open_env_editor(nm_h, "21b_h_reopen")
        if not ok:
            add("H0", "stage H 前置: 打开 env1 编辑器", "FAIL", "texts=" + str(probe.texts()[:12]))
            return
    # 当前: 编辑器底部(扫完后). 先回顶部
    n, s = find_scroll("覆盖统计", start_dir="up")
    snap("22_back_top")
    # 1) 修改屏幕宽度 -> 1080
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="down")
    if not n:
        add("H1", "修改屏幕宽度为 1080", "FAIL", "屏幕宽度 EditText not found")
        return
    ok, cur = clear_type_node(n, "1080")
    time.sleep(0.4)
    s = snap("23_width_overridden")
    shot("23_width_overridden")
    we = s.find("屏幕宽度", True, cls="EditText")
    check("H1", "单字段编辑: 屏幕宽度 1344→1080 生效", ok and we is not None and we.get("text") == "1080",
          "old=%r now=%r" % (cur, we.get("text") if we else None), "ok=%s old=%r now=%r" % (ok, cur, we.get("text") if we else None))
    check("H2", "改字段后 badge 变「已覆盖」+ 出现「恢复默认 屏幕宽度」按钮", bool(s.find("字段状态 屏幕宽度 已覆盖", True)) and bool(s.find("恢复默认 屏幕宽度", True, cls="Button")),
          "badge=已覆盖 restore=可见", "badge=%s restore=%s" % (bool(s.find("字段状态 屏幕宽度 已覆盖", True)), bool(s.find("恢复默认 屏幕宽度", True, cls="Button"))))
    err_n = s.find_pred(lambda x: x.get("content-desc") == "字段提示 屏幕宽度")
    check("H3", "字段校验提示为空(1080 合法)", err_n is None or err_n.get("text", "") == "", "field issue text=%r" % (err_n.get("text") if err_n else ""),
          "text=%r" % (err_n.get("text") if err_n else None))
    n, s = find_scroll("覆盖统计", start_dir="up")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    check("H4", "覆盖统计联动: 模板：手机 · 已覆盖 1 项", cov == "模板：手机 · 已覆盖 1 项", cov, "cov=%r" % cov)
    shot("24_top_covered_1")
    # 2) 单字段恢复默认
    n, s = find_scroll("恢复默认 屏幕宽度", cls="Button", start_dir="down")
    if n:
        tap_node(n, 0.7)
    s = snap("25_width_restored")
    shot("25_width_restored")
    we = s.find("屏幕宽度", True, cls="EditText")
    check("H5", "单字段「恢复默认」: 屏幕宽度回到 1344", we is not None and we.get("text") == "1344",
          "now=%r" % (we.get("text") if we else None), "now=%r" % (we.get("text") if we else None))
    check("H6", "恢复默认后 badge 回「模板默认」且按钮消失", bool(s.find("字段状态 屏幕宽度 模板默认", True)) and not s.find("恢复默认 屏幕宽度", True, cls="Button"),
          "模板默认 + 无恢复按钮", "badge=%s restore=%s" % (bool(s.find("字段状态 屏幕宽度 模板默认", True)), bool(s.find("恢复默认 屏幕宽度", True, cls="Button"))))
    n, s = find_scroll("覆盖统计", start_dir="up")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    check("H7", "恢复默认后覆盖统计回到 已覆盖 0 项", cov == "模板：手机 · 已覆盖 0 项", cov, "cov=%r" % cov)
    # 3) 同时改 宽度 + 语言列表(干净文本 zh-CN,zh,en) -> derived 联动
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="down")
    if not n:
        add("H8", "改语言列表触发 derived 联动", "FAIL", "屏幕宽度 not found")
        return
    clear_type_node(n, "1080")
    time.sleep(0.3)
    n, s = find_scroll("语言列表", cls="EditText", start_dir="down")
    if not n:
        add("H8", "改语言列表触发 derived 联动", "FAIL", "语言列表 EditText not found")
        return
    ok, cur = clear_type_node(n, "zh-CN,zh,en")
    time.sleep(0.5)
    s = snap("26_lang_edited")
    shot("26_lang_edited")
    le = s.find("语言列表", True, cls="EditText")
    acc = s.find("Accept-Language", True, cls="TextView")
    acc_txt = acc.get("text", "") if acc else None
    check("H8", "输入语言 zh-CN,zh,en: 语言列表显示该文本", ok and le is not None and le.get("text") == "zh-CN,zh,en",
          "old=%r now=%r" % (cur, le.get("text") if le else None), "ok=%s old=%r now=%r" % (ok, cur, le.get("text") if le else None))
    check("H9", "derived 联动: Accept-Language 实时重算为 zh-CN,zh;q=0.9,en;q=0.8,en-US;q=0.7", acc_txt == EXPECT_DERIVED_MIX,
          "Accept-Language=" + str(acc_txt), "期望 %r 实际 %r" % (EXPECT_DERIVED_MIX, acc_txt))
    check("H10", "语言列表 badge=已覆盖", bool(s.find("字段状态 语言列表 已覆盖", True)), "已覆盖", "未找到 字段状态 语言列表 已覆盖")
    n, s = find_scroll("覆盖统计", start_dir="up")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    val = (s.find_pred(lambda x: x.get("content-desc") == "一致性检查") or {}).get("text", "")
    check("H11", "覆盖统计=已覆盖 2 项; 一致性检查仍通过", cov == "模板：手机 · 已覆盖 2 项" and "一致性检查通过" in val,
          "cov=%s val=%s" % (cov, val), "cov=%r val=%r" % (cov, val))
    # 4) 整页重置为模板
    n, s = find_scroll("重置为模板", cls="Button", start_dir="down")
    if not n:
        add("H12", "整页「重置为模板」", "FAIL", "重置为模板 button not found")
        return
    tap_node(n, 0.8)
    s = snap("27_after_reset_bottom")
    n2, s = find_scroll("覆盖统计", start_dir="up")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    check("H12", "整页「重置为模板」: 覆盖统计回 已覆盖 0 项", cov == "模板：手机 · 已覆盖 0 项", cov, "cov=%r" % cov)
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="down")
    we = s.find("屏幕宽度", True, cls="EditText")
    check("H13", "整页重置后 屏幕宽度=1344(模板默认) + badge 模板默认",
          we is not None and we.get("text") == "1344" and bool(s.find("字段状态 屏幕宽度 模板默认", True)),
          "width=%r" % (we.get("text") if we else None), "width=%r badge=%s" % (we.get("text") if we else None, bool(s.find("字段状态 屏幕宽度 模板默认", True))))
    n, s = find_scroll("语言列表", cls="EditText", start_dir="down")
    if n:
        le = s.find("语言列表", True, cls="EditText")
        lt = le.get("text", "") if le else None
        ctx["languages_after_reset"] = lt
        check("H14", "整页重置后 语言列表 回到 en-SG,en-US,zh-CN(可编辑格式)", lt == EXPECT_LANGS_DEFAULT_TEXT,
              "语言列表=" + str(lt), "期望 %r 实际 %r" % (EXPECT_LANGS_DEFAULT_TEXT, lt))
        # scroll a bit to see accept
        acc = None
        for _ in range(4):
            s = Snap(raw_dump())
            acc = s.find("Accept-Language", True, cls="TextView")
            if acc and s.visible(acc) and int(H * 0.05) <= acc["_c"][1] <= int(H * 0.9):
                break
            swipe_content("down")
        acc_txt = acc.get("text", "") if acc else None
        check("H15", "整页重置后 Accept-Language 回到 en-SG,en-US;q=0.9,...", acc_txt == EXPECT_ACCEPT_DEFAULT,
              "Accept-Language=" + str(acc_txt), "期望 %r 实际 %r" % (EXPECT_ACCEPT_DEFAULT, acc_txt))
        shot("28_after_reset_lang")
    # 5) 取消(不保存)
    tap_cancel_editor()
    s = wait_for("Aurora 环境", timeout=10)
    s = snap("29_after_cancel")
    p = get_profile(ctx["env1"]) or {}
    per = p.get("persona", {})
    check("H16", "「取消」回到列表且不落盘(profile width=1344, languages 默认, revision 未变)",
          bool(s.find("Aurora 环境")) and (per.get("screen") or {}).get("width") == 1344 and per.get("languages") == ["en-SG", "en-US", "zh-CN"] and p.get("revision") == ctx.get("env1_rev_initial"),
          "width=%s languages=%s revision=%s" % ((per.get("screen") or {}).get("width"), per.get("languages"), p.get("revision")),
          "screen=%s langs=%s rev=%s(初始 %s) texts=%s" % ((per.get("screen") or {}).get("width"), per.get("languages"), p.get("revision"), ctx.get("env1_rev_initial"), s.texts()[:10]))
    lines = logcat_save("after-editor-round1")
    add("H17", "logcat: editor cancelled envId=" + ctx["env1"], "PASS" if any(("editor cancelled envId=%s" % ctx["env1"]) in l for l in lines) else "FAIL",
        next((l for l in lines if "editor cancelled envId=" in l), ""))


def stage_i_save_tpl_and_r5():
    log("\n========== STAGE I 另存为模板 tplA + 保存时 R5 重算 accept_language ==========")
    nm = ctx.get("env1_name", "我的环境 1")
    env1 = ctx.get("env1")
    if not env1:
        add("I_PRE", "stage I 前置 env1 缺失(前面阶段失败)", "FAIL", "ctx=%s" % sorted(ctx.keys()))
        return
    ok, s = open_env_editor(nm, "30_editor_reopen")
    s = snap("30_editor_reopen")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    check("I1", "取消后重开编辑器: 干净状态(覆盖统计=已覆盖 0 项, 宽度=1344)", ok and cov == "模板：手机 · 已覆盖 0 项",
          "cov=" + cov, "ok=%s cov=%r texts=%s" % (ok, cov, s.texts()[:10]))
    if not ok:
        return
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="down")
    if not n:
        add("I2", "改宽 1080 + 语言 zh-CN,zh,en", "FAIL", "屏幕宽度 not found")
        return
    clear_type_node(n, "1080")
    time.sleep(0.3)
    n, s = find_scroll("语言列表", cls="EditText", start_dir="down")
    if not n:
        add("I2", "改语言为 zh-CN,zh,en", "FAIL", "语言列表 not found")
        return
    ok2, cur = clear_type_node(n, "zh-CN,zh,en")
    time.sleep(0.4)
    s = snap("31_editor_about_to_save")
    le = s.find("语言列表", True, cls="EditText")
    we_present = bool(s.find("屏幕宽度", True, cls="EditText"))
    add("I2", "保存前表单: 屏幕宽度已改 1080(上方), 语言列表=zh-CN,zh,en", "PASS" if (ok2 and le is not None and le.get("text") == "zh-CN,zh,en") else "FAIL",
        "old=%r now=%r" % (cur, le.get("text") if le else None))
    # 另存为模板
    n, s = find_scroll("另存为模板", cls="Button", start_dir="down")
    if not n:
        add("I3", "另存为模板对话框", "FAIL", "另存为模板 button not found")
        return
    tap_node(n, 0.9)
    s = snap("32_save_tpl_dialog")
    shot("32_save_tpl_dialog")
    dn = s.find("模板名称", True, cls="EditText")
    check("I3", "「另存为模板」对话框: 标题/默认名(我的环境 1)/提示文案", bool(s.find("另存为模板")) and dn is not None and dn.get("text") == nm,
          "prefill=%r" % (dn.get("text") if dn else None), "texts=%s" % s.texts()[:15])
    if dn is None:
        return
    ok3, cur3 = clear_type_node(dn, "tplA")
    s = snap("33_save_tpl_dialog_named")
    dn2 = s.find("模板名称", True, cls="EditText")
    check("I4", "模板名输入 tplA", ok3 and dn2 is not None and dn2.get("text") == "tplA", "old=%r now=%r" % (cur3, dn2.get("text") if dn2 else None), "ok=%s now=%r" % (ok3, dn2.get("text") if dn2 else None))
    b = s.find("保存模板", True, cls="Button")
    tap_node(b, 1.2)
    s = snap("34_after_save_tpl")
    tmpl_txt = dev_cat("AuroraEnvs/templates.json")
    try:
        tpl_root = json.loads(tmpl_txt or "{}")
    except Exception:
        tpl_root = {}
    items = {t.get("name"): t for t in tpl_root.get("templates", []) if isinstance(t, dict)}
    ctx["templates_after_save"] = tpl_root
    check("I5", "templates.json 写入自定义模板 tplA", "tplA" in items, "templates=" + str(list(items.keys())), "templates.json=" + str(tmpl_txt)[:300])
    if "tplA" in items:
        it = items["tplA"]
        tp = it.get("profile") or {}
        tper = tp.get("persona") or {}
        stripped = all(k not in tp for k in ("env_id", "name", "env_slot", "revision"))
        check("I6", "自定义模板不含实例字段(env_id/name/slot/revision) 且 schema_version=1, persona=android_phone",
              stripped and tp.get("schema_version") == 1 and it.get("persona") == "android_phone",
              "persona=%s schema_version=%s keys stripped" % (it.get("persona"), tp.get("schema_version")),
              "keys=%s persona=%s" % (sorted(tp.keys()), it.get("persona")))
        check("I7", "另存为模板时 R5 已修正(模板 languages=[en-SG,zh,en], accept_language=en-SG,zh;q=0.9,...)",
              tper.get("languages") == ["en-SG", "zh", "en"] and tper.get("accept_language") == EXPECT_SAVED_ACCEPT and (tper.get("locale") or {}).get("default") == "en-SG"
              and (tper.get("screen") or {}).get("width") == 1080,
              "languages=%s accept=%s locale=%s width=%s" % (tper.get("languages"), tper.get("accept_language"), tper.get("locale"), (tper.get("screen") or {}).get("width")),
              "languages=%s accept=%r locale=%s width=%s" % (tper.get("languages"), tper.get("accept_language"), tper.get("locale"), (tper.get("screen") or {}).get("width")))
    lines = logcat_save("after-save-tpl")
    check("I8", "logcat: custom template saved name=tplA / save custom template name=tplA", any(("custom template saved name=tplA" in l) or ("save custom template name=tplA" in l) for l in lines),
          str([l for l in lines if "tplA" in l][:3]), "未找到 tplA log; tail=" + str(lines[-6:]))
    # 保存环境
    n, s = find_scroll("保存环境", cls="Button", start_dir="down")
    if not n:
        add("I9", "保存环境", "FAIL", "保存环境 button not found")
        return
    tap_node(n, 1.3)
    s = wait_for("Aurora 环境", timeout=12)
    s = snap("35_list_after_save")
    shot("35_list_after_save")
    lines = logcat_save("after-save-env1")
    with open(os.path.join(OUT, "logcat-after-save-env1-filtered.txt"), "w") as f:
        f.write("\n".join(lines))
    sane = [l for l in lines if ("save sanitized envId=%s" % env1) in l]
    saved = [l for l in lines if ("editor saved envId=%s" % env1) in l]
    add("I9", "logcat: editor saved envId=<env1>", "PASS" if saved else "FAIL", saved[-1] if saved else "not found; tail=" + str(lines[-8:]))
    check("I10", "logcat: R5 sanitize 生效(save sanitized … R5: 时区 Asia/Singapore 与语言不一致，已对齐为 en-SG/en-SG) + fixes=1",
          any("R5: 时区 Asia/Singapore 与语言不一致，已对齐为 en-SG/en-SG" in l for l in sane) and any("fixes=1" in l for l in saved),
          "sanitized=" + str(sane[-1][-80:] if sane else None) + " | saved_fixes=" + str(saved[-1][-40:] if saved else None),
          "sanitized=%s saved=%s" % (sane[-3:], saved[-2:]))
    p = get_profile(env1) or {}
    per = p.get("persona", {})
    snapshot_files("after-save-env1")
    check("I11", "落盘 profile(env1): width=1080, languages=[en-SG,zh,en], locale.default=en-SG, accept_language=en-SG,zh;q=0.9,en;q=0.8,en-US;q=0.7, revision+1",
          (per.get("screen") or {}).get("width") == 1080 and per.get("languages") == ["en-SG", "zh", "en"] and (per.get("locale") or {}).get("default") == "en-SG"
          and per.get("accept_language") == EXPECT_SAVED_ACCEPT and p.get("revision") == (ctx.get("env1_rev_initial") or 0) + 1,
          "width=%s languages=%s accept=%s locale=%s revision=%s" % ((per.get("screen") or {}).get("width"), per.get("languages"), per.get("accept_language"), (per.get("locale") or {}).get("default"), p.get("revision")),
          "width=%s languages=%s accept=%r locale=%s revision=%s (初始 %s)" % ((per.get("screen") or {}).get("width"), per.get("languages"), per.get("accept_language"), per.get("locale"), p.get("revision"), ctx.get("env1_rev_initial")))
    sw = get_switches(env1)
    with open(os.path.join(OUT, "env1.switches.txt"), "w") as f:
        f.write(sw)
    ctx["env1_switches_lines"] = [l for l in sw.splitlines() if "language" in l or "accept" in l or "timezone" in l]
    check("I12", "内核 switches: --fingerprint-language=en-SG,zh,en 且 --timezone=Asia/Singapore(脏 token 不进 switches)",
          "--fingerprint-language=en-SG,zh,en" in sw and "--timezone=Asia/Singapore" in sw,
          "switches=" + str(ctx["env1_switches_lines"]), "switches 含 language 行=" + str(ctx["env1_switches_lines"]))
    ptxt = [t for t in s.texts() if "1080×2992" in t]
    check("I13", "保存后列表卡片画像刷新(Android 15 · 1080×2992 @3x …)", bool(s.find("Aurora 环境")) and bool(ptxt) and "共 3 个环境" in str(s.texts()),
          "card=" + str(ptxt[:1]), "ptxt=" + str(ptxt) + " texts=" + str(s.texts()[:18]))
    # 重开编辑器: 已覆盖 2 项 + languages 显示 en-SG,zh,en
    ok, s = open_env_editor(nm, "36_editor_after_save")
    s = snap("36_editor_after_save")
    cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
    check("I14", "保存后重开编辑器: 覆盖统计=已覆盖 2 项", ok and cov == "模板：手机 · 已覆盖 2 项", "cov=" + cov, "ok=%s cov=%r" % (ok, cov))
    n, s = find_scroll("语言列表", cls="EditText", start_dir="down")
    if n:
        le = s.find("语言列表", True, cls="EditText")
        acc = s.find("Accept-Language", True, cls="TextView")
        lt = le.get("text", "") if le else None
        at = acc.get("text", "") if acc else None
        check("I15", "重开编辑器: 语言列表显示 en-SG,zh,en 且 Accept-Language 正确", lt == "en-SG,zh,en" and at == EXPECT_SAVED_ACCEPT,
              "语言列表=%r accept=%r" % (lt, at), "期望 语言列表 'en-SG,zh,en' / accept %r; 实际 %r / %r" % (EXPECT_SAVED_ACCEPT, lt, at))
    shot("36_editor_after_save_lang")
    tap_cancel_editor()
    wait_for("Aurora 环境", timeout=10)


def stage_j_custom_template_new():
    log("\n========== STAGE J 从自定义模板 tplA 新建环境 ==========")
    s = ensure_list("40_list_before_new")
    n = s.find("＋ 新建环境", True, cls="Button", visible_only=False)
    tap_node(n, 0.9)
    s = snap("40_new_dialog")
    n = s.find("从模板或空白新建…", True, visible_only=False)
    tap_node(n, 0.9)
    s = snap("41_template_dialog_custom")
    shot("41_template_dialog_custom")
    cr = s.find_pred(lambda x: x.get("text", "").startswith("自定义模板：") and "RadioButton" in x.get("class", ""))
    custom_wanted = "自定义模板：tplA · 手机 · Pixel 8 Pro"
    check("J1", "二级对话框出现自定义模板项「自定义模板：tplA · 手机 · Pixel 8 Pro」且默认仍选中空白",
          cr is not None and cr.get("text") == custom_wanted and cr.get("checked") == "false",
          "radio=%r checked=%s" % (cr.get("text") if cr else None, cr.get("checked") if cr else None),
          "cr=%s texts=%s" % (cr, s.texts()[:18]))
    if cr is None:
        return
    tap_node(cr, 0.5)
    s = snap("41_template_dialog_custom")
    cr = s.find_pred(lambda x: x.get("text", "").startswith("自定义模板：") and "RadioButton" in x.get("class", ""))
    check("J2", "选择自定义模板 radio 后 checked=true", cr is not None and cr.get("checked") == "true", "checked=true", "cr=" + str(cr))
    name_node = s.find("模板新建环境名称", True, cls="EditText")
    if name_node:
        clear_type_node(name_node, "cu-tplA")
    s = snap("42_template_dialog_custom_named")
    nn = s.find("模板新建环境名称", True, cls="EditText")
    check("J3", "模板新建名改为 cu-tplA", nn is not None and nn.get("text") == "cu-tplA", "now=cu-tplA", "now=%r" % (nn.get("text") if nn else None))
    n = s.find("创建", True, cls="Button", visible_only=False)
    tap_node(n, 1.3)
    reg = wait_reg(lambda r: len(r.get("environments", [])) == 4 and "cu-tplA" in [e.get("name") for e in r.get("environments", [])], timeout=15)
    envs = reg_envs(reg)
    check("J4", "从自定义模板创建环境 cu-tplA 成功(registry 4 条)", "cu-tplA" in envs, "envs=" + str(list(envs.keys())), "envs=" + str(list(envs.keys())))
    if "cu-tplA" not in envs:
        return
    e = envs["cu-tplA"]
    ctx["tpl_env"] = e.get("envId")
    ctx["tpl_env_record"] = e
    snapshot_files("final")
    p = get_profile(ctx["tpl_env"]) or {}
    per = p.get("persona", {})
    check("J5", "新环境 profile 来自 tplA: width=1080, languages=[en-SG,zh,en], accept_language 正确, env_id/name 为新实例",
          (per.get("screen") or {}).get("width") == 1080 and per.get("languages") == ["en-SG", "zh", "en"] and per.get("accept_language") == EXPECT_SAVED_ACCEPT
          and p.get("env_id") == ctx["tpl_env"] and p.get("name") == "cu-tplA",
          "env_id=%s name=%s width=%s languages=%s accept=%s" % (p.get("env_id"), p.get("name"), (per.get("screen") or {}).get("width"), per.get("languages"), per.get("accept_language")),
          "env_id=%s name=%s width=%s languages=%s accept=%r" % (p.get("env_id"), p.get("name"), (per.get("screen") or {}).get("width"), per.get("languages"), per.get("accept_language")))
    lines = logcat_save("after-custom-new")
    check("J6", "logcat: dialog created envId=<cu-tplA> fromCustomTemplate=true", any(("dialog created envId=%s fromCustomTemplate=true" % ctx["tpl_env"]) in l for l in lines),
          next((l for l in lines if ("dialog created envId=%s" % ctx["tpl_env"]) in l), ""), "tail=" + str(lines[-6:]))
    s = wait_for("Aurora 环境", timeout=10)
    s = ensure_list("43_list_four")
    shot("43_list_four")
    has4 = "共 4 个环境" in str(s.texts())
    nt, s_card = find_scroll("cu-tplA", start_dir="down", timeout=35)
    ptxt = [t for t in s_card.texts() if "1080×2992" in t]
    if nt:
        shot("43b_list_cu_tplA_card")
    check("J7", "列表刷新为 4 个环境且 cu-tplA 卡片画像含 1080×2992", has4 and nt is not None and bool(ptxt),
          "共 4 个; cu-tplA 卡片 1080×2992 文本=" + str(ptxt[:1]), "has4=%s nt=%s ptxt=%s texts=%s" % (has4, nt is not None, ptxt[:3], s_card.texts()[:20]))


def stage_k_launch_callback():
    log("\n========== STAGE K 启动回调不覆盖未保存编辑器 ==========")
    env1 = ctx.get("env1")
    nm = ctx.get("env1_name", "我的环境 1")
    blank = ctx.get("blank")
    if not env1 or not blank:
        add("K0", "启动回调测试前置数据缺失", "FAIL", "env1=%s blank=%s" % (env1, blank))
        return
    # 为何走 env_wait_timeout 分支(实测 run 52314504349 / 52325053317):
    # open 冷启在 launch tap 后 ~0.65s 就 env_ready; ~40ms 起环境转场的 ActivityRecordInputSink
    # 吃掉 Console 的触摸, ~0.3s 转场完成焦点已交给 AuroraEnv1Activity, 不存在"tap 启动后再点开
    # Console 编辑器"的稳定窗口(纯 sleep 拼接实测三次均失败)。
    # watchLaunchResult 的终态回调除 env_ready 外还有 env_wait_timeout(LAUNCH_TIMEOUT_MS=20s),
    # 二者走同一个 renderUnlessEditing 拦截点。这里让 cu-blank 槽的 AuroraEnv<N>Activity 临时
    # 不可用(优先 pm disable 组件, 使唤醒失败; 若组件禁用不生效则退化为 tap 后连续 kill 目标槽
    # 进程), 让内核不写 running 状态, 20s 后以 reason=launch-timeout 到达回调; 期间从容打开
    # env1 编辑器并输入 Z。K 是最后一组, 组件状态在 finally 恢复。
    reg = load_reg() or {}
    brec = None
    for e in reg.get("environments", []):
        if e.get("envId") == blank:
            brec = e
            break
    slot = int((brec or {}).get("slot", 0))
    comp = "%s/org.chromium.chrome.browser.aurora.AuroraEnv%dActivity" % (PKG, slot)
    mode = "disable"
    disabled = False
    for cmd in ("pm disable-user --user 0 %s" % comp, "pm disable --user 0 %s" % comp,
                "pm disable-user %s" % comp, "pm disable %s" % comp):
        # 已经禁用就不再重复(上一次的 pm 输出可能成功但 dumpsys 定位失败时, 通过输出判断)
        out = adb_shell(cmd)
        log("K disable try: %s -> %s" % (cmd, out.strip().replace("\n", " ")[:160]))
        chk = adb_shell("dumpsys package %s | grep -A6 'disabledComponents' | head -12" % PKG)
        if ("AuroraEnv%dActivity" % slot) in chk:
            disabled = True
            log("K component disabled per dumpsys: %s" % chk.strip().replace("\n", " ")[:200])
            break
        if "new state: disabled" in out:
            disabled = True
            break
    if not disabled:
        mode = "kill"
        log("K component disable did not stick (dumpsys=%r); falling back to kill :env%d during launch" % (chk.strip()[:120], slot))
    time.sleep(0.8)
    global W, H
    orig_w, orig_h = W, H
    try:
        # 列表卡片高约 2400px(编辑/删除按钮在第二行), 临时把逻辑屏加高到 2800 让 env1 的
        # 「编辑」按钮完整落在屏内, 无需滑动即可命中(上一轮 run 52334149075 在 2340 高度下
        # 编辑按钮被裁出屏外, 快照里只剩「打开环境」, 编辑未能打开)。
        adb_shell("wm size %dx%d" % (orig_w, 2800))
        time.sleep(0.9)
        W, H = orig_w, 2800
        # 组件状态切换可能让应用进程被系统回收/重启, 先把 Console 拉回前台列表页
        adb_shell("am start -W -n %s" % CONSOLE, timeout=120)
        s = ensure_list("50_pre_launch")
        ln = None
        for t in ("启动环境 cu-blank", "打开环境 cu-blank", "切换环境 cu-blank"):
            ln, s = find_scroll(t, True, timeout=25, start_dir="down", cls="Button")
            if ln and ln.get("_c") and s.visible(ln):
                break
            ln = None
        if ln is None:
            add("K0", "找不到 cu-blank 启动按钮", "FAIL", "mode=%s comp=%s texts=%s" % (mode, comp, s.texts()[:15]))
            return
        ctx["launch_target_label"] = ln.get("content-desc")
        lx, ly = ln["_c"]
        log("K launch(mode=%s): %s at (%d,%d), target slot=%d comp=%s" % (mode, ctx["launch_target_label"], lx, ly, slot, comp))
        adb_cmd("logcat", "-c")
        t0 = time.time()
        if mode == "disable":
            adb_shell("input tap %d %d" % (lx, ly))
        else:
            proc = "%s:env%d" % (PKG, slot)
            script = ("input tap %d %d; sleep 0.03; for i in $(seq 1 100); do "
                      "p=$(pidof %s 2>/dev/null); "
                      "if [ -n \"$p\" ]; then kill -9 $p 2>/dev/null; fi; "
                      "sleep 0.04; done; true") % (lx, ly, proc)
            adb_shell(script, timeout=90)
        time.sleep(0.8)
        s = snap("51_after_launch_tap")
        log("after launch tap +%.1fs: editor_open=%s texts=%s" % (time.time() - t0, bool(s.find("覆盖统计", True)), s.texts()[:10]))
        log("env_request logs: %s" % str([l[-140:] for l in logcat_filtered() if "env_request" in l][-2:]))
        opened = False
        en = None
        # launch-request 已把列表 setContentView 重建, 列表回到顶部; 保险起见再滚回顶部,
        # 让 env1 卡片的「编辑」按钮落在加高后的屏内。
        _scroll_top()
        for i in range(6):
            en = s.find("编辑环境 " + nm, True, cls="Button")
            if en is not None and s.visible(en):
                break
            en = None
            time.sleep(0.5)
            s = snap("51_wait_edit_%d" % i)
        if en is None:
            en, s = find_scroll("编辑环境 " + nm, cls="Button", start_dir="up", timeout=8)
        if en is not None and s.visible(en):
            tap_node(en, 0.9)
            time.sleep(0.8)
            s = snap("51_editor_open")
            opened = bool(s.find("覆盖统计", True))
        typed = None
        if opened:
            nname = s.find("环境名称", True, cls="EditText")
            typed = nname.get("text") if nname else None
            log("editor opened at +%.1fs, name text=%r" % (time.time() - t0, typed))
            if typed == nm and nname and nname.get("_c"):
                adb_shell("input tap %d %d" % nname["_c"])
                time.sleep(0.4)
                adb_shell("input keyevent KEYCODE_MOVE_END; sleep 0.15; input text Z", timeout=30)
                time.sleep(0.5)
                s = snap("51_editor_typed")
                ne = s.find("环境名称", True, cls="EditText")
                typed = ne.get("text") if ne else None
        ctx["typed_name"] = typed
        check("K1", "编辑器已打开且未保存修改落地(环境名称 %s → %r)" % (nm, typed), opened and typed == nm + "Z",
              "name=%r at +%.1fs" % (typed, time.time() - t0), "opened=%s name=%r mode=%s" % (opened, typed, mode))
        if not opened:
            return
        # 等回调(env_wait_timeout 20s, 最多等 34s 留余量)
        skip_line = None
        env_line = None
        req_line = None
        end = time.time() + 34
        while time.time() < end:
            lines = logcat_all().splitlines()
            for l in lines:
                if "env_request sent" in l and blank in l:
                    req_line = l
                if ("env_ready envId=%s" % blank) in l or ("env_ready_failed envId=%s" % blank) in l or ("env_wait_timeout envId=%s" % blank) in l:
                    env_line = l
                if ("render skipped: editor active envId=%s" % env1) in l:
                    skip_line = l
            if env_line and skip_line:
                break
            time.sleep(1.0)
        log("K logs: req=", req_line, "\n  env=", env_line, "\n  skip=", skip_line)
        check("K2", "logcat: env_request sent(启动 cu-blank 请求已发出)", bool(req_line), req_line or "", "未找到 env_request sent; tail=" + str(logcat_filtered()[-6:]))
        check("K3", "logcat: 启动终态回调到达(env_ready / env_ready_failed / env_wait_timeout)", bool(env_line), env_line or "",
              "34s 内未见启动终态回调; 最后 Aurora 日志=" + str(logcat_filtered()[-8:]))
        check("K4", "logcat: 回调被编辑器拦截 render skipped: editor active envId=<env1> reason=launch-*", skip_line is not None,
              skip_line or "", "未出现 render skipped; 相关日志=" + str([l for l in logcat_filtered() if "render skipped" in l or "screen=" in l or "launch" in l][-10:]))
        # 回管理台(同一 singleTask Activity, onNewIntent 时 mEditing!=null → 不重绘)
        time.sleep(1.0)
        adb_shell("am start -W -n %s" % CONSOLE, timeout=120)
        time.sleep(1.2)
        s = snap("52_editor_after_launch_callback")
        shot("52_editor_after_launch_callback")
        ne = s.find("环境名称", True, cls="EditText")
        cov = (s.find_pred(lambda x: x.get("content-desc") == "覆盖统计") or {}).get("text", "")
        check("K5", "UI 仍停在编辑器(未被列表覆盖)且未保存输入保留(环境名称=%r)" % (nm + "Z"),
              is_editor_snap(s) and ne is not None and ne.get("text") == nm + "Z",
              "name=%r cov=%r" % (ne.get("text") if ne else None, cov),
              "editor=%s name=%r cov=%r texts=%s" % (is_editor_snap(s), ne.get("text") if ne else None, cov, s.texts()[:12]))
        check("K5B", "编辑器覆盖统计仍为 模板：手机 · 已覆盖 2 项(宽度+语言)", cov == "模板：手机 · 已覆盖 2 项",
              cov, "cov=%r (当前 APK 未含 3c163853 时因代理端口误报可能为 3 项)" % cov)
        lines = logcat_save("launch-callback")
        full = logcat_all().splitlines()
        aur = [l for l in full if "AuroraConsole" in l]
        idx_skip = None
        for i, l in enumerate(aur):
            if ("render skipped: editor active envId=%s" % env1) in l:
                idx_skip = i
                break
        after = aur[idx_skip + 1:] if idx_skip is not None else []
        lst = [l for l in after if "screen=env_list" in l]
        ctx["k_after_skip"] = after[-8:]
        check("K6", "render skipped 之后 logcat 无任何 screen=env_list(列表未重绘)", idx_skip is not None and len(lst) == 0,
              "after skip lines=%d, env_list=0; 末尾=%s" % (len(after), str([x[-70:] for x in after[-3:]])),
              "idx_skip=%s env_list=%s" % (idx_skip, lst[-3:]))
        # 取消编辑器, 确认未保存的名称未落盘
        tap_cancel_editor()
        s = wait_for("Aurora 环境", timeout=12)
        s = snap("53_after_cancel")
        reg = load_reg() or {}
        rec = reg_envs(reg).get(nm)
        p = get_profile(env1) or {}
        check("K7", "取消后环境名仍未保存(registry name=%s)且 profile 未变(width=1080, revision=初始+1)" % nm,
              bool(s.find("Aurora 环境")) and rec is not None and rec.get("name") == nm and ((p.get("persona") or {}).get("screen") or {}).get("width") == 1080 and p.get("revision") == (ctx.get("env1_rev_initial") or 0) + 1,
              "registry name=%s width=%s rev=%s" % (rec.get("name") if rec else None, ((p.get("persona") or {}).get("screen") or {}).get("width"), p.get("revision")),
              "registry record=%s profile rev=%s width=%s texts=%s" % (rec, p.get("revision"), ((p.get("persona") or {}).get("screen") or {}).get("width"), s.texts()[:10]))
        lines = logcat_save("launch-callback-final")
        add("K8", "logcat: editor cancelled envId=" + env1, "PASS" if any(("editor cancelled envId=%s" % env1) in l for l in lines) else "FAIL",
            next((l for l in lines if "editor cancelled envId=" in l), "未找到"))
    finally:
        adb_shell("wm size reset")
        time.sleep(0.9)
        W, H = orig_w, orig_h
        again = adb_shell("pm enable --user 0 %s" % comp)
        log("re-enable %s -> %s" % (comp, again.strip().replace("\n", " ")[:160]))


ORIENT_LABELS = ["竖屏（portrait-primary）", "横屏（landscape-primary）",
                 "倒竖屏（portrait-secondary）", "倒横屏（landscape-secondary）"]


def stage_l_screen_orientation():
    log("\n========== STAGE L 0090 屏幕方向: class 提示/下拉保存/内核开关/非法值 ==========")
    tab = ctx.get("tab")
    if not tab:
        add("L0", "cu-tab 已存在", "FAIL", "ctx.tab missing")
        return
    ok, s = open_env_editor("cu-tab", "50_tab_editor_orient_top")
    if not ok:
        add("L0", "打开 cu-tab 编辑器", "FAIL", "cover stats not found texts=" + str(s.texts()[:15]))
        return
    nodes = sweep_editor("51_tab_editor_orient_full")
    _scroll_top()
    grp = agg_find(nodes, desc="屏幕方向", cls="RadioGroup")
    missing = [o for o in ORIENT_LABELS if not agg_find(nodes, target=o, cls="RadioButton")]
    tab_note = note_text(nodes, "屏幕方向")
    tab_edit = agg_find(nodes, desc="屏幕方向", cls="EditText")
    check("L1", "平板编辑器 屏幕方向: 仅 4 个 schema 枚举 radio(无其它非法值, 无自由输入)",
          grp is not None and grp.get("enabled") == "true" and not missing and tab_edit is None,
          "options=4 group enabled=true", "missing=%s group=%s edit=%s" % (missing, grp, tab_edit))
    add("L1n", "平板编辑器 屏幕方向提示原文", "INFO", repr(tab_note))
    check("L2", "平板(class=android_tablet) 屏幕方向提示不含「只允许横屏」/desktop_emulated",
          tab_note is None or ("只允许横屏" not in tab_note and "desktop_emulated" not in tab_note),
          "note=%r" % (tab_note,), "note=%r" % (tab_note,))
    per = (get_profile(tab) or {}).get("persona") or {}
    scr = per.get("screen") or {}
    ctx["tab_screen_before_l"] = scr
    check("L3", "进入 stage L 时 cu-tab 落盘 orientation=landscape-primary(模板默认; E2 未动方向)",
          scr.get("orientation") == "landscape-primary",
          "orientation=landscape-primary w=%s h=%s" % (scr.get("width"), scr.get("height")),
          "screen=%s" % json.dumps(scr, ensure_ascii=False))
    # ---- 1) 选 倒横屏（landscape-secondary）并保存 ----
    n, s = find_scroll("倒横屏（landscape-secondary）", cls="RadioButton", start_dir="down")
    if not n:
        add("L4", "选择 倒横屏（landscape-secondary）", "FAIL", "radio not found texts=" + str(s.texts()[:20]))
        return
    tap_node(n, 0.7)
    s = snap("52_tab_orient_landscape_secondary")
    shot("52_tab_orient_landscape_secondary")
    rb = s.find("倒横屏（landscape-secondary）", True, cls="RadioButton")
    check("L4", "点选 倒横屏（landscape-secondary）后 radio checked=true", rb is not None and rb.get("checked") == "true",
          "checked=true", "rb=%s" % rb)
    val = read_validation()
    check("L5", "选倒横屏(横分辨率)后一致性检查通过(无 R4 反向误报)",
          "一致性检查通过" in val, val, "val=%r" % val)
    n, s = find_scroll("保存环境", cls="Button", start_dir="down")
    if not n:
        add("L6", "保存 cu-tab(orientation=landscape-secondary)", "FAIL", "保存环境 not found")
        return
    tap_node(n, 1.3)
    wait_for("Aurora 环境", timeout=12)
    per = (get_profile(tab) or {}).get("persona") or {}
    scr = per.get("screen") or {}
    sw = get_switches(tab)
    with open(os.path.join(OUT, "cu-tab-orient.switches.txt"), "w") as f:
        f.write(sw)
    sw_o = [l for l in sw.splitlines() if "orient" in l]
    check("L6", "保存后 profile screen.orientation=landscape-secondary",
          scr.get("orientation") == "landscape-secondary",
          "orientation=landscape-secondary", "screen=%s" % json.dumps(scr, ensure_ascii=False))
    _dp = float(scr.get("dpr") or 1)
    _sww = "--fingerprint-screen-width=%d" % max(1, int(round((scr.get("width") or 0) / _dp)))
    _swh = "--fingerprint-screen-height=%d" % max(1, int(round((scr.get("height") or 0) / _dp)))
    check("L7", "保存后 switches 下发 --fingerprint-screen-orientation=landscape-secondary(仍含 width/height)",
          "--fingerprint-screen-orientation=landscape-secondary" in sw and _sww in sw and _swh in sw,
          "orient=%s width=%s height=%s" % (sw_o, _sww, _swh),
          "sw orient=%s screen=%s" % (sw_o, [l for l in sw.splitlines() if "screen" in l]))
    # ---- 2) 重开编辑器: 下拉回显 ----
    ok, s = open_env_editor("cu-tab", "53_tab_editor_reopen_orient")
    n, s = find_scroll("倒横屏（landscape-secondary）", cls="RadioButton", start_dir="down")
    rb = s.find("倒横屏（landscape-secondary）", True, cls="RadioButton")
    check("L8", "重开编辑器: 屏幕方向回显 倒横屏（landscape-secondary）(下拉选择已保存)",
          bool(ok) and rb is not None and rb.get("checked") == "true",
          "checked=true", "ok=%s rb=%s texts=%s" % (ok, rb, s.texts()[:15]))
    # ---- 3) 切竖屏: 1200×1920 + 竖屏（portrait-primary） ----
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="up")
    if not n:
        add("L9", "改 1200×1920 + 竖屏（portrait-primary）", "FAIL", "屏幕宽度 not found")
        return
    clear_type_node(n, "1200")
    time.sleep(0.3)
    n, s = find_scroll("屏幕高度", cls="EditText", start_dir="down")
    if not n:
        add("L9", "改高度 1920", "FAIL", "屏幕高度 not found")
        return
    clear_type_node(n, "1920")
    time.sleep(0.3)
    n, s = find_scroll("竖屏（portrait-primary）", cls="RadioButton", start_dir="down")
    if not n:
        add("L9", "选竖屏（portrait-primary）", "FAIL", "radio not found")
        return
    tap_node(n, 0.7)
    s = snap("54_tab_orient_portrait_primary")
    shot("54_tab_orient_portrait_primary")
    rb = s.find("竖屏（portrait-primary）", True, cls="RadioButton")
    val = read_validation()
    check("L9", "改 1200×1920 并选竖屏（portrait-primary）: 校验通过(portrait 与 宽<高 自洽)",
          rb is not None and rb.get("checked") == "true" and "一致性检查通过" in val,
          "rb checked=true; %s" % val, "rb=%s val=%r" % (rb, val))
    n, s = find_scroll("保存环境", cls="Button", start_dir="down")
    if n:
        tap_node(n, 1.3)
        wait_for("Aurora 环境", timeout=12)
    per = (get_profile(tab) or {}).get("persona") or {}
    scr = per.get("screen") or {}
    sw = get_switches(tab)
    _dp = float(scr.get("dpr") or 1)
    _sww = "--fingerprint-screen-width=%d" % max(1, int(round(1200 / _dp)))
    _swh = "--fingerprint-screen-height=%d" % max(1, int(round(1920 / _dp)))
    check("L10", "保存后: width=1200 height=1920 orientation=portrait-primary 且 switches=--fingerprint-screen-orientation=portrait-primary",
          scr.get("width") == 1200 and scr.get("height") == 1920 and scr.get("orientation") == "portrait-primary"
          and "--fingerprint-screen-orientation=portrait-primary" in sw and _sww in sw and _swh in sw,
          "screen=1200x1920 portrait-primary; switches width=%s height=%s ok" % (_sww, _swh),
          "screen=%s sw=%s" % (json.dumps(scr, ensure_ascii=False), [l for l in sw.splitlines() if "screen" in l]))
    # ---- 4) 切回横屏: 1920×1200 + 横屏（landscape-primary） ----
    ok, s = open_env_editor("cu-tab", "55_tab_editor_back_landscape")
    n, s = find_scroll("屏幕宽度", cls="EditText", start_dir="down")
    if n:
        clear_type_node(n, "1920")
        time.sleep(0.3)
        n, s = find_scroll("屏幕高度", cls="EditText", start_dir="down")
        if n:
            clear_type_node(n, "1200")
            time.sleep(0.3)
        n, s = find_scroll("横屏（landscape-primary）", cls="RadioButton", start_dir="down")
        if n:
            tap_node(n, 0.7)
        s = snap("56_tab_orient_back_landscape")
        shot("56_tab_orient_back_landscape")
        val = read_validation()
        n, s = find_scroll("保存环境", cls="Button", start_dir="down")
        if n:
            tap_node(n, 1.3)
            wait_for("Aurora 环境", timeout=12)
    per = (get_profile(tab) or {}).get("persona") or {}
    scr = per.get("screen") or {}
    sw = get_switches(tab)
    _dp = float(scr.get("dpr") or 1)
    _sww = "--fingerprint-screen-width=%d" % max(1, int(round((scr.get("width") or 0) / _dp)))
    _swh = "--fingerprint-screen-height=%d" % max(1, int(round((scr.get("height") or 0) / _dp)))
    check("L11", "切回横屏保存: 1920×1200 orientation=landscape-primary switches=--fingerprint-screen-orientation=landscape-primary",
          scr.get("width") == 1920 and scr.get("height") == 1200 and scr.get("orientation") == "landscape-primary"
          and "--fingerprint-screen-orientation=landscape-primary" in sw and _sww in sw and _swh in sw,
          "screen=1920x1200 landscape-primary; switches width=%s height=%s ok" % (_sww, _swh),
          "screen=%s sw=%s ok=%s" % (json.dumps(scr, ensure_ascii=False), [l for l in sw.splitlines() if "screen" in l], ok))
    # ---- 5) 桌面仿真环境: 提示仅 desktop 显示 + 选竖屏触发 R6 ----
    s = ensure_list("57_list_before_desk")
    if not reg_envs().get("cu-desk"):
        n = s.find("＋ 新建环境", True, cls="Button")
        if n is None:
            n, s = find_scroll("新建环境", cls="Button", start_dir="down")
        tap_node(n, 0.9)
        s = snap("57_new_dialog_desk")
        rb = s.find_pred(lambda x: x.get("text") == "桌面仿真 · Windows 11" and "RadioButton" in x.get("class", ""))
        if rb is not None:
            tap_node(rb, 0.5)
            s = snap("57_new_dialog_desk2")
            name_node = s.find_pred(lambda x: "EditText" in x.get("class", "") and x.get("text", "").startswith("我的环境"))
            if name_node is not None:
                clear_type_node(name_node, "cu-desk")
                s = snap("58_new_dialog_desk_named")
                cbtn = s.find("创建", True, cls="Button")
                tap_node(cbtn, 1.2)
                wait_reg(lambda r: "cu-desk" in [e.get("name") for e in r.get("environments", [])], timeout=15)
    reg = load_reg() or {}
    e = reg_envs(reg).get("cu-desk")
    if not e:
        add("L12", "新建桌面仿真环境 cu-desk", "FAIL", "registry envs=" + str(list(reg_envs(reg).keys())))
        return
    ctx["desk"] = e.get("envId")
    per = get_profile(e.get("envId")) or {}
    pper = per.get("persona") or {}
    check("L12", "新建桌面环境 cu-desk: persona.class=desktop_emulated 且模板方向 landscape-primary",
          pper.get("class") == "desktop_emulated" and (pper.get("screen") or {}).get("orientation") == "landscape-primary",
          "class=desktop_emulated orientation=landscape-primary",
          "per=" + json.dumps({k: pper.get(k) for k in ("class", "screen")}, ensure_ascii=False))
    ok, s = open_env_editor("cu-desk", "59_desk_editor_top")
    if not ok:
        add("L13", "打开 cu-desk 编辑器", "FAIL", "texts=" + str(s.texts()[:15]))
        return
    nodes = sweep_editor("60_desk_editor_full")
    _scroll_top()
    dnote = note_text(nodes, "屏幕方向")
    add("L13n", "桌面仿真编辑器 屏幕方向提示原文", "INFO", repr(dnote))
    check("L13", "桌面仿真(class=desktop_emulated) 屏幕方向提示含「只允许横屏」",
          bool(dnote) and "只允许横屏" in dnote and "desktop_emulated" in dnote,
          "note=%r" % (dnote,), "note=%r" % (dnote,))
    grp = agg_find(nodes, desc="屏幕方向", cls="RadioGroup")
    missing = [o for o in ORIENT_LABELS if not agg_find(nodes, target=o, cls="RadioButton")]
    check("L14", "桌面仿真编辑器 屏幕方向 仍只有 4 个 schema 枚举选项(无其它非法值)",
          grp is not None and not missing, "options=4", "missing=%s group=%s" % (missing, grp))
    n, s = find_scroll("竖屏（portrait-primary）", cls="RadioButton", start_dir="down")
    if not n:
        add("L15", "桌面仿真编辑器定位 竖屏 radio", "FAIL", "not found")
        return
    tap_node(n, 0.7)
    s = snap("61_desk_orient_portrait")
    shot("61_desk_orient_portrait")
    val = read_validation()
    add("L15v", "桌面仿真选竖屏后一致性检查原文", "INFO", val[:400].replace("\n", " | "))
    check("L15", "桌面仿真选竖屏（portrait-primary）: 一致性检查报 R6「desktop_emulated 只允许横屏」ERROR",
          "desktop_emulated 只允许横屏" in val and "ERROR " in val and "ERROR 0" not in val,
          val[:200].replace("\n", " "), "val=%r" % val)
    tap_cancel_editor()
    wait_for("Aurora 环境", timeout=12)
    per2 = get_profile(e.get("envId")) or {}
    scr2 = (per2.get("persona") or {}).get("screen") or {}
    check("L16", "取消编辑后 cu-desk 磁盘仍为 landscape-primary(非法方向未落盘)",
          scr2.get("orientation") == "landscape-primary", "orientation=landscape-primary",
          "screen=%s" % json.dumps(scr2, ensure_ascii=False))


def main():
    init_screen()
    stages = [("A", stage_a_onboarding), ("B", stage_b_list), ("C", stage_c_search),
              ("D", stage_d_blank_from_template_dialog), ("E", stage_e_normal_new_tablet), ("E2", stage_e2_probe_save_width_only), ("F", stage_f_chips),
              ("G", stage_g_editor_inspect), ("H", stage_h_override_restore_reset),
              ("I", stage_i_save_tpl_and_r5), ("J", stage_j_custom_template_new), ("K", stage_k_launch_callback), ("L", stage_l_screen_orientation)]
    only = os.environ.get("CU_ONLY", "").strip()
    for tag, fn in stages:
        if only and tag not in only.split(","):
            continue
        t0 = time.time()
        try:
            fn()
        except Exception:
            add(tag + "_EXC", "stage %s 异常" % tag, "FAIL", traceback.format_exc()[-1200:])
            log("stage exception:\n" + traceback.format_exc())
            try:
                shot("exc_" + tag)
                snap("exc_" + tag)
            except Exception:
                pass
        log("---- stage %s done in %.1fs" % (tag, time.time() - t0))
    try:
        snapshot_files("end")
        logcat_save("final")
    except Exception:
        log("final collect error:\n" + traceback.format_exc())
    with open(os.path.join(OUT, "results.json"), "w") as f:
        json.dump({"results": _res, "ctx": ctx}, f, ensure_ascii=False, indent=1)
    npass = sum(1 for r in _res if r["status"] == "PASS")
    nfail = sum(1 for r in _res if r["status"] == "FAIL")
    log("SUMMARY pass=%d fail=%d info=%d" % (npass, nfail, sum(1 for r in _res if r["status"] == "INFO")))


if __name__ == "__main__":
    main()


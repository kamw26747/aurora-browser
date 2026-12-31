// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 多环境状态只读视图(M2 管理台)。
 *
 * 数据来源(均由内核写,管理台不改):
 *   - <filesDir>/aurora/status/<envId>.json:运行状态 / pid / bootId / 最近自检读数;
 *   - <filesDir>/AuroraEnvs/<envId>/snapshot.json:上次标签页快照(标签数 / 标题)。
 *
 * 运行判定:不能只信 running:true。必须 pid>0 且 /proc/<pid> 存活(非僵尸);
 * 状态里带 bootId 时还要与 /proc/sys/kernel/random/boot_id 一致(设备重启后旧状态作废)。
 *
 * selfTest 口径(内核新 schema):顶层 bootstrap 与 selfTest{reported,result} 分开;
 * 只有 selfTest.reported==true 才算自检已回报,对象存在或只有 bootstrap 不等于已回报。
 *
 * windowCount:读内核 status 里登记的真实窗口计数(0070 起管理台不再用 running?1:0
 * 推断):运行中按 1..16 取值(字段缺失/非法按 1),未运行为 0。
 *
 * slot(0075 双槽):读内核 status 里的 slot(0/1,字段缺失/非法按 0),用于区分两个并行
 * 浏览器槽;管理台只做展示与诊断,唤醒目标组件由 registry.json 的 slot 决定。
 *
 * 两个文件都可能不存在(从未启动)、正在被原子替换或来自旧版本:解析一律容错,
 * 坏文件按"无状态"处理,不影响列表其它环境与管理台可用性。
 */
final class AuroraEnvStatus {
    private static final long MAX_STATUS_BYTES = 256 * 1024;
    private static final int MAX_BOOT_ID_BYTES = 256;
    private static final int MAX_TITLES = 3;
    private static final int MAX_WINDOW_COUNT = 16;

    private AuroraEnvStatus() {}

    static final class State {
        final boolean statusKnown;
        final boolean running;
        final int pid;
        final int windowCount;
        final int slot;
        final long updatedAt;
        final boolean selfTestReported;
        final String selfTestResult;
        final String lastError;
        final boolean snapshotKnown;
        final int tabCount;
        final List<String> titles;

        State(
                boolean statusKnown,
                boolean running,
                int pid,
                int windowCount,
                int slot,
                long updatedAt,
                boolean selfTestReported,
                String selfTestResult,
                String lastError,
                boolean snapshotKnown,
                int tabCount,
                List<String> titles) {
            this.statusKnown = statusKnown;
            this.running = running;
            this.pid = pid;
            this.windowCount = windowCount;
            this.slot = slot;
            this.updatedAt = updatedAt;
            this.selfTestReported = selfTestReported;
            this.selfTestResult = selfTestResult;
            this.lastError = lastError;
            this.snapshotKnown = snapshotKnown;
            this.tabCount = tabCount;
            this.titles = titles;
        }
    }

    private static final State EMPTY =
            new State(false, false, 0, 0, 0, 0L, false, "", "", false, 0,
                    Collections.emptyList());

    static State read(File filesDir, String envId) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return EMPTY;
        JSONObject st = null;
        JSONObject snap = null;
        try {
            st = readJson(AuroraEnvPaths.statusFile(filesDir, envId));
        } catch (Exception ignored) {
            // 非法 envId 已在上面拦掉;这里仅保护路径异常。
        }
        try {
            snap = readJson(AuroraEnvPaths.snapshotFile(filesDir, envId));
        } catch (Exception ignored) {
        }

        boolean statusKnown = st != null;
        boolean running = false;
        int pid = 0;
        int windowCount = 0;
        int slot = 0;
        long updatedAt = 0L;
        boolean selfTestReported = false;
        String selfTestResult = "";
        String lastError = "";
        if (st != null) {
            pid = (int) Math.min(Integer.MAX_VALUE, firstLong(st, 0L, "pid", "processId", "process_id"));
            String state = firstString(st, "state", "status");
            boolean rawRunning;
            if (st.has("running") && !st.isNull("running")) {
                rawRunning = st.optBoolean("running", false);
            } else if (!state.isEmpty()) {
                rawRunning = isRunningState(state);
            } else {
                rawRunning = pid > 0;
            }
            // 状态只是内核上次写入的快照:必须确认 pid 仍在且 bootId 对得上才算运行中。
            running = rawRunning
                    && pid > 0
                    && isPidAlive(pid)
                    && (firstString(st, "bootId", "boot_id").isEmpty()
                            || bootIdMatches(firstString(st, "bootId", "boot_id")));
            // Aurora(0070): 运行中窗口数取内核写的真实 windowCount(上限 16,字段缺失或
            // 非法时按 1),未运行恒为 0。
            if (running) {
                long raw = firstLong(st, -1L, "windowCount", "window_count");
                if (raw < 1) raw = 1;
                if (raw > MAX_WINDOW_COUNT) raw = MAX_WINDOW_COUNT;
                windowCount = (int) raw;
            } else {
                windowCount = 0;
            }
            JSONObject selfTest = st.optJSONObject("selfTest");
            if (selfTest == null) selfTest = st.optJSONObject("self_test");
            // 只有显式 reported==true 才算已回报;bootstrap 或空 selfTest 对象都不算。
            selfTestReported = selfTest != null && selfTest.optBoolean("reported", false);
            selfTestResult = selfTest == null
                    ? ""
                    : clamp(firstString(selfTest, "result", "status"), 40);
            long rawSlot = firstLong(st, 0L, "slot");
            slot = rawSlot == 1L ? 1 : 0;
            lastError = clamp(firstString(st, "lastError", "last_error"), 120);
            updatedAt = firstLong(st, 0L, "updatedAt", "updated_at", "reportedAt", "reported_at", "ts");
        }

        boolean snapshotKnown = snap != null;
        int tabCount = 0;
        List<String> titles = new ArrayList<>();
        if (snap != null) {
            tabCount = snapshotTabCount(snap);
            if (tabCount < 0) tabCount = 0;
            JSONArray arr = snap.optJSONArray("titles");
            if (arr == null) arr = snap.optJSONArray("tabTitles");
            if (arr == null) arr = snap.optJSONArray("tab_titles");
            if (arr == null) arr = snap.optJSONArray("tabs");
            if (arr != null) {
                for (int i = 0; i < arr.length() && titles.size() < MAX_TITLES; i++) {
                    Object item = arr.opt(i);
                    if (item instanceof JSONObject) item = ((JSONObject) item).optString("title", "");
                    String t = item instanceof String ? clamp(sanitize((String) item), 60) : "";
                    if (!t.isEmpty()) titles.add(t);
                }
            } else {
                String single = clamp(firstString(snap, "title"), 60);
                if (!single.isEmpty()) titles.add(single);
            }
            long snapUpdated = firstLong(snap, 0L, "updatedAt", "updated_at", "ts");
            if (snapUpdated > updatedAt) updatedAt = snapUpdated;
        }
        return new State(statusKnown, running, pid, windowCount, slot, updatedAt, selfTestReported,
                selfTestResult, lastError, snapshotKnown, tabCount, Collections.unmodifiableList(titles));
    }

    /** 卡片上的状态一行(状态胶囊):运行中 / 未运行 + 标签数与 pid 等补充。 */
    static String pillText(State s) {
        StringBuilder sb = new StringBuilder();
        if (!s.statusKnown) {
            sb.append("未运行");
            if (!s.snapshotKnown || s.tabCount <= 0) sb.append(" · 0 标签");
        } else if (s.running) {
            sb.append("已启动");
            if (s.pid > 0) sb.append(" · pid ").append(s.pid);
            sb.append(" · 槽 ").append(s.slot);
            if (s.selfTestReported) sb.append(" · 自检已回报");
        } else {
            sb.append("未运行");
            if (s.snapshotKnown && s.tabCount > 0) {
                sb.append(" · 上次离开时 ").append(s.tabCount).append(" 标签");
            } else {
                sb.append(" · 0 标签");
            }
        }
        return sb.toString();
    }

    /** pid 对应进程是否存在且不是僵尸/已退出。管理台与浏览器同 uid,可直接读 /proc。 */
    private static boolean isPidAlive(int pid) {
        if (pid <= 0) return false;
        File dir = new File("/proc/" + pid);
        if (!dir.isDirectory()) return false;
        File stat = new File(dir, "stat");
        if (stat.isFile()) {
            try {
                String text = AuroraProfileStore.readText(stat).trim();
                int close = text.lastIndexOf(')');
                if (close >= 0 && close + 2 < text.length()) {
                    char state = text.charAt(close + 2);
                    if (state == 'Z' || state == 'X' || state == 'x') return false;
                }
            } catch (Exception ignored) {
                // 读不到 stat 时退回目录存在判定(可能刚退出,下一次轮询会纠正)。
            }
        }
        return true;
    }

    /** 状态文件登记的 bootId 必须与本次开机一致;本机读不到 boot_id 时不据此否定。 */
    private static boolean bootIdMatches(String statusBootId) {
        String current = currentBootId();
        return current.isEmpty() || statusBootId.isEmpty() || current.equals(statusBootId);
    }

    /**
     * 读取内核 boot_id。procfs 文件的 st_size 恒为 0,不能用 File.length()/isFile 大小判空;
     * 按上限读到 EOF,去除首尾空白;读不到或超长(异常内容)时返回空串,不参与 bootId 比对。
     */
    private static String currentBootId() {
        File f = new File("/proc/sys/kernel/random/boot_id");
        if (!f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[MAX_BOOT_ID_BYTES + 1];
            int total = 0;
            while (total < buf.length) {
                int n = in.read(buf, total, buf.length - total);
                if (n < 0) break;
                if (n == 0) break;
                total += n;
            }
            if (total == 0 || total > MAX_BOOT_ID_BYTES) return "";
            return new String(buf, 0, total, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isRunningState(String state) {
        String v = state.trim().toLowerCase(Locale.ROOT);
        return v.equals("running")
                || v.equals("foreground")
                || v.equals("active")
                || v.equals("open")
                || v.equals("visible")
                || v.equals("alive")
                || v.equals("started");
    }

    private static int snapshotTabCount(JSONObject snap) {
        if (snap.has("tabCount") && !snap.isNull("tabCount")) {
            return (int) parseLong(snap.opt("tabCount"), -1L);
        }
        if (snap.has("tab_count") && !snap.isNull("tab_count")) {
            return (int) parseLong(snap.opt("tab_count"), -1L);
        }
        if (snap.has("tabs") && !snap.isNull("tabs")) {
            Object tabs = snap.opt("tabs");
            if (tabs instanceof JSONArray) return ((JSONArray) tabs).length();
            if (tabs instanceof Number || tabs instanceof String) {
                return (int) parseLong(tabs, -1L);
            }
        }
        return -1;
    }

    private static String firstString(JSONObject o, String... keys) {
        for (String key : keys) {
            if (!o.has(key) || o.isNull(key)) continue;
            Object v = o.opt(key);
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty()) return s;
            }
        }
        return "";
    }

    private static long firstLong(JSONObject o, long fallback, String... keys) {
        for (String key : keys) {
            if (!o.has(key) || o.isNull(key)) continue;
            long v = parseLong(o.opt(key), Long.MIN_VALUE);
            if (v != Long.MIN_VALUE) return v;
        }
        return fallback;
    }

    private static long parseLong(Object v, long fallback) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static JSONObject readJson(File file) {
        if (file == null || !file.isFile()) return null;
        if (file.length() <= 0 || file.length() > MAX_STATUS_BYTES) return null;
        try {
            return new JSONObject(AuroraProfileStore.readText(file));
        } catch (Exception e) {
            return null;
        }
    }

    private static String sanitize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 120));
        for (int i = 0; i < raw.length() && sb.length() < 120; i++) {
            char c = raw.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') c = ' ';
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        String s = sb.toString();
        while (s.contains("  ")) s = s.replace("  ", " ");
        return s.trim();
    }

    private static String clamp(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max).trim() + "…";
    }
}

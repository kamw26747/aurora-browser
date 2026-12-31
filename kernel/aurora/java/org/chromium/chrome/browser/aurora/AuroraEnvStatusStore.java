// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.app.Activity;
import android.content.Context;
import android.os.Process;
import android.util.Log;

import org.chromium.base.ApplicationStatus;
import org.chromium.chrome.browser.ChromeTabbedActivity;
import org.chromium.chrome.browser.init.AsyncInitializationActivity;
import org.chromium.chrome.browser.profiles.Profile;
import org.chromium.chrome.browser.tabmodel.TabModel;

import org.json.JSONObject;

import java.io.File;
import java.util.List;

/**
 * Aurora(0061→0065): 内核→管理台的环境运行状态 <filesDir>/aurora/status/<envId>.json。
 *
 * 管理台内置 AuroraEnvStatus 只读解析,字段沿用其容错读取的名字:
 *   version, envId, slot(0|1), pid, bootId, running, state("running"|"stopped"), windowCount,
 *   updatedAt(epoch ms), lastError(可选),
 *   bootstrap{ok,switchCount,proxyConfigured,at},
 *   selfTest{reported,result?,ok?,detail?,at?}
 *
 * Aurora(0075): 新增 slot 字段标识环境所属并行槽(与 registry.json 的 slot 一致),管理台按槽
 * 选择唤醒的槽 Activity/子服务;slot 取不到时回退旧状态里的 slot 或 0。
 *
 * 口径(0065 起):
 * - running 的存活依据是 pid + bootId(当前开机 /proc/sys/kernel/random/boot_id 快照);
 *   管理台必须同时校验 pid 存活且 bootId 与当前开机一致,避免重启后把旧状态当运行中。
 *   Aurora(0069): bootId 经 AuroraEnvFiles.readTextBounded 按上限读到 EOF 后取 trim,
 *   不再走按 File.length() 判空的 readText(procfs 的 st_size 恒为 0,旧实现恒返回 null,
 *   bootId 永远是 "",跨重启防误判失效)。base() 写 running/stopped/失败状态时都会把
 *   bootId 落进 aurora/status/<envId>.json;读到的非空 id 才在进程内缓存。
 * - bootstrap 只是启动期能力快照(开关数、是否配置代理),不代表自检通过。
 * - selfTest 默认只写 {reported:false};只有真实自检入口完成后才通过
 *   {@link #writeSelfTestResult} 写入 {reported:true,result,ok,detail,at}。
 *   目前内核尚无真实自检入口,所以运行态里 selfTest.reported 恒为 false。
 * - windowCount 是本进程内该环境当前活跃 ChromeTabbedActivity 窗口数(上限 MAX_WINDOW_COUNT,
 *   超过按上限记;冷启刚写入时当前 Activity 可能还未登记到 ApplicationStatus,至少记 1),
 *   停止恒为 0;单窗口模型下正常为 1。Profile 归属按 Profile.getBaseName()==envId(旧共享
 *   user-data-dir 布局)或 =="Default" 且等于本进程已应用 envId(0075 起每环境独立
 *   --user-data-dir,Profile 恒为 Default)判定。
 *
 * 写入一律原子替换;状态转换按需保留字段:停止/失败保留 bootstrap 与已回报的
 * selfTest(reported:true),refreshRunning 保留 bootstrap、lastError 与已回报的 selfTest,
 * 成功冷启 writeRunning 整体重建并清掉陈旧 lastError。失败只记日志,不影响浏览器启动/切换主流程。
 * 不写 SharedPreferences。
 */
public final class AuroraEnvStatusStore {
    private static final String TAG = "AuroraEnv";
    private static final int MAX_ERROR_LENGTH = 160;
    private static final int MAX_SELF_TEST_DETAIL_LENGTH = 120;
    /** windowCount 记录上限,避免异常情况下 Activity 列表异常导致计数无界。 */
    public static final int MAX_WINDOW_COUNT = 16;

    private static final String BOOT_ID_FILE = "/proc/sys/kernel/random/boot_id";
    private static final int MAX_BOOT_ID_BYTES = 256;
    /** 状态里 bootId 的长度上限(正常是 36 字符 UUID)。 */
    private static final int MAX_BOOT_ID_LENGTH = 64;

    private static volatile String sBootId;

    private AuroraEnvStatusStore() {}

    /**
     * Aurora(0061→0069): 读取本次开机的 boot_id。
     *
     * procfs 的 st_size 恒为 0,不能用按 File.length() 判空的 readText,改为
     * AuroraEnvFiles.readTextBounded 读到 EOF/上限。只缓存非空结果:首次读取失败
     * (IO 异常等)返回 "" 但不缓存,后续写入可重试;设备确实读不到时状态里写 ""。
     */
    private static String currentBootId() {
        String cached = sBootId;
        if (cached != null && !cached.isEmpty()) return cached;
        String text = AuroraEnvFiles.readTextBounded(new File(BOOT_ID_FILE), MAX_BOOT_ID_BYTES);
        String id = text == null ? "" : text.trim();
        int nl = id.indexOf('\n');
        if (nl >= 0) id = id.substring(0, nl).trim();
        if (id.length() > MAX_BOOT_ID_LENGTH) id = id.substring(0, MAX_BOOT_ID_LENGTH);
        if (!id.isEmpty()) sBootId = id;
        return id;
    }

    private static JSONObject emptySelfTest() {
        JSONObject selfTest = new JSONObject();
        try {
            selfTest.put("reported", false);
        } catch (Exception ignored) {
        }
        return selfTest;
    }

    private static JSONObject base(String envId, boolean running, int slot) {
        JSONObject root = new JSONObject();
        try {
            root.put("version", 1);
            root.put("envId", envId);
            root.put("slot", AuroraEnvFiles.normalizeSlot(slot));
            root.put("pid", Process.myPid());
            root.put("bootId", currentBootId());
            root.put("running", running);
            root.put("state", running ? "running" : "stopped");
            root.put("windowCount", running ? 1 : 0);
            root.put("updatedAt", System.currentTimeMillis());
            root.put("selfTest", emptySelfTest());
        } catch (Exception ignored) {
            // JSONObject.put 在固定 key/value 上不会失败。
        }
        return root;
    }

    /** 旧 0061 schema 把启动快照放在 selfTest 里;读取时迁移到顶层 bootstrap。 */
    private static JSONObject bootstrapFrom(JSONObject old) {
        if (old == null) return null;
        JSONObject bootstrap = old.optJSONObject("bootstrap");
        if (bootstrap != null) return bootstrap;
        JSONObject oldSelfTest = old.optJSONObject("selfTest");
        if (oldSelfTest == null || !oldSelfTest.has("switchCount")) return null;
        JSONObject migrated = new JSONObject();
        try {
            migrated.put("ok", oldSelfTest.optBoolean("bootstrap", true));
            migrated.put("switchCount", Math.max(0, oldSelfTest.optInt("switchCount", 0)));
            migrated.put("proxyConfigured", oldSelfTest.optBoolean("proxyConfigured", false));
            migrated.put("at", oldSelfTest.optLong("at", System.currentTimeMillis()));
        } catch (Exception ignored) {
        }
        return migrated;
    }

    /**
     * Aurora(0075): Profile 是否属于 envId:旧共享 user-data-dir 布局下 Profile 名就是 envId;
     * 每环境独立 --user-data-dir 布局下 Profile 名恒为 "Default",只在它是本进程已应用环境的
     * Profile 时归属 envId。
     */
    private static boolean isProfileForEnv(Profile profile, String envId) {
        if (profile == null || profile.isOffTheRecord()) return false;
        String base = profile.getBaseName();
        if (envId.equals(base)) return true;
        return "Default".equals(base)
                && envId.equals(AsyncInitializationActivity.getAuroraAppliedEnvId());
    }

    /** 状态里的 slot:优先 registry.json 的 slot,读不到时回退旧状态里的 slot,最后回退 0。 */
    private static int resolveSlot(File filesDir, String envId, JSONObject old) {
        int slot = AuroraEnvFiles.slotForEnv(filesDir, envId);
        if (slot < 0 && old != null) slot = old.optInt("slot", 0);
        return AuroraEnvFiles.normalizeSlot(slot);
    }

    /** 统计本进程内属于 envId 的活跃 ChromeTabbedActivity 窗口数,结果夹取到 [0, MAX]。 */
    private static int countWindows(String envId) {
        int count = 0;
        try {
            List<Activity> activities = ApplicationStatus.getRunningActivities();
            if (activities != null) {
                for (Activity activity : activities) {
                    if (!(activity instanceof ChromeTabbedActivity)) continue;
                    if (activity.isFinishing() || activity.isDestroyed()) continue;
                    ChromeTabbedActivity tabbed = (ChromeTabbedActivity) activity;
                    TabModel model = tabbed.getCurrentTabModel();
                    Profile profile = model == null ? null : model.getProfile();
                    if (isProfileForEnv(profile, envId)) count++;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "window count failed env=" + envId + ": " + e);
        }
        return Math.max(0, Math.min(count, MAX_WINDOW_COUNT));
    }

    private static JSONObject read(Context context, String envId) {
        File file = AuroraEnvFiles.statusFile(context.getFilesDir(), envId);
        String text = AuroraEnvFiles.readText(file, AuroraEnvFiles.MAX_JSON_BYTES);
        if (text == null) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(Context context, String envId, JSONObject root) {
        try {
            root.put("updatedAt", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        String text;
        try {
            text = root.toString(2) + "\n";
        } catch (Exception e) {
            text = root.toString();
        }
        File file = AuroraEnvFiles.statusFile(context.getFilesDir(), envId);
        if (!AuroraEnvFiles.atomicWrite(file, text)) {
            Log.w(TAG, "status write failed env=" + envId);
        }
    }

    /**
     * 冷启动成功应用某环境后写入:running=true,slot 为环境所属并行槽(0075),pid/bootId 为存活
     * 依据(base() 每次写入都会重新落 bootId,0069 起为 procfs 读到的非空 UUID),windowCount
     * 取本进程内该环境的真实窗口数(至少 1),bootstrap 记录启动期能力快照(开关数/是否配置
     * 代理),selfTest 为 {reported:false}(启动成功不等于自检通过)。整体重建字段,不带旧
     * lastError(成功冷启清掉陈旧错误)。
     */
    public static void writeRunning(
            Context context, String envId, int slot, int switchCount, boolean proxyConfigured) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = base(envId, true, slot);
        try {
            root.put("windowCount", Math.max(1, countWindows(envId)));
            JSONObject bootstrap = new JSONObject();
            bootstrap.put("ok", true);
            bootstrap.put("switchCount", Math.max(0, switchCount));
            bootstrap.put("proxyConfigured", proxyConfigured);
            bootstrap.put("at", System.currentTimeMillis());
            root.put("bootstrap", bootstrap);
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /**
     * 进程内已运行环境的再次聚焦/唤醒:整体重建字段(新 pid/bootId/真实 windowCount),
     * 保留旧 lastError 供管理台排障,并迁移/保留 bootstrap 启动快照(旧 schema 的
     * selfTest.bootstrap 迁到顶层);selfTest 保留原值(已有 reported:true 不重置为 false,
     * 未回报时仍为 reported:false)。
     */
    public static void refreshRunning(Context context, String envId) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject old = read(context, envId);
        JSONObject root = base(envId, true, resolveSlot(context.getFilesDir(), envId, old));
        try {
            root.put("windowCount", Math.max(1, countWindows(envId)));
            JSONObject bootstrap = bootstrapFrom(old);
            if (bootstrap != null) root.put("bootstrap", bootstrap);
            JSONObject oldSelfTest = old == null ? null : old.optJSONObject("selfTest");
            if (oldSelfTest != null && oldSelfTest.optBoolean("reported", false)) {
                root.put("selfTest", oldSelfTest);
            }
            if (old != null) {
                String lastError = clamp(old.optString("lastError", ""), MAX_ERROR_LENGTH);
                if (!lastError.isEmpty()) root.put("lastError", lastError);
            }
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /**
     * 真实自检入口完成后的唯一写入点:把 selfTest 写成 {reported:true,result,ok,detail,at}。
     * 目前内核尚无真实自检调用方(预留入口);没有状态快照时不凭空创建文件。
     *
     * @param passed 自检是否通过;result 记 "pass"/"fail"
     * @param detail 可选的简短说明(截断到 120 字符)
     */
    public static void writeSelfTestResult(
            Context context, String envId, boolean passed, String detail) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = read(context, envId);
        if (root == null) return;
        try {
            JSONObject selfTest = new JSONObject();
            selfTest.put("reported", true);
            selfTest.put("result", passed ? "pass" : "fail");
            selfTest.put("ok", passed);
            String d = clamp(detail, MAX_SELF_TEST_DETAIL_LENGTH);
            if (!d.isEmpty()) selfTest.put("detail", d);
            selfTest.put("at", System.currentTimeMillis());
            root.put("selfTest", selfTest);
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /**
     * 环境正常停止(管理台 close / 停止广播):整体重建为 stopped,windowCount=0,
     * 保留 bootstrap 与已回报的 selfTest(未回报则保持 reported:false)及 lastError。
     */
    public static void writeStopped(Context context, String envId) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject old = read(context, envId);
        JSONObject root = base(envId, false, resolveSlot(context.getFilesDir(), envId, old));
        try {
            JSONObject bootstrap = bootstrapFrom(old);
            if (bootstrap != null) root.put("bootstrap", bootstrap);
            JSONObject oldSelfTest = old == null ? null : old.optJSONObject("selfTest");
            if (oldSelfTest != null && oldSelfTest.optBoolean("reported", false)) {
                root.put("selfTest", oldSelfTest);
            }
            if (old != null) {
                String lastError = clamp(old.optString("lastError", ""), MAX_ERROR_LENGTH);
                if (!lastError.isEmpty()) root.put("lastError", lastError);
            }
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /**
     * 环境启动/切换失败(未登记/清单非法或缺失/写入失败等):整体重建为 stopped,
     * 保留旧 bootstrap 与已回报的 selfTest(reported:true),并把本次原因写入 lastError。
     */
    public static void writeFailure(Context context, String envId, String reason) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject old = read(context, envId);
        JSONObject root = base(envId, false, resolveSlot(context.getFilesDir(), envId, old));
        try {
            JSONObject bootstrap = bootstrapFrom(old);
            if (bootstrap != null) root.put("bootstrap", bootstrap);
            JSONObject oldSelfTest = old == null ? null : old.optJSONObject("selfTest");
            if (oldSelfTest != null && oldSelfTest.optBoolean("reported", false)) {
                root.put("selfTest", oldSelfTest);
            }
            root.put("lastError", clamp(reason, MAX_ERROR_LENGTH));
        } catch (Exception ignored) {
        }
        write(context, envId, root);
        Log.w(TAG, "status failure env=" + envId + " reason=" + clamp(reason, MAX_ERROR_LENGTH));
    }

    private static String clamp(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}

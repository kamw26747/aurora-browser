// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;

/**
 * Aurora(0061): 内核→管理台的环境运行状态 <filesDir>/aurora/status/<envId>.json。
 *
 * 管理台内置 AuroraEnvStatus 只读解析,字段沿用其容错读取的名字:
 *   version, envId, pid, running, state("running"|"stopped"), windowCount,
 *   updatedAt(epoch ms), lastError(可选), selfTest{bootstrap,switchCount,proxyConfigured,at}
 *
 * 写入一律原子替换;失败只记日志,不影响浏览器启动/切换主流程。
 * 不写 SharedPreferences。
 */
public final class AuroraEnvStatusStore {
    private static final String TAG = "AuroraEnv";
    private static final int MAX_ERROR_LENGTH = 160;

    private AuroraEnvStatusStore() {}

    private static JSONObject base(String envId, boolean running) {
        JSONObject root = new JSONObject();
        try {
            root.put("version", 1);
            root.put("envId", envId);
            root.put("pid", Process.myPid());
            root.put("running", running);
            root.put("state", running ? "running" : "stopped");
            root.put("windowCount", running ? 1 : 0);
            root.put("updatedAt", System.currentTimeMillis());
        } catch (Exception ignored) {
            // JSONObject.put 在固定 key/value 上不会失败。
        }
        return root;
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
     * 冷启动成功应用某环境后写入:running=true,pid=本进程,windowCount=1,
     * selfTest 为引导期自检读数(是否配置了带认证代理等)。
     */
    public static void writeRunning(
            Context context, String envId, int switchCount, boolean proxyConfigured) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = base(envId, true);
        try {
            JSONObject selfTest = new JSONObject();
            selfTest.put("bootstrap", true);
            selfTest.put("switchCount", Math.max(0, switchCount));
            selfTest.put("proxyConfigured", proxyConfigured);
            selfTest.put("at", System.currentTimeMillis());
            root.put("selfTest", selfTest);
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /** 进程内已运行环境的再次聚焦/唤醒:刷新 pid/时间并清掉旧 lastError,保留 selfTest。 */
    public static void refreshRunning(Context context, String envId) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = read(context, envId);
        if (root == null) {
            root = base(envId, true);
        } else {
            try {
                root.put("pid", Process.myPid());
                root.put("running", true);
                root.put("state", "running");
                if (root.optInt("windowCount", 0) < 1) root.put("windowCount", 1);
                root.remove("lastError");
            } catch (Exception ignored) {
            }
        }
        write(context, envId, root);
    }

    /** 环境正常停止(管理台 close / 停止广播):running=false,windowCount=0,保留 selfTest。 */
    public static void writeStopped(Context context, String envId) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = read(context, envId);
        if (root == null) root = base(envId, false);
        try {
            root.put("running", false);
            root.put("state", "stopped");
            root.put("windowCount", 0);
        } catch (Exception ignored) {
        }
        write(context, envId, root);
    }

    /** 环境冷启失败(清单非法/写入失败等):running=false 并记录原因供管理台展示。 */
    public static void writeFailure(Context context, String envId, String reason) {
        if (!AuroraEnvFiles.isStrictEnvId(envId)) return;
        JSONObject root = base(envId, false);
        try {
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

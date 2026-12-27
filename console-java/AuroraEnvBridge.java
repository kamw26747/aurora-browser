// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import java.util.UUID;
import org.json.JSONObject;

/**
 * 管理台 → 内核的单一环境控制通道(M2 单 APK 形态)。
 *
 * 协议:原子写 <filesDir>/aurora/pending_env.json,再显式启动同包的 ChromeTabbedActivity
 * 让内核在冷启动 / onNewIntent 时读取并消费(读取后删除):
 *
 *   { "version": 1, "requestId": "<uuid>", "action": "open"|"focus"|"close",
 *     "envId": "env_...", "url": "<可选 http(s) 地址>", "requestedAt": <epoch ms>,
 *     "source": "aurora_console" }
 *
 * 约定:
 *   - 单槽:新的请求覆盖旧请求(用户操作按顺序发生,最后一次为准);
 *   - 内核消费后负责删除该文件;过期或 envId 不存在的请求按 no-op 忽略;
 *   - 文件不含任何代理凭据;真正的开关值由内核按 envId 读
 *     <filesDir>/AuroraProfiles/<envId>/aurora-env.switches;
 *   - 唤醒 Intent 是显式同包组件启动,不携带任何旧 aurora.* extras;
 *   - action=close 结束当前环境窗口并收尾进程(0063 内核行为),不依赖已退场的旧停止动作;
 *   - Aurora(0070): open/focus 唤醒必须带 FLAG_ACTIVITY_MULTIPLE_TASK + 独立 data URI,
 *     否则单 APK 暖进程里系统会把唤醒 Intent 复用进已有的旧环境任务(旧 envA 窗口被拉到
 *     前台,内核收不到新任务 onCreate,切换表现为跳回旧窗口)。close 保持原样,只让当前
 *     窗口收到 onNewIntent。
 */
final class AuroraEnvBridge {
    private static final String TAG = "AuroraConsole";
    private static final String BROWSER_ACTIVITY =
            "org.chromium.chrome.browser.ChromeTabbedActivity";
    static final int REQUEST_VERSION = 1;
    static final String ACTION_OPEN = "open";
    static final String ACTION_FOCUS = "focus";
    static final String ACTION_CLOSE = "close";

    static final class Result {
        final boolean fileWritten;
        final boolean wakeStarted;
        final String error;

        Result(boolean fileWritten, boolean wakeStarted, String error) {
            this.fileWritten = fileWritten;
            this.wakeStarted = wakeStarted;
            this.error = error;
        }

        boolean ok() {
            return fileWritten;
        }
    }

    private AuroraEnvBridge() {}

    /** 打开环境:冷启浏览器并应用 target 环境(经 pending_env.json)。 */
    static Result requestOpen(Context context, String envId, String url) {
        return request(context, ACTION_OPEN, envId, url);
    }

    /** 聚焦环境:目标环境已在运行时刷新窗口,未运行时由内核冷启。 */
    static Result requestFocus(Context context, String envId) {
        return request(context, ACTION_FOCUS, envId, null);
    }

    /** 关闭环境:经 pending_env.json 的 close 请求让内核收尾并停掉当前环境进程。 */
    static Result requestClose(Context context, String envId) {
        return request(context, ACTION_CLOSE, envId, null);
    }

    private static Result request(
            Context context, String action, String envId, String url) {
        String envError = AuroraEnvPaths.envIdError(envId);
        if (envError != null) {
            Log.w(TAG, "env_request rejected action=" + action + ": " + envError);
            return new Result(false, false, envError);
        }
        JSONObject req = new JSONObject();
        try {
            req.put("version", REQUEST_VERSION);
            req.put("requestId", UUID.randomUUID().toString());
            req.put("action", action);
            req.put("envId", envId);
            String cleanUrl = url == null ? "" : AuroraEnvSwitches.clean(url);
            if (!cleanUrl.isEmpty()) req.put("url", cleanUrl);
            req.put("requestedAt", System.currentTimeMillis());
            req.put("source", "aurora_console");
            AuroraProfileStore.atomicWrite(
                    AuroraEnvPaths.pendingEnvFile(context.getFilesDir()), req.toString() + "\n");
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.e(TAG, "env_request write failed action=" + action + " envId=" + envId + ": " + msg);
            return new Result(false, false, msg);
        }
        boolean wakeStarted = wakeBrowser(context, action, envId);
        if (wakeStarted) {
            Log.i(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=started");
        } else {
            Log.w(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=failed(pending 已写，内核下次启动会消费)");
        }
        return new Result(true, wakeStarted, wakeStarted ? null : "无法唤醒浏览器");
    }

    private static boolean wakeBrowser(Context context, String action, String envId) {
        Intent wake = new Intent(Intent.ACTION_VIEW);
        // 单 APK 内核只暴露同包内部私有启动通道:不带 aurora.envId/aurora.envSwitches 等旧 extras。
        wake.setClassName(context.getPackageName(), BROWSER_ACTIVITY);
        // Aurora(0070): open/focus 显式要求独立任务(NEW_TASK|MULTIPLE_TASK)。API 31+ 目标
        // Activity 已是 singleInstancePerTask(0068),系统本就按实例分任务;更低版本靠
        // MULTIPLE_TASK 达到同一效果。data 用 about:blank:不携带外部 URL,只让本次唤醒
        // Intent 与旧任务的 Intent 不相等,避免被复用进旧环境窗口。
        int flags = Intent.FLAG_ACTIVITY_NEW_TASK;
        if (!ACTION_CLOSE.equals(action)) {
            flags |= Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
            wake.setData(Uri.parse("about:blank"));
        }
        wake.addFlags(flags);
        try {
            context.startActivity(wake);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "wake failed action=" + action + " envId=" + envId + ": " + e.getMessage());
            return false;
        }
    }
}

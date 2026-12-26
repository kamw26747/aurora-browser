// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import java.util.UUID;
import org.json.JSONObject;

/**
 * 管理台 → 内核的单一环境控制通道(M2)。
 *
 * 协议:原子写 <filesDir>/aurora/pending_env.json,再显式启动同包的 ChromeTabbedActivity
 * 让内核 (AuroraEnvController) 在冷启动 / onNewIntent 时读取并消费(读取后删除):
 *
 *   { "version": 1, "requestId": "<uuid>", "action": "open"|"focus"|"close",
 *     "envId": "env_...", "url": "<可选 http(s) 地址>", "requestedAt": <epoch ms>,
 *     "source": "aurora_console" }
 *
 * 约定:
 *   - 单槽:新的请求覆盖旧请求(用户操作按顺序发生,最后一次为准);
 *   - 内核消费后负责删除该文件;过期或 envId 不存在的请求按 no-op 忽略;
 *   - 文件不含任何代理凭据;真正的开关值由内核按 envId 读 aurora-env.switches;
 *   - action=close 仅在环境有窗口时有意义(无窗口 no-op),不杀整个浏览器进程。
 *
 * 过渡兼容:open 时仍随唤醒 Intent 携带 M1 内核识别的 aurora.envId / aurora.envSwitches
 * 旧 extras(M2 内核 0064/0065 会忽略它们),这样本分支单独合入/CI 跑 M1 冒烟时行为不变;
 * M2 内核落地后管理台改为只写 pending_env.json(去掉 legacySwitches 参数)。
 */
final class AuroraEnvBridge {
    private static final String TAG = "AuroraConsole";
    private static final String BROWSER_ACTIVITY =
            "org.chromium.chrome.browser.ChromeTabbedActivity";
    private static final String LEGACY_EXTRA_ENV_ID = "aurora.envId";
    private static final String LEGACY_EXTRA_ENV_SWITCHES = "aurora.envSwitches";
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

    /**
     * 打开/聚焦环境。legacySwitches 为空时不带旧 extras(纯 M2 路径);
     * 非空时写入唤醒 Intent 供 M1 内核过渡消费。
     */
    static Result requestOpen(
            Context context, String envId, String url, String[] legacySwitches) {
        return request(context, ACTION_OPEN, envId, url, legacySwitches);
    }

    static Result requestFocus(
            Context context, String envId, String[] legacySwitches) {
        return request(context, ACTION_FOCUS, envId, null, legacySwitches);
    }

    static Result requestClose(Context context, String envId) {
        return request(context, ACTION_CLOSE, envId, null, null);
    }

    private static Result request(
            Context context,
            String action,
            String envId,
            String url,
            String[] legacySwitches) {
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
        boolean wakeStarted = wakeBrowser(
                context, action, envId, legacySwitches != null ? legacySwitches : new String[0]);
        if (wakeStarted) {
            Log.i(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=started");
        } else {
            Log.w(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=failed(pending 已写，内核下次启动会消费)");
        }
        return new Result(true, wakeStarted, wakeStarted ? null : "无法唤醒浏览器");
    }

    private static boolean wakeBrowser(
            Context context, String action, String envId, String[] legacySwitches) {
        Intent wake = new Intent(Intent.ACTION_VIEW);
        wake.setClassName(context.getPackageName(), BROWSER_ACTIVITY);
        wake.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!ACTION_CLOSE.equals(action) && legacySwitches.length > 0) {
            // 过渡:仅 open/focus 且调用方给了清单时带旧 extras(唤醒 + M1 冷启)。
            wake.putExtra(LEGACY_EXTRA_ENV_ID, envId);
            wake.putExtra(LEGACY_EXTRA_ENV_SWITCHES, legacySwitches);
        }
        try {
            context.startActivity(wake);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "wake failed action=" + action + " envId=" + envId + ": " + e.getMessage());
            return false;
        }
    }
}

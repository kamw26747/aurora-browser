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
 * 管理台 → 内核的单一环境控制通道(M2 单 APK 形态;M2b 0075 起按槽)。
 *
 * 协议:原子写 <filesDir>/aurora/pending_env_<slot>.json,再显式启动该槽的浏览器 Activity
 * (槽 0 → AuroraEnv0Activity,槽 1 → AuroraEnv1Activity,进程 :env0/:env1),让内核在冷启动 /
 * onNewIntent 时读取并消费(读取后删除):
 *
 *   { "version": 1, "requestId": "<uuid>", "action": "open"|"focus"|"close",
 *     "envId": "env_...", "slot": 0|1, "url": "<可选 http(s) 地址>", "requestedAt": <epoch ms>,
 *     "source": "aurora_console" }
 *
 * 约定:
 *   - 槽由 registry.json 的 slot 字段决定(AuroraProfileStore.slotForEnv,缺失按 0 兼容);
 *     请求只写给目标槽,不触碰另一槽的文件/进程,所以切到另一槽的环境时旧槽继续运行;
 *   - 同一槽内新的请求覆盖旧请求(用户操作按顺序发生,最后一次为准);
 *   - 内核消费后负责删除该文件;过期或 envId 不存在的请求按 no-op 忽略;
 *   - 文件不含任何代理凭据;真正的开关值由内核按 envId 读
 *     <filesDir>/AuroraProfiles/<envId>/aurora-env.switches;
 *   - 唤醒 Intent 是显式同包组件启动,不携带任何旧 aurora.* extras;
 *   - action=close 结束该槽环境窗口并收尾进程(内核行为),不影响另一槽;
 *   - Aurora(0070): open/focus 唤醒必须带 FLAG_ACTIVITY_MULTIPLE_TASK + 独立 data URI,
 *     否则暖进程里系统会把唤醒 Intent 复用进已有的旧环境任务(旧窗口被拉到前台,内核收不到
 *     onNewIntent/新任务);close 保持原样,只让该槽窗口收到 onNewIntent。
 */
final class AuroraEnvBridge {
    private static final String TAG = "AuroraConsole";
    private static final String SLOT_ACTIVITY_PREFIX =
            "org.chromium.chrome.browser.aurora.AuroraEnv";
    static final int REQUEST_VERSION = 1;
    static final String ACTION_OPEN = "open";
    static final String ACTION_FOCUS = "focus";
    static final String ACTION_CLOSE = "close";

    static final class Result {
        final boolean fileWritten;
        final boolean wakeStarted;
        final String error;
        /** M2b(0075): 本次请求投递的槽(0/1);非法 envId 时为 0。 */
        final int slot;

        Result(boolean fileWritten, boolean wakeStarted, String error, int slot) {
            this.fileWritten = fileWritten;
            this.wakeStarted = wakeStarted;
            this.error = error;
            this.slot = slot;
        }

        boolean ok() {
            return fileWritten;
        }
    }

    private AuroraEnvBridge() {}

    /** 打开环境:向目标槽写 pending 并唤醒该槽 Activity 冷启/应用到 target 环境。 */
    static Result requestOpen(Context context, String envId, String url) {
        return request(context, ACTION_OPEN, envId, url);
    }

    /** 聚焦环境:目标环境已在运行时刷新该槽窗口;未运行时由内核在该槽冷启。 */
    static Result requestFocus(Context context, String envId) {
        return request(context, ACTION_FOCUS, envId, null);
    }

    /** 关闭环境:向目标槽写 close 请求让内核收尾并停掉该槽环境进程(不影响另一槽)。 */
    static Result requestClose(Context context, String envId) {
        return request(context, ACTION_CLOSE, envId, null);
    }

    private static Result request(
            Context context, String action, String envId, String url) {
        String envError = AuroraEnvPaths.envIdError(envId);
        if (envError != null) {
            Log.w(TAG, "env_request rejected action=" + action + ": " + envError);
            return new Result(false, false, envError, 0);
        }
        int slot = AuroraProfileStore.slotForEnv(context.getFilesDir(), envId);
        JSONObject req = new JSONObject();
        try {
            req.put("version", REQUEST_VERSION);
            req.put("requestId", UUID.randomUUID().toString());
            req.put("action", action);
            req.put("envId", envId);
            req.put("slot", slot);
            String cleanUrl = url == null ? "" : AuroraEnvSwitches.clean(url);
            if (!cleanUrl.isEmpty()) req.put("url", cleanUrl);
            req.put("requestedAt", System.currentTimeMillis());
            req.put("source", "aurora_console");
            AuroraProfileStore.atomicWrite(
                    AuroraEnvPaths.pendingEnvFile(context.getFilesDir(), slot),
                    req.toString() + "\n");
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.e(TAG, "env_request write failed action=" + action + " envId=" + envId
                    + " slot=" + slot + ": " + msg);
            return new Result(false, false, msg, slot);
        }
        boolean wakeStarted = wakeBrowser(context, action, envId, slot);
        if (wakeStarted) {
            Log.i(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=started slot=" + slot);
        } else {
            Log.w(TAG, "env_request action=" + action + " envId=" + envId
                    + " written=true wake=failed(pending 已写，内核下次启动会消费) slot=" + slot);
        }
        return new Result(true, wakeStarted, wakeStarted ? null : "无法唤醒浏览器", slot);
    }

    private static boolean wakeBrowser(
            Context context, String action, String envId, int slot) {
        Intent wake = new Intent(Intent.ACTION_VIEW);
        // 单 APK 内核只暴露同包内部私有启动通道:不带 aurora.envId/aurora.envSwitches 等旧 extras。
        // M2b(0075): 按槽选 AuroraEnv0Activity / AuroraEnv1Activity(:env0/:env1 各自独立进程)。
        String component = SLOT_ACTIVITY_PREFIX + AuroraEnvPaths.normalizeSlot(slot) + "Activity";
        wake.setClassName(context.getPackageName(), component);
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
            Log.w(TAG, "wake failed action=" + action + " envId=" + envId + " slot=" + slot
                    + ": " + e.getMessage());
            return false;
        }
    }
}

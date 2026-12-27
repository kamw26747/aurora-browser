// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.util.Locale;
import java.util.UUID;

/**
 * Aurora(0061→0076): 管理台→内核唯一控制入口。
 *
 * 0061~0074 是单个全局文件 <filesDir>/aurora/pending_env.json;0075 起内核改为按环境的
 * user-data-dir 布局,0076 起双槽并行:槽进程只消费自己的
 * <filesDir>/aurora/pending_env_<slot>.json(由管理台按目标环境所属 slot 写入),旧全局
 * pending_env.json 只在主进程(非槽进程)兼容旧管理台时被读取,再转投到目标槽文件。
 *
 * 文件由管理台原子写入(先 .tmp 再 rename),字段:
 *   version=1, requestId, action(open|focus|close), envId, url(可选, 仅 http/https),
 *   requestedAt(epoch ms), source(可选)
 * 内核在冷启(Activity.onCreate 最前)或 onNewIntent 时读取,读后即删(无论内容是否
 * 合法),因此同一请求只会被消费一次。非法/过期(超过 MAX_AGE_MS)/envId 不合规的
 * 请求直接丢弃并留日志,不回落成"打开无环境 Profile"。
 */
public final class AuroraPendingEnv {
    private static final String TAG = "AuroraEnv";

    public static final String ACTION_OPEN = "open";
    public static final String ACTION_FOCUS = "focus";
    public static final String ACTION_CLOSE = "close";

    /** 超过该时长仍未处理完的请求视为过期(按设备同一时钟比较 requestedAt)。 */
    public static final long MAX_AGE_MS = 10 * 60 * 1000L;
    /** 允许的时钟回拨/未来时间容差。 */
    private static final long MAX_CLOCK_SKEW_MS = 5 * 60 * 1000L;
    private static final int MAX_URL_LENGTH = 4096;

    public static final class Request {
        public final String requestId;
        public final String action;
        public final String envId;
        public final String url;
        public final long requestedAt;
        public final String source;

        Request(
                String requestId,
                String action,
                String envId,
                String url,
                long requestedAt,
                String source) {
            this.requestId = requestId;
            this.action = action;
            this.envId = envId;
            this.url = url;
            this.requestedAt = requestedAt;
            this.source = source;
        }

        public boolean isOpen() {
            return ACTION_OPEN.equals(action);
        }

        public boolean isFocus() {
            return ACTION_FOCUS.equals(action);
        }

        public boolean isClose() {
            return ACTION_CLOSE.equals(action);
        }

        public boolean isOpenOrFocus() {
            return isOpen() || isFocus();
        }
    }

    private AuroraPendingEnv() {}

    /**
     * 读取并立即删除指定槽的 pending 文件(slot<0 时读旧全局 pending_env.json);返回 null
     * 表示没有请求或请求被拒绝。
     */
    public static Request consume(File filesDir, int slot) {
        File file = AuroraEnvFiles.pendingFile(filesDir, slot);
        if (!file.isFile()) return null;
        String text = AuroraEnvFiles.readText(file, AuroraEnvFiles.MAX_JSON_BYTES);
        boolean deleted = file.delete();
        if (!deleted && file.exists()) {
            Log.w(TAG, "pending_env delete failed: " + file);
        }
        if (text == null) {
            Log.w(TAG, "pending_env unreadable (size/io), dropped");
            return null;
        }
        Request req = parse(text, System.currentTimeMillis());
        if (req == null) {
            Log.w(TAG, "pending_env rejected (invalid or expired)");
        } else {
            Log.i(
                    TAG,
                    "pending_env consumed action="
                            + req.action
                            + " env="
                            + req.envId
                            + " source="
                            + req.source);
        }
        return req;
    }

    /** Aurora(0076): 构造一条新的 open 请求(主进程转投旧全局请求时使用)。 */
    public static Request createOpen(String envId, String url, String source) {
        return new Request(
                UUID.randomUUID().toString(),
                ACTION_OPEN,
                envId,
                sanitizeUrl(url),
                System.currentTimeMillis(),
                clamp(source, 64));
    }

    /**
     * Aurora(0076): 把请求原子写到槽文件 pending_env_<slot>.json;写失败返回 false。
     */
    public static boolean write(File filesDir, int slot, Request req) {
        if (req == null || slot < 0) return false;
        try {
            JSONObject o = new JSONObject();
            o.put("version", 1);
            o.put("requestId", req.requestId);
            o.put("action", req.action);
            o.put("envId", req.envId);
            if (req.url != null && !req.url.isEmpty()) o.put("url", req.url);
            o.put("requestedAt", req.requestedAt);
            if (req.source != null && !req.source.isEmpty()) o.put("source", req.source);
            return AuroraEnvFiles.atomicWrite(
                    AuroraEnvFiles.pendingFile(filesDir, slot), o.toString() + "\n");
        } catch (Exception e) {
            Log.w(TAG, "pending_env write failed: " + e);
            return false;
        }
    }

    static Request parse(String text, long nowMs) {
        try {
            JSONObject o = new JSONObject(text);
            if (o.optInt("version", 0) != 1) return null;
            String action = o.optString("action", "");
            if (!ACTION_OPEN.equals(action)
                    && !ACTION_FOCUS.equals(action)
                    && !ACTION_CLOSE.equals(action)) {
                return null;
            }
            String envId = o.optString("envId", "");
            if (!AuroraEnvFiles.isStrictEnvId(envId)) return null;
            long requestedAt = o.optLong("requestedAt", 0L);
            if (requestedAt <= 0L) return null;
            if (nowMs - requestedAt > MAX_AGE_MS) return null;
            if (requestedAt - nowMs > MAX_CLOCK_SKEW_MS) return null;
            String requestId = clamp(o.optString("requestId", ""), 64);
            String source = clamp(o.optString("source", ""), 64);
            String url = sanitizeUrl(o.optString("url", ""));
            return new Request(requestId, action, envId, url, requestedAt, source);
        } catch (Exception e) {
            return null;
        }
    }

    /** 只接受 http/https 的绝对 URL,拒绝空白/控制字符与超长值;其余一律当无 url。 */
    static String sanitizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_URL_LENGTH) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return "";
        }
        return s;
    }

    private static String clamp(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}

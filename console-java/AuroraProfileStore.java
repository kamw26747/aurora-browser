// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.content.Context;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 内嵌管理台(路线 A)的环境存储。
 *
 * 真值文件:
 *   - <filesDir>/AuroraEnvs/registry.json:环境列表/名称/颜色/顺序/人格/默认人格/引导标记/上次使用;
 *   - <filesDir>/profiles/<envId>.json:完整 Profile(与外部 Console 同 schema);
 *   - <filesDir>/AuroraEnvs/<envId>/aurora-env.switches:内核读取的环境开关清单(无代理凭据)。
 *
 * 不使用 SharedPreferences 保存环境元数据(遵循单 APK 数据布局约束)。同时兼容已有
 * <filesDir>/profiles/*.json(首次同步自动登记到 registry.json)。
 */
final class AuroraProfileStore {
    private static final String TAG = "AuroraConsole";
    static final String DEFAULT_PERSONA = "android_phone";
    static final String PERSONA_PHONE = "android_phone";
    static final String PERSONA_TABLET = "android_tablet";
    static final String PERSONA_DESKTOP = "desktop_emulated";
    private static final String[] COLORS = {
        "#1A73E8", "#E8710A", "#F9AB00", "#188038", "#D93025",
        "#A142F4", "#00ACC1", "#F29900", "#3949AB",
    };
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    private final File mFilesDir;
    private final AuroraMasterSeedVault mVault;
    private final SecureRandom mRandom = new SecureRandom();

    AuroraProfileStore(Context context) {
        mFilesDir = context.getFilesDir();
        mVault = new AuroraMasterSeedVault(context);
    }

    static final class EnvRecord {
        final String envId;
        final String name;
        final String color;
        final int order;
        final String template;
        final String persona;
        final long createdAt;
        final long updatedAt;
        JSONObject profile;

        EnvRecord(
                String envId,
                String name,
                String color,
                int order,
                String template,
                String persona,
                long createdAt,
                long updatedAt) {
            this.envId = envId;
            this.name = name;
            this.color = color;
            this.order = order;
            this.template = template;
            this.persona = persona;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }
    }

    synchronized List<EnvRecord> list() {
        JSONObject root = loadRegistry();
        List<EnvRecord> out = new ArrayList<>();
        JSONArray envs = root.optJSONArray("environments");
        if (envs == null) return out;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta == null) continue;
            String envId = meta.optString("envId", "");
            if (!AuroraEnvPaths.isValidEnvId(envId) || !seen.add(envId)) continue;
            String persona = normalizePersona(meta.optString("persona", DEFAULT_PERSONA));
            String template = normalizeTemplate(meta.optString("template", ""));
            if (template.isEmpty()) template = templateForPersona(persona);
            String name = sanitizeName(meta.optString("name", ""));
            if (name.isEmpty()) name = envId;
            String color = meta.optString("color", "");
            if (color.isEmpty()) color = COLORS[out.size() % COLORS.length];
            long created = meta.optLong("createdAt", 0L);
            long updated = meta.optLong("updatedAt", created);
            out.add(new EnvRecord(
                    envId, name, color, meta.optInt("order", i), template, persona,
                    created, updated));
        }
        Collections.sort(out, (a, b) -> {
            int c = Integer.compare(a.order, b.order);
            if (c != 0) return c;
            c = Long.compare(a.createdAt, b.createdAt);
            if (c != 0) return c;
            return a.name.compareToIgnoreCase(b.name);
        });
        return out;
    }

    synchronized EnvRecord find(String envId) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return null;
        for (EnvRecord rec : list()) {
            if (rec.envId.equals(envId)) return rec;
        }
        return null;
    }

    synchronized String create(String rawName, String rawPersona) {
        String persona = normalizePersona(rawPersona);
        String template = templateForPersona(persona);
        JSONObject root = loadRegistry();
        JSONArray envs = root.optJSONArray("environments");
        if (envs == null) {
            envs = new JSONArray();
        }
        String envId = newEnvId();
        while (profileFile(envId).exists() || findMeta(envs, envId) >= 0) envId = newEnvId();
        String name = sanitizeName(rawName);
        if (name.isEmpty()) name = "我的环境 " + (envs.length() + 1);
        long now = System.currentTimeMillis();
        int maxOrder = -1;
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta != null) maxOrder = Math.max(maxOrder, meta.optInt("order", i));
        }
        int order = maxOrder + 1;
        String color = COLORS[order % COLORS.length];
        try {
            JSONObject profile = templateProfile(template, envId, name);
            saveProfileFile(envId, profile);
            writeSwitches(envId, profile);
            JSONObject meta = new JSONObject();
            meta.put("envId", envId);
            meta.put("name", name);
            meta.put("color", color);
            meta.put("order", order);
            meta.put("template", template);
            meta.put("persona", persona);
            meta.put("createdAt", now);
            meta.put("updatedAt", now);
            meta.put("revision", 1);
            envs.put(meta);
            root.put("environments", envs);
            root.put("onboarded", true);
            root.put("default_persona", persona);
            saveRegistry(root);
            Log.i(TAG, "create envId=" + envId + " template=" + template + " persona=" + persona);
            return envId;
        } catch (Exception e) {
            Log.e(TAG, "create failed envId=" + envId + ": " + e.getMessage());
            return null;
        }
    }

    synchronized boolean delete(String envId) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return false;
        JSONObject root = loadRegistry();
        JSONArray envs = root.optJSONArray("environments");
        boolean removed = false;
        try {
            if (envs != null) {
                JSONArray kept = new JSONArray();
                for (int i = 0; i < envs.length(); i++) {
                    JSONObject meta = envs.optJSONObject(i);
                    if (meta != null && envId.equals(meta.optString("envId", ""))) {
                        removed = true;
                        continue;
                    }
                    kept.put(meta);
                }
                root.put("environments", kept);
            }
            if (envId.equals(root.optString("last_active_env", ""))) {
                root.put("last_active_env", "");
            }
        } catch (Exception e) {
            Log.e(TAG, "delete registry update failed envId=" + envId + ": " + e.getMessage());
            return false;
        }
        saveRegistry(root);
        File pf = profileFile(envId);
        if (pf.exists() && !pf.delete()) Log.w(TAG, "profile delete failed: " + pf);
        File dir = AuroraEnvPaths.envDir(mFilesDir, envId);
        deleteRecursively(dir);
        Log.i(TAG, "delete envId=" + envId + " removedMeta=" + removed);
        return removed || !dir.exists();
    }

    synchronized String defaultPersona() {
        return normalizePersona(loadRegistry().optString("default_persona", DEFAULT_PERSONA));
    }

    synchronized String lastActiveEnv() {
        String envId = loadRegistry().optString("last_active_env", "");
        return AuroraEnvPaths.isValidEnvId(envId) ? envId : "";
    }

    synchronized void setLastActive(String envId) {
        JSONObject root = loadRegistry();
        String value = AuroraEnvPaths.isValidEnvId(envId) ? envId : "";
        if (value.equals(root.optString("last_active_env", ""))) return;
        try {
            root.put("last_active_env", value);
            saveRegistry(root);
        } catch (Exception e) {
            Log.w(TAG, "setLastActive failed: " + e.getMessage());
        }
    }

    synchronized JSONObject profileFor(EnvRecord rec) {
        JSONObject profile = null;
        File pf = profileFile(rec.envId);
        if (pf.isFile()) {
            try {
                profile = new JSONObject(readText(pf));
            } catch (Exception e) {
                Log.w(TAG, "profile parse failed envId=" + rec.envId + ": " + e.getMessage());
            }
        }
        if (profile == null) {
            profile = templateProfile(rec.template, rec.envId, rec.name);
            try {
                saveProfileFile(rec.envId, profile);
            } catch (Exception e) {
                Log.w(TAG, "profile create failed envId=" + rec.envId + ": " + e.getMessage());
            }
        }
        // registry 是名称/归属真值;防止旧 profile 改名后不一致。
        try {
            if (!rec.envId.equals(profile.optString("env_id", ""))) {
                profile.put("env_id", rec.envId);
            }
            if (!rec.name.equals(profile.optString("name", ""))) {
                profile.put("name", rec.name);
            }
        } catch (Exception ignored) {
            // JSONObject.put 仅在 key 为 null 时抛异常。
        }
        return profile;
    }

    synchronized String[] switchesFor(EnvRecord rec) {
        JSONObject profile = profileFor(rec);
        try {
            String text = writeSwitches(rec.envId, profile);
            return AuroraEnvSwitches.switchesToArgs(text);
        } catch (Exception e) {
            Log.e(TAG, "render switches failed envId=" + rec.envId + ": " + e.getMessage());
            return new String[0];
        }
    }

    private String writeSwitches(String envId, JSONObject profile) throws Exception {
        byte[] masterSeed = mVault.getOrCreateMasterSeed();
        String envSeedHex = AuroraEnvSeed.envSeedHex(masterSeed, envId);
        String text = AuroraEnvSwitches.render(profile, envSeedHex);
        File dir = AuroraEnvPaths.envDir(mFilesDir, envId);
        makeOwnerOnlyDir(dir);
        File file = new File(dir, AuroraEnvPaths.SWITCHES_FILE);
        atomicWrite(file, text);
        return text;
    }

    private void saveProfileFile(String envId, JSONObject profile) throws Exception {
        File dir = AuroraEnvPaths.profilesDir(mFilesDir);
        makeOwnerOnlyDir(dir);
        atomicWrite(profileFile(envId), profile.toString(2) + "\n");
    }

    private File profileFile(String envId) {
        return AuroraEnvPaths.profileFile(mFilesDir, envId);
    }

    private JSONObject loadRegistry() {
        JSONObject root = null;
        File file = AuroraEnvPaths.registryFile(mFilesDir);
        if (file.isFile()) {
            try {
                root = new JSONObject(readText(file));
            } catch (Exception e) {
                Log.w(TAG, "registry parse failed, rebuilding from profiles: " + e.getMessage());
            }
        }
        if (root == null) root = new JSONObject();
        boolean changed = false;
        try {
            if (!root.has("version")) {
                root.put("version", 1);
                changed = true;
            }
            if (!root.has("environments") || !(root.opt("environments") instanceof JSONArray)) {
                root.put("environments", new JSONArray());
                changed = true;
            }
            String dp = root.optString("default_persona", "");
            String normalized = normalizePersona(dp);
            if (!normalized.equals(dp)) {
                root.put("default_persona", normalized);
                changed = true;
            }
            if (!root.has("last_active_env")) {
                root.put("last_active_env", "");
                changed = true;
            }
            if (!root.has("onboarded")) {
                root.put("onboarded", false);
                changed = true;
            }
            if (syncExistingProfiles(root)) changed = true;
            if (root.optJSONArray("environments").length() > 0
                    && !root.optBoolean("onboarded", false)) {
                root.put("onboarded", true);
                changed = true;
            }
            if (changed) saveRegistry(root);
        } catch (Exception e) {
            Log.w(TAG, "registry normalize failed: " + e.getMessage());
        }
        return root;
    }

    /** 把已有 <filesDir>/profiles/<envId>.json(外部 Console / CI 写入)登记进 registry。 */
    private boolean syncExistingProfiles(JSONObject root) {
        File dir = AuroraEnvPaths.profilesDir(mFilesDir);
        File[] files = dir.listFiles();
        if (files == null) return false;
        JSONArray envs = root.optJSONArray("environments");
        boolean changed = false;
        int maxOrder = -1;
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta != null) maxOrder = Math.max(maxOrder, meta.optInt("order", i));
        }
        for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(".json")) continue;
            String envId = n.substring(0, n.length() - ".json".length());
            if (!AuroraEnvPaths.isValidEnvId(envId)) continue;
            if (findMeta(envs, envId) >= 0) continue;
            String name = envId;
            String persona = DEFAULT_PERSONA;
            try {
                JSONObject profile = new JSONObject(readText(f));
                String pn = profile.optString("name", "");
                if (!pn.trim().isEmpty()) name = sanitizeName(pn);
                JSONObject p = profile.optJSONObject("persona");
                if (p != null) persona = normalizePersona(p.optString("class", DEFAULT_PERSONA));
            } catch (Exception e) {
                Log.w(TAG, "skip unreadable profile " + f.getName() + ": " + e.getMessage());
                continue;
            }
            try {
                int order = ++maxOrder;
                JSONObject meta = new JSONObject();
                meta.put("envId", envId);
                meta.put("name", name);
                meta.put("color", COLORS[order % COLORS.length]);
                meta.put("order", order);
                meta.put("template", templateForPersona(persona));
                meta.put("persona", persona);
                meta.put("createdAt", f.lastModified());
                meta.put("updatedAt", f.lastModified());
                meta.put("revision", 1);
                envs.put(meta);
                changed = true;
            } catch (Exception e) {
                Log.w(TAG, "sync profile meta failed: " + e.getMessage());
            }
        }
        return changed;
    }

    private static int findMeta(JSONArray envs, String envId) {
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta != null && envId.equals(meta.optString("envId", ""))) return i;
        }
        return -1;
    }

    private void saveRegistry(JSONObject root) {
        try {
            makeOwnerOnlyDir(AuroraEnvPaths.envsDir(mFilesDir));
            atomicWrite(AuroraEnvPaths.registryFile(mFilesDir), root.toString(2) + "\n");
        } catch (Exception e) {
            Log.e(TAG, "save registry failed: " + e.getMessage());
        }
    }

    static String normalizePersona(String raw) {
        String p = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (p.equals(PERSONA_PHONE) || p.equals(PERSONA_TABLET) || p.equals(PERSONA_DESKTOP)) {
            return p;
        }
        return DEFAULT_PERSONA;
    }

    static String normalizeTemplate(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (t.equals("phone") || t.equals("tablet") || t.equals("desktop")) return t;
        return "";
    }

    static String templateForPersona(String persona) {
        String p = normalizePersona(persona);
        if (p.equals(PERSONA_TABLET)) return "tablet";
        if (p.equals(PERSONA_DESKTOP)) return "desktop";
        return "phone";
    }

    static String personaForTemplate(String template) {
        String t = normalizeTemplate(template);
        if (t.equals("tablet")) return PERSONA_TABLET;
        if (t.equals("desktop")) return PERSONA_DESKTOP;
        return PERSONA_PHONE;
    }

    static String personaTitle(String persona) {
        String p = normalizePersona(persona);
        if (p.equals(PERSONA_TABLET)) return "平板 · Galaxy Tab A9";
        if (p.equals(PERSONA_DESKTOP)) return "桌面仿真 · Windows 11";
        return "手机 · Pixel 8 Pro";
    }

    static String templateSubtitle(String template) {
        String t = normalizeTemplate(template);
        if (t.equals("tablet")) return "Android 14 · 1920×1200 @1.5x · 8 核 8GB";
        if (t.equals("desktop")) return "Windows 11 · 1920×1080 @1x · 16 核 8GB";
        return "Android 15 · 1344×2992 @3x · 9 核 8GB";
    }

    static String sanitizeName(String raw) {
        if (raw == null) return "";
        String n = raw.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        while (n.contains("  ")) n = n.replace("  ", " ");
        if (n.length() > 48) n = n.substring(0, 48).trim();
        return n;
    }

    private String newEnvId() {
        StringBuilder sb = new StringBuilder("env_");
        for (int i = 0; i < 26; i++) {
            sb.append(ALPHABET.charAt(mRandom.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    static JSONObject templateProfile(String template, String envId, String name) {
        String t = normalizeTemplate(template);
        if (t.isEmpty()) t = "phone";
        try {
            JSONObject persona = new JSONObject();
            JSONObject noise = new JSONObject();
            JSONObject media = new JSONObject();
            JSONObject network = new JSONObject();
            String personaClass;
            if (t.equals("tablet")) {
                personaClass = PERSONA_TABLET;
                persona.put("class", personaClass);
                persona.put("os", new JSONObject().put("name", "Android").put("version", "14"));
                persona.put("browser", browserJson());
                persona.put("device", deviceJson("samsung", "SM-X110", 8, 8.0, "arm64"));
                persona.put("gpu", new JSONObject()
                        .put("vendor", "ARM").put("renderer", "Mali-G610").put("tier", "flagship"));
                persona.put("screen", screenJson(1920, 1200, 1.5, "landscape-primary"));
                persona.put("fonts", fontsJson("android_14_samsung"));
                persona.put("timezone", "Asia/Tokyo");
                persona.put("languages", new JSONArray().put("ja-JP").put("en-US"));
                persona.put("accept_language", "ja-JP,en-US;q=0.8");
                persona.put("locale", localeJson("ja-JP", "h23"));
                media.put("camera", "none").put("microphone", "virtual:silence")
                        .put("device_count", 1);
            } else if (t.equals("desktop")) {
                personaClass = PERSONA_DESKTOP;
                persona.put("class", personaClass);
                persona.put("os", new JSONObject().put("name", "Windows").put("version", "11"));
                persona.put("browser", browserJson());
                persona.put("device", deviceJson("Generic", "Desktop PC", 16, 8.0, "x64"));
                persona.put("gpu", new JSONObject()
                        .put("vendor", "Google Inc. (NVIDIA)")
                        .put("renderer", "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Direct3D11)")
                        .put("tier", "flagship"));
                persona.put("screen", screenJson(1920, 1080, 1.0, "landscape-primary"));
                persona.put("fonts", fontsJson("windows_11_latin"));
                persona.put("timezone", "America/Los_Angeles");
                persona.put("languages", new JSONArray().put("en-US").put("en"));
                persona.put("accept_language", "en-US,en;q=0.9");
                persona.put("locale", localeJson("en-US", "h12"));
                media.put("camera", "none").put("microphone", "none").put("device_count", 0);
            } else {
                personaClass = PERSONA_PHONE;
                persona.put("class", personaClass);
                persona.put("os", new JSONObject().put("name", "Android").put("version", "15"));
                persona.put("browser", browserJson());
                persona.put("device", deviceJson("Google", "Pixel 8 Pro", 9, 8.0, "arm64"));
                persona.put("gpu", new JSONObject()
                        .put("vendor", "ARM").put("renderer", "Mali-G715").put("tier", "flagship"));
                persona.put("screen", screenJson(1344, 2992, 3.0, "portrait-primary"));
                persona.put("fonts", fontsJson("android_15_aosp"));
                persona.put("timezone", "Asia/Singapore");
                persona.put("languages", new JSONArray().put("en-SG").put("en-US").put("zh-CN"));
                persona.put("accept_language", "en-SG,en-US;q=0.9,zh-CN;q=0.8");
                persona.put("locale", localeJson("en-SG", "h23"));
                media.put("camera", "virtual:file").put("microphone", "virtual:silence")
                        .put("device_count", 2);
            }
            noise.put("canvas2d", new JSONObject().put("enabled", true).put("amplitude", 2));
            noise.put("webgl", new JSONObject()
                    .put("enabled", true).put("amplitude", 1).put("spoof_params", true));
            noise.put("webgpu", new JSONObject().put("enabled", true).put("spoof_adapter", true));
            noise.put("audio", new JSONObject().put("enabled", true).put("amplitude_ppm", 1.5));
            noise.put("sensors", new JSONObject().put("enabled", true).put("jitter", 0.02));
            noise.put("text_metrics", new JSONObject()
                    .put("enabled", true).put("width_scale_ppm", 150.0));
            network.put("proxy", new JSONObject().put("type", "").put("host", "").put("port", 0));
            network.put("quic", false);
            network.put("webrtc_policy", "disable_non_proxied_udp");
            network.put("geo_align", true);

            JSONObject profile = new JSONObject();
            profile.put("schema_version", 1);
            profile.put("env_id", envId);
            profile.put("name", name);
            profile.put("env_slot", 0);
            profile.put("tags", new JSONArray());
            profile.put("persona", persona);
            profile.put("noise", noise);
            profile.put("media", media);
            profile.put("network", network);
            profile.put("seed_ref", "vault://env/" + envId + "/seed");
            profile.put("revision", 1);
            return profile;
        } catch (Exception e) {
            throw new IllegalStateException("模板 Profile 构建失败: " + e.getMessage(), e);
        }
    }

    private static JSONObject browserJson() throws Exception {
        return new JSONObject()
                .put("channel", "stable")
                .put("major", 162)
                .put("full_version", "162.0.8228.27");
    }

    private static JSONObject deviceJson(
            String brand, String model, int cpuCores, double memoryGb, String arch)
            throws Exception {
        return new JSONObject()
                .put("brand", brand)
                .put("model", model)
                .put("cpu_cores", cpuCores)
                .put("memory_gb", memoryGb)
                .put("arch", arch);
    }

    private static JSONObject screenJson(
            int width, int height, double dpr, String orientation) throws Exception {
        return new JSONObject()
                .put("width", width)
                .put("height", height)
                .put("dpr", dpr)
                .put("color_depth", 24)
                .put("orientation", orientation);
    }

    private static JSONObject fontsJson(String profile) throws Exception {
        return new JSONObject().put("profile", profile).put("allow_local_font_access", false);
    }

    private static JSONObject localeJson(String defaultLocale, String hourCycle) throws Exception {
        return new JSONObject()
                .put("default", defaultLocale)
                .put("calendar", "gregory")
                .put("numbering_system", "latn")
                .put("hour_cycle", hourCycle);
    }

    private static void atomicWrite(File target, String text) throws Exception {
        File parent = target.getParentFile();
        if (parent != null) makeOwnerOnlyDir(parent);
        File tmp = new File(parent, target.getName() + ".tmp");
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.getFD().sync();
        } finally {
            out.close();
        }
        restrictToOwner(tmp);
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!tmp.renameTo(target)) {
                throw new IllegalStateException("无法写入文件: " + target.getAbsolutePath());
            }
        }
    }

    private static String readText(File file) throws Exception {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static void makeOwnerOnlyDir(File dir) {
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        dir.setReadable(false, false);
        dir.setWritable(false, false);
        dir.setExecutable(false, false);
        dir.setReadable(true, true);
        dir.setWritable(true, true);
        dir.setExecutable(true, true);
    }

    private static void restrictToOwner(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setExecutable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }
}

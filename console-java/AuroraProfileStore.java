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
 *   - <filesDir>/AuroraEnvs/registry.json:环境列表/名称/颜色/顺序/人格/默认人格/引导标记/上次使用/
 *     并行槽 slot(0/1,0075 双槽:每个槽一个 Chromium 浏览器进程,最多两个槽同时运行,
 *     建第三个环境时替换最近最少使用且非上次使用的环境所占槽);
 *   - <filesDir>/profiles/<envId>.json:完整 Profile(与外部 Console 同 schema);
 *   - <filesDir>/AuroraProfiles/<envId>/aurora-env.switches:内核读取的环境开关清单(无代理凭据);
 *     <filesDir>/AuroraEnvs/<envId>/aurora-env.switches 是迁移前旧路径,仅在新路径缺失时只读兜底。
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
        /** M2b(0075): 并行槽 0/1(registry.json 的 slot,缺省按 0 兼容旧数据)。 */
        final int slot;
        JSONObject profile;

        EnvRecord(
                String envId,
                String name,
                String color,
                int order,
                String template,
                String persona,
                long createdAt,
                long updatedAt,
                int slot) {
            this.envId = envId;
            this.name = name;
            this.color = color;
            this.order = order;
            this.template = template;
            this.persona = persona;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.slot = AuroraEnvPaths.normalizeSlot(slot);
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
                    created, updated, meta.optInt("slot", 0)));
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
        return createWithProfile(rawName, rawPersona, null, false);
    }

    /**
     * 从自定义模板(JSONObject,来自 templates.json 或编辑器「另存为模板」)新建环境;blank=true
     * 时用空白档(手机模板但噪声全关、媒体设备归零)。其余流程与 {@link #create} 一致:
     * 分配 envId/color/order/slot、写 profiles/<envId>.json 与开关清单、登记 registry。
     */
    synchronized String createFromTemplate(
            String rawName, String rawPersona, JSONObject templateJson, boolean blank) {
        return createWithProfile(rawName, rawPersona, templateJson, blank);
    }

    private synchronized String createWithProfile(
            String rawName, String rawPersona, JSONObject templateJson, boolean blank) {
        if (rawPersona == null || rawPersona.trim().isEmpty()) {
            String cls = templateJson == null ? "" : templateJson.optString("class", "");
            rawPersona = cls;
        }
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
        int slot = allocateSlot(envs, root);
        try {
            JSONObject profile;
            if (templateJson != null) {
                profile = materializeTemplate(templateJson, persona, envId, name, slot);
            } else if (blank) {
                profile = blankProfile(template, envId, name, slot);
            } else {
                profile = templateProfile(template, envId, name, slot);
            }
            saveProfileFile(envId, profile);
            writeSwitches(envId, profile);
            JSONObject meta = new JSONObject();
            meta.put("envId", envId);
            meta.put("slot", slot);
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
            Log.i(TAG, "create envId=" + envId + " template=" + template + " persona=" + persona
                    + " slot=" + slot + (templateJson != null ? " customTemplate" : "")
                    + (blank ? " blank" : ""));
            return envId;
        } catch (Exception e) {
            Log.e(TAG, "create failed envId=" + envId + ": " + e.getMessage());
            return null;
        }
    }

    static final class UpdateResult {
        final boolean ok;
        final long revision;
        final String error;

        UpdateResult(boolean ok, long revision, String error) {
            this.ok = ok;
            this.revision = revision;
            this.error = error;
        }

        static UpdateResult fail(String message) {
            return new UpdateResult(false, 0L, message == null ? "未知错误" : message);
        }
    }

    /**
     * 编辑已有环境(M2 管理台):同时更新 profiles/<envId>.json、AuroraProfiles/<envId>/aurora-env.switches 与
     * registry.json 的 name/persona/template/updatedAt/revision。
     *
     * 落盘前先干跑 EnvSwitches.render:字段不合法(如代理缺 host、媒体模式不支持)时直接返回
     * 失败,不会留下半更新文件。envId 与颜色/顺序/创建时间不变;seed 不变(同 envId 派生)。
     */
    synchronized UpdateResult update(String envId, String rawName, JSONObject profile) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) {
            return UpdateResult.fail(AuroraEnvPaths.envIdError(envId));
        }
        if (profile == null) return UpdateResult.fail("缺少 Profile");
        JSONObject root = loadRegistry();
        JSONArray envs = root.optJSONArray("environments");
        int idx = envs == null ? -1 : findMeta(envs, envId);
        if (idx < 0) return UpdateResult.fail("环境不存在: " + envId);
        JSONObject meta = envs.optJSONObject(idx);
        if (meta == null) return UpdateResult.fail("环境元数据损坏: " + envId);
        try {
            JSONObject p = new JSONObject(profile.toString());
            p.put("env_id", envId);
            p.put("env_slot", AuroraEnvPaths.normalizeSlot(meta.optInt("slot", 0)));
            String name = sanitizeName(rawName);
            if (name.isEmpty()) name = sanitizeName(meta.optString("name", ""));
            if (name.isEmpty()) return UpdateResult.fail("环境名称不能为空");
            p.put("name", name);
            JSONObject personaObj = p.optJSONObject("persona");
            if (personaObj == null) return UpdateResult.fail("Profile 缺少 persona");
            String persona = personaObj.optString("class", "").trim().toLowerCase(Locale.ROOT);
            if (!persona.equals(PERSONA_PHONE)
                    && !persona.equals(PERSONA_TABLET)
                    && !persona.equals(PERSONA_DESKTOP)) {
                return UpdateResult.fail("不支持的模式类别: " + persona);
            }
            personaObj.put("class", persona);
            long prevRev = meta.optLong("revision", p.optInt("revision", 1));
            long revision = Math.max(prevRev + 1, p.optInt("revision", 0) + 1);
            p.put("revision", revision);
            String envSeedHex = AuroraEnvSeed.envSeedHex(mVault.getOrCreateMasterSeed(), envId);
            // 干跑:字段 -> 开关渲染失败的在这里就拒绝,不碰磁盘。
            String switchesText = AuroraEnvSwitches.render(p, envSeedHex);
            saveProfileFile(envId, p);
            writeSwitchesText(envId, switchesText);
            meta.put("name", name);
            meta.put("persona", persona);
            meta.put("template", templateForPersona(persona));
            meta.put("updatedAt", System.currentTimeMillis());
            meta.put("revision", revision);
            saveRegistry(root);
            Log.i(TAG, "update envId=" + envId + " revision=" + revision + " persona=" + persona);
            return new UpdateResult(true, revision, null);
        } catch (Exception e) {
            Log.e(TAG, "update failed envId=" + envId + ": " + e.getMessage());
            return UpdateResult.fail(e.getMessage());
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
        // M2 单 APK:内核运行 Profile 目录 AuroraProfiles/<envId> 由管理台删除时同步清理
        // (内核冷启也会按 registry 清孤儿,这里是双保险);运行状态文件与挂起请求同属该
        // 环境,一并清理(避免残留状态把已删环境显示为运行中,或让内核读到指向已删环境的请求)。
        try {
            File sf = AuroraEnvPaths.statusFile(mFilesDir, envId);
            if (sf.exists() && !sf.delete()) Log.w(TAG, "status delete failed: " + sf);
        } catch (Exception e) {
            Log.w(TAG, "status delete error envId=" + envId + ": " + e.getMessage());
        }
        try {
            File kp = AuroraEnvPaths.auroraProfileDir(mFilesDir, envId);
            if (kp.exists()) {
                deleteRecursively(kp);
                if (kp.exists()) Log.w(TAG, "kernel profile delete incomplete: " + kp);
                else Log.i(TAG, "kernel profile deleted envId=" + envId);
            }
        } catch (Exception e) {
            Log.w(TAG, "kernel profile delete error envId=" + envId + ": " + e.getMessage());
        }
        clearPendingRequestFor(envId);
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
            // M2b(0075): 记录使用时间供两槽已满时的替换策略挑选最久未用的槽。
            JSONArray envs = root.optJSONArray("environments");
            JSONObject meta = envs == null ? null : envs.optJSONObject(findMeta(envs, value));
            if (!value.isEmpty() && meta != null) {
                meta.put("last_used_at", System.currentTimeMillis());
            }
            saveRegistry(root);
        } catch (Exception e) {
            Log.w(TAG, "setLastActive failed: " + e.getMessage());
        }
    }

    /**
     * M2b(0075): 读取 registry.json 里某环境的并行槽(0/1);envId 非法/未登记/registry 不可读
     * 一律回退 0(与内核 AuroraEnvFiles.slotForEnv 的旧数据容忍口径一致,未登记环境由内核拒启)。
     */
    static int slotForEnv(File filesDir, String envId) {
        if (!AuroraEnvPaths.isValidEnvId(envId)) return 0;
        File reg = AuroraEnvPaths.registryFile(filesDir);
        if (!reg.isFile()) return 0;
        try {
            JSONObject root = new JSONObject(readText(reg));
            JSONArray envs = root.optJSONArray("environments");
            if (envs == null) return 0;
            for (int i = 0; i < envs.length(); i++) {
                JSONObject meta = envs.optJSONObject(i);
                if (meta == null) continue;
                if (envId.equals(meta.optString("envId", ""))) {
                    return AuroraEnvPaths.normalizeSlot(meta.optInt("slot", 0));
                }
            }
        } catch (Exception ignored) {
            // 解析失败按槽 0 容错。
        }
        return 0;
    }

    /**
     * M2b(0075): 为新环境分配并行槽:优先空闲槽(0 再 1);两槽都占用时按旧壳替换策略,
     * 替换"最近最少使用且不是 last_active_env"的环境所占的槽(用 last_used_at,缺失回退
     * updatedAt/createdAt)。被替换环境保留其 slot 记录,之后再打开它时内核会在同槽内冷启
     * 替换当前占用者(同槽换环境)。
     */
    private int allocateSlot(JSONArray envs, JSONObject root) {
        boolean[] used = new boolean[AuroraEnvPaths.SLOT_COUNT];
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta == null) continue;
            used[AuroraEnvPaths.normalizeSlot(meta.optInt("slot", 0))] = true;
        }
        for (int s = 0; s < AuroraEnvPaths.SLOT_COUNT; s++) {
            if (!used[s]) return s;
        }
        String lastActive = root.optString("last_active_env", "");
        int victimSlot = 0;
        String victimEnv = "";
        long victimUsedAt = Long.MAX_VALUE;
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta == null) continue;
            String id = meta.optString("envId", "");
            if (id.equals(lastActive)) continue;
            long usedAt = meta.optLong("last_used_at",
                    meta.optLong("updatedAt", meta.optLong("createdAt", 0L)));
            if (usedAt < victimUsedAt) {
                victimUsedAt = usedAt;
                victimSlot = AuroraEnvPaths.normalizeSlot(meta.optInt("slot", 0));
                victimEnv = id;
            }
        }
        Log.i(TAG, "slot pool full, replace victim envId=" + victimEnv + " slot=" + victimSlot
                + " (lastActive=" + lastActive + ")");
        return victimSlot;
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
            profile = templateProfile(rec.template, rec.envId, rec.name, rec.slot);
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
            if (profile.optInt("env_slot", -1) != rec.slot) {
                profile.put("env_slot", rec.slot);
            }
        } catch (Exception ignored) {
            // JSONObject.put 仅在 key 为 null 时抛异常。
        }
        return profile;
    }

    synchronized String[] switchesFor(EnvRecord rec) {
        JSONObject profile = profileFor(rec);
        try {
            File newSwitches = AuroraEnvPaths.switchesFile(mFilesDir, rec.envId);
            if (newSwitches.isFile()) {
                String existing = readText(newSwitches);
                String[] args = AuroraEnvSwitches.switchesToArgs(existing);
                if (args.length > 0) return args;
                Log.w(TAG, "switches unreadable, regenerating new path envId=" + rec.envId);
            } else {
                // 新路径不存在时,仅在首次打开前只读兜底旧路径,不写新路径也不修改旧文件;
                // 内核读到后会把旧清单一次性迁移到 AuroraProfiles/<envId>/aurora-env.switches。
                File legacy = AuroraEnvPaths.legacySwitchesFile(mFilesDir, rec.envId);
                if (legacy.isFile()) {
                    String legacyText = readText(legacy);
                    String[] args = AuroraEnvSwitches.switchesToArgs(legacyText);
                    if (args.length > 0) {
                        Log.i(TAG, "switches using legacy read-only fallback envId=" + rec.envId);
                        return args;
                    }
                }
            }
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
        writeSwitchesText(envId, text);
        return text;
    }

    private void writeSwitchesText(String envId, String text) throws Exception {
        // 内核 0065 迁移后只认 AuroraProfiles/<envId>/aurora-env.switches;这是唯一写入目标。
        File target = AuroraEnvPaths.switchesFile(mFilesDir, envId);
        atomicWrite(target, text);
    }

    /**
     * 清掉指向该环境的挂起请求(若有):M2b(0075) 起请求按槽写在 pending_env_0/1.json,
     * 旧全局 pending_env.json 也在清理范围内。文件只留给内核消费,这里只在删除后兜底。
     */
    private void clearPendingRequestFor(String envId) {
        File[] candidates = {
            AuroraEnvPaths.pendingEnvFile(mFilesDir),
            AuroraEnvPaths.pendingEnvFile(mFilesDir, 0),
            AuroraEnvPaths.pendingEnvFile(mFilesDir, 1),
        };
        for (File pf : candidates) {
            if (!pf.isFile()) continue;
            try {
                JSONObject req = new JSONObject(readText(pf));
                if (envId.equals(req.optString("envId", ""))) {
                    if (pf.delete()) {
                        Log.i(TAG, "pending request cleared envId=" + envId + " file=" + pf.getName());
                    } else {
                        Log.w(TAG, "pending request delete failed: " + pf);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "pending request unreadable, left for kernel: " + e.getMessage());
            }
        }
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
            if (normalizeSlots(root)) changed = true;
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

    /**
     * M2b(0075): 给 registry.json 的旧环境补齐 slot:已有合法 slot(0/1)保持原值(包含两槽
     * 已满后新建环境与被替换环境共用同一槽的情况,这是替换策略的稳定结果);缺失/非法的
     * 按顺序优先分空闲槽,两槽都已出现则归槽 0。
     *
     * @return 是否有字段被改写
     */
    private static boolean normalizeSlots(JSONObject root) {
        JSONArray envs = root.optJSONArray("environments");
        if (envs == null) return false;
        boolean changed = false;
        boolean[] used = new boolean[AuroraEnvPaths.SLOT_COUNT];
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta == null) continue;
            int slot = meta.has("slot") ? meta.optInt("slot", -1) : -1;
            if (slot >= 0 && slot < AuroraEnvPaths.SLOT_COUNT) {
                used[slot] = true;
            }
        }
        for (int i = 0; i < envs.length(); i++) {
            JSONObject meta = envs.optJSONObject(i);
            if (meta == null) continue;
            int slot = meta.has("slot") ? meta.optInt("slot", -1) : -1;
            if (slot >= 0 && slot < AuroraEnvPaths.SLOT_COUNT) continue;
            int assigned = 0;
            for (int s = 0; s < AuroraEnvPaths.SLOT_COUNT; s++) {
                if (!used[s]) {
                    assigned = s;
                    used[s] = true;
                    break;
                }
            }
            try {
                meta.put("slot", assigned);
                changed = true;
            } catch (Exception ignored) {
                // JSONObject.put 固定 key/value 不会失败。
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

    /**
     * 桌面模板 gpu.renderer:与内核 0008 静态 GPU 池 Windows config #11 的
     * UNMASKED_RENDERER_WEBGL 原文逐字一致(仅 Console 模板数据对齐;内核不消费该字段,
     * 实际渲染串由 seed 从池中选取)。
     */
    static final String GPU_RENDERER_DESKTOP =
            "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Laptop GPU (0x000028E0) Direct3D11 vs_5_0 ps_5_0,"
                    + " D3D11)";

    /** 自定义模板文件:<filesDir>/AuroraEnvs/templates.json。 */
    File customTemplatesFile() {
        return new File(new File(mFilesDir, "AuroraEnvs"), "templates.json");
    }

    /** 读取全部自定义模板(每项 {name, persona, updated_at, profile});文件缺失/损坏返回空数组。 */
    synchronized JSONArray customTemplates() {
        File f = customTemplatesFile();
        if (!f.isFile()) return new JSONArray();
        try {
            JSONObject root = new JSONObject(readText(f));
            JSONArray arr = root.optJSONArray("templates");
            return arr == null ? new JSONArray() : arr;
        } catch (Exception e) {
            Log.e(TAG, "read custom templates failed: " + e.getMessage());
            return new JSONArray();
        }
    }

    synchronized List<String> customTemplateNames() {
        JSONArray arr = customTemplates();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String n = o.optString("name", "").trim();
            if (!n.isEmpty()) out.add(n);
        }
        return out;
    }

    synchronized JSONObject customTemplate(String name) {
        JSONArray arr = customTemplates();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && name.equals(o.optString("name", ""))) return o;
        }
        return null;
    }

    /**
     * 「另存为模板」:把当前编辑器收集的 Profile 去掉 envId/name/slot/seed/revision 等
     * 实例字段后存为自定义模板;同名覆盖。返回 null=成功,否则错误文案。
     */
    synchronized String saveCustomTemplate(String rawName, String persona, JSONObject profile) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) return "模板名称不能为空";
        if (name.length() > 40) return "模板名称不能超过 40 个字符";
        if (profile == null) return "缺少模板内容";
        try {
            JSONObject cleaned = new JSONObject(profile.toString());
            for (String key : new String[] {
                "env_id", "name", "env_slot", "seed_ref", "revision", "created_at", "updated_at",
                "tags",
            }) {
                cleaned.remove(key);
            }
            cleaned.put("schema_version", 1);
            String cls = normalizePersona(persona);
            JSONObject personaObj = cleaned.optJSONObject("persona");
            if (personaObj != null) personaObj.put("class", cls);
            JSONArray arr = customTemplates();
            boolean replaced = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && name.equals(o.optString("name", ""))) {
                    o.put("persona", cls);
                    o.put("updated_at", System.currentTimeMillis());
                    o.put("profile", cleaned);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                arr.put(new JSONObject()
                        .put("name", name)
                        .put("persona", cls)
                        .put("updated_at", System.currentTimeMillis())
                        .put("profile", cleaned));
            }
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("templates", arr);
            atomicWrite(customTemplatesFile(), root.toString());
            Log.i(TAG, "save custom template name=" + name + " persona=" + cls
                    + " replaced=" + replaced);
            return null;
        } catch (Exception e) {
            Log.e(TAG, "save custom template failed: " + e.getMessage());
            return "保存模板失败: " + e.getMessage();
        }
    }

    /** 用自定义模板物化一个新 Profile:覆写实例字段并重算派生 accept_language。 */
    private static JSONObject materializeTemplate(
            JSONObject templateJson, String persona, String envId, String name, int slot)
            throws Exception {
        JSONObject profile = new JSONObject(templateJson.toString());
        profile.put("schema_version", 1);
        profile.put("env_id", envId);
        profile.put("name", name);
        profile.put("env_slot", AuroraEnvPaths.normalizeSlot(slot));
        profile.put("seed_ref", "vault://env/" + envId + "/seed");
        profile.put("revision", 1);
        if (!profile.has("tags")) profile.put("tags", new JSONArray());
        profile.remove("created_at");
        profile.remove("updated_at");
        JSONObject personaObj = profile.optJSONObject("persona");
        if (personaObj == null) throw new IllegalArgumentException("模板缺少 persona");
        personaObj.put("class", persona);
        JSONObject locale = personaObj.optJSONObject("locale");
        if (locale == null) {
            locale = new JSONObject();
            personaObj.put("locale", locale);
        }
        if (!locale.has("default")) locale.put("default", "en-US");
        if (!locale.has("calendar")) locale.put("calendar", "gregory");
        if (!locale.has("numbering_system")) locale.put("numbering_system", "latn");
        if (!locale.has("hour_cycle")) locale.put("hour_cycle", "h23");
        JSONObject fonts = personaObj.optJSONObject("fonts");
        if (fonts == null) {
            personaObj.put("fonts", fontsJson("android_15_aosp"));
        } else {
            if (!fonts.has("profile")) fonts.put("profile", "android_15_aosp");
            if (!fonts.has("allow_local_font_access")) fonts.put("allow_local_font_access", false);
        }
        String derived = AuroraFieldSpecs.deriveAcceptLanguage(personaObj.optJSONArray("languages"));
        if (!derived.isEmpty()) personaObj.put("accept_language", derived);
        return profile;
    }

    /**
     * 空白档:手机模板骨架,但全部噪声开关关闭、媒体设备归零、代理直连;用于「从模板新建 → 空白」。
     * registry 的 template/persona 仍为 phone/android_phone(不新增 schema 枚举)。
     */
    static JSONObject blankProfile(String template, String envId, String name, int slot) {
        JSONObject profile = templateProfile(template, envId, name, slot);
        JSONObject noise = profile.optJSONObject("noise");
        if (noise != null) {
            for (String key : new String[] {
                "canvas2d", "webgl", "webgpu", "audio", "sensors", "text_metrics",
            }) {
                JSONObject o = noise.optJSONObject(key);
                if (o != null) {
                    try {
                        o.put("enabled", false);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        JSONObject media = profile.optJSONObject("media");
        if (media != null) {
            try {
                media.put("camera", "none");
                media.put("microphone", "none");
                media.put("device_count", 0);
            } catch (Exception ignored) {
            }
        }
        return profile;
    }

    static JSONObject templateProfile(String template, String envId, String name) {
        return templateProfile(template, envId, name, 0);
    }

    static JSONObject templateProfile(String template, String envId, String name, int slot) {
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
                persona.put("accept_language", "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7");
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
                        .put("renderer", GPU_RENDERER_DESKTOP)
                        .put("tier", "flagship"));
                persona.put("screen", screenJson(1920, 1080, 1.0, "landscape-primary"));
                persona.put("fonts", fontsJson("windows_11_latin"));
                persona.put("timezone", "America/Los_Angeles");
                persona.put("languages", new JSONArray().put("en-US").put("en"));
                persona.put("accept_language", "en-US,en;q=0.9");
                persona.put("locale", localeJson("en-US", "h12"));
                media.put("camera", "none").put("microphone", "virtual:silence")
                        .put("device_count", 1);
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
                persona.put("accept_language", "en-SG,en-US;q=0.9,zh-CN;q=0.8,en;q=0.7,zh;q=0.6");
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
            profile.put("env_slot", AuroraEnvPaths.normalizeSlot(slot));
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

    static void atomicWrite(File target, String text) throws Exception {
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

    static String readText(File file) throws Exception {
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

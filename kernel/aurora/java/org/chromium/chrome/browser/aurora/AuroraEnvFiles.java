// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import android.util.Log;

import org.chromium.base.ContextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Aurora(0061): 内核侧环境文件布局与安全读写(单 APK 多 Profile 的 M2 控制面)。
 *
 * 布局(全部在应用私有目录,任何环境数据都不写 SharedPreferences):
 *   <filesDir>/AuroraProfiles/<envId>/                        每个环境独立的 Chromium user-data-dir
 *   <filesDir>/AuroraProfiles/<envId>/Default/               该环境的 Default Profile(0075 起)
 *   <filesDir>/AuroraProfiles/<envId>/aurora-env.switches     内核落盘的指纹开关清单(已剥代理凭据)
 *   <filesDir>/AuroraEnvs/<envId>/aurora-env.switches         M1 旧清单路径(只读迁移源;新路径存在后不再读取)
 *   <filesDir>/AuroraEnvs/<envId>/snapshot.json               标签快照(管理台只读;路径保持不变)
 *   <filesDir>/AuroraEnvs/registry.json                       环境注册表(管理台维护,唯一真值;每条目含 slot 0/1)
 *   <filesDir>/aurora/pending_env_<slot>.json                 管理台→槽进程一次性请求(内核读后即删,0075 起)
 *   <filesDir>/aurora/pending_env.json                        旧全局请求文件(仅兼容旧管理台;主进程转投槽)
 *   <filesDir>/aurora/status/<envId>.json                     内核→管理台运行状态(含 slot)
 *
 * 双槽(0073 起):槽 0 进程后缀 `:env0`、槽 1 进程后缀 `:env1`;每个槽进程只加载一个环境的
 * Profile(自己的 user-data-dir),跨槽切换不再杀对方进程。槽 1 的 privileged/GPU 子进程用
 * 独立服务类前缀(0074),避免两个浏览器进程争用同一个 :privileged_processN。
 *
 * envId 规则与管理台 AuroraEnvPaths 一致:env_ + 26 位 Crockford Base32。
 */
public final class AuroraEnvFiles {
    private static final String TAG = "AuroraEnv";

    public static final String PROFILES_DIR = "AuroraProfiles";
    public static final String LEGACY_ENVS_DIR = "AuroraEnvs";
    public static final String SWITCHES_FILE = "aurora-env.switches";
    public static final String PENDING_ENV_FILE = "pending_env.json";
    /** Aurora(0075): 双槽并行数。 */
    public static final int SLOT_COUNT = 2;
    /** Aurora(0075): 非槽进程(主进程/子服务/管理台)的 slot 返回值。 */
    public static final int SLOT_NONE = -1;
    public static final String AURORA_DIR = "aurora";
    public static final String STATUS_DIR = "status";
    public static final String REGISTRY_FILE = "registry.json";

    static final int MAX_SWITCHES_BYTES = 1024 * 1024;
    static final int MAX_JSON_BYTES = 64 * 1024;

    private static final Pattern ENV_ID_RE = Pattern.compile("\\Aenv_[0-9A-HJKMNP-TV-Z]{26}\\z");

    private AuroraEnvFiles() {}

    /** 严格 envId:与管理台 AuroraEnvPaths 同规则,用于落盘目录/状态文件与 pending 请求。 */
    public static boolean isStrictEnvId(String envId) {
        return envId != null && ENV_ID_RE.matcher(envId).matches();
    }

    public static File profilesRoot(File filesDir) {
        return new File(filesDir, PROFILES_DIR);
    }

    public static File profileDir(File filesDir, String envId) {
        return new File(profilesRoot(filesDir), envId);
    }

    /** 新清单路径:<filesDir>/AuroraProfiles/<envId>/aurora-env.switches。 */
    public static File switchesFile(File filesDir, String envId) {
        return new File(profileDir(filesDir, envId), SWITCHES_FILE);
    }

    public static File legacyEnvDir(File filesDir, String envId) {
        return new File(new File(filesDir, LEGACY_ENVS_DIR), envId);
    }

    public static File legacySwitchesFile(File filesDir, String envId) {
        return new File(legacyEnvDir(filesDir, envId), SWITCHES_FILE);
    }

    public static File auroraDir(File filesDir) {
        return new File(filesDir, AURORA_DIR);
    }

    /** 旧全局请求文件(只有主进程兼容旧管理台时读取,0075 起槽进程只认自己的槽文件)。 */
    public static File pendingFile(File filesDir) {
        return new File(auroraDir(filesDir), PENDING_ENV_FILE);
    }

    /**
     * Aurora(0075): 槽控制文件 <filesDir>/aurora/pending_env_<slot>.json;slot<0 时返回旧全局文件。
     */
    public static File pendingFile(File filesDir, int slot) {
        if (slot < 0) return pendingFile(filesDir);
        return new File(auroraDir(filesDir), slotPendingFileName(slot));
    }

    public static String slotPendingFileName(int slot) {
        return "pending_env_" + (slot == 1 ? 1 : 0) + ".json";
    }

    /**
     * Aurora(0075): 进程名所属环境槽:`:env0` → 0,`:env1` → 1,其余(主进程、:aurora_console、
     * 子服务进程等)→ -1。只按最后一段冒号后缀精确匹配,不接受 `:env0_privileged_processN`。
     */
    public static int slotForProcessName(String processName) {
        if (processName == null) return SLOT_NONE;
        int colon = processName.lastIndexOf(':');
        if (colon < 0) return SLOT_NONE;
        String suffix = processName.substring(colon + 1);
        if ("env0".equals(suffix)) return 0;
        if ("env1".equals(suffix)) return 1;
        return SLOT_NONE;
    }

    /** Aurora(0075): 当前进程所属环境槽(见 {@link #slotForProcessName(String)})。 */
    public static int slotForThisProcess() {
        return slotForProcessName(ContextUtils.getProcessName());
    }

    public static File statusDir(File filesDir) {
        return new File(auroraDir(filesDir), STATUS_DIR);
    }

    public static File statusFile(File filesDir, String envId) {
        return new File(statusDir(filesDir), envId + ".json");
    }

    public static File registryFile(File filesDir) {
        return new File(new File(filesDir, LEGACY_ENVS_DIR), REGISTRY_FILE);
    }

    /**
     * 读取某环境落盘的开关清单(每行一条,忽略空行与 # 注释)。
     *
     * Aurora(0065): 只认新路径 AuroraProfiles/<envId>/aurora-env.switches;新路径不存在时才
     * 只读旧路径 AuroraEnvs/<envId>/aurora-env.switches 作为迁移源,并把原文原子写一份到
     * 新路径(只迁移一次,旧文件保留给回滚/老管理台读取)。新路径一旦存在就不再比较 mtime、
     * 不再读旧路径,避免新旧路径按 mtime 来回覆盖形成循环。迁移写失败时本次仍返回旧路径内容
     * (旧路径保持只读,下次再试迁移)。
     */
    public static String[] readSwitches(File filesDir, String envId) {
        if (!isStrictEnvId(envId)) return null;
        File next = switchesFile(filesDir, envId);
        boolean fromLegacy = !next.isFile();
        File source = next;
        if (fromLegacy) {
            File legacy = legacySwitchesFile(filesDir, envId);
            if (!legacy.isFile()) return null;
            source = legacy;
        }
        String text = readText(source, MAX_SWITCHES_BYTES);
        if (text == null) return null;
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            lines.add(line);
        }
        if (lines.isEmpty()) return null;
        if (fromLegacy) {
            if (atomicWrite(next, text)) {
                Log.i(TAG, "migrated legacy switches env=" + envId + " -> " + next);
            } else {
                Log.w(TAG, "legacy switches migration failed env=" + envId);
            }
        }
        return lines.toArray(new String[0]);
    }

    /**
     * Aurora(0067): envId 是否仍登记在 <filesDir>/AuroraEnvs/registry.json 的 environments 中。
     * 应用 pending_env / 私有自启 envId 前先做此校验,防止管理台已删除的环境经 pending
     * 指向旧 envId 复活 AuroraProfiles/<envId> 目录或迁移旧清单。registry 缺失/不可解析/
     * 无 environments 数组一律视为未登记(拒绝请求)。
     */
    public static boolean isEnvRegistered(File filesDir, String envId) {
        if (!isStrictEnvId(envId)) return false;
        Set<String> known = readRegisteredEnvIds(filesDir);
        return known != null && known.contains(envId);
    }

    /**
     * Aurora(0075): 读取 registry.json 中某环境的条目;未登记/registry 不可读/无 environments
     * 数组返回 null。
     */
    private static JSONObject readRegistryEnv(File filesDir, String envId) {
        if (!isStrictEnvId(envId)) return null;
        File reg = registryFile(filesDir);
        if (!reg.isFile()) return null;
        String text = readText(reg, MAX_JSON_BYTES);
        if (text == null) return null;
        try {
            JSONObject root = new JSONObject(text);
            JSONArray envs = root.optJSONArray("environments");
            if (envs == null) return null;
            for (int i = 0; i < envs.length(); i++) {
                JSONObject meta = envs.optJSONObject(i);
                if (meta == null) continue;
                if (envId.equals(meta.optString("envId", ""))) return meta;
            }
        } catch (Exception e) {
            Log.w(TAG, "registry unreadable: " + e.getMessage());
        }
        return null;
    }

    public static int normalizeSlot(int slot) {
        return slot == 1 ? 1 : 0;
    }

    /**
     * Aurora(0075): 环境在 registry.json 里登记的槽(0/1);未登记返回 {@link #SLOT_NONE}。
     * 旧 registry 没有 slot 字段(单槽时代)按槽 0 容忍,兼容旧管理台数据。
     */
    public static int slotForEnv(File filesDir, String envId) {
        JSONObject meta = readRegistryEnv(filesDir, envId);
        if (meta == null) return SLOT_NONE;
        return normalizeSlot(meta.optInt("slot", 0));
    }

    private static Set<String> readRegisteredEnvIds(File filesDir) {
        File reg = registryFile(filesDir);
        if (!reg.isFile()) return null;
        String text = readText(reg, MAX_JSON_BYTES);
        if (text == null) return null;
        Set<String> known = new HashSet<>();
        try {
            JSONObject root = new JSONObject(text);
            JSONArray envs = root.optJSONArray("environments");
            if (envs == null) return null;
            for (int i = 0; i < envs.length(); i++) {
                JSONObject meta = envs.optJSONObject(i);
                if (meta == null) continue;
                String id = meta.optString("envId", "");
                if (!id.isEmpty()) known.add(id);
            }
            return known;
        } catch (Exception e) {
            Log.w(TAG, "registry unreadable: " + e.getMessage());
            return null;
        }
    }

    /**
     * 清理已删除环境的遗留数据:以 registry.json 的 environments 为唯一真值,删除不再登记的
     * 严格 envId 对应的 AuroraProfiles 目录、AuroraEnvs 旧目录与 aurora/status 状态文件。
     *
     * 管理台删除环境时只改它认识的路径(registry / profiles/<id>.json / AuroraEnvs/<id> /
     * status);内核新增的 AuroraProfiles/<id> 由这里兜底清掉,保证删除后不残留 Profile 数据。
     * registry 不存在或不可解析时一律不动(宁可少删,不误删)。
     *
     * @return 删除的条目数(仅用于日志)
     */
    public static int sweepOrphans(File filesDir) {
        if (!registryFile(filesDir).isFile()) return 0;
        Set<String> known = readRegisteredEnvIds(filesDir);
        if (known == null) {
            Log.w(TAG, "sweep skipped, registry unreadable");
            return 0;
        }
        int removed = 0;
        removed += sweepDir(profilesRoot(filesDir), known, true);
        removed += sweepDir(new File(filesDir, LEGACY_ENVS_DIR), known, true);
        File[] statusFiles = statusDir(filesDir).listFiles();
        if (statusFiles != null) {
            for (File f : statusFiles) {
                String name = f.getName();
                if (!name.endsWith(".json") || !f.isFile()) continue;
                String id = name.substring(0, name.length() - ".json".length());
                if (!isStrictEnvId(id) || known.contains(id)) continue;
                if (f.delete()) {
                    removed++;
                    Log.i(TAG, "swept orphan status env=" + id);
                }
            }
        }
        return removed;
    }

    private static int sweepDir(File root, Set<String> known, boolean dirsOnly) {
        int removed = 0;
        File[] children = root.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            String name = child.getName();
            if (!isStrictEnvId(name) || known.contains(name)) continue;
            if (dirsOnly && !child.isDirectory()) continue;
            deleteRecursively(child);
            if (!child.exists()) {
                removed++;
                Log.i(TAG, "swept orphan env dir=" + child);
            }
        }
        return removed;
    }

    /**
     * 读取不超过 maxBytes 的 UTF-8 文本;不存在/超限/IO 失败返回 null。
     *
     * 依赖 {@link File#length()} 预判大小,只适用于普通文件;procfs 伪文件(例如
     * /proc/sys/kernel/random/boot_id)的 st_size 恒为 0,必须改用
     * {@link #readTextBounded(File, int)}。
     */
    public static String readText(File file, int maxBytes) {
        if (file == null || !file.isFile()) return null;
        long len = file.length();
        if (len <= 0 || len > maxBytes) return null;
        byte[] buf = new byte[(int) len];
        int off = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
        } catch (IOException e) {
            Log.w(TAG, "read failed: " + file);
            return null;
        }
        if (off <= 0) return null;
        return new String(buf, 0, off, StandardCharsets.UTF_8);
    }

    /**
     * Aurora(0069): 按上限读取 UTF-8 短文本,不依赖 {@link File#length()}。
     *
     * procfs 伪文件(如 /proc/sys/kernel/random/boot_id)的 st_size 恒为 0,旧 readText
     * 会把 len<=0 当空文件直接返回 null,导致 bootId 永远为空。这里改为流式读到 EOF:
     * 填满 maxBytes 时再探 1 字节判断是否超限(超限视为不可信返回 null),读到 0 字节
     * 同样返回 null。alloc 的缓冲即上限,不会读取超大文件占用内存。
     */
    public static String readTextBounded(File file, int maxBytes) {
        if (file == null || maxBytes <= 0 || !file.isFile()) return null;
        byte[] buf = new byte[maxBytes];
        int off = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off == buf.length && in.read() >= 0) return null;  // 超过上限
        } catch (IOException e) {
            Log.w(TAG, "read failed: " + file);
            return null;
        }
        if (off <= 0) return null;
        return new String(buf, 0, off, StandardCharsets.UTF_8);
    }

    /** 原子写文本(同目录 .tmp + fsync + rename),目录不存在时创建。 */
    public static boolean atomicWrite(File target, String content) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            makeOwnerOnlyDir(parent);
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            Log.e(TAG, "write failed: " + tmp, e);
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(target)) {
            target.delete();
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return false;
            }
        }
        return true;
    }

    /** 创建仅属主可读写的目录(与 0060 管理台落盘权限一致)。 */
    public static boolean makeOwnerOnlyDir(File dir) {
        if (dir.isDirectory()) return true;
        if (!dir.mkdirs()) return false;
        dir.setReadable(false, false);
        dir.setWritable(false, false);
        dir.setExecutable(false, false);
        dir.setReadable(true, true);
        dir.setWritable(true, true);
        dir.setExecutable(true, true);
        return true;
    }

    /**
     * Aurora(0075): 把旧 0062 共享 user-data-dir 布局迁移到 per-env user-data-dir 布局。
     *
     * 旧布局:--user-data-dir=<filesDir>/AuroraProfiles + --profile-directory=<envId>,Profile
     * 文件直接落在 AuroraProfiles/<envId>/{Preferences,Cookies,...},标签会话落在
     * AuroraProfiles/app_tabs/<envId>。新布局:--user-data-dir=AuroraProfiles/<envId>,Chrome
     * 使用其中的 Default Profile,标签会话在 <envId>/app_tabs/Default。
     *
     * 迁移规则(幂等):把 <envId>/ 根下除 aurora-env.switches / app_tabs / Default 外的条目
     * rename 进 <envId>/Default/(目标已存在则跳过,不覆盖);再把 AuroraProfiles/app_tabs/<envId>
     * rename 到 <envId>/app_tabs/Default。任何失败只记日志、保留源文件不阻断启动。
     */
    public static void migrateLegacyProfileLayout(File filesDir, String envId) {
        if (!isStrictEnvId(envId)) return;
        File envDir = profileDir(filesDir, envId);
        if (!envDir.isDirectory()) return;
        File defaultDir = new File(envDir, "Default");
        File[] children = envDir.listFiles();
        if (children != null) {
            int moved = 0;
            for (File child : children) {
                String name = child.getName();
                if (SWITCHES_FILE.equals(name) || "app_tabs".equals(name) || "Default".equals(name)) {
                    continue;
                }
                File target = new File(defaultDir, name);
                if (target.exists()) continue;
                if (!defaultDir.isDirectory() && !defaultDir.mkdirs()) {
                    Log.w(TAG, "legacy profile migrate mkdir failed env=" + envId);
                    break;
                }
                if (child.renameTo(target)) {
                    moved++;
                } else {
                    Log.w(TAG, "legacy profile migrate failed env=" + envId + " entry=" + name);
                }
            }
            if (moved > 0) {
                Log.i(TAG, "migrated legacy profile layout env=" + envId + " entries=" + moved);
            }
        }
        File oldTabs = new File(new File(profilesRoot(filesDir), "app_tabs"), envId);
        if (oldTabs.isDirectory()) {
            File tabsParent = new File(envDir, "app_tabs");
            File newTabs = new File(tabsParent, "Default");
            if (newTabs.exists()) {
                deleteRecursively(oldTabs);
            } else if ((tabsParent.isDirectory() || tabsParent.mkdirs())
                    && oldTabs.renameTo(newTabs)) {
                Log.i(TAG, "migrated legacy tab state env=" + envId);
            } else {
                Log.w(TAG, "legacy tab state migrate failed env=" + envId);
            }
        }
    }

    public static void deleteRecursively(File file) {
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }
}

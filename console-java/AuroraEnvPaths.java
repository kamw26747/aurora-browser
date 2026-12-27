// Copyright 2026 Aurora Browser Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package org.chromium.chrome.browser.aurora;

import java.io.File;
import java.util.regex.Pattern;

/**
 * Aurora 自研内嵌管理台(路线 A)的磁盘路径约定。
 *
 * 管理台自有磁盘布局(单 APK 内嵌管理台,位于应用私有目录):
 *   <filesDir>/AuroraProfiles/<envId>/aurora-env.switches (管理台写,内核运行期唯一读取的环境开关清单)
 *   <filesDir>/AuroraEnvs/registry.json                   (环境元数据注册表,唯一真值)
 *   <filesDir>/profiles/<envId>.json                      (完整 Profile JSON)
 *   <filesDir>/AuroraEnvs/<envId>/snapshot.json           (内核写: 上次标签页快照,管理台只读)
 *
 * M2 单 APK 内核布局 / 控制面:
 *   <filesDir>/AuroraEnvs/<envId>/aurora-env.switches     (迁移前旧路径,只读兜底;新路径不存在时由内核一次性迁移)
 *   <filesDir>/aurora/pending_env_<slot>.json             (管理台→槽进程 的一次性环境请求: open/focus/close,读后即删;0076 双槽)
 *   <filesDir>/aurora/pending_env.json                    (旧全局请求文件,仅兼容旧版本内核/旧请求残留)
 *   <filesDir>/aurora/status/<envId>.json                 (内核写,管理台只读: 运行状态/pid/bootId/slot/自检)
 */
final class AuroraEnvPaths {
    static final String ENVS_DIR = "AuroraEnvs";
    static final String AURORA_PROFILES_DIR = "AuroraProfiles";
    static final String SWITCHES_FILE = "aurora-env.switches";
    static final String REGISTRY_FILE = "registry.json";
    static final String PROFILES_DIR = "profiles";
    static final String AURORA_DIR = "aurora";
    static final String PENDING_ENV_FILE = "pending_env.json";
    static final int SLOT_COUNT = 2;
    static final int SLOT_NONE = -1;
    static final String STATUS_DIR = "status";
    static final String SNAPSHOT_FILE = "snapshot.json";

    static final String ENV_ID_RULE =
            "env_ + 26 位 Crockford Base32(0-9 与 A-HJKMNP-TV-Z,不含 I/L/O/U)";

    private static final Pattern ENV_ID_RE =
            Pattern.compile("\\Aenv_[0-9A-HJKMNP-TV-Z]{26}\\z");

    private AuroraEnvPaths() {}

    static boolean isValidEnvId(String envId) {
        return envId != null && ENV_ID_RE.matcher(envId).matches();
    }

    static String envIdError(String envId) {
        if (isValidEnvId(envId)) return null;
        return "非法 envId(需为 " + ENV_ID_RULE + ");收到:" + sanitizeForMessage(envId);
    }

    static String sanitizeForMessage(String raw) {
        if (raw == null) return "<空>";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 40; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c <= 0x7e) sb.append(c);
        }
        if (sb.length() == 0) return "<空或不可打印>";
        return "\"" + sb + "\"" + (sb.length() < raw.length() ? "…(共 " + raw.length() + " 字符)" : "");
    }

    static File envsDir(File filesDir) {
        return new File(filesDir, ENVS_DIR);
    }

    static File registryFile(File filesDir) {
        return new File(envsDir(filesDir), REGISTRY_FILE);
    }

    static File envDir(File filesDir, String envId) {
        if (!isValidEnvId(envId)) {
            throw new IllegalArgumentException(envIdError(envId));
        }
        return new File(envsDir(filesDir), envId);
    }

    /** 内核运行期读取的环境清单(唯一真值):<filesDir>/AuroraProfiles/<envId>/aurora-env.switches。 */
    static File switchesFile(File filesDir, String envId) {
        return new File(auroraProfileDir(filesDir, envId), SWITCHES_FILE);
    }

    /** 迁移前旧清单路径:<filesDir>/AuroraEnvs/<envId>/aurora-env.switches(仅只读兜底)。 */
    static File legacySwitchesFile(File filesDir, String envId) {
        return new File(envDir(filesDir, envId), SWITCHES_FILE);
    }

    static File auroraDir(File filesDir) {
        return new File(filesDir, AURORA_DIR);
    }

    static File pendingEnvFile(File filesDir) {
        return new File(auroraDir(filesDir), PENDING_ENV_FILE);
    }

    /** M2b(0076): 槽请求文件 <filesDir>/aurora/pending_env_<slot>.json;非法 slot 按 0。 */
    static File pendingEnvFile(File filesDir, int slot) {
        return new File(auroraDir(filesDir), slotPendingFileName(slot));
    }

    static String slotPendingFileName(int slot) {
        return "pending_env_" + (slot == 1 ? 1 : 0) + ".json";
    }

    /** 槽位归一化:只接受 0/1,其余一律当 0。 */
    static int normalizeSlot(int slot) {
        return slot == 1 ? 1 : 0;
    }

    static File statusDir(File filesDir) {
        return new File(auroraDir(filesDir), STATUS_DIR);
    }

    static File statusFile(File filesDir, String envId) {
        if (!isValidEnvId(envId)) {
            throw new IllegalArgumentException(envIdError(envId));
        }
        return new File(statusDir(filesDir), envId + ".json");
    }

    static File snapshotFile(File filesDir, String envId) {
        return new File(envDir(filesDir, envId), SNAPSHOT_FILE);
    }

    static File profilesDir(File filesDir) {
        return new File(filesDir, PROFILES_DIR);
    }

    /** 内核运行 Profile 根目录 <filesDir>/AuroraProfiles(共享 --user-data-dir)。 */
    static File auroraProfilesDir(File filesDir) {
        return new File(filesDir, AURORA_PROFILES_DIR);
    }

    /** 单环境内核 Profile 目录 <filesDir>/AuroraProfiles/<envId>。 */
    static File auroraProfileDir(File filesDir, String envId) {
        if (!isValidEnvId(envId)) {
            throw new IllegalArgumentException(envIdError(envId));
        }
        return new File(auroraProfilesDir(filesDir), envId);
    }

    static File profileFile(File filesDir, String envId) {
        if (!isValidEnvId(envId)) {
            throw new IllegalArgumentException(envIdError(envId));
        }
        return new File(profilesDir(filesDir), envId + ".json");
    }
}

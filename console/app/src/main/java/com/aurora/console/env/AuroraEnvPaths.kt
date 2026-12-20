package com.aurora.console.env

import java.io.File

/**
 * 环境在磁盘上的目录约定(docs/02 §4.2,内核 0003/0004b 按此向上查找清单):
 *
 * ```
 * <filesDir>/AuroraEnvs/<envId>/aurora-env.switches
 * ```
 *
 * 该目录同时是内核的 Profile 目录 —— 0003 从 renderer 所属 StoragePartition 路径
 * 向上最多 5 层找 `aurora-env.switches`,0004b 从 `BrowserContext::GetPath()` 读同一份。
 * 所以这里只允许合法 ULID 形式的 envId,避免 `..`、`/` 之类的路径穿越。
 */
object AuroraEnvPaths {

    const val ENVS_DIR = "AuroraEnvs"
    const val SWITCHES_FILE = "aurora-env.switches"

    // 与 schema/fingerprint_profile.schema.json 的 env_id pattern 一致:env_ + 26 位 Crockford Base32。
    private val ENV_ID_RE = Regex("^env_[0-9A-HJKMNP-TV-Z]{26}$")

    fun isValidEnvId(envId: String): Boolean = ENV_ID_RE.matches(envId)

    fun envDir(filesDir: File, envId: String): File {
        require(isValidEnvId(envId)) { "非法 envId: $envId" }
        return File(File(filesDir, ENVS_DIR), envId)
    }

    fun switchesFile(filesDir: File, envId: String): File =
        File(envDir(filesDir, envId), SWITCHES_FILE)
}

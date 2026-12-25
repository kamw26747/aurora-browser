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

    /** 规则说明(错误信息/Toast 共用,便于用户看懂哪里不合法)。 */
    const val ENV_ID_RULE = "env_ + 26 位 Crockford Base32(0-9 与 A-HJKMNP-TV-Z,不含 I/L/O/U)"

    // 与 schema/fingerprint_profile.schema.json 的 env_id pattern 一致:env_ + 26 位 Crockford Base32。
    // 用 \A...\z 而非 ^...$:Java 正则里 `$` 允许末尾多出一个换行符(带尾随 \n 的
    // envId 能混过 `^...$`),`\A`/`\z` 只认整个字符串的首尾。
    private val ENV_ID_RE = Regex("\\Aenv_[0-9A-HJKMNP-TV-Z]{26}\\z")

    fun isValidEnvId(envId: String): Boolean = ENV_ID_RE.matches(envId)

    /**
     * 校验 envId:合法返回 null,非法返回可直接展示/落诊断的可读错误信息。
     *
     * 错误信息里回显的入参先经 [sanitizeForMessage] 净化(限长、只留可见 ASCII),
     * 避免把换行、控制字符或超长路径原样带进 Toast / 日志。
     */
    fun envIdError(envId: String): String? {
        if (isValidEnvId(envId)) return null
        return "非法 envId(需为 $ENV_ID_RULE);收到:${sanitizeForMessage(envId)}"
    }

    /** 把任意入参净化成适合放进错误信息的一小段文本。 */
    fun sanitizeForMessage(raw: String): String {
        val cleaned = raw.filter { it.code in 0x20..0x7e }.take(40)
        if (cleaned.isEmpty()) return "<空或不可打印>"
        val suffix = if (cleaned.length < raw.length) "…(共 ${raw.length} 字符)" else ""
        return "\"$cleaned\"$suffix"
    }

    fun envDir(filesDir: File, envId: String): File {
        if (!isValidEnvId(envId)) {
            throw IllegalArgumentException(envIdError(envId) ?: "非法 envId")
        }
        return File(File(filesDir, ENVS_DIR), envId)
    }

    fun switchesFile(filesDir: File, envId: String): File =
        File(envDir(filesDir, envId), SWITCHES_FILE)
}

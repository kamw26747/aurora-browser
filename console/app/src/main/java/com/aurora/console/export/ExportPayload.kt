package com.aurora.console.export

import com.aurora.console.env.AuroraEnvPaths
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.validate.ConsistencyValidator
import java.time.Instant
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 导入/导出失败的统一异常;message 可直接展示给用户,不含口令/明文负载。 */
class ExportException(message: String) : Exception(message)

/** 导出负载里的代理凭据条目(只存在于加密包密文内,明文永不下发/不落日志)。 */
data class ExportProxyCredential(
    val envId: String,
    val username: String,
    val password: String,
)

/**
 * 导出加密包 v1 的明文负载(加密前是 JSON,解密后用本类校验):
 * ```
 * {
 *   "config_version": 1,
 *   "exported_at": "2026-12-25T11:00:00Z",
 *   "profiles": [ <FingerprintProfile.toJson()> ... ],
 *   "master_seed": "<Base64 32 字节>",
 *   "proxy_creds": [ {"env_id","username","password"} ... ]
 * }
 * ```
 * 环境种子不单独列出(由 master_seed + envId 派生,见 EnvSeed)。
 * 未知的 config_version 一律拒绝;v1 只接受 config_version=1。
 */
data class ExportPayload(
    val configVersion: Int = CONFIG_VERSION,
    val exportedAt: String,
    val profiles: List<FingerprintProfile>,
    val masterSeed: ByteArray,
    val proxyCreds: List<ExportProxyCredential> = emptyList(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExportPayload) return false
        return configVersion == other.configVersion &&
            exportedAt == other.exportedAt &&
            profiles == other.profiles &&
            masterSeed.contentEquals(other.masterSeed) &&
            proxyCreds == other.proxyCreds
    }

    override fun hashCode(): Int {
        var result = configVersion
        result = 31 * result + exportedAt.hashCode()
        result = 31 * result + profiles.hashCode()
        result = 31 * result + masterSeed.contentHashCode()
        result = 31 * result + proxyCreds.hashCode()
        return result
    }

    fun toJson(): JSONObject {
        validate(this)
        val root = JSONObject()
        root.put("config_version", configVersion)
        root.put("exported_at", exportedAt)
        root.put("profiles", JSONArray().apply { profiles.forEach { put(it.toJson()) } })
        root.put("master_seed", Base64.getEncoder().encodeToString(masterSeed))
        root.put(
            "proxy_creds",
            JSONArray().apply {
                proxyCreds.forEach { c ->
                    put(JSONObject().apply {
                        put("env_id", c.envId)
                        put("username", c.username)
                        put("password", c.password)
                    })
                }
            },
        )
        return root
    }

    fun toJsonText(): String = toJson().toString()

    companion object {
        const val CONFIG_VERSION: Int = 1
        const val MAX_PROFILES: Int = 500
        const val MAX_PROXY_CREDS: Int = 500
        const val MASTER_SEED_BYTES: Int = 32
        const val MAX_CRED_FIELD_CHARS: Int = 4096

        /** 解析并校验 JSON 负载;任何格式/版本/一致性错误都抛 [ExportException]。 */
        fun fromJson(root: JSONObject): ExportPayload = validate(
            ExportPayload(
                configVersion = parseConfigVersion(root),
                exportedAt = parseExportedAt(root),
                profiles = parseProfiles(root),
                masterSeed = parseMasterSeed(root),
                proxyCreds = parseProxyCreds(root),
            )
        )

        fun fromJsonText(text: String): ExportPayload {
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw ExportException("加密包负载不是合法 JSON")
            }
            return fromJson(root)
        }

        /** 校验负载不变量,返回同一对象;不修改内容。 */
        fun validate(payload: ExportPayload): ExportPayload {
            if (payload.configVersion != CONFIG_VERSION) {
                throw ExportException("不支持的 config_version=${payload.configVersion}(本机仅支持 $CONFIG_VERSION)")
            }
            parseExportedAt(payload.exportedAt)
            if (payload.profiles.isEmpty()) throw ExportException("导出包不包含任何环境")
            if (payload.profiles.size > MAX_PROFILES) {
                throw ExportException("导出包含环境过多(${payload.profiles.size}，上限 $MAX_PROFILES)")
            }
            val seenEnvIds = HashSet<String>()
            payload.profiles.forEachIndexed { index, profile ->
                val label = "profiles[$index]"
                if (profile.schemaVersion != 1) {
                    throw ExportException("$label 的 schema_version=${profile.schemaVersion} 不受支持(本机仅支持 1)")
                }
                AuroraEnvPaths.envIdError(profile.envId)?.let { throw ExportException("$label 的 $it") }
                if (!seenEnvIds.add(profile.envId)) {
                    throw ExportException("$label 的 envId 重复: ${profile.envId}")
                }
                val errors = ConsistencyValidator.validate(profile)
                    .filter { it.severity == ConsistencyValidator.Severity.ERROR }
                if (errors.isNotEmpty()) {
                    throw ExportException(
                        "$label(${profile.envId}) 一致性校验失败: " +
                            errors.joinToString("; ") { "[${it.rule}] ${it.message}" },
                    )
                }
            }
            if (payload.masterSeed.size != MASTER_SEED_BYTES) {
                throw ExportException("master_seed 长度必须为 $MASTER_SEED_BYTES 字节")
            }
            if (payload.proxyCreds.size > MAX_PROXY_CREDS) {
                throw ExportException("proxy_creds 条目过多(${payload.proxyCreds.size}，上限 $MAX_PROXY_CREDS)")
            }
            val seenCredEnvIds = HashSet<String>()
            payload.proxyCreds.forEachIndexed { index, cred ->
                val label = "proxy_creds[$index]"
                AuroraEnvPaths.envIdError(cred.envId)?.let { throw ExportException("$label 的 $it") }
                if (cred.envId !in seenEnvIds) {
                    throw ExportException("$label 指向导出包内不存在的环境: ${cred.envId}")
                }
                if (!seenCredEnvIds.add(cred.envId)) {
                    throw ExportException("$label 的 env_id 重复: ${cred.envId}")
                }
                if (cred.username.isEmpty()) throw ExportException("$label 的用户名为空")
                if (cred.username.length > MAX_CRED_FIELD_CHARS || cred.password.length > MAX_CRED_FIELD_CHARS) {
                    throw ExportException("$label 的凭据字段过长")
                }
            }
            return payload
        }

        private fun parseConfigVersion(root: JSONObject): Int {
            if (!root.has("config_version")) throw ExportException("缺少 config_version")
            val raw = root.opt("config_version")
            val number = raw as? Number
                ?: throw ExportException("config_version 不是整数")
            val asLong = number.toLong()
            if (number.toDouble() != asLong.toDouble()) throw ExportException("config_version 不是整数")
            if (asLong != CONFIG_VERSION.toLong()) {
                throw ExportException("不支持的 config_version=$asLong(本机仅支持 $CONFIG_VERSION)")
            }
            return CONFIG_VERSION
        }

        private fun parseExportedAt(root: JSONObject): String {
            val raw = root.opt("exported_at") as? String
                ?: throw ExportException("缺少 exported_at 或类型不是字符串")
            return parseExportedAt(raw)
        }

        private fun parseExportedAt(value: String): String {
            if (value.isEmpty() || value.length > 64) throw ExportException("exported_at 格式非法")
            try {
                Instant.parse(value)
            } catch (e: Exception) {
                throw ExportException("exported_at 不是合法的 UTC ISO-8601 时间")
            }
            return value
        }

        private fun parseProfiles(root: JSONObject): List<FingerprintProfile> {
            val array = root.opt("profiles") as? JSONArray
                ?: throw ExportException("缺少 profiles 数组")
            if (array.length() > MAX_PROFILES) {
                throw ExportException("profiles 条目过多(${array.length()}，上限 $MAX_PROFILES)")
            }
            val out = ArrayList<FingerprintProfile>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.opt(i) as? JSONObject
                    ?: throw ExportException("profiles[$i] 不是对象")
                val profile = try {
                    FingerprintProfile.fromJson(obj)
                } catch (e: Exception) {
                    throw ExportException("profiles[$i] 不是合法的环境配置")
                }
                out += profile
            }
            return out
        }

        private fun parseMasterSeed(root: JSONObject): ByteArray {
            val encoded = root.opt("master_seed") as? String
                ?: throw ExportException("缺少 master_seed")
            val bytes = try {
                Base64.getDecoder().decode(encoded)
            } catch (e: Exception) {
                throw ExportException("master_seed 不是合法 Base64")
            }
            if (bytes.size != MASTER_SEED_BYTES) {
                throw ExportException("master_seed 长度必须为 $MASTER_SEED_BYTES 字节")
            }
            return bytes
        }

        private fun parseProxyCreds(root: JSONObject): List<ExportProxyCredential> {
            if (!root.has("proxy_creds") || root.isNull("proxy_creds")) return emptyList()
            val array = root.opt("proxy_creds") as? JSONArray
                ?: throw ExportException("proxy_creds 不是数组")
            if (array.length() > MAX_PROXY_CREDS) {
                throw ExportException("proxy_creds 条目过多(${array.length()}，上限 $MAX_PROXY_CREDS)")
            }
            val out = ArrayList<ExportProxyCredential>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.opt(i) as? JSONObject
                    ?: throw ExportException("proxy_creds[$i] 不是对象")
                val envId = obj.opt("env_id") as? String
                    ?: throw ExportException("proxy_creds[$i] 缺少 env_id")
                val username = obj.opt("username") as? String
                    ?: throw ExportException("proxy_creds[$i] 缺少 username")
                val password = obj.opt("password") as? String ?: ""
                out += ExportProxyCredential(envId, username, password)
            }
            return out
        }
    }
}

package com.aurora.console.seed

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Console 侧种子派生(纯函数,不依赖 Android,可 JVM 单测)。
 *
 * 分两级:
 *  - masterSeed:32 字节随机主种子,只保存在 Keystore 包裹的 Vault 里(见 vault/MasterSeedVault.kt),永不落明文;
 *  - envSeed = HMAC-SHA256(key = masterSeed, msg = "aurora:v1:env|" + envId)。
 *
 * 写进 `aurora-env.switches` 的 `--fingerprint=<envSeed hex>` 是**环境级**派生值,
 * 不是主种子:单个环境的命令行/`ps` 泄露不会暴露主种子,也不会暴露其他环境。
 * 内核把它当不透明种子用(池选择用 FNV-1a,0025 桥接用 SHA-256+HMAC 派生面子密钥),
 * 所以规则只需 Console 与 kernel/aurora/fingerprint 两边一致:HMAC-SHA256 + 小写 hex。
 */
object EnvSeed {

    const val HEX_LENGTH = 64
    private const val ENV_PREFIX = "aurora:v1:env|"
    private const val HEX = "0123456789abcdef"

    /** envId → 64 位小写 hex 环境种子。 */
    fun envSeedHex(masterSeed: ByteArray, envId: String): String {
        require(masterSeed.isNotEmpty()) { "masterSeed 不能为空" }
        require(envId.isNotEmpty()) { "envId 不能为空" }
        return hmacSha256Hex(masterSeed, (ENV_PREFIX + envId).toByteArray(Charsets.UTF_8))
    }

    /** HMAC-SHA256 → 64 位小写 hex(RFC 4231 向量可测)。 */
    fun hmacSha256Hex(key: ByteArray, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val out = mac.doFinal(message)
        val sb = StringBuilder(out.size * 2)
        for (b in out) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0f])
        }
        return sb.toString()
    }
}

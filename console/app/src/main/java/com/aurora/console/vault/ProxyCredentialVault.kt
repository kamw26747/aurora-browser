package com.aurora.console.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 一个环境的代理用户名/密码(仅当代理需要账密时存在)。 */
data class ProxyCredentials(val username: String, val password: String)

/**
 * 代理凭据 Vault:按 envId 保存代理用户名/密码,加密后落盘
 * `<filesDir>/vault/proxy_creds.bin`(目录 0700、文件 0600)。
 *
 * 与 [MasterSeedVault] 同样的 Keystore AES-256-GCM 包裹(独立别名/独立文件,
 * 不与主种子混用);明文只出现在内存与最终下发给内核的 `aurora-env.switches`
 * (该清单本身也在应用私有目录 0600,且已带环境种子,同属敏感文件)。
 *
 * 密文格式 `[version=1][12B IV][ciphertext+tag]`,解密后是 JSON:
 * `{ "<envId>": {"u": "...", "p": "..."} }`。Keystore 密钥丢失/换机导致解不开时
 * 当作空表处理(下次保存重建),与主种子"不导出、不备份"的取舍一致。
 */
class ProxyCredentialVault(context: Context) {

    private val dir: File = File(context.filesDir, "vault").apply {
        if (!exists()) mkdirs()
        setReadable(false, false)
        setWritable(false, false)
        setExecutable(false, false)
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }

    private val file = File(dir, "proxy_creds.bin")

    /** 读某个环境的代理凭据;没有则 null。 */
    @Synchronized
    fun get(envId: String): ProxyCredentials? = load()[envId]

    /** 写入/覆盖某个环境的代理凭据(空用户名视为清除)。 */
    @Synchronized
    fun put(envId: String, credentials: ProxyCredentials?) {
        val map = load().toMutableMap()
        if (credentials == null || credentials.username.isEmpty()) {
            map.remove(envId)
        } else {
            map[envId] = credentials
        }
        save(map)
    }

    @Synchronized
    fun remove(envId: String) = put(envId, null)

    /** 环境删除时一并清掉凭据。 */
    @Synchronized
    fun delete(envId: String) = remove(envId)

    private fun load(): Map<String, ProxyCredentials> {
        if (!file.isFile) return emptyMap()
        return runCatching { decode(decrypt(file.readBytes())) }.getOrDefault(emptyMap())
    }

    private fun save(map: Map<String, ProxyCredentials>) {
        val tmp = File(dir, "proxy_creds.bin.tmp")
        tmp.writeBytes(encrypt(encode(map)))
        restrictToOwner(tmp)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IllegalStateException("无法写入 Vault: ${file.absolutePath}")
        }
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return byteArrayOf(FORMAT_VERSION) + iv + body
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > 1 + IV_BYTES) { "Vault 密文过短" }
        require(blob[0] == FORMAT_VERSION) { "未知的 Vault 格式版本" }
        val iv = blob.copyOfRange(1, 1 + IV_BYTES)
        val body = blob.copyOfRange(1 + IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun restrictToOwner(f: File) {
        f.setReadable(false, false)
        f.setWritable(false, false)
        f.setExecutable(false, false)
        f.setReadable(true, true)
        f.setWritable(true, true)
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "aurora_proxy_creds_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1

        /** 纯 JSON 编码(可 JVM 单测)。 */
        internal fun encode(map: Map<String, ProxyCredentials>): ByteArray {
            val root = JSONObject()
            for ((envId, creds) in map) {
                root.put(envId, JSONObject().apply {
                    put("u", creds.username)
                    put("p", creds.password)
                })
            }
            return root.toString().toByteArray(Charsets.UTF_8)
        }

        /** 纯 JSON 解码(可 JVM 单测;损坏/非对象返回空表)。 */
        internal fun decode(plain: ByteArray): Map<String, ProxyCredentials> {
            val text = String(plain, Charsets.UTF_8)
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyMap()
            val out = LinkedHashMap<String, ProxyCredentials>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val envId = keys.next()
                val obj = root.optJSONObject(envId) ?: continue
                val user = obj.optString("u", "")
                if (user.isEmpty()) continue
                out[envId] = ProxyCredentials(user, obj.optString("p", ""))
            }
            return out
        }
    }
}

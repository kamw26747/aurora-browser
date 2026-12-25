package com.aurora.console.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 主种子 Vault:32 字节主种子由 SecureRandom 生成一次,加密后落盘。
 *
 * 加密用 Android Keystore 里不可导出的 AES-256-GCM 密钥(别名 [ALIAS]):
 * 密文格式 `[version=1][12B IV][ciphertext+tag]`,文件 `<filesDir>/vault/master_seed.bin`,
 * 目录 0700、文件 0600。密钥不要求用户认证(否则后台派生环境种子会弹锁屏);
 * 换机/恢复备份后 Keystore 密钥不存在或不同 → 解密失败 → 重新生成主种子
 * (所有环境种子随之改变,这与"种子不落明文、不导出"的取舍一致)。
 *
 * 主种子只用于派生环境种子(见 seed/EnvSeed.kt)与后续的面子密钥,永不下发 renderer。
 */
class MasterSeedVault(context: Context) {

    private val dir: File = File(context.filesDir, "vault").apply {
        if (!exists()) mkdirs()
        setReadable(false, false)
        setWritable(false, false)
        setExecutable(false, false)
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }

    private val file = File(dir, "master_seed.bin")

    /** 取主种子;首次调用生成并落盘,历史密文解不开时重新生成。 */
    @Synchronized
    fun getOrCreateMasterSeed(): ByteArray {
        getMasterSeedOrNull()?.let { return it }
        val seed = ByteArray(SEED_BYTES).also { SecureRandom().nextBytes(it) }
        writeSeed(seed)
        return seed
    }

    /**
     * 读主种子但**不**在缺失/解不开时生成;没有可用密文返回 null。
     * 供导出/导入区分"本机还没有主种子"与"已有主种子",避免读操作产生新种子。
     */
    @Synchronized
    fun getMasterSeedOrNull(): ByteArray? {
        if (!file.isFile) return null
        return runCatching { decrypt(file.readBytes()) }
            .getOrNull()
            ?.takeIf { it.size == SEED_BYTES }
    }

    /**
     * 用本机 Keystore 密钥重新包裹并落盘导入包带来的主种子(导入加密包专用)。
     * 只接受 32 字节;原子写(tmp + rename),并打印失败时不回显种子内容。
     */
    @Synchronized
    fun putMasterSeed(seed: ByteArray) {
        require(seed.size == SEED_BYTES) { "主种子必须为 $SEED_BYTES 字节" }
        writeSeed(seed)
    }

    private fun writeSeed(seed: ByteArray) {
        val tmp = File(dir, "master_seed.bin.tmp")
        tmp.writeBytes(encrypt(seed))
        restrictToOwner(tmp)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IllegalStateException("无法写入 Vault: ${file.absolutePath}")
        }
    }

    private fun encrypt(seed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val body = cipher.doFinal(seed)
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
        private const val ALIAS = "aurora_master_seed_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SEED_BYTES = 32
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
    }
}

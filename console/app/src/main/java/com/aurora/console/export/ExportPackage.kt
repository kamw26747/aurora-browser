package com.aurora.console.export

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 「导出/导入加密包 v1」的字节格式与口令加密(纯 JVM,可桌面 JUnit 直接跑)。
 *
 * 文件布局(所有整数大端):
 * ```
 * 偏移  长度  字段
 * 0     8     魔数 "AUREXPKG"(ASCII)
 * 8     1     格式版本 = 1
 * 9     1     KDF 编号 = 1(PBKDF2-HMAC-SHA256)
 * 10    2     保留 = 0
 * 12    4     KDF 迭代次数(uint32,允许 210000..2000000)
 * 16    16    salt(随机)
 * 32    12    nonce / GCM IV(随机)
 * 44    4     密文长度(uint32,= 明文长度 + 16)
 * 48    N     AES-256-GCM 密文 + 16B tag
 * ```
 * 头部 48 字节整体作为 GCM 的 AAD:版本/KDF/迭代次数/salt/nonce/长度任一被改,
 * 解密都会在认证标签校验时失败。密钥由用户口令经 PBKDF2-HMAC-SHA256 派生 256 bit,
 * 每次导出重新生成 salt 与 nonce。
 *
 * 安全边界:
 *  - 认证失败统一报"口令错误或加密包已被篡改",不区分原因;
 *  - 解析头部时先做长度/魔数/版本/迭代范围检查,拒绝超大文件与降级参数;
 *  - 口令与密钥不写日志、不拼接进异常消息。
 */
object ExportPackage {

    /** 格式 id(计划 N2:不随产品改名,改名只升 v2)。 */
    const val FORMAT_ID: String = "aurora-export.v1"
    const val MAGIC: String = "AUREXPKG"
    const val FORMAT_VERSION: Int = 1
    const val KDF_PBKDF2_HMAC_SHA256: Int = 1

    const val DEFAULT_ITERATIONS: Int = 210_000
    const val MIN_ITERATIONS: Int = 210_000
    const val MAX_ITERATIONS: Int = 2_000_000

    const val SALT_BYTES: Int = 16
    const val NONCE_BYTES: Int = 12
    const val KEY_BITS: Int = 256
    const val TAG_BITS: Int = 128
    const val TAG_BYTES: Int = TAG_BITS / 8

    const val HEADER_BYTES: Int = 48
    const val MIN_PACKAGE_BYTES: Int = HEADER_BYTES + TAG_BYTES
    /** 单个加密包文件上限(防止导入流程被超大文件拖垮内存)。 */
    const val MAX_PACKAGE_BYTES: Int = 8 * 1024 * 1024
    /** 明文 JSON 负载上限(加密包内 payload)。 */
    const val MAX_PLAINTEXT_BYTES: Int = 4 * 1024 * 1024

    private const val OFF_MAGIC = 0
    private const val OFF_VERSION = 8
    private const val OFF_KDF = 9
    private const val OFF_RESERVED = 10
    private const val OFF_ITERATIONS = 12
    private const val OFF_SALT = 16
    private const val OFF_NONCE = 16 + SALT_BYTES
    private const val OFF_LENGTH = 44
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val MAGIC_BYTES: ByteArray = MAGIC.toByteArray(Charsets.US_ASCII)

    /**
     * 用口令加密任意明文负载,返回完整的 v1 加密包字节。
     *
     * @param iterations 仅测试/高级用途可调,必须在 [MIN_ITERATIONS]..[MAX_ITERATIONS] 内。
     */
    fun seal(
        plaintext: ByteArray,
        password: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        if (password.isEmpty()) throw ExportException("口令不能为空")
        if (plaintext.size > MAX_PLAINTEXT_BYTES) {
            throw ExportException("导出负载过大(${plaintext.size} 字节，上限 $MAX_PLAINTEXT_BYTES)")
        }
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw ExportException("KDF 迭代次数超出允许范围($MIN_ITERATIONS..$MAX_ITERATIONS): $iterations")
        }
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = deriveKey(password, salt, iterations)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
            val header = buildHeader(iterations, salt, nonce, plaintext.size + TAG_BYTES)
            cipher.updateAAD(header)
            val body = cipher.doFinal(plaintext)
            if (body.size != plaintext.size + TAG_BYTES) {
                throw ExportException("加密输出长度异常")
            }
            return header + body
        } finally {
            // SecretKey 由 KeySpec 派生,JDK/Android 的 PBEKeySpec 已 clearPassword;这里只丢弃引用。
        }
    }

    /**
     * 校验 v1 头并用口令解密;任何版本不兼容/格式错误/口令错误/篡改都抛 [ExportException]。
     */
    fun open(packageBytes: ByteArray, password: CharArray): ByteArray {
        if (password.isEmpty()) throw ExportException("口令不能为空")
        if (packageBytes.size < MIN_PACKAGE_BYTES) {
            throw ExportException("加密包过短(${packageBytes.size} 字节)")
        }
        if (packageBytes.size > MAX_PACKAGE_BYTES) {
            throw ExportException("加密包过大(${packageBytes.size} 字节，上限 $MAX_PACKAGE_BYTES)")
        }
        val header = packageBytes.copyOfRange(0, HEADER_BYTES)
        for (i in MAGIC_BYTES.indices) {
            if (header[OFF_MAGIC + i] != MAGIC_BYTES[i]) {
                throw ExportException("不是 Aurora 导出加密包(魔数不匹配)")
            }
        }
        val version = header[OFF_VERSION].toInt() and 0xff
        if (version != FORMAT_VERSION) {
            throw ExportException("不支持的加密包版本 v$version(本机仅支持 v$FORMAT_VERSION)")
        }
        val kdf = header[OFF_KDF].toInt() and 0xff
        if (kdf != KDF_PBKDF2_HMAC_SHA256) {
            throw ExportException("不支持的 KDF 编号 $kdf(本机仅支持 PBKDF2-HMAC-SHA256)")
        }
        if (header[OFF_RESERVED].toInt() != 0 || header[OFF_RESERVED + 1].toInt() != 0) {
            throw ExportException("v1 加密包头保留字段非 0")
        }
        val iterations = readUInt32BE(header, OFF_ITERATIONS).toLong()
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw ExportException("KDF 迭代次数超出允许范围: $iterations")
        }
        val bodyLength = readUInt32BE(header, OFF_LENGTH).toLong()
        if (bodyLength < TAG_BYTES || bodyLength != (packageBytes.size - HEADER_BYTES).toLong()) {
            throw ExportException("密文长度字段与文件大小不一致(文件可能被截断或追加了数据)")
        }
        if (bodyLength > MAX_PLAINTEXT_BYTES + TAG_BYTES) {
            throw ExportException("加密包负载超出上限")
        }
        val salt = header.copyOfRange(OFF_SALT, OFF_SALT + SALT_BYTES)
        val nonce = header.copyOfRange(OFF_NONCE, OFF_NONCE + NONCE_BYTES)
        val body = packageBytes.copyOfRange(HEADER_BYTES, packageBytes.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = deriveKey(password, salt, iterations.toInt())
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(header)
        return try {
            cipher.doFinal(body)
        } catch (e: AEADBadTagException) {
            throw ExportException("口令错误或加密包已被篡改")
        } catch (e: Exception) {
            throw ExportException("解密失败(口令错误或加密包损坏)")
        }
    }

    /** 弱口令提示:不为 null 时 UI 应显著提示用户;空口令直接拒绝。 */
    fun passwordWarning(password: CharArray): String? {
        if (password.isEmpty()) return "口令不能为空"
        if (password.size < 8) {
            return "口令少于 8 个字符,容易被离线暴力猜解,建议使用 12 位以上的长口令"
        }
        if (password.all { it.isDigit() }) {
            return "口令只含数字,容易被猜解,建议混合字母与符号"
        }
        return null
    }

    private fun buildHeader(
        iterations: Int,
        salt: ByteArray,
        nonce: ByteArray,
        bodyLength: Int,
    ): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        MAGIC_BYTES.copyInto(header, OFF_MAGIC)
        header[OFF_VERSION] = FORMAT_VERSION.toByte()
        header[OFF_KDF] = KDF_PBKDF2_HMAC_SHA256.toByte()
        header[OFF_RESERVED] = 0
        header[OFF_RESERVED + 1] = 0
        writeUInt32BE(header, OFF_ITERATIONS, iterations)
        salt.copyInto(header, OFF_SALT)
        nonce.copyInto(header, OFF_NONCE)
        writeUInt32BE(header, OFF_LENGTH, bodyLength)
        return header
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKey {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            // OpenJDK 的 PBKDF2 SecretKey 算法名是 "PBKDF2WithHmacSHA256",直接喂给 AES Cipher 会被拒;
            // Android/JDK 通用做法是取出 32 字节密钥再包成 "AES" 的 SecretKeySpec(会拷贝,原数组立刻抹掉)。
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                return SecretKeySpec(raw, "AES")
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun writeUInt32BE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    private fun readUInt32BE(src: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(src, offset, 4).order(ByteOrder.BIG_ENDIAN).int
}

package com.aurora.console.export

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出加密包 v1 的纯 JVM 单测:格式头、往返加解密、错口令、篡改检测、版本/参数拒绝、
 * 随机 salt/nonce、弱口令提示、输入上限。
 */
class ExportPackageTest {

    private val password = "correct horse battery staple".toCharArray()

    private fun u32(blob: ByteArray, offset: Int): Long =
        ((blob[offset].toLong() and 0xff) shl 24) or
            ((blob[offset + 1].toLong() and 0xff) shl 16) or
            ((blob[offset + 2].toLong() and 0xff) shl 8) or
            (blob[offset + 3].toLong() and 0xff)

    private fun sealed(plaintext: String = "hello aurora export v1", pw: CharArray = password): ByteArray =
        ExportPackage.seal(plaintext.toByteArray(Charsets.UTF_8), pw)

    @Test
    fun headerMatchesV1Layout() {
        val plaintext = "payload".toByteArray()
        val sealed = ExportPackage.seal(plaintext, password)

        assertEquals("格式 id", "aurora-export.v1", ExportPackage.FORMAT_ID)
        assertEquals("文件总长 = 头 48 + 密文 + tag 16", ExportPackage.HEADER_BYTES + plaintext.size + 16, sealed.size)
        assertEquals("AUREXPKG", String(sealed.copyOfRange(0, 8), Charsets.US_ASCII))
        assertEquals("格式版本 v1", 1, sealed[8].toInt())
        assertEquals("KDF = PBKDF2-HMAC-SHA256", 1, sealed[9].toInt())
        assertEquals("保留字段为 0", 0, sealed[10].toInt())
        assertEquals("保留字段为 0", 0, sealed[11].toInt())
        assertEquals("默认迭代 210000", 210_000L, u32(sealed, 12))
        assertEquals("密文长度字段 = 明文 + tag", (plaintext.size + 16).toLong(), u32(sealed, 44))
        assertEquals("头部 48 字节", 48, ExportPackage.HEADER_BYTES)
    }

    @Test
    fun sealOpenRoundTripsUtf8AndEmptyPlaintext() {
        val text = "密文里的中文 / emoji 🔐 / json {\"a\":1}".toByteArray(Charsets.UTF_8)
        val sealed = ExportPackage.seal(text, password)
        assertArrayEquals(text, ExportPackage.open(sealed, password))

        val empty = ExportPackage.seal(ByteArray(0), password)
        assertEquals(ExportPackage.HEADER_BYTES + 16, empty.size)
        assertArrayEquals(ByteArray(0), ExportPackage.open(empty, password))
    }

    @Test
    fun freshSaltAndNonceEverySeal() {
        val plaintext = "same input".toByteArray()
        val a = ExportPackage.seal(plaintext, password)
        val b = ExportPackage.seal(plaintext, password)
        assertFalse("每次导出 salt 必须随机", a.copyOfRange(16, 32).contentEquals(b.copyOfRange(16, 32)))
        assertFalse("每次导出 nonce 必须随机", a.copyOfRange(32, 44).contentEquals(b.copyOfRange(32, 44)))
        assertFalse("同一明文两次密文应不同", a.contentEquals(b))
        assertArrayEquals(plaintext, ExportPackage.open(a, password))
        assertArrayEquals(plaintext, ExportPackage.open(b, password))
    }

    @Test
    fun sealedBytesDoNotContainPlaintext() {
        val secret = "proxy-password-9f3a-UNIQUE"
        val plaintext = "username=alice;$secret;name=SG-Shop-01".toByteArray()
        val sealed = ExportPackage.seal(plaintext, password)
        val packed = String(sealed, Charsets.ISO_8859_1)
        assertFalse("密文不得出现明文用户名", packed.contains("alice"))
        assertFalse("密文不得出现明文代理密码", packed.contains(secret))
        assertFalse("密文不得出现环境名", packed.contains("SG-Shop-01"))
    }

    @Test
    fun wrongPasswordIsRejected() {
        val sealed = sealed()
        val e = assertThrows(ExportException::class.java) {
            ExportPackage.open(sealed, "wrong horse battery staple".toCharArray())
        }
        assertTrue("错误口令提示应说明口令错误或篡改: ${e.message}", e.message!!.contains("口令错误"))
        // 只差一个字符也不行
        assertThrows(ExportException::class.java) {
            ExportPackage.open(sealed, "correct horse battery stapl".toCharArray())
        }
    }

    @Test
    fun emptyPasswordRejectedOnSealAndOpen() {
        assertThrows(ExportException::class.java) { ExportPackage.seal("x".toByteArray(), CharArray(0)) }
        val sealed = sealed()
        assertThrows(ExportException::class.java) { ExportPackage.open(sealed, CharArray(0)) }
    }

    @Test
    fun tamperingWithCiphertextTagIsDetected() {
        val sealed = sealed()
        for (index in intArrayOf(ExportPackage.HEADER_BYTES, sealed.size / 2, sealed.size - 1)) {
            val mutated = sealed.copyOf()
            mutated[index] = (mutated[index].toInt() xor 0x01).toByte()
            val e = assertThrows("翻转密文第 $index 字节必须被发现", ExportException::class.java) {
                ExportPackage.open(mutated, password)
            }
            assertTrue(e.message!!.contains("口令错误或加密包已被篡改"))
        }
    }

    @Test
    fun tamperingWithAuthenticatedHeaderIsDetected() {
        val sealed = sealed()
        // salt、nonce、迭代次数都在 GCM AAD/密钥派生里,修改后认证失败。
        for (index in intArrayOf(16, 20, 32, 43, 12, 15)) {
            val mutated = sealed.copyOf()
            mutated[index] = (mutated[index].toInt() xor 0x01).toByte()
            val e = assertThrows("修改头部第 $index 字节必须被发现", ExportException::class.java) {
                ExportPackage.open(mutated, password)
            }
            assertTrue(
                "第 $index 字节应触发认证失败: ${e.message}",
                e.message!!.contains("篡改") || e.message!!.contains("口令错误") || e.message!!.contains("迭代"),
            )
        }
    }

    @Test
    fun truncatedOrAppendedFileIsRejected() {
        val sealed = sealed()
        assertThrows(ExportException::class.java) {
            ExportPackage.open(sealed.copyOf(sealed.size - 1), password)
        }
        assertThrows(ExportException::class.java) {
            ExportPackage.open(sealed + 0x42.toByte(), password)
        }
        assertThrows(ExportException::class.java) {
            ExportPackage.open(sealed.copyOf(ExportPackage.HEADER_BYTES + 15), password)
        }
    }

    @Test
    fun unsupportedHeaderVersionKdfReservedAndMagicRejected() {
        val sealed = sealed()
        fun mutated(offset: Int, value: Int): ByteArray =
            sealed.copyOf().also { it[offset] = value.toByte() }

        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(mutated(8, 2), password)
            }.message!!.contains("不支持的加密包版本"),
        )
        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(mutated(8, 0), password)
            }.message!!.contains("版本"),
        )
        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(mutated(9, 2), password)
            }.message!!.contains("KDF"),
        )
        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(mutated(10, 1), password)
            }.message!!.contains("保留字段"),
        )
        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(mutated(0, 'X'.code), password)
            }.message!!.contains("魔数"),
        )
    }

    @Test
    fun iterationCountOutsideAllowedRangeRejected() {
        val sealed = sealed()
        fun withIterations(value: Long): ByteArray = sealed.copyOf().also {
            it[12] = (value ushr 24).toByte()
            it[13] = (value ushr 16).toByte()
            it[14] = (value ushr 8).toByte()
            it[15] = value.toByte()
        }
        // 低于 210000 一律拒绝(防降级),高于 2000000 拒绝(防拖死导入)。
        for (bad in longArrayOf(0, 1, 1_000, 209_999, 2_000_001, 0xffffffffL)) {
            val e = assertThrows("迭代 $bad 应被拒绝", ExportException::class.java) {
                ExportPackage.open(withIterations(bad), password)
            }
            assertTrue(e.message!!.contains("迭代"))
        }
        assertThrows(ExportException::class.java) {
            ExportPackage.seal("x".toByteArray(), password, iterations = 1_000)
        }
        assertThrows(ExportException::class.java) {
            ExportPackage.seal("x".toByteArray(), password, iterations = ExportPackage.MAX_ITERATIONS + 1)
        }
    }

    @Test
    fun tooShortOrTooLargePackageRejected() {
        assertThrows(ExportException::class.java) { ExportPackage.open(ByteArray(0), password) }
        assertThrows(ExportException::class.java) {
            ExportPackage.open(ByteArray(ExportPackage.MIN_PACKAGE_BYTES - 1), password)
        }
        val oversized = ByteArray(ExportPackage.MAX_PACKAGE_BYTES + 1)
        assertTrue(
            assertThrows(ExportException::class.java) {
                ExportPackage.open(oversized, password)
            }.message!!.contains("过大"),
        )
    }

    @Test
    fun passwordWarningGuidance() {
        assertNotNull("空口令提示", ExportPackage.passwordWarning(CharArray(0)))
        assertNotNull("短口令提示", ExportPackage.passwordWarning("short".toCharArray()))
        assertNotNull("纯数字口令提示", ExportPackage.passwordWarning("1234567890".toCharArray()))
        assertTrue(
            ExportPackage.passwordWarning("abc1234".toCharArray())!!.contains("少于 8"),
        )
        assertNull("8 位混合口令不告警", ExportPackage.passwordWarning("abc12345".toCharArray()))
        assertNull("足够长的混合口令不告警", ExportPackage.passwordWarning("correct horse battery".toCharArray()))
    }

    @Test
    fun packageIoReadCappedEnforcesLimit() {
        val data = ByteArray(32) { it.toByte() }
        assertArrayEquals(data, PackageIo.readCapped(data.inputStream(), maxBytes = 32))
        assertArrayEquals(ByteArray(0), PackageIo.readCapped(ByteArray(0).inputStream(), maxBytes = 0))
        val e = assertThrows(ExportException::class.java) {
            PackageIo.readCapped(data.inputStream(), maxBytes = 31)
        }
        assertTrue(e.message!!.contains("上限"))
    }
}

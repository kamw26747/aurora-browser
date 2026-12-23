package com.aurora.console.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0038 代理凭据 Vault 的纯 JSON 编码/解码单测(不打 Keystore,只测可 JVM 运行的部分)。
 * 加解密本身走 AndroidKeyStore,由真机/ReDroid 上的 Console 流程验证。
 */
class ProxyCredentialVaultTest {

    @Test
    fun encodeDecodeRoundTrips() {
        val src = mapOf(
            "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W" to ProxyCredentials("user", "p@ss:w/rd"),
            "env_01JQ8Z9K3M4N5P6Q7R8S9T0V2X" to ProxyCredentials("中文用户", "密码 "),
        )
        val encoded = ProxyCredentialVault.encode(src)
        val decoded = ProxyCredentialVault.decode(encoded)
        assertEquals(src, decoded)
    }

    @Test
    fun emptyUsernameEntriesAreDropped() {
        val decoded = ProxyCredentialVault.decode(
            """{"env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W":{"u":"","p":"x"},"env_01JQ8Z9K3M4N5P6Q7R8S9T0V2X":{"u":"u","p":""}}"""
                .toByteArray(),
        )
        assertEquals(1, decoded.size)
        assertFalse(decoded.containsKey("env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"))
        assertEquals(ProxyCredentials("u", ""), decoded["env_01JQ8Z9K3M4N5P6Q7R8S9T0V2X"])
    }

    @Test
    fun corruptedOrEmptyInputDecodesToEmptyMap() {
        assertTrue(ProxyCredentialVault.decode(ByteArray(0)).isEmpty())
        assertTrue(ProxyCredentialVault.decode("not json".toByteArray()).isEmpty())
        assertTrue(ProxyCredentialVault.decode("[1,2,3]".toByteArray()).isEmpty())
        // 值不是对象或缺少字段的条目跳过,不影响其他条目
        val mixed = ProxyCredentialVault.decode(
            """{"bad":123,"env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W":{"u":"ok"}}""".toByteArray(),
        )
        assertEquals(mapOf("env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W" to ProxyCredentials("ok", "")), mixed)
    }
}

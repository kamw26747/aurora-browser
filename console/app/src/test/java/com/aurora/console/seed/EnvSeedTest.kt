package com.aurora.console.seed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvSeedTest {

    @Test
    fun hmacMatchesRfc4231TestCase1() {
        // RFC 4231 Test Case 1: key = 20 bytes of 0x0b, data = "Hi There"
        val key = ByteArray(20) { 0x0b }
        val msg = "Hi There".toByteArray(Charsets.UTF_8)
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            EnvSeed.hmacSha256Hex(key, msg),
        )
    }

    @Test
    fun envSeedIsDeterministicLowercaseHex() {
        val master = ByteArray(32) { (it * 7 + 1).toByte() }
        val envId = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
        val seed = EnvSeed.envSeedHex(master, envId)
        assertEquals(EnvSeed.HEX_LENGTH, seed.length)
        assertTrue("必须是小写 hex", seed.matches(Regex("^[0-9a-f]{64}$")))
        // 纯函数:重复调用一致
        assertEquals(seed, EnvSeed.envSeedHex(master, envId))
    }

    @Test
    fun envSeedsDifferAcrossEnvsAndMasters() {
        val master = ByteArray(32) { it.toByte() }
        val a = EnvSeed.envSeedHex(master, "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W")
        val b = EnvSeed.envSeedHex(master, "env_01JQ8ZB4X5Y6Z7A8B9C0D1E2F3")
        assertNotEquals("不同 envId 必须得到不同种子", a, b)

        val otherMaster = ByteArray(32) { (it + 1).toByte() }
        assertNotEquals("不同主种子必须得到不同种子", a, EnvSeed.envSeedHex(otherMaster, "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"))
    }

    @Test
    fun envSeedUsesDomainSeparatedMessage() {
        val master = ByteArray(32) { 0x42 }
        val envId = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
        // 直接对裸 envId 做 HMAC 会与带域前缀的结果不同(域分隔生效)
        val raw = EnvSeed.hmacSha256Hex(master, envId.toByteArray(Charsets.UTF_8))
        assertNotEquals(raw, EnvSeed.envSeedHex(master, envId))
    }

    @Test
    fun rejectsEmptyInputs() {
        assertThrows(IllegalArgumentException::class.java) { EnvSeed.envSeedHex(ByteArray(0), "env_x") }
        assertThrows(IllegalArgumentException::class.java) { EnvSeed.envSeedHex(ByteArray(32), "") }
    }
}

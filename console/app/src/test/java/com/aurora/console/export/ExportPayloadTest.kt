package com.aurora.console.export

import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.TemplateKind
import com.aurora.console.ui.templateProfile
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出负载 JSON 的校验单测:配置版本、schema 版本、一致性、envId 规则、重复项、
 * 主种子/代理凭据校验、空环境拒绝、多环境往返与密文不含敏感明文。
 */
class ExportPayloadTest {

    private val envA = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
    private val envB = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V2X"
    private val envC = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V3Y"
    private val seed = ByteArray(32) { (it + 1).toByte() }

    private fun phone(envId: String = envA, name: String = "SG-Shop-01"): FingerprintProfile =
        templateProfile(TemplateKind.PHONE, envId, name)

    private fun tablet(envId: String = envB, name: String = "JP-Tablet-01"): FingerprintProfile =
        templateProfile(TemplateKind.TABLET, envId, name)

    private fun payload(
        profiles: List<FingerprintProfile> = listOf(phone(), tablet()),
        masterSeed: ByteArray = seed,
        proxyCreds: List<ExportProxyCredential> = listOf(
            ExportProxyCredential(envA, "proxy-user", "p@ss:w/rd 中文"),
        ),
    ): ExportPayload = ExportPayload(
        exportedAt = "2026-12-25T11:00:00Z",
        profiles = profiles,
        masterSeed = masterSeed,
        proxyCreds = proxyCreds,
    )

    @Test
    fun multiEnvRoundTripsWithProxyCredentials() {
        val original = payload()
        val text = original.toJsonText()
        val parsed = ExportPayload.fromJsonText(text)
        assertEquals(1, parsed.configVersion)
        assertEquals(original, parsed)
        assertArrayEquals(seed, parsed.masterSeed)
        assertEquals(2, parsed.profiles.size)
        assertEquals(envA, parsed.profiles[0].envId)
        assertEquals("SG-Shop-01", parsed.profiles[0].name)
        assertEquals(envB, parsed.profiles[1].envId)
        assertEquals("JP-Tablet-01", parsed.profiles[1].name)
        assertEquals(listOf(ExportProxyCredential(envA, "proxy-user", "p@ss:w/rd 中文")), parsed.proxyCreds)

        // JSON 字段名与 Base64 主种子符合 v1 约定。
        val root = JSONObject(text)
        assertEquals(1, root.getInt("config_version"))
        assertEquals("2026-12-25T11:00:00Z", root.getString("exported_at"))
        assertEquals(Base64.getEncoder().encodeToString(seed), root.getString("master_seed"))
        assertEquals(2, root.getJSONArray("profiles").length())
        assertEquals(1, root.getJSONArray("proxy_creds").length())
    }

    @Test
    fun singleEnvAndEmptyProxyCredsRoundTrip() {
        val original = payload(profiles = listOf(phone()), proxyCreds = emptyList())
        assertEquals(original, ExportPayload.fromJsonText(original.toJsonText()))
    }

    @Test
    fun missingOrNullProxyCredsMeansEmptyList() {
        val root = JSONObject(payload(proxyCreds = emptyList()).toJsonText())
        root.remove("proxy_creds")
        assertEquals(emptyList<ExportProxyCredential>(), ExportPayload.fromJson(root).proxyCreds)
        root.put("proxy_creds", JSONObject.NULL)
        assertEquals(emptyList<ExportProxyCredential>(), ExportPayload.fromJson(root).proxyCreds)
    }

    @Test
    fun emptyProfileListIsRejected() {
        val e = assertThrows(ExportException::class.java) { payload(profiles = emptyList(), proxyCreds = emptyList()).toJson() }
        assertTrue(e.message!!.contains("不包含任何环境"))

        val root = JSONObject(payload().toJsonText())
        root.put("profiles", JSONArray())
        root.put("proxy_creds", JSONArray())
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
    }

    @Test
    fun payloadJsonMustBeObject() {
        assertThrows(ExportException::class.java) { ExportPayload.fromJsonText("not json") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJsonText("[1,2,3]") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJsonText("") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJsonText("null") }
    }

    @Test
    fun unknownOrMalformedConfigVersionRejected() {
        for (bad in listOf(0, 2, 99, -1)) {
            val root = JSONObject(payload().toJsonText()).put("config_version", bad)
            val e = assertThrows("config_version=$bad 应被拒绝", ExportException::class.java) {
                ExportPayload.fromJson(root)
            }
            assertTrue(e.message!!.contains("config_version"))
        }
        // 类型不对/缺失/非整数也拒绝
        for (bad in listOf<Any?>("1", 1.5, true, JSONObject.NULL)) {
            val root = JSONObject(payload().toJsonText()).put("config_version", bad)
            assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
        }
        val missing = JSONObject(payload().toJsonText()).apply { remove("config_version") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(missing) }
        // 直接构造负载对象时 toJson/validate 同样拒绝
        assertThrows(ExportException::class.java) { payload().copy(configVersion = 2).toJson() }
    }

    @Test
    fun unknownProfileSchemaVersionRejected() {
        val root = JSONObject(payload().toJsonText())
        root.getJSONArray("profiles").getJSONObject(0).put("schema_version", 2)
        val e = assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
        assertTrue(e.message!!.contains("schema_version"))
        assertThrows(ExportException::class.java) { payload(profiles = listOf(phone().copy(schemaVersion = 2))).toJson() }
    }

    @Test
    fun invalidExportedAtRejected() {
        for (bad in listOf("", "yesterday", "2026-12-25 11:00:00", "2026-13-40T00:00:00Z")) {
            val root = JSONObject(payload().toJsonText()).put("exported_at", bad)
            assertThrows("exported_at=$bad 应被拒绝", ExportException::class.java) { ExportPayload.fromJson(root) }
        }
        val missing = JSONObject(payload().toJsonText()).apply { remove("exported_at") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(missing) }
    }

    @Test
    fun duplicateEnvIdsInProfilesRejected() {
        val e = assertThrows(ExportException::class.java) {
            payload(profiles = listOf(phone(), tablet(envId = envA)), proxyCreds = emptyList()).toJson()
        }
        assertTrue(e.message!!.contains("重复"))
    }

    @Test
    fun invalidOrTraversalEnvIdRejected() {
        for (badId in listOf("../escape", "env_short", envA.dropLast(1), envA + "\n", "env_01jq8z9k3m4n5p6q7r8s9t0v1w0")) {
            val e = assertThrows("非法 envId=$badId 应被拒绝", ExportException::class.java) {
                payload(profiles = listOf(phone().copy(envId = badId)), proxyCreds = emptyList()).toJson()
            }
            assertTrue(e.message!!.contains("envId"))
        }
    }

    @Test
    fun inconsistentProfileRejected() {
        // R2:浏览器大版本不在内核支持矩阵内(162)→ ERROR。
        val bad = phone().copy(
            persona = phone().persona.copy(browserMajor = 1, browserFullVersion = "1.0.0.0"),
        )
        val e = assertThrows(ExportException::class.java) {
            payload(profiles = listOf(bad), proxyCreds = emptyList()).toJson()
        }
        assertTrue(e.message!!.contains("一致性校验失败"))
        val root = JSONObject(payload().toJsonText())
        root.getJSONArray("profiles").getJSONObject(0).getJSONObject("persona")
            .getJSONObject("browser").put("major", 1)
        root.getJSONArray("profiles").getJSONObject(0).getJSONObject("persona")
            .getJSONObject("browser").put("full_version", "1.0.0.0")
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
    }

    @Test
    fun malformedProfileEntryRejected() {
        val root = JSONObject(payload().toJsonText())
        root.getJSONArray("profiles").put(0, "not-an-object")
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }

        val root2 = JSONObject(payload().toJsonText())
        root2.getJSONArray("profiles").getJSONObject(0).remove("env_id")
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root2) }

        val root3 = JSONObject(payload().toJsonText()).put("profiles", "nope")
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root3) }
    }

    @Test
    fun masterSeedMustBe32BytesBase64() {
        assertThrows(ExportException::class.java) {
            payload(masterSeed = ByteArray(31), proxyCreds = emptyList()).toJson()
        }
        assertThrows(ExportException::class.java) {
            payload(masterSeed = ByteArray(33), proxyCreds = emptyList()).toJson()
        }
        for (bad in listOf("not-base64!!", "", Base64.getEncoder().encodeToString(ByteArray(16)))) {
            val root = JSONObject(payload().toJsonText()).put("master_seed", bad)
            assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
        }
        val missing = JSONObject(payload().toJsonText()).apply { remove("master_seed") }
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(missing) }
    }

    @Test
    fun proxyCredentialsValidated() {
        // 指向包内不存在的环境
        val orphan = payload(proxyCreds = listOf(ExportProxyCredential(envC, "u", "p")))
        assertThrows(ExportException::class.java) { orphan.toJson() }
        // 重复凭据条目
        val dup = payload(
            proxyCreds = listOf(
                ExportProxyCredential(envA, "u1", "p1"),
                ExportProxyCredential(envA, "u2", "p2"),
            ),
        )
        assertThrows(ExportException::class.java) { dup.toJson() }
        // 空用户名(会被 Vault 丢弃,导入源里不允许)
        assertThrows(ExportException::class.java) {
            payload(proxyCreds = listOf(ExportProxyCredential(envA, "", "p"))).toJson()
        }
        // 超长字段
        assertThrows(ExportException::class.java) {
            payload(proxyCreds = listOf(ExportProxyCredential(envA, "u", "p".repeat(4097)))).toJson()
        }
        // 缺少 password 字段按空密码处理;但类型不对拒绝。
        val root = JSONObject(payload().toJsonText())
        val cred = root.getJSONArray("proxy_creds").getJSONObject(0)
        cred.remove("password")
        assertEquals("", ExportPayload.fromJson(root).proxyCreds.single().password)
        cred.put("username", 123)
        assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
    }

    @Test
    fun tooManyProfilesOrCredentialsRejected() {
        val one = phone().toJson()
        val profiles = JSONArray().also { arr -> repeat(ExportPayload.MAX_PROFILES + 1) { arr.put(JSONObject(one.toString())) } }
        val root = JSONObject(payload().toJsonText()).put("profiles", profiles)
        val e = assertThrows(ExportException::class.java) { ExportPayload.fromJson(root) }
        assertTrue(e.message!!.contains("profiles 条目过多"))

        val creds = JSONArray().also { arr ->
            repeat(ExportPayload.MAX_PROXY_CREDS + 1) {
                arr.put(JSONObject().put("env_id", envA).put("username", "u").put("password", "p"))
            }
        }
        val root2 = JSONObject(payload().toJsonText()).put("proxy_creds", creds)
        assertTrue(
            assertThrows(ExportException::class.java) { ExportPayload.fromJson(root2) }
                .message!!.contains("proxy_creds 条目过多"),
        )
    }

    @Test
    fun sealedPackageHidesPayloadSecrets() {
        val original = payload(
            proxyCreds = listOf(ExportProxyCredential(envA, "UNIQUE-USER-7f2c", "UNIQUE-PASS-9a1b")),
        )
        val password = "a-long-test-passphrase".toCharArray()
        val sealed = ExportPackage.seal(original.toJsonText().toByteArray(Charsets.UTF_8), password)
        val raw = String(sealed, Charsets.ISO_8859_1)

        // 加密包裸字节里不应出现环境名、代理账号密码、主种子 Base64、口令。
        assertFalse(raw.contains("SG-Shop-01"))
        assertFalse(raw.contains("JP-Tablet-01"))
        assertFalse(raw.contains("UNIQUE-USER-7f2c"))
        assertFalse(raw.contains("UNIQUE-PASS-9a1b"))
        assertFalse(raw.contains(Base64.getEncoder().encodeToString(seed)))
        assertFalse(raw.contains("a-long-test-passphrase"))
        assertFalse(raw.contains("config_version"))

        val opened = ExportPayload.fromJsonText(String(ExportPackage.open(sealed, password), Charsets.UTF_8))
        assertEquals(original, opened)
    }
}

package com.aurora.console.validate

import com.aurora.console.model.FingerprintProfile
import com.aurora.console.model.NetworkSettings
import com.aurora.console.model.NoiseSettings
import com.aurora.console.model.MediaSettings
import com.aurora.console.model.Persona
import com.aurora.console.ui.TemplateKind
import com.aurora.console.ui.templateProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 保存时一致性校验器(docs/02 §4.5 R1~R6)的 JVM 单测。
 * 模板基线(PHONE)本身就是自洽的 —— 每条规则用一个字段故意打破它。
 */
class ConsistencyValidatorTest {

    private val envId = "env_01ABCDEFGHJKMNPQRSTVWXYZAB"

    private fun phone(): FingerprintProfile = templateProfile(TemplateKind.PHONE, envId, "SG-Shop-01")

    private fun rules(p: FingerprintProfile): Set<String> =
        ConsistencyValidator.validate(p).map { it.rule }.toSet()

    private fun errorRules(p: FingerprintProfile): Set<String> =
        ConsistencyValidator.validate(p)
            .filter { it.severity == ConsistencyValidator.Severity.ERROR }
            .map { it.rule }.toSet()

    @Test
    fun templateProfilesAreFullyConsistent() {
        // PHONE/TABLET 模板必须零违例(这正是把模板 158→162 修掉的回归保障)
        listOf(TemplateKind.PHONE, TemplateKind.TABLET).forEach { kind ->
            val p = templateProfile(kind, envId, "t")
            assertEquals("模板 $kind 应自洽", emptySet<String>(), rules(p))
        }
    }

    @Test
    fun r1AndroidClassRequiresAndroidOs() {
        val p = phone().copy(persona = phone().persona.copy(osName = "Windows"))
        assertTrue("R1" in errorRules(p))
        assertTrue(
            ConsistencyValidator.validate(p)
                .single { it.rule == "R1" }.message.contains("Windows"),
        )
    }

    @Test
    fun r2MajorMustMatchFullVersion() {
        val p = phone().copy(persona = phone().persona.copy(browserMajor = 163))
        assertTrue("R2" in errorRules(p))
    }

    @Test
    fun r2RejectsCrossMajorVersionSpoofing() {
        // 跨大版本伪装(声称 158)会让 TLS/JA3 与 UA 不一致(docs/06 §1.7)—— 拒绝
        val p = phone().copy(
            persona = phone().persona.copy(browserMajor = 158, browserFullVersion = "158.0.7000.0"),
        )
        val r2 = ConsistencyValidator.validate(p).single { it.rule == "R2" }
        assertEquals(ConsistencyValidator.Severity.ERROR, r2.severity)
        assertTrue(r2.message.contains("内核支持矩阵"))
    }

    @Test
    fun r3ClampsToleranceViolationsAndKeepsSaneOnes() {
        val fixed = ConsistencyValidator.sanitize(
            phone().copy(persona = phone().persona.copy(cpuCores = 1, memoryGb = 48.0)),
        )
        assertEquals(2, fixed.first.persona.cpuCores)
        assertEquals(24.0, fixed.first.persona.memoryGb, 0.0)
        assertTrue(fixed.second.isNotEmpty())
        // 夹取后应无 ERROR
        assertTrue(errorRules(fixed.first).none { it == "R3" })

        // 完全不可信的值(0 核 / 0 内存)由 ERROR 拦截,sanitize 不吞
        val insane = phone().copy(persona = phone().persona.copy(cpuCores = 0, memoryGb = 0.0))
        assertTrue("R3" in errorRules(insane))
    }

    @Test
    fun r4RequiresOfficialDprAndOrientationConsistency() {
        val badDpr = phone().copy(persona = phone().persona.copy(dpr = 1.3))
        assertTrue("R4" in errorRules(badDpr))

        // 横屏分辨率 + portrait 标记 → 拒绝
        val flipped = phone().copy(
            persona = phone().persona.copy(screenWidth = 2992, screenHeight = 1344),
        )
        assertTrue("R4" in errorRules(flipped))
        assertTrue(
            ConsistencyValidator.validate(flipped)
                .single { it.rule == "R4" }.message.contains("横向"),
        )
    }

    @Test
    fun r5AutoAlignsLanguageWhenGeoAlignOn() {
        val mismatched = phone().copy(
            persona = phone().persona.copy(languages = listOf("de-DE"), acceptLanguage = "de-DE", localeDefault = "de-DE"),
        )
        // geo_align=true(默认)→ 不拒绝,由 sanitize 对齐
        assertTrue(errorRules(mismatched).none { it == "R5" })
        val (fixed, notes) = ConsistencyValidator.sanitize(mismatched)
        assertTrue(notes.any { it.startsWith("R5") })
        assertEquals("en-SG", fixed.persona.languages.first())
        assertEquals("en-SG", fixed.persona.localeDefault)
        // revision 应 +1(检测配置漂移)
        assertEquals(mismatched.revision + 1, fixed.revision)
    }

    @Test
    fun r5RejectsWhenGeoAlignDisabled() {
        val mismatched = phone().copy(
            persona = phone().persona.copy(languages = listOf("de-DE")),
            network = phone().network.copy(geoAlign = false),
        )
        val r5 = ConsistencyValidator.validate(mismatched).single { it.rule == "R5" }
        assertEquals(ConsistencyValidator.Severity.ERROR, r5.severity)
    }

    @Test
    fun r5UnknownTimezonesAreNotJudged() {
        // 映射表外的时区不做地理判定(等 M2 出口 IP 检测接入)
        val p = phone().copy(persona = phone().persona.copy(timezone = "Africa/Nairobi"))
        assertTrue(errorRules(p).none { it == "R5" })
    }

    @Test
    fun r6DesktopEmulationConstraints() {
        val desktop = templateProfile(TemplateKind.DESKTOP, envId, "d")
        assertEquals(emptySet<String>(), rules(desktop))

        // 桌面仿真配 Android OS → 拒绝
        val badOs = desktop.copy(persona = desktop.persona.copy(osName = "Android"))
        assertTrue("R6" in errorRules(badOs))
    }

    @Test
    fun requireConsistentPassesTemplatesAndThrowsOnErrors() {
        // 模板直接通过(requireConsistent 内部含 sanitize,不应改写自洽模板)
        val ok = ConsistencyValidator.requireConsistent(phone())
        assertEquals(1, ok.revision) // 无修正则 revision 不动
        try {
            ConsistencyValidator.requireConsistent(
                phone().copy(persona = phone().persona.copy(browserMajor = 130)),
            )
            throw AssertionError("应当抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("[R2]"))
        }
    }

    @Test
    fun sanitizeDoesNotTouchConsistentProfiles() {
        val (fixed, notes) = ConsistencyValidator.sanitize(phone())
        assertEquals(phone(), fixed)
        assertTrue(notes.isEmpty())
    }
}

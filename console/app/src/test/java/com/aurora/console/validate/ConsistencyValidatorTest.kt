package com.aurora.console.validate

import com.aurora.console.env.EnvSwitches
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
 * 保存时一致性校验器(docs/02 §4.5 R1~R7)的 JVM 单测。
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
        // 跨大版本伪装(声称 158)会让 TLS/JA3 与 UA 不一致(docs/archive/06-待办清单.md §1.7)—— 拒绝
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
            phone().copy(persona = phone().persona.copy(cpuCores = 1, memoryGb = 32.0)),
        )
        assertEquals(2, fixed.first.persona.cpuCores)
        // 0058 R7:memory_gb 32 超过最大合法档 8 → 夹到 8(不再走旧 R3 2..24)
        assertEquals(8.0, fixed.first.persona.memoryGb, 0.0)
        assertTrue(fixed.second.any { it.startsWith("R3") })
        assertTrue(fixed.second.any { it.startsWith("R7 WARNING") })
        // 夹取后应无 ERROR/WARNING
        assertTrue(ConsistencyValidator.validate(fixed.first).isEmpty())

        // cpu_cores=0 仍由 R3 ERROR 拦截;memory_gb=0 不再 ERROR,由 R7 夹到 0.25
        val insane = phone().copy(persona = phone().persona.copy(cpuCores = 0, memoryGb = 0.0))
        assertTrue("R3" in errorRules(insane))
        assertTrue(errorRules(insane).none { it == "R7" })
        assertTrue(ConsistencyValidator.validate(insane).single { it.rule == "R7" }.severity == ConsistencyValidator.Severity.WARNING)
        val (fixedInsane, notesInsane) = ConsistencyValidator.sanitize(insane)
        assertEquals(0.25, fixedInsane.persona.memoryGb, 0.0)
        assertTrue(notesInsane.any { it.startsWith("R7 WARNING") })
    }

    @Test
    fun r7LegalMemoryTiersAreLeftUntouched() {
        val legal = listOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0)
        for (tier in legal) {
            val p = phone().copy(persona = phone().persona.copy(memoryGb = tier))
            assertTrue("合法档 $tier 不应产生违例", ConsistencyValidator.validate(p).isEmpty())
            val (fixed, notes) = ConsistencyValidator.sanitize(p)
            assertEquals(p, fixed)
            assertTrue("合法档 $tier 不应有修正提示", notes.isEmpty())
            assertEquals(tier, EnvSwitches.deviceMemoryTierOf(tier), 0.0)
        }
    }

    @Test
    fun r7ClampsDownToLargestLegalTierAtOrBelowMemory() {
        // 夹取规则:取不超过 memoryGb 的最大合法档;0/缺失→0.25,>8→8
        val cases = listOf(
            6.0 to 4.0,
            3.0 to 2.0,
            1.5 to 1.0,
            0.75 to 0.5,
            0.3 to 0.25,
            0.1 to 0.25,
            0.0 to 0.25,
            9.0 to 8.0,
            32.0 to 8.0,
            64.0 to 8.0,
        )
        for ((raw, expected) in cases) {
            val p = phone().copy(persona = phone().persona.copy(memoryGb = raw))
            val warning = ConsistencyValidator.validate(p).single { it.rule == "R7" }
            assertEquals(ConsistencyValidator.Severity.WARNING, warning.severity)
            val (fixed, notes) = ConsistencyValidator.sanitize(p)
            assertEquals("memory_gb=$raw 应夹到 $expected", expected, fixed.persona.memoryGb, 0.0)
            assertEquals("修正后不应残留 R7 违例", null, ConsistencyValidator.validate(fixed).firstOrNull { it.rule == "R7" })
            assertEquals(1, notes.count { it.startsWith("R7 WARNING") })
        }
    }

    @Test
    fun r7MissingMemoryGbDefaultsToZeroAndClampsToQuarter() {
        val json = phone().persona.toJson()
        json.getJSONObject("device").remove("memory_gb")
        val parsed = Persona.fromJson(json)
        assertEquals("缺失 memory_gb 应按 0 读取", 0.0, parsed.memoryGb, 0.0)

        val p = phone().copy(persona = parsed)
        assertEquals(ConsistencyValidator.Severity.WARNING, ConsistencyValidator.validate(p).single { it.rule == "R7" }.severity)
        val (fixed, notes) = ConsistencyValidator.sanitize(p)
        assertEquals(0.25, fixed.persona.memoryGb, 0.0)
        assertTrue(notes.any { it.startsWith("R7 WARNING") && it.contains("0.25") })
        // 回写后 serialize → parse 仍是合法档 0.25
        val reparsed = FingerprintProfile.fromJson(fixed.toJson())
        assertEquals(0.25, reparsed.persona.memoryGb, 0.0)
        assertTrue(ConsistencyValidator.validate(reparsed).isEmpty())
    }

    @Test
    fun r7WritesBackTierAndRevisionWithWarning() {
        val raw = phone().copy(persona = phone().persona.copy(memoryGb = 6.0))
        val (fixed, notes) = ConsistencyValidator.sanitize(raw)
        // 回写配置:内存改为 4、revision +1(原 1 → 2),其余字段不变
        assertEquals(4.0, fixed.persona.memoryGb, 0.0)
        assertEquals(raw.revision + 1, fixed.revision)
        assertEquals(raw.copy(persona = raw.persona.copy(memoryGb = 4.0), revision = raw.revision + 1), fixed)
        val warning = notes.single()
        assertTrue(warning, warning.startsWith("R7 WARNING"))
        assertTrue("WARNING 应写明旧值 6", warning.contains("6"))
        assertTrue("WARNING 应写明新档 4", warning.contains("4"))
        assertTrue("WARNING 应说明回写配置", warning.contains("回写配置"))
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

        // 反向:纵向分辨率(宽<高) + landscape 标记 → 同样拒绝
        val wrongLandscape = phone().copy(
            persona = phone().persona.copy(
                screenWidth = 1200,
                screenHeight = 1920,
                orientation = "landscape-primary",
            ),
        )
        assertTrue("R4" in errorRules(wrongLandscape))
        assertTrue(
            ConsistencyValidator.validate(wrongLandscape)
                .single { it.rule == "R4" }.message.contains("纵向"),
        )
        // 纵向分辨率 + portrait 是自洽的
        val portraitOk = phone().copy(
            persona = phone().persona.copy(
                screenWidth = 1200,
                screenHeight = 1920,
                orientation = "portrait-primary",
            ),
        )
        assertTrue(errorRules(portraitOk).none { it == "R4" })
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

        // 桌面仿真只允许横屏:landscape-secondary 可以,portrait-* 拒绝
        val landscapeSecondary = desktop.copy(
            persona = desktop.persona.copy(orientation = "landscape-secondary"),
        )
        assertEquals(emptySet<String>(), rules(landscapeSecondary))
        for (o in listOf("portrait-primary", "portrait-secondary")) {
            val badOrientation = desktop.copy(
                persona = desktop.persona.copy(
                    screenWidth = 1080,
                    screenHeight = 1920,
                    orientation = o,
                ),
            )
            val r6 = ConsistencyValidator.validate(badOrientation).single { it.rule == "R6" }
            assertEquals(ConsistencyValidator.Severity.ERROR, r6.severity)
            assertTrue(r6.message.contains("横屏"))
        }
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

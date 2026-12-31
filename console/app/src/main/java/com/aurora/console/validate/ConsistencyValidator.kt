package com.aurora.console.validate

import com.aurora.console.env.EnvSwitches
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.model.Persona
import java.util.Locale

/**
 * 保存时一致性校验器(docs/02 §4.5 的 R1~R6 在 Console 侧的实现)。
 *
 * 职责:在 ProfileStore.save 之前把"自相矛盾或与内核不一致"的人格拦下来,
 * 能自动修正的(WARNING 级)在 sanitize() 里改写为自洽值,不能修正的(ERROR 级)
 * 由调用方拒绝保存。
 *
 * 能从 profile 单独判定/修正的子集才在这里做:
 *  - 需要"代理出口国家"(R5 的地理半边)与"机型表"(R3 的品牌/年份表)的数据
 *    在 M2 随出口 IP 检测一起接入;时区↔语言的常用映射先内置。
 *  - `maxTouchPoints`/UA-CH `mobile` 等字段由内核侧从 platform/class 推导,
 *    Console 侧无需重复校验(R1/R6 只查 Console 持有的对应字段)。
 *
 * 内核支持矩阵:persona 声称的浏览器大版本必须与内核同期(见
 * kernel/patches/0001 里 fingerprint_data.h 的版本池刷新规则与 docs/archive/06-待办清单.md §1.7
 * 的 0024 评估:跨大版本伪装会让 TLS ClientHello/JA3 与 UA 不一致)。
 */
object ConsistencyValidator {

    enum class Severity { ERROR, WARNING }

    /** 内核支持的浏览器大版本(fingerprint_data.h 版本池锁定的同期版本)。 */
    const val KERNEL_SUPPORTED_MAJOR: Int = 162

    data class Violation(
        val rule: String,
        val severity: Severity,
        val message: String,
    )

    private val OFFICIAL_DPR = setOf(1.0, 1.25, 1.5, 1.75, 2.0, 2.25, 2.5, 2.75, 3.0, 3.5)

    /** 常用时区 → (语言, locale 区域) 映射(R5 自动对齐用,覆盖常见人格地区)。 */
    private val TIMEZONE_LANG = mapOf(
        "Asia/Shanghai" to ("zh-CN" to "CN"),
        "Asia/Hong_Kong" to ("zh-HK" to "HK"),
        "Asia/Taipei" to ("zh-TW" to "TW"),
        "Asia/Tokyo" to ("ja-JP" to "JP"),
        "Asia/Seoul" to ("ko-KR" to "KR"),
        "Asia/Singapore" to ("en-SG" to "SG"),
        "Asia/Bangkok" to ("th-TH" to "TH"),
        "Asia/Jakarta" to ("id-ID" to "ID"),
        "Asia/Kolkata" to ("en-IN" to "IN"),
        "Asia/Dubai" to ("en-AE" to "AE"),
        "Europe/London" to ("en-GB" to "GB"),
        "Europe/Berlin" to ("de-DE" to "DE"),
        "Europe/Paris" to ("fr-FR" to "FR"),
        "Europe/Madrid" to ("es-ES" to "ES"),
        "Europe/Moscow" to ("ru-RU" to "RU"),
        "America/New_York" to ("en-US" to "US"),
        "America/Chicago" to ("en-US" to "US"),
        "America/Denver" to ("en-US" to "US"),
        "America/Los_Angeles" to ("en-US" to "US"),
        "America/Sao_Paulo" to ("pt-BR" to "BR"),
        "America/Toronto" to ("en-CA" to "CA"),
        "Australia/Sydney" to ("en-AU" to "AU"),
    )

    /** 校验全部规则,返回违例列表(ERROR = 拒绝保存,WARNING = 建议修正)。 */
    fun validate(p: FingerprintProfile): List<Violation> {
        val v = mutableListOf<Violation>()
        v += platformConsistency(p.persona)          // R1 平台自洽
        v += versionConsistency(p.persona)           // R2 版本自洽
        v += deviceConsistency(p.persona)            // R3 设备自洽(仅拒绝级)
        v += displayConsistency(p.persona)           // R4 显示自洽
        v += geographyConsistency(p)                 // R5 地理自洽(仅拒绝级)
        v += desktopEmulationConsistency(p.persona)  // R6 桌面仿真
        v += deviceMemoryConsistency(p.persona)       // R7 deviceMemory 档位(WARNING)
        return v
    }

    /**
     * 自动修正 WARNING 级违例(R3 机型容差 + R5 geo_align=true 时的时区↔语言对齐 +
     * R7 deviceMemory 合法档位夹取),返回修正后的 profile;修正不改变 envId/种子。
     * 调用方仍需对返回值跑 [validate] 并拒绝残留 ERROR。
     *
     * R7(0058):`memory_gb` 被夹取时在修正列表里保留 `R7 WARNING` 文本(调用方用于
     * Toast 提示)并回写为合法档位;保存链路会把修正后的 profile 落盘([AuroraApp.save])。
     */
    fun sanitize(p: FingerprintProfile): Pair<FingerprintProfile, List<String>> {
        val fixes = mutableListOf<String>()
        var persona = p.persona
        var network = p.network

        // R3:机型容差自动修正
        val cores = persona.cpuCores
        if (cores < 2 || cores > 16) {
            persona = persona.copy(cpuCores = cores.coerceIn(2, 16))
            fixes += "R3: cpu_cores ${cores} 超出机型容差 2..16,已夹取"
        }
        // R7(0058):memory_gb → navigator.deviceMemory 合法档位 {0.25,0.5,1,2,4,8}。
        // 取代旧的 R3 2..24 夹取:0/缺失夹 0.25、6→4、3→2、1.5→1、>8→8;命中夹取时
        // 明确打 WARNING 并回写 memoryGb(由保存链路落盘),而非只影响下发的开关。
        val memTier = EnvSwitches.deviceMemoryTierOf(persona.memoryGb)
        if (memTier != persona.memoryGb) {
            val rawMem = persona.memoryGb
            persona = persona.copy(memoryGb = memTier)
            fixes += "R7 WARNING: memory_gb ${EnvSwitches.formatDecimal(rawMem)} " +
                "不在合法档位 {${EnvSwitches.DEVICE_MEMORY_TIER_TEXT}},已向下夹取为 " +
                "${EnvSwitches.formatDecimal(memTier)} 并回写配置"
        }

        // R5:geo_align=true 且时区在映射表内时,语言/区域自动对齐时区
        if (network.geoAlign) {
            TIMEZONE_LANG[persona.timezone]?.let { (lang, region) ->
                val expectedLocale = Locale.forLanguageTag(lang)
                val regionLang = "${expectedLocale.language}-${region}"
                if (persona.languages.firstOrNull()?.startsWith(expectedLocale.language) != true) {
                    persona = persona.copy(
                        languages = listOf(lang) + persona.languages.drop(1),
                        acceptLanguage = lang,
                        localeDefault = regionLang,
                    )
                    fixes += "R5: 时区 ${persona.timezone} 与语言不一致,已对齐为 $lang/$regionLang(geo_align=true)"
                }
            }
        }

        if (fixes.isEmpty()) return p to emptyList()
        return p.copy(persona = persona, network = network, revision = p.revision + 1) to fixes
    }

    /** 便捷入口:修正 + 校验,残留 ERROR 时抛 IllegalArgumentException(消息含规则号)。 */
    fun requireConsistent(p: FingerprintProfile): FingerprintProfile {
        val (fixed, _) = sanitize(p)
        val errors = validate(fixed).filter { it.severity == Severity.ERROR }
        if (errors.isNotEmpty()) {
            throw IllegalArgumentException(
                "配置一致性校验未通过: " + errors.joinToString("; ") { "[${it.rule}] ${it.message}" },
            )
        }
        return fixed
    }

    // ---- R1 平台自洽:class=android_* ⇒ os=Android ----
    private fun platformConsistency(p: Persona): List<Violation> {
        val v = mutableListOf<Violation>()
        if (p.`class`.startsWith("android_") && !p.osName.equals("Android", ignoreCase = true)) {
            v += Violation(
                "R1", Severity.ERROR,
                "class=${p.`class`} 要求 os.name=Android,当前是 ${p.osName}",
            )
        }
        return v
    }

    // ---- R2 版本自洽:major == full_version 主版本,且在内核支持矩阵内 ----
    private fun versionConsistency(p: Persona): List<Violation> {
        val v = mutableListOf<Violation>()
        val fullMajor = p.browserFullVersion.substringBefore('.').toIntOrNull()
        if (fullMajor == null || fullMajor != p.browserMajor) {
            v += Violation(
                "R2", Severity.ERROR,
                "browser.major=${p.browserMajor} 与 full_version=${p.browserFullVersion} 主版本不一致",
            )
        }
        if (p.browserMajor != KERNEL_SUPPORTED_MAJOR) {
            v += Violation(
                "R2", Severity.ERROR,
                "browser.major=${p.browserMajor} 不在内核支持矩阵 {$KERNEL_SUPPORTED_MAJOR} 内:" +
                    "跨大版本伪装会让 TLS/HTTP2 指纹(JA3/JA4)与声称版本不一致(docs/archive/06-待办清单.md §1.7)",
            )
        }
        return v
    }

    // ---- R3 设备自洽:超出容差的字段由 sanitize 夹取,这里只拦完全不可信的 ----
    private fun deviceConsistency(p: Persona): List<Violation> {
        val v = mutableListOf<Violation>()
        if (p.cpuCores <= 0 || p.cpuCores > 64) {
            v += Violation("R3", Severity.ERROR, "cpu_cores=${p.cpuCores} 不可信")
        }
        // memory_gb 不再做 R3 拒绝:0058 R7 对 0/缺失/任意非档位值都按夹取规则自动修正
        // (WARNING 级,见 deviceMemoryConsistency/sanitize),不是不可信 ERROR。
        if (p.gpuVendor.isBlank() || p.gpuRenderer.isBlank()) {
            v += Violation("R3", Severity.ERROR, "gpu vendor/renderer 不能为空")
        }
        return v
    }


    // ---- R7 deviceMemory 档位(0058):非合法档位给出 WARNING,sanitize 负责夹取并回写 ----
    private fun deviceMemoryConsistency(p: Persona): List<Violation> {
        val tier = EnvSwitches.deviceMemoryTierOf(p.memoryGb)
        if (tier == p.memoryGb) return emptyList()
        return listOf(
            Violation(
                "R7", Severity.WARNING,
                "memory_gb=${EnvSwitches.formatDecimal(p.memoryGb)} 不是 navigator.deviceMemory " +
                    "合法档位 {${EnvSwitches.DEVICE_MEMORY_TIER_TEXT}},保存时将向下夹取为 " +
                    "${EnvSwitches.formatDecimal(tier)} 并回写配置",
            ),
        )
    }

    // ---- R4 显示自洽:物理分辨率与 DPR 官方值 ----
    private fun displayConsistency(p: Persona): List<Violation> {
        val v = mutableListOf<Violation>()
        if (p.screenWidth <= 0 || p.screenHeight <= 0) {
            v += Violation("R4", Severity.ERROR, "screen ${p.screenWidth}x${p.screenHeight} 非法")
            return v
        }
        if (p.screenWidth > p.screenHeight && p.orientation.startsWith("portrait")) {
            v += Violation(
                "R4", Severity.ERROR,
                "orientation=portrait 但 ${p.screenWidth}x${p.screenHeight} 是横向(宽>高)",
            )
        }
        if (p.screenWidth < p.screenHeight && p.orientation.startsWith("landscape")) {
            v += Violation(
                "R4", Severity.ERROR,
                "orientation=landscape 但 ${p.screenWidth}x${p.screenHeight} 是纵向(宽<高)",
            )
        }
        if (p.dpr !in OFFICIAL_DPR) {
            v += Violation("R4", Severity.ERROR, "dpr=${p.dpr} 不是官方取值(允许: $OFFICIAL_DPR)")
        }
        return v
    }

    // ---- R5 地理自洽:拒绝级只拦"geo_align=false 且明显不自洽"的组合 ----
    private fun geographyConsistency(p: FingerprintProfile): List<Violation> {
        val v = mutableListOf<Violation>()
        val expected = TIMEZONE_LANG[p.persona.timezone] ?: return v
        val langPrefix = Locale.forLanguageTag(expected.first).language
        val first = p.persona.languages.firstOrNull()
        if (!p.network.geoAlign && first != null && !first.startsWith(langPrefix)) {
            v += Violation(
                "R5", Severity.ERROR,
                "geo_align=false 但时区 ${p.persona.timezone} 与语言 $first 不匹配" +
                    "(对齐到 ${expected.first} 需打开 network.geo_align)",
            )
        }
        return v
    }

    // ---- R6 桌面仿真:class=desktop_emulated 的派生约束 ----
    private fun desktopEmulationConsistency(p: Persona): List<Violation> {
        val v = mutableListOf<Violation>()
        if (p.`class` != "desktop_emulated") return v
        if (p.osName.equals("Android", ignoreCase = true)) {
            v += Violation(
                "R6", Severity.ERROR,
                "desktop_emulated 要求桌面 OS(Windows/macOS/Linux),当前是 Android",
            )
        }
        if (p.dpr > 2.0) {
            v += Violation(
                "R6", Severity.ERROR,
                "desktop_emulated 的 dpr=${p.dpr} 超出桌面常见范围(<=2.0)",
            )
        }
        if (!p.orientation.startsWith("landscape")) {
            v += Violation(
                "R6", Severity.ERROR,
                "desktop_emulated 只允许横屏(orientation=landscape-*),当前是 " +
                    p.orientation.ifEmpty { "空" },
            )
        }
        return v
    }
}

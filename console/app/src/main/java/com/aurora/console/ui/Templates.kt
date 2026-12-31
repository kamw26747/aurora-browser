package com.aurora.console.ui

import com.aurora.console.model.FingerprintProfile
import com.aurora.console.model.MediaSettings
import com.aurora.console.model.NetworkSettings
import com.aurora.console.model.NoiseSettings
import com.aurora.console.model.Persona
import java.security.SecureRandom

/**
 * 模板 = 一组自洽的初始字段,数值取自 schema/profiles/ 下的三份样例(手机 Pixel 8 Pro、平板 SM-X110、Windows 桌面仿真)。
 * 切换模板只换字段,不改 envId(envId 代表"环境"这个实体,模板只是初值)。
 */

enum class TemplateKind(val title: String, val badge: String, val subtitle: String) {
    PHONE("Pixel 8 Pro", "手机", "Android 15 · 1344×2992 @3x · 9 核 8GB"),
    TABLET("Galaxy Tab A9", "平板", "Android 14 · 1920×1200 @1.5x · 8 核 8GB"),
    DESKTOP("Windows 11 桌面仿真", "桌面", "Windows 11 · 1920×1080 @1x · 16 核 8GB"),
    BLANK("空白", "自定义", "从零填写,只给安全默认值"),
}

/** ULID 风格 env_id:env_ + 26 位 Crockford Base32。 */
fun newEnvId(): String {
    val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    val random = SecureRandom()
    val sb = StringBuilder("env_")
    repeat(26) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
    return sb.toString()
}

fun templateProfile(kind: TemplateKind, envId: String, name: String): FingerprintProfile = when (kind) {
    TemplateKind.PHONE -> FingerprintProfile(
        envId = envId,
        name = name,
        persona = Persona(
            `class` = "android_phone",
            osName = "Android",
            osVersion = "15",
            browserMajor = 162,
            browserFullVersion = "162.0.8228.27",
            deviceBrand = "Google",
            deviceModel = "Pixel 8 Pro",
            cpuCores = 9,
            // 0058 R7:navigator.deviceMemory 合法档位只有 {0.25,0.5,1,2,4,8};
            // 原 12GB 模板值会被夹到 8,这里直接把模板设为合法档,新建即零 WARNING。
            memoryGb = 8.0,
            arch = "arm64",
            // Pixel 8 Pro(Tensor G3)真机 GPU 是 ARM Mali-G715(Immortalis-G715 MP7),
            // 不是骁龙 8 Gen 3 的 Adreno 750;内核 0008 也按机型映射到 Mali-G715。
            gpuVendor = "ARM",
            gpuRenderer = "Mali-G715",
            screenWidth = 1344,
            screenHeight = 2992,
            dpr = 3.0,
            orientation = "portrait-primary",
            fontProfile = "android_15_aosp",
            timezone = "Asia/Singapore",
            languages = listOf("en-SG", "en-US", "zh-CN"),
            acceptLanguage = "en-SG,en-US;q=0.9,zh-CN;q=0.8,en;q=0.7,zh;q=0.6",
            localeDefault = "en-SG",
            hourCycle = "h23",
        ),
        noise = NoiseSettings(),
        media = MediaSettings(camera = "virtual:file", microphone = "virtual:silence", deviceCount = 2),
        // 模板默认直连(不设代理/DoH):example.net 占位主机在真机上不可达,
        // 会被 0020 强制成"所有请求走死代理 + DoH 解析失败",浏览器打开就白屏。
        // 需要出口隔离的环境请在编辑页填真实代理/DoH。
        network = NetworkSettings(
            proxyType = "",
            proxyHost = "",
            proxyPort = 0,
            proxyAuthRef = null,
            doh = null,
        ),
        revision = 1,
    )

    TemplateKind.TABLET -> FingerprintProfile(
        envId = envId,
        name = name,
        persona = Persona(
            `class` = "android_tablet",
            osName = "Android",
            osVersion = "14",
            browserMajor = 162,
            browserFullVersion = "162.0.8228.27",
            deviceBrand = "samsung",
            deviceModel = "SM-X110",
            cpuCores = 8,
            memoryGb = 8.0,
            arch = "arm64",
            // SM-X110(Galaxy Tab A9,Helio G99)真机是 Mali-G57 MC2;内核 0008 的
            // Android 池暂缺 G57,按机型映射到 ARM Mali-G610,此处与内核保持一致。
            gpuVendor = "ARM",
            gpuRenderer = "Mali-G610",
            screenWidth = 1920,
            screenHeight = 1200,
            dpr = 1.5,
            orientation = "landscape-primary",
            fontProfile = "android_14_samsung",
            timezone = "Asia/Tokyo",
            languages = listOf("ja-JP", "en-US"),
            acceptLanguage = "ja-JP,en-US;q=0.9,ja;q=0.8,en;q=0.7",
            localeDefault = "ja-JP",
            hourCycle = "h23",
        ),
        noise = NoiseSettings(),
        media = MediaSettings(camera = "none", microphone = "virtual:silence", deviceCount = 1),
        // 模板默认直连(不设代理/DoH):example.net 占位主机在真机上不可达,
        // 会被 0020 强制成"所有请求走死代理 + DoH 解析失败",浏览器打开就白屏。
        // 需要出口隔离的环境请在编辑页填真实代理/DoH。
        network = NetworkSettings(
            proxyType = "",
            proxyHost = "",
            proxyPort = 0,
            proxyAuthRef = null,
            doh = null,
        ),
        revision = 1,
    )

    TemplateKind.DESKTOP -> FingerprintProfile(
        envId = envId,
        name = name,
        persona = Persona(
            `class` = "desktop_emulated",
            osName = "Windows",
            osVersion = "11",
            browserMajor = 162,
            browserFullVersion = "162.0.8228.27",
            // 样例 JSON 里桌面人格省略 brand/model,但内核的 R3 要求非空 —— 这里显式给通用值,
            // 否则模板一创建就是"校验阻断"状态(见 docs/04 §2.1 的同一条发现)。
            deviceBrand = "Generic",
            deviceModel = "Desktop PC",
            cpuCores = 16,
            // 0058 R7:原 16GB 模板值 >8 会被夹到 8;模板保持合法档位,新建零 WARNING。
            memoryGb = 8.0,
            arch = "x64",
            gpuVendor = "Google Inc. (NVIDIA)",
            gpuRenderer = "ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Laptop GPU (0x000028E0) Direct3D11 vs_5_0 ps_5_0, D3D11)",
            screenWidth = 1920,
            screenHeight = 1080,
            dpr = 1.0,
            orientation = "landscape-primary",
            fontProfile = "windows_11_latin",
            timezone = "America/Los_Angeles",
            languages = listOf("en-US", "en"),
            acceptLanguage = "en-US,en;q=0.9",
            localeDefault = "en-US",
            hourCycle = "h12",
        ),
        noise = NoiseSettings(),
        media = MediaSettings(camera = "none", microphone = "virtual:silence", deviceCount = 1),
        // 模板默认直连(不设代理/DoH):example.net 占位主机在真机上不可达,
        // 会被 0020 强制成"所有请求走死代理 + DoH 解析失败",浏览器打开就白屏。
        // 需要出口隔离的环境请在编辑页填真实代理/DoH。
        network = NetworkSettings(
            proxyType = "",
            proxyHost = "",
            proxyPort = 0,
            proxyAuthRef = null,
            doh = null,
        ),
        revision = 1,
    )

    TemplateKind.BLANK -> FingerprintProfile(
        envId = envId,
        name = name,
        persona = Persona(
            `class` = "android_phone",
            osName = "Android",
            osVersion = "",
            browserMajor = 0,
            browserFullVersion = "",
            deviceBrand = "",
            deviceModel = "",
            cpuCores = 8,
            memoryGb = 8.0,
            arch = "arm64",
            gpuVendor = "",
            gpuRenderer = "",
            screenWidth = 1080,
            screenHeight = 2400,
            dpr = 2.75,
            orientation = "portrait-primary",
            fontProfile = "android_15_aosp",
            timezone = "Asia/Shanghai",
            languages = listOf("zh-CN"),
            acceptLanguage = "zh-CN",
            localeDefault = "zh-CN",
            hourCycle = "h23",
        ),
        noise = NoiseSettings(),
        media = MediaSettings(),
        network = NetworkSettings(proxyType = "", proxyHost = "", proxyPort = 0, doh = null),
        revision = 1,
    )
}

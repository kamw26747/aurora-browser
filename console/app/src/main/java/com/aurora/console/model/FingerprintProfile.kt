package com.aurora.console.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 与 schema/fingerprint_profile.schema.json 对齐的数据模型(骨架版)。
 *
 * 约定:
 *  - 只保存 seed 的 vault 引用,绝不保存种子本身;
 *  - 与 Core 交换的 JSON 字段名与 Schema 完全一致,Core 侧由 C++ 解析;
 *  - revision 每次修改 +1,用于检测配置漂移与 Core 的版本闸门。
 */
data class FingerprintProfile(
    val schemaVersion: Int = 1,
    val envId: String,
    val name: String,
    /** 0034: 并行环境槽位(0/1)。同槽同一时刻只能有一个环境;不同槽可同时存活。 */
    val slot: Int = 0,
    val notes: String? = null,
    val group: String? = null,
    val tags: List<String> = emptyList(),
    val persona: Persona,
    val noise: NoiseSettings = NoiseSettings(),
    val media: MediaSettings = MediaSettings(),
    val network: NetworkSettings,
    val revision: Int = 1,
) {
    val seedRef: String get() = "vault://env/$envId/seed"

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("env_id", envId)
        put("name", name)
        put("env_slot", slot)
        notes?.let { put("notes", it) }
        group?.let { put("group", it) }
        put("tags", JSONArray(tags))
        put("persona", persona.toJson())
        put("noise", noise.toJson())
        put("media", media.toJson())
        put("network", network.toJson())
        put("seed_ref", seedRef)
        put("revision", revision)
    }

    companion object {
        fun fromJson(o: JSONObject): FingerprintProfile = FingerprintProfile(
            schemaVersion = o.optInt("schema_version", 1),
            envId = o.getString("env_id"),
            name = o.getString("name"),
            slot = o.optInt("env_slot", 0),
            notes = o.optStringOrNull("notes"),
            group = o.optStringOrNull("group"),
            tags = o.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            } ?: emptyList(),
            persona = Persona.fromJson(o.getJSONObject("persona")),
            noise = NoiseSettings.fromJson(o.optJSONObject("noise")),
            media = MediaSettings.fromJson(o.optJSONObject("media")),
            network = NetworkSettings.fromJson(o.getJSONObject("network")),
            revision = o.optInt("revision", 1),
        )
    }
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) getString(key) else null

data class Persona(
    val `class`: String,            // android_phone | android_tablet | desktop_emulated
    val osName: String,
    val osVersion: String,
    val browserMajor: Int,
    val browserFullVersion: String,
    val deviceBrand: String?,
    val deviceModel: String?,
    val cpuCores: Int,
    val memoryGb: Double,
    val arch: String,
    val gpuVendor: String,
    val gpuRenderer: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val dpr: Double,
    val orientation: String,
    val colorDepth: Int = 24,
    val fontProfile: String,
    val timezone: String,
    val languages: List<String>,
    val acceptLanguage: String,
    val localeDefault: String,
    val calendar: String = "gregory",
    val numberingSystem: String = "latn",
    val hourCycle: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("class", `class`)
        put("os", JSONObject().put("name", osName).put("version", osVersion))
        put("browser", JSONObject().apply {
            put("channel", "stable")
            put("major", browserMajor)
            put("full_version", browserFullVersion)
        })
        put("device", JSONObject().apply {
            deviceBrand?.let { put("brand", it) }
            deviceModel?.let { put("model", it) }
            put("cpu_cores", cpuCores)
            put("memory_gb", memoryGb)
            put("arch", arch)
        })
        put("gpu", JSONObject().put("vendor", gpuVendor).put("renderer", gpuRenderer).put("tier", "flagship"))
        put("screen", JSONObject().apply {
            put("width", screenWidth)
            put("height", screenHeight)
            put("dpr", dpr)
            put("color_depth", colorDepth)
            put("orientation", orientation)
        })
        put("fonts", JSONObject().put("profile", fontProfile).put("allow_local_font_access", false))
        put("timezone", timezone)
        put("languages", JSONArray(languages))
        put("accept_language", acceptLanguage)
        put("locale", JSONObject().apply {
            put("default", localeDefault)
            put("calendar", calendar)
            put("numbering_system", numberingSystem)
            put("hour_cycle", hourCycle)
        })
    }

    companion object {
        fun fromJson(o: JSONObject): Persona {
            val os = o.getJSONObject("os")
            val browser = o.getJSONObject("browser")
            val device = o.getJSONObject("device")
            val gpu = o.getJSONObject("gpu")
            val screen = o.getJSONObject("screen")
            val fonts = o.getJSONObject("fonts")
            val locale = o.getJSONObject("locale")
            val langs = o.getJSONArray("languages")
            return Persona(
                `class` = o.getString("class"),
                osName = os.getString("name"),
                osVersion = os.getString("version"),
                browserMajor = browser.getInt("major"),
                browserFullVersion = browser.getString("full_version"),
                deviceBrand = device.optStringOrNull("brand"),
                deviceModel = device.optStringOrNull("model"),
                cpuCores = device.getInt("cpu_cores"),
                // 0058 R7:`memory_gb` 是旧配置/手工配置里可能缺失的可选输入;缺失按 0
                // 读取,由 ConsistencyValidator.sanitize / EnvSwitches 统一夹到 0.25 档。
                memoryGb = device.optDouble("memory_gb", 0.0).let { if (it.isFinite()) it else 0.0 },
                arch = device.getString("arch"),
                gpuVendor = gpu.getString("vendor"),
                gpuRenderer = gpu.getString("renderer"),
                screenWidth = screen.getInt("width"),
                screenHeight = screen.getInt("height"),
                dpr = screen.getDouble("dpr"),
                orientation = screen.getString("orientation"),
                colorDepth = screen.optInt("color_depth", 24),
                fontProfile = fonts.getString("profile"),
                timezone = o.getString("timezone"),
                languages = (0 until langs.length()).map { langs.getString(it) },
                acceptLanguage = o.getString("accept_language"),
                localeDefault = locale.getString("default"),
                calendar = locale.optString("calendar", "gregory"),
                numberingSystem = locale.optString("numbering_system", "latn"),
                hourCycle = locale.getString("hour_cycle"),
            )
        }
    }
}

data class NoiseSettings(
    val canvasEnabled: Boolean = true,
    val canvasAmplitude: Int = 2,
    val webglEnabled: Boolean = true,
    val webglAmplitude: Int = 1,
    val webglSpoofParams: Boolean = true,
    val webgpuEnabled: Boolean = true,
    val audioEnabled: Boolean = true,
    val audioAmplitudePpm: Double = 1.5,
    val sensorsEnabled: Boolean = true,
    val sensorsJitter: Double = 0.02,
    val textMetricsEnabled: Boolean = true,
    val textWidthScalePpm: Double = 150.0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("canvas2d", JSONObject().put("enabled", canvasEnabled).put("amplitude", canvasAmplitude))
        put("webgl", JSONObject().put("enabled", webglEnabled).put("amplitude", webglAmplitude).put("spoof_params", webglSpoofParams))
        put("webgpu", JSONObject().put("enabled", webgpuEnabled).put("spoof_adapter", true))
        put("audio", JSONObject().put("enabled", audioEnabled).put("amplitude_ppm", audioAmplitudePpm))
        put("sensors", JSONObject().put("enabled", sensorsEnabled).put("jitter", sensorsJitter))
        put("text_metrics", JSONObject().put("enabled", textMetricsEnabled).put("width_scale_ppm", textWidthScalePpm))
    }

    companion object {
        fun fromJson(o: JSONObject?): NoiseSettings {
            if (o == null) return NoiseSettings()
            return NoiseSettings(
                canvasEnabled = o.optJSONObject("canvas2d")?.optBoolean("enabled", true) ?: true,
                canvasAmplitude = o.optJSONObject("canvas2d")?.optInt("amplitude", 2) ?: 2,
                webglEnabled = o.optJSONObject("webgl")?.optBoolean("enabled", true) ?: true,
                webglAmplitude = o.optJSONObject("webgl")?.optInt("amplitude", 1) ?: 1,
                webglSpoofParams = o.optJSONObject("webgl")?.optBoolean("spoof_params", true) ?: true,
                webgpuEnabled = o.optJSONObject("webgpu")?.optBoolean("enabled", true) ?: true,
                audioEnabled = o.optJSONObject("audio")?.optBoolean("enabled", true) ?: true,
                audioAmplitudePpm = o.optJSONObject("audio")?.optDouble("amplitude_ppm", 1.5) ?: 1.5,
                sensorsEnabled = o.optJSONObject("sensors")?.optBoolean("enabled", true) ?: true,
                sensorsJitter = o.optJSONObject("sensors")?.optDouble("jitter", 0.02) ?: 0.02,
                textMetricsEnabled = o.optJSONObject("text_metrics")?.optBoolean("enabled", true) ?: true,
                textWidthScalePpm = o.optJSONObject("text_metrics")?.optDouble("width_scale_ppm", 150.0) ?: 150.0,
            )
        }
    }
}

data class MediaSettings(
    val camera: String = "none",
    val microphone: String = "none",
    val deviceCount: Int = 0,
    /** 0036 扬声器上限;null 表示沿用 device_count(旧 profile 兼容)。 */
    val audioOutputCount: Int? = null,
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
            .put("camera", camera)
            .put("microphone", microphone)
            .put("device_count", deviceCount)
        if (audioOutputCount != null) o.put("audio_output_count", audioOutputCount)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject?): MediaSettings {
            if (o == null) return MediaSettings()
            return MediaSettings(
                camera = o.optString("camera", "none"),
                microphone = o.optString("microphone", "none"),
                deviceCount = o.optInt("device_count", 0),
                audioOutputCount = if (o.has("audio_output_count")) {
                    o.optInt("audio_output_count", 0)
                } else {
                    null
                },
            )
        }
    }
}

data class NetworkSettings(
    val proxyType: String,
    val proxyHost: String,
    val proxyPort: Int,
    val proxyAuthRef: String? = null,
    val doh: String? = null,
    val quic: Boolean = false,
    val webrtcPolicy: String = "disable_non_proxied_udp",
    val geoAlign: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("proxy", JSONObject().apply {
            put("type", proxyType)
            put("host", proxyHost)
            put("port", proxyPort)
            proxyAuthRef?.let { put("auth_ref", it) }
        })
        doh?.let { put("doh", it) }
        put("quic", quic)
        put("webrtc_policy", webrtcPolicy)
        put("geo_align", geoAlign)
    }

    companion object {
        fun fromJson(o: JSONObject): NetworkSettings {
            val proxy = o.getJSONObject("proxy")
            return NetworkSettings(
                proxyType = proxy.getString("type"),
                proxyHost = proxy.getString("host"),
                proxyPort = proxy.getInt("port"),
                proxyAuthRef = proxy.optStringOrNull("auth_ref"),
                doh = o.optStringOrNull("doh"),
                quic = o.optBoolean("quic", false),
                webrtcPolicy = o.optString("webrtc_policy", "disable_non_proxied_udp"),
                geoAlign = o.optBoolean("geo_align", true),
            )
        }
    }
}

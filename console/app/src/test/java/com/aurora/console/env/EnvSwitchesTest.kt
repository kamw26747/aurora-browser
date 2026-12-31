package com.aurora.console.env

import com.aurora.console.model.FingerprintProfile
import com.aurora.console.model.MediaSettings
import com.aurora.console.model.NetworkSettings
import com.aurora.console.model.NoiseSettings
import com.aurora.console.ui.TemplateKind
import com.aurora.console.ui.templateProfile
import com.aurora.console.vault.ProxyCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvSwitchesTest {

    private val envId = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
    private val seed = "0123456789abcdef".repeat(4)

    private fun switchLines(content: String): List<String> =
        content.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun phone(): FingerprintProfile = templateProfile(TemplateKind.PHONE, envId, "SG-Shop-01")

    @Test
    fun phoneProfileRendersExpectedSwitches() {
        val content = EnvSwitches.render(phone(), seed)
        assertTrue("清单必须以换行结尾", content.endsWith("\n"))
        assertFalse("不能有 BOM", content.startsWith("\uFEFF"))

        val lines = switchLines(content)
        assertEquals("--fingerprint=$seed", lines.first())
        assertTrue("--fingerprint-platform=android" in lines)
        assertTrue("--fingerprint-platform-version=15.0.0" in lines)
        assertTrue("--fingerprint-form-factors=mobile" in lines)
        assertTrue("--fingerprint-brand=chrome" in lines)
        assertTrue("--fingerprint-brand-version=162.0.8228.27" in lines)
        assertTrue("--fingerprint-device-model=Pixel 8 Pro" in lines)
        // 0084/0097:模板 PHONE 的 GPU 厂商/渲染器由内核精确选池开关消费
        assertTrue("--fingerprint-webgl-vendor=ARM" in lines)
        assertTrue("--fingerprint-webgl-renderer=Mali-G715" in lines)
        // 模板存物理像素 1344x2992 @3x -> CSS px 448x997
        assertTrue("--fingerprint-screen-width=448" in lines)
        assertTrue("--fingerprint-screen-height=997" in lines)
        // 0090:存储的 screen.orientation 需下发,平板/桌面模板同样
        assertTrue("--fingerprint-screen-orientation=portrait-primary" in lines)
        assertTrue("--fingerprint-device-scale-factor=3" in lines)
        assertTrue("--fingerprint-hardware-concurrency=9" in lines)
        // 0058 / R7:模板 PHONE 的 memory_gb=8 是合法档位,原样下发
        assertTrue("--fingerprint-device-memory=8" in lines)
        assertTrue("--timezone=Asia/Singapore" in lines)
        // 0027 语言:PHONE 模板 languages = en-SG, en-US, zh-CN
        assertTrue("--fingerprint-language=en-SG,en-US,zh-CN" in lines)
        assertTrue("--fingerprint-webrtc-policy=disable_non_proxied_udp" in lines)
        // 0020 网络出口:模板默认直连(不出代理/DoH 开关,避免占位主机把真机网络打死),
        // QUIC 默认关闭仍下发
        assertTrue(lines.none { it.startsWith("--fingerprint-proxy") })
        assertTrue(lines.none { it.startsWith("--fingerprint-doh-template") })
        assertTrue("--fingerprint-disable-quic" in lines)
        // 显式配置真实代理/DoH 时才出对应开关
        val withNet = phone().copy(
            network = phone().network.copy(
                proxyType = "socks5", proxyHost = "10.0.0.1", proxyPort = 1080,
                doh = "https://dns.example/dns-query",
            )
        )
        val netLines = switchLines(EnvSwitches.render(withNet, seed))
        assertTrue("--fingerprint-proxy=socks5://10.0.0.1:1080" in netLines)
        assertTrue("--fingerprint-doh-template=https://dns.example/dns-query" in netLines)
        assertTrue("--fingerprinting-canvas-image-data-noise" in lines)
        assertTrue("--fingerprinting-canvas-measuretext-noise" in lines)
        // 0021 媒体设备枚举伪装:PHONE 模板是 virtual 摄像头+麦克风,count=2 上限
        assertTrue("--fingerprint-media-video-count=2" in lines)
        assertTrue("--fingerprint-media-audio-count=2" in lines)
        // 0036:扬声器上限 = device_count
        assertTrue("--fingerprint-media-audio-output-count=2" in lines)
        // 0022 传感器读数伪装:默认开启
        assertTrue("--fingerprint-sensors" in lines)
        // 默认全开:不写 disable-spoofing
        assertTrue(lines.none { it.startsWith("--disable-spoofing") })
    }

    @Test
    fun r7DeviceMemorySwitchUsesClampedLegalTier() {
        // R7:合法档原样;6→4、3→2、1.5→1、>8→8、0/缺失→0.25(向下取不超过它的最大合法档)
        val cases = listOf(
            0.25 to "0.25",
            0.5 to "0.5",
            1.0 to "1",
            2.0 to "2",
            4.0 to "4",
            8.0 to "8",
            6.0 to "4",
            3.0 to "2",
            1.5 to "1",
            0.1 to "0.25",
            32.0 to "8",
            0.0 to "0.25",
        )
        for ((raw, expected) in cases) {
            val p = phone().copy(persona = phone().persona.copy(memoryGb = raw))
            val lines = switchLines(EnvSwitches.render(p, seed))
            val emitted = lines.single { it.startsWith("--fingerprint-device-memory=") }
            assertEquals("memory_gb=$raw 应下发合法档 $expected", "--fingerprint-device-memory=$expected", emitted)
            assertEquals(expected, EnvSwitches.formatDecimal(EnvSwitches.deviceMemoryTierOf(raw)))
        }
        // null/缺失(旧 JSON 未带 memory_gb 时按 0 读)夹到最小档 0.25
        assertEquals("0.25", EnvSwitches.formatDecimal(EnvSwitches.deviceMemoryTierOf(null)))
        val missing = phone().copy(persona = phone().persona.copy(memoryGb = 0.0))
        assertTrue(
            "--fingerprint-device-memory=0.25" in switchLines(EnvSwitches.render(missing, seed)),
        )
    }

    @Test
    fun tabletAndDesktopProfilesRenderTheirOwnPlatformAndViewport() {
        val tablet = EnvSwitches.render(templateProfile(TemplateKind.TABLET, envId, "JP-Tablet-01"), seed)
        val tLines = switchLines(tablet)
        assertTrue("--fingerprint-platform=android" in tLines)
        assertTrue("--fingerprint-platform-version=14.0.0" in tLines)
        assertTrue("--fingerprint-screen-width=1280" in tLines) // 1920 / 1.5
        assertTrue("--fingerprint-screen-height=800" in tLines) // 1200 / 1.5
        assertTrue("--fingerprint-screen-orientation=landscape-primary" in tLines)
        assertTrue("--fingerprint-device-scale-factor=1.5" in tLines)
        assertTrue("--fingerprint-device-model=SM-X110" in tLines)
        assertTrue("--fingerprint-form-factors=tablet" in tLines)
        assertTrue("--fingerprint-language=ja-JP,en-US" in tLines)

        val desktop = EnvSwitches.render(templateProfile(TemplateKind.DESKTOP, envId, "US-Desktop-01"), seed)
        val dLines = switchLines(desktop)
        assertTrue("--fingerprint-platform=windows" in dLines)
        // Windows 10/11 -> UA-CH 的 UniversalApiContract 版本
        assertTrue("--fingerprint-platform-version=19.0.0" in dLines)
        assertTrue("--fingerprint-screen-width=1920" in dLines)
        assertTrue("--fingerprint-screen-height=1080" in dLines)
        assertTrue("--fingerprint-screen-orientation=landscape-primary" in dLines)
        assertTrue("--fingerprint-device-scale-factor=1" in dLines)
        assertTrue("--fingerprint-device-model=Desktop PC" in dLines)
        assertTrue("--fingerprint-form-factors=desktop" in dLines)
    }

    @Test
    fun screenOrientationSwitchFollowsStoredValueAndRejectsInvalid() {
        // 0090:schema 的 4 个枚举值原样通过并 trim;非法/空值在渲染前拒绝
        for (o in listOf("portrait-primary", "landscape-primary", "portrait-secondary", "landscape-secondary")) {
            assertEquals(o, EnvSwitches.orientationOf(o))
            assertEquals(o, EnvSwitches.orientationOf("  $o  "))
        }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.orientationOf("landscape") }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.orientationOf("") }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.orientationOf("PORTRAIT-PRIMARY") }

        // 竖屏平板必须自己把分辨率也改成 1200x1920 + portrait-primary,开关照实下发
        val tablet = templateProfile(TemplateKind.TABLET, envId, "t")
        val portraitTablet = tablet.copy(
            persona = tablet.persona.copy(
                screenWidth = 1200,
                screenHeight = 1920,
                orientation = "portrait-primary",
            ),
        )
        assertTrue(
            "--fingerprint-screen-orientation=portrait-primary" in
                switchLines(EnvSwitches.render(portraitTablet, seed)),
        )
        val rotatedTablet = tablet.copy(persona = tablet.persona.copy(orientation = "landscape-secondary"))
        assertTrue(
            "--fingerprint-screen-orientation=landscape-secondary" in
                switchLines(EnvSwitches.render(rotatedTablet, seed)),
        )

        // 非法 orientation 直接抛,不静默落盘
        val bad = phone().copy(persona = phone().persona.copy(orientation = "portrait"))
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.render(bad, seed) }
    }

    @Test
    fun webglSpoofParamsSwitchFollowsNoiseSettings() {
        // 0103:webgl.enabled && spoof_params -> 下发 --fingerprint-webgl-params(缺省 on)
        val lines = switchLines(EnvSwitches.render(phone(), seed))
        assertTrue("--fingerprint-webgl-params" in lines)

        val off = phone().copy(noise = phone().noise.copy(webglSpoofParams = false))
        val offLines = switchLines(EnvSwitches.render(off, seed))
        assertFalse("关闭 spoof_params 不下发开关", "--fingerprint-webgl-params" in offLines)
        assertTrue("关闭 spoof_params 不连带关 WebGL 噪声", "--fingerprint-webgl-noise=1" in offLines)

        val webglOff = phone().copy(noise = phone().noise.copy(webglEnabled = false))
        val webglOffLines = switchLines(EnvSwitches.render(webglOff, seed))
        assertFalse("webgl 关掉后不下发参数伪装", "--fingerprint-webgl-params" in webglOffLines)
        assertTrue(webglOffLines.any { it.startsWith("--disable-spoofing") })

        // 存取往返保留 spoof_params(不再硬编码 true)
        val json = NoiseSettings(webglSpoofParams = false).toJson()
        assertEquals(false, json.getJSONObject("webgl").getBoolean("spoof_params"))
        assertFalse(NoiseSettings.fromJson(json).webglSpoofParams)
        assertTrue(NoiseSettings.fromJson(null).webglSpoofParams)
    }

    @Test
    fun disabledNoiseFacesGoToDisableSpoofingList() {
        val profile = phone().copy(
            noise = NoiseSettings(
                canvasEnabled = false,
                webglEnabled = false,
                audioEnabled = false,
                sensorsEnabled = false,
            )
        )
        val lines = switchLines(EnvSwitches.render(profile, seed))
        assertFalse("--fingerprinting-canvas-image-data-noise" in lines)
        assertFalse("--fingerprint-sensors" in lines)
        assertEquals(
            "--disable-spoofing=canvas,gpu,audio,sensors",
            lines.single { it.startsWith("--disable-spoofing") },
        )
    }

    @Test
    fun renderRejectsMalformedSeed() {
        val p = phone()
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.render(p, "deadbeef") }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.render(p, seed.uppercase()) }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.render(p, seed.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.render(p, seed + "0") }
    }

    @Test
    fun valuesCannotInjectExtraSwitchLines() {
        val p = phone()
        val evil = p.copy(persona = p.persona.copy(deviceModel = "Pixel 8 Pro\n--no-sandbox=1", browserFullVersion = "162.0.8228.27\r\t"))
        val lines = switchLines(EnvSwitches.render(evil, seed))
        assertTrue("注入的换行不能产生新开关行", lines.none { it == "--no-sandbox=1" })
        assertTrue(lines.any { it.startsWith("--fingerprint-device-model=Pixel 8 Pro --no-sandbox=1") })
        assertTrue(lines.any { it.startsWith("--fingerprint-brand-version=162.0.8228.27") })
    }

    @Test
    fun platformVersionNormalization() {
        assertEquals("15.0.0", EnvSwitches.normalizePlatformVersion("android", "15"))
        assertEquals("15.0.0", EnvSwitches.normalizePlatformVersion("android", "15.0.0"))
        assertEquals("6.8.0", EnvSwitches.normalizePlatformVersion("linux", "6.8"))
        assertEquals("19.0.0", EnvSwitches.normalizePlatformVersion("windows", "11"))
        assertEquals("19.0.0", EnvSwitches.normalizePlatformVersion("windows", "10"))
        assertEquals("", EnvSwitches.normalizePlatformVersion("android", " "))
    }

    @Test
    fun platformMapping() {
        assertEquals("android", EnvSwitches.platformOf("Android"))
        assertEquals("windows", EnvSwitches.platformOf("Windows"))
        assertEquals("macos", EnvSwitches.platformOf("macOS"))
        assertEquals("linux", EnvSwitches.platformOf("Linux"))
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.platformOf("iOS") }
    }

    @Test
    fun webrtcPolicyMapping() {
        assertEquals("default", EnvSwitches.webrtcPolicyOf("default"))
        assertEquals("default", EnvSwitches.webrtcPolicyOf(""))
        assertEquals("relay", EnvSwitches.webrtcPolicyOf("relay"))
        assertEquals("default_public_interface_only", EnvSwitches.webrtcPolicyOf("default_public_interface_only"))
        assertEquals("disable_non_proxied_udp", EnvSwitches.webrtcPolicyOf("disable_non_proxied_udp"))
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.webrtcPolicyOf("bogus") }

        val p = phone().copy(network = phone().network.copy(webrtcPolicy = "relay"))
        assertTrue("--fingerprint-webrtc-policy=relay" in switchLines(EnvSwitches.render(p, seed)))
    }

    @Test
    fun formFactorMapping() {
        assertEquals("mobile", EnvSwitches.formFactorsOf("android_phone"))
        assertEquals("tablet", EnvSwitches.formFactorsOf("android_tablet"))
        assertEquals("desktop", EnvSwitches.formFactorsOf("desktop_emulated"))
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.formFactorsOf("watch") }
    }

    @Test
    fun perProfileNetworkSwitches() {
        // 0020:代理组装成 scheme://host:port
        assertEquals(
            "http://proxy.example.net:8080",
            EnvSwitches.proxyOf(NetworkSettings("http", "proxy.example.net", 8080)),
        )
        assertEquals(
            "socks5://10.0.0.1:1080",
            EnvSwitches.proxyOf(NetworkSettings("socks5", "10.0.0.1", 1080)),
        )
        // IPv6 字面量加方括号
        assertEquals(
            "socks5://[2001:db8::1]:1080",
            EnvSwitches.proxyOf(NetworkSettings("socks5", "2001:db8::1", 1080)),
        )
        // 空 type = 直连,不出代理开关
        assertNull(EnvSwitches.proxyOf(NetworkSettings("", "proxy.example.net", 8080)))
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.proxyOf(NetworkSettings("socks4", "p", 1080))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.proxyOf(NetworkSettings("http", "", 8080))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.proxyOf(NetworkSettings("http", "p", 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.proxyOf(NetworkSettings("http", "p", 70000))
        }

        // 0038:代理账密内嵌 user:pass@(userinfo 百分号编码)
        val creds = ProxyCredentials("user", "p@ss:w/d%")
        assertEquals(
            "http://user:p%40ss%3Aw%2Fd%25@proxy.example.net:8080",
            EnvSwitches.proxyOf(NetworkSettings("http", "proxy.example.net", 8080), creds),
        )
        assertEquals(
            "https://user:p%40ss%3Aw%2Fd%25@proxy.example.net:8080",
            EnvSwitches.proxyOf(NetworkSettings("https", "proxy.example.net", 8080), creds),
        )
        // SOCKS5 不下发账密(0038 只覆盖 HTTP/HTTPS 407)
        assertEquals(
            "socks5://10.0.0.1:1080",
            EnvSwitches.proxyOf(NetworkSettings("socks5", "10.0.0.1", 1080), creds),
        )
        // 空用户名 = 不使用认证(与无凭据一致)
        assertEquals(
            "http://proxy.example.net:8080",
            EnvSwitches.proxyOf(NetworkSettings("http", "proxy.example.net", 8080), ProxyCredentials("", "x")),
        )
        // userinfo 编码:unreserved 原样,其余 UTF-8 字节 %XX 大写
        assertEquals("aZ09-._~", EnvSwitches.encodeUserInfo("aZ09-._~"))
        assertEquals("a%20b%3A%40%25%2F%3F%23", EnvSwitches.encodeUserInfo("a b:@%/?#"))
        assertEquals("%E4%B8%AD%E6%96%87", EnvSwitches.encodeUserInfo("中文"))

        // 落盘渲染(P2-3):永远不带 userinfo,与 0020 完全一致的 scheme://host:port
        val authNet = phone().copy(
            network = phone().network.copy(proxyType = "http", proxyHost = "proxy.example.net", proxyPort = 8080)
        )
        val plainLines = switchLines(EnvSwitches.render(authNet, seed))
        assertTrue("--fingerprint-proxy=http://proxy.example.net:8080" in plainLines)
        assertFalse(
            "落盘清单不得含代理凭据 userinfo",
            plainLines.any { it.startsWith("--fingerprint-proxy=") && it.contains('@') },
        )
        // 启动时的运行时清单:凭据仅在内存里拼进 userinfo
        val runtimeLines = switchLines(
            EnvSwitches.withProxyCredentials(
                EnvSwitches.render(authNet, seed),
                authNet.network,
                ProxyCredentials("u1", "p 1"),
            ),
        )
        assertTrue("--fingerprint-proxy=http://u1:p%201@proxy.example.net:8080" in runtimeLines)

        // 直连的 Profile 不渲染 --fingerprint-proxy
        val direct = phone().copy(network = phone().network.copy(proxyType = ""))
        assertTrue(switchLines(EnvSwitches.render(direct, seed)).none { it.startsWith("--fingerprint-proxy") })

        // DoH 模板:https:// 开头、无空白;null/空串不出开关
        assertEquals("https://dns.example/dns-query", EnvSwitches.dohTemplateOf("https://dns.example/dns-query"))
        assertNull(EnvSwitches.dohTemplateOf(null))
        assertNull(EnvSwitches.dohTemplateOf(""))
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.dohTemplateOf("http://dns.example/dns-query")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.dohTemplateOf("https://a.example/x https://b.example/y")
        }
        // 非 https 模板不渲染开关
        val noDoh = phone().copy(network = phone().network.copy(doh = null))
        assertTrue(switchLines(EnvSwitches.render(noDoh, seed)).none { it.startsWith("--fingerprint-doh-template") })

        // quic=true 时不写禁用开关
        val quicOn = phone().copy(network = phone().network.copy(quic = true))
        assertTrue(switchLines(EnvSwitches.render(quicOn, seed)).none { it == "--fingerprint-disable-quic" })
    }

    @Test
    fun perProfileMediaSwitches() {
        // 0021:none → 0;virtual:* → deviceCount 上限
        assertEquals(
            0 to 0,
            EnvSwitches.mediaCountsOf(MediaSettings("none", "none", 0)),
        )
        assertEquals(
            2 to 2,
            EnvSwitches.mediaCountsOf(MediaSettings("virtual:file", "virtual:silence", 2)),
        )
        assertEquals(
            0 to 3,
            EnvSwitches.mediaCountsOf(MediaSettings("none", "virtual:file", 3)),
        )
        assertEquals(
            4 to 0,
            EnvSwitches.mediaCountsOf(MediaSettings("virtual:pattern", "none", 4)),
        )
        // 0036:扬声器上限跟 device_count(与 microphone none 解耦)
        assertEquals(0, EnvSwitches.mediaOutputCountOf(MediaSettings("none", "none", 0)))
        assertEquals(3, EnvSwitches.mediaOutputCountOf(MediaSettings("none", "virtual:silence", 3)))
        assertEquals(8, EnvSwitches.mediaOutputCountOf(MediaSettings("virtual:file", "virtual:file", 8)))
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaOutputCountOf(MediaSettings("virtual:file", "none", 9))
        }

        // 边界:device_count 允许 0..8
        assertEquals(8 to 8, EnvSwitches.mediaCountsOf(MediaSettings("virtual:file", "virtual:file", 8)))
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaCountsOf(MediaSettings("virtual:file", "none", 9))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaCountsOf(MediaSettings("virtual:file", "none", -1))
        }
        // 枚举值与 schema 对齐:camera 不接受 virtual:silence,反之亦然
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaCountsOf(MediaSettings("virtual:silence", "none", 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaCountsOf(MediaSettings("none", "virtual:pattern", 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnvSwitches.mediaCountsOf(MediaSettings("webcam", "none", 0))
        }

        // 渲染:配置虚拟摄像头人格时输出对应上限开关
        val withCam = phone().copy(media = MediaSettings("virtual:file", "none", 1))
        val camLines = switchLines(EnvSwitches.render(withCam, seed))
        assertTrue("--fingerprint-media-video-count=1" in camLines)
        assertTrue("--fingerprint-media-audio-count=0" in camLines)
        // 0036:无麦克风仍有扬声器,上限仍为 device_count=1
        assertTrue("--fingerprint-media-audio-output-count=1" in camLines)
    }

    @Test
    fun gpuVendorAndRendererSwitchesFollowStoredValues() {
        // 0097:vendor 走 --fingerprint-webgl-vendor;0097+0089 对齐由内核保证 masked==unmasked。
        val gpu = phone().copy(
            persona = phone().persona.copy(
                gpuVendor = "Qualcomm",
                gpuRenderer = "Adreno (TM) 740",
            )
        )
        val lines = switchLines(EnvSwitches.render(gpu, seed))
        assertTrue("--fingerprint-webgl-vendor=Qualcomm" in lines)
        assertTrue("--fingerprint-webgl-renderer=Adreno (TM) 740" in lines)
        // 桌面模板:NVIDIA 厂商 + ANGLE 渲染器原文均下发
        val desktop = switchLines(
            EnvSwitches.render(templateProfile(TemplateKind.DESKTOP, envId, "US-Desktop-01"), seed),
        )
        assertTrue("--fingerprint-webgl-vendor=Google Inc. (NVIDIA)" in desktop)
        assertTrue(desktop.any {
            it.startsWith("--fingerprint-webgl-renderer=ANGLE (NVIDIA, NVIDIA GeForce RTX 4060 Laptop GPU")
        })
        // 空值不下发(避免内核读到空串或产生空参数)
        val blank = phone().copy(
            persona = phone().persona.copy(gpuVendor = "  ", gpuRenderer = "  ")
        )
        val blankLines = switchLines(EnvSwitches.render(blank, seed))
        assertTrue(blankLines.none { it.startsWith("--fingerprint-webgl-vendor=") })
        assertTrue(blankLines.none { it.startsWith("--fingerprint-webgl-renderer=") })
    }

    @Test
    fun fontProfileSwitchFollowsStoredValue() {
        // 0102:fonts.profile 恒下发,三档模板按词元映射到内核既有字体白名单。
        assertTrue("--fingerprint-fonts-profile=android_15_aosp" in switchLines(EnvSwitches.render(phone(), seed)))
        assertTrue(
            "--fingerprint-fonts-profile=android_14_samsung" in switchLines(
                EnvSwitches.render(templateProfile(TemplateKind.TABLET, envId, "JP-Tablet-01"), seed),
            ),
        )
        assertTrue(
            "--fingerprint-fonts-profile=windows_11_latin" in switchLines(
                EnvSwitches.render(templateProfile(TemplateKind.DESKTOP, envId, "US-Desktop-01"), seed),
            ),
        )
        assertEquals("custom_profile_1", EnvSwitches.fontProfileOf("custom_profile_1"))
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.fontProfileOf("Android-15 AOSP") }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.fontProfileOf("a".repeat(49)) }
        assertThrows(IllegalArgumentException::class.java) { EnvSwitches.fontProfileOf("") }
    }

    @Test
    fun envPathsAreScopedByEnvId() {
        val dir = java.io.File("/data/user/0/com.aurora.console/files")
        val f = AuroraEnvPaths.switchesFile(dir, envId)
        assertEquals("AuroraEnvs/$envId/aurora-env.switches", f.relativeTo(dir).path)
        assertThrows(IllegalArgumentException::class.java) { AuroraEnvPaths.envDir(dir, "../profiles") }
        assertThrows(IllegalArgumentException::class.java) { AuroraEnvPaths.envDir(dir, "env_short") }
        assertThrows(IllegalArgumentException::class.java) { AuroraEnvPaths.envDir(dir, envId.lowercase()) }
    }
}

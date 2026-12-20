package com.aurora.console

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aurora.console.control.ControlClient
import com.aurora.console.data.ProfileStore
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.model.MediaSettings
import com.aurora.console.model.NetworkSettings
import com.aurora.console.model.NoiseSettings
import com.aurora.console.model.Persona
import java.security.SecureRandom

/**
 * 骨架版主界面:列出环境、创建示例环境、点击后交给 Core 启动。
 * 正式实现改为 Compose + 模板/代理池/批量操作/审计(见 docs/02 §9 里程碑 M2~M4)。
 */
class MainActivity : Activity() {

    private lateinit var store: ProfileStore
    private lateinit var control: ControlClient
    private lateinit var listContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProfileStore(this)
        control = ControlClient(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Aurora Console"
            textSize = 22f
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "环境(Profile)列表 · 骨架版"
            textSize = 13f
            setPadding(0, 8, 0, 32)
        }
        root.addView(subtitle)

        val createButton = Button(this).apply {
            text = "新建示例环境(Pixel 8 Pro / socks5)"
            setOnClickListener {
                store.save(demoProfile())
                refresh()
            }
        }
        root.addView(createButton)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 32 }
        }

        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(scroll)
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        listContainer.removeAllViews()
        val profiles = store.list()
        if (profiles.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "还没有环境。点击上方按钮创建一个示例环境。"
                textSize = 14f
            })
            return
        }
        profiles.forEach { profile ->
            val item = TextView(this).apply {
                text = buildString {
                    append(profile.name).append('\n')
                    append(profile.persona.osName).append(' ').append(profile.persona.osVersion)
                    append(" · ").append(profile.persona.deviceModel ?: profile.persona.`class`)
                    append(" · ").append(profile.persona.timezone).append('\n')
                    append("代理 ").append(profile.network.proxyType).append("://")
                    append(profile.network.proxyHost).append(':').append(profile.network.proxyPort)
                    append(" · rev ").append(profile.revision)
                }
                textSize = 14f
                setPadding(0, 24, 0, 24)
                setOnClickListener { control.launch(profile) }
            }
            listContainer.addView(item)
        }
    }

    /** 生成 ULID 风格 env_id:env_ + 26 位 Crockford Base32(时间前缀 + 随机)。 */
    private fun newEnvId(): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val random = SecureRandom()
        val sb = StringBuilder("env_")
        repeat(26) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    private fun demoProfile(): FingerprintProfile {
        val envId = newEnvId()
        return FingerprintProfile(
            schemaVersion = 1,
            envId = envId,
            name = "Demo-${envId.takeLast(4)}",
            persona = Persona(
                `class` = "android_phone",
                osName = "Android",
                osVersion = "15",
                browserMajor = 158,
                browserFullVersion = "158.0.7000.0",
                deviceBrand = "Google",
                deviceModel = "Pixel 8 Pro",
                cpuCores = 9,
                memoryGb = 12.0,
                arch = "arm64",
                gpuVendor = "Qualcomm",
                gpuRenderer = "Adreno (TM) 750",
                screenWidth = 1344,
                screenHeight = 2992,
                dpr = 3.0,
                orientation = "portrait-primary",
                fontProfile = "android_15_aosp",
                timezone = "Asia/Singapore",
                languages = listOf("en-SG", "en-US", "zh-CN"),
                acceptLanguage = "en-SG,en-US;q=0.9,zh-CN;q=0.8",
                localeDefault = "en-SG",
                hourCycle = "h23",
            ),
            noise = NoiseSettings(),
            media = MediaSettings(camera = "virtual:file", microphone = "virtual:silence", deviceCount = 2),
            network = NetworkSettings(
                proxyType = "socks5",
                proxyHost = "proxy-sg-01.example.net",
                proxyPort = 1080,
                proxyAuthRef = "vault://proxy/sg-01",
                doh = "https://dns.example.net/dns-query",
            ),
            revision = 1,
        )
    }
}

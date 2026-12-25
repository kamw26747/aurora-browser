package com.aurora.console.env

import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.TemplateKind
import com.aurora.console.ui.templateProfile
import com.aurora.console.vault.ProxyCredentials
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-3 代理凭据卫生:落盘 switches 不含账密,凭据只在启动时于内存中拼入,
 * 日志/诊断文本经 [EnvSwitches.redactSecrets] 脱敏;并用静态断言钉死
 * `EnvWriter.write` 与 `ShellLauncher.launch` 的调用方式不被改回去。
 */
class ProxyCredentialHygieneTest {

    private val envId = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"
    private val seed = "0123456789abcdef".repeat(4)
    private val secret = "s3cr3t-P@ss"

    private fun authProfile(): FingerprintProfile {
        val base = templateProfile(TemplateKind.PHONE, envId, "SG-Shop-01")
        return base.copy(
            network = base.network.copy(
                proxyType = "http",
                proxyHost = "proxy.example.net",
                proxyPort = 8080,
            ),
        )
    }

    private fun lines(text: String): List<String> =
        text.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun persistedSwitchesNeverContainProxyPassword() {
        val p = authProfile()
        val text = EnvSwitches.render(p, seed)
        assertFalse("落盘清单不得出现密码字面量", text.contains(secret))
        assertFalse(text.contains("s3cr3t"))
        val proxyLines = lines(text).filter { it.startsWith("--fingerprint-proxy=") }
        assertEquals(
            "落盘清单的代理开关只允许 scheme://host:port",
            listOf("--fingerprint-proxy=http://proxy.example.net:8080"),
            proxyLines,
        )
        assertFalse("代理行不得带 @(无 userinfo)", proxyLines.any { it.contains('@') })
    }

    @Test
    fun runtimeCredentialsAreInjectedOnlyInMemory() {
        val p = authProfile()
        val diskText = EnvSwitches.render(p, seed)
        val creds = ProxyCredentials("alice", secret)
        val runtimeText = EnvSwitches.withProxyCredentials(diskText, p.network, creds)

        val runtimeProxy = lines(runtimeText).filter { it.startsWith("--fingerprint-proxy=") }
        assertEquals(1, runtimeProxy.size)
        assertTrue(
            "运行时清单应带百分号编码后的 userinfo: $runtimeProxy",
            runtimeProxy[0].startsWith("--fingerprint-proxy=http://alice:s3cr3t-P%40ss@proxy.example.net:8080"),
        )
        // 除代理行外,其余行与落盘版本完全一致(顺序、注释、其它开关都不动)
        assertEquals(
            lines(diskText).filterNot { it.startsWith("--fingerprint-proxy=") },
            lines(runtimeText).filterNot { it.startsWith("--fingerprint-proxy=") },
        )
        // 落盘版本(不可变字符串)不受影响
        assertFalse(diskText.contains("alice"))
        assertFalse(diskText.contains("s3cr3t"))

        // 无凭据 / 空用户名 / SOCKS5(0038 不下发账密)时原样返回同一字符串
        assertSame(diskText, EnvSwitches.withProxyCredentials(diskText, p.network, null))
        val emptyUser = EnvSwitches.withProxyCredentials(diskText, p.network, ProxyCredentials("", secret))
        assertEquals(diskText, emptyUser)
        val socks = p.copy(network = p.network.copy(proxyType = "socks5", proxyHost = "10.0.0.1", proxyPort = 1080))
        val socksDisk = EnvSwitches.render(socks, seed)
        assertEquals(socksDisk, EnvSwitches.withProxyCredentials(socksDisk, socks.network, creds))
    }

    @Test
    fun redactSecretsMasksUserinfoForLogsAndDiagnostics() {
        val legacy = buildString {
            append("# env_id=$envId\n")
            append("--fingerprint-proxy=http://alice:s3cr3t-P%40ss@proxy.example.net:8080\n")
            append("--fingerprint-webrtc-policy=proxy\n")
        }
        val redacted = EnvSwitches.redactSecrets(legacy)
        assertTrue(redacted.contains("--fingerprint-proxy=http://***@proxy.example.net:8080"))
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("P%40ss"))
        // 非 URL/无 userinfo 的内容原样保留
        assertTrue(redacted.contains("--fingerprint-webrtc-policy=proxy"))
        assertEquals("--fingerprint-proxy=http://proxy.example.net:8080",
            EnvSwitches.redactSecrets("--fingerprint-proxy=http://proxy.example.net:8080"))
        assertEquals("socks5://***@1.2.3.4:1080", EnvSwitches.redactSecrets("socks5://bob@1.2.3.4:1080"))
        assertEquals(
            "a https://***@h1:443 b http://***@h2:80 c",
            EnvSwitches.redactSecrets("a https://u:p@h1:443 b http://u2:p2@h2:80 c"),
        )
        // IPv6 代理(无 userinfo)不受影响
        assertEquals(
            "--fingerprint-proxy=socks5://[2001:db8::1]:1080",
            EnvSwitches.redactSecrets("--fingerprint-proxy=socks5://[2001:db8::1]:1080"),
        )
    }

    @Test
    fun staticEnvWriterWriteNeverTouchesCredentialVault() {
        val src = sourceFile("src/main/java/com/aurora/console/env/EnvWriter.kt").readText()
        val writeBody = src
            .substringAfter("fun write(profile: FingerprintProfile): File {")
            .substringBefore("\n    /**")
        assertTrue("write() 应调用无凭据的 render(profile, seedHex)", writeBody.contains("EnvSwitches.render(profile, seedHex)"))
        for (forbidden in listOf("proxyVault", "proxyCredentials", "withProxyCredentials")) {
            assertFalse("EnvWriter.write() 不得涉及 $forbidden(凭据不落盘)", writeBody.contains(forbidden))
        }
    }

    @Test
    fun staticRenderSignatureHasNoCredentialParameter() {
        val src = sourceFile("src/main/java/com/aurora/console/env/EnvSwitches.kt").readText()
        val renderSig = src.substringAfter("fun render(").substringBefore("): String {")
        assertFalse("EnvSwitches.render(落盘用)签名不得接受 ProxyCredentials", renderSig.contains("ProxyCredentials"))
        assertFalse(renderSig.contains("credentials"))
    }

    @Test
    fun staticShellLauncherKeepsCredentialsOutOfCommandLineArgs() {
        val src = sourceFile("src/main/java/com/aurora/console/control/ShellLauncher.kt").readText()
        val launchBody = src
            .substringAfter("    fun launch(\n")
            .substringBefore("    private fun launchChrome(")
        assertTrue("launch() 应通过 withProxyCredentials 在内存里拼凭据", launchBody.contains("EnvSwitches.withProxyCredentials("))
        assertTrue(
            "commandLineArgs 必须用无凭据的 diskArgs",
            launchBody.contains("withExtraArgs(diskArgs, COMPAT_SWITCHES + extraCommandLineArgs)"),
        )
        assertFalse("commandLineArgs 不得用带凭据的 runtimeArgs", launchBody.contains("withExtraArgs(runtimeArgs"))
        assertTrue("Chrome 路径的 envSwitches 应使用 runtimeArgs", launchBody.contains("launchChrome(profile, runtimeArgs"))
    }

    /** 从当前工作目录向上找源码树(单测 cwd 可能是 console/app、console 或仓库根)。 */
    private fun sourceFile(relative: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            for (prefix in listOf("", "app/", "console/", "console/app/")) {
                val f = File(dir, prefix + relative)
                if (f.isFile) return f
            }
            dir = dir.parentFile
        }
        throw AssertionError("找不到源文件 $relative(从 ${File("").absolutePath} 向上查找)")
    }
}

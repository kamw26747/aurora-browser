package com.aurora.console.surface

import com.aurora.console.control.ShellLauncher
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * P2-2 Console 侧组件暴露面守卫(纯 JVM):
 *  - MainActivity 是唯一 exported 组件,只有 MAIN/LAUNCHER、无 data、无别的 action;
 *  - 其余组件全部 exported=false,没有 manifest receiver/provider;
 *  - MainActivity 不读入口 Intent(onCreate 里换成 ACTION_MAIN 白纸);
 *  - 启动内核一律显式组件(ShellLauncher 的 setClassName / ControlClient 的 setPackage);
 *  - 0044 广播来源校验纯函数只信内核 uid。
 */
class ConsoleSurfaceTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    private fun sourceFile(relative: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            for (prefix in listOf("", "app/", "console/", "console/app/")) {
                val f = File(dir, prefix + relative)
                if (f.exists()) return f
            }
            dir = dir.parentFile
        }
        throw AssertionError("找不到文件 $relative(从 ${File("").absolutePath} 向上查找)")
    }

    private fun parseManifest(): Element {
        val f = sourceFile("src/main/AndroidManifest.xml")
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(f).documentElement
    }

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        val out = ArrayList<Element>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            // 只看 application 直接子节点,避免把别的嵌套节点混进来
            if (e.parentNode === this) out += e
        }
        return out
    }

    private fun Element.androidAttr(name: String): String? = getAttributeNS(androidNs, name).takeIf { it.isNotEmpty() }

    private fun applicationElement(): Element {
        val apps = parseManifest().let { root ->
            val nodes = root.getElementsByTagName("application")
            (0 until nodes.length).map { nodes.item(it) as Element }
        }
        assertEquals("manifest 应只有一个 <application>", 1, apps.size)
        return apps[0]
    }

    @Test
    fun onlyMainActivityIsExportedAndItIsLauncherOnly() {
        val app = applicationElement()
        val activities = app.children("activity")
        assertEquals("Console 只应声明一个 activity", 1, activities.size)
        val main = activities[0]
        assertEquals(".MainActivity", main.androidAttr("name"))
        assertEquals("MainActivity 必须 exported(桌面入口),但仅此一个", "true", main.androidAttr("exported"))

        val filters = main.children("intent-filter")
        assertEquals("MainActivity 只挂一个 launcher intent-filter", 1, filters.size)
        assertEquals(listOf("android.intent.action.MAIN"), filters[0].children("action").map { it.androidAttr("name") })
        assertEquals(
            listOf("android.intent.category.LAUNCHER"),
            filters[0].children("category").map { it.androidAttr("name") },
        )
        assertTrue("launcher 入口不得带 data(不接受外部 URI/参数)", filters[0].children("data").isEmpty())

        // 全 manifest 里 exported="true" 只允许出现一次(MainActivity)
        val manifestText = sourceFile("src/main/AndroidManifest.xml").readText()
        assertEquals(
            "manifest 里只能有 MainActivity 一处 exported=true",
            1,
            Regex("android:exported=\"true\"").findAll(manifestText).count(),
        )
    }

    @Test
    fun allOtherComponentsAreNotExported() {
        val app = applicationElement()
        val services = app.children("service")
        assertTrue("应保留自检前台服务", services.isNotEmpty())
        for (svc in services) {
            assertEquals("service ${svc.androidAttr("name")} 必须 exported=false", "false", svc.androidAttr("exported"))
        }
        assertTrue("不应在 manifest 声明 receiver", app.children("receiver").isEmpty())
        assertTrue("不应在 manifest 声明 provider", app.children("provider").isEmpty())
    }

    @Test
    fun mainActivityIgnoresIncomingIntent() {
        val src = sourceFile("src/main/java/com/aurora/console/MainActivity.kt").readText()
        val code = src.substringAfter("class MainActivity").substringBefore("\n}\n")
        assertTrue(
            "onCreate 必须把入口 Intent 换成 ACTION_MAIN 白纸",
            code.contains("setIntent(Intent(Intent.ACTION_MAIN))"),
        )
        for (forbidden in listOf(
            "getIntent", "getStringExtra", "getParcelableExtra", "getBooleanExtra",
            "getIntExtra", "getExtras", "getData", "getAction",
            "startActivity", "startService", "putExtra", "sendBroadcast",
        )) {
            assertFalse("MainActivity 不得出现 $forbidden(不读/不转发外部入口 Intent)", code.contains(forbidden))
        }
    }

    @Test
    fun kernelLaunchPathsUseExplicitComponents() {
        val launcher = sourceFile("src/main/java/com/aurora/console/control/ShellLauncher.kt").readText()
        val setClassNameCount = Regex("setClassName\\(").findAll(launcher).count()
        assertTrue(
            "ShellLauncher 的每条启动/停止路径都应显式 setClassName(当前 $setClassNameCount 处)",
            setClassNameCount >= 5,
        )
        // ShellLauncher 不应把内核 Intent 交给隐式解析(不 setPackage/不 addCategory)
        assertFalse("ShellLauncher 不应使用隐式 setPackage 启动", launcher.contains("setPackage("))

        val client = sourceFile("src/main/java/com/aurora/console/control/ControlClient.kt").readText()
        assertTrue("ControlClient 的 Core 契约 Intent 应限定 CORE_PACKAGE", client.contains("setPackage(CORE_PACKAGE)"))
    }

    @Test
    fun broadcastSenderCheckAcceptsOnlyKernelUid() {
        assertTrue(ShellLauncher.isTrustedKernelSender(10123, 10123))
        assertFalse("别的 App uid 一律拒绝", ShellLauncher.isTrustedKernelSender(10456, 10123))
        assertFalse("拿不到发送方 uid(INVALID_UID=-1)拒绝", ShellLauncher.isTrustedKernelSender(-1, 10123))
        assertFalse("uid=0 拒绝", ShellLauncher.isTrustedKernelSender(0, 0))
        assertFalse("内核包未解析(kernelUid=null)拒绝", ShellLauncher.isTrustedKernelSender(10123, null))
    }

    @Test
    fun receiverGuardsSenderUidOnApi34Plus() {
        val src = sourceFile("src/main/java/com/aurora/console/control/ShellLauncher.kt").readText()
        val body = src.substringAfter("private fun registerChromeSwitchReceiver()").substringBefore("fun isInstalled()")
        assertTrue("API 34+ 必须校验广播来源 uid", body.contains("sentFromUid"))
        assertTrue(body.contains("isTrustedKernelSender(sentFromUid, kernelUid)"))
        assertTrue(body.contains("Build.VERSION_CODES.UPSIDE_DOWN_CAKE"))
    }
}

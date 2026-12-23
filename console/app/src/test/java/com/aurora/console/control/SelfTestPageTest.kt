package com.aurora.console.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自检页模板的静态检查:0.3.4 起内嵌 R4 探针(0036 媒体 / 0037 VideoFrame),
 * 页面必须自包含(不引外部资源)且真正发出这些读数,避免只改 CSS/文案漏掉采集。
 */
class SelfTestPageTest {
    private val page = SelfTestServer.buildPage("env_TEST123")

    @Test
    fun embedsR4Probes() {
        assertTrue(page.contains("enumerateDevices"))
        assertTrue(page.contains("getUserMedia"))
        assertTrue(page.contains("VideoFrame"))
        assertTrue(page.contains("copyTo"))
        assertTrue(page.contains("probeDevices"))
        assertTrue(page.contains("probeTracks"))
        assertTrue(page.contains("probeVideoFrame"))
        assertTrue(page.contains("mediaCounts"))
        assertTrue(page.contains("mediaTracks"))
        assertTrue(page.contains("videoFrame"))
    }

    @Test
    fun selfContainedAndEnvQuoted() {
        assertFalse(page.contains("http://"))
        assertFalse(page.contains("https://"))
        assertTrue(page.contains("\"env_TEST123\""))
        assertFalse(page.contains("__ENV__"))
    }
}

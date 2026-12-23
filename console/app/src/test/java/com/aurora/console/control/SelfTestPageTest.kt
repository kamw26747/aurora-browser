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
    fun marksEnumerationDepletedTrackAsExpected() {
        // 0.3.6: 模板把 camera/microphone 上限收敛到 0 时,枚举里没有同类设备可对比,
        // track.label 仍应是合成池名(0036),文案要说明"属预期"而不是含糊的"未匹配"。
        assertTrue(page.contains("枚举 ' + kindKey + '=0"))
        assertTrue(page.contains("属预期"))
        assertTrue(page.contains("kindCount"))
    }

    @Test
    fun selfContainedAndEnvQuoted() {
        assertFalse(page.contains("http://"))
        assertFalse(page.contains("https://"))
        assertTrue(page.contains("\"env_TEST123\""))
        assertFalse(page.contains("__ENV__"))
    }
}

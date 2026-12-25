package com.aurora.console.env

import com.aurora.console.control.ShellLauncher
import com.aurora.console.ui.newEnvId
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 安全加固:envId 严格校验(env_ + 26 位 Crockford Base32,排除 I/L/O/U)。
 *
 * envId 会被拼进 `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches`、内核 profile 目录、
 * 自检 URL 等位置,任何 `..`、`/`、`.`、大小写/长度偏差都必须在校验层被拒,
 * 非法时给出可读错误(ShellLauncher.envIdRejection / AuroraEnvPaths.envIdError)。
 */
class EnvIdValidationTest {

    private val valid = "env_01JQ8Z9K3M4N5P6Q7R8S9T0V1W"

    /** 26 位合法 Crockford Base32(不含 I/L/O/U)。 */
    private val body26 = "0123456789ABCDEFGHJKMNPQRS"

    /** 全部非法样本:路径穿越、分隔符、长度/前缀/字符集偏差。 */
    private val invalidIds: List<String> = buildList {
        // 路径穿越与路径分隔符
        add("env_../x")
        add("env_..")
        add("..")
        add("../env_$body26")
        add("/env_$body26")
        add("env_$body26/")
        add("env_${body26.dropLast(1)}/")
        add("env_$body26/../x")
        add("env_${body26.dropLast(1)}.")
        add("env_${body26.dropLast(1)}\\")
        add("env_${body26.dropLast(1)}\u0000")
        // 长度与前缀
        add("")
        add("env_")
        add("env_" + body26.dropLast(1)) // 25 位
        add("env_" + body26 + "Z") // 27 位
        add("env" + body26) // 缺下划线
        add("ENV_$body26")
        add("Env_$body26")
        add("env_$body26 ")
        add(" env_$body26")
        add("env_$body26\n")
        add("env_$body26\n\n")
        // 字符集:小写、I/L/O/U、全角
        add("env_" + body26.lowercase())
        add("env_" + body26.replace('A', 'a'))
        add("env_" + body26.replace('A', 'I'))
        add("env_" + body26.replace('A', 'L'))
        add("env_" + body26.replace('B', 'O'))
        add("env_" + body26.replace('C', 'U'))
        add("env_" + "0".repeat(25) + "０")
        add("env_" + body26.dropLast(1) + "中")
    }

    @Test
    fun validEnvIdsPass() {
        assertEquals(26, body26.length)
        assertTrue(AuroraEnvPaths.isValidEnvId("env_$body26"))
        assertTrue(AuroraEnvPaths.isValidEnvId(valid))
        assertNull(AuroraEnvPaths.envIdError(valid))
        assertNull(ShellLauncher.envIdRejection(valid))
    }

    @Test
    fun generatedEnvIdsAlwaysPass() {
        repeat(200) {
            val id = newEnvId()
            assertTrue("newEnvId 产出非法: $id", AuroraEnvPaths.isValidEnvId(id))
        }
    }

    @Test
    fun invalidEnvIdsAreAllRejectedWithReadableError() {
        for (id in invalidIds) {
            assertFalse("应拒绝: $id", AuroraEnvPaths.isValidEnvId(id))
            val err = AuroraEnvPaths.envIdError(id)
            assertNotNull("应给出可读错误: $id", err)
            assertTrue("错误信息应说明规则: $err", err!!.contains("Crockford"))
            assertNotNull("ShellLauncher 闸门应拒绝: $id", ShellLauncher.envIdRejection(id))
        }
    }

    @Test
    fun trailingNewlineDoesNotSlipThrough() {
        // Java 正则里 `$` 对"末尾单个换行"有歧义;实现改用 \A...\z,这里钉死必须拒绝。
        assertFalse(AuroraEnvPaths.isValidEnvId("$valid\n"))
        assertNotNull(AuroraEnvPaths.envIdError("$valid\n"))
    }

    @Test
    fun envDirNeverResolvesOutsideBaseForInvalidIds() {
        val base = File("/data/user/0/com.aurora.console/files")
        for (id in invalidIds) {
            assertThrows(IllegalArgumentException::class.java) {
                AuroraEnvPaths.envDir(base, id)
            }
            assertThrows(IllegalArgumentException::class.java) {
                AuroraEnvPaths.switchesFile(base, id)
            }
        }
        val ok = AuroraEnvPaths.switchesFile(base, valid)
        assertEquals(File(File(File(base, "AuroraEnvs"), valid), "aurora-env.switches").path, ok.path)
    }

    @Test
    fun errorMessageIsReadableAndSanitized() {
        val err = AuroraEnvPaths.envIdError("env_../\n\u0000" + "x".repeat(200))
        assertNotNull(err)
        val msg = err!!
        assertTrue("应说明规则: $msg", msg.contains("Crockford"))
        assertFalse("不得带出换行/控制字符", msg.contains('\n') || msg.contains('\u0000'))
        assertTrue("超长入参应被截断: ${msg.length}", msg.length < 160)
        assertTrue("空入参也要有可读说明", AuroraEnvPaths.envIdError("")!!.isNotEmpty())
    }

    @Test
    fun rejectionMessageMentionsRefusal() {
        val reason = ShellLauncher.envIdRejection("env_../x")
        assertNotNull(reason)
        assertTrue(reason!!.contains("非法 envId"))
        assertTrue(reason.contains("拒绝"))
    }
}

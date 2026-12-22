package com.aurora.console.control

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import com.aurora.console.model.FingerprintProfile

/**
 * 与 Aurora Core(Chromium fork APK)的契约骨架。
 *
 * 阶段 0(当前):通过显式 Intent 启动 Core 的浏览器 Activity,把 envId 与配置 JSON 传给 Core;
 * 阶段 1:替换为同签名 AIDL 绑定(launch / stop / listActive / version),并校验调用方签名。
 *
 * Core 侧约定(见 docs/02 §4.1、§5.2):
 *   - action  : com.aurora.core.action.LAUNCH_ENV
 *   - extras  : aurora.env_id (String), aurora.profile_json (String), aurora.config_version (Int)
 *   - 若 Core 未安装或 schema_version 高于其支持版本,这里只提示,不静默降级。
 */
class ControlClient(
    private val context: Context,
    private val shell: ShellLauncher = ShellLauncher(context),
) {

    companion object {
        const val CORE_PACKAGE = "com.aurora.core"
        const val ACTION_LAUNCH_ENV = "com.aurora.core.action.LAUNCH_ENV"
        const val EXTRA_ENV_ID = "aurora.env_id"
        const val EXTRA_PROFILE_JSON = "aurora.profile_json"
        const val EXTRA_CONFIG_VERSION = "aurora.config_version"
    }

    fun isCoreInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(CORE_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** 内核包(content_shell_apk,M1 形态)是否已安装。 */
    fun isShellInstalled(): Boolean = shell.isInstalled()

    /** 0034:内核是否支持并行环境槽(装了 0034+ 内核包才有 AuroraEnv*Activity)。 */
    fun supportsParallelSlots(): Boolean = shell.isInstalled() && shell.supportsEnvSlots()

    /** 0034:停止某个环境(按 profile.slot 只结束该槽,另一个槽继续存活)。 */
    fun stop(profile: FingerprintProfile): Boolean {
        if (!isShellInstalled()) return false
        if (!supportsParallelSlots()) {
            Toast.makeText(
                context,
                "当前内核包不支持单独停止环境,请升级 Aurora Core 内核",
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        return shell.stopSlot(profile.slot)
    }

    /** Core 契约或 M1 启动桥至少有一条可用。 */
    fun canLaunch(): Boolean = isCoreInstalled() || shell.isInstalled()

    fun launch(profile: FingerprintProfile): Boolean {
        if (!isCoreInstalled()) {
            // M1:Core 壳尚未落地,直接启 content_shell_apk 并把清单开关作为
            // commandLineArgs 注入(等价 am start --esa,手机无需 adb)。
            if (shell.isInstalled()) return shell.launch(profile)
            Toast.makeText(context, "未安装 Aurora Core,也未安装内核包", Toast.LENGTH_SHORT).show()
            return false
        }
        val intent = Intent(ACTION_LAUNCH_ENV).apply {
            setPackage(CORE_PACKAGE)
            putExtra(EXTRA_ENV_ID, profile.envId)
            putExtra(EXTRA_PROFILE_JSON, profile.toJson().toString())
            putExtra(EXTRA_CONFIG_VERSION, profile.schemaVersion)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            Toast.makeText(context, "无法启动内核:${it.message}", Toast.LENGTH_LONG).show()
            false
        }
    }
}

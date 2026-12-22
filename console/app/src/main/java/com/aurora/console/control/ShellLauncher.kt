package com.aurora.console.control

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.aurora.console.env.EnvWriter
import com.aurora.console.model.FingerprintProfile

/**
 * M1 启动桥:直接启动内核 APK 的 `ContentShellActivity`,并把环境清单里的开关作为
 * `commandLineArgs` 注入 —— 等价于 `tools/regression/README.md` 里那条 `am start --esa`
 * 命令,但不需要 adb/root,手机装上 Console 与内核包即可按环境启动。
 *
 * 与 Chromium 162 `content_shell_apk` 的契约(见 content/shell/android/shell_apk):
 *   - 组件:`org.chromium.content_shell_apk/.ContentShellActivity`(`exported=true`,有 VIEW
 *     intent-filter,支持 http/https data)
 *   - extra `commandLineArgs`:`String[]`,在 `onCreate` 里喂给
 *     `CommandLine.getInstance().appendSwitchesAndArguments(...)`;每个元素按
 *     `--name=value` / `--name` 解析,**值里的空格与逗号原样保留**(不像 shell 需要转义)
 *   - 打开地址走 Intent data;不传则用 [DEFAULT_URL]
 *   - `launchMode=singleTask`:复用旧任务时 `onNewIntent` 只记日志、不会重读命令行参数
 *     (`if (!CommandLine.isInitialized())` 保护,进程内只初始化一次)。所以启动前先
 *     best-effort `killBackgroundProcesses` 杀掉内核后台进程,并用 `NEW_TASK|CLEAR_TASK`
 *     重建任务;若内核正在前台杀不掉,会提示先退出再启动,而不是假装切换成功。
 *
 * R2(内核补丁 0030)起同时传 `aurora.envId` + `aurora.envSwitches`(与 `commandLineArgs` 同值的
 * `String[]`):新内核在 `ContentShellActivity` 里把清单写到**内核自己**的
 * `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches` 并追加
 * `--user-data-dir=<envId>/profile`,实现每环境独立持久 Profile(旧内核忽略未知 extra,
 * 仍走 `commandLineArgs` 的 M1 行为)。清单文本仍由 Console 的 `EnvWriter` 先写一份(便于
 * 诊断与 ProfileStore.save 的一致性),内核侧按 extra 落地自己的副本。
 *
 * 正式 Core 壳(M2:同签名 AIDL、多 Profile 并行、`aurora-env.switches` 经 StoragePartition
 * 路径生效)不走这里 —— 这条桥用于 `content_shell_apk` 验证/过渡形态。
 */
class ShellLauncher(
    private val context: Context,
    private val envWriter: EnvWriter = EnvWriter(context),
) {

    companion object {
        const val SHELL_PACKAGE = "org.chromium.content_shell_apk"
        const val SHELL_ACTIVITY = "org.chromium.content_shell_apk.ContentShellActivity"
        const val EXTRA_COMMAND_LINE_ARGS = "commandLineArgs"
        /** 0030 契约:环境 ID(内核用它建 `<filesDir>/AuroraEnvs/<envId>/profile`)。 */
        const val EXTRA_ENV_ID = "aurora.envId"
        /** 0030 契约:环境开关清单的 `String[]`(与 [EXTRA_COMMAND_LINE_ARGS] 同格式)。 */
        const val EXTRA_ENV_SWITCHES = "aurora.envSwitches"
        const val DEFAULT_URL = "about:blank"

        /**
         * 把 `aurora-env.switches` 文本解析成 `commandLineArgs` 数组(纯函数,可 JVM 单测)。
         *
         * 规则与内核 `aurora_env_switches.cc` 的读取一致:逐行、`#` 开头为注释、空行跳过;
         * 这里只做 trim + 过滤,不改写值(值里的逗号/空格/`=` 都要原样带给内核)。
         */
        fun switchesToArgs(content: String): Array<String> =
            content.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
                .toTypedArray()
    }

    fun isInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(SHELL_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /**
     * 用 [profile] 的环境清单启动内核([url] 省略时打开 [DEFAULT_URL],Content Shell 自带地址栏)。
     * 失败时已 Toast 说明原因并返回 false。
     */
    fun launch(profile: FingerprintProfile, url: String? = null): Boolean {
        if (!isInstalled()) {
            toast("未安装内核包 $SHELL_PACKAGE")
            return false
        }
        val switchesFile = try {
            envWriter.write(profile)
        } catch (e: Exception) {
            toast("写环境清单失败:${e.message}")
            return false
        }
        val args = switchesToArgs(switchesFile.readText(Charsets.UTF_8))
        if (args.isEmpty()) {
            toast("环境清单为空:${switchesFile.absolutePath}")
            return false
        }
        // singleTask + 进程内 CommandLine 只初始化一次:必须先让内核进程退出,参数才会重读。
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val killed = runCatching { activityManager?.killBackgroundProcesses(SHELL_PACKAGE) }.isSuccess
        if (!killed) {
            toast("无法结束内核进程,请先退出 Content Shell 再启动")
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setClassName(SHELL_PACKAGE, SHELL_ACTIVITY)
            data = Uri.parse(url?.takeIf { it.isNotBlank() } ?: DEFAULT_URL)
            // 旧内核只读 commandLineArgs(M1);0030 内核读 aurora.* 并把清单落到自己的
            // filesDir + 用 --user-data-dir 指向每环境 profile。
            putExtra(EXTRA_COMMAND_LINE_ARGS, args)
            putExtra(EXTRA_ENV_ID, profile.envId)
            putExtra(EXTRA_ENV_SWITCHES, args)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            toast("无法启动内核:${it.message}")
            false
        }
    }

    private fun toast(text: String) =
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

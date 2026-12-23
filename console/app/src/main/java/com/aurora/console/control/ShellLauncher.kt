package com.aurora.console.control

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
 * R3(内核补丁 0034)起支持**并行环境槽**:内核 manifest 多了
 * `AuroraEnv0Activity` / `AuroraEnv1Activity`,分别是独立进程 `:env0` / `:env1`、独立任务
 * 卡片;每个槽可同时存活一个环境(独立 CommandLine/Profile/清单)。Console 侧:
 *   - 能力探测 [supportsEnvSlots](查 `AuroraEnv0Activity` 是否存在),旧内核自动回退老路径;
 *   - 环境带 `slot`(0/1),启动时显式组件启对应槽;
 *   - 同槽是别的环境时,先发 [ACTION_STOP_ENV] 结束该槽进程(换环境必须换进程),稍候再启;
 *   - 停止环境 = 发 [ACTION_STOP_ENV],只结束该槽,不影响另一槽。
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
        /** 0034 契约:并行环境槽 Activity 类名前缀/后缀(`AuroraEnv0Activity` / `AuroraEnv1Activity`)。 */
        const val ENV_ACTIVITY_PREFIX = "org.chromium.content_shell_apk.AuroraEnv"
        const val ENV_ACTIVITY_SUFFIX = "Activity"
        /** 0034 契约:内核"停止环境"动作(只结束目标槽的进程)。 */
        const val ACTION_STOP_ENV = "org.aurora.action.STOP_ENV"
        /** 0035 契约:槽 1 独立 privileged 子进程服务类名(41 补丁内核包的组件标记)。 */
        const val SLOT1_PRIVILEGED_SERVICE = "org.chromium.content_shell_apk.AuroraEnv1PrivilegedProcessService0"
        /** 0036 新增开关名(编译进内核 lib,用于识别含 R4 补丁的内核包)。 */
        const val R4_MARKER = "fingerprint-media-audio-output-count"
        /**
         * R4 自测启动的附加命令行开关(content_shell 是测试壳,真机上不接原生摄像头/麦克风,
         * 真实 getUserMedia 直接返回 NotSupportedError;加这两个开关用内核 fake 媒体设备,
         * 才能拿到轨道验证 0036 的 track.label 伪装与设备计数收敛)。只走
         * `commandLineArgs`,不写进 `aurora.envSwitches`(清单白名单会丢弃它们,也不留脏)。
         */
        val SELFTEST_MEDIA_SWITCHES = arrayOf(
            "--use-fake-device-for-media-stream",
            "--use-fake-ui-for-media-stream",
        )
        /**
         * 补齐 content_shell 相对真机 Chrome 缺的两个默认特性(不写进 `aurora.envSwitches`:
         * 清单白名单会丢弃它们,它们也不是环境参数,而是宿主壳的默认行为):
         *  - `AndroidHandlePdfInIframe`:Android 上让 `navigator.pdfViewerEnabled=true`、
         *    `navigator.plugins` 5 项("PDF Viewer" 等)、`navigator.mimeTypes` 2 项
         *    (`application/pdf`,`text/pdf`),与真机 Chrome Android 一致;不开时三者
         *    全为空/false,被第三方检测(creepjs 等)判成无头信号。
         *  - `WebShare`:暴露 `navigator.share`/`canShare`(真机 Chrome Android 有),
         *    不开时 `'share' in navigator` 为 false,同样计入 like-headless。
         * 只走 `commandLineArgs`(进程 CommandLine 全局生效),envSwitches 保持纯环境清单。
         */
        val COMPAT_SWITCHES = arrayOf(
            "--enable-features=AndroidHandlePdfInIframe",
            "--enable-blink-features=WebShare",
        )
        private const val KEY_R4_STAMP = "r4_probe_stamp"
        private const val KEY_R4_SUPPORTED = "r4_probe_supported"
        /** 并行槽数量(与内核 manifest 的 AuroraEnv*Activity 数量一致)。 */
        const val MAX_SLOTS = 2
        /** 同槽换环境:发停止动作后等内核进程退出的时间。 */
        const val SLOT_SWITCH_DELAY_MS = 400L
        /** 同槽换环境:停止后第一次启动可能撞上"临时拉起的停止进程"而被吃掉,补发一次启动。 */
        const val SLOT_CONFIRM_DELAY_MS = 1200L
        const val DEFAULT_URL = "about:blank"

        private const val SLOT_PREFS = "aurora_console_slots"

        /** 槽位归一化到 `0..MAX_SLOTS-1`。 */
        fun clampSlot(slot: Int): Int = slot.coerceIn(0, MAX_SLOTS - 1)

        /** 槽位对应的内核 Activity 类名(`org.chromium.content_shell_apk.AuroraEnv<slot>Activity`)。 */
        fun envActivityClass(slot: Int): String =
            "$ENV_ACTIVITY_PREFIX${clampSlot(slot)}$ENV_ACTIVITY_SUFFIX"

        /**
         * 把 `aurora-env.switches` 文本解析成 `commandLineArgs` 数组(纯函数,可 JVM 单测)。
         *
         * 规则与内核 `aurora_env_switches.cc` 的读取一致:逐行、`#` 开头为注释、空行跳过;
         * 这里只做 trim + 过滤,不改写值(值里的逗号/空格/`=` 都要原样带给内核)。
         */
        fun withExtraArgs(envSwitches: Array<String>, extra: Array<String>): Array<String> =
            if (extra.isEmpty()) envSwitches else envSwitches + extra

        fun switchesToArgs(content: String): Array<String> =
            content.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
                .toTypedArray()
    }

    private val slotPrefs by lazy {
        context.getSharedPreferences(SLOT_PREFS, Context.MODE_PRIVATE)
    }

    fun isInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(SHELL_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** 0034:已安装的内核是否带并行环境槽(存在 `AuroraEnv0Activity`)。 */
    fun supportsEnvSlots(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getActivityInfo(
            ComponentName(SHELL_PACKAGE, envActivityClass(0)),
            0,
        )
        true
    }.getOrDefault(false)

    /** 0035:内核是否带槽 1 独立子进程服务。 */
    fun supportsSlot1Services(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getServiceInfo(
            ComponentName(SHELL_PACKAGE, SLOT1_PRIVILEGED_SERVICE),
            0,
        )
        true
    }.getOrDefault(false)

    /**
     * 0036~0038(R4)内核能力:manifest 组件在 0034/0035 就有,区分不出 38 vs 40 补丁包,
     * 所以按 APK 内的开关字面量 `fingerprint-media-audio-output-count`(0036 新增,编译进
     * libcontent_shell_content_view.so)做版本闸门;结果按 APK 更新时间+大小缓存,只在换包后扫一次。
     */
    fun supportsR4Features(): Boolean {
        if (!isInstalled() || !supportsEnvSlots() || !supportsSlot1Services()) return false
        return runCatching {
            @Suppress("DEPRECATION")
            val pkg = context.packageManager.getPackageInfo(SHELL_PACKAGE, 0)
            val sourceDir = pkg.applicationInfo?.sourceDir ?: return false
            val stamp = "${pkg.lastUpdateTime}:${java.io.File(sourceDir).length()}"
            val prefs = slotPrefs
            if (prefs.getString(KEY_R4_STAMP, null) == stamp) {
                return prefs.getBoolean(KEY_R4_SUPPORTED, false)
            }
            val found = apkContainsMarker(sourceDir, R4_MARKER.toByteArray(Charsets.US_ASCII))
            prefs.edit().putString(KEY_R4_STAMP, stamp).putBoolean(KEY_R4_SUPPORTED, found).apply()
            found
        }.getOrDefault(false)
    }

    /** 流式扫描 APK 里的 .so/.dex 是否含指定字节串(不整包读入内存)。 */
    private fun apkContainsMarker(apkPath: String, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return false
        java.util.zip.ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            val buf = ByteArray(1 shl 20)
            val carry = ByteArray(needle.size - 1)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (!name.endsWith(".so") && !name.endsWith(".dex")) continue
                zip.getInputStream(entry).use { input ->
                    var carryLen = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        // 先查跨块边界:carry + buf 前缀
                        if (carryLen > 0 && n >= 0) {
                            val joined = ByteArray(carryLen + minOf(n, needle.size - 1))
                            System.arraycopy(carry, 0, joined, 0, carryLen)
                            System.arraycopy(buf, 0, joined, carryLen, joined.size - carryLen)
                            if (indexOf(joined, needle) >= 0) return true
                        }
                        if (indexOf(buf, needle, n) >= 0) return true
                        // 保留块尾 needle.size-1 字节,处理跨块匹配
                        val keep = minOf(needle.size - 1, n)
                        System.arraycopy(buf, n - keep, carry, 0, keep)
                        carryLen = keep
                    }
                }
            }
        }
        return false
    }

    /** 在 data[0..len) 中查找 needle 的下标;找不到返回 -1。 */
    private fun indexOf(data: ByteArray, needle: ByteArray, len: Int = data.size): Int {
        val last = len - needle.size
        if (last < 0) return -1
        outer@ for (i in 0..last) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /** 某个槽当前记录的环境 ID(最近一次成功启动进该槽的 envId),没有则 null。 */
    fun slotOwner(slot: Int): String? =
        slotPrefs.getString("owner_${clampSlot(slot)}", null)

    /**
     * 用 [profile] 的环境清单启动内核([url] 省略时打开 [DEFAULT_URL],Content Shell 自带地址栏)。
     * 支持并行槽的内核按 `profile.slot` 启对应槽(不影响另一槽);旧内核回退单环境路径。
     * 失败时已 Toast 说明原因并返回 false。
     */
    fun launch(
        profile: FingerprintProfile,
        url: String? = null,
        extraCommandLineArgs: Array<String> = emptyArray(),
    ): Boolean {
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
        // 附加开关只给 commandLineArgs(进程 CommandLine 全局生效),envSwitches 保持
        // 纯环境清单:内核写文件/白名单过滤都不受自测/兼容开关影响。
        val commandLineArgs = withExtraArgs(args, COMPAT_SWITCHES + extraCommandLineArgs)
        if (supportsEnvSlots()) {
            return launchInSlot(
                profile, commandLineArgs, args, url,
                // 带附加命令行开关(自测)必须重新起进程:同槽同环境复用只 onNewIntent
                // 重载 URL,内核进程里的 CommandLine 不会重读,fake 开关会静默失效。
                forceRestart = extraCommandLineArgs.isNotEmpty(),
            )
        }
        return launchLegacy(profile, commandLineArgs, args, url)
    }

    /**
     * 0034:在环境槽里启动。同槽若是别的环境,先结束该槽进程(换环境必须换进程),稍候再启;
     * 同槽同环境直接 NEW_TASK 复用(singleTask → onNewIntent 加载 URL)。
     */
    private fun launchInSlot(
        profile: FingerprintProfile,
        commandLineArgs: Array<String>,
        envSwitches: Array<String>,
        url: String?,
        forceRestart: Boolean = false,
    ): Boolean {
        val slot = clampSlot(profile.slot)
        val owner = slotOwner(slot)
        if (!forceRestart && owner == profile.envId) {
            // 同槽同环境:直接复用(singleTask → onNewIntent 只重新加载 URL)。
            return startSlotActivity(slot, profile, commandLineArgs, envSwitches, url)
        }
        // 同槽换环境,或 owner 未知(Console 数据被清 / 首次启动但该槽可能残留旧内核进程):
        // 都先显式发停止动作再延迟启动 —— 残留进程若带别的 envId,内核的"换环境结束进程"
        // 逻辑会把第一次启动吃掉,表现为点启动后任务黑屏/空包。
        run {
            sendStopToSlot(slot)
            slotPrefs.edit().remove("owner_$slot").apply()
            val handler = Handler(Looper.getMainLooper())
            handler.postDelayed(
                { startSlotActivity(slot, profile, commandLineArgs, envSwitches, url) },
                SLOT_SWITCH_DELAY_MS,
            )
            // 真机上若该槽的旧进程其实已被系统回收,STOP_ENV 会临时拉起一个空进程再自杀,
            // 第一次启动可能正好落在这个过渡进程上(内核按"换环境"把进程结束掉,新环境没起来,
            // 表现为任务黑屏/空包)。补发一次启动:若第一次已成功,同 envId 的 onNewIntent
            // 只是重新加载同一个自检页;若第一次被吃掉,这次会在全新进程里真正拉起环境。
            handler.postDelayed(
                { startSlotActivity(slot, profile, commandLineArgs, envSwitches, url) },
                SLOT_SWITCH_DELAY_MS + SLOT_CONFIRM_DELAY_MS,
            )
            return true
        }
    }

    private fun startSlotActivity(
        slot: Int,
        profile: FingerprintProfile,
        commandLineArgs: Array<String>,
        envSwitches: Array<String>,
        url: String?,
    ): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setClassName(SHELL_PACKAGE, envActivityClass(slot))
            data = Uri.parse(url?.takeIf { it.isNotBlank() } ?: DEFAULT_URL)
            putExtra(EXTRA_COMMAND_LINE_ARGS, commandLineArgs)
            putExtra(EXTRA_ENV_ID, profile.envId)
            putExtra(EXTRA_ENV_SWITCHES, envSwitches)
            // 只用 NEW_TASK(不 CLEAR_TASK):多槽各占一个任务卡片,清任务会误伤别的槽。
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            slotPrefs.edit().putString("owner_$slot", profile.envId).apply()
            true
        }.getOrElse {
            toast("无法启动内核:${it.message}")
            false
        }
    }

    /** 0034:结束某个环境槽的内核进程(只影响该槽,另一个槽继续存活)。 */
    fun stopSlot(slot: Int): Boolean {
        if (!isInstalled()) {
            toast("未安装内核包 $SHELL_PACKAGE")
            return false
        }
        val s = clampSlot(slot)
        val ok = sendStopToSlot(s)
        slotPrefs.edit().remove("owner_$s").apply()
        return ok
    }

    private fun sendStopToSlot(slot: Int): Boolean {
        val intent = Intent(ACTION_STOP_ENV).apply {
            setClassName(SHELL_PACKAGE, envActivityClass(slot))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** 旧内核(无并行槽):先杀内核后台进程再重建任务,保证命令行参数被重新读取。 */
    private fun launchLegacy(
        profile: FingerprintProfile,
        commandLineArgs: Array<String>,
        envSwitches: Array<String>,
        url: String?,
    ): Boolean {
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
            putExtra(EXTRA_COMMAND_LINE_ARGS, commandLineArgs)
            putExtra(EXTRA_ENV_ID, profile.envId)
            putExtra(EXTRA_ENV_SWITCHES, envSwitches)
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

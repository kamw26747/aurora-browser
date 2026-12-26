package com.aurora.console.control

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.aurora.console.env.AuroraEnvPaths
import com.aurora.console.env.EnvSwitches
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
 *
 * M2a(内核补丁 0040~0043)起支持 **Aurora Chrome**(`chrome_public_apk`,包名
 * `com.polydact.browser`(0059 起;main 双包期仍为 `org.chromium.chrome`),入口
 * `ChromeTabbedActivity`,main 主线形态):
 *   - 只认带 Aurora 标记(`AuroraChrome` 字符串在 classes*.dex)的 Chrome 包,系统自带
 *     Chrome 不会被当成内核;检测到 Aurora Chrome 时优先于 Content Shell(回退形态);
 *   - 启动契约与 Shell 一致:`aurora.envId` + `aurora.envSwitches`(内核 0040 自己写
 *     `<filesDir>/AuroraEnvs/<envId>/aurora-env.switches` + `--user-data-dir=<envId>/profile`
 *     + `--disable-fre`);`commandLineArgs` 只放一次性开关(假媒体等,0043 兼容),
 *     指纹清单只走 `aurora.envSwitches`;
 *   - Chrome 原生自带 PDF 查看器(0042 编译期开启)与 WebShare,不再追加 Shell 的
 *     [COMPAT_SWITCHES];
 *   - M2a 为**单槽**:一个 Chrome 进程只承载一个环境 Profile。换环境前先
 *     `killBackgroundProcesses("com.polydact.browser")`,延迟 [CHROME_SWITCH_DELAY_MS]
 *     等旧进程退出后再用新 envId 启动;同 envId 直接复用进程(Chrome 会开新标签)。
 *     若旧进程杀不掉(前台服务等),内核 0040 的换环境守卫会 Toast + 杀进程,
 *     再次点启动即可;双槽并行(M2b)后续补。
 */
class ShellLauncher(
    private val context: Context,
    private val envWriter: EnvWriter = EnvWriter(context),
) {

    companion object {
        private const val TAG = "AuroraConsole"
        const val SHELL_PACKAGE = "org.chromium.content_shell_apk"
        const val SHELL_ACTIVITY = "org.chromium.content_shell_apk.ContentShellActivity"
        const val EXTRA_COMMAND_LINE_ARGS = "commandLineArgs"
        /** 0030 契约:环境 ID(内核用它建 `<filesDir>/AuroraEnvs/<envId>/profile`)。 */
        const val EXTRA_ENV_ID = "aurora.envId"
        /** 0030 契约:环境开关清单的 `String[]`(与 [EXTRA_COMMAND_LINE_ARGS] 同格式)。 */
        const val EXTRA_ENV_SWITCHES = "aurora.envSwitches"
        /** M2a/0059 契约:Aurora Chrome 包名(0059 起 `com.polydact.browser`) / 入口 Activity。 */
        const val CHROME_PACKAGE = "com.polydact.browser"
        const val CHROME_ACTIVITY = "org.chromium.chrome.browser.ChromeTabbedActivity"
        /**
         * 0040/0043 编译进 Chrome APK `classes*.dex` 的日志标记,用来识别"带 Aurora 补丁的
         * Chrome"而不是系统自带 Chrome(main 双包期为同名包 `org.chromium.chrome`;0059 起新包名)。
         */
        const val CHROME_AURORA_MARKER = "AuroraChrome"
        /** Chrome 单进程换环境:首次启动 Intent 与 STOP_ENV 后等待的延迟。 */
        const val CHROME_SWITCH_DELAY_MS = 600L
        /** 0044:内核守卫杀旧进程并广播后,Console 延迟冷启新环境的延迟(等任务切回前台)。 */
        const val CHROME_RELAUNCH_DELAY_MS = 700L
        /** 0044 内核广播:换 envId 时旧进程即将被杀,通知 Console 自动重冷启(extra = 新 envId)。 */
        const val ACTION_ENV_SWITCH_KILLED = "org.aurora.action.ENV_SWITCH_KILLED"
        private const val KEY_CHROME_STAMP = "chrome_aurora_stamp"
        private const val KEY_CHROME_SUPPORTED = "chrome_aurora_supported"
        private const val KEY_CHROME_OWNER = "chrome_owner"
        /** 0034 契约:并行环境槽 Activity 类名前缀/后缀(`AuroraEnv0Activity` / `AuroraEnv1Activity`)。 */
        const val ENV_ACTIVITY_PREFIX = "org.chromium.content_shell_apk.AuroraEnv"
        const val ENV_ACTIVITY_SUFFIX = "Activity"
        /** 0034/0044 契约:内核"停止环境"动作(Shell 结束槽进程;Chrome 结束当前进程)。 */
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
         * 启动入口的 envId 闸门(纯函数,可 JVM 单测):合法返回 null;
         * 非法返回给用户看的可读拒绝原因(入参经净化,不带出控制字符/超长串)。
         */
        fun envIdRejection(envId: String): String? =
            AuroraEnvPaths.envIdError(envId)?.let { "$it,已拒绝启动" }

        /**
         * P2-2:0044 广播来源校验(纯函数,可 JVM 单测)。只接受来自已安装内核包 uid 的广播:
         * senderUid 必须为正(非 INVALID_UID/-1)、kernelUid 已解析且二者相等。
         */
        fun isTrustedKernelSender(senderUid: Int, kernelUid: Int?): Boolean =
            senderUid > 0 && kernelUid != null && senderUid == kernelUid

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

    /** 待切换的 Chrome 环境请求:0044 内核守卫广播到达时据此延迟冷启。 */
    private data class PendingChromeSwitch(
        val envId: String,
        val envSwitches: Array<String>,
        val extraArgs: Array<String>,
        val url: String?,
    )

    @Volatile
    private var pendingChromeSwitch: PendingChromeSwitch? = null

    init {
        registerChromeSwitchReceiver()
    }

    /**
     * 0044:接收内核换环境守卫广播(旧进程收到不同 envId Intent → 广播后自杀)。
     * 动态注册 + RECEIVER_EXPORTED(内核包是另一个 uid);只有匹配到本机发起的切换
     * 请求才补发一次冷启,不会重复启动(旧进程已死时才广播)。
     */
    private fun registerChromeSwitchReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != ACTION_ENV_SWITCH_KILLED) return
                // P2-2:动态注册的 RECEIVER_EXPORTED 对本机任意 App 可见,谁都可能伪造
                // ENV_SWITCH_KILLED 触发补发启动。API 34+ 用 getSentFromUid() 只认内核包 uid。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val kernelUid = runCatching {
                        @Suppress("DEPRECATION")
                        (c ?: context).packageManager.getPackageInfo(CHROME_PACKAGE, 0).applicationInfo?.uid
                    }.getOrNull()
                    if (!isTrustedKernelSender(sentFromUid, kernelUid)) return
                }
                val envId = intent.getStringExtra(EXTRA_ENV_ID) ?: return
                val pending = pendingChromeSwitch ?: return
                if (pending.envId != envId) return
                pendingChromeSwitch = null
                Handler(Looper.getMainLooper()).postDelayed(
                    { startChrome(buildChromeIntent(pending), pending.envId) },
                    CHROME_RELAUNCH_DELAY_MS,
                )
            }
        }
        val app = context.applicationContext
        val filter = IntentFilter(ACTION_ENV_SWITCH_KILLED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
        }
    }

    fun isInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(SHELL_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** Aurora Chrome 包是否已安装(包存在且 `ChromeTabbedActivity` 可解析)。 */
    fun isChromeInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(CHROME_PACKAGE, 0)
        @Suppress("DEPRECATION")
        context.packageManager.getActivityInfo(ComponentName(CHROME_PACKAGE, CHROME_ACTIVITY), 0)
        true
    }.getOrDefault(false)

    /**
     * 已安装的 `com.polydact.browser` 是否是 Aurora 的 chrome 内核(而不是系统自带 Chrome):
     * 扫描 APK `classes*.dex` 是否含 0040/0043 的日志标记 [CHROME_AURORA_MARKER];结果按
     * APK 更新时间+大小缓存,只在换包后扫一次(dex 约十几 MB,远小于 libchrome.so)。
     */
    fun isAuroraChrome(): Boolean {
        if (!isChromeInstalled()) return false
        return runCatching {
            @Suppress("DEPRECATION")
            val pkg = context.packageManager.getPackageInfo(CHROME_PACKAGE, 0)
            val sourceDir = pkg.applicationInfo?.sourceDir ?: return false
            val stamp = "${pkg.lastUpdateTime}:${java.io.File(sourceDir).length()}"
            val prefs = slotPrefs
            if (prefs.getString(KEY_CHROME_STAMP, null) == stamp) {
                return prefs.getBoolean(KEY_CHROME_SUPPORTED, false)
            }
            val found = apkContainsMarker(
                sourceDir,
                CHROME_AURORA_MARKER.toByteArray(Charsets.US_ASCII),
                arrayOf(".dex"),
            )
            prefs.edit().putString(KEY_CHROME_STAMP, stamp).putBoolean(KEY_CHROME_SUPPORTED, found).apply()
            found
        }.getOrDefault(false)
    }

    /** 当前生效的内核名(Aurora Chrome 优先于 Content Shell;都没有则"未安装")。 */
    fun kernelName(): String = when {
        isAuroraChrome() -> "Aurora Chrome"
        isInstalled() -> "Content Shell"
        else -> "未安装"
    }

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
        // Aurora Chrome 起点即 45 补丁(含 R4 的 0036~0038 通用层补丁),不再扫 260MB lib;
        // 仅 Shell 旧内核需要按开关字面量区分 38 vs 40 补丁。
        if (isAuroraChrome()) return true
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

    /** 流式扫描 APK 里的指定后缀条目是否含指定字节串(不整包读入内存)。 */
    private fun apkContainsMarker(
        apkPath: String,
        needle: ByteArray,
        extensions: Array<String> = arrayOf(".so", ".dex"),
    ): Boolean {
        if (needle.isEmpty()) return false
        java.util.zip.ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            val buf = ByteArray(1 shl 20)
            val carry = ByteArray(needle.size - 1)
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (extensions.none { name.endsWith(it) }) continue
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
     * 用 [profile] 的环境清单启动内核([url] 省略时打开 [DEFAULT_URL] 由内核地址栏/空白页接手)。
     *
     * 生效内核:检测到带 Aurora 标记的 Chrome 包时走 [launchChrome](M2a 单槽);否则走
     * Content Shell(支持并行槽的内核按 `profile.slot` 启对应槽;旧内核回退单环境路径)。
     * 失败时已 Toast 说明原因并返回 false。
     */
    fun launch(
        profile: FingerprintProfile,
        url: String? = null,
        extraCommandLineArgs: Array<String> = emptyArray(),
    ): Boolean {
        // envId 是路径片段(<filesDir>/AuroraEnvs/<envId>/...),也是内核 profile 目录名:
        // 任何来源(手改 JSON、Intent extra、旧数据)的 envId 都在这里统一闸一次,
        // 非法直接拒绝并给出可读原因,绝不进入文件路径拼接。
        envIdRejection(profile.envId)?.let { reason ->
            fail("envid_rejected: $reason")
            return false
        }
        val useChrome = isAuroraChrome()
        if (!useChrome && !isInstalled()) {
            fail("core_not_installed: 未安装内核包 $CHROME_PACKAGE 或 $SHELL_PACKAGE")
            return false
        }
        val switchesFile = try {
            envWriter.write(profile)
        } catch (e: Exception) {
            fail("write_switches_failed: envId=${profile.envId}: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        val diskText = switchesFile.readText(Charsets.UTF_8)
        val diskArgs = switchesToArgs(diskText)
        if (diskArgs.isEmpty()) {
            fail("empty_switches: ${switchesFile.absolutePath} bytes=${switchesFile.length()} envId=${profile.envId}")
            return false
        }
        // P2-3:磁盘清单(diskArgs)不含代理账密;凭据只从 Keystore 解出、仅拼进内存里的
        // 运行时参数(runtimeArgs → aurora.envSwitches extra),不进 commandLineArgs、不落盘、
        // 不进日志/诊断。
        val runtimeArgs = switchesToArgs(
            EnvSwitches.withProxyCredentials(
                diskText,
                profile.network,
                envWriter.proxyCredentials(profile.envId),
            ),
        )
        if (useChrome) {
            // Chrome 形态(0040/0042/0043):指纹清单只走 aurora.envSwitches(内核写自己的
            // 副本并 --user-data-dir);commandLineArgs 只放一次性开关(假媒体等);
            // 不追加 COMPAT_SWITCHES —— PDF 查看器由 0042 编译期开启,WebShare 原生具备。
            return launchChrome(profile, runtimeArgs, extraCommandLineArgs, url)
        }
        // 附加开关只给 commandLineArgs(进程 CommandLine 全局生效),envSwitches 保持
        // 纯环境清单(加运行时代理凭据):内核写文件/白名单过滤都不受自测/兼容开关影响。
        // commandLineArgs 用无凭据的 diskArgs,凭据只走 runtimeArgs。
        val commandLineArgs = withExtraArgs(diskArgs, COMPAT_SWITCHES + extraCommandLineArgs)
        if (supportsEnvSlots()) {
            return launchInSlot(
                profile, commandLineArgs, runtimeArgs, url,
                // 带附加命令行开关(自测)必须重新起进程:同槽同环境复用只 onNewIntent
                // 重载 URL,内核进程里的 CommandLine 不会重读,fake 开关会静默失效。
                forceRestart = extraCommandLineArgs.isNotEmpty(),
            )
        }
        return launchLegacy(profile, commandLineArgs, runtimeArgs, url)
    }

    /**
     * M2a:Aurora Chrome 单槽启动(配合内核 0040/0043/0044)。
     *
     * Chrome 一个进程只承载一个环境 Profile(0040 的 `sAuroraEnvApplied` 进程内只应用一次),
     * 而 Android 14+ 起 `killBackgroundProcesses` 只能杀调用方自己的进程(Console 无法先杀
     * 旧 Chrome)。因此:
     *   - 同 envId 且无一次性开关 → 直接 VIEW Intent 复用进程(Chrome 会开新标签加载 URL);
     *   - 同 envId 带一次性开关(假媒体自测,CommandLine 进程内不重读)→ 先发
     *     [ACTION_STOP_ENV] 请内核结束进程,延迟 [CHROME_SWITCH_DELAY_MS] 冷启;
     *   - 换环境 / 首次(可能残留旧进程):记录待切换请求并发送新 envId Intent;旧进程仍在时
     *     内核 0044 守卫广播 [ACTION_ENV_SWITCH_KILLED] 后自杀,接收器延迟
     *     [CHROME_RELAUNCH_DELAY_MS] 冷启;旧进程已退出时这次直接冷启成功、无广播、不重复启动。
     */
    private fun launchChrome(
        profile: FingerprintProfile,
        envSwitches: Array<String>,
        extraCommandLineArgs: Array<String>,
        url: String?,
    ): Boolean {
        val owner = slotPrefs.getString(KEY_CHROME_OWNER, null)
        val pending = PendingChromeSwitch(profile.envId, envSwitches, extraCommandLineArgs, url)
        if (owner == profile.envId) {
            if (extraCommandLineArgs.isEmpty()) {
                // 同环境复用进程(Chrome 会开新标签加载 URL),CommandLine 不重读。
                pendingChromeSwitch = null
                return startChrome(buildChromeIntent(pending), profile.envId)
            }
            // 同环境带一次性开关:先让内核结束旧进程,再冷启同环境应用新开关。
            pendingChromeSwitch = null
            sendChromeStop()
            slotPrefs.edit().remove(KEY_CHROME_OWNER).apply()
            Handler(Looper.getMainLooper()).postDelayed(
                { startChrome(buildChromeIntent(pending), profile.envId) },
                CHROME_SWITCH_DELAY_MS,
            )
            return true
        }
        pendingChromeSwitch = pending
        // Android 13- 上 killBackgroundProcesses 仍可跨包结束旧进程,先尝试一下;
        // Android 14+ 该调用无效(Invalid packageName),由 0044 广播路径兜底。
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching { activityManager?.killBackgroundProcesses(CHROME_PACKAGE) }
        slotPrefs.edit().remove(KEY_CHROME_OWNER).apply()
        Handler(Looper.getMainLooper()).postDelayed(
            { startChrome(buildChromeIntent(pending), profile.envId) },
            CHROME_SWITCH_DELAY_MS,
        )
        return true
    }

    private fun buildChromeIntent(pending: PendingChromeSwitch): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setClassName(CHROME_PACKAGE, CHROME_ACTIVITY)
            data = Uri.parse(pending.url?.takeIf { it.isNotBlank() } ?: DEFAULT_URL)
            if (pending.extraArgs.isNotEmpty()) {
                putExtra(EXTRA_COMMAND_LINE_ARGS, pending.extraArgs)
            }
            putExtra(EXTRA_ENV_ID, pending.envId)
            putExtra(EXTRA_ENV_SWITCHES, pending.envSwitches)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun startChrome(intent: Intent, envId: String): Boolean = runCatching {
        // P2-3:内核 0056 按 getLaunchedFromUid/getLaunchedFromPackage 校验 commandLineArgs
        // 调用方;API 34+ 这里显式共享启动方身份,内核才认得出 Console(旧系统内核读到的
        // launchedFromUid 本来就是 Console uid,无需处理)。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptions.makeBasic()
            options.setShareIdentityEnabled(true)
            context.startActivity(intent, options.toBundle())
        } else {
            context.startActivity(intent)
        }
        slotPrefs.edit().putString(KEY_CHROME_OWNER, envId).apply()
        true
    }.getOrElse {
        fail("start_chrome_failed: envId=$envId: ${it.javaClass.simpleName}: ${it.message}")
        false
    }

    /** 0044:停止当前 Aurora Chrome 环境(显式 STOP_ENV,由内核结束任务并杀进程)。 */
    fun stopChrome(): Boolean {
        if (!isChromeInstalled()) {
            fail("chrome_not_installed: 未安装内核包 $CHROME_PACKAGE")
            return false
        }
        pendingChromeSwitch = null
        val ok = sendChromeStop()
        slotPrefs.edit().remove(KEY_CHROME_OWNER).apply()
        return ok
    }

    private fun sendChromeStop(): Boolean = runCatching {
        context.startActivity(
            Intent(ACTION_STOP_ENV).apply {
                setClassName(CHROME_PACKAGE, CHROME_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        true
    }.getOrDefault(false)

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
            fail("start_slot_failed: envId=${profile.envId}: ${it.javaClass.simpleName}: ${it.message}")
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
            fail("start_slot_failed: envId=${profile.envId}: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    private fun toast(text: String) =
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    /** 失败原因同时进 logcat 与 filesDir 文本,便于 emulator smoke 的 artifact 取证。 */
    private fun fail(text: String) {
        Log.e(TAG, "launch failed: $text")
        runCatching {
            java.io.File(context.filesDir, "aurora-launch-error.txt")
                .appendText("${System.currentTimeMillis()} $text\n")
        }
        toast(text)
    }

}

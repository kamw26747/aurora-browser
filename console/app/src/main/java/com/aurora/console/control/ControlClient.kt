package com.aurora.console.control

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.aurora.console.model.FingerprintProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 与 Aurora Core(Chromium fork APK)的契约骨架 + M1 内核启动桥。
 *
 * 阶段 0(当前):通过显式 Intent 启动 Core 的浏览器 Activity,把 envId 与配置 JSON 传给 Core;
 * 阶段 1:替换为同签名 AIDL 绑定(launch / stop / listActive / version),并校验调用方签名。
 *
 * M1 启动桥(内核包已安装时):直接启对应 Activity 并把环境清单作为
 * `commandLineArgs`/`aurora.envSwitches` 注入。M2a 主线为 Aurora Chrome(`org.chromium.chrome`
 * 且 APK dex 含 `AuroraChrome` 标记,单槽);未装 Aurora Chrome 时装了 Content Shell
 * (`org.chromium.content_shell_apk`,0034 起支持双槽 `AuroraEnv0/1Activity`)则回退 Shell。
 *
 * R3 可观测性(本文件):启动时默认把内核窗口指向 Console 本机的自检页
 * (`SelfTestServer`,`http://127.0.0.1:<port>/selftest?env=<envId>`);内核里运行的页面采集
 * UA / UA-CH / 语言 / 时区 / 屏幕 / GPU 等读数并 POST 回 Console。收到回报 = 内核确实按这份
 * 清单跑起来了,详情页据此显示「已启动 · 自检通过」与实时读数(不再是写死的"未启动")。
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

        private const val PREFS = "aurora_console_launch"
        private const val KEY_SELF_TEST = "selftest_enabled"
        private const val REC_PREFIX = "rec_"

        /** 自检回报到达(后台线程);宿主(AuroraApp)设它刷新 UI。静态持有:进程重启后服务也能用。 */
        @Volatile
        var reportListener: ((String) -> Unit)? = null

        /** 把一次自检回报合并进启动记录(落盘,不依赖 Activity 是否存在)。 */
        fun applyReport(context: Context, envId: String, report: JSONObject) {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val summary = LinkedHashMap<String, String>()
            val keys = report.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = report.opt(k)
                if (v == null || v == JSONObject.NULL) continue
                val text = when (v) {
                    is JSONArray -> (0 until v.length()).joinToString(", ") { v.optString(it) }
                    else -> v.toString()
                }
                if (text.isNotEmpty()) summary[k] = text
            }
            val existing = prefs.getString(REC_PREFIX + envId, null)
                ?.let { LaunchRecord.fromJson(it) }
            val now = System.currentTimeMillis()
            val rec = LaunchRecord(
                envId = envId,
                launchedAt = existing?.launchedAt ?: now,
                slot = existing?.slot ?: 0,
                reportedAt = now,
                selfTest = true,
                summary = summary,
            )
            prefs.edit().putString(REC_PREFIX + envId, rec.toJson()).apply()
            runCatching { reportListener?.invoke(envId) }
        }
    }

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val selfTest: SelfTestServer
        get() = SelfTestHost.server(context)

    fun isCoreInstalled(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(CORE_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** 任一内核包是否已安装(Aurora Chrome 优先,Content Shell 回退)。 */
    fun isKernelInstalled(): Boolean = shell.isAuroraChrome() || shell.isInstalled()

    /** 当前生效的内核名(Aurora Chrome / Content Shell / 未安装)。 */
    fun kernelName(): String = shell.kernelName()

    /** 当前是否走 Aurora Chrome 形态(M2a 单槽)。 */
    fun isChromeKernel(): Boolean = shell.isAuroraChrome()

    /**
     * 0034:内核是否支持并行环境槽(仅 Content Shell 多槽内核;Chrome M2a 为单槽,返回 false)。
     */
    fun supportsParallelSlots(): Boolean =
        !shell.isAuroraChrome() && shell.isInstalled() && shell.supportsEnvSlots()

    /**
     * 0036~0038(R4,40 补丁内核包)能力:代理账密 407 自动应答、audiooutput 数量收敛、
     * getUserMedia track.label 伪装、VideoFrame.copyTo 画布噪声。由 ShellLauncher 扫描内核
     * APK 的 .so/.dex 是否含 0036 开关字面量判定(按 lastUpdateTime:length 缓存),不再只看组件。
     */
    fun supportsR4Features(): Boolean = shell.supportsR4Features()

    /** 启动时是否把内核窗口指向本机自检页(默认开;关闭则沿用内核默认的 about:blank)。 */
    fun selfTestEnabled(): Boolean = prefs.getBoolean(KEY_SELF_TEST, true)

    fun setSelfTestEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SELF_TEST, enabled).apply()
    }

    /** 停止某个环境(按 profile.slot 只结束该槽,另一个槽继续存活),并清掉它的启动记录。 */
    fun stop(profile: FingerprintProfile): Boolean {
        if (!isKernelInstalled()) return false
        if (shell.isAuroraChrome()) {
            val ok = shell.stopChrome()
            if (ok) {
                clearRecord(profile.envId)
                if (records().isEmpty()) SelfTestService.stop(context)
            }
            return ok
        }
        if (!supportsParallelSlots()) {
            Toast.makeText(
                context,
                "当前内核包不支持单独停止环境,请升级 Aurora Core 内核",
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        val ok = shell.stopSlot(profile.slot)
        if (ok) {
            clearRecord(profile.envId)
            if (records().isEmpty()) SelfTestService.stop(context)
        }
        return ok
    }

    /** Core 契约或 M1 启动桥至少有一条可用。 */
    fun canLaunch(): Boolean = isCoreInstalled() || isKernelInstalled()

    /**
     * @param mediaSelfTest true = 追加 fake 媒体设备开关(R4 自测:Content Shell 真机不接
     *   原生摄像头/麦克风,只有 fake 设备模式下 getUserMedia 才出轨道;Chrome 形态走真实
     *   权限弹窗,但也支持该一次性开关做合成设备自测;只影响本次启动,不写入环境清单)。
     */
    fun launch(profile: FingerprintProfile, mediaSelfTest: Boolean = false): Boolean {
        // 所有启动路径(自检 URL 拼 env 参数、ShellLauncher 文件路径、Core 契约 Intent)
        // 共用同一道 envId 校验:非法直接拒绝并给出可读原因。
        ShellLauncher.envIdRejection(profile.envId)?.let { reason ->
            Toast.makeText(context, reason, Toast.LENGTH_SHORT).show()
            return false
        }
        if (!isCoreInstalled()) {
            // M2a:直接启 Aurora Chrome(优先)或 content_shell_apk 内核,把环境清单作为
            // aurora.envSwitches 注入(等价 am start --esa,手机无需 adb)。
            if (!shell.isAuroraChrome() && !shell.isInstalled()) {
                Toast.makeText(context, "未安装 Aurora Core,也未安装内核包", Toast.LENGTH_SHORT).show()
                return false
            }
            val withSelfTest = selfTestEnabled()
            val url = if (withSelfTest) {
                runCatching {
                    // 前台服务把 Console 进程稳住并拉起回环服务,再取 URL(端口复用上次的)。
                    SelfTestService.ensureRunning(context)
                    selfTest.urlFor(profile.envId)
                }.getOrNull()
            } else {
                null
            }
            val extra = if (mediaSelfTest) ShellLauncher.SELFTEST_MEDIA_SWITCHES else emptyArray()
            val ok = shell.launch(profile, url, extra)
            if (ok) recordLaunch(profile, selfTest = url != null)
            return ok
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
            recordLaunch(profile, selfTest = false)
            true
        }.getOrElse {
            Toast.makeText(context, "无法启动内核:${it.message}", Toast.LENGTH_LONG).show()
            false
        }
    }

    /** 读取全部环境的启动记录(envId → 记录)。 */
    fun records(): Map<String, LaunchRecord> {
        val out = LinkedHashMap<String, LaunchRecord>()
        runCatching {
            for ((k, v) in prefs.all) {
                if (k.startsWith(REC_PREFIX) && v is String) {
                    LaunchRecord.fromJson(v)?.let { out[it.envId] = it }
                }
            }
        }
        return out
    }

    private fun recordLaunch(profile: FingerprintProfile, selfTest: Boolean) {
        val now = System.currentTimeMillis()
        clearSlotRecords(profile.slot, keepEnvId = profile.envId)
        val rec = LaunchRecord(
            envId = profile.envId,
            launchedAt = now,
            slot = profile.slot,
            reportedAt = 0,
            selfTest = selfTest,
            summary = emptyMap(),
        )
        prefs.edit().putString(REC_PREFIX + profile.envId, rec.toJson()).apply()
    }

    private fun clearRecord(envId: String) {
        prefs.edit().remove(REC_PREFIX + envId).apply()
    }

    /** 同槽换环境时清掉占着该槽的旧环境记录(与内核"同槽换环境必须换进程"一致)。 */
    private fun clearSlotRecords(slot: Int, keepEnvId: String) {
        val editor = prefs.edit()
        for ((k, v) in prefs.all) {
            if (!k.startsWith(REC_PREFIX) || v !is String) continue
            val rec = LaunchRecord.fromJson(v) ?: continue
            if (rec.envId != keepEnvId && rec.slot == slot) editor.remove(k)
        }
        editor.apply()
    }
}

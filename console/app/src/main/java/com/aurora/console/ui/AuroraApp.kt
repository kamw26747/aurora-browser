package com.aurora.console.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.aurora.console.control.ControlClient
import com.aurora.console.data.ProfileStore
import com.aurora.console.export.ExportManager
import com.aurora.console.validate.ConsistencyValidator
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.vault.ProxyCredentials
import com.aurora.console.ui.theme.AuroraTheme

/**
 * 显式导航栈:List → Detail → Edit。只 4 个目标,不值得为它引入 navigation-compose。
 */
sealed interface Screen {
    data object List : Screen
    data class Detail(val envId: String) : Screen
    data class Edit(val envId: String?, val template: TemplateKind = TemplateKind.PHONE) : Screen
    data object Settings : Screen
}

private fun profileNameOf(store: ProfileStore, envId: String): String =
    store.list().firstOrNull { it.envId == envId }?.name ?: envId

@Composable
fun AuroraApp(store: ProfileStore, control: ControlClient) {
    val context = LocalContext.current
    var profiles by remember { mutableStateOf(store.list()) }
    var coreInstalled by remember { mutableStateOf(control.isCoreInstalled()) }
    var kernelInstalled by remember { mutableStateOf(control.isKernelInstalled()) }
    var canLaunch by remember { mutableStateOf(control.canLaunch()) }
    var launchRecords by remember { mutableStateOf(control.records()) }
    var selfTestEnabled by remember { mutableStateOf(control.selfTestEnabled()) }
    val stack = remember { mutableStateListOf<Screen>(Screen.List) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val exportManager = remember(context) { ExportManager(context) }

    fun reload() {
        profiles = store.list()
        coreInstalled = control.isCoreInstalled()
        kernelInstalled = control.isKernelInstalled()
        canLaunch = control.canLaunch()
    }

    fun push(screen: Screen) = stack.add(screen)

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    fun replaceTop(screen: Screen) {
        stack[stack.lastIndex] = screen
    }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    // 自检页回报来自本机 HTTP 服务的后台线程:切主线程刷新启动记录(状态/读数)
    DisposableEffect(control) {
        ControlClient.reportListener = { envId ->
            mainHandler.post {
                launchRecords = control.records()
                toast(profileNameOf(store, envId) + " 自检已回报,内核已按该环境运行")
            }
        }
        onDispose { ControlClient.reportListener = null }
    }

    fun launch(profile: FingerprintProfile, mediaSelfTest: Boolean = false) {
        // 0038 能力闸门:代理账密需要 0038 内核(内嵌 user:pass@ 由内核剥出装进 HttpAuthCache)。
        // 旧内核不认识新开关,含 '@' 的代理串还可能被 net::ProxyConfig::ParseFromString 拒绝,
        // 这里在启动前提示升级;不阻断(旧内核上仍可启动,只是代理认证不生效)。
        val needsNewKernel = store.proxyCredentials(profile.envId) != null && !control.supportsR4Features()
        // launch() 内部对"未安装 / 启动失败"已经给 Toast,这里只报成功路径
        if (control.launch(profile, mediaSelfTest)) {
            launchRecords = control.records()
            toast(
                when {
                    mediaSelfTest -> "已请求启动(R4 自测 · 假媒体设备):${profile.name} · 到自检页点「测麦克风/摄像头标签」"
                    control.selfTestEnabled() -> "已请求启动:${profile.name} · 内核窗口将打开自检页"
                    else -> "已请求启动:${profile.name}"
                },
            )
            // 0038 能力闸门:proxy 账密需要 0038 内核(内嵌 user:pass@ 由内核剥出装进 HttpAuthCache)。
            // 旧内核不认识新开关,含 '@' 的代理串还可能被 net::ProxyConfig::ParseFromString 拒绝,
            // 这里在启动后提示升级(后发 Toast 覆盖上一条,保证看得见);不阻断启动。
            if (needsNewKernel) {
                toast("内核包较旧(不含 R4 补丁):代理账密认证/扬声器数量收敛/轨道标签伪装不生效,请升级 Aurora Core 内核包")
            }
        }
    }

    fun stop(profile: FingerprintProfile) {
        if (control.stop(profile)) {
            launchRecords = control.records()
            toast("已停止环境:${profile.name}")
        }
    }

    fun launchAll(targets: List<FingerprintProfile>) {
        if (targets.isEmpty()) return
        if (!control.isCoreInstalled()) {
            // M2a:Aurora Chrome 为单环境内核(同进程只能承载一个 Profile),不支持并发批量启动
            if (control.isChromeKernel()) {
                toast("Aurora Chrome 当前为单环境内核(M2a),批量启动请逐个环境启动")
                return
            }
            // 0034: 内核带并行槽时,两个环境可各占一个槽同时运行
            if (!control.supportsParallelSlots()) {
                toast("批量启动需要 Aurora Core 或多槽内核(当前仅单环境启动桥可用)")
                return
            }
            val picked = targets.take(2)
            val slots = picked.map { it.slot.coerceIn(0, 1) }
            if (slots.size != slots.toSet().size) {
                toast("并行槽位冲突:同时启动的两个环境需要分别放在槽 0 和槽 1")
                return
            }
            picked.forEach { control.launch(it) }
            launchRecords = control.records()
            toast("已请求启动 ${picked.size} 个环境(各占一个并行槽)")
            if (targets.size > picked.size) {
                toast("并行槽只有 2 个,另外 ${targets.size - picked.size} 个环境未启动")
            }
            return
        }
        targets.forEach { control.launch(it) }
        launchRecords = control.records()
        toast("已请求启动 ${targets.size} 个环境")
    }

    fun delete(ids: List<String>) {
        ids.forEach { store.delete(it) }
        reload()
        toast("已删除 ${ids.size} 个环境")
    }

    fun save(saved: FingerprintProfile, isNew: Boolean, proxyCredentials: ProxyCredentials?) {
        // 保存时一致性校验(docs/02 §4.5):WARNING 级(R3 容差/R5 geo_align)先自动
        // 修正;残留 ERROR 直接拒绝保存并提示,不落盘、不写开关清单。
        val (fixed, fixes) = ConsistencyValidator.sanitize(saved)
        val errors = ConsistencyValidator.validate(fixed)
            .filter { it.severity == ConsistencyValidator.Severity.ERROR }
        if (errors.isNotEmpty()) {
            toast("保存被拒绝: " + errors.joinToString("; ") { "[${it.rule}] ${it.message}" })
            return
        }
        fixes.firstOrNull()?.let { toast(it) }
        // 先落代理凭据(Keystore Vault)再写环境清单;P2-3:清单里只写代理地址,凭据只在启动时内存拼入。
        store.saveProxyCredentials(fixed.envId, proxyCredentials)
        store.save(fixed)
        reload()
        pop() // 去掉编辑器
        if (isNew) push(Screen.Detail(fixed.envId))
    }

    fun duplicate(source: FingerprintProfile) {
        // 复制的样子一样,但 envId 不同 → 内核派生的指纹种子不同(种子锚定 envId,见 docs/02 §3)
        val copy = try {
            ConsistencyValidator.requireConsistent(
                source.copy(
                    envId = newEnvId(),
                    name = "${source.name} 副本",
                    revision = 1,
                ),
            )
        } catch (e: IllegalArgumentException) {
            toast(e.message ?: "源配置未通过一致性校验")
            return
        }
        // 代理账号密码随环境复制(同一代理出口需要同一份凭据);凭据仍按新 envId 单独存 Vault。
        store.saveProxyCredentials(copy.envId, store.proxyCredentials(source.envId))
        store.save(copy)
        reload()
        push(Screen.Detail(copy.envId))
        toast("已复制为新环境(指纹种子随之不同)")
    }

    AuroraTheme {
        when (val screen = stack.last()) {
            is Screen.List -> ProfileListScreen(
                profiles = profiles,
                canLaunch = canLaunch,
                onOpen = { push(Screen.Detail(it)) },
                onLaunch = { launch(it) },
                onLaunchAll = { launchAll(it) },
                onDelete = { delete(it) },
                onNew = { kind -> push(Screen.Edit(envId = null, template = kind)) },
                onSettings = { push(Screen.Settings) },
            )

            is Screen.Detail -> {
                val profile = profiles.firstOrNull { it.envId == screen.envId }
                if (profile == null) {
                    // 环境已被删(或进程重建后数据变了):退回列表,不留空白页
                    pop()
                } else {
                    ProfileDetailScreen(
                        profile = profile,
                        proxyUsername = remember(screen, profiles) {
                            store.proxyCredentials(profile.envId)?.username
                        },
                        canLaunch = canLaunch,
                        issues = emptyList(),
                        record = launchRecords[profile.envId],
                        onBack = { pop() },
                        onEdit = { push(Screen.Edit(envId = profile.envId)) },
                        onDuplicate = { duplicate(profile) },
                        onDelete = { delete(listOf(profile.envId)); pop() },
                        onLaunch = { launch(profile) },
                        onLaunchSelfTest = { launch(profile, mediaSelfTest = true) },
                        onStop = { stop(profile) },
                    )
                }
            }

            is Screen.Edit -> {
                val start = remember(screen) {
                    if (screen.envId == null) {
                        val id = newEnvId()
                        templateProfile(screen.template, id, "环境-${id.takeLast(4)}")
                    } else {
                        profiles.firstOrNull { it.envId == screen.envId }
                    }
                }
                if (start == null) {
                    pop()
                } else {
                    ProfileEditorScreen(
                        start = start,
                        isNew = screen.envId == null,
                        initialProxyCredentials = remember(screen) {
                            store.proxyCredentials(start.envId)
                        },
                        onCancel = { pop() },
                        onSave = { p, creds -> save(p, isNew = screen.envId == null, proxyCredentials = creds) },
                    )
                }
            }

            is Screen.Settings -> SettingsScreen(
                coreInstalled = coreInstalled,
                kernelInstalled = kernelInstalled,
                kernelName = control.kernelName(),
                profileCount = profiles.size,
                usageBytes = store.usageBytes(),
                selfTestEnabled = selfTestEnabled,
                onSelfTestChange = {
                    selfTestEnabled = it
                    control.setSelfTestEnabled(it)
                },
                profiles = profiles,
                onExport = { ids, password -> exportManager.exportPackage(ids, password) },
                onImport = { bytes, password, policy ->
                    exportManager.importPackage(bytes, password, policy)
                },
                onImported = { reload() },
                onBack = { pop() },
            )
        }
    }
}

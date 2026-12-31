package com.aurora.console.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.components.ConfirmDialog
import com.aurora.console.ui.components.LabeledField
import com.aurora.console.ui.components.SectionCard
import com.aurora.console.ui.components.StatusPill
import com.aurora.console.ui.theme.MonoTextStyle
import com.aurora.console.vault.ProxyCredentials
import java.util.Locale

/**
 * S3 新建 / 编辑。
 * 只做"字段级"校验(必填、范围);跨字段自洽(平台↔版本、屏幕↔DPR…)由内核 ValidateCoherence 判,
 * 客户端不复制那 6 条规则 —— 两套规则会漂移(docs/05 §1)。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileEditorScreen(
    start: FingerprintProfile,
    isNew: Boolean,
    initialProxyCredentials: ProxyCredentials? = null,
    onCancel: () -> Unit,
    onSave: (FingerprintProfile, ProxyCredentials?) -> Unit,
) {
    var draft by remember { mutableStateOf(start) }
    var askDiscard by remember { mutableStateOf(false) }
    var template by remember { mutableStateOf(if (isNew) TemplateKind.PHONE else null) }
    // 0038 代理账号密码:不进 profile JSON,保存时写 Keystore 加密的 ProxyCredentialVault。
    var proxyUser by remember { mutableStateOf(initialProxyCredentials?.username ?: "") }
    var proxyPass by remember { mutableStateOf(initialProxyCredentials?.password ?: "") }
    val errors = validateDraft(draft)
    val dirty = draft != start ||
        proxyUser != (initialProxyCredentials?.username ?: "") ||
        proxyPass != (initialProxyCredentials?.password ?: "")

    BackHandler(enabled = true) {
        if (dirty) askDiscard = true else onCancel()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = { Text(if (isNew) "新建环境" else "编辑环境", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = { if (dirty) askDiscard = true else onCancel() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    if (errors.isNotEmpty()) {
                        Text(
                            text = "还有 ${errors.size} 处需要修正",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Button(
                        onClick = {
                            val saved = if (isNew) draft else draft.copy(revision = start.revision + 1)
                            // 凭据只在 HTTP/HTTPS 代理下生效(0038 覆盖 407;SOCKS5 账密握手未做)。
                            val creds = if (proxySupportsAuth(draft.network.proxyType) && proxyUser.isNotEmpty()) {
                                ProxyCredentials(proxyUser, proxyPass)
                            } else {
                                null
                            }
                            onSave(saved, creds)
                        },
                        enabled = errors.isEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (isNew) "创建" else "保存") }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isNew) {
                item {
                    Column {
                    Text("从模板开始", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TemplateKind.entries.forEach { kind ->
                            val active = template == kind
                            Column(
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .background(
                                        if (active) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surface
                                    )
                                    .clickable {
                                        // 换模板只换字段,envId 不动
                                        template = kind
                                        draft = templateProfile(kind, draft.envId, draft.name)
                                            .copy(slot = draft.slot)
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            ) {
                                Text(kind.title, style = MaterialTheme.typography.titleSmall)
                                Spacer(Modifier.height(4.dp))
                                StatusPill(kind.badge, MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    }
                }
            }

            item {
                SectionCard(title = "身份", collapsible = true) {
                    LabeledField(
                        label = "名称",
                        value = draft.name,
                        onValueChange = { draft = draft.copy(name = it) },
                        error = errors["name"],
                    )
                    // 0034: 并行槽位 —— 不同槽可同时运行(各占一个内核进程/任务卡片),
                    // 同槽同一时刻只能有一个环境(启动新环境会替换槽内旧环境)。
                    ChipRow(
                        label = "并行槽位(仅 Content Shell 双槽内核生效,Chrome 单槽忽略)",
                        options = listOf("0" to "槽 0", "1" to "槽 1"),
                        selected = draft.slot.toString(),
                        onSelect = { draft = draft.copy(slot = it.toIntOrNull() ?: 0) },
                    )
                    ChipRow(
                        label = "类别",
                        options = listOf(
                            "android_phone" to "手机",
                            "android_tablet" to "平板",
                            "desktop_emulated" to "桌面仿真",
                        ),
                        selected = draft.persona.`class`,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(`class` = it)) },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabeledField(
                            label = "系统名",
                            value = draft.persona.osName,
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(osName = it)) },
                            modifier = Modifier.weight(1f),
                        )
                        LabeledField(
                            label = "系统版本",
                            value = draft.persona.osVersion,
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(osVersion = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["osVersion"],
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField(
                            label = "浏览器主版本",
                            value = draft.persona.browserMajor,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(browserMajor = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["browserMajor"],
                        )
                        LabeledField(
                            label = "完整版本",
                            value = draft.persona.browserFullVersion,
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(browserFullVersion = it)) },
                            modifier = Modifier.weight(1f),
                            mono = true,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabeledField(
                            label = "品牌",
                            value = draft.persona.deviceBrand ?: "",
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(deviceBrand = it)) },
                            modifier = Modifier.weight(1f),
                        )
                        LabeledField(
                            label = "机型",
                            value = draft.persona.deviceModel ?: "",
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(deviceModel = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["deviceModel"],
                        )
                    }
                    LabeledField(
                        label = "语言(逗号分隔,按优先级)",
                        value = draft.persona.languages.joinToString(","),
                        onValueChange = { raw ->
                            val langs = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            draft = draft.copy(persona = draft.persona.copy(languages = langs))
                        },
                        mono = true,
                    )
                    LabeledField(
                        label = "Accept-Language",
                        value = draft.persona.acceptLanguage,
                        onValueChange = { draft = draft.copy(persona = draft.persona.copy(acceptLanguage = it)) },
                        mono = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabeledField(
                            label = "默认 locale",
                            value = draft.persona.localeDefault,
                            onValueChange = { draft = draft.copy(persona = draft.persona.copy(localeDefault = it)) },
                            modifier = Modifier.weight(1f),
                            mono = true,
                        )
                    }
                    ChipRow(
                        label = "日历系统",
                        options = listOf(
                            "gregory" to "公历",
                            "buddhist" to "佛历",
                            "japanese" to "和历",
                            "roc" to "民国历",
                            "islamic" to "伊斯兰历",
                        ),
                        selected = draft.persona.calendar,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(calendar = it)) },
                    )
                    ChipRow(
                        label = "数字系统",
                        options = listOf(
                            "latn" to "拉丁数字",
                            "arab" to "阿拉伯-印度数字",
                            "deva" to "天城文数字",
                        ),
                        selected = draft.persona.numberingSystem,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(numberingSystem = it)) },
                    )
                    ChipRow(
                        label = "小时制",
                        options = listOf("h23" to "24 小时", "h12" to "12 小时"),
                        selected = draft.persona.hourCycle,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(hourCycle = it)) },
                    )
                    LabeledField(
                        label = "时区",
                        value = draft.persona.timezone,
                        onValueChange = { draft = draft.copy(persona = draft.persona.copy(timezone = it)) },
                        error = errors["timezone"],
                        mono = true,
                        placeholder = "IANA,如 Asia/Singapore",
                    )
                }
            }

            item {
                SectionCard(title = "显示", collapsible = true) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField(
                            label = "宽",
                            value = draft.persona.screenWidth,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(screenWidth = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["screen"],
                        )
                        IntField(
                            label = "高",
                            value = draft.persona.screenHeight,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(screenHeight = it)) },
                            modifier = Modifier.weight(1f),
                        )
                        DoubleField(
                            label = "DPR",
                            value = draft.persona.dpr,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(dpr = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["dpr"],
                        )
                    }
                    ChipRow(
                        label = "方向",
                        options = listOf(
                            "portrait-primary" to "竖屏",
                            "landscape-primary" to "横屏",
                        ),
                        selected = draft.persona.orientation,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(orientation = it)) },
                    )
                    ChipRow(
                        label = "色深",
                        options = listOf("24" to "24 位", "30" to "30 位"),
                        selected = draft.persona.colorDepth.toString(),
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(colorDepth = it.toInt())) },
                    )
                    LabeledField(
                        label = "字体档案",
                        value = draft.persona.fontProfile,
                        onValueChange = { draft = draft.copy(persona = draft.persona.copy(fontProfile = it)) },
                        mono = true,
                    )
                }
            }

            item {
                SectionCard(title = "硬件", collapsible = true) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IntField(
                            label = "CPU 核数",
                            value = draft.persona.cpuCores,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(cpuCores = it)) },
                            modifier = Modifier.weight(1f),
                            error = errors["cpuCores"],
                        )
                        DoubleField(
                            label = "内存 GB",
                            value = draft.persona.memoryGb,
                            onValue = { draft = draft.copy(persona = draft.persona.copy(memoryGb = it)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    ChipRow(
                        label = "架构",
                        options = listOf("arm64" to "arm64", "x64" to "x64"),
                        selected = draft.persona.arch,
                        onSelect = { draft = draft.copy(persona = draft.persona.copy(arch = it)) },
                    )
                    LabeledField(
                        label = "GPU 厂商",
                        value = draft.persona.gpuVendor,
                        onValueChange = { draft = draft.copy(persona = draft.persona.copy(gpuVendor = it)) },
                    )
                    LabeledField(
                        label = "GPU 渲染器",
                        value = draft.persona.gpuRenderer,
                        onValueChange = { draft = draft.copy(persona = draft.persona.copy(gpuRenderer = it)) },
                    )
                }
            }

            item {
                SectionCard(title = "网络", collapsible = true) {
                    ChipRow(
                        label = "代理类型",
                        options = listOf("" to "直连", "socks5" to "SOCKS5", "http" to "HTTP", "https" to "HTTPS"),
                        selected = draft.network.proxyType,
                        onSelect = { draft = draft.copy(network = draft.network.copy(proxyType = it)) },
                    )
                    LabeledField(
                        label = "代理 host",
                        value = draft.network.proxyHost,
                        onValueChange = { draft = draft.copy(network = draft.network.copy(proxyHost = it)) },
                        error = errors["proxyHost"],
                        mono = true,
                    )
                    IntField(
                        label = "端口",
                        value = draft.network.proxyPort,
                        onValue = { draft = draft.copy(network = draft.network.copy(proxyPort = it)) },
                        error = errors["proxyPort"],
                    )
                    if (draft.network.proxyType.isNotBlank()) {
                        if (proxySupportsAuth(draft.network.proxyType)) {
                            LabeledField(
                                label = "代理用户名(可选)",
                                value = proxyUser,
                                onValueChange = { proxyUser = it },
                                mono = true,
                            )
                            LabeledField(
                                label = "代理密码",
                                value = proxyPass,
                                onValueChange = { proxyPass = it },
                                keyboardType = KeyboardType.Password,
                                password = true,
                            )
                            Text(
                                text = "账号密码加密存本机 Vault(不写进环境 JSON),内核 0038 自动应答 HTTP/HTTPS 代理 407 不弹框;清空用户名 = 不使用认证。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                text = "SOCKS5 暂不支持账号密码认证(0038 只覆盖 HTTP/HTTPS 代理 407),此处用户名密码不会下发。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    LabeledField(
                        label = "DoH",
                        value = draft.network.doh ?: "",
                        onValueChange = { draft = draft.copy(network = draft.network.copy(doh = it.ifBlank { null })) },
                        mono = true,
                        placeholder = "https://…/dns-query",
                    )
                    SwitchRow(
                        label = "QUIC",
                        checked = draft.network.quic,
                        onCheckedChange = { draft = draft.copy(network = draft.network.copy(quic = it)) },
                    )
                    ChipRow(
                        label = "WebRTC 策略",
                        options = listOf(
                            "disable_non_proxied_udp" to "仅代理",
                            "disable_webrtc" to "禁用",
                        ),
                        selected = draft.network.webrtcPolicy,
                        onSelect = { draft = draft.copy(network = draft.network.copy(webrtcPolicy = it)) },
                    )
                    SwitchRow(
                        label = "地理对齐(启动时按出口校准时区/语言)",
                        checked = draft.network.geoAlign,
                        onCheckedChange = { draft = draft.copy(network = draft.network.copy(geoAlign = it)) },
                    )
                }
            }

            item {
                SectionCard(title = "噪声", collapsible = true, initiallyExpanded = false) {
                    SwitchRow(
                        label = "Canvas 读回扰动",
                        checked = draft.noise.canvasEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(canvasEnabled = it)) },
                    )
                    IntField(
                        label = "Canvas 幅度(±LSB)",
                        value = draft.noise.canvasAmplitude,
                        onValue = { draft = draft.copy(noise = draft.noise.copy(canvasAmplitude = it)) },
                    )
                    SwitchRow(
                        label = "WebGL 读回扰动",
                        checked = draft.noise.webglEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(webglEnabled = it)) },
                    )
                    SwitchRow(
                        label = "WebGPU 适配器伪装",
                        checked = draft.noise.webgpuEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(webgpuEnabled = it)) },
                    )
                    SwitchRow(
                        label = "Audio 指纹扰动",
                        checked = draft.noise.audioEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(audioEnabled = it)) },
                    )
                    SwitchRow(
                        label = "传感器抖动",
                        checked = draft.noise.sensorsEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(sensorsEnabled = it)) },
                    )
                    SwitchRow(
                        label = "文本度量缩放",
                        checked = draft.noise.textMetricsEnabled,
                        onCheckedChange = { draft = draft.copy(noise = draft.noise.copy(textMetricsEnabled = it)) },
                    )
                }
            }

            item {
                Column {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "保存后 revision 会 +1;同一环境的 fingerprint 由内核按 seed 派生,这里不出现种子本身。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                }
            }
        }
    }

    if (askDiscard) {
        ConfirmDialog(
            title = "放弃修改?",
            message = "当前修改还没有保存。",
            confirmLabel = "放弃",
            destructive = true,
            onDismiss = { askDiscard = false },
            onConfirm = { askDiscard = false; onCancel() },
        )
    }
}

/** 0038:只有 HTTP/HTTPS 代理支持账密(407 Basic/Digest 认证缓存自动应答)。 */
private fun proxySupportsAuth(proxyType: String): Boolean {
    val t = proxyType.trim().lowercase(Locale.ROOT)
    return t == "http" || t == "https"
}

/** 只做字段级校验;范围取自 schema 的约束(name/host/port/dpr/cores/screen/browser.major)。 */
private fun validateDraft(p: FingerprintProfile): Map<String, String> {
    val e = mutableMapOf<String, String>()
    if (p.name.isBlank()) e["name"] = "名称不能为空"
    if (p.persona.osVersion.isBlank()) e["osVersion"] = "必填"
    if (p.persona.browserMajor <= 0) e["browserMajor"] = "需 > 0"
    if (p.persona.`class` != "desktop_emulated" && p.persona.deviceModel.isNullOrBlank()) e["deviceModel"] = "必填"
    if (p.persona.timezone.isBlank()) e["timezone"] = "必填"
    if (p.persona.screenWidth <= 0 || p.persona.screenHeight <= 0) e["screen"] = "需 > 0"
    if (p.persona.dpr < 1.0 || p.persona.dpr > 4.0) e["dpr"] = "1~4"
    if (p.persona.cpuCores !in 1..64) e["cpuCores"] = "1~64"
    // 代理类型为空 = 直连(0020 不下发 --fingerprint-proxy),不再要求 host/port
    if (p.network.proxyType.isNotBlank()) {
        if (p.network.proxyHost.isBlank()) e["proxyHost"] = "必填"
        if (p.network.proxyPort !in 1..65535) e["proxyPort"] = "1~65535"
    }
    return e
}

@Composable
private fun ChipRow(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (value, text) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    label = { Text(text) },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun IntField(
    label: String,
    value: Int,
    onValue: (Int) -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    LabeledField(
        label = label,
        value = text,
        onValueChange = { raw ->
            text = raw.filter { it.isDigit() }
            text.toIntOrNull()?.let { if (it != value) onValue(it) }
        },
        modifier = modifier,
        error = error,
        keyboardType = KeyboardType.Number,
        mono = true,
    )
}

@Composable
private fun DoubleField(
    label: String,
    value: Double,
    onValue: (Double) -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
) {
    var text by remember(value) { mutableStateOf(trimNum(value)) }
    LabeledField(
        label = label,
        value = text,
        onValueChange = { raw ->
            text = raw.filter { it.isDigit() || it == '.' }
            text.toDoubleOrNull()?.let { if (it != value) onValue(it) }
        },
        modifier = modifier,
        error = error,
        keyboardType = KeyboardType.Decimal,
        mono = true,
    )
}

private fun trimNum(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()

package com.aurora.console.ui

import android.content.pm.ApplicationInfo
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aurora.console.export.DebugExport
import com.aurora.console.export.ExportException
import com.aurora.console.export.ExportPackage
import com.aurora.console.export.ImportConflictPolicy
import com.aurora.console.export.ImportSummary
import com.aurora.console.export.PackageIo
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.components.InfoRow
import com.aurora.console.ui.components.LabeledField
import com.aurora.console.ui.components.SectionCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * S4 设置。低频入口(从列表溢出菜单进),故不做底部导航的一级 tab(docs/05 §2)。
 *
 * 「数据」分组提供导出/导入加密包 v1(格式见 export/ExportPackage.kt):
 *  - 导出:多选环境 + 自设口令 → PBKDF2 + AES-256-GCM → SAF 保存为单个加密文件;
 *  - 导入:SAF 选文件 + 口令 + 冲突策略(跳过/覆盖已有环境),校验失败不改本机任何状态;
 *  - 仅 debug 构建多一行「调试导出到 Download / 调试导入(覆盖)」,固定口令供自动化冒烟。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    coreInstalled: Boolean,
    kernelInstalled: Boolean,
    kernelName: String,
    profileCount: Int,
    usageBytes: Long,
    selfTestEnabled: Boolean,
    onSelfTestChange: (Boolean) -> Unit,
    profiles: List<FingerprintProfile>,
    onExport: (List<String>, CharArray) -> ByteArray,
    onImport: (ByteArray, CharArray, ImportConflictPolicy) -> ImportSummary,
    onImported: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(enabled = true) { onBack() }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    var showExport by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var pendingExportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var debugBusy by remember { mutableStateOf(false) }

    // 导出落盘(SAF CreateDocument)。写入在工作线程,字节随后清零。
    val createDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val bytes = pendingExportBytes
        pendingExportBytes = null
        if (uri == null || bytes == null) {
            bytes?.fill(0)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw ExportException("无法打开输出文件")
                }
            }
            bytes.fill(0)
            result.onSuccess { toast("加密包已导出") }
                .onFailure { toast("写入失败: ${it.message ?: "未知错误"}") }
        }
    }

    // 导入选文件(SAF OpenDocument)。带上限流式读取,超 8 MiB 直接拒绝。
    val openDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { PackageIo.readCapped(it) }
                        ?: throw ExportException("无法打开所选文件")
                }
            }
            result.onSuccess { bytes ->
                pendingImportBytes = bytes
                showImport = true
            }.onFailure { toast(it.message ?: "读取加密包失败") }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = { Text("设置", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard(title = "内核") {
                    InfoRow("Core", if (coreInstalled) "已安装" else "未安装")
                    InfoRow("版本 / ABI", if (coreInstalled) "待 AIDL version() 接入" else "—")
                    InfoRow(
                        "内核包",
                        if (kernelInstalled) "已安装 · $kernelName" else "未安装",
                    )
                    InfoRow("配置 Schema", "v1")
                }
            }
            item {
                SectionCard(title = "启动") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("启动时打开指纹自检页", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "内核窗口自动加载 Console 本机的自检页,并把 UA / UA-CH / 语言 / 时区等读数" +
                                    "回报到环境详情。关闭后内核只打开空白页。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = selfTestEnabled,
                            onCheckedChange = onSelfTestChange,
                        )
                    }
                }
            }
            item {
                SectionCard(title = "存储") {
                    InfoRow("环境数", profileCount.toString())
                    InfoRow("占用", formatBytes(usageBytes), mono = true)
                    InfoRow("目录", "files/profiles(应用私有,0700)", mono = true)
                }
            }
            item {
                SectionCard(title = "数据") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { showExport = true },
                            enabled = profiles.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) { Text("导出加密包") }
                        OutlinedButton(
                            onClick = {
                                pendingImportBytes?.fill(0)
                                pendingImportBytes = null
                                openDoc.launch(arrayOf("*/*"))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("导入加密包") }
                    }
                    InfoRow("导出格式", "v1 · PBKDF2-HMAC-SHA256 + AES-256-GCM", mono = true)
                    InfoRow("导入冲突", "跳过 / 覆盖已有环境")
                    Text(
                        "导出的单个加密文件包含所选环境配置、环境开关清单、代理凭据与主种子;" +
                            "口令不保存,忘记口令无法恢复。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val debuggable = remember {
                        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    }
                    if (debuggable) {
                        Text(
                            "调试构建专用(固定口令,仅用于自动化冒烟):",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                enabled = profiles.isNotEmpty() && !debugBusy,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        debugBusy = true
                                        val result = runCatching {
                                            val pw = DebugExport.PASSWORD.toCharArray()
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    val bytes = onExport(profiles.map { it.envId }, pw)
                                                    try {
                                                        DebugExport.write(context, bytes)
                                                    } finally {
                                                        bytes.fill(0)
                                                    }
                                                }
                                            } finally {
                                                pw.fill('\u0000')
                                            }
                                        }
                                        debugBusy = false
                                        result.onSuccess { toast("调试导出: $it") }
                                            .onFailure { toast("调试导出失败: ${it.message ?: "未知错误"}") }
                                    }
                                },
                            ) { Text("调试导出到 Download") }
                            TextButton(
                                enabled = !debugBusy,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        debugBusy = true
                                        val result = runCatching {
                                            val pw = DebugExport.PASSWORD.toCharArray()
                                            try {
                                                withContext(Dispatchers.IO) {
                                                    val bytes = DebugExport.read(context)
                                                    try {
                                                        onImport(bytes, pw, ImportConflictPolicy.OVERWRITE)
                                                    } finally {
                                                        bytes.fill(0)
                                                    }
                                                }
                                            } finally {
                                                pw.fill('\u0000')
                                            }
                                        }
                                        debugBusy = false
                                        result.onSuccess { summary ->
                                            onImported()
                                            toast(
                                                "调试导入完成:新增 ${summary.imported},覆盖 ${summary.overwritten}," +
                                                    "跳过 ${summary.skipped}",
                                            )
                                        }.onFailure { toast("调试导入失败: ${it.message ?: "未知错误"}") }
                                    }
                                },
                            ) { Text("调试导入(覆盖)") }
                        }
                    }
                }
            }
            item {
                SectionCard(title = "关于") {
                    InfoRow("Console", "0.4.0")
                    InfoRow("许可证", "GPL-3.0-or-later")
                    InfoRow("第三方", "见仓库 THIRD_PARTY.md")
                }
            }
            item {
                Text(
                    text = "Aurora 只做指纹环境的隔离与一致性,不承诺通过任何风控;种子与代理凭据只存在本机 Keystore 包裹的 Vault 里。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (showExport) {
        ExportDialog(
            profiles = profiles,
            onDismiss = { showExport = false },
            onConfirm = { ids, password ->
                val result = withContext(Dispatchers.IO) {
                    val chars = password.toCharArray()
                    try {
                        Result.success(onExport(ids, chars))
                    } catch (e: Exception) {
                        Result.failure(e)
                    } finally {
                        chars.fill('\u0000')
                    }
                }
                result.fold(
                    onSuccess = { bytes ->
                        pendingExportBytes?.fill(0)
                        pendingExportBytes = bytes
                        createDoc.launch("aurora-export-${System.currentTimeMillis()}.aurora-export.v1")
                        null
                    },
                    onFailure = { it.message ?: "导出失败" },
                )
            },
        )
    }

    if (showImport) {
        ImportDialog(
            onDismiss = {
                showImport = false
                pendingImportBytes?.fill(0)
                pendingImportBytes = null
            },
            onConfirm = { password, policy ->
                val bytes = pendingImportBytes
                if (bytes == null) {
                    "没有待导入的文件"
                } else {
                val result = withContext(Dispatchers.IO) {
                    val chars = password.toCharArray()
                    try {
                        Result.success(onImport(bytes, chars, policy))
                    } catch (e: Exception) {
                        Result.failure(e)
                    } finally {
                        chars.fill('\u0000')
                    }
                }
                result.fold(
                    onSuccess = { summary ->
                        bytes.fill(0)
                        pendingImportBytes = null
                        showImport = false
                        onImported()
                        toast(
                            "导入完成:新增 ${summary.imported},覆盖 ${summary.overwritten}," +
                                "跳过 ${summary.skipped}",
                        )
                        null
                    },
                    onFailure = { it.message ?: "导入失败" },
                )
                }
            },
        )
    }
}

@Composable
private fun ExportDialog(
    profiles: List<FingerprintProfile>,
    onDismiss: () -> Unit,
    onConfirm: suspend (List<String>, String) -> String?,
) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(profiles.map { it.envId }.toSet()) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val warning = remember(password) {
        if (password.isEmpty()) null else ExportPackage.passwordWarning(password.toCharArray())
    }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("导出加密包", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "选择要导出的环境(${selected.size}/${profiles.size})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        enabled = !working,
                        onClick = { selected = profiles.map { it.envId }.toSet() },
                    ) { Text("全选") }
                    TextButton(
                        enabled = !working,
                        onClick = { selected = emptySet() },
                    ) { Text("全不选") }
                }
                profiles.forEach { p ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = p.envId in selected,
                            enabled = !working,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + p.envId else selected - p.envId
                                error = null
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(p.name.ifBlank { p.envId }, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                p.envId,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                LabeledField(
                    label = "加密口令",
                    value = password,
                    onValueChange = { password = it; error = null },
                    password = true,
                    keyboardType = KeyboardType.Password,
                    enabled = !working,
                    error = error,
                )
                LabeledField(
                    label = "确认口令",
                    value = confirm,
                    onValueChange = { confirm = it; error = null },
                    password = true,
                    keyboardType = KeyboardType.Password,
                    enabled = !working,
                )
                when {
                    password.isEmpty() -> Text(
                        "口令用于加密整个包;忘记口令将无法恢复。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    warning != null -> Text(
                        "弱口令提示: $warning",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Text(
                        "PBKDF2-HMAC-SHA256(210000 次迭代)+ AES-256-GCM;每次导出随机 salt/nonce。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !working,
                onClick = {
                    val ordered = profiles.map { it.envId }.filter { it in selected }
                    when {
                        ordered.isEmpty() -> error = "请至少选择一个环境"
                        password.isEmpty() -> error = "口令不能为空"
                        password != confirm -> error = "两次输入的口令不一致"
                        else -> {
                            working = true
                            error = null
                            scope.launch {
                                val failure = onConfirm(ordered, password)
                                working = false
                                if (failure != null) {
                                    error = failure
                                } else {
                                    onDismiss()
                                }
                            }
                        }
                    }
                },
            ) { Text(if (working) "加密中…" else "下一步:保存文件") }
        },
        dismissButton = {
            TextButton(enabled = !working, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun ImportDialog(
    onDismiss: () -> Unit,
    onConfirm: suspend (String, ImportConflictPolicy) -> String?,
) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var policy by remember { mutableStateOf(ImportConflictPolicy.SKIP) }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("导入加密包", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LabeledField(
                    label = "包口令",
                    value = password,
                    onValueChange = { password = it; error = null },
                    password = true,
                    keyboardType = KeyboardType.Password,
                    enabled = !working,
                    error = error,
                )
                Text(
                    "本机已有同 envId 的环境时:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PolicyRow(
                    selected = policy == ImportConflictPolicy.SKIP,
                    title = "跳过已有环境",
                    subtitle = "保留本机同 id 环境的配置、开关清单与代理凭据,不导入包内对应项。",
                    enabled = !working,
                    onClick = { policy = ImportConflictPolicy.SKIP },
                )
                PolicyRow(
                    selected = policy == ImportConflictPolicy.OVERWRITE,
                    title = "覆盖已有环境",
                    subtitle = "用包内配置替换同 id 环境(JSON、开关清单、代理凭据),非包内环境不动。",
                    enabled = !working,
                    onClick = { policy = ImportConflictPolicy.OVERWRITE },
                )
                Text(
                    "主种子不一致时,仅「覆盖已有环境」且包内包含本机全部环境才可导入,否则拒绝。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "解密在校验通过前不写入本机;口令错误、文件被篡改或版本不支持时不会改动任何数据。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !working,
                onClick = {
                    if (password.isEmpty()) {
                        error = "口令不能为空"
                        return@TextButton
                    }
                    working = true
                    error = null
                    scope.launch {
                        val failure = onConfirm(password, policy)
                        working = false
                        if (failure != null) {
                            error = failure
                        } else {
                            onDismiss()
                        }
                    }
                },
            ) { Text(if (working) "导入中…" else "导入") }
        },
        dismissButton = {
            TextButton(enabled = !working, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun PolicyRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
}

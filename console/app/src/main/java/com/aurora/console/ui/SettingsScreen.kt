package com.aurora.console.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.aurora.console.ui.components.InfoRow
import com.aurora.console.ui.components.SectionCard

/**
 * S4 设置。低频入口(从列表溢出菜单进),故不做底部导航的一级 tab(docs/05 §2)。
 * 导出/导入本轮置灰:等 KeystoreVault 与加密包格式定稿(M4)。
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
    onBack: () -> Unit,
) {
    BackHandler(enabled = true) { onBack() }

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
                    InfoRow("导出加密包", "M4 未实现")
                    InfoRow("导入", "M4 未实现")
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
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
}

package com.aurora.console.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.unit.dp
import com.aurora.console.control.LaunchRecord
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.components.ConfirmDialog
import com.aurora.console.ui.components.InfoRow
import com.aurora.console.ui.components.SectionCard
import com.aurora.console.ui.components.StatusPill
import com.aurora.console.ui.theme.LocalStatusColors
import com.aurora.console.ui.theme.MonoTextStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * S2 环境详情。
 * issues 是内核 ValidateCoherence 的返回(R1~R6):非空即"校验阻断",主按钮不可点、不做绕过。
 * 骨架期 Core 尚未回传,传 emptyList();M2 接 AIDL 后由 onProfileEvent 填充。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileDetailScreen(
    profile: FingerprintProfile,
    canLaunch: Boolean,
    proxyUsername: String? = null,
    issues: List<String>,
    record: LaunchRecord?,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    onLaunch: () -> Unit,
    onLaunchSelfTest: () -> Unit,
    onStop: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val status = LocalStatusColors.current
    val persona = profile.persona
    val noise = profile.noise
    val net = profile.network

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = { Text("环境详情", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text("编辑") }, onClick = { menuOpen = false; onEdit() })
                            DropdownMenuItem(text = { Text("复制为新环境") }, onClick = { menuOpen = false; onDuplicate() })
                            DropdownMenuItem(
                                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; confirmDelete = true },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = profile.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                val pill = when {
                                    issues.isNotEmpty() -> "校验阻断" to status.danger
                                    !canLaunch -> "无内核" to status.warn
                                    record == null -> "未启动" to status.neutral
                                    record.reported -> "已启动 · 自检通过" to status.ok
                                    record.selfTest -> "启动中…" to status.warn
                                    else -> "已启动" to status.ok
                                }
                                StatusPill(text = pill.first, color = pill.second)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "${persona.osName} ${persona.osVersion} · ${persona.deviceBrand ?: "—"} ${persona.deviceModel ?: "—"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "rev ${profile.revision} · ${profile.envId}",
                                style = MonoTextStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onLaunch,
                                    enabled = issues.isEmpty() && canLaunch,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("启动环境")
                                }
                                OutlinedButton(
                                    onClick = onStop,
                                    enabled = canLaunch,
                                ) {
                                    Text("停止")
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = onLaunchSelfTest,
                                enabled = issues.isEmpty() && canLaunch,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("R4 自测启动(假媒体设备)")
                            }
                            if (issues.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "内核拒绝了这份配置,先修下面列出的问题。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                item {
                    SectionCard(title = "启动与自检", subtitle = "怎么确认内核真的按这套配置跑起来了") {
                        Text(
                            text = "1. 点「启动环境」,内核会新开一个浏览器窗口并自动加载本机自检页。\n" +
                                "2. 切到该窗口可直接看到本环境实时的 UA / UA-CH / 语言 / 时区 / 屏幕 / GPU。\n" +
                                "3. 页面会自动把读数回报给 Console;回到本页下方出现「自检结果」即说明生效。\n" +
                                "4. 自检页「测麦克风/摄像头标签」:Aurora Chrome 走真实权限弹窗与原生采集;Content Shell " +
                                "真机不接原生采集,改用上方「R4 自测启动(假媒体设备)」再点一次(仅本次启动追加 fake 设备开关,不改环境清单)。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (record != null) {
                            Spacer(Modifier.height(8.dp))
                            InfoRow("启动时间", formatTime(record.launchedAt), mono = true)
                            InfoRow("所在槽位", "槽 ${record.slot}", mono = true)
                            if (record.reported) {
                                InfoRow("自检回报", formatTime(record.reportedAt), mono = true)
                                val s = record.summary
                                InfoRow("实际 UA", s["ua"] ?: "—", mono = true)
                                InfoRow("实际语言", "${s["lang"] ?: "—"} · ${s["langs"] ?: "—"}", mono = true)
                                InfoRow("Intl locale", s["intl"] ?: "—", mono = true)
                                InfoRow("实际时区", "${s["tz"] ?: "—"} · offset ${s["offset"] ?: "—"} 分钟", mono = true)
                                InfoRow("屏幕 / DPR", "${s["screen"] ?: "—"} @ ${s["dpr"] ?: "—"}", mono = true)
                                InfoRow("核心 / 内存", "${s["cores"] ?: "—"} 核 · ${s["mem"] ?: "—"} GB", mono = true)
                                InfoRow("UA-CH 品牌", s["uaBrands"] ?: "—", mono = true)
                                InfoRow("UA-CH 机型 / 系统", "${s["uaModel"] ?: "—"} / ${s["uaPlatformVersion"] ?: "—"}", mono = true)
                                InfoRow(
                                    "UA-CH 形态",
                                    "${s["uaFormFactors"] ?: "—"} · mobile=${s["uaMobile"] ?: "—"} · ${s["uaArch"] ?: "—"}",
                                    mono = true,
                                )
                                InfoRow("实际 GPU", "${s["gpuVendor"] ?: "—"} | ${s["gpuRenderer"] ?: "—"}")
                                InfoRow("媒体设备计数", s["mediaCounts"] ?: "—", mono = true)
                                InfoRow("媒体轨道标签", s["mediaTracks"] ?: "未测(在自检页点「测麦克风/摄像头标签」)", mono = true)
                                InfoRow("VideoFrame 读回", s["videoFrame"] ?: "—", mono = true)
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "说明:UA 串里的 \"Android 10; K\" 是 Chromium 的 UA 冻结标准值,不是系统版本错误;" +
                                        "真实系统版本与机型看上面的「UA-CH 机型 / 系统」。读数与上方配置一致即说明生效。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else if (record.selfTest) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "等待内核回报… 若超过 10 秒仍未出现,请确认已切到浏览器窗口看到自检页," +
                                        "且内核包为 Aurora Chrome 或 0034 及以上的 Content Shell。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "已关闭「启动时打开自检页」,内核默认打开空白页,Console 收不到实时读数。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "当前未启动。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (issues.isNotEmpty()) {
                    item {
                        SectionCard(title = "一致性问题(${issues.size})") {
                            issues.forEach { issue ->
                                Text(
                                    text = issue,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                item {
                    SectionCard(title = "身份") {
                        InfoRow("浏览器", "${persona.browserMajor} · ${persona.browserFullVersion}", mono = true)
                        InfoRow("平台", "${persona.osName} ${persona.osVersion}")
                        InfoRow("语言", persona.languages.joinToString(", "))
                        InfoRow("Accept-Language", persona.acceptLanguage, mono = true)
                        InfoRow("locale", "${persona.localeDefault} · ${persona.hourCycle}")
                        InfoRow("并行槽位", "槽 ${profile.slot}(共 2 个槽可同时运行)")
                    }
                }

                item {
                    SectionCard(title = "显示") {
                        InfoRow(
                            "屏幕",
                            "${persona.screenWidth}×${persona.screenHeight} @ ${persona.dpr}x",
                            mono = true,
                        )
                        InfoRow("方向", persona.orientation)
                        InfoRow("字体档案", persona.fontProfile, mono = true)
                    }
                }

                item {
                    SectionCard(title = "硬件") {
                        InfoRow("CPU / 内存", "${persona.cpuCores} 核 · ${persona.memoryGb} GB", mono = true)
                        InfoRow("架构", persona.arch, mono = true)
                        InfoRow("GPU 厂商", persona.gpuVendor)
                        InfoRow("GPU 渲染器", persona.gpuRenderer)
                    }
                }

                item {
                    SectionCard(title = "网络") {
                        InfoRow(
                            "代理",
                            if (net.proxyType.isBlank() || net.proxyHost.isBlank()) {
                                "直连"
                            } else {
                                "${net.proxyType}://${net.proxyHost}:${net.proxyPort}"
                            },
                            mono = net.proxyType.isNotBlank() && net.proxyHost.isNotBlank(),
                        )
                        InfoRow(
                            "代理认证",
                            when {
                                !proxyUsername.isNullOrEmpty() -> "$proxyUsername(密码已加密存 Vault · 内核 0038 自动应答 407)"
                                !net.proxyAuthRef.isNullOrEmpty() -> net.proxyAuthRef
                                else -> "—"
                            },
                        )
                        InfoRow("DoH", net.doh ?: "—", mono = true)
                        InfoRow("QUIC", if (net.quic) "允许" else "禁用")
                        InfoRow("WebRTC", net.webrtcPolicy, mono = true)
                        InfoRow("地理对齐", if (net.geoAlign) "开" else "关")
                    }
                }

                item {
                    SectionCard(title = "噪声与媒体") {
                        InfoRow("Canvas", "${if (noise.canvasEnabled) "开" else "关"} · ±${noise.canvasAmplitude}")
                        InfoRow("WebGL", "${if (noise.webglEnabled) "开" else "关"} · ±${noise.webglAmplitude}")
                        InfoRow("WebGPU", if (noise.webgpuEnabled) "开" else "关")
                        InfoRow("Audio", "${if (noise.audioEnabled) "开" else "关"} · ${noise.audioAmplitudePpm} ppm")
                        InfoRow("传感器", "${if (noise.sensorsEnabled) "开" else "关"} · ${noise.sensorsJitter}")
                        InfoRow(
                            "文本度量",
                            "${if (noise.textMetricsEnabled) "开" else "关"} · ${noise.textWidthScalePpm} ppm",
                        )
                        InfoRow("摄像头", profile.media.camera, mono = true)
                        InfoRow("麦克风", profile.media.microphone, mono = true)
                        InfoRow("设备数/扬声器上限", profile.media.deviceCount.toString(), mono = true)
                    }
                }

                if (profile.notes?.isNotBlank() == true) {
                    item {
                        SectionCard(title = "备注") {
                            Text(profile.notes, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = "删除环境",
            message = "「${profile.name}」的配置文件会被移除,不可恢复。",
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { confirmDelete = false },
            onConfirm = { confirmDelete = false; onDelete() },
        )
    }
}

private fun formatTime(millis: Long): String =
    if (millis <= 0) "—" else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(millis))

package com.aurora.console.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aurora.console.model.FingerprintProfile
import com.aurora.console.ui.components.ConfirmDialog
import com.aurora.console.ui.components.EmptyState
import com.aurora.console.ui.components.StatusPill
import com.aurora.console.ui.components.Banner
import com.aurora.console.ui.components.TagChip
import com.aurora.console.ui.theme.LocalStatusColors
import com.aurora.console.ui.theme.MonoTextStyle

private val FILTERS = listOf(
    "全部" to null,
    "手机" to "android_phone",
    "平板" to "android_tablet",
    "桌面" to "desktop_emulated",
)

/**
 * S1 环境列表(docs/05 §3)。
 * 单一 LazyVerticalGrid(Adaptive 340dp):手机自动 1 列、平板/折叠展开自动 2 列,不用 isTablet 分支。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProfileListScreen(
    profiles: List<FingerprintProfile>,
    canLaunch: Boolean,
    onOpen: (String) -> Unit,
    onLaunch: (FingerprintProfile) -> Unit,
    onLaunchAll: (List<FingerprintProfile>) -> Unit,
    onDelete: (List<String>) -> Unit,
    onNew: (TemplateKind) -> Unit,
    onSettings: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var templatePicker by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<List<FingerprintProfile>?>(null) }

    val selecting = selected.isNotEmpty()
    val status = LocalStatusColors.current

    val filtered = profiles.filter { p ->
        (filter == null || p.persona.`class` == filter) &&
            (query.isBlank() || listOf(
                p.name,
                p.persona.deviceModel ?: "",
                p.persona.timezone,
                p.network.proxyHost,
            ).any { it.contains(query.trim(), ignoreCase = true) })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    if (selecting) {
                        Text("已选 ${selected.size}", style = MaterialTheme.typography.titleLarge)
                    } else {
                        Column {
                            Text("环境", style = MaterialTheme.typography.titleLarge)
                            Text(
                                text = "${profiles.size} 个环境",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (selecting) {
                        IconButton(onClick = { selected = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "退出多选")
                        }
                    }
                },
                actions = {
                    if (selecting) {
                        TextButton(onClick = {
                            selected = if (selected.size == filtered.size) {
                                emptySet()
                            } else {
                                filtered.map { it.envId }.toSet()
                            }
                        }) { Text(if (selected.size == filtered.size) "取消全选" else "全选") }
                        IconButton(
                            onClick = {
                                onLaunchAll(profiles.filter { it.envId in selected })
                                selected = emptySet()
                            },
                        ) { Icon(Icons.Default.PlayArrow, contentDescription = "批量启动") }
                        IconButton(
                            onClick = { pendingDelete = profiles.filter { it.envId in selected } },
                        ) { Icon(Icons.Default.Delete, contentDescription = "批量删除") }
                    } else {
                        IconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) query = "" }) {
                            Icon(Icons.Default.Search, contentDescription = "搜索环境")
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "更多")
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text("设置") },
                                    onClick = { menuOpen = false; onSettings() },
                                )
                            }
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            if (!selecting) {
                FloatingActionButton(
                    onClick = { templatePicker = true },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) { Icon(Icons.Default.Add, contentDescription = "新建环境") }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (!canLaunch) {
                Banner(
                    text = "未检测到 Aurora Core 或内核包(Aurora Chrome / Content Shell):环境可以编辑,但暂时不能启动。",
                    color = status.warn,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (searchOpen) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    singleLine = true,
                    placeholder = { Text("名称 / 机型 / 时区 / 代理") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    shape = MaterialTheme.shapes.small,
                )
            }
            if (profiles.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FILTERS.forEach { (label, value) ->
                        FilterChip(
                            selected = filter == value,
                            onClick = { filter = value },
                            label = { Text(label) },
                        )
                    }
                }
            }

            when {
                profiles.isEmpty() -> EmptyState(
                    title = "还没有环境",
                    message = "每个环境是一份独立的指纹与存储。先用模板建一个,再按需改细节。",
                    primaryLabel = "从模板新建",
                    onPrimary = { templatePicker = true },
                    secondaryLabel = "空白新建",
                    onSecondary = { onNew(TemplateKind.BLANK) },
                )

                filtered.isEmpty() -> EmptyState(
                    title = "没有匹配的环境",
                    message = "换个关键词,或把筛选切回「全部」。",
                    primaryLabel = "清除筛选",
                    onPrimary = { filter = null; query = "" },
                )

                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 340.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(filtered, key = { it.envId }) { profile ->
                        ProfileCard(
                            profile = profile,
                            selected = profile.envId in selected,
                            selecting = selecting,
                            onClick = {
                                if (selecting) {
                                    selected = selected.toggle(profile.envId)
                                } else {
                                    onOpen(profile.envId)
                                }
                            },
                            onLongClick = { selected = selected + profile.envId },
                        )
                    }
                }
            }
        }
    }

    if (templatePicker) {
        TemplatePickerDialog(
            onDismiss = { templatePicker = false },
            onPick = { templatePicker = false; onNew(it) },
        )
    }

    pendingDelete?.let { targets ->
        ConfirmDialog(
            title = if (targets.size == 1) "删除环境" else "删除 ${targets.size} 个环境",
            message = if (targets.size == 1) {
                "「${targets.first().name}」的配置文件会被移除,不可恢复。"
            } else {
                "这批环境的配置文件会被移除,不可恢复。"
            },
            confirmLabel = "删除",
            destructive = true,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                selected = emptySet()
                onDelete(targets.map { it.envId })
            },
        )
    }
}

private fun Set<String>.toggle(id: String): Set<String> =
    if (id in this) this - id else this + id

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProfileCard(
    profile: FingerprintProfile,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val status = LocalStatusColors.current
    val proxyLabel = if (profile.network.proxyType.isBlank() || profile.network.proxyHost.isBlank()) {
        "直连"
    } else {
        "${profile.network.proxyType} ${profile.network.proxyHost}:${profile.network.proxyPort}"
    }
    val summary = "${profile.name},${profile.persona.osName} ${profile.persona.osVersion}," +
        "${profile.persona.deviceModel ?: profile.persona.`class`}," +
        "${profile.persona.timezone}," +
        "代理 $proxyLabel," +
        "修订 ${profile.revision}"

    androidx.compose.material3.Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = MaterialTheme.shapes.medium,
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(status.neutral),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${profile.persona.osName} ${profile.persona.osVersion}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${profile.persona.deviceModel ?: profile.persona.`class`} · " +
                    "${profile.persona.screenWidth}×${profile.persona.screenHeight} @${profile.persona.dpr}x",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${profile.persona.timezone} · ${profile.persona.localeDefault}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TagChip(
                    if (profile.network.proxyType.isBlank() || profile.network.proxyHost.isBlank()) {
                        "直连"
                    } else {
                        "${profile.network.proxyType.uppercase()} ${profile.network.proxyHost}:${profile.network.proxyPort}"
                    },
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "rev ${profile.revision}",
                    style = MonoTextStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selecting) {
                Spacer(Modifier.height(8.dp))
                StatusPill(
                    text = if (selected) "已选中" else "点按选中",
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        status.neutral
                    },
                )
            }
        }
    }
}

@Composable
private fun TemplatePickerDialog(onDismiss: () -> Unit, onPick: (TemplateKind) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从哪个模板开始", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TemplateKind.entries.forEach { kind ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onPick(kind) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(kind.title, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.width(8.dp))
                            StatusPill(kind.badge, MaterialTheme.colorScheme.primary)
                        }
                        Text(
                            text = kind.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

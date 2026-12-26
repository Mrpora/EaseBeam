package io.easebeam.companion.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.easebeam.companion.contract.LanProtocolDto
import io.easebeam.companion.contract.LiveSourceTemplate
import io.easebeam.companion.contract.ServerTemplate
import io.easebeam.companion.crypto.CompanionCrypto
import io.easebeam.companion.state.CompanionUiState

@Composable
fun ResourcesScreen(
    state: CompanionUiState,
    isWide: Boolean,
    onSaveServer: (ServerTemplate) -> String?,
    onDeleteServer: (String) -> Unit,
    onSaveLive: (LiveSourceTemplate) -> String?,
    onDeleteLive: (String) -> Unit,
    onPreviewM3u: (String) -> Unit,
    onClearPreview: () -> Unit,
    onPushConfig: (tvIds: Set<String>, mode: String, serverIds: Set<String>, liveIds: Set<String>) -> Unit,
    onPullConfig: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var subTab by remember { mutableStateOf(0) } // 0=网络资源, 1=直播源
    var editingServer by remember { mutableStateOf<ServerTemplate?>(null) }
    var editingLive by remember { mutableStateOf<LiveSourceTemplate?>(null) }
    var showPushDialog by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = if (isWide) 20.dp else 16.dp, vertical = 12.dp)) {
        // 顶栏胶囊 tab + 一键下发 / 拉取（窄屏分两行避免右端裁切，宽屏单行）
        val tabPills: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(0 to "网络资源 (${state.servers.size})", 1 to "直播源 (${state.liveSources.size})").forEach { (idx, label) ->
                    val active = subTab == idx
                    Surface(
                        color = if (active) palette.accentDim else palette.surface,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .clickable { subTab = idx },
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (active) palette.accentReadable else palette.textSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        val actionButtons: @Composable (Modifier) -> Unit = { rowMod ->
            Row(modifier = rowMod, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onPullConfig,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.surface2,
                        contentColor = palette.accentReadable,
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = (if (isWide) Modifier else Modifier.weight(1f)).heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("从电视拉取", maxLines = 1)
                }
                Button(
                    onClick = { showPushDialog = true },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                    shape = RoundedCornerShape(14.dp),
                    modifier = (if (isWide) Modifier else Modifier.weight(1f)).heightIn(min = 42.dp),
                ) {
                    Icon(Icons.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("一键下发", maxLines = 1)
                }
            }
        }
        if (isWide) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabPills()
                actionButtons(Modifier)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                tabPills()
                actionButtons(Modifier.fillMaxWidth())
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        val listContent: @Composable () -> Unit = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (subTab == 0) {
                    Button(
                        onClick = {
                            editingServer = ServerTemplate(
                                id = "srv-${CompanionCrypto.randomHex(6)}",
                                protocol = LanProtocolDto.SMB,
                                host = "",
                                port = 445,
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.surface,
                            contentColor = palette.accentReadable,
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, tint = palette.accent)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("新增网络资源模板")
                    }
                    state.servers.forEach { s ->
                        Surface(
                            color = palette.surface,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        s.displayName.ifBlank { "${s.protocol.label} · ${s.host}" },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${s.protocol.label} · ${s.host}${if (s.port > 0) ":${s.port}" else ""}${if (s.share.isNotBlank()) "/${s.share}" else ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        if (s.anonymous) "匿名访问" else "已加密保存凭据",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.accentReadable,
                                    )
                                }
                                IconButton(onClick = { editingServer = s }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "编辑", tint = palette.textSecondary)
                                }
                                IconButton(onClick = { onDeleteServer(s.id) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = palette.textSecondary)
                                }
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = {
                            onClearPreview()
                            editingLive = LiveSourceTemplate(
                                id = "live-${CompanionCrypto.randomHex(6)}",
                                name = "",
                                url = "",
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.surface,
                            contentColor = palette.accentReadable,
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, tint = palette.accent)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("新增直播源模板")
                    }
                    state.liveSources.forEach { l ->
                        Surface(
                            color = palette.surface,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(l.name, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(l.url, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (!l.epgUrl.isNullOrBlank()) {
                                        Text("EPG：${l.epgUrl}", style = MaterialTheme.typography.bodySmall, color = palette.accentReadable, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                IconButton(onClick = {
                                    onClearPreview()
                                    editingLive = l
                                }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "编辑", tint = palette.textSecondary)
                                }
                                IconButton(onClick = { onDeleteLive(l.id) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = palette.textSecondary)
                                }
                            }
                        }
                    }
                }
                if (state.pushReports.isNotEmpty()) {
                    Text("最近下发结果", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                    state.pushReports.forEach { rep ->
                        Surface(
                            color = palette.surface,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().border(1.dp, if (rep.success) palette.success else palette.error, RoundedCornerShape(12.dp)),
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text("${rep.tvName}：${rep.summary}", style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                                rep.errors.forEach { err ->
                                    Text("• $err", style = MaterialTheme.typography.bodySmall, color = palette.error)
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        if (isWide) {
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(modifier = Modifier.weight(1f)) { listContent() }
                Surface(
                    color = palette.surface,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("配置说明", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text(
                            "• 所有服务器账号密码经本机 Keystore/Keychain 加密存储。\n• 一键下发到电视时走 HMAC-SHA256 签名与 AES-256-GCM 端到端信封加密，不会在局域网明文传输。\n• 默认「合并」模式会保留电视端原有播放记忆与已缓存频道统计。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        } else {
            listContent()
        }
    }

    editingServer?.let { initial ->
        ServerEditorDialog(
            initial = initial,
            onDismiss = { editingServer = null },
            onSave = { srv ->
                val err = onSaveServer(srv)
                if (err == null) editingServer = null
                err
            },
        )
    }

    editingLive?.let { initial ->
        LiveEditorDialog(
            initial = initial,
            state = state,
            onPreview = onPreviewM3u,
            onDismiss = { editingLive = null },
            onSave = { lv ->
                val err = onSaveLive(lv)
                if (err == null) editingLive = null
                err
            },
        )
    }

    if (showPushDialog) {
        PushWizardDialog(
            state = state,
            onDismiss = { showPushDialog = false },
            onConfirm = { tvIds, mode, sIds, lIds ->
                showPushDialog = false
                onPushConfig(tvIds, mode, sIds, lIds)
            },
        )
    }
}

@Composable
private fun ServerEditorDialog(
    initial: ServerTemplate,
    onDismiss: () -> Unit,
    onSave: (ServerTemplate) -> String?,
) {
    val palette = LocalEaseBeamPalette.current
    var protocol by remember { mutableStateOf(initial.protocol) }
    var displayName by remember { mutableStateOf(initial.displayName) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(if (protocol == LanProtocolDto.DLNA) "0" else initial.port.takeIf { it > 0 }?.toString() ?: protocol.defaultPort.toString()) }
    var share by remember { mutableStateOf(initial.share) }
    var rootPath by remember { mutableStateOf(initial.rootPath) }
    var anonymous by remember { mutableStateOf(initial.anonymous) }
    var user by remember { mutableStateOf(initial.user) }
    var pass by remember { mutableStateOf(initial.pass) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        title = { Text("网络资源模板", color = palette.textPrimary) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LanProtocolDto.entries.forEach { p ->
                        val sel = p == protocol
                        Surface(
                            color = if (sel) palette.accentDim else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .border(1.dp, if (sel) palette.accent else palette.divider, RoundedCornerShape(10.dp))
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    protocol = p
                                    port = p.defaultPort.toString()
                                },
                        ) {
                            Text(p.label, color = if (sel) palette.textPrimary else palette.textSecondary, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                        }
                    }
                }
                OutlinedTextField(value = displayName, onValueChange = { displayName = it }, label = { Text("显示名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text(if (protocol == LanProtocolDto.DLNA) "描述 URL" else "主机 IP / 域名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (protocol != LanProtocolDto.DLNA) {
                    OutlinedTextField(value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = share, onValueChange = { share = it }, label = { Text("共享名 / 路径（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = rootPath, onValueChange = { rootPath = it }, label = { Text("相对子目录（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("匿名访问", color = palette.textPrimary, modifier = Modifier.weight(1f))
                        Switch(checked = anonymous, onCheckedChange = { anonymous = it })
                    }
                    if (!anonymous) {
                        OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            value = pass,
                            onValueChange = { pass = it },
                            label = { Text("密码") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                error?.let { Text(it, color = palette.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            Button(
                onClick = {
                    val srv = ServerTemplate(
                        id = initial.id,
                        protocol = protocol,
                        host = host.trim(),
                        port = if (protocol == LanProtocolDto.DLNA) 0 else port.toIntOrNull() ?: protocol.defaultPort,
                        share = share.trim(),
                        rootPath = rootPath.trim(),
                        displayName = displayName.trim(),
                        anonymous = if (protocol == LanProtocolDto.DLNA) true else anonymous,
                        user = if (anonymous) "" else user,
                        pass = if (anonymous) "" else pass,
                    )
                    error = onSave(srv)
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
            ) { Text("保存") }
        },
    )
}

@Composable
private fun LiveEditorDialog(
    initial: LiveSourceTemplate,
    state: CompanionUiState,
    onPreview: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (LiveSourceTemplate) -> String?,
) {
    val palette = LocalEaseBeamPalette.current
    var name by remember { mutableStateOf(initial.name) }
    var url by remember { mutableStateOf(initial.url) }
    var epgUrl by remember { mutableStateOf(initial.epgUrl.orEmpty()) }
    var ua by remember { mutableStateOf(initial.userAgent.orEmpty()) }
    var referer by remember { mutableStateOf(initial.referer.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    state.m3uPreviewStats?.epgUrl?.let { autoEpg ->
        if (epgUrl.isBlank()) epgUrl = autoEpg
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        title = { Text("直播源模板", color = palette.textPrimary) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("订阅地址（http/https）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(
                    onClick = { onPreview(url) },
                    enabled = !state.m3uPreviewLoading && url.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.m3uPreviewLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("解析预览并自动识别 EPG")
                    }
                }
                state.m3uPreviewStats?.let { stats ->
                    Text(
                        "识别到 ${stats.channelCount} 个频道 · ${stats.groupCount} 个分组${if (stats.epgUrl != null) " · 已自动填入 EPG" else ""}",
                        color = palette.accentReadable,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                state.m3uPreviewError?.let { Text(it, color = palette.error, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(value = epgUrl, onValueChange = { epgUrl = it }, label = { Text("EPG 地址（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = ua, onValueChange = { ua = it }, label = { Text("User-Agent（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = referer, onValueChange = { referer = it }, label = { Text("Referer（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                error?.let { Text(it, color = palette.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            Button(
                onClick = {
                    val lv = LiveSourceTemplate(
                        id = initial.id,
                        name = name.trim(),
                        url = url.trim(),
                        epgUrl = epgUrl.trim().ifEmpty { null },
                        userAgent = ua.trim().ifEmpty { null },
                        referer = referer.trim().ifEmpty { null },
                    )
                    error = onSave(lv)
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
            ) { Text("保存") }
        },
    )
}

@Composable
private fun PushWizardDialog(
    state: CompanionUiState,
    onDismiss: () -> Unit,
    onConfirm: (tvIds: Set<String>, mode: String, serverIds: Set<String>, liveIds: Set<String>) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var selectedTvs by remember { mutableStateOf(state.pairedTvs.map { it.instanceId }.toSet()) }
    var selectedServers by remember { mutableStateOf(state.servers.map { it.id }.toSet()) }
    var selectedLives by remember { mutableStateOf(state.liveSources.map { it.id }.toSet()) }
    var mode by remember { mutableStateOf("merge") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        title = { Text("一键下发配置", color = palette.textPrimary) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("目标电视", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                if (state.pairedTvs.isEmpty()) {
                    Text("请先配对至少一台电视", color = palette.error, style = MaterialTheme.typography.bodySmall)
                } else {
                    state.pairedTvs.forEach { tv ->
                        val checked = tv.instanceId in selectedTvs
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                selectedTvs = if (checked) selectedTvs - tv.instanceId else selectedTvs + tv.instanceId
                            },
                        ) {
                            Checkbox(checked = checked, onCheckedChange = {
                                selectedTvs = if (it) selectedTvs + tv.instanceId else selectedTvs - tv.instanceId
                            })
                            Text("${tv.name} (${tv.host})", color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text("下发策略", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("merge" to "合并保留现有", "replace" to "覆盖替换").forEach { (m, label) ->
                        val sel = mode == m
                        Surface(
                            color = if (sel) palette.accentDim else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .border(1.dp, if (sel) palette.accent else palette.divider, RoundedCornerShape(10.dp))
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { mode = m },
                        ) {
                            Text(label, color = if (sel) palette.textPrimary else palette.textSecondary, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                    }
                }
                Text("包含网络资源 (${selectedServers.size}/${state.servers.size})", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                state.servers.forEach { s ->
                    val checked = s.id in selectedServers
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Checkbox(checked = checked, onCheckedChange = {
                            selectedServers = if (it) selectedServers + s.id else selectedServers - s.id
                        })
                        Text(s.displayName.ifBlank { s.host }, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Text("包含直播源 (${selectedLives.size}/${state.liveSources.size})", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
                state.liveSources.forEach { l ->
                    val checked = l.id in selectedLives
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Checkbox(checked = checked, onCheckedChange = {
                            selectedLives = if (it) selectedLives + l.id else selectedLives - l.id
                        })
                        Text(l.name, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            Button(
                onClick = { onConfirm(selectedTvs, mode, selectedServers, selectedLives) },
                enabled = selectedTvs.isNotEmpty() && (selectedServers.isNotEmpty() || selectedLives.isNotEmpty()),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
            ) { Text("加密下发") }
        },
    )
}

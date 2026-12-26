package io.easebeam.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.easebeam.companion.contract.DiscoveredTv
import io.easebeam.companion.contract.PairedTvRecord
import io.easebeam.companion.state.CompanionUiState

@Composable
fun DevicesScreen(
    state: CompanionUiState,
    isWide: Boolean,
    onRefresh: () -> Unit,
    onSelectTv: (String) -> Unit,
    onRemoveTv: (String) -> Unit,
    onPairDiscovered: (DiscoveredTv) -> Unit,
    onManualPair: (host: String, port: String) -> Unit,
) {
    val pairedIds = remember(state.pairedTvs) { state.pairedTvs.map { it.instanceId }.toSet() }
    val unpairedFound = remember(state.discovered, pairedIds) {
        state.discovered.filter { it.instanceId !in pairedIds }
    }

    if (isWide) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PairedSection(state.pairedTvs, state.activeTv?.instanceId, state.activeOnline, onSelectTv, onRemoveTv)
            }
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DiscoveredSection(unpairedFound, state.isScanning, onRefresh, onPairDiscovered)
                ManualAddCard(state.manualAddLoading, state.manualAddError, onManualPair)
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            PairedSection(state.pairedTvs, state.activeTv?.instanceId, state.activeOnline, onSelectTv, onRemoveTv)
            DiscoveredSection(unpairedFound, state.isScanning, onRefresh, onPairDiscovered)
            ManualAddCard(state.manualAddLoading, state.manualAddError, onManualPair)
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PairedSection(
    paired: List<PairedTvRecord>,
    activeId: String?,
    activeOnline: Boolean,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Row(modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("已配对电视 · ${paired.size} 台", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
    }
    if (paired.isEmpty()) {
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "尚未配对电视。请确保手机与装有「逸映」的电视在同一 Wi-Fi，然后在下方发现列表中点击配对。",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary,
                modifier = Modifier.padding(16.dp),
            )
        }
    } else {
        paired.forEach { tv ->
            val selected = tv.instanceId == activeId
            Surface(
                color = if (selected) palette.accentDim else palette.surface,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (selected) Modifier.border(1.dp, palette.accent.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                        else Modifier,
                    )
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { onSelect(tv.instanceId) },
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (selected && activeOnline) palette.success else palette.textTertiary),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(tv.name, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${tv.host}:${tv.port} · ${tv.abi.ifBlank { "未知架构" }}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                        Text(
                            if (tv.codecInstalled) "解码包已安装 ${tv.codecVersion.orEmpty()}" else "未安装外置解码包",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (tv.codecInstalled) palette.accentReadable else palette.textTertiary,
                        )
                    }
                    IconButton(onClick = { onRemove(tv.instanceId) }) {
                        Icon(Icons.Rounded.Delete, contentDescription = "移除", tint = palette.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoveredSection(
    list: List<DiscoveredTv>,
    isScanning: Boolean,
    onRefresh: () -> Unit,
    onPair: (DiscoveredTv) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("局域网发现 · ${list.size} 台", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = onRefresh, shape = RoundedCornerShape(12.dp), modifier = Modifier.heightIn(min = 40.dp)) {
            if (isScanning) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = palette.accent)
            } else {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = palette.accent)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text("重新扫描")
        }
    }
    if (list.isEmpty()) {
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (isScanning) "正在扫描局域网内的逸映设备…" else "未发现未配对的逸映设备。若路由器开启 AP 隔离，可在下方手动输入 IP 配对。",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary,
                modifier = Modifier.padding(16.dp),
            )
        }
    } else {
        list.forEach { tv ->
            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Tv, contentDescription = null, tint = palette.accent, modifier = Modifier.size(28.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tv.name, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${tv.host}:${tv.port} · v${tv.appVersion.ifBlank { "?" }}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                    Button(
                        onClick = { onPair(tv) },
                        enabled = tv.enabled,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(if (tv.enabled) "配对" else "已关闭")
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualAddCard(
    loading: Boolean,
    error: String?,
    onManualPair: (String, String) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("49152") }
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("手动添加电视 IP", style = MaterialTheme.typography.titleSmall, color = palette.textPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("IP 地址") },
                    placeholder = { Text("192.168.1.23") },
                    singleLine = true,
                    modifier = Modifier.weight(1.7f),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("端口") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            if (!error.isNullOrBlank()) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = palette.error)
            }
            Button(
                onClick = { onManualPair(host, port) },
                enabled = !loading && host.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.bg)
                } else {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("连接并发起配对")
                }
            }
        }
    }
}

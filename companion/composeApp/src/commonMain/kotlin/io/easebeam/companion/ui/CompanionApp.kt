package io.easebeam.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.easebeam.companion.contract.FoldPosture
import io.easebeam.companion.contract.InstallerEntryPoint
import io.easebeam.companion.contract.StoreGuidedInstallerEntryPoint
import io.easebeam.companion.state.AppTab
import io.easebeam.companion.state.CompanionController
import kotlinx.coroutines.delay

@Composable
fun EaseBeamCompanionApp(
    controller: CompanionController,
    foldPosture: FoldPosture = FoldPosture(),
    installer: InstallerEntryPoint = StoreGuidedInstallerEntryPoint,
) {
    val state by controller.state.collectAsState()

    EaseBeamTheme(themeMode = state.prefs.themeMode) {
        val palette = LocalEaseBeamPalette.current

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        if (palette.isDark) listOf(Color(0xFF0C151D), palette.bg)
                        else listOf(Color(0xFFEAF2F9), palette.bg),
                    ),
                )
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding(),
        ) {
            if (!state.prefs.privacyAccepted) {
                PrivacyConsentScreen(onAccept = { controller.acceptPrivacy() })
            } else {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val isWide = maxWidth >= 600.dp
                    val isShortLandscape = maxHeight < 480.dp && maxWidth > maxHeight
                    val useRail = isWide || isShortLandscape

                    val body: @Composable () -> Unit = {
                        when (state.tab) {
                            AppTab.REMOTE -> RemoteScreen(
                                state = state,
                                isWide = isWide,
                                isShortLandscape = isShortLandscape,
                                foldPosture = foldPosture,
                                onAction = { act, seek, spd -> controller.sendKey(act, seek, spd) },
                                onSendText = { txt, rep -> controller.sendText(txt, rep) },
                                onSetRemoteMode = controller::setRemoteMode,
                                onOpenDevices = { controller.selectTab(AppTab.DEVICES) },
                            )
                            AppTab.RESOURCES -> ResourcesScreen(
                                state = state,
                                isWide = isWide,
                                onSaveServer = controller::saveServer,
                                onDeleteServer = controller::deleteServer,
                                onSaveLive = controller::saveLiveSource,
                                onDeleteLive = controller::deleteLiveSource,
                                onPreviewM3u = controller::previewM3u,
                                onClearPreview = controller::clearM3uPreview,
                                onPushConfig = controller::pushConfigToTvs,
                                onPullConfig = controller::pullConfigFromActiveTv,
                            )
                            AppTab.DEVICES -> DevicesScreen(
                                state = state,
                                isWide = isWide,
                                onRefresh = controller::startDiscovery,
                                onSelectTv = controller::selectActiveTv,
                                onRemoveTv = controller::removePairedTv,
                                onPairDiscovered = controller::startPairingWithDiscovered,
                                onManualPair = controller::addManualTvAndStartPairing,
                            )
                            AppTab.SETTINGS -> SettingsScreen(
                                state = state,
                                isWide = isWide,
                                installer = installer,
                                onSetTheme = controller::setThemeMode,
                                onSetHaptics = controller::setHaptics,
                                onSetRemoteMode = controller::setRemoteMode,
                                onSaveDeviceName = controller::updateClientName,
                            )
                        }
                    }

                    if (useRail) {
                        Row(modifier = Modifier.fillMaxSize()) {
                            SideNavRail(
                                activeTab = state.tab,
                                compactHeight = isShortLandscape,
                                onSelect = controller::selectTab,
                            )
                            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                CompanionHeader(state.activeTv?.name, state.activeOnline, showBrand = false)
                                Box(modifier = Modifier.weight(1f).fillMaxWidth()) { body() }
                            }
                        }
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            CompanionHeader(state.activeTv?.name, state.activeOnline, showBrand = true)
                            Box(modifier = Modifier.weight(1f).fillMaxWidth()) { body() }
                            BottomPillNav(
                                activeTab = state.tab,
                                onSelect = controller::selectTab,
                            )
                        }
                    }
                }
            }

            // 6 位配对码弹窗
            state.pairingTargetName?.let { targetName ->
                PairingPinDialog(
                    tvName = targetName,
                    loading = state.pairingInProgress,
                    error = state.pairingError,
                    onSubmit = controller::submitPairingPin,
                    onCancel = controller::cancelPairing,
                )
            }

            // 顶部轻提示 Toast
            state.toastMessage?.let { msg ->
                LaunchedEffect(msg) {
                    delay(2600L)
                    controller.clearToast()
                }
                Surface(
                    color = palette.surface2,
                    shape = RoundedCornerShape(18.dp),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 60.dp, start = 20.dp, end = 20.dp),
                ) {
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PrivacyConsentScreen(onAccept: () -> Unit) {
    val palette = LocalEaseBeamPalette.current
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth().border(1.dp, palette.divider, RoundedCornerShape(22.dp)),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                EaseBeamBrandMark(size = 56.dp)
                Text("欢迎使用逸映遥控", style = MaterialTheme.typography.headlineSmall, color = palette.textPrimary)
                Text(
                    "轻逸映照，安静抵达",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.accentReadable,
                )
                Text(
                    "在开始前，请了解本地网络权限与隐私承诺：\n\n" +
                        "1. 本应用无广告、无会员、无账号、无任何统计或崩溃上报 SDK。\n" +
                        "2. 点击同意后，仅会使用局域网 mDNS 与 HTTP 发现并控制同一 Wi-Fi 下的逸映接收端。\n" +
                        "3. 您的配对密钥与网络资源密码均加密保存在本机安全存储中，不会上传到任何服务器。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary,
                )
                Button(
                    onClick = onAccept,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) {
                    Text("同意并开始使用", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                }
            }
        }
    }
}

@Composable
private fun CompanionHeader(activeName: String?, online: Boolean, showBrand: Boolean) {
    val palette = LocalEaseBeamPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBrand) {
            EaseBeamBrandMark(size = 26.dp)
            Spacer(modifier = Modifier.width(8.dp))
            Text("逸映遥控", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary, maxLines = 1)
        }
        Spacer(modifier = Modifier.weight(1f))
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(20.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (online) palette.accent else palette.textTertiary),
                )
                Text(
                    text = activeName ?: "未连接电视",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BottomPillNav(activeTab: AppTab, onSelect: (AppTab) -> Unit) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = palette.surface.copy(alpha = 0.96f),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            AppTab.entries.forEach { tab ->
                val selected = tab == activeTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) palette.accent.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { onSelect(tab) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = tabIcon(tab),
                        contentDescription = tab.label,
                        tint = if (selected) palette.accentReadable else palette.textTertiary,
                        modifier = Modifier.size(21.dp),
                    )
                    Text(
                        tab.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) palette.textPrimary else palette.textTertiary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SideNavRail(
    activeTab: AppTab,
    compactHeight: Boolean,
    onSelect: (AppTab) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = palette.surface.copy(alpha = 0.92f),
        modifier = Modifier.width(if (compactHeight) 74.dp else 88.dp).fillMaxHeight(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(vertical = if (compactHeight) 10.dp else 20.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compactHeight) 6.dp else 12.dp),
        ) {
            if (!compactHeight) {
                EaseBeamBrandMark(size = 38.dp)
                Spacer(modifier = Modifier.height(10.dp))
            }
            AppTab.entries.forEach { tab ->
                val selected = tab == activeTab
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (selected) palette.accent.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { onSelect(tab) }
                        .padding(vertical = if (compactHeight) 8.dp else 11.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = tabIcon(tab),
                        contentDescription = tab.label,
                        tint = if (selected) palette.accentReadable else palette.textTertiary,
                        modifier = Modifier.size(if (compactHeight) 19.dp else 22.dp),
                    )
                    Text(
                        tab.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) palette.textPrimary else palette.textTertiary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingPinDialog(
    tvName: String,
    loading: Boolean,
    error: String?,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = palette.surface,
        title = { Text("配对 $tvName", color = palette.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请输入电视屏幕上显示的 6 位数字配对码", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(6) },
                    label = { Text("6 位配对码") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = palette.error, style = MaterialTheme.typography.bodySmall) }
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.accent)
                        Text("正在安全校验…", color = palette.textSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
        confirmButton = {
            Button(
                onClick = { onSubmit(pin) },
                enabled = !loading && pin.length == 6,
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
            ) { Text("确认配对") }
        },
    )
}

private fun tabIcon(tab: AppTab): ImageVector = when (tab) {
    AppTab.REMOTE -> Icons.Rounded.SettingsRemote
    AppTab.RESOURCES -> Icons.Rounded.Folder
    AppTab.DEVICES -> Icons.Rounded.Devices
    AppTab.SETTINGS -> Icons.Rounded.Settings
}

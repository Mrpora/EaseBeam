package io.easebeam.companion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.easebeam.companion.contract.InstallerEntryPoint
import io.easebeam.companion.contract.RemoteMode
import io.easebeam.companion.contract.ThemeMode
import io.easebeam.companion.network.UpdateChecker
import io.easebeam.companion.platform.AppLog
import io.easebeam.companion.platform.exportDiagLog
import io.easebeam.companion.state.CompanionUiState
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    state: CompanionUiState,
    isWide: Boolean,
    installer: InstallerEntryPoint,
    onSetTheme: (ThemeMode) -> Unit,
    onSetHaptics: (Boolean) -> Unit,
    onSetRemoteMode: (RemoteMode) -> Unit,
    onSaveDeviceName: (String) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var nameDraft by remember(state.prefs.clientDeviceName) { mutableStateOf(state.prefs.clientDeviceName) }

    val left: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("外观与操控", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text("主题模式", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ThemeMode.DARK to "深色",
                            ThemeMode.LIGHT to "浅色",
                            ThemeMode.SYSTEM to "跟随系统",
                        ).forEach { (m, label) ->
                            val sel = state.prefs.themeMode == m
                            Surface(
                                color = if (sel) palette.accentDim else palette.surface2,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onSetTheme(m) },
                            ) {
                                Text(
                                    label,
                                    color = if (sel) palette.accentReadable else palette.textSecondary,
                                    style = MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("按键震动反馈", color = palette.textPrimary, modifier = Modifier.weight(1f))
                        Switch(checked = state.prefs.hapticsEnabled, onCheckedChange = onSetHaptics)
                    }
                    Text("默认遥控方式", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(RemoteMode.DPAD to "方向盘", RemoteMode.TOUCHPAD to "触控板").forEach { (m, label) ->
                            val sel = state.prefs.remoteMode == m
                            Surface(
                                color = if (sel) palette.accentDim else palette.surface2,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onSetRemoteMode(m) },
                            ) {
                                Text(
                                    label,
                                    color = if (sel) palette.accentReadable else palette.textSecondary,
                                    style = MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                        }
                    }
                }
            }

            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("本机识别名（配对时显示在电视上）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it.take(32) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { onSaveDeviceName(nameDraft) },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("保存名称") }
                }
            }
        }
    }

    val right: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (installer.supportsDirectAdbInstall) {
                installer.RenderInstallerCard()
            } else {
                Surface(
                    color = palette.surface,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("电视端安装指引", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text(
                            "1. 在电脑下载与电视 CPU 架构匹配的逸映 TV APK，拷入 U 盘后插入电视安装（首次需在电视允许安装未知来源应用）。\n2. 打开电视上的「逸映」，确保手机与电视连接同一 Wi-Fi。\n3. 如需软解 DTS/AC3/TrueHD 音轨，可在电脑端按仓库 codec/Dockerfile 自行编译外置解码包 APK 并安装到电视。\n4. 本商店版本不含外部 APK 下载或 ADB 侧载功能，完全符合应用商店合规规范。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
            }

            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("隐私与开源声明", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "• 零广告、零会员、零遥测、零账号。\n• 所有配对密钥与资源密码仅保存在本机安全存储（Android Keystore / iOS Keychain）。\n• 本应用（逸映遥控）以 Apache-2.0 协议开源；电视接收端「逸映」以 GPL-3.0 协议开源，双方仅通过局域网协议通信。\n• 解码标准专利（HEVC/DTS/AC-3/EAC-3 等）由相关权利人持有，本应用不授予任何第三方专利许可。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
            }

            var exportStatus by remember { mutableStateOf<String?>(null) }
            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("诊断与日志", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "仅保存在本地或通过系统分享导出，已自动脱敏地址、Token 与凭据，不会自动上传到任何服务器。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    Button(
                        onClick = {
                            AppLog.info("Diag", "manual export requested")
                            val summary = buildString {
                                appendLine("pairedTvs=${state.pairedTvs.size} discovered=${state.discovered.size}")
                                appendLine("servers=${state.servers.size} liveSources=${state.liveSources.size}")
                                appendLine("activeOnline=${state.activeOnline} theme=${state.prefs.themeMode} remoteMode=${state.prefs.remoteMode}")
                                state.activeInfo?.let {
                                    appendLine("activeTvVersion=${it.appVersion} abi=${it.abi} codecInstalled=${it.codecInstalled} codecVer=${it.codecVersion}")
                                }
                            }
                            exportStatus = exportDiagLog(summary).fold(
                                onSuccess = { it },
                                onFailure = { "导出失败：${it.message ?: it::class.simpleName}" },
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("导出诊断日志") }
                    exportStatus?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                }
            }

            val uriHandler = LocalUriHandler.current
            val scope = rememberCoroutineScope()
            var mirrorDraft by remember { mutableStateOf(UpdateChecker.DEFAULT_MIRROR_PREFIX) }
            var checkingUpdate by remember { mutableStateOf(false) }
            var updateMsg by remember { mutableStateOf<String?>(null) }
            var updateUrl by remember { mutableStateOf<String?>(null) }

            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("检查更新", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "仅在手动点击时请求 GitHub Releases（主源失败自动切换备用国内镜像）。电视端保持零外联，建议在此统一查看新版本。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    OutlinedTextField(
                        value = mirrorDraft,
                        onValueChange = { mirrorDraft = it.trim() },
                        label = { Text("备用国内镜像前缀（HTTPS）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = !checkingUpdate,
                            onClick = {
                                checkingUpdate = true
                                updateMsg = "正在检查 GitHub 最新版本…"
                                updateUrl = null
                                scope.launch {
                                    val checker = UpdateChecker()
                                    val res = checker.checkLatest(UpdateChecker.CURRENT_VERSION, mirrorDraft)
                                    checkingUpdate = false
                                    res.onSuccess { r ->
                                        val via = if (r.usedMirror) "（通过备用镜像）" else ""
                                        if (r.hasUpdate) {
                                            updateMsg = "发现新版本 ${r.latest.tagName}$via，当前 v${r.currentVersion}"
                                            updateUrl = r.latest.htmlUrl.ifBlank { UpdateChecker.RELEASES_PAGE_URL }
                                        } else {
                                            updateMsg = "已是最新版本 v${r.currentVersion}$via"
                                            updateUrl = null
                                        }
                                    }.onFailure { err ->
                                        updateMsg = "检查失败：${err.message ?: err::class.simpleName}（可点击下方手动打开）"
                                        updateUrl = UpdateChecker.RELEASES_PAGE_URL
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text(if (checkingUpdate) "检查中…" else "检查更新") }
                        updateUrl?.let { target ->
                            Text(
                                "打开发布页",
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.accentReadable,
                                modifier = Modifier.clickable {
                                    runCatching { uriHandler.openUri(target) }
                                },
                            )
                        }
                    }
                    updateMsg?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                }
            }

            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("关于 · v1.1.1", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                    Text(
                        "作者：Mr.Pora（mrpora@163.com）\nAgent 开发工程师 / Vibe Coding 深度用户",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    Text(
                        "作者主页：https://github.com/Mrpora",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.accentReadable,
                        modifier = Modifier.clickable {
                            runCatching { uriHandler.openUri("https://github.com/Mrpora") }
                        },
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text("版本更新记录", style = MaterialTheme.typography.labelLarge, color = palette.textPrimary)
                    Text(
                        "v1.1.1\n• 新增手动检查更新（GitHub 官方源 + 备用国内镜像）\n• 修复了一些问题\n\nv1.1.0\n• 新增本地脱敏诊断日志导出（支持系统分享）\n• 修复了一些问题\n\nv1.0.0\n• 局域网设备探测与 companion-v1 加密配对\n• 应用内方向盘/触控板遥控与文本输入\n• 网络资源与直播源一键配置推送\n• 手机 / 折叠屏 / 平板 / iPad 多形态自适应\n• direct 变体无线 ADB 安装助手\n• 修复了一些问题",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
            }
        }
    }

    if (isWide) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) { left() }
            Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) { right() }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            left()
            right()
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

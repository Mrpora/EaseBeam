package io.easebeam.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.easebeam.companion.contract.FoldPosture
import io.easebeam.companion.contract.RemoteMode
import io.easebeam.companion.state.CompanionUiState
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
fun RemoteScreen(
    state: CompanionUiState,
    isWide: Boolean,
    isShortLandscape: Boolean,
    foldPosture: FoldPosture,
    onAction: (action: String, seekMs: Long?, speed: Float?) -> Unit,
    onSendText: (text: String, replaceAll: Boolean) -> Unit,
    onSetRemoteMode: (RemoteMode) -> Unit,
    onOpenDevices: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var showTextSheet by remember { mutableStateOf(false) }

    when {
        // 折叠屏半折悬停（Tabletop）：上屏柔和状态台，严格避让铰链，下屏精工平放遥控器
        foldPosture.isTabletop -> {
            Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    HeroStatusCard(state, large = false, onOpenDevices = onOpenDevices) { showTextSheet = true }
                    PlaybackCard(state, onAction)
                    if (showTextSheet || state.activeInfo?.textInputFocused == true) {
                        QuickTextBar(
                            isPassword = state.activeInfo?.textInputIsPassword == true,
                            onSend = { txt, rep -> onSendText(txt, rep); showTextSheet = false },
                            onClose = { showTextSheet = false },
                        )
                    }
                }
                Spacer(
                    modifier = Modifier.height(
                        (foldPosture.hingeBottomDp - foldPosture.hingeTopDp).coerceAtLeast(24f).dp,
                    ),
                )
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RemoteModePad(state.prefs.remoteMode, padSize = 192.dp, onAction = onAction)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        SystemKeyPillBar(onAction)
                        RockerControlStrip(onAction)
                    }
                }
            }
        }

        // 矮屏横屏 / 书本态 / 平板 & iPad 双手操作精工控制台
        isWide || isShortLandscape || foldPosture.isBook -> {
            val hingeGap = if (foldPosture.isBook) {
                (foldPosture.hingeRightDp - foldPosture.hingeLeftDp).coerceAtLeast(24f).dp
            } else 20.dp
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = if (isShortLandscape) 16.dp else 28.dp, vertical = if (isShortLandscape) 8.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 左手拇指区：柔和圆盘方向盘 / 触控板
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ModeSegmentSwitch(state.prefs.remoteMode, onSetRemoteMode)
                    RemoteModePad(
                        mode = state.prefs.remoteMode,
                        padSize = if (isShortLandscape) 208.dp else 268.dp,
                        onAction = onAction,
                    )
                }

                Spacer(modifier = Modifier.width(hingeGap))

                // 中央光感舞台区（仅平板/iPad 宽屏展示；矮屏横屏走双手双栏避免挤压与裁切）
                val showThreeColumns = isWide && !isShortLandscape && !foldPosture.isBook
                if (showThreeColumns) {
                    Column(
                        modifier = Modifier.weight(1.15f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                    ) {
                        HeroStatusCard(state, large = true, onOpenDevices = onOpenDevices) { showTextSheet = !showTextSheet }
                        PlaybackCard(state, onAction)
                        if (showTextSheet || state.activeInfo?.textInputFocused == true) {
                            QuickTextBar(
                                isPassword = state.activeInfo?.textInputIsPassword == true,
                                onSend = { txt, rep -> onSendText(txt, rep); showTextSheet = false },
                                onClose = { showTextSheet = false },
                            )
                        }
                        if (state.activeInfo?.activeScreen == "PLAYER_LIVE") {
                            LiveQuickRow(onAction)
                        }
                    }
                    Spacer(modifier = Modifier.width(20.dp))
                }

                // 右手拇指区：系统胶囊 + 实体感双翘板（音量 / 频道）+ 文字直输
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(if (isShortLandscape) 8.dp else 18.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (!showThreeColumns && !isShortLandscape) {
                        HeroStatusCard(state, large = false, onOpenDevices = onOpenDevices) { showTextSheet = !showTextSheet }
                    }
                    if (!showThreeColumns && (showTextSheet || state.activeInfo?.textInputFocused == true)) {
                        QuickTextBar(
                            isPassword = state.activeInfo?.textInputIsPassword == true,
                            onSend = { txt, rep -> onSendText(txt, rep); showTextSheet = false },
                            onClose = { showTextSheet = false },
                        )
                    }
                    SystemKeyPillBar(onAction, modifier = Modifier.widthIn(max = 320.dp))
                    DualVerticalRockers(onAction, compact = isShortLandscape)
                    TonalPillButton(
                        icon = Icons.Rounded.Keyboard,
                        label = "发送文字到电视",
                        accentTint = state.activeInfo?.textInputFocused == true,
                        modifier = Modifier.widthIn(max = 280.dp).fillMaxWidth(),
                        onClick = { showTextSheet = !showTextSheet },
                    )
                }
            }
        }

        // 手机竖屏 / 折叠外屏：上方柔和氛围状态舞台，下方无边框精工单手遥控区
        else -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                HeroStatusCard(
                    state = state,
                    large = true,
                    onOpenDevices = onOpenDevices,
                    onQuickText = { showTextSheet = !showTextSheet },
                )
                PlaybackCard(state, onAction)
                if (showTextSheet || state.activeInfo?.textInputFocused == true) {
                    QuickTextBar(
                        isPassword = state.activeInfo?.textInputIsPassword == true,
                        onSend = { txt, rep -> onSendText(txt, rep); showTextSheet = false },
                        onClose = { showTextSheet = false },
                    )
                }

                // 平衡呼吸留白 + 柔和下沉至舒适拇指弧区（不显得上半截死黑空洞）
                Spacer(modifier = Modifier.weight(1f, fill = true))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ModeSegmentSwitch(state.prefs.remoteMode, onSetRemoteMode)
                    TonalPillButton(
                        icon = Icons.Rounded.Keyboard,
                        label = if (state.activeInfo?.textInputFocused == true) "点此输入" else "输文字",
                        accentTint = state.activeInfo?.textInputFocused == true,
                        onClick = { showTextSheet = !showTextSheet },
                    )
                }

                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    RemoteModePad(state.prefs.remoteMode, padSize = 248.dp, onAction = onAction)
                }

                SystemKeyPillBar(onAction)

                RockerControlStrip(onAction)

                if (state.activeInfo?.activeScreen == "PLAYER_LIVE") {
                    LiveQuickRow(onAction)
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }
}

/** 柔和光晕状态舞台卡（无生硬 1px 线框，呼应逸映 TV 端安静光聚美学）。 */
@Composable
private fun HeroStatusCard(
    state: CompanionUiState,
    large: Boolean,
    onOpenDevices: () -> Unit,
    onQuickText: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    val tv = state.activeTv
    val online = state.activeOnline
    val glowColor = if (online) palette.accent.copy(alpha = if (palette.isDark) 0.18f else 0.10f)
    else palette.accent.copy(alpha = if (palette.isDark) 0.08f else 0.05f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    colors = if (palette.isDark) {
                        listOf(Color(0xFF1A2833), Color(0xFF141C22))
                    } else {
                        listOf(Color(0xFFFFFFFF), Color(0xFFEBF3FA))
                    },
                ),
            )
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(glowColor, Color.Transparent),
                        center = Offset(size.width * 0.88f, size.height * 0.10f),
                        radius = size.maxDimension * 0.95f,
                    ),
                )
            }
            .clickable(onClick = onOpenDevices)
            .padding(horizontal = 20.dp, vertical = if (large) 20.dp else 14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(if (large) 12.dp else 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(if (online) palette.accent.copy(alpha = 0.20f) else palette.surface2),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tv,
                        contentDescription = null,
                        tint = if (online) palette.accentReadable else palette.textTertiary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tv?.name ?: "未连接电视",
                        style = if (large) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                        color = palette.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            tv == null -> "轻点配对同一 Wi-Fi 下的逸映接收端"
                            online -> "${screenLabel(state.activeInfo?.activeScreen)} · ${tv.host}:${tv.port}"
                            else -> "离线 · 等待设备上线"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(if (online) palette.success else palette.textTertiary.copy(alpha = 0.55f)),
                )
            }

            if (large && tv == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "轻逸映照，安静抵达",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Surface(
                        color = palette.accent.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(
                            "去配对",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.accentReadable,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }
                }
            } else if (state.activeInfo?.textInputFocused == true) {
                Surface(
                    color = palette.accent.copy(alpha = 0.18f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onQuickText),
                ) {
                    Text(
                        "检测到电视输入框已聚焦 · 点此直输",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentReadable,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackCard(
    state: CompanionUiState,
    onAction: (String, Long?, Float?) -> Unit,
) {
    val pb = state.activeInfo?.playback ?: return
    val palette = LocalEaseBeamPalette.current
    var sliderDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(0f) }
    val pos = if (sliderDragging) dragPos else pb.positionMs.toFloat()
    val dur = pb.durationMs.coerceAtLeast(0L).toFloat()

    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (pb.isLive) Icons.Rounded.LiveTv else Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = pb.title.ifBlank { if (pb.isLive) "直播播放中" else "正在播放" },
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(palette.accent)
                        .clickable { onAction("PLAY_PAUSE", null, null) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (pb.state == "PLAYING") Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "播放或暂停",
                        tint = Color(0xFF031826),
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            if (!pb.isLive && dur > 0f) {
                Slider(
                    value = pos.coerceIn(0f, dur),
                    onValueChange = { sliderDragging = true; dragPos = it },
                    onValueChangeFinished = {
                        sliderDragging = false
                        onAction("SEEK_TO", dragPos.toLong(), null)
                    },
                    valueRange = 0f..dur,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.accent,
                        activeTrackColor = palette.accent,
                        inactiveTrackColor = palette.surface2,
                    ),
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatMs(pos.toLong()), style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    Text(formatMs(dur.toLong()), style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
            }
        }
    }
}

@Composable
private fun QuickTextBar(
    isPassword: Boolean,
    onSend: (String, Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var text by remember { mutableStateOf("") }
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(if (isPassword) "输入密码（不记日志）" else "输入 URL / 账号 / 名称") },
                    singleLine = true,
                    visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (text.isNotEmpty()) { onSend(text, true); text = "" } }),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { onSend(text, true); text = "" },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.heightIn(min = 52.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "发送", modifier = Modifier.size(18.dp))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onSend(text, false); text = "" }) { Text("追加输入") }
                TextButton(onClick = onClose) { Text("收起", color = palette.textSecondary) }
            }
        }
    }
}

/** 柔和无框分段开关（去除生硬边框）。 */
@Composable
private fun ModeSegmentSwitch(
    mode: RemoteMode,
    onSetMode: (RemoteMode) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(22.dp),
    ) {
        Row(modifier = Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            listOf(RemoteMode.DPAD to "方向盘", RemoteMode.TOUCHPAD to "触控板").forEach { (m, label) ->
                val selected = mode == m
                Surface(
                    color = if (selected) palette.accentDim else Color.Transparent,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onSetMode(m) },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) palette.accentReadable else palette.textSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteModePad(
    mode: RemoteMode,
    padSize: Dp,
    onAction: (String, Long?, Float?) -> Unit,
) {
    if (mode == RemoteMode.TOUCHPAD) {
        TouchpadSurface(padSize, onAction)
    } else {
        DPadSurface(padSize, onAction)
    }
}

/** 精工立体质感圆盘方向键：柔和渐变深槽 + 光感居中确认钮（无死板灰线框）。 */
@Composable
private fun DPadSurface(
    size: Dp,
    onAction: (String, Long?, Float?) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    val outerBrush = if (palette.isDark) {
        Brush.verticalGradient(listOf(Color(0xFF212E38), Color(0xFF141C23)))
    } else {
        Brush.verticalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFE3ECF5)))
    }
    val innerRim = if (palette.isDark) Color(0xFF0E1419) else Color(0xFFD5E1ED)
    val okInteraction = remember { MutableInteractionSource() }
    val okPressed by okInteraction.collectIsPressedAsState()

    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(outerBrush)
            .drawBehind {
                // 顶部微妙高光弧感
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = if (palette.isDark) 0.06f else 0.55f), Color.Transparent),
                        center = Offset(this.size.width * 0.5f, this.size.height * 0.14f),
                        radius = this.size.width * 0.58f,
                    ),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        // 四向柔和细刻痕
        RepeatableIconButton(
            icon = Icons.Rounded.KeyboardArrowUp,
            desc = "上",
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp).size(size * 0.30f),
            onFire = { onAction("DPAD_UP", null, null) },
        )
        RepeatableIconButton(
            icon = Icons.Rounded.KeyboardArrowDown,
            desc = "下",
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp).size(size * 0.30f),
            onFire = { onAction("DPAD_DOWN", null, null) },
        )
        RepeatableIconButton(
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
            desc = "左",
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp).size(size * 0.30f),
            onFire = { onAction("DPAD_LEFT", null, null) },
        )
        RepeatableIconButton(
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            desc = "右",
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp).size(size * 0.30f),
            onFire = { onAction("DPAD_RIGHT", null, null) },
        )

        // 中央光环凹槽 + 实心质感 OK 键
        val okWellSize = size * 0.41f
        val okBtnSize = size * 0.35f
        Box(
            modifier = Modifier.size(okWellSize).clip(CircleShape).background(innerRim),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(okBtnSize)
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            if (okPressed) {
                                listOf(palette.accent, Color(0xFF1F93CB))
                            } else if (palette.isDark) {
                                listOf(Color(0xFF214A66), Color(0xFF163245))
                            } else {
                                listOf(Color(0xFF38B6F0), Color(0xFF168EC6))
                            },
                        ),
                    )
                    .border(
                        width = 1.dp,
                        color = palette.accent.copy(alpha = if (okPressed) 0.95f else 0.42f),
                        shape = CircleShape,
                    )
                    .clickable(interactionSource = okInteraction, indication = null) {
                        onAction("OK", null, null)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "确认",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 17.sp),
                    color = if (okPressed || !palette.isDark) Color.White else palette.textPrimary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun TouchpadSurface(
    size: Dp,
    onAction: (String, Long?, Float?) -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    var dxAccum by remember { mutableFloatStateOf(0f) }
    var dyAccum by remember { mutableFloatStateOf(0f) }
    val threshold = 64f
    Box(
        modifier = Modifier
            .size(width = size * 1.12f, height = size * 0.90f)
            .clip(RoundedCornerShape(30.dp))
            .background(
                Brush.verticalGradient(
                    if (palette.isDark) listOf(Color(0xFF1D2933), Color(0xFF141C22))
                    else listOf(Color(0xFFFFFFFF), Color(0xFFE7EFF7)),
                ),
            )
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onAction("OK", null, null) },
                    onDoubleTap = { onAction("BACK", null, null) },
                )
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { dxAccum = 0f; dyAccum = 0f },
                    onDrag = { _, drag ->
                        dxAccum += drag.x
                        dyAccum += drag.y
                        if (abs(dxAccum) >= threshold && abs(dxAccum) >= abs(dyAccum)) {
                            onAction(if (dxAccum > 0) "DPAD_RIGHT" else "DPAD_LEFT", null, null)
                            dxAccum = 0f; dyAccum = 0f
                        } else if (abs(dyAccum) >= threshold) {
                            onAction(if (dyAccum > 0) "DPAD_DOWN" else "DPAD_UP", null, null)
                            dxAccum = 0f; dyAccum = 0f
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.TouchApp, contentDescription = null, tint = palette.accentReadable, modifier = Modifier.size(34.dp))
            Text("滑动方向 · 单击确认 · 双击返回", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
    }
}

@Composable
private fun RepeatableIconButton(
    icon: ImageVector,
    desc: String,
    modifier: Modifier,
    onFire: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(if (pressed) palette.accent.copy(alpha = 0.22f) else Color.Transparent)
            .pointerInput(onFire) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    onFire()
                    val repeatJob = scope.launch {
                        delay(350L)
                        while (true) {
                            onFire()
                            delay(115L)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeatJob.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = desc,
            tint = if (pressed) palette.accentReadable else palette.textPrimary.copy(alpha = 0.90f),
            modifier = Modifier.size(34.dp),
        )
    }
}

/** 一体化系统键胶囊条（返回 / 主页 / 菜单，柔和底色无散碎线框）。 */
@Composable
private fun SystemKeyPillBar(
    onAction: (String, Long?, Float?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(22.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(4.dp)) {
            PillSegmentKey(Icons.AutoMirrored.Rounded.ArrowBack, "返回", Modifier.weight(1f)) { onAction("BACK", null, null) }
            PillSegmentKey(Icons.Rounded.Home, "主页", Modifier.weight(1f)) { onAction("HOME", null, null) }
            PillSegmentKey(Icons.Rounded.Menu, "菜单", Modifier.weight(1f)) { onAction("MENU", null, null) }
        }
    }
}

/** 手机底排双翘板控制条（音量翘板 + 静音 + 频道列表）。 */
@Composable
private fun RockerControlStrip(onAction: (String, Long?, Float?) -> Unit) {
    val palette = LocalEaseBeamPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 音量一体胶囊
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.weight(1.5f).heightIn(min = 56.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp).clickable { onAction("VOL_DOWN", null, null) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.VolumeDown, contentDescription = "音量-", tint = palette.textPrimary)
                }
                Box(modifier = Modifier.width(1.dp).height(22.dp).background(palette.divider.copy(alpha = 0.6f)))
                Box(
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp).clickable { onAction("VOL_UP", null, null) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = "音量+", tint = palette.textPrimary)
                }
            }
        }
        // 静音圆钮
        Surface(
            color = palette.surface,
            shape = CircleShape,
            modifier = Modifier.size(56.dp).clip(CircleShape).clickable { onAction("MUTE_TOGGLE", null, null) },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Rounded.VolumeOff, contentDescription = "静音", tint = palette.textSecondary, modifier = Modifier.size(22.dp))
            }
        }
        // 频道胶囊
        Surface(
            color = palette.surface,
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.weight(1f).heightIn(min = 56.dp).clip(RoundedCornerShape(22.dp)).clickable { onAction("CHANNEL_LIST_TOGGLE", null, null) },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                Icon(Icons.Rounded.LiveTv, contentDescription = null, tint = palette.accentReadable, modifier = Modifier.size(18.dp))
                Text("频道", style = MaterialTheme.typography.labelLarge, color = palette.textPrimary, maxLines = 1)
            }
        }
    }
}

/** 平板/横屏双手模式：仿真实体遥控器双竖向翘板（左音量、中静音/播放、右换台）。 */
@Composable
private fun DualVerticalRockers(
    onAction: (String, Long?, Float?) -> Unit,
    compact: Boolean,
) {
    val palette = LocalEaseBeamPalette.current
    val rockerHeight = if (compact) 104.dp else 156.dp
    Row(
        modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VerticalRocker(
            topIcon = Icons.Rounded.Add,
            bottomIcon = Icons.Rounded.Remove,
            label = "音量",
            height = rockerHeight,
            onTop = { onAction("VOL_UP", null, null) },
            onBottom = { onAction("VOL_DOWN", null, null) },
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                color = palette.accentDim,
                shape = CircleShape,
                modifier = Modifier.size(if (compact) 44.dp else 58.dp).clip(CircleShape).clickable { onAction("PLAY_PAUSE", null, null) },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = "播放/暂停", tint = palette.accentReadable, modifier = Modifier.size(if (compact) 22.dp else 26.dp))
                }
            }
            Surface(
                color = palette.surface,
                shape = CircleShape,
                modifier = Modifier.size(if (compact) 40.dp else 50.dp).clip(CircleShape).clickable { onAction("MUTE_TOGGLE", null, null) },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.AutoMirrored.Rounded.VolumeOff, contentDescription = "静音", tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                }
            }
            Surface(
                color = palette.surface,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { onAction("CHANNEL_LIST_TOGGLE", null, null) },
            ) {
                Text(
                    "频道",
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.textPrimary,
                    modifier = Modifier.padding(horizontal = if (compact) 10.dp else 14.dp, vertical = if (compact) 5.dp else 8.dp),
                    maxLines = 1,
                )
            }
        }
        VerticalRocker(
            topIcon = Icons.Rounded.KeyboardArrowUp,
            bottomIcon = Icons.Rounded.KeyboardArrowDown,
            label = "换台",
            height = rockerHeight,
            onTop = { onAction("CHANNEL_UP", null, null) },
            onBottom = { onAction("CHANNEL_DOWN", null, null) },
        )
    }
}

@Composable
private fun VerticalRocker(
    topIcon: ImageVector,
    bottomIcon: ImageVector,
    label: String,
    height: Dp,
    onTop: () -> Unit,
    onBottom: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(32.dp),
        modifier = Modifier.width(68.dp).height(height),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().clickable(onClick = onTop),
                contentAlignment = Alignment.Center,
            ) {
                Icon(topIcon, contentDescription = "$label+", tint = palette.textPrimary, modifier = Modifier.size(24.dp))
            }
            Text(label, style = MaterialTheme.typography.labelMedium, color = palette.textTertiary, maxLines = 1)
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().clickable(onClick = onBottom),
                contentAlignment = Alignment.Center,
            ) {
                Icon(bottomIcon, contentDescription = "$label-", tint = palette.textPrimary, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun PillSegmentKey(
    icon: ImageVector,
    label: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, contentDescription = label, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = palette.textSecondary, maxLines = 1)
    }
}

@Composable
private fun TonalPillButton(
    icon: ImageVector,
    label: String,
    accentTint: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalEaseBeamPalette.current
    Surface(
        color = if (accentTint) palette.accentDim else palette.surface,
        shape = RoundedCornerShape(22.dp),
        modifier = modifier.clip(RoundedCornerShape(22.dp)).clickable(onClick = onClick).heightIn(min = 42.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        ) {
            Icon(icon, contentDescription = null, tint = if (accentTint) palette.accentReadable else palette.accent, modifier = Modifier.size(17.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = palette.textPrimary, maxLines = 1)
        }
    }
}

@Composable
private fun LiveQuickRow(onAction: (String, Long?, Float?) -> Unit) {
    val palette = LocalEaseBeamPalette.current
    Surface(color = palette.surface, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().padding(4.dp)) {
            listOf("LINE_PREV" to "上一线", "CHANNEL_LIST_TOGGLE" to "频道列表", "LINE_NEXT" to "下一线").forEach { (act, label) ->
                Box(
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable { onAction(act, null, null) }.padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = palette.textPrimary, maxLines = 1)
                }
            }
        }
    }
}

private fun screenLabel(code: String?): String = when (code) {
    "HOME" -> "主页"
    "BROWSE" -> "浏览资源"
    "PLAYER_VOD" -> "播放中"
    "PLAYER_LIVE" -> "直播中"
    "CAST" -> "投屏中"
    "DIALOG" -> "弹窗中"
    else -> "已连接"
}

private fun formatMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    fun two(v: Long) = if (v < 10) "0$v" else "$v"
    return if (h > 0) "$h:${two(m)}:${two(s)}" else "${two(m)}:${two(s)}"
}

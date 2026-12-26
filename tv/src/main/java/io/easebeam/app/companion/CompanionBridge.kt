package io.easebeam.app.companion

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.easebeam.app.CastBus
import io.easebeam.app.Prefs
import io.easebeam.app.ReceiverService
import io.easebeam.app.codec.CodecPack
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.live.data.LiveSourceStore
import io.easebeam.app.ui.home.M3HomeActivity
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * TV 端配套遥控桥：单例装配 [CompanionStore] / [CompanionPairingManager] /
 * [CompanionApiHandler] / [CompanionNsdRegistrar]，并将指令有界投递到主线程。
 *
 * 线程模型：
 * - `infoSnapshot()` 仅读 `@Volatile` 与安全字段，绝不阻塞主线程；
 * - `executeControl()` 对主线程执行设 `2s` 有界等待，超时回 `503` 防占满 `ControlServer` 连接池；
 * - 日志绝不输出 PIN、sessionKey、密码或 `INPUT_TEXT` 文本内容。
 */
object CompanionBridge {

    private const val CONTROL_TIMEOUT_MS = 2_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val configListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var appContext: android.content.Context? = null
        private set

    @Volatile
    var store: CompanionStore? = null
        private set

    @Volatile
    var pairing: CompanionPairingManager? = null
        private set

    @Volatile
    var apiHandler: CompanionApiHandler? = null
        private set

    @Volatile
    var onShowPairingDialog: ((CompanionPairingManager.PairingUiState) -> Unit)? = null

    @Volatile
    var onDismissPairingDialog: ((pairId: String) -> Unit)? = null

    @Volatile
    var onPlaybackControl: ((CompanionApiHandler.ControlCommand) -> CompanionApiHandler.ControlOutcome?)? = null

    @Volatile
    var onVolumeControl: ((action: String) -> CompanionApiHandler.ControlOutcome?)? = null

    @Volatile
    var playbackSnapshotProvider: (() -> CompanionApiHandler.PlaybackSummary?)? = null

    @Volatile
    private var textFocusCached: Pair<Boolean, Boolean> = false to false

    @Volatile
    private var appVersionCached: String = "0.1.0-m1"

    @Volatile
    private var abiCached: String = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()

    @Volatile
    private var nsdRegistrar: CompanionNsdRegistrar? = null

    fun init(context: android.content.Context, prefs: Prefs, allowLoopback: Boolean = false): CompanionApiHandler {
        val ctx = context.applicationContext
        appContext = ctx
        apiHandler?.let { return it }
        synchronized(this) {
            apiHandler?.let { return it }
            appVersionCached = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.1.0-m1"
            }.getOrDefault("0.1.0-m1")
            val vault = CredVault(ctx)
            val st = CompanionStore(prefs, vault)
            val ss = ServerStore(prefs, vault)
            val ls = LiveSourceStore(prefs)
            val pm = CompanionPairingManager(
                store = st,
                onPairingUiRequested = { state ->
                    mainHandler.post { onShowPairingDialog?.invoke(state) }
                },
                onPairingUiDismissed = { pairId ->
                    mainHandler.post { onDismissPairingDialog?.invoke(pairId) }
                },
            )
            val handler = CompanionApiHandler(
                store = st,
                pairing = pm,
                infoProvider = { buildInfo(ctx, prefs, st) },
                controlExecutor = { cmd -> executeControl(cmd) },
                serverStore = ss,
                liveStore = ls,
                prefs = prefs,
                onConfigUpdated = {
                    mainHandler.post {
                        refreshMdns(prefs)
                        configListeners.forEach { runCatching { it() } }
                    }
                },
                allowLoopback = allowLoopback,
            )
            store = st
            pairing = pm
            apiHandler = handler
            if (nsdRegistrar == null) {
                nsdRegistrar = CompanionNsdRegistrar(ctx)
            }
            return handler
        }
    }

    fun addConfigListener(listener: () -> Unit) {
        configListeners.add(listener)
    }

    fun removeConfigListener(listener: () -> Unit) {
        configListeners.remove(listener)
    }

    fun updateTextFocus(focused: Boolean, isPassword: Boolean) {
        textFocusCached = focused to isPassword
    }

    fun refreshMdns(prefs: Prefs) {
        val ctx = appContext ?: return
        val st = store ?: return
        val port = CastBus.httpPort
        if (port <= 0) return
        val codec = runCatching { CodecPack.info(ctx) }.getOrNull()
        nsdRegistrar?.register(
            CompanionNsdRegistrar.TxtSnapshot(
                instanceId = st.instanceId(),
                name = prefs.deviceName,
                port = port,
                appVersion = appVersionCached,
                abi = abiCached,
                codecInstalled = codec != null,
                codecVersion = codec?.versionName,
                enabled = st.enabled,
            ),
        )
    }

    fun stopMdns() {
        nsdRegistrar?.unregister()
    }

    private fun buildInfo(
        ctx: android.content.Context,
        prefs: Prefs,
        st: CompanionStore,
    ): CompanionApiHandler.CompanionInfo {
        val codec = runCatching { CodecPack.info(ctx) }.getOrNull()
        val (focused, isPwd) = textFocusCached
        return CompanionApiHandler.CompanionInfo(
            instanceId = st.instanceId(),
            name = prefs.deviceName,
            appVersion = appVersionCached,
            abi = abiCached,
            codecInstalled = codec != null,
            codecVersion = codec?.versionName,
            companionEnabled = st.enabled,
            activeScreen = if (CompanionWindowTracker.isShowingDialog()) "DIALOG" else CompanionWindowTracker.activeScreen,
            playback = runCatching { playbackSnapshotProvider?.invoke() }.getOrNull(),
            textInputFocused = focused,
            textInputIsPassword = isPwd,
        )
    }

    private fun executeControl(cmd: CompanionApiHandler.ControlCommand): CompanionApiHandler.ControlOutcome {
        val ref = AtomicReference<CompanionApiHandler.ControlOutcome>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                ref.set(runControlOnMain(cmd))
            } catch (t: Throwable) {
                ref.set(
                    CompanionApiHandler.ControlOutcome(
                        500,
                        "Internal Server Error",
                        t.message ?: t.javaClass.simpleName,
                    ),
                )
            } finally {
                latch.countDown()
            }
        }
        val done = try {
            latch.await(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (!done) {
            CompanionApiHandler.ControlOutcome(503, "Service Unavailable", "电视端正忙，请稍后重试")
        } else {
            ref.get() ?: CompanionApiHandler.ControlOutcome(500, "Internal Server Error", "未返回执行结果")
        }
    }

    private fun runControlOnMain(cmd: CompanionApiHandler.ControlCommand): CompanionApiHandler.ControlOutcome {
        val ok = { msg: String -> CompanionApiHandler.ControlOutcome(200, "OK", msg) }
        val conflict = { msg: String -> CompanionApiHandler.ControlOutcome(409, "Conflict", msg) }

        return when (cmd.action) {
            "VOL_UP", "VOL_DOWN", "MUTE_TOGGLE" -> {
                onVolumeControl?.invoke(cmd.action)
                    ?: run {
                        val key = when (cmd.action) {
                            "VOL_UP" -> KeyEvent.KEYCODE_VOLUME_UP
                            "VOL_DOWN" -> KeyEvent.KEYCODE_VOLUME_DOWN
                            else -> KeyEvent.KEYCODE_VOLUME_MUTE
                        }
                        if (CompanionWindowTracker.dispatchKeyCode(key)) ok("ok") else conflict("请先打开逸映")
                    }
            }
            "INPUT_TEXT" -> {
                val edit = CompanionWindowTracker.focusedEditText()
                    ?: return conflict("请先在电视上选中输入框")
                val text = cmd.text ?: ""
                if (cmd.replaceAll) {
                    edit.setText(text)
                    edit.setSelection(edit.text?.length ?: 0)
                } else {
                    val editable = edit.editableText
                    val start = edit.selectionStart.coerceAtLeast(0)
                    val end = edit.selectionEnd.coerceAtLeast(start)
                    editable.replace(start, end, text)
                }
                ok("已输入")
            }
            "HOME" -> {
                // 先干净停止当前播放/投屏会话并关闭弹窗，避免留下后台幽灵声音
                CompanionWindowTracker.onHomeStopRequest?.invoke()
                CompanionWindowTracker.dismissAllDialogs()
                val ctx = appContext ?: return conflict("服务未就绪")
                val intent = Intent(ctx, M3HomeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                ctx.startActivity(intent)
                ok("已回到主页")
            }
            "PLAY", "PAUSE", "PLAY_PAUSE", "SEEK_BY", "SEEK_TO", "SPEED_SET",
            "CHANNEL_UP", "CHANNEL_DOWN", "CHANNEL_LIST_TOGGLE", "LINE_NEXT", "LINE_PREV",
            -> {
                onPlaybackControl?.invoke(cmd)
                    ?: when (cmd.action) {
                        "PLAY_PAUSE" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_CENTER)) ok("ok") else conflict("当前不在播放页")
                        "CHANNEL_UP" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_UP)) ok("ok") else conflict("当前不在直播页")
                        "CHANNEL_DOWN" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_DOWN)) ok("ok") else conflict("当前不在直播页")
                        "CHANNEL_LIST_TOGGLE" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_CENTER)) ok("ok") else conflict("当前不在直播页")
                        "LINE_NEXT" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT)) ok("ok") else conflict("当前不在直播页")
                        "LINE_PREV" -> if (CompanionWindowTracker.dispatchKeyCode(KeyEvent.KEYCODE_DPAD_LEFT)) ok("ok") else conflict("当前不在直播页")
                        else -> conflict("当前不在播放页")
                    }
            }
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "OK", "BACK", "MENU" -> {
                val keyCode = when (cmd.action) {
                    "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
                    "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                    "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                    "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                    "OK" -> KeyEvent.KEYCODE_DPAD_CENTER
                    "BACK" -> KeyEvent.KEYCODE_BACK
                    "MENU" -> KeyEvent.KEYCODE_MENU
                    else -> return conflict("不支持的按键")
                }
                if (CompanionWindowTracker.dispatchKeyCode(keyCode)) {
                    // 按键后立即更新焦点缓存（供手机快速感知输入框聚焦变化）
                    val (f, p) = CompanionWindowTracker.textFocusSnapshot()
                    updateTextFocus(f, p)
                    ok("ok")
                } else {
                    conflict("请先打开逸映")
                }
            }
            else -> conflict("不支持的指令")
        }
    }

    /** 辅助：从任意处安全拉起/重启接收服务无需依赖外部状态。 */
    @Suppress("unused")
    private fun _ref() = ReceiverService::class.java
}

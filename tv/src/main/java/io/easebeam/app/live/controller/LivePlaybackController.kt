package io.easebeam.app.live.controller

import androidx.media3.common.PlaybackException
import io.easebeam.app.live.LivePreemption
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveChannel
import io.easebeam.app.live.model.LivePlaybackContext
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.CatchupUrlBuilder
import io.easebeam.app.live.parse.LiveRoute
import io.easebeam.app.live.parse.LiveRouteResolver
import io.easebeam.app.live.port.HttpHeaderPlan
import io.easebeam.app.live.port.PortEvent
import io.easebeam.domain.cast.SubtitleSpec
import io.easebeam.domain.cast.TransportState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 播放器端口的最小事件/控制面（spec §2.6）：由 `LiveModePack` 用 `ExoPlayerPort` 实现，
 * JVM 测试用 fake。控制器不直接依赖 `ExoPlayerPort`。
 */
interface LivePlayerOps {
    fun seekToLiveEdge()
    fun currentPlayGeneration(): Long
    fun seekTo(ms: Long)
    fun addPortListener(l: (PortEvent) -> Unit)
    fun removePortListener(l: (PortEvent) -> Unit)

    /**
     * 回看进度行/±10s seek 数据源（B.3，spec §3.4）：当前位置 ms；0=未知。
     * 默认 0 兼容 A1 fake（仅 JVM 测试面；生产由 [io.easebeam.app.ui.player.live.LiveModePack]
     * 的 Exo 适配覆写）。
     */
    fun positionMs(): Long = 0L

    /**
     * 当前流总时长 ms；**<=0=未知时长**（回看隐藏进度/禁 ±10s 并提示，spec §3.3/§3.4）。
     * 默认 0 兼容 A1 fake。
     */
    fun durationMs(): Long = 0L
}

/**
 * 会话端口（spec §2.2 规则 16 / D4.2）：A3a 由 `CastSessionLiveSessionOps` 适配
 * `CastSession`；A1 纯状态机仅依赖此接口（不依赖 `CastSession`/`PlayerPort`）。
 */
interface LiveSessionOps {
    val uri: String?
    val playbackRevision: Long

    fun setUriIfRevision(
        expectedRevision: Long,
        newUri: String,
        metadata: String?,
        displayTitle: String?,
        subtitles: List<SubtitleSpec> = emptyList(),
        startPositionMs: Long = 0,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        compatAllowed: Boolean = true,
    ): Long?

    fun stopInternalIfRevision(expectedRevision: Long): Boolean
    fun clearPlaybackIfRevision(expectedRevision: Long): Long?
    fun clearPlaybackForStop(): Long?
    fun play()
    fun pause()
    fun setPlaybackSpeed(speed: Float)
    fun addStateListener(l: (TransportState) -> Unit)
    fun removeStateListener(l: (TransportState) -> Unit)
    fun addStopListener(l: (LiveStopCause) -> Unit)
    fun removeStopListener(l: (LiveStopCause) -> Unit)
    fun addUriListener(l: (String) -> Unit)
    fun removeUriListener(l: (String) -> Unit)
}

/** 停止来源（A3a 由 `CastSession.StopCause` 适配映射）。 */
enum class LiveStopCause { EXTERNAL, INTERNAL }

/** 主线程定时器抽象（A3a 提供 Handler 实现；JVM 测试用 fake）。 */
interface LiveScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): LiveScheduledTask

    /**
     * 当前是否在调度器主线程（A3a 跨线程回调投递判定）。
     * JVM fake 默认 true（同步内联）；`HandlerLiveScheduler` 按 Looper 判定。
     */
    fun isOnMainThread(): Boolean = true
}

fun interface LiveScheduledTask {
    fun cancel()
}

/** 失败原因（spec §2.2）。 */
enum class FailedReason { CHANNEL_UNAVAILABLE, CATCHUP_FAILED }

/** 失败提示（全线路 `udp://` 置 `MULTICAST`；出现解码不支持时置 `UNSUPPORTED_FORMAT`）。 */
enum class FailedHint { NONE, MULTICAST, UNSUPPORTED_FORMAT }

/** 回看播放上下文。 */
data class CatchupPlayback(val program: EpgProgram, val url: String, val lineIdx: Int)

/** 控制器的播放状态（spec §2.2）。 */
sealed interface LivePlaybackState {
    data object Idle : LivePlaybackState

    data class Loading(
        val channelKey: String,
        val lineIdx: Int,
        val generation: Long,
        val catchup: CatchupPlayback? = null,
    ) : LivePlaybackState

    data class Playing(
        val channelKey: String,
        val lineIdx: Int,
        val catchup: CatchupPlayback? = null,
    ) : LivePlaybackState

    data class Paused(
        val channelKey: String,
        val lineIdx: Int,
        val catchup: CatchupPlayback? = null,
    ) : LivePlaybackState

    data class Retrying(
        val channelKey: String,
        val lineIdx: Int,
        val attempt: Int,
        val generation: Long,
        val catchup: CatchupPlayback? = null,
    ) : LivePlaybackState

    data class Failed(
        val channelKey: String,
        val lineIdx: Int,
        val reason: FailedReason,
        val catchup: CatchupPlayback? = null,
        val hint: FailedHint = FailedHint.NONE,
    ) : LivePlaybackState

    data object Exited : LivePlaybackState
}

/** 选台原因（A3a 入口/键位传入；RESTORE 按源上次线路 URL/label 恢复）。 */
enum class SelectReason { USER, RESTORE, NEXT, PREV, RESTORE_LIVE }

/** 退出直播的原因（A3a 退出路径通过 `onExitRequested` 消费）。 */
enum class LiveExitReason {
    BACK,
    EXTERNAL_TAKEOVER,
    DLNA_STOP,
    AIRPLAY_PREEMPT,
    SOURCE_DELETED,
    TARGET_MISSING,
    NO_CHANNEL,
    SNAPSHOT_FAILED,
}

/**
 * 直播纯状态机核心（spec §2.2；L-A1-7a）。
 *
 * A1 范围：选台/选线/回看/同线重试 1 次（1s）/直接换线/全失败提示/10s 两段加载超时与取消、
 * 世代与 playGeneration 过滤、快速连按只保留最新、暂停恢复路由（HLS/RTSP seekToLiveEdge+
 * play；Progressive 同 URL 条件重连；回看原位 play）、记忆仅 Playing 更新与退出 flush、
 * Failed 重试、条件入口失败按外部接管退出、监听器/计时器 release 清理。
 *
 * A3a 适配（§2.2 规则 16 / D5.1）：`externalStopPending`（stop listener 线程置位，主线程复查）、
 * 条件入口失败（先查 `externalStopPending`，否则外部接管退出）、`onStopRequested` supersede、
 * `onPreempted` 的 `entryEpoch`/`dispatchEpoch` 过滤、`selfSetUriUri`/`selfPlayExpected` 自发起标记、
 * 跨线程回调经 [LiveScheduler] 主线程投递。`LivePreemption.gate` 与入口槽复检/Activity 退出动作
 * 由 A3a.4/A3a.5 接入；入口清旧会话成功后用 [adoptRevisionAfterEntry] 写回新 revision。
 *
 * 线程模型：全部状态仅主线程修改（spec 规则 13）；`released`/`externalStopPending` 为
 * `AtomicBoolean` 跨线程可见（stop listener 线程仅读写这两个标志并调用
 * `clearPlaybackForStop()`，随后 post 主线程）。
 */
class LivePlaybackController(
    private val session: LiveSessionOps,
    private val playerOps: LivePlayerOps,
    private var source: LiveSource,
    private var channels: List<LiveChannel>,
    private val scheduler: LiveScheduler,
    initialRevision: Long,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onStateChanged: (LivePlaybackState) -> Unit = {},
    private val onContextChanged: (LivePlaybackContext?) -> Unit = {},
    private val onMemoryPlaying: (channelKey: String, lineUrl: String, lineLabel: String?) -> Unit = { _, _, _ -> },
    private val onMemoryFlush: (channelKey: String, lineUrl: String?, lineLabel: String?) -> Unit = { _, _, _ -> },
    private val onExitRequested: (LiveExitReason) -> Unit = {},
    /** D5.1 入口抢占纪元：仅 `dispatchEpoch > entryEpoch` 的 `onPreempted` 生效（默认 0 兼容 A1 测试）。 */
    private val entryEpoch: Long = 0L,
    /**
     * A1.4 挂账（B.2 复审 I-2 接线）：`selectCatchup` 内 `CatchupUrlBuilder` 未知/不支持
     * catchup token 的脱敏日志缝（纯 JVM 兼容——builder 原样保留并回调整 token，脱敏由
     * 调用方 [io.easebeam.app.ui.player.live.sanitizeCatchupTokenForLog] 承担）；默认 null
     * 兼容 A1 测试。spec §2.2 规则 12「原样保留并记脱敏调试日志」在回看主路径生效。
     */
    private val onUnsupportedCatchupToken: ((String) -> Unit)? = null,
) {

    var state: LivePlaybackState = LivePlaybackState.Idle
        private set

    private var ownRevision: Long = initialRevision
    val ownPlaybackRevision: Long get() = ownRevision

    private val failedUrls = LinkedHashSet<String>()
    val failedLineUrls: Set<String> get() = failedUrls.toSet()

    private var sawUnsupportedFormat = false

    private val released = AtomicBoolean(false)
    private val externalStopPending = AtomicBoolean(false)

    private var currentChannelKey: String? = null
    private var currentLineIdx: Int = 0
    private var currentCatchup: CatchupPlayback? = null
    private var currentUrl: String = ""
    private var generation: Long = 0L
    private var attempt: Int = 0
    private var expectedPlayGeneration: Long = -1L

    private var timeoutTask: LiveScheduledTask? = null
    private var retryTask: LiveScheduledTask? = null

    /** 自发起 URI 集合（规则 3 防自触发；A3a 入口会预装目标线路/回看 URL）。 */
    private val pendingUrls = mutableSetOf<String>()
    private var ownPlayIssued = false
    private var inOwnSessionCall = false

    /** 自发起 `setUriIfRevision` 目标 URI（状态回调消费清除；配合 pendingUrls 防自触发）。 */
    private var selfSetUriUri: String? = null

    /** 自发起 `session.play()` 标记（状态回调/`onExternalPlay` 消费清除；防重复 seek/retry）。 */
    private var selfPlayExpected = false

    private data class IssuedArgs(
        val url: String,
        val title: String?,
        val headers: Map<String, String>,
        val mimeType: String?,
        val compatAllowed: Boolean,
    )

    private var lastArgs: IssuedArgs? = null

    private var lastMemoryChannelKey: String? = null
    private var lastMemoryLineUrl: String? = null
    private var lastMemoryLineLabel: String? = null
    private var hasMemory: Boolean = false

    private val portListener: (PortEvent) -> Unit = { event ->
        runOnMain {
            when (event) {
                is PortEvent.Ready -> onPortReady(event.playGeneration, event.uri)
                is PortEvent.Error -> onPortError(
                    event.playGeneration,
                    event.errorCode,
                    event.errorCodeName,
                    event.httpStatus,
                    event.uri,
                )
                is PortEvent.Ended -> onPortEnded(event.playGeneration, event.uri)
            }
        }
    }

    private val stateListener: (TransportState) -> Unit = { state ->
        runOnMain { onSessionState(state) }
    }

    // stop listener 线程：规则 16 的跨线程部分在 handleStopCause 内同步完成，主线程入口由 runOnMain 投递。
    private val stopListener: (LiveStopCause) -> Unit = { cause -> handleStopCause(cause) }
    private val uriListener: (String) -> Unit = { uri -> runOnMain { onExternalUri(uri) } }

    init {
        playerOps.addPortListener(portListener)
        session.addStateListener(stateListener)
        session.addStopListener(stopListener)
        session.addUriListener(uriListener)
    }

    // ------------------------------------------------------------------ actions

    /**
     * 选台（直播）：按条件入口 `setUriIfRevision` 切换（不 internalStop/clear，保留上一帧）。
     * 切频道清空失败线路集合；同频道 `RESTORE_LIVE` 保留当前线路；`RESTORE` 按源上次
     * 线路 URL → label → 0 恢复（spec §2.1 规则 9）。快速连按仅最新生效（世代/playGeneration）。
     */
    fun selectChannel(key: String, reason: SelectReason = SelectReason.USER) {
        if (released.get() || state is LivePlaybackState.Exited) return
        val channel = channels.firstOrNull { it.key == key } ?: return
        cancelTimers()
        if (key != currentChannelKey) {
            failedUrls.clear()
            sawUnsupportedFormat = false
        }
        val channelChanged = key != currentChannelKey
        if (channel.lines.isEmpty()) {
            // Failed 时播放器必须已停止：先条件 internalStop 停掉上一路活跃播放。
            val hadActivePlayback = state is LivePlaybackState.Loading ||
                state is LivePlaybackState.Playing ||
                state is LivePlaybackState.Paused
            if (hadActivePlayback && !stopInternalChecked()) return
            // 空线路频道无可播放 context（保留旧频道 context 会造成状态/上下文不一致）。
            if (state !is LivePlaybackState.Idle) onContextChanged(null)
            currentChannelKey = key
            currentLineIdx = 0
            currentCatchup = null
            currentUrl = ""
            lastArgs = null
            attempt = 0
            generation += 1
            pendingUrls.clear()
            setState(
                LivePlaybackState.Failed(
                    channelKey = key,
                    lineIdx = 0,
                    reason = FailedReason.CHANNEL_UNAVAILABLE,
                    catchup = null,
                    hint = FailedHint.NONE,
                ),
            )
            return
        }
        val targetLineIdx = chooseLineIndex(channel, key, reason)
        currentChannelKey = key
        currentLineIdx = targetLineIdx
        currentCatchup = null
        attempt = 0
        generation += 1
        if (channelChanged) {
            pendingUrls.clear()
            pendingUrls.addAll(channel.lines.map { it.url })
        }
        val line = channel.lines[targetLineIdx]
        startPlayback(
            channel = channel,
            lineIdx = targetLineIdx,
            gen = generation,
            catchup = null,
            url = line.url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    /** 手动选线（当前频道内；端点不回绕；清除目标线路失败标记；回看/回看失败态忽略）。 */
    fun selectLine(idx: Int) {
        if (released.get() || state is LivePlaybackState.Exited || state is LivePlaybackState.Idle) return
        val current = state
        if (current is LivePlaybackState.Failed && current.reason == FailedReason.CATCHUP_FAILED) return
        if (currentCatchup != null) return
        val channelKey = currentChannelKey ?: return
        val channel = channels.firstOrNull { it.key == channelKey } ?: return
        if (idx !in channel.lines.indices) return
        cancelTimers()
        val line = channel.lines[idx]
        failedUrls.remove(line.url)
        sawUnsupportedFormat = false
        currentLineIdx = idx
        currentCatchup = null
        attempt = 0
        generation += 1
        pendingUrls.add(line.url)
        startPlayback(
            channel = channel,
            lineIdx = idx,
            gen = generation,
            catchup = null,
            url = line.url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    /**
     * 回看起播（spec 规则 11）：要求当前频道有 catchup、days > 0、节目已结束且在 days 窗内、
     * `CatchupUrlBuilder.build` 成功；否则静默忽略（UI 提示不支持回看）。
     */
    fun selectCatchup(program: EpgProgram) {
        if (released.get() || state is LivePlaybackState.Exited || state is LivePlaybackState.Idle) return
        val channelKey = currentChannelKey ?: return
        val channel = channels.firstOrNull { it.key == channelKey } ?: return
        if (channel.lines.isEmpty() || currentLineIdx !in channel.lines.indices) return
        val info = channel.catchup ?: return
        if (info.days <= 0) return
        val now = clockMs()
        if (program.endMs > now) return
        val minEndMs = now - info.days.toLong() * DAY_MS
        if (program.endMs < minEndMs) return
        val line = channel.lines[currentLineIdx]
        val url = CatchupUrlBuilder.build(line.url, info, program, now, onUnsupportedToken = onUnsupportedCatchupToken) ?: return
        cancelTimers()
        val catchup = CatchupPlayback(program, url, currentLineIdx)
        currentCatchup = catchup
        attempt = 0
        generation += 1
        pendingUrls.add(url)
        startPlayback(
            channel = channel,
            lineIdx = currentLineIdx,
            gen = generation,
            catchup = catchup,
            url = url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    /** 退出回看回当前频道直播（`selectChannel(currentKey, RESTORE_LIVE)`，保留当前线路）。 */
    fun exitCatchup() {
        if (released.get() || state is LivePlaybackState.Exited || state is LivePlaybackState.Idle) return
        if (currentCatchup == null) return
        val key = currentChannelKey ?: return
        selectChannel(key, SelectReason.RESTORE_LIVE)
    }

    /** 全失败/回看失败重试：清失败集合与 attempt、generation++、条件 `setUriIfRevision`。 */
    fun retry() {
        if (released.get() || state is LivePlaybackState.Exited) return
        val failed = state as? LivePlaybackState.Failed ?: return
        val channel = channels.firstOrNull { it.key == failed.channelKey } ?: return
        if (channel.lines.isEmpty()) return
        cancelTimers()
        val catchup = if (failed.reason == FailedReason.CATCHUP_FAILED) failed.catchup else null
        if (failed.reason == FailedReason.CATCHUP_FAILED) {
            val cp = catchup ?: return
            if (cp.lineIdx !in channel.lines.indices) return
            val line = channel.lines[cp.lineIdx]
            currentChannelKey = channel.key
            currentLineIdx = cp.lineIdx
            currentCatchup = cp
            attempt = 0
            generation += 1
            pendingUrls.add(cp.url)
            startPlayback(
                channel = channel,
                lineIdx = cp.lineIdx,
                gen = generation,
                catchup = cp,
                url = cp.url,
                title = channel.name,
                headers = HttpHeaderPlan.effectiveHeaders(source, line),
                mimeType = null,
                compatAllowed = false,
            )
            return
        }
        if (failed.lineIdx !in channel.lines.indices) return
        failedUrls.clear()
        sawUnsupportedFormat = false
        val line = channel.lines[failed.lineIdx]
        currentChannelKey = channel.key
        currentLineIdx = failed.lineIdx
        currentCatchup = null
        attempt = 0
        generation += 1
        pendingUrls.add(line.url)
        startPlayback(
            channel = channel,
            lineIdx = failed.lineIdx,
            gen = generation,
            catchup = null,
            url = line.url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    // ------------------------------------------------------------------ key events

    /** 暂停键：Playing → Paused；Failed → retry；其余忽略（Loading/Retrying/Idle）。 */
    fun onPauseKey() {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        when (state) {
            is LivePlaybackState.Playing -> pausePlayback()
            is LivePlaybackState.Failed -> retry()
            else -> Unit
        }
    }

    /**
     * 播放/恢复键：Paused → 按路由恢复（不重复 seek）；Failed → retry；其余（含 Playing/Loading/
     * Retrying/Idle）忽略。`MEDIA_PLAY_PAUSE` 的暂停分支由 UI 在 Playing 下调用 `onPauseKey()`。
     */
    fun onPlayKey() {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        when (state) {
            is LivePlaybackState.Paused -> resumePlayback()
            is LivePlaybackState.Failed -> retry()
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ port events

    /**
     * 播放器首帧/Ready：仅当前 Loading、`playGeneration` 匹配、且会话 revision/URI 仍归控制器
     * 所有时进入 Playing。排队中的旧 Ready 若遇并发外部 `setUri`/`clearPlayback`（revision 变化
     * 或 `session.uri` 已非该流）一律丢弃，不误迁移 Loading→Playing（D5.1）。
     */
    fun onPortReady(playGeneration: Long, uri: String) {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        val loading = state as? LivePlaybackState.Loading ?: return
        if (playGeneration != expectedPlayGeneration) return
        if (session.playbackRevision != ownRevision) return
        if (session.uri != uri) return
        cancelTimers()
        attempt = 0
        val cp = loading.catchup
        val channel = channels.firstOrNull { it.key == loading.channelKey }
        val line = channel?.lines?.getOrNull(loading.lineIdx)
        if (cp == null && line != null) failedUrls.remove(line.url)
        setState(LivePlaybackState.Playing(loading.channelKey, loading.lineIdx, cp))
        if (channel != null && line != null) {
            lastMemoryChannelKey = channel.key
            lastMemoryLineUrl = line.url
            lastMemoryLineLabel = line.label
            hasMemory = true
            onMemoryPlaying(channel.key, line.url, line.label)
        }
    }

    /**
     * 播放器错误（PortEvent.Error）：按错误表分类处理（同线重试 1 次 → 换线；直接换线；回看不换线）。
     * 处理前先做 revision 条件检查并按规则 16 条件 internalStop；外部 revision 已变则退出接管。
     */
    @Suppress("UNUSED_PARAMETER")
    fun onPortError(
        playGeneration: Long,
        errorCode: Int,
        errorCodeName: String,
        httpStatus: Int?,
        uri: String,
    ) {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        val current = state
        if (current !is LivePlaybackState.Loading &&
            current !is LivePlaybackState.Playing &&
            current !is LivePlaybackState.Paused
        ) {
            return
        }
        if (playGeneration != expectedPlayGeneration) return
        cancelTimers()
        if (!stopInternalChecked()) return
        if (errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
            sawUnsupportedFormat = true
        }
        val cp = currentCatchup
        if (cp != null) {
            val action = LiveErrorPolicy.classify(errorCode, httpStatus, catchup = true)
            if (action == LiveErrorAction.CATCHUP_RETRY) {
                handleRetryableFailure(cp)
            } else {
                failCatchup(cp)
            }
            return
        }
        when (LiveErrorPolicy.classify(errorCode, httpStatus, catchup = false)) {
            LiveErrorAction.BEHIND_LIVE_WINDOW -> {
                if (attempt == 0) {
                    attempt = 1
                    val channel = channels.firstOrNull { it.key == currentChannelKey } ?: return
                    val lineIdx = currentLineIdx
                    if (lineIdx !in channel.lines.indices) return
                    val line = channel.lines[lineIdx]
                    generation += 1
                    startPlayback(
                        channel = channel,
                        lineIdx = lineIdx,
                        gen = generation,
                        catchup = null,
                        url = line.url,
                        title = channel.name,
                        headers = HttpHeaderPlan.effectiveHeaders(source, line),
                        mimeType = null,
                        compatAllowed = false,
                    )
                } else {
                    markCurrentLineFailedAndSwitch()
                }
            }

            LiveErrorAction.SAME_LINE_RETRY, LiveErrorAction.CATCHUP_RETRY -> handleRetryableFailure(null)
            LiveErrorAction.DIRECT_SWITCH -> markCurrentLineFailedAndSwitch()
        }
    }

    /**
     * 播放器 Ended：回看自然播完 → 幂等 internalStop → 自动 `exitCatchup()` 回当前频道直播；
     * 非回看视作当前线路失败（同线重试 1 次 → 换线，规则 8）。
     */
    @Suppress("UNUSED_PARAMETER")
    fun onPortEnded(playGeneration: Long, uri: String) {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        val current = state
        if (current !is LivePlaybackState.Loading &&
            current !is LivePlaybackState.Playing &&
            current !is LivePlaybackState.Paused
        ) {
            return
        }
        if (playGeneration != expectedPlayGeneration) return
        cancelTimers()
        if (!stopInternalChecked()) return
        if (currentCatchup != null) {
            exitCatchup()
            return
        }
        handleRetryableFailure(null)
    }

    /** 10s 加载超时（spec 规则 15）：世代校验 + 条件入口/revision 校验 → 同线重试类处理。 */
    fun onLoadTimeout(generation: Long) {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        val loading = state as? LivePlaybackState.Loading ?: return
        if (loading.generation != generation) return
        cancelTimers()
        if (!stopInternalChecked()) return
        handleRetryableFailure(loading.catchup)
    }

    // ------------------------------------------------------------------ session callbacks

    /**
     * 会话状态监听：`PAUSED_PLAYBACK → Paused`；外部 `PLAYING` 时对 Paused 做路由校正；
     * 非自发起 `TRANSITIONING`（如 Failed 下 DLNA Play 重播保存 PlayArgs）触发 `retry()`。
     * 自发起标记在状态回调消费清除；STOPPED 统一走 onStopRequested（规则 16）。
     */
    fun onSessionState(state: TransportState) {
        if (released.get() || externalStopPending.get() || this.state is LivePlaybackState.Exited) return
        val selfPlay = selfPlayExpected
        selfPlayExpected = false
        selfSetUriUri = null
        if (inOwnSessionCall) return
        when (state) {
            TransportState.PAUSED_PLAYBACK -> {
                val current = this.state as? LivePlaybackState.Playing ?: return
                cancelTimers()
                setState(LivePlaybackState.Paused(current.channelKey, current.lineIdx, current.catchup))
            }

            TransportState.PLAYING -> {
                if (selfPlay) return
                val paused = this.state as? LivePlaybackState.Paused ?: return
                resumeFromExternalSignal(paused)
            }

            TransportState.TRANSITIONING -> {
                // Failed 下外部 Play 重播保存 PlayArgs（revision 未变、非自发起 setUri）→ retry。
                if (this.state is LivePlaybackState.Failed && session.playbackRevision == ownRevision) {
                    retry()
                }
            }

            // STOPPED 统一走 onStopRequested（规则 16）；NO_MEDIA_PRESENT 无动作。
            else -> Unit
        }
    }

    /**
     * 外部播放（DLNA Play 等）：自发起标记存在时消费并忽略（不重复 seek/retry）；
     * Paused → 按路由恢复（HLS/RTSP 校正直播边缘；Progressive 同 URL 条件重连；回看原位播放）；
     * Failed → retry；其余忽略。
     */
    fun onExternalPlay() {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        if (selfPlayExpected) {
            selfPlayExpected = false
            return
        }
        when (val current = state) {
            is LivePlaybackState.Failed -> retry()
            is LivePlaybackState.Paused -> {
                cancelTimers()
                resumeFromExternalSignal(current)
            }
            else -> Unit
        }
    }

    /**
     * 外部 URI 变化（`addUriListener`）：自身发起的 URI（pending 集合或 `selfSetUriUri`）忽略；
     * 外部接管 → flush 记忆、清上下文、Exited、`onExitRequested(EXTERNAL_TAKEOVER)`；
     * 不调用 internalStop/stop/clearPlayback，不触碰新流。
     */
    fun onExternalUri(uri: String) {
        if (released.get() || state is LivePlaybackState.Exited) return
        if (!ownPlayIssued) return
        if (uri in pendingUrls || uri == selfSetUriUri) return
        exitTo(LiveExitReason.EXTERNAL_TAKEOVER)
    }

    /**
     * 停止请求主线程入口（listener 线程已置 `externalStopPending` 并调用 `clearPlaybackForStop()`）：
     * 仅 EXTERNAL 生效；`clearedRev == null || session.playbackRevision != clearedRev` →
     * 外部 setUri supersede（EXTERNAL_TAKEOVER）；否则 DLNA Stop 正常退出（DLNA_STOP）。
     */
    fun onStopRequested(cause: LiveStopCause, clearedRev: Long?) {
        if (released.get() || state is LivePlaybackState.Exited) return
        if (cause != LiveStopCause.EXTERNAL) return
        if (clearedRev == null || session.playbackRevision != clearedRev) {
            exitTo(LiveExitReason.EXTERNAL_TAKEOVER)
        } else {
            exitTo(LiveExitReason.DLNA_STOP)
        }
    }

    /**
     * AirPlay 抢占主线程入口（D5.1）：仅 `dispatchEpoch > entryEpoch` 生效（旧抢占丢弃）；
     * 条件 `clearPlaybackIfRevision`（null 不清外部新流）→ flush → 清上下文 → Exited。
     */
    @Suppress("UNUSED_PARAMETER")
    fun onPreempted(reason: String, dispatchEpoch: Long) {
        if (released.get() || state is LivePlaybackState.Exited) return
        if (dispatchEpoch <= entryEpoch) return
        val cleared = session.clearPlaybackIfRevision(ownRevision)
        if (cleared != null) ownRevision = cleared
        exitTo(LiveExitReason.AIRPLAY_PREEMPT)
    }

    /**
     * A3a.5 入口目标解析完成后注入实际源与频道快照（槽复检/条件清理通过后、首次
     * `setUriIfRevision` 前调用；仅未 release/未 Exited 生效）。
     */
    fun adoptEntryTarget(source: LiveSource, channels: List<LiveChannel>) {
        if (released.get() || state is LivePlaybackState.Exited) return
        this.source = source
        this.channels = channels
    }

    /**
     * A3a.5 入口/Idle 退出（不触碰会话）：flush 上次成功记忆 → 清上下文 → Exited →
     * `onExitRequested(reason)`。用于 Idle BACK/onDestroy、目标缺失/源删除/无频道/快照失败
     * 等旧会话已在入口基线条件清理、不得二次 stop/clear 的路径。
     */
    fun exitEntry(reason: LiveExitReason) {
        if (released.get() || state is LivePlaybackState.Exited) return
        exitTo(reason)
    }

    /**
     * A3a.5 规则 17 BACK / onDestroy 退出：flush 上次成功记忆 → 条件
     * `stopInternalIfRevision(ownRevision)` → 条件 `clearPlaybackIfRevision(ownRevision)`
     * （任一步失败按规则 16 条件入口失败处理，不 stop/clear 外部新流）→ 成功后
     * `exitTo(BACK)`（状态置 Exited 并回调 `onExitRequested(BACK)`）。
     */
    fun exitBack() {
        if (released.get() || state is LivePlaybackState.Exited) return
        cancelTimers()
        flushMemory()
        if (session.playbackRevision != ownRevision) {
            handleConditionalEntryFailure()
            return
        }
        if (!session.stopInternalIfRevision(ownRevision)) {
            handleConditionalEntryFailure()
            return
        }
        val clearedRev = session.clearPlaybackIfRevision(ownRevision)
        if (clearedRev == null) {
            handleConditionalEntryFailure()
            return
        }
        ownRevision = clearedRev
        exitTo(LiveExitReason.BACK)
    }

    /**
     * A3a.5 入口在 `stopInternalIfRevision(entryRevision)` → `clearPlaybackIfRevision(entryRevision)`
     * 成功后调用：把入口条件清理返回的新 revision 写回 `ownPlaybackRevision`（首次
     * `setUriIfRevision` 以此 expected）。仅未 release/未 Exited 生效。
     */
    fun adoptRevisionAfterEntry(newRevision: Long) {
        if (released.get() || state is LivePlaybackState.Exited) return
        ownRevision = newRevision
    }

    /**
     * A3a.5 入口预置（D5.1 入口基线）：在首次 `setUriIfRevision` 之前设置自发起基线，
     * 使 Idle/慢快照解析期间收到外部 `SetAVTransportURI`（`addUriListener`）立即可判接管。
     *
     * 典型 A3a.5 用法（主线程、控制器刚创建且仍为 Idle）：
     * 1. 入口 `stopInternalIfRevision(entryRevision)` → `clearPlaybackIfRevision(entryRevision)`
     *    成功后先 `adoptRevisionAfterEntry(rev1)` 写回新 revision；
     * 2. 立即 `armEntryPlayback()`（`ownPlayIssued=true`；目标线路/回看 URL 已知时可在第二参
     *    `pendingUrls` 预装，慢快照尚不可知时保持空集，解析后由 `selectChannel`/`selectCatchup`
     *    继续预装）；
     * 3. 之后 `selectChannel`/`selectCatchup` 以 `setUriIfRevision(ownPlaybackRevision, …)` 起播。
     *
     * 未调用时保持 A1 行为不变（首次 `startPlayback` 前 `ownPlayIssued=false`，外部 URI 忽略）。
     * [pendingUrls] 作为入口待播集合**替换**预装（仅入口基线阶段调用；运行期自发起集合仍由
     * 选择/重试/回看路径维护）。
     */
    fun armEntryPlayback(
        ownPlayIssued: Boolean = true,
        pendingUrls: Set<String> = emptySet(),
    ) {
        if (released.get() || state is LivePlaybackState.Exited) return
        this.ownPlayIssued = ownPlayIssued
        this.pendingUrls.clear()
        this.pendingUrls.addAll(pendingUrls)
    }

    /**
     * 释放：注销全部监听器与计时器，置 released、复位 `externalStopPending`；幂等。
     * 不写 holder/不触发状态回调（onDestroy 清理顺序由 A3a Activity 编排）。
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        externalStopPending.set(false)
        cancelTimers()
        playerOps.removePortListener(portListener)
        session.removeStateListener(stateListener)
        session.removeStopListener(stopListener)
        session.removeUriListener(uriListener)
    }

    // ------------------------------------------------------------------ internal helpers

    /**
     * stop listener 线程（规则 16）：仅 EXTERNAL、未 released 时处理；CAS 置 `externalStopPending`
     * 防止重复 Stop 二次清理；锁内 `clearPlaybackForStop()`（不读 ownRevision）；随后投递主线程。
     */
    private fun handleStopCause(cause: LiveStopCause) {
        // 规则 16：AirPlay 预抢占期间（gate=true）stop listener 不 post/不清理，仅由 onPreempted 退出。
        if (released.get() || cause != LiveStopCause.EXTERNAL || LivePreemption.gate.isPreempted()) return
        if (!externalStopPending.compareAndSet(false, true)) return
        val cleared = session.clearPlaybackForStop()
        runOnMain { onStopRequested(LiveStopCause.EXTERNAL, cleared) }
    }

    private fun stopInternalChecked(): Boolean {
        expectedPlayGeneration = -1L
        if (session.playbackRevision != ownRevision) {
            handleConditionalEntryFailure()
            return false
        }
        if (!session.stopInternalIfRevision(ownRevision)) {
            handleConditionalEntryFailure()
            return false
        }
        return true
    }

    private fun handleRetryableFailure(catchup: CatchupPlayback?) {
        if (catchup != null) {
            if (attempt == 0) {
                attempt = 1
                generation += 1
                enterRetrying(generation, catchup)
            } else {
                failCatchup(catchup)
            }
            return
        }
        if (attempt == 0) {
            attempt = 1
            generation += 1
            enterRetrying(generation, null)
        } else {
            markCurrentLineFailedAndSwitch()
        }
    }

    private fun enterRetrying(gen: Long, catchup: CatchupPlayback?) {
        val channelKey = currentChannelKey ?: return
        val lineIdx = currentLineIdx
        setState(
            LivePlaybackState.Retrying(
                channelKey = channelKey,
                lineIdx = lineIdx,
                attempt = 1,
                generation = gen,
                catchup = catchup,
            ),
        )
        val capturedGen = gen
        retryTask = scheduler.schedule(LIVE_RETRY_DELAY_MS) { onRetryTimer(capturedGen) }
    }

    private fun onRetryTimer(gen: Long) {
        if (released.get() || externalStopPending.get() || state is LivePlaybackState.Exited) return
        val retrying = state as? LivePlaybackState.Retrying ?: return
        if (retrying.generation != gen) return
        val channel = channels.firstOrNull { it.key == retrying.channelKey } ?: return
        val lineIdx = retrying.lineIdx
        if (lineIdx !in channel.lines.indices) return
        val catchup = retrying.catchup
        val line = channel.lines[lineIdx]
        val url = catchup?.url ?: line.url
        currentChannelKey = channel.key
        currentLineIdx = lineIdx
        currentCatchup = catchup
        startPlayback(
            channel = channel,
            lineIdx = lineIdx,
            gen = gen,
            catchup = catchup,
            url = url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    private fun nextUnfailedLineIndex(channel: LiveChannel): Int? {
        val count = channel.lines.size
        if (count == 0) return null
        for (step in 1..count) {
            val idx = ((currentLineIdx + step) % count + count) % count
            if (channel.lines[idx].url !in failedUrls) return idx
        }
        return null
    }

    private fun markCurrentLineFailedAndSwitch() {
        val channel = channels.firstOrNull { it.key == currentChannelKey } ?: return
        val currentLine = channel.lines.getOrNull(currentLineIdx)
        if (currentLine != null) failedUrls.add(currentLine.url)
        val nextIdx = nextUnfailedLineIndex(channel)
        if (nextIdx == null) {
            failChannelUnavailable(channel)
            return
        }
        currentLineIdx = nextIdx
        currentCatchup = null
        attempt = 0
        generation += 1
        val line = channel.lines[nextIdx]
        startPlayback(
            channel = channel,
            lineIdx = nextIdx,
            gen = generation,
            catchup = null,
            url = line.url,
            title = channel.name,
            headers = HttpHeaderPlan.effectiveHeaders(source, line),
            mimeType = null,
            compatAllowed = false,
        )
    }

    private fun failChannelUnavailable(channel: LiveChannel) {
        cancelTimers()
        attempt = 0
        currentCatchup = null
        val hint = when {
            LiveErrorPolicy.isMulticastHint(channel) -> FailedHint.MULTICAST
            sawUnsupportedFormat -> FailedHint.UNSUPPORTED_FORMAT
            else -> FailedHint.NONE
        }
        setState(
            LivePlaybackState.Failed(
                channelKey = channel.key,
                lineIdx = currentLineIdx,
                reason = FailedReason.CHANNEL_UNAVAILABLE,
                catchup = null,
                hint = hint,
            ),
        )
    }

    private fun failCatchup(catchup: CatchupPlayback) {
        cancelTimers()
        attempt = 0
        val channelKey = currentChannelKey ?: return
        setState(
            LivePlaybackState.Failed(
                channelKey = channelKey,
                lineIdx = currentLineIdx,
                reason = FailedReason.CATCHUP_FAILED,
                catchup = catchup,
                hint = FailedHint.NONE,
            ),
        )
    }

    private fun chooseLineIndex(channel: LiveChannel, key: String, reason: SelectReason): Int {
        if (reason == SelectReason.RESTORE_LIVE &&
            key == currentChannelKey &&
            currentLineIdx in channel.lines.indices
        ) {
            return currentLineIdx
        }
        if (reason == SelectReason.RESTORE) {
            source.lastLineUrl?.let { url ->
                val idx = channel.lines.indexOfFirst { it.url == url }
                if (idx >= 0) return idx
            }
            source.lastLineLabel?.let { label ->
                val idx = channel.lines.indexOfFirst { it.label == label }
                if (idx >= 0) return idx
            }
        }
        return 0
    }

    private fun startPlayback(
        channel: LiveChannel,
        lineIdx: Int,
        gen: Long,
        catchup: CatchupPlayback?,
        url: String,
        title: String?,
        headers: Map<String, String>,
        mimeType: String?,
        compatAllowed: Boolean,
    ): Boolean {
        cancelTimers()
        pendingUrls.add(url)
        ownPlayIssued = true
        inOwnSessionCall = true
        selfSetUriUri = url
        val rev2 = try {
            session.setUriIfRevision(
                expectedRevision = ownRevision,
                newUri = url,
                metadata = null,
                displayTitle = title,
                subtitles = emptyList(),
                startPositionMs = 0L,
                headers = headers,
                mimeType = mimeType,
                compatAllowed = compatAllowed,
            )
        } finally {
            inOwnSessionCall = false
            if (selfSetUriUri == url) selfSetUriUri = null
        }
        if (rev2 == null) {
            handleConditionalEntryFailure()
            return false
        }
        ownRevision = rev2
        expectedPlayGeneration = playerOps.currentPlayGeneration()
        currentChannelKey = channel.key
        currentLineIdx = lineIdx
        currentCatchup = catchup
        currentUrl = url
        lastArgs = IssuedArgs(url, title, headers, mimeType, compatAllowed)
        val line = channel.lines.getOrNull(lineIdx)
        if (line != null) {
            onContextChanged(
                LivePlaybackContext(
                    sourceId = source.id,
                    channelKey = channel.key,
                    lineIdx = lineIdx,
                    lineUrl = line.url,
                    playUrl = url,
                    isCatchup = catchup != null,
                    catchupProgram = catchup?.program,
                    label = line.label,
                ),
            )
        }
        setState(LivePlaybackState.Loading(channel.key, lineIdx, gen, catchup))
        val capturedGen = gen
        timeoutTask = scheduler.schedule(LIVE_LOAD_TIMEOUT_MS) { onLoadTimeout(capturedGen) }
        return true
    }

    private fun handleConditionalEntryFailure() {
        // 规则 16：任何条件入口失败先查 externalStopPending；为真终止当前动作等待 stop 退出，
        // 否则按外部 URI 接管退出 LIVE→VOD（不 stop/clear 新流）。
        if (released.get()) return
        if (externalStopPending.get()) return
        exitTo(LiveExitReason.EXTERNAL_TAKEOVER)
    }

    private fun pausePlayback() {
        val current = state as? LivePlaybackState.Playing ?: return
        cancelTimers()
        setState(LivePlaybackState.Paused(current.channelKey, current.lineIdx, current.catchup))
        inOwnSessionCall = true
        try {
            session.pause()
        } finally {
            inOwnSessionCall = false
        }
    }

    private fun resumePlayback() {
        val paused = state as? LivePlaybackState.Paused ?: return
        cancelTimers()
        val channel = channels.firstOrNull { it.key == paused.channelKey } ?: return
        val lineIdx = paused.lineIdx
        if (lineIdx !in channel.lines.indices) return
        val catchup = paused.catchup
        if (catchup != null) {
            setState(LivePlaybackState.Playing(paused.channelKey, lineIdx, catchup))
            invokeSessionPlay()
            return
        }
        val url = currentUrl.ifEmpty { channel.lines[lineIdx].url }
        when (LiveRouteResolver.resolve(url, null, subtitlesEmpty = true, compatAllowed = false)) {
            LiveRoute.HLS, LiveRoute.RTSP -> {
                playerOps.seekToLiveEdge()
                setState(LivePlaybackState.Playing(paused.channelKey, lineIdx, null))
                invokeSessionPlay()
            }

            LiveRoute.PROGRESSIVE, LiveRoute.DEFAULT_FACTORY -> resumeProgressive(channel, lineIdx)
        }
    }

    private fun resumeFromExternalSignal(paused: LivePlaybackState.Paused) {
        val catchup = paused.catchup
        if (catchup != null) {
            setState(LivePlaybackState.Playing(paused.channelKey, paused.lineIdx, catchup))
            return
        }
        val channel = channels.firstOrNull { it.key == paused.channelKey } ?: return
        val lineIdx = paused.lineIdx
        if (lineIdx !in channel.lines.indices) return
        val url = currentUrl.ifEmpty { channel.lines[lineIdx].url }
        when (LiveRouteResolver.resolve(url, null, subtitlesEmpty = true, compatAllowed = false)) {
            LiveRoute.HLS, LiveRoute.RTSP -> {
                playerOps.seekToLiveEdge()
                setState(LivePlaybackState.Playing(paused.channelKey, lineIdx, null))
            }

            LiveRoute.PROGRESSIVE, LiveRoute.DEFAULT_FACTORY -> resumeProgressive(channel, lineIdx)
        }
    }

    private fun resumeProgressive(channel: LiveChannel, lineIdx: Int) {
        val url = currentUrl.ifEmpty { channel.lines[lineIdx].url }
        val args = lastArgs
        val title = args?.title ?: channel.name
        val headers = args?.headers ?: HttpHeaderPlan.effectiveHeaders(source, channel.lines[lineIdx])
        val mimeType = args?.mimeType
        val compatAllowed = args?.compatAllowed ?: false
        currentCatchup = null
        attempt = 0
        generation += 1
        startPlayback(
            channel = channel,
            lineIdx = lineIdx,
            gen = generation,
            catchup = null,
            url = url,
            title = title,
            headers = headers,
            mimeType = mimeType,
            compatAllowed = compatAllowed,
        )
    }

    private fun invokeSessionPlay() {
        inOwnSessionCall = true
        selfPlayExpected = true
        try {
            session.play()
        } finally {
            inOwnSessionCall = false
            selfPlayExpected = false
        }
    }

    private fun flushMemory() {
        val memoryChannel = lastMemoryChannelKey
        if (hasMemory && memoryChannel != null) {
            onMemoryFlush(memoryChannel, lastMemoryLineUrl, lastMemoryLineLabel)
            hasMemory = false
        }
    }

    private fun exitTo(reason: LiveExitReason) {
        if (state is LivePlaybackState.Exited) return
        cancelTimers()
        flushMemory()
        currentCatchup = null
        pendingUrls.clear()
        selfSetUriUri = null
        selfPlayExpected = false
        onContextChanged(null)
        setState(LivePlaybackState.Exited)
        onExitRequested(reason)
    }

    /** 主线程投递：已在主线程内联执行；外部线程经 scheduler 0ms 任务；release 后丢弃。 */
    private fun runOnMain(action: () -> Unit) {
        if (released.get()) return
        if (scheduler.isOnMainThread()) {
            action()
        } else {
            scheduler.schedule(0L) {
                if (!released.get()) action()
            }
        }
    }

    private fun cancelTimers() {
        timeoutTask?.cancel()
        timeoutTask = null
        retryTask?.cancel()
        retryTask = null
    }

    private fun setState(newState: LivePlaybackState) {
        if (state == newState) return
        state = newState
        onStateChanged(newState)
    }

    companion object {
        const val LIVE_LOAD_TIMEOUT_MS = 10_000L
        const val LIVE_RETRY_DELAY_MS = 1_000L
        const val LIVE_SAME_LINE_RETRY_MAX = 1
        private const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}

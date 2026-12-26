package io.easebeam.domain.cast

import java.util.concurrent.CopyOnWriteArrayList

/** AVTransport 的 TransportState 枚举 */
enum class TransportState {
    NO_MEDIA_PRESENT, TRANSITIONING, PLAYING, PAUSED_PLAYBACK, STOPPED;

    val upnpValue: String get() = name
}

/** 停止来源（规则 16）：外部 DLNA Stop vs 控制器内部停止。 */
enum class StopCause { EXTERNAL, INTERNAL }

/**
 * 一次播放的完整参数快照（D4.2）：`setUri` 写入，STOPPED/NO_MEDIA `play()` 原样复用，
 * 保证 GENA Stop→Play 不丢 headers/mime/subtitles/startMs/compatAllowed。
 */
data class PlayArgs(
    val uri: String,
    val title: String?,
    val resolvedMime: String?,
    val subtitles: List<SubtitleSpec>,
    val startPositionMs: Long,
    val headers: Map<String, String>,
    val compatAllowed: Boolean,
)

/**
 * 播放器端口：domain 不依赖 Android，通过此接口驱动真正的播放器。
 * 实现方（app 模块的 ExoPlayer 适配器）保证这些方法线程安全且 position/duration 读取廉价。
 */
interface PlayerPort {
    /**
     * 播放指定媒体（spec §3.5 接口一次定型：W4 字幕挂载 / W5 断点续播依赖，此后签名不再变更）。
     * [subtitles]/[startPositionMs] 带默认值——M1 既有调用方零改动即可继续编译。
     * A-LIVE-1（D4.2）：尾部追加 [headers]/[compatAllowed] 默认参数，VOD 调用点零改动。
     */
    fun play(
        uri: String,
        title: String?,
        mimeType: String?,
        subtitles: List<SubtitleSpec> = emptyList(),
        startPositionMs: Long = 0,
        headers: Map<String, String> = emptyMap(),
        compatAllowed: Boolean = true,
    )
    fun pause()
    fun resume()
    fun stopPlayer()
    fun seekTo(ms: Long)
    /** 设置播放倍速（遥控器/协议显式请求时调用；标准控制点的 Speed=1 不走这里） */
    fun setPlaybackSpeed(speed: Float)
    /** -1 表示未知/直播 */
    fun positionMs(): Long
    fun durationMs(): Long
    fun release()
}

/**
 * AVTransport 状态机（纯 Kotlin，可 JVM 单测）。
 *
 * 兼容性要点（都是真实 sender 踩出来的坑）：
 * - SetAVTransportURI 后必须自动播放：国内 App（B站等）设完 URI 只轮询状态，从不发 Play。
 * - 显式非 1 倍速才生效：标准控制点每次都发 Speed=1，直接应用会覆盖遥控器选的倍速。
 * - 直播流 duration 视为未知：报具体数字会让手机进度条按 15 秒滑动窗口无限循环。
 *
 * A-LIVE-1（D4.2）并发仲裁：私有可重入 [stateLock] 覆盖全部状态写入入口与 listener 同步通知；
 * 每个 listener 独立 `runCatching` 隔离。条件入口/revision/externalTakeover 均在锁内判定与写入，
 * 消除检查-动作缝隙。
 */
class CastSession(private val player: PlayerPort) {

    private val stateLock = Any()

    @Volatile
    var state: TransportState = TransportState.NO_MEDIA_PRESENT
        private set

    @Volatile
    var uri: String? = null
        private set

    @Volatile
    var uriMetadata: String? = null
        private set

    @Volatile
    var title: String? = null
        private set

    /** 最近一次成功 setUri 写入的完整播放参数；STOPPED/NO_MEDIA play() 复用。 */
    @Volatile
    private var playArgs: PlayArgs? = null

    /**
     * 播放写入代次：每次成功 `setUri`/`setUriIfRevision`/`clearPlayback`/`clearPlaybackIfRevision`/
     * `clearPlaybackForStop` 写操作自增（stateLock 内修改）。stop/pause/seek/回调/条件 stop 不改。
     */
    @Volatile
    var playbackRevision: Long = 0L
        private set

    /**
     * 外部接管标记（锁内读写）：无条件 `setUri`/`clearPlayback` 置 true；
     * `setUriIfRevision`/`clearPlaybackIfRevision` 成功置 false。
     * `clearPlaybackForStop()` 在 true 时返回 null，避免误清外部新流。
     */
    private var externalTakeover: Boolean = false

    /**
     * 最近一次 error/ended → STOPPED 的断流位置快照（T13，锁内读写）：
     * - 写入：仅在非 STOPPED/NO_MEDIA_PRESENT 态经 `onPlayerError`/`onPlayerEnded` 转 `STOPPED` 时记录；
     * - 消费：STOPPED 态 `play()` 且 URI 未变、满足 `0L < lastPos < duration - 2000L` 时从 `lastPos` 续播
     *   并立即清除快照；否则维持 `playArgs.startPositionMs`；
     * - 失效：`transitionTo(PLAYING/PAUSED_PLAYBACK)`、`stopLocked`、`clearPlaybackFieldsLocked`、
     *   `setUriLocked`（覆盖 `stop`/`stopInternalIfRevision`/`clearPlaybackForStop`/新 `setUri`）均清除；
     * - 直播安全：`duration <= 0L`（含直播 `duration == 0L` / `-1L` 钳为 `0L`）时 `duration - 2000L <= -2000L`，
     *   守卫恒假，直播路径永不进入续播分支。
     */
    private var lastPositionMs: Long = 0L
    private var lastDurationMs: Long = 0L
    private var snapshotUri: String? = null
    private var hasResumeSnapshot: Boolean = false

    private val listeners = CopyOnWriteArrayList<(TransportState) -> Unit>()
    private val stopListeners = CopyOnWriteArrayList<(StopCause) -> Unit>()
    private val uriListeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun addListener(l: (TransportState) -> Unit) { synchronized(stateLock) { listeners.add(l) } }
    fun removeListener(l: (TransportState) -> Unit) { synchronized(stateLock) { listeners.remove(l) } }
    fun addStopListener(l: (StopCause) -> Unit) { synchronized(stateLock) { stopListeners.add(l) } }
    fun removeStopListener(l: (StopCause) -> Unit) { synchronized(stateLock) { stopListeners.remove(l) } }
    fun addUriListener(l: (String) -> Unit) { synchronized(stateLock) { uriListeners.add(l) } }
    fun removeUriListener(l: (String) -> Unit) { synchronized(stateLock) { uriListeners.remove(l) } }

    private fun transitionTo(newState: TransportState) {
        if (state == newState) return
        if (newState == TransportState.PLAYING || newState == TransportState.PAUSED_PLAYBACK) {
            clearResumeSnapshotLocked()
        }
        state = newState
        listeners.forEach { runCatching { it(newState) } }
    }

    private fun captureResumeSnapshotLocked(positionMs: Long, durationMs: Long) {
        lastPositionMs = positionMs.coerceAtLeast(0L)
        lastDurationMs = durationMs.coerceAtLeast(0L)
        snapshotUri = uri
        hasResumeSnapshot = true
    }

    private fun clearResumeSnapshotLocked() {
        lastPositionMs = 0L
        lastDurationMs = 0L
        snapshotUri = null
        hasResumeSnapshot = false
    }

    /** 锁内原子读取 `(uri, state)` 快照（T13 `SetAVTransportURI` 幂等判定用，消除双字段读竞态）。 */
    fun uriAndStateSnapshot(): Pair<String?, TransportState> = synchronized(stateLock) {
        uri to state
    }

    private fun notifyStopListeners(cause: StopCause) {
        stopListeners.forEach { runCatching { it(cause) } }
    }

    private fun notifyUriListeners(newUri: String) {
        uriListeners.forEach { runCatching { it(newUri) } }
    }

    /** 是否直播流（时长未知） */
    val isLive: Boolean get() = player.durationMs() <= 0 && (state == TransportState.PLAYING || state == TransportState.PAUSED_PLAYBACK)

    /**
     * 设置要播放的媒体并自动开始播放（spec §3.5；A-LIVE-1 追加 [headers]/[mimeType]/[compatAllowed] 尾部默认参数）。
     * 国内 sender（B站等）设完 URI 只轮询状态从不发 Play，自动播放是硬性兼容要求。
     * 无条件入口（SoapRouter）：成功写入后置 `externalTakeover=true`、revision++、通知 uri listeners。
     */
    fun setUri(
        newUri: String,
        metadata: String?,
        displayTitle: String?,
        subtitles: List<SubtitleSpec> = emptyList(),
        startPositionMs: Long = 0,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
        compatAllowed: Boolean = true,
    ) {
        synchronized(stateLock) {
            setUriLocked(
                newUri = newUri,
                metadata = metadata,
                displayTitle = displayTitle,
                subtitles = subtitles,
                startPositionMs = startPositionMs,
                headers = headers,
                mimeType = mimeType,
                compatAllowed = compatAllowed,
                external = true,
            )
        }
    }

    /**
     * 条件入口（D4.2）：仅当 [expectedRevision] == [playbackRevision] 时写入 uri/PlayArgs 并驱动播放器，
     * 成功后 `externalTakeover=false`、revision++ 并返回新 revision；不匹配返回 null 且零副作用。
     */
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
    ): Long? = synchronized(stateLock) {
        if (playbackRevision != expectedRevision) return@synchronized null
        setUriLocked(
            newUri = newUri,
            metadata = metadata,
            displayTitle = displayTitle,
            subtitles = subtitles,
            startPositionMs = startPositionMs,
            headers = headers,
            mimeType = mimeType,
            compatAllowed = compatAllowed,
            external = false,
        )
    }

    /** 锁内公共写路径：保存 PlayArgs、revision++、更新 externalTakeover、迁移状态、播放、通知 uri listener。 */
    private fun setUriLocked(
        newUri: String,
        metadata: String?,
        displayTitle: String?,
        subtitles: List<SubtitleSpec>,
        startPositionMs: Long,
        headers: Map<String, String>,
        mimeType: String?,
        compatAllowed: Boolean,
        external: Boolean,
    ): Long {
        val resolvedMime = mimeType ?: Mime.guessFromUrl(newUri)
        val args = PlayArgs(
            uri = newUri,
            title = displayTitle,
            resolvedMime = resolvedMime,
            subtitles = subtitles.toList(),
            startPositionMs = startPositionMs,
            headers = headers.toMap(),
            compatAllowed = compatAllowed,
        )
        uri = newUri
        uriMetadata = metadata
        title = displayTitle
        playArgs = args
        clearResumeSnapshotLocked()
        playbackRevision += 1L
        val assignedRevision = playbackRevision
        externalTakeover = external
        transitionTo(TransportState.TRANSITIONING)
        player.play(
            newUri,
            displayTitle,
            resolvedMime,
            args.subtitles,
            startPositionMs,
            args.headers,
            compatAllowed,
        )
        notifyUriListeners(newUri)
        return assignedRevision
    }

    /** 当前播放倍速（仅显式设置过才偏离 1.0） */
    @Volatile
    var playbackSpeed: Float = 1f
        private set

    /**
     * 显式设置倍速（遥控器调用；UPnP Play(Speed=1) 永不走这里）。
     * 超出合理范围直接忽略。
     * 0.2f 下限随 M2 spec §12.9 八档修订；0.2x 音质取决于设备音频伸缩实现（已知限制）。
     */
    fun setPlaybackSpeed(speed: Float) {
        synchronized(stateLock) {
            if (speed !in 0.2f..4f) return
            playbackSpeed = speed
            player.setPlaybackSpeed(speed)
        }
    }

    /** 显式 Play（sender 发的 Speed=1 在路由层直接忽略，不进入本方法参数语义）。 */
    fun play() {
        synchronized(stateLock) {
            when (state) {
                // 恢复播放必须同步迁移 PLAYING：否则状态机停在 PAUSED_PLAYBACK，
                // 暂停按钮（pause 仅在 PLAYING 生效）失效，GENA 也持续误报 PAUSED_PLAYBACK
                TransportState.PAUSED_PLAYBACK -> {
                    player.resume()
                    transitionTo(TransportState.PLAYING)
                }
                TransportState.NO_MEDIA_PRESENT, TransportState.STOPPED -> {
                    val args = playArgs
                    val resumeStartMs = if (state == TransportState.STOPPED && hasResumeSnapshot) {
                        val snapPos = lastPositionMs
                        val snapDur = lastDurationMs
                        val snapUri = snapshotUri
                        clearResumeSnapshotLocked()
                        // 直播流安全守卫：直播 duration == 0L（或 -1L 已钳为 0L）时，
                        // snapDur - RESUME_END_MARGIN_MS <= -2000L，守卫恒为 false，永不续播。
                        if (snapUri != null &&
                            snapUri == uri &&
                            snapPos > 0L &&
                            snapPos < snapDur - RESUME_END_MARGIN_MS
                        ) {
                            snapPos
                        } else {
                            args?.startPositionMs ?: 0L
                        }
                    } else {
                        args?.startPositionMs ?: 0L
                    }
                    if (args != null) {
                        player.play(
                            args.uri,
                            args.title,
                            args.resolvedMime,
                            args.subtitles,
                            resumeStartMs,
                            args.headers,
                            args.compatAllowed,
                        )
                        transitionTo(TransportState.TRANSITIONING)
                    } else {
                        uri?.let { savedUri ->
                            player.play(savedUri, title, Mime.guessFromUrl(savedUri), startPositionMs = resumeStartMs)
                            transitionTo(TransportState.TRANSITIONING)
                        }
                    }
                }
                TransportState.TRANSITIONING, TransportState.PLAYING -> Unit // 等待 onPlayerPrepared / 已在播放
            }
        }
    }

    fun pause() {
        synchronized(stateLock) {
            if (state == TransportState.PLAYING) {
                player.pause()
                transitionTo(TransportState.PAUSED_PLAYBACK)
            }
        }
    }

    /** 既有外部入口：同步通知 stop listeners(EXTERNAL) 后再 stopPlayer+STOPPED；NO_MEDIA 也通知。 */
    fun stop() = stopWithCause(StopCause.EXTERNAL)

    /** 内部停止入口：同步通知 stop listeners(INTERNAL) 后再停止；NO_MEDIA 也通知。 */
    fun stopInternal() = stopWithCause(StopCause.INTERNAL)

    private fun stopWithCause(cause: StopCause) {
        synchronized(stateLock) {
            stopLocked(cause)
        }
    }

    private fun stopLocked(cause: StopCause) {
        clearResumeSnapshotLocked()
        notifyStopListeners(cause)
        if (state == TransportState.NO_MEDIA_PRESENT) return
        player.stopPlayer()
        transitionTo(TransportState.STOPPED)
    }

    /** 条件内部停止：revision 匹配才等价 stopInternal 并返回 true；不匹配 no-op false；不改 revision。 */
    fun stopInternalIfRevision(expectedRevision: Long): Boolean {
        synchronized(stateLock) {
            if (playbackRevision != expectedRevision) return false
            stopLocked(StopCause.INTERNAL)
            return true
        }
    }

    /**
     * 清本会话：清 uri/title/uriMetadata/PlayArgs，重置速度 1f（经 player.setPlaybackSpeed，不扩 PlayerPort）；
     * 状态不变，STOPPED 后 play() no-op 且 transportActions() 空。
     */
    fun clearPlayback() {
        synchronized(stateLock) {
            clearPlaybackFieldsLocked()
            playbackRevision += 1L
            externalTakeover = true
        }
    }

    /** 条件清本会话：revision 匹配才等价 clearPlayback 并返回新 revision；不匹配 null 零副作用。 */
    fun clearPlaybackIfRevision(expectedRevision: Long): Long? = synchronized(stateLock) {
        if (playbackRevision != expectedRevision) return@synchronized null
        clearPlaybackFieldsLocked()
        playbackRevision += 1L
        externalTakeover = false
        playbackRevision
    }

    /**
     * DLNA Stop listener 锁内清理入口：externalTakeover==true（外部 setUri 已接管）返回 null 不清外部新流；
     * 否则清本会话 uri/PlayArgs + 速度 1x、revision++ 并返回新 revision。
     */
    fun clearPlaybackForStop(): Long? = synchronized(stateLock) {
        if (externalTakeover) return@synchronized null
        clearPlaybackFieldsLocked()
        playbackRevision += 1L
        playbackRevision
    }

    /** 锁内清字段 + 速度重置（调用方负责 revision 与 externalTakeover 规则）。 */
    private fun clearPlaybackFieldsLocked() {
        uri = null
        uriMetadata = null
        title = null
        playArgs = null
        clearResumeSnapshotLocked()
        playbackSpeed = 1f
        player.setPlaybackSpeed(1f)
    }

    /** REL_TIME seek（毫秒）。直播流忽略。 */
    fun seekTo(ms: Long) {
        synchronized(stateLock) {
            if (isLive) return
            val duration = player.durationMs()
            val clamped = if (duration > 0) ms.coerceIn(0, duration) else ms.coerceAtLeast(0)
            player.seekTo(clamped)
        }
    }

    // ---- 播放器回调（app 模块的播放器事件线程调用） ----

    fun onPlayerPrepared() {
        synchronized(stateLock) {
            if (state == TransportState.TRANSITIONING) transitionTo(TransportState.PLAYING)
        }
    }

    /** 自然播完：不通知 stop listener（规则 16）。在 stopPlayer 归零缓存前快照位置/时长。 */
    fun onPlayerEnded() {
        synchronized(stateLock) {
            if (state != TransportState.STOPPED && state != TransportState.NO_MEDIA_PRESENT) {
                captureResumeSnapshotLocked(player.positionMs(), player.durationMs())
            }
            player.stopPlayer()
            transitionTo(TransportState.STOPPED)
        }
    }

    /** 错误路径：不通知 stop listener（规则 16）。 */
    fun onPlayerError() {
        synchronized(stateLock) {
            if (state != TransportState.STOPPED && state != TransportState.NO_MEDIA_PRESENT) {
                captureResumeSnapshotLocked(player.positionMs(), player.durationMs())
            }
            transitionTo(TransportState.STOPPED)
        }
    }

    /**
     * 错误路径（显式位置/时长快照重载）：供 ExoPlayerPort 在归零缓存前传入真实断流位置，
     * 保持 zero-arg 签名与 GENA STOPPED 广播归零语义不变。
     */
    fun onPlayerError(snapshotPositionMs: Long, snapshotDurationMs: Long) {
        synchronized(stateLock) {
            if (state != TransportState.STOPPED && state != TransportState.NO_MEDIA_PRESENT) {
                captureResumeSnapshotLocked(snapshotPositionMs, snapshotDurationMs)
            }
            transitionTo(TransportState.STOPPED)
        }
    }

    // ---- UPnP 查询 ----

    /** GetPositionInfo 需要的当前位置/时长；直播返回 duration=0 */
    fun positionMs(): Long = player.positionMs().coerceAtLeast(0)

    fun durationMs(): Long = if (isLive) 0 else player.durationMs().coerceAtLeast(0)

    /** GetCurrentTransportActions：按状态收紧，避免 sender 调用得到 401 */
    fun transportActions(): List<String> = when (state) {
        TransportState.NO_MEDIA_PRESENT -> emptyList()
        TransportState.TRANSITIONING -> listOf("Stop")
        TransportState.PLAYING ->
            if (isLive) listOf("Pause", "Stop") else listOf("Pause", "Stop", "Seek")
        TransportState.PAUSED_PLAYBACK ->
            if (isLive) listOf("Play", "Stop") else listOf("Play", "Stop", "Seek")
        TransportState.STOPPED ->
            if (uri != null || playArgs != null) listOf("Play") else emptyList()
    }

    fun release() {
        synchronized(stateLock) {
            try {
                player.release()
            } finally {
                listeners.clear()
                stopListeners.clear()
                uriListeners.clear()
            }
        }
    }

    private companion object {
        /** 自然播完阈值：距片尾不足 2s 视为播完，不触发断流续播。 */
        const val RESUME_END_MARGIN_MS = 2_000L
    }
}

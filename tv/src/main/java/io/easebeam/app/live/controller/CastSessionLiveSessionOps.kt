package io.easebeam.app.live.controller

import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.StopCause
import io.easebeam.domain.cast.SubtitleSpec
import io.easebeam.domain.cast.TransportState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A3a.3 会话适配（spec §2.2 规则 16 / D4.2 / D5.1）：把 domain 层 `CastSession` 适配为
 * 控制器依赖的 A1.7 [LiveSessionOps]，并注册 `CastSession` 状态/stop/uri 监听器：
 *
 * - 条件入口/停止/清理/播放控制单一转发，不缓存 revision/uri（读透 `CastSession`，与 `stateLock` 同源）；
 * - `StopCause` 映射为 [LiveStopCause]（EXTERNAL/INTERNAL 按调用入口区分，不维护共享布尔标志）；
 * - 监听器逐个 `runCatching` 隔离，单个回调抛异常不影响其它监听器与 `CastSession`；
 * - [release] 幂等注销 `CastSession` 上注册的桥接监听器并清空本地监听器列表；注销后不再回调。
 *   控制器的 `release()` 负责移除自身回调，[release] 负责解除 `CastSession` 上的桥接。
 */
class CastSessionLiveSessionOps(
    private val session: CastSession,
) : LiveSessionOps {

    private val released = AtomicBoolean(false)
    private val stateListeners = CopyOnWriteArrayList<(TransportState) -> Unit>()
    private val stopListeners = CopyOnWriteArrayList<(LiveStopCause) -> Unit>()
    private val uriListeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val stateBridge: (TransportState) -> Unit = { state ->
        stateListeners.forEach { runCatching { it(state) } }
    }

    private val stopBridge: (StopCause) -> Unit = { cause ->
        val mapped = when (cause) {
            StopCause.EXTERNAL -> LiveStopCause.EXTERNAL
            StopCause.INTERNAL -> LiveStopCause.INTERNAL
        }
        stopListeners.forEach { runCatching { it(mapped) } }
    }

    private val uriBridge: (String) -> Unit = { uri ->
        uriListeners.forEach { runCatching { it(uri) } }
    }

    init {
        session.addListener(stateBridge)
        session.addStopListener(stopBridge)
        session.addUriListener(uriBridge)
    }

    override val uri: String?
        get() = session.uri

    override val playbackRevision: Long
        get() = session.playbackRevision

    override fun setUriIfRevision(
        expectedRevision: Long,
        newUri: String,
        metadata: String?,
        displayTitle: String?,
        subtitles: List<SubtitleSpec>,
        startPositionMs: Long,
        headers: Map<String, String>,
        mimeType: String?,
        compatAllowed: Boolean,
    ): Long? = session.setUriIfRevision(
        expectedRevision = expectedRevision,
        newUri = newUri,
        metadata = metadata,
        displayTitle = displayTitle,
        subtitles = subtitles,
        startPositionMs = startPositionMs,
        headers = headers,
        mimeType = mimeType,
        compatAllowed = compatAllowed,
    )

    override fun stopInternalIfRevision(expectedRevision: Long): Boolean =
        session.stopInternalIfRevision(expectedRevision)

    override fun clearPlaybackIfRevision(expectedRevision: Long): Long? =
        session.clearPlaybackIfRevision(expectedRevision)

    override fun clearPlaybackForStop(): Long? = session.clearPlaybackForStop()

    override fun play() = session.play()

    override fun pause() = session.pause()

    override fun setPlaybackSpeed(speed: Float) = session.setPlaybackSpeed(speed)

    override fun addStateListener(l: (TransportState) -> Unit) {
        if (!released.get()) stateListeners.add(l)
    }

    override fun removeStateListener(l: (TransportState) -> Unit) {
        stateListeners.remove(l)
    }

    override fun addStopListener(l: (LiveStopCause) -> Unit) {
        if (!released.get()) stopListeners.add(l)
    }

    override fun removeStopListener(l: (LiveStopCause) -> Unit) {
        stopListeners.remove(l)
    }

    override fun addUriListener(l: (String) -> Unit) {
        if (!released.get()) uriListeners.add(l)
    }

    override fun removeUriListener(l: (String) -> Unit) {
        uriListeners.remove(l)
    }

    /** 注销 `CastSession` 桥接监听器并清空本地监听器；幂等。 */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        session.removeListener(stateBridge)
        session.removeStopListener(stopBridge)
        session.removeUriListener(uriBridge)
        stateListeners.clear()
        stopListeners.clear()
        uriListeners.clear()
    }
}

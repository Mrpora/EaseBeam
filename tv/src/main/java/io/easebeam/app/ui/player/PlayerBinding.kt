package io.easebeam.app.ui.player

import android.app.Activity
import android.content.Context
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.ui.PlayerView
import io.easebeam.app.CastBus
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.StopCause
import io.easebeam.domain.cast.TransportState

/**
 * 播放绑定层（阶段 0 共享外壳，spec D3 / §2.3）：持有 `CastBus.playerPort` 读取、
 * `PlayerView` surface 挂接守卫与兼容解码视图宿主（`ExoPlayerPort.CompatVideoHost`）、
 * 换源冻结层宿主（A3a.6a `ExoPlayerPort.FreezeHost` → 懒建 `VideoFreezeOverlay`），
 * 以及会话/轨变化 listener 与自然播完回调的绑定清理。
 *
 * 抽取自 `PlayerActivity` 的绑定面（原 `playerForUi()` / `ensureSessionListener()` /
 * `surfaceGuardListener` / `compatHostImpl` / `attachSurfaceFromBus()` /
 * `ensureCompatHost()` / `raiseOsdAboveVideo()` / `ensureNaturalEndedHook()` 及
 * `onDestroy` 清理段）；行为逐字保留：VOD 路径零变化。
 *
 * 宿主导入：视图构建后由 `PlayerActivity` 注入 [playerView]（挂载目标）、
 * [onSessionEvent]（会话事件回主线程 tick）、[onTracksChanged]（抽屉打开期轨变化重建）、
 * [onCompatVideoAttached]（兼容接管反馈）与 [osdLayersProvider]（OSD 提层顺序）。
 */
class PlayerBinding(private val activity: Activity) : ExoPlayerPort.CompatVideoHost {

    /** 兼容后端视图构造 Context：须为 Activity（渲染 SurfaceView 依赖 WindowManager/display）。 */
    override val compatContext: Context get() = activity

    /** 宿主 PlayerView（视图构建后注入；未注入时 surface/compat 挂载安全跳过）。 */
    var playerView: PlayerView? = null

    /** 会话状态变化回调（原 `sessionListener` 的 `mainHandler.post(tickOnce)` 落点）。 */
    var onSessionEvent: (() -> Unit)? = null

    /** 外部停止回调（发送端 SOAP Stop 触发 `StopCause.EXTERNAL` 时回调，附带锁内快照的 playbackRevision）。 */
    var onExternalStop: ((Long) -> Unit)? = null

    /** 播放器轨变化回调（原 `surfaceGuardListener.onTracksChanged` 的抽屉重建分支）。 */
    var onTracksChanged: (() -> Unit)? = null

    /** 兼容视频挂入后回调（原 `attachCompatVideo` 尾部 `showFeedback(player_compat_switched)`）。 */
    var onCompatVideoAttached: (() -> Unit)? = null

    /**
     * OSD 提层顺序（按最终 z 序：topBar → statusPill → bottomBar → resumeToast →
     * errorView → drawerHost → clockView）。未注册时 [raiseOsdAboveVideo] 回落只提
     * 传入的 osdRoot。
     */
    var osdLayersProvider: (() -> List<View>)? = null

    @Volatile
    private var released = false

    @Volatile
    private var attachedSession: CastSession? = null
    private var attachedStopListener: ((StopCause) -> Unit)? = null
    private var surfaceGuardPlayer: Player? = null
    private var hookedPort: ExoPlayerPort? = null
    private var naturalEndedCallback: ((String) -> Unit)? = null

    /** 当前 Bus 上的 ExoPlayerPort（服务未装配 / 类型不符时为 null）。 */
    fun port(): ExoPlayerPort? = CastBus.playerPort as? ExoPlayerPort

    // ---- 换源冻结层（A3a.6a，spec §8 层②）：port.freezeHost 注入桥 + 懒建 VideoFreezeOverlay ----

    /**
     * 冻结层宿主桥（稳定身份供 [ensureFreezeHost] 身份判等）：把 port 的抓帧门委托给
     * 懒建的 [VideoFreezeOverlay]（本页 [playerView] 就绪后才有意义；未注入视图时
     * fail-open 同步直通，不阻塞换台）。
     */
    private val freezeHostBridge = object : ExoPlayerPort.FreezeHost {
        override fun captureThenSwitch(frameAvailable: Boolean, compatActive: Boolean, proceed: () -> Unit) {
            val view = playerView
            if (view == null) {
                proceed()
                return
            }
            val overlay = freezeOverlay ?: VideoFreezeOverlay(view).also { freezeOverlay = it }
            overlay.captureThenSwitch(frameAvailable, compatActive, proceed)
        }

        override fun onLeaveFrame() {
            freezeOverlay?.onLeaveFrame()
        }
    }

    /** 本页冻结层实例（懒建；[release] 撤除并回收）。 */
    private var freezeOverlay: VideoFreezeOverlay? = null

    /**
     * 与当前 port 对齐冻结层宿主（A3a.6a；同 [ensureCompatHost] 形态，服务重装配会换
     * port 实例，由调用方在 onCreate/runTick 收敛注入）。
     */
    fun ensureFreezeHost() {
        if (released) return
        port()?.let { port ->
            if (port.freezeHost !== freezeHostBridge) port.freezeHost = freezeHostBridge
        }
    }

    /**
     * 当前可挂 UI 的播放器：CastBus.playerPort 是 domain 的 PlayerPort 接口类型，
     * playerForUi 是 ExoPlayerPort（T8）的 UI 侧方法，安全向下转型取得；
     * 服务未装配 / released 后返回 null（T8 契约：null = 无可挂播放器）。
     */
    fun playerForUi(): Player? = port()?.playerForUi()

    /**
     * surface 竞态守卫（spec §3）：STATE_READY（= onPlayerPrepared 路径）后重挂
     * `view.player = port.playerForUi()`——防快速投屏时 service 后建 player 导致有声无画。
     */
    private val surfaceGuardListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) attachSurfaceFromBus()
        }

        override fun onTracksChanged(tracks: Tracks) {
            // 抽屉打开期间轨变化（attachSubtitles 晚挂载完成/投屏换源）：重建行刷新
            // 外挂轨分区；焦点回落选中/首行（选中标记由重建逻辑恢复）
            onTracksChanged?.invoke()
        }
    }

    /** 会话监听回调（原 PlayerActivity.sessionListener 等价；回调可能在 HTTP 连接线程）。 */
    private val sessionListener: (TransportState) -> Unit = { _ ->
        if (!released) onSessionEvent?.invoke()
    }

    /** 主线程：把当前 Bus 上的播放器挂上 PlayerView（幂等；实例变化时换挂监听）。 */
    fun attachSurfaceFromBus() {
        if (released) return
        val p = playerForUi() ?: return
        if (surfaceGuardPlayer !== p) {
            surfaceGuardPlayer?.removeListener(surfaceGuardListener)
            p.addListener(surfaceGuardListener)
            surfaceGuardPlayer = p
        }
        val view = playerView ?: return
        if (view.player !== p) view.player = p
    }

    /** 与当前 port 对齐兼容视图宿主（服务重装配会换 port 实例，runTick 每 tick 收敛）。 */
    fun ensureCompatHost() {
        if (released) return
        port()?.let { port ->
            if (port.compatHost !== this) port.compatHost = this
        }
    }

    /**
     * OSD 重新置于视频层之上（兼容视图后挂入，需显式提层；幂等；抽屉在 OSD/错误之上、
     * 时钟恒最上——M12 §4.5/§4.7）。按 [osdLayersProvider] 注入的层序依次
     * `bringToFront()`；未注入时只提 [osdRoot]。
     */
    fun raiseOsdAboveVideo(osdRoot: View) {
        val layers = osdLayersProvider?.invoke()
        if (!layers.isNullOrEmpty()) {
            layers.forEach { it.bringToFront() }
        } else {
            osdRoot.bringToFront()
        }
    }

    // ---- 兼容解码宿主：Exo 解不动时由 ExoPlayerPort 移交兼容解码后端，渲染视图挂当前页最上层 ----

    /** 兼容后端视图（attachCompatVideo 挂载，供播中缩略图抓取等复用）。 */
    private var compatVideoView: View? = null

    /** 当前活跃的视频渲染 SurfaceView（兼容后端优先，支持容器视图内嵌 SurfaceView，否则 Exo PlayerView）。 */
    fun activeVideoSurfaceView(): SurfaceView? =
        findFirstSurfaceView(compatVideoView) ?: (playerView?.videoSurfaceView as? SurfaceView)

    private fun findFirstSurfaceView(view: View?): SurfaceView? {
        if (view == null) return null
        if (view is SurfaceView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstSurfaceView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    override fun attachCompatVideo(view: View) {
        val root = playerView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        compatVideoView = view
        root.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        raiseOsdAboveVideo(root)
        onCompatVideoAttached?.invoke()
    }

    override fun detachCompatVideo(view: View) {
        if (compatVideoView === view) compatVideoView = null
        playerView?.removeView(view)
    }

    /**
     * 与当前 port 对齐自然结束回调（与 [ensureCompatHost] 同形，runTick 每 tick 收敛）：
     * port 实例变化或回调未绑/非本页回调时绑定 [callback]。**onPause 不清理**（HOME 后台
     * 播放继续，自然播完后仍需连播）；仅 [release] 身份判等清理。
     */
    fun ensureNaturalEndedHook(callback: (String) -> Unit) {
        if (released) return
        naturalEndedCallback = callback
        val port = port() ?: return
        if (hookedPort !== port || port.onNaturalEnded !== callback) {
            hookedPort?.let { old ->
                if (old !== port && old.onNaturalEnded === callback) old.onNaturalEnded = null
            }
            port.onNaturalEnded = callback
            hookedPort = port
        }
    }

    /** session 监听随服务生命周期换绑（改名/重发现/START_STICKY 重启都会换实例）。 */
    fun ensureSessionListener() {
        if (released) return
        val s = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
        if (s !== attachedSession) {
            attachedSession?.removeListener(sessionListener)
            attachedStopListener?.let { oldListener -> attachedSession?.removeStopListener(oldListener) }
            attachedStopListener = null
            // 先更新 attachedSession 再挂监听，且闭包直接捕获目标 session，消除首停读取旧/空 session 的竞态
            attachedSession = s
            if (s != null) {
                val listener: (StopCause) -> Unit = { cause ->
                    if (!released && cause == StopCause.EXTERNAL) {
                        onExternalStop?.invoke(s.playbackRevision)
                    }
                }
                attachedStopListener = listener
                s.addListener(sessionListener)
                s.addStopListener(listener)
            }
        }
    }

    /**
     * 销毁清理（等价原 `PlayerActivity.onDestroy` 绑定清理段）：撤会话监听、surface
     * 守卫 listener、compatHost/freezeHost 身份判等置空、冻结层撤除并回收位图、
     * 自然结束回调身份判等置空。幂等。
     */
    fun release() {
        released = true
        attachedSession?.removeListener(sessionListener)
        attachedStopListener?.let { oldListener -> attachedSession?.removeStopListener(oldListener) }
        attachedStopListener = null
        attachedSession = null
        compatVideoView = null
        surfaceGuardPlayer?.removeListener(surfaceGuardListener)
        surfaceGuardPlayer = null
        port()?.let { port ->
            if (port.compatHost === this) port.compatHost = null
            if (port.freezeHost === freezeHostBridge) port.freezeHost = null
        }
        // A3a.6a：先撤 port 注入再撤冻结层本体（GONE + 位图回收 + 在途抓帧作废）
        freezeOverlay?.onLeaveFrame()
        freezeOverlay = null
        // M12 §4.4：仅销毁清空自然结束回调（onPause 刻意保留——后台自然播完仍要连播）；
        // 身份判等只清本页回调，避免误清后起实例的绑定
        hookedPort?.let { port ->
            val cb = naturalEndedCallback
            if (cb != null && port.onNaturalEnded === cb) port.onNaturalEnded = null
        }
        hookedPort = null
    }
}

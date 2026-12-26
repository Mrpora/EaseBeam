package io.easebeam.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.view.View
import android.os.Looper
import android.util.Log
import java.io.IOException
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import io.easebeam.app.compat.CodecPackAudioRenderer
import io.easebeam.app.compat.CompatAudioTrack
import io.easebeam.app.compat.CompatBackend
import io.easebeam.app.compat.CompatSubtitleTrack
import io.easebeam.app.compat.LanMediaUrl
import io.easebeam.app.compat.NativeMedia
import io.easebeam.app.compat.StreamCompatPlayer
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.live.parse.LiveRoute
import io.easebeam.app.live.parse.LiveRouteResolver
import io.easebeam.app.live.port.HeaderPlan
import io.easebeam.app.live.port.HttpHeaderPlan
import io.easebeam.app.live.port.LiveLoadErrorHandlingPolicy
import io.easebeam.app.live.port.PortEvent
import io.easebeam.app.live.port.PortEventDispatcher
import io.easebeam.app.live.port.PortEventMapper
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.PlayerPort
import io.easebeam.domain.cast.SubtitleSpec
import java.util.concurrent.atomic.AtomicLong

/**
 * PlayerPort 的 Media3/ExoPlayer 适配器（Task 8）。
 *
 * 线程模型（spec §3，brief）：
 * - 全部播放器操作（play/pause/resume/stopPlayer/seekTo/setPlaybackSpeed/release/轮询）
 *   经 [mainHandler] marshal 到主线程——ExoPlayer 要求创建与访问在同一应用线程；
 * - release 终态闸（审查 M-2）：released @Volatile 在 release 主线程体置位，全部
 *   指令的主线程体开头检测为 true 即丢弃（防迟到指令/孤儿播放器，见字段 KDoc）；
 * - 500ms 主线程轮询把 position/duration/isLive 缓存到 @Volatile 字段，HTTP 连接线程
 *   （ControlServer 的 GetPositionInfo 轮询）廉价读取，绝不在主线程外触碰播放器；
 * - Player.Listener 回调在主线程触发（与创建线程一致），直接回调 [sessionRef]
 *   （CastSession 状态字段 @Volatile，transitionTo 的 listener 链自带 CopyOnWriteArrayList）。
 *
 * 行为规格（brief / spec §5.7-§5.8）：
 * - 路由（M2-W3 T6 起**三条**，设计 §3.5 P3-14）：① `rtsp://` scheme →
 *   RtspMediaSource（media3-rtsp 官方模块独立例外，直播语义=duration C.TIME_UNSET
 *   →缓存 -1→CastSession.isLive 现有直播先例全链生效：进度条隐藏/seek 忽略/
 *   transportActions 无 Seek——T1 强制输入的直播语义落地以 RtspRouteDurationTest
 *   androidTest 实测 duration 为证，非硬编码标签）；② mime 显式
 *   `application/x-mpegURL`（及 `application/vnd.apple.mpegurl`，Sink 清单同声明的
 *   变体）→ HlsMediaSource；③ 其余（含 null / dash+xml）→ ProgressiveMediaSource
 *   （spec §4.2：M1 不承诺 DASH，.mpd 走 Progressive 尝试，失败进入标准播放器错误
 *   处理）。RTSP 判定先于 mime（rtsp URL 无 mime 语义，scheme 优先避免未来 mime
 *   推断误路由）；RTSP 不经 lan://（domain LanUri 拒产，SchemeDispatchDataSource
 *   门卫不变）也不落播放记录（W5 才有记录面，当前零记录代码即零改动）；
 * - HTTP 数据源：UA 伪装桌面 Chrome（国内 CDN 过滤非浏览器 UA）、
 *   setAllowCrossProtocolRedirects(true)（http→https 跳转）、connect/read 超时 8s；
 * - playWhenReady=true（SetAVTransportURI 自动播放是 domain 之上的硬性兼容要求）；
 * - STATE_READY → sessionRef.onPlayerPrepared()；STATE_ENDED → onPlayerEnded()；
 *   onPlayerError → onPlayerError()（日志含 errorCodeName，排查"有声无画"）。
 *
 * duration 缓存约定：C.TIME_UNSET（未知/直播）→ 缓存 -1；positionMs/durationMs
 * 只读缓存（500ms 内的陈旧度是设计内折衷）。
 */
class ExoPlayerPort(context: Context) : PlayerPort {

    /** 当前会话回填槽位：ReceiverService 的创建顺序为 先 port 后 session，创建后回填。 */
    @Volatile
    var sessionRef: CastSession? = null

    /**
     * 自然播完回调（M12 §4.4）：仅在播放器自然到达结尾时触发（Exo STATE_ENDED /
     * 兼容后端 onEnded），携带结束时的播放 URI（[lastPlayUri]）。stopPlayer()/
     * BACK/发送端 Stop/错误路径均不触发。播放页注册与清理见 PlayerActivity
     * （ensureNaturalEndedHook / onDestroy 身份判等清理）。
     */
    @Volatile
    var onNaturalEnded: ((endedUri: String) -> Unit)? = null

    /**
     * 兼容解码视图宿主（D-M10-12/13）：播放页实现，把 [CompatBackend] 的渲染视图挂进
     * 自己的视图树并置于 OSD 之下。为 null 时（无 UI 的纯投屏场景）兜底不可用——
     * 此时宁可报播放错误，也不静默黑屏。
     */
    interface CompatVideoHost {
        /** 兼容后端视图构造用 Context（须为 Activity：渲染 SurfaceView 依赖其
         * WindowManager/display 计算渲染尺寸；applicationContext 下 4K 帧会按 1:1 绘制）。 */
        val compatContext: android.content.Context

        fun attachCompatVideo(view: View)
        fun detachCompatVideo(view: View)
    }

    /** 兼容兜底挂起状态（DLNA 投屏先于 PlayerActivity 挂载到达时暂存，宿主注册后自动恢复）。 */
    private data class PendingCompat(val gen: Long, val reason: String)

    @Volatile
    private var pendingCompat: PendingCompat? = null

    /** 播放页注册的兼容视图宿主（主线程写读）。 */
    @Volatile
    var compatHost: CompatVideoHost? = null
        set(value) {
            field = value
            if (value != null && pendingCompat != null) {
                mainHandler.post {
                    val cur = pendingCompat ?: return@post
                    if (released || compatHost !== value || compat != null) return@post
                    if (cur.gen != playGeneration.get()) {
                        pendingCompat = null
                        return@post
                    }
                    pendingCompat = null
                    Log.i(TAG, "compat: 视图宿主已就绪，恢复挂起兜底 (gen=${cur.gen})")
                    startCompat(cur.reason)
                }
            }
        }

    /**
     * 换源冻结层宿主（A3a.6a，spec §8 层②）：由 PlayerBinding 注入 [io.easebeam.app.ui.player.VideoFreezeOverlay]
     * 实例。全部方法主线程调用（play/stop/release 主线程体内）。为 null 时（无 UI 的纯投屏
     * 场景/服务后台）换源直通不冻结——fail-open，不阻塞换台。
     */
    interface FreezeHost {

        /**
         * 换源前抓帧门：尝试冻结当前画面后回调 [proceed]。约定：
         * - [proceed] 恰好回调一次（抓帧成功/失败/超时），或在不适用时**同步立即**回调
         *   （资格不满足 = 零额外延迟）；
         * - 绝不阻塞换台（fail-open）；proceed 闭包内部由 port 自身做代次/release 复查，
         *   抓帧窗内被新 play/stop/release 取代时 proceed 被作废丢弃（0 次执行）；
         * - [frameAvailable] = 上一源已渲染至少一帧（`onRenderedFirstFrame` 曾到达）；
         * - [compatActive] = 兼容解码后端接管播放中（抓帧不适用，实现须同步直通）。
         */
        fun captureThenSwitch(frameAvailable: Boolean, compatActive: Boolean, proceed: () -> Unit)

        /** 撤除冻结层（新源首帧已渲染 / stop / error / ended / audio-only Ready / compat 接管）；使在途抓帧回调过期丢弃。 */
        fun onLeaveFrame()
    }

    /** 换源冻结层宿主（主线程写读；PlayerBinding 每 tick 收敛注入、release 撤除）。 */
    @Volatile
    var freezeHost: FreezeHost? = null

    /** 兼容解码播放器实例：非 null = 已切换到兼容解码后端。 */
    @Volatile
    private var compat: CompatBackend? = null

    /** 兼容后端最近一次人话错误（供播放页提示，如「未安装解码包」）；新 play 清空。 */
    @Volatile
    private var compatErrorMsg: String? = null

    fun compatErrorMessage(): String? = compatErrorMsg

    /** 已尝试过兜底（一次性闸：失败后不再反复切换，错误照常上抛）。 */
    private var compatTried = false

    /** 通用容器/纯音频外置解码包转封装桥（AVI / ASF / WMV / WMA / APE / WavPack / TTA 等）。 */
    @Volatile
    private var remuxSession: io.easebeam.app.compat.CodecPackRemuxSession? = null
    private var remuxTried = false

    private fun stopRemuxSession() {
        val old = remuxSession
        remuxSession = null
        if (old != null) runCatching { old.close() }
    }

    private fun tryStartRemux(
        uri: String,
        headers: Map<String, String>,
        subtitles: List<SubtitleSpec>,
        p: ExoPlayer,
    ): Boolean {
        if (remuxTried) return false
        val pack = io.easebeam.app.codec.CodecPackSession.load(appContext) ?: return false
        if (!pack.supportsRemuxToMkv) return false
        remuxTried = true
        return try {
            stopRemuxSession()
            val sess = io.easebeam.app.compat.CodecPackRemuxSession.open(appContext, pack, uri, headers)
            remuxSession = sess
            Log.i(TAG, "remux handoff started: uri=${UrlRedactor.redact(uri)}")
            val src = buildMediaSource(sess.playbackUrl, "video/x-matroska", subtitles, emptyMap(), compatAllowed = false)
            p.setMediaSource(src)
            p.prepare()
            p.playWhenReady = true
            startPollingLocked()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "remux handoff failed: ${t.javaClass.simpleName}: ${t.message}")
            stopRemuxSession()
            false
        }
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 播放器实例：仅主线程创建/访问；@Volatile 保证 playerForUi 跨线程读到的可见性。 */
    @Volatile
    private var player: ExoPlayer? = null

    /**
     * release 终态标志（审查 M-2）：release() 主线程体开头置位；全部播放器指令
     * （play/pause/resume/stopPlayer/seekTo/setPlaybackSpeed）的主线程体开头检测，
     * 为 true 即丢弃——覆盖"release 后迟到指令"的一切路径（含 teardown 窗口里
     * 仍在解析的 SetAVTransportURI 会创建孤儿播放器的路径）。@Volatile：置位在
     * 主线程体、检测也在主线程体（FIFO 队列保证 release 体先于其后入队的指令体
     * 执行），任意线程调用入口无需额外同步。
     */
    @Volatile
    private var released = false

    /**
     * 播放代次（D4.2 / §2.2 规则 3）：`play()` 在调用线程入口原子自增；主线程 pending
     * play 执行前/复查时丢弃旧代；`stopPlayer()`/`release()` 也递增。A3a.3
     * `LivePlayerOps.currentPlayGeneration()` 读取此值并在 setUriIfRevision 后保存为
     * expectedPlayGeneration，与 PortEvent.playGeneration 对齐。
     */
    private val playGeneration = AtomicLong(0L)

    /**
     * 当前已应用/激活的播放代次（主线程写，@Volatile 供回调入口读取）：仅在主线程 play
     * 体通过代次复查并应用时置为本次 gen；`stopPlayer`/`release` 递增 playGeneration 后
     * 此处保持旧值，从而 `activePlayGeneration == playGeneration.get()` 为 false，迟到回调
     * 不迁移会话状态（PortEvent 仍按入口快照 gen 投递，由控制器过滤）。
     */
    @Volatile
    private var activePlayGeneration: Long = 0L

    /** PortEvent 异步投递器（A1.2 `PortEventDispatcher`：COW listener + 投递时快照 + runCatching 隔离；release 清空）。 */
    private val portEventDispatcher = PortEventDispatcher { action ->
        mainHandler.post {
            if (!released) action()
        }
    }

    /** 直播 `compatAllowed=false` 不支持轨错误一次性闸（每次 play() 复位）。 */
    @Volatile
    private var liveUnsupportedErrorEmitted = false

    /** 直播源（compatAllowed=false）注入的禁内部重试策略；VOD 保持 DefaultLoadErrorHandlingPolicy。 */
    private val liveLoadErrorHandlingPolicy = LiveLoadErrorHandlingPolicy()

    /**
     * Exo surface 是否已渲染过至少一帧（A3a.6a 冻结层资格：`onRenderedFirstFrame` 置位，
     * 换源应用时复位——新源待首帧）。主线程写读；internal 仅供本模块单测注入观测。
     */
    @Volatile
    internal var surfaceHasRenderedFrame = false

    /** HTTP 连接线程廉价读取的进度缓存（500ms 陈旧度内）。 */
    @Volatile
    private var cachedPositionMs: Long = 0L

    /** -1 = 未知/直播（C.TIME_UNSET 映射），原样返回。 */
    @Volatile
    private var cachedDurationMs: Long = -1L

    /** 当前窗口是否直播（Timeline.Window.isLive）。 */
    @Volatile
    private var cachedIsLive: Boolean = false

    /** T6 ①席 I-2：直播语义实测访问器（500ms 轮询缓存的只读出口——duration 真测断言用）。 */
    fun isLive(): Boolean = cachedIsLive

    /**
     * 当前/最新播放代次（A3a.3 `LivePlayerOps.currentPlayGeneration()` 读取入口）：与
     * `play()` 调用线程入口自增及 PortEvent.playGeneration 同源。
     */
    fun currentPlayGeneration(): Long = playGeneration.get()

    /** 订阅 PortEvent（异步主线程投递；A3a.3 控制器经 `LivePlayerOps.addPortListener` 调用）。 */
    fun addPortListener(listener: (PortEvent) -> Unit) {
        portEventDispatcher.addListener(listener)
    }

    /** 注销 PortEvent；[release] 清空全部 listener。 */
    fun removePortListener(listener: (PortEvent) -> Unit) {
        portEventDispatcher.removeListener(listener)
    }

    /** 复用的 Window scratch 对象（仅主线程触碰，避免每 500ms 分配）。 */
    private val windowScratch = Timeline.Window()

    /**
     * 最近一次 play()/attachSubtitles 的字幕清单（W4 T4 起已消费——buildMediaSource 经
     * [DefaultMediaSourceFactory] 转成 MediaItem.SubtitleConfiguration 挂载；本字段留作
     * 状态快照与日志口径。写读均在主线程 body 内，@Volatile 覆盖跨 play 的日志读取）。
     */
    @Volatile
    private var pendingSubtitles: List<SubtitleSpec> = emptyList()

    /** 最近一次 play() 的媒体 uri/mime（[attachSubtitles] MediaItem 重建/兼容日志；主线程写读）。 */
    @Volatile
    private var lastPlayUri: String? = null

    @Volatile
    private var lastPlayMime: String? = null

    /**
     * 最近一次 play() 的完整可复用参数快照（D4.2：`attachSubtitles` 重建 MediaSource 时复用
     * headers/mime/compatAllowed）。internal 仅便于同模块测试直接断言；主线程写读。
     */
    internal data class LastPlayArgs(
        val uri: String,
        val mimeType: String?,
        val headers: Map<String, String>,
        val compatAllowed: Boolean,
    )

    @Volatile
    internal var lastPlayArgs: LastPlayArgs? = null

    /** 轮询任务：自续 500ms；player 为 null 或已 release 时自然停止。 */
    private val pollTask: Runnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (compat == null) {
                cachedPositionMs = p.currentPosition.coerceAtLeast(0)
                cachedDurationMs = p.duration.let { if (it == C.TIME_UNSET || it <= 0) -1 else it }
                cachedIsLive = isCurrentWindowLive(p)
            }
            // W5 T3 钩子①（30s 节拍）：缓存刷新后顺路判时间闸（窗满才写，选型=时间闸
            // 非 tick 计数，披露见 PlayRecorder 类 KDoc；无记录面/闸未满均为廉价早退）
            PlayRecorder.tickFlush()

            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    /**
     * 按协议作用域计算一次播放的有效头计划（D4.2/§4.1）：
     * - HTTP(S) 等：`HttpHeaderPlan.split(headers)` 的 UA + 其余头；
     * - RTSP：仅 UA（RtspMediaSource 1.3.1 只有 setUserAgent）；
     * - RTMP/UDP：忽略全部自定义头（无 header API，RtmpDataSource/UdpDataSource 不消费）。
     */
    internal fun playbackHeaderPlan(uri: String, headers: Map<String, String>): HeaderPlan {
        val plan = HttpHeaderPlan.split(headers)
        return when (schemeOf(uri)) {
            RTSP_SCHEME -> HeaderPlan(plan.userAgent, emptyMap())
            "rtmp", "udp" -> HeaderPlan(HttpHeaderPlan.SPOOFED_USER_AGENT, emptyMap())
            else -> plan
        }
    }

    /**
     * 数据源工厂（T6 scheme 分派配方，`app/lan/LanDataSource` 类 KDoc"正确 T6 配方"落地）：
     * - base = M1 既有链：UA 伪装 DefaultHttpDataSource 作 baseDataSource 的 DefaultDataSource
     *   包装——http(s) 经 base 兜底落伪装栈（M1 行为，E2E 33/33 回归红线）、file/content/asset
     *   走 DefaultDataSource 内建分支、其余未知 scheme 沿 M1 现状行为；
     * - `lan` → [lanFactoryProvider] 钩子（置入点×2：debug 变体 DebugConfigReceiver 注入
     *   LanDebugStore 工厂；release 正式装配=M3BrowseActivity 首次进入页面时置入进程
     *   自有复合浏览器工厂——T10 fix r1 C1，W3 T4 落点随旧页退役迁至浏览页）取
     *   LanDataSource.Factory 产物；
     *   未接线（release 未进过浏览页）时 lan:// 显式 IOException 人话失败，绝不误入
     *   base 伪装栈。
     *
     * 头计划（D4.2）：UA 经 [DefaultHttpDataSource.Factory.setUserAgent] 设置、其余 canonical
     * 头经 `setDefaultRequestProperties`（[playbackHeaderPlan] 剔除 UA 并按协议作用域裁剪）；
     * 空 headers 时 UA=既有伪装值、无请求头，与 M1 完全一致。
     *
     * ⚠ 禁止 `DefaultDataSource.Factory(context, lanFactory)` 直灌（media3 1.3.1
     * DefaultDataSource.open 原生分支仅 file/asset/content/rtmp/udp/data/rawresource，
     * 其余一切 scheme 无条件落 baseDataSource——http/https 会误入 LanDataSource 致 M1
     * 立即回归，字节码实证见 LanDataSource 类 KDoc 禁令）。
     */
    internal fun buildDataSourceFactory(uri: String, headers: Map<String, String>): DataSource.Factory {
        val plan = playbackHeaderPlan(uri, headers)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(plan.userAgent)
            .setAllowCrossProtocolRedirects(false)
            .setConnectTimeoutMs(HTTP_TIMEOUT_MS)
            .setReadTimeoutMs(HTTP_TIMEOUT_MS)
        if (plan.headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(plan.headers)
        }
        val baseFactory = DefaultDataSource.Factory(appContext, httpFactory)
        return DataSource.Factory { SchemeDispatchDataSource(baseFactory, lanFactoryProvider?.invoke()) }
    }

    /**
     * 路由 + 头 + 外挂轨建源（D4.1/D4.2，唯一路由调用点）：
     * - 先经 [LiveRouteResolver.resolve] 得到路由：直播（compatAllowed=false）URL-only
     *   （忽略 mime/字幕）；VOD 空字幕显式分支（rtsp→RtspMediaSource；mime ∈ HLS_MIME_TYPES
     *   →HlsMediaSource；其余含 `.mpd` → ProgressiveMediaSource）；VOD 有字幕→DEFAULT_FACTORY；
     * - 直播（compatAllowed=false）的 Progressive/HLS 注入 [LiveLoadErrorHandlingPolicy]
     *   禁 Media3 内部重试；VOD 保持 Media3 默认策略零变化；
     * - RTSP 超时档=RtspMediaSource DEFAULT_TIMEOUT_MS 同值 8s（RTP 数据面空闲超时）；
     *   RTSP UA 仅在 live 或显式传入 headers 时设置（VOD 空 headers 保持既有默认 UA 精确不变）；
     * - VOD DEFAULT_FACTORY（有字幕）沿用 [DefaultMediaSourceFactory] + MediaItem.SubtitleConfiguration
     *   （SubtitleConfiguration id=`ext:<i>`，language 原样；MergingMediaSource 内部形态）。
     */
    internal fun buildMediaSource(
        uri: String,
        mimeType: String?,
        subtitles: List<SubtitleSpec> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        compatAllowed: Boolean = true,
    ): MediaSource {
        val route = LiveRouteResolver.resolve(uri, mimeType, subtitles.isEmpty(), compatAllowed)
        val plan = playbackHeaderPlan(uri, headers)
        return when (route) {
            LiveRoute.RTSP -> {
                val factory = RtspMediaSource.Factory().setTimeoutMs(RTSP_TIMEOUT_MS)
                if (!compatAllowed || headers.isNotEmpty()) factory.setUserAgent(plan.userAgent)
                if (!compatAllowed) factory.setLoadErrorHandlingPolicy(liveLoadErrorHandlingPolicy)
                factory.createMediaSource(
                    MediaItem.Builder().setUri(uri).setMimeType(mimeType).build(),
                )
            }

            LiveRoute.HLS -> {
                val factory = HlsMediaSource.Factory(buildDataSourceFactory(uri, headers))
                if (!compatAllowed) factory.setLoadErrorHandlingPolicy(liveLoadErrorHandlingPolicy)
                factory.createMediaSource(
                    MediaItem.Builder().setUri(uri).setMimeType(mimeType).build(),
                )
            }

            LiveRoute.PROGRESSIVE -> {
                val factory = ProgressiveMediaSource.Factory(buildDataSourceFactory(uri, headers))
                if (!compatAllowed) factory.setLoadErrorHandlingPolicy(liveLoadErrorHandlingPolicy)
                factory.createMediaSource(
                    MediaItem.Builder().setUri(uri).setMimeType(mimeType).build(),
                )
            }

            LiveRoute.DEFAULT_FACTORY -> {
                val mediaItem = MediaItem.Builder()
                    .setUri(uri)
                    .setMimeType(mimeType)
                    .setSubtitleConfigurations(
                        subtitles.mapIndexed { i, s ->
                            MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.uri))
                                .setMimeType(s.mimeType)
                                .setLanguage(s.language)
                                .setId(EXT_TRACK_ID_PREFIX + i)
                                .build()
                        },
                    )
                    .build()
                DefaultMediaSourceFactory(buildDataSourceFactory(uri, headers)).createMediaSource(mediaItem)
            }
        }
    }

    private fun schemeOf(uri: String): String = uri.substringBefore("://", "").lowercase()

    /** 播放器监听：只在主线程触发；回调入口先捕获代次与 uri/error 快照，再交 internal handler。 */
    private val playerListener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) = handleTracksChanged(tracks)

        override fun onPlaybackStateChanged(playbackState: Int) =
            handlePlaybackStateChanged(playbackState)

        override fun onPlayerError(error: PlaybackException) = handlePlayerError(error)

        override fun onRenderedFirstFrame() = onFirstFrameRendered()
    }

    /**
     * 首帧已渲染（A3a.6a）：置位冻结层资格位并撤除冻结层——spec §8「仅在
     * onRenderedFirstFrame 撤除」。代次护栏：仅当无更新代次在途（`playGeneration ==
     * activePlayGeneration`，即无抓帧窗开启）时撤——抓帧窗内旧源重渲染首帧不得误撤
     * 新代在途抓帧；新源自己的首帧必然在新代应用后到达。internal 仅供本模块单测驱动。
     */
    internal fun onFirstFrameRendered() {
        surfaceHasRenderedFrame = true
        if (playGeneration.get() == activePlayGeneration) freezeHost?.onLeaveFrame()
    }

    /**
     * 轨道回调（D5.2 代次快照）：入口捕获 `gen = activePlayGeneration` + uri/兼容开关快照。
     * - 直播（compatAllowed=false）：`unsupportedReason != null` 且一次性闸未触发 →
     *   `player.stop()` + `sessionRef.onPlayerError()` + 异步 `PortEvent.Error`（code
     *   `ERROR_CODE_DECODING_FORMAT_UNSUPPORTED`），绝不进入 `startCompat`；闸每次 play() 复位；
     * - VOD（compatAllowed=true）：保持原 `startCompat` 兜底路径不变（旧代回调丢弃）。
     *
     * D-M10-12/13 兜底判据（真机定证）：Exo 对「硬解声明能力不覆盖」的片源不会报错，
     * 而是勉强出关键帧（PPT 观感）+ 系统无解码器的音轨静默，因此不能等 onPlayerError。
     * 轨道信息就绪时主动用 MediaCodecUtil 复核：视频无任何解码器能支持该 Format、
     * 或音频轨完全没有解码器 → 立即移交兼容解码后端（StreamCompatPlayer）。
     */
    internal fun handleTracksChanged(tracks: Tracks) {
        val gen = activePlayGeneration
        val active = gen == playGeneration.get()
        val uri = lastPlayUri.orEmpty()
        if (!active) return
        if (compat != null || compatTried) return
        val reason = unsupportedReason(tracks) ?: return
        val compatAllowed = lastPlayArgs?.compatAllowed ?: true
        if (!compatAllowed) {
            if (liveUnsupportedErrorEmitted) return
            liveUnsupportedErrorEmitted = true
            val code = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            val codeName = PortEventMapper.errorCodeName(code)
            player?.stop()
            cachedPositionMs = 0
            cachedDurationMs = -1
            cachedIsLive = false
            freezeHost?.onLeaveFrame() // A3a.6a：不支持轨报错路径同错误清理（会话转错误态）
            sessionRef?.onPlayerError()
            portEventDispatcher.dispatch(PortEvent.Error(gen, code, codeName, null, uri, reason))
            return
        }
        startCompat(reason)
    }

    /**
     * 播放状态回调（D5.2）：入口捕获 `gen`/uri 快照；仅 `activePlayGeneration == playGeneration.get()`
     * 时迁移会话状态，PortEvent 仍按入口捕获代次异步投递（旧代由控制器过滤）。
     * Ended 先捕获 gen/uri 与 active 判定，再调 `sessionRef.onPlayerEnded()`（其内部 stopPlayer
     * 会递增 playGeneration）——之后不再重读可变字段，Ended 事件仍携带入口旧 gen。
     */
    internal fun handlePlaybackStateChanged(playbackState: Int) {
        val gen = activePlayGeneration
        val active = gen == playGeneration.get()
        val endedUri = lastPlayUri
        val uri = endedUri.orEmpty()
        when (playbackState) {
            Player.STATE_READY -> {
                player?.let { p ->
                    cachedIsLive = isCurrentWindowLive(p)
                    cachedDurationMs = p.duration.let { if (it == C.TIME_UNSET || it <= 0) -1 else it }
                }
                if (active) sessionRef?.onPlayerPrepared()
                portEventDispatcher.dispatch(PortEvent.Ready(gen, uri))
                // A3a.6a：纯音频源无 onRenderedFirstFrame（视频面无新帧可等）——Ready 即撤
                // 冻结层；有视频轨时等待首帧渲染（onRenderedFirstFrame）再撤，不提前露黑底。
                if (active && !hasSelectedVideoTrack()) freezeHost?.onLeaveFrame()
            }

            Player.STATE_ENDED -> {
                if (active) {
                    player?.let { p ->
                        val pos = p.currentPosition.coerceAtLeast(0L)
                        val dur = p.duration.let { if (it == C.TIME_UNSET || it <= 0L) -1L else it }
                        if (dur > 0L) cachedDurationMs = dur
                        cachedPositionMs = if (dur > 0L) maxOf(cachedPositionMs, pos, dur) else maxOf(cachedPositionMs, pos)
                    }
                    freezeHost?.onLeaveFrame() // A3a.6a：自然播完即清理（旧代迟到 Ended 不动冻结层）
                    sessionRef?.onPlayerEnded()
                    // M12 §4.4：自然播完才通知（stop/BACK/错误均不途经本分支）；uri 空安全
                    endedUri?.let { onNaturalEnded?.invoke(it) }
                }
                portEventDispatcher.dispatch(PortEvent.Ended(gen, uri))
            }

            else -> Unit // IDLE（stop 后）/ BUFFERING（转场）：状态机不感知
        }
    }

    private fun isCurrentWindowLive(p: ExoPlayer): Boolean = try {
        p.currentTimeline.getWindow(p.currentMediaItemIndex, windowScratch).isLive()
    } catch (_: Throwable) {
        false
    }

    /** 当前媒体是否选中了视频轨（A3a.6a：无 → 纯音频，Ready 即撤冻结层）。 */
    private fun hasSelectedVideoTrack(): Boolean {
        val tracks = player?.currentTracks ?: return true // 无播放器：保守不撤（等首帧路径）
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO) {
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) return true
                }
            }
        }
        return false
    }

    /**
     * 播放错误回调（D5.2）：入口捕获 gen/uri/error 字段快照，日志与 PortEvent.Error 消息
     * 经 [redactLogMessage] 脱敏；仅当前代迁移会话状态。Error 事件 6 参：errorCodeName 经
     * `PlaybackException.getErrorCodeName`（[PortEventMapper.errorCodeName]），httpStatus 经
     * [PortEventMapper.httpStatus] 沿 cause 链提取（缺失 null）。
     */
    internal fun handlePlayerError(error: PlaybackException) {
        // 已移交兼容后端：Exo 是 stop 后的异步遗留错误（如 1004），不代表会话失败，
        // 兼容后端自己的 onError 才负责报错；否则会把正在正常播出的画面误弹错误面。
        if (compat != null || compatTried) {
            Log.w(TAG, "player error after compat handoff (ignored): ${error.errorCodeName} (${error.errorCode})")
            return
        }
        val gen = activePlayGeneration
        val active = gen == playGeneration.get()
        val uri = lastPlayUri.orEmpty()
        val errorCode = error.errorCode
        // ExoPlayer 无法解复用冷门容器/音频（AVI/ASF/WMV/WMA/APE/WavPack/TTA 等）且已信任新版解码包时自动转封装
        val activePlayer = player
        val args = lastPlayArgs
        if (active && args != null && args.compatAllowed && activePlayer != null &&
            (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED) &&
            tryStartRemux(args.uri, args.headers, pendingSubtitles, activePlayer)
        ) {
            return
        }
        val errorCodeName = PortEventMapper.errorCodeName(errorCode)
        val httpStatus = PortEventMapper.httpStatus(error)
        val message = redactLogMessage(error.message)
        Log.e(TAG, "player error: $errorCodeName ($errorCode): $message")
        if (active) {
            // T13：归零缓存前快照真实断流位置/时长，传给 CastSession 供 STOPPED→Play 续播；
            // 仍先归零再通知 session，保持 GENA STOPPED 广播报 0 语义不变。
            val snapPos = if (cachedPositionMs > 0L) {
                cachedPositionMs
            } else {
                player?.currentPosition?.coerceAtLeast(0L) ?: 0L
            }
            val isLive = cachedIsLive || (player?.let { isCurrentWindowLive(it) } == true)
            val snapDur = if (isLive) {
                -1L
            } else if (cachedDurationMs > 0L) {
                cachedDurationMs
            } else {
                player?.duration?.let { if (it == C.TIME_UNSET || it <= 0L) -1L else it } ?: -1L
            }
            // 缓存归零：错误后 session 转 STOPPED，进度/时长不应再报旧值
            cachedPositionMs = 0
            cachedDurationMs = -1
            cachedIsLive = false
            sessionRef?.onPlayerError(snapPos, snapDur)
            freezeHost?.onLeaveFrame() // A3a.6a：错误即撤冻结层（旧代迟到错误不动）
        }
        portEventDispatcher.dispatch(PortEvent.Error(gen, errorCode, errorCodeName, httpStatus, uri, message))
    }

    private val embeddedUrlToken = Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+")

    /** 日志/错误消息脱敏（D4.5）：内嵌 URL 逐个经 [UrlRedactor.redact]；无 URL 时整体过脱敏。 */
    internal fun redactLogMessage(message: String?): String? {
        if (message.isNullOrEmpty()) return message
        if (!embeddedUrlToken.containsMatchIn(message)) return UrlRedactor.redact(message)
        return embeddedUrlToken.replace(message) { UrlRedactor.redact(it.value) }
    }

    // ------------------------------------------------------------ 兼容解码兜底（D-M10-12/13）

    /** 轨道能力复核：返回人话原因 = 需要兜底；null = 主链可播。 */
    private fun unsupportedReason(tracks: Tracks): String? {
        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    val format = pickMainFormat(group) ?: continue
                    if (!videoDecodable(format)) {
                        val label = format.codecs ?: format.sampleMimeType ?: "未知视频格式"
                        return "视频解码不支持 $label ${format.width}x${format.height}"
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    val format = pickMainFormat(group) ?: continue
                    if (!audioDecodable(format)) {
                        return "音频解码不支持 ${format.sampleMimeType}"
                    }
                }
            }
        }
        return null
    }

    /** 选中轨优先，否则首轨（选择发生在 prepare 后，onTracksChanged 首报时通常尚未选中）。 */
    private fun pickMainFormat(group: Tracks.Group): Format? {
        for (i in 0 until group.length) {
            if (group.isTrackSelected(i)) return group.getTrackFormat(i)
        }
        return if (group.length > 0) group.getTrackFormat(0) else null
    }

    /** 视频：任一系统解码器（硬/软）能支持该 Format 即算可播；
     *  部分电视/投影仪 ROM（如 HiSilicon）未在 profileLevels 列出 HEVC Main 10 High Tier Level 5.1
     *  (`hvc1.2.4.H153.B0`)，但硬解 VideoCapabilities 明确支持 4K 与高码率；对硬解做尺寸/帧率兜底，
     *  避免把 4K UHD BluRay 误踢给慢速回环兼容管线。查询异常不误伤主链。 */
    private fun videoDecodable(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return true
        return try {
            val decoders = MediaCodecUtil.getDecoderInfos(mime, false, false)
            if (decoders.any { info -> info.isFormatSupported(format) }) return true
            if (mime.equals(androidx.media3.common.MimeTypes.VIDEO_H265, ignoreCase = true) &&
                format.width > 0 && format.height > 0
            ) {
                decoders.any { info ->
                    val caps = info.capabilities?.videoCapabilities ?: return@any false
                    if (info.softwareOnly) return@any false
                    val fps = format.frameRate.takeIf { it > 0f }?.toDouble()
                    val sizeOk = if (fps != null) {
                        caps.areSizeAndRateSupported(format.width, format.height, fps)
                    } else {
                        caps.isSizeSupported(format.width, format.height)
                    }
                    val bitrateOk = format.bitrate <= 0 || format.bitrate <= caps.bitrateRange.upper
                    if (sizeOk && bitrateOk) {
                        Log.i(TAG, "videoDecodable: hardware HEVC caps fallback allow ${format.codecs} ${format.width}x${format.height} via ${info.name}")
                    }
                    sizeOk && bitrateOk
                }
            } else {
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "videoDecodable query failed: ${t.javaClass.simpleName}")
            true
        }
    }

    /** 音频：系统存在该 mime 的解码器，或已安装并信任支持纯音频软解的外置解码包，即可直通 ExoPlayer。 */
    private fun audioDecodable(format: Format): Boolean {
        val mime = format.sampleMimeType ?: return true
        val hasSystem = try {
            MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "audioDecodable query failed: ${t.javaClass.simpleName}")
            true
        }
        if (hasSystem) return true
        return CodecPackAudioRenderer.canDecode(appContext, format)
    }

    /**
     * 移交兼容解码后端：停 Exo（不置错误态，避免播放页弹全屏错误面）→ 翻译原生 URL →
     * 挂渲染视图 → 从当前进度续播。失败路径一律 onPlayerError 交还既有错误处理。
     */
    private fun startCompat(reason: String) {
        compatTried = true
        // A3a.6a：compat 接管 = SurfaceView 交换接管渲染，冻结层立即撤除（其画面由
        // 兼容后端自身视图承接，不再适用 Exo surface 抓帧语义）
        freezeHost?.onLeaveFrame()
        val uri = lastPlayUri
        if (uri == null) {
            Log.e(TAG, "compat: 无播放 URI，无法兜底（$reason）")
            sessionRef?.onPlayerError()
            return
        }
        Log.w(TAG, "compat fallback: $reason (uri=${UrlRedactor.redact(uri)})")
        val tCompat = android.os.SystemClock.elapsedRealtime()
        val native = try {
            LanMediaUrl.resolve(appContext, uri)
        } catch (e: Exception) {
            Log.e(TAG, "compat: 原生 URL 翻译失败: ${redactLogMessage(e.message)}")
            sessionRef?.onPlayerError()
            return
        }
        Log.i(TAG, "compat: native resolved +${android.os.SystemClock.elapsedRealtime() - tCompat}ms")
        val host = compatHost
        if (host == null) {
            if (isMatroska(uri) && isStreamSourceSupported(uri)) {
                Log.i(TAG, "compat: 视图宿主尚未就绪，暂停 Exo 并挂起等待 PlayerActivity 挂载")
                player?.let {
                    it.pause()
                    it.stop()
                }
                pendingCompat = PendingCompat(activePlayGeneration, reason)
                // 通知会话进入 PLAYING 以拉起 PlayerActivity（宿主挂载后 setter 自动恢复 startCompat）
                sessionRef?.onPlayerPrepared()
                return
            }
            Log.e(TAG, "compat: 无视图宿主（无播放页），放弃兜底")
            sessionRef?.onPlayerError()
            return
        }
        val startMs = cachedPositionMs.coerceAtLeast(0)
        // 停 Exo 但保持实例（播放页 OSD 以 playerForUi()!=null 判「有播放器」，置 null 会触发
        // 1.5s 无媒体退页）；stop() 不产生 playerError，错误面不会被误弹。
        player?.let {
            it.pause()
            it.stop()
        }
        Log.i(TAG, "compat: exo stopped +${android.os.SystemClock.elapsedRealtime() - tCompat}ms")
        cachedPositionMs = 0
        cachedDurationMs = -1
        cachedIsLive = false
        // 后端选择（M11 合规版）：Matroska + lan/file/http(s) 源走流式管线（外置解码包/系统音轨 +
        // HiPlayer 视频）；其他兼容片源不再有 libVLC 兜底，明确报错。
        val useStream = isMatroska(uri) && isStreamSourceSupported(uri)
        if (useStream && startStreamCompat(host, native, uri, startMs)) return
        Log.e(TAG, "compat: unsupported source for stream backend (uri scheme=${uri.substringBefore("://")})")
        compatErrorMsg = "不支持的兼容播放片源格式"
        sessionRef?.onPlayerError()
    }

    /**
     * 渲染器工厂：保持系统硬解优先（MediaCodecAudioRenderer 在前），仅在系统无对应
     * 音频解码器且外置解码包已信任时追加 [CodecPackAudioRenderer]（AC3/E-AC3/DTS/TrueHD 等）。
     */
    private fun buildRenderersFactory(): DefaultRenderersFactory =
        object : DefaultRenderersFactory(appContext) {
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>,
            ) {
                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out,
                )
                out.add(CodecPackAudioRenderer(context.applicationContext, eventHandler, eventListener, audioSink))
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

    private fun isStreamSourceSupported(uri: String): Boolean {
        val lower = uri.lowercase()
        return lower.startsWith("lan://") ||
            lower.startsWith("file://") ||
            lower.startsWith("http://") ||
            lower.startsWith("https://")
    }

    private fun isMatroska(uri: String): Boolean {
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".mkv") || path.endsWith(".mka") || path.endsWith(".webm")) return true
        val mime = (lastPlayArgs?.mimeType ?: lastPlayMime)?.lowercase() ?: return false
        return mime.contains("matroska") || mime.contains("webm")
    }

    /** 启动流式兼容后端；立即失败（构造异常）返回 false 交旧后端。 */
    private fun startStreamCompat(
        host: CompatVideoHost,
        native: NativeMedia,
        sourceUri: String,
        startMs: Long,
    ): Boolean {
        var created: StreamCompatPlayer? = null
        return try {
            val tCreate = android.os.SystemClock.elapsedRealtime()
            Log.i(TAG, "compat: create stream backend")
            val v = StreamCompatPlayer(host.compatContext)
            created = v
            v.onFallback = { reason ->
                val gen = activePlayGeneration
                if (gen == playGeneration.get() && compat === v) {
                    Log.w(TAG, "stream compat unavailable: $reason")
                    compatErrorMsg = "内置解码器播放失败"
                    sessionRef?.onPlayerError()
                }
            }
            bindCompatCallbacks(v)
            compat = v
            host.attachCompatVideo(v.videoView)
            Log.i(TAG, "compat: stream backend ready +${android.os.SystemClock.elapsedRealtime() - tCreate}ms, calling play")
            v.play(native, sourceUri, startMs, pendingSubtitles)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "stream compat init failed: ${t.javaClass.simpleName}")
            created?.let { v ->
                if (compat === v) {
                    compatStopAndDetach()
                } else {
                    runCatching { host.detachCompatVideo(v.videoView) }
                    runCatching { v.release() }
                }
            }
            false
        }
    }

    private fun bindCompatCallbacks(v: CompatBackend) {
        v.onReady = {
            val gen = activePlayGeneration
            val active = gen == playGeneration.get() && compat === v
            val uri = lastPlayUri.orEmpty()
            if (active) sessionRef?.onPlayerPrepared()
            portEventDispatcher.dispatch(PortEvent.Ready(gen, uri))
        }
        v.onEnded = {
            val gen = activePlayGeneration
            val active = gen == playGeneration.get() && compat === v
            val endedUri = lastPlayUri
            val uri = endedUri.orEmpty()
            if (active) {
                sessionRef?.onPlayerEnded()
                // M12 §4.4：兼容后端自然播完同样通知（入口快照 uri，空安全）
                endedUri?.let { onNaturalEnded?.invoke(it) }
            }
            portEventDispatcher.dispatch(PortEvent.Ended(gen, uri))
        }
        v.onError = { msg ->
            val gen = activePlayGeneration
            val active = gen == playGeneration.get() && compat === v
            val uri = lastPlayUri.orEmpty()
            val safeMsg = redactLogMessage(msg)
            Log.e(TAG, "compat playback error: $safeMsg")
            if (active) {
                compatErrorMsg = safeMsg
                sessionRef?.onPlayerError()
            }
            val code = PlaybackException.ERROR_CODE_UNSPECIFIED
            portEventDispatcher.dispatch(
                PortEvent.Error(gen, code, PortEventMapper.errorCodeName(code), null, uri, safeMsg),
            )
        }
    }

    // ------------------------------------------------------------ PlayerPort

    /**
     * 7 参覆写（T4 接口定型 spec §3.5/§3.6；A-LIVE-1 D4.2 尾部追加 headers/compatAllowed，实现侧不带默认值）：
     * - 调用线程入口原子自增 `playGeneration`；主线程 pending 体执行前/应用前复查代次，旧代直接丢弃；
     * - [subtitles]/[headers]/[compatAllowed] 经 [buildMediaSource]（[LiveRouteResolver] 路由 +
     *   [HttpHeaderPlan] 头计划）建源；保存 [lastPlayArgs] 供 [attachSubtitles] 复用；
     * - [startPositionMs] > 0 时经 `setMediaSource(source, startPositionMs)` 起播
     *   （ExoPlayer 内建起点语义，W5 再完善续播 UX）；=0 走原路径，M1 行为零变化；
     * - A3a.6a：`setMediaSource` 前经 [freezeHost] 抓帧冻结层门（spec §8 层②）——
     *   `captureThenSwitch(frameAvailable, compatActive) { applySource }`，applySource 内
     *   `!released && gen` 代次复查后原序执行既有换源块；host 为 null / compat 接管中直通
     *   同步执行（行为与既有实现一致），其余情形抓帧成功/失败/超时后恰一次回调；
     * - 日志 `play: uri=` 经 [UrlRedactor.redact]（无查询串的 VOD URL 原样不变）。
     */
    override fun play(
        uri: String,
        title: String?,
        mimeType: String?,
        subtitles: List<SubtitleSpec>,
        startPositionMs: Long,
        headers: Map<String, String>,
        compatAllowed: Boolean,
    ) {
        // 代次在调用线程入口原子自增：SoapRouter/控制器线程调用后可就地读取 currentPlayGeneration。
        val gen = playGeneration.incrementAndGet()
        // 线程 marshal；title 仅用于日志（UI 展示经 CastSession.title）
        runOnMain {
            if (released) return@runOnMain // release 后迟到指令：丢弃，绝不创建孤儿播放器（M-2）
            if (playGeneration.get() != gen) return@runOnMain // 已被更新 play/stop/release 取代
            val argsSnapshot = LastPlayArgs(uri, mimeType, headers.toMap(), compatAllowed)
            val source = buildMediaSource(uri, mimeType, subtitles, argsSnapshot.headers, compatAllowed)
            // 应用前复查（buildMediaSource 期间可能有新代次/ release）
            if (released || playGeneration.get() != gen) return@runOnMain
            val p = (player ?: ExoPlayer.Builder(appContext, buildRenderersFactory())
                // D-M10-10 / 4K UHD BluRay 调优：按可用堆自适应目标缓冲字节数——
                // 低内存机（maxMemory<192MB）保持 16MB 防 OOM；启用 largeHeap（>=192MB，如
                // 256MB 投影仪）升至 36MB，可承接 56–100Mbps UHD BluRay 码率尖峰。
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(20_000, 60_000, 1_500, 3_000)
                        .setTargetBufferBytes(
                            if (Runtime.getRuntime().maxMemory() >= 192L * 1024 * 1024) {
                                36 * 1024 * 1024
                            } else {
                                16 * 1024 * 1024
                            },
                        )
                        .build(),
                )
                .build().also {
                it.addListener(playerListener)
                // 内嵌中文字幕轨默认选中，不依赖片源 default 标记（用户批准的验收前增强）：
                // "zh"（ISO 639-1）/"zho"（ISO 639-2）经 Media3 normalize 后都归 zho，双写保险
                it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                    .setPreferredTextLanguages("zh", "zho")
                    .build()
                player = it
            })
            Log.i(TAG, "play: uri=${UrlRedactor.redact(uri)} title=$title mime=$mimeType subs=${subtitles.size} startMs=$startPositionMs")
            // A3a.6a 冻结层门（spec §8 层②）：setMediaSource 前经 freezeHost 抓当前帧显示
            // 冻结层，把换源期间 surface 被清空的黑闪盖住；compat 接管中抓帧不适用（Exo
            // surface 无有效画面）。applySource 内部复查 !released && gen 后才真正换源，
            // 抓帧窗内被新 play/stop/release 取代的旧代 proceed 被代次复查丢弃。
            val compatWasActive = compat != null
            val frameAvailable = surfaceHasRenderedFrame && !compatWasActive
            val applySource = {
                if (!released && playGeneration.get() == gen) {
                    // 换源重置兜底态：上一轮的兼容播放器释放、视图卸载，新源重新做能力判定
                    pendingCompat = null
                    compatStopAndDetach()
                    stopRemuxSession()
                    compatTried = false
                    remuxTried = false
                    compatErrorMsg = null
                    liveUnsupportedErrorEmitted = false
                    surfaceHasRenderedFrame = false // 新源待首帧（onRenderedFirstFrame 再置位）
                    pendingSubtitles = subtitles
                    lastPlayUri = uri
                    lastPlayMime = mimeType
                    lastPlayArgs = argsSnapshot
                    activePlayGeneration = gen
                    if (!(compatAllowed && io.easebeam.domain.lan.VideoTypes.needsRemux(uri) &&
                            tryStartRemux(uri, argsSnapshot.headers, subtitles, p))
                    ) {
                        if (startPositionMs > 0) {
                            p.setMediaSource(source, startPositionMs)
                        } else {
                            p.setMediaSource(source)
                        }
                        p.prepare()
                        p.playWhenReady = true // SetAVTransportURI 自动播放（国内 sender 从不发 Play）
                        startPollingLocked()
                    }
                }
            }
            val host = freezeHost
            if (host == null || compatWasActive) {
                applySource()
            } else {
                host.captureThenSwitch(frameAvailable, compatWasActive, applySource)
            }
        }
    }

    override fun pause() = runOnMain {
        if (!released) {
            // 兜底态（D-M10-12）：会话/遥控仍走同一条 PlayerPort 通路，这里按后端分流
            compat?.pause() ?: player?.pause()
            // W5 T3 钩子②（pause 补写）：暂停即补一笔（末次写纪律——进程 scope
            // fire-and-forget，PlayRecorder 类 KDoc）
            PlayRecorder.flushNow("pause")
        }
    }

    override fun resume() = runOnMain {
        if (!released) {
            compat?.resume() ?: player?.play()
        }
    }

    override fun stopPlayer() {
        // D4.2：stopPlayer 递增代次，使 stop 前在途/迟到的播放器回调被门控丢弃。
        playGeneration.incrementAndGet()
        runOnMain {
            if (released) return@runOnMain
            // A3a.6a：stop 即撤冻结层并作废在途抓帧（spec §8 stop 清理）
            freezeHost?.onLeaveFrame()
            // W5 T3 钩子③（stop 补写）：STATE_ENDED 收尾/sender Stop/遥控 BACK 三路共此
            // 入口——必须在下方缓存归零之前补写（归零后 position=0 被 shouldRecord 门拦）。
            // 集覆盖 onPlayerEnded（stopPlayer 先于 transitionTo(STOPPED)，TRANSITIONING 闸
            // 放行，见 PlayRecorder 类 KDoc）
            PlayRecorder.flushNow("stop")
            // Media3 stop()：进入 STATE_IDLE，保留媒体项与进度；下一次 play() 用新
            // MediaSource 整体替换，无残留影响。缓存同步归零：STOPPED 后 sender 轮询
            // GetPositionInfo 应得 0 而非冻结的旧值
            if (compat != null) {
                compatStopAndDetach()
            } else {
                player?.stop()
            }
            stopRemuxSession()
            pendingCompat = null
            // 停止轮询：避免 stop 后 pollTask 继续读到 Media3 保留的旧 currentPosition
            // 覆盖 cachedPositionMs=0，并每 30s 触发无意义的 PlayRecorder origin=tick 写入。
            mainHandler.removeCallbacks(pollTask)
            cachedPositionMs = 0
            cachedDurationMs = -1
            cachedIsLive = false
        }
    }

    override fun seekTo(ms: Long) = runOnMain {
        if (released) return@runOnMain
        compat?.seekTo(ms) ?: player?.seekTo(ms)
    }

    override fun setPlaybackSpeed(speed: Float) = runOnMain {
        if (!released) {
            // 兼容后端未实现倍速；兜底态按 1.0 静默忽略保语义安全（此处仅作用于 Exo 实例）
            player?.setPlaybackParameters(PlaybackParameters(speed))
        }
    }

    override fun positionMs(): Long = compat?.positionMs() ?: cachedPositionMs

    override fun durationMs(): Long = compat?.durationMs() ?: if (cachedIsLive) -1L else cachedDurationMs

    override fun release() {
        // D4.2：release 递增代次并清空 PortEvent listener，迟到回调不再生效。
        playGeneration.incrementAndGet()
        portEventDispatcher.clear()
        mainHandler.removeCallbacks(pollTask)
        runOnMain {
            // 主线程体开头置位（M-2）：其后入队的任何播放器指令体一律被 released 闸丢弃
            released = true
            pendingCompat = null
            portEventDispatcher.clear()
            freezeHost?.onLeaveFrame() // A3a.6a：release 终态清理（撤冻结层+回收位图+作废在途抓帧）
            compatStopAndDetach()
            stopRemuxSession()
            player?.let {
                it.removeListener(playerListener)
                it.release()
            }
            player = null
            cachedPositionMs = 0
            cachedDurationMs = -1
            cachedIsLive = false
        }
    }

    // ------------------------------------------------------------ UI 侧接口（Task 9 / W4 T4）

    /**
     * PlayerActivity 主线程取用挂 PlayerView；未创建播放器（无投屏）时为 null。
     * surface 竞态守卫（onPlayerPrepared 后重挂）由 Activity 侧处理。
     */
    fun playerForUi(): ExoPlayer? = player

    /** 当前是否由兼容后端承接播放（Exo 已停，Exo 自身遗留的 playerError 不再代表会话状态）。 */
    fun compatActive(): Boolean = compat != null

    /** 兼容后端音轨清单（null=未走兼容后端；空表=解析中/无音轨）。主线程调用。 */
    fun compatAudioTracks(): List<CompatAudioTrack>? = compat?.audioTracks

    /** 兼容后端当前选中音轨序号（0 起）。 */
    fun compatSelectedAudioTrack(): Int = compat?.selectedAudioTrack ?: 0

    /** 切换兼容后端音轨（保位重建会话）。 */
    fun selectCompatAudioTrack(index: Int) = runOnMain {
        if (!released) compat?.selectAudioTrack(index)
    }

    /** 兼容后端内嵌字幕轨清单（null=未走兼容后端；空表=解析中/无字幕轨）。主线程调用。 */
    fun compatSubtitleTracks(): List<CompatSubtitleTrack>? = compat?.subtitleTracks

    /** 兼容后端当前选中内嵌字幕轨序号（-1=关闭）。 */
    fun compatSelectedSubtitleTrack(): Int = compat?.selectedSubtitleTrack ?: -1

    /** 切换兼容后端内嵌字幕轨（-1=关闭；保位重建会话）。 */
    fun selectCompatSubtitleTrack(index: Int) = runOnMain {
        if (!released) compat?.selectSubtitleTrack(index)
    }

    /** 兼容后端外挂字幕覆盖层（null=未走兼容后端；主线程调用，仅用于同步字幕样式）。 */
    fun compatSubtitleOverlay(): io.easebeam.app.compat.SubtitleOverlayView? = compat?.subtitleOverlayView

    /** 主线程把播放器挂上 PlayerView（供 Activity 侧重挂 surface 使用）。 */
    fun attach(playerView: PlayerView?) = runOnMain {
        playerView?.player = player
    }

    /**
     * 晚挂载外挂字幕（W4 T4 预加载接线，挂载机制=MediaItem 替换——披露见
     * PlayerActivity.maybeSubtitleInit KDoc）：对最近一次 play() 的媒体重建带
     * SubtitleConfiguration 的 MediaSource，`setMediaSource(source, startPositionMs)`
     * 两参保位不重头（T4 fix r1 ①M-2 措辞订正：原 KDoc 误写三参形态，media3 1.3.1
     * 无该重载）——**播放不中断语义**：无 stop、位置续播、播放状态（playWhenReady）
     * 是播放器级状态，setMediaSource 各形态均保持不变（Player 契约）；重备缓冲是
     * MediaItem 替换路径的固有成本（计划钉面「替换 MediaItem subtitles」明示允许）。
     * 不走 CastSession.setUri 重播（从头起播违反播放不中断）；不走
     * TrackSelectionParameters（参数只能选既有轨，外挂轨必须先在 MediaItem 上
     * 声明——故两者都不是挂载原语）。
     *
     * 防线：released/player null/无 play 历史/空表 → 静默丢弃+日志；「会话被新投屏
     * 顶替后晚到结果误挂」由调用方（PlayerActivity）以 session.uri==本次播放 uri
     * 守卫（本方法只见 port 自身，无会话视图）；「播放出错后晚到成功结果静默重启」
     * 由 playerError 守卫拦截（T4 fix r1 ①M-4——错误态不允许被自愈改写，§4.6）。
     *
     * A3a.6a 披露（spec §8「attachSubtitles 可选同门禁」）：本方法**不走**冻结层抓帧门，
     * 仅依赖层① `keepContentOnPlayerReset(true)`——保位 setMediaSource 的视频解码管线
     * 不重建（同流替换，位置/播放状态延续），M12 字幕晚挂载验收无黑闪记录；加门会为
     * 字幕挂载引入 ≤watchdog（125ms）额外延迟而无已证收益。
     */
    fun attachSubtitles(subtitles: List<SubtitleSpec>) = runOnMain {
        if (released) return@runOnMain
        if (lastPlayArgs?.compatAllowed == false) {
            Log.i(TAG, "attachSubtitles: live stream (compatAllowed=false), ignored")
            return@runOnMain
        }
        // 兼容后端播放中：直接热挂字幕到兼容后端（不替换 Exo 媒体源、不打断当前会话）
        compat?.let { c ->
            Log.i(TAG, "attachSubtitles: compat backend, ${subtitles.size} track(s)")
            pendingSubtitles = subtitles
            c.setSubtitles(subtitles)
            return@runOnMain
        }
        val p = player ?: return@runOnMain
        if (p.playerError != null) {
            Log.i(TAG, "attachSubtitles: 播放器错误态，丢弃晚到字幕（防错误态被改写）")
            return@runOnMain
        }
        val uri = lastPlayArgs?.uri ?: lastPlayUri ?: return@runOnMain
        if (subtitles.isEmpty()) return@runOnMain
        Log.i(TAG, "attachSubtitles: ${subtitles.size} track(s) at ${p.currentPosition}ms playWhenReady=${p.playWhenReady}")
        pendingSubtitles = subtitles
        // D4.2：重建源复用最近一次 play 的 headers/mime/compatAllowed（VOD 有字幕仍走
        // DEFAULT_FACTORY；直播 compatAllowed=false 仍 URL-only 不挂外挂字幕）。
        val args = lastPlayArgs
        val source = buildMediaSource(
            uri,
            args?.mimeType ?: lastPlayMime,
            subtitles,
            args?.headers ?: emptyMap(),
            args?.compatAllowed ?: true,
        )
        // setMediaSource(source, startPositionMs)：playWhenReady 是播放器级状态，
        // setMediaSource 各形态均保持不变（Player 契约）——位置保位+状态延续即达
        p.setMediaSource(source, p.currentPosition.coerceAtLeast(0))
        p.prepare()
    }

    // ------------------------------------------------------------ 内部

    /** 停止兜底播放器并卸载其渲染视图（无兜底时零动作；幂等）。 */
    private fun compatStopAndDetach() {
        val c = compat ?: return
        compat = null
        runCatching { compatHost?.detachCompatVideo(c.videoView) }
        c.release()
    }

    private fun startPollingLocked() {
        mainHandler.removeCallbacks(pollTask)
        mainHandler.postDelayed(pollTask, POLL_INTERVAL_MS)
    }

    private inline fun runOnMain(crossinline body: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            body()
        } else {
            mainHandler.post { body() }
        }
    }

    companion object {
        private const val TAG = "ExoPlayerPort"

        /** 500ms 轮询间隔（brief）。 */
        const val POLL_INTERVAL_MS = 500L

        /** HTTP connect/read 超时（spec §5.7/§5.8）。 */
        const val HTTP_TIMEOUT_MS = 8_000

        /**
         * 桌面 Chrome UA 伪装（spec §5.7）：复用 [HttpHeaderPlan.SPOOFED_USER_AGENT] 单一真源，
         * 避免多处字面量漂移。
         */
        const val SPOOFED_USER_AGENT = HttpHeaderPlan.SPOOFED_USER_AGENT

        /** 走 HLS 显式路由的 mime（SinkProtocolInfo 声明的两个 HLS 变体，大小写不敏感）。 */
        val HLS_MIME_TYPES = setOf(
            "application/x-mpegurl",
            "application/vnd.apple.mpegurl",
        )

        /** RTSP scheme（路由判定；协议 scheme 常量按门禁豁免口径）。 */
        const val RTSP_SCHEME = "rtsp"

        /** 外挂轨 SubtitleConfiguration id 前缀（面板外挂/内嵌分区判别锚；Format.id=`ext:<i>`）。 */
        const val EXT_TRACK_ID_PREFIX = "ext:"

        /** RTSP RTP 数据面空闲超时（=media3 RtspMediaSource.DEFAULT_TIMEOUT_MS 同值 8s，HTTP 超时档对齐）。 */
        const val RTSP_TIMEOUT_MS = 8_000L

        /**
         * lan:// 数据源工厂接线钩子（T6）：主源集不引用 debug 类（release 零 debug 攻面）——
         * debug 变体 DebugConfigReceiver 注入配置成功后置入 LanDataSource.Factory 提供器，
         * [buildDataSourceFactory] 每次 play 时读取。进程级静态：服务重装配（新 ExoPlayerPort
         * 实例）无需重新注入；进程死亡即随进程消散（重启后需重新注入一次——debug 工具
         * 语义）。W2 ServerStore 正式接线后本钩子不退役：debug 注入与 M3BrowseActivity
         * 的 production 装配对同槽位 last-writer-wins 互覆（后写者生效，M3BrowseActivity
         * 类 KDoc「debug 变体两写者互覆」段）。null = 未接线（release/未注入），lan:// 走
         * SchemeDispatchDataSource 的显式 IOException 失败路径。
         */
        @Volatile
        var lanFactoryProvider: (() -> DataSource.Factory?)? = null
    }
}

/**
 * scheme 分派复合 DataSource（T6 配方的载体，`app/lan/LanDataSource` 类 KDoc 配方落地）。
 * open 按 `dataSpec.uri.scheme` 一次性选定活动委托：
 * - `lan` → [lanFactory] 产物（LanDataSource；未接线 → IOException 人话失败）；
 * - 其余（http/https/file/content/asset/未知 scheme）→ base（M1 现状链，行为逐字节不变）。
 *
 * TransferListener 语义（media3 契约）：base 在 [addTransferListener] 即时转发（M1 路径
 * 零变化）；lan 委托 open 时才惰性创建，暂存监听器在 open 时补挂——与 media3
 * DefaultDataSource 自身的惰性委托补挂模式一致。
 *
 * getResponseHeaders 披露（W2 T2）：本类未覆写 getResponseHeaders——http 路径经伪装栈
 * getResponseHeaders 恒空——progressive 播放无消费方实证无感；如 W4 字幕下载/后续
 * 需要再补转发（W1 T6 审查② deferred，W2 T2 披露）。
 *
 * 线程模型：open/read/close 由 ExoPlayer 单一 loading 线程按序调用（media3 契约），
 * [active] 无需同步；addTransferListener 在 MediaPeriod 创建期（同一 loading 线程）调用。
 */
private class SchemeDispatchDataSource(
    private val baseFactory: DataSource.Factory,
    private val lanFactory: DataSource.Factory?,
) : DataSource {

    /** M1 现状链实例：每次 createDataSource 一份（与 M1 DefaultDataSource 每 play 一份同生命周期）。 */
    private val base: DataSource = baseFactory.createDataSource()

    private val listeners = ArrayList<TransferListener>()
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        base.addTransferListener(transferListener) // M1 路径：即时转发
        listeners.add(transferListener) // lan 惰性委托：open 时补挂
    }

    override fun open(dataSpec: DataSpec): Long {
        val delegate: DataSource
        if (dataSpec.uri.scheme?.lowercase() == LAN_SCHEME) {
            val lan = lanFactory?.createDataSource()
                ?: throw IOException("lan:// 播放未接线（release 变体未启用 / debug 配置未注入）")
            listeners.forEach(lan::addTransferListener)
            delegate = lan
        } else {
            delegate = base
        }
        active = delegate
        return delegate.open(dataSpec)
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        val d = active ?: throw IOException("read 前未 open（scheme 分派数据源契约违反）")
        return d.read(target, offset, length)
    }

    override fun getUri(): Uri? = active?.getUri()

    override fun close() {
        try {
            active?.close()
        } finally {
            active = null
        }
    }

    private companion object {
        /** 与 domain LanProtocol.SMB/LanUri 的 scheme 前缀一致（"lan://"）。 */
        const val LAN_SCHEME = "lan"
    }
}


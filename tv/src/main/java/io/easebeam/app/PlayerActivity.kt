package io.easebeam.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import io.easebeam.app.ui.dp
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.thumbs.ThumbGraph
import io.easebeam.app.companion.CompanionApiHandler
import io.easebeam.app.companion.CompanionBridge
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.live.LiveEntry
import io.easebeam.app.live.controller.HandlerLiveScheduler
import io.easebeam.app.live.controller.LiveEpgListModel
import io.easebeam.app.live.controller.LiveListWindow
import io.easebeam.app.live.controller.LivePlaybackState
import io.easebeam.app.live.controller.SelectReason
import io.easebeam.app.live.data.LiveSessionHolder
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LivePlaybackContext
import io.easebeam.app.lan.LanBrowser
import io.easebeam.app.lan.LanErrors
import io.easebeam.app.lan.RtspProbe
import io.easebeam.app.lan.SubtitleCache
import io.easebeam.app.lan.SubtitleLoader
import io.easebeam.app.ui.browse.BrowsePlayQueue
import io.easebeam.app.ui.browse.M3BrowseActivity
import io.easebeam.app.ui.browse.NextResult
import io.easebeam.app.ui.browse.QueueItem
import io.easebeam.app.ui.home.M3HomeActivity
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.ui.live.LiveChannelOverlay
import io.easebeam.app.ui.player.PlayerBinding
import io.easebeam.app.ui.player.PlayerChrome
import io.easebeam.app.ui.player.PlayerDrawer
import io.easebeam.app.ui.player.PlaylistDock
import io.easebeam.app.ui.player.SpeedSteps
import io.easebeam.app.ui.player.SubtitleStyles
import io.easebeam.app.ui.player.TrackSectionBuilder
import io.easebeam.app.ui.player.VodPlaylistOverlay
import io.easebeam.app.ui.player.live.LiveDrawerEpgSection
import io.easebeam.app.ui.player.live.LiveModePack
import io.easebeam.app.ui.player.live.LiveWaitingService
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.airplay.session.AirPlaySession
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.SubtitleSpec
import io.easebeam.domain.cast.TransportState
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.PlayRecordPolicy
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 全屏播放页（Task 9，spec §4.2 键位定稿 + §4.4 视觉规范）。
 *
 * 职责与契约：
 * - 全屏 [PlayerView]（useController=false，视频区纯黑底）+ FLAG_KEEP_SCREEN_ON；
 * - 从 [CastBus] 取 port/session：`playerForUi()==null` = 无可挂播放器（服务未装配 /
 *   released 后一致语义，T8 契约）→ 中央显示"等待投屏"并启动 1.5s 延迟退出
 *   （退出前复查，期间收到推送则自动转入正常播放，避免与 SetAVTransportURI 竞态互踩）；
 * - surface 竞态守卫（spec §3）：监听 ExoPlayer STATE_READY 与 session PLAYING，
 *   prepared 后**重挂** `view.player = port.playerForUi()`——防快速投屏时 service
 *   后建 player 导致"有声无画"；
 * - NO_MEDIA_PRESENT → 延迟 1.5s finish（切源连发 SetAVTransportURI 保护；
 *   TRANSITIONING/PLAYING 等状态到达即取消退出）；
 * - [CastBus.uiVisible] 在 onResume(true)/onPause(false) 维护（T8 拉起判定依据）；
 * - 遥控键位（M12 §4.7 定稿）：OK/ENTER/MEDIA_PLAY_PAUSE=播放⇄暂停；
 *   DpadLeft/REW 与 DpadRight/FFW=后退/前进阶梯 seek（0-5 次按 10s、6-15 次按 30s、
 *   16-30 次 60s、31-60 次 120s、>60 次 300s，KEY_UP 一次性提交）；
 *   DpadUp=倍速升一档、DpadDown=倍速降一档（八档 0.2/0.5/1.0/1.2/1.5/2.0/2.5/3.0，
 *   到顶/到底停留不循环；仅首次按下 repeat==0 变档；经 CastSession.setPlaybackSpeed，
 *   不覆盖 sender 的 Play(Speed=1) 路径；compat 后端不支持倍速只弹反馈）；
 *   旧 UP=OSD 显隐 / DOWN 长按面板 / DOWN 短按倍速循环已退役（M12 §4.7）；
 *   MENU/INFO（等价键别名规则 §4.8）=左侧抽屉菜单开/关（抽屉唯一开关）；
 *   BACK=抽屉打开时仅关抽屉（M2 §12.1/§4.8——抽屉态拦截，不再触发停止播放），
 *   否则停止投屏回主页（session.stop() + finish，主页是 launcher 任务根）；
 *   W5 T4 续播例外：LAN 自动续播进页 5s 窗内 BACK=从头播放（seekTo(0)），窗外
 *   恢复本语义（状态机披露见 maybeResumeToast；toast 视觉=W3 T2 右上角卡片）；
 *   音量键不拦截（走系统音量）。
 * - 左侧抽屉菜单（M12 §4.7，替换旧字幕/音轨面板）：宽=屏宽/3、全高贴左、m3_surface 底
 *   +右侧 1dp m3_divider+elevation 8dp，无 scrim；header（菜单 Caption+片名 BodyM 单行
 *   省略+倍速徽标）→ 中间 ScrollView（播放列表分区[仅目录播放且有队列] → 字幕分区
 *   [关闭字幕/外挂/内嵌] → 音轨分区）→ 底部固定提示行；行=54dp PanelS 20sp+StateListDrawable
 *   焦点环；DPAD UP/DOWN 由 Activity 放行（返回 false）交 ViewRootImpl 焦点搜索在行间移焦
 *   （T4 冒烟缺陷 A fix——方向键焦点导航发生在视图树+Activity 全不消费之后，Activity
 *   吞键即死键，机制披露见 onKeyDownPanelOpen KDoc），OK=切换（TrackSelectionParameters
 *   override / 播放列表项原地 switchToQueueItem），BACK/MENU/INFO=关抽屉；抽屉打开期间
 *   OSD 全隐、tick 重入不重显、时钟同步隐藏（ux T4 spec §3.3.2 时钟跟随 OSD——M12
 *   §4.5 常驻设计已被有意推翻）；播放错误自动关抽屉显示错误面；无字幕轨时显示
 *   「无可用字幕轨」仍列音轨。
 * - 自然播完自动连播与末项退出（M12 §4.4）：`ExoPlayerPort.onNaturalEnded` 经
 *   `ensureNaturalEndedHook` 每 tick 绑定（onPause 保留、onDestroy 身份判等清理）；
 *   `onPlaybackEnded` 校验 STOPPED+uri+SOURCE_BROWSE 后消费 `pendingPlayQueue`——
 *   `Next` → [switchToQueueItem] 原地续播（不退出、零闪烁）；`EndOfQueue` → 前台
 *   `performExitToBrowse()` 回浏览页，后台置 `pendingExitToBrowse` 待 onResume 执行；
 *   `NotInQueue`/队列 null 保持现状。BACK 停止与非浏览来源清空队列。
 * - 字幕预加载（§3.4，W4 T4）：LAN 浏览播放入口（NetworkActivity playLanUri/playDlna）
 *   经 [pendingSubtitleLoad] 进程槽位交接装载上下文，本页 onCreate/onNewIntent 消费
 *   ——**先无字幕起播（交接路径零阻塞起播），后台线程装载完成后经
 *   [ExoPlayerPort.attachSubtitles] MediaItem 替换挂载（机制披露见该处与
 *   maybeSubtitleInit KDoc）**；全失败（有候选全挂）→OSD 提示条「字幕加载失败」
 *   （§3.4 不静默），无候选/部分失败→静默（Loader 逐候选日志口径）。
 * - 视觉（M3 spec §4.3 + M12 §4.7 重设计）：OSD 底=屏边黑色淡出遮罩（豁免②）、进度条
 *   8dp（m3_divider 底/m3_accent 填充/knob 22dp 白+4dp m3_accent 同源光圈）、时间两端
 *   BodyS tabular-nums、顶部片名 TitleS+来源 BodyS、底部键位提示行（§8 文案）、
 *   唤隐 220ms decelerate；交互后 5s 自动隐藏 OSD（状态机零触碰）；500ms Handler
 *   刷新进度。中央状态 pill 仍沿 M1 视觉；W3 T2：续播 toast 换独立右上角卡片
 *   （m3_surface 底圆角 10，入 150ms/出 90ms decelerate），播放失败换全屏内嵌错误
 *   视图（M3ErrorView，lan_err 12 键映射平移消费）。
 *
 * 线程模型：session 监听回调可能来自 HTTP 连接线程（SoapRouter）或主线程
 * （ExoPlayer 回调链），统一 post 回主线程；Player.Listener 回调在主线程；
 * CastBus 字段 @Volatile 任意线程可读。全部 view 操作只在主线程。
 * 字幕装载走独立 daemon 线程（「每请求一线程」惯例——浏览器方法禁入
 * LanIoExecutor 池线程，嵌套提交自锁，NetworkActivity 类 KDoc 同款纪律）。
 */
class PlayerActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { Prefs(this) }

    // ---- 视图（程序化构建，无 XML layout）----
    private lateinit var playerView: PlayerView
    /** 共享外壳：OSD/状态 pill/续播 toast/错误视图/右上角时钟（跟随 OSD 显隐，ux T4 §3.3.2；阶段 0 抽取）。 */
    private lateinit var chrome: PlayerChrome
    /** 共享外壳：播放绑定层（playerForUi/surface/compat 宿主/session 监听，阶段 0 抽取）。 */
    private lateinit var binding: PlayerBinding

    // ---- 阶梯 seek 状态（一次连按/长按为一个 burst）----
    private var seekActive = false
    private var seekPresses = 0
    private var seekPendingMs = 0L
    private var seekBasePositionMs = 0L
    private val seekLatch = io.easebeam.app.ui.player.SeekLatch()
    private var lastRenderedUri: String? = null
    private lateinit var audioOnlyCard: LinearLayout
    private lateinit var audioOnlyTitle: TextView

    // ---- 续播 5s 窗状态（W5 T4；BACK 窗状态机披露见 maybeResumeToast）----
    /** 续播起点毫秒（EXTRA_RESUME_MS 读侧，onCreate/onNewIntent 双触点刷新；>0=本次自动续播）。 */
    private var resumeFromMs = 0L

    /** 续播窗开闸（5s 内 BACK=从头播放；仅 [maybeResumeToast] 置开、[closeResumeWindow] 置关）。 */
    private var resumeWindowOpen = false

    // ---- 左侧抽屉菜单状态（M12 §4.7；阶段 0 抽取 PlayerDrawer / TrackSectionBuilder）----
    /** 左侧抽屉外壳（容器/行样式/焦点锁/居中滚动/closeDrawer 幂等；行为等价）。 */
    internal lateinit var drawer: PlayerDrawer
    /** 直播频道覆盖层（A4.1，spec §3.3/D7）：LIVE OK 呼出；与抽屉互斥（MENU 串行互开）。 */
    private lateinit var overlay: LiveChannelOverlay
    /** VOD 播放列表二级子菜单覆盖层（ux 修复包 T9，spec §3.4.3）：入口行 OK/RIGHT 弹出。 */
    internal lateinit var playlistOverlay: VodPlaylistOverlay
    /** 字幕/音轨分区构建（compat / 外挂 / 内嵌与轨选择；行为等价）。 */
    internal lateinit var trackSections: TrackSectionBuilder
    /** VOD 抽屉播放列表入口行引用（子菜单关闭后恢复焦点用）。 */
    internal var playlistEntryRow: View? = null
    /** 子菜单打开期间发生轨变更的补偿标记（R2-P3-7：关闭回抽屉后补偿重建一次）。 */
    internal var tracksDirtyWhilePlaylistOpen: Boolean = false
    /** 关闭子菜单触发补偿重建时，指示 buildPanelRows 将焦点落回入口行。 */
    private var restorePlaylistEntryFocus: Boolean = false
    /** 仅单测注入：观察 rebuildPanelRowsAndFocus 调用次数。 */
    internal var rebuildInterceptorForTest: (() -> Unit)? = null

    /**
     * B.2 复审 I-1：抽屉节目单窗口起点（>200 行窗口化；[openDrawer] 重置，焦点边缘平移
     * 经 [onDrawerEpgRowFocused]→[LiveListWindow.shiftWindowOnFocus] 保留起点——窗口化后
     * 窗外节目行可达，对齐播放列表同款机制）。-1=未初始化。
     */
    private var epgWindowStart = -1

    /** B.2 抽屉节目单窗口平移焦点暂存（onDrawerEpgRowFocused → rebuildPanelRowsAndFocus 落焦）。 */
    private var epgPendingFocusIndex: Int? = null

    // ---- 字幕预加载（W4 T4）----
    /** 晚到结果丢弃代数：Activity 重建/换源复用（singleTask onNewIntent）时旧结果作废。 */
    @Volatile
    private var subtitleGen = 0

    /** 当前播放会话的外挂字幕装载上下文（T10 抽屉「重新加载字幕」入口复用）。 */
    private var lastSubtitleContext: SubtitleLoadContext? = null

    /** 字幕缓存（cache/subtitles；§3.4 口径目录）。 */
    private val subtitleCache: SubtitleCache by lazy { SubtitleCache(File(cacheDir, SUBTITLE_CACHE_DIR)) }

    /** 字幕装载器（缓存构造注入——T3 装配契约：cacheDir 需 Context，Loader 不持有）。 */
    private val subtitleLoader: SubtitleLoader by lazy { SubtitleLoader(subtitleCache) }

    /** onDestroy 置位：后台装载回调按它丢弃（幽灵 Activity 更新防线，同 NetworkActivity.destroyed）。 */
    @Volatile
    private var destroyed = false

    /** 播中帧缩略图兜底状态（每个唯一播放键最多尝试有限次，ERROR_SOURCE_NO_DATA 退避重试）。 */
    private var lastCapturedThumbKey: String? = null
    private var thumbCaptureInFlight = false
    private var thumbCaptureAttempts = 0
    private var thumbCaptureNextElapsedMs = 0L

    // ---- 模式状态机（D3，A3a.4）----

    /** 模式真相（D1）：由 intent 载荷初始化、onNewIntent 重算、onSaveInstanceState 保存。 */
    var playerMode: PlayerMode = PlayerMode.VOD

    /**
     * 上一渲染是否为 LIVE 面（A3a.6 复审 I-1）：LIVE 渲染会写入直播副标、隐藏底部进度行、
     * 装配直播键位行——live→vod 同 Activity 翻转（外部接管/非 live onNewIntent）后，VOD
     * 渲染首拍经 [restoreVodChromeDefaults] 一次性恢复共享外壳默认面并复位本标志；此后每
     * tick 不再触碰（无每拍重置抖动）。
     */
    private var appliedLiveRender = false

    /**
     * 当前/原直播 launchId：初始/新 live onNewIntent 取 `EXTRA_LIVE_LAUNCH_ID`；
     * 外部接管翻转 VOD 后字段保留原值（重建判定与抑制写入）；纯 VOD 为 null。
     */
    var liveLaunchId: String? = null

    /**
     * WaitingService 阶段（A3a.5）：等待服务装配期间置 true（Activity WaitingService/LiveModePack
     * 主机回调同步），`runTick/renderOsd/idle-exit` 早退、仅 BACK 接受。
     */
    internal var waitingForService = false

    /** 本 Activity 作用域的直播模式包（统一入口/控制器；A3a.5）。Waiting 期不创建。 */
    private var livePack: LiveModePack? = null

    /** WaitingService（服务未装配轮询）：不创建 LiveModePack/控制器。 */
    private var liveWaiting: LiveWaitingService? = null

    /** 最新 LIVE 入口请求（Waiting 槽就绪后按当前最新目标进入，不捕获旧目标）。 */
    private var pendingLiveTarget: LiveEntry.LiveEntryTarget? = null
    private var pendingLiveRebuildContext: LivePlaybackContext? = null
    private var pendingLiveIsRebuild: Boolean = false

    /** 预抢占直接 finish 幂等闸（spec D5.1 finishFromLivePreempt）。 */
    private var preemptFinished = false

    // ---- 播放器/会话挂接 ----
    private var attachedSession: CastSession? = null

    /**
     * DLNA 会话解包（B-2 换型）：CastBus.session 槽已换挂 ReceiverSession 抽象，
     * CastSession/PlayerPort 语义读方一律走 `adapter.castSession` 显式通道——
     * 槽内为 AirPlay 会话（W6-E）时返回 null，播放页按无媒体态收敛（落点分派 §3.3）。
     */
    private val dlnaSession: CastSession?
        get() = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession

    /** 当前播放会话 uri（缺省 null；TrackSectionBuilder 外挂字幕挂载快照换源守卫用）。 */
    internal val sessionUri: String?
        get() = dlnaSession?.uri

    /** 等待态/无媒体延迟退出（1.5s）；pending 期间任何媒体到达即取消。 */
    private var idleExitPending = false

    // ---- M12 §4.4 自然播完自动连播 / 末项退出回浏览 ----

    /** 生命周期前台标志（onResume true / onPause false）：后台播完末项时延迟退出。 */
    private var resumed = false

    /** 自然结束幂等闸（Exo/兼容重复回调只处理一次）；新源（onNewIntent/TRANSITIONING）复位。 */
    private var naturalEndHandled = false

    /** 后台态末项播完置 true；onResume 且 !isFinishing && STOPPED 时执行一次退出回浏览。 */
    private var pendingExitToBrowse = false

    /** 投屏/历史/无队列自然播完后的 1.5s 延迟退出待办标记。 */
    private var naturalEndExitPending = false

    /** 后台态投屏/无队列自然播完到期后置 true；onResume 且仍 STOPPED 时执行一次退出。 */
    private var pendingExitAfterEnd = false

    private data class ExternalStopState(
        val rev: Long,
        val seq: Long,
        val sawStopped: Boolean = false,
    )

    /** 原子化的外部 SOAP Stop 跟踪态（防 HTTP/主线程双字段非原子交错与 stale runnable 误清）。 */
    private val externalStopState = AtomicReference<ExternalStopState?>(null)
    private val externalStopSeq = AtomicLong(0L)
    /** 当前已安排的 naturalEndExitRunnable 所绑定的外部 Stop seq（0=非外部 Stop 触发）。 */
    private var scheduledExitStopSeq: Long = 0L
    private var countedActive = false

    /** 本页绑定的自然结束回调（身份判等锚：onDestroy 仅清自有回调，不误清新实例）。 */
    private val naturalEndedCallback: (String) -> Unit = { endedUri ->
        mainHandler.post { onPlaybackEnded(endedUri) }
    }

    // ------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // D3 规则 1–5（A3a.4）：抑制否决 → 同 launch 重建 → 非 live → 新 launch → 其余；
        // 先于全部页面初始化，保证模式真相与 holder/抑制标记/内存 intent 一致。
        val d3 = applyOnCreateD3(intent, savedInstanceState, prefs)
        playerMode = d3.mode
        liveLaunchId = d3.liveLaunchId
        if (playerMode == PlayerMode.LIVE) {
            waitingForService = false
            preemptFinished = false
            cancelIdleExit()
        }
        if (d3.targetMissing) {
            // D5.1：holder/saved context 均缺失 → 清 holder + 回直播 tab（旧会话已清理，不二次 stop）
            LiveSessionHolder.clearLiveSession()
            finishToLiveTab()
            return
        }
        countedActive = true
        activeInstanceCount.incrementAndGet()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // API 27+ 由 Manifest 的 showWhenLocked/turnScreenOn 属性承担
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        volumeControlStream = AudioManager.STREAM_MUSIC // 音量键走系统音量，不拦截
        buildViews()
        setContentView(playerView) // PlayerView（FrameLayout 子类）自身即根，OSD 叠加其上
        // 页面转场挂接（M3-W4 T3 fade-through 唯一转场；减少动画=直切）
        M3Motion.applyNavTransition(this, isEnter = true)
        resumeFromMs = intent?.getLongExtra(EXTRA_RESUME_MS, 0L) ?: 0L
        // M12 §4.4：非浏览来源（投屏/历史/RTSP/发送端接管）不连播——清空队列槽位
        if (intent?.getStringExtra(EXTRA_SOURCE) != SOURCE_BROWSE) pendingPlayQueue = null
        pendingExitToBrowse = false
        pendingExitAfterEnd = false
        resetExternalStopState()
        cancelNaturalEndExit()
        naturalEndHandled = false
        maybeSubtitleInit()
        maybeResumeToast() // W5 T4：续播 toast+5s BACK 窗（resumeFromMs<=0 零改动早退）
        binding.ensureCompatHost()
        binding.ensureFreezeHost() // A3a.6a：换源冻结层宿主注入（同 compatHost 收敛形态）
        if (playerMode == PlayerMode.LIVE) {
            if (d3.rule == D3CreateRule.SAME_LAUNCH_LIVE) {
                pendingLiveIsRebuild = true
                pendingLiveRebuildContext = d3.targetContext
                pendingLiveTarget = null
            } else {
                pendingLiveIsRebuild = false
                pendingLiveRebuildContext = null
                pendingLiveTarget = LiveEntry.targetFromIntent(intent)
            }
            startLiveEntryForCurrentRequest()
        }
        Log.i(TAG, "created: hasPort=${CastBus.playerPort != null} state=${dlnaSession?.state}")
    }

    private fun ensureLivePack(): LiveModePack = livePack ?: LiveModePack(this).also { livePack = it }

    /**
     * singleTask 复用路径（播放中再次 startActivity，如换源 LAN 播放）：M1 未覆写时
     * getIntent() 恒为首个 intent——BACK 来源（EXTRA_SOURCE）与字幕交接槽位消费都会
     * 读旧值。本覆写 setIntent 同步最新契约 + 重跑字幕交接消费（PA 存活时新 LAN 播放
     * 的上下文在此消费——onCreate 不再执行的兜底）。W5 T4：EXTRA_RESUME_MS 同步刷新+
     * 关旧开新 5s 窗（上一次续播的窗可能仍开——窗内 BACK 从头语义属于旧内容，不留到
     * 新内容；新 resumeMs<=0 则单纯关窗）。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        // D3 onNewIntent 固定顺序（A3a.4）：
        // ① 抑制否决（合法 live 且命中 Prefs 抑制）→ ② 合法 live：同 launch 无操作 / 新 launch
        // ③ 非 live/畸形 → enterVodAfterLiveTakeover（保留非 live EXTRA_SOURCE）。
        val d3 = applyOnNewIntentD3(intent, playerMode, liveLaunchId, prefs)
        when (d3.action) {
            D3NewIntentAction.SAME_LAUNCH_NOOP -> {
                // 同 launch 唤起（含 WaitingService/Idle）：不释放/不 stop/clear/不重跑入口，
                // 仅回前台/刷新 OSD（setIntent 已同步；waiting 期不渲染 OSD）。
                if (!isLiveWaiting() && ::chrome.isInitialized) chrome.showOsd()
                return
            }
            D3NewIntentAction.NEW_LIVE -> {
                // 新 LIVE launch：旧 context/旧抑制已在 helper 清理；统一入口先取消旧等待/旧
                // 控制器，再以最新 intent 目标重新进入（live→live 重配 / Waiting 重新等待）。
                playerMode = d3.mode
                liveLaunchId = d3.liveLaunchId
                preemptFinished = false
                cancelIdleExit()
                pendingPlayQueue = null
                pendingSubtitleLoad = null
                pendingExitToBrowse = false
                pendingExitAfterEnd = false
                resetExternalStopState()
                cancelNaturalEndExit()
                naturalEndHandled = false
                resumeFromMs = 0L
                if (resumeWindowOpen) closeResumeWindow()
                lastSubtitleContext = null
                subtitleGen++
                if (::overlay.isInitialized && overlay.isShowing()) overlay.hide()
                pendingLiveIsRebuild = false
                pendingLiveRebuildContext = null
                pendingLiveTarget = LiveEntry.targetFromIntent(intent)
                if (::drawer.isInitialized) closeDrawer()
                startLiveEntryForCurrentRequest()
                return
            }
            D3NewIntentAction.SUPPRESSION_VETO_VOD, D3NewIntentAction.NON_LIVE_VOD -> {
                playerMode = d3.mode
                liveLaunchId = d3.liveLaunchId
                enterVodAfterLiveTakeoverInternal(
                    preserveExistingSuppression = d3.action == D3NewIntentAction.SUPPRESSION_VETO_VOD,
                )
                // 落 VOD 默认路径：继续既有 VOD onNewIntent 处理（队列/续播窗/字幕）。
            }
        }
        // M12 §4.4：新源到达——非浏览来源清队列（不连播）；幂等闸与待退出标志复位
        if (intent?.getStringExtra(EXTRA_SOURCE) != SOURCE_BROWSE) pendingPlayQueue = null
        pendingExitToBrowse = false
        pendingExitAfterEnd = false
        resetExternalStopState()
        cancelNaturalEndExit()
        naturalEndHandled = false
        resumeFromMs = intent?.getLongExtra(EXTRA_RESUME_MS, 0L) ?: 0L
        if (resumeWindowOpen) closeResumeWindow()
        lastSubtitleContext = null
        // 无条件递增 subtitleGen，防止无外挂字幕的新 VOD 源误收上一源的迟到字幕回调
        subtitleGen++
        maybeSubtitleInit()
        maybeResumeToast()
    }

    /**
     * D3 保存恢复载荷（A3a.4）：仅服务 LIVE 恢复，不为 VOD 新增恢复源。
     * - 纯 VOD（无 liveLaunchId）：只写 `KEY_MODE=VOD`；
     * - VOD-takeover（保留原 liveLaunchId）：写 `KEY_LIVE_LAUNCH_ID` 原值 + `KEY_MODE=VOD`，不写 context；
     * - LIVE：写 `KEY_MODE=LIVE` + `KEY_LIVE_LAUNCH_ID` + `KEY_LIVE_CONTEXT`（holder.context 紧凑 JSON）。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        writeSavedState(outState, playerMode, liveLaunchId, LiveSessionHolder.context)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        CastBus.uiVisible = true // T8 契约：uiVisible 由本类与 M3HomeActivity 维护（T6 入口平移）
        CompanionWindowTracker.onActivityResumed(
            this,
            if (playerMode == PlayerMode.LIVE) "PLAYER_LIVE" else "PLAYER_VOD",
        )
        CompanionWindowTracker.onHomeStopRequest = {
            runCatching { dlnaSession?.stop() }
            if (!isFinishing) finish()
        }
        CompanionBridge.playbackSnapshotProvider = {
            val s = dlnaSession
            val isLiveMode = playerMode == PlayerMode.LIVE
            val title = s?.title?.takeIf { it.isNotBlank() } ?: ""
            if (s != null) {
                CompanionApiHandler.PlaybackSummary(
                    title = title,
                    state = s.state.name,
                    positionMs = s.positionMs(),
                    durationMs = s.durationMs(),
                    speed = s.playbackSpeed,
                    volume = 0,
                    muted = false,
                    isLive = isLiveMode || s.isLive,
                )
            } else {
                null
            }
        }
        CompanionBridge.onPlaybackControl = { cmd ->
            val s = dlnaSession
            when (cmd.action) {
                "PLAY" -> {
                    s?.play()
                    CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                }
                "PAUSE" -> {
                    s?.pause()
                    CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                }
                "PLAY_PAUSE" -> {
                    togglePlayPause(s)
                    CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                }
                "SEEK_BY" -> {
                    val delta = cmd.seekMs ?: 0L
                    if (s != null && !s.isLive) {
                        s.seekTo((s.positionMs() + delta).coerceAtLeast(0L))
                        CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    } else {
                        CompanionApiHandler.ControlOutcome(409, "Conflict", "当前不可快进")
                    }
                }
                "SEEK_TO" -> {
                    val pos = (cmd.seekMs ?: 0L).coerceAtLeast(0L)
                    if (s != null && !s.isLive) {
                        s.seekTo(pos)
                        CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    } else {
                        CompanionApiHandler.ControlOutcome(409, "Conflict", "当前不可跳转")
                    }
                }
                "SPEED_SET" -> {
                    val sp = cmd.speed ?: 1f
                    if (s != null && !s.isLive) {
                        s.setPlaybackSpeed(sp.coerceIn(0.5f, 3.0f))
                        CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    } else {
                        CompanionApiHandler.ControlOutcome(409, "Conflict", "当前不可倍速")
                    }
                }
                else -> null
            }
        }
        // M12 §4.4：后台态末项播完的延迟退出在回前台时执行一次（仅 STOPPED 仍成立时）
        if (pendingExitToBrowse) {
            if (!isFinishing && dlnaSession?.state == TransportState.STOPPED) {
                pendingExitToBrowse = false
                performExitToBrowse()
                return
            }
            pendingExitToBrowse = false
        }
        if (pendingExitAfterEnd) {
            if (!isFinishing && dlnaSession?.state == TransportState.STOPPED) {
                pendingExitAfterEnd = false
                performExitAfterNaturalEnd()
                return
            }
            pendingExitAfterEnd = false
        }
        if (!isLiveWaiting()) {
            chrome.showOsd()
            // A3a.6 §2.4：直播回前台重估 OSD 自动隐藏窗口为 LIVE 3s（VOD 保持 5s）。
            if (playerMode == PlayerMode.LIVE) {
                chrome.scheduleOsdHide(LiveModePack.LIVE_HUD_AUTO_HIDE_MS)
            }
        }
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
        runTick()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        CastBus.uiVisible = false
        CompanionWindowTracker.onActivityPaused(this)
        CompanionWindowTracker.onHomeStopRequest = null
        CompanionBridge.playbackSnapshotProvider = null
        CompanionBridge.onPlaybackControl = null
        mainHandler.removeCallbacks(tickRunnable)
        // 审查 I-1：失焦（HOME/电源/overlay 抢焦点）后 KEY_UP 不再送达，seek burst
        // 状态会永久残留——①每个 tick 持续画过期预览游标和 pill ②下次按 seek 键
        // 跳过重基准分支、沿用旧 base/旧计数，提交 staleBase+pending 产生错误跳转。
        // 选 onPause 而非 onResume 入口：KEY_UP 变为不可达的准确时刻就是失去前台
        // （onPause），在因果根上收口，暂停窗口内 listener 驱动的 runTick 也不再
        // 渲染过期预览；迟到的 UP 由 commitSeek 的 seekActive 闸早退，不会二次提交。
        if (seekActive) { seekActive = false; seekPendingMs = 0 }
        seekLatch.clear()
    }

    override fun onDestroy() {
        destroyed = true
        // WaitingService：移除 pending 回调、清 waiting；等待态清 holder（幂等，不 finish）。
        val waiter = liveWaiting
        liveWaiting = null
        if (waiter != null) {
            val wasWaiting = waiter.waiting
            waiter.cancel()
            if (wasWaiting) LiveSessionHolder.clearLiveSession()
        }
        // A3a.5 规则 17：LIVE 未 Exited 清理（stop/clear → clearLiveSession）→ release；
        // 已 Exited 只 release（不写 holder/不刷新通知）；不 finishToLiveTab/不设 pending。
        val pack = livePack
        livePack = null
        waitingForService = false
        pack?.onDestroyCleanup()
        // W5 T3 钩子④（onDestroy 补写）：BACK 路径已在 session.stop()→port.stopPlayer
        // 补过一笔（此处缓存已归零被 shouldRecord 门拦，天然幂等）；系统直杀/无 stop 直退
        // 路径靠本钩子兜底。末次写纪律（审查钉面）：禁 lifecycleScope（回调时可能已取消
        // 丢末帧）——走 PlayRecorder 进程 scope fire-and-forget（PlayRecorder 类 KDoc）。
        PlayRecorder.flushNow("destroy")
        // W4 T4 缓存治理（§3.3/§3.4「播放结束时清理」接线，落点=T3 SubtitleCache KDoc 钉面
        // 「PlayerActivity.onDestroy（port.release 路径宿主）」）。选择 **evictAll**（披露）：
        // 与「App 启动清理」对称，缓存定位为单次播放会话的工作集——跨播放复用由 content
        // 寻址写盘去重承担的重下成本可接受（字幕 KB 量级）；LRU 20MB 兜底播放中多候选
        // 落盘峰值。后台 daemon 线程执行（onDestroy 不做 IO）；unlink 语义下与仍在读的
        // Media3 流无竞态，且本路径播放本就在停止。 recreate 型销毁（配置变更/语言切换）
        // 同样触发全清，重建后重下自愈——TV 固定横屏场景几乎不可达，披露口径。
        // 无来源 gate（T4 fix r1 ①M-3）：严格对齐 §3.4「播放结束时清理」——browse 播放
        // 被投屏接管（onNewIntent 换 intent 无 EXTRA_SOURCE）后 finish 的残留也须清；
        // 统一走 lazy 实例（fix r1 ①M-5：与装载/清扫同一 monitor，治理互斥声明成立）。
        if (countedActive) {
            countedActive = false
            if (activeInstanceCount.decrementAndGet() <= 0) {
                Thread({ runCatching { subtitleCache.evictAll() } }, "lan-sub-sweep")
                    .apply { isDaemon = true; start() }
            }
        }
        // 先释放 binding（注销 listener + 置 released），再精确移除自有 runnable，关闭幽灵重挂窗口。
        if (::binding.isInitialized) binding.release()
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(idleExitRunnable)
        mainHandler.removeCallbacks(naturalEndExitRunnable)
        if (::chrome.isInitialized) chrome.cancelOsdHide()
        mainHandler.removeCallbacks(tickOnce)
        mainHandler.removeCallbacks(externalStopOnce)
        mainHandler.removeCallbacks(resumeWindowRunnable)
        if (::drawer.isInitialized) drawer.release()
        if (::playlistOverlay.isInitialized) playlistOverlay.release()
        if (::overlay.isInitialized) overlay.release()
        pendingExitToBrowse = false
        naturalEndExitPending = false
        pendingExitAfterEnd = false
        resetExternalStopState()
        // T8 M-7 契约：退出时解挂 surface，防 PlayerView 持有即将 release 的播放器
        if (::playerView.isInitialized) playerView.player = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ D3 模式/退出落点（A3a.4）

    /**
     * DLNA 接管 / 非 live onNewIntent / 抑制重放共用（spec D3）：
     * `playerMode=VOD`；若 `liveLaunchId != null` 写抑制标记并保留原 launchId（onSave 写
     * `KEY_MODE=VOD`/原 launchId）；内存 intent 移除全部 `EXTRA_LIVE_*`，仅当
     * `EXTRA_SOURCE == SOURCE_LIVE` 时清 `EXTRA_SOURCE`（保留非 live 来源键与 VOD extras）；
     * `clearLiveSession()`；处于 WaitingService 时取消 pending 轮询并清 `waitingForService`；
     * 释放旧控制器/关覆盖层抽屉；**不 stop/clear 外部新流**；不发送 `EXTRA_RETURN_TAB`/不返回直播 tab。
     */
    fun enterVodAfterLiveTakeover() {
        enterVodAfterLiveTakeoverInternal(preserveExistingSuppression = false)
    }

    /**
     * @param preserveExistingSuppression 抑制否决路径为 true：当既有抑制标记属于命中的 incoming
     * launchId 且与当前 `liveLaunchId` 不同（不变式违反），不得用当前 launchId 覆盖既有抑制
     * （保持抑制重放语义）；正常接管/非 live onNewIntent 为 false（写当前 launchId）。
     */
    private fun enterVodAfterLiveTakeoverInternal(preserveExistingSuppression: Boolean) {
        playerMode = PlayerMode.VOD
        // 取消 Waiting 轮询并释放直播控制器/桥接（不 stop/clear 外部新流、不 finishToLiveTab）。
        liveWaiting?.cancel()
        liveWaiting = null
        val pack = livePack
        livePack = null
        waitingForService = false
        lastSubtitleContext = null
        pack?.release()
        // 关覆盖层/抽屉（spec D3「释放旧控制器/关覆盖层抽屉」；覆盖层先于抽屉判据，二者互斥）。
        if (::overlay.isInitialized && overlay.isShowing()) overlay.hide()
        if (::drawer.isInitialized && drawer.panelOpen) closeDrawer()
        applyVodTakeoverState(intent, liveLaunchId, prefs, preserveExistingSuppression)
    }

    /**
     * AirPlay 抢占直接退出（spec D5.1）：幂等、不依赖 runTick（后台 Failed/STOPPED 也立即
     * finish），不挡 `M3CastActivity`；不调用 `finishToLiveTab()`/不设 `pendingReturnLiveTab`。
     */
    fun finishFromLivePreempt() {
        if (preemptFinished) return
        preemptFinished = true
        pendingPlayQueue = null
        pendingExitToBrowse = false
        cancelIdleExit()
        LiveSessionHolder.clearLiveSession()
        liveWaiting?.cancel()
        liveWaiting = null
        val pack = livePack
        livePack = null
        waitingForService = false
        lastSubtitleContext = null
        pack?.release()
        // 覆盖层/抽屉收尾（AirPlay 抢占直接 finish；release 不触发 onClosed/onRestore OSD 回调）。
        if (::playlistOverlay.isInitialized) playlistOverlay.release()
        if (::overlay.isInitialized) overlay.release()
        if (::drawer.isInitialized) drawer.release()
        if (!isFinishing && !isDestroyed) finish()
    }

    /**
     * 直播返回落点唯一产生者（spec D3/D6）：
     * - 前台（`resumed && !isFinishing`）：启动 `M3HomeActivity`（`CLEAR_TOP or SINGLE_TOP` +
     *   `EXTRA_RETURN_TAB=live`）后 `finish()`；
     * - 非前台：Home 已 resumed 则直接清 pending 并切直播 tab（不滞留 flag），否则
     *   `LiveSessionHolder.setPendingReturnLiveTab()`，随后 `finish()`。
     */
    fun finishToLiveTab() {
        when (finishToLiveTabRoute(resumed, isFinishing, M3HomeActivity.isResumedInstanceActive())) {
            FinishLiveTabRoute.START_HOME_FOREGROUND -> startActivity(buildLiveReturnHomeIntent(this))
            FinishLiveTabRoute.HOME_RESUMED_DIRECT -> {
                if (!M3HomeActivity.consumeLiveReturnIfResumed()) {
                    LiveSessionHolder.setPendingReturnLiveTab()
                }
            }
            FinishLiveTabRoute.PENDING_BACKGROUND -> LiveSessionHolder.setPendingReturnLiveTab()
        }
        finish()
    }

    // ------------------------------------------------------------ 遥控键位（spec §4.2 定稿）

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val session = dlnaSession
        val repeat = event?.repeatCount ?: 0
        // WaitingService：不进入 LIVE 渲染/操作，仅 BACK 取消等待（其余键吞掉）。
        if (isLiveWaiting()) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                handleLiveBackKey()
                return true
            }
            return shouldSwallowWaitingKey(keyCode)
        }
        // 抽屉态 / VOD 播放列表二级子菜单态先行拦截（M2 §4.5/§4.8 + T9 §3.4.3 BACK 分层）
        if (drawer.panelOpen || (::playlistOverlay.isInitialized && playlistOverlay.isShowing())) {
            return if (onKeyDownPanelOpen(keyCode)) true else super.onKeyDown(keyCode, event)
        }
        // D7 LIVE 主键位分派（A3a.6）：BACK=层级退出（抽屉/覆盖层层级已在上方面板态承接，
        // 覆盖层键位表见下）；其余主键位表键（含 MENU/INFO=开抽屉回调，Idle 按 D7 忽略）
        // 委托 LiveModePack（任意键重显 OSD / 上下换台长按 repeat 限速 / 左右换线 /
        // OK=Failed 重试或呼出频道覆盖层 A4.1 / MEDIA_PLAY_PAUSE 暂停恢复路由）；未列键位不吞走系统。
        if (playerMode == PlayerMode.LIVE) {
            // A4.1 覆盖层打开（D7 BACK 层级第 1 层）：全部键交覆盖层键位表（BACK=关覆盖层、
            // MENU=关覆盖层并开抽屉（onMenuKey→openDrawer）、OK=选中、上下=列内焦点、
            // 左右=切列、MEDIA_PLAY_PAUSE 忽略；本层不触发规则 17 退出/回看状态清理）。
            if (overlay.isShowing()) return overlay.onKeyDown(keyCode)
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    pendingPlayQueue = null
                    pendingExitToBrowse = false
                    cancelIdleExit()
                    handleLiveBackKey()
                    return true
                }
                else -> {
                    val pack = livePack
                    if (pack != null && pack.onLiveKey(chrome, keyCode, repeat, { openDrawer() }, overlay)) {
                        return true
                    }
                    return super.onKeyDown(keyCode, event)
                }
            }
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (repeat == 0) togglePlayPause(session) // OK 长按无自定义（spec §4.4）
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (repeat == 0) { session?.play(); chrome.showFeedback(getString(R.string.player_playing)) }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (repeat == 0) { session?.pause(); chrome.showFeedback(getString(R.string.player_paused)) }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                onSeekKey(forward = false, session = session)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                onSeekKey(forward = true, session = session)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                // M12 §4.7：上=倍速升一档（仅首次按下变档；重复事件吞掉不变档）
                if (repeat == 0) adjustSpeed(up = true)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // M12 §4.7：下=倍速降一档（仅首次按下变档；重复事件吞掉不变档）
                if (repeat == 0) adjustSpeed(up = false)
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                // 左侧抽屉菜单主入口（M2 D-M2-6/§4.8；MENU/INFO 等价键别名规则——
                // 任一键存在即生效，投影仪遥控器两种命名均覆盖；M12 旧 DOWN 长按打开
                // 入口退役，抽屉仅由 MENU/INFO 开关）
                openDrawer()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                // LIVE BACK 已由上方 D7 分派（规则 17/回看层级，A3a.6）——本分支仅 VOD。
                // W5 T4 续播 5s 窗前置拦截（状态机披露见 maybeResumeToast）：窗内
                // BACK=从头播放——seekTo(0)（经 session，直播/越界由 domain 收口；
                // 起播未 prepared 的窗口期 ExoPlayer 记忆 pending seek，prepared 后落 0）
                // +关窗+撤 toast+「从头播放」反馈；不走下方停止分支。窗关（计时到点/
                // 从头已触发）后 BACK=下方 M1 既有停止语义零改动——设计 §3.6「从头后
                // 再次 BACK=停止返回来源页」由窗关自然达成，无新代码。
                if (resumeWindowOpen) {
                    dlnaSession?.seekTo(0)
                    closeResumeWindow()
                    chrome.showFeedback(getString(R.string.player_resume_from_start))
                    return true
                }
                // BACK=停止播放：session.stop() 转 STOPPED（sender 侧同步感知）。
                // 落点分三类（M3-W2 T6 SOURCE 语义终装，spec §3.3 路由表；M2 形态见 git
                // 历史——browse 回网络资源页，rtsp 回列表态，history 回最近播放页）：
                // - LAN 浏览来源（EXTRA_SOURCE=browse，M3BrowseActivity 播放入口携带）：
                //   停止并返回浏览页（浏览发起返回浏览页语义，M2 零变更）——本页在
                //   其任务栈上方，CLEAR_TOP|SINGLE_TOP 复用其下既有实例（实例存活时内存
                //   态 BrowseState 原样保留，回前台即呈现）；实例已被系统回收时 CLEAR_TOP
                //   语义=新建实例（重进列表态+重扫，位置丢失——诚实降级披露沿用）。
                // - RTSP 来源（EXTRA_SOURCE=rtsp，M3 主页服务器卡直接直播发起）：停止并
                //   **返回主页**（spec §3.3「RTSP 直播发起（服务器卡）返回主页」——
                //   SOURCE_RTSP 落点终装，M2 回 NetworkActivity 列表态随服务器列表态并入
                //   主页而改指；M2→M3 唯一改指处，diff 披露）。机制同款 CLEAR_TOP 复用
                //   主页任务根实例。
                // - 最近播放来源（EXTRA_SOURCE=history，M3 主页最近播放行续播发起）：停止
                //   并**返回主页**（spec §3.3「最近播放发起返回主页」——M2 回独立历史页随
                //   D6 并入主页而改指；onResume 焦点记忆=record.id 复原在主页行内侧承接）。
                // - 投屏来源（M1 行为零改动）：finish 即回主页（主页是 launcher 任务根）。
                // M12 §4.4：用户 BACK 停止=不连播（清空队列与待退出标志，走既有停止返回路径）
                pendingPlayQueue = null
                pendingExitToBrowse = false
                runCatching { session?.stop() }
                when (intent?.getStringExtra(EXTRA_SOURCE)) {
                    SOURCE_BROWSE -> startActivity(
                        Intent(this, M3BrowseActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                    SOURCE_RTSP, SOURCE_HISTORY -> startActivity(
                        Intent(this, M3HomeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
                finish()
                M3Motion.applyNavTransition(this, isEnter = false) // 退出侧挂接（回浏览/主页 fade-through）
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** WaitingService 判定（Activity 等待服务或 pack 内部等待；渲染/输入/OSD 早退依据）。 */
    internal fun isLiveWaiting(): Boolean =
        waitingForService ||
            liveWaiting?.waiting == true ||
            (playerMode == PlayerMode.LIVE && livePack?.waitingForService == true)

    /** 本机设备名（`Prefs.deviceName`；LiveModePack 直播顶栏次要行消费缝——A3a.6）。 */
    internal fun deviceDisplayName(): String = prefs.deviceName

    /** LIVE BACK 统一分派：Waiting/活跃/Idle 均由 WaitingService/LiveModePack 按规则 17 处理。 */
    private fun handleLiveBackKey() {
        pendingPlayQueue = null
        pendingExitToBrowse = false
        cancelIdleExit()
        val waiter = liveWaiting
        if (waiter != null) {
            val wasWaiting = waiter.waiting
            waiter.cancel()
            liveWaiting = null
            waitingForService = false
            if (wasWaiting) {
                LiveSessionHolder.clearLiveSession()
                finishToLiveTab()
                return
            }
        }
        val pack = livePack
        if (pack != null && pack.handleBack()) return
        // 兜底（pack 尚未建立/已释放的生命周期边缘）：清会话并回直播 tab。
        waitingForService = false
        LiveSessionHolder.clearLiveSession()
        finishToLiveTab()
    }

    /**
     * 统一 LIVE 入口发起：按槽状态分派（DLNA→LiveModePack 入口；AirPlay→busy 拒绝；
     * 空/非 DLNA→WaitingService，**不创建 LiveModePack/控制器**）。
     */
    private fun startLiveEntryForCurrentRequest() {
        if (playerMode != PlayerMode.LIVE || isFinishing || isDestroyed) return
        when (CastBus.session) {
            is DlnaReceiverSessionAdapter -> {
                liveWaiting?.cancel()
                liveWaiting = null
                waitingForService = false
                val pack = ensureLivePack()
                if (pendingLiveIsRebuild) {
                    pack.startEntryForRebuild(pendingLiveRebuildContext)
                } else {
                    pack.startEntry(pendingLiveTarget)
                }
            }
            is AirPlaySession -> {
                liveWaiting?.cancel()
                liveWaiting = null
                releaseLivePack()
                waitingForService = false
                showLiveAirPlayBusy()
            }
            else -> startLiveWaitingService()
        }
    }

    /** WaitingService：主线程轮询单一 callbacks；新 LIVE launch 取消旧轮询。 */
    private fun startLiveWaitingService() {
        liveWaiting?.cancel()
        releaseLivePack()
        val waiter = LiveWaitingService(
            scheduler = HandlerLiveScheduler(),
            clockMs = { System.currentTimeMillis() },
            pollMs = LiveModePack.WAITING_POLL_MS,
            timeoutMs = LiveModePack.WAITING_TIMEOUT_MS,
            sessionProvider = { CastBus.session },
            onWaitingChanged = { waiting -> waitingForService = waiting },
            onSlotReady = {
                liveWaiting = null
                waitingForService = false
                startLiveEntryForCurrentRequest()
            },
            onAirPlayBusy = {
                liveWaiting = null
                waitingForService = false
                showLiveAirPlayBusy()
            },
            onTimeout = {
                liveWaiting = null
                waitingForService = false
                showLiveWaitingTimeout()
            },
        )
        liveWaiting = waiter
        ReceiverService.start(this)
        waiter.start()
    }

    private fun releaseLivePack() {
        val old = livePack
        livePack = null
        old?.release()
    }

    private fun showLiveAirPlayBusy() {
        LiveSessionHolder.clearLiveSession()
        Toast.makeText(this, R.string.live_error_airplay_busy, Toast.LENGTH_SHORT).show()
        finishToLiveTab()
    }

    private fun showLiveWaitingTimeout() {
        Toast.makeText(this, R.string.live_error_service_timeout, Toast.LENGTH_SHORT).show()
        LiveSessionHolder.clearLiveSession()
        finishToLiveTab()
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        // D7（A3a.6）：LIVE 模式完全绕过 commitSeek——换线键/方向键不触发点播 seek 提交
        // （LIVE onKeyDown 不进入 seek burst，双保险按模式显式绕过）。
        if (playerMode == PlayerMode.LIVE) return super.onKeyUp(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            -> {
                commitSeek()
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    /**
     * 抽屉态键位面（M2 §4.5/§4.8；M12 §4.7 / ux 修复包 T5 §3.4.2）：
     * - BACK/MENU/INFO：关闭抽屉（抽屉态不再触发停止播放——D-M2-6 钉面）；
     * - UP/DOWN：放行（返回 false）给 ViewRootImpl.performFocusNavigation 焦点搜索
     *   （Activity 层吞键会变成死键；抽屉外覆盖层均不可聚焦，首/末行越界停留当前行）；
     * - LEFT/RIGHT：若当前焦点行为调节行（[PlayerDrawer.adjusterCallbackOf] 非空），
     *   派发 `onAdjust(-1/+1)` 原地步进并返回 true（避免 FocusFinder 横向扫焦或静默死键）；
     *   普通行维持吞键兜底；
     * - CENTER/ENTER：兜底吞键（行持焦时 clickable 先行消费）；
     * - 其余键（媒体播放/暂停等）：返回 false 走既有分发不拦截。
     */
    private fun onKeyDownPanelOpen(keyCode: Int): Boolean = dispatchPanelKey(keyCode, currentFocus)

    internal fun dispatchPanelKey(keyCode: Int, focusedView: View?): Boolean {
        if (::playlistOverlay.isInitialized && playlistOverlay.isShowing()) {
            return playlistOverlay.onKeyDown(keyCode)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                closeDrawer()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (PlayerDrawer.isPlaylistEntryRow(focusedView)) openPlaylistOverlay()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val adjuster = PlayerDrawer.adjusterCallbackOf(focusedView)
                if (adjuster != null) adjuster(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val adjuster = PlayerDrawer.adjusterCallbackOf(focusedView)
                when {
                    adjuster != null -> adjuster(1)
                    PlayerDrawer.isPlaylistEntryRow(focusedView) -> openPlaylistOverlay()
                }
                true
            }
            // 放行给 ViewRootImpl 焦点搜索（面板行间移焦）——Activity 吞键即死键，见上 KDoc
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> false
            else -> false
        }
    }

    /** OK/ENTER/MEDIA_PLAY_PAUSE：播放⇄暂停（经 session，状态机与 GENA 保持同步）。 */
    private fun togglePlayPause(session: CastSession?) {
        if (session == null) return
        val beforeState = session.state
        when (session.state) {
            TransportState.PLAYING -> {
                session.pause()
                chrome.showFeedback(getString(R.string.player_paused))
            }
            TransportState.PAUSED_PLAYBACK, TransportState.STOPPED -> {
                session.play() // STOPPED 时 uri 仍在 → 重播上一条
                chrome.showFeedback(getString(R.string.player_playing))
            }
            TransportState.NO_MEDIA_PRESENT, TransportState.TRANSITIONING -> Unit // 无可操作
        }
        // M12 U13 观测面：暂停/播放键位状态迁移日志（验收脚本 logcat 断言；行为零改动）
        Log.i(TAG, "togglePlayPause: $beforeState -> ${session.state}")
    }

    // ------------------------------------------------------------ 阶梯 seek

    /** 左/右键按下（离散与长按 repeat 统一计数）：累加 pending，不立即 seek。 */
    private fun onSeekKey(forward: Boolean, session: CastSession?) {
        if (session == null) return
        if (session.isLive) {
            chrome.showFeedback(getString(R.string.player_live)) // 直播流 seek 忽略（domain 契约）
            return
        }
        if (!seekActive) {
            seekActive = true
            seekPresses = 0
            seekPendingMs = 0
            seekBasePositionMs = seekLatch.basePositionOr(
                session.positionMs(),
                android.os.SystemClock.uptimeMillis(),
            ) // burst 起点位置，KEY_UP 时按此基准提交（锁定窗口内沿用目标防回跳）
            seekLatch.clear()
        }
        seekPresses++
        val stepMs = seekStepMs(seekPresses)
        seekPendingMs += if (forward) stepMs else -stepMs
        val target = (seekBasePositionMs + seekPendingMs).coerceAtLeast(0)
        // pill 反馈：动作+累计秒数 · 预览目标时间；进度条同步画预览游标
        val pendingSec = (kotlin.math.abs(seekPendingMs) / 1000).toInt()
        val actionText = if (forward) getString(R.string.osd_forward, pendingSec)
        else getString(R.string.osd_rewind, pendingSec)
        chrome.showFeedback("$actionText · ${formatHms(target)}")
        runTick()
    }

    /**
     * 阶梯步长（spec §4.2 定稿）：0-5 次按 10s、6-15 次 30s、16-30 次 60s、
     * 31-60 次 120s、>60 次 300s（pressIndex 为 1 起的累计按键次数）。
     */
    private fun seekStepMs(pressIndex: Int): Long = when {
        pressIndex <= 5 -> 10_000L
        pressIndex <= 15 -> 30_000L
        pressIndex <= 30 -> 60_000L
        pressIndex <= 60 -> 120_000L
        else -> 300_000L
    }

    /** KEY_UP：一次性提交 `session.seekTo(burst 起点位置 + pending)`（基准点不随播放前进漂移）。 */
    private fun commitSeek() {
        if (!seekActive) return
        seekActive = false
        val pending = seekPendingMs
        seekPendingMs = 0
        val session = dlnaSession ?: return
        val target = (seekBasePositionMs + pending).coerceAtLeast(0)
        // M12 U13 观测面：seek burst 提交日志（行为零改动）
        Log.i(TAG, "commitSeek: target=${target}ms pending=${pending}ms")
        seekLatch.commit(target, android.os.SystemClock.uptimeMillis())
        session.seekTo(target) // 直播/越界由 domain 收口
        runTick()
    }

    // ------------------------------------------------------------ 倍速

    /**
     * 倍速步进（M12 §4.7）：up=升一档 / down=降一档（八档，到顶/到底停留不循环）。
     * compat 后端（`compatActive()`）不支持倍速：不改 session、不投影徽标，只弹反馈
     * pill「当前播放模式不支持倍速」；非 compat 时经 session 下发（不触碰 sender 的
     * Play(Speed=1) 路径）+ 反馈「倍速 Xx」+ OSD 倍速徽标由 renderOsd 同步。
     */
    private fun adjustSpeed(up: Boolean) {
        val port = CastBus.playerPort as? ExoPlayerPort
        if (port?.compatActive() == true) {
            Log.i(TAG, "adjustSpeed: unsupported (compat active)")
            chrome.showFeedback(getString(R.string.player_speed_unsupported))
            return
        }
        val session = dlnaSession ?: return
        val prev = session.playbackSpeed
        val next = if (up) SpeedSteps.up(prev) else SpeedSteps.down(prev)
        // M12 U13 观测面：倍速步进日志（行为零改动）
        Log.i(TAG, "adjustSpeed: $prev -> $next (up=$up)")
        session.setPlaybackSpeed(next)
        chrome.showFeedback(getString(R.string.osd_speed, SpeedSteps.label(next)))
    }

    // ------------------------------------------------------------ 续播 toast + BACK 从头 5s 窗（W5 T4）

    /**
     * 续播 toast+5s 窗开启（onCreate/onNewIntent 双触点——singleTask 复用路径播放中
     * 换源重播时 onResume 不再执行，触发点必须在 intent 刷新处，两处紧跟其后）：
     * resumeFromMs>0→续播卡片显示「已从 mm:ss 继续」（%s=
     * [PlayRecordPolicy.formatPosition]，domain 纯函数——展示格式策略归 Policy 的
     * 取舍披露见彼处 KDoc；W3 T2 起卡片标题承载本快照，小字「BACK 从头播放 · 5 秒后
     * 消失」由渲染面补齐）并开 5s 窗；resumeFromMs=0（首播/投屏/RTSP/DLNA 路径）
     * 早退零改动。
     *
     * **形态钉面披露：复用既有 feedback 通道不另起系统 Toast**（showFeedback 超时 2s
     * （FEEDBACK_MS）与 5s 窗不一致，故不走 showFeedback，直接写
     * feedbackText/feedbackUntilUptimeMs=+5s + 独立计时 [resumeWindowRunnable] 关窗）
     * ——机制自 W5 T4 起未变；渲染面 W3 T2 换装：原「复用中央 OSD pill」改为右上角
     * 卡片（runTick 据快照 feedbackText==resumeToastText 路由，窗状态机零触碰）。
     *
     * **W3 T2 单行文案键平移披露**：下方 text 构建由 player_resume_toast（「已从 x
     * 继续 · BACK 从头播放」合并键）换为 m3_player_resume_title（「已从 x 继续」）
     * ——仅 toast 视觉文案拆分（BACK 提示移入卡片小字键），调度逻辑（开窗/计时/
     * 快照写读）零变更；原键随拆分退役（两语言文件死键删除，零引用核对在案）。
     * pill 文本被窗内后到按键反馈（seek/倍速等）接管时 toast 视觉提前消失，但
     * **窗口独立计时不受影响**——BACK 拦截只看 [resumeWindowOpen]，5s 内 BACK 恒
     * =从头，与 pill 当前内容解耦（状态机披露口径）。
     *
     * **BACK 窗状态机**（设计 §3.6「toast 期间（5s 内）BACK=从头播放，从头后再次
     * BACK=停止返回来源页」）：
     * - S0 进页（resumeFromMs>0）→ S1 开窗（toast+5s 计时）；
     * - S1 窗内 BACK → seekTo(0)+关窗+「从头播放」反馈（onKeyDown BACK 分支前置
     *   拦截），入 S2；S2 再 BACK=窗已关走既有停止分支返回来源页（零新代码）；
     * - S1 计时到点（[resumeWindowRunnable]）→ 关窗+撤 toast，入 S2 同上；
     * - 面板态 BACK 优先级不变（M2 §4.5「BACK=关面板」先行拦截，窗保持开放，面板
     *   关闭后的下一次 BACK 才触发从头）；
     * - onPause 不关窗（时间闸语义：HOME 后 5s 内回前台 BACK 仍=从头，窗外自然
     *   失效——主线程 Handler 计时与 Activity 前后台解耦，披露口径）；
     * - onDestroy removeCallbacks 防泄漏（具名 runnable 清单第五个，见 onDestroy 注）；
     * - recreate 型销毁（配置变更）intent 存活→重建后重新开窗（TV 固定横屏几乎
     *   不可达，披露口径）。
     */
    private fun maybeResumeToast() {
        if (resumeFromMs <= 0) return
        resumeWindowOpen = true
        // T7 E2E 观测面（判别词钉面）：续播窗开=自动续播已生效的可断言 logcat 行
        // （resumeFromMs>0 才到此处——首播/投屏/DLNA 从头路径零输出零改动；formatPosition
        // 消费与 strings 零涉——观测面红线口径：断言吃本行不吃面板状态）
        Log.i(TAG, "resume window: from=${resumeFromMs}ms")
        // W3 T2 文案键平移（唯一触点，见上 KDoc 披露）：卡片标题快照；调度逻辑零变更
        val time = PlayRecordPolicy.formatPosition(resumeFromMs)
        val text = getString(R.string.m3_player_resume_title, time)
        mainHandler.removeCallbacks(resumeWindowRunnable)
        mainHandler.postDelayed(resumeWindowRunnable, RESUME_WINDOW_MS)
        chrome.resumeToastHighlight = time
        chrome.showResumeToast(text)
    }

    /** 5s 计时到点关窗（[maybeResumeToast] 开窗的唯一计时出口）。 */
    private val resumeWindowRunnable = Runnable { closeResumeWindow() }

    /**
     * 续播窗关闭（计时到点/窗内 BACK 双入口）：关闸+撤计时；续播卡片仍显示本 toast
     * （窗内无后到反馈接管）则经 runTick 重算撤卡片（回落状态说明或隐藏），后到反馈
     * 已接管（feedbackText≠本 toast）则不动它。窗逻辑 W5 T4 起零变更（W3 T2 只换
     * 渲染面——回收判别 feedbackText==resumeToastText 原式沿用，已随 PlayerChrome 迁入）。
     */
    private fun closeResumeWindow() {
        resumeWindowOpen = false
        mainHandler.removeCallbacks(resumeWindowRunnable)
        chrome.hideResumeToast()
    }

    // ------------------------------------------------------------ 字幕预加载（W4 T4，§3.4）

    /**
     * 进程槽位消费入口（onCreate/onNewIntent 双触点）：取走 [pendingSubtitleLoad]
     * （消费即清——防复用陈旧上下文），必要时启动缓存清扫，然后后台线程装载字幕。
     *
     * **预加载机制选择（披露，计划钉面「先无字幕起播不阻塞，load 完成后挂载」）**：
     * NetworkActivity 播放入口**先 startLanPlayback 零字幕起播**（交接面零 IO、起播
     * 零等待），本方法随后在 daemon 线程跑 [SubtitleLoader.loadWithAttempt]，完成后：
     * - specs 非空 → `port.attachSubtitles(specs)`（**MediaItem 替换挂载**——ExoPlayerPort
     *   KDoc 披露：外挂轨必须先在 MediaItem 声明（SubtitleConfiguration），TrackSelection
     *   Parameters 只能选既有轨不能挂轨，故非参数路径；setMediaSource 两参（source,
     *   startPositionMs）保位不重头=播放不中断（T4 fix r2 ②M-1 措辞订正）；挂载后
     *   M1 ae4b72f 的 zho 偏好自然选中中文轨，零额外代码）；
     * - 全失败（attempted>0 且 specs 空）→ OSD 提示条「字幕加载失败」（§3.4 不静默）；
     * - 无候选（attempted=0）/部分失败 → 静默（Loader 逐候选日志口径，计划钉面）。
     * 不走「Loader 回调后 setUri」形态——setUri 重播从头起播，违反播放不中断语义。
     *
     * **会话顶替守卫**：回调回主线程后校验 `CastBus.session?.uri == playUri`——装载
     * 期间被新投屏顶替（单播放器栈同入口换源）则晚到结果整体丢弃（挂载/提示都不做，
     * 日志披露）。
     *
     * 线程惯例：daemon Thread「每请求一线程」（浏览器方法禁入 LanIoExecutor 池——
     * 嵌套提交自锁，NetworkActivity 类 KDoc 同款纪律；强制输入②的后台线程落点即此，
     * 不取 ioExecutor 选项的原因在此）。
     */
    private fun maybeSubtitleInit() {
        // 清扫标志先于槽位早退（T4 fix r1 ①I-1）：RTSP/投屏路径 pendingSubtitleLoad
        // 为空即早退——标志对所有来源消费（同进程只清一次）。
        // 口径收敛（T4 fix r2 ②M-3）：清扫执行体仅随字幕装载线程运行（ctx==null 早退
        // 路径消费标志但无清扫执行）——非「全来源首开必清扫」；残留后果由四层兜底封死
        // （content 寻址复用合法+put 长度自愈 T3 ②M-1+LRU 20MB+onDestroy 无条件
        // evictAll），零功能影响。
        val needSweep = !startupCacheSwept
        startupCacheSwept = true
        val ctx = pendingSubtitleLoad ?: return
        pendingSubtitleLoad = null
        lastSubtitleContext = ctx
        startSubtitleLoad(ctx, needSweep)
    }

    /** 抽屉「重新加载字幕」入口（ux 修复包 T10）：重新执行字幕装载并保持 T5 样式。 */
    internal fun reloadSubtitles() {
        val ctx = lastSubtitleContext ?: run {
            Log.i(TAG, "重新加载字幕：当前源无外挂字幕上下文")
            return
        }
        Log.i(TAG, "reload subtitles triggered: video=${ctx.videoName}")
        startSubtitleLoad(ctx, needSweep = false)
    }

    private fun startSubtitleLoad(ctx: SubtitleLoadContext, needSweep: Boolean) {
        val gen = ++subtitleGen
        Thread({
            // ③启动清理决策（披露）：M1 无自定义 Application（manifest application 无
            // android:name）——**惰性首开清扫**落点=首次字幕装载线程内（与装载串行，
            // evictAll → load，零竞态）。不取候选 Application 子类（最小侵入：manifest
            // 零改动）。evictAll 语义同 onDestroy 口径：缓存=单次会话工作集，跨进程
            // 残留全清。
            if (needSweep) {
                runCatching { subtitleCache.evictAll() }
                    .onFailure { Log.i(TAG, "启动缓存清扫失败（尽力而为）：${it.message}") }
            }
            val outcome = try {
                subtitleLoader.loadWithAttempt(
                    ctx.cfg,
                    ctx.dirEntries,
                    ctx.videoName,
                    ctx.currentPath,
                    ctx.browser,
                    isCancelled = { destroyed || gen != subtitleGen },
                )
            } catch (e: Exception) {
                // Loader 失败契约=不抛；此处兜底防御（后台线程崩溃防线）
                Log.i(TAG, "字幕装载异常（按全失败处理）：${e.message}")
                emptyList<SubtitleSpec>() to 1
            }
            runOnUiThread {
                if (destroyed || gen != subtitleGen) return@runOnUiThread
                onSubtitlePreloadDone(ctx, outcome.first, outcome.second)
            }
        }, "lan-sub-load").apply {
            isDaemon = true
            start()
        }
    }

    /** 主线程收尾（挂载/OSD 提示），见 [maybeSubtitleInit] 机制披露。 */
    private fun onSubtitlePreloadDone(ctx: SubtitleLoadContext, specs: List<SubtitleSpec>, attempted: Int) {
        if (dlnaSession?.uri != ctx.playUri) {
            Log.i(TAG, "字幕预加载结果丢弃：会话源已变更（顶替/停止）")
            return
        }
        when {
            specs.isNotEmpty() -> {
                // 分区判别快照先于 attach 写入（attach 触发 onTracksChanged→面板重建时
                // 即可读；判别锚=挂载语言清单，缺陷 B fix——Format.id 前缀不传播见字段 KDoc）
                trackSections.recordAttachedSubtitles(ctx.playUri, specs.map { it.language })
                (CastBus.playerPort as? ExoPlayerPort)?.attachSubtitles(specs)
                // T10：重装字幕后显式同步 T5 样式（subtitleTextSp / subtitleColorIndex）
                applySubtitleStyle()
            }
            attempted > 0 -> {
                // §3.4 失败路径「不静默」：全失败才提示；播放不中断实证=本分支不触碰
                // session/player（仅 OSD pill）
                Log.i(TAG, "字幕全失败（attempted=$attempted）→OSD 提示条")
                chrome.showFeedback(getString(R.string.subtitle_load_failed))
            }
            else -> Log.i(TAG, "无匹配字幕候选（静默——正常态）")
        }
    }

    // ------------------------------------------------------------ 左侧抽屉菜单（M12 §4.7）

    /** 当前播放 URI（会话 uri 为准，缺省回落浏览起播 extra）。 */
    private fun currentPlayUri(): String? =
        dlnaSession?.uri ?: intent?.getStringExtra(M3BrowseActivity.EXTRA_PLAY_URI)

    /** 播放列表分区数据：仅浏览来源且队列包含当前 URI 时返回 (items, currentIndex)，否则 null。 */
    private fun playlistState(): Pair<List<QueueItem>, Int>? {
        if (intent?.getStringExtra(EXTRA_SOURCE) != SOURCE_BROWSE) return null
        val items = pendingPlayQueue?.items ?: return null
        val uri = currentPlayUri() ?: return null
        val index = items.indexOfFirst { it.uri == uri }
        if (index < 0) return null
        return items to index
    }

    /** 打开 VOD 播放列表二级子菜单（ux 修复包 T9，spec §3.4.3）。 */
    private fun openPlaylistOverlay() {
        if (!::playlistOverlay.isInitialized || playlistOverlay.isShowing()) return
        val (items, idx) = playlistState() ?: return
        tracksDirtyWhilePlaylistOpen = false
        val shouldHideDrawer = playlistOverlay.replacesDrawerNow()
        playlistOverlay.show(items, items[idx].uri)
        if (shouldHideDrawer && playlistOverlay.isShowing()) {
            drawer.hostView.visibility = View.INVISIBLE
        }
    }

    /** 轨变更回调收口（R1 I8 接线点② + R2-P3-7 补偿标记）：子菜单显示时不重建不抢焦。 */
    internal fun onTracksChangedWhileUiOpen() {
        if (::playlistOverlay.isInitialized && playlistOverlay.isShowing()) {
            tracksDirtyWhilePlaylistOpen = true
            return
        }
        if (drawer.panelOpen) rebuildPanelRowsAndFocus()
    }

    /** VOD 播放列表子菜单关闭回主抽屉：脏轨补偿重建一次，并恢复焦点到入口行。 */
    internal fun onPlaylistOverlayClosed() {
        if (drawer.hostView.visibility == View.INVISIBLE) {
            drawer.hostView.visibility = if (drawer.panelOpen) View.VISIBLE else View.GONE
        }
        if (!drawer.panelOpen) return
        if (tracksDirtyWhilePlaylistOpen) {
            tracksDirtyWhilePlaylistOpen = false
            restorePlaylistEntryFocus = true
            rebuildPanelRowsAndFocus()
        } else {
            drawer.restoreFocusToRow(playlistEntryRow)
        }
    }

    /**
     * 单点错误判定（M12 §4.7）：compat 后端接管时仅看 `compatErrorMessage()`（忽略 Exo
     * 停播前遗留的 `playerError`）；非 compat 时 `playerError` 或 `compatErrorMessage`
     * 任一非空即错误。`openDrawer` 打开条件、`closeDrawer` 收尾与 `renderOsd` 错误分支共用。
     *
     * A3a.6（spec §2.3/§3.4）：LIVE 与 VOD 守卫彻底分离——LIVE 仅由直播控制器 `Failed`
     * 状态决定（不读旧 `playerError`/`compatErr`；waiting 期 false，由 [isLiveWaiting] 前置）。
     */
    private fun hasPlaybackError(): Boolean {
        if (isLiveWaiting()) return false
        if (playerMode == PlayerMode.LIVE) {
            return liveHasPlaybackError(livePack?.controller?.state)
        }
        val port = CastBus.playerPort as? ExoPlayerPort
        val compatErr = port?.compatErrorMessage()
        return if (port?.compatActive() == true) {
            compatErr != null
        } else {
            binding.playerForUi()?.playerError != null || compatErr != null
        }
    }

    /**
     * 打开左侧抽屉（M12 §4.7）：无播放器/已有抽屉/播放错误时不开；置开→重建行→隐藏
     * OSD/浮层→滑入（220ms decelerate）→ post 落焦（播放列表分区存在→当前播放项并
     * 居中滚动；否则首个可操作行）。
     *
     * A3a.6（spec D7/§3.4）：LIVE `Failed` 允许打开抽屉（抽屉优先于错误面，仅以
     * `playerForUi()!=null` 为前置；等待期忽略）——错误拦截仅 VOD。
     */
    private fun openDrawer() {
        if (drawer.panelOpen) return
        if (isLiveWaiting()) return
        if (binding.playerForUi() == null) return
        if (!allowsDrawerOpenIgnoringLiveError(playerMode, hasPlaybackError())) return
        tracksDirtyWhilePlaylistOpen = false
        restorePlaylistEntryFocus = false
        epgWindowStart = -1
        epgPendingFocusIndex = null
        val session = dlnaSession
        chrome.hideOsd()
        chrome.hideTransientOverlays()
        drawer.open(drawerTitleText(session), null, drawerSpeedBadgeText(session)) { content ->
            buildPanelRows(content)
        }
        if (::chrome.isInitialized) chrome.syncErrorFocusability()
        // M12 U14/U22 观测面：抽屉几何/播放列表位置日志（行为零改动）；w 读数随 T2
        // 抽屉宽语义同步走 FormFactors（观测=实际抽屉宽；屏高读数保留——观测日志非布局计算）
        val width = io.easebeam.app.ui.drawerWidthPx(resources)
        playlistState()?.let { (items, idx) ->
            Log.i(TAG, "drawer open: w=${width} h=${resources.displayMetrics.heightPixels} " +
                "playlist=${idx + 1}/${items.size} rowH=${resources.getDimensionPixelSize(R.dimen.m3_panel_row_height)}")
        } ?: Log.i(TAG, "drawer open: w=${width} h=${resources.displayMetrics.heightPixels} playlist=-")
    }

    /**
     * 关闭左侧抽屉（M12 §4.7）：入口立即 `panelOpen=false`（幂等：已关/动画中重复
     * 调用 no-op，快速重开由 `!panelOpen` 守卫防旧 endAction 清空）；滑出 160ms
     * decelerate 后 GONE 并清行；无错误时恢复 OSD。减少动画=瞬时显隐。
     * 实现见 [PlayerDrawer.closeDrawer]（本方法仅清理 Activity 的播放列表焦点状态）。
     */
    private fun closeDrawer() {
        if (::playlistOverlay.isInitialized && playlistOverlay.isShowing()) {
            playlistOverlay.close(notifyClosed = false)
        }
        if (drawer.hostView.visibility == View.INVISIBLE) {
            drawer.hostView.visibility = if (drawer.panelOpen) View.VISIBLE else View.GONE
        }
        if (!drawer.panelOpen) return
        playlistEntryRow = null
        tracksDirtyWhilePlaylistOpen = false
        restorePlaylistEntryFocus = false
        drawer.closeDrawer()
        if (::chrome.isInitialized) chrome.syncErrorFocusability()
    }

    /**
     * 覆盖层频道列 OK（A4.1，spec D7「频道列：切换该频道并关闭覆盖层」）：关闭由覆盖层
     * 自身先行（[LiveChannelOverlay.hide]→[onOverlayClosed] 恢复编排），此处只按用户选中
     * 语义换台（世代 token 只认最新；Loading「正在换台…」由 300ms 防闪任务承接）。
     */
    private fun onOverlayChannelSelected(channelKey: String) {
        val controller = livePack?.controller ?: return
        controller.selectChannel(channelKey, SelectReason.USER)
    }

    /**
     * 覆盖层 EPG 列可回看行 OK（B.2，spec D7「已结束且可回看节目→回看」）：三态分派在
     * 覆盖层（[LiveEpgListModel.okAction]），此处只承接 SELECT_CATCHUP——与抽屉节目单
     * 同经 `selectCatchup`（世代/上下文同路径，spec 规则 11）。
     */
    private fun onOverlayCatchupSelected(program: EpgProgram) {
        livePack?.controller?.selectCatchup(program)
    }

    /** EPG 日期分隔行标签（G6：全部经 strings.xml 解析注入 [LiveEpgListModel.DateLabels]）。 */
    private fun liveEpgDateLabels(): LiveEpgListModel.DateLabels = LiveEpgListModel.DateLabels(
        today = getString(R.string.live_epg_day_today),
        tomorrow = getString(R.string.live_epg_day_tomorrow),
        yesterday = getString(R.string.m3_time_yesterday),
        other = { _, month, day, dayOfWeek ->
            getString(
                R.string.live_epg_day_date_weekday,
                month, day, liveEpgWeekdayName(dayOfWeek),
            )
        },
    )

    /** 星期名（Calendar.DAY_OF_WEEK：1=周日..7=周六 → live_epg_weekday_* 资源值）。 */
    private fun liveEpgWeekdayName(dayOfWeek: Int): String {
        val resId = when (dayOfWeek) {
            Calendar.SUNDAY -> R.string.live_epg_weekday_sun
            Calendar.MONDAY -> R.string.live_epg_weekday_mon
            Calendar.TUESDAY -> R.string.live_epg_weekday_tue
            Calendar.WEDNESDAY -> R.string.live_epg_weekday_wed
            Calendar.THURSDAY -> R.string.live_epg_weekday_thu
            Calendar.FRIDAY -> R.string.live_epg_weekday_fri
            Calendar.SATURDAY -> R.string.live_epg_weekday_sat
            else -> return ""
        }
        return getString(resId)
    }

    /**
     * 覆盖层关闭收尾（BACK/MENU/选中换台/Failed 强制关闭共用）：无播放错误时恢复 OSD
     * （M12 抽屉 onClosed 同款错误门；错误面由 LiveModePack 错误态承接——spec §3.3
     * 「Failed 强制关闭覆盖层并显示错误面」）。M-3（复审）：重排 LIVE 3s 自动隐藏
     * （与 §3.4 口径一致，不走 chrome.showOsd 默认 5s；PlayerActivity 处不可 JVM 测，
     * 归 A4.2 L-A4-1 走查）。
     */
    private fun onOverlayClosed() {
        if (::chrome.isInitialized) chrome.syncErrorFocusability()
        if (!hasPlaybackError()) {
            chrome.showOsd()
            chrome.scheduleOsdHide(LiveModePack.LIVE_HUD_AUTO_HIDE_MS)
            Log.i(TAG, "osd restored")
        }
    }

    /** 重建抽屉行并保持落焦（轨道切换/轨变化/窗口平移共用）。 */
    private fun rebuildPanelRowsAndFocus() {
        rebuildInterceptorForTest?.let {
            it()
            return
        }
        if (!drawer.panelOpen) return
        if (binding.playerForUi() == null) return
        updateDrawerHeader(dlnaSession)
        drawer.rebuildRows { content -> buildPanelRows(content) }
    }

    /** 抽屉 header 同步：当前片名（BodyM 单行省略）+ 倍速徽标（仅非 compat 且≠1.0）。 */
    private fun updateDrawerHeader(session: CastSession?) {
        if (!::drawer.isInitialized) return
        drawer.updateHeader(drawerTitleText(session), null, drawerSpeedBadgeText(session))
    }

    /** 抽屉 header 片名口径：会话 title 优先，缺省回落浏览起播 extra。 */
    private fun drawerTitleText(session: CastSession?): String =
        session?.title?.takeIf { it.isNotBlank() }
            ?: intent?.getStringExtra(M3BrowseActivity.EXTRA_PLAY_TITLE).orEmpty()

    /** 抽屉 header 倍速徽标口径：仅 !compatActive() && speed≠1.0 显示 `1.5×`。 */
    private fun drawerSpeedBadgeText(session: CastSession?): String? {
        val port = CastBus.playerPort as? ExoPlayerPort
        val speed = session?.playbackSpeed ?: 1f
        val show = port?.compatActive() != true && speed != 1f
        return if (show) "${SpeedSteps.label(speed)}×" else null
    }

    /**
     * 重建抽屉行（openDrawer/OK 切换/轨变化/窗口平移时）：LIVE=直播分区（A4.2
     * [buildLivePanelRows]）；VOD 内容顺序（ux 修复包 T9，spec §3.4.1）=
     * 字幕容器 → 音轨容器 → 播放列表入口行（仅浏览来源且队列含当前 URI）。
     */
    internal fun buildPanelRows(content: LinearLayout) {
        if (playerMode == PlayerMode.LIVE) {
            buildLivePanelRows(content)
            return
        }
        // ---- 字幕容器（关闭字幕 + 外挂/内嵌字幕轨 + 调节行）----
        trackSections.appendSubtitleSection(content, includeExternal = true)
        // ---- 音轨容器 ----
        trackSections.appendAudioSection(content)
        // ---- 播放列表入口行（仅目录浏览 + 队列含当前 URI；OK/RIGHT 弹二级子菜单）----
        val playlist = playlistState()
        if (playlist != null) {
            val (items, currentIdx) = playlist
            val countText = PlaylistDock.label(currentIdx, items.size)
            val entryContainer = drawer.sectionContainer(
                topMarginDp = PlayerDrawer.PANEL_CONTAINER_GAP_DP,
                bottomMarginDp = 0,
            )
            val entryRow = drawer.playlistEntryRow(
                label = getString(R.string.m3_player_drawer_playlist_entry),
                countText = countText,
                onClick = { openPlaylistOverlay() },
            )
            entryContainer.addView(entryRow)
            content.addView(entryContainer)
            playlistEntryRow = entryRow
            if (restorePlaylistEntryFocus) {
                restorePlaylistEntryFocus = false
                drawer.markPendingFocusRow(entryRow)
            }
        } else {
            playlistEntryRow = null
            restorePlaylistEntryFocus = false
        }
    }

    /**
     * 抽屉直播分区（A4.2，L-A3-9，spec §3.4）：分区顺序 = 频道信息（`[频道号] 频道名` /
     * 分组）→ 线路（`线路 x/y`、线路名、失败「×」标记；行选中=`LiveModePack.onDrawerLineSelected`
     * 切线（失败线亦可强制重试）并关抽屉）→ 字幕（无外挂入口）→ 音轨；无播放列表分区
     * （VOD 专属）；节目单分区属 MVP-B（A4 无 EPG 不显示）；
     * 回看态无线路分区（模型面承接）。行样式/焦点锁/居中滚动沿 [PlayerDrawer] 阶段 0；
     * 错误态 Failed 可开抽屉切线（openDrawer 错误拦截仅 VOD，A3a.6）。数据全部来自
     * [LiveModePack.liveDrawerModel] 内存快照（模型面 JVM 可测）。
     */
    internal fun buildLivePanelRows(content: LinearLayout) {
        val pack = livePack
        val pendingEpgFocus = epgPendingFocusIndex
        epgPendingFocusIndex = null
        val model = pack?.liveDrawerModel()
        // M-3（A4.2 复审）：EMPTY 防御模型（无控制器/Idle/Exited）无分区内容——早返回，
        // 不渲染空「频道信息」分区头（字幕/音轨分区仍按播放器状态承接）。
        if (model != null && model.hasChannelInfo) {
            // ---- 频道信息分区 ----
            content.addView(drawer.sectionTitle(getString(R.string.live_drawer_section_channel)))
            model.channelTitle?.let { content.addView(drawer.infoLine(it)) }
            model.channelSubtitle?.let { content.addView(drawer.infoLine(it)) }
            // ---- 频道列表入口（Failed 报错页可经 MENU→OK 直达完整频道列表）----
            content.addView(
                drawer.panelRow(
                    text = getString(R.string.live_overlay_title),
                    selected = false,
                    trailingOverride = DRAWER_SUBMENU_ARROW,
                ) {
                    closeDrawer()
                    pack.openChannelOverlay(chrome, overlay)
                },
            )
            // ---- 线路分区（回看态无线路；OK 切换并关抽屉）----
            if (model.hasLineSection) {
                content.addView(drawer.sectionTitle(getString(R.string.live_drawer_section_line)))
                model.lines.forEach { row ->
                    content.addView(drawer.panelRow(row.label, row.selected) {
                        pack.onDrawerLineSelected(row.index)
                        closeDrawer()
                    })
                }
            }
            // ---- 节目单分区（B.2，spec §3.4；与覆盖层 EPG 列共用同一多日数据源/日期分隔行/
            //      三态语义，列表窗口化并默认聚焦当前节目；无 EPG 不显示分区）----
            buildLiveDrawerEpgSection(content, model.epg, pendingEpgFocus)
        }
        // ---- 字幕分区（直播不支持外挂字幕附件：includeExternal=false，无外挂入口）----
        trackSections.appendSubtitleSection(content, includeExternal = false)
        // ---- 音轨分区 ----
        trackSections.appendAudioSection(content)
    }

    /**
     * 抽屉节目单分区渲染（B.2，L-B-4）：数据=[LiveDrawerModel.epg]（[LiveEpgListModel]
     * 同源输出——日期分隔行 infoLine **不可聚焦**、节目行 panelRow 三态 OK）；>200 行
     * 窗口化（[LiveListWindow]）+ 边缘平移（onDrawerEpgRowFocused，播放列表窗口同款）；
     * 默认焦点=分区模型 [LiveDrawerEpgSection.focusIndex]（当前节目）。
     */
    private fun buildLiveDrawerEpgSection(
        content: LinearLayout,
        section: LiveDrawerEpgSection?,
        pendingEpgFocus: Int?,
    ) {
        if (section == null || !section.hasRows) return
        content.addView(drawer.sectionTitle(getString(R.string.live_drawer_section_epg)))
        val total = section.rows.size
        val windowed = total > LiveListWindow.MAX_ROWS
        // 复审 I-1：窗口起点状态化（对齐 playlistRange 同款）——初始按 section.focusIndex
        // 居中，此后保留平移起点（[onDrawerEpgRowFocused] 边缘平移），窗外节目行经平移可达。
        val range = if (windowed) {
            if (epgWindowStart !in 0..(total - LiveListWindow.MAX_ROWS)) {
                epgWindowStart = LiveListWindow.windowStart(section.focusIndex, total)
            }
            val start = epgWindowStart.coerceIn(0, total - LiveListWindow.MAX_ROWS)
            start until (start + LiveListWindow.MAX_ROWS)
        } else {
            epgWindowStart = 0
            0 until total
        }
        // 复审 I-3：焦点 override 仅窗口平移重建（pendingEpgFocus != null）时写入——普通
        // 分区渲染（含轨道切换 onRowsChanged 重建）不写，焦点随重建回落选中行
        // （PlayerDrawer pendingFocusOverride 优先级高于 lastSelectedRow）。
        var pendingRow: View? = null
        for (idx in range) {
            val row = section.rows[idx]
            if (row.isDateHeader) {
                // spec §3.4「日期分隔行」：infoLine 非交互行（不参与焦点）
                content.addView(drawer.infoLine(row.dateLabel.orEmpty()))
                continue
            }
            val program = row.program ?: continue
            val label = buildString {
                append(io.easebeam.app.live.controller.LiveEpgListModel.timeLabel(program))
                append(' ')
                append(program.title)
                if (row.canCatchup) {
                    append(" · ")
                    append(getString(R.string.live_epg_catchup_badge))
                }
            }
            // 右缘状态标三态如实（panelRow 缺省「确认 切换」对非可切换节目行是误导文案）：
            // 可回看→「回看」accent 小标；当前→「● 当前」；其余（未来/灰显）→ 空（无动作标）。
            val trailingOverride = when {
                row.canCatchup -> getString(R.string.live_epg_catchup_badge)
                row.isCurrent -> null
                else -> ""
            }
            val view = drawer.panelRow(
                label,
                selected = row.isCurrent,
                onClick = { onDrawerEpgRowClicked(row) },
                trailingOverride = trailingOverride,
                dimmed = row.isPast && !row.canCatchup,
            )
            if (windowed) {
                view.setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) onDrawerEpgRowFocused(idx, total)
                }
            }
            content.addView(view)
            if (pendingEpgFocus != null && idx == pendingEpgFocus) pendingRow = view
        }
        pendingRow?.let { drawer.markPendingFocusRow(it) }
    }

    /** 抽屉节目单行 OK 三态（spec §3.4 与覆盖层同语义）：可回看→selectCatchup+关抽屉；
     *  已结束不可回看→toast（抽屉保留）；当前/未来→静默忽略（抽屉保留）。 */
    private fun onDrawerEpgRowClicked(row: LiveEpgListModel.EpgRow) {
        val pack = livePack ?: return
        when (io.easebeam.app.live.controller.LiveEpgListModel.okAction(row)) {
            LiveEpgListModel.EpgOkAction.SELECT_CATCHUP -> {
                val program = row.program ?: return
                if (pack.onDrawerCatchupSelected(program)) closeDrawer()
            }
            LiveEpgListModel.EpgOkAction.CATCHUP_UNAVAILABLE -> {
                Toast.makeText(this, R.string.live_error_no_catchup, Toast.LENGTH_SHORT).show()
            }
            LiveEpgListModel.EpgOkAction.IGNORE -> Unit
        }
    }

    /**
     * 抽屉节目单窗口边缘行获焦 → 以该行为中心平移窗口并重建（复审 I-1；播放列表
     * [onPlaylistRowFocused] 同款——[LiveListWindow.shiftWindowOnFocus] 命中边缘才重建，
     * 窗内移动零重建；窗口外行经平移可达，焦点行不丢）。
     */
    private fun onDrawerEpgRowFocused(index: Int, total: Int) {
        if (!drawer.panelOpen || total <= LiveListWindow.MAX_ROWS) return
        if (epgWindowStart !in 0..(total - LiveListWindow.MAX_ROWS)) {
            epgWindowStart = LiveListWindow.windowStart(index, total)
        }
        val nextStart = LiveListWindow.shiftWindowOnFocus(epgWindowStart, index, total) ?: return
        epgWindowStart = nextStart
        epgPendingFocusIndex = index
        rebuildPanelRowsAndFocus()
    }

    // ------------------------------------------------------------ 会话/播放器挂接与刷新

    /**
     * 会话事件的一次性 tick 投递。必须具名：审查 I-2 改精确清队后，匿名 lambda 的
     * post 不在移除清单内——销毁后若仍执行，runTick→binding.ensureSessionListener 会在
     * 会话监听已置空而 CastBus.session 仍存活时把已销毁 Activity 的监听重新挂回
     * （幽灵重挂泄漏 + 僵尸 UI 更新）；具名 + onDestroy 移除后该路径关闭。
     */
    private val tickOnce = Runnable { runTick() }

    private fun resetExternalStopState() {
        externalStopState.set(null)
        scheduledExitStopSeq = 0L
        mainHandler.removeCallbacks(externalStopOnce)
    }

    /** 外部 SOAP Stop（发送端点击退出投屏）的主线程投递；具名以便 onDestroy 精确移除。 */
    private val externalStopOnce = Runnable { onExternalStopReceived() }

    private fun onExternalStopReceived() {
        val st = externalStopState.get() ?: return
        if (destroyed || isFinishing || playerMode != PlayerMode.VOD) {
            Log.i(TAG, "external stop ignored: destroyed=$destroyed finishing=$isFinishing mode=$playerMode")
            externalStopState.compareAndSet(st, null)
            return
        }
        val session = dlnaSession
        if (session == null) {
            externalStopState.compareAndSet(st, null)
            return
        }
        if (st.rev >= 0L && session.playbackRevision != st.rev) {
            Log.i(TAG, "external stop superseded: stopRev=${st.rev} curRev=${session.playbackRevision}")
            externalStopState.compareAndSet(st, null)
            return
        }
        val state = session.state
        if (state == TransportState.NO_MEDIA_PRESENT) {
            externalStopState.compareAndSet(st, null)
            return
        }
        // 注意：CastSession.stopLocked 先 notifyStopListeners 再 player.stopPlayer() + transitionTo(STOPPED)，
        // 主线程此时可能仍看到陈旧 PLAYING/PAUSED_PLAYBACK/TRANSITIONING，绝不能在此丢弃。
        if (state == TransportState.STOPPED && !st.sawStopped) {
            externalStopState.compareAndSet(st, st.copy(sawStopped = true))
        }
        scheduledExitStopSeq = st.seq
        Log.i(TAG, "external stop scheduled: state=$state rev=${session.playbackRevision}")
        scheduleNaturalEndExit()
    }

    // ------------------------------------------------------------ M12 §4.4 自然播完自动连播 / 末项退出

    /**
     * 原地切换到队列某项（M12 §4.4 自动连播 Next 与 §4.7 播放列表选中共用的唯一实现）：
     * 不退出 Activity，零闪烁；`setIntent` 同步最新来源契约（去 EXTRA_RESUME_MS），
     * `resumeFromMs=0` 从头播，关旧续播窗，换记录初稿/字幕上下文并重建会话源。
     * 倍速一致性：切源后保持用户所选的 `session.playbackSpeed` 并重新下发；compat
     * 后端不支持倍速则强制重置 1x（与 OSD/抽屉徽标同步）。
     */
    internal fun switchToQueueItem(item: QueueItem) {
        setIntent(
            Intent(this, PlayerActivity::class.java)
                .putExtra(EXTRA_SOURCE, SOURCE_BROWSE)
                .putExtra(M3BrowseActivity.EXTRA_PLAY_URI, item.uri)
                .putExtra(M3BrowseActivity.EXTRA_PLAY_TITLE, item.title),
        )
        resumeFromMs = 0L
        if (resumeWindowOpen) closeResumeWindow()
        naturalEndHandled = true
        pendingExitToBrowse = false
        PlayRecorder.begin(item.recordDraft)
        pendingSubtitleLoad = item.subtitleContext
        maybeSubtitleInit()
        val session = dlnaSession
        session?.setUri(item.uri, null, item.title, emptyList(), 0)
        if (session != null) {
            val port = CastBus.playerPort as? ExoPlayerPort
            if (port?.compatActive() == true) {
                session.setPlaybackSpeed(1f)
            } else if (session.playbackSpeed != 1f) {
                session.setPlaybackSpeed(session.playbackSpeed)
            }
        }
        chrome.showFeedback(getString(R.string.player_auto_next, item.title))
    }

    /**
     * 自然播放结束处理（主线程，由 binding.ensureNaturalEndedHook 绑定的回调 post 进入）：
     * 首行 `if (destroyed) return`；幂等闸 [naturalEndHandled] 防 Exo/兼容重复回调；
     * 校验 `STOPPED && uri == endedUri`（防 STOPPED→post 间被新源顶替）；
     * - 浏览页有队列：`Next` → 原地连播；`EndOfQueue` → 立即退出回浏览；`NotInQueue` → 延迟退出。
     * - 投屏 / 历史 / 无队列浏览：1.5s 宽限延迟退出（若发送端在宽限期内推下一集则取消退出）。
     */
    internal fun onPlaybackEnded(endedUri: String) {
        if (destroyed) return
        if (naturalEndHandled) return
        if (playerMode == PlayerMode.LIVE) return
        val session = dlnaSession ?: return
        if (session.state != TransportState.STOPPED || session.uri != endedUri) return
        if (intent?.getStringExtra(EXTRA_SOURCE) == SOURCE_BROWSE) {
            val queue = pendingPlayQueue
            if (queue != null) {
                when (val result = queue.nextAfter(endedUri)) {
                    is NextResult.Next -> {
                        switchToQueueItem(result.item)
                        return
                    }
                    NextResult.EndOfQueue -> {
                        naturalEndHandled = true
                        if (!resumed) {
                            pendingExitToBrowse = true
                        } else {
                            performExitToBrowse()
                        }
                        return
                    }
                    NextResult.NotInQueue -> Unit
                }
            }
        }
        naturalEndHandled = true
        scheduleNaturalEndExit()
    }

    private fun scheduleNaturalEndExit() {
        if (naturalEndExitPending) return
        naturalEndExitPending = true
        mainHandler.postDelayed(naturalEndExitRunnable, NATURAL_END_EXIT_DELAY_MS)
    }

    private fun cancelNaturalEndExit() {
        if (!naturalEndExitPending) return
        naturalEndExitPending = false
        mainHandler.removeCallbacks(naturalEndExitRunnable)
    }

    private val naturalEndExitRunnable = Runnable {
        naturalEndExitPending = false
        val exitSeq = scheduledExitStopSeq
        scheduledExitStopSeq = 0L
        val currentExt = externalStopState.get()
        // 仅当 currentExt 属于本次定时退出对应的 seq 时才清空，避免误清更新的在途 Stop
        val wasExternalStop = currentExt != null && exitSeq != 0L && currentExt.seq == exitSeq
        if (wasExternalStop) {
            externalStopState.compareAndSet(currentExt, null)
        }
        if (destroyed || isFinishing || playerMode != PlayerMode.VOD) return@Runnable
        val state = dlnaSession?.state
        if (state != TransportState.STOPPED) {
            Log.i(TAG, "natural end exit skipped: state=$state externalStop=$wasExternalStop")
            return@Runnable
        }
        if (!resumed) {
            pendingExitAfterEnd = true
            return@Runnable
        }
        performExitAfterNaturalEnd()
    }

    private fun performExitAfterNaturalEnd() {
        if (isFinishing || destroyed) return
        pendingPlayQueue = null
        when (intent?.getStringExtra(EXTRA_SOURCE)) {
            SOURCE_BROWSE -> performExitToBrowse()
            SOURCE_HISTORY, SOURCE_RTSP -> {
                startActivity(
                    Intent(this, M3HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
                M3Motion.applyNavTransition(this, isEnter = false)
            }
            else -> {
                Log.i(TAG, "natural end exit: finishing cast player")
                finish()
                M3Motion.applyNavTransition(this, isEnter = false)
            }
        }
    }

    /**
     * 退出回浏览页（M12 §4.4 末项自然播完）：与 BACK 返回路径同形（CLEAR_TOP|SINGLE_TOP
     * 复用浏览页实例 + fade-through 退场），但不调用 session.stop()/记录补写（会话已是
     * STOPPED，记录由 stopPlayer 钩子补过）。清空队列槽位防陈旧。
     */
    private fun performExitToBrowse() {
        if (isFinishing) return
        pendingPlayQueue = null
        startActivity(
            Intent(this, M3BrowseActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
        M3Motion.applyNavTransition(this, isEnter = false)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            runTick()
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    /** 单一事实源：每 500ms 与每个事件（状态变化/按键/READY）都走这里收敛 UI。 */
    private fun runTick() {
        if (destroyed || isFinishing) return
        // WaitingService（A3a.5）：等待服务装配期间不渲染/不调度/idle-exit
        if (isLiveWaiting()) return
        binding.ensureSessionListener()
        binding.ensureCompatHost()
        binding.ensureFreezeHost() // A3a.6a：服务重装配换 port 实例后随 tick 收敛注入
        binding.ensureNaturalEndedHook(naturalEndedCallback)
        val session = dlnaSession
        val player = binding.playerForUi()
        val state = session?.state

        // M12 §4.4：观察到 TRANSITIONING/PLAYING=新源开始或快轨已起播 → 幂等闸/待退出标志复位；
        // 外部 Stop 竞态保护：notifyStopListeners 早于 transitionTo(STOPPED) 到达主线程，
        // 同一 playbackRevision 且尚未观测到 STOPPED 时的陈旧 PLAYING/TRANSITIONING 不得取消退页。
        // compat 后端不支持倍速，强制 session 与 UI 徽标同步回 1x
        var ext = externalStopState.get()
        if (ext != null && state == TransportState.STOPPED && !ext.sawStopped) {
            val updated = ext.copy(sawStopped = true)
            if (externalStopState.compareAndSet(ext, updated)) ext = updated
        }
        val supersededByNewMedia = ext == null ||
            (session != null && ext.rev >= 0L && session.playbackRevision != ext.rev) ||
            (state == TransportState.TRANSITIONING && ext.sawStopped) ||
            (state == TransportState.PLAYING && ext.sawStopped)
        if ((state == TransportState.TRANSITIONING || state == TransportState.PLAYING) && supersededByNewMedia) {
            if (ext != null) {
                Log.i(
                    TAG,
                    "external stop cancelled: state=$state stopRev=${ext.rev} curRev=${session.playbackRevision} sawStopped=${ext.sawStopped}",
                )
                externalStopState.compareAndSet(ext, null)
                scheduledExitStopSeq = 0L
            }
            pendingExitToBrowse = false
            pendingExitAfterEnd = false
            cancelNaturalEndExit()
            naturalEndHandled = false
        }
        if (session != null && state != TransportState.NO_MEDIA_PRESENT) {
            val port = CastBus.playerPort as? ExoPlayerPort
            if (port?.compatActive() == true && session.playbackSpeed != 1f) {
                session.setPlaybackSpeed(1f)
            }
        }

        val noMedia = player == null || state == TransportState.NO_MEDIA_PRESENT
        if (noMedia) {
            // LIVE 禁用 1.5s idle-exit（spec §2.3/D5.1）：快照慢 IO/等待期间不得退出。
            if (playerMode == PlayerMode.VOD) scheduleIdleExit() else cancelIdleExit()
        } else {
            cancelIdleExit()
            binding.attachSurfaceFromBus() // 正常路径 + surface 守卫重挂点
        }
        renderOsd(session, player)
    }

    /**
     * 无媒体延迟退出（切源连发 SetAVTransportURI 保护）：等待 1.5s 再 finish；
     * 退出前复查——期间已有播放器/媒体则留下继续播，否则退出（主页/系统桌面兜底）。
     */
    private fun scheduleIdleExit() {
        if (!allowsIdleExit(playerMode)) return
        if (idleExitPending) return
        idleExitPending = true
        mainHandler.postDelayed(idleExitRunnable, IDLE_EXIT_DELAY_MS)
    }

    private fun cancelIdleExit() {
        if (!idleExitPending) return
        idleExitPending = false
        mainHandler.removeCallbacks(idleExitRunnable)
    }

    private val idleExitRunnable = Runnable {
        idleExitPending = false
        if (!allowsIdleExit(playerMode)) return@Runnable
        val player = binding.playerForUi()
        val state = dlnaSession?.state
        if (player == null || state == TransportState.NO_MEDIA_PRESENT) {
            Log.i(TAG, "idle exit: no media after grace period")
            finish()
            M3Motion.applyNavTransition(this, isEnter = false) // 退出侧挂接（idle 退场 fade-through）
        } else {
            binding.attachSurfaceFromBus()
            runTick()
        }
    }

    // ------------------------------------------------------------ OSD 渲染

    private fun renderOsd(session: CastSession?, player: Player?) {
        if (isLiveWaiting()) return
        // D3/§3.4（A3a.6）：LIVE 渲染唯一入口委托 `LiveModePack.renderLiveOsd`——不读取
        // `player?.playerError`/`compatErr`、不走 `panelOpen && hasError → closeDrawer`/
        // showErrorView/showPill 任何 VOD 分支（waiting 已在入口早退；错误面由直播状态机
        // 输出）。VOD 路径零变化。
        if (playerMode == PlayerMode.LIVE) {
            val pack = livePack
            if (pack != null) {
                pack.renderLiveOsd(chrome, session, pack.controller?.state ?: LivePlaybackState.Idle, overlay)
                appliedLiveRender = true
            }
            return
        }
        // A3a.6 复审 I-1：live→vod 翻转（外部接管/非 live onNewIntent）后首拍一次性恢复
        // 共享外壳默认面（直播副标 GONE/进度行 VISIBLE/VOD 键位行）——先于下方 VOD setter
        // （setTopText/setProgressVisible 仅细化标题与条内显隐，与本恢复无冲突）；复位标志后
        // 后续 VOD 渲染零触碰（不每 tick 重复重置）。
        if (restoreVodChromeDefaults(appliedLiveRender, chrome, vodKeyHintItems())) {
            appliedLiveRender = false
        }
        val state = session?.state
        val currentUri = session?.uri
        if (currentUri != lastRenderedUri) {
            lastRenderedUri = currentUri
            seekLatch.clear()
        }
        // 顶部标题栏：设备名 + 媒体标题（改名后 500ms 内自动跟随）
        chrome.setTopText(session?.title ?: "", prefs.deviceName)

        // 底部进度：直播显示"直播"，无媒体显示 --:--
        val live = session?.isLive == true
        val durationMs = session?.durationMs() ?: -1L
        val rawPositionMs = session?.positionMs() ?: 0L
        val positionMs = if (live || seekActive) {
            rawPositionMs
        } else {
            seekLatch.resolveDisplayPosition(rawPositionMs, android.os.SystemClock.uptimeMillis())
        }
        if (live) {
            chrome.setTotalTime(getString(R.string.player_live))
            chrome.setProgressVisible(false)
        } else {
            chrome.setTotalTime(if (durationMs > 0) formatHms(durationMs) else getString(R.string.time_unknown))
            chrome.setProgressVisible(true)
            chrome.setProgressFraction(
                if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
            )
        }
        chrome.setProgressPreview(if (seekActive && durationMs > 0) {
            ((seekBasePositionMs + seekPendingMs).coerceAtLeast(0).toFloat() / durationMs).coerceIn(0f, 1f)
        } else {
            -1f
        })
        chrome.setCurrentTime(
            formatHms(if (seekActive) (seekBasePositionMs + seekPendingMs).coerceAtLeast(0) else positionMs),
        )
        chrome.invalidateProgress()
        updateAudioOnlyCard(session, player, live)

        // 显示面收敛链（W3 T2 三面互斥：续播卡片/错误视图/中央 pill）：短暂反馈 >
        // 持久状态说明 > 隐藏（PLAYING 且无反馈时不遮挡画面）。反馈面内路由已迁入
        // PlayerChrome.renderFeedbackOr（快照命中→续播卡片，其余→中央 pill 原语义）。
        val port = CastBus.playerPort as? ExoPlayerPort
        // 倍速徽标（M12 §4.7）：仅 !compatActive() && speed≠1.0 显示「1.5×」胶囊
        val speed = session?.playbackSpeed ?: 1f
        val showSpeedBadge = port?.compatActive() != true && speed != 1f
        chrome.setSpeedBadgeVisible(showSpeedBadge)
        if (showSpeedBadge) chrome.setSpeedBadgeText("${SpeedSteps.label(speed)}×")
        updateDrawerHeader(session)
        val compatErr = port?.compatErrorMessage()
        // 兼容后端已接管后，Exo 停播前遗留的 playerError（如 1004 竞态）不代表当前会话失败
        val playbackError = if (port?.compatActive() == true) null else player?.playerError
        val hasError = hasPlaybackError()
        // M12 §4.7 抽屉 + tick 收敛：抽屉打开期间 OSD 强制隐藏且本函数不调 runTick
        // （防 renderOsd→applyOsdVisibility→runTick→renderOsd 无限递归）；发生播放错误
        // 则先关抽屉再走下方正常错误面显示（错误不被抽屉永久遮住）。
        if (drawer.panelOpen) {
            if (hasError) {
                closeDrawer()
            } else {
                chrome.hideOsd()
                chrome.hideTransientOverlays()
                return
            }
        }
        chrome.renderFeedbackOr {
            when {
                hasError && playbackError != null -> chrome.showError(
                    RtspProbe.playbackCategory(playbackError) ?: LanErrors.findLanCategory(playbackError),
                    R.string.player_error,
                    R.string.m3_player_error_hint,
                )
                hasError && compatErr != null -> chrome.showPill(compatErr, error = true)
                player == null || session == null || state == TransportState.NO_MEDIA_PRESENT ->
                    chrome.showPill(getString(R.string.player_waiting), error = false)
                state == TransportState.TRANSITIONING ->
                    chrome.showPill(getString(R.string.player_buffering), error = false)
                state == TransportState.PAUSED_PLAYBACK ->
                    chrome.showPill(getString(R.string.player_paused), error = false)
                state == TransportState.STOPPED ->
                    chrome.showPill(getString(R.string.player_stopped), error = false)
                else -> chrome.hideTransientOverlays()
            }
        }
        maybeCapturePlaybackThumb(session)
    }

    /** 构建纯音频播放居中卡片（视频轨缺失且无错误/非直播时展示，避免黑屏观感）。 */
    private fun buildAudioOnlyCard(): LinearLayout {
        val icon = TextView(this).apply {
            text = "♪"
            textSize = 56f
            setTextColor(ContextCompat.getColor(this@PlayerActivity, R.color.m3_accent))
            gravity = Gravity.CENTER
        }
        val label = TextView(this, null, 0, R.style.M3Text_Caption).apply {
            text = getString(R.string.m3_player_audio_playing)
            setTextColor(ContextCompat.getColor(this@PlayerActivity, R.color.m3_text_tertiary))
            gravity = Gravity.CENTER
        }
        audioOnlyTitle = TextView(this, null, 0, R.style.M3Text_TitleS).apply {
            setTextColor(ContextCompat.getColor(this@PlayerActivity, R.color.m3_text_primary))
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isFocusable = false
            visibility = View.GONE
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@PlayerActivity, R.color.m3_surface))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(40), dp(32), dp(40), dp(32))
            addView(icon)
            addView(label, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
            addView(audioOnlyTitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) })
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
    }

    private fun updateAudioOnlyCard(session: CastSession?, player: Player?, live: Boolean) {
        if (!::audioOnlyCard.isInitialized) return
        val port = CastBus.playerPort as? ExoPlayerPort
        val tracks = player?.currentTracks
        val show = if (
            live || session == null || hasPlaybackError() ||
            port?.compatActive() == true || tracks == null ||
            session.state != TransportState.PLAYING && session.state != TransportState.PAUSED_PLAYBACK
        ) {
            false
        } else {
            val hasVideo = tracks.groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO && it.length > 0 }
            val hasAudio = tracks.groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.length > 0 }
            hasAudio && !hasVideo
        }
        if (show) {
            audioOnlyTitle.text = session?.title.orEmpty()
            audioOnlyCard.visibility = View.VISIBLE
        } else {
            audioOnlyCard.visibility = View.GONE
        }
    }

    /**
     * 播中帧兜底写入缩略图缓存（API 24+）：对于 MediaMetadataRetriever 抓不到的
     * 4K MKV / 兼容解码 / 签名过期投屏 URL，直接从活跃视频 SurfaceView 缩放抓取
     * 480px 宽小图（约 0.5MB，绝不分配 4K 全尺寸位图），写盘时自动清除旧 .neg 标记。
     */
    private fun maybeCapturePlaybackThumb(session: CastSession?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (destroyed || isFinishing || playerMode != PlayerMode.VOD) return
        if (thumbCaptureInFlight) return
        if (session == null || session.state != TransportState.PLAYING || session.isLive) return
        if (session.positionMs() < 2_500L) return
        val target = PlayRecorder.currentThumbTarget() ?: return
        val key = "${target.identityKey}\u0000${target.thumbUrl}"
        if (key != lastCapturedThumbKey) {
            lastCapturedThumbKey = key
            thumbCaptureAttempts = 0
            thumbCaptureNextElapsedMs = 0L
        }
        if (thumbCaptureAttempts >= MAX_THUMB_CAPTURE_ATTEMPTS) return
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (nowElapsed < thumbCaptureNextElapsedMs) return
        val sv = binding.activeVideoSurfaceView() ?: return
        if (!sv.isAttachedToWindow || sv.width <= 0 || sv.height <= 0) return

        thumbCaptureInFlight = true
        ThumbGraph.shouldCaptureFrameAsync(this, target.identityKey, target.thumbUrl) { need ->
            if (!need) {
                thumbCaptureAttempts = MAX_THUMB_CAPTURE_ATTEMPTS
                thumbCaptureInFlight = false
                return@shouldCaptureFrameAsync
            }
            val currentSv = binding.activeVideoSurfaceView()
            if (destroyed || isFinishing || currentSv == null ||
                !currentSv.isAttachedToWindow || currentSv.width <= 0 || currentSv.height <= 0
            ) {
                thumbCaptureInFlight = false
                return@shouldCaptureFrameAsync
            }
            val dstW = minOf(480, currentSv.width)
            val dstH = (currentSv.height.toLong() * dstW / currentSv.width).toInt().coerceAtLeast(1)
            val bmp = try {
                Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                thumbCaptureAttempts = MAX_THUMB_CAPTURE_ATTEMPTS
                thumbCaptureInFlight = false
                return@shouldCaptureFrameAsync
            }
            thumbCaptureAttempts += 1
            try {
                PixelCopy.request(
                    currentSv,
                    bmp,
                    { result ->
                        thumbCaptureInFlight = false
                        if (result == PixelCopy.SUCCESS) {
                            thumbCaptureAttempts = MAX_THUMB_CAPTURE_ATTEMPTS
                            ThumbGraph.saveFrameAsync(this, target.identityKey, target.thumbUrl, bmp)
                        } else {
                            if (!bmp.isRecycled) bmp.recycle()
                            if (result == PixelCopy.ERROR_SOURCE_NO_DATA) {
                                thumbCaptureNextElapsedMs = android.os.SystemClock.elapsedRealtime() + 2_000L
                            } else {
                                thumbCaptureAttempts = MAX_THUMB_CAPTURE_ATTEMPTS
                            }
                            Log.w(TAG, "playback thumb PixelCopy result=$result attempt=$thumbCaptureAttempts")
                        }
                    },
                    mainHandler,
                )
            } catch (t: Throwable) {
                thumbCaptureInFlight = false
                thumbCaptureAttempts = MAX_THUMB_CAPTURE_ATTEMPTS
                if (!bmp.isRecycled) bmp.recycle()
                Log.w(TAG, "playback thumb PixelCopy skipped: ${t.javaClass.simpleName}")
            }
        }
    }

    // ------------------------------------------------------------ 视图构建（spec §4.4 视觉规范）

    private fun buildViews() {
        playerView = PlayerView(this).apply {
            useController = false // 触屏控制器禁用（遥控器专用，spec §4.2）
            isFocusable = false // 抽屉打开期间非抽屉视图不可聚焦（防 D-pad 焦点逃出）
            setBackgroundColor(Color.BLACK) // 视频区纯黑（页面背景的近黑规范不约束视频区）
            // A3a.6a 层①（spec §8）：换源重置不关闭 Media3 自带 shutter（保留上一帧第一层
            // 兜底；层② PixelCopy 冻结层经 PlayerBinding 注入 ExoPlayerPort.freezeHost）。
            // media3 1.3.1 该 API 仅有 setter（无 getter，Kotlin 属性语法不可用）
            setKeepContentOnPlayerReset(true)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 左侧抽屉（阶段 0 迁入 PlayerDrawer）：先构造（build() 晚于 chrome.build()），使
        // PlayerChrome.panelOpenProvider 直接读 drawer.panelOpen（抽屉状态单一事实源）。
        drawer = PlayerDrawer(this, playerView) {
            if (!hasPlaybackError() && !isLiveWaiting()) {
                chrome.showOsd()
                // M12 U14/U15 观测面：关闭抽屉后 OSD 恢复（验收脚本 logcat 断言；行为零改动）
                Log.i(TAG, "osd restored")
            }
        }
        // 直播频道覆盖层（A4.1，spec §3.3/D7）：先构造（attach 晚于 chrome.build()），使
        // panelOpenProvider 一并读 overlay.isShowing()（覆盖层打开=面板态，OSD 不被 tick 重显）。
        overlay = LiveChannelOverlay(
            activity = this,
            onSelectChannel = { channelKey -> onOverlayChannelSelected(channelKey) },
            onClose = { onOverlayClosed() },
        ).apply {
            // D7：覆盖层打开时 MENU=关闭覆盖层并打开抽屉（互斥串行：hide() 先行已置 showing=false）
            onMenuKey = { openDrawer() }
            // B.2 第三列（MVP-B，spec §3.3）：EPG 数据面/日期标签/三态回调注入——
            // 第三列仅在 provider 非空且当前频道有保留窗节目时显示（resolveEpgActive 门）。
            includeEpgColumn = true
            epgProvider = { channelKey -> livePack?.channelEpgForOverlay(channelKey) }
            epgDateLabels = liveEpgDateLabels()
            onSelectCatchup = { _, program -> onOverlayCatchupSelected(program) }
        }
        // VOD 播放列表二级子菜单（ux 修复包 T9，spec §3.4.3）：
        playlistOverlay = VodPlaylistOverlay(
            activity = this,
            onPick = { item ->
                if (item.uri != currentPlayUri()) {
                    switchToQueueItem(item)
                }
                closeDrawer()
            },
            onClosed = { onPlaylistOverlayClosed() },
            onCloseBoth = { closeDrawer() },
        )
        // 共享外壳（阶段 0）：PlayerChrome 构建并挂 OSD/错误/时钟（原 buildTopBar..buildClockOverlay）
        chrome = PlayerChrome(this, playerView).apply {
            onRequestTick = { runTick() }
            panelOpenProvider = {
                drawer.panelOpen ||
                    overlay.isShowing() ||
                    (::playlistOverlay.isInitialized && playlistOverlay.isShowing())
            }
        }
        audioOnlyCard = buildAudioOnlyCard()
        playerView.addView(audioOnlyCard)
        chrome.build()
        chrome.setKeyHintItems(vodKeyHintItems())
        // 抽屉 build() 在 chrome.build() 之后插入 clockView 之前，保持原层序
        // （errorView → drawerHost → clockView）。
        drawer.build()
        // 覆盖层挂载（spec §3.3「时钟保留最上层」）：插在末子 clockView 之前——
        // errorView → drawerHost → overlayHost → playlistOverlayHost → clockView。
        overlay.attach(playerView)
        playlistOverlay.attach(playerView)

        binding = PlayerBinding(this).apply {
            this.playerView = this@PlayerActivity.playerView
            onSessionEvent = {
                if (!destroyed && !isFinishing) mainHandler.post(tickOnce)
            }
            onExternalStop = { rev ->
                if (!destroyed && !isFinishing) {
                    val seq = externalStopSeq.incrementAndGet()
                    externalStopState.set(ExternalStopState(rev = rev, seq = seq, sawStopped = false))
                    mainHandler.post(externalStopOnce)
                }
            }
            onTracksChanged = { onTracksChangedWhileUiOpen() }
            onCompatVideoAttached = {
                applySubtitleStyle()
                chrome.showFeedback(getString(R.string.player_compat_switched))
            }
            osdLayersProvider = {
                listOfNotNull(
                    chrome.topBar,
                    chrome.statusPill,
                    chrome.bottomBar,
                    chrome.resumeToast,
                    chrome.errorView,
                    drawer.hostView,
                    playlistOverlay.hostView,
                    overlay.hostView,
                    chrome.clockView,
                )
            }
        }
        trackSections = TrackSectionBuilder(
            activity = this,
            portProvider = { binding.port() },
            playerProvider = { binding.playerForUi() },
            onRowsChanged = { rebuildPanelRowsAndFocus() },
            onSubtitleStyleChanged = { sp, colorIndex -> applySubtitleStyle(sp, colorIndex) },
            onReloadSubtitles = { reloadSubtitles() },
        )
        applySubtitleStyle()
    }

    /** 应用字幕样式到 ExoPlayer SubtitleView 与 compat SubtitleOverlayView（两路同步）。 */
    private fun applySubtitleStyle(
        sp: Int = prefs.subtitleTextSp,
        colorIndex: Int = prefs.subtitleColorIndex,
    ) {
        if (!::playerView.isInitialized) return
        val exoSub = playerView.subtitleView ?: return
        val compatOverlay = if (::binding.isInitialized) binding.port()?.compatSubtitleOverlay() else null
        SubtitleStyles.apply(exoSub, compatOverlay, sp, colorIndex)
    }

    /** VOD 默认键位提示项（原 buildKeyHintRow 5 项逐字）：键→动词，经 chrome.setKeyHintItems 装配。 */
    private fun vodKeyHintItems(): List<Pair<String, String>> = listOf(
        CastKeycaps.KEY_CAP_OK to getString(R.string.m3_player_hint_ok),
        getString(R.string.m3_player_key_up) to getString(R.string.m3_player_hint_up),
        getString(R.string.m3_player_key_down) to getString(R.string.m3_player_hint_down),
        getString(R.string.m3_player_key_lr) to getString(R.string.m3_player_hint_lr),
        CastKeycaps.KEY_CAP_MENU to getString(R.string.m3_player_hint_menu),
    )

    // ------------------------------------------------------------ 工具

    private fun formatHms(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0) + 500) / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    // ------------------------------------------------------------ D3 模式类型（A3a.4）

    /** 播放器模式真相（spec D1/D3）：VOD 默认；LIVE 由 live extras/launchId 判定。 */
    enum class PlayerMode { VOD, LIVE }

    /** `onCreate` 判定规则来源（测试锁定 1–5 分支；规则 5 为防御性兜底）。 */
    internal enum class D3CreateRule {
        SUPPRESSION_VETO,
        SAME_LAUNCH_VOD,
        SAME_LAUNCH_LIVE,
        NON_LIVE_VOD,
        NEW_LIVE,
        FALLBACK_VOD,
    }

    /** `onCreate` 判定结果（模式/字段/目标上下文/目标缺失信号）。 */
    internal data class D3CreateOutcome(
        val rule: D3CreateRule,
        val mode: PlayerMode,
        val liveLaunchId: String?,
        val targetContext: LivePlaybackContext?,
        val targetMissing: Boolean,
    )

    /** `onNewIntent` 固定顺序判定结果。 */
    internal enum class D3NewIntentAction {
        SUPPRESSION_VETO_VOD,
        SAME_LAUNCH_NOOP,
        NEW_LIVE,
        NON_LIVE_VOD,
    }

    internal data class D3NewIntentOutcome(
        val action: D3NewIntentAction,
        val mode: PlayerMode,
        val liveLaunchId: String?,
    )

    /** `finishToLiveTab()` 落点路由（前台 / Home 已 resumed 直接消费 / 后台 pending）。 */
    internal enum class FinishLiveTabRoute {
        START_HOME_FOREGROUND,
        HOME_RESUMED_DIRECT,
        PENDING_BACKGROUND,
    }

    // companion 改为默认（非 private）可见性：EXTRA_SOURCE/SOURCE_BROWSE 是与
    // NetworkActivity 播放入口的跨类契约（M2-W2 Task 10）；W4 T4 增字幕交接槽位与
    // 上下文契约（pendingSubtitleLoad/SubtitleLoadContext）；其余常量保持 private 不变。
    companion object {
        private const val DRAWER_SUBMENU_ARROW = "→"
        private const val TAG = "PlayerActivity"

        /**
         * 播放来源契约（M2-W2 Task 10 建制，W3 T6 扩 RTSP，W5 T5 扩 history；M3-W2 T6
         * SOURCE 终装改指）：
         * NetworkActivity/M3HomeActivity（主页最近播放行/服务器卡，经 ui/home 行组件）
         * 播放入口以 EXTRA_SOURCE 标记来源页——
         * [SOURCE_BROWSE]=浏览页发起（BACK=停止并返回网络资源页浏览态，§4.3 F23）；
         * [SOURCE_RTSP]=主页服务器卡发起的 RTSP 直播（BACK=停止并**返回主页**，spec
         * §3.3「RTSP 直播发起返回主页」终装——M2 回列表态随其并入主页改指）；
         * [SOURCE_HISTORY]=主页最近播放行发起（BACK=停止并**返回主页**，spec §3.3
         * 「最近播放发起返回主页」——焦点/滚动记忆由主页行内 record.id 复原承接，
         * M2 回独立历史页随 D6 并入改指）；缺省（投屏拉起/通知路径）=M1 语义零改动。
         */
        const val EXTRA_SOURCE = "io.easebeam.extra.SOURCE"
        const val SOURCE_BROWSE = "browse"
        const val SOURCE_RTSP = "rtsp"
        const val SOURCE_HISTORY = "history"

        /**
         * 续播起点契约 extra（W5 T4）：NetworkActivity playLanUri 起播在 resumeFromMs>0
         * 时携带（写入侧 resumeMs>0 才 put，见 NetworkActivity.playerIntent）——播放页
         * 据此显续播 toast+开 5s BACK 从头窗（状态机见 maybeResumeToast）；缺省读侧
         * getLongExtra 默认 0=非续播（首播/投屏/RTSP/DLNA 路径零改动）。
         */
        const val EXTRA_RESUME_MS = "io.easebeam.extra.RESUME_MS"

        // -------- D3 直播模式载荷/保存键（A3a.4；值与 LiveEntry/M3HomeActivity 对齐） --------

        /** `EXTRA_SOURCE` 直播取值（spec D3）。 */
        const val SOURCE_LIVE = "live"
        const val EXTRA_LIVE_LAUNCH_ID = "io.easebeam.extra.LIVE_LAUNCH_ID"
        const val EXTRA_LIVE_SOURCE_ID = "io.easebeam.extra.LIVE_SOURCE_ID"
        const val EXTRA_LIVE_CHANNEL_KEY = "io.easebeam.extra.LIVE_CHANNEL_KEY"
        const val EXTRA_LIVE_LINE_URL = "io.easebeam.extra.LIVE_LINE_URL"
        const val EXTRA_LIVE_CATCHUP_START_MS = "io.easebeam.extra.LIVE_CATCHUP_START_MS"
        const val EXTRA_LIVE_CATCHUP_END_MS = "io.easebeam.extra.LIVE_CATCHUP_END_MS"
        const val EXTRA_LIVE_CATCHUP_TITLE = "io.easebeam.extra.LIVE_CATCHUP_TITLE"

        /** 直播返回落点 extra（与 [M3HomeActivity.EXTRA_RETURN_TAB] 同键同值）。 */
        const val EXTRA_RETURN_TAB = M3HomeActivity.EXTRA_RETURN_TAB

        /** onSaveInstanceState 键（D3 钉死；仅 LIVE 恢复用，不为 VOD 新增恢复源）。 */
        const val KEY_MODE = "io.easebeam.state.MODE"
        const val KEY_LIVE_LAUNCH_ID = "io.easebeam.state.LIVE_LAUNCH_ID"
        const val KEY_LIVE_CONTEXT = "io.easebeam.state.LIVE_CONTEXT"

        /**
         * D3 计算：`intentLaunchId = if (EXTRA_SOURCE == live) EXTRA_LIVE_LAUNCH_ID else null`；
         * 合法 live extras 必须同时含 `EXTRA_SOURCE=live` 与非空 launchId（缺/空白视为非 live/VOD）。
         */
        internal fun intentLaunchId(intent: Intent?): String? {
            if (intent?.getStringExtra(EXTRA_SOURCE) != SOURCE_LIVE) return null
            return intent.getStringExtra(EXTRA_LIVE_LAUNCH_ID)?.takeIf { it.isNotBlank() }
        }

        /**
         * 内存 intent 移除全部 `EXTRA_LIVE_*`；**仅当** `EXTRA_SOURCE == SOURCE_LIVE` 时清
         * `EXTRA_SOURCE`，保留非 live 来源键（browse/rtsp/history）与其 VOD extras。
         */
        internal fun removeLiveExtras(intent: Intent?) {
            if (intent == null) return
            intent.removeExtra(EXTRA_LIVE_LAUNCH_ID)
            intent.removeExtra(EXTRA_LIVE_SOURCE_ID)
            intent.removeExtra(EXTRA_LIVE_CHANNEL_KEY)
            intent.removeExtra(EXTRA_LIVE_LINE_URL)
            intent.removeExtra(EXTRA_LIVE_CATCHUP_START_MS)
            intent.removeExtra(EXTRA_LIVE_CATCHUP_END_MS)
            intent.removeExtra(EXTRA_LIVE_CATCHUP_TITLE)
            if (intent.getStringExtra(EXTRA_SOURCE) == SOURCE_LIVE) intent.removeExtra(EXTRA_SOURCE)
        }

        /**
         * `enterVodAfterLiveTakeover` 的状态落盘部分（可单测）：写抑制标记（原 launchId 非空时）、
         * 移除 live extras、清 holder（含通知刷新）；不触碰会话/新流、不返回直播 tab。
         *
         * 抑制写入保护（复审 minor 1）：[preserveExistingSuppression] 为 true 时（抑制否决路径），
         * 若既有 `Prefs.liveModeSuppressedLaunchId` 非空且与 [liveLaunchId] 不同，则**不覆盖**
         * （保留命中 incoming launch 的抑制语义；不变式违反时不用当前 launch 顶掉）。
         * 默认 false（正常接管/非 live onNewIntent/规则 2 saved VOD 覆盖写）。
         */
        internal fun applyVodTakeoverState(
            intent: Intent?,
            liveLaunchId: String?,
            prefs: Prefs,
            preserveExistingSuppression: Boolean = false,
        ) {
            if (liveLaunchId != null) {
                val existing = prefs.liveModeSuppressedLaunchId
                val shouldWrite = !preserveExistingSuppression ||
                    existing == null ||
                    existing == liveLaunchId
                if (shouldWrite) prefs.liveModeSuppressedLaunchId = liveLaunchId
            }
            removeLiveExtras(intent)
            LiveSessionHolder.clearLiveSession()
        }

        /** `contextFromSavedState`：解析 `KEY_LIVE_CONTEXT` 完整 JSON；缺失/畸形返回 null。 */
        internal fun contextFromSavedState(savedState: Bundle?): LivePlaybackContext? =
            runCatching {
                LivePlaybackContext.fromJson(savedState?.getString(KEY_LIVE_CONTEXT))
            }.getOrNull()

        /** `onSaveInstanceState` 载荷写入（纯函数便于测试，Activity 仅传字段/快照）。 */
        internal fun writeSavedState(
            outState: Bundle,
            mode: PlayerMode,
            liveLaunchId: String?,
            context: LivePlaybackContext?,
        ) {
            outState.putString(KEY_MODE, mode.name)
            // 纯 VOD（无 liveLaunchId）只写 KEY_MODE=VOD，不写 live 专属键。
            if (mode == PlayerMode.VOD && liveLaunchId == null) return
            if (liveLaunchId != null) outState.putString(KEY_LIVE_LAUNCH_ID, liveLaunchId)
            // VOD-takeover 不写 context；LIVE 写 holder.context 完整紧凑 JSON。
            if (mode == PlayerMode.LIVE) {
                context?.let { outState.putString(KEY_LIVE_CONTEXT, it.toJson()) }
            }
        }

        /**
         * D3 规则 5 防御性兜底（规则 1–4 对可达输入已完备划分；保留显式分支防未来漏判）：
         * 落 VOD、移除 live 载荷并清 holder。
         */
        internal fun createFallbackVodOutcome(intent: Intent?): D3CreateOutcome {
            removeLiveExtras(intent)
            LiveSessionHolder.clearLiveSession()
            return D3CreateOutcome(
                rule = D3CreateRule.FALLBACK_VOD,
                mode = PlayerMode.VOD,
                liveLaunchId = null,
                targetContext = null,
                targetMissing = false,
            )
        }

        /**
         * `onCreate` 规则 1–5 判定 + 副作用应用（自上而下首条命中；抑制否决先于一切）：
         * 1. 抑制否决（独立于 savedState）：`intentLaunchId != null && suppressed == intentLaunchId`
         *    → VOD（clearLiveSession，不复活旧 LIVE、不清抑制、不新增抑制）；
         * 2. 同 launch 重建：`savedState != null && savedLaunchId != null && intentLaunchId == savedLaunchId`
         *    → saved `KEY_MODE=VOD` 则 VOD（写抑制 = savedLaunchId + clearLiveSession）；
         *    否则 LIVE（`liveLaunchId = savedLaunchId` 写 holder，`targetContext = holder.context ?:
         *    contextFromSavedState`，holder 缺失回填；两者皆无 → targetMissing + clearLiveSession）；
         * 3. 非 live 当前 intent（`EXTRA_SOURCE != live` 或 launchId 缺失/空白）→ VOD（即使 saved
         *    LIVE 不恢复；liveLaunchId/savedLaunchId 非空写抑制；移除 live 载荷；clearLiveSession）；
         * 4. 新 LIVE launch：合法 live extras 且（`savedState == null || intentLaunchId != savedLaunchId`）
         *    → LIVE（先 clearContext 清旧直播上下文，再覆盖 liveLaunchId 写 holder，清旧抑制）；
         * 5. 其余 → VOD（防御性兜底）。
         */
        internal fun applyOnCreateD3(
            intent: Intent?,
            savedState: Bundle?,
            prefs: Prefs,
            currentLiveLaunchId: String? = null,
        ): D3CreateOutcome {
            val intentLaunch = intentLaunchId(intent)
            val savedLaunch = savedState?.getString(KEY_LIVE_LAUNCH_ID)
            val savedMode = savedState?.getString(KEY_MODE)
            return when {
                // 1. 抑制否决（独立于 savedState）
                intentLaunch != null && prefs.liveModeSuppressedLaunchId == intentLaunch -> {
                    applyVodTakeoverState(intent, intentLaunch, prefs, preserveExistingSuppression = true)
                    D3CreateOutcome(
                        rule = D3CreateRule.SUPPRESSION_VETO,
                        mode = PlayerMode.VOD,
                        liveLaunchId = intentLaunch,
                        targetContext = null,
                        targetMissing = false,
                    )
                }
                // 2. 同 launch 重建
                savedState != null && savedLaunch != null && intentLaunch == savedLaunch -> {
                    if (savedMode == PlayerMode.VOD.name) {
                        applyVodTakeoverState(intent, savedLaunch, prefs)
                        D3CreateOutcome(
                            rule = D3CreateRule.SAME_LAUNCH_VOD,
                            mode = PlayerMode.VOD,
                            liveLaunchId = savedLaunch,
                            targetContext = null,
                            targetMissing = false,
                        )
                    } else {
                        val savedCtx = contextFromSavedState(savedState)
                        val holderCtx = LiveSessionHolder.context
                        val target = holderCtx ?: savedCtx
                        if (target == null) {
                            LiveSessionHolder.clearLiveSession()
                            D3CreateOutcome(
                                rule = D3CreateRule.SAME_LAUNCH_LIVE,
                                mode = PlayerMode.LIVE,
                                liveLaunchId = savedLaunch,
                                targetContext = null,
                                targetMissing = true,
                            )
                        } else {
                            if (holderCtx == null && savedCtx != null) {
                                LiveSessionHolder.context = savedCtx
                            }
                            LiveSessionHolder.liveLaunchId = savedLaunch
                            ReceiverService.refreshLiveNotification()
                            D3CreateOutcome(
                                rule = D3CreateRule.SAME_LAUNCH_LIVE,
                                mode = PlayerMode.LIVE,
                                liveLaunchId = savedLaunch,
                                targetContext = target,
                                targetMissing = false,
                            )
                        }
                    }
                }
                // 3. 非 live 当前 intent（含畸形 live：缺 launchId）
                intentLaunch == null -> {
                    val retained = savedLaunch ?: currentLiveLaunchId
                    val suppress = savedLaunch?.takeIf { it.isNotBlank() }
                        ?: currentLiveLaunchId?.takeIf { it.isNotBlank() }
                    if (suppress != null) prefs.liveModeSuppressedLaunchId = suppress
                    removeLiveExtras(intent)
                    LiveSessionHolder.clearLiveSession()
                    D3CreateOutcome(
                        rule = D3CreateRule.NON_LIVE_VOD,
                        mode = PlayerMode.VOD,
                        liveLaunchId = retained,
                        targetContext = null,
                        targetMissing = false,
                    )
                }
                // 4. 新 LIVE launch
                savedState == null || intentLaunch != savedLaunch -> {
                    LiveSessionHolder.clearContext()
                    LiveSessionHolder.liveLaunchId = intentLaunch
                    prefs.liveModeSuppressedLaunchId = null
                    ReceiverService.refreshLiveNotification()
                    D3CreateOutcome(
                        rule = D3CreateRule.NEW_LIVE,
                        mode = PlayerMode.LIVE,
                        liveLaunchId = intentLaunch,
                        targetContext = null,
                        targetMissing = false,
                    )
                }
                // 5. 其余
                else -> createFallbackVodOutcome(intent)
            }
        }

        /**
         * `onNewIntent` 固定顺序 + 副作用应用：
         * ① 先抑制否决：合法 live 且 `intentLaunchId != null && suppressed == intentLaunchId`
         *    → enterVodAfterLiveTakeover（不清抑制/不复活/不动外部流）；
         * ② 否则合法 live extras：`playerMode == LIVE && intentLaunchId == liveLaunchId` → 同 launch
         *    唤起（Waiting/Idle 亦无操作）；否则新 LIVE launch：先 `clearContext()` 再覆盖
         *    `liveLaunchId` 写 holder、清旧抑制；
         * ③ 否则非 live/畸形 → enterVodAfterLiveTakeover（保留非 live `EXTRA_SOURCE`）。
         */
        internal fun applyOnNewIntentD3(
            intent: Intent?,
            currentMode: PlayerMode,
            currentLiveLaunchId: String?,
            prefs: Prefs,
        ): D3NewIntentOutcome {
            val launch = intentLaunchId(intent)
            return when {
                launch != null && prefs.liveModeSuppressedLaunchId == launch -> {
                    applyVodTakeoverState(
                        intent,
                        currentLiveLaunchId,
                        prefs,
                        preserveExistingSuppression = true,
                    )
                    D3NewIntentOutcome(
                        D3NewIntentAction.SUPPRESSION_VETO_VOD,
                        PlayerMode.VOD,
                        currentLiveLaunchId,
                    )
                }
                launch != null && currentMode == PlayerMode.LIVE && launch == currentLiveLaunchId -> {
                    // 同 launch 唤起：不释放/不 stop/clear/不重跑入口，不改 holder/抑制/intent。
                    D3NewIntentOutcome(
                        D3NewIntentAction.SAME_LAUNCH_NOOP,
                        PlayerMode.LIVE,
                        currentLiveLaunchId,
                    )
                }
                launch != null -> {
                    LiveSessionHolder.clearContext()
                    LiveSessionHolder.liveLaunchId = launch
                    prefs.liveModeSuppressedLaunchId = null
                    ReceiverService.refreshLiveNotification()
                    D3NewIntentOutcome(D3NewIntentAction.NEW_LIVE, PlayerMode.LIVE, launch)
                }
                else -> {
                    applyVodTakeoverState(intent, currentLiveLaunchId, prefs)
                    D3NewIntentOutcome(
                        D3NewIntentAction.NON_LIVE_VOD,
                        PlayerMode.VOD,
                        currentLiveLaunchId,
                    )
                }
            }
        }

        /** Waiting 期键位守卫：仅 BACK 被接受；其余键吞掉（D5.1/§2.4）。 */
        internal fun shouldSwallowWaitingKey(keyCode: Int): Boolean =
            keyCode != KeyEvent.KEYCODE_BACK

        /**
         * LIVE 禁用 1.5s idle-exit（spec §2.3/D5.1/§2.4）：仅 VOD 允许调度/执行 idle-exit
         * （scheduleIdleExit/idleExitRunnable 共用判据；等待期由 isLiveWaiting 在 runTick 入口早退）。
         */
        internal fun allowsIdleExit(mode: PlayerMode): Boolean = mode == PlayerMode.VOD

        /**
         * LIVE 播放错误单点判定（A3a.6 spec §2.3/§3.4 纯缝）：仅直播控制器 `Failed` 状态；
         * 等待期由调用方 [isLiveWaiting] 前置为 false（不读 VOD `playerError`/`compatErr`）。
         * `hasPlaybackError()` 的 LIVE 分支与 `finishCloseDrawer` 等调用点共用。
         */
        internal fun liveHasPlaybackError(controllerState: LivePlaybackState?): Boolean =
            controllerState is LivePlaybackState.Failed

        /**
         * 抽屉打开错误拦截（A3a.6 spec D7/§3.4 纯缝）：VOD 错误态不开抽屉（M12 现状）；
         * LIVE `Failed` 允许（抽屉优先于错误面，仅以 `playerForUi()!=null` 为前置）。
         */
        internal fun allowsDrawerOpenIgnoringLiveError(mode: PlayerMode, playbackError: Boolean): Boolean =
            !playbackError || mode == PlayerMode.LIVE

        /**
         * live→vod 翻转后的共享外壳默认面恢复（A3a.6 复审 I-1 纯缝）：LIVE 渲染曾写入直播
         * 副标、隐藏底部进度行、装配直播键位行——[appliedLiveRender]=true 时一次性恢复
         * （副标 GONE / 进度行 VISIBLE / VOD 键位 5 项）并返回 true（调用方复位标志）；
         * false 时零触碰返回 false（后续 VOD 渲染不重复重置=无抖动）。纯函数：chrome 写入
         * 面固定、判定输入仅标志位，`PlayerActivity.renderOsd` VOD 分支与 JVM 测试共用。
         */
        internal fun restoreVodChromeDefaults(
            appliedLiveRender: Boolean,
            chrome: PlayerChrome,
            vodKeyHints: List<Pair<String, String>>,
        ): Boolean {
            if (!appliedLiveRender) return false
            chrome.setTopSubtitle(null)
            chrome.setProgressRowVisible(true)
            chrome.setKeyHintItems(vodKeyHints)
            return true
        }

        /**
         * `finishToLiveTab` 路由（spec D3/D6）：前台定义 = `resumed && !isFinishing`；
         * 非前台且 Home 已 resumed → 直接消费切 tab；否则置 pending。
         */
        internal fun finishToLiveTabRoute(
            resumed: Boolean,
            isFinishing: Boolean,
            homeResumed: Boolean,
        ): FinishLiveTabRoute = when {
            resumed && !isFinishing -> FinishLiveTabRoute.START_HOME_FOREGROUND
            homeResumed -> FinishLiveTabRoute.HOME_RESUMED_DIRECT
            else -> FinishLiveTabRoute.PENDING_BACKGROUND
        }

        /** 前台返回主页 intent：`CLEAR_TOP or SINGLE_TOP` + `EXTRA_RETURN_TAB=live`。 */
        internal fun buildLiveReturnHomeIntent(context: Context): Intent =
            Intent(context, M3HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(M3HomeActivity.EXTRA_RETURN_TAB, M3HomeActivity.RETURN_TAB_LIVE)

        /** 续播窗时长（toast 展示+BACK 从头拦截窗合一；设计 §3.6「toast 期间（5s 内）」——与按键反馈 2s（FEEDBACK_MS）是两回事）。 */
        const val RESUME_WINDOW_MS = 5_000L

        /**
         * 字幕装载上下文交接槽位（W4 T4，§3.4 接线；进程级 @Volatile，写方=
         * NetworkActivity 主线程播放入口，读方=本页 onCreate/onNewIntent 消费即清）。
         * 上下文承载与存活期披露见文件尾 [SubtitleLoadContext]。
         */
        @Volatile
        var pendingSubtitleLoad: SubtitleLoadContext? = null

        /**
         * 自动连播队列快照槽位（M12 §4.4）：浏览页 `playLanUri` 起播前写入
         * `BrowsePlayQueue(items, ownerToken=this)`；`playDlna` 显式写 null（DLNA 不连播）；
         * 播放页 onNewIntent/onCreate 遇非浏览来源清空；浏览页 onDestroy 按 ownerToken
         * 判等清理；BACK 停止/末项退出清空。
         */
        @Volatile
        var pendingPlayQueue: BrowsePlayQueue? = null

        /**
         * ③启动清理一次性标志（进程级）：首开播放页惰性 evictAll 一次，落点与理由
         * 见 maybeSubtitleInit 内披露块。
         */
        @Volatile
        private var startupCacheSwept = false

        /** 存活中的 PlayerActivity 实例计数（仅最后一个销毁时才 evictAll，防止快速切视频误删新实例字幕）。 */
        private val activeInstanceCount = AtomicInteger(0)

        /** 进度/OSD 刷新间隔（brief）。 */
        const val TICK_INTERVAL_MS = 500L

        /** 交互后 OSD 自动隐藏（spec §4.4）。 */
        const val OSD_AUTO_HIDE_MS = 5_000L

        /** 无媒体/等待态延迟退出（切源连发 SetAVTransportURI 保护）。 */
        const val IDLE_EXIT_DELAY_MS = 1_500L

        /** 播中帧缩略图兜底最大尝试次数（ERROR_SOURCE_NO_DATA 退避重试）。 */
        private const val MAX_THUMB_CAPTURE_ATTEMPTS = 3

        /** 自然播完后延迟退出宽限（防发送端连播下一集闪烁回主页）。 */
        const val NATURAL_END_EXIT_DELAY_MS = 1_500L

        /** 按键反馈（pill）展示时长。 */
        const val FEEDBACK_MS = 2_000L

        /** 字幕缓存目录名（cache/subtitles——§3.4 口径；onDestroy 清理与预加载清扫共用）。 */
        const val SUBTITLE_CACHE_DIR = "subtitles"

        /** OSD 元素距屏幕边（overscan 安全区，spec §4.4 ≥48dp）——T2 起语义源=FormFactors.TV_OVERSCAN_DP（参数化入口，TV 观感不变；非 TV=0 迁移期接线）。 */
        const val EDGE_MARGIN = io.easebeam.app.ui.FormFactors.TV_OVERSCAN_DP

        /** OSD 元素内边距（元素间距 ≥16dp 规范的内侧体现）。 */
        const val PADDING_OSD = 20

        const val BAR_HEIGHT_DP = 8

        const val LINE_SPACING = 1.4f

        // M9-D2 键帽中文化：原 KEY_NAME_OK/MENU 拉丁字面量退役——CastKeycaps.KEY_CAP_* 单点

        // M12 §4.7 抽屉布局/动画常量已随 PlayerDrawer 迁出（ui/player/PlayerDrawer.kt）

        /** M12 §4.7：倍速徽标胶囊（圆角/与片名间距；抽屉徽标与 PlayerChrome 顶栏徽标共用）。 */
        internal const val SPEED_BADGE_RADIUS_DP = 6
        internal const val SPEED_BADGE_GAP_DP = 12
    }
}

/** 顶层可见别名：`import io.easebeam.app.PlayerMode` 与 `PlayerActivity.PlayerMode` 等价。 */
typealias PlayerMode = PlayerActivity.PlayerMode

/**
 * 字幕装载上下文交接契约（W4 T4；与 [PlayerActivity.pendingSubtitleLoad] 槽位配套，
 * 顶层形态因跨文件引用清晰性——NetworkActivity 写入方需可见具名类型）：
 * 进程内直传对象——LanEntry 列表/浏览器实例不可序列化，Intent extra 不可承载；
 * startActivity 前写入、消费即清的先后序保证无竞态窗口。
 *
 * @param cfg 播放服务器配置（Loader 下载面按 cfg.protocol 分派）
 * @param dirEntries 浏览缓存全量条目（含字幕文件——BrowseState 数据保留契约，匹配零额外 IO）
 * @param videoName 视频文件名（Matcher 输入）
 * @param currentPath 视频所在目录 browse 态原生口径（WEBDAV=目录相对栈值，组合归
 *   Loader 内 lanEntryAbsolutePath——T3 消费契约；DLNA=容器 objectId；SMB 族=根相对路径）
 * @param browser browserFor 缓存实例（DLNA 协议=DlnaBrowser 具体类型——强制输入①，
 *   Loader resUrl 直连需该类型；复合 playbackBrowser 无 DLNA 分支不适用）。实例存活期=
 *   NetworkActivity 页面存活（onDestroy 才 close），播放页在其上方时必然存活；NA 被系统
 *   回收的极端竞态由 Loader 失败契约兜底（下载失败→全失败→OSD 提示，不崩不中断）
 * @param playUri 本次播放 uri（会话顶替守卫锚——装载完成时 session.uri 与之不符即丢弃）
 */
data class SubtitleLoadContext(
    val cfg: LanServerConfig,
    val dirEntries: List<LanEntry>,
    val videoName: String,
    val currentPath: String,
    val browser: LanBrowser?,
    val playUri: String,
)

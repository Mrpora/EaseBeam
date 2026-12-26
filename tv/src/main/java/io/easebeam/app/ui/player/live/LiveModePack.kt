package io.easebeam.app.ui.player.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import io.easebeam.app.CastBus
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.PlayerActivity
import io.easebeam.app.R
import io.easebeam.app.ReceiverService
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.history.RecordContext
import io.easebeam.app.live.LiveEntry
import io.easebeam.app.live.LivePreemption
import io.easebeam.app.live.LivePreemptionBus
import io.easebeam.app.live.controller.CastSessionLiveSessionOps
import io.easebeam.app.live.controller.CatchupPlayback
import io.easebeam.app.live.controller.FailedHint
import io.easebeam.app.live.controller.FailedReason
import io.easebeam.app.live.controller.HandlerLiveScheduler
import io.easebeam.app.live.controller.LiveChannelEpg
import io.easebeam.app.live.controller.LiveChannelMenuModel
import io.easebeam.app.live.controller.LiveEpgListModel
import io.easebeam.app.live.controller.LiveExitReason
import io.easebeam.app.live.controller.LiveHudModel
import io.easebeam.app.live.controller.LivePlaybackController
import io.easebeam.app.live.controller.LivePlaybackState
import io.easebeam.app.live.controller.LivePlayerOps
import io.easebeam.app.live.controller.LiveScheduler
import io.easebeam.app.live.controller.LiveScheduledTask
import io.easebeam.app.live.controller.LiveSessionOps
import io.easebeam.app.live.controller.SelectReason
import io.easebeam.app.live.data.LiveCache
import io.easebeam.app.live.data.LiveIoExecutor
import io.easebeam.app.live.data.LiveSessionHolder
import io.easebeam.app.live.data.LiveSourceStore
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveChannel
import io.easebeam.app.live.model.LiveLine
import io.easebeam.app.live.model.LivePlaybackContext
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.model.LiveSourceFormat
import io.easebeam.app.live.parse.CatchupUrlBuilder
import io.easebeam.app.live.port.PortEvent
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.session.ReceiverSession
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.ui.live.LiveChannelOverlay
import io.easebeam.app.ui.live.LiveChannelOverlayModel
import io.easebeam.app.ui.player.PlayerChrome
import io.easebeam.airplay.session.AirPlaySession
import io.easebeam.domain.cast.CastSession
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor

/**
 * 统一 LIVE 入口宿主（A3a.5）：`LiveModePack` 与 `PlayerActivity`/测试之间的最小缝。
 * 生产实现见 `ActivityLiveEntryHost`，测试注入 fake 驱动主线程队列/toast/落点/会话槽。
 */
internal interface LiveEntryHost {
    fun postMain(block: () -> Unit)
    fun toastRes(resId: Int)
    fun finishToLiveTab()
    fun enterVodAfterLiveTakeover()
    fun finishFromLivePreempt()
    fun startReceiverService()
    fun currentSession(): ReceiverSession?
    fun currentPlayerPort(): ExoPlayerPort?
    fun onWaitingChanged(waiting: Boolean)
    fun isActivityDestroyed(): Boolean

    /** 本机设备名（A3a.6 直播顶栏次要行；A3a.5 顶栏设备行同源 `Prefs.deviceName`）。 */
    fun deviceName(): String

    /** 直播 OSD 文案解析（spec §3.4/D7 逐字；JVM 测试注入真值/记录）。 */
    fun stringRes(resId: Int): String

    /** 带格式参数的文案解析（键帽行 `%1$s…` 格式键；键帽实参由 pack 传 CastKeycaps）。 */
    fun stringResFormatted(resId: Int, formatArgs: List<Any?>): String
}

/**
 * 目标解析数据缝（A3a.5）：Store 源查询 + 快照读取 + 上次频道/线路记忆写回；
 * 生产实现走 `LiveSourceStore`/`LiveCache`，测试注入 fake 控制慢 IO/删除/失败。
 */
internal interface LiveEntryDataOps {
    fun getSource(sourceId: String): LiveSource?
    fun readSnapshot(source: LiveSource): LiveCache.Snapshot?

    /**
     * 读取源 EPG 缓存（B.2，spec §6 `LiveCache.readEpg` 同源；null=未配置 EPG/无缓存/
     * 读取失败）。**不阻塞入口**：入口完成后 IO 线程异步读取（见 [LiveModePack] EPG 装载），
     * stale 只标记不自动拉取。
     */
    fun readEpg(source: LiveSource): LiveCache.EpgCacheEntry?

    fun updateMemory(sourceId: String, channelKey: String?, lineUrl: String?, lineLabel: String?)
}

/**
 * 直播 OSD 渲染缝（A3a.6 spec §3.4）：[PlayerChrome] 的窄接口——生产经
 * [ChromeLiveOsdSurface] 适配共享外壳，JVM 测试注入 fake 记录调用（仓库无 Activity
 * 启动先例，`PlayerChrome` 需 Activity/PlayerView 不可 JVM 构造）。
 * 文案/键帽组装全部在 `LiveModePack` 侧（host.stringRes 真值），本面只承接显示。
 */
internal interface LiveOsdSurface {
    /** 顶栏三行：频道名 + 直播副标（null=GONE）+ 设备名次要行。 */
    fun setTop(title: CharSequence, subtitle: CharSequence?, device: CharSequence)

    /** 倍速徽标显隐（直播恒 false——spec §3.4 无倍速徽标）。 */
    fun setSpeedBadgeVisible(visible: Boolean)

    /** 底部「时间+进度」整行显隐（A3a 无 EPG：false 仅键位提示）。 */
    fun setProgressRowVisible(visible: Boolean)

    /**
     * 直播 EPG HUD 行（B.2，spec §3.4「EPG 当前节目（标题+进度细条只读）/下一节目」）：
     * [now]/[next] 皆 null=整行隐藏（无 EPG/过期不显示假数据）；[progress]=当前节目已播
     * 占比 0..1（只读细条，now 为 null 时调用方传 0）。
     */
    fun setLiveEpg(now: CharSequence?, next: CharSequence?, progress: Float)

    /** 底栏键位提示项（key→动词；G6 键帽经 CastKeycaps 在 pack 侧组装）。 */
    fun setKeyHintItems(items: List<Pair<String, String>>)

    /**
     * 回看「回看」徽标文本（B.3，spec §3.4 顶栏徽标；生产复用 speedBadge 槽位——
     * 直播/回看态徽标所有权归 LiveModePack，VOD 零变化）。默认 no-op 兼容既有 fake。
     */
    fun setCatchupBadge(text: CharSequence?) {}

    /**
     * 回看底栏进度行数据（B.3，spec §3.4「当前/总时长 + 可左右 seek 进度条」）：
     * 仅 `durationMs()>0` 的回看态由 pack 每 tick 填充。默认 no-op 兼容既有 fake。
     */
    fun setCatchupProgress(current: CharSequence, total: CharSequence, fraction: Float) {}

    /** 中央状态 pill（持久状态说明；Loading 延迟 300ms 防闪由 pack 调度）。 */
    fun showPill(text: String)

    /** 短暂反馈（2s pill；回看自然播完「回看结束」）。 */
    fun showFeedback(text: String)

    /** 无遮罩态收敛（Playing 且无反馈）。 */
    fun hideTransientOverlays()

    /** 主动收起 OSD 顶/底栏（A4.1 I-1：覆盖层打开即隐；面板态由 panelOpenProvider 自守卫）。 */
    fun hideOsd()

    /** 全屏错误面（titleRes=错误文案键；hintLine=键帽提示行；primary/secondary=动作钮）。 */
    fun showError(
        titleRes: Int,
        hintLine: String,
        primaryLabel: String?,
        onPrimary: (() -> Unit)?,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
    )

    /** 唤出 OSD（抽屉打开时生产面自早退）。 */
    fun showOsd()

    /** 重排 LIVE 自动隐藏（LIVE_HUD_AUTO_HIDE_MS=3000）。 */
    fun scheduleOsdHide()
}

/**
 * A4.1 频道覆盖层键位面（spec §3.3/D7）：pack 经此呼出/查询/委键覆盖层——生产=
 * `io.easebeam.app.ui.live.LiveChannelOverlay`（播放页两列窗口化覆盖层），JVM 测试注入
 * fake 驱动同 D7 分派点（仓库无 Activity 启动先例，覆盖层 View 不可 JVM 构造）。
 * 文案/键帽组装在 pack 侧（`LiveChannelMenuModel.groupRows` 分组行），本面只承接显示。
 */
internal interface LiveOverlaySurface {
    fun isShowing(): Boolean

    /** 打开覆盖层（数据全部来自内存频道快照；`currentGroup` 传当前频道归一分组名）。 */
    fun showOverlay(
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
        currentGroup: String?,
    )

    /** 关闭覆盖层（Failed 强制关闭/外部接管收尾共用）。 */
    fun hideOverlay()

    /**
     * EPG 数据迟到就绪后的第三列重绑（B.2，spec §3.3「聚焦频道变化时刷新列内容」的
     * 数据迟到变体）：生产=`LiveChannelOverlay` 按当前焦点频道重建 EPG 列（未显示时
     * no-op）；测试 fake 记录调用计数。
     */
    fun rebindEpg() {}

    /** 覆盖层键位表（spec D7「覆盖层打开时键位」全量委托；返回是否消费）。 */
    fun onKeyDown(keyCode: Int): Boolean
}

    /**
     * 抽屉直播分区模型（A4.2，L-A3-9，spec §3.4）：频道信息行 + 线路行的纯数据面（JVM 可测）。
     * 渲染与分区顺序（频道信息 → 线路 → 节目单（B.2，有 EPG 才显示）→ 字幕 → 音轨）由
     * `PlayerActivity.buildLivePanelRows` 承接——字幕（`TrackSectionBuilder(includeExternal=false)`，
     * 无外挂字幕入口）与音轨复用共享外壳；无播放列表分区（VOD 专属）。
     */
    internal data class LiveDrawerModel(
        /** 频道信息主行：`[频道号] 频道名`（无号仅名；复用覆盖层 `channelTitle` 同构）。 */
        val channelTitle: String?,
        /** 频道信息次要行：分组名（空白/null → 无次要行）。 */
        val channelSubtitle: String?,
        /** 线路行（[LiveModePack.onDrawerLineSelected] 的 index 语义；回看态=空表）。 */
        val lines: List<LiveDrawerModelLine>,
        /** 节目单分区（B.2，spec §3.4；与覆盖层 EPG 列共用 [LiveEpgListModel] 输出；无 EPG=null）。 */
        val epg: LiveDrawerEpgSection? = null,
    ) {
    /** 回看态无线路分区（spec §3.4「回看态去掉线路分区，其余同」）。 */
    val hasLineSection: Boolean get() = lines.isNotEmpty()

    /**
     * 是否有频道信息分区内容（M-3/A4.2 复审）：[EMPTY] 防御模型无任何分区内容——
     * `PlayerActivity.buildLivePanelRows` 据此早返回，不渲染空「频道信息」分区头。
     */
    val hasChannelInfo: Boolean get() = this !== EMPTY

    companion object {
        /** 无控制器/Idle/Exited 的防御空模型（抽屉不应在此状态打开）。 */
        val EMPTY = LiveDrawerModel(channelTitle = null, channelSubtitle = null, lines = emptyList())
    }
}

/** 抽屉线路行：[index]=`selectLine` 目标；[label]=`线路 x/y[ · 线路名]`、失败线尾附「×」。 */
internal data class LiveDrawerModelLine(
    val index: Int,
    val label: String,
    val selected: Boolean,
    val failed: Boolean,
)

/**
 * 抽屉节目单分区（B.2，spec §3.4「与覆盖层 EPG 列共用同一多日保留窗数据源、日期分隔行
 * 与三态语义，列表窗口化并默认聚焦/滚动当前节目」）：[rows]=多日行集（日期分隔行
 * `isDateHeader=true` 渲染为不可聚焦信息行）；[focusIndex]=默认焦点（当前节目 → 下一
 * 即将开始 → 最后一个，`LiveEpgListModel.initialFocusIndex` 同源）。
 */
internal data class LiveDrawerEpgSection(
    val rows: List<LiveEpgListModel.EpgRow>,
    val focusIndex: Int,
) {
    /** 分区有无节目行（空节目表不渲染「节目单」分区头）。 */
    val hasRows: Boolean get() = rows.isNotEmpty()
}

/** [LiveOsdSurface] 生产实现：适配 [PlayerChrome]（显示面零状态，状态在 pack）。 */
private class ChromeLiveOsdSurface(private val chrome: PlayerChrome) : LiveOsdSurface {
    override fun setTop(title: CharSequence, subtitle: CharSequence?, device: CharSequence) {
        chrome.setTopText(title, device)
        chrome.setTopSubtitle(subtitle)
    }

    override fun setSpeedBadgeVisible(visible: Boolean) = chrome.setSpeedBadgeVisible(visible)
    override fun setProgressRowVisible(visible: Boolean) = chrome.setProgressRowVisible(visible)
    override fun setLiveEpg(now: CharSequence?, next: CharSequence?, progress: Float) =
        chrome.setLiveEpg(now, next, progress)
    override fun setKeyHintItems(items: List<Pair<String, String>>) = chrome.setKeyHintItems(items)
    override fun setCatchupBadge(text: CharSequence?) = chrome.setSpeedBadgeText(text ?: "")
    override fun setCatchupProgress(current: CharSequence, total: CharSequence, fraction: Float) {
        chrome.setCurrentTime(current)
        chrome.setTotalTime(total)
        chrome.setProgressFraction(fraction)
    }
    override fun showPill(text: String) = chrome.showPill(text, error = false)
    override fun showFeedback(text: String) = chrome.showFeedback(text)
    override fun hideTransientOverlays() = chrome.hideTransientOverlays()
    override fun hideOsd() = chrome.hideOsd()

    override fun showError(
        titleRes: Int,
        hintLine: String,
        primaryLabel: String?,
        onPrimary: (() -> Unit)?,
        secondaryLabel: String?,
        onSecondary: (() -> Unit)?,
    ) {
        chrome.showError(
            category = null,
            fallbackRes = titleRes,
            retryHintRes = R.string.m3_player_error_hint,
            primaryLabel = primaryLabel,
            onPrimary = onPrimary,
            hintLine = hintLine,
            secondaryLabel = secondaryLabel,
            onSecondary = onSecondary,
        )
    }

    override fun showOsd() = chrome.showOsd()
    override fun scheduleOsdHide() = chrome.scheduleOsdHide(LiveModePack.LIVE_HUD_AUTO_HIDE_MS)
}

/**
 * WaitingService（spec D5.1 / §2.4，A3a.5）：服务未装配（槽空/非 DLNA 非 AirPlay）时的
 * 主线程轮询等待。**不创建 LiveModePack/控制器**；单一等待回调，主线程每 100ms 轮询
 * 最多 3000ms。槽就绪/槽变 AirPlay/超时回调由调用方处理（toast/clearLiveSession/finish）。
 *
 * `waitingForService` 由调用方经 [onWaitingChanged] 同步；新 LIVE launch 重新 [start] 会
 * 取消旧回调（单当前轮询）。
 */
internal class LiveWaitingService(
    private val scheduler: LiveScheduler,
    private val clockMs: () -> Long,
    private val pollMs: Long = LiveModePack.WAITING_POLL_MS,
    private val timeoutMs: Long = LiveModePack.WAITING_TIMEOUT_MS,
    private val sessionProvider: () -> ReceiverSession?,
    private val onWaitingChanged: (Boolean) -> Unit,
    private val onSlotReady: () -> Unit,
    private val onAirPlayBusy: () -> Unit,
    private val onTimeout: () -> Unit,
) {
    var waiting: Boolean = false
        private set

    private var task: LiveScheduledTask? = null
    private var startMs = 0L

    fun start() {
        task?.cancel()
        task = null
        if (!waiting) {
            waiting = true
            onWaitingChanged(true)
        }
        startMs = clockMs()
        scheduleTick()
    }

    fun cancel(): Boolean {
        task?.cancel()
        task = null
        val was = waiting
        if (waiting) {
            waiting = false
            onWaitingChanged(false)
        }
        return was
    }

    private fun scheduleTick() {
        task = scheduler.schedule(pollMs) { onTick() }
    }

    private fun onTick() {
        task = null
        if (!waiting) return
        when (sessionProvider()) {
            is DlnaReceiverSessionAdapter -> {
                stopWaiting()
                onSlotReady()
            }
            is AirPlaySession -> {
                stopWaiting()
                onAirPlayBusy()
            }
            else -> {
                if (clockMs() - startMs >= timeoutMs) {
                    stopWaiting()
                    onTimeout()
                } else {
                    scheduleTick()
                }
            }
        }
    }

    private fun stopWaiting() {
        task?.cancel()
        task = null
        if (waiting) {
            waiting = false
            onWaitingChanged(false)
        }
    }
}

/**
 * 直播模式包（spec D5.1 / §2.6 / D7）：持有本 Activity 的 [LivePlaybackController] 与
 * `LivePlayerOps` 实现、等待服务轮询与统一入口/退出编排。
 *
 * A3a.5 范围：统一入口基线（记录 revision/epoch、创建控制器、槽复检、条件 stop/clear、
 * `PlayRecorder.begin(null)` 闸、`adoptRevisionAfterEntry`/`armEntryPlayback`）、目标解析
 * （holder/saved、intent extras、fallback、错误/删除退出）、WaitingService 轮询、
 * BACK/Idle/onDestroy 规则 17 退出与重建。
 *
 * A3a.6 范围（spec D7 键位 / §3.4 HUD/状态提示/错误面 / G6 键帽逐字）：
 * - [renderLiveOsd]（`PlayerActivity.renderOsd` LIVE 唯一委托）：顶栏频道名+副标
 *   `[频道号 · ]线路 x/y · 分组`（设备名次要行、无倍速徽标；时钟随 OSD 显隐走共享
 *   状态机——ux T4 spec §3.3.2，本路径 3s 自动隐藏时时钟同步隐藏，M12 常驻已推翻）；
 *   底栏 A3a 无 EPG 隐藏进度行仅键位提示；状态提示 Loading 300ms 防闪「正在换台…」、
 *   Retrying「线路重试中…」、Paused「已暂停」；Failed 错误面（CHANNEL_UNAVAILABLE→
 *   `live_error_no_line` + 键帽行 / MULTICAST→`live_error_multicast_hint`；
 *   CATCHUP_FAILED→`live_error_catchup` +「确认 重试 · 返回 回当前频道」）；
 *   状态变化/任意键显示 OSD 并 [LIVE_HUD_AUTO_HIDE_MS] 自动隐藏。
 * - [onLiveKey]（D7 主键位表，`PlayerActivity.onKeyDown` LIVE 分派委托）：
 *   上/下=换台（跨分组连续、首尾不回绕、长按 repeat 300ms 限速；Failed/回看态切相邻
 *   频道直播）、左/右=换线（端点不回绕；`Failed(CATCHUP_FAILED)`/回看态忽略）、
 *   OK=Failed 重试（Playing/Paused/Loading/Retrying=呼出频道覆盖层，A4.1 经 [LiveOverlaySurface]
 *   缝）、MENU/INFO=抽屉（`Idle` 忽略）、`MEDIA_PLAY_PAUSE`/`MEDIA_PLAY`/`MEDIA_PAUSE`=
 *   暂停/恢复/重试（路由已在控制器）；覆盖层打开时全部键按覆盖层键位表委托（spec D7）。
 *   BACK 层级（回看态→回当前频道；覆盖层/抽屉由 `PlayerActivity` 面板态承接）在 [handleBack]。
 */
class LiveModePack internal constructor(
    private val host: LiveEntryHost,
    private val data: LiveEntryDataOps,
    private val io: Executor,
    private val scheduler: LiveScheduler,
    private val clockMs: () -> Long,
    private val playerOpsFactory: (ExoPlayerPort?) -> LivePlayerOps,
    private val sessionOpsFactory: (CastSession) -> LiveSessionOps,
    private val sessionOpsRelease: (LiveSessionOps) -> Unit,
    private val recordBegin: (RecordContext?) -> Unit,
    private val refreshNotification: () -> Unit,
    private val waitingPollMs: Long = WAITING_POLL_MS,
    private val waitingTimeoutMs: Long = WAITING_TIMEOUT_MS,
) {

    constructor(activity: PlayerActivity) : this(
        host = ActivityLiveEntryHost(activity),
        data = AndroidLiveEntryDataOps(activity),
        io = LiveIoExecutor.single,
        scheduler = HandlerLiveScheduler(),
        clockMs = { System.currentTimeMillis() },
        playerOpsFactory = { port -> ExoPortLivePlayerOps(port) },
        sessionOpsFactory = { cast -> CastSessionLiveSessionOps(cast) },
        sessionOpsRelease = { ops -> (ops as CastSessionLiveSessionOps).release() },
        recordBegin = { ctx -> PlayRecorder.begin(ctx) },
        refreshNotification = { ReceiverService.refreshLiveNotification() },
    )

    /** 当前 LIVE 控制器（入口取得会话后即创建；Waiting/退出后为 null）。 */
    val controller: LivePlaybackController?
        get() = currentController

    /** 等待服务装配中（主线程轮询）：渲染/输入/OSD 早退依据。 */
    var waitingForService: Boolean = false
        private set

    /** 当前入口是否已进入 Exited（onDestroy 仅未 Exited 清理；已 Exited 只 release）。 */
    internal val isExited: Boolean
        get() = exited

    private sealed interface EntryRequest {
        data class NewLaunch(val target: LiveEntry.LiveEntryTarget?) : EntryRequest
        data class Rebuild(val savedContext: LivePlaybackContext?) : EntryRequest
    }

    private data class PendingMemory(
        val sourceId: String,
        val channelKey: String,
        val lineUrl: String?,
        val lineLabel: String?,
    )

    private class EntryBaseline(
        val adapter: DlnaReceiverSessionAdapter,
        val castSession: CastSession,
        val sessionOps: LiveSessionOps,
        val playerOps: LivePlayerOps,
        val entryRevision: Long,
        val clearedRevision: Long,
        val entryEpoch: Long,
    )

    private sealed interface ResolvedTarget {
        data class Success(
            val source: LiveSource,
            val channels: List<LiveChannel>,
            val channelKey: String,
            val lineIdx: Int,
            val catchupProgram: EpgProgram?,
            val catchupUrl: String?,
        ) : ResolvedTarget

        data object SourceDeleted : ResolvedTarget
        data object SnapshotFailed : ResolvedTarget
        data object NoChannels : ResolvedTarget
        data object TargetMissing : ResolvedTarget
    }

    private var request: EntryRequest? = null
    @Volatile
    private var released = false
    private var exited = false
    @Volatile
    private var destroying = false
    private var entryToken = 0L
    private val waitingService = LiveWaitingService(
        scheduler = scheduler,
        clockMs = clockMs,
        pollMs = waitingPollMs,
        timeoutMs = waitingTimeoutMs,
        sessionProvider = { host.currentSession() },
        onWaitingChanged = { waiting ->
            waitingForService = waiting
            host.onWaitingChanged(waiting)
        },
        onSlotReady = {
            if (!released && !destroying) beginEntry()
        },
        onAirPlayBusy = { handleAirPlayBusy() },
        onTimeout = { handleWaitingTimeout() },
    )

    private var currentController: LivePlaybackController? = null
    private var currentSessionOps: LiveSessionOps? = null
    private var currentPlayerOps: LivePlayerOps? = null
    private var currentAdapter: DlnaReceiverSessionAdapter? = null
    private var currentCastSession: CastSession? = null
    private var controllerSourceId: String? = null
    private var preemptListener: ((String, Long) -> Unit)? = null

    private var memoryLast: PendingMemory? = null
    private var lastMemoryWriteMs = 0L
    private var hasMemoryWrite = false

    // ------------------------------------------------------------------ A3a.6 OSD/键位状态

    /** 入口成功的频道快照（adjacent 换台/HUD 数据源；`adoptEntryTarget` 成功后写入）。 */
    private var entryChannels: List<LiveChannel> = emptyList()

    /**
     * 频道表代数（A4.2 复审 ②/M-2）：[entryChannels] 每次入场赋值即递增——
     * [groupRowsCached] 按此缓存分组行（入场后不可变，同 revision 重算纯重复）。
     */
    private var entryChannelsRevision: Int = 0

    /** [groupRowsCached] 的缓存体（revision 未变直接复用同一实例）。 */
    private var cachedGroupRowsRevision: Int = -1
    private var cachedGroupRows: List<LiveChannelMenuModel.GroupRow> = emptyList()

    /** 上一次渲染的控制器状态（状态变化→显示 OSD + 3s 自动隐藏/调度防闪 pill/回看结束检测）。 */
    private var lastRenderedHudState: LivePlaybackState? = null

    /** 直播底栏键位提示已装配的主态种类（null=未装配；主态/回看态文案不同按种类重装——B.3）。 */
    private var keyHintKind: Boolean? = null

    /** 上次换台时刻（UP/DOWN 长按/连发 [LIVE_CHANNEL_REPEAT_MS] 限速；MIN_VALUE=未限速）。 */
    private var lastChannelStepMs = Long.MIN_VALUE

    /** Loading「正在换台…」防闪延迟任务（300ms 到点复查仍 Loading 才显示）。 */
    private var statusPillTask: LiveScheduledTask? = null

    /** 用户键位/BACK 主动退出回看标记（抑制「回看结束」反馈——该反馈仅自然播完显示）。 */
    private var catchupExitByUser = false

    /**
     * 回看 ±10s seek（B.3，spec §3.3）：300ms 防抖窗内逐次累积（长按 repeat 逐次叠加），
     * 窗静默后一次提交 `LivePlayerOps.seekTo`（夹 `[0,durationMs()]`；提交时复查仍回看态，
     * 已退出回看即丢弃——不打到直播流）。
     */
    private var catchupSeekTask: LiveScheduledTask? = null
    private var pendingCatchupSeekMs = 0L

    // ------------------------------------------------------------------ B.2 EPG 数据（spec §6 缓存读取）

    /**
     * 入口后异步读取的 EPG 缓存（spec §6 `LiveCache.readEpg`；null=未配置 EPG/无缓存/
     * 读取失败）。**stale 只标记不自动拉取**——展示侧以 [LiveHudModel.displayPrograms]
     * 过滤为空表（过期不显示假数据，brief L-B-2）。
     */
    private var epgEntry: LiveCache.EpgCacheEntry? = null

    /** [epgEntry] 版本（[applyEpgEntry] 递增；覆盖层打开中迟到就绪经 renderLiveOsdSurface 重绑）。 */
    private var epgRevision: Long = 0

    /** 覆盖层已重绑到的 [epgRevision]（renderLiveOsdSurface 重评缝）。 */
    private var overlayEpgRevision: Long = 0

    /**
     * A1.4 挂账清账（spec §2.2 规则 12）：未知/不支持 catchup token 原样保留 + URL 构造
     * 失败的**脱敏** debug 日志缝——生产=android Log.d（tag 与 `PlayerActivity:*` 日志
     * 过滤面一致，token 经 [sanitizeCatchupTokenForLog] 掩码、绝不记录 URL/模板原文）；
     * JVM 测试注入记录器钉住。
     */
    internal var catchupLogSink: ((String) -> Unit)? = null

    // ------------------------------------------------------------------ entry API

    /** 新 launch 统一入口目标（intent extras 解析产物；null 表示目标缺失）。 */
    fun startEntry(target: LiveEntry.LiveEntryTarget?) {
        if (released) return
        request = EntryRequest.NewLaunch(target)
        beginEntry()
    }

    /** D3 规则 2 同 launch 重建：目标上下文取 holder 优先、saved 兜底（holder 缺失时回填）。 */
    fun startEntryForRebuild(savedContext: LivePlaybackContext?) {
        if (released) return
        request = EntryRequest.Rebuild(savedContext)
        beginEntry()
    }

    /**
     * BACK 分发（LIVE 模式，D7 层级）：
     * - Waiting：取消轮询 + `clearLiveSession()` + `finishToLiveTab()`（无控制器）；
     * - Idle（快照加载中）：控制器 `exitEntry(BACK)` 置 Exited/release，取消加载（不二次 stop/clear）；
     * - 回看态（含回看 Loading/Retrying/Failed(CATCHUP_FAILED)）：`exitCatchup()` 回当前频道
     *   直播（不退出直播；A3a.6）；
     * - 活跃：控制器规则 17 退出（flush → 条件 stop/clear → clearLiveSession → Exited → finish）。
     * 覆盖层/抽屉层级由 `PlayerActivity` 面板态/A4 接入（本方法不含）。
     */
    fun handleBack(): Boolean {
        if (released) return false
        if (waitingForService) {
            waitingService.cancel()
            LiveSessionHolder.clearLiveSession()
            exited = true
            host.finishToLiveTab()
            return true
        }
        val controller = currentController
        if (controller != null) {
            when {
                controller.state is LivePlaybackState.Exited -> return true
                controller.state is LivePlaybackState.Idle -> controller.exitEntry(LiveExitReason.BACK)
                isCatchupState(controller.state) -> {
                    catchupExitByUser = true
                    controller.exitCatchup()
                }
                else -> controller.exitBack()
            }
            return true
        }
        if (!exited) {
            entryToken += 1L
            LiveSessionHolder.clearLiveSession()
            exited = true
            host.finishToLiveTab()
        }
        return true
    }

    /**
     * Activity onDestroy（LIVE）：仅未 Exited 时按规则 17 清理并 `clearLiveSession()`；
     * 已 Exited 只 release（不写 holder/不刷新通知）。Waiting/Idle 取消回调并清 holder；
     * 绝不 `finishToLiveTab()`/不设 `pendingReturnLiveTab`。
     */
    fun onDestroyCleanup() {
        if (released) return
        destroying = true
        if (waitingForService) {
            waitingService.cancel()
            LiveSessionHolder.clearLiveSession()
            releasePlaybackResources()
            exited = true
            released = true
            return
        }
        val controller = currentController
        if (controller != null) {
            when {
                controller.state is LivePlaybackState.Exited -> {
                    // 已 Exited：只 release，不触碰 holder/通知。
                    releasePlaybackResources()
                    exited = true
                }
                controller.state is LivePlaybackState.Idle -> {
                    entryToken += 1L
                    controller.exitEntry(LiveExitReason.BACK)
                }
                else -> controller.exitBack()
            }
            if (!exited) {
                releasePlaybackResources()
                LiveSessionHolder.clearLiveSession()
                exited = true
            }
        } else {
            entryToken += 1L
            if (!exited) {
                LiveSessionHolder.clearLiveSession()
                releasePlaybackResources()
                exited = true
            } else {
                releasePlaybackResources()
            }
        }
        cancelWaitingInternal()
        released = true
    }

    /**
     * 释放本包资源（Activity 切 VOD / enterVodAfterLiveTakeover / 外部接管后）：取消等待回调与
     * 在途加载令牌、释放控制器与 CastSession 桥接、注销预抢占监听；**不写 holder、不
     * stop/clear 会话、不 finish**（holder/来源由 Activity 处理）。
     */
    fun release() {
        if (released) return
        released = true
        entryToken += 1L
        waitingService.cancel()
        cancelStatusPillTask()
        catchupSeekTask?.cancel()
        catchupSeekTask = null
        pendingCatchupSeekMs = 0L
        currentController?.release()
        currentController = null
        flushPendingMemory()
        currentSessionOps?.let { ops -> runCatching { sessionOpsRelease(ops) } }
        currentSessionOps = null
        currentPlayerOps = null
        currentAdapter = null
        currentCastSession = null
        controllerSourceId = null
        unregisterPreempt()
    }

    // ------------------------------------------------------------------ entry flow

    private fun beginEntry() {
        if (released) return
        destroying = false
        cancelWaitingInternal()
        entryToken += 1L
        val token = entryToken
        releasePlaybackResources()
        exited = false
        val req = request ?: return

        val rebuildContext = if (req is EntryRequest.Rebuild) {
            val holderCtx = LiveSessionHolder.context
            val ctx = holderCtx ?: req.savedContext
            if (ctx != null && holderCtx == null) {
                LiveSessionHolder.context = ctx
                refreshNotification()
            }
            ctx
        } else {
            null
        }
        // holder/saved 均缺失（重建）旧会话已由 onDestroy 清理，不二次 stop/clear；
        // 新 launch 目标畸形（target==null）仍先走入口基线清旧会话，再按目标缺失退出。
        if (req is EntryRequest.Rebuild && rebuildContext == null) {
            handleTargetMissingExit()
            return
        }

        var attempts = 0
        while (true) {
            if (released || destroying) return
            val current = host.currentSession()
            if (current !is DlnaReceiverSessionAdapter) {
                if (current is AirPlaySession) {
                    handleAirPlayBusy()
                } else {
                    enterWaiting()
                }
                return
            }
            val castSession = current.castSession
            val entryRevision = castSession.playbackRevision
            val entryEpoch = LivePreemption.beginLiveSession()

            // 槽复检 #1：beginLiveSession 后、注册控制器监听前
            val recheck = host.currentSession()
            if (recheck !== current) {
                when {
                    recheck is AirPlaySession -> {
                        handleAirPlayBusy()
                        return
                    }
                    recheck is DlnaReceiverSessionAdapter -> {
                        attempts += 1
                        if (attempts > MAX_SLOT_RECHECKS) {
                            enterWaiting()
                            return
                        }
                        continue
                    }
                    else -> {
                        enterWaiting()
                        return
                    }
                }
            }

            val playerOps = playerOpsFactory(host.currentPlayerPort())
            val sessionOps = sessionOpsFactory(castSession)
            val initialSourceId = initialSourceId(req, rebuildContext)
            val placeholderSource = LiveSource(
                id = initialSourceId,
                name = "",
                url = "",
                format = LiveSourceFormat.AUTO,
            )
            val controller = LivePlaybackController(
                session = sessionOps,
                playerOps = playerOps,
                source = placeholderSource,
                channels = emptyList(),
                scheduler = scheduler,
                initialRevision = entryRevision,
                clockMs = clockMs,
                onStateChanged = { },
                onContextChanged = { ctx -> onControllerContext(ctx) },
                onMemoryPlaying = { key, url, label -> onControllerMemoryPlaying(key, url, label) },
                onMemoryFlush = { key, url, label -> onControllerMemoryFlush(key, url, label) },
                onExitRequested = { reason -> onControllerExit(reason) },
                entryEpoch = entryEpoch,
                // B.2 复审 I-2：回看主路径（覆盖层/抽屉 EPG OK → controller.selectCatchup）
                // 接 A1.4 挂账脱敏日志——与入口直入回看路径（buildCatchupUrl）同缝同脱敏。
                onUnsupportedCatchupToken = { token ->
                    logCatchupDiagnostics("catchup token passthrough (sanitized): " + sanitizeCatchupTokenForLog(token))
                },
            )
            currentAdapter = current
            currentCastSession = castSession
            currentSessionOps = sessionOps
            currentPlayerOps = playerOps
            currentController = controller
            controllerSourceId = initialSourceId

            // 复检通过后注册预抢占监听（release 注销）。
            val listener: (String, Long) -> Unit = { reason, dispatchEpoch ->
                controller.onPreempted(reason, dispatchEpoch)
            }
            preemptListener = listener
            LivePreemptionBus.register(listener)

            // 清旧会话/占位（先于目标解析）：条件 stop → 条件 clear（失败按规则 16 外部接管）
            if (!sessionOps.stopInternalIfRevision(entryRevision)) {
                controller.exitEntry(LiveExitReason.EXTERNAL_TAKEOVER)
                return
            }
            val clearedRevision = sessionOps.clearPlaybackIfRevision(entryRevision)
            if (clearedRevision == null) {
                controller.exitEntry(LiveExitReason.EXTERNAL_TAKEOVER)
                return
            }
            controller.adoptRevisionAfterEntry(clearedRevision)
            // 历史闸：仅在条件清理成功后、首次 setUri 前调用
            recordBegin(null)
            // 立即置 ownPlayIssued=true（Idle/慢快照期间外部 URI 即判接管）
            controller.armEntryPlayback(ownPlayIssued = true, pendingUrls = emptySet())

            launchTargetResolution(
                token = token,
                req = req,
                rebuildContext = rebuildContext,
                baseline = EntryBaseline(
                    adapter = current,
                    castSession = castSession,
                    sessionOps = sessionOps,
                    playerOps = playerOps,
                    entryRevision = entryRevision,
                    clearedRevision = clearedRevision,
                    entryEpoch = entryEpoch,
                ),
            )
            return
        }
    }

    private fun initialSourceId(req: EntryRequest, rebuildContext: LivePlaybackContext?): String =
        when (req) {
            is EntryRequest.NewLaunch -> req.target?.sourceId.orEmpty()
            is EntryRequest.Rebuild -> rebuildContext?.sourceId.orEmpty()
        }

    private fun launchTargetResolution(
        token: Long,
        req: EntryRequest,
        rebuildContext: LivePlaybackContext?,
        baseline: EntryBaseline,
    ) {
        io.execute {
            val resolved = try {
                resolveTargetOnIo(req, rebuildContext)
            } catch (_: Throwable) {
                ResolvedTarget.SnapshotFailed
            }
            if (released || destroying) return@execute
            host.postMain {
                if (released || destroying || token != entryToken) return@postMain
                onTargetResolved(baseline, resolved)
            }
        }
    }

    private fun resolveTargetOnIo(
        req: EntryRequest,
        rebuildContext: LivePlaybackContext?,
    ): ResolvedTarget {
        val sourceId: String
        val explicitChannelKey: String?
        val explicitLineUrl: String?
        val explicitLineLabel: String?
        val catchupProgram: EpgProgram?

        when (req) {
            is EntryRequest.Rebuild -> {
                val ctx = rebuildContext ?: return ResolvedTarget.TargetMissing
                sourceId = ctx.sourceId
                explicitChannelKey = ctx.channelKey
                explicitLineUrl = ctx.lineUrl
                explicitLineLabel = ctx.label
                catchupProgram = if (ctx.isCatchup) ctx.catchupProgram else null
            }
            is EntryRequest.NewLaunch -> {
                val target = req.target ?: return ResolvedTarget.TargetMissing
                sourceId = target.sourceId
                explicitChannelKey = target.channelKey
                explicitLineUrl = target.lineUrl
                explicitLineLabel = null
                catchupProgram = if (target.catchupStartMs != null &&
                    target.catchupEndMs != null &&
                    !target.catchupTitle.isNullOrBlank()
                ) {
                    EpgProgram(
                        channelTvgId = "",
                        startMs = target.catchupStartMs,
                        endMs = target.catchupEndMs,
                        title = target.catchupTitle,
                    )
                } else {
                    null
                }
            }
        }

        val source = data.getSource(sourceId) ?: return ResolvedTarget.SourceDeleted
        val snapshot = runCatching { data.readSnapshot(source) }.getOrNull()
            ?: return ResolvedTarget.SnapshotFailed
        if (snapshot.channels.isEmpty()) return ResolvedTarget.NoChannels

        val requestedKey = explicitChannelKey?.takeIf { it.isNotBlank() }
        val requestedChannel = requestedKey?.let { key -> snapshot.channels.firstOrNull { it.key == key } }
        val channel = requestedChannel ?: fallbackChannel(source, snapshot.channels)
        // 防御（解析器已拒绝零线路频道；复审 minor 2）：选中零线路频道等同「源无频道」
        // NoChannels 错误退出，不得在下方 lines[lineIdx] 抛 IOOBE 被映射成快照失败文案。
        if (channel.lines.isEmpty()) return ResolvedTarget.NoChannels
        val channelMatched = requestedChannel != null

        val preferredUrl = if (channelMatched) explicitLineUrl else null
        val preferredLabel = if (req is EntryRequest.Rebuild && channelMatched) explicitLineLabel else null
        val lineIdx = resolveLineIndex(channel, preferredUrl, preferredLabel, source)
        val chosenLine = channel.lines[lineIdx]

        var resolvedProgram: EpgProgram? = catchupProgram?.let { prog ->
            prog.copy(channelTvgId = channel.tvgId?.trim()?.lowercase() ?: "")
        }
        val catchupUrl = resolvedProgram?.let { prog -> buildCatchupUrl(channel, chosenLine, prog) }
        if (catchupUrl == null) resolvedProgram = null

        return ResolvedTarget.Success(
            source = source,
            channels = snapshot.channels,
            channelKey = channel.key,
            lineIdx = lineIdx,
            catchupProgram = resolvedProgram,
            catchupUrl = catchupUrl,
        )
    }

    private fun fallbackChannel(source: LiveSource, channels: List<LiveChannel>): LiveChannel {
        val last = source.lastChannelKey
        if (!last.isNullOrBlank()) {
            channels.firstOrNull { it.key == last }?.let { return it }
        }
        return channels.first()
    }

    private fun resolveLineIndex(
        channel: LiveChannel,
        preferredUrl: String?,
        preferredLabel: String?,
        source: LiveSource,
    ): Int {
        val lines = channel.lines
        if (preferredUrl != null) {
            val idx = lines.indexOfFirst { it.url == preferredUrl }
            if (idx >= 0) return idx
        }
        if (preferredLabel != null) {
            val idx = lines.indexOfFirst { it.label == preferredLabel }
            if (idx >= 0) return idx
        }
        source.lastLineUrl?.let { url ->
            val idx = lines.indexOfFirst { it.url == url }
            if (idx >= 0) return idx
        }
        source.lastLineLabel?.let { label ->
            val idx = lines.indexOfFirst { it.label == label }
            if (idx >= 0) return idx
        }
        return 0
    }

    private fun buildCatchupUrl(channel: LiveChannel, line: LiveLine, program: EpgProgram): String? {
        val info = channel.catchup ?: return null
        if (info.days <= 0) return null
        val now = clockMs()
        if (program.endMs > now) return null
        if (program.endMs < now - info.days.toLong() * DAY_MS) return null
        val url = runCatching {
            CatchupUrlBuilder.build(line.url, info, program, now) { token ->
                // A1.4 挂账清账（spec §2.2 规则 12）：未知/不支持 token 原样保留 + 脱敏 debug 日志。
                logCatchupDiagnostics("catchup token passthrough (sanitized): " + sanitizeCatchupTokenForLog(token))
            }
        }.getOrNull()
        if (url == null) {
            // 构造/校验失败（模板非法/输出 scheme-host-空白拒绝）：脱敏记录上下文，
            // 不含 URL/模板原文（凭据脱敏）；回看静默降级为直播。
            logCatchupDiagnostics(
                "catchup url build failed (sanitized): mode=" + info.mode.name + " days=" + info.days,
            )
        }
        return url
    }

    /** catchup 诊断日志（A1.4 挂账）：生产 Log.d（`PlayerActivity:*` 过滤面），测试经 [catchupLogSink]。 */
    private fun logCatchupDiagnostics(message: String) {
        val sink = catchupLogSink
        if (sink != null) {
            sink(message)
        } else {
            Log.d(TAG, message)
        }
    }

    private fun onTargetResolved(baseline: EntryBaseline, resolved: ResolvedTarget) {
        if (released || destroying || host.isActivityDestroyed()) return
        val controller = currentController
        when (resolved) {
            ResolvedTarget.SourceDeleted -> {
                if (controller != null) controller.exitEntry(LiveExitReason.SOURCE_DELETED)
                else failEntryExit()
            }
            ResolvedTarget.SnapshotFailed -> {
                host.toastRes(R.string.m3_live_form_err_preview_failed)
                if (controller != null) controller.exitEntry(LiveExitReason.SNAPSHOT_FAILED)
                else failEntryExit()
            }
            ResolvedTarget.NoChannels -> {
                host.toastRes(R.string.live_error_no_channels)
                if (controller != null) controller.exitEntry(LiveExitReason.NO_CHANNEL)
                else failEntryExit()
            }
            ResolvedTarget.TargetMissing -> {
                if (controller != null) controller.exitEntry(LiveExitReason.TARGET_MISSING)
                else failEntryExit()
            }
            is ResolvedTarget.Success -> startResolvedTarget(baseline, resolved)
        }
    }

    private fun failEntryExit() {
        releasePlaybackResources()
        LiveSessionHolder.clearLiveSession()
        exited = true
        host.finishToLiveTab()
    }

    private fun handleTargetMissingExit() {
        releasePlaybackResources()
        LiveSessionHolder.clearLiveSession()
        exited = true
        host.finishToLiveTab()
    }

    private fun startResolvedTarget(
        baseline: EntryBaseline,
        resolved: ResolvedTarget.Success,
    ) {
        // 槽复检 #2：首帧 setUriIfRevision 前（均不再用旧适配器起播）
        val current = host.currentSession()
        if (current !== baseline.adapter) {
            releasePlaybackResources()
            when {
                current is AirPlaySession -> handleAirPlayBusy()
                current is DlnaReceiverSessionAdapter -> beginEntry()
                else -> enterWaiting()
            }
            return
        }

        val controller = currentController ?: return
        val channel = resolved.channels.first { it.key == resolved.channelKey }
        val chosenLine = channel.lines[resolved.lineIdx]
        val effectiveSource = resolved.source.copy(
            lastLineUrl = chosenLine.url,
            lastLineLabel = chosenLine.label,
        )
        controllerSourceId = effectiveSource.id
        controller.adoptEntryTarget(effectiveSource, resolved.channels)
        adoptEntryChannels(resolved.channels)

        val pendingUrls = mutableSetOf<String>()
        pendingUrls.add(chosenLine.url)
        resolved.catchupUrl?.let { pendingUrls.add(it) }
        controller.armEntryPlayback(ownPlayIssued = true, pendingUrls = pendingUrls)

        controller.selectChannel(resolved.channelKey, SelectReason.RESTORE)
        resolved.catchupProgram?.let { program -> controller.selectCatchup(program) }
        if (released || destroying || exited) return
        loadEpgAsync(resolved.source)
    }

    /**
     * EPG 缓存异步装载（B.2，spec §6）：**不阻塞入口**（目标解析/首帧 setUri 优先，L-A4-4
     * 打开耗时口径外）；IO 线程 `readEpg` → 主线程 [applyEpgEntry]（entryToken 复查丢弃
     * 退出后的迟到回调）。读取失败静默降级为无 EPG（HUD/节目单/第三列随之隐藏）。
     */
    private fun loadEpgAsync(source: LiveSource) {
        val token = entryToken
        io.execute {
            val entry = try {
                data.readEpg(source)
            } catch (_: Throwable) {
                null
            }
            host.postMain {
                if (released || destroying || token != entryToken) return@postMain
                applyEpgEntry(entry)
            }
        }
    }

    /**
     * [epgEntry] 应用缝（生产=loadEpgAsync 回调；JVM 测试模拟 EPG 迟到就绪同缝注入）：
     * 同一实例（含重复 null——释放重置后 readEpg 空结果）跳过，revision 不递增
     * （覆盖层重评面不空转）；数据变化（含真实 EPG→缓存消失）才递增。
     */
    internal fun applyEpgEntry(entry: LiveCache.EpgCacheEntry?) {
        if (entry === epgEntry) return
        epgEntry = entry
        epgRevision += 1
    }

    private fun handleAirPlayBusy() {
        cancelWaitingInternal()
        releasePlaybackResources()
        LiveSessionHolder.clearLiveSession()
        host.toastRes(R.string.live_error_airplay_busy)
        exited = true
        host.finishToLiveTab()
    }

    // ------------------------------------------------------------------ WaitingService

    private fun enterWaiting() {
        if (released || destroying) return
        waitingService.cancel()
        host.startReceiverService()
        waitingService.start()
    }

    private fun cancelWaitingInternal() {
        waitingService.cancel()
    }

    private fun handleWaitingTimeout() {
        host.toastRes(R.string.live_error_service_timeout)
        LiveSessionHolder.clearLiveSession()
        exited = true
        host.finishToLiveTab()
    }

    // ------------------------------------------------------------------ controller callbacks

    private fun onControllerContext(ctx: LivePlaybackContext?) {
        LiveSessionHolder.context = ctx
        if (ctx != null) refreshNotification()
    }

    private fun onControllerMemoryPlaying(channelKey: String, lineUrl: String, lineLabel: String?) {
        val sourceId = controllerSourceId ?: return
        memoryLast = PendingMemory(sourceId, channelKey, lineUrl, lineLabel)
        val now = clockMs()
        if (!hasMemoryWrite || now - lastMemoryWriteMs >= MEMORY_WRITE_INTERVAL_MS) {
            data.updateMemory(sourceId, channelKey, lineUrl, lineLabel)
            lastMemoryWriteMs = now
            hasMemoryWrite = true
        }
    }

    private fun onControllerMemoryFlush(channelKey: String, lineUrl: String?, lineLabel: String?) {
        val sourceId = controllerSourceId ?: memoryLast?.sourceId ?: return
        data.updateMemory(sourceId, channelKey, lineUrl, lineLabel)
        memoryLast = null
    }

    private fun flushPendingMemory() {
        val pending = memoryLast ?: return
        memoryLast = null
        data.updateMemory(pending.sourceId, pending.channelKey, pending.lineUrl, pending.lineLabel)
    }

    private fun onControllerExit(reason: LiveExitReason) {
        // 任何退出都使在途目标解析结果作废（慢快照外部接管/Idle BACK 不触碰后续流）。
        entryToken += 1L
        exited = true
        when (reason) {
            LiveExitReason.EXTERNAL_TAKEOVER -> {
                releasePlaybackResources()
                if (destroying) {
                    LiveSessionHolder.clearLiveSession()
                } else {
                    host.enterVodAfterLiveTakeover()
                }
            }
            LiveExitReason.DLNA_STOP -> {
                LiveSessionHolder.clearLiveSession()
                releasePlaybackResources()
                if (!destroying) host.finishToLiveTab()
            }
            LiveExitReason.AIRPLAY_PREEMPT -> {
                LiveSessionHolder.clearLiveSession()
                releasePlaybackResources()
                if (!destroying) host.finishFromLivePreempt()
            }
            else -> {
                LiveSessionHolder.clearLiveSession()
                releasePlaybackResources()
                if (!destroying) host.finishToLiveTab()
            }
        }
    }

    // ------------------------------------------------------------------ A3a.6 OSD/HUD/键位/错误面

    /**
     * 直播 OSD 渲染（`PlayerActivity.renderOsd` LIVE 唯一委托，spec §3.4；waiting 期由
     * 调用方入口早退，本函数再守卫一道）。[session] 为当前 DLNA 会话（A3a 未直接消费——
     * 回看进度/EPG 行属 MVP-B，A4 覆盖层复用同签名）。[overlay] 为 A4.1 频道覆盖层
     * （非 null 时直播错误 `Failed` 强制关闭覆盖层再显示错误面，spec §3.3 互斥层级）。
     */
    fun renderLiveOsd(
        chrome: PlayerChrome,
        session: CastSession?,
        state: LivePlaybackState,
        overlay: LiveChannelOverlay? = null,
    ) {
        renderLiveOsdSurface(ChromeLiveOsdSurface(chrome), state, overlay)
    }

    /** [renderLiveOsd] 的可测缝（[LiveOsdSurface] 注入；语义同上）。 */
    internal fun renderLiveOsdSurface(
        surface: LiveOsdSurface,
        state: LivePlaybackState,
        overlay: LiveOverlaySurface? = null,
    ) {
        if (waitingForService) return
        if (state is LivePlaybackState.Exited) return

        val hud = liveHud(state)
        val catchup = state.catchupOrNull()
        // 顶栏：直播=频道名 + 副标 `[频道号 · ]线路 x/y · 分组`；回看（B.3，spec §3.4）=
        // 节目名 + 「回看」徽标 + 频道名副标。设备名次要行恒保留。
        surface.setTop(
            title = if (catchup != null) {
                catchup.program.title.trim().takeIf { it.isNotEmpty() } ?: hud?.channelName.orEmpty()
            } else {
                hud?.channelName.orEmpty()
            },
            subtitle = if (catchup != null) hud?.channelName else hudSubtitle(hud),
            device = host.deviceName(),
        )
        if (catchup != null) {
            // 回看徽标（复用 speedBadge 槽位：accent 圆角胶囊；LIVE 态徽标所有权归本包）
            surface.setCatchupBadge(host.stringRes(R.string.live_epg_catchup_badge))
            surface.setSpeedBadgeVisible(true)
        } else {
            surface.setSpeedBadgeVisible(false)
        }
        // 底栏进度行（B.3）：仅回看 Playing/Paused 且 durationMs()>0 显示「当前/总时长+
        // 已播占比」（±10s seek 数据同源）；Loading/Retrying 期 playerOps 仍是上一路流
        // 的缓存读数（run-2 实录：残留 00:12/05:00 假数据）——隐藏；直播（A3a 无 EPG）/
        // 未知时长回看隐藏——不显示假数据。
        val durationMs = if (catchup != null &&
            (state is LivePlaybackState.Playing || state is LivePlaybackState.Paused)
        ) {
            currentPlayerOps?.durationMs() ?: 0L
        } else {
            0L
        }
        if (catchup != null && durationMs > 0L) {
            val positionMs = (currentPlayerOps?.positionMs() ?: 0L).coerceIn(0L, durationMs)
            surface.setProgressRowVisible(true)
            surface.setCatchupProgress(
                current = formatCatchupTime(positionMs),
                total = formatCatchupTime(durationMs),
                fraction = positionMs.toFloat() / durationMs.toFloat(),
            )
        } else {
            surface.setProgressRowVisible(false)
        }
        // B.2（spec §3.4）：EPG HUD 行——当前节目（标题+只读进度细条）/下一节目；
        // 无 EPG/过期（displayPrograms 过滤后空表）→ 整行隐藏，不显示假数据。
        val nowProgram = hud?.nowProgram
        surface.setLiveEpg(
            now = nowProgram?.title,
            next = hud?.nextProgram?.let { host.stringResFormatted(R.string.live_hud_epg_next, listOf(it.title)) },
            progress = if (nowProgram != null) LiveHudModel.programProgress(nowProgram, clockMs()) else 0f,
        )
        // 键位提示按主态/回看态种类装配（B.3：文案与顺序不同——回看态残留直播文案即错）
        val wantCatchupHints = catchup != null
        if (keyHintKind != wantCatchupHints) {
            surface.setKeyHintItems(liveKeyHintItems(wantCatchupHints))
            keyHintKind = wantCatchupHints
        }
        // B.2：EPG 数据迟到就绪（覆盖层打开中）→ 恰一次重绑第三列（revision 重评）。
        if (overlay != null && overlayEpgRevision != epgRevision) {
            overlayEpgRevision = epgRevision
            overlay.rebindEpg()
        }

        val changed = state != lastRenderedHudState
        if (changed) {
            val prev = lastRenderedHudState
            lastRenderedHudState = state
            onHudStateChanged(surface, state)
            onHudTransitionFeedback(surface, prev, state)
        }
        when (state) {
            is LivePlaybackState.Idle -> surface.hideTransientOverlays() // 入口快照加载中无状态面
            is LivePlaybackState.Loading -> Unit // 「正在换台…」由 300ms 防闪任务显示
            is LivePlaybackState.Retrying -> surface.showPill(host.stringRes(R.string.live_status_retrying))
            is LivePlaybackState.Paused -> surface.showPill(host.stringRes(R.string.live_status_paused))
            is LivePlaybackState.Playing -> {
                cancelStatusPillTask()
                surface.hideTransientOverlays()
            }
            is LivePlaybackState.Failed -> {
                // A4.1（spec §3.3）：仅进入 Failed 时强制关闭先前打开的覆盖层（错误面优先）；
                // 已处于 Failed 时由用户经抽屉或错误页「频道列表」主动打开覆盖层，不再强关。
                if (changed) overlay?.hideOverlay()
                showErrorFace(surface, state, overlay)
            }
            is LivePlaybackState.Exited -> Unit
        }
    }

    /** 状态变化：唤出 OSD + 重排 [LIVE_HUD_AUTO_HIDE_MS] 自动隐藏；Loading 另调度防闪 pill。 */
    private fun onHudStateChanged(surface: LiveOsdSurface, state: LivePlaybackState) {
        cancelStatusPillTask()
        if (state is LivePlaybackState.Failed) return // 错误面为持久说明面（errorView 不随 OSD 隐）
        surface.showOsd()
        surface.scheduleOsdHide()
        if (state is LivePlaybackState.Loading) {
            // spec §3.4 防闪：延迟 300ms 再显示，到点复查仍 Loading（快速完成从未显示）
            statusPillTask = scheduler.schedule(LIVE_LOADING_PILL_DELAY_MS) {
                statusPillTask = null
                if (currentController?.state is LivePlaybackState.Loading) {
                    surface.showPill(host.stringRes(R.string.live_status_switching))
                }
            }
        }
    }

    /** 回看自然播完（前一状态带回看、新状态同频道无回看）→ HUD 反馈「回看结束」一次。 */
    private fun onHudTransitionFeedback(
        surface: LiveOsdSurface,
        prev: LivePlaybackState?,
        current: LivePlaybackState,
    ) {
        val suppress = catchupExitByUser
        catchupExitByUser = false
        if (suppress) return
        val prevCatchup = prev?.catchupOrNull() ?: return
        if (current.catchupOrNull() != null) return
        if (prev.channelKeyOrNull() != current.channelKeyOrNull()) return
        // 自然播完由控制器 PortEvent.Ended→exitCatchup 自动落地；用户 BACK/键位退出已在
        // 事件点置 catchupExitByUser 抑制。
        surface.showFeedback(host.stringRes(R.string.live_catchup_ended))
    }

    /** 回看态判定（BACK 层级第 3 层：回看 Loading/Retrying/Playing/Paused/Failed(CATCHUP_FAILED)）。 */
    private fun isCatchupState(state: LivePlaybackState): Boolean {
        if (state is LivePlaybackState.Failed) {
            return state.reason == FailedReason.CATCHUP_FAILED
        }
        return state.catchupOrNull() != null
    }

    /** 直播错误面（spec §3.4）：CHANNEL_UNAVAILABLE/CATCHUP_FAILED 文案与键帽提示行。 */
    private fun showErrorFace(
        surface: LiveOsdSurface,
        failed: LivePlaybackState.Failed,
        overlay: LiveOverlaySurface?,
    ) {
        cancelStatusPillTask()
        val controller = currentController
        when (failed.reason) {
            FailedReason.CHANNEL_UNAVAILABLE -> {
                val hintLine = when (failed.hint) {
                    FailedHint.MULTICAST -> host.stringRes(R.string.live_error_multicast_hint)
                    FailedHint.UNSUPPORTED_FORMAT -> host.stringRes(R.string.live_error_unsupported_codec_hint)
                    FailedHint.NONE -> host.stringResFormatted(
                        R.string.live_error_hint_channel,
                        listOf(
                            CastKeycaps.KEY_CAP_OK,
                            host.stringRes(R.string.m3_player_key_lr),
                            CastKeycaps.KEY_CAP_MENU,
                        ),
                    )
                }
                val canOpenOverlay = overlay != null && entryChannels.isNotEmpty()
                surface.showError(
                    titleRes = R.string.live_error_no_line,
                    hintLine = hintLine,
                    primaryLabel = host.stringRes(R.string.live_error_retry),
                    onPrimary = controller?.let { c -> { c.retry() } },
                    secondaryLabel = if (canOpenOverlay) host.stringRes(R.string.live_overlay_title) else null,
                    onSecondary = if (canOpenOverlay) {
                        { openChannelOverlay(surface, overlay) }
                    } else {
                        null
                    },
                )
            }
            FailedReason.CATCHUP_FAILED -> {
                surface.showError(
                    titleRes = R.string.live_error_catchup,
                    hintLine = host.stringResFormatted(
                        R.string.live_error_hint_catchup,
                        listOf(CastKeycaps.KEY_CAP_OK, host.stringRes(R.string.m3_key_name_back)),
                    ),
                    primaryLabel = host.stringRes(R.string.live_error_retry),
                    onPrimary = controller?.let { c -> { c.retry() } },
                )
            }
        }
    }

    /**
     * G6 键位提示（键帽逐字经 CastKeycaps/既有键名资源；动词=live_hint_*）。
     * 主态：`确认 频道列表 · 上下 换台 · 左右 换线 · 菜单 选项`；
     * 回看态（B.3，spec §3.3）：`确认 频道列表 · 左右 快退/快进 · 上下 换台 · 菜单 选项`。
     */
    private fun liveKeyHintItems(catchup: Boolean): List<Pair<String, String>> = if (catchup) {
        listOf(
            CastKeycaps.KEY_CAP_OK to host.stringRes(R.string.live_hint_ok),
            host.stringRes(R.string.m3_player_key_lr) to host.stringRes(R.string.live_hint_lr_seek),
            host.stringRes(R.string.live_key_updown) to host.stringRes(R.string.live_hint_updown),
            CastKeycaps.KEY_CAP_MENU to host.stringRes(R.string.m3_player_hint_menu),
        )
    } else {
        listOf(
            CastKeycaps.KEY_CAP_OK to host.stringRes(R.string.live_hint_ok),
            host.stringRes(R.string.live_key_updown) to host.stringRes(R.string.live_hint_updown),
            host.stringRes(R.string.m3_player_key_lr) to host.stringRes(R.string.live_hint_lr),
            CastKeycaps.KEY_CAP_MENU to host.stringRes(R.string.m3_player_hint_menu),
        )
    }

    /** 回看进度时间文本（与 VOD `PlayerActivity.formatHms` 同语义：半秒进位，h>0 → h:mm:ss）。 */
    private fun formatCatchupTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0) + 500) / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /** HUD 数据（A3a 恒空节目表；B.2 供给 EPG 缓存当前频道节目——过期 stale 以
     *  [LiveHudModel.displayPrograms] 过滤为空表，不显示假数据）。 */
    private fun liveHud(state: LivePlaybackState): LiveHudModel.HudData? {
        val key = state.channelKeyOrNull() ?: return null
        val channel = entryChannels.firstOrNull { it.key == key } ?: return null
        val catchup = state.catchupOrNull()
        return LiveHudModel.build(
            channel = channel,
            lineIdx = state.lineIdxOrNull() ?: 0,
            programs = liveEpgProgramsFor(channel),
            nowMs = clockMs(),
            isCatchup = catchup != null,
            catchupTitle = catchup?.program?.title,
        )
    }

    /** 当前频道节目表（EPG 缓存按归一化 tvg-id 匹配；无 EPG/过期 → 空表=节目行隐藏）。 */
    private fun liveEpgProgramsFor(channel: LiveChannel): List<EpgProgram> {
        val entry = epgEntry ?: return emptyList()
        if (entry.stale) return emptyList()
        val tvgId = channel.tvgId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (tvgId.isEmpty()) return emptyList()
        return LiveHudModel.displayPrograms(entry.programsByTvgId[tvgId].orEmpty(), stale = false)
    }

    /** 顶栏副标：`[频道号 · ]线路 x/y · 分组`（频道号 tvg-chno number 存在时前缀）。 */
    private fun hudSubtitle(hud: LiveHudModel.HudData?): String? {
        hud ?: return null
        val parts = mutableListOf<String>()
        hud.channelNumber?.let { parts.add(it.toString()) }
        if (hud.lineCount > 0) {
            parts.add(host.stringResFormatted(R.string.live_hud_line_pos, listOf(hud.lineIdx + 1, hud.lineCount)))
        }
        if (hud.group.isNotEmpty()) parts.add(hud.group)
        if (parts.isEmpty()) return null
        return parts.joinToString(" · ")
    }

    private fun cancelStatusPillTask() {
        statusPillTask?.cancel()
        statusPillTask = null
    }

    /**
     * LIVE 主键位分派（D7 主键位表；`PlayerActivity.onKeyDown` LIVE 分派委托——BACK 在
     * Activity 侧先行，抽屉态由面板键位面承接，waiting 由调用方吞键）。[onMenu]=MENU/INFO
     * 的开抽屉回调（Activity `openDrawer`；Idle 由本函数按 D7 忽略）。[overlay]=A4.1 频道
     * 覆盖层：打开时全部键按覆盖层键位表委托（spec D7「覆盖层打开时键位」，同一 D7 分派
     * 点）；关闭时 OK=呼出覆盖层（Playing/Paused/Loading/Retrying）。任意键先重显 OSD 并
     * 重排 [LIVE_HUD_AUTO_HIDE_MS] 自动隐藏（覆盖层打开时经覆盖层路径不重显）。未列键位
     * （音量等）返回 false 交还系统分发。
     */
    fun onLiveKey(
        chrome: PlayerChrome,
        keyCode: Int,
        repeatCount: Int,
        onMenu: (() -> Unit)? = null,
        overlay: LiveChannelOverlay? = null,
    ): Boolean = onLiveKeySurface(ChromeLiveOsdSurface(chrome), keyCode, repeatCount, overlay, onMenu)

    /**
     * [onLiveKey] 的可测缝（[LiveOsdSurface]/[LiveOverlaySurface] 注入；语义同上）。
     * [onMenu] 保持在尾参（既有尾随 lambda 调用点兼容）；[overlay] 用命名实参传入。
     */
    internal fun onLiveKeySurface(
        surface: LiveOsdSurface,
        keyCode: Int,
        repeatCount: Int,
        overlay: LiveOverlaySurface? = null,
        onMenu: (() -> Unit)? = null,
    ): Boolean {
        if (waitingForService) return true // 调用方已守卫（仅 BACK 到达 Activity 层）；防御吞键
        val controller = currentController ?: return false
        if (controller.state is LivePlaybackState.Exited) return true
        // A4.1 覆盖层打开：全部键按覆盖层键位表（BACK/MENU 已由 Activity 层级承接的 BACK
        // 不经此；spec §3.3 OSD 隐藏——覆盖层键不重显 OSD）
        if (overlay?.isShowing() == true) return overlay.onKeyDown(keyCode)
        surface.showOsd()
        surface.scheduleOsdHide()
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> onChannelStepKey(controller, -1, repeatCount)
            KeyEvent.KEYCODE_DPAD_DOWN -> onChannelStepKey(controller, +1, repeatCount)
            KeyEvent.KEYCODE_DPAD_LEFT -> onSeekOrLineKey(surface, controller, -1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> onSeekOrLineKey(surface, controller, +1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> onOkKey(surface, controller, overlay)
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                // D7：`Idle`（入口快照加载中）忽略——不开 VOD 结构抽屉（直播分区由 A4.2 接入）；
                // 其余状态（含 Failed，抽屉优先于错误面）开抽屉。
                if (controller.state is LivePlaybackState.Idle) return true
                onMenu?.invoke()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> onPlayPauseKey(controller)
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                controller.onPlayKey()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                controller.onPauseKey()
                true
            }
            else -> false // D7 主表外键位（音量等）不吞——交还系统/超级分发
        }
    }

    /**
     * 上/下=上一/下一频道（跨分组按快照顺序连续，首尾不回绕；`Idle` 忽略；回看态/失败态
     * 切到相邻频道直播=退出回看，D7）。限速口径（A3a.6 复审 M-2）：**仅长按 repeat 事件**
     * 按 [LIVE_CHANNEL_REPEAT_MS] 间隔限速——离散快速连按逐次步进，「只播最新」由控制器
     * 世代 token 收敛（L-A3-2）。
     */
    private fun onChannelStepKey(
        controller: LivePlaybackController,
        dir: Int,
        repeatCount: Int,
    ): Boolean {
        val state = controller.state
        if (state is LivePlaybackState.Idle) return true
        val currentKey = state.channelKeyOrNull() ?: return true
        val now = clockMs()
        if (repeatCount > 0 &&
            lastChannelStepMs != Long.MIN_VALUE &&
            now - lastChannelStepMs < LIVE_CHANNEL_REPEAT_MS
        ) {
            return true
        }
        val targetKey = adjacentChannelKey(currentKey, dir) ?: return true
        lastChannelStepMs = now
        controller.selectChannel(targetKey, if (dir < 0) SelectReason.PREV else SelectReason.NEXT)
        return true
    }

    /** 相邻频道键（首尾不回绕：越界返回 null 停留）。 */
    private fun adjacentChannelKey(currentKey: String, dir: Int): String? {
        if (entryChannels.isEmpty()) return null
        val idx = entryChannels.indexOfFirst { it.key == currentKey }
        if (idx < 0) return null
        val target = idx + dir
        if (target !in entryChannels.indices) return null
        return entryChannels[target].key
    }

    /**
     * 左/右分派（B.3，spec §3.3）：回看态 Playing/Paused=±10s 快退/快进（[catchupSeekKey]，
     * 经 `LivePlayerOps.seekTo` 绕过 `CastSession.isLive`/`seekTo`）；其它（含 Loading/Retrying
     * 回看、`Failed(CATCHUP_FAILED)` 左右忽略——回看绝不切线）保持 A3a 换线键位
     * （[onLineStepKey]：`Failed(CATCHUP_FAILED)`/回看态忽略，端点不回绕）。
     */
    private fun onSeekOrLineKey(
        surface: LiveOsdSurface,
        controller: LivePlaybackController,
        dir: Int,
    ): Boolean {
        val state = controller.state
        if (state is LivePlaybackState.Playing || state is LivePlaybackState.Paused) {
            if (state.catchupOrNull() != null) return catchupSeekKey(surface, dir)
        }
        return onLineStepKey(controller, dir)
    }

    /**
     * 回看 ±10s seek（B.3，spec §3.3「长按 repeat 逐次累积，夹在 [0, duration]」）：
     * `durationMs()<=0` 的未知时长回看源左右忽略并 HUD 提示「该回看暂不支持快进」；
     * 有效时长下 300ms 防抖窗内逐次累积（离散连按/长按 repeat 同口径），窗静默后一次
     * 提交 [LivePlayerOps.seekTo]（提交时复查仍回看态——已退出回看即在途累积丢弃）。
     */
    private fun catchupSeekKey(surface: LiveOsdSurface, dir: Int): Boolean {
        val ops = currentPlayerOps
        val durationMs = ops?.durationMs() ?: 0L
        if (durationMs <= 0L) {
            surface.showFeedback(host.stringRes(R.string.live_catchup_no_seek))
            return true
        }
        pendingCatchupSeekMs += dir * CATCHUP_SEEK_STEP_MS
        catchupSeekTask?.cancel()
        catchupSeekTask = scheduler.schedule(CATCHUP_SEEK_COMMIT_DELAY_MS) { commitCatchupSeek() }
        return true
    }

    /** [catchupSeekKey] 防抖提交：夹 `[0,durationMs()]` 后 `seekTo`；非（回看 ∧
     *  Playing/Paused）即丢弃累积——300ms 窗内回看失败→Retrying 或快速换节目→
     *  Loading 均不再把 seek 打到已停/新流（B.3 复审 M-4，与发起门对齐）。 */
    private fun commitCatchupSeek() {
        catchupSeekTask = null
        val controller = currentController
        val ops = currentPlayerOps
        val state = controller?.state
        val seekable = state is LivePlaybackState.Playing || state is LivePlaybackState.Paused
        if (controller == null || ops == null || !seekable || controller.state.catchupOrNull() == null) {
            pendingCatchupSeekMs = 0L
            return
        }
        val durationMs = ops.durationMs()
        if (durationMs <= 0L) {
            pendingCatchupSeekMs = 0L
            return
        }
        val target = (ops.positionMs() + pendingCatchupSeekMs).coerceIn(0L, durationMs)
        pendingCatchupSeekMs = 0L
        ops.seekTo(target)
    }

    /**
     * 左/右=上一/下一线路（当前频道内端点不回绕；仅 Playing/Paused/Loading/Retrying 及
     * `Failed(CHANNEL_UNAVAILABLE)` 有效——手动切线清该线失败标记并加载；
     * `Failed(CATCHUP_FAILED)`/回看态忽略——回看绝不切线，±10s 属 MVP-B）。
     * M-5（A4.2 复审）返回值语义与 [onDrawerLineSelected] 相反：本函数忽略态=true（吞键），
     * [onDrawerLineSelected] 忽略态=false——调用方勿混用。
     */
    private fun onLineStepKey(controller: LivePlaybackController, dir: Int): Boolean {
        val state = controller.state
        if (state is LivePlaybackState.Idle) return true
        if (state is LivePlaybackState.Failed && state.reason == FailedReason.CATCHUP_FAILED) return true
        if (state.catchupOrNull() != null) return true
        val lineIdx = state.lineIdxOrNull() ?: return true
        val channelKey = state.channelKeyOrNull() ?: return true
        val channel = entryChannels.firstOrNull { it.key == channelKey } ?: return true
        val target = lineIdx + dir
        if (target !in channel.lines.indices) return true // 端点不回绕（停留）
        controller.selectLine(target)
        return true
    }

    /**
     * OK（D7）：Failed=重试（清失败集合重新加载当前线路/重试回看）；`Idle`=忽略（快照
     * 加载中无频道上下文）；Playing/Paused/Loading/Retrying=呼出频道覆盖层（A4.1，spec
     * D7「呼出/关闭」）——数据来自内存快照 [entryChannels]（分组行 `groupRows`、当前分组=
     * 当前频道归一分组名），覆盖层打开/关闭与互斥由 [LiveOverlaySurface] 承接；关闭态无
     * 覆盖层缝（overlay==null，A3a 兼容面）吞键。打开时频道列 OK=换台并关闭由覆盖层
     * 键位表（[LiveOverlaySurface.onKeyDown]）承接。I-1（复审）：呼出成功即 [LiveOsdSurface.hideOsd]——
     * 主表任意键先 showOsd() 的顶/底栏不得残留到 3s 自动隐藏（spec §3.3「打开时 OSD 隐藏」；
     * 先 showOverlay 后 hideOsd，生产 panelOpenProvider 已含 overlay.isShowing）。
     */
    /**
     * 主动呼出频道覆盖层（供抽屉「频道列表」行、错误页「频道列表」钮与 [onOkKey] 复用；
     * 数据来自内存快照 [entryChannels]，打开即隐藏 OSD 并同步 EPG revision）。
     */
    fun openChannelOverlay(chrome: PlayerChrome, overlay: LiveChannelOverlay?): Boolean =
        openChannelOverlay(ChromeLiveOsdSurface(chrome), overlay)

    internal fun openChannelOverlay(surface: LiveOsdSurface, overlay: LiveOverlaySurface?): Boolean {
        val controller = currentController ?: return false
        val state = controller.state
        if (state is LivePlaybackState.Idle || state is LivePlaybackState.Exited) return false
        val currentKey = state.channelKeyOrNull() ?: return false
        if (overlay == null || overlay.isShowing() || entryChannels.isEmpty()) return false
        val channel = entryChannels.firstOrNull { it.key == currentKey } ?: return false
        overlay.showOverlay(
            groups = groupRowsCached(),
            channels = entryChannels,
            currentChannelKey = currentKey,
            currentGroup = LiveChannelMenuModel.normalizeGroup(channel.group),
        )
        // EPG 数据在呼出前已可用（第三列 showOverlay 路径自取）——重评基准同步，避免
        // 下一 tick 对新开覆盖层做一次冗余重绑。
        overlayEpgRevision = epgRevision
        surface.hideOsd()
        return true
    }

    private fun onOkKey(
        surface: LiveOsdSurface,
        controller: LivePlaybackController,
        overlay: LiveOverlaySurface?,
    ): Boolean {
        val state = controller.state
        if (state is LivePlaybackState.Failed) {
            controller.retry()
            return true
        }
        if (state is LivePlaybackState.Idle) return true
        openChannelOverlay(surface, overlay)
        return true
    }

    /**
     * 入场频道表收养（[entryChannels] 唯一赋值点）：revision 递增使 [groupRowsCached]
     * 缓存失效（internal=测试经同一缝触发失效，A4.2 复审 ②）。
     */
    internal fun adoptEntryChannels(channels: List<LiveChannel>) {
        entryChannels = channels
        entryChannelsRevision += 1
    }

    /**
     * 分组行按 revision 缓存（A4.2 复审 ②/M-2）：[entryChannels] 入场后不可变，
     * `LiveChannelMenuModel.groupRows` 的 O(n)=11k 归一化+计数在同 revision 下纯重复
     * （每次 OK 呼出求值，在 `overlay open took=` 计时窗外但在可感路径上）——
     * revision 未变直接复用同一实例，变更（重新入场）后重建。
     */
    private fun groupRowsCached(): List<LiveChannelMenuModel.GroupRow> {
        if (cachedGroupRowsRevision != entryChannelsRevision) {
            cachedGroupRows = LiveChannelMenuModel.groupRows(entryChannels)
            cachedGroupRowsRevision = entryChannelsRevision
        }
        return cachedGroupRows
    }

    // ------------------------------------------------------------------ A4.2 抽屉直播分区（L-A3-9）

    /**
     * 抽屉直播分区模型（L-A3-9，spec §3.4）：频道信息（`[频道号] 频道名` / 分组）+ 线路行
     * （`线路 x/y`（[R.string.live_hud_line_pos]）+ 可选线路名（「 · 」分隔）、失败线尾附
     * 「×」（[R.string.live_drawer_line_failed]，失败集合=控制器 [LivePlaybackController.failedLineUrls]
     * 仅当前频道会话内内存）；当前线路行 `selected`）；回看态（含 `Failed(CATCHUP_FAILED)`，
     * [isCatchupState]）无线路分区、频道信息保留。无控制器/Idle/Exited → [LiveDrawerModel.EMPTY]
     * （抽屉本不在这些状态打开——MENU `Idle` 忽略由键位面承接——防御空模型）。
     * 文案经 [LiveEntryHost.stringResFormatted]（G6：分区标题在 Activity 侧资源解析）。
     */
    internal fun liveDrawerModel(): LiveDrawerModel {
        val controller = currentController ?: return LiveDrawerModel.EMPTY
        val state = controller.state
        if (state is LivePlaybackState.Idle || state is LivePlaybackState.Exited) return LiveDrawerModel.EMPTY
        val channel = state.channelKeyOrNull()?.let { key ->
            entryChannels.firstOrNull { it.key == key }
        } ?: return LiveDrawerModel.EMPTY
        val failedUrls = controller.failedLineUrls
        val lines = if (isCatchupState(state)) {
            emptyList()
        } else {
            channel.lines.mapIndexed { idx, line ->
                val pos = host.stringResFormatted(R.string.live_hud_line_pos, listOf(idx + 1, channel.lines.size))
                val name = line.label?.trim()?.takeIf { it.isNotEmpty() }
                val base = if (name != null) "$pos · $name" else pos
                LiveDrawerModelLine(
                    index = idx,
                    label = if (line.url in failedUrls) {
                        host.stringResFormatted(R.string.live_drawer_line_failed, listOf(base))
                    } else {
                        base
                    },
                    selected = idx == (state.lineIdxOrNull() ?: -1),
                    failed = line.url in failedUrls,
                )
            }
        }
        return LiveDrawerModel(
            channelTitle = LiveChannelOverlayModel.channelTitle(channel.number, channel.name),
            channelSubtitle = channel.group.trim().takeIf { it.isNotEmpty() },
            lines = lines,
            epg = buildDrawerEpgSection(channel),
        )
    }

    /**
     * 抽屉节目单分区（B.2，spec §3.4）：与覆盖层 EPG 列共用同一 [LiveEpgListModel.refreshForChannel]
     * 输出（多日保留窗/日期分隔行/三态/默认聚焦当前节目）；无 EPG（未配置/无缓存/过期/
     * 空节目表）→ null（不显示分区，不造假日数据）。
     */
    private fun buildDrawerEpgSection(channel: LiveChannel): LiveDrawerEpgSection? {
        val data = channelEpgData(channel) ?: return null
        val list = LiveEpgListModel.refreshForChannel(
            programs = data.programs,
            nowMs = clockMs(),
            catchupDays = data.catchupDays,
            catchupSourceAvailable = data.catchupSourceAvailable,
            timeZone = TimeZone.getDefault(),
            dateLabels = epgDateLabels(),
        )
        if (list.rows.isEmpty()) return null
        return LiveDrawerEpgSection(rows = list.rows, focusIndex = list.focusIndex)
    }

    /**
     * 覆盖层第三列 EPG 数据提供（B.2，spec §3.3；PlayerActivity 经缝注入
     * `LiveChannelOverlay.epgProvider`）：频道 tvg-id 匹配保留窗节目 + catchup 天数 +
     * 模板可用干跑。无 tvg-id/无节目/无缓存/过期（stale）→ null（第三列隐藏）。
     */
    internal fun channelEpgForOverlay(channelKey: String): LiveChannelEpg? {
        val channel = entryChannels.firstOrNull { it.key == channelKey } ?: return null
        return channelEpgData(channel)
    }

    /** [channelEpgForOverlay]/[buildDrawerEpgSection] 共用数据面（stale 门在先）。 */
    private fun channelEpgData(channel: LiveChannel): LiveChannelEpg? {
        val entry = epgEntry ?: return null
        if (entry.stale) return null
        val tvgId = channel.tvgId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (tvgId.isEmpty()) return null
        val programs = entry.programsByTvgId[tvgId].orEmpty()
        if (programs.isEmpty()) return null
        val info = channel.catchup
        val days = info?.days?.coerceAtLeast(0) ?: 0
        val usable = info != null && info.days > 0 && catchupTemplateUsable(channel)
        return LiveChannelEpg(programs = programs, catchupDays = days, catchupSourceAvailable = usable)
    }

    /**
     * 模板可用干跑（spec §3.3「模板构造失败 → 不可回看」判据）：按当前线路 URL 以样本节目
     * （已结束、2h 前起播）跑一次 [CatchupUrlBuilder.build]——与控制器 `selectCatchup`
     * 的 URL 构造门同口径（scheme/host/空白校验）；无回调日志（干跑不产生诊断噪音）。
     */
    private fun catchupTemplateUsable(channel: LiveChannel): Boolean {
        val info = channel.catchup ?: return false
        val lineIdx = currentController?.state?.lineIdxOrNull() ?: 0
        val line = channel.lines.getOrNull(lineIdx) ?: channel.lines.getOrNull(0) ?: return false
        val now = clockMs()
        val sample = EpgProgram(
            channelTvgId = "",
            startMs = now - 2L * 3600_000,
            endMs = now - 3_600_000,
            title = "",
        )
        return runCatching { CatchupUrlBuilder.build(line.url, info, sample, now) }.getOrNull() != null
    }

    /** 日期分隔行标签（G6：全部经 strings.xml 解析注入 [LiveEpgListModel.DateLabels]）。 */
    private fun epgDateLabels(): LiveEpgListModel.DateLabels = LiveEpgListModel.DateLabels(
        today = host.stringRes(R.string.live_epg_day_today),
        tomorrow = host.stringRes(R.string.live_epg_day_tomorrow),
        yesterday = host.stringRes(R.string.m3_time_yesterday),
        other = { _, month, day, dayOfWeek ->
            host.stringResFormatted(
                R.string.live_epg_day_date_weekday,
                listOf(month, day, weekdayNameRes(dayOfWeek)?.let(host::stringRes).orEmpty()),
            )
        },
    )

    /** 星期名资源映射（Calendar.DAY_OF_WEEK：1=周日..7=周六）。 */
    private fun weekdayNameRes(dayOfWeek: Int): Int? = when (dayOfWeek) {
        Calendar.SUNDAY -> R.string.live_epg_weekday_sun
        Calendar.MONDAY -> R.string.live_epg_weekday_mon
        Calendar.TUESDAY -> R.string.live_epg_weekday_tue
        Calendar.WEDNESDAY -> R.string.live_epg_weekday_wed
        Calendar.THURSDAY -> R.string.live_epg_weekday_thu
        Calendar.FRIDAY -> R.string.live_epg_weekday_fri
        Calendar.SATURDAY -> R.string.live_epg_weekday_sat
        else -> null
    }

    /**
     * 抽屉节目单可回看行 OK（spec §3.4 三态语义同覆盖层；关抽屉由调用方 `PlayerActivity`
     * 承接）：[LiveEpgListModel.okAction]=SELECT_CATCHUP 的行经此 `selectCatchup`
     * （世代/上下文与覆盖层同路径，spec 规则 11）——被控制器拒绝（模板构造失败等边缘）
     * 返回 false（调用方保留抽屉）；当前/未来节目行不经此（IGNORE 由调用方静默消费）。
     */
    internal fun onDrawerCatchupSelected(program: EpgProgram): Boolean {
        val controller = currentController ?: return false
        val state = controller.state
        if (state is LivePlaybackState.Idle || state is LivePlaybackState.Exited) return false
        val before = controller.state
        controller.selectCatchup(program)
        return controller.state != before
    }

    /**
     * 抽屉线路行选中（L-A3-9「OK 切换并关抽屉」；关抽屉由调用方 `PlayerActivity` 承接）：
     * 回看态/回看失败/越界=忽略（false，回看绝不切线，D7 同 [onLineStepKey] 口径）；
     * 当前线路行=吞键关抽屉不重载（true，无控制器调用）；其余行=`selectLine`（手动切线
     * 清该线失败标记并加载——失败线路亦可强制重试，spec §3.4）。
     * M-5（A4.2 复审）返回值语义与 [onLineStepKey] 相反：本函数忽略态=false，
     * [onLineStepKey] 忽略态=true（吞键）——调用方勿混用（生产均不消费返回值）。
     */
    internal fun onDrawerLineSelected(index: Int): Boolean {
        val controller = currentController ?: return false
        val state = controller.state
        if (state is LivePlaybackState.Idle || state is LivePlaybackState.Exited) return false
        if (isCatchupState(state)) return false
        val lineIdx = state.lineIdxOrNull() ?: return false
        val channelKey = state.channelKeyOrNull() ?: return false
        val channel = entryChannels.firstOrNull { it.key == channelKey } ?: return false
        if (index !in channel.lines.indices) return false
        if (index != lineIdx) controller.selectLine(index)
        return true
    }

    /** `MEDIA_PLAY_PAUSE`（D7）：Playing→暂停；Paused→按路由恢复；Failed→重试；其余忽略。 */
    private fun onPlayPauseKey(controller: LivePlaybackController): Boolean {
        when (controller.state) {
            is LivePlaybackState.Playing -> controller.onPauseKey()
            else -> controller.onPlayKey()
        }
        return true
    }

    // ------------------------------------------------------------------ resources

    private fun releasePlaybackResources() {
        flushPendingMemory()
        unregisterPreempt()
        cancelStatusPillTask()
        currentController?.release()
        currentController = null
        currentSessionOps?.let { ops -> runCatching { sessionOpsRelease(ops) } }
        currentSessionOps = null
        currentPlayerOps = null
        currentAdapter = null
        currentCastSession = null
        controllerSourceId = null
        hasMemoryWrite = false
        lastMemoryWriteMs = 0L
        // N-1（A4.2 复审）：经 adoptEntryChannels 统一赋值路径（revision 同步递增使
        // groupRowsCached 缓存失效——release 后无可达消费者、再入场必经 adopt）。
        adoptEntryChannels(emptyList())
        lastRenderedHudState = null
        keyHintKind = null
        lastChannelStepMs = Long.MIN_VALUE
        catchupExitByUser = false
        // B.3：回看 ±10s 在途 seek 累积/防抖任务随会话释放（不泄漏任务、不残留累积）。
        catchupSeekTask?.cancel()
        catchupSeekTask = null
        pendingCatchupSeekMs = 0L
        // B.2：EPG 缓存/重评基准随会话释放（再入场必经 loadEpgAsync 重新读取）。
        applyEpgEntry(null)
        overlayEpgRevision = epgRevision
    }

    private fun unregisterPreempt() {
        val listener = preemptListener ?: return
        preemptListener = null
        LivePreemptionBus.unregister(listener)
    }

    // ------------------------------------------------------------------ production seams

    private class ActivityLiveEntryHost(private val activity: PlayerActivity) : LiveEntryHost {
        private val mainHandler = Handler(Looper.getMainLooper())

        override fun postMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
        }

        override fun toastRes(resId: Int) {
            Toast.makeText(activity, resId, Toast.LENGTH_SHORT).show()
        }

        override fun finishToLiveTab() = activity.finishToLiveTab()
        override fun enterVodAfterLiveTakeover() = activity.enterVodAfterLiveTakeover()
        override fun finishFromLivePreempt() = activity.finishFromLivePreempt()
        override fun startReceiverService() = ReceiverService.start(activity)
        override fun currentSession(): ReceiverSession? = CastBus.session
        override fun currentPlayerPort(): ExoPlayerPort? = CastBus.playerPort as? ExoPlayerPort
        override fun onWaitingChanged(waiting: Boolean) {
            activity.waitingForService = waiting
        }
        override fun isActivityDestroyed(): Boolean = activity.isDestroyed
        override fun deviceName(): String = activity.deviceDisplayName()
        override fun stringRes(resId: Int): String = activity.getString(resId)
        override fun stringResFormatted(resId: Int, formatArgs: List<Any?>): String =
            activity.getString(resId, *formatArgs.toTypedArray())
    }

    private class AndroidLiveEntryDataOps(context: Context) : LiveEntryDataOps {
        private val appContext = context.applicationContext
        private val store = LiveSourceStore(io.easebeam.app.Prefs(appContext))
        private val cache = LiveCache(File(appContext.filesDir, "live"))

        override fun getSource(sourceId: String): LiveSource? = store.get(sourceId)
        override fun readSnapshot(source: LiveSource): LiveCache.Snapshot? = cache.readSnapshot(source)
        override fun readEpg(source: LiveSource): LiveCache.EpgCacheEntry? = cache.readEpg(source)
        override fun updateMemory(
            sourceId: String,
            channelKey: String?,
            lineUrl: String?,
            lineLabel: String?,
        ) {
            store.updateMemory(sourceId, channelKey, lineUrl, lineLabel)
        }
    }

    /**
     * `ExoPlayerPort` → `LivePlayerOps`：`seekToLiveEdge` 经 ExoPlayer 默认位置
     * （`seekToDefaultPosition`）回到直播边缘；port 事件监听委托。
     */
    private class ExoPortLivePlayerOps(private val port: ExoPlayerPort?) : LivePlayerOps {
        override fun seekToLiveEdge() {
            port?.playerForUi()?.seekToDefaultPosition()
        }

        override fun currentPlayGeneration(): Long = port?.currentPlayGeneration() ?: 0L
        override fun positionMs(): Long = port?.positionMs() ?: 0L

        /** Exo durationMs 缓存未知=C.TIME_UNSET→-1；<=0 统一归 0（未知时长语义）。 */
        override fun durationMs(): Long = port?.durationMs()?.takeIf { it > 0 } ?: 0L

        override fun seekTo(ms: Long) {
            port?.seekTo(ms)
        }

        override fun addPortListener(l: (PortEvent) -> Unit) {
            port?.addPortListener(l)
        }

        override fun removePortListener(l: (PortEvent) -> Unit) {
            port?.removePortListener(l)
        }
    }

    companion object {
        /** 诊断日志 tag（沿 PlayerActivity 日志过滤面，tools/live_tv_series.py 以此过滤）。 */
        private const val TAG = "PlayerActivity"

        const val WAITING_POLL_MS = 100L
        const val WAITING_TIMEOUT_MS = 3_000L
        private const val MAX_SLOT_RECHECKS = 8
        private const val MEMORY_WRITE_INTERVAL_MS = 1_000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L

        /** 直播 OSD 自动隐藏（spec §3.4 `LIVE_HUD_AUTO_HIDE_MS=3000`）。 */
        const val LIVE_HUD_AUTO_HIDE_MS = 3_000L

        /** Loading「正在换台…」防闪延迟（<300ms 完成从未显示，spec §3.4）。 */
        const val LIVE_LOADING_PILL_DELAY_MS = 300L

        /** 换台键长按 repeat 连发限速间隔（spec D7「长按连发 300ms」；离散连按不受限，A3a.6 复审 M-2）。 */
        const val LIVE_CHANNEL_REPEAT_MS = 300L

        /** 回看 ±10s 快退/快进步长（B.3，spec §3.3）。 */
        const val CATCHUP_SEEK_STEP_MS = 10_000L

        /** 回看 ±10s 防抖提交窗（B.3：窗内逐次累积，静默后一次 seekTo）。 */
        const val CATCHUP_SEEK_COMMIT_DELAY_MS = 300L
    }
}

/**
 * A1.4 挂账（spec §2.2 规则 12，复审 M-1 收紧）：catchup token 日志脱敏——
 * - 连续字母数字段 ≥8 视为「值形态」（模板内嵌密钥/凭据载荷）整体掩码为 `***`；
 * - 其余字符保留结构面（token 名短段/`_`/`-`/`:`/`{`/`}`/`$`/`.`），非字母数字载荷
 *   （等号/引号/空白等）逐字掩码为 `*`；
 * - 截断 ≤48 字符；绝不输出完整 URL/模板原文。
 *
 * **如实披露残余面**：≤7 字符的字母数字短段（短密钥名/短值，如 `{sk-x1}`）不掩码——
 * 依据：token 文本本就「原样保留」进回看 URL 发往服务器（spec 规则 12 语义），日志为
 * debug 级本地 logcat，增量暴露面有限；与 [io.easebeam.app.UrlRedactor]
 * 的查询串打码同向（按值形态掩码），非全文打码。
 */
internal fun sanitizeCatchupTokenForLog(token: String): String {
    if (token.isEmpty()) return token
    val out = StringBuilder(minOf(token.length, 48))
    var runStart = -1
    for (i in 0 until minOf(token.length, 48)) {
        val ch = token[i]
        if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') {
            if (runStart < 0) runStart = i
            continue
        }
        flushAlnumRun(out, token, runStart, i)
        runStart = -1
        out.append(
            when (ch) {
                '_', '-', ':', '{', '}', '$', '.' -> ch
                else -> '*'
            },
        )
    }
    flushAlnumRun(out, token, runStart, minOf(token.length, 48))
    return out.toString()
}

/** 字母数字段输出：长度 ≥8 视为值形态整体掩码 `***`（复审 M-1），否则原样保留。 */
private fun flushAlnumRun(out: StringBuilder, token: String, start: Int, end: Int) {
    if (start < 0) return
    if (end - start >= 8) {
        out.append("***")
    } else {
        out.append(token, start, end)
    }
}

/** A3a.6 键位/HUD 的状态字段窄读（Idle/Exited 返回 null）。 */
internal fun LivePlaybackState.channelKeyOrNull(): String? = when (this) {
    is LivePlaybackState.Loading -> channelKey
    is LivePlaybackState.Playing -> channelKey
    is LivePlaybackState.Paused -> channelKey
    is LivePlaybackState.Retrying -> channelKey
    is LivePlaybackState.Failed -> channelKey
    else -> null
}

internal fun LivePlaybackState.lineIdxOrNull(): Int? = when (this) {
    is LivePlaybackState.Loading -> lineIdx
    is LivePlaybackState.Playing -> lineIdx
    is LivePlaybackState.Paused -> lineIdx
    is LivePlaybackState.Retrying -> lineIdx
    is LivePlaybackState.Failed -> lineIdx
    else -> null
}

internal fun LivePlaybackState.catchupOrNull(): CatchupPlayback? = when (this) {
    is LivePlaybackState.Loading -> catchup
    is LivePlaybackState.Playing -> catchup
    is LivePlaybackState.Paused -> catchup
    is LivePlaybackState.Retrying -> catchup
    is LivePlaybackState.Failed -> catchup
    else -> null
}

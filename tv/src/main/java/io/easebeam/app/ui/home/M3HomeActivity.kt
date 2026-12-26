package io.easebeam.app.ui.home

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.ClockView
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.WidthClass
import io.easebeam.airplay.network.AirPlayDiagnostics
import io.easebeam.airplay.network.AirPlayIdentity
import io.easebeam.app.CastBus
import io.easebeam.app.PlayerActivity
import io.easebeam.app.Prefs
import io.easebeam.app.R
import io.easebeam.app.ReceiverService
import io.easebeam.app.companion.CompanionBridge
import io.easebeam.app.companion.CompanionPairingManager
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.live.LiveEntry
import io.easebeam.app.live.data.LiveCache
import io.easebeam.app.live.data.LiveErrorException
import io.easebeam.app.live.data.LiveSessionHolder
import io.easebeam.app.live.data.LiveSourceRepository
import io.easebeam.app.live.data.LiveSourceStore
import io.easebeam.app.live.data.PreviewInfo
import io.easebeam.app.live.model.LiveErrorCode
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.ParsedLiveSource
import io.easebeam.app.network.AddServerDialog
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.thumbs.ThumbGraph
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.ui.browse.M3BrowseActivity
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.TransportState
import io.easebeam.domain.lan.LanServerConfig
import java.io.File

/**
 * M3 主页（M3-W2 Task 6 入口终装，spec §4.1 / p2 稿；**M9 tab 化重构**=2026-12-12 设计
 * 增量 spec §2.1/§2.4/§3/§4——双排顶栏+胶囊 tab 三页常驻容器，骨架见 [buildContent]/[switchTab]，
 * 键位语义按 M9 §4 表/L8 MENU 收窄，SOURCE 落点按 D6-b/D6-i/M-8 发起地语义）：
 * 唯一 LAUNCHER；根列四段=第一排（状态带+设置按钮）+第二排 tab 条+tab 内容区+键位条。
 * 编程式 View（无 layout XML，W2 Architecture）。
 *
 * **入口语义平移（M3-W2 T6——原 MainActivity 全职责面承接，退役文件见 git 历史）**：
 * - [onStart] 前台服务拉起：`ReceiverService.start`（幂等；重启服务进行中跳过——
 *   [M3Dialogs.isReceiverServiceRestarting] 查询口，此刻的 start 会取消框架排队的
 *   destroy 使旧实例 started 闸吞掉重启，MainActivity.onStart 同款闸）；
 * - [CastBus.uiVisible] 维护：onResume=true/onPause=false（T8 全屏意图拉起判定依据，
 *   入口切换后由本页持有——原 MainActivity 职责，T1-T5 过渡期双入口双写互踩故本页未维护）；
 * - 会话联动（补盲区）：uiVisible=true 抑制通知拉起路径时，主页自听 session
 *   PLAYING 直接跳播放页（后台时靠全屏意图通知，两路互补）——sessionListener/
 *   ensureSessionListener/openPlayer 三件照 MainActivity 平移；监听随服务生命周期换绑
 *   （改名/重发现/START_STICKY 换实例），500ms tick 内复读 [CastBus.session] 换绑+
 *   状态带刷新（MainActivity.tickRunnable 职责窄化平移——状态卡三行文本归
 *   [StatusBarView]，tick 只剩状态带 render+监听换绑）；
 * - BACK=最小化到后台（moveTaskToBack——M1 主页语义，spec §3.3，T1 既有）；
 * - 改名/自启/重新通告=M3Dialogs.settings（SETUP 卡 T5 已接；MENU 无焦点上下文时同
 *   对话框——T6 接线）；首启引导卡 firstRunDone 写路径=FirstRunCard（T4 已接）。
 *
 * **Task 2 起内容区装配最近播放行（[RecentRowView]）**：
 * - 生命周期接线（D6 三款，spec §4.1）：[onStart]→[RecentRowView.loadSnapshotOnce]
 *   （进页载入一次，实例内单次闸）；[onPause]→captureFocus（记焦点卡 record.id）；
 *   [onResume]→refreshCountBadge（角标照旧主页角标 daemon 单点查库平移）+
 *   restoreFocusOrFirst（BACK 自播放页回按 id 复原，HSV 原生滚焦入屏）；
 * - MENU/INFO：焦点在最近播放行=清空请求（Task 5 回接=M3Dialogs.clearAllConfirm 确认
 *   后 clearAll+键位条 null 复位——T2 ①席 I-2 义务；空表行内侧早退）；
 * - 键位条联动：行焦点变化→[RecentRowView.onActionsChange]→keyBar.setActions（null=
 *   恢复主页默认组；setActions 全量重建，行侧已做同载荷去重，此处直转发）；
 * - 长按 OK 删除/MENU 清空的确认对话框=M3Dialogs.deleteConfirm/clearAllConfirm
 *   （Task 5 回接，文案语义平移自已退役历史页）；
 * - [refreshAll] 不刷新最近播放行：D6 快照语义（onResume 重查会重排快照破坏焦点记忆
 *   体感）——行自管理（onStart 载入/删除清空就地更新/角标单点刷新）。
 *
 * **Task 3 起内容区装配网络资源行（[ResourceRowView]）**：
 * - 生命周期接线（M2 NetworkActivity 现状装配只读平移）：[onCreate]→
 *   [ResourceRowView.startDiscovery]（页面进入首扫，PAGE_ENTER 语义）；
 *   [onDestroy]→[ResourceRowView.stopDiscovery]（两路 agent 释放——扫描 socket/
 *   MulticastLock/探测连接）；
 * - MENU/INFO：焦点在资源行=两路重扫（照 NetworkActivity.restartDiscovery 触发式，
 *   不改自动重扫）；
 * - **T6 导航接线终装（SOURCE 语义，spec §3.3/§8）**：
 *   · SERVER/设备/guest 卡 OK→[onBrowseRequested]=拉起 [io.easebeam.app.ui.browse.
 *   M3BrowseActivity]（W3 T4 终装：浏览页单层深链——目标 cfg 经 M3BrowseActivity.
 *   pendingTarget 进程级槽位交接+裸 intent 拉起；W2 过渡期的 NetworkActivity 列表态
 *   中转一步随旧页退役取消，交接契约见 M3BrowseActivity 类 KDoc「深链目标契约」）；
 *   · 长按 OK（SERVER）→[onServerMenuRequested]=编辑/删除两项菜单（M2 showServerMenu
 *   语义平移：编辑=[AddServerDialog] editCfg 完整表单——测试连接/SFTP TOFU/共享名字段
 *   全量在彼侧；删除=lan_delete_* 确认对话框+store.delete+字幕补拉浏览器按 id 收口）；
 *   · RTSP 型 SERVER 卡 OK=直接直播（行内侧 playRtsp 平移既有，SOURCE_RTSP；播放页
 *   BACK 落点=T6 改指本页——spec §3.3「RTSP 直播发起返回主页」终装）；
 *   · 记录发起（SOURCE_HISTORY）BACK 落点同上改指本页（spec §3.3「最近播放发起返回
 *   主页」）——两处改指在 PlayerActivity，diff 披露归 T6。
 * - ADD/PREFILL/SETUP 对话框=Task 5 已回接（M3Dialogs.addServer——ServerStore 复用
 *   ResourceRowView 单实例 serverStoreForDialogWrite 单点传递，T3 ①席 I-2；settings
 *   诊断区占位态）。
 *
 * **Task 4 起内容区装配空态/首启面（[LumenIdleView]+[FirstRunCard]）**：
 * - 装配条件（spec §4.1 空态款/§3.3 路由表末行，[refreshAll] 分支+快照重估双触发）：
 *   无最近播放且无在库服务器→主页主体区=[LumenIdleView] **替代空列表**（光聚静态首帧，
 *   **零动画**——D7/§5.2 注「静态首帧不占品牌层计数」，[LumenIdleView.startBreath] 为
 *   W4 接收页挂钩本页不调用）；其余态行区正常渲染（无记录空态引导卡=RecentRowView
 *   既有承接）；
 * - 首启引导卡（R-V5「firstRunDone 语义不变」）：`!Prefs.firstRunDone` 才渲染，「知道了」
 *   →写 firstRunDone（现状键 first_run_done 照写路径）永久隐藏，与键位条常驻引导句
 *   **并存**（KeyBarView 右句不受本卡影响）；
 * - 装配重估双触发：[refreshAll]（onResume 单点）+[RecentRowView.onRowsChanged]（快照
 *   到达/删除/清空——快照装载系 daemon 异步，onResume 同步判定会早于快照，见
 *   [assembleIdleAndFirstRun] 时序注）；在库服务器数经 [ResourceRowView.serverCount]
 *   读取（不新增 ServerStore 构造——T3 ①席 I-2 单实例方向）。
 *
 * 状态源接线（逻辑类零搬迁——只读同一键）：
 * - 无网络 ← [CastBus.lanIp]（判空——CastBus「网络未就绪为 null」语义，SSDP LOCATION
 *   与 UI 展示共用）；
 * - 设备名 ← [Prefs.deviceName]；
 * - 连接中 ← [CastBus.session] 活跃态。**诚实披露**：连接方名数据源=W6+ AirPlay
 *   ReceiverSession（姊妹 spec §2.2）；M1/M2 DLNA 会话（CastSession）无连接方身份字段、
 *   SSDP/SOAP 控制点不标识发送方身份，现状无键可读——运行时推导不产生 Casting
 *   （三态映射/View 渲染已全量就绪并经 StatusBarStateTest 钉死），接线归 W6+ 逻辑会话。
 *   DLNA push 到达即拉播放页，主页可见时会话本非活跃（主页从不展示投屏态），故非功能缺口。
 */
class M3HomeActivity : Activity(), LiveReturnHome, M3Dialogs.ModalDialogHost {

    private val prefs by lazy { Prefs(this) }

    /** 直播源存储单例（读取/仓库共用，避免重复构造与损坏备份重复写）。 */
    private val liveStore by lazy { LiveSourceStore(prefs) }

    /**
     * 直播源导入仓库（A2.3）：IO 拉取/解析/缓存写；错误码→中文映射经 UI 注入。
     * 注入闭包只捕获 applicationContext（errorText 在 IO 线程调用；不捕获 Activity、不在非主线程取 Activity 资源）。
     */
    private val liveRepository by lazy {
        val appContext = applicationContext
        LiveSourceRepository(
            context = appContext,
            store = liveStore,
            cache = LiveCache(File(appContext.filesDir, "live")),
        ).also { repo ->
            repo.errorText = { code, status -> liveErrorMessage(appContext, code, status) }
        }
    }

    /** 刷新中的源 id（主线程维护；源卡徽标/防重复刷新）。 */
    private val liveRefreshingIds = LinkedHashSet<String>()

    /** 生命周期令牌：onDestroy 自增，迟到 IO 回调丢弃（防泄漏/触碰已销毁页）。 */
    private var liveLifecycleToken = 0

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 直播源读取单线程 daemon 执行器（ux T1 spec §3.1.D 主线程治理）：冷启
     * [refreshLiveRows] 的 `LiveSourceStore.loadAll` 出主线程（首读可能触盘+坏 JSON
     * 备份写），结果 post 回主线程渲染。FIFO 单线程 + 主线程 post FIFO → 多次回流
     * 顺序不回绕；[onDestroy] shutdown（迟到任务由 isFinishing/isDestroyed 守卫丢弃）。
     */
    private val liveLoadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "home-live-load").apply { isDaemon = true }
    }

    private lateinit var statusBar: StatusBarView
    private lateinit var keyBar: KeyBarView
    private lateinit var recentRow: RecentRowView
    private lateinit var resourceRow: ResourceRowView
    private lateinit var liveRow: LiveRowView
    private lateinit var lumenIdle: LumenIdleView
    private lateinit var firstRunCard: FirstRunCard

    // ---- M12 开屏覆盖层（spec §4.1）：root 外包 homeRoot，首启叠加 SplashView ----

    /** 根容器（原 root 列外包一层 FrameLayout，开屏覆盖层加在其上）。 */
    private lateinit var homeRoot: FrameLayout

    /** 活动模态弹窗集合（QA-3 BB-03/BB-04：onDestroy 统一 dismiss 防 WindowLeaked；期间阻塞宿主焦点）。 */
    private val activeDialogs = LinkedHashSet<AlertDialog>()
    private var preModalFocus: View? = null
    private var pairingDialogPairId: String? = null
    private var pairingDialog: AlertDialog? = null
    private val companionConfigListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) refreshAll()
    }

    private fun showCompanionPairing(state: CompanionPairingManager.PairingUiState) {
        if (isFinishing || isDestroyed) return
        pairingDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        pairingDialogPairId = state.pairId
        pairingDialog = M3Dialogs.companionPairing(this, state)
    }

    private fun dismissCompanionPairing(pairId: String) {
        if (pairingDialogPairId != pairId) return
        pairingDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        pairingDialog = null
        pairingDialogPairId = null
    }

    /** 开屏覆盖层实例（仅首次装配；结束后从 homeRoot 移除）。 */
    private var splash: SplashView? = null

    /** 开屏进行中标记：true 时 [dispatchKeyEvent] 统一拦截（音量键除外）且会话拉起走 onPause 收尾。 */
    private var splashActive = false

    /** 本次开屏是否已触发跳过（防重复 ACTION_DOWN 重复调用 skipToEnd）。 */
    private var splashSkipRequested = false

    // ---- M9 双排顶栏+tab 容器（spec 2026-12-12 设计增量 §2.1/§2.4/§3）----

    /** 第二排胶囊 tab 条（Task 2 组件装配）。 */
    private lateinit var tabBar: TabBarView

    /**
     * tab 页容器（三页常驻 FrameLayout 叠放，Task 4 空态装配=光聚替身旁整体隐藏/回显的
     * 开关面——rowsScroll 开关语义的 tab 化等价物）。
     */
    private lateinit var tabContainer: FrameLayout

    /** 当前选中 tab 下标（事实源在本侧；tabBar.selected 为镜像同步）。 */
    private var currentTab = TAB_RECENT

    /**
     * 按页退出 fade 进行中标记（M9-D4 竞态守卫的状态位实现——审查席 B 勘误：
     * switchTab 退出动画走 ViewPropertyAnimator，不经 View.setAnimation，
     * View.getAnimation 恒 null，`animation != null` 判据无效死守卫，故显式置位；
     * A2.1 三 tab 泛化为按页数组）。置位=fade 起手且对应 old 页；收口=endAction
     * 与 cancel 两处（cancel 不派发 endAction，switchTab 起手双向 cancel 后统一复位）。
     */
    private val pageFading = BooleanArray(TAB_COUNT)

    /**
     * D2 页间焦点记忆：切页前记该页焦点 View，程序化切回时优先复位（tab 条 ←→ 换页不
     * 持焦场景；行内侧自身记忆如 record.id 复原仍单点在行侧，本记忆为容器级补强）。
     */
    private val pageLastFocus = arrayOfNulls<View>(TAB_COUNT)

    /**
     * SOURCE 发起地返位标记（D3 例外分支，D6-b/D6-i/M-8）：浏览页发起（onBrowseRequested）/
     * RTSP 直接直播发起（resourceRow.onRtspPlayRequested）置网络资源 tab；onResume 单点
     * 消费清零——未置位（冷启/BACK 切后台再回/最近播放发起）=重置最近播放 tab+让渡链。
     */
    private var pendingReturnTab: Int? = null

    private var resumed = false

    /** session 监听随服务生命周期换绑（改名/重发现/START_STICKY 换实例）——MainActivity 平移。 */
    private var attachedSession: CastSession? = null

    /**
     * AirPlay 诊断自检单线程执行器（M6 C-2/AP-V5：PortGate bind 自检+MAC 解析为 IO 面，
     * 禁主线程；onDestroy 关停）。诊断定位=设置行卡观测面，非服务闸门（T-E1
     * AirPlayService 装配前置自检另行重跑）。
     */
    private val diagExecutor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A2.1 直播返回落点（D6）：冷启 intent 携带 EXTRA_RETURN_TAB=live 时 one-shot 读取
        // 并立即从 intent 移除（不写 savedState），置 pendingReturnTab 由 onResume 消费。
        val liveExtra = consumeReturnTabExtra(intent)
        pendingReturnTab = applyReturnTabExtra(pendingReturnTab, liveExtra)
        // 幂等接线（ReceiverService/HistoryActivity 同款）：主页直进可能是进程内首个
        // 碰历史面的入口（冷启 OK 续播=设计主用例），保证 HistoryStore 槽位已装配
        PlayRecorder.init(applicationContext)
        PlayRecorder.addOnRecordWrittenListener(historyWrittenListener)
        setContentView(buildContent())
        // M12 开屏（spec §4.1）：仅首次装配（savedInstanceState == null）叠加 SplashView；
        // 回到主页（从播放页/浏览页返回）不重播。动画经 post 启动，不阻塞 onCreate。
        if (savedInstanceState == null) {
            // ux T1（spec §3.1.D 启动耗时分解基线观测面）：冷启分段标记（onCreate 锚）
            Log.i("M3HomeActivity", "launch trace: onCreate (splash armed)")
            val splashView = SplashView(this)
            splash = splashView
            splashActive = true
            splashSkipRequested = false
            homeRoot.addView(splashView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            splashView.start {
                splashActive = false
                splash = null
                if (splashView.parent != null) homeRoot.removeView(splashView)
            }
        }
        runAirplayDiagnostics()
        // 页面转场挂接（M3-W4 T3，spec §5.2 主页→各页 fade-through 唯一转场；减少动画=直切）
        M3Motion.applyNavTransition(this, isEnter = true)
        keyBar.setActions(*defaultKeyBarActions().toTypedArray())
        recentRow.apply {
            // 键位条联动（动词随焦点对象变化；null=焦点离行回默认组）
            onActionsChange = { actions ->
                keyBar.setActions(*(actions ?: defaultKeyBarActions()).toTypedArray())
            }
            // 确认对话框回接（Task 5 Step 3：M3Dialogs.deleteConfirm/clearAllConfirm——
            // HistoryActivity.confirmDeleteOne/confirmClearAll 文案语义平移，M3Dialogs KDoc）
            onDeleteRequested = { row ->
                M3Dialogs.deleteConfirm(this@M3HomeActivity, row.record.displayTitle) {
                    recentRow.deleteOne(row.record.id)
                }
            }
            onClearRequested = {
                M3Dialogs.clearAllConfirm(this@M3HomeActivity) {
                    recentRow.clearAll()
                    // 义务①（T8 T2 ①席 I-2）：清空移除聚焦卡后焦点变更监听不回 null
                    // （Android 焦点视图随树移除不走 onFocusChanged）——键位动词组滞留，
                    // 显式复位主页默认组（renderRows 侧 I-1 并族补发为第二道防线）
                    keyBar.setActions(*defaultKeyBarActions().toTypedArray())
                }
            }
            // Task 4 装配条件重估（快照到达/删除/清空即回调；载入异步时序见
            // assembleIdleAndFirstRun 注）
            onRowsChanged = { assembleIdleAndFirstRun() }
            // M9 Task 4 D6-d 首行 ↑ 合成键收口（spec §4 键位表）：已在网格顶=回 tab 条
            // 选中 tab（滚在非顶段由行内侧先消费为滚回顶部）
            onTopEdgeReached = { tabBar.focusSelectedTab() }
            // M9 Task 4 D6-h 空态引导卡 OK：切网络资源 tab 落 ADD 卡（spec §2.5 让渡链）
            onEmptyGuideConfirmed = {
                switchTab(TAB_RESOURCE, animate = true)
                resourceRow.focusAddCard()
            }
        }
        resourceRow.apply {
            // 键位条联动（同 recentRow：动词随焦点对象变化；两行回调序=先离行 null 后
            // 入行动作组，终态恒为当前聚焦行动作组）
            onActionsChange = { actions ->
                keyBar.setActions(*(actions ?: defaultKeyBarActions()).toTypedArray())
            }
            // T6 导航接线·W3 T4 终装：浏览发起→M3BrowseActivity 单层深链（目标 cfg 经
            // pendingTarget 进程级槽位交接+裸 intent——交接契约见 M3BrowseActivity 类
            // KDoc「深链目标契约」；W2 过渡期「列表态中转一步」随旧页退役取消）
            onBrowseRequested = { cfg ->
                // M9 SOURCE_LAN/浏览页发起落点（D3/M-8）：浏览页 BACK 回主页=网络资源 tab
                // 记忆焦点（最近资源入口路径）
                pendingReturnTab = TAB_RESOURCE
                M3BrowseActivity.pendingTarget = cfg
                // M12 Task 5（spec §4.3）：普通浏览发起不带发现卡直进标记——SMB 先进共享列表
                M3BrowseActivity.pendingOpenShareRoot = false
                this@M3HomeActivity.startActivity(M3BrowseActivity.intent(this@M3HomeActivity))
            }
            // D-M10-4 真机修复：SMB 发现卡 OK=共享选择（探测只是猜共享名——候选表
            // 命中多个/猜错都会进错目录；用户选定后写回进程注册表再进浏览）
            onSmbShareChooser = { cfg, shares ->
                M3Dialogs.shareChooser(this@M3HomeActivity, cfg.host, shares) { picked ->
                    val target = if (picked.isBlank()) cfg else cfg.copy(share = picked)
                    io.easebeam.domain.lan.LanSessionRegistry.replace(target)
                    pendingReturnTab = TAB_RESOURCE
                    M3BrowseActivity.pendingTarget = target
                    // M12 Task 5（spec §4.3）：发现卡已显式选择共享 → 直进共享根，不再二次弹共享列表
                    M3BrowseActivity.pendingOpenShareRoot = true
                    this@M3HomeActivity.startActivity(M3BrowseActivity.intent(this@M3HomeActivity))
                }
            }
            // T6 编辑/删除菜单回接（M2 showServerMenu 语义平移——长按 SERVER）
            onServerMenuRequested = { cfg -> showServerMenu(cfg) }
            // Task 5 对话框族回接（Step 3）：addServer 复用 T3 已建 ServerStore 单实例
            // （serverStoreForDialogWrite 单点传递——勿造第三处构造，T3 ①席 I-2）；保存
            // 成功经 refresh 回流重读在库+重渲染；设置对话框诊断区=占位态（null——数据源
            // W6+ 姊妹 spec §3.1，接口 M3Dialogs.SettingDiagnostics 预留），onSaved 刷新
            // 状态带（设备名落盘回显）
            onAddRequested = {
                M3Dialogs.addServer(this@M3HomeActivity, null, resourceRow.serverStoreForDialogWrite()) {
                    resourceRow.refresh()
                }
            }
            onPrefillRequested = { host, _ ->
                M3Dialogs.addServer(this@M3HomeActivity, host, resourceRow.serverStoreForDialogWrite()) {
                    resourceRow.refresh()
                }
            }
            // M9 SOURCE_RTSP 发起地落点（D6-b/D6-i）：服务器卡直接直播发起——BACK 回主页
            // 落网络资源 tab（D3 唯一例外分支；最近播放续播发起不置位，按 L7 record.id 复原）
            onRtspPlayRequested = { pendingReturnTab = TAB_RESOURCE }
            // M9 Task 5（M9 §4 资源页域）：首卡 ↑ 两步合成第二段=回 tab 条选中 tab
            //（滚在非顶段由原生 ScrollView 焦点滚动承接；首卡恒消费不逃逸）
            onTopEdgeReached = { tabBar.focusSelectedTab() }
            // M9 Task 5 SETUP 卡退役（L4）：onSetupRequested 挂点随退役移除——设置入口
            // 唯一化至第一排设置按钮（诊断区数据源 W6+，设置按钮侧 null 占位照旧）；
            // airplayDiagnosticsText 文案映射路径随退役（logcat 诊断 runAirplayDiagnostics 保留）
        }
        liveRow.apply {
            // 键位条联动（与 recentRow/resourceRow 同款：焦点卡动词组；null=默认组）
            onActionsChange = { actions ->
                keyBar.setActions(*(actions ?: defaultKeyBarActions()).toTypedArray())
            }
            // 首卡 ↑ 回 tab 条选中 tab（M9 §4 两步合成直播页半边）
            onTopEdgeReached = { tabBar.focusSelectedTab() }
            // A2.3 直播源管理接线：添加/编辑表单（A2.2）+ 导入仓库预览/保存/刷新/删除/点击进入
            onAddRequested = { openLiveSourceForm(initial = null) }
            onSourceClick = { sourceId -> openLiveFromHome(sourceId) }
            onSourceMenu = { sourceId -> showLiveSourceMenu(sourceId) }
        }
        // 页面进入首扫（PAGE_ENTER 语义，M2 NetworkActivity.onCreate→startDiscovery 平移）
        // D-M10-7：lan:// 播放装配提到应用级（冷启动直接从最近播放点 SMB 记录也可播）
        io.easebeam.app.lan.LanPlaybackWiring.ensure(
            applicationContext,
            resourceRow.serverStoreForDialogWrite(),
        )
        resourceRow.startDiscovery()

        // M9 tab 条接线（spec §3 三域焦点流）：用户 ←→ 换页=fade-through；↓ 进内容区
        // （落该页首个可聚焦件；空页不移动=tab 条持焦——消费在 TabBarView 侧恒成立）
        tabBar.onTabSelected = { index -> switchTab(index, animate = true) }
        tabBar.onDownRequested = { enterContentFocus(currentTab) }
        // M9 Task 5（ledger 义务③，h3 截图实证缺陷修复）：tab 条获焦=键位条复位主页默认组
        // （spec §4 tab 条域=无动词/全局引导句——此前聚焦行卡的动作组在焦点移至 tab 条后滞留）
        tabBar.onPillFocusChanged = { gain ->
            if (gain) {
                keyBar.setActions(
                    getString(R.string.m3_player_key_lr) to getString(R.string.m3_tab_keybar_lr),
                    getString(R.string.m3_key_name_back) to getString(R.string.m3_keybar_back_hint),
                )
                // M9-D1 修复波补齐：键位条默认复位须同步重臂各行的 handleCardFocus 去重闸
                recentRow.resetKeyBarDedup()
                resourceRow.resetKeyBarDedup()
                liveRow.resetKeyBarDedup()
            }
        }

        // Task 4 首启引导卡（R-V5：firstRunDone 语义不变——写路径照 MainActivity 现状
        // prefs.firstRunDone=true；确认后永久隐藏，键位条常驻引导句仍显=并存语义）
        firstRunCard.onConfirmed = {
            prefs.firstRunDone = true
            firstRunCard.visibility = View.GONE
            // 显式重估（T8 T4 ②席 M-1 残留：真首启确认后 idle 条件因 firstRunDone 翻转
            // 而变 false——不调本函数则光聚仍显/行区仍 GONE/全屏零可聚焦，须等下次 onResume）
            assembleIdleAndFirstRun()
            android.util.Log.i("M3HomeActivity", "first-run confirmed -> firstRunDone=true, card hidden")
            // 焦点让渡（M9 spec §2.5 让渡链，D6-a「留本 tab」）：重估后 tab 内容区已回显，
            // 焦点落最近播放 tab 首个可聚焦件（满态=首卡；半空/双空=空态引导卡——引导卡
            // 可聚焦化属 Task 4/5 行内卡改造，挂点即本调用，行侧就绪后零改动生效）；
            // 旧「recent 空态让渡资源行首卡」级联随 D6-a 退役（不自动切网络资源 tab）
            if (tabContainer.visibility == View.VISIBLE) {
                recentRow.restoreFocusOrFirst()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // D6① 快照语义：进页载入一次（实例内单次闸在行内侧）
        recentRow.loadSnapshotOnce()
        // 入口语义平移（MainActivity.onStart）：主页即入口，保证前台服务在跑（已在跑则
        // onStartCommand 仅刷新前台通知，幂等）。重启服务进行中跳过：此刻的 start 会取消
        // 框架排队的 destroy，使旧实例 started 闸吞掉重启（改名不生效——stop→500ms→start
        // 窗口见 M3Dialogs.restartReceiverService 注）
        if (!M3Dialogs.isReceiverServiceRestarting) ReceiverService.start(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            // D6：先 setIntent 再读/移除 extra（getIntent() 否则仍为旧 intent），one-shot
            // 读取后立即移除；仅 live 标记置 pendingReturnTab，裸返回 intent 保留既有
            // pendingReturnTab（RTSP/浏览发起 SOURCE 语义不受影响）。
            setIntent(intent)
            val liveExtra = consumeReturnTabExtra(intent)
            pendingReturnTab = applyReturnTabExtra(pendingReturnTab, liveExtra)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        resumedInstance = this
        CompanionWindowTracker.onActivityResumed(this, "HOME")
        CompanionBridge.addConfigListener(companionConfigListener)
        CompanionBridge.onShowPairingDialog = { state -> showCompanionPairing(state) }
        CompanionBridge.onDismissPairingDialog = { pairId -> dismissCompanionPairing(pairId) }
        // 入口语义平移（MainActivity.onResume/onPause）：T8 拉起判定依据——主页前台即
        // uiVisible=true（抑制通知拉起路径），由本页 sessionListener 负责跳播放页
        CastBus.uiVisible = true
        ensureSessionListener()
        refreshAll()
        // 角标照旧刷新（主页角标 daemon 单点查库平移——非 tick）
        recentRow.reloadSnapshot()
        recentRow.refreshCountBadge()
        // M9 D3 默认落点（spec §3）：SOURCE 发起地例外单点消费，否则重置最近播放 tab+
        // §2.5 让渡链——冷启/BACK 切后台再回恒回最近播放（tab 记忆不穿越会话）。
        // SOURCE_RTSP/浏览页发起（pendingReturnTab 已置）→网络资源 tab 页记忆焦点；
        // 最近播放发起（SOURCE_HISTORY）不置位→本 tab+行内 record.id 复原（L7）。
        // A3a.4（D5.1/D6）：pendingReturnLiveTab 优先消费（清它并同时清 pendingReturnTab
        // → 落 TAB_LIVE），否则沿用 pendingReturnTab ?: TAB_RECENT。
        val landingResult = resolveHomeResumeLanding(pendingReturnTab) {
            LiveSessionHolder.consumePendingReturnLiveTab()
        }
        pendingReturnTab = landingResult.pendingTab
        val landing = landingResult.tab
        switchTab(landing, animate = false)
        // 真首启混合态门（D-M10-1 真机修复，同 onWindowFocusChanged 门）：真首启未确认
        // 时 onResume 落焦恒引导卡——refreshAll（本函数上方）里发现/在库到达已把内容行
        // 渲染出来，旧落焦会把焦点抢进内容首卡（真机「欢迎卡无法选中」主根因）
        if (isPendingFirstRun()) {
            firstRunCard.takeFocusNow()
        } else when (landing) {
            TAB_RESOURCE -> resourceRow.restoreFocusOrFirst()
            TAB_LIVE -> liveRow.restoreFocusOrFirst()
            else -> {
                // D6② 焦点复原（播放页 BACK 回路径；「曾渲染+无焦点」门在行内侧）
                recentRow.restoreFocusOrFirst()
            }
        }
        // M12 §4.2 品牌图标微动重估：无需在此重复调用 applyIdleState——上方 refreshAll()
        // →assembleIdleAndFirstRun→applyIdleState 已在 resumed=true 下计算可见性，且
        // switchTab 变页时若 idle 会再次 applyIdleState(true) 跟随新 tab。
        if (splashActive) {
            // ux T1（spec §3.1.D）：冷启分段标记 + TTFD 基线（reportFullyDrawn 落
            // logcat，供开屏治理前后对比；仅冷启首个 onResume 调用一次）
            Log.i("M3HomeActivity", "launch trace: onResume")
            runCatching { reportFullyDrawn() }
                .onFailure { Log.w("M3HomeActivity", "reportFullyDrawn failed: ${it.javaClass.simpleName}") }
        }
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        // M12 §4.1：开屏期间被拉起（如投屏到达直进播放页）→ 立即置终帧、移除覆盖层、
        // splashActive=false（回到主页无残层、不吞键）
        if (splashActive) {
            splash?.finishImmediately()
            splash?.let { if (it.parent != null) homeRoot.removeView(it) }
            splash = null
            splashActive = false
        }
        resumed = false
        if (resumedInstance === this) resumedInstance = null
        CompanionWindowTracker.onActivityPaused(this)
        CompanionBridge.removeConfigListener(companionConfigListener)
        // M12 §4.2：动画不越过后台（HOME 键回桌面只走 onPause/onStop、不 detach）
        if (::lumenIdle.isInitialized) lumenIdle.setBrandAnimated(false)
        CastBus.uiVisible = false
        mainHandler.removeCallbacks(tickRunnable)
        // D2 页间焦点记忆按三槽：记当前页焦点（隐藏前捕；switchTab 切页同写）
        pageOf(currentTab).findFocus()?.let { pageLastFocus[currentTab] = it }
        // D6②：记当前焦点卡 record.id（BACK 自播放页回按 id 复原）
        recentRow.captureFocus()
    }

    override fun onStop() {
        // M12 §4.2：后台态显式停品牌微动（不依赖 detach）
        if (::lumenIdle.isInitialized) lumenIdle.setBrandAnimated(false)
        super.onStop()
    }

    /**
     * M12 §4.1 开屏键位拦截：在视图树分发之前统一消费（不能放 onKeyDown——下层卡片/
     * 引导卡/设置按钮的 setOnKeyListener 会抢先消费甚至误触）。音量三键放行给系统；
     * 其余键：首次 ACTION_DOWN 触发跳过（立即终帧 + 160ms 淡出），恒消费（BACK 不退出）。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (splashActive) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE,
                -> return super.dispatchKeyEvent(event)
                else -> {
                    if (event.action == KeyEvent.ACTION_DOWN && !splashSkipRequested) {
                        splashSkipRequested = true
                        splash?.skipToEnd()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDialogShown(dialog: AlertDialog) {
        if (activeDialogs.isEmpty()) {
            preModalFocus = currentFocus
            // 先阻塞宿主后代聚焦再 clearFocus，避免 clearFocus 立即把焦点回落到顶栏首个可聚焦件（设置按钮）
            if (::homeRoot.isInitialized) {
                homeRoot.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
            preModalFocus?.clearFocus()
        }
        activeDialogs.add(dialog)
    }

    override fun onDialogDismissed(dialog: AlertDialog) {
        activeDialogs.remove(dialog)
        if (activeDialogs.isEmpty()) {
            if (::homeRoot.isInitialized) {
                homeRoot.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            }
            val target = preModalFocus
            preModalFocus = null
            if (!isFinishing && !isDestroyed && target != null) {
                // 不判 currentFocus == null：恢复 FOCUS_AFTER_DESCENDANTS 瞬间系统可能已自动把
                // 焦点投到顶栏首个可聚焦件（设置按钮），须主动归还给弹窗前聚焦卡/按钮
                val restored = target.isAttachedToWindow && target.isShown && target.isFocusable &&
                    target.requestFocus()
                if (!restored) {
                    // 原聚焦视图已在弹窗期间被重建/移除（如直播源刷新/记录删除）→ 按当前 tab 兜底复原
                    when (currentTab) {
                        TAB_RECENT -> recentRow.restoreFocusOrFirst()
                        TAB_RESOURCE -> resourceRow.restoreFocusOrFirst()
                        else -> liveRow.restoreFocusOrFirst()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        // QA-3 BB-03：销毁前统一关闭未关闭弹窗，防止尺寸/配置变更触发 WindowLeaked
        if (activeDialogs.isNotEmpty()) {
            val pending = activeDialogs.toList()
            activeDialogs.clear()
            preModalFocus = null
            for (dlg in pending) {
                runCatching { if (dlg.isShowing) dlg.dismiss() }
            }
        }
        if (resumedInstance === this) resumedInstance = null
        // ux T1（spec §3.1.D）：直播源读取 daemon 执行器收尾（排队任务由
        // refreshLiveRows 的 isFinishing/isDestroyed 守卫自然丢弃）
        liveLoadExecutor.shutdown()
        // A2.3：令迟到仓库回调失效并摘除行回调，避免触碰已销毁页面。
        liveLifecycleToken++
        if (::liveRow.isInitialized) {
            liveRow.onAddRequested = null
            liveRow.onSourceClick = null
            liveRow.onSourceMenu = null
        }
        // M12：开屏动画兜底取消（移除即触发 SplashView.onDetachedFromWindow 取消动画）
        splash?.let {
            if (it.parent != null) homeRoot.removeView(it)
        }
        splash = null
        splashActive = false
        // 入口语义平移（MainActivity.onDestroy）：只清 500ms tick（自续 runnable，
        // removeCallbacks 连同其排队副本一起移除）；不 removeCallbacksAndMessages(null)
        // ——会抹掉重启服务流程中排队的延迟 start（stop→500ms→start），改名后立刻退出
        // App 会把接收端留在全停状态
        mainHandler.removeCallbacks(tickRunnable)
        PlayRecorder.removeOnRecordWrittenListener(historyWrittenListener)
        attachedSession?.removeListener(sessionListener)
        attachedSession = null
        // Task 3：两路发现 agent 页面生命周期收尾（NetworkActivity.onDestroy 平移——
        // 扫描 socket/MulticastLock/探测连接随 agent stop 释放，迟到回调由行侧 active
        // 门卫截断）
        resourceRow.stopDiscovery()
        // T8 T2 ①席 I-1（plan Task 6 Step 3 义务）：字幕补拉浏览器全量 runCatching close
        // （HistoryActivity.onDestroy 同款平移——丢引用≠关惰性连接，各浏览器持有的连接
        // 链随页销毁显式释放）
        recentRow.releaseResumeBrowsers()
        // W5 T4：缩略图装配单例释放挂点（ThumbGraph 按需重建语义——见其类 KDoc）
        ThumbGraph.release()
        // M6 C-2：AirPlay 诊断自检执行器收尾（诊断非服务闸门，页销毁即停）
        diagExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ AirPlay 诊断区（M6 C-2/AP-V5）

    /**
     * 后台读取 AirPlay 诊断缓存态并解析身份（M6 C-2/AP-V5）：
     * 不再在此处执行 `PortGate.check(PortGate.androidFactory())`——AirPlayService 运行时
     * 该检查会因 reuseAddress=false 与本应用自有端口冲突，产生假阳性 PortBlocked。
     * 端口检查权威来源为 AirPlayService 装配前闸门，此处仅读取其缓存诊断态。
     */
    private fun runAirplayDiagnostics() {
        diagExecutor.execute {
            val cachedState = AirPlayDiagnostics.state()
            android.util.Log.i("airplay-portgate", "AirPlayDiagnostics cached state: $cachedState")
            val mac = AirPlayIdentity.resolveMac(
                AirPlayIdentity.androidMacSource(),
                AirPlayIdentity.prefsStore(prefs),
            )
            val pkHex = try {
                AirPlayIdentity.resolvePublicKeyHex(
                    AirPlayIdentity.prefsStore(prefs),
                    java.io.File(filesDir, AirPlayIdentity.KEYSTORE_FILENAME).absolutePath,
                    AirPlayIdentity.androidKeyProvider(),
                )
            } catch (t: Throwable) {
                android.util.Log.w(
                    "airplay-identity",
                    "resolvePublicKeyHex unavailable (native lib not loaded?): ${t.javaClass.simpleName}: ${t.message}",
                )
                ""
            }
            android.util.Log.i(
                "airplay-identity",
                "mac=$mac pkBytes=${pkHex.length / 2} (Ed25519 real, T-D2)",
            )
        }
    }

    // ------------------------------------------------------------ 会话联动（MainActivity 平移）

    private val historyWrittenListener: () -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                if (resumed && currentTab == TAB_RECENT) {
                    recentRow.reloadSnapshot()
                } else {
                    recentRow.markDirty()
                }
                if (resumed) recentRow.refreshCountBadge()
            }
        }
    }

    private val sessionListener: (TransportState) -> Unit = { state ->
        mainHandler.post {
            // 主页可见时 uiVisible=true 会抑制 ReceiverService 的通知拉起路径，
            // 由本页负责跳转播放页（后台时靠全屏意图通知，两条路径互补）
            if (resumed && state == TransportState.PLAYING) openPlayer()
        }
    }

    /** session 监听随服务生命周期换绑（改名/重发现/START_STICKY 都会换实例）。
     *  B-2 换型：槽挂 ReceiverSession，AVT 监听经 adapter.castSession 显式通道解包。 */
    private fun ensureSessionListener() {
        val s = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
        if (s !== attachedSession) {
            attachedSession?.removeListener(sessionListener)
            s?.addListener(sessionListener)
            attachedSession = s
        }
    }

    private fun openPlayer() {
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    /**
     * 500ms tick（MainActivity.tickRunnable 职责窄化平移）：状态带三态刷新（网络态
     * lanIp 变化反映——NoNetwork/Waiting 流转不依赖重进页）+session 监听换绑复读；
     * 状态卡三行文本职责已归 [StatusBarView]（本页无 M1 状态卡面），其余行区自管理
     * 不入 tick（D6 快照不重查/发现态 agent 回调自持）。
     */
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            statusBar.render(currentHomeState())
            ensureSessionListener()
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    // ------------------------------------------------------------ 编辑/删除菜单（M2 showServerMenu 平移，T6 回接）

    /**
     * 长按 OK（SERVER 卡）→ 编辑/删除两项菜单（M2 NetworkActivity.showServerMenu 语义
     * 平移——AlertDialog.setItems 两项，键=lan_menu_edit/lan_menu_delete 既有键）：
     * - **编辑**=[AddServerDialog](editCfg) 完整表单（类型 ◀▶ 七协议轮播/共享名字段/
     *   匿名开关/[测试连接]/SFTP TOFU 全量在彼侧——T5 ①席 I-1「缺字段编辑链路可补」的
     *   承接形态：M3 简化添加表单不含的字段由编辑表单补全）。保存回调=行区刷新（M2
     *   onServerSaved 的「保存即进浏览态/RTSP 直接播放」系浏览页语义**不平移**——主页
     *   无浏览态，与 M3 添加对话框 onOk=refresh 同构）。回接义务（T5 ②席 I-1/I-2）：
     *   保存 in-flight 闸已在彼侧 onSave 落地（连点双写防护）；errorHint 出屏复核结论
     *   =resultText 位于滚动容器内按钮行正上方、按保存时按钮必在视口内故显红必可视
     *   （零代码变更复核通过，结论 KDoc 见 AddServerDialog.showResult）；
     * - **删除**=[confirmDeleteServer]（M2 confirmDelete 平移）。
     */
    private fun showServerMenu(cfg: LanServerConfig) {
        M3Dialogs.serverMenu(
            this,
            cfg,
            onEdit = {
                AddServerDialog(
                    this,
                    resourceRow.serverStoreForDialogWrite(), // T3 ①席 I-2：复用单实例，禁第三处构造
                    editCfg = cfg,
                ).show { resourceRow.refresh() }
            },
            onDelete = { confirmDeleteServer(cfg) },
        )
    }

    /**
     * 删除服务器确认（UI-08 收口至 M3Dialogs.deleteServerConfirm，带显式取消按钮与宿主登记）。
     * 删除动作三件（M2 平移）：store.delete（连带删凭据条目，UI 主线程串行纪律）+
     * 字幕补拉浏览器按 id 收口+toast+行区刷新。
     */
    private fun confirmDeleteServer(cfg: LanServerConfig) {
        M3Dialogs.deleteServerConfirm(
            this,
            cfg.displayName.ifBlank { cfg.host },
        ) {
            resourceRow.serverStoreForDialogWrite().delete(cfg.id)
            recentRow.releaseResumeBrowsers(cfg.id)
            Toast.makeText(this, R.string.lan_deleted_toast, Toast.LENGTH_SHORT).show()
            resourceRow.refresh()
        }
    }

    /**
     * 刷新钩子（plan Produces）：状态带三态+网络资源行（Task 3 注入——重读在库+重渲染）+
     * 空态/首启装配（Task 4 注入）；最近播放行不在此刷新（D6 快照语义，见类 KDoc——
     * 装配条件所需的快照行数经 [RecentRowView.currentRowCount] 只读）。
     */
    fun refreshAll() {
        statusBar.render(currentHomeState())
        resourceRow.refresh()
        refreshLiveRows()
    }

    /**
     * 直播源列表回流（A2.3 刷新/增删/保存成功后统一入口）。ux T1（spec §3.1.D）：
     * `loadAll` 挪 daemon hop——读取在 [liveLoadExecutor]，结果 post 回主线程渲染+空态
     * 重估（loadLiveSources 读取口/坏 JSON 降级语义不变）。顺序披露：单线程执行器
     * FIFO + 主线程 post FIFO，多次回流不回绕；交互路径（增删改后回流）的渲染较旧
     * 同步实现晚一 hop 到达（无焦点/键位依赖——行渲染与空态重估均无输入状态前提）。
     */
    private fun refreshLiveRows() {
        // 修补轮 P3-5：onDestroy shutdown 后迟到的 execute 会抛 REE（调用面多为对话框
        // 回调=主线程，未捕获即崩溃）——runCatching 收敛为丢弃（post 回侧本就有
        // isFinishing/isDestroyed 守卫，丢弃语义一致）。
        runCatching {
            liveLoadExecutor.execute {
                val liveSources = loadLiveSources()
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    liveRow.render(liveSources, liveRefreshingIds.toSet())
                    assembleIdleAndFirstRun(liveSources)
                }
            }
        }.onFailure {
            Log.w("M3HomeActivity", "refreshLiveRows rejected (executor shutdown): ${it.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------ 直播源管理接线（A2.3）

    /** 直播源添加/编辑表单（A2.2 两步预览→确认保存）：预览走仓库后台拉取；确认后保存 store+快照。 */
    private fun openLiveSourceForm(initial: LiveSource?) {
        var previewInfo: PreviewInfo? = null
        val lifecycle = liveLifecycleToken
        M3Dialogs.liveSourceForm(
            ctx = this,
            initial = initial,
            onPreview = { input, onResult ->
                previewInfo = null
                liveRepository.previewAdd(
                    name = input.name,
                    url = input.url,
                    epgUrl = input.epgUrl,
                    ua = input.userAgent,
                    referer = input.referer,
                ) { result ->
                    if (lifecycle != liveLifecycleToken || isFinishing || isDestroyed) return@previewAdd
                    result.fold(
                        onSuccess = { info ->
                            previewInfo = info
                            onResult(
                                M3DialogModel.LivePreviewResult.success(
                                    channelCount = info.channelCount,
                                    groupCount = info.groupCount,
                                    epgSuggestions = info.epgSuggestions,
                                ),
                            )
                        },
                        onFailure = { error ->
                            onResult(M3DialogModel.LivePreviewResult.failure(liveErrorMessage(error)))
                        },
                    )
                }
            },
            onOk = { source ->
                if (lifecycle != liveLifecycleToken || isFinishing || isDestroyed) return@liveSourceForm
                val parsed = previewInfo?.parsed
                if (parsed == null) {
                    Toast.makeText(this, R.string.m3_live_form_err_preview_failed, Toast.LENGTH_SHORT).show()
                } else {
                    saveLiveSource(parsed, source)
                }
            },
        )
    }

    /** 保存预览通过的直播源（写 store+snapshot；成功后回流源卡，失败中文提示）。 */
    private fun saveLiveSource(parsed: ParsedLiveSource, raw: LiveSource) {
        val lifecycle = liveLifecycleToken
        liveRepository.saveAfterPreview(parsed, raw) { result ->
            if (lifecycle != liveLifecycleToken || isFinishing || isDestroyed) return@saveAfterPreview
            result.fold(
                onSuccess = { saved ->
                    refreshLiveRows()
                    // MVP-B 起（spec §3.2/§6，L-B-11）：保存含 epgUrl 的源后触发一次节目单
                    // 拉取（一次性手动链路；A2 仓库路径 saveAfterPreview 本身零 EPG 请求不变）。
                    if (saved.epgUrl != null) refreshLiveEpg(saved.id)
                },
                onFailure = { error ->
                    Toast.makeText(this, liveErrorMessage(error), Toast.LENGTH_SHORT).show()
                    refreshLiveRows()
                },
            )
        }
    }

    /**
     * 源卡 MENU（spec §3.1/§3.2，B.1 L-B-12）：MVP-B 起 `showRefreshEpg=true`，「刷新节目单」
     * 仅 `epgUrl != null` 时显示（M3Dialogs.liveSourceMenu 内按源 gating；A2 的
     * `menuItems(showRefreshEpg=false)` 语义保留在 LiveRowModel 兼容重载）。「刷新」只刷
     * 订阅源；「刷新节目单」只刷 EPG（[refreshLiveEpg]），失败分别写状态。
     */
    private fun showLiveSourceMenu(sourceId: String) {
        val source = loadLiveSources().firstOrNull { it.id == sourceId }
        if (source == null) {
            refreshLiveRows()
            return
        }
        M3Dialogs.liveSourceMenu(
            ctx = this,
            source = source,
            showRefreshEpg = true,
            onRefresh = { refreshLiveSource(sourceId) },
            onRefreshEpg = { refreshLiveEpg(sourceId) },
            onEdit = {
                loadLiveSources().firstOrNull { it.id == sourceId }?.let { openLiveSourceForm(it) }
            },
            onDelete = {
                loadLiveSources().firstOrNull { it.id == sourceId }?.let { confirmDeleteLiveSource(it) }
            },
        )
    }

    /** 手动刷新源：刷新中徽标即时显示；失败保留旧快照（仓库写 lastError）并重渲染。 */
    private fun refreshLiveSource(sourceId: String) {
        if (sourceId in liveRefreshingIds) return
        if (loadLiveSources().none { it.id == sourceId }) {
            refreshLiveRows()
            return
        }
        liveRefreshingIds.add(sourceId)
        refreshLiveRows()
        val lifecycle = liveLifecycleToken
        liveRepository.refresh(sourceId) { _ ->
            if (lifecycle != liveLifecycleToken || isFinishing || isDestroyed) return@refresh
            liveRefreshingIds.remove(sourceId)
            refreshLiveRows()
        }
    }

    /** 手动刷新节目单（MVP-B，B.1）：复用「刷新中」徽标；仓库只动 EPG（失败写 epgLastError 且保留旧 EPG 与订阅源 lastError）。 */
    private fun refreshLiveEpg(sourceId: String) {
        if (sourceId in liveRefreshingIds) return
        if (loadLiveSources().none { it.id == sourceId }) {
            refreshLiveRows()
            return
        }
        liveRefreshingIds.add(sourceId)
        refreshLiveRows()
        val lifecycle = liveLifecycleToken
        liveRepository.refreshEpg(sourceId) { _ ->
            if (lifecycle != liveLifecycleToken || isFinishing || isDestroyed) return@refreshEpg
            liveRefreshingIds.remove(sourceId)
            refreshLiveRows()
        }
    }

    /** 删除源二次确认（M3Dialogs.liveDeleteConfirm）：确认后同步清 store+快照+EPG 并回流。 */
    private fun confirmDeleteLiveSource(source: LiveSource) {
        M3Dialogs.liveDeleteConfirm(this, source.name.ifBlank { source.url }) {
            liveRefreshingIds.remove(source.id)
            liveRepository.delete(source.id)
            refreshLiveRows()
        }
    }

    /** 源卡 OK=进入直播（调用 LiveEntry.openLive；不预设 pendingReturnTab/EXTRA_RETURN_TAB）。 */
    private fun openLiveFromHome(sourceId: String) {
        val source = loadLiveSources().firstOrNull { it.id == sourceId }
        if (source == null) {
            refreshLiveRows()
            return
        }
        runCatching { LiveEntry.openLive(this, source) }
            .onFailure { android.util.Log.w("M3HomeActivity", "open live failed: ${it.javaClass.simpleName}") }
    }

    /** 错误码→中文文案（UI 层集中映射；仓库仅返回稳定错误码）。 */
    private fun liveErrorMessage(error: Throwable?): String {
        val liveError = error as? LiveErrorException
            ?: return applicationContext.getString(R.string.m3_live_form_err_preview_failed)
        return liveErrorMessage(applicationContext, liveError.code, liveError.httpStatus)
    }

    /**
     * 直播源唯一受保护读取口（isIdleState/refreshAll 共用）：SharedPreferences 内存缓存读，
     * 坏 JSON 仍走 LiveSourceStore 既有「降级空表+备份原文」语义；单次 refreshAll 只调一次
     * （快照传给 assembleIdleAndFirstRun），避免 isIdleState 二次 loadAll 触发重复备份写。
     */
    private fun loadLiveSources(): List<LiveSource> = try {
        liveStore.loadAll()
    } catch (t: Throwable) {
        android.util.Log.w("M3HomeActivity", "live sources load failed: ${t.javaClass.simpleName}")
        emptyList()
    }

    /**
     * 空态/首启装配（Task 4 Step 3，spec §4.1 空态款/§3.3 路由表末行）：
     * - **真首启**（无最近播放且无在库服务器 **且 `!Prefs.firstRunDone`**——T8 T4 ①席 M-1：
     *   光聚品牌时刻=firstRunDone 未置的首启瞬态；若双空即可见行区，则确认引导卡后
     *   ADD/SETUP 永不可达=添加/设置功能死锁）→ 主页主体区=[LumenIdleView] 替代空列表：
     *   行区隐藏（§3.3「主页空态=光聚待机视觉变体」——静态首帧零动画，D7/§5.2 注）；
     * - **确认后双空**（无记录无服务器但 firstRunDone 已置）→ 回落 §4.1 第一层空态：行区
     *   正常渲染（ADD/SETUP 卡可达，最近播放行内空态引导卡承接）；
     * - 其余（记录/在库任一非空）→ 行区正常渲染；
     * - 首启引导卡：`!Prefs.firstRunDone` 才渲染（已置→不渲染；确认后永久隐藏，键位条
     *   常驻引导句不受影响=并存语义）。
     *
     * 时序注（诚实披露）：快照装载系 daemon 异步（RecentRowView.loadSnapshotOnce），
     * onResume 首轮同步判定「无最近播放」可能早于快照到达（有记录设备冷启首轮短暂入
     * 光聚态）——快照到达即经 onRowsChanged 回调重估纠偏；无记录设备上快照到达仍为
     * 空表状态不翻转，无记录/无服务器的真首启无此抖动面。
     */
    private fun assembleIdleAndFirstRun(liveSources: List<LiveSource>? = null) {
        val idle = isIdleState(liveSources)
        // M9-D1 修复（U20-2/D-A 裁决=真缺陷，spec §2.5 三层表 tab 化改排）：旧实现 idle 时
        // **整个 tabContainer 全部 tab 页一起隐藏**——spec §2.5 真首启行「网络资源 tab=正常渲染
        // （ADD 卡可达）」被违反（首启态 ADD 卡不可达）。idle 改为只作用于最近播放 tab 页：
        // 光聚可见性随（idle 且当前在最近播放 tab），recentRow 单页隐藏，tabContainer/
        // tab 条/网络资源页与直播页恒常驻。
        applyIdleState(idle)
        if (idle) {
            // 最近播放页隐藏=聚焦卡（空态引导卡）不可见（焦点保留语义不动——摘环由
            // M3Focus GlobalLayout 承接），键位条可能滞留行动作组（T3 ①席 I-1 同族缺陷面
            // 在本装配的等价形态）——复位主页默认组（焦点回落重入行时行动作组照常覆盖）
            keyBar.setActions(*defaultKeyBarActions().toTypedArray())
        }
        firstRunCard.visibility = if (shouldShowFirstRunCard()) View.VISIBLE else View.GONE
    }

    /** BUG-BB-01：首启引导卡仅在「最近播放」空态显示，避免切 Tab 或有历史记录时遮挡内容。 */
    private fun shouldShowFirstRunCard(): Boolean =
        !prefs.firstRunDone && currentTab == TAB_RECENT && recentRow.currentRowCount() == 0

    private fun updateFirstRunVisibility() {
        firstRunCard.visibility = if (shouldShowFirstRunCard()) View.VISIBLE else View.GONE
    }

    /** BUG-BB-02：读取 AirPlay 运行时诊断态并映射为既有中文资源文案。 */
    private fun airplayDiagnosticsText(): String = when (val st = AirPlayDiagnostics.state()) {
        is AirPlayDiagnostics.State.NotRun -> getString(R.string.airplay_diag_idle)
        is AirPlayDiagnostics.State.Ready -> getString(R.string.airplay_diag_ok)
        is AirPlayDiagnostics.State.PortBlocked -> getString(
            R.string.airplay_diag_port_busy,
            st.port,
            if (st.tcp) "TCP" else "UDP",
        )
        is AirPlayDiagnostics.State.RegistrationFailed -> getString(
            R.string.airplay_diag_reg_failed,
            st.serviceType,
            st.errorCode,
        )
        is AirPlayDiagnostics.State.SelfDiscoveryFailed -> getString(
            R.string.airplay_diag_discovery_failed,
            st.reason,
        )
        is AirPlayDiagnostics.State.EngineUnavailable -> getString(
            R.string.airplay_diag_engine_failed,
            st.detail,
        )
    }

    /**
     * 真首启引导卡待确认态（D-M10-1 真机修复）：firstRunDone 未置且引导卡可见。
     * 真首启=引导卡持焦（spec §2.5），混合态（发现/在库非空）下所有**自动**落焦路径
     * （onResume 让渡/onWindowFocusChanged 兜底）一律让位引导卡；用户主动 DPAD 走入
     * 内容区不受限（走出后卡不抢回——仅入口自动路径消费本门）。
     */
    private fun isPendingFirstRun(): Boolean =
        !prefs.firstRunDone && firstRunCard.visibility == View.VISIBLE

    /**
     * 空态三层「真首启」判定（§2.5 表首行——双空且 firstRunDone 未置）。
     * [liveSources] 非空=调用方已用 [loadLiveSources] 取好的快照（refreshAll 单次读取复用）；
     * 缺省才经同一受保护读取口现取，避免出现第二处直接 Prefs/LiveSourceStore 访问。
     */
    private fun isIdleState(liveSources: List<LiveSource>? = null): Boolean =
        recentRow.currentRowCount() == 0 &&
            resourceRow.serverCount == 0 &&
            (liveSources ?: loadLiveSources()).isEmpty() && // A2.1 D6：有直播源即非真首启
            !prefs.firstRunDone // T8 T4 ①席 M-1：确认引导卡后双空回落第一层空态，ADD/SETUP 保持可达

    /**
     * idle 态可见性改排（M9-D1/D-A 单点——[assembleIdleAndFirstRun] 与 [switchTab] 双触发口）：
     * lumenIdle=「idle 且当前在最近播放 tab」（光聚=最近播放 tab 空态视觉变体，切到网络
     * 资源 tab 即让位给 ADD 卡族——§2.5 真首启行「网络资源 tab 正常渲染」）；recentRow=
     * idle 恒 GONE（光聚独占主体区）。
     */
    private fun applyIdleState(idle: Boolean) {
        val visible = idle && currentTab == TAB_RECENT
        lumenIdle.visibility = if (visible) View.VISIBLE else View.GONE
        // M12 §4.2：按实际可见性（idle && 最近播放 tab && 前台 resumed）启停品牌图标微动
        lumenIdle.setBrandAnimated(visible && resumed)
        // M9-D4（切 tab 残影根因）：recentRow 非当前页时恒 GONE——本函数的异步触发面
        // （快照/chips/发现计数变化→assembleIdleAndFirstRun）会在资源 tab 下把 switchTab
        // 已隐藏的最近播放页顶回 VISIBLE，空态引导卡叠画在富卡之上。
        // 退出动画窄竞态（审查席 A Important-2/席 B 勘正实现）：异步触发面若落在 fade
        // exit 窗口内，提前 GONE 会截断退出动画——pageFading[TAB_RECENT] 状态位让位给 fade
        // endAction 单点收口（endAction 终态直写 alpha/scale/visibility，见 switchTab）。
        if (!pageFading[TAB_RECENT]) {
            recentRow.visibility =
                if (idle || currentTab != TAB_RECENT) View.GONE else View.VISIBLE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 默认焦点兜底（W2 出口验收 P3+P4）：冷启默认焦点=最近播放行首卡（spec §3.2）——
        // 快照 daemon 完成早于首帧 traversal 时，renderRows→requestFocus 于未 attach 态
        // 静默失败；窗口获焦（首帧完成+全部 attached）后再补一次落焦（restoreFocusOrFirst
        // 自带 focusedChild 门，已有焦点/焦点记忆路径幂等零副作用）。P4（W2 出口 E2E 补）：
        // recentRow 空态（无历史行）时让渡资源行首卡——M1「主页默认焦点恒存在」语义
        // （旧主页 defaultFocusView=网络资源卡，空态亦然），spec §3.2 只定义了最近播放行
        // 首卡未写空态 fallback——按 M1 平移纪律补链；spec §3.2 空态 fallback 勘误留
        // v1.4 touch-up（与 §4.1「500ms tick」同批）。
        if (hasFocus) {
            if (activeDialogs.isNotEmpty()) return
            // M9-D1 修复波补门（U20-10 实证）：窗口已持焦（设置按钮/对话框返回复原等）
            // 时兜底**不得抢焦**——restoreFocusOrFirst 的门只查行内 grid/引导卡，查不到
            // 第一排设置按钮的既有焦点，对话框 dismiss 回焦路径会把焦点抢到内容首卡。
            // 兜底语义收窄=「窗口零焦点」态（冷启快照早于首帧 traversal 的 requestFocus
            // 静默失败面，W2 出口 P3 原案）。
            if (currentFocus != null) return
            // 真首启混合态门（D-M10-1 真机修复）：引导卡未确认时自动落焦一律让位引导卡
            // （spec §2.5 真首启=引导卡持焦）——否则发现/在库非空的混合态下本兜底把焦点
            // 投进内容首卡，引导卡永不可选（真机实拍「欢迎卡无法选中且不消失」根因之一）
            if (isPendingFirstRun()) {
                firstRunCard.takeFocusNow()
                return
            }
            // M9：兜底落焦跟随当前 tab（D3 默认=最近播放；SOURCE_RTSP/浏览发起例外落
            // 网络资源页记忆焦点）。旧「recent 空态让渡资源行首卡」级联随 D6-a 让渡链退役。
            when (currentTab) {
                TAB_RECENT -> recentRow.restoreFocusOrFirst()
                TAB_RESOURCE -> resourceRow.restoreFocusOrFirst()
                else -> liveRow.restoreFocusOrFirst()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (activeDialogs.isNotEmpty()) return true
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                moveTaskToBack(true) // 最小化到后台（M1 主页语义，spec §3.3/§8）
                return true
            }
            // MENU/INFO 等价键别名（M2 规则）——M9 L8 路由收窄（spec §4/§0.3 L8）：
            // 有效上下文仅两处=记录卡（清空记录，空表行内侧早退）+资源行（两路重扫，照
            // NetworkActivity 触发式不改自动重扫）；其余全部上下文（tab 条/设置按钮/引导卡/
            // 无焦点）=**零效果防误触**——按键消费但无动作；旧「MENU 无焦点上下文=设置对话
            // 框」兜底退役（设置入口唯一化至第一排设置按钮，L4）。M9 Task 5：资源行逐卡上下
            // 文分闸在行内侧落地（ResourceRowView.onMenuRequested——服务器卡/发现卡=重扫，
            // 添加卡=零效果），本侧只按行归属路由。
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                // M9-D1 修复波勘正：行内焦点判定走 isRowFocused()——旧 hasFocus() 因
                // GridScrollView 跳过 super.requestChildFocus 恒 false（见
                // RecentRowView.isRowFocused KDoc），记录卡 MENU 清空链路不可达。
                if (recentRow.isRowFocused()) {
                    recentRow.onMenuRequested()
                    return true
                }
                if (resourceRow.hasFocus()) {
                    resourceRow.onMenuRequested()
                    return true
                }
                if (liveRow.isRowFocused()) {
                    liveRow.onMenuRequested()
                    return true
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 主页默认键位组（UI-09：移除在无菜单上下文下无效的「菜单 选项」提示，仅留「返回 切后台」）。 */
    private fun defaultKeyBarActions(): List<Pair<String, String>> = listOf(
        getString(R.string.m3_key_name_back) to getString(R.string.m3_keybar_back_hint),
    )

    /** 三态推导（源读取方式=MainActivity 现状平移，见类 KDoc 接线披露）。 */
    private fun currentHomeState(): HomeState {
        if (CastBus.lanIp.isNullOrEmpty()) return HomeState.NoNetwork
        return HomeState.Waiting(prefs.deviceName)
    }

    /**
     * M9 双排顶栏骨架（spec §2.1/§2.4）：根列三段=row1 第一排（品牌+状态胶囊=[StatusBarView]
     * 复用实例+设置按钮）+row2 胶囊 tab 条（[TabBarView]）+tab 内容区（[tabContainer] 三页
     * 常驻叠放+光聚/首启卡 overlay）+键位条。
     *
 * 焦点环宿主（W2 出口 P1 契约+M9-D1 ①席修正）：行 View 构造以 tabContainer 为
 * focusHost（环带 z 序=行内容之上/首启卡浮层之下，且为行 View 真祖先——见 buildContent 注）
 * ——TabBarView 构造同形（focusHost=root）。
     */
    private fun buildContent(): View {
        val ff = FormFactors.from(resources)
        val pageMargin = dp(ff.pageMarginDp)
        val isCompactHeight = ff.heightClass == HeightClass.COMPACT
        val isCompactWidth = ff.widthClass == WidthClass.COMPACT
        // content 容器先行构造（W2 出口 P1：行 View 构造需以焦点环 overlay 宿主为参——
        // 宿主=下方 tabContainer，见其注）
        lateinit var content: FrameLayout
        statusBar = StatusBarView(this)
        keyBar = KeyBarView(this)
        lumenIdle = LumenIdleView(this)
        firstRunCard = FirstRunCard(this)
        content = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            val padTop = dp(ff.contentTopPadDp)
            setPadding(0, padTop, 0, 0)
        }
        // ---- tab 内容区（三页常驻 FrameLayout 叠放，spec §2.4：View 复用不销毁，切页=
        // 可见性切换+fade-through；每页行内边距/滚动自持——RecentRowView/ResourceRowView/
        // LiveRowView 各含 72dp 页边距与行内滚动，旧 rowsScroll 双行合卷容器随分页退役）
        // M9-D1 ①席修复：行卡焦点环宿主=tabContainer 本体（行 View 的真祖先——
        // offsetDescendantRectToMyCoords 契约，非祖先实测抛 IllegalArgumentException
        // 「parameter must be a descendant」）且 z 序恰合层级契约：overlay 绘于 tabContainer
        // 全部 children（行内容/空态引导卡）之上、首启引导卡（content 内后置兄弟）之下——
        // 旧宿主=content 本体时 overlay 压住更高层的首启卡浮层=用户实拍「全宽环带横穿
        // 欢迎卡且绘制在卡片之上」的层级半边根因。层级契约详见 M3Focus KDoc。
        tabContainer = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        recentRow = RecentRowView(this, tabContainer)
        resourceRow = ResourceRowView(this, tabContainer)
        liveRow = LiveRowView(this, tabContainer)
        // M9 Task 4 修复（Task 3 潜在缺陷，本 task 首个运行时触发口暴露）：tab pill 的焦点环
        // 宿主须为 pill 的**祖先**（M3Focus.placeStroke offsetDescendantRectToMyCoords 契约
        // ——content 与 tabBar 为兄弟，挂 content 恒抛 IllegalArgumentException 崩溃）。改挂
        // 根 LinearLayout：pill 祖先+overlay 恒最后绘制（环带在最上层契约仍满足）。
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@M3HomeActivity, R.color.m3_bg))
        }
        tabBar = TabBarView(this, root)

        // ---- row1 第一排（全局层）：StatusBarView 复用（品牌左+状态胶囊右，M9 L3 时钟移除
        // 在组件内侧完成）+设置按钮（可焦点，D6-m 文字+自绘齿轮）+全局 24h 时钟（M12：
        // [statusBar weight1][settingsBtn][clock marginStart/marginEnd=pageMargin]）
        val settingsBtn = buildSettingsButton()
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusBar, LinearLayout.LayoutParams(
                0, dp(ff.statusBarHeightDp),
            ).apply { weight = 1f })
            addView(settingsBtn, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_VERTICAL })
            addView(ClockView(this@M3HomeActivity), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = this@M3HomeActivity.dp(if (isCompactWidth) 8 else 16)
                marginEnd = pageMargin
                gravity = Gravity.CENTER_VERTICAL
            })
        }

        // ---- row2 第二排（tab 层）：胶囊 tab 条（72dp 页边距自挂——行组件页边距惯例）

        // M9 Task 4：recent 页高 MATCH_PARENT——行内纵向滚动容器（gridScroll）需受
        // tab 内容区高度约束才能随焦行进滚动（原单行 HSV WRAP 高无滚动诉求）
        tabContainer.addView(recentRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        // M9 Task 5：resource 页亦 MATCH_PARENT——资源页改竖排滚动列表（ScrollView 随焦
        // 入屏），高度约束链同 recent 页（原单行 HSV WRAP 高无滚动诉求）
        tabContainer.addView(resourceRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        resourceRow.visibility = View.GONE // 默认落点=最近播放（D3/R3）
        // A2.1 直播第三页（MATCH_PARENT 高度约束同 resource 页；默认 GONE）
        tabContainer.addView(liveRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        liveRow.visibility = View.GONE

        // 内容区（容器已于本函数头部先行构造——W2 出口 P1 焦点环宿主）
        // 光聚静态首帧（z 序底层=tab 内容区之下；空态装配时容器隐藏光聚独占主体区；
        // 光斑大层 640dp 越界溢出=软光斑低透明层，clip 双关放行同焦点环口径）
        content.addView(lumenIdle, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        // M9 Task 4：高度 MATCH_PARENT（同上注——recent 页网格纵向滚动的高度约束链）
        content.addView(tabContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        // 首启引导卡（overlay 底部居中，不进行区滚流——首启品牌态叠加在光聚之上，
        // 行区可见混合态=浮层不挤行布局；左右页边距随 FormFactors 响应式对齐）
        content.addView(firstRunCard, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            setMargins(
                pageMargin,
                0,
                pageMargin,
                dp(if (isCompactHeight) FIRSTRUN_BOTTOM_COMPACT_MARGIN_DP else FIRSTRUN_BOTTOM_MARGIN_DP),
            )
        })

        root.addView(topBar)
        root.addView(tabBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginStart = pageMargin
            topMargin = dp(ff.topBarGapDp)
            bottomMargin = dp(ff.tabBarGapDp)
        })
        root.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0,
        ).apply { weight = 1f })
        root.addView(keyBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ff.keyBarHeightDp),
        ))
        // M12 §4.1：root 外包 homeRoot FrameLayout（开屏 SplashView 覆盖层加在其上；
        // clipChildren=false 让 BrandMarkView 的扩散光晕可越出图标边界）
        homeRoot = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        homeRoot.addView(root, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        return homeRoot
    }

    /**
     * 第一排设置按钮（D6-m：文字「设置」+自绘齿轮 vector=[R.drawable.ic_settings_gear]
     * 白底 stroke——色由消费侧 tint 控制双态：常态 m3_text_secondary/获焦 m3_accent）。
     * 键位（spec §4 设置按钮行/D6-j）：OK=设置对话框（挂点同现行 SETUP 卡，null 诊断区——
     * 诊断数据源 W6+）；↓=回 tab 条选中 tab（[TabBarView.focusSelectedTab]，对称回跳）；
     * ↑←→=第一排端点零效果（恒消费）；焦点环=文字按钮描边（FirstRunCard okButton 同款）；
     * 键位条联动=OK「打开设置」（m3_keybar_ok_setup 既有键）。
     */
    private fun buildSettingsButton(): View {
        val gearTintNormal = ContextCompat.getColor(this, R.color.m3_text_secondary)
        val gear = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_settings_gear)
            setColorFilter(gearTintNormal)
        }
        val label = TextView(this, null, 0, R.style.M3Text_BodyM).apply {
            text = getString(R.string.m9_btn_settings)
            setTextColor(ContextCompat.getColor(this@M3HomeActivity, R.color.m3_text_secondary))
        }
        return LinearLayout(this).apply {
            id = R.id.m9_settings_btn
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            val padH = dp(SETTINGS_PAD_H_DP)
            val padV = dp(SETTINGS_PAD_V_DP)
            setPadding(padH, padV, padH, padV)
            addView(gear, LinearLayout.LayoutParams(
                dp(SETTINGS_GEAR_DP), dp(SETTINGS_GEAR_DP),
            ).apply { marginEnd = dp(SETTINGS_GEAR_GAP_DP) })
            addView(label)
            setOnClickListener {
                // 挂点同现行 SETUP 卡（spec §2.1；M3Dialogs.settings 单点）；onSaved 刷新
                // 状态带——设备名落盘回显
                M3Dialogs.settings(
                    this@M3HomeActivity,
                    M3Dialogs.SettingDiagnostics(airplayDiagnosticsText()),
                ) { refreshAll() }
            }
            // 焦点态单监听双职责（背景描边环+齿轮/文字 accent 双态——消费侧 tint，D6-m；
            // 以及键位条联动：OK=打开设置——m3_keybar_ok_setup 既有键，spec §4 设置按钮行）
            setOnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) {
                    label.setTextColor(ContextCompat.getColor(this@M3HomeActivity, R.color.m3_text_primary))
                    gear.setColorFilter(ContextCompat.getColor(this@M3HomeActivity, R.color.m3_accent))
                    GradientDrawable().apply {
                        setColor(android.graphics.Color.TRANSPARENT)
                        setStroke(
                            resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
                            ContextCompat.getColor(this@M3HomeActivity, R.color.m3_accent),
                        )
                        cornerRadius = dp(SETTINGS_RING_RADIUS_DP).toFloat()
                    }
                } else {
                    label.setTextColor(ContextCompat.getColor(this@M3HomeActivity, R.color.m3_text_secondary))
                    gear.setColorFilter(gearTintNormal)
                    null
                }
                val actions = if (hasFocus) {
                    listOf(
                        CastKeycaps.KEY_CAP_OK to getString(R.string.m3_keybar_ok_setup),
                        getString(R.string.m3_key_name_back) to getString(R.string.m3_keybar_back_hint),
                    )
                } else {
                    defaultKeyBarActions()
                }
                keyBar.setActions(*actions.toTypedArray())
            }
            // 键位（D6-j）：↓=回 tab 条选中 tab；↑←→=端点零效果（恒消费防焦点逃逸）
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        tabBar.focusSelectedTab()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    -> true
                    else -> false
                }
            }
        }
    }

    /**
     * 后台直播返回直接消费（A3a.4 / D6）：Home 已 resumed 时由
     * `PlayerActivity.finishToLiveTab()` 经 [consumeLiveReturnIfResumed] 调起——清 pending
     * （含 pendingReturnTab）并切换 TAB_LIVE（不滞留 flag，避免下次 onResume 误跳）。
     */
    override val isLiveReturnResumed: Boolean
        get() = resumed && !isFinishing && !isDestroyed

    override fun consumePendingLiveReturnDirect() {
        applyLiveReturnDirectConsume(
            clearPendingReturnTab = { pendingReturnTab = null },
            switchTab = { tab, animate -> switchTab(tab, animate) },
        )
        if (!resumed) return
        if (isPendingFirstRun()) firstRunCard.takeFocusNow() else liveRow.restoreFocusOrFirst()
    }

    /**
     * tab 页切换（spec §2.4/D6-k）：可见性切换+fade-through=M3 §5.1 token 参数**原样**
     * （审查席 fix：alpha+scale 双属性——旧页 alpha→0+scale 1→**.96** 淡出 [R.integer]
     * m3_dur_nav_exit=120ms；新页 alpha 0→1+scale **1.02→1** 淡入 m3_dur_nav_enter=200ms、
     * startDelay=exit **错峰**——「旧淡出先毕、新淡入后毕」；pivot=ViewPropertyAnimator
     * 默认视图中心（M3Focus 焦点卡 pivot 同口径）；页容器终态属性直写复位（alpha=1/scale=1）。
     * animate=false=程序化复原直切（D3 冷启/回前台路径）。
     *
     * **减少动画显式分支**（§5.3-5 场景②判别形态，R1 fix 邻域一并处置）：系统 animator
     * 缩放=0 时 [ViewPropertyAnimator.setStartDelay] **不经缩放管线归零**——若仅靠时长
     * 归零，新页 alpha=0 空白挂足原值 120ms startDelay。故 reducedMotion([M3Motion]
     * 现读）=走直切分支（终态直写瞬时完成，语义与有动画终态一致）。
     *
     * 程序化路径不发 [TabBarView.onTabSelected]（tabBar.selected 幂等 setter 不回调——
     * 回调仅用户 ←→ 驱动）；旧页焦点先记入 D2 页间记忆再隐藏（GONE 落焦后切回复位）。
     */
    fun switchTab(index: Int, animate: Boolean) {
        // 主页用户显式/程序化切 tab 均清后台直播返回 pending（D5.1/D6：避免下次无关
        // onResume/冷启误跳）；onResume 已先消费 pendingReturnLiveTab 再调用本方法，顺序安全。
        val plan = prepareTabSwitch(index, currentTab)
        val target = plan.target
        if (!plan.changed) return
        val old = currentTab
        currentTab = target
        tabBar.selected = target // 镜像同步（幂等 setter 不回调，见 KDoc）
        pageLastFocus[old] = pageOf(old).findFocus() // D2 页间焦点记忆（隐藏前捕）
        val oldPage = pageOf(old)
        val newPage = pageOf(target)
        oldPage.animate().cancel() // 快速连切：撤销前序 fade 的挂尾 endAction（cancel 不派发）
        newPage.animate().cancel()
        for (i in pageFading.indices) pageFading[i] = false // cancel 不派发 endAction——按页状态位统一复位
        if (animate && !M3Motion.reducedMotion(this)) {
            val exitMs = resources.getInteger(R.integer.m3_dur_nav_exit).toLong()
            val enterMs = resources.getInteger(R.integer.m3_dur_nav_enter).toLong()
            // 旧页：alpha→0+scale 1→.96 / 120ms（M3 §5.1 exit token 原样；终态复位属性）
            pageFading[old] = true
            oldPage.animate()
                .setStartDelay(0L)
                .alpha(0f).scaleX(EXIT_SCALE).scaleY(EXIT_SCALE)
                .setDuration(exitMs)
                .withEndAction {
                    oldPage.visibility = View.GONE
                    oldPage.alpha = 1f
                    oldPage.scaleX = 1f
                    oldPage.scaleY = 1f
                    pageFading[old] = false
                }
            // 新页：alpha 0→1+scale 1.02→1 / 200ms，startDelay=120 错峰（enter token 原样）
            newPage.visibility = View.VISIBLE
            newPage.alpha = 0f
            newPage.scaleX = ENTER_SCALE_FROM
            newPage.scaleY = ENTER_SCALE_FROM
            newPage.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(enterMs)
                .setStartDelay(exitMs) // 错峰
        } else {
            oldPage.visibility = View.GONE
            oldPage.alpha = 1f
            oldPage.scaleX = 1f
            oldPage.scaleY = 1f
            newPage.visibility = View.VISIBLE
            newPage.alpha = 1f
        }
        // M9-D1/D-A：idle（真首启）态切回最近播放 tab 时 newPage 须回到 GONE+光聚回显——
        // 仅 idle 分支复套 idle 改排（§2.5）；非 idle 时旧页 GONE 由 fade endAction 单点
        // 收口（提前 GONE 会打断 exit 动画；异步触发面经 applyIdleState 的 M9-D4 门卫
        // 不会再顶回旧页）。
        // BUG-BB-09：切 Tab 时同步复位底栏键帽与各行去重闸，避免旧 Tab 动作组残留串台
        keyBar.setActions(*defaultKeyBarActions().toTypedArray())
        recentRow.resetKeyBarDedup()
        resourceRow.resetKeyBarDedup()
        liveRow.resetKeyBarDedup()
        updateFirstRunVisibility()
        if (isIdleState()) applyIdleState(true)
    }

    /** tab 页视图寻址（[TAB_RECENT]=recentRow / [TAB_RESOURCE]=resourceRow / [TAB_LIVE]=liveRow）。 */
    private fun pageOf(index: Int): View = when (index) {
        TAB_RECENT -> recentRow
        TAB_RESOURCE -> resourceRow
        else -> liveRow
    }

    /**
     * tab 条 ↓ 进内容区落点（spec §3 tab 条域）：优先 D2 页间焦点记忆（切页前捕的上次
     * 焦点位仍可聚焦时复位）；无记忆/记忆失效=落该页首个可聚焦件（行侧 restoreFocusOrFirst
     * 单点；空页无可聚焦件=零效果，tab 条持焦——消费面在 TabBarView）。
     */
    private fun enterContentFocus(index: Int) {
        val saved = pageLastFocus[index]
        if (saved != null && saved.isShown && saved.isAttachedToWindow && saved.isFocusable &&
            pageOf(index).findFocus() == null
        ) {
            saved.requestFocus()
            return
        }
        when (index) {
            TAB_RECENT -> recentRow.restoreFocusOrFirst()
            TAB_RESOURCE -> resourceRow.restoreFocusOrFirst()
            else -> liveRow.restoreFocusOrFirst()
        }
    }

    private fun dp(v: Int): Int = M3Dim.dp(this, v)

    companion object {
        /** 状态带刷新/监听换绑 tick 间隔（MainActivity.TICK_INTERVAL_MS 同值平移）。 */
        const val TICK_INTERVAL_MS = 500L

        /** 内容区顶距（p2 稿 .content padding-top:44px）。 */
        const val CONTENT_TOP_PAD_DP = 12

        /** 首启引导卡底距（overlay 键位条上方呼吸位——紧凑高度档收敛至 12dp）。 */
        const val FIRSTRUN_BOTTOM_MARGIN_DP = 24
        const val FIRSTRUN_BOTTOM_COMPACT_MARGIN_DP = 12

        /** 第一排↔第二排间距（M9 双排顶栏；1080p 口径 ±10% 微调授权 spec §2.2 D6-l）。 */
        const val TOPBAR_GAP_DP = 12

        /** 第二排↔内容区间距（同上口径授权）。 */
        const val TABBAR_GAP_DP = 8

        /** 设置按钮水平内边距/齿轮边长/图文间距/焦点环圆角（M9 §2.1 第一排装配）。 */
        const val SETTINGS_PAD_H_DP = 16
        const val SETTINGS_PAD_V_DP = 11
        const val SETTINGS_GEAR_DP = 18
        const val SETTINGS_GEAR_GAP_DP = 8
        const val SETTINGS_RING_RADIUS_DP = 6

        /** tab 下标（R2/R3 裁决：默认落点=最近播放；A2.1 增第三 tab 直播）。 */
        const val TAB_RECENT = 0
        const val TAB_RESOURCE = 1
        const val TAB_LIVE = 2
        const val TAB_COUNT = 3

        /**
         * 进程内当前 resumed 的 Home 实例（A3a.4 / spec D6）：后台退出直播时
         * `PlayerActivity.finishToLiveTab()` 若见 Home 已 resumed 则直接清 pending 并切直播 tab
         * （不滞留 flag）；onResume 置、onPause/onDestroy 清（身份判等防误清新实例）。
         */
        @Volatile
        private var resumedInstance: M3HomeActivity? = null

        /** Home 是否已有可见 resumed 实例（供 finishToLiveTab 路由；无 UI 触碰）。 */
        internal fun isResumedInstanceActive(): Boolean =
            resumedInstance?.isLiveReturnResumed == true

        /**
         * 非前台 `finishToLiveTab()` 的 Home resumed 直接消费路径：清 pending 并切 TAB_LIVE。
         * 主线程且实例仍 resumed 才生效（否则返回 false，调用方回退 setPendingReturnLiveTab）。
         */
        internal fun consumeLiveReturnIfResumed(): Boolean =
            consumeLiveReturnIfResumed(
                resumedInstance,
                onMainThread = Looper.myLooper() == Looper.getMainLooper(),
            )

        /** 可注入目标的重载（生产零参版本委托本函数；测试用 fake [LiveReturnHome] 验证成功/拒绝分支）。 */
        internal fun consumeLiveReturnIfResumed(
            home: LiveReturnHome?,
            onMainThread: Boolean,
        ): Boolean {
            if (home == null || !onMainThread || !home.isLiveReturnResumed) return false
            home.consumePendingLiveReturnDirect()
            return true
        }

        /**
         * Home 后台直播返回直接消费核心（D5.1/D6）：清 pendingReturnTab 回调 + 清
         * `LiveSessionHolder.pendingReturnLiveTab` + 请求直切 TAB_LIVE（animate=false）。
         * 生产调用点：`M3HomeActivity.consumePendingLiveReturnDirect()`（经
         * `consumeLiveReturnIfResumed` 分派）；Activity 方法负责焦点复原。
         */
        internal fun applyLiveReturnDirectConsume(
            clearPendingReturnTab: () -> Unit,
            switchTab: (Int, Boolean) -> Unit,
        ) {
            clearPendingReturnTab()
            LiveSessionHolder.clearPendingReturnLiveTab()
            switchTab(TAB_LIVE, false)
        }

        /** switchTab 入口归一化结果（target 夹止 + 是否变更页）。 */
        internal data class TabSwitchPlan(val target: Int, val changed: Boolean)

        /**
         * switchTab 入口 production helper（`switchTab` 直接调用）：清后台直播返回 pending
         * （显式/程序化切 tab 均清）并夹止目标 tab；测试锁定清理与 clamp 语义。
         */
        internal fun prepareTabSwitch(index: Int, currentTab: Int): TabSwitchPlan {
            clearPendingOnTabSwitch()
            val target = index.coerceIn(TAB_RECENT, TAB_LIVE)
            return TabSwitchPlan(target, target != currentTab)
        }

        /**
         * Home onResume 落点纯规则（A3a.4）：优先消费 pendingReturnLiveTab（为真则同时清
         * pendingReturnTab 落 TAB_LIVE）；否则 pendingReturnTab ?: TAB_RECENT。返回的
         * `pendingTab` 恒为 null（消费后 pendingReturnTab 复位）。
         */
        internal data class HomeResumeLanding(val tab: Int, val pendingTab: Int?)

        internal fun resolveHomeResumeLanding(
            pendingTab: Int?,
            consumeLivePending: () -> Boolean,
        ): HomeResumeLanding {
            return if (consumeLivePending()) {
                HomeResumeLanding(TAB_LIVE, null)
            } else {
                HomeResumeLanding(pendingTab ?: TAB_RECENT, null)
            }
        }

        /** 显式/程序化切 tab 清理后台直播返回 pending（生产调用点：switchTab 入口）。 */
        internal fun clearPendingOnTabSwitch() {
            LiveSessionHolder.clearPendingReturnLiveTab()
        }

        /**
         * 直播返回落点 extra（D6）：PlayerActivity 退出直播时
         * `Intent(M3HomeActivity).putExtra(EXTRA_RETURN_TAB, RETURN_TAB_LIVE)`；
         * M3HomeActivity onCreate/onNewIntent one-shot 读取并立即移除。
         */
        const val EXTRA_RETURN_TAB = "io.easebeam.extra.RETURN_TAB"
        const val RETURN_TAB_LIVE = "live"

        /**
         * one-shot 读取并移除 intent 上的 [EXTRA_RETURN_TAB]；返回值为 live 标记时 true。
         * 读取后无论值都移除 extra（不写 savedState），避免重复落直播 tab。
         */
        internal fun consumeReturnTabExtra(intent: Intent?): Boolean {
            if (intent == null) return false
            val value = intent.getStringExtra(EXTRA_RETURN_TAB)
            if (value != null || intent.hasExtra(EXTRA_RETURN_TAB)) {
                intent.removeExtra(EXTRA_RETURN_TAB)
            }
            return value == RETURN_TAB_LIVE
        }

        /**
         * 新/冷启 intent 对 pendingReturnTab 的纯合并规则：仅 live extra 置 TAB_LIVE；
         * 裸 intent（VOD RTSP/history/浏览返回）原样保留既有 pending（不覆盖 SOURCE 落点）。
         */
        internal fun applyReturnTabExtra(currentPending: Int?, isLiveExtra: Boolean): Int? =
            if (isLiveExtra) TAB_LIVE else currentPending

        /** onResume 单点消费规则：返回 (落点 tab, 消费后 pending)；pending 恒清 null。 */
        internal fun consumePendingLandingTab(pending: Int?): Pair<Int, Int?> =
            (pending ?: TAB_RECENT) to null

        /** tab fade-through scale token（M3 §5.1/D6-k 原样：旧页缩出 .96/新页 1.02→1）。 */
        const val EXIT_SCALE = 0.96f
        const val ENTER_SCALE_FROM = 1.02f

        // 「MENU」「OK」拉丁键帽字面量随 M9-D2 键帽中文化退役——CastKeycaps.KEY_CAP_* 单点
    }
}


/**
 * Home 直播返回直接消费目标抽象（A3a.4 复审 minor 2）：`M3HomeActivity` 实现，生产
 * `consumeLiveReturnIfResumed()` 只依赖本接口；测试可用轻量 fake 验证成功消费/主线程/
 * resumed 拒绝分支，无需启动重型 Activity 生命周期。
 */
internal interface LiveReturnHome {
    val isLiveReturnResumed: Boolean
    fun consumePendingLiveReturnDirect()
}

/** UI 层错误码→中文文案集中映射（使用传入 Context 的资源；Home 注入仓库时传 applicationContext）。 */
internal fun liveErrorMessage(
    context: Context,
    code: LiveErrorCode,
    httpStatus: Int? = null,
): String = when (code) {
    LiveErrorCode.INVALID_URL -> context.getString(R.string.live_error_invalid_url)
    LiveErrorCode.CONNECT_TIMEOUT -> context.getString(R.string.live_error_connect_timeout)
    LiveErrorCode.HTTP_STATUS -> context.getString(R.string.live_error_http_status, httpStatus ?: 0)
    LiveErrorCode.TOO_LARGE -> context.getString(R.string.live_error_too_large)
    LiveErrorCode.SINGLE_STREAM -> context.getString(R.string.live_error_single_stream)
    LiveErrorCode.UNSUPPORTED_FORMAT -> context.getString(R.string.live_error_unsupported_format)
    LiveErrorCode.NO_CHANNELS -> context.getString(R.string.live_error_no_channels)
    LiveErrorCode.CACHE_TOO_LARGE -> context.getString(R.string.live_error_cache_too_large)
    LiveErrorCode.EPG_PARSE_FAILED -> context.getString(R.string.live_error_epg_parse_failed)
    LiveErrorCode.NO_CATCHUP -> context.getString(R.string.live_error_no_catchup)
    LiveErrorCode.DTD_FORBIDDEN -> context.getString(R.string.live_error_dtd_forbidden)
}

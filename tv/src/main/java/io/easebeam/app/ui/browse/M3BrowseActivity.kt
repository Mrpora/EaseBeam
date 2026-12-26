package io.easebeam.app.ui.browse

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.CastBus
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.Prefs
import io.easebeam.app.PlayerActivity
import io.easebeam.app.SubtitleLoadContext
import io.easebeam.app.R
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.TransportState
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.history.RecordContext
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.app.lan.FtpBrowser
import io.easebeam.app.lan.LanBrowser
import io.easebeam.app.lan.LanDataSource
import io.easebeam.app.lan.LanErrors
import io.easebeam.app.lan.LanPlaybackWiring
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.NfsBrowser
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.lan.SftpBrowser
import io.easebeam.app.lan.SftpHostKeyGate
import io.easebeam.app.lan.SmbAuth
import io.easebeam.app.lan.SmbBrowser
import io.easebeam.app.lan.WebDavBrowser
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.thumbs.ThumbGraph
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.thumbs.ThumbnailFetcher
import io.easebeam.app.network.AddServerDialog
import io.easebeam.app.network.BrowseState
import io.easebeam.app.network.SortMode
import io.easebeam.app.network.lanEntryAbsolutePath
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.thumbs.ThumbBind
import io.easebeam.app.ui.player.M3ErrorCopy
import io.easebeam.app.ui.player.M3ErrorView
import io.easebeam.app.ui.home.M3Dialogs
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanUri
import kotlinx.coroutines.runBlocking

/**
 * 浏览页（M3-W3 Task 4；spec §4.5/p5 稿）——M2 NetworkActivity **浏览态单层化替换**：
 *
 * **逻辑平移声明（M2 清单零变更，非重写）**：本类的浏览链路逐段自
 * NetworkActivity（git 历史实码）平移——
 * - 路径栈/排序/大目录分批=[BrowseState] 原类原位复用（io.easebeam.app.network，
 *   零搬迁）；
 * - 位置记忆（BACK 返回记住目录）=[onNewIntent] bare intent 原样带回（播放页
 *   CLEAR_TOP|SINGLE_TOP 复用既有实例，内存态 BrowseState 原样保留——现状机制
 *   逐字承接，Manifest launchMode/flags 形态同款）；上级返回落焦弹出的目录行
 *   （[onBack]→[focusEntryRow]，tag=path 同款）；
 * - MENU/INFO 刷新当前目录=[dispatchMenu]→[loadDirectory](push=false) 平移；
 * - OK 下钻/播放拉起=[openEntry]→[playEntry]→[playLanUri]/[playDlna]（resolve
 *   复核 miss 路由/字幕交接槽位/PlayRecorder 分型/resume 查询时序）逐字平移；
 * - 加载失败整页错误=lan_err 12 键映射经 [M3ErrorCopy.messageRes]（与退役
 *   NetworkActivity.resIdFor 同表三站同构——跨包复用披露）+ [M3ErrorView] 整页
 *   挂载（OK 重试/BACK 上级·根级回主页，语义同款）。
 *
 * **列表态不随迁**：M2 列表态（服务器列表/两路发现/添加编辑删除/MENU 重扫）已由
 * M3 主页承接（M3HomeActivity+ResourceRowView，W2 T3/T6 装配）——本页为纯浏览态，
 * Mode.LIST 分支/发现 agent/ServerListState 渲染不进本类（旧页退役归本 task）。
 *
 * **深链目标契约（现状「裸 intent 不读 extra」形态的浏览页化改写，披露）**：M2
 * NetworkActivity 两态自持无需目标输入；本页为浏览态单页，目标经进程级槽位
 * [pendingTarget] 交接（PlayerActivity.pendingSubtitleLoad 同款跨 Activity 进程
 * 静态形态——LanServerConfig 纯数据类不可直接进 intent extra，且发现源
 * disc-/ui-dlna- 临时 cfg 不在 ServerStore，按 id 重解析会引入现状无有的 miss 面）。
 * 主页浏览发起：置 [pendingTarget] 后裸 intent 拉起；播放页 BACK：裸 intent+
 * CLEAR_TOP|SINGLE_TOP 复用实例（[onNewIntent] 零动作=位置记忆）。
 * **诚实降级披露**：实例被系统回收后的 CLEAR_TOP 重建路径，M2 现状=重进列表态
 * （位置丢失）；本页无列表态，落 [pendingTarget] 进程级残留→同服务器根目录重进
 * （位置同样诚实丢失）；[pendingTarget] 为空的极端（进程重启直深链，现接线不可达）
 * →finish() 回主页。
 *
 * **LanRuntime 正式接线落点迁移（release 侧）**：[wireLanRuntimeOnce]/
 * [ensurePlaybackWired]/companion [playbackBrowser] 自 NetworkActivity 逐字平移——
 * 本页成为 release 侧 lan:// 播放数据源装配点（ExoPlayerPort.lanFactoryProvider）。
 * debug 变体两写者互覆（last-writer-wins）语义同现状披露（NetworkActivity 类 KDoc
 * 原文适用于本页）；「仅注入→UI-less 播放」W1 流程零回归（装配只在进页发生）。
 * **复制对回写指针**：修改本函数装配语义时须同步核对 RecentRowView.wireLanRuntimeOnce
 * （M3 主页轻量侧，互指义务）。
 *
 * 线程模型（NetworkActivity 类 KDoc 同款纪律逐字适用）：全部 view 操作主线程；浏览
 * IO 走独立 daemon 线程阻塞等浏览器内部 LanIoExecutor.submit 结果（浏览器方法绝不
 * 在 ioExecutor 池线程内调用——嵌套提交自锁）；resume 查询专用 daemon 线程
 * （lan-resume-lookup）+runOnUiThread 回主；过期响应由代数计数器 [browseGen] 丢弃。
 *
 * E2E 锚兼容（tools/e2e_lan_browse.py；M12 Task 6 去掉「返回上一级」父行，首行=首个条目）：
 * 条目行名文本同现状渲染（「movie1.mkv」等文件名、「▸ videos」系目录名由图标位分立
 * 不进名文本——contains 锚不受影响）；「items ·」计数行（lan_entry_count 键逐字复用）；
 * 加载行「Loading…」（lan_loading 键逐字复用）；根级 BACK 回主页「网络资源」锚归主页
 * （ResourceRowView 行头，零触碰）。
 *
 * M12 Task 6（spec §4.6）：顶部动作行（面包屑下方、列表上方 64dp；左摘要+右「搜索」「排序」
 * 两个焦点按钮；共享列表/加载/错误态整体 GONE 不参与焦点）；搜索=当前目录过滤（全量
 * 非分批，query 变更重置揭示游标）；排序=6 模式持久化 Prefs.browseSortMode；去掉父行后
 * 列表焦点索引即条目下标（BACK 的 canGoUp/pop 语义不变）。
 */
class M3BrowseActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- 进程级装配（onCreate 首行正式接线——NetworkActivity 同名段平移）----
    private lateinit var store: ServerStore

    // ---- 浏览态（NetworkActivity 同名段平移）----
    private val browseState = BrowseState()
    private var browseCfg: LanServerConfig? = null

    /** M12 Task 5（spec §4.3）：SMB 共享列表态（虚拟根——已知共享 + 手动输入；BACK 退出页面）。 */
    private var shareLevel: Boolean = false

    /** M12 Task 5（spec §4.3）：当前正在浏览的 SMB 共享名；非共享态为 null。 */
    private var activeShare: String? = null

    /** ux T11（spec §3.6.1）：SMB 共享枚举三态（加载中 / 失败类别 / 枚举成功快照）。 */
    private var shareEnumLoading: Boolean = false
    private var shareEnumError: LanErrorCategory? = null
    private var shareEnumResults: List<String>? = null

    /** M12 Task 6（spec §4.6）：当前目录搜索关键词（null=不过滤）；跨目录/刷新清空。 */
    private var searchQuery: String? = null

    /** 浏览请求代数计数：过期响应丢弃（切页/返回/刷新取消语义）。 */
    private var browseGen = 0

    /** T9 播放起播代数计数：防连点 A→B 时旧后台任务回写覆盖 pendingPlayQueue/起播。 */
    @Volatile
    internal var playGen = 0L

    /** 在途加载目标（错误页 OK 重试的依据）。 */
    private var pendingPath: String = ""
    private var pendingPush: Boolean = true
    /** BUG-BB-13：记录加载失败的目标路径，供面包屑回显与 BACK 返回父目录。 */
    private var failedPath: String? = null

    /**
     * 浏览连接缓存（cfg.id → (协议, browser)；onDestroy 全量 close——NetworkActivity
     * 同名段平移，值带协议防编辑态换协议误用，CHM 支撑跨线程口径同款）。
     */
    private val browsers =
        java.util.concurrent.ConcurrentHashMap<String, Pair<LanProtocol, LanBrowser>>()

    @Volatile
    private var destroyed = false

    // ---- 会话联动（M3HomeActivity 同名段平移——M8 P-B fix M-2 DLNA push 承接）----
    /** 前台旗标（home 同款）：listener 反应守卫 + 换绑 sweep 闸（onResume/onPause 维护）。 */
    private var resumed = false

    /** 当前挂监听的会话实例（换绑判等锚——home 同名段；onDestroy 注销并清 null）。 */
    private var attachedSession: CastSession? = null

    // ---- 视图 ----
    private lateinit var root: FrameLayout
    private lateinit var breadcrumbBar: BreadcrumbBar
    private lateinit var browseColumn: LinearLayout

    // ---- 动作行（M12 Task 6；spec §4.6）----
    private lateinit var actionRow: LinearLayout
    private lateinit var actionSummary: TextView
    private lateinit var searchBtn: TextView
    private lateinit var sortBtn: TextView

    /** 整页错误覆盖层（M3ErrorView 同构——M2 错误行整页语义 + spec §4.5 错误态形态）。 */
    private lateinit var errorOverlay: M3ErrorView

    // ------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wireLanRuntimeOnce()
        buildViews()
        setContentView(root)
        // 页面转场挂接（M3-W4 T3 fade-through 唯一转场；减少动画=直切）
        M3Motion.applyNavTransition(this, isEnter = true)
        // 深链目标（见类 KDoc「深链目标契约」）：pendingTarget 空的极端=finish 回主页
        // （诚实降级，现接线不可达——主页浏览发起必先置入）
        val target = pendingTarget
        if (target == null) {
            pendingOpenShareRoot = false // M12 Task 5：早退路径清进程级槽位（spec §4.3）
            finish()
            M3Motion.applyNavTransition(this, isEnter = false) // 退出侧挂接（诚实降级路径）
            return
        }
        enterBrowse(target)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // CLEAR_TOP|SINGLE_TOP 复用实例（播放页 BACK 路径）：bare intent 无目标语义=
        // 「原样带回」——内存态 BrowseState 原样保留、回前台即呈现（M2 位置记忆现状
        // 机制，NetworkActivity 默认 onNewIntent 同效；此处零动作显式化钉语义）
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        CompanionWindowTracker.onActivityResumed(this, "BROWSE")
        // 入口语义平移（M3HomeActivity/PlayerActivity onResume/onPause 同款对称维护）：
        // T8 拉起判定依据——浏览页前台即 uiVisible=true，拉起判别落 BAL 直拉分支（此前
        // 浏览页恒落 FSI notify 兜底盲区——E-5 ①席 M-1 定性，M8 P-B 清偿；DLNA 侧
        // push 承接由下方 sessionListener 负责——本位置 true 会抑制服务侧 post 门，
        // 两路径互补，M8 P-B fix 轮 evidence §4 真语义披露）
        CastBus.uiVisible = true
        ensureSessionListener()
        mainHandler.postDelayed(sessionRebindSweep, SESSION_REBIND_SWEEP_MS)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        CastBus.uiVisible = false
        CompanionWindowTracker.onActivityPaused(this)
        mainHandler.removeCallbacks(sessionRebindSweep)
    }

    override fun onDestroy() {
        destroyed = true
        browseGen++
        playGen++
        // 会话监听注销+换绑 sweep 收尾（M3HomeActivity.onDestroy 同款平移）
        mainHandler.removeCallbacks(sessionRebindSweep)
        attachedSession?.removeListener(sessionListener)
        attachedSession = null
        val toClose = synchronized(browsers) {
            val copy = browsers.values.map { it.second }
            browsers.clear()
            copy
        }
        for (b in toClose) runCatching { b.close() } // §3.3：浏览连接随页面关闭
        // M12 §4.4：浏览页销毁则自动连播队列失效（仅清自有归属，不误清后起浏览实例的队列）
        if (PlayerActivity.pendingPlayQueue?.ownerToken === this) {
            PlayerActivity.pendingPlayQueue = null
        }
        // W5 T4：缩略图装配单例释放挂点（ThumbGraph 按需重建语义——见其类 KDoc；
        // 在途回执随 release 终止，UI 侧占位态=▶ glyph 诚实边界）
        ThumbGraph.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 会话联动（M3HomeActivity 同款平移——M8 P-B fix M-2）

    /**
     * DLNA push PLAYING 前台承接（[M3HomeActivity] sessionListener 逐字平移）：本页
     * 前台时 uiVisible=true 抑制 ReceiverService 的 post 门（stateListener 判 `!uiVisible`
     * 才 post pullUpPlayer），拉起意图由本页自跳播放页兑现（home 原注释「两条路径互补」
     * 同语义——后台页零承接时交还服务侧全屏意图通知路径）。
     *
     * **防双反应**（仅前台页承接）：守卫 [resumed] 与 home 同款——home 亦在栈内存活时
     * 其同款守卫（`resumed=false`）阻断，两页守卫互斥（同一时刻至多一个 Activity
     * resumed）保证恰前台单页反应；双双 false（launcher/他应用前台）双静默，服务侧
     * `!uiVisible` 门放行 FSI 通知兜底。注册/注销时机镜像 home lifecycle 形态：
     * onResume `ensureSessionListener`+sweep 启动 / onPause sweep 停（监听**不注销**
     * ——暂停窗反应由 [resumed] 守卫拦，与 home 口径一致）/ onDestroy 注销+清 null。
     *
     * **过滤面**（AirPlay 不误跳）：`(CastBus.session as? DlnaReceiverSessionAdapter)`
     * 换型——AirPlay 会话（AirPlaySession 入槽）得 null 零挂监听，其拉起归
     * AirPlayService.pullUpCastPage BAL 直拉分支（M8 P-B A/B 冒烟在档），误跳
     * PlayerActivity 构造性不可能；DLNA 经薄适配器 `castSession` 显式解包（home B-2
     * 换型同款）。
     */
    private val sessionListener: (TransportState) -> Unit = { state ->
        mainHandler.post {
            // 主页可见时 uiVisible=true 会抑制 ReceiverService 的通知拉起路径，
            // 由本页负责跳转播放页（后台时靠全屏意图通知，两条路径互补）——
            // 浏览页（本页）前台时同语义承接（home 注释逐字+本页指称平移）
            if (resumed && state == TransportState.PLAYING) openPlayer()
        }
    }

    /** session 监听随服务生命周期换绑（改名/重发现/START_STICKY 都会换实例——home 同款）。 */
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
     * 换绑 sweep（M3HomeActivity.tickRunnable 的 ensureSessionListener 复读职责平移）：
     * 本页无 500ms tick，独立只读 sweep 同周期兜底「页保持前台期间槽实例更换」窗
     * （前台持续 resumed 期间的可达交换=AirPlay claim TOOK_OVER——伴随 M3CastActivity
     * 拉起即本页失前台上闸，实用窗趋零；sweep 系 home 形态忠实 mirror 的兜底面而非
     * 实用主路径，如实披露）。onResume 启动 / onPause+onDestroy removeCallbacks
     * （home `if (!resumed) return` 不续排+双处 removeCallbacks 同款纪律）。
     */
    private val sessionRebindSweep = object : Runnable {
        override fun run() {
            if (!resumed) return
            ensureSessionListener()
            mainHandler.postDelayed(this, SESSION_REBIND_SWEEP_MS)
        }
    }

    /**
     * LanRuntime 正式接线（NetworkActivity.wireLanRuntimeOnce 逐字平移——KDoc 指针
     * 更新为本页；复制对=RecentRowView.wireLanRuntimeOnce，互指义务见类 KDoc）。
     */
    private fun wireLanRuntimeOnce() {
        val cached = companionStore
        if (cached != null) {
            store = cached
            return
        }
        val appContext = applicationContext
        val s = ServerStore(Prefs(appContext), CredVault(appContext))
        LanRuntime.install(s)
        // W5 T3：HistoryStore 进程级装配（双检 lazy holder，幂等先到先得——
        // ReceiverService.assemble/M3 主页为另两接线入口，披露见 PlayRecorder 类 KDoc）
        PlayRecorder.init(appContext)
        companionStore = s
        store = s
        ensurePlaybackWired()
    }

    /**
     * lan:// 播放数据源正式装配（NetworkActivity.ensurePlaybackWired 逐字平移——
     * release 侧落点随旧页退役迁至本页）：进程级单次（主线程 check-then-act 幂等）。
     * [companionPlaybackBrowser] 必须是进程自有实例（严禁复用本 Activity 的 browsers
     * 缓存——onDestroy 全量 close 会切断「浏览页被回收而播放不中断」）。
     */
    private fun ensurePlaybackWired() {
        // D-M10-7：装配收口到 LanPlaybackWiring（应用级单点，主入口/本页任一处先到先装）
        LanPlaybackWiring.ensure(applicationContext, companionStore)
    }

    // ------------------------------------------------------------ 键位（§4.8 平移）

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                dispatchMenu()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                onBack()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** MENU/INFO：刷新当前目录（共享列表态=重新异步枚举共享并保持焦点索引，spec §3.6.1）。 */
    private fun dispatchMenu() {
        if (shareLevel) {
            val focusedIdx = (0 until browseColumn.childCount)
                .firstOrNull { browseColumn.getChildAt(it).isFocused } ?: -1
            loadShareList(focusChild = focusedIdx)
            return
        }
        clearSearchQuery()
        loadDirectory(browseState.currentPath, push = false)
    }

    /**
     * BACK（M12 Task 5 判定顺序钉死，spec §4.3）：
     * 1. 共享列表态 → 退出页面；
     * 2. SMB 共享目录根（activeShare != null && !canGoUp）：
     *    - `loading && levelCount > 0` → 取消在途重载留在当前级；
     *    - 否则（首次加载中/已加载/错误覆盖层）→ 回共享列表（绝不渲染空目录）；
     * 3. 其余 → 现状 pop（canGoUp）或 finish。
     */
    private fun onBack() {
        playGen++
        if (shareLevel) {
            finish()
            M3Motion.applyNavTransition(this, isEnter = false)
            return
        }
        if (browseCfg?.protocol == LanProtocol.SMB && activeShare != null && !browseState.canGoUp) {
            if (browseState.loading && browseState.levelCount > 0) {
                browseGen++
                browseState.loading = false
                browseState.error = null
                renderBrowse()
                return
            }
            backToShareList()
            return
        }
        if (browseState.error != null && failedPath != null && failedPath != browseState.currentPath) {
            browseState.error = null
            failedPath = null
            browseGen++
            browseState.loading = false
            renderBrowse()
            return
        }
        if (browseState.canGoUp) {
            browseState.error = null
            failedPath = null
            browseGen++ // 在途响应作废
            browseState.loading = false
            clearSearchQuery()
            val popped = browseState.pop()
            renderBrowse()
            popped?.let { focusEntryRow(it) }
        } else {
            finish()
            M3Motion.applyNavTransition(this, isEnter = false) // 退出侧挂接（BACK 回主页 fade-through）
        }
    }

    // ------------------------------------------------------------ 浏览态（NetworkActivity 同名段平移）

    private fun enterBrowse(cfg: LanServerConfig) {
        // 发现卡直进槽位读取即清零（spec §4.3）
        val directShare = pendingOpenShareRoot
        pendingOpenShareRoot = false
        browseCfg = cfg
        clearSearchQuery()
        // M12 Task 6：排序模式从 Prefs 载入（默认/非法回退 NAME_ASC），下次进入沿用
        browseState.setSortMode(SortMode.fromName(Prefs(this).browseSortMode))
        browseState.reset()
        browseState.loading = false
        browseState.error = null
        if (cfg.protocol == LanProtocol.SMB) {
            if (!directShare || cfg.share.isBlank()) {
                // SMB 顶层=共享文件夹列表（虚拟根 → 异步 SRVSVC 枚举，spec §3.6.1）
                shareLevel = true
                activeShare = null
                loadShareList()
                return
            }
            // 发现卡已显式选择共享 → 直进共享根（不再二次选择）
            enterShare(cfg.share)
            return
        }
        loadDirectory(path = "", push = true)
    }

    /** 主机键归一化 + 记忆写入（spec §4.3；不含凭据）。 */
    private fun rememberShare(cfg: LanServerConfig, share: String) {
        Prefs(this).rememberSmbShare(Prefs.smbHostKey(cfg.host, cfg.port), share)
    }

    /**
     * 进入某共享根（spec §4.3）：共享名经 [LanPaths.requireSafe] 校验（非法 toast 服务器错误
     * 不进入）→ 记忆写入 → `browseCfg=cfg.copy(share=共享名)`、`activeShare=共享名`、
     * `shareLevel=false`、重置状态并 `loadDirectory("", push=true)`。
     */
    private fun enterShare(name: String) {
        val cfg = browseCfg ?: return
        val share = name.trim()
        try {
            LanPaths.requireSafe(share, allowEmpty = false)
        } catch (e: IllegalArgumentException) {
            toast(R.string.lan_err_server_error)
            return
        }
        clearSearchQuery()
        playGen++
        browseCfg = cfg.copy(share = share)
        activeShare = share
        shareLevel = false
        rememberShare(cfg, share)
        browseState.reset()
        browseState.error = null
        loadDirectory(path = "", push = true)
    }

    /** 共享根 BACK → 回共享列表态（取消在途加载、清错误、重置目录状态；焦点落回原共享行）。 */
    private fun backToShareList() {
        val lastShare = activeShare
        browseGen++
        clearSearchQuery()
        browseState.loading = false
        browseState.error = null
        browseState.reset()
        activeShare = null
        shareLevel = true
        errorOverlay.visibility = View.GONE
        if (shareEnumResults == null && !shareEnumLoading) {
            loadShareList(focusShare = lastShare)
        } else {
            renderShareList(focusShare = lastShare)
        }
    }

    /**
     * 异步枚举 SMB 共享（ux T11，spec §3.6.1）：进入即置 loading 态渲染（含永久手动输入行），
     * 后台线程调 `SmbBrowser.listShares`（防在 `ioExecutor` 池内嵌套提交自锁），
     * 代数守卫 [browseGen] + [destroyed] + [shareLevel] 丢弃过期响应。
     */
    private fun loadShareList(focusShare: String? = null, focusChild: Int = -1) {
        val cfg = browseCfg ?: return
        val gen = ++browseGen
        shareEnumLoading = true
        shareEnumError = null
        shareEnumResults = null
        renderShareList(focusShare = focusShare, focusChild = focusChild)
        val fetcher = testShareListFetcher ?: { target ->
            (browserFor(target) as SmbBrowser).listShares(target)
        }
        Thread({
            val fetched: Result<List<String>> = try {
                Result.success(fetcher(cfg))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (destroyed || gen != browseGen || !shareLevel) return@runOnUiThread
                shareEnumLoading = false
                fetched.onSuccess { list ->
                    shareEnumError = null
                    shareEnumResults = list
                }.onFailure { err ->
                    shareEnumResults = null
                    shareEnumError = if (err is Exception) errorCategory(err) else LanErrorCategory.SERVER_ERROR
                }
                renderShareList(focusShare = focusShare, focusChild = focusChild)
            }
        }, "lan-smb-shares").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * SMB 共享列表渲染（ux T11 三态，spec §3.6.1）：
     * - loading：显示「正在获取共享列表…」信息行 + 永久手动输入行；
     * - success：渲染 `enumerated ∪ 记忆集合 ∪ {cfg.share}`（排序去重）+ 永久手动输入行；
     * - failure：显示柔和错误提示行（`LanErrors` 映射文案）+ 回退 `记忆集合 ∪ {cfg.share}` + 永久手动输入行。
     * 若异步完成时用户已聚焦某行（如手动输入行），按 tag 保持焦点不抢回首行。
     */
    private fun renderShareList(focusShare: String? = null, focusChild: Int = -1) {
        if (destroyed) return
        val cfg = browseCfg ?: return
        val host = cfg.host
        val serverName = cfg.displayName.takeIf { it.isNotBlank() } ?: host
        val key = Prefs.smbHostKey(host, cfg.port)
        val prefs = Prefs(this)
        // 在库配置的 cfg.share 非空自动补记；枚举结果不自动落记忆（避免临时/管理共享污染）
        if (cfg.share.isNotBlank()) prefs.rememberSmbShare(key, cfg.share.trim())
        val fallbackShares = SmbShares.merge(prefs.smbKnownShares(key), cfg.share)
        val shares = SmbShares.merge(shareEnumResults.orEmpty(), prefs.smbKnownShares(key), cfg.share)
        val focusedTag = browseColumn.focusedChild?.tag
        errorOverlay.visibility = View.GONE
        updateActionRow()
        val displayCount = if (shareEnumLoading) 0 else shares.size
        breadcrumbBar.render(
            listOf(BrowseModel.Crumb(serverName, isCurrent = true)),
            getString(R.string.lan_entry_count, displayCount, BrowseModel.statusTail(LanProtocol.SMB, host)),
        )
        browseColumn.removeAllViews()
        when {
            shareEnumLoading -> {
                browseColumn.addView(
                    infoLine(getString(R.string.m3_browse_share_loading)).apply {
                        tag = TAG_SHARE_LOADING_ROW
                    },
                )
            }
            shareEnumError != null -> {
                val reason = getString(messageRes(shareEnumError!!))
                browseColumn.addView(
                    infoLine(getString(R.string.m3_browse_share_enum_failed, reason)).apply {
                        tag = TAG_SHARE_ERROR_ROW
                    },
                )
                for (share in fallbackShares) {
                    browseColumn.addView(shareRow(share))
                }
                if (fallbackShares.isEmpty()) {
                    browseColumn.addView(retryShareEnumRow())
                }
            }
            else -> {
                if (shares.isEmpty()) {
                    browseColumn.addView(infoLine(getString(R.string.m3_browse_share_empty)))
                }
                for (share in shares) {
                    browseColumn.addView(shareRow(share))
                }
            }
        }
        val targetIdx = when {
            focusShare != null -> (0 until browseColumn.childCount)
                .firstOrNull { browseColumn.getChildAt(it).tag == focusShare } ?: 0
            focusChild >= 0 -> focusChild.coerceIn(0, (browseColumn.childCount - 1).coerceAtLeast(0))
            focusedTag != null -> (0 until browseColumn.childCount)
                .firstOrNull { browseColumn.getChildAt(it).tag == focusedTag && browseColumn.getChildAt(it).isFocusable } ?: 0
            else -> 0
        }
        browseColumn.post {
            if (destroyed) return@post
            // 从目标下标起找首个可聚焦子行（跳过非焦点信息行）
            for (i in targetIdx until browseColumn.childCount) {
                val child = browseColumn.getChildAt(i)
                if (child.isFocusable) {
                    child.requestFocus()
                    return@post
                }
            }
        }
    }

    /** 共享行（DIR ▸ 名称=共享名；文件夹矢量图标已明确语义，不再冗余附加右缘「共享文件夹」文案）；点击=记忆 + 进入共享根。 */
    private fun shareRow(share: String): View = BrowseRowView(this).apply {
        bind(BrowseRowKind.DIR, share, "")
        tag = share
        setOnClickListener { enterShare(share) }
        installFocus(dp(ROW_HEIGHT_DP))
    }.also { it.layoutParams = rowParams() }

    /** 枚举失败且无回退共享时的重试行（确保遥控器始终有可聚焦落点）。 */
    private fun retryShareEnumRow(): View = BrowseRowView(this).apply {
        bind(BrowseRowKind.DIR, getString(R.string.live_error_retry), "")
        tag = TAG_SHARE_RETRY_ROW
        setOnClickListener { loadShareList() }
        installFocus(dp(ROW_HEIGHT_DP))
    }.also { it.layoutParams = rowParams() }

    /**
     * 列目录（§3.3 浏览动作可取消）：独立 daemon 线程阻塞等浏览器内部 io.submit 结果
     （浏览器方法绝不在 ioExecutor 池线程内调——嵌套提交自锁，类 KDoc）；过期响应按
     代数丢弃。[push]=true 下钻（成功后 push 栈）；false 刷新/重试（replaceTop）。
     */
    private fun loadDirectory(path: String, push: Boolean) {
        val cfg = browseCfg ?: return
        playGen++
        val gen = ++browseGen
        pendingPath = path
        pendingPush = push
        failedPath = null
        browseState.loading = true
        browseState.error = null
        renderBrowse()
        Thread({
            val entries: List<LanEntry> = try {
                browserFor(cfg).list(cfg, path)
            } catch (e: Exception) {
                runOnUiThread {
                    if (destroyed || gen != browseGen) return@runOnUiThread
                    browseState.loading = false
                    browseState.error = errorCategory(e)
                    failedPath = path
                    renderBrowse()
                    // 焦点落整页错误视图（可聚焦，OK=重试）——否则错误页无焦点落点；
                    // post 到布局后执行（焦点环绘制可靠性，fix r2 先例同款）
                    errorOverlay.post {
                        if (destroyed) return@post
                        if (errorOverlay.primaryView.visibility == View.VISIBLE) {
                            errorOverlay.primaryView.requestFocus()
                        } else {
                            errorOverlay.requestFocus()
                        }
                    }
                }
                return@Thread
            }
            runOnUiThread {
                if (destroyed || gen != browseGen) return@runOnUiThread
                browseState.loading = false
                failedPath = null
                if (push || browseState.currentPath != path) browseState.push(path, entries)
                else browseState.replaceTop(entries)
                renderBrowse()
                // 下钻/刷新后落位于新目录首行（为空时回落「排序」按钮——spec §4.6 不得焦点悬空）。
                // post 到布局后执行：紧跟 renderBrowse 的同步 requestFocus 在视图未完成首次
                // 布局时焦点环绘制不可靠（fix r2 走查实证——a11y 已 focused 但焦点环不渲染）
                browseColumn.post {
                    if (destroyed) return@post
                    val first = firstFocusableChild()
                    if (first != null) first.requestFocus() else focusSortButtonIfVisible()
                }
            }
        }, "lan-browse").apply {
            isDaemon = true
            start()
        }
    }

    /** 错误页 OK 重试：按原语义重拉在途目标（NetworkActivity.retryPending 平移）。 */
    private fun retryPending() = loadDirectory(pendingPath, pendingPush)

    /**
     * 浏览态渲染：错误整页 / 加载行 / 条目行（字幕隐藏+搜索过滤+分批）/ 空态。
     *
     * M12 Task 6：不再渲染「返回上一级」父行（首行=首个条目）；空态优先级钉死——
     * `searchQuery` 非空且过滤后总数为 0 → 恒显示 `m3_browse_search_empty`（即使原目录为空
     * 或仅字幕）；query 为空时维持现状（仅字幕说明行 / 空目录引导行）。列表重渲染后
     * 按 path 恢复焦点条目（排序/续载保持焦点）；焦点行消失时回落「排序」按钮。
     */
    private fun renderBrowse() {
        if (destroyed) return
        val cfg = browseCfg
        renderBreadcrumb(cfg)
        val focusedPath = browseColumn.focusedChild?.tag as? String
        val error = browseState.error
        val query = searchQuery
        when {
            error != null -> {
                browseColumn.removeAllViews()
                val store = companionStore
                val isAuthError = error == LanErrorCategory.AUTH_FAILED && cfg != null && store != null
                errorOverlay.render(
                    error,
                    R.string.lan_err_server_error,
                    R.string.lan_retry_hint,
                    primaryLabel = getString(
                        if (isAuthError) R.string.m3_keybar_ok_creds else R.string.live_error_retry,
                    ),
                    onPrimary = {
                        if (isAuthError && cfg != null && store != null) {
                            AddServerDialog(this, store, editCfg = cfg).show { updated ->
                                browseCfg = updated
                                retryPending()
                            }
                        } else {
                            retryPending()
                        }
                    },
                )
                errorOverlay.visibility = View.VISIBLE
            }
            browseState.loading -> {
                errorOverlay.visibility = View.GONE
                browseColumn.removeAllViews()
                browseColumn.addView(infoLine(getString(R.string.lan_loading)))
            }
            else -> {
                errorOverlay.visibility = View.GONE
                browseColumn.removeAllViews()
                val entries = browseState.visibleEntries(query)
                for ((index, entry) in entries.withIndex()) {
                    browseColumn.addView(entryRow(entry, index))
                }
                val total = browseState.visibleTotal(query)
                if (query != null && total == 0) {
                    // 搜索空态优先：即使原目录为空/仅字幕也显示「没有找到匹配项」（与空目录同款居中引导）
                    browseColumn.addView(emptyLine(getString(R.string.m3_browse_search_empty)))
                } else if (browseState.subtitlesOnly) {
                    // 仅字幕无视频/子目录：禁用说明行（§4.3；字幕条目数据保留，仅 UI 隐藏）
                    browseColumn.addView(infoLine(getString(R.string.lan_only_subs)))
                } else if (total == 0) {
                    // 空目录=居中引导（spec §4.5「此文件夹为空」——新键 m3_browse_empty_dir）
                    browseColumn.addView(emptyLine(getString(R.string.m3_browse_empty_dir)))
                }
            }
        }
        updateActionRow()
        restoreFocusAfterRender(focusedPath)
    }

    /**
     * 重渲染后按 path 恢复焦点条目；条目消失/焦点原本不在列表内时回落「排序」按钮
     * （仅动作行可见时；共享列表/加载/错误态动作行 GONE 绝不向隐藏按钮落焦）。
     */
    private fun restoreFocusAfterRender(focusedPath: String?) {
        if (destroyed || actionRow.visibility != View.VISIBLE) return
        val keep = if (focusedPath == null) {
            null
        } else {
            (0 until browseColumn.childCount)
                .map { browseColumn.getChildAt(it) }
                .firstOrNull { it.tag == focusedPath && it.isFocusable }
        }
        browseColumn.post {
            if (destroyed) return@post
            if (actionRow.visibility != View.VISIBLE) return@post
            if (focusedPath == null) {
                // 原焦点不在列表行（弹窗/动作行/悬空）：重建后仍不列表内才回落排序按钮
                if (browseColumn.focusedChild == null) sortBtn.requestFocus()
            } else if (keep != null && keep.isAttachedToWindow) {
                keep.requestFocus()
            } else {
                sortBtn.requestFocus()
            }
        }
    }

    /** 仅动作行可见时把焦点落到「排序」按钮（动作行 GONE 时 no-op，不向隐藏视图落焦）。 */
    private fun focusSortButtonIfVisible() {
        if (destroyed) return
        if (!::actionRow.isInitialized || actionRow.visibility != View.VISIBLE) return
        sortBtn.requestFocus()
    }

    /** 顶部面包屑+右缘源信息（现状 browseTitle/browseStatus 渲染段平移拼装）。 */
    private fun renderBreadcrumb(cfg: LanServerConfig?) {
        val name = cfg?.displayName.orEmpty()
        val host = cfg?.host.orEmpty()
        val protocol = cfg?.protocol
        val crumbText = when {
            protocol == null -> ""
            browseState.error != null -> BrowseModel.statusTail(protocol, host)
            else -> getString(
                R.string.lan_entry_count,
                browseState.visibleTotal(searchQuery),
                BrowseModel.statusTail(protocol, host),
            )
        }
        // M12 Task 5（spec §4.3）：共享目录内根段后插入共享名段（BrowseModel 签名不改）
        val activePath = if (browseState.error != null) (failedPath ?: browseState.currentPath) else browseState.currentPath
        val crumbPath = activeShare?.let { share ->
            if (activePath.isEmpty()) share else "$share/$activePath"
        } ?: activePath
        breadcrumbBar.render(BrowseModel.crumbs(name, host, crumbPath), crumbText)
    }

    private fun renderBrowseWithFocus(index: Int) {
        renderBrowse()
        browseColumn.post { // post 同上：布局后再恢复焦点（焦点环绘制可靠性）
            if (destroyed) return@post
            // 去掉父行后条目下标即 child 下标（M12 Task 6）
            browseColumn.getChildAt(index)?.takeIf { it.isFocusable }?.requestFocus()
        }
    }

    private fun openEntry(entry: LanEntry) {
        val cfg = browseCfg ?: return
        when {
            entry.isDir -> {
                clearSearchQuery()
                loadDirectory(lanEntryAbsolutePath(cfg.protocol, browseState.currentPath, entry.path), push = true)
            }
            entry.isVideo || entry.isAudio -> playEntry(cfg, entry)
            entry.isImage -> openImageViewer(cfg, entry)
            entry.isMarkdown -> openDocViewer(cfg, entry, io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.MARKDOWN)
            entry.isPdf -> openDocViewer(cfg, entry, io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.PDF)
            entry.isText || entry.isSubtitle -> openDocViewer(cfg, entry, io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.TEXT)
            else -> {
                val ext = io.easebeam.domain.lan.VideoTypes.extensionOf(entry.name)?.let { ".$it" } ?: entry.name
                Toast.makeText(this, getString(R.string.m3_browse_unsupported_file, ext), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openImageViewer(cfg: LanServerConfig, entry: LanEntry) {
        val images = browseState.visibleEntries(searchQuery).filter { it.isImage }
        if (images.isEmpty()) return
        if (cfg.protocol == LanProtocol.DLNA) {
            val gen = ++browseGen
            Thread({
                val url = try {
                    (browserFor(cfg) as DlnaBrowser).resUrl(cfg, entry.path)
                } catch (e: Exception) {
                    runOnUiThread { if (!destroyed && gen == browseGen) toast(messageRes(errorCategory(e))) }
                    null
                }
                runOnUiThread {
                    if (destroyed || gen != browseGen) return@runOnUiThread
                    if (url == null || !DlnaBrowser.isAllowedDlnaMediaUrl(url)) {
                        toast(R.string.lan_err_source_unavailable)
                        return@runOnUiThread
                    }
                    io.easebeam.app.ui.viewer.MediaViewerActivity.pendingRequest =
                        io.easebeam.app.ui.viewer.MediaViewerActivity.Request(
                            mode = io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.IMAGE,
                            items = listOf(io.easebeam.app.ui.viewer.MediaViewerActivity.Item(entry.name, url)),
                            initialIndex = 0,
                        )
                    startActivity(Intent(this, io.easebeam.app.ui.viewer.MediaViewerActivity::class.java))
                }
            }, "lan-dlna-image").apply { isDaemon = true; start() }
            return
        }
        if (LanRuntime.resolve(cfg.id) == null) {
            toast(messageRes(missCategory(cfg.id)))
            return
        }
        val items = images.mapNotNull { img ->
            try {
                val uri = LanUri.encode(cfg, lanEntryAbsolutePath(cfg.protocol, browseState.currentPath, img.path))
                io.easebeam.app.ui.viewer.MediaViewerActivity.Item(img.name, uri)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (items.isEmpty()) {
            toast(R.string.lan_err_server_error)
            return
        }
        val targetIdx = images.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)
            .coerceAtMost(items.lastIndex)
        io.easebeam.app.ui.viewer.MediaViewerActivity.pendingRequest =
            io.easebeam.app.ui.viewer.MediaViewerActivity.Request(
                mode = io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.IMAGE,
                items = items,
                initialIndex = targetIdx,
            )
        startActivity(Intent(this, io.easebeam.app.ui.viewer.MediaViewerActivity::class.java))
    }

    private fun openDocViewer(
        cfg: LanServerConfig,
        entry: LanEntry,
        mode: io.easebeam.app.ui.viewer.MediaViewerActivity.Mode,
    ) {
        val mono = mode == io.easebeam.app.ui.viewer.MediaViewerActivity.Mode.TEXT &&
            io.easebeam.app.ui.viewer.MediaViewerActivity.isMonospaceExt(entry.name)
        if (cfg.protocol == LanProtocol.DLNA) {
            val gen = ++browseGen
            Thread({
                val url = try {
                    (browserFor(cfg) as DlnaBrowser).resUrl(cfg, entry.path)
                } catch (e: Exception) {
                    runOnUiThread { if (!destroyed && gen == browseGen) toast(messageRes(errorCategory(e))) }
                    null
                }
                runOnUiThread {
                    if (destroyed || gen != browseGen) return@runOnUiThread
                    if (url == null || !DlnaBrowser.isAllowedDlnaMediaUrl(url)) {
                        toast(R.string.lan_err_source_unavailable)
                        return@runOnUiThread
                    }
                    io.easebeam.app.ui.viewer.MediaViewerActivity.pendingRequest =
                        io.easebeam.app.ui.viewer.MediaViewerActivity.Request(
                            mode = mode,
                            items = listOf(io.easebeam.app.ui.viewer.MediaViewerActivity.Item(entry.name, url, mono)),
                        )
                    startActivity(Intent(this, io.easebeam.app.ui.viewer.MediaViewerActivity::class.java))
                }
            }, "lan-dlna-doc").apply { isDaemon = true; start() }
            return
        }
        if (LanRuntime.resolve(cfg.id) == null) {
            toast(messageRes(missCategory(cfg.id)))
            return
        }
        val uri = try {
            LanUri.encode(cfg, lanEntryAbsolutePath(cfg.protocol, browseState.currentPath, entry.path))
        } catch (e: IllegalArgumentException) {
            toast(R.string.lan_err_server_error)
            return
        }
        io.easebeam.app.ui.viewer.MediaViewerActivity.pendingRequest =
            io.easebeam.app.ui.viewer.MediaViewerActivity.Request(
                mode = mode,
                items = listOf(io.easebeam.app.ui.viewer.MediaViewerActivity.Item(entry.name, uri, mono)),
            )
        startActivity(Intent(this, io.easebeam.app.ui.viewer.MediaViewerActivity::class.java))
    }

    // ------------------------------------------------------------ 行构建（M3 形态装配）

    /** 条目行（六态文件类型图标；分批续载焦点钩=NetworkActivity onFocusChangeListener 平移）。 */
    private fun entryRow(entry: LanEntry, index: Int): View {
        val kind = BrowseModel.kindOf(entry)
        val meta = when (kind) {
            BrowseRowKind.DIR -> "" // 目录无大小语义（现状口径平移）
            BrowseRowKind.VIDEO,
            BrowseRowKind.AUDIO,
            BrowseRowKind.SUBTITLE,
            BrowseRowKind.IMAGE,
            BrowseRowKind.FILE,
            -> BrowseModel.metaText(entry.size, null, getString(R.string.m3_browse_meta_seen))
        }
        return BrowseRowView(this).apply {
            bind(kind, entry.name, meta)
            tag = entry.path
            setOnClickListener { openEntry(entry) }
            installFocus(dp(ROW_HEIGHT_DP)) {
                // 大目录分批：焦点逼近揭示尾部即续载一批并保持焦点（§4.3 每批 200 平移）
                if (browseState.ensureRevealedAround(index, searchQuery)) renderBrowseWithFocus(index)
            }
            // 焦点链（spec §4.6）：列表首行 ↑ → 「排序」按钮（动作行隐藏时不拦截）
            setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                    actionRow.visibility == View.VISIBLE &&
                    isFirstFocusableRow(v)
                ) {
                    sortBtn.requestFocus()
                    true
                } else {
                    false
                }
            }
        }.also {
            it.layoutParams = rowParams()
            // W5 T4：视频行缩略图请求编排（目录/BACK/音频行 glyph 不变——bindThumb 内
            // 不调即恒占位；lan:// 恒占位在彼侧按协议短路，spec §1.7）
            if (entry.isVideo) bindRowThumb(it, browseCfg ?: return@also, entry)
        }
    }

    /**
     * 视频行缩略图请求编排（W5 T4，spec §1.2/§1.7）：仅 DLNA 行发起（lan:// 五协议
     * 持久源**恒占位**——非 http 源无抓取语义，诚实边界）。优先 albumArtURI 先查后抓
     * 通路（[LanEntry.albumArtUri] 自 DidlParser 提取，命中即不触发首帧抓取——U17a-②
     * 日志序）；无 albumArtURI 且 res URL 在 list 现场缓存（[DlnaBrowser.peekResUrl]
     * 零 IO 窥视）→ 首帧抓取。缓存键 identityKey=`serverId\nobjectId`（与
     * PlayRecordPolicy.identityKey 的 LAN 分支同族——浏览页命中即历史卡可共享盘态）。
     * 回调已由 ThumbGraph post 主线程：绑 id 核对（行 tag/键+attached 门卫——
     * renderBrowse 整列重建场景过期行即在此拦截）不一致即丢（Log.i `ThumbFetch`
     * "drop-by-id"，U17c 断言面）。
     */
    private fun bindRowThumb(row: BrowseRowView, cfg: LanServerConfig, entry: LanEntry) {
        row.bindThumb(entry.path)
        if (cfg.protocol != LanProtocol.DLNA) return // lan:// 恒占位（spec §1.7）
        val dlna = browserFor(cfg) as? DlnaBrowser ?: return
        val resUrl = dlna.peekResUrl(cfg, entry.path)
        val albumArt = entry.albumArtUri.trim()
        if (albumArt.isEmpty() && resUrl == null) return // glyph 即加载态（无请求）
        val identityKey = "${cfg.id}\n${entry.path}"
        // T4 ①席 I：hashCode 可为负——and 0xFFFFFFFFL 转正基座，免疫 -1 撞 ThumbBind.UNBOUND
        // 哨兵（转正后恒 ≥0，哨兵 -1 域不再可达）
        val recordId = entry.path.hashCode().toLong() and 0xFFFFFFFFL
        val callback: (ThumbnailFetcher.ThumbRequestHandle, ThumbnailFetcher.ThumbOutcome) -> Unit =
            thumbCb@{ handle, outcome ->
                if (!row.isAttachedToWindow ||
                    !row.isThumbBound(entry.path) ||
                    !ThumbBind.acceptBind(recordId, handle.recordId)
                ) {
                    Log.i(
                        ThumbnailFetcher.ThumbLogger.TAG,
                        "drop-by-id browse id=${handle.recordId} path=${entry.path} " +
                            "attached=${row.isAttachedToWindow}",
                    )
                    return@thumbCb
                }
                if (outcome is ThumbnailFetcher.ThumbOutcome.Frame) {
                    row.showThumb(outcome.bitmap)
                }
            }
        if (albumArt.isNotEmpty()) {
            // 先查后抓（缓存键仍挂 identityKey+lastResUrl 双键——lastResUrl 缺席时以
            // albumArtUrl 充校验键，同会话内稳定）
            ThumbGraph.requestAlbumArt(
                this, albumArt, recordId, identityKey, resUrl ?: albumArt, callback,
            )
        } else if (resUrl != null) {
            ThumbGraph.requestThumb(this, recordId, identityKey, resUrl, "", callback)
        }
    }

    /** 非焦点信息行（加载中/仅字幕说明——现状 infoRow 平移，M3 token 色面）。 */
    private fun infoLine(text: String): View = TextView(this, null, 0, R.style.M3Text_BodyS).apply {
        this.text = text
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    /** 空目录居中引导行（spec §4.5——非可聚焦，无行可落焦时焦点留面包屑区外自然态）。 */
    private fun emptyLine(text: String): View = TextView(this, null, 0, R.style.M3Text_BodyS).apply {
        this.text = text
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(EMPTY_LINE_TOP_PAD_DP), dp(16), dp(16))
    }

    // ------------------------------------------------------------ 播放入口（§3.5 Produces 平移）

    private fun playEntry(cfg: LanServerConfig, entry: LanEntry) {
        when (cfg.protocol) {
            LanProtocol.DLNA -> playDlna(cfg, entry)
            LanProtocol.RTSP -> Unit // 无浏览语义（保存/OK=直接直播），不经浏览态（防御性 no-op）
            LanProtocol.SMB, LanProtocol.WEBDAV, LanProtocol.FTP, LanProtocol.SFTP, LanProtocol.NFS ->
                playLanUri(cfg, entry) // lan:// 持久源（T7 接线：W3 三协议收敛真实浏览态）
        }
    }

    /**
     * lan:// 播放（NetworkActivity.playLanUri 逐字平移）：播放前 resolve 复核——miss
     * 路由（R2 P1-2）：`disc-` 前缀→SOURCE_EXPIRED、其余→SERVER_DELETED；命中则
     * CastSession.setUri 复用单播放器栈 + startActivity 播放页。W4 字幕交接/W5 resume
     * 查询时序（查询先于 begin）同款钉面——详见彼侧 KDoc（git 历史）与本方法注释。
     */
    private fun playLanUri(cfg: LanServerConfig, entry: LanEntry) {
        if (LanRuntime.resolve(cfg.id) == null) {
            toast(messageRes(missCategory(cfg.id)))
            return
        }
        val uri = try {
            // C2：WebDAV 条目 path 为目录相对，播放需叠当前目录（SMB/FTP/SFTP/NFS/DLNA 原样——口径表见 lanEntryAbsolutePath）
            LanUri.encode(cfg, lanEntryAbsolutePath(cfg.protocol, browseState.currentPath, entry.path))
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "lan:// encode failed: ${e.message}")
            toast(R.string.lan_err_server_error)
            return
        }
        // W5 T3 钩子③（顶替）：新播放前补写旧记录再换装；T4 初稿构造提前、begin 挪到
        // 查询之后（时序钉死——NetworkActivity.playLanUri KDoc 原文适用于本方法）
        val draft = RecordContext.forPlay(
            uri = uri,
            lanProtocol = cfg.protocol,
            serverId = cfg.id,
            serverIdInStore = store.resolve(cfg.id) != null,
            title = entry.name,
            sourceName = cfg.displayName.ifBlank { cfg.host },
        )
        // T9 实测裁决（R1 I9）：10,000 项 buildPlayQueue 桌面 JVM 中位 58.08ms（均值 54.77ms，
        // 最大 77.04ms）> 50ms 阈值 → 主线程先抓不可变快照，后台线程构建队列并在起播前 post
        // 回主线程写入 PlayerActivity.pendingPlayQueue（保证 PlayerActivity 读槽非空）。
        val queueEntries = browseState.currentEntries.toList()
        val queueCurrentPath = browseState.currentPath
        val queueBrowser = browserFor(cfg)
        val queueServerIdInStore = store.resolve(cfg.id) != null
        val queueSourceName = cfg.displayName.ifBlank { cfg.host }
        val myGen = ++playGen
        Thread({
            // draft 类型面 nullable（forPlay 对 RTSP 返回 null）——本入口 cfg.protocol
            // 恒非 RTSP/DLNA（playEntry 路由），null 不可达，分支属防御性兜底
            val resumeMs =
                if (draft != null) runBlocking { PlayRecorder.resumeStartMsOf(draft.record) } else 0L
            if (!shouldApplyPlayResult(destroyed, myGen, playGen)) return@Thread
            // M12 §4.4 + T9：后台构建全量有序视频队列快照（不受搜索/分批影响）
            val playQueue = buildPlayQueueFromSnapshot(
                cfg = cfg,
                entries = queueEntries,
                currentPath = queueCurrentPath,
                browser = queueBrowser,
                serverIdInStore = queueServerIdInStore,
                sourceName = queueSourceName,
                ownerToken = this,
            )
            if (!shouldApplyPlayResult(destroyed, myGen, playGen)) return@Thread
            runOnUiThread {
                if (!shouldApplyPlayResult(destroyed, myGen, playGen)) return@runOnUiThread
                PlayerActivity.pendingSubtitleLoad = SubtitleLoadContext(
                    cfg = cfg,
                    dirEntries = queueEntries,
                    videoName = entry.name,
                    currentPath = queueCurrentPath,
                    browser = queueBrowser,
                    playUri = uri,
                )
                PlayerActivity.pendingPlayQueue = playQueue
                PlayRecorder.begin(draft?.copy(resumeFromMs = resumeMs))
                startLanPlayback(uri, entry.name, resumeMs)
            }
        }, "lan-resume-lookup").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * DLNA 播放（NetworkActivity.playDlna 逐字平移）：resUrl 从 DlnaBrowser 列表级缓存
     * 直读，miss 受控 BrowseMetadata 补拉一次（后台线程）；null→
     * `lan_err_source_unavailable`。
     */
    private fun playDlna(cfg: LanServerConfig, entry: LanEntry) {
        playGen++
        // M12 §4.4：DLNA 浏览播放不连播（自然结束保持现状「已停止 · 等待下一次投送」）
        PlayerActivity.pendingPlayQueue = null
        val gen = ++browseGen
        Thread({
            val url = try {
                (browserFor(cfg) as DlnaBrowser).resUrl(cfg, entry.path)
            } catch (e: Exception) {
                runOnUiThread { if (!destroyed && gen == browseGen) toast(messageRes(errorCategory(e))) }
                null
            }
            runOnUiThread {
                if (destroyed || gen != browseGen) return@runOnUiThread
                if (url == null || !DlnaBrowser.isAllowedDlnaMediaUrl(url)) {
                    if (url != null) {
                        Log.w(TAG, "DLNA res URL rejected by scheme/host policy")
                    }
                    toast(R.string.lan_err_source_unavailable)
                } else {
                    // W4 T4 字幕接线（§3.4 DLNA 同链路）：currentPath=容器 objectId、
                    // browser=browserFor 缓存实例（强制输入①）；W5 T3 钩子③（顶替）
                    // DLNA 分型（手动添加→LAN/发现设备→PUSH）——判据见 classify KDoc
                    PlayerActivity.pendingSubtitleLoad = SubtitleLoadContext(
                        cfg = cfg,
                        dirEntries = browseState.currentEntries,
                        videoName = entry.name,
                        currentPath = browseState.currentPath,
                        browser = browserFor(cfg),
                        playUri = url,
                    )
                    PlayRecorder.begin(
                        RecordContext.forPlay(
                            uri = url,
                            lanProtocol = LanProtocol.DLNA,
                            serverId = cfg.id,
                            serverIdInStore = store.resolve(cfg.id) != null,
                            title = entry.name,
                            sourceName = cfg.displayName.ifBlank { cfg.host },
                            objectPath = entry.path,
                            resUrl = url,
                        ),
                    )
                    startLanPlayback(url, entry.name)
                }
            }
        }, "lan-dlna-resurl").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * LAN 起播（playLanUri/playDlna 共用；NetworkActivity.startLanPlayback 逐字平移）：
     * [startPositionMs]=续播起点（默认 0=DLNA 路径零起点不变）——经 session.setUri
     * 原样透传 port.play，并以 EXTRA_RESUME_MS 携入播放页（>0 才 put）。
     */
    private fun startLanPlayback(uri: String, title: String, startPositionMs: Long = 0) {
        val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession // B-2 换型解包
        if (session == null) {
            // 接收端服务未装配（进程早期）：清理预置字幕上下文与队列，避免残留误配下次播放
            PlayerActivity.pendingSubtitleLoad = null
            PlayerActivity.pendingPlayQueue = null
            toast(R.string.lan_err_server_error)
            return
        }
        try {
            session.setUri(uri, null, title, startPositionMs = startPositionMs)
            PlayRecorder.bindRevision(uri, session.playbackRevision)
            startActivity(playerIntent(uri, title, resumeMs = startPositionMs))
        } catch (t: Throwable) {
            PlayerActivity.pendingSubtitleLoad = null
            PlayerActivity.pendingPlayQueue = null
            throw t
        }
    }

    /**
     * 播放页 Intent（NetworkActivity.playerIntent 逐字平移）：extra 携 uri/title；
     * EXTRA_SOURCE=browse 使播放页 BACK=停止并返回本页（CLEAR_TOP|SINGLE_TOP 复用
     * 既有实例=位置记忆，见 PlayerActivity BACK 分支）；EXTRA_RESUME_MS=[resumeMs]>0
     * 才携带（缺省读侧默认 0=非续播，W5 T4）。
     */
    private fun playerIntent(
        uri: String,
        title: String,
        source: String = PlayerActivity.SOURCE_BROWSE,
        resumeMs: Long = 0,
    ): Intent = Intent(this, PlayerActivity::class.java)
        .putExtra(PlayerActivity.EXTRA_SOURCE, source)
        .putExtra(EXTRA_PLAY_URI, uri)
        .putExtra(EXTRA_PLAY_TITLE, title)
        .apply { if (resumeMs > 0) putExtra(PlayerActivity.EXTRA_RESUME_MS, resumeMs) }

    // ------------------------------------------------------------ 浏览器缓存与凭据（NetworkActivity 同名段平移）

    /** 按 cfg.id 缓存浏览器实例（线程安全：同步防主/后台重复创建或销毁后回填）。 */
    private fun browserFor(cfg: LanServerConfig): LanBrowser {
        var toClose: LanBrowser? = null
        val created: LanBrowser
        synchronized(browsers) {
            browsers[cfg.id]?.let { (proto, cached) ->
                if (proto == cfg.protocol) return cached
                toClose = cached
            }
            val b: LanBrowser = when (cfg.protocol) {
                LanProtocol.SMB -> SmbBrowser(
                    io = LanRuntime.ioExecutor,
                    auth = SmbAuth(credentials = ::credentialsFor),
                )
                LanProtocol.WEBDAV -> WebDavBrowser(
                    io = LanRuntime.ioExecutor,
                    credentials = ::credentialsFor,
                )
                LanProtocol.DLNA -> DlnaBrowser(LanRuntime.ioExecutor)
                LanProtocol.FTP -> FtpBrowser(
                    io = LanRuntime.ioExecutor,
                    credentials = ::credentialsFor,
                )
                LanProtocol.SFTP -> SftpBrowser(
                    io = LanRuntime.ioExecutor,
                    credentials = ::credentialsFor,
                    hostKeyGate = SftpHostKeyGate.failClosed(),
                )
                LanProtocol.NFS -> NfsBrowser(
                    io = LanRuntime.ioExecutor,
                    credentials = ::credentialsFor,
                )
                LanProtocol.RTSP -> throw UnsupportedOperationException("RTSP 无浏览语义（保存/OK=直接直播），不经浏览态")
            }
            if (!destroyed) {
                browsers[cfg.id] = cfg.protocol to b
            }
            created = b
        }
        toClose?.let { old -> runCatching { old.close() } }
        return created
    }

    /**
     * 凭据钩子（T8 钉死形态平移）：resolve 命中（ServerStore 优先、registry 回退）才按
     * serverId 从加密 prefs 取凭据；未命中返回 null 走 guest/anonymous 兜底。
     */
    private fun credentialsFor(cfg: LanServerConfig): Pair<String, String>? =
        LanRuntime.resolve(cfg.id)?.let { store.credentials(it.id) }

    // ------------------------------------------------------------ 工具（NetworkActivity 同名段平移）

    /** 异常→类别：LanIoException 自带；其余经 LanErrors 异常形态映射（兜底 SERVER_ERROR）。 */
    private fun errorCategory(e: Exception): LanErrorCategory =
        (e as? LanIoException)?.category ?: LanErrors.category(e)

    /** miss 路由（R2 P1-2）：`disc-` 前缀=发现的临时源已失效；其余=已删除的持久源。 */
    private fun missCategory(serverId: String): LanErrorCategory =
        if (serverId.startsWith("disc-")) LanErrorCategory.SOURCE_EXPIRED else LanErrorCategory.SERVER_DELETED

    /**
     * 类别→strings 键映射（12 键穷举）：**复用 [M3ErrorCopy.messageRes]**（W3 T2 已建
     * 映射表——与退役 NetworkActivity.resIdFor 同表三站同构，跨包复用披露见 task；
     * fallback=lan_err_server_error 仅供 category=null 防御路径，本页 error 恒非 null）。
     */
    private fun messageRes(category: LanErrorCategory): Int =
        M3ErrorCopy.messageRes(category, R.string.lan_err_server_error)

    /** 焦点定位到指定 path 的条目行（上级返回时落到弹出的目录行；miss 时保持现状）。 */
    private fun focusEntryRow(path: String) {
        browseColumn.post { // post：布局后再恢复焦点（焦点环绘制可靠性）
            if (destroyed) return@post
            for (i in 0 until browseColumn.childCount) {
                if (browseColumn.getChildAt(i).tag == path) {
                    browseColumn.getChildAt(i).requestFocus()
                    return@post
                }
            }
        }
    }

    // ------------------------------------------------------------ 搜索 / 排序动作行（M12 Task 6，spec §4.6）

    /** 清空搜索并重置揭示游标（进入下级/返回上级/刷新/切换共享/共享列表时调用）。 */
    private fun clearSearchQuery() {
        if (searchQuery != null) {
            searchQuery = null
            browseState.resetReveal()
        }
    }

    /** 搜索按钮：弹输入对话框；确认=过滤并落焦首行（无结果回落搜索按钮），取消/关闭=回搜索按钮。 */
    private fun promptSearch() {
        M3Dialogs.textInput(
            this,
            R.string.m3_browse_search_title,
            R.string.m3_browse_search_hint,
            searchQuery ?: "",
            R.string.m3_browse_search,
            onDismiss = { focusSearchButton() },
        ) { input ->
            searchQuery = input.trim().ifEmpty { null }
            browseState.resetReveal()
            renderBrowse()
            focusFirstEntryOrSearchButton()
        }
    }

    /** 排序按钮：弹单选对话框；选择=写 Prefs + 重排重渲染；关闭（确认/取消）=落焦排序按钮。 */
    private fun promptSort() {
        val prefs = Prefs(this)
        M3Dialogs.sortChooser(
            this,
            prefs.browseSortMode,
            onDismiss = { focusSortButton() },
        ) { picked ->
            prefs.browseSortMode = picked
            browseState.setSortMode(SortMode.fromName(picked))
            renderBrowse()
            focusSortButton()
        }
    }

    private fun focusSearchButton() {
        if (destroyed) return
        searchBtn.post {
            if (destroyed) return@post
            if (actionRow.visibility == View.VISIBLE) searchBtn.requestFocus()
        }
    }

    private fun focusSortButton() {
        if (destroyed) return
        sortBtn.post {
            if (destroyed) return@post
            focusSortButtonIfVisible()
        }
    }

    /** 搜索确认后落焦：列表首个可聚焦行；无结果/空列表回落「搜索」按钮。 */
    private fun focusFirstEntryOrSearchButton() {
        browseColumn.post {
            if (destroyed) return@post
            if (actionRow.visibility != View.VISIBLE) return@post
            val first = firstFocusableChild()
            if (first != null) first.requestFocus() else searchBtn.requestFocus()
        }
    }

    /** 动作行显隐与摘要刷新（共享列表/加载/错误态 GONE 不参与焦点；其余 VISIBLE）。 */
    private fun updateActionRow() {
        if (!::actionRow.isInitialized) return
        val visible = !destroyed && !shareLevel && !browseState.loading && browseState.error == null
        if (!visible) {
            actionRow.visibility = View.GONE
            actionSummary.text = ""
            return
        }
        val visibleCount = browseState.visibleTotal(searchQuery)
        val summary = BrowseActionSummary.text(
            query = searchQuery,
            sortLabel = sortLabelFor(browseState.sortMode),
            count = visibleCount,
            searchTemplate = getString(R.string.m3_browse_search_summary),
            sortTemplate = getString(R.string.m3_browse_sort_summary),
        )
        actionSummary.text = summary
        actionRow.visibility = View.VISIBLE
    }

    /** 当前排序模式对应文案；NAME_ASC（默认）返回 null（摘要不显示排序段）。 */
    private fun sortLabelFor(mode: SortMode): String? = when (mode) {
        SortMode.NAME_ASC -> null
        SortMode.NAME_DESC -> getString(R.string.m3_browse_sort_name_desc)
        SortMode.SIZE_DESC -> getString(R.string.m3_browse_sort_size_desc)
        SortMode.SIZE_ASC -> getString(R.string.m3_browse_sort_size_asc)
        SortMode.DATE_DESC -> getString(R.string.m3_browse_sort_date_desc)
        SortMode.DATE_ASC -> getString(R.string.m3_browse_sort_date_asc)
    }

    /** browseColumn 首个可聚焦子行（结构行/空态行不可聚焦自动跳过）。 */
    private fun firstFocusableChild(): View? {
        for (i in 0 until browseColumn.childCount) {
            val c = browseColumn.getChildAt(i)
            if (c.isFocusable && c.visibility == View.VISIBLE) return c
        }
        return null
    }

    /** v 是否为 browseColumn 首个可聚焦行（列表首行 ↑ → 排序按钮的判定）。 */
    private fun isFirstFocusableRow(v: View): Boolean {
        for (i in 0 until browseColumn.childCount) {
            val c = browseColumn.getChildAt(i)
            if (c.isFocusable) return c === v
        }
        return false
    }

    /**
     * 顶部动作行（M12 Task 6；spec §4.6）：高 64dp，左右边距 m3_page_margin=72dp；
     * 左=摘要 TextView（m3_text_tertiary/BodyS，单行省略）；右=「搜索」「排序」两焦点按钮
     * （与设置按钮同款文字按钮 + 3dp accent 焦点环）。焦点链：←→ 两按钮互移；↓→
     * browseColumn 首个 focusable；↑ 消费（不逃逸）；列表首行 ↑ 见 entryRow key 监听。
     */
    private fun buildActionRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(PAGE_MARGIN_DP)
            setPadding(padH, 0, padH, 0)
            visibility = View.GONE
        }
        actionSummary = TextView(this, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_tertiary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchBtn = actionButton(R.string.m3_browse_search) { promptSearch() }
        sortBtn = actionButton(R.string.m3_browse_sort) { promptSort() }
        row.addView(actionSummary)
        row.addView(searchBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(ACTION_SUMMARY_GAP_DP) })
        row.addView(sortBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(ACTION_BTN_GAP_DP) })

        searchBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    sortBtn.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> true
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    firstFocusableChild()?.requestFocus()
                    true
                }
                else -> false
            }
        }
        sortBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    searchBtn.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP -> true
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    firstFocusableChild()?.requestFocus()
                    true
                }
                else -> false
            }
        }
        return row
    }

    /** 动作行文字按钮（设置按钮同款：文字 BodyM secondary，焦点描边 3dp m3_accent + 文字 primary）。 */
    private fun actionButton(labelRes: Int, onClick: () -> Unit): TextView =
        TextView(this, null, 0, R.style.M3Text_BodyM).apply {
            text = getString(labelRes)
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
            val padH = dp(ACTION_BTN_PAD_H_DP)
            setPadding(padH, dp(ACTION_BTN_PAD_V_DP), padH, dp(ACTION_BTN_PAD_V_DP))
            minimumHeight = dp(ACTION_BTN_MIN_HEIGHT_DP)
            isFocusable = true
            isClickable = true
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) {
                    setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
                    GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(
                            resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
                            ContextCompat.getColor(context, R.color.m3_accent),
                        )
                        cornerRadius = dp(ACTION_BTN_RING_RADIUS_DP).toFloat()
                    }
                } else {
                    setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
                    null
                }
            }
            setOnClickListener { onClick() }
        }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------ 视图构建（编程式，W1 纪律）

    private fun buildViews() {
        root = FrameLayout(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        breadcrumbBar = BreadcrumbBar(this)
        actionRow = buildActionRow()

        browseColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                LinearLayout(this@M3BrowseActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        dp(PAGE_MARGIN_DP),
                        dp(LIST_TOP_PAD_DP),
                        dp(PAGE_MARGIN_DP),
                        dp(LIST_BOTTOM_PAD_DP),
                    )
                    addView(browseColumn)
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        content.addView(breadcrumbBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            resources.getDimensionPixelSize(R.dimen.m3_statusbar_height), // p5 稿 .sb 96px 带
        ))
        content.addView(actionRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(ACTION_ROW_HEIGHT_DP),
        ))
        // BUG-BB-13：错误态仅覆盖列表主体区，保留顶部面包屑与底部键位条可见
        errorOverlay = M3ErrorView(this).apply {
            visibility = View.GONE
            isFocusable = true
            isClickable = true
            setOnClickListener { retryPending() }
        }
        val bodyContainer = FrameLayout(this).apply {
            addView(scroll, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(errorOverlay, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        content.addView(bodyContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        content.addView(buildKeyBar(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            resources.getDimensionPixelSize(R.dimen.m3_keybar_height),
        ))
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        root.setBackgroundColor(ContextCompat.getColor(this, R.color.m3_bg))
    }

    /**
     * 底部键位条（spec §4.5）：左=键位胶囊（OK 打开 · MENU 刷新目录——**真实键位**，
     * p5 稿「长按 OK 收藏/删除」不渲染：M2 浏览态行无长按动作（M2 spec §4.3「长按
     * 视频行：无操作」，长按=列表态 SERVER 行语义已归主页），按真实键位标注原则不
     * 虚标）；右=位置记忆提示「BACK 返回时记住这里的位置」。视觉语法（键名胶囊+动词
     * +遮罩渐变）沿 KeyBarView 同构本地构建（组件零触碰——右缘引导句为主页专属不复用）。
     */
    private fun buildKeyBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 黑色淡出遮罩（E-4：数组收编 CastKeycaps.FADE_SCRIM_BOTTOM 单点——原内联
            // 字面量与 KeyBarView 同形重复，四文件挂账清偿；透明→85% 近黑语义不变）
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                CastKeycaps.FADE_SCRIM_BOTTOM,
            )
            val padH = dp(PAGE_MARGIN_DP)
            setPadding(padH, 0, padH, 0)
        }
        bar.addView(keyChip(CastKeycaps.KEY_CAP_OK, getString(R.string.m3_browse_verb_open)))
        bar.addView(keyChip(CastKeycaps.KEY_CAP_MENU, getString(R.string.m3_browse_verb_refresh)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(CHIP_GAP_DP)
        })
        bar.addView(keyChip(getString(R.string.m3_key_name_back), getString(R.string.m3_browse_verb_back)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(CHIP_GAP_DP)
        })
        bar.addView(TextView(this, null, 0, R.style.M3Text_BodyS).apply {
            text = getString(R.string.m3_browse_hint_back)
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_disabled))
            gravity = Gravity.END
            maxLines = 1 // W4 折行回归——单行语义（位置记忆提示，weight 1f 尾省略）
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(HINT_GAP_DP) }
        })
        return bar
    }

    /** 键位胶囊（键名盒 Caption+divider 描边圆角 6+动词 BodyS tertiary——KeyBarView 同构）。
     *  E-4：盒常量收编 CastKeycaps（描边/圆角/横向内距三键同值单点；PAD_V=4 系本页视觉
     *  微调值，与键位条同位 2 并存——等价替换红线自守不收编，本地常量保留）。 */
    private fun keyChip(key: String, verb: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(this@M3BrowseActivity, null, 0, R.style.M3Text_Caption).apply {
            text = key
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(CastKeycaps.KEY_BOX_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
                cornerRadius = dp(CastKeycaps.KEY_BOX_RADIUS_DP).toFloat()
            }
            val padH = dp(CastKeycaps.KEY_BOX_PAD_H_DP)
            setPadding(padH, dp(CHIP_PAD_V_DP), padH, dp(CHIP_PAD_V_DP))
        })
        addView(TextView(this@M3BrowseActivity, null, 0, R.style.M3Text_BodyS).apply {
            text = verb
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_tertiary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(CHIP_VERB_GAP_DP) }
        })
    }.also { chip ->
        // 胶囊间横向间距（下一胶囊 marginStart——KeyBarView 占位 View 同效形态）
        chip.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    /** 行布局参数：全宽 × 86dp 精确高（m3_row_height；M3FocusRow minimumHeight 同值兜底）。 */
    private fun rowParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        dp(ROW_HEIGHT_DP),
    )

    private fun dp(v: Int): Int = M3Dim.dp(this, v)

    companion object {
        private const val TAG = "M3BrowseActivity"

        /** 换绑 sweep 周期（M3HomeActivity.TICK_INTERVAL_MS 同值平移——500ms）。 */
        private const val SESSION_REBIND_SWEEP_MS = 500L

        /** 播放 uri/title 契约 extra（NetworkActivity 同名常量平移——播放页契约形状不变）。 */
        const val EXTRA_PLAY_URI = "io.easebeam.extra.PLAY_URI"
        const val EXTRA_PLAY_TITLE = "io.easebeam.extra.PLAY_TITLE"

        /** T9 队列构造异步化阈值（R1 I9：>50ms 走后台构造 + 起播前 post 主线程写槽）。 */
        internal const val QUEUE_ASYNC_THRESHOLD_MS = 50L

        /** 是否需要将播放队列构造移至后台线程（实测耗时严格大于 50ms 阈值）。 */
        internal fun shouldBuildQueueAsync(measuredMs: Long): Boolean =
            measuredMs > QUEUE_ASYNC_THRESHOLD_MS

        /** 防连点竞态守卫（T9 复审 P2）：仅页面未销毁且代数未过期时允许回写队列与起播。 */
        internal fun shouldApplyPlayResult(destroyed: Boolean, myGen: Long, currentGen: Long): Boolean =
            !destroyed && myGen == currentGen

        /**
         * 从不可变快照构造自动连播队列（M12 §4.4 + T9 后台构造纯函数）：
         * 过滤仅视频（跳过目录/字幕/非视频），逐项预构造 LAN uri、字幕上下文与记录初稿。
         * 编码失败条目跳过（防御性），不打断其余项顺序。
         */
        internal fun buildPlayQueueFromSnapshot(
            cfg: LanServerConfig,
            entries: List<LanEntry>,
            currentPath: String,
            browser: LanBrowser?,
            serverIdInStore: Boolean,
            sourceName: String,
            ownerToken: Any,
        ): BrowsePlayQueue {
            val items = BrowsePlayQueue.videoEntries(entries).mapNotNull { e ->
                val u = try {
                    LanUri.encode(cfg, lanEntryAbsolutePath(cfg.protocol, currentPath, e.path))
                } catch (ex: IllegalArgumentException) {
                    Log.w(TAG, "queue skip: lan:// encode failed for ${e.name}: ${ex.message}")
                    return@mapNotNull null
                }
                QueueItem(
                    entry = e,
                    uri = u,
                    title = e.name,
                    subtitleContext = SubtitleLoadContext(
                        cfg = cfg,
                        dirEntries = entries,
                        videoName = e.name,
                        currentPath = currentPath,
                        browser = browser,
                        playUri = u,
                    ),
                    // LAN 分支忽略 objectPath/resUrl（DLNA 手动节点专用）；按 forPlay 既有签名传入
                    recordDraft = RecordContext.forPlay(
                        uri = u,
                        lanProtocol = cfg.protocol,
                        serverId = cfg.id,
                        serverIdInStore = serverIdInStore,
                        title = e.name,
                        sourceName = sourceName,
                        objectPath = e.path,
                        resUrl = "",
                    ),
                )
            }
            return BrowsePlayQueue(items, ownerToken = ownerToken)
        }

        /** 共享列表末行（手动输入共享名）tag（不与真实共享名冲突）。 */
        private const val TAG_SHARE_RETRY_ROW = "m3-browse-share-retry-row"
        private const val TAG_SHARE_LOADING_ROW = "m3-browse-share-loading-row"
        private const val TAG_SHARE_ERROR_ROW = "m3-browse-share-error-row"

        /** 单测注入钩子（ux T11）：非空时替代 SmbBrowser.listShares。 */
        @Volatile
        internal var testShareListFetcher: ((LanServerConfig) -> List<String>)? = null

        /** 视觉常量（M3 token 邻域，代码披露）。 */
        private const val ROW_HEIGHT_DP = 86
        private const val PAGE_MARGIN_DP = 72
        private const val ACTION_ROW_HEIGHT_DP = 48
        private const val ACTION_SUMMARY_GAP_DP = 16
        private const val ACTION_BTN_GAP_DP = 8
        private const val ACTION_BTN_PAD_H_DP = 14
        private const val ACTION_BTN_PAD_V_DP = 6
        private const val ACTION_BTN_MIN_HEIGHT_DP = 48
        private const val ACTION_BTN_RING_RADIUS_DP = 6
        private const val LIST_TOP_PAD_DP = 8
        private const val LIST_BOTTOM_PAD_DP = 24
        private const val EMPTY_LINE_TOP_PAD_DP = 24
        private const val HINT_GAP_DP = 24
        private const val CHIP_GAP_DP = 24
        // E-4：CHIP_STROKE/RADIUS/PAD_H 三键收编 CastKeycaps 单点（同值）；PAD_V=4 本页
        // 视觉微调值保留本地（键帽盒公共点同位=2，等价替换红线自守不统一）
        private const val CHIP_PAD_V_DP = 4
        private const val CHIP_VERB_GAP_DP = 9

        /**
         * 深链目标进程级槽位（类 KDoc「深链目标契约」）：主页浏览发起置入→裸 intent
         * 拉起本页；onCreate 读取。@Volatile 主线程写读（单写者=主页，防御口径）。
         * 与先例差异：PlayerActivity.pendingSubtitleLoad 消费即清；本槽位**有意保留
         * 不清**——残留即实例回收重建路径「同服务器根目录重进」的降级承载（类 KDoc
         * 「深链目标契约」降级段），勿按先例补清空。
         */
        @Volatile
        var pendingTarget: LanServerConfig? = null

        /**
         * M12 Task 5（spec §4.3）：发现卡直进槽位——`onSmbShareChooser` 选定共享后置 true，
         * 普通 `onBrowseRequested` 置 false，`onCreate` target==null 早退清 false；`enterBrowse`
         * 读取后立即清零。true 且 `cfg.share` 非空白 → 直接进入该共享根（不再弹共享列表）。
         */
        @Volatile
        var pendingOpenShareRoot: Boolean = false

        /** 深链裸 intent（主页浏览发起入口；目标经 [pendingTarget] 交接，类 KDoc）。 */
        fun intent(context: Context): Intent = Intent(context, M3BrowseActivity::class.java)

        /**
         * 进程级 store 缓存（幂等接线判据——NetworkActivity 同名段平移；进程单例语义——
         * 多实例 Activity 共享同一 store，重复装配零发生）。
         */
        @Volatile
        private var companionStore: ServerStore? = null

        /** 播放装配旗标（[ensurePlaybackWired] 主线程 check-then-act，进程级单次）。 */
        @Volatile
        private var companionPlaybackWired = false

        /**
         * 进程自有 lan:// 播放浏览器（NetworkActivity.playbackBrowser 逐字平移——协议
         * 分派复合，形态沿 LanDebugStore.sharedBrowser 先例）：openStream 按 cfg.protocol
         * 分派到进程自有五浏览器（DLNA 走 res URL 直连不进 lan://，RTSP 走 rtsp://
         * 独立路由不经 lan://——此处 when 为最后防线）。凭据钩子与浏览器凭据链同形。
         */
        private val companionPlaybackBrowser: LanBrowser by lazy {
            val credentials = { cfg: LanServerConfig ->
                companionStore?.let { s -> LanRuntime.resolve(cfg.id)?.let { s.credentials(it.id) } }
            }
            val smb = SmbBrowser(io = LanRuntime.ioExecutor, auth = SmbAuth(credentials))
            val webDav = WebDavBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
            val ftp = FtpBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
            // 播放路径同浏览路径取 failClosed（无 UI 确认流——存指纹一致才放行，SFTP 红线）
            val sftp = SftpBrowser(io = LanRuntime.ioExecutor, credentials = credentials, hostKeyGate = SftpHostKeyGate.failClosed())
            val nfs = NfsBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
            object : LanBrowser {
                override fun list(cfg: LanServerConfig, path: String): List<LanEntry> = when (cfg.protocol) {
                    LanProtocol.WEBDAV -> webDav.list(cfg, path)
                    LanProtocol.FTP -> ftp.list(cfg, path)
                    LanProtocol.SFTP -> sftp.list(cfg, path)
                    LanProtocol.NFS -> nfs.list(cfg, path)
                    else -> smb.list(cfg, path)
                }

                override fun openStream(cfg: LanServerConfig, path: String, offset: Long) = when (cfg.protocol) {
                    LanProtocol.WEBDAV -> webDav.openStream(cfg, path, offset)
                    LanProtocol.FTP -> ftp.openStream(cfg, path, offset)
                    LanProtocol.SFTP -> sftp.openStream(cfg, path, offset)
                    LanProtocol.NFS -> nfs.openStream(cfg, path, offset)
                    else -> smb.openStream(cfg, path, offset)
                }

                override fun close() {
                    runCatching { smb.close() }
                    runCatching { webDav.close() }
                    runCatching { ftp.close() }
                    runCatching { sftp.close() }
                    runCatching { nfs.close() }
                }
            }
        }
    }
}

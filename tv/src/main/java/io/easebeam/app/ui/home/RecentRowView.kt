package io.easebeam.app.ui.home

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dp
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.CastBus
import io.easebeam.app.Prefs
import io.easebeam.app.PlayerActivity
import io.easebeam.app.R
import io.easebeam.app.SubtitleLoadContext
import io.easebeam.app.history.DlnaReopenAction
import io.easebeam.app.history.HistoryRow
import io.easebeam.app.history.HistorySourceLabel
import io.easebeam.app.history.LanServerInfo
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.history.PushReopenFailure
import io.easebeam.app.history.RecordContext
import io.easebeam.app.history.buildRow
import io.easebeam.app.history.dlnaReopenAction
import io.easebeam.app.history.isReopenDeferred
import io.easebeam.app.history.pushReopenFailureOf
import io.easebeam.app.history.splitPathForSubtitles
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.app.lan.FtpBrowser
import io.easebeam.app.lan.LanBrowser
import io.easebeam.app.lan.LanIoExecutor
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.NfsBrowser
import io.easebeam.app.lan.SftpBrowser
import io.easebeam.app.lan.SftpHostKeyGate
import io.easebeam.app.lan.SmbAuth
import io.easebeam.app.lan.SmbBrowser
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.lan.WebDavBrowser
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.thumbs.ThumbGraph
import io.easebeam.app.thumbs.ThumbnailFetcher
import io.easebeam.app.ui.px
import io.easebeam.app.ui.thumbs.ThumbBind
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanUri
import io.easebeam.domain.lan.PlayRecord
import io.easebeam.domain.lan.PlayRecordPolicy
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 最近播放行（M3-W2 Task 2 Step 3/4，spec §4.1 + D6 三款语义平移，逻辑类零搬迁——
 * HistoryStore/HistoryState/RecordContext/PlayRecorder 原包原位调用，编排=HistoryActivity
 * 现状只读平移）：
 *
 * - **D6① 快照语义**：[loadSnapshotOnce] 进页载入一次（实例内单次闸；`PlayRecorder
 *   .storeOrNull()?.allByRecent()` + ServerStore 进页查一次组 LAN 标注——HistoryActivity
 *   .loadRecords 同构）；删除/清空=就地从快照移除刷新**不重查 DB**（[deleteOne]/
 *   [clearAll]，防重排破坏焦点记忆的体感——HistoryActivity P1-2 选型披露同源）；
 *   **不随任何 tick 重查**。
 * - **D6② 焦点位置记忆**：[captureFocus]（onPause 记 record.id）→[restoreFocusOrFirst]
 *   （onResume 按 id 复原——网格随焦行进滚动跟随+requestFocus；HistoryActivity 同语义
 *   平移；按 id 不按索引——删除中间行后复原仍落正确行，final 卸任兜底=回落首行）。
 * - **D6③ 五态标注**：HistorySourceLabel sealed 直消费，文案映射=[SourceLabelText]
 *   （HistorySourceLabelTest 钉死）。
 * - **角标**：「N 条记录」（LRU 200 封顶文案照旧语义）；渲染时取快照 size，另
 *   [refreshCountBadge]=onResume 单点 daemon 查库刷新（照旧 MainActivity.refreshHistoryCount
 *   平移——现状不挂 500ms tick，「DB 读不做高频轮询」钉面纪律沿用，plan/spec 的
 *   「500ms tick」措辞系对现状的误读，披露见 TDR）。
 * - **OK 续播分流（M1/M2 语义零变更）**：判据顺序红线=已删红字 → deferred 重开
 *   （[isReopenDeferred]：PUSH=setUri 重开 T6、LAN-DLNA=两级解析链 T6）→ LAN lan://
 *   自动续播 T4（resumeStartMsOf 时序钉面+T6.5 字幕补拉接线全量平移）。
 * - **长按 OK/MENU 挂点**：[onDeleteRequested]/[onClearRequested] callback 参数先留
 *   （确认对话框归 Task 5 对话框族回接；[deleteOne]/[clearAll] 执行通路本 task 就绪）；
 *   [onMenuRequested] 空表早退（HistoryActivity.confirmClearAll 同语义）。
 * - **键位条联动**：焦点卡变化→[onActionsChange]（OK/MENU/返回 动词短语组——spec §4.1
 *   「动词随焦点对象变化」；setActions 全量重建（T1 ②席 I 提示），频率控制=仅在真实
 *   焦点事件时发送+同载荷去重（[lastActionsSig]），非逐帧/逐 tick）。
 *
 * 线程模型（HistoryActivity 惯例平移）：同步阻塞 DB 调用（载入/删除/清空/角标）在专用
 * daemon 线程 runBlocking，UI 回写两条路径并存——快照载入走「落位-补演」（M9 Task 5：数据
 * 落位无条件、渲染挂 [pendingRenderOnAttach] 于 onAttachedToWindow 补演，防早于 attach 的
 * 整块丢弃）；其余路径经 [postToUi]（attached 门卫——Activity 销毁后到达的回调诚实丢弃）；
 * 重开链 daemon hop（"home-recent-*" 线程族）同构。store 未装配
 * （PlayRecorder 未 init——进程早期）→ 空列表诚实降级（渐进可用不炸，HistoryActivity 同款）。
 */
class RecentRowView(context: Context, private val focusHost: ViewGroup) : LinearLayout(context) {
    // focusHost=W2 出口验收 P1 修复：焦点环 overlay 宿主上移至 content 容器（引导卡/
    // 后续兄弟 View 绘制序晚于滚动容器，滚动容器的 overlay 环带会被盖——content.overlay 在其
    // 全部子之后绘制，环带恒在最上层；M3Focus 契约「覆盖卡片+7dp+clip 双关」在 content 侧仍满足）

    /**
     * 长按 OK 删除请求挂点（参数=[HistoryRow]；确认对话框 Task 5 对话框族回接后调用
     * [deleteOne]——本 task 未接前长按无动作，plan Task 2 Step 3「先留 callback 挂点」）。
     */
    var onDeleteRequested: ((HistoryRow) -> Unit)? = null

    /** MENU/INFO 清空请求挂点（确认对话框 Task 5 回接后调用 [clearAll]；空表已在行内侧早退）。 */
    var onClearRequested: (() -> Unit)? = null

    /**
     * 键位条动作组更新回调（M3HomeActivity 注入转发 [KeyBarView.setActions]）：null=焦点
     * 离开行→恢复主页默认组；List=焦点卡动词短语组（真实对象名，反 AI 味 R9）。
     */
    var onActionsChange: ((List<Pair<String, String>>?) -> Unit)? = null

    /**
     * 首行卡 ↑ 顶缘回调（M9 spec §2.2 D6-d 两步合成：网格滚在非顶部时首行 ↑ 第一段
     * =滚回顶部并消费；已在顶部时本回调触发——M3HomeActivity 接线 tabBar.focusSelectedTab
     * 回 tab 条）。空态引导卡 ↑ 同挂点（spec §4 键位表「最近播放·空态引导卡 ↑=回 tab 条」）。
     */
    var onTopEdgeReached: (() -> Unit)? = null

    /**
     * 空态引导卡 OK（M9 spec §2.5 D6-h：切网络资源 tab 落 ADD 卡——M3HomeActivity 接线
     * switchTab(TAB_RESOURCE)+resourceRow.focusAddCard）。
     */
    var onEmptyGuideConfirmed: (() -> Unit)? = null

    /**
     * 快照变化回调（M3-W2 Task 4 装配条件钩子）：[renderRows] 每次渲染后回调当前快照
     * 行数（载入/删除/清空三路共用落点，主线程）——M3HomeActivity 空态光聚装配条件
     * （「无最近播放」半边）随快照到达重估（载入系 daemon 异步，onResume 同步判定会
     * 早于快照到达，见 M3HomeActivity.assembleIdleAndFirstRun 注）。
     */
    var onRowsChanged: ((Int) -> Unit)? = null

    private val badgeView: TextView
    private val scrollClipper: FrameLayout
    private val gridScroll: ScrollView
    private val cardsGrid: GridLayout
    private val emptyGuide: TextView

    /** 空态查询（W2 出口 E2E P4）：让渡链判据——无历史行时主页默认焦点让渡资源行首卡（M1「默认焦点恒存在」语义）。 */
    val hasCards: Boolean get() = cardsGrid.childCount > 0

    /** 渲染事实源（进页载入一次；删除/清空就地更新——D6① 选型披露见类 KDoc）。 */
    private var rows: List<HistoryRow> = emptyList()

    /** ServerStore 进页查一次的实例（HistoryActivity 同构 ServerStore(Prefs, CredVault)）。 */
    private val serverStore: ServerStore

    /** 实例内单次载入闸（D6① 首次进入触发；回前台/写库后经 [reloadSnapshot] 增量刷新）。 */
    private var snapshotLoaded = false

    /** 刷新并发代数：丢弃过期后台查询结果。 */
    private val loadGen = java.util.concurrent.atomic.AtomicInteger(0)

    /** 角标查询并发代数：避免慢查询把删除/清空后的最新计数回退。 */
    private val badgeGen = java.util.concurrent.atomic.AtomicInteger(0)

    /** 续播/重开异步发起代数：快速连点不同卡片时仅最新一次生效。 */
    private val launchGen = java.util.concurrent.atomic.AtomicInteger(0)

    /** 不可见期间发生写库或重载请求时置脏，下次 VISIBLE 时自动重查。 */
    private var dirty = false

    /**
     * M9 tab 化适配（M9 spec §1.1-2）：「进页载入一次」语义钉在**首次可见**——tab 页
     * 常驻叠放后行不可见≠未渲染，onStart 触发时本 tab 可能仍 GONE（D3 落网络资源
     * 例外路径），此刻渲染虽无害但落焦链（postFocus attach 门卫+isShown）会空转；
     * 延迟到 onVisibilityChanged 首次 VISIBLE 再装载。
     */
    private var pendingLoadOnShow = false

    /** D6②：onPause 捕获的焦点卡 record.id；onResume 复原消费（HistoryActivity P1-2 同款）。 */
    private var pendingFocusRecordId: Long? = null

    /**
     * 快照到达早于 attach 的延迟渲染挂闸（M9 Task 5 启动竞态修复，见 doLoadSnapshot 注）：
     * 数据已落位、渲染待 attach 后补演。
     */
    private var pendingRenderOnAttach = false

    /** 首次渲染完成标记（复原只在「曾渲染+当前无焦点」时介入）。 */
    private var everRendered = false

    /** 键位条同载荷去重（T1 ②席 I：setActions 全量重建——同组动作不重发）。 */
    private var lastActionsSig: String? = null

    /**
     * 字幕补拉浏览器缓存（per-cfg.id，T6.5 平移——同服务器多次续播复用单实例防连接
     * 泄漏；行随 Activity 生命周期，detach 后线程到达即丢弃=等价 close 兜底面）。
     */
    private val resumeBrowsers = HashMap<String, Pair<LanProtocol, LanBrowser>>()

    /** 角标/主线程格式化用 Handler（主线程无 IO 纪律——DB 读全部 daemon hop）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false

        val ff = FormFactors.from(resources)
        val pageMargin = context.dp(ff.pageMarginDp)

        // M9 §2.2 网格形态：行标题/副标题随单行 HSV 退役（tab 条已承「最近播放」命名，
        // D6-l「行标题取消」），角标移网格尾承接（LRU 200 封顶文案照旧语义）。
        // 纵向滚动容器（D6-d 随焦行进滚动的宿主）。**裁切修复**：滚出视口的行不能盖到
        // tab 条/状态带（横向 HSV 时代无纵向滚动不存在此面）——滚动内容的越界裁切由
        // **父容器的 clipChildren** 执行，而本页祖先链（content/tabContainer）为焦点环
        // overlay 放行恒 false（W2 出口 P1），故包一层自裁切 FrameLayout 承担裁切；
        // 焦点环 overlay 挂 focusHost（content）不经过本层，环带不受裁切影响；内层
        // grid/scrollContent 仍放行卡片 1.06 缩放交接
        scrollClipper = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = false
        }
        gridScroll = GridScrollView(context).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            val padV = context.dp(
                if (ff.heightClass == HeightClass.COMPACT) ROW_PAD_V_COMPACT_DP else ROW_PAD_V_DP,
            )
            setPadding(0, padV, 0, padV)
        }
        val scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        cardsGrid = GridLayout(context).apply {
            columnCount = currentColumns(ff)
            clipChildren = false
            clipToPadding = false
        }
        scrollContent.addView(cardsGrid, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        // 角标=网格尾分区尾（M9 §2.2 D6-l：行标题取消后 LRU 200 角标承接原位）
        badgeView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            visibility = View.GONE // 载入完成前不闪现（HistoryActivity.emptyView 同纪律）
        }
        scrollContent.addView(badgeView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = context.dp(
                if (ff.heightClass == HeightClass.COMPACT) BADGE_TAIL_GAP_COMPACT_DP else BADGE_TAIL_GAP_DP,
            )
        })

        gridScroll.addView(scrollContent, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        scrollClipper.addView(gridScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        addView(scrollClipper, LayoutParams(
            LayoutParams.MATCH_PARENT, 0,
        ).apply { weight = 1f }) // 高度受 tab 内容区约束（M3HomeActivity 侧 MATCH_PARENT 改排）

        // 空态（无最近播放）：引导卡（M9 §2.5——**可聚焦持焦**，半空/双空让渡链落点；
        // OK=onEmptyGuideConfirmed 切网络资源 tab 落 ADD 卡 D6-h；↑=onTopEdgeReached 回 tab
        // 条）。焦点环=M3Focus applyM3CardFocus（审查席 fix Minor：与网格卡同语言，宿主=
        // focusHost——content 为本 View 祖先，契约满足）；tint 双态走子类 [EmptyGuideView]
        // 的 onFocusChanged 内部钩子（applyM3CardFocus 接管 OnFocusChangeListener，与
        // HistoryCardView 同款双路并存模式）
        emptyGuide = EmptyGuideView(
            context,
            GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.m3_surface))
                cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
            },
        ).apply {
            text = context.getString(R.string.m3_recent_empty_guide)
            val pad = context.dp(GUIDE_PAD_DP)
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
            // M9-D3（提示面层次感）：引导卡微 elevation 2dp——黑底上逸映影与网格面分层
            // （TV 暗底高阴影吃内容，微值即可感知浮起）
            elevation = context.dp(2).toFloat()
            isFocusable = true
            isClickable = true
            setOnClickListener { onEmptyGuideConfirmed?.invoke() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    onTopEdgeReached?.invoke()
                    true
                } else {
                    false
                }
            }
            with(M3Focus) { applyM3CardFocus(focusHost) }
        }
        addView(emptyGuide, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(ROW_GAP_DP) })

        setPadding(pageMargin, 0, pageMargin, 0)

        serverStore = ServerStore(Prefs(context.applicationContext), CredVault(context.applicationContext))
    }

    // ------------------------------------------------------------ D6① 快照装载与渲染

    /**
     * 进页载入一次（M3HomeActivity.onStart 单点调用；实例内 [snapshotLoaded] 闸——自播放页
     * BACK 回不重查，防刚播完记录 last_played_at 刷新重排快照）。HistoryActivity.loadRecords
     * 同构平移：daemon hop 查库+ServerStore 组 LAN 标注+buildRow 一次组装。
     *
     * M9 tab 化适配：tab 页常驻叠放后本行可能 GONE（见 [pendingLoadOnShow]）——不可见时
     * 只置位延后，首次 VISIBLE（[onVisibilityChanged]）再装载。
     */
    fun loadSnapshotOnce() {
        if (snapshotLoaded) return
        if (visibility != View.VISIBLE) {
            pendingLoadOnShow = true
            return
        }
        snapshotLoaded = true
        dirty = false
        doLoadSnapshot()
    }

    /** 刷新快照（不可见时置脏延后到下次 VISIBLE；数据无变化不重建视图以避免跳焦/闪烁）。 */
    fun reloadSnapshot() {
        if (visibility != View.VISIBLE) {
            dirty = true
            pendingLoadOnShow = true
            return
        }
        dirty = false
        snapshotLoaded = true
        doLoadSnapshot()
    }

    /** 标记历史数据已更新，待最近播放页可见时重查。 */
    fun markDirty() {
        dirty = true
    }

    /** 首次可见触发口（[loadSnapshotOnce]/[reloadSnapshot] 实体——daemon hop 查库+组标注+渲染）。 */
    private fun doLoadSnapshot() {
        val gen = loadGen.incrementAndGet()
        Thread({
            val loaded: List<PlayRecord> = try {
                PlayRecorder.storeOrNull()?.let { runBlocking { it.allByRecent() } } ?: emptyList()
            } catch (t: Throwable) {
                Log.w(TAG, "recent load failed ${t.javaClass.simpleName}: ${t.message}")
                emptyList()
            }
            // LAN 来源标注进页查一次（HistoryActivity 同钉面）；脏 prefs 降级空表不静默清库
            val lanByServerId: Map<String, LanServerInfo> = try {
                serverStore.all().associate { cfg ->
                    cfg.id to LanServerInfo(cfg.protocol.name, cfg.displayName.ifBlank { cfg.host })
                }
            } catch (t: Throwable) {
                Log.w(TAG, "lan_servers prefs corrupted, degraded to empty map: ${t.message}")
                emptyMap()
            }
            val nowMs = System.currentTimeMillis()
            val built = loaded.map { rec -> buildRow(rec, lanByServerId[rec.serverId], nowMs) }
            // M9 Task 5 修复（启动竞态，实测冷启快照线程完成早于首次 attach）：原 guarded
            // postToUi 的 isAttachedToWindow 门会**整块丢弃**回调——rows 永不落位而实例内单次
            // 闸已消耗=网格恒空（badge 走 onResume refreshCountBadge 独立路径故仍刷新，两相
            // 矛盾即此缺陷的表症）。改=数据落位无条件（纯字段赋值），渲染按 attach 状态就地
            // 执行或挂 [pendingRenderOnAttach] 延迟到 onAttachedToWindow 补演。
            mainHandler.post {
                if (gen != loadGen.get()) return@post
                if (everRendered && rows == built) {
                    badgeView.text = context.getString(R.string.m3_recent_count, built.size)
                    badgeView.visibility = View.VISIBLE
                    return@post
                }
                if (pendingFocusRecordId == null) {
                    pendingFocusRecordId = cardsGrid.focusedChild?.tag as? Long
                }
                rows = built
                if (isAttachedToWindow) renderRows() else pendingRenderOnAttach = true
                Log.i(TAG, "recent loaded rows=${built.size} lan=${built.count { it.record.identityType == PlayRecord.IdentityType.LAN }} attached=$isAttachedToWindow")
            }
        }, "home-recent-load").apply {
            isDaemon = true
            start()
        }
    }

    /** 快照早于 attach 的渲染补演口（M9 Task 5 启动竞态修复，[pendingRenderOnAttach]）。 */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pendingRenderOnAttach) {
            pendingRenderOnAttach = false
            renderRows()
        }
    }

    /** M9 tab 化适配：延后装载或脏标记在自身真正可见（isShown）时触发，避免祖先切换误触发。 */
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isShown && (pendingLoadOnShow || dirty)) {
            pendingLoadOnShow = false
            dirty = false
            snapshotLoaded = true
            doLoadSnapshot()
        }
    }

    /** 角标单点刷新（照旧 MainActivity.refreshHistoryCount 平移——onResume 调用；LRU 200 读侧封顶）。 */
    fun refreshCountBadge() {
        val gen = badgeGen.incrementAndGet()
        Thread({
            val count = try {
                PlayRecorder.storeOrNull()?.let { runBlocking { it.allByRecent() } }?.size ?: -1
            } catch (t: Throwable) {
                Log.w(TAG, "recent count failed ${t.javaClass.simpleName}: ${t.message}")
                -1
            }
            postToUi {
                if (gen != badgeGen.get()) return@postToUi
                if (count >= 0) {
                    badgeView.text = context.getString(R.string.m3_recent_count, count)
                    badgeView.visibility = View.VISIBLE
                }
                // count<0（store 未装配/查询失败）→ 角标保持隐藏（渐进可用，MainActivity 同款）
            }
        }, "home-recent-count").apply {
            isDaemon = true
            start()
        }
    }

    /** 当前屏幕可用宽对应的动态网格列数（2/3/4 列，随 FormFactors 计算）。 */
    private fun currentColumns(ff: FormFactors = FormFactors.from(resources)): Int {
        val availWidthDp = (ff.screenWidthDp - 2 * ff.pageMarginDp).coerceAtLeast(0)
        return ff.recentColumns(availWidthDp)
    }

    /** 渲染（删除/清空就地更新共用落点）：重建动态列网格+角标取快照 size+焦点复原。 */
    private fun renderRows() {
        val hadFocus = cardsGrid.focusedChild != null
        val ff = FormFactors.from(resources)
        val columns = currentColumns(ff)
        cardsGrid.removeAllViews()
        cardsGrid.columnCount = columns
        val tpl = SourceLabelTemplates.from(context)
        if (rows.isEmpty()) {
            // UI-04：连同 weight=1f 的 scrollClipper 一并收起，防止空态引导卡被挤到屏底留大片黑洞
            scrollClipper.visibility = View.GONE
            gridScroll.visibility = View.GONE
            emptyGuide.visibility = View.VISIBLE
        } else {
            scrollClipper.visibility = View.VISIBLE
            gridScroll.visibility = View.VISIBLE
            emptyGuide.visibility = View.GONE
            // UI-05：卡宽走 FormFactors.recentCardWidthPx（token 288dp 封顶+(columns-1)*colGap）
            val colGapPx = context.dp(GRID_COL_GAP_DP)
            val cardWidthPx = io.easebeam.app.ui.recentCardWidthPx(resources, colGapPx, columns)
            val rowGapPx = context.dp(GRID_ROW_GAP_DP)
            rows.forEachIndexed { index, row ->
                cardsGrid.addView(cardView(row, tpl, cardWidthPx, colGapPx, rowGapPx, index, columns))
            }
        }
        badgeView.text = context.getString(R.string.m3_recent_count, rows.size)
        badgeView.visibility = View.VISIBLE
        everRendered = true // 先开门再落焦（W2 出口 P3 真根因：置位在 restoreFocusOrFirst
        // 之后时，首次 renderRows 的默认落焦被自家 !everRendered 门拦住——冷启默认焦点
        // 从未生效过）
        restoreFocusOrFirst()
        // T3 ①席 I-1 并族（Task 5 Step 3 落地，ResourceRowView.render 同款）：重渲染移除
        // 聚焦卡时框架不派发 gain=false，删末条/清空后无卡承接焦点（restoreFocusOrFirst
        // 空表早退）时键位条动词组滞留——显式补发复位（有卡承接时 gain=true 已更新）
        if (hadFocus && cardsGrid.focusedChild == null) {
            resetKeyBarActions()
        }
        onRowsChanged?.invoke(rows.size) // Task 4 装配条件重估（主线程，见钩子 KDoc）
    }

    /** 键位条 null 复位（I-1 并族显式补发口——handleCardFocus 同载荷去重闸同口径）。 */
    private fun resetKeyBarActions() {
        if (lastActionsSig == "") return
        lastActionsSig = ""
        onActionsChange?.invoke(null)
    }

    /**
     * 去重闸复位（M9-D1 修复波新增，M9 Task 5 ledger 义务③的补齐面）：tab 条获焦时
     * M3HomeActivity 把键位条复位为默认组——本次复位**不经**本行 handleCardFocus 的
     * 去重闸（gain=false 不回 desired），lastActionsSig 仍记着上一张卡的载荷；焦点回到
     * 同一张卡时 sig==lastActionsSig 早退=键位动词**滞留默认组**（焦点环在卡上、动词是
     * 「菜单 选项」全局组，运行实崩面）。本方法供容器侧在键位条默认复位时同步重臂闸门。
     */
    fun resetKeyBarDedup() {
        lastActionsSig = ""
    }

    /**
     * 行内真焦点判定（M9-D1 修复波新增）：M3HomeActivity.onKeyDown 的 MENU 路由旧用
     * `recentRow.hasFocus()`——[GridScrollView] 覆写 requestChildFocus 跳过 super（原生
     * 焦点滚动禁用陷阱，见类 KDoc），mFocused 恒 null → hasFocus() **恒 false** → 记录卡
     * MENU=清空记录对话框自 M9 网格化起从未可达（U22-6 判据=keybar 动词同文假 PASS 实证）。
     * 焦点查询一律走 cardsGrid（GridLayout 真实父容器）+emptyGuide。
     */
    fun isRowFocused(): Boolean =
        cardsGrid.focusedChild != null || emptyGuide.isFocused

    /** 当前快照行数（M3HomeActivity.refreshAll 同步读取口——Task 4 空态装配条件半边）。 */
    fun currentRowCount(): Int = rows.size

    /**
     * 单卡装配（bind 挂 M3Focus 焦点三件套+交互挂点；tag=record.id 寻址；W5 T4 起挂封面位
     * 请求）。[index] 承担两件 M9 网格义务：① GridLayout 行列定位（行距/列距按位给，尾列/
     * 首行不加冗余 margin）；② 首行卡 ↑ 合成键拦截（D6-d 两步：滚在非顶=滚回顶部消费；
     * 已在顶=onTopEdgeReached 回 tab 条——恒消费防焦点逃逸出网格）。
     */
    private fun cardView(
        row: HistoryRow,
        tpl: SourceLabelTemplates,
        cardWidthPx: Int,
        colGapPx: Int,
        rowGapPx: Int,
        index: Int,
        columns: Int,
    ): HistoryCardView =
        HistoryCardView(context).apply {
            layoutParams = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED),
            ).apply {
                width = cardWidthPx
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                val col = index % columns
                if (col < columns - 1) rightMargin = colGapPx
                if (index >= columns) topMargin = rowGapPx
            }
            bind(row, focusHost, tpl, cardWidthPx)
            bindThumbRequest(this, row)
            onOk = { onCardOk(it) }
            onLongPress = { card ->
                rows.firstOrNull { it.record.id == (card.tag as? Long) }?.let {
                    onDeleteRequested?.invoke(it)
                }
            }
            onCardFocusChange = { card, gain -> handleCardFocus(card, gain) }
            if (index < columns) {
                setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        if (gridScroll.scrollY > 0) {
                            gridScroll.scrollTo(0, 0) // 两步合成第一段：滚回顶部（瞬时行级，与 followFocusRow 同口径）
                        } else {
                            onTopEdgeReached?.invoke()
                        }
                        true
                    } else {
                        false
                    }
                }
            }
        }

    /**
     * 封面位请求编排（W5 T4，spec §1.2/§1.5）：按 `CacheKey.from(identityKey,
     * lastResUrl)` 异步查抓——取 URL=lastResUrl 优先（DLNA 降级重开键），空则
     * pathOrUri（PUSH http 源；LAN lan:// 源 classifySource 判恒占位不投池——§1.7）。
     * 回调已由 ThumbGraph post 主线程：绑 id 核对（[ThumbBind.acceptBind]）+
     * attached 门卫——不一致即丢（Log.i `ThumbFetch` "drop-by-id"，U17c 断言面；
     * 行重渲染整行重建、旧卡引用随 detach 到达即在此拦截），一致且 Frame →
     * [HistoryCardView.showThumb]（alpha 120ms 切换）。
     */
    private fun bindThumbRequest(card: HistoryCardView, row: HistoryRow) {
        card.bindThumb(row.record.id)
        val record = row.record
        val thumbUrl = record.lastResUrl.ifBlank { record.pathOrUri }
        ThumbGraph.requestThumb(
            context,
            record.id,
            PlayRecordPolicy.identityKey(record),
            thumbUrl,
            record.videoMime,
        ) { handle, outcome ->
            if (!card.isAttachedToWindow ||
                !ThumbBind.acceptBind(card.thumbRecordId, handle.recordId)
            ) {
                Log.i(
                    ThumbnailFetcher.ThumbLogger.TAG,
                    "drop-by-id id=${handle.recordId} bound=${card.thumbRecordId} " +
                        "attached=${card.isAttachedToWindow}",
                )
                return@requestThumb
            }
            if (outcome is ThumbnailFetcher.ThumbOutcome.Frame) {
                card.showThumb(outcome.bitmap)
            }
            // Negative / PermanentPlaceholder：终态=占位渐变（零造假图，spec §1.2 占位态契约）
        }
    }

    // ------------------------------------------------------------ OK 续播分流（判据顺序红线，HistoryActivity 平移）

    /** OK 分流：已删红字 → deferred 重开（T6）→ LAN lan:// 自动续播（T4）——顺序红线。 */
    private fun onCardOk(card: HistoryCardView) {
        val row = rows.firstOrNull { it.record.id == (card.tag as? Long) } ?: return
        when {
            row.source is HistorySourceLabel.LanDeleted ->
                card.showRedHint(context.getString(R.string.m3_hint_server_deleted))
            isReopenDeferred(row.record) -> reopenDeferred(row, card)
            else -> startLanResume(row, card)
        }
    }

    /** deferred 重开分流（判据=[isReopenDeferred]；外层已删红字分支先于本分支=红线）。 */
    private fun reopenDeferred(row: HistoryRow, card: HistoryCardView) {
        when (row.record.identityType) {
            PlayRecord.IdentityType.PUSH -> startPushReopen(row, card)
            PlayRecord.IdentityType.LAN -> startDlnaTwoLevelResume(row, card)
        }
    }

    /**
     * LAN lan:// 自动续播（T4 语义零变更，HistoryActivity.startLanResume 平移）：ServerStore
     * resolve（快照后删源竞态兜底 toast）→ LanRuntime.resolve → LanUri.encode → T6.5
     * 字幕补拉接线（pendingSubtitleLoad，dirEntries 空 → Loader 补拉）→ daemon hop 查
     * resumeStartMsOf → begin → setUri(startPositionMs) → 播放页（SOURCE_HISTORY）。
     */
    private fun startLanResume(row: HistoryRow, card: HistoryCardView) {
        val record = row.record
        wireLanRuntimeOnce() // 冷启直达路径 LanRuntime 兜底装配（HistoryActivity 同款）
        val cfg = serverStore.resolve(record.serverId)
        if (cfg == null) {
            Toast.makeText(context, R.string.m3_hint_server_deleted, Toast.LENGTH_SHORT).show()
            return
        }
        if (LanRuntime.resolve(cfg.id) == null) {
            Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show()
            return
        }
        val (entryPath, recordShare) = LanUri.splitRecordPath(record.pathOrUri)
        val effectiveCfg = if (cfg.protocol == LanProtocol.SMB && !recordShare.isNullOrBlank()) {
            cfg.copy(share = recordShare)
        } else {
            cfg
        }
        val uri = try {
            LanUri.encode(effectiveCfg, entryPath)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "lan:// encode failed: ${e.message}")
            Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show()
            return
        }
        if ((CastBus.session as? DlnaReceiverSessionAdapter)?.castSession == null) {
            Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show()
            return
        }
        val gen = launchGen.incrementAndGet()
        val (videoName, currentPath) = splitPathForSubtitles(entryPath)
        Thread({
            // begin 前查询（时序钉面：begin「先补写旧记录再换装」不可倒置）
            val resumeMs = runBlocking { PlayRecorder.resumeStartMsOf(record) }
            postToUi {
                if (gen != launchGen.get()) return@postToUi
                val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
                if (session == null) {
                    Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show()
                    return@postToUi
                }
                // 延迟到 UI 线程紧接 setUri 之前写入字幕交接槽位，防止异步查询期间被其他操作消费/覆盖
                PlayerActivity.pendingSubtitleLoad = SubtitleLoadContext(
                    cfg = effectiveCfg,
                    dirEntries = emptyList(),
                    videoName = videoName,
                    currentPath = currentPath,
                    browser = historyBrowserFor(effectiveCfg),
                    playUri = uri,
                )
                PlayRecorder.begin(
                    RecordContext(
                        record = record.copy(
                            positionMs = 0, // 初稿口径（位置归后续补写收敛）
                            durationMs = 0,
                            lastPlayedAt = System.currentTimeMillis(), // 重看即保鲜（LRU 语义）
                        ),
                        resumeFromMs = resumeMs,
                    ),
                )
                session.setUri(uri, null, record.displayTitle, startPositionMs = resumeMs)
                PlayRecorder.bindRevision(uri, session.playbackRevision)
                context.startActivity(playerIntent(resumeMs))
            }
        }, "home-recent-resume-lookup").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * LAN-DLNA 两级解析续播（T6 语义零变更，HistoryActivity.startDlnaTwoLevelResume 平移）：
     * ①受控 Browse 一次重解析（命中=续播+last_res_url 更新通路）→②降级直连 Range 探测
     * （命中=从头播放不报错，漂移语义）→③行内红字「源已不可用」。
     */
    private fun startDlnaTwoLevelResume(row: HistoryRow, card: HistoryCardView) {
        val record = row.record
        wireLanRuntimeOnce()
        val cfg = serverStore.resolve(record.serverId)
        if (cfg == null) {
            Toast.makeText(context, R.string.m3_hint_server_deleted, Toast.LENGTH_SHORT).show()
            return
        }
        if ((CastBus.session as? DlnaReceiverSessionAdapter)?.castSession == null) {
            Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show()
            return
        }
        val gen = launchGen.incrementAndGet()
        Thread({
            val browsed = try {
                DlnaBrowser(LanRuntime.ioExecutor).resUrl(cfg, record.pathOrUri)
                    ?.takeIf { DlnaBrowser.isAllowedDlnaMediaUrl(it) }
            } catch (t: Throwable) {
                Log.i(TAG, "DLNA 续播：受控 Browse 异常（视为未命中）id=${record.id} ${t.javaClass.simpleName}")
                null
            }
            if (browsed == null) {
                Log.i(TAG, "DLNA 续播：受控 Browse 重解析失败（漂移/网络不可分），降级直连 last_res_url id=${record.id}")
            } else {
                Log.i(TAG, "DLNA 续播：受控 Browse 重解析成功（续播+更新 last_res_url）id=${record.id}")
            }
            val safeLastResUrl = record.lastResUrl.takeIf { DlnaBrowser.isAllowedDlnaMediaUrl(it) }.orEmpty()
            val fallbackReachable = if (browsed == null && safeLastResUrl.isNotBlank()) {
                lastResUrlReachable(safeLastResUrl)
            } else {
                null
            }
            val action = dlnaReopenAction(browsed, safeLastResUrl, fallbackReachable)
            when (action) {
                is DlnaReopenAction.ResumeViaFallback ->
                    Log.i(TAG, "DLNA 续播：降级直连命中（漂移语义=从头播放，不报错）id=${record.id}")
                DlnaReopenAction.Unavailable ->
                    Log.i(TAG, "DLNA 续播：重解析失败（受控 Browse 与降级直连均未命中）→ 报源不可用 id=${record.id}")
                is DlnaReopenAction.ResumeViaBrowse -> Unit // ①命中已打点
            }
            val resumeMs = if (action is DlnaReopenAction.ResumeViaBrowse) {
                runBlocking { PlayRecorder.resumeStartMsOf(record) }
            } else {
                0L
            }
            if (action is DlnaReopenAction.ResumeViaBrowse) {
                try {
                    PlayRecorder.storeOrNull()?.let {
                        runBlocking { it.upsert(record.copy(lastResUrl = action.resUrl)) }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "last_res_url update failed id=${record.id} ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            val resolvedUrl: String? = when (action) {
                is DlnaReopenAction.ResumeViaBrowse -> action.resUrl
                is DlnaReopenAction.ResumeViaFallback -> action.resUrl
                DlnaReopenAction.Unavailable -> null
            }
            // begin 初稿（forPlay DLNA 分支：serverId+objectPath+resUrl 三件——身份键与原行
            // 同键；resUrl 取命中值——Browse 命中时含本次新 res，直接构造覆盖整行防回退）
            val draft: RecordContext? = resolvedUrl?.let {
                RecordContext.forPlay(
                    uri = it,
                    lanProtocol = LanProtocol.DLNA,
                    serverId = cfg.id,
                    serverIdInStore = true, // cfg 自 ServerStore.resolve 命中
                    title = record.displayTitle,
                    objectPath = record.pathOrUri,
                    resUrl = it,
                )
            }
            postToUi {
                if (gen != launchGen.get()) return@postToUi
                val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
                when {
                    // ③ 行内红字（T5 已删行内展开同款形态复用）
                    resolvedUrl == null ->
                        card.showRedHint(context.getString(R.string.m3_hint_source_unavailable))
                    // classify 对 DLNA+serverIdInStore=true 恒 LAN 非 null——null 属防御兜底
                    draft == null || session == null ->
                        card.showRedHint(context.getString(R.string.m3_hint_source_unavailable))
                    else -> {
                        PlayerActivity.pendingSubtitleLoad = null
                        PlayRecorder.begin(draft.copy(resumeFromMs = resumeMs))
                        session.setUri(resolvedUrl, null, record.displayTitle, startPositionMs = resumeMs)
                        PlayRecorder.bindRevision(resolvedUrl, session.playbackRevision)
                        context.startActivity(playerIntent(resumeMs))
                    }
                }
            }
        }, "home-recent-reopen-dlna").apply {
            isDaemon = true
            start()
        }
    }

    /** ②降级直连探测（Range GET bytes=0-0，2xx=命中；HistoryActivity 平移，daemon 线程承载）。 */
    private fun lastResUrlReachable(url: String): Boolean = try {
        val trimmed = url.trim()
        if (!DlnaBrowser.isAllowedDlnaMediaUrl(trimmed)) {
            false
        } else {
            val request = Request.Builder()
                .url(trimmed)
                .header("Range", "bytes=0-0")
                .get()
                .build()
            probeClient.newCall(request).execute().use { r -> r.isSuccessful }
        }
    } catch (t: Throwable) {
        Log.i(TAG, "DLNA 续播：降级直连探测异常（视为未命中）${t.javaClass.simpleName}: ${t.message}")
        false
    }

    /**
     * PUSH 重开（T6 语义零变更，HistoryActivity.startPushReopen 平移）：begin(PUSH 初稿
     * copy 保留来源标签原值)→setUri(原样 URL，从头播放 resumeFromMs 恒 0)→播放页；失败
     * 面=行内红字按 serverId 前缀判别（[pushReopenFailureOf] disc 家族→源失效重扫描/
     * 其余→源地址失效重投送）。
     */
    private fun startPushReopen(row: HistoryRow, card: HistoryCardView) {
        val record = row.record
        val url = record.pathOrUri
        if (url.isBlank()) {
            showPushReopenFailure(card, record.serverId)
            return
        }
        if ((CastBus.session as? DlnaReceiverSessionAdapter)?.castSession == null) {
            showPushReopenFailure(card, record.serverId)
            return
        }
        val gen = launchGen.incrementAndGet()
        Thread({
            val resumeMs = runBlocking { PlayRecorder.resumeStartMsOf(record) }
            postToUi {
                if (gen != launchGen.get()) return@postToUi
                val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
                if (session == null) {
                    showPushReopenFailure(card, record.serverId)
                    return@postToUi
                }
                try {
                    PlayerActivity.pendingSubtitleLoad = null
                    PlayRecorder.begin(
                        RecordContext(
                            record = record.copy(
                                positionMs = 0,
                                durationMs = 0,
                                lastPlayedAt = System.currentTimeMillis(), // 重看即保鲜（LRU 语义）
                            ),
                            resumeFromMs = resumeMs,
                        ),
                    )
                    session.setUri(url, null, record.displayTitle, startPositionMs = resumeMs)
                    PlayRecorder.bindRevision(url, session.playbackRevision)
                    Log.i(TAG, "PUSH 重开：setUri 已投递 resumeMs=${resumeMs} id=${record.id}")
                    context.startActivity(playerIntent(resumeMs))
                } catch (t: Throwable) {
                    Log.i(TAG, "PUSH 重开：setUri 异常 → 失效红字 id=${record.id} ${t.javaClass.simpleName}")
                    showPushReopenFailure(card, record.serverId)
                }
            }
        }, "home-recent-reopen-push").apply {
            isDaemon = true
            start()
        }
    }

    /** PUSH 重开失败行内红字（文案分型=[pushReopenFailureOf]，HistoryActivity 平移）。 */
    private fun showPushReopenFailure(card: HistoryCardView, serverId: String) {
        card.showRedHint(
            context.getString(
                when (pushReopenFailureOf(serverId)) {
                    PushReopenFailure.DiscExpired -> R.string.m3_hint_source_expired
                    PushReopenFailure.SourceInvalid -> R.string.m3_hint_source_invalid
                },
            ),
        )
    }

    /**
     * 进程级幂等 wire（复制对=M3BrowseActivity.wireLanRuntimeOnce——HistoryActivity
     * 退役平移后的现役复制对，两处同步义务互指）：冷启直达主页 OK LAN 行是设计主用例
     * （§4.7 OK=自动续播），不 wire 则 resolve 恒 null；install 为简单赋值后装覆盖先装
     * （LanRuntime KDoc 明示接受）。
     */
    private fun wireLanRuntimeOnce() {
        if (lanRuntimeWired) return
        LanRuntime.install(serverStore)
        lanRuntimeWired = true
    }

    /** 播放页 Intent（只携被消费的 extra：SOURCE=history + RESUME_MS>0——HistoryActivity 平移）。 */
    private fun playerIntent(resumeMs: Long): Intent =
        Intent(context, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_SOURCE, PlayerActivity.SOURCE_HISTORY)
            .apply { if (resumeMs > 0) putExtra(PlayerActivity.EXTRA_RESUME_MS, resumeMs) }

    // ------------------------------------------------------------ 字幕补拉浏览器（T6.5 平移）

    /**
     * 历史发起 lan:// 续播的字幕补拉浏览器构造（HistoryActivity.historyBrowserFor 平移——
     * 五协议分支构造+per-id 缓存+协议失配 close 生命周期同源；无 DLNA 分支（DLNA 走两级
     * 解析链）/RTSP 抛 IllegalStateException（不可达响亮失败钉死）；SFTP fail-closed 红线
     * （历史发起无 UI 确认门）照抄。分支/凭据形态与 M3BrowseActivity（browserFor 浏览
     * 面/companionPlaybackBrowser 播放面）两处复制对的同步义务见彼侧 KDoc——任一侧
     * 变更须同步。
     */
    private fun historyBrowserFor(cfg: LanServerConfig): LanBrowser {
        resumeBrowsers[cfg.id]?.let { (proto, cached) ->
            if (proto == cfg.protocol) return cached
            runCatching { cached.close() } // 协议失配：close 旧实例防误用
        }
        val b: LanBrowser = when (cfg.protocol) {
            LanProtocol.SMB -> SmbBrowser(
                io = LanRuntime.ioExecutor, // 注入纪律：禁默认参每实例一池
                auth = SmbAuth(credentials = ::credentialsFor),
            )
            LanProtocol.WEBDAV -> WebDavBrowser(
                io = LanRuntime.ioExecutor,
                credentials = ::credentialsFor,
            )
            LanProtocol.FTP -> FtpBrowser(
                io = LanRuntime.ioExecutor,
                credentials = ::credentialsFor,
            )
            LanProtocol.SFTP -> SftpBrowser(
                io = LanRuntime.ioExecutor,
                credentials = ::credentialsFor,
                hostKeyGate = SftpHostKeyGate.failClosed(), // 历史发起无 UI 确认门——fail-closed 红线
            )
            LanProtocol.NFS -> NfsBrowser(
                io = LanRuntime.ioExecutor,
                credentials = ::credentialsFor,
            )
            LanProtocol.DLNA, LanProtocol.RTSP ->
                throw IllegalStateException(
                    "历史字幕补拉浏览器不服务 ${cfg.protocol}（DLNA 走两级解析链/RTSP 不经 lan://）",
                )
        }
        resumeBrowsers[cfg.id] = cfg.protocol to b
        return b
    }

    /** 凭据钩子（HistoryActivity.credentialsFor 同构复制——LanRuntime resolve 命中才取）。 */
    private fun credentialsFor(cfg: LanServerConfig): Pair<String, String>? =
        LanRuntime.resolve(cfg.id)?.let { serverStore.credentials(it.id) }

    /**
     * 字幕补拉浏览器收口（T8 T2 ①席 I-1，M3-W2 T6 回接义务——HistoryActivity.onDestroy
     * 全量 close 平移：「丢引用≠关惰性连接」，Activity 销毁必须显式释放各浏览器持有的
     * 惰性连接链；runCatching=close 尽力而为不阻断销毁）：
     * - [serverId]=null → 全量 close+clear（M3HomeActivity.onDestroy 单点调用）；
     * - [serverId]!=null → 按服务器 close+移除（主页删源路径单点——M2 NetworkActivity
     *   .confirmDelete 的 `browsers.remove(cfg.id)?.let { close }` 同语义平移，主页侧
     *   持有面=字幕补拉浏览器；迟删的续播浏览器若不收口则惰性连接滞留至进程结束）。
     * 主线程调用安全（Map 读清无并发写面——resumeBrowsers 仅主线程触点）。
     */
    fun releaseResumeBrowsers(serverId: String? = null) {
        val targets = if (serverId == null) resumeBrowsers.keys.toList() else listOf(serverId)
        for (key in targets) {
            resumeBrowsers.remove(key)?.let { (_, b) -> runCatching { b.close() } }
        }
    }

    // ------------------------------------------------------------ 删除与清空（就地更新，D6①）

    /**
     * 删除单条（Task 5 确认对话框回接后调用；执行通路本 task 就绪）：daemon hop DB 删除
     * →就地从快照移除（不重查）→焦点保持在删除位（补位行承接——HistoryActivity 同款）。
     * DB 写失败不谎报成功（快照保持原样，行不消失）。
     */
    fun deleteOne(id: Long) {
        loadGen.incrementAndGet()
        badgeGen.incrementAndGet()
        Thread({
            var failed = false
            try {
                PlayRecorder.storeOrNull()?.let { runBlocking { it.deleteById(id) } }
            } catch (t: Throwable) {
                failed = true
                Log.w(TAG, "recent delete failed ${t.javaClass.simpleName}: ${t.message}")
            }
            postToUi {
                if (failed) {
                    Toast.makeText(context, R.string.m3_toast_delete_failed, Toast.LENGTH_SHORT).show()
                    return@postToUi
                }
                loadGen.incrementAndGet()
                badgeGen.incrementAndGet()
                val removedIdx = rows.indexOfFirst { it.record.id == id }
                rows = rows.filterNot { it.record.id == id }
                if (rows.isNotEmpty() && removedIdx >= 0) {
                    pendingFocusRecordId = rows[removedIdx.coerceAtMost(rows.size - 1)].record.id
                }
                renderRows()
                Toast.makeText(context, R.string.m3_toast_deleted, Toast.LENGTH_SHORT).show()
            }
        }, "home-recent-delete").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 清空全部（Task 5 确认对话框回接后调用）：daemon hop DB 清空→就地置空快照→渲染空态。
     * 失败如实提示（隐私语义：假成功最坏——HistoryActivity 同款）。
     */
    fun clearAll() {
        loadGen.incrementAndGet()
        badgeGen.incrementAndGet()
        Thread({
            var failed = false
            try {
                PlayRecorder.storeOrNull()?.let { runBlocking { it.clearAll() } }
            } catch (t: Throwable) {
                failed = true
                Log.w(TAG, "recent clear failed ${t.javaClass.simpleName}: ${t.message}")
            }
            postToUi {
                if (failed) {
                    Toast.makeText(context, R.string.m3_toast_clear_failed, Toast.LENGTH_SHORT).show()
                    return@postToUi
                }
                loadGen.incrementAndGet()
                badgeGen.incrementAndGet()
                rows = emptyList()
                renderRows()
                Toast.makeText(context, R.string.m3_toast_cleared, Toast.LENGTH_SHORT).show()
            }
        }, "home-recent-clear").apply {
            isDaemon = true
            start()
        }
    }

    /** MENU/INFO 清空请求入口（M3HomeActivity 焦点在行内时分派；空表早退=M2 同语义）。 */
    fun onMenuRequested() {
        if (rows.isEmpty()) return
        onClearRequested?.invoke()
    }

    // ------------------------------------------------------------ D6② 焦点位置记忆

    /** onPause 捕获焦点卡 record.id（M3HomeActivity.onPause 单点调用）。 */
    fun captureFocus() {
        pendingFocusRecordId = cardsGrid.focusedChild?.tag as? Long
    }

    /**
     * onResume 复原（M3HomeActivity.onResume 单点调用；HistoryActivity.onResume 同门：
     * 「曾渲染+当前无焦点」才介入——播放页 BACK 返回路径；焦点被系统保留的常规路径无需
     * 介入）。按 id 寻址 requestFocus——纵向网格随焦行进（[followFocusRow]）=滚动位置
     * 复原（P1-2 同语义）。
     *
     * M9 §2.5 让渡链补全：满态=首卡（沿用）；**半空/已确认双空=空态引导卡持焦**（引导卡
     * 可聚焦化 Task 4 义务——聚焦落 tint 态，OK=onEmptyGuideConfirmed）。
     */
    fun restoreFocusOrFirst() {
        if (!everRendered) return
        if (cardsGrid.focusedChild != null || emptyGuide.isFocused) return
        val pending = pendingFocusRecordId
        if (pending != null) {
            pendingFocusRecordId = null
            for (i in 0 until cardsGrid.childCount) {
                val child = cardsGrid.getChildAt(i)
                if (child.tag as? Long == pending) {
                    postFocus(child)
                    return
                }
            }
        }
        if (cardsGrid.childCount > 0) {
            postFocus(cardsGrid.getChildAt(0))
        } else if (emptyGuide.visibility == View.VISIBLE) {
            postFocus(emptyGuide)
        }
    }

    /**
     * 焦点请求延迟到 attach 后（W2 出口验收 P3）：快照 daemon 完成通常早于 Activity 首帧
     * traversal——冷启路径 renderRows→requestFocus 时卡片尚未 attach to window，请求静默
     * 失败=默认焦点缺失（spec §3.2「默认焦点=最近播放行首卡」不生效，冷启首按 CENTER
     * 落空实证）。View.post=attach 完成后的主队列执行；focusedChild 复查防竞态覆盖。
     */
    private fun postFocus(target: View) {
        target.post {
            // M9-D1 修复（U20-3/D-B、U21-1/D-D 根因）：isShown 门——idle（真首启）态本行
            // 随光聚替身旁 GONE，延迟 post 到达时框架已把焦点交给首启引导卡（spec §2.5
            // 真首启=首启卡持焦）；旧码只查 attach 不查 shown，不可见引导卡会**抢走**可见
            // 首启卡的焦点（焦点落进 GONE 容器=用户实拍「全宽环带横穿欢迎卡」的足迹源）。
            if (!target.isShown) return@post
            val occupied = if (target === emptyGuide) {
                cardsGrid.focusedChild != null
            } else {
                cardsGrid.focusedChild != null || emptyGuide.isFocused
            }
            if (!occupied && target.isAttachedToWindow) target.requestFocus()
        }
    }

    // ------------------------------------------------------------ 键位条联动（动词随焦点对象变化）

    /**
     * 焦点卡变化→动作组更新（gain=true=卡动作组；false=回主页默认组；同载荷去重）+随焦行进。
     * **审查席 fix（Important 1）**：随焦行进（[followFocusRow]）必须在去重闸**之前**执行
     * ——HistoryCardView 仅 gain=true 上报，同型记录（actionsFor 只依赖 identityType）走焦
     * sig 恒同，去重早退发生在后置 followFocusRow 之前时「整行跟随」静默失效（滚动全靠
     * 框架最小可见滚动兜底，g1/g2 截图顶部残留上一行尾部即实证）。滚动跟随独立于键位条
     * 联动，两者不共享闸门。
     */
    private fun handleCardFocus(card: HistoryCardView, gain: Boolean) {
        val row = rows.firstOrNull { it.record.id == (card.tag as? Long) }
        if (gain) followFocusRow(card) // 先于 dedup——见 KDoc 审查席 fix
        val desired: List<Pair<String, String>>? = if (gain && row != null) actionsFor(row) else null
        val sig = desired?.joinToString(ACTION_SIG_SEP) { it.first + it.second } ?: ""
        if (sig == lastActionsSig) return
        lastActionsSig = sig
        onActionsChange?.invoke(desired)
    }

    /**
     * 随焦行进滚动（M9 §2.2 D6-d 网格化「滚焦入屏」：焦点移行时**整行跟随**——瞬时行级
     * scrollTo（不做平滑逐像素），行顶恒对齐视口顶。**不可用「行已可见即免滚」判据**：
     * ScrollView 原生 requestChildFocus 的最小可见滚动先于本回调生效，行往往已被部分
     * 滚入视口（顶部残留上一行尾部）——判据若放行则退化为原生滚动（g1/k1 截图实证）。
     * 同行走焦 card.top 同值=scrollTo 零位移；行1 top=0=回顶零位移。
     * 坐标口径：card.top 为 grid 自身坐标=滚动内容坐标（scrollContent 顶=grid 顶）。
     */
    private fun followFocusRow(card: View) {
        // 未布局时无滚动（原生可见性滚动已被 GridScrollView 禁用）；restoreFocusOrFirst
        // 多在布局后触发，边缘场景接受无滚动
        if (gridScroll.height == 0) return
        gridScroll.scrollTo(0, card.top) // scrollTo 自带钳制（尾行对齐时贴底）
    }

    /**
     * 焦点卡动作组（spec §4.1 三条：OK=LAN「继续播放」/PUSH「重新播放」（动词随对象，
     * 反 AI 味 R9）；MENU=「清空记录」（§8 MENU 主页=清空全部）；返回=「切后台」（M1
     * BACK 语义）。键帽名=CastKeycaps.KEY_CAP_* 中文单点（M9-D2 提示语全中文化）。
     */
    private fun actionsFor(row: HistoryRow): List<Pair<String, String>> {
        val okVerb = if (PlayRecordPolicy.shouldResume(row.record)) {
            R.string.m3_keybar_ok_resume
        } else {
            R.string.m3_keybar_ok_replay
        }
        return listOf(
            CastKeycaps.KEY_CAP_OK to context.getString(okVerb),
            CastKeycaps.KEY_CAP_MENU to context.getString(R.string.m3_keybar_menu_clear),
            context.getString(R.string.m3_key_name_back) to context.getString(R.string.m3_keybar_back_hint),
        )
    }

    // ------------------------------------------------------------ 工具

    /** 主线程回写（attached 门卫——detach 后到达的线程回调诚实丢弃，Activity 销毁面）。 */
    private fun postToUi(block: () -> Unit) {
        mainHandler.post {
            if (!isAttachedToWindow) return@post
            block()
        }
    }

    private companion object {
        const val TAG = "RecentRowView"

        /** LanRuntime 进程级幂等 wire 判据（HistoryActivity 同款进程级状态）。 */
        private var lanRuntimeWired = false

        /** 降级直连探测 client（进程级 lazy 单例——HistoryActivity 平移，超时单一事实源）。 */
        val probeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build()
        }

        /** 降级直连探测读超时（DlnaBrowser READ_TIMEOUT_MS 同值口径）。 */
        const val PROBE_READ_TIMEOUT_MS = 10_000L

        const val BADGE_TAIL_GAP_DP = 16 // 角标距网格尾（32px@1080p=行距同口径）
        const val BADGE_TAIL_GAP_COMPACT_DP = 6 // 紧凑屏高（720p/21:9）压缩尾距防底栏裁切（BUG-BB-19）
        const val ROW_GAP_DP = 18
        const val ROW_PAD_V_DP = 10 // 焦点描边外扩+1.06 缩放的越界余量（clip 双关放行）
        const val ROW_PAD_V_COMPACT_DP = 6 // 紧凑屏高（720p/21:9）留足底栏「X 条记录」可见空间（BUG-BB-19）
        const val GUIDE_PAD_DP = 20

        /** M9 §2.2 D6-l 网格间距口径：列距 20dp/行距 16dp（列数改由 FormFactors 动态计算 2/3/4）。 */
        const val GRID_COL_GAP_DP = 20
        const val GRID_ROW_GAP_DP = 16

        // M9-D2 键帽中文化：原 KEY_NAME_OK/MENU 拉丁字面量退役——CastKeycaps.KEY_CAP_* 单点
        const val ACTION_SIG_SEP = "\u0000"
    }
}

/**
 * 空态引导卡（审查席 fix Minor：升级 M3Focus 焦点环后的载体）。焦点双态 tint（accent-dim
 * 钉死，与 HistoryCardView 同口径）走 [onFocusChanged] 内部钩子——applyM3CardFocus 接管
 * OnFocusChangeListener（环带），两路并存不互斥（HistoryCardView 同款模式）；无键位条
 * 上报面（引导卡不进 actionsFor），故只管 tint。
 */
private class EmptyGuideView(
    context: Context,
    private val guideBackground: GradientDrawable,
) : TextView(context, null, 0, R.style.M3Text_BodyS2) {

    init {
        background = guideBackground
    }

    // tint 直改自持 drawable（构造参注入，见类 KDoc；无防御 cast——引用自有恒非空）
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        guideBackground.setColor(
            if (gainFocus) ContextCompat.getColor(context, R.color.m3_accent_dim)
            else ContextCompat.getColor(context, R.color.m3_surface),
        )
    }
}

/**
 * 网格纵向滚动容器（随焦行进的滚动职责单点）。**禁用原生焦点滚动**：ScrollView
 * `requestChildFocus` 内建「最小可见」平滑滚动，其动画逐帧覆写 scrollY，会吞掉
 * [RecentRowView.followFocusRow] 的行顶对齐终态（m1/m2 截图实证——残留=原生动画终态）。
 * 禁用后滚动职责全量让渡 followFocusRow（瞬时行级 scrollTo）；焦点链向上传播
 * （ViewGroup.requestChildFocus 祖先链）手工承接，语义不变。
 *
 * **陷阱钉（审查席 Minor）**：本类覆写 requestChildFocus 跳过 super，自身 `hasFocus()`/
 * `focusedChild` 失真（mFocused 恒 null）——焦点查询一律走 `cardsGrid`（GridLayout 真实
 * 父容器），勿用 gridScroll。
 */
private class GridScrollView(context: Context) : ScrollView(context, null, 0) {

    override fun requestChildFocus(child: View, focused: View) {
        (parent as? ViewGroup)?.requestChildFocus(child, focused)
    }
}

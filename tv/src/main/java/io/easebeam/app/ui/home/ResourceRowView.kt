package io.easebeam.app.ui.home

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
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
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.dp
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.CastBus
import io.easebeam.app.Prefs
import io.easebeam.app.PlayerActivity
import io.easebeam.app.R
import io.easebeam.app.discovery.DlnaDiscoveryAgent
import io.easebeam.app.discovery.SmbDiscoveryAgent
import io.easebeam.app.history.relativeTime
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.px
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import kotlinx.coroutines.runBlocking

/**
 * 网络资源 tab 页（M9 §2.3 R6+D6-f/o，Task 5 竖排全宽富卡族重写——M3 横向卡行退役）：
 * 竖排滚动容器（ScrollView 全宽自裁切——纵向滚出越界裁切、横向缩放溢出落页边距 padding 区
 * 不裁；焦点环 overlay 挂 focusHost 不经本层，环带不受裁切）内一列全宽卡：
 * - 「在库服务器 · N 台」分区头（m9_sect_servers，非 focusable——有在库才渲染）；
 * - SERVER 富卡×N（三分区=徽章块+名称/地址/chips+CTA；chips 真值=§5 数据源映射表，
 *   见 [chipsFor]）；RTSP 型=D6-o 子集（零 chips+CTA 直接播放 ▸）；
 * - ADD 虚线卡（恒尾于在库区，协议 chips=M3DialogModel.Protocol 全枚举——D6-f 无 DLNA 手动）；
 * - 发现双头（D6-e）：DLNA/SMB 两路独立分区头+各自扫描态文案+DLNA_DEVICE/SMB_GUEST/
 *   SMB_PREFILL 卡族映射富卡形态（发现卡 dim 徽章，OK 语义按子型零变更）；
 * - **SETUP 卡退役**（L4——不再实例化，设置入口=第一排设置按钮）。
 *
 * 发现态数据源/生命周期（startDiscovery/restartDiscovery/stopDiscovery）=M2 NetworkActivity
 * 现状装配只读平移（M3 Task 3 沿袭，G5 协议栈消费面语义原样零触碰）；本类仅做「agent
 * 生命周期挂接+快照累计+模型渲染」。
 *
 * 交互分派（M9 §4 表）：OK=SERVER（RTSP 型=直接播放；其余=浏览页挂点）、设备卡与 guest
 * 卡=直连浏览挂点、PREFILL=预填添加对话框挂点、ADD=添加对话框挂点；长按 OK（SERVER）=
 * 编辑/删除菜单挂点；MENU=**L8 收窄的逐卡上下文分闸**（[onMenuRequested]：服务器卡/
 * 发现卡=两路重扫；ADD 卡/分区头=零效果防误触）；键位条联动=焦点卡变化→[onActionsChange]；
 * 首卡 ↑=[onTopEdgeReached] 回 tab 条（M9 §4 两步合成的资源页半边）。
 *
 * 渲染线程纪律（M-5 性能红线）：ServerStore.all()/lastSuccessAt/rootEntryCount/anonymous
 * =SharedPreferences 内存缓存读（主线程直读——M2 readServers 先例）；**凭据存在性
 * （hasCredentials）与续播聚合（continueCountFor——Room 查询）在 daemon hop 装载
 * （[loadChipFacts]），主线程只读已取好的快照 [chipFactsById]**——零同步主线程 IO。
 *焦点复原=**serverId 寻址**（[addressKeyOf]——RecentRowView record.id 模式：重扫渐进
 * 上屏重建卡序列后按 cfg.id 复原聚焦卡，不按索引）。
 */
class ResourceRowView(context: Context, private val focusHost: ViewGroup) : LinearLayout(context) {
    // focusHost=同 RecentRowView（W2 出口 P1：环带 overlay 宿主上移 content，防引导卡盖环）

    /**
     * 键位条动作组更新回调（M3HomeActivity 注入转发 KeyBarView.setActions）：null=焦点
     * 离开行→恢复主页默认组；List=焦点卡动词短语组。同载荷去重见 [lastActionsSig]。
     */
    var onActionsChange: ((List<Pair<String, String>>?) -> Unit)? = null

    /** OK（SERVER 非 RTSP/设备卡/guest 卡）=进浏览页挂点（M3BrowseActivity 深链）。 */
    var onBrowseRequested: ((LanServerConfig) -> Unit)? = null

    /**
     * SMB 发现卡 OK=共享选择挂点（D-M10-4 真机修复）：探测只是猜共享名（候选表），
     * 命中多个或猜错都会进错目录——交由 UI 弹共享列表（含手动输入）让用户选定；
     * 未接线时回退直进浏览（[onBrowseRequested]）。
     */
    var onSmbShareChooser: ((LanServerConfig, List<String>) -> Unit)? = null

    /** 长按 OK（SERVER）=编辑/删除菜单挂点。 */
    var onServerMenuRequested: ((LanServerConfig) -> Unit)? = null

    /** OK（ADD 卡）=添加服务器对话框挂点。 */
    var onAddRequested: (() -> Unit)? = null

    /** OK（PREFILL 卡）=预填添加对话框挂点（参数=预填 host:port）。 */
    var onPrefillRequested: ((host: String, port: Int) -> Unit)? = null

    /**
     * RTSP 直接播放发起挂点（M9 D6-b/D6-i 发起地语义）：[playRtsp] 发起前回调——
     * M3HomeActivity 置 SOURCE_RTSP 返位标记（BACK 回主页落网络资源 tab）；行内侧零语义。
     */
    var onRtspPlayRequested: (() -> Unit)? = null

    /** 首卡 ↑ 回 tab 条挂点（M9 §4 资源页域：首卡 ↑=回 tab 条——M3HomeActivity 接线 tabBar.focusSelectedTab）。 */
    var onTopEdgeReached: (() -> Unit)? = null

    /**
     * 在库服务器数（M3HomeActivity 空态光聚装配条件「无在库服务器」半边读取口）：
     * [render] 每次 readServers 后回写，**不新增 ServerStore 构造**（禁第三处）。
     */
    var serverCount: Int = 0
        private set

    /**
     * ServerStore 单实例公开口（T3 ①席 I-2 落地口）：构造已两处（本行+RecentRowView），
     * 对话框写路径经此复用——M3HomeActivity 单点传递，**禁第三处构造**。
     */
    fun serverStoreForDialogWrite(): ServerStore = serverStore

    private val scrollClipper: FrameLayout
    private val scroll: ScrollView
    private val cardsColumn: LinearLayout

    // ---- 发现态（M2 NetworkActivity 现状装配平移；视图=页面生命周期所有权）----

    /** DLNA 发现累计（UDN 键——重扫边界重复投递的第一层去重，模型层第二层兜底）。 */
    private val dlnaDevices = LinkedHashMap<String, DlnaDiscoveryAgent.DiscoveredDevice>()

    /** SMB 候选整表快照（listener 渐进替换）。 */
    private var smbCandidates: List<SmbDiscoveryAgent.DiscoveryCandidate> = emptyList()

    /** 扫描标记（分区头扫描态文案入参；SMB 路无 onDone——15s 时间窗自持判结）。 */
    private var scanningDlna = false
    private var scanningSmb = false

    private var agentsWired = false
    private lateinit var dlnaAgent: DlnaDiscoveryAgent
    private lateinit var smbAgent: SmbDiscoveryAgent

    /** 生命周期门卫（=NetworkActivity destroyed 同款语义；stopDiscovery 置位截迟到回调）。 */
    @Volatile
    private var active = true

    /** 在库服务器读取（每次 render 同步读——SharedPreferences 内存缓存读，M2 同款先例）。 */
    private val serverStore: ServerStore

    /** 主线程回写 Handler（发现回调后台线程→主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 键位条同载荷去重（setActions 全量重建——同组动作不重发，T1 ②席 I 提示）。 */
    private var lastActionsSig: String? = null

    /**
     * 去重闸复位（M9-D1 修复波新增——RecentRowView.resetKeyBarDedup 同款同因）：tab 条
     * 获焦时 M3HomeActivity 复位键位条默认组不经本行去重闸，焦点回同一张卡时
     * sig 同文早退=动词滞留默认组；容器侧键位条默认复位时同步重臂（null=全量重发臂开）。
     */
    fun resetKeyBarDedup() {
        lastActionsSig = null
    }

    // ---- chips 真值快照（daemon 装载——主线程只读，见类 KDoc 线程纪律）----

    /** 单台服务器 chips 异步事实（凭据存在性+续播聚合——其余真值项 cfg 自持主线程可算）。 */
    private data class ChipFacts(
        val hasCred: Boolean,
        val resumeCount: Int,
    )

    /** 已装载快照（serverId 键；未到时凭据/续播两 chip 不渲染——真值不造假）。 */
    private var chipFactsById: Map<String, ChipFacts> = emptyMap()

    /** 装载序号（陈旧回调丢弃闸——快照装载慢于重扫时旧结果不覆盖新渲染）。 */
    private var factsLoadSeq = 0

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false

        val pageMargin = context.dp(FormFactors.from(resources).pageMarginDp)

        // 纵向滚动容器（自裁切 clipper 形态沿 RecentRowView）：ResourceRowView 本体**零 padding**
        // ——clipper 以全宽 bounds（0..1920）裁切，纵向裁掉滚出视口的行（不得盖 tab 条/状态带
        // ——祖先链 content/tabContainer 为焦点环 overlay 放行恒 false，裁切必须在本层执行），
        // 横向不裁聚焦富卡 1.06 缩放的溢出（页边距区可见；若 clipper 只覆 144..1776 内容区，
        // 聚焦卡徽章/CTA 会在页边距处横切——截图实证）。页边距由 scroll 自身 padding 承担
        // （clipToPadding=false=padding 区可绘制）。
        scrollClipper = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = false
        }
        scroll = ScrollView(context).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            val padV = context.dp(COL_PAD_V_DP)
            setPadding(pageMargin, padV, pageMargin, padV)
        }
        cardsColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(cardsColumn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        scrollClipper.addView(scroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        addView(scrollClipper, LayoutParams(
            LayoutParams.MATCH_PARENT, 0,
        ).apply { weight = 1f }) // 高度受 tab 内容区约束（M3HomeActivity 侧 MATCH_PARENT）

        serverStore = ServerStore(Prefs(context.applicationContext), CredVault(context.applicationContext))
    }

    // ------------------------------------------------------------ 发现生命周期（M2 平移，G5 消费面零触碰）

    /**
     * 页面进入首扫（PAGE_ENTER 语义；M3HomeActivity.onCreate 单点）：DLNA 3s 窗+SMB
     * gate.start。SMB gate 隐私边界（未进页面不扫）由 agent 内部状态机自持。
     */
    fun startDiscovery() {
        scanningDlna = true
        scanningSmb = true
        ensureAgents()
        dlnaAgent.search(onDlnaFound, onDlnaDone)
        smbAgent.start()
        scheduleSmbWindow()
        loadChipFacts() // 首进页 chips 真值装载（daemon）
        render()
    }

    /** MENU/INFO 两路重扫（照 NetworkActivity.restartDiscovery 触发式；不改自动重扫）。 */
    fun restartDiscovery() {
        if (!active) return
        scanningDlna = true
        scanningSmb = true
        ensureAgents()
        dlnaAgent.search(onDlnaFound, onDlnaDone) // agent 内先收旧窗（重扫语义）
        smbAgent.restart() // gate RUNNING 才生效（IDLE 中 IGNORE=隐私边界）
        scheduleSmbWindow()
        render()
    }

    /**
     * MENU/INFO 语义入口（M3HomeActivity 焦点在本行时分派）——**L8 收窄逐卡上下文分闸**
     * （M9 §4 表+ledger 义务①）：焦点卡=服务器卡（SERVER）/发现卡（DLNA_DEVICE/SMB_GUEST/
     * SMB_PREFILL）→两路重扫；ADD 卡/分区头卡（非 focusable 本就无焦点）/无焦点=**零效果
     * 防误触**。M3 横行时代的行级整行分派（任一卡持焦皆重扫）随本闸退役。
     */
    fun onMenuRequested() {
        val row = cardsColumn.focusedChild?.tag as? ResourceRowModel.Row
        val rescanContext = row is ResourceRowModel.Row.Server ||
            row is ResourceRowModel.Row.DlnaDevice ||
            row is ResourceRowModel.Row.SmbGuest ||
            row is ResourceRowModel.Row.SmbPrefill
        if (rescanContext) restartDiscovery()
    }

    /**
     * 页面退出取消（M3HomeActivity.onDestroy 单点；NetworkActivity.onDestroy 平移）：
     * 撤扫描窗 runnable+停两路 agent。置 [active] 门卫截此后到达的迟到回调。
     */
    fun stopDiscovery() {
        active = false
        mainHandler.removeCallbacks(smbWindowRunnable)
        runCatching { dlnaAgent.stop() } // 扫描 socket+MulticastLock 随页面退出释放
        runCatching { smbAgent.stop() } // 取消扫描/探测并全量 close 探测连接
    }

    /** agent 惰性装配（NetworkActivity.onCreate 同构：applicationContext+进程级执行器注入纪律）。 */
    private fun ensureAgents() {
        if (agentsWired) return
        dlnaAgent = DlnaDiscoveryAgent(
            io = LanRuntime.ioExecutor,
            context = context.applicationContext, // 真机 MulticastLock 生效（强制输入①）
        )
        smbAgent = SmbDiscoveryAgent(
            context = context.applicationContext,
            executor = LanRuntime.discoveryExecutor, // 进程级单例（强制输入⑥：禁默认参每实例一池）
        )
        smbAgent.setListener { snapshot ->
            // 强制输入③：探测调度线程回调 → postToUi 后才触渲染
            postToUi {
                // 发现回加快照等值短路——SMB agent 探测调度周期会重复投递同载荷快照，
                // 等值直退砍冗余全量 render（T3 ②席 I-4 沿袭）
                if (snapshot == smbCandidates) return@postToUi
                smbCandidates = snapshot
                render()
            }
        }
        agentsWired = true
    }

    /** DLNA 渐进回调（后台线程→主线程；UDN 键累计——重扫边界重复投递第一层去重）。 */
    private val onDlnaFound: (DlnaDiscoveryAgent.DiscoveredDevice) -> Unit = { dev ->
        postToUi {
            // M9-D1 修复波加固：同 USN 且字段未变的重复通告**不重渲染**——DLNA mock/
            // 真机周期性重复通告会无限触发全列重建，重建的移除/重建间隙存在焦点
            // addressKey 复原竞态窗（焦点瞬时漂移到他卡，U24-9 确定性 FAIL 实证根因；
            // 五路发现语义 G5 零触碰——本改动只在 UI 渲染层做幂等闸）。
            val existing = dlnaDevices[dev.udn]
            dlnaDevices[dev.udn] = dev
            if (existing == null || existing != dev) render()
        }
    }

    /** DLNA 窗口收尾（唯一有 onDone 的路）：撤扫描标记 → 分区头流转终态文案。 */
    private val onDlnaDone: () -> Unit = {
        postToUi {
            scanningDlna = false
            render()
        }
    }

    /**
     * SMB 路无 onDone（agent 契约）——15s 时间窗自持判结（NetworkActivity 同值
     * SMB_WINDOW_MS）：到点撤标记并触发终态文案流转。
     */
    private fun scheduleSmbWindow() {
        mainHandler.removeCallbacks(smbWindowRunnable)
        mainHandler.postDelayed(smbWindowRunnable, SMB_WINDOW_MS)
    }

    private val smbWindowRunnable = Runnable {
        if (!active) return@Runnable
        scanningSmb = false
        render()
    }

    // ------------------------------------------------------------ 刷新与渲染

    /**
     * 外部刷新钩子（M3HomeActivity.refreshAll→onResume 单点；对话框增删改服务器经此回流）：
     * 重渲染+chips 真值重装载（凭据/续播两异步项——增删服务器/浏览回写后需重取）。
     */
    fun refresh() {
        if (!active) return
        render()
        loadChipFacts()
    }

    /**
     * chips 真值装载（daemon hop——渲染线程纪律：凭据存在性 hasCredentials 走 prefs 读+
     * 续播聚合 continueCountFor 走 Room 查询，均不在主线程；主线程只读 [chipFactsById]
     * 快照）。lastSuccessAt>now 未来时标守卫在此路一并落（reachable 判定）。
     */
    private fun loadChipFacts() {
        val servers = readServers() // 主线程内存缓存读（M2 readServers 先例），快照进 daemon
        val seq = ++factsLoadSeq
        Thread({
            val facts = LinkedHashMap<String, ChipFacts>()
            for (cfg in servers) {
                val cred = runCatching { serverStore.hasCredentials(cfg.id) }.getOrDefault(false)
                val resume = try {
                    PlayRecorder.storeOrNull()?.let { runBlocking { it.continueCountFor(cfg.id) } } ?: 0
                } catch (t: Throwable) {
                    Log.w(TAG, "chips resume count failed id=${cfg.id} ${t.javaClass.simpleName}")
                    0
                }
                facts[cfg.id] = ChipFacts(hasCred = cred, resumeCount = resume)
            }
            postToUi {
                if (seq != factsLoadSeq) return@postToUi // 陈旧装载丢弃
                chipFactsById = facts
                render()
            }
        }, "home-res-chips").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 渲染（发现回调/重扫/refresh/chips 装载共用落点）：读在库→组模型→机械映射全宽卡
     * 序列。焦点恢复=重扫渐进上屏不打断当前焦点——**serverId 寻址**（聚焦卡提取
     * [addressKeyOf]，重建后按 key 复原；无焦点不抢焦点）。
     */
    private fun render() {
        val servers = readServers()
        serverCount = servers.size // 空态装配条件读取口回写
        val built = ResourceRowModel.of(
            servers = servers,
            dlnaState = dlnaState(),
            dlnaDevices = dlnaDevices.values.map {
                ResourceRowModel.DlnaDeviceInput(it.udn, it.friendlyName, it.ip, it.locationUrl, it.controlUrl)
            },
            smbState = smbState(),
            smbGuests = smbCandidates.filterIsInstance<SmbDiscoveryAgent.DiscoveryCandidate.Guest>()
                .map { ResourceRowModel.SmbGuestInput(it.host, it.host, it.cfg, it.shares) },
            smbPrefills = smbCandidates.filterIsInstance<SmbDiscoveryAgent.DiscoveryCandidate.NeedsCreds>()
                .map { ResourceRowModel.SmbPrefillInput(it.host, it.port) },
            texts = ResourceRowModel.Texts.from(context),
        )
        val focusedKey = addressKeyOf(cardsColumn.focusedChild?.tag as? ResourceRowModel.Row)
        cardsColumn.removeAllViews()
        // 键位条去重闸失效（Task 5 实测修复）：移除聚焦卡后 ViewRootImpl 遍历自焦会先短暂
        // 落到第一排设置按钮（其失焦回调直接复位默认键位组），随后本渲染尾部的卡片延迟复原
        // gain 派发**同名动作组**——同名去重闸会把它吞掉，键位条滞留默认组。重建恒视为「上
        // 一组动作未知」，强制下一派发（含复原 gain）真实下发。
        lastActionsSig = SIG_FORCE_RESEND
        // 「在库服务器 · N 台」分区头（非 focusable；有在库才渲染——零台时头卡空悬无义）
        if (servers.isNotEmpty()) {
            cardsColumn.addView(sectionHeaderCard(context.getString(R.string.m9_sect_servers, servers.size)))
        }
        for (row in built.rows) cardsColumn.addView(rowCard(row))
        // 焦点复原（serverId 寻址）：key 命中即复位；未命中（卡被删/无焦点）不抢焦点
        if (focusedKey != null) {
            findCardByKey(focusedKey)?.let { if (it.isAttachedToWindow) it.requestFocus() }
        }
        // 重渲染移除聚焦卡时框架不派发 gain=false（T3 ①席 I-1 同族）——无卡承接时键位条
        // 动词组滞留，显式补发复位
        if (focusedKey != null && cardsColumn.focusedChild == null) {
            handleCardFocus(null, false)
        }
        attachTopEdgeListener() // 首个 focusable 卡 ↑=回 tab 条（M9 §4）
    }

    /** 首个 focusable 卡挂 ↑ 合成键（D6-d 两步合成的资源页半边——恒消费防焦点逃逸）。 */
    private fun attachTopEdgeListener() {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (child.isFocusable) {
                child.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        onTopEdgeReached?.invoke()
                        true
                    } else {
                        false
                    }
                }
                return
            }
        }
    }

    /**
     * 焦点寻址 key（RecentRowView record.id 模式的资源页等价物）：SERVER/DLNA_DEVICE/
     * SMB_GUEST=cfg.id（serverId 本体——disc-/ui-dlna- 前缀 id 亦自持稳定）；SMB_PREFILL=
     * host:port（无 id 行型的稳定寻址）；ADD=单例常量。分区头无 key（非 focusable 不可聚焦）。
     */
    private fun addressKeyOf(row: ResourceRowModel.Row?): String? = when (row) {
        is ResourceRowModel.Row.Server -> row.cfg.id
        is ResourceRowModel.Row.DlnaDevice -> row.cfg.id
        is ResourceRowModel.Row.SmbGuest -> row.cfg.id
        is ResourceRowModel.Row.SmbPrefill -> PREFILL_KEY_PREFIX + row.host + ":" + row.port
        is ResourceRowModel.Row.Add -> ADD_KEY
        else -> null
    }

    private fun findCardByKey(key: String): View? {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (addressKeyOf(child.tag as? ResourceRowModel.Row) == key) return child
        }
        return null
    }

    /**
     * ADD 卡持焦（M9 §2.5 D6-h：最近播放空态引导卡 OK=切网络资源 tab **落 ADD 卡**）。
     * 寻址失败兜底回 [restoreFocusOrFirst]（防御面）。本行已有焦点时越位改投（D6-h 语义=
     * 落 ADD 卡优先于页间记忆）。
     */
    fun focusAddCard() {
        findCardByKey(ADD_KEY)?.let { addCard ->
            addCard.post {
                if (addCard.isAttachedToWindow) addCard.requestFocus()
            }
            return
        }
        restoreFocusOrFirst()
    }

    /** ServerStore.all()（脏数据 strict 口径上抛——捕获降级空表，不静默清库；M2 readServers 平移）。 */
    private fun readServers(): List<LanServerConfig> = try {
        serverStore.all()
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "lan_servers prefs corrupted, degraded to empty list: ${e.message}")
        emptyList()
    }

    private fun dlnaState(): DiscoveryState = when {
        scanningDlna -> DiscoveryState.Scanning(dlnaDevices.size)
        dlnaDevices.isNotEmpty() -> DiscoveryState.Done(dlnaDevices.size)
        else -> DiscoveryState.Idle
    }

    /** SMB 扫描态（n=候选快照数——重扫边界未去重的瞬时值，头卡文案或偏大一位数，披露见 TDR）。 */
    private fun smbState(): DiscoveryState {
        val n = smbCandidates.size
        return when {
            scanningSmb -> DiscoveryState.Scanning(n)
            n > 0 -> DiscoveryState.Done(n)
            else -> DiscoveryState.Idle
        }
    }

    // ------------------------------------------------------------ 卡装配（模型→View 机械映射）

    /** 单行装配（tag=row——OK 分派/键位条动作组/寻址 key 按 row 提取；HistoryCardView tag 同思路）。 */
    private fun rowCard(row: ResourceRowModel.Row): View = when (row) {
        is ResourceRowModel.Row.Server -> ServerCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(
                badge = row.cfg.protocol.name,
                title = row.cfg.displayName.ifBlank { row.cfg.host },
                address = addressText(row.cfg),
                chips = chipsFor(row.cfg),
                cta = context.getString(
                    if (row.directPlay) R.string.m9_cta_direct_play else R.string.m9_cta_browse,
                ),
                container = focusHost,
                longPressEnabled = true, // 长按 OK=编辑/删除菜单（仅 SERVER 行，§4）
            )
            onOk = { onCardOk(it) }
            onLongPress = { card ->
                (card.tag as? ResourceRowModel.Row.Server)?.cfg?.let { onServerMenuRequested?.invoke(it) }
            }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? ResourceRowModel.Row, gain) }
        }
        is ResourceRowModel.Row.DlnaDevice -> ServerCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(
                badge = row.cfg.protocol.name,
                title = row.cfg.displayName.ifBlank { row.cfg.host },
                address = row.cfg.host, // DLNA 地址行=desc URL（host 即完整描述 URL）
                chips = emptyList(), // 发现卡无 chips 真值面（未经在库确认）
                cta = context.getString(R.string.m9_cta_browse),
                container = focusHost,
                longPressEnabled = false,
                dimBadge = true, // 发现卡 dim 态徽章（spec §2.3）
            )
            onOk = { onCardOk(it) }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? ResourceRowModel.Row, gain) }
        }
        is ResourceRowModel.Row.SmbGuest -> ServerCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(
                badge = row.cfg.protocol.name,
                title = row.cfg.displayName.ifBlank { row.cfg.host },
                address = addressText(row.cfg),
                chips = emptyList(),
                cta = context.getString(R.string.m9_cta_browse),
                container = focusHost,
                longPressEnabled = false,
                dimBadge = true,
            )
            onOk = { onCardOk(it) }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? ResourceRowModel.Row, gain) }
        }
        is ResourceRowModel.Row.Add -> AddCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(title = context.getString(R.string.m3_res_add), container = focusHost)
            onOk = { onCardOk(it) }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? ResourceRowModel.Row, gain) }
        }
        is ResourceRowModel.Row.DlnaHeader -> sectionHeaderCard(row.text)
        is ResourceRowModel.Row.SmbHeader -> sectionHeaderCard(row.text)
        is ResourceRowModel.Row.SmbPrefill -> PrefillCard(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(
                host = row.host,
                meta = context.getString(R.string.m3_res_needs_creds),
                container = focusHost,
            )
            onOk = { onCardOk(it) }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? ResourceRowModel.Row, gain) }
        }
    }

    /** 分区头卡（在库 N 台/DLNA/SMB 扫描态——非 focusable，DiscoverSectionCard 全宽复用）。 */
    private fun sectionHeaderCard(text: String): View = DiscoverSectionCard(context).apply {
        layoutParams = cardParams()
        bind(text)
    }

    /** SERVER 卡地址行=`scheme` 语义由 host 自带（DLNA/RTSP host 即完整 URL）；常规=`host[:port]+根路径`。 */
    private fun addressText(cfg: LanServerConfig): String {
        val hostPort = cfg.host + if (cfg.port > 0) ":${cfg.port}" else ""
        return if (cfg.rootPath.isNotBlank()) "$hostPort${cfg.rootPath}" else hostPort
    }

    /**
     * 信息 chips 真值组装=纯判定（[ResourceRowModel.chipDecisions]，五判据+未来时标守卫
     * 在彼侧测试钉死）+文案映射（本函数）：判据枚举→m9_chip_* 文案+可达青点/未验证灰点；
     * 上次浏览时间沿 HistoryState.relativeTime 分级+SourceLabelText.timeText（m3_time_*
     * 家族）。RTSP 型（D6-o）首行短路=子集省略（零 chips）。异步事实（凭据存在性/续播
     * 聚合）读 [chipFactsById] 快照——未到时按 false/0 判定（真值不造假，到达即全量重渲染）。
     */
    private fun chipsFor(cfg: LanServerConfig): List<ServerCardView.Chip> {
        if (cfg.protocol == LanProtocol.RTSP) return emptyList()
        val facts = chipFactsById[cfg.id]
        val now = System.currentTimeMillis()
        return ResourceRowModel.chipDecisions(cfg, facts?.hasCred ?: false, facts?.resumeCount ?: 0, now)
            .map { decision ->
                when (decision) {
                    ResourceRowModel.ChipDecision.REACHABLE -> ServerCardView.Chip(
                        text = context.getString(R.string.m9_chip_reachable),
                        dotColorRes = R.color.m3_accent,
                    )
                    ResourceRowModel.ChipDecision.UNVERIFIED -> ServerCardView.Chip(
                        text = context.getString(R.string.m9_chip_unverified),
                        dotColorRes = R.color.m3_text_disabled,
                    )
                    ResourceRowModel.ChipDecision.ITEMS ->
                        ServerCardView.Chip(context.getString(R.string.m9_chip_items, cfg.rootEntryCount))
                    ResourceRowModel.ChipDecision.LAST_BROWSE -> ServerCardView.Chip(
                        context.getString(
                            R.string.m9_chip_last_browse,
                            SourceLabelText.timeText(
                                relativeTime(cfg.lastSuccessAt, now),
                                SourceLabelTemplates.from(context),
                            ),
                        ),
                    )
                    ResourceRowModel.ChipDecision.ANONYMOUS ->
                        ServerCardView.Chip(context.getString(R.string.m9_chip_anonymous))
                    ResourceRowModel.ChipDecision.CREDENTIAL ->
                        ServerCardView.Chip(context.getString(R.string.m9_chip_credential))
                    ResourceRowModel.ChipDecision.RESUME_COUNT ->
                        ServerCardView.Chip(context.getString(R.string.m9_chip_resume_count, facts?.resumeCount ?: 0))
                }
            }
    }

    private fun cardParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.dp(CARD_GAP_DP) }

    // ------------------------------------------------------------ 交互分派（M9 §4 资源页域）

    /** OK 分卡分派（各子型语义零变更）：SERVER=RTSP 直接播放｜浏览挂点；设备/guest=直连浏览；ADD/PREFILL=对话框挂点。 */
    private fun onCardOk(card: View) {
        when (val row = card.tag as? ResourceRowModel.Row) {
            is ResourceRowModel.Row.Server ->
                if (row.directPlay) playRtsp(row.cfg) else onBrowseRequested?.invoke(row.cfg)
            is ResourceRowModel.Row.DlnaDevice -> onBrowseRequested?.invoke(row.cfg)
            is ResourceRowModel.Row.SmbGuest ->
                onSmbShareChooser?.invoke(row.cfg, row.shares) ?: onBrowseRequested?.invoke(row.cfg)
            is ResourceRowModel.Row.Add -> onAddRequested?.invoke()
            is ResourceRowModel.Row.SmbPrefill -> onPrefillRequested?.invoke(row.host, row.port)
            else -> Unit // 分区头卡非 focusable——OK 不可达（防御 no-op）
        }
    }

    /**
     * RTSP 直接播放（W3 T6 现状语义零变更，NetworkActivity.playRtsp 平移）：cfg.host=完整
     * rtsp:// URL 原样经单播放器栈（CastSession.setUri）+播放页（EXTRA_SOURCE=rtsp）；
     * RTSP 不落记录（设计 P1-1）。
     */
    private fun playRtsp(cfg: LanServerConfig) {
        val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession // B-2 换型解包
        if (session == null) {
            Toast.makeText(context, R.string.m3_hint_server_error, Toast.LENGTH_SHORT).show() // 接收端服务未装配兜底
            return
        }
        PlayRecorder.begin(null)
        session.setUri(cfg.host, null, cfg.displayName)
        onRtspPlayRequested?.invoke() // SOURCE_RTSP 发起地标记（M9 D6-b/i——落网络资源 tab）
        context.startActivity(
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_SOURCE, PlayerActivity.SOURCE_RTSP),
        )
    }

    // ------------------------------------------------------------ 焦点让渡

    /**
     * 默认焦点让渡落点（M9 tab 化让渡链）：本 tab 页首个 focusable 卡（有 SERVER=首台；
     * 空态=ADD 卡）。attached 后 post 落焦（冷启 renderRows 早于首帧 traversal 时裸
     * requestFocus 静默失败），focusedChild 复查防竞态覆盖；本行已有焦点时幂等零副作用。
     */
    fun restoreFocusOrFirst() {
        if (cardsColumn.focusedChild != null) return
        val target = firstFocusableCard() ?: return
        target.post {
            if (cardsColumn.focusedChild == null && target.isAttachedToWindow) target.requestFocus()
        }
    }

    private fun firstFocusableCard(): View? {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (child.isFocusable) return child
        }
        return null
    }

    // ------------------------------------------------------------ 键位条联动（动词随焦点对象变化）

    /** 焦点卡变化→动作组更新（gain=true=卡动作组；false=回主页默认组；同载荷去重）。 */
    private fun handleCardFocus(row: ResourceRowModel.Row?, gain: Boolean) {
        val desired: List<Pair<String, String>>? = if (gain && row != null) actionsFor(row) else null
        val sig = desired?.joinToString(ACTION_SIG_SEP) { it.first + it.second } ?: ""
        if (sig == lastActionsSig) return
        lastActionsSig = sig
        onActionsChange?.invoke(desired)
    }

    /**
     * 焦点卡动作组（M9 §4 资源页域动词短语+真实对象名，反 AI 味 R9）：OK 动词随行型
     * （SERVER 打开/RTSP 直接播放/设备直接浏览/PREFILL 填写凭据/ADD 添加服务器）；
     * MENU=重新搜索（两路重扫——仅服务器卡/发现卡上下文；**ADD 卡 MENU=零效果防误触
     * （L8），动作组不排 MENU 键**）；返回=切后台（M1 BACK 语义）。
     * 「OK」「MENU」=遥控物理键名拉丁字面量（spec §8 键名基准）。
     */
    private fun actionsFor(row: ResourceRowModel.Row): List<Pair<String, String>> {
        val okRes = when (row) {
            is ResourceRowModel.Row.Server ->
                if (row.directPlay) R.string.m3_keybar_ok_direct_play else R.string.m3_keybar_ok_open
            is ResourceRowModel.Row.DlnaDevice, is ResourceRowModel.Row.SmbGuest -> R.string.m3_keybar_ok_browse
            is ResourceRowModel.Row.Add -> R.string.m3_keybar_ok_add
            is ResourceRowModel.Row.SmbPrefill -> R.string.m3_keybar_ok_creds
            else -> R.string.m3_keybar_ok_open // 分区头非 focusable——不可达（防御）
        }
        val actions = ArrayList<Pair<String, String>>(3)
        actions += CastKeycaps.KEY_CAP_OK to context.getString(okRes)
        if (row !is ResourceRowModel.Row.Add) { // L8：添加卡 MENU=零效果——动词组不排 MENU 键
            actions += CastKeycaps.KEY_CAP_MENU to context.getString(R.string.m3_keybar_menu_rescan)
        }
        actions += context.getString(R.string.m3_key_name_back) to context.getString(R.string.m3_keybar_back_hint)
        return actions
    }

    // ------------------------------------------------------------ 工具

    /** 主线程回写（[active] 门卫——stopDiscovery 后到达的线程回调诚实丢弃；发现回调=后台线程）。 */
    private fun postToUi(block: () -> Unit) {
        mainHandler.post {
            if (!active) return@post
            block()
        }
    }

    private companion object {
        const val TAG = "ResourceRowView"

        /** SMB 路扫描标记时间窗（NetworkActivity 同值——D-M2-11 端到端 ≤15s 预算）。 */
        const val SMB_WINDOW_MS = 15_000L

        /** 卡列间距（富卡竖排行距，1080p 口径 16dp 档——D6-l ±10% 微调授权）。 */
        const val CARD_GAP_DP = 16

        /** 滚动容器纵向 pad（焦点描边外扩+1.06 缩放的越界余量，clip 双关放行）。 */
        const val COL_PAD_V_DP = 10

        /** 寻址 key 前缀/常量（[addressKeyOf]）。 */
        const val PREFILL_KEY_PREFIX = "prefill:"
        const val ADD_KEY = "add"

        // M9-D2 键帽中文化：原 KEY_NAME_OK/MENU 拉丁字面量退役——CastKeycaps.KEY_CAP_* 单点
        const val ACTION_SIG_SEP = "\u0000"

        /** 重建后去重闸失效哨兵（不可能由真实动作组拼出的串，见 render 内注）。 */
        const val SIG_FORCE_RESEND = "\u0001"
    }
}

/**
 * 添加服务器虚线卡（M9 §2.3 定稿②，包内私有——只服务 [ResourceRowView]；SetupCard 退役后
 * 原「ADD 卡借壳 SetupCard」的装配随本类落位）：虚线描边卡（GradientDrawable 三参 stroke=
 * dash 形态）+「＋」号块（富卡徽章块同尺寸——分区①位）+「添加服务器…」题（分区②位）+
 * 协议 chips 行（**M3DialogModel.Protocol 全枚举=SMB/WEBDAV/FTP/SFTP/NFS/RTSP**——D6-f
 * 与添加对话框逐一对齐，无 DLNA 手动；拉丁字样直取枚举名）。OK=添加对话框（语义零变更）；
 * MENU=零效果（L8——键位条动作组不排 MENU 键见 ResourceRowView.actionsFor）。
 */
private class AddCardView(context: Context) : LinearLayout(context) {

    /** OK 压下（添加对话框请求——分派归 ResourceRowView，本卡只挂点）。 */
    var onOk: ((View) -> Unit)? = null

    /** 焦点变化旁路通知（键位条动词短语更新；行侧再做同载荷去重）。 */
    var onCardFocusChange: ((View, Boolean) -> Unit)? = null

    private val cardBackground: GradientDrawable
    private val titleView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // 虚线描边（GradientDrawable.setStroke 四参 dash 形态——「添加」虚线卡 affordance）
        cardBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            setStroke(
                context.dp(BORDER_STROKE_DP),
                ContextCompat.getColor(context, R.color.m3_divider),
                context.dp(DASH_WIDTH_DP).toFloat(),
                context.dp(DASH_GAP_DP).toFloat(),
            )
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = cardBackground
        val padH = context.dp(PAD_H_DP)
        val padV = context.dp(PAD_V_DP)
        setPadding(padH, padV, padH, padV)

        // 分区①「＋」号块（徽章块同尺寸 64×56dp——描边块非 accent 实底，添加 affordance 弱化）
        addView(TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            text = PLUS_GLYPH // 拉丁「+」——MiSans 基本区字符（G7 零新键）
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(context.dp(BADGE_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
                cornerRadius = context.dp(BADGE_RADIUS_DP).toFloat()
            }
        }, LayoutParams(
            context.dp(BADGE_W_DP), context.dp(BADGE_H_DP),
        ).apply { marginEnd = context.dp(BADGE_GAP_DP) })

        // 分区②题+协议 chips（UI-14：复用 ChipFlowLayout，窄屏/放大字体/竖屏自动换行）
        val middle = LinearLayout(context).apply { orientation = VERTICAL }
        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        middle.addView(titleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        val chipRow = ChipFlowLayout(context).apply {
            setChips(M3DialogModel.Protocol.entries.map { ServerCardView.Chip(it.name) })
        }
        middle.addView(chipRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(CHIPS_TOP_GAP_DP) })
        addView(middle, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })

        isFocusable = true
        isClickable = true
    }

    /** 绑定添加卡（题=「添加服务器…」；[container]=焦点环宿主）。 */
    fun bind(title: String, container: ViewGroup) {
        titleView.text = title
        setOnClickListener { onOk?.invoke(this) }
        with(M3Focus) { applyM3CardFocus(container, focusScale = M3Focus.FULL_WIDTH_CARD_FOCUS_SCALE) }
    }

    /** applyM3CardFocus 接管 OnFocusChangeListener——键位条联动走本内部钩子旁路（不互斥）。 */
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        cardBackground.setColor(
            ContextCompat.getColor(
                context,
                if (gainFocus) R.color.m3_accent_dim else R.color.m3_surface,
            ),
        )
        if (gainFocus) onCardFocusChange?.invoke(this, true)
    }

    private companion object {
        const val PAD_H_DP = 20
        const val PAD_V_DP = 18
        const val BADGE_W_DP = 64
        const val BADGE_H_DP = 56
        const val BADGE_GAP_DP = 16
        const val BADGE_STROKE_DP = 1
        const val BADGE_RADIUS_DP = 6
        const val BORDER_STROKE_DP = 1
        const val DASH_WIDTH_DP = 6
        const val DASH_GAP_DP = 4
        const val CHIPS_TOP_GAP_DP = 10
        const val PLUS_GLYPH = "+"
    }
}

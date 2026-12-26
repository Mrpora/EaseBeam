package io.easebeam.app.ui.live

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.live.controller.LiveChannelMenuModel
import io.easebeam.app.live.controller.LiveEpgListModel
import io.easebeam.app.live.controller.LiveHudModel
import io.easebeam.app.live.controller.LiveListWindow
import io.easebeam.app.live.controller.LiveChannelEpg
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveChannel
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.PanelRowDrawables
import io.easebeam.app.ui.player.live.LiveOverlaySurface

/**
 * ux T5b（spec §3.3.1 直播覆盖层 scrim 行，覆盖 T3 α0x59）：scrim 渐变端点 α——起点
 * 0xCC（80% 黑），终点 0x80（50% 黑）。
 * 顶层 internal 常量=PlayerColorsTest 钉面缝（const 编译期内联，类加载零成本）。
 */
internal const val LIVE_SCRIM_START_ALPHA = 0xCC
internal const val LIVE_SCRIM_END_ALPHA = 0x80

/**
 * 播放页内频道覆盖层（A4.1，spec §3.3/D7）：`PlayerActivity` 内全高左侧两列面板——
 * 分组列 216dp（分组名+频道数，当前组 `4dp m3_accent` 左条）+ 频道列 340dp（行高 54dp，
 * `[频道号] 频道名` + 线路数>1 右侧「N 线」徽标 + 当前频道左条 + `● 当前`），列间 1dp
 * `m3_divider`；右侧剩余区域渐变 scrim（ux T5b spec §3.3.1：起点 α0xCC→终点 α0x80），触摸空白/scrim 关闭
 * （[handleTouch]，DPAD 不自动关闭、无超时）；打开/关闭 160ms fade（[M3Motion.reducedMotion]
 * 直切）；面板贴左、全高、内容守 48dp overscan；EV/MVP-B 第三列仅保留
 * [includeEpgColumn] 接口（A4 恒 false 不显示）。
 *
 * 键位（spec D7「覆盖层打开时键位」，全经 [onKeyDown] 吞键、无 ViewRootImpl 焦点逃逸）：
 * UP/DOWN 列内焦点移动（端点钳止不回绕）；LEFT/RIGHT 切列（端点停留；ACTIVITY 吞键）；
 * OK=分组列切组（覆盖层保留、焦点进频道列当前项/首项）/频道列选中换台并关闭；
 * BACK=关闭；MENU/INFO=关闭并触发 [onMenuKey]（Activity 接 openDrawer——互斥串行）；
 * `MEDIA_PLAY_PAUSE`/`MEDIA_PLAY`/`MEDIA_PAUSE` 忽略（吞键）；其余键（音量等）不吞。
 *
 * 窗口化渲染（spec §5/§3.3，L-A4-4）：分组/频道列均经 [LiveListWindow]（≤200 全量、
 * >200 以焦点为中心 200 窗、边缘 20 行平移），行 View 数 ≤ 窗口；焦点移动只在窗口平移时
 * 重建行树（≤200 行），否则仅换焦+居中滚动。打开耗时目标 <300ms（[Log.i] 计时观测面，
 * `tools/live_tv_series.py` L-A4-4 过滤）。
 *
 * 状态所有权：[state]（纯模型 [LiveChannelOverlayModel.OverlayState]）与焦点/滚动
 * post 代数（[focusGen]）由本类持有；显示/隐藏与 OSD/抽屉互斥由调用方 `PlayerActivity`
 * 编排（panelOpenProvider 含本类 `isShowing()`；MENU 回调串行开抽屉；Failed 强制关闭经
 * `LiveModePack.renderLiveOsd`→[LiveOverlaySurface.hideOverlay]）。
 *
 * 挂载层级（spec §3.3「时钟保留最上层」）：[attach] 插入宿主 `root` 末子（clockView）
 * 之前——层序 errorView → drawerHost → overlayHost → clockView；覆盖层打开时 OSD 顶/底栏
 * 由调用方隐藏（`chrome.hideOsd` + `panelOpenProvider` 防 tick 重显），时钟在覆盖层之上。
 */
class LiveChannelOverlay(
    private val activity: Activity,
    private val onSelectChannel: (channelKey: String) -> Unit,
    private val onClose: () -> Unit,
) : LiveOverlaySurface {

    /** MVP-B 第三列（EPG 列，B.2）：数据面经 [epgProvider] 注入（null=无 EPG，两列布局）。 */
    var includeEpgColumn: Boolean = false

    /**
     * 单频道 EPG 数据提供（B.2，spec §3.3「仅 MVP-B 且当前频道有 EPG 数据时显示」）：
     * 调用方（`PlayerActivity`）注入 `LiveModePack.channelEpgForOverlay` 缝——返回 null
     * （无 EPG/过期）或 [io.easebeam.app.live.controller.LiveChannelEpg]（保留窗节目 +
     * catchup 天数 + 模板可用）。null provider=第三列整体隐藏（MVP-A 布局）。
     */
    var epgProvider: ((channelKey: String) -> LiveChannelEpg?)? = null

    /** EPG 日期分隔行标签（G6：调用方经 strings.xml 构建注入；null=模型纯数字回退）。 */
    var epgDateLabels: LiveEpgListModel.DateLabels? = null

    /** EPG 列可回看节目 OK（spec D7「已结束且可回看节目→回看」）：调用方接 `selectCatchup`。 */
    var onSelectCatchup: ((channelKey: String, program: EpgProgram) -> Unit)? = null

    /** MENU/INFO=关覆盖层并开抽屉（spec §3.3/D7）：关闭后由调用方打开抽屉（覆盖层/抽屉互斥串行）。 */
    var onMenuKey: (() -> Unit)? = null

    /** 频道列当前可见窗口（闭区间；`LiveListWindow` 策略，≤200 全量 / >200 窗口+20 边移）。 */
    var listWindow: IntRange = IntRange.EMPTY
        private set

    /** 分组列当前可见窗口（A4.2 复审 ①：视口行数 [GROUP_VIEWPORT_ROWS] 窗，焦点居中平移）。 */
    var groupListWindow: IntRange = IntRange.EMPTY
        private set

    /** EPG 列当前可见窗口（B.2：[LiveListWindow] 同源，≤200 全量 / >200 焦点居中 200 窗）。 */
    var epgListWindow: IntRange = IntRange.EMPTY
        private set

    /** 第三列激活（MVP-B 且 provider 非空且当前频道有 EPG 节目；show/rebind 重估）。 */
    private var epgActive = false

    /** 最近一次构建频道/EPG 行时应用的窄列态（切列导致列宽变化时强制重建行树）。 */
    private var lastNarrowChannel: Boolean? = null
    private var lastNarrowEpg: Boolean? = null

    /** EPG 行构建时间基准（三态/进度判定口径，rebuildEpgColumn 时刷新）。 */
    private var epgNowMs: Long = 0L

    /** 纯模型状态（null=未打开；键位/渲染入口按 null 早退）。 */
    private var state: LiveChannelOverlayModel.OverlayState? = null

    /** 打开标志（入口立即置位，幂等防重入；动画中重复关闭由 `!showing` 守卫）。 */
    private var showing = false

    // ---- 视图（[attach] 首次构建，无 XML layout）----
    private var attached = false
    private lateinit var host: FrameLayout
    /** 覆盖层宿主（供 PlayerBinding.osdLayersProvider 维护 z 序，确保高于 statusPill）。 */
    val hostView: FrameLayout? get() = if (::host.isInitialized) host else null
    private lateinit var panel: LinearLayout
    private lateinit var groupScroll: ScrollView
    private lateinit var groupDivider: View
    private lateinit var groupContent: LinearLayout
    private lateinit var channelScroll: ScrollView
    private lateinit var channelContent: LinearLayout
    private lateinit var channelEmpty: TextView
    private lateinit var epgScroll: ScrollView
    private lateinit var epgContent: LinearLayout
    private lateinit var epgEmpty: TextView
    private lateinit var epgColumnHost: LinearLayout

    /** 可见行登记（下标→行 View；窗口平移/数据重建时清空，焦点移动优先复用不重建）。 */
    private val groupRowViews = LinkedHashMap<Int, View>()
    private val channelRowViews = LinkedHashMap<Int, View>()
    private val epgRowViews = LinkedHashMap<Int, View>()

    /** 聚焦频道变化 → EPG 列 100ms 去抖刷新（spec §3.3「延迟 ≤100ms 刷新」）。 */
    private val epgRefreshHandler = Handler(Looper.getMainLooper())
    private var epgRefreshToken = 0

    // ---- 焦点/滚动状态（PlayerDrawer 同款代数守卫）----
    private var pendingFocusRow: View? = null
    private var pendingFocusCenter = false
    private var focusGen = 0
    private var centerListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** M-1（复审）：监听注册时的宿主 scroll（removeCenterListener 成对移除——分组列/频道列两侧均可注册）。 */
    private var centerListenerScroll: ScrollView? = null

    // ------------------------------------------------------------ LiveOverlaySurface

    override fun isShowing(): Boolean = showing

    override fun showOverlay(
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
        currentGroup: String?,
    ) = show(groups, channels, currentChannelKey, currentGroup)

    override fun hideOverlay() = hide()

    // ------------------------------------------------------------ 打开/关闭/重绑

    /**
     * 打开覆盖层（spec §3.3）：数据全部来自内存快照（分组行=调用方 `LiveChannelMenuModel.groupRows`
     * 产物）；初始焦点列=频道列、焦点=当前频道（缺失→首项）并滚动居中；已打开时等价
     * [rebindChannels]（不重放 fade）。打开耗时（模型+≤200 行构建）写 `overlay open` 日志
     * （L-A4-4 计时观测面，目标 <300ms）。
     */
    fun show(
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
        currentGroup: String?,
    ) {
        if (!attached) return
        if (showing) {
            rebindChannels(groups, channels, currentChannelKey, currentGroup)
            return
        }
        val startMs = SystemClock.elapsedRealtime()
        epgActive = resolveEpgActive(currentChannelKey)
        state = LiveChannelOverlayModel.initialState(
            groups = groups,
            channels = channels,
            currentChannelKey = currentChannelKey,
            currentGroup = currentGroup,
            epgColumnEnabled = includeEpgColumn && epgActive,
        )
        showing = true
        focusGen++
        pendingFocusRow = null
        host.animate().cancel()
        // 焦点锁（spec §3.3）：覆盖层行是唯一焦点载体——先清当前焦点（抽屉已互斥关闭）
        activity.currentFocus?.clearFocus()
        host.visibility = View.VISIBLE
        host.bringToFront()
        applyEpgColumnVisibility()
        if (M3Motion.reducedMotion(activity)) {
            host.alpha = 1f
        } else {
            host.alpha = 0f
            host.animate().alpha(1f).setDuration(OVERLAY_FADE_MS).setInterpolator(DECELERATE).start()
        }
        val s = state ?: return
        rebuildColumns(s.channelFocus, center = true)
        rebuildEpgColumn(initial = true)
        Log.i(
            TAG,
            "overlay open: channels=${channels.size} groups=${groups.size} group=${s.currentGroup} " +
                "epg=${epgActive} window=${listWindow.first}..${listWindow.last} " +
                "took=${SystemClock.elapsedRealtime() - startMs}ms",
        )
    }

    /**
     * 第三列激活判定（spec §3.3「仅 MVP-B 且当前频道有 EPG 数据时显示」）：[includeEpgColumn]
     * 且 provider 注入且**当前（播放中）频道**有保留窗节目；聚焦其他频道无节目时列保留、
     * 内容显示「暂无节目单」空态（列宽不随焦点跳动）。
     */
    private fun resolveEpgActive(currentChannelKey: String?): Boolean {
        if (!includeEpgColumn) return false
        val provider = epgProvider ?: return false
        val key = currentChannelKey ?: return false
        return provider.invoke(key)?.programs?.isNotEmpty() == true
    }

    /** 第三列显隐与响应式列宽/面板宽度（GONE=MVP-A 两列布局；超窄屏 <700dp 保持两列可见并预留 ≥64dp scrim）。 */
    private fun applyEpgColumnVisibility() {
        val focusedCol = state?.column ?: LiveChannelOverlayModel.Column.CHANNELS
        val widths = visibleColumnWidthsDp(
            activity.resources.configuration.screenWidthDp,
            epgActive,
            focusedCol,
        )
        val showGroups = widths.groupDp > 0
        groupScroll.visibility = if (showGroups) View.VISIBLE else View.GONE
        groupDivider.visibility = if (showGroups) View.VISIBLE else View.GONE
        if (showGroups) {
            (groupScroll.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                val w = dp(widths.groupDp)
                if (params.width != w) {
                    params.width = w
                    groupScroll.layoutParams = params
                }
            }
        }
        (channelScroll.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            val w = dp(widths.channelDp)
            if (params.width != w) {
                params.width = w
                channelScroll.layoutParams = params
            }
        }
        val chPad = dp(if (isNarrowChannelColumn(widths.channelDp)) NARROW_INNER_COL_PAD_DP else INNER_COL_PAD_DP)
        if (channelContent.paddingLeft != chPad || channelContent.paddingRight != chPad) {
            channelContent.setPadding(chPad, 0, chPad, 0)
        }
        val showEpg = widths.epgDp > 0
        epgColumnHost.visibility = if (showEpg) View.VISIBLE else View.GONE
        if (showEpg) {
            (epgScroll.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                val w = dp(widths.epgDp)
                if (params.width != w) {
                    params.width = w
                    epgScroll.layoutParams = params
                }
            }
            val epgPad = dp(if (isNarrowEpgColumn(widths.epgDp)) NARROW_INNER_COL_PAD_DP else INNER_COL_PAD_DP)
            if (epgContent.paddingLeft != epgPad || epgContent.paddingRight != epgPad) {
                epgContent.setPadding(epgPad, 0, epgPad, 0)
            }
        }
        val panelW = panelWidthPx()
        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            if (params.width != panelW) {
                params.width = panelW
                panel.layoutParams = params
            }
        }
    }

    /**
     * 关闭覆盖层（幂等）：160ms fade 出（减少动画直切）后 GONE 并清焦点/窗口登记；
     * 收尾回调 [onClose]（调用方按错误门决定是否恢复 OSD——抽屉 onClosed 同款）。
     */
    fun hide() {
        if (!showing) return
        showing = false
        focusGen++
        pendingFocusRow = null
        removeCenterListener()
        host.animate().cancel()
        epgRefreshHandler.removeCallbacksAndMessages(null) // B.2：关闭取消挂起的去抖刷新
        if (M3Motion.reducedMotion(activity)) {
            finishHide()
            return
        }
        host.animate()
            .alpha(0f)
            .setDuration(OVERLAY_FADE_MS)
            .setInterpolator(DECELERATE)
            .withEndAction { if (!showing) finishHide() }
            .start()
    }

    /** 关闭收尾（动画结束/减少动画直落）：GONE + 清焦点 + 经 [onClose] 恢复调用方编排。 */
    private fun finishHide() {
        host.visibility = View.GONE
        host.alpha = 1f
        activity.currentFocus?.clearFocus()
        listWindow = IntRange.EMPTY
        groupListWindow = IntRange.EMPTY
        epgListWindow = IntRange.EMPTY
        lastNarrowChannel = null
        lastNarrowEpg = null
        Log.i(TAG, "overlay close")
        onClose()
    }

    /**
     * 打开中重绑数据（当前频道/线路变化或当前分组强制指定时）：保留分组记忆
     * （[currentGroup]=null 时沿用，组消失由模型回落「全部频道」）并按新当前频道重定位
     * 焦点（当前项/首项）；未打开时退化为 [show]。
     */
    fun rebindChannels(
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
        currentGroup: String?,
    ) {
        if (!attached) return
        val current = state
        if (!showing || current == null) {
            show(groups, channels, currentChannelKey, currentGroup)
            return
        }
        epgActive = resolveEpgActive(currentChannelKey)
        state = if (currentGroup == null) {
            LiveChannelOverlayModel.rebindChannels(current, groups, channels, currentChannelKey)
                .copy(epgColumnEnabled = includeEpgColumn && epgActive, epgRows = emptyList(), epgFocus = 0)
        } else {
            LiveChannelOverlayModel.initialState(
                groups = groups,
                channels = channels,
                currentChannelKey = currentChannelKey,
                currentGroup = currentGroup,
                epgColumnEnabled = includeEpgColumn && epgActive,
            )
        }
        applyEpgColumnVisibility()
        focusGen++
        rebuildColumns(state?.channelFocus ?: 0, center = true)
        rebuildEpgColumn(initial = true)
    }

    /**
     * EPG 数据迟到就绪（B.2，[LiveOverlaySurface.rebindEpg]）：打开中按当前焦点频道
     * 重估第三列激活与内容（未打开/未挂载 no-op）。
     */
    override fun rebindEpg() {
        if (!attached || !showing) return
        val s = state ?: return
        if (s.channels.isEmpty()) {
            if (epgActive) {
                epgActive = false
                state = s.copy(epgColumnEnabled = false)
                applyEpgColumnVisibility()
            }
            return
        }
        if (s.channels.getOrNull(s.channelFocus) == null) return
        val stillActive = resolveEpgActive(s.currentChannelKey)
        if (stillActive != epgActive) {
            epgActive = stillActive
            state = s.copy(epgColumnEnabled = includeEpgColumn && epgActive)
            applyEpgColumnVisibility()
        }
        rebuildEpgColumn(initial = true)
    }

    /** 挂载到播放器宿主（`PlayerActivity.buildViews` 一次；插在末子 clockView 之前）。 */
    fun attach(root: ViewGroup) {
        if (attached) return
        ensureBuilt()
        val insertAt = (root.childCount - 1).coerceAtLeast(0)
        root.addView(host, insertAt)
        attached = true
    }

    /** Activity onDestroy 清理：停动画/撤监听/清行登记（视图树随 Activity 销毁）。 */
    fun release() {
        if (!attached) return
        showing = false
        focusGen++
        pendingFocusRow = null
        removeCenterListener()
        host.animate().cancel()
        epgRefreshHandler.removeCallbacksAndMessages(null)
        groupRowViews.clear()
        channelRowViews.clear()
        epgRowViews.clear()
        lastNarrowChannel = null
        lastNarrowEpg = null
        state = null
    }

    // ------------------------------------------------------------ 键位（D7 覆盖层键位表）

    /**
     * 覆盖层键位（spec D7；`PlayerActivity` LIVE 分派/`LiveModePack.onLiveKeySurface`
     * 覆盖层打开时全量委托本方法）：UP/DOWN 焦点移动、LEFT/RIGHT 切列（端点停留）、
     * OK=选中、BACK=关闭、MENU/INFO=关闭并 [onMenuKey]、`MEDIA_*` 忽略；其余键不吞
     * （返回 false 交还系统——音量等）。
     */
    override fun onKeyDown(keyCode: Int): Boolean {
        if (!showing || state == null) return false
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveFocusWithinColumn(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveFocusWithinColumn(+1)
            KeyEvent.KEYCODE_DPAD_LEFT -> moveColumn(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> moveColumn(+1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> confirmSelection()
            KeyEvent.KEYCODE_BACK -> hide()
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                hide()
                onMenuKey?.invoke()
            }
            // D7：覆盖层内媒体键忽略（吞键不动作）
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> Unit
            else -> return false
        }
        return true
    }

    /** 触摸（spec §3.3）：右侧剩余 scrim/空白区域关闭（DPAD 不自动关闭、无超时）；面板区域不消费。 */
    fun handleTouch(x: Float, y: Float): Boolean {
        if (!showing || !attached) return false
        if (x > panelWidthPx()) {
            hide()
            return true
        }
        return false
    }

    /** UP/DOWN：列内焦点移动（端点钳止）；仅窗口平移时重建行树，否则复用行 View 换焦+居中。 */
    private fun moveFocusWithinColumn(dir: Int) {
        val s = state ?: return
        val next = LiveChannelOverlayModel.moveFocus(s, dir)
        state = next
        when (next.column) {
            LiveChannelOverlayModel.Column.GROUPS -> refocusAfterMove(
                next, next.groupFocus, groupRowViews, next.groups.size, groupListWindow, GROUP_VIEWPORT_ROWS,
                setWindow = { groupListWindow = it },
                rebuild = { rebuildColumns(next.groupFocus, center = true) },
            )
            LiveChannelOverlayModel.Column.CHANNELS -> {
                refocusAfterMove(
                    next, next.channelFocus, channelRowViews, next.channels.size, listWindow, LiveListWindow.MAX_ROWS,
                    setWindow = { listWindow = it },
                    rebuild = { rebuildColumns(next.channelFocus, center = true) },
                )
                // B.2（spec §3.3）：聚焦频道变化 → EPG 列 100ms 去抖刷新
                scheduleEpgRefresh()
            }
            LiveChannelOverlayModel.Column.EPG -> refocusAfterMove(
                next, next.epgFocus, epgRowViews, next.epgRows.size, epgListWindow, LiveListWindow.MAX_ROWS,
                setWindow = { epgListWindow = it },
                rebuild = { rebuildEpgRowViews(center = true) },
            )
        }
    }

    /**
     * 焦点移动后的窗口平移/复用落焦（分组/频道/EPG 三列同构）：窗口未变 → 复用行 View
     * 换焦+居中；平移 → [rebuild] 重建行树（列各自的重build路径）。
     */
    private fun refocusAfterMove(
        next: LiveChannelOverlayModel.OverlayState,
        focus: Int,
        views: MutableMap<Int, View>,
        total: Int,
        currentWindow: IntRange,
        maxRows: Int,
        setWindow: (IntRange) -> Unit,
        rebuild: () -> Unit,
    ) {
        val newWindow = LiveListWindow.visibleIndices(focus, total, maxRows)
        val windowChanged = newWindow != currentWindow
        if (windowChanged) {
            setWindow(newWindow)
            rebuild()
            return
        }
        val row = views[focus]
        if (row != null) {
            row.requestFocus()
            centerRowOn(row, columnScrollOf(next.column))
        } else {
            rebuild()
        }
    }

    /** LEFT/RIGHT：切列（端点停留=吞键无动作；EPG 列仅 [includeEpgColumn] 且激活，MVP-B）。 */
    private fun moveColumn(dir: Int) {
        val s = state ?: return
        // B.2：EPG 列无焦点行（聚焦频道无节目）→ 频道列右端点停留（spec §3.3 端点不回绕）。
        if (dir > 0 && s.column == LiveChannelOverlayModel.Column.CHANNELS &&
            s.epgColumnEnabled && !s.epgRows.any { !it.isDateHeader && it.program != null }
        ) {
            return
        }
        val next = LiveChannelOverlayModel.moveColumn(s, dir)
        if (next.column == s.column) return
        state = next
        val screenWidthDp = activity.resources.configuration.screenWidthDp
        if (epgActive && isUltraNarrow(screenWidthDp)) {
            applyEpgColumnVisibility()
        }
        val widthsAfter = visibleColumnWidthsDp(screenWidthDp, epgActive, next.column)
        val narrowChannelAfter = isNarrowChannelColumn(widthsAfter.channelDp)
        val actualEpgDp = if (widthsAfter.epgDp > 0) widthsAfter.epgDp else effectiveEpgColumnDp()
        val narrowEpgAfter = isNarrowEpgColumn(actualEpgDp)
        val channelNarrowChanged = lastNarrowChannel != null && lastNarrowChannel != narrowChannelAfter
        val epgNarrowChanged = epgActive && lastNarrowEpg != null && lastNarrowEpg != narrowEpgAfter
        var epgRebuilt = false
        var channelsRebuilt = false
        when (next.column) {
            LiveChannelOverlayModel.Column.EPG -> {
                if (epgNarrowChanged) {
                    rebuildEpgRowViews(center = true)
                    epgRebuilt = true
                } else {
                    refocusAfterMove(
                        next, next.epgFocus, epgRowViews, next.epgRows.size, epgListWindow, LiveListWindow.MAX_ROWS,
                        setWindow = { epgListWindow = it },
                        rebuild = {
                            rebuildEpgRowViews(center = true)
                            epgRebuilt = true
                        },
                    )
                }
                if (channelNarrowChanged) rebuildChannelRowViews()
            }
            LiveChannelOverlayModel.Column.GROUPS -> {
                refocusAfterMove(
                    next, next.groupFocus, groupRowViews, next.groups.size, groupListWindow, GROUP_VIEWPORT_ROWS,
                    setWindow = { groupListWindow = it },
                    rebuild = {
                        rebuildColumns(next.groupFocus, center = true)
                        channelsRebuilt = true
                    },
                )
                if (channelNarrowChanged && !channelsRebuilt) rebuildChannelRowViews()
                if (epgNarrowChanged && !epgRebuilt) rebuildEpgRowViews(center = false)
            }
            LiveChannelOverlayModel.Column.CHANNELS -> {
                if (channelNarrowChanged) {
                    rebuildColumns(next.channelFocus, center = true)
                    channelsRebuilt = true
                } else {
                    refocusAfterMove(
                        next, next.channelFocus, channelRowViews, next.channels.size, listWindow, LiveListWindow.MAX_ROWS,
                        setWindow = { listWindow = it },
                        rebuild = {
                            rebuildColumns(next.channelFocus, center = true)
                            channelsRebuilt = true
                        },
                    )
                }
                if (epgNarrowChanged && !epgRebuilt) rebuildEpgRowViews(center = false)
            }
        }
    }

    /**
     * OK=选中（spec D7）：分组列切组（覆盖层保留、焦点进频道列当前项/首项）；频道列换台
     * 并关闭；EPG 列三态（B.2，[LiveEpgListModel.okAction] 单一映射源）——可回看 →
     * 关闭 + [onSelectCatchup]；已结束不可回看 → toast「该节目不支持回看」（覆盖层保留）；
     * 当前/未来 → 静默忽略（覆盖层保留）。
     */
    private fun confirmSelection() {
        val s = state ?: return
        when (s.column) {
            LiveChannelOverlayModel.Column.GROUPS -> {
                val next = LiveChannelOverlayModel.selectGroup(s, s.groupFocus)
                if (next === s) return // 非法下标：覆盖层保留原状
                state = next
                rebuildColumns(next.channelFocus, center = true)
                scheduleEpgRefresh()
            }
            LiveChannelOverlayModel.Column.CHANNELS -> {
                val channel = s.channels.getOrNull(s.channelFocus) ?: return
                hide()
                onSelectChannel(channel.key)
            }
            LiveChannelOverlayModel.Column.EPG -> {
                val channel = s.channels.getOrNull(s.channelFocus) ?: return
                val row = s.epgRows.getOrNull(s.epgFocus) ?: return
                when (LiveEpgListModel.okAction(row)) {
                    LiveEpgListModel.EpgOkAction.SELECT_CATCHUP -> {
                        val program = row.program ?: return
                        hide()
                        onSelectCatchup?.invoke(channel.key, program)
                    }
                    LiveEpgListModel.EpgOkAction.CATCHUP_UNAVAILABLE -> toastCatchupUnavailable()
                    LiveEpgListModel.EpgOkAction.IGNORE -> Unit
                }
            }
        }
    }

    /** 三态第二态提示（spec §3.3 逐字，文案=既有 live_error_no_catchup「该节目不支持回看」）。 */
    private fun toastCatchupUnavailable() {
        android.widget.Toast.makeText(
            activity,
            activity.getString(R.string.live_error_no_catchup),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /** 聚焦频道变化 → EPG 列刷新去抖（100ms 内多次移动只刷最后一次；≤100ms 契约）。 */
    private fun scheduleEpgRefresh() {
        if (!epgActive) return
        epgRefreshToken += 1
        val token = epgRefreshToken
        epgRefreshHandler.removeCallbacksAndMessages(null)
        epgRefreshHandler.postDelayed({
            if (token != epgRefreshToken || !showing) return@postDelayed
            rebuildEpgColumn(initial = false)
        }, EPG_REFRESH_DELAY_MS)
    }

    /**
     * EPG 列内容重建（B.2，spec §3.3）：焦点频道 → [epgProvider] 数据 →
     * [LiveEpgListModel.refreshForChannel]（多日行集 + 默认聚焦当前/下一/最后）→ 行树。
     * [initial]=show/rebind/迟到数据重估路径；不夺焦（焦点仍在频道列时只刷内容）。
     */
    private fun rebuildEpgColumn(initial: Boolean) {
        val s = state ?: return
        if (!epgActive) return
        val channel = s.channels.getOrNull(s.channelFocus)
        val data = channel?.let { epgProvider?.invoke(it.key) }
        epgNowMs = System.currentTimeMillis()
        val list = LiveEpgListModel.refreshForChannel(
            programs = data?.programs ?: emptyList(),
            nowMs = epgNowMs,
            catchupDays = data?.catchupDays ?: 0,
            catchupSourceAvailable = data?.catchupSourceAvailable ?: false,
            timeZone = java.util.TimeZone.getDefault(),
            dateLabels = epgDateLabels,
        )
        state = LiveChannelOverlayModel.updateEpg(s, list.rows, list.focusIndex)
        // 复审 M-2：空 if 死块删除——「不夺焦」语义由 rebuildEpgRowViews 的
        // `s.column == EPG` 落焦门实现（焦点在频道列时仅刷内容）。
        rebuildEpgRowViews(center = false, focusIndex = list.focusIndex)
    }

    /** 计算 EPG 列显示时的实际宽度（dp）；即使当前超窄视口隐藏了 EPG 列，也用于预估窄列态。 */
    private fun effectiveEpgColumnDp(): Int = visibleColumnWidthsDp(
        activity.resources.configuration.screenWidthDp,
        epgActive,
        LiveChannelOverlayModel.Column.EPG,
    ).epgDp

    /**
     * EPG 行树重建（窗口化 + 复用键对账；数据已在 [state.epgRows]）：[focusIndex]=落焦
     * 目标（null=沿用 state.epgFocus）；仅 [state.column]==EPG 时请求焦点并居中（频道列
     * 焦点不被夺）。[center]=窗口平移/切列进入时居中。
     */
    private fun rebuildEpgRowViews(center: Boolean, focusIndex: Int? = null) {
        val s = state ?: return
        val widths = visibleColumnWidthsDp(
            activity.resources.configuration.screenWidthDp,
            epgActive,
            s.column,
        )
        val actualEpgDp = if (widths.epgDp > 0) widths.epgDp else effectiveEpgColumnDp()
        val narrowEpg = isNarrowEpgColumn(actualEpgDp)
        lastNarrowEpg = narrowEpg
        val range = LiveChannelOverlayModel.visibleEpgIndices(s)
        epgListWindow = range
        val newViews = LinkedHashMap<Int, View>()
        for (idx in range) {
            val rowModel = s.epgRows[idx]
            var row = epgRowViews[idx]
            val key = epgRowKey(rowModel, narrowEpg)
            if (row == null || row.tag != key) {
                row = buildEpgRow(rowModel, narrow = narrowEpg)
                row.tag = key
            }
            newViews[idx] = row
        }
        epgEmpty.visibility = if (s.epgRows.any { !it.isDateHeader && it.program != null }) View.GONE else View.VISIBLE
        reconcileRows(epgContent, epgRowViews, newViews, leading = listOf(epgEmpty))
        if (s.column == LiveChannelOverlayModel.Column.EPG) {
            val target = epgRowViews[(focusIndex ?: s.epgFocus).coerceAtLeast(0)] ?: return
            pendingFocusRow = target
            pendingFocusCenter = center
            focusPendingTarget()
        }
    }

    /** EPG 行复用键（内容+三态+高亮+窄列态未变原样复用，A4.2 复审 ③ 同款）。 */
    private fun epgRowKey(row: LiveEpgListModel.EpgRow, narrow: Boolean): String {
        if (row.isDateHeader) return "H|${row.dateLabel}|$narrow"
        val p = row.program ?: return "P|empty|$narrow"
        return "P|${LiveEpgListModel.timeLabel(p)}|${p.title}|${row.canCatchup}|${row.isCurrent}|${row.isPast}|$narrow"
    }

    // ------------------------------------------------------------ 行树构建（窗口化）

    /** 重建两列行树（≤ 窗口行数）并落焦 [focusTargetIndex] 所在列目标行（[center] 时滚动居中）。 */
    private fun rebuildColumns(focusTargetIndex: Int, center: Boolean) {
        val s = state ?: return
        focusGen++
        removeCenterListener()
        pendingFocusRow = null

        // 分组列（行高 54dp 同频道列；当前分组 4dp accent 左条）。
        // A4.2 复审 ①：窗口化到视口（焦点 ±20 行）而非 200 上限全量——11k 源 121 组
        // 全量行构建曾是开盖主导成本（`overlay open took=` 口径内）。
        val gRange = LiveChannelOverlayModel.visibleGroupIndices(s, maxRows = GROUP_VIEWPORT_ROWS)
        groupListWindow = gRange
        val newGroupViews = LinkedHashMap<Int, View>()
        for (idx in gRange) {
            val rowModel = s.groups[idx]
            val selected = idx == s.groupFocus
            // 复用键=A4.2 复审 ③：内容+选中态未变的行原样复用（二次打开快路径零重挂）。
            val key = "${rowModel.name}|${rowModel.count}|$selected"
            var row = groupRowViews[idx]
            if (row == null || row.tag != key) {
                row = buildGroupRow(rowModel, idx, selected)
                row.tag = key
            }
            newGroupViews[idx] = row
        }
        reconcileRows(groupContent, groupRowViews, newGroupViews)

        // 频道列（轻量行，仅窗口内构建；>1 线徽标经资源格式注入）
        rebuildChannelRowViews()

        // 落焦（post 布局后；代数守卫防关闭后迟到 post）。
        // B.2：EPG 列持焦时不经本路径落焦（频道/分组行不得抢焦）——EPG 行树由
        // [rebuildEpgRowViews] 自落焦。
        val target = when (s.column) {
            LiveChannelOverlayModel.Column.GROUPS ->
                groupRowViews[focusTargetIndex.coerceAtLeast(0)] ?: groupRowViews[s.groupFocus]
            LiveChannelOverlayModel.Column.CHANNELS ->
                channelRowViews[focusTargetIndex.coerceAtLeast(0)] ?: channelRowViews[s.channelFocus]
            LiveChannelOverlayModel.Column.EPG -> null
        }
        if (target != null) {
            pendingFocusRow = target
            pendingFocusCenter = center
            focusPendingTarget()
        } else if (s.column == LiveChannelOverlayModel.Column.EPG) {
            // EPG 列持焦 + 行树（数据/窗口）可能因频道列重建而过期：同步重建并落焦。
            rebuildEpgRowViews(center = center)
        }
    }

    /** 仅重建频道列行树（供切列宽度跨窄阈值时更新行紧凑态，不抢他列焦点）。 */
    private fun rebuildChannelRowViews() {
        val s = state ?: return
        val channelWidths = visibleColumnWidthsDp(
            activity.resources.configuration.screenWidthDp,
            epgActive,
            s.column,
        )
        val narrowChannel = isNarrowChannelColumn(channelWidths.channelDp)
        lastNarrowChannel = narrowChannel
        val cRange = LiveChannelOverlayModel.visibleChannelIndices(s)
        listWindow = cRange
        val newChannelViews = LinkedHashMap<Int, View>()
        val badgeFormat: (Int) -> String = { n -> activity.getString(R.string.live_overlay_line_badge, n) }
        for (rowModel in LiveChannelOverlayModel.channelRows(s, badgeFormat)) {
            val key = "${rowModel.title}|${rowModel.lineBadge}|${rowModel.isCurrent}|$narrowChannel"
            var row = channelRowViews[rowModel.index]
            if (row == null || row.tag != key) {
                row = buildChannelRow(rowModel, narrow = narrowChannel)
                row.tag = key
            }
            newChannelViews[rowModel.index] = row
        }
        // 空态行是 channelContent 首 child（唯一实例）：visibility 每轮刷新、随对账重挂。
        channelEmpty.visibility = if (s.channels.isEmpty()) View.VISIBLE else View.GONE
        reconcileRows(channelContent, channelRowViews, newChannelViews, leading = listOf(channelEmpty))
    }

    /**
     * 行视图对账（A4.2 复审 ③ rebind 复用）：内容未变的行原样留在树中；子序列与目标
     * 完全一致（同内容二次打开快路径）时零操作，否则整体重挂（窗口平移/内容变化路径）。
     * [leading]=频道列空态行等恒居首的非索引子 View。
     */
    private fun reconcileRows(
        content: LinearLayout,
        current: MutableMap<Int, View>,
        target: LinkedHashMap<Int, View>,
        leading: List<View> = emptyList(),
    ) {
        val desired = leading + target.values.toList()
        val unchanged = content.childCount == desired.size &&
            desired.indices.all { content.getChildAt(it) === desired[it] }
        if (!unchanged) {
            content.removeAllViews()
            // addView(v) 保留行自带的 LayoutParams（rowContainer 54dp 行高/空态行参数）。
            for (v in desired) content.addView(v)
        }
        current.clear()
        current.putAll(target)
    }

    /** 布局后落焦（PlayerDrawer.focusDrawerTarget 同款代数守卫；[pendingFocusCenter] 时居中滚动）。 */
    private fun focusPendingTarget() {
        val target = pendingFocusRow ?: return
        val gen = focusGen
        val scroll = columnScrollOf(
            state?.column ?: LiveChannelOverlayModel.Column.CHANNELS,
        )
        scroll.post {
            if (!showing || gen != focusGen) return@post
            if (target.parent == null) return@post
            target.requestFocus()
            if (pendingFocusCenter) centerRowOn(target, scroll)
            pendingFocusRow = null
        }
    }

    /** 把目标行滚到 ScrollView 视口中央（PlayerDrawer.centerScrollOn 紧凑版：布局未就绪挂一次性监听重试）。 */
    private fun centerRowOn(target: View, scroll: ScrollView) {
        removeCenterListener()
        val gen = focusGen
        fun tryCenter(): Boolean {
            if (!showing || gen != focusGen) return true
            val viewportH = scroll.height
            val rowH = target.height
            if (viewportH > 0 && rowH > 0) {
                val y = (target.top - (viewportH - rowH) / 2).coerceAtLeast(0)
                scroll.smoothScrollTo(0, y)
                return true
            }
            return false
        }
        scroll.post {
            if (tryCenter()) return@post
            if (!showing || gen != focusGen) return@post
            val vto = scroll.viewTreeObserver
            if (vto.isAlive) {
                val listener = ViewTreeObserver.OnGlobalLayoutListener {
                    if (tryCenter()) removeCenterListener()
                }
                centerListener = listener
                centerListenerScroll = scroll // M-1（复审）：成对记录，移除不假设宿主列
                vto.addOnGlobalLayoutListener(listener)
            }
        }
    }

    private fun removeCenterListener() {
        val listener = centerListener ?: return
        val scroll = centerListenerScroll
        centerListener = null
        centerListenerScroll = null
        if (scroll != null) {
            val vto = scroll.viewTreeObserver
            if (vto.isAlive) vto.removeOnGlobalLayoutListener(listener)
        }
    }

    private fun columnScrollOf(column: LiveChannelOverlayModel.Column): ScrollView = when (column) {
        LiveChannelOverlayModel.Column.GROUPS -> groupScroll
        LiveChannelOverlayModel.Column.EPG -> epgScroll
        else -> channelScroll
    }

    // ------------------------------------------------------------ 行样式（沿 M12 抽屉行同族常量）

    /** 分组行：`分组名 + 频道数`，当前分组 `4dp m3_accent` 左条；行高 54dp、焦点环同抽屉行族。 */
    private fun buildGroupRow(row: LiveChannelMenuModel.GroupRow, index: Int, selected: Boolean): View {
        // 合成「全部频道」组显示走资源标签（spec §10.2 文案入 strings.xml；匹配仍用模型保留名）
        val label = if (row.name == LiveChannelMenuModel.ALL_GROUP) {
            activity.getString(R.string.live_overlay_group_all)
        } else {
            row.name
        }
        val name = TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
            text = label
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val count = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            text = row.count.toString()
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
        }
        return rowContainer(selected).apply {
            contentRow(name, count, currentText = null)
            setOnClickListener { onGroupClicked(index) }
        }
    }

    /** 频道行：`[频道号] 频道名` + 「N 线」徽标 + 当前频道左条与 `● 当前`（窄屏收紧为 `●` 避免标题截断）。 */
    private fun buildChannelRow(row: LiveChannelOverlayModel.ChannelRow, narrow: Boolean): View {
        val currentText = if (row.isCurrent) {
            currentBadgeText(activity.getString(R.string.m3_player_panel_current), narrow)
        } else {
            null
        }
        val lineBadgeText = row.lineBadge?.let { compactLineBadge(it, narrow) }
        return rowContainer(selected = row.isCurrent).apply {
            contentRow(
                label = TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
                    text = row.title
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                badge = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
                    text = lineBadgeText
                    setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                    visibility = if (lineBadgeText != null) View.VISIBLE else View.GONE
                },
                currentText = currentText,
                padHDp = if (narrow) NARROW_ROW_PAD_H_DP else ROW_PAD_H_DP,
                gapDp = if (narrow) NARROW_TRAILING_GAP_DP else TRAILING_GAP_DP,
            )
            setOnClickListener { onChannelClicked(row.index) }
        }
    }

    /**
     * EPG 行（B.2，spec §3.3「每项含时间/标题/进度/是否可回看『回看』小标」）：
     * - 日期分隔行（[LiveEpgListModel.EpgRow.isDateHeader]）：Caption 式**不可聚焦**信息行
     *   （焦点移动由模型自动跳过）；
     * - 节目行：行一 `HH:mm` + 标题（已结束不可回看灰显 tertiary）+ 可回看「回看」accent 小标；
     *   当前节目=当前项三件套（accent 左条+surface_2 底，同频道列口径）+ 行二只读进度细条
     *   （3dp ProgressBar，click-through 非焦点）；触屏点击=置列状态后走 [confirmSelection]
     *   三态分派（与遥控 OK 同路）。
     */
    private fun buildEpgRow(row: LiveEpgListModel.EpgRow, narrow: Boolean): View {
        val padH = dp(if (narrow) NARROW_ROW_PAD_H_DP else ROW_PAD_H_DP)
        val gap = dp(if (narrow) NARROW_TRAILING_GAP_DP else TRAILING_GAP_DP)
        if (row.isDateHeader) {
            return TextView(activity, null, 0, R.style.M3Text_Caption).apply {
                text = row.dateLabel.orEmpty()
                setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                letterSpacing = SECTION_LETTER_SPACING
                setPadding(padH, dp(EPG_HEADER_PAD_V_DP), padH, dp(EPG_HEADER_PAD_V_DP))
                // spec §3.3「日期分隔行不可聚焦」：双通道关焦（isFocusable=false 且不 clickable）
                isFocusable = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        val program = row.program ?: return View(activity)
        val endedUnavailable = row.isPast && !row.canCatchup
        val titleColor = ContextCompat.getColor(
            activity,
            if (endedUnavailable) R.color.player_text_tertiary else R.color.m3_text_primary,
        )
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            if (row.isCurrent) {
                setPadding(padH, dp(EPG_CURRENT_PAD_TOP_DP), padH, dp(EPG_CURRENT_PAD_BOTTOM_DP))
            } else {
                setPadding(padH, 0, padH, 0)
            }
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
                    text = LiveEpgListModel.timeLabel(program)
                    setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                addView(TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
                    text = program.title
                    setTextColor(titleColor)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = gap
                })
                if (row.canCatchup) {
                    val badgeStyle = if (narrow) R.style.M3Text_Caption else R.style.M3Text_BodyS2
                    addView(TextView(activity, null, 0, badgeStyle).apply {
                        text = activity.getString(R.string.live_epg_catchup_badge)
                        setTextColor(ContextCompat.getColor(activity, R.color.player_accent_readable))
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = gap })
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            if (row.isCurrent) {
                addView(ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(EPG_PROGRESS_BAR_HEIGHT_DP),
                    ).apply { topMargin = dp(EPG_PROGRESS_BAR_GAP_DP) }
                    progressTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(activity, R.color.m3_accent),
                    )
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(
                        ContextCompat.getColor(activity, R.color.m3_divider),
                    )
                    max = EPG_PROGRESS_BAR_MAX
                    progress = (LiveHudModel.programProgress(program, epgNowMs) * EPG_PROGRESS_BAR_MAX).toInt()
                    isFocusable = false
                    isClickable = false
                })
            }
        }
        return rowContainer(selected = row.isCurrent, wrapHeight = row.isCurrent).apply {
            addView(content, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (row.isCurrent) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            isFocusable = true
            isClickable = true
            setOnClickListener { onEpgRowClicked(row) }
        }
    }

    /** 触屏点击 EPG 行（I-2 两步语义同款）：置列状态=EPG 列再提交，保证三态分派方向。 */
    private fun onEpgRowClicked(row: LiveEpgListModel.EpgRow) {
        val s = state ?: return
        val idx = s.epgRows.indexOf(row)
        if (idx >= 0) {
            state = s.copy(column = LiveChannelOverlayModel.Column.EPG, epgFocus = idx)
        }
        confirmSelection()
    }

    /**
     * 行容器（54dp、可聚焦、StateListDrawable 焦点换装——焦点=3dp accent 描边 inset 2dp +
     * m3_surface_2 底，[selected]=当前项常态 m3_surface_2 底；左缘 4dp accent 条上下 inset
     * 8dp——几何与 [io.easebeam.app.ui.player.PlayerDrawer.panelRow] 同族，§10.2 沿用口径）。
     */
    private fun rowContainer(selected: Boolean, wrapHeight: Boolean = false): FrameLayout = FrameLayout(activity).apply {
        val minRowH = activity.resources.getDimensionPixelSize(R.dimen.m3_panel_row_height)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (wrapHeight) ViewGroup.LayoutParams.WRAP_CONTENT else minRowH,
        )
        if (wrapHeight) minimumHeight = minRowH
        background = rowBackground(selected)
        isFocusable = true
        isClickable = true
        addView(View(activity).apply {
            isDuplicateParentStateEnabled = true // 泳道复制行状态收 state_focused（抽屉行同款）
            background = rowBarBackground(selected)
        }, FrameLayout.LayoutParams(
            activity.resources.getDimensionPixelSize(R.dimen.m3_row_bar),
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START,
        ).apply {
            topMargin = dp(ROW_BAR_INSET_DP)
            bottomMargin = dp(ROW_BAR_INSET_DP)
        })
    }

    /** 行内容（标签 weight=1 + 徽标 + 可选当前标；水平居中、行内水平内距 [padHDp]）。 */
    private fun FrameLayout.contentRow(
        label: TextView,
        badge: TextView,
        currentText: String?,
        padHDp: Int = ROW_PAD_H_DP,
        gapDp: Int = TRAILING_GAP_DP,
    ) {
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(padHDp)
            setPadding(padH, 0, padH, 0)
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(badge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(gapDp) })
            if (currentText != null) {
                addView(TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
                    text = currentText
                    setTextColor(ContextCompat.getColor(activity, R.color.player_accent_readable))
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(gapDp) })
            }
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    /** 行底色/焦点环：委托 [PanelRowDrawables.rowBackground]。 */
    private fun rowBackground(selected: Boolean): android.graphics.drawable.StateListDrawable =
        PanelRowDrawables.rowBackground(activity, selected, FOCUS_INSET_DP)

    /** 行左缘 accent 条：委托 [PanelRowDrawables.rowBarBackground]。 */
    private fun rowBarBackground(selected: Boolean): android.graphics.drawable.StateListDrawable =
        PanelRowDrawables.rowBarBackground(activity, selected, ROW_BAR_RADIUS_DP)

    // ------------------------------------------------------------ 交互回调

    private fun onGroupClicked(index: Int) {
        val s = state ?: return
        // I-2（复审）：先置列状态=分组列再提交——confirmSelection 按 state.column 分派，
        // 缺列状态会把分组行点击误派到「换台并关闭」。
        state = LiveChannelOverlayModel.focusGroup(s, index)
        confirmSelection() // 分组列 OK 语义（触屏点击与遥控 OK 同路）
    }

    private fun onChannelClicked(index: Int) {
        val s = state ?: return
        // I-2（复审）：对称——频道行点击置列状态=频道列，保证分派到「换台并关闭」。
        state = LiveChannelOverlayModel.focusChannel(s, index)
        confirmSelection()
    }

    // ------------------------------------------------------------ 视图树构建

    private fun ensureBuilt() {
        if (::host.isInitialized) return
        val title = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            text = activity.getString(R.string.live_overlay_title)
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            letterSpacing = SECTION_LETTER_SPACING
            setPadding(dp(EDGE_MARGIN_DP), dp(TITLE_PAD_TOP_DP), dp(INNER_COL_PAD_DP), dp(TITLE_PAD_BOTTOM_DP))
        }
        groupContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // QA-3 WB-14/BB-02：48dp overscan 仅施加在面板外侧左缘，内侧列间用紧凑 10dp gutter
            setPadding(dp(EDGE_MARGIN_DP), 0, dp(INNER_COL_PAD_DP), 0)
        }
        groupScroll = ScrollView(activity).apply {
            isFocusable = false // 滚动容器不截焦（行是焦点载体，抽屉同款）
            isFocusableInTouchMode = false
            addView(groupContent, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        channelContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // 内侧列：两侧仅 10dp 内边距（不再重复叠加 48dp overscan 挤断频道名）
            setPadding(dp(INNER_COL_PAD_DP), 0, dp(INNER_COL_PAD_DP), 0)
        }
        channelEmpty = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            text = activity.getString(R.string.live_overlay_empty)
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
            setPadding(dp(ROW_PAD_H_DP), dp(EMPTY_PAD_V_DP), dp(ROW_PAD_H_DP), dp(EMPTY_PAD_V_DP))
            visibility = View.GONE
        }
        channelContent.addView(channelEmpty, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        channelScroll = ScrollView(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            addView(channelContent, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        // B.2 第三列（EPG 列，spec §3.3「宽 340dp，仅 MVP-B 且当前频道有 EPG 数据时显示」）：
        // 视图一次构建常驻（visibility 承载显隐，GONE=MVP-A 两列布局零差异）。
        epgContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(INNER_COL_PAD_DP), 0, dp(INNER_COL_PAD_DP), 0)
        }
        epgEmpty = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            text = activity.getString(R.string.live_epg_empty)
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
            setPadding(dp(ROW_PAD_H_DP), dp(EMPTY_PAD_V_DP), dp(ROW_PAD_H_DP), dp(EMPTY_PAD_V_DP))
            visibility = View.GONE
            isFocusable = false
        }
        epgContent.addView(epgEmpty, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        epgScroll = ScrollView(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            addView(epgContent, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val divider = View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.m3_divider))
        }
        groupDivider = divider
        val epgDivider = View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.m3_divider))
        }
        epgColumnHost = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE // 初始两列（MVP-A 布局）；show() 按 epgActive 显隐
            addView(epgDivider, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(epgScroll, LinearLayout.LayoutParams(dp(EPG_COLUMN_WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val columns = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(groupScroll, LinearLayout.LayoutParams(dp(GROUP_COLUMN_WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(divider, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(channelScroll, LinearLayout.LayoutParams(dp(CHANNEL_COLUMN_WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(epgColumnHost, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        val hint = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            // 覆盖层键位提示（QA-3：`上下 选择 · 左右 切列 · 确认 切换 · 返回 关闭`）
            // （键帽经 CastKeycaps/既有键名资源注入格式参数，本文件不拼键帽字面量）
            text = activity.getString(
                R.string.live_overlay_hint,
                activity.getString(R.string.live_key_updown),
                activity.getString(R.string.m3_player_key_lr),
                io.easebeam.app.ui.cast.CastKeycaps.KEY_CAP_OK,
                activity.getString(R.string.m3_key_name_back),
            )
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            letterSpacing = 0f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(EDGE_MARGIN_DP), dp(HINT_PAD_TOP_DP), dp(INNER_COL_PAD_DP), dp(EDGE_MARGIN_DP))
        }
        panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // ux T5b（spec §3.3.1 直播覆盖层面板行）：player_surface_80（α0xCC）；
            // 行焦点态底色 m3_surface_2 不透明保持（rowFill 零触碰，D4 锚点）
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.player_surface_80))
            }
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            elevation = dp(PANEL_ELEVATION_DP.toFloat())
            addView(title, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addView(columns, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ))
            addView(hint, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val scrim = View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(SCRIM.START.argb(), SCRIM.END.argb()),
            )
            isFocusable = false
            isClickable = false
        }
        host = FrameLayout(activity).apply {
            isFocusable = false // 承载层不可聚焦（焦点只在覆盖层行间移动）
            // 高于 statusPill(6dp) 的 elevation（API 21+ 按 z=elevation+translationZ 排序，
            // 单靠 bringToFront 无法压过带 elevation 的提示球），与 PlayerDrawer(8dp) 对齐。
            elevation = dp(OVERLAY_ELEVATION_DP).toFloat()
            visibility = View.GONE
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(scrim)
            addView(panel, FrameLayout.LayoutParams(
                dp(GROUP_COLUMN_WIDTH_DP + CHANNEL_COLUMN_WIDTH_DP + DIVIDER_WIDTH_DP),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ))
            // 触摸空白/scrim 关闭（spec §3.3；面板区域不消费）
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) handleTouch(event.x, event.y) else false
            }
        }
    }

    /**
     * 面板总宽（px）：按 [columnWidthsDp] 响应式计算（窄屏如 720p@d320 下三列同步钳宽，
     * 避免溢出右缘；[handleTouch] scrim 边界与 [applyEpgColumnVisibility] 同源）。
     */
    private fun panelWidthPx(): Int {
        val widths = visibleColumnWidthsDp(
            activity.resources.configuration.screenWidthDp,
            epgActive,
            state?.column ?: LiveChannelOverlayModel.Column.CHANNELS,
        )
        val visibleCount = (if (widths.groupDp > 0) 1 else 0) +
            (if (widths.channelDp > 0) 1 else 0) +
            (if (widths.epgDp > 0) 1 else 0)
        val dividers = (visibleCount - 1).coerceAtLeast(0)
        val totalDp = widths.groupDp + widths.channelDp + widths.epgDp + dividers * DIVIDER_WIDTH_DP
        return dp(totalDp)
    }

    private fun dp(v: Int): Int = M3Dim.dp(activity, v)

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    private fun SCRIM.argb(): Int = Color.argb(alpha, 0, 0, 0)

    /** scrim 渐变端点（ux T5b spec §3.3.1：起点 α0xCC 80% 黑 / 终点 α0x80 50% 黑）。 */
    private enum class SCRIM(val alpha: Int) {
        START(LIVE_SCRIM_START_ALPHA), // 0.80 * 255
        END(LIVE_SCRIM_END_ALPHA), // 0.50 * 255
    }

    internal data class ColumnWidths(val groupDp: Int, val channelDp: Int, val epgDp: Int)

    internal companion object {
        /** 沿用 PlayerActivity 日志 tag（tools/live_tv_series.py 以 `PlayerActivity:*` 过滤）。 */
        private const val TAG = "PlayerActivity"

        /** 打开/关闭 fade 时长（spec §3.3「打开/关闭 160ms fade」；减少动画直切）。 */
        const val OVERLAY_FADE_MS = 160L

        /** 列宽/分隔（基准宽：分组列 216dp、频道列 340dp、EPG 列 340dp[MVP-B]、列间 1dp）。 */
        const val GROUP_COLUMN_WIDTH_DP = 256 // 留足「全部频道 11476」等 5 位数计数宽度（iptv-org 回归）
        private const val OVERLAY_ELEVATION_DP = 8
        const val CHANNEL_COLUMN_WIDTH_DP = 340
        const val EPG_COLUMN_WIDTH_DP = 340
        const val DIVIDER_WIDTH_DP = 1
        const val INNER_COL_PAD_DP = 10
        private const val NARROW_CHANNEL_DP = 280
        private const val NARROW_EPG_DP = 260
        private const val NARROW_INNER_COL_PAD_DP = 4
        private const val NARROW_ROW_PAD_H_DP = 6
        private const val NARROW_TRAILING_GAP_DP = 6
        private const val MIN_GROUP_COL_DP = 176
        private const val ULTRA_NARROW_GROUP_REF_DP = 216 // 超窄屏 <700dp 保持原比例，避免挤压频道列
        private const val MIN_GROUP_COL_EPG_DP = 180
        private const val MIN_SCRIM_DP = 16
        internal const val ULTRA_NARROW_WIDTH_DP = 700
        internal const val ULTRA_NARROW_MIN_SCRIM_DP = 64

        /** 超窄视口判定（<700dp，如 720p@d320 640dp、竖屏 540dp）：改为双列切换并保 ≥64dp scrim。 */
        internal fun isUltraNarrow(screenWidthDp: Int): Boolean = screenWidthDp < ULTRA_NARROW_WIDTH_DP

        /** 窄频道列判定（如 720p@d320 三列下 channelDp=226 < 280；1080p 恒 340 不命中）。 */
        internal fun isNarrowChannelColumn(channelDp: Int): Boolean = channelDp < NARROW_CHANNEL_DP

        /** 窄 EPG 列判定（<260dp 时收紧内距/间距与「回看」徽标，给节目标题留出宽度）。 */
        internal fun isNarrowEpgColumn(epgDp: Int): Boolean = epgDp in 1 until NARROW_EPG_DP

        /**
         * 实际可见列宽计算（UI-07）：
         * - 宽屏 ≥700dp（如 1080p@320 960dp / 1080p@240 1280dp）：沿用 [columnWidthsDp] 三列布局；
         * - 超窄屏 <700dp（如 720p@320 640dp / 竖屏 540dp）：最多同时显示两列（聚焦 EPG 时切为
         *   `channels + epg`，否则 `groups + channels`），恒保留 ≥64dp 右侧 scrim。
         */
        internal fun visibleColumnWidthsDp(
            screenWidthDp: Int,
            epgActive: Boolean,
            focusedColumn: LiveChannelOverlayModel.Column,
        ): ColumnWidths {
            if (!isUltraNarrow(screenWidthDp)) {
                return columnWidthsDp(screenWidthDp, epgActive)
            }
            val maxPanel = (screenWidthDp - ULTRA_NARROW_MIN_SCRIM_DP).coerceAtLeast(320)
            if (epgActive && focusedColumn == LiveChannelOverlayModel.Column.EPG) {
                val avail = (maxPanel - DIVIDER_WIDTH_DP).coerceAtLeast(280)
                val c = (avail * 54 / 100).coerceIn(160, CHANNEL_COLUMN_WIDTH_DP)
                val e = (avail - c).coerceAtLeast(120)
                return ColumnWidths(0, c, e)
            }
            val baseTotal = GROUP_COLUMN_WIDTH_DP + DIVIDER_WIDTH_DP + CHANNEL_COLUMN_WIDTH_DP
            if (baseTotal <= maxPanel) {
                return ColumnWidths(GROUP_COLUMN_WIDTH_DP, CHANNEL_COLUMN_WIDTH_DP, 0)
            }
            val avail = (maxPanel - DIVIDER_WIDTH_DP).coerceAtLeast(280)
            val g = (avail * ULTRA_NARROW_GROUP_REF_DP / (ULTRA_NARROW_GROUP_REF_DP + CHANNEL_COLUMN_WIDTH_DP))
                .coerceIn(MIN_GROUP_COL_DP, ULTRA_NARROW_GROUP_REF_DP)
            val c = (avail - g).coerceAtLeast(120)
            return ColumnWidths(g, c, 0)
        }

        /** 窄列下精简当前态角标为圆点（保留青色指示符 `●`，释放标题宽度）。 */
        internal fun currentBadgeText(raw: String, narrow: Boolean): String =
            if (narrow) raw.substringBefore(' ').ifEmpty { raw } else raw

        /** 窄列下移除线路徽标内空格（`2 线` → `2线`），释放额外宽度给频道名。 */
        internal fun compactLineBadge(raw: String, narrow: Boolean): String =
            if (narrow) raw.replace(" ", "") else raw

        /** 响应式列宽计算（窄屏如 720p@d320 640dp 下按比例收窄，保证三列全在屏内）。 */
        internal fun columnWidthsDp(screenWidthDp: Int, epgActive: Boolean): ColumnWidths {
            if (!epgActive) {
                val total = GROUP_COLUMN_WIDTH_DP + DIVIDER_WIDTH_DP + CHANNEL_COLUMN_WIDTH_DP
                if (total <= screenWidthDp) {
                    return ColumnWidths(GROUP_COLUMN_WIDTH_DP, CHANNEL_COLUMN_WIDTH_DP, 0)
                }
                val avail = (screenWidthDp.coerceAtLeast(320) - DIVIDER_WIDTH_DP)
                val g = (avail * GROUP_COLUMN_WIDTH_DP / (GROUP_COLUMN_WIDTH_DP + CHANNEL_COLUMN_WIDTH_DP))
                    .coerceAtLeast(MIN_GROUP_COL_DP)
                return ColumnWidths(g, (avail - g).coerceAtLeast(120), 0)
            }
            val total = GROUP_COLUMN_WIDTH_DP + DIVIDER_WIDTH_DP +
                CHANNEL_COLUMN_WIDTH_DP + DIVIDER_WIDTH_DP + EPG_COLUMN_WIDTH_DP
            val minScrim = if (screenWidthDp >= 600) MIN_SCRIM_DP else 0
            val maxPanel = screenWidthDp - minScrim
            if (total <= maxPanel) {
                return ColumnWidths(GROUP_COLUMN_WIDTH_DP, CHANNEL_COLUMN_WIDTH_DP, EPG_COLUMN_WIDTH_DP)
            }
            val avail = (maxPanel.coerceAtLeast(480) - 2 * DIVIDER_WIDTH_DP)
            val g = (avail * 30 / 100).coerceIn(MIN_GROUP_COL_EPG_DP, GROUP_COLUMN_WIDTH_DP)
            val rem = (avail - g).coerceAtLeast(240)
            val c = rem * 52 / 100
            val e = (rem - c).coerceAtLeast(120)
            return ColumnWidths(g, c, e)
        }

        /** B.2：聚焦频道变化 → EPG 列刷新去抖上限（spec §3.3「延迟 ≤100ms 刷新」）。 */
        const val EPG_REFRESH_DELAY_MS = 100L

        /** EPG 日期分隔行纵向内距 / 当前节目上下呼吸内距与进度细条（3dp 高、6dp 上距、万刻度）。 */
        const val EPG_HEADER_PAD_V_DP = 10
        const val EPG_CURRENT_PAD_TOP_DP = 8
        const val EPG_CURRENT_PAD_BOTTOM_DP = 10
        const val EPG_PROGRESS_BAR_HEIGHT_DP = 3
        const val EPG_PROGRESS_BAR_GAP_DP = 6
        const val EPG_PROGRESS_BAR_MAX = 10_000

        /**
         * 分组列窗口行数（A4.2 复审 ①，焦点 ±20 行）：11k 源 121 组全量行构建曾是
         * `overlay open took=` 口径内主导成本——窗口化到视口后行构建 ~121→≤41。
         * 频道列窗口仍沿 [LiveListWindow.MAX_ROWS]（≤200 全量，spec §5 硬契约不变）。
         */
        const val GROUP_VIEWPORT_ROWS = 41

        /** overscan（spec §3.3「内容守 48dp overscan」；沿 PlayerActivity.EDGE_MARGIN 同语义源=FormFactors.TV_OVERSCAN_DP，T2 参数化入口，观感不变）。 */
        const val EDGE_MARGIN_DP = io.easebeam.app.ui.FormFactors.TV_OVERSCAN_DP

        /** 面板标题/提示行纵向节奏（标题 顶 48dp overscan（I-3 复审，spec §3.3）/底 12；提示行 顶 12、底 48 overscan）。 */
        const val TITLE_PAD_TOP_DP = 48
        const val TITLE_PAD_BOTTOM_DP = 12
        const val HINT_PAD_TOP_DP = 12

        /** 行内水平内距/右缘标间距/左缘条 inset/圆角/焦点描边内缩（PlayerDrawer 同族常量）。 */
        const val ROW_PAD_H_DP = 10
        const val TRAILING_GAP_DP = 10
        const val ROW_BAR_INSET_DP = 8
        const val ROW_BAR_RADIUS_DP = PanelRowDrawables.ROW_BAR_RADIUS_DP
        const val FOCUS_INSET_DP = PanelRowDrawables.FOCUS_INSET_DP

        /** 空态行纵向内距。 */
        const val EMPTY_PAD_V_DP = 16

        /** 面板投影（PlayerDrawer 同值 8dp）。 */
        const val PANEL_ELEVATION_DP = 8

        /** 分区标字距（spec §4.4「字距 .06em」，抽屉同族）。 */
        const val SECTION_LETTER_SPACING = 0.06f

        /** 唤隐插值器（decelerate，进程级单例）。 */
        private val DECELERATE = DecelerateInterpolator()
    }
}

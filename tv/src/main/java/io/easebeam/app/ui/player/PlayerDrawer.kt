package io.easebeam.app.ui.player

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.media3.ui.PlayerView
import io.easebeam.app.PlayerActivity
import io.easebeam.app.R
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.PanelRowDrawables
import io.easebeam.app.ui.drawerWidthPx

/**
 * 播放页左侧抽屉共享外壳（阶段 0，spec D3 / §2.3；M12 §4.7 VOD 视觉/时序逐字保留）。
 *
 * 职责：抽屉容器本体（`drawerHost`/`drawer` 宽=FormFactors 固定 340dp（clamp ≤屏宽−72dp，
 * spec §3.2.2）、贴左 `Gravity.START`、
 * `48dp` overscan、右侧 1dp 分隔+elevation 8dp）与 header/ScrollView/
 * 底部提示行；行样式 helper（[sectionTitle]/[infoLine]/[panelRow]/[playlistEntryRow]）；`open` 滑入
 * 220ms / `closeDrawer` 滑出 160ms decelerate（减少动画直切）、`withEndAction` 守卫
 * 幂等；焦点锁/落焦/居中滚动（[PlaylistDock] 窗口策略在调用方，本类只负责行树与焦点）。
 *
 * 状态所有权：`panelOpen` 与落焦/居中 post 代数由本类持有；模式内容（VOD 播放列表 +
 * 字幕/音轨分区、LIVE 分区）由调用方经 `buildRows`/`rebuildRows` 回调填充
 * [contentView]。关闭收尾后经构造注入的 `onClosed` 回调恢复 OSD（调用方判定错误门）。
 *
 * 迁移来源均为 `PlayerActivity` 原实现（逐字保留文本/dp/颜色/动画/时序）：
 * `buildDrawer/openDrawer/closeDrawer/finishCloseDrawer/rebuildPanelRowsAndFocus/
 * focusDrawerTarget/removeDrawerCenterListener/centerScrollOn/updateDrawerHeader/
 * sectionTitle/infoLine/panelRow/panelBarBackground/panelRowBackground/rowFill`。
 */
class PlayerDrawer(
    private val activity: PlayerActivity,
    private val root: PlayerView,
    private val onClosed: () -> Unit,
) {

    /** 抽屉是否打开（原 `PlayerActivity.panelOpen`；供 PlayerChrome.panelOpenProvider 实时读取）。 */
    var panelOpen: Boolean = false
        private set

    // ---- 视图（build() 构建，无 XML layout）----
    private lateinit var host: FrameLayout
    private lateinit var panel: FrameLayout
    private lateinit var header: LinearLayout
    private lateinit var titleTv: TextView
    private lateinit var badgeTv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private var subtitleTv: TextView? = null

    /** 抽屉 header：当前片名（BodyM 单行省略）。 */
    val titleView: TextView get() = titleTv

    /** 抽屉 header：当前倍速小徽标（仅 !compatActive() && speed≠1.0 显示）。 */
    val speedBadge: TextView get() = badgeTv

    /** 抽屉中间滚动区（header 固定顶部 / 底部提示行固定底部）。 */
    val scrollView: ScrollView get() = scroll

    /** 抽屉滚动区内容容器（分区标题 + 行）。 */
    val contentView: LinearLayout get() = content

    /** 抽屉承载层（原 `drawerHost`；供 PlayerBinding.osdLayersProvider 层序使用）。 */
    val hostView: FrameLayout get() = host

    // ---- 焦点/滚动状态 ----
    /** 待落焦行（open/rebuildRows 计算，closeDrawer 置空防悬挂 post）。 */
    private var pendingFocusRow: View? = null
    /** 本次 buildRows 显式指定的落焦覆盖行（播放列表窗口平移用，一次性）。 */
    private var pendingFocusOverride: View? = null
    /** 抽屉内首个可操作行（无播放列表分区时的默认焦点）。 */
    private var firstActionableRow: View? = null
    /** 最后创建且选中的行（等价原 buildPanelRows 的 focusRow，含 audio/subtitle 覆盖序）。 */
    private var lastSelectedRow: View? = null
    /** 当前播放项对应的播放列表行（打开抽屉默认焦点）。 */
    private var playlistCurrentRow: View? = null
    /** 抽屉落焦/居中 post 代数：open/close/销毁递增，旧 post 校验代数后丢弃。 */
    private var focusGen = 0
    /** centerScrollOn 布局未就绪时的一次性全局布局监听（成功/关闭/销毁/分离时移除）。 */
    private var centerListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    // ------------------------------------------------------------ 构建

    /**
     * 构建抽屉视图树并插入宿主 `root`。
     *
     * 必须紧跟 `PlayerChrome.build()` 之后调用：原层序为 `errorView → drawerHost →
     * clockView`，chrome 把 `clockView` 作为 root 最后一个子视图加入，故插到
     * `childCount - 1` 即等价原 `addView(drawerHost, indexOfChild(clockView))`。
     */
    fun build() {
        if (::host.isInitialized) return
        titleTv = TextView(activity, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        badgeTv = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(context, R.color.player_accent_readable))
            // ux T5b（spec §3.3.1 抽屉徽标行）：player_accent_80（α0xCC）
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.player_accent_80))
                cornerRadius = dp(PlayerActivity.SPEED_BADGE_RADIUS_DP).toFloat()
            }
            val padH = dp(8)
            val padV = dp(2)
            setPadding(padH, padV, padH, padV)
            maxLines = 1
            visibility = View.GONE
        }
        header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // overscan 安全区：水平 48dp（960dp×5%），垂直 28dp（540dp×5%=27dp，1080p 首屏
            // 完整容纳字幕容器 + 音轨容器 + 播放列表入口行无裁切）
            setPadding(
                dp(PlayerActivity.EDGE_MARGIN),
                dp(DRAWER_OVERSCAN_V_DP),
                dp(PlayerActivity.EDGE_MARGIN),
                dp(DRAWER_HEADER_PAD_BOTTOM_DP),
            )
            addView(TextView(activity, null, 0, R.style.M3Text_Caption).apply {
                text = activity.getString(R.string.m3_player_drawer_title)
                setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                letterSpacing = PANEL_SECTION_LETTER_SPACING
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(badgeTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(PlayerActivity.SPEED_BADGE_GAP_DP) })
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(DRAWER_TITLE_GAP_DP) })
        }
        content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // overscan 安全区：抽屉内部水平 padding 48dp；底 4dp 给末个圆角容器描边留呼吸空间
            setPadding(dp(PlayerActivity.EDGE_MARGIN), 0, dp(PlayerActivity.EDGE_MARGIN), dp(PANEL_CONTENT_PAD_BOTTOM_DP))
        }
        scroll = ScrollView(activity).apply {
            isFocusable = false // 滚动容器不截焦（行才是焦点载体）
            clipToPadding = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(DRAWER_FADE_EDGE_DP))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
            // 视口从窗口分离时撤掉 pending 的居中全局布局监听（防泄漏/迟到回调）
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    removeDrawerCenterListener()
                }
            })
        }
        val hintLine = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            text = activity.getString(R.string.m3_player_panel_hint)
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            // M12 §4.7：1/3 抽屉宽下提示行必须单行（字距归零 + 文案去斜杠）
            letterSpacing = 0f
            // overscan 安全区：底部提示行水平 48dp + 垂直 28dp（Android TV 5% 垂直安全区）
            setPadding(
                dp(PlayerActivity.EDGE_MARGIN),
                dp(DRAWER_HINT_PAD_TOP_DP),
                dp(PlayerActivity.EDGE_MARGIN),
                dp(DRAWER_OVERSCAN_V_DP),
            )
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(scroll)
            addView(hintLine)
        }
        val divider = View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.m3_divider))
        }
        panel = FrameLayout(activity).apply {
            // ux T5b（spec §3.3.1 抽屉面板行）：player_surface_80（α0xCC）；
            // 焦点行/选中行底色 m3_surface_2 不透明保持（D4 可读性锚点，
            // panelRowBackground/rowFill 零触碰）
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.player_surface_80))
            }
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            elevation = dp(DRAWER_ELEVATION_DP.toFloat())
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(divider, FrameLayout.LayoutParams(
                dp(1),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ))
        }
        host = FrameLayout(activity).apply {
            isFocusable = false // 承载层不可聚焦（焦点只在抽屉行间移动）
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            addView(panel, FrameLayout.LayoutParams(
                drawerWidth(),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ))
        }
        val insertAt = (root.childCount - 1).coerceAtLeast(0)
        root.addView(host, insertAt)
    }

    // ------------------------------------------------------------ header / rows 回调入口

    /**
     * 同步抽屉 header：标题（[titleView]）+ 可选副标题 + 倍速徽标（null=隐藏；仅非
     * compat 且 speed≠1.0 由调用方计算传入）。VOD 副标题恒为 null（视图树与旧实现一致）；
     * 非 null 时在标题行下追加单行 BodyS 副标题。
     *
     * 副标题契约：`subtitle == null` 视为「本次未提供副标题」，保留已存在的非 null 副标题
     * （renderOsd 每 tick 调本方法传 null 时不会把 `open(..., subtitle)` 打开的副标题
     * 清掉）；需要显式清空只在 [open] 新打开时处理。
     */
    fun updateHeader(title: CharSequence, subtitle: CharSequence?, speedBadge: CharSequence?) {
        applyHeader(title, subtitle, speedBadge, clearSubtitleWhenNull = false)
    }

    private fun applyHeader(
        title: CharSequence,
        subtitle: CharSequence?,
        speedBadge: CharSequence?,
        clearSubtitleWhenNull: Boolean,
    ) {
        if (!::titleTv.isInitialized) return
        titleTv.text = title
        if (speedBadge != null) {
            badgeTv.text = speedBadge
            badgeTv.visibility = View.VISIBLE
        } else {
            badgeTv.visibility = View.GONE
        }
        applySubtitle(subtitle, clearWhenNull = clearSubtitleWhenNull)
    }

    private fun applySubtitle(subtitle: CharSequence?, clearWhenNull: Boolean) {
        if (subtitle == null) {
            if (clearWhenNull) subtitleTv?.visibility = View.GONE
            return
        }
        val view = subtitleTv ?: TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(DRAWER_TITLE_GAP_DP) }
            header.addView(this)
            subtitleTv = this
        }
        view.text = subtitle
        view.visibility = View.VISIBLE
    }

    /**
     * 打开抽屉（M12 §4.7）：调用方已完成打开条件守卫/OSD 隐藏；本方法更新 header、
     * 通过 [buildRows] 重建内容、滑入（220ms decelerate；减少动画直切）并 post 落焦
     * （播放列表分区存在→当前播放项并居中滚动；否则首个可操作行）。
     *
     * `subtitle` 为本次打开的参数：null 清除上次打开遗留的副标题视图（仅存在时隐藏；
     * VOD 恒无副标题视图，树不变），非 null 显示/替换；后续 tick 的 [updateHeader]
     * 传 null 不会清除它。
     */
    fun open(
        title: CharSequence,
        subtitle: CharSequence?,
        speedBadge: CharSequence?,
        buildRows: (LinearLayout) -> Unit,
    ) {
        if (panelOpen) return
        focusGen++
        removeDrawerCenterListener()
        panelOpen = true
        resetRowTracking()
        content.removeAllViews()
        applyHeader(title, subtitle, speedBadge, clearSubtitleWhenNull = true)
        buildRows(content)
        // 默认焦点：播放列表当前项优先；否则首个可操作行
        pendingFocusRow = playlistCurrentRow ?: firstActionableRow ?: pendingFocusRow
        host.visibility = View.VISIBLE
        val width = drawerWidth()
        panel.animate().cancel()
        if (M3Motion.reducedMotion(activity)) {
            panel.translationX = 0f
        } else {
            panel.translationX = -width.toFloat()
            panel.animate()
                .translationX(0f)
                .setDuration(DRAWER_OPEN_MS)
                .setInterpolator(DECELERATE)
                .start()
        }
        focusDrawerTarget(centerCurrent = true)
    }

    /**
     * 重建抽屉行并保持落焦（轨道切换/轨变化/列表窗口平移共用；等价原
     * `rebuildPanelRowsAndFocus`）。落焦优先级：显式覆盖行 → 最后选中行 → 播放列表
     * 当前项 → 首个可操作行（与旧 `pendingPlaylistRow ?: focusRow ?: playlistCurrentRow
     * ?: firstActionableRow ?: offRow` 等价）。
     *
     * Header 刷新归属：本方法不刷新 header——调用方在重建前/后自行同步（VOD 经
     * `PlayerActivity.updateDrawerHeader`，`renderOsd` 每 tick 亦保持同步；`open` 则
     * 按自身参数刷新 header）。
     */
    fun rebuildRows(buildRows: (LinearLayout) -> Unit) {
        if (!panelOpen) return
        resetRowTracking()
        content.removeAllViews()
        buildRows(content)
        pendingFocusRow = pendingFocusOverride
            ?: lastSelectedRow
            ?: playlistCurrentRow
            ?: firstActionableRow
        focusDrawerTarget(centerCurrent = false)
    }

    private fun resetRowTracking() {
        pendingFocusOverride = null
        firstActionableRow = null
        lastSelectedRow = null
        playlistCurrentRow = null
    }

    /** buildRows 标记当前播放项对应的播放列表行（打开抽屉默认焦点；一次性 per build）。 */
    fun markPlaylistCurrentRow(row: View?) {
        playlistCurrentRow = row
    }

    /** buildRows 标记本次重建的落焦覆盖行（播放列表窗口平移/子菜单关闭恢复用；优先于选中行）。 */
    fun markPendingFocusRow(row: View?) {
        pendingFocusOverride = row
    }

    /** 将焦点安全恢复到指定行（子面板关闭回主抽屉时调用，带 panelOpen/focusGen 守卫）。 */
    fun restoreFocusToRow(row: View?) {
        val target = row ?: return
        val gen = ++focusGen
        scroll.post {
            if (!panelOpen || gen != focusGen) return@post
            if (target.parent == null) return@post
            target.requestFocus()
        }
    }

    /**
     * 关闭左侧抽屉（M12 §4.7）：入口立即 `panelOpen=false`（幂等：已关/动画中重复
     * 调用 no-op，快速重开由 `!panelOpen` 守卫防旧 endAction 清空）；滑出 160ms
     * decelerate 后 GONE 并清行；无错误时经 [onClosed] 恢复 OSD。减少动画=瞬时显隐。
     */
    fun closeDrawer() {
        if (!panelOpen) return
        Log.i(TAG, "drawer close")
        panelOpen = false
        focusGen++
        removeDrawerCenterListener()
        pendingFocusRow = null
        val width = drawerWidth()
        panel.animate().cancel()
        if (M3Motion.reducedMotion(activity)) {
            finishCloseDrawer()
            return
        }
        panel.animate()
            .translationX(-width.toFloat())
            .setDuration(DRAWER_CLOSE_MS)
            .setInterpolator(DECELERATE)
            .withEndAction { if (!panelOpen) finishCloseDrawer() }
            .start()
    }

    /**
     * 关闭收尾（动画结束/减少动画直落）：GONE + 清行 + 经 [onClosed] 恢复 OSD。
     *
     * 公开契约：可安全直接调用——先置 `panelOpen=false` 再回调 [onClosed]（正常关闭
     * 路径 `closeDrawer` 已先置 false，故行为零变化；直接调用不会留下 `panelOpen=true`
     * 却已通知关闭的矛盾态），并清空全部行/焦点引用（含 [lastSelectedRow]/
     * [pendingFocusOverride]，防已分离视图悬挂）。
     */
    fun finishCloseDrawer() {
        panelOpen = false
        focusGen++
        removeDrawerCenterListener()
        pendingFocusRow = null
        pendingFocusOverride = null
        host.visibility = View.GONE
        content.removeAllViews()
        playlistCurrentRow = null
        firstActionableRow = null
        lastSelectedRow = null
        panel.translationX = -drawerWidth().toFloat()
        onClosed()
    }

    /** Activity onDestroy 清理（等价原 onDestroy 抽屉清理段）：停动画/撤监听/清落焦状态。 */
    fun release() {
        if (!::panel.isInitialized) return
        panelOpen = false
        focusGen++
        removeDrawerCenterListener()
        pendingFocusRow = null
        pendingFocusOverride = null
        playlistCurrentRow = null
        firstActionableRow = null
        lastSelectedRow = null
        panel.animate().cancel()
    }

    // ------------------------------------------------------------ 落焦 / 居中滚动

    /**
     * 抽屉落焦（post 布局后）：`centerCurrent=true` 时再 post 一帧把目标行滚到
     * ScrollView 视口中央（U22：第 89 项打开即居中可见）。`panelOpen` 守卫防关闭后迟到
     * 的 post 重新落焦。
     */
    private fun focusDrawerTarget(centerCurrent: Boolean) {
        val target = pendingFocusRow ?: return
        val gen = focusGen
        scroll.post {
            if (!panelOpen || gen != focusGen) return@post
            if (target.parent == null) return@post
            target.requestFocus()
            if (centerCurrent) centerScrollOn(target)
        }
    }

    /** 移除 centerScrollOn 挂起的一次性全局布局监听（幂等；关闭/销毁/视口分离时调用）。 */
    private fun removeDrawerCenterListener() {
        centerListener?.let { listener ->
            if (::scroll.isInitialized) {
                val vto = scroll.viewTreeObserver
                if (vto.isAlive) vto.removeOnGlobalLayoutListener(listener)
            }
        }
        centerListener = null
    }

    /**
     * 布局完成后再 post 一帧，把目标行滚到 ScrollView 视口中央（U22）。首次布局慢
     * （viewport/row height 尚为 0）时挂一次性 [ViewTreeObserver.OnGlobalLayoutListener]
     * 重试，居中成功/关闭/销毁/视口分离时移除监听（[focusGen] 校验防旧目标迟到滚动）。
     */
    private fun centerScrollOn(target: View) {
        removeDrawerCenterListener()
        val gen = focusGen
        fun tryCenter(): Boolean {
            if (!panelOpen || gen != focusGen) return true
            val viewportH = scroll.height
            val rowH = target.height
            if (viewportH > 0 && rowH > 0) {
                val y = (target.top - (viewportH - rowH) / 2).coerceAtLeast(0)
                scroll.scrollTo(0, y)
                return true
            }
            return false
        }
        scroll.post {
            if (tryCenter()) return@post
            if (!panelOpen || gen != focusGen) return@post
            val vto = scroll.viewTreeObserver
            if (vto.isAlive) {
                val listener = ViewTreeObserver.OnGlobalLayoutListener {
                    if (tryCenter()) removeDrawerCenterListener()
                }
                centerListener = listener
                vto.addOnGlobalLayoutListener(listener)
            }
        }
    }

    // ------------------------------------------------------------ 行样式 helper（原 Activity 实现逐字迁入）

    /**
     * 抽屉分区视觉容器（ux 修复包 T6，spec §3.4.2）：仅提供圆角卡片视觉包裹与内边距，
     * 自身**不可聚焦**（`isFocusable=false`/`isClickable=false`），内部行保持扁平可聚焦，
     * 焦点代数与 `panelRow`/`adjusterRow` 完全一致。
     *
     * 视觉令牌（承接 T5b）：底色取 `player_surface_80` RGB 叠 α0x4D（在深/灰/亮视频帧下
     * 均保持与抽屉面板底色及选中行 `m3_surface_2` 的清晰层级，且全部文字令牌 WCAG ≥ 6.4:1）；
     * 描边取 1dp 浅白发丝线（`0x1FFFFFFF`，亮暗背景皆可辨识），圆角复用 `m3_radius_card`。
     */
    fun sectionContainer(
        topMarginDp: Int = PANEL_CONTAINER_FIRST_TOP_DP,
        bottomMarginDp: Int = PANEL_CONTAINER_GAP_DP,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = false
        isClickable = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(bottomMarginDp)
        }
        setPadding(
            dp(PANEL_CONTAINER_PAD_H_DP),
            dp(PANEL_CONTAINER_PAD_TOP_DP),
            dp(PANEL_CONTAINER_PAD_H_DP),
            dp(PANEL_CONTAINER_PAD_BOTTOM_DP),
        )
        background = GradientDrawable().apply {
            val baseSurface = ContextCompat.getColor(activity, R.color.player_surface_80)
            setColor(ColorUtils.setAlphaComponent(baseSurface, PANEL_CONTAINER_FILL_ALPHA))
            setStroke(dp(PANEL_CONTAINER_STROKE_DP), PANEL_CONTAINER_STROKE_COLOR)
            cornerRadius = activity.resources.getDimensionPixelSize(R.dimen.m3_radius_card).toFloat()
        }
    }

    /** 抽屉分区标题（Caption 14sp player_text_tertiary+字距 .06em）。 */
    fun sectionTitle(
        text: String,
        topPadDp: Int = PANEL_SECTION_PAD_TOP_DP,
        bottomPadDp: Int = PANEL_SECTION_PAD_BOTTOM_DP,
    ): TextView = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
        letterSpacing = PANEL_SECTION_LETTER_SPACING
        val padH = dp(PANEL_ROW_PAD_H_DP)
        setPadding(padH, dp(topPadDp), padH, dp(bottomPadDp))
    }

    /** 非交互信息行（无可用字幕轨等；BodyS 16sp player_text_secondary 高对比辅助文案）。 */
    fun infoLine(
        text: String,
        verticalPadDp: Int = PANEL_INFO_PAD_V_DP,
    ): TextView = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
        val padH = dp(PANEL_ROW_PAD_H_DP)
        setPadding(padH, dp(verticalPadDp), padH, dp(verticalPadDp))
    }

    /**
     * 抽屉行（spec §4.7）：FrameLayout 行容器（行高=m3_panel_row_height 54dp token）+
     * 单行 PanelS 20sp 标签 + 右缘状态标——当前项三件套=左缘 4dp m3_accent 条（m3_row_bar
     * token；条形上下 inset 8dp 圆角 2dp）+行底 m3_surface_2+右缘「● 当前」accent；
     * 可切换项右缘「确认 切换」tertiary。焦点=StateListDrawable 平台状态机换装（3dp accent
     * 描边 inset 2dp + m3_surface_2 底 + 左缘 accent 条）；播放列表/字幕/音轨行共用。
     *
     * 同时登记焦点跟踪：首个创建行=默认可操作行，`selected=true` 行按创建序覆盖
     * “最后选中行”（等价原 buildPanelRows 的 registerActionable/focusRow 语义）。
     *
     * B.2（直播节目单行，additive 缺省参数零回归）：[trailingOverride] 覆盖右缘状态标
     * 文案（如「回看」小标——G6 文案由调用方经 strings.xml 传入）；[dimmed]=已结束不可
     * 回看灰显（标签 tertiary 色）。
     */
    fun panelRow(
        text: String,
        selected: Boolean,
        trailingOverride: String? = null,
        dimmed: Boolean = false,
        onClick: () -> Unit,
    ): View {
        val label = TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
            this.text = text
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            if (dimmed) {
                setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            }
        }
        val trailing = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            this.text = trailingOverride ?: activity.getString(
                if (selected) R.string.m3_player_panel_current else R.string.m3_player_panel_ok_switch,
            )
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (selected || trailingOverride != null) R.color.player_accent_readable else R.color.player_text_tertiary,
                ),
            )
        }
        val row = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.resources.getDimensionPixelSize(R.dimen.m3_panel_row_height),
            )
            background = panelRowBackground(selected)
            isFocusable = true
            isClickable = true
            addView(View(activity).apply {
                // 焦点亦显左缘 accent 条（spec §4.7：焦点态含左侧 accent 条）。
                // 泳道不参与焦点，需复制父行状态才能收到 state_focused（选中态行底/
                // selected normal 分支仍走 accentBar，双态均可见）。
                isDuplicateParentStateEnabled = true
                background = panelBarBackground(selected)
            }, FrameLayout.LayoutParams(
                activity.resources.getDimensionPixelSize(R.dimen.m3_row_bar),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ).apply {
                topMargin = dp(PANEL_BAR_INSET_DP)
                bottomMargin = dp(PANEL_BAR_INSET_DP)
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = dp(PANEL_ROW_PAD_H_DP)
                setPadding(padH, 0, padH, 0)
                addView(label, LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                ))
                addView(trailing, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(PANEL_TRAILING_GAP_DP) })
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            setOnClickListener { onClick() }
        }
        if (firstActionableRow == null) firstActionableRow = row
        if (selected) lastSelectedRow = row
        return row
    }

    /**
     * 抽屉播放列表入口行（ux 修复包 T9，spec §3.4.1 / §3.4.3）：
     * 复用 [panelRow] 焦点环与左缘 accent 条，右缘显示 `countText →`（使用 MiSans
     * 双子集均覆盖的 `→` U+2192，避免缺失字形 ▶），并打标 [R.id.tag_playlist_entry_row]
     * 供宿主判定 OK/RIGHT 弹出二级播放列表子菜单。
     */
    fun playlistEntryRow(
        label: String,
        countText: String,
        onClick: () -> Unit,
    ): View {
        val trailingText = activity.getString(R.string.m3_player_drawer_playlist_entry_trailing, countText)
        return panelRow(
            text = label,
            selected = false,
            trailingOverride = trailingText,
            dimmed = false,
            onClick = onClick,
        ).apply {
            setTag(R.id.tag_playlist_entry_row, true)
        }
    }

    /**
     * 抽屉调节行（ux 修复包 T5，spec §3.4.2 / §3.5.B-C）：外观复用 [panelRow] 焦点环与
     * 左缘 accent 条；右缘显示 `← 值 →`，焦点停留本行时由宿主分派 LEFT/RIGHT 调
     * [onAdjust]`(-1/+1)`，原地更新值文本（[setAdjusterValue]）不触发抽屉重建、焦点零损失。
     */
    fun adjusterRow(
        label: String,
        valueText: String,
        onAdjust: (Int) -> Unit,
    ): View {
        val labelView = TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
            text = label
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val valueView = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            text = activity.getString(R.string.subtitle_adjuster_value, valueText)
            setTextColor(ContextCompat.getColor(activity, R.color.player_accent_readable))
            maxLines = 1
        }
        val row = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.resources.getDimensionPixelSize(R.dimen.m3_panel_row_height),
            )
            background = panelRowBackground(selected = false)
            isFocusable = true
            isClickable = false
            setTag(R.id.tag_adjuster_callback, onAdjust)
            setTag(R.id.tag_adjuster_value_view, valueView)
            addView(View(activity).apply {
                isDuplicateParentStateEnabled = true
                background = panelBarBackground(selected = false)
            }, FrameLayout.LayoutParams(
                activity.resources.getDimensionPixelSize(R.dimen.m3_row_bar),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ).apply {
                topMargin = dp(PANEL_BAR_INSET_DP)
                bottomMargin = dp(PANEL_BAR_INSET_DP)
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = dp(PANEL_ROW_PAD_H_DP)
                setPadding(padH, 0, padH, 0)
                addView(labelView, LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                ))
                addView(valueView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(PANEL_TRAILING_GAP_DP) })
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        if (firstActionableRow == null) firstActionableRow = row
        return row
    }

    /** 行左缘 accent 条：委托 [PanelRowDrawables.rowBarBackground]。 */
    private fun panelBarBackground(selected: Boolean): android.graphics.drawable.StateListDrawable =
        PanelRowDrawables.rowBarBackground(activity, selected, PANEL_BAR_RADIUS_DP)

    /** 面板行底色/焦点环：委托 [PanelRowDrawables.rowBackground]。 */
    private fun panelRowBackground(selected: Boolean): android.graphics.drawable.StateListDrawable =
        PanelRowDrawables.rowBackground(activity, selected, PANEL_FOCUS_INSET_DP)

    // ------------------------------------------------------------ 工具

    /** 抽屉宽度：固定 340dp，clamp ≤屏宽−72dp（spec §3.2.2 直除点修正；计算在 FormFactors 单点）。 */
    private fun drawerWidth(): Int = drawerWidthPx(activity.resources)

    private fun dp(v: Int): Int = M3Dim.dp(activity, v)

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    internal companion object {
        /** 读取调节行回调（非调节行返回 null）。 */
        @Suppress("UNCHECKED_CAST")
        fun adjusterCallbackOf(view: View?): ((Int) -> Unit)? =
            view?.getTag(R.id.tag_adjuster_callback) as? ((Int) -> Unit)

        /** 判断视图是否为播放列表入口行（T9：OK/RIGHT 弹二级子菜单）。 */
        fun isPlaylistEntryRow(view: View?): Boolean =
            view?.getTag(R.id.tag_playlist_entry_row) == true

        /** 原地更新调节行显示值（不重建抽屉、不丢失焦点）。 */
        fun setAdjusterValue(row: View, valueText: String) {
            val valueView = row.getTag(R.id.tag_adjuster_value_view) as? TextView ?: return
            valueView.text = row.context.getString(R.string.subtitle_adjuster_value, valueText)
        }

        /** 沿用原 PlayerActivity 日志 tag（tools/m12_u_series.py 以 `PlayerActivity:*` 过滤）。 */
        private const val TAG = "PlayerActivity"

        /** 抽屉滑入/滑出时长（spec §4.7：220ms/160ms decelerate）。 */
        private const val DRAWER_OPEN_MS = 220L
        private const val DRAWER_CLOSE_MS = 160L

        /** 抽屉右侧 1dp 分隔+8dp 投影（spec §4.7）。 */
        private const val DRAWER_ELEVATION_DP = 8

        /** 垂直安全区（1080p=540dp 的 5% = 27dp；水平维持 48dp；三分区首屏同显且留呼吸余量）。 */
        private const val DRAWER_OVERSCAN_V_DP = 27

        /** header 纵向节奏（水平 48dp overscan、垂直 27dp；标题→片名 2dp、底 4dp）。 */
        private const val DRAWER_HEADER_PAD_BOTTOM_DP = 4
        private const val DRAWER_TITLE_GAP_DP = 2

        /** 底部固定提示行 top padding（bottom=27dp、水平=48dp）。 */
        private const val DRAWER_HINT_PAD_TOP_DP = 4

        /** 抽屉内容底部微留白，防末个圆角卡片底边描边在滚动到底时被裁切。 */
        private const val PANEL_CONTENT_PAD_BOTTOM_DP = 24
        private const val DRAWER_FADE_EDGE_DP = 24

        /** 抽屉行内水平内边距（抽屉内容外已有 48dp overscan，行内收窄为 12dp——行/分区标/信息行共用对齐轴）。 */
        private const val PANEL_ROW_PAD_H_DP = 12

        /** 抽屉分区/信息行纵向节奏（分区标 12/6、信息行 8——1080p 首屏完整容纳字幕轨+调节行且与底栏留白）。 */
        private const val PANEL_SECTION_PAD_TOP_DP = 12
        private const val PANEL_SECTION_PAD_BOTTOM_DP = 6
        private const val PANEL_INFO_PAD_V_DP = 8

        /** 行内右缘状态标与标签间距/左缘条上下 inset 与圆角（12dp、8dp、2dp）。 */
        private const val PANEL_TRAILING_GAP_DP = 12
        private const val PANEL_BAR_INSET_DP = 8
        private const val PANEL_BAR_RADIUS_DP = PanelRowDrawables.ROW_BAR_RADIUS_DP

        /** 焦点描边内缩（outline-offset:-2px → 2dp inset；描边宽=m3_focus_stroke 3dp token）。 */
        private const val PANEL_FOCUS_INSET_DP = PanelRowDrawables.FOCUS_INSET_DP

        /** 分区视觉容器（ux 修复包 T6/T9/T14）内边距/间距/色值常量。 */
        internal const val PANEL_CONTAINER_FIRST_TOP_DP = 2
        internal const val PANEL_CONTAINER_GAP_DP = 6
        internal const val PANEL_CONTAINER_TITLE_TOP_DP = 2
        internal const val PANEL_CONTAINER_TITLE_BOTTOM_DP = 1
        internal const val PANEL_CONTAINER_SUBTITLE_TOP_DP = 2
        internal const val PANEL_CONTAINER_SUBTITLE_BOTTOM_DP = 1
        internal const val PANEL_CONTAINER_INFO_PAD_V_DP = 2
        internal const val PANEL_CONTAINER_FILL_ALPHA = 0x4D
        internal const val PANEL_CONTAINER_STROKE_COLOR = 0x1FFFFFFF
        private const val PANEL_CONTAINER_PAD_H_DP = 4
        private const val PANEL_CONTAINER_PAD_TOP_DP = 3
        private const val PANEL_CONTAINER_PAD_BOTTOM_DP = 3
        private const val PANEL_CONTAINER_STROKE_DP = 1

        /** 分区标字距（spec §4.4「字距 .06em」——Caption 档叠加 letterSpacing）。 */
        private const val PANEL_SECTION_LETTER_SPACING = 0.06f

        /** 唤隐插值器（decelerate；进程级单例复用；抽屉动画与 PlayerChrome 各自复用同型实例）。 */
        private val DECELERATE = DecelerateInterpolator()
    }
}

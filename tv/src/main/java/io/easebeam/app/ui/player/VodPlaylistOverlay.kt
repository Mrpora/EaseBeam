package io.easebeam.app.ui.player

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.text.TextUtils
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
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.ui.DRAWER_MIN_VISIBLE_DP
import io.easebeam.app.ui.DRAWER_WIDTH_DP
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.PanelRowDrawables
import io.easebeam.app.ui.browse.QueueItem
import io.easebeam.app.ui.drawerWidthDp
import io.easebeam.app.ui.drawerWidthPx

/**
 * VOD 播放列表二级子菜单覆盖层（ux 修复包 T9，spec §3.4.3）。
 *
 * 复用 [LiveChannelOverlay] 范本：独立不可聚焦 host + 右侧半透明渐变 scrim +
 * 完整吞键表 + 焦点锁 `clearFocus()` + 原样复用 [PlaylistDock] 窗口化策略
 * （`MAX_ROWS=200` / `SHIFT_EDGE=20`，不修改 `PlaylistDock.kt`）。
 *
 * - 位置：紧贴主抽屉右侧（`marginStart = drawerWidthPx`），宽 `340dp`（窄屏安全夹紧，
 *   保留右侧 ≥72dp 可视余量）；
 * - 视觉：严格消费 T5b 令牌（`player_surface_80` / `player_text_secondary` /
 *   `player_text_tertiary` / `player_accent_readable`，焦点/当前行底色保持不透明
 *   `m3_surface_2`，圆角 `m3_radius_card`，3dp `m3_accent` 内缩 2dp 焦点环 + 左缘
 *   4dp `m3_accent` 指示条）；
 * - 键位：`UP`/`DOWN` 窗口内移焦（距边 ≤20 行自动平移）；`OK`/`ENTER` 选中切播并
 *   关闭双层面；`LEFT`/`BACK` 仅关闭本子面板并回调 [onClosed]（宿主恢复入口行焦点
 *   与脏轨补偿重建）；`MENU`/`INFO` 关闭本子面板并回调 [onCloseBoth]；`RIGHT`/媒体键吞掉；
 * - 层序：[attach] 插入 `root` 末子（clockView）之前，保证位于 `drawerHost` 之上、
 *   `clockView` 之下。
 */
class VodPlaylistOverlay(
    private val activity: Activity,
    private val onPick: (QueueItem) -> Unit,
    private val onClosed: () -> Unit,
    private val onCloseBoth: () -> Unit = {},
) {

    private var attached = false
    private var showing = false
    private var items: List<QueueItem> = emptyList()
    private var currentUri: String = ""
    private var currentIndex: Int = 0
    internal var focusIndex: Int = 0
        private set
    internal var windowRange: IntRange = IntRange.EMPTY
        private set

    private lateinit var host: FrameLayout
    internal lateinit var panelView: LinearLayout
        private set
    private lateinit var headerTv: TextView
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout

    /** 当前可见窗口内行 View（下标→行 View；窗口平移时对账复用）。 */
    private val rowViews = LinkedHashMap<Int, View>()

    private var focusGen = 0
    private var centerListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** 承载层（供 `PlayerBinding.osdLayersProvider` 层序保持使用）。 */
    val hostView: FrameLayout get() = host

    /** 是否正在显示。 */
    fun isShowing(): Boolean = showing

    /** 挂载到播放器宿主（插在末子 clockView 之前，位于 drawerHost 之上）。 */
    fun attach(root: ViewGroup) {
        if (attached) return
        ensureBuilt()
        val insertAt = (root.childCount - 1).coerceAtLeast(0)
        root.addView(host, insertAt)
        attached = true
    }

    /** 打开二级播放列表子面板（空列表不开启）。 */
    fun show(items: List<QueueItem>, currentUri: String) {
        if (!attached || items.isEmpty()) return
        val startMs = SystemClock.elapsedRealtime()
        this.items = items
        this.currentUri = currentUri
        currentIndex = items.indexOfFirst { it.uri == currentUri }.coerceAtLeast(0)
        focusIndex = currentIndex
        val start = PlaylistDock.windowStart(currentIndex, items.size, PlaylistDock.MAX_ROWS)
        windowRange = if (items.size <= PlaylistDock.MAX_ROWS) {
            0 until items.size
        } else {
            start until (start + PlaylistDock.MAX_ROWS)
        }
        showing = true
        focusGen++
        removeCenterListener()
        updatePanelGeometry()
        updateHeader()
        activity.currentFocus?.clearFocus()
        host.animate().cancel()
        host.visibility = View.VISIBLE
        if (M3Motion.reducedMotion(activity)) {
            host.alpha = 1f
        } else {
            host.alpha = 0f
            host.animate()
                .alpha(1f)
                .setDuration(OVERLAY_FADE_MS)
                .setInterpolator(DECELERATE)
                .start()
        }
        rebuildRows(center = true)
        Log.i(
            TAG,
            "playlist overlay open: total=${items.size} current=${currentIndex + 1} " +
                "window=${windowRange.first}..${windowRange.last} " +
                "took=${SystemClock.elapsedRealtime() - startMs}ms",
        )
    }

    /**
     * 关闭二级子面板（幂等）。
     * [notifyClosed]=true（BACK/LEFT/scrim 触摸）时回调 [onClosed] 返回主抽屉；
     * [notifyClosed]=false（OK 选中/MENU 关双层/宿主强制关闭）时静默收尾不夺焦。
     */
    fun close(notifyClosed: Boolean = true) {
        if (!showing) return
        showing = false
        focusGen++
        removeCenterListener()
        host.animate().cancel()
        if (M3Motion.reducedMotion(activity)) {
            finishClose(notifyClosed)
            return
        }
        host.animate()
            .alpha(0f)
            .setDuration(OVERLAY_FADE_MS)
            .setInterpolator(DECELERATE)
            .withEndAction {
                if (!showing) finishClose(notifyClosed)
            }
            .start()
    }

    /** 无参 close()：满足计划接口签名，默认返回主抽屉并回调 [onClosed]。 */
    fun close() = close(notifyClosed = true)

    private fun finishClose(notifyClosed: Boolean) {
        host.visibility = View.GONE
        host.alpha = 1f
        activity.currentFocus?.clearFocus()
        rowViews.clear()
        content.removeAllViews()
        windowRange = IntRange.EMPTY
        Log.i(TAG, "playlist overlay close: notifyClosed=$notifyClosed")
        if (notifyClosed) onClosed()
    }

    /** Activity onDestroy/抢占清理：停动画、撤监听、清引用（不触发 [onClosed]）。 */
    fun release() {
        if (!attached) return
        showing = false
        focusGen++
        removeCenterListener()
        host.animate().cancel()
        rowViews.clear()
        if (::content.isInitialized) content.removeAllViews()
        items = emptyList()
        windowRange = IntRange.EMPTY
    }

    /** 当前窗口实际渲染的行 View 数（单测断言 ≤ PlaylistDock.MAX_ROWS）。 */
    internal fun renderedRowCount(): Int = if (::content.isInitialized) content.childCount else 0

    // ------------------------------------------------------------ 键位 / 触摸

    /** 子面板打开时的完整键位表（spec §3.4.3）。 */
    fun onKeyDown(keyCode: Int): Boolean {
        if (!showing || items.isEmpty()) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                moveFocus(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                moveFocus(+1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                pickFocused()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BACK -> {
                close(notifyClosed = true)
                true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                close(notifyClosed = false)
                onCloseBoth()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            -> true
            else -> false
        }
    }

    private fun handleTouch(x: Float): Boolean {
        if (!showing || !attached) return false
        val geom = currentGeometry()
        val rightEdge = dp(geom.marginStartDp + geom.widthDp)
        if (x > rightEdge) {
            close(notifyClosed = true)
            return true
        }
        return false
    }

    private fun moveFocus(delta: Int) {
        val total = items.size
        if (total <= 0) return
        val next = (focusIndex + delta).coerceIn(0, total - 1)
        if (next == focusIndex) return
        focusIndex = next
        val shiftedStart = PlaylistDock.shiftWindowOnFocus(windowRange.first, focusIndex, total)
        if (shiftedStart != null) {
            windowRange = shiftedStart until (shiftedStart + PlaylistDock.MAX_ROWS)
            rebuildRows(center = true)
            return
        }
        val target = rowViews[focusIndex]
        if (target != null) {
            target.requestFocus()
            centerRowOn(target)
        } else {
            rebuildRows(center = true)
        }
    }

    private fun pickFocused() {
        val item = items.getOrNull(focusIndex) ?: return
        close(notifyClosed = false)
        onPick(item)
    }

    // ------------------------------------------------------------ 视图构建与渲染

    private fun updateHeader() {
        headerTv.text = activity.getString(
            R.string.m3_player_drawer_playlist,
            PlaylistDock.label(currentIndex, items.size),
        )
    }

    private fun updatePanelGeometry() {
        val geom = currentGeometry()
        val marginStart = dp(geom.marginStartDp)
        val panelW = dp(geom.widthDp)
        (panelView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != panelW || lp.marginStart != marginStart) {
                lp.width = panelW
                lp.marginStart = marginStart
                panelView.layoutParams = lp
            }
        }
    }

    private fun rebuildRows(center: Boolean) {
        focusGen++
        removeCenterListener()
        val panelDp = currentGeometry().widthDp
        val narrow = isNarrowPanel(panelDp)
        val desired = LinkedHashMap<Int, View>()
        for (idx in windowRange) {
            val item = items.getOrNull(idx) ?: continue
            val selected = idx == currentIndex
            val key = "${item.uri}|${item.title}|$selected|$narrow"
            var row = rowViews[idx]
            if (row == null || row.tag != key) {
                row = buildItemRow(item, idx, selected, panelDp)
                row.tag = key
            }
            desired[idx] = row
        }
        val desiredList = desired.values.toList()
        val unchanged = content.childCount == desiredList.size &&
            desiredList.indices.all { content.getChildAt(it) === desiredList[it] }
        if (!unchanged) {
            content.removeAllViews()
            for (v in desiredList) content.addView(v)
        }
        rowViews.clear()
        rowViews.putAll(desired)

        val target = rowViews[focusIndex] ?: return
        val gen = focusGen
        scroll.post {
            if (!showing || gen != focusGen) return@post
            if (target.parent == null) return@post
            target.requestFocus()
            if (center) centerRowOn(target)
        }
    }

    private fun centerRowOn(target: View) {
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
                vto.addOnGlobalLayoutListener(listener)
            }
        }
    }

    private fun removeCenterListener() {
        val listener = centerListener ?: return
        centerListener = null
        if (::scroll.isInitialized) {
            val vto = scroll.viewTreeObserver
            if (vto.isAlive) vto.removeOnGlobalLayoutListener(listener)
        }
    }

    private fun buildItemRow(item: QueueItem, index: Int, selected: Boolean, panelDp: Int): View {
        val label = TextView(activity, null, 0, R.style.M3Text_PanelS).apply {
            text = item.title
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val trailing = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            text = activity.getString(
                if (selected) R.string.m3_player_panel_current else R.string.m3_player_panel_ok_switch,
            )
            setTextColor(
                ContextCompat.getColor(
                    activity,
                    if (selected) R.color.player_accent_readable else R.color.player_text_tertiary,
                ),
            )
        }
        return FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.resources.getDimensionPixelSize(R.dimen.m3_panel_row_height),
            )
            background = rowBackground(selected)
            isFocusable = true
            isClickable = true
            addView(View(activity).apply {
                isDuplicateParentStateEnabled = true
                background = rowBarBackground(selected)
            }, FrameLayout.LayoutParams(
                activity.resources.getDimensionPixelSize(R.dimen.m3_row_bar),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ).apply {
                topMargin = dp(ROW_BAR_INSET_DP)
                bottomMargin = dp(ROW_BAR_INSET_DP)
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = dp(rowPadHDp(panelDp))
                setPadding(padH, 0, padH, 0)
                addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(trailing, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(trailingGapDp(panelDp)) })
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            setOnClickListener {
                focusIndex = index
                pickFocused()
            }
        }
    }

    private fun rowBackground(selected: Boolean): StateListDrawable =
        PanelRowDrawables.rowBackground(activity, selected, FOCUS_INSET_DP)

    private fun rowBarBackground(selected: Boolean): StateListDrawable =
        PanelRowDrawables.rowBarBackground(activity, selected, ROW_BAR_RADIUS_DP)

    private fun ensureBuilt() {
        if (::host.isInitialized) return
        headerTv = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            letterSpacing = SECTION_LETTER_SPACING
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                dp(PANEL_INNER_PAD_H_DP),
                dp(FormFactors.TV_OVERSCAN_DP),
                dp(PANEL_INNER_PAD_H_DP),
                dp(HEADER_PAD_BOTTOM_DP),
            )
        }
        content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(PANEL_INNER_PAD_H_DP), 0, dp(PANEL_INNER_PAD_H_DP), 0)
        }
        scroll = ScrollView(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            addView(content, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    removeCenterListener()
                }
            })
        }
        val hint = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            text = activity.getString(R.string.m3_player_playlist_overlay_hint)
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            letterSpacing = 0f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                dp(PANEL_INNER_PAD_H_DP),
                dp(HINT_PAD_TOP_DP),
                dp(PANEL_INNER_PAD_H_DP),
                dp(FormFactors.TV_OVERSCAN_DP),
            )
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(headerTv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ))
            addView(hint, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val rightDivider = View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.m3_divider))
        }
        val panelBody = FrameLayout(activity).apply {
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(rightDivider, FrameLayout.LayoutParams(
                dp(1),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ))
        }
        panelView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.player_surface_80))
            }
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            elevation = dp(PANEL_ELEVATION_DP.toFloat())
            addView(panelBody, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
        val scrim = View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.argb(SCRIM_START_ALPHA, 0, 0, 0),
                    Color.argb(SCRIM_END_ALPHA, 0, 0, 0),
                ),
            )
            isFocusable = false
            isClickable = false
        }
        host = FrameLayout(activity).apply {
            isFocusable = false
            visibility = View.GONE
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(scrim)
            val initGeom = currentGeometry()
            addView(panelView, FrameLayout.LayoutParams(
                dp(initGeom.widthDp),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ).apply {
                marginStart = dp(initGeom.marginStartDp)
            })
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) handleTouch(event.x) else false
            }
        }
    }

    private fun currentGeometry(): PanelGeometry {
        val screenDp = activity.resources.configuration.screenWidthDp
        return panelGeometryDp(screenDp, drawerWidthDp(screenDp))
    }

    /** 当前屏宽下子面板是否滑过并替换主抽屉（UI-16：<840dp 为 true）。 */
    internal fun replacesDrawerNow(): Boolean = currentGeometry().replacesDrawer

    private fun dp(v: Int): Int = M3Dim.dp(activity, v)

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    internal companion object {
        private const val TAG = "PlayerActivity"

        internal data class PanelGeometry(
            val marginStartDp: Int,
            val widthDp: Int,
            val replacesDrawer: Boolean,
        )

        const val PANEL_WIDTH_DP = DRAWER_WIDTH_DP
        const val OVERLAY_STACK_BREAKPOINT_DP = 840
        const val OVERLAY_FADE_MS = 160L
        const val SCRIM_START_ALPHA = 0xCC
        const val SCRIM_END_ALPHA = 0x80

        private const val PANEL_INNER_PAD_H_DP = 24
        private const val HEADER_PAD_BOTTOM_DP = 12
        private const val HINT_PAD_TOP_DP = 12
        private const val NARROW_PANEL_DP = 280
        private const val ROW_PAD_H_DP = 12
        private const val NARROW_ROW_PAD_H_DP = 8
        private const val TRAILING_GAP_DP = 12
        private const val NARROW_TRAILING_GAP_DP = 8
        private const val ROW_BAR_INSET_DP = 8
        private const val ROW_BAR_RADIUS_DP = PanelRowDrawables.ROW_BAR_RADIUS_DP
        private const val FOCUS_INSET_DP = PanelRowDrawables.FOCUS_INSET_DP
        private const val PANEL_ELEVATION_DP = 8
        private const val SECTION_LETTER_SPACING = 0.06f

        private val DECELERATE = DecelerateInterpolator()

        /** 子面板宽度 dp（并排模式）：固定 340dp，窄屏 clamp ≤ 屏宽 − 抽屉宽 − 72dp 可视余量。 */
        fun panelWidthDp(screenWidthDp: Int, drawerWidthDp: Int): Int =
            PANEL_WIDTH_DP.coerceAtMost((screenWidthDp - drawerWidthDp - DRAWER_MIN_VISIBLE_DP).coerceAtLeast(120))

        /**
         * 子面板定位几何（UI-16）：
         * - 宽屏 ≥840dp（如 1080p@320 960dp / 1080p@240 1280dp）：紧贴主抽屉右侧并排显示；
         * - 窄屏 <840dp（如 720p@320 640dp / 竖屏 540dp）：滑过替换主抽屉贴左缘显示，保持完整可读宽。
         */
        internal fun panelGeometryDp(screenWidthDp: Int, drawerWidthDp: Int): PanelGeometry =
            if (screenWidthDp < OVERLAY_STACK_BREAKPOINT_DP) {
                PanelGeometry(
                    marginStartDp = 0,
                    widthDp = drawerWidthDp.coerceAtLeast(120),
                    replacesDrawer = true,
                )
            } else {
                PanelGeometry(
                    marginStartDp = drawerWidthDp,
                    widthDp = panelWidthDp(screenWidthDp, drawerWidthDp),
                    replacesDrawer = false,
                )
            }

        internal fun isNarrowPanel(panelWidthDp: Int): Boolean = panelWidthDp < NARROW_PANEL_DP

        internal fun rowPadHDp(panelWidthDp: Int): Int =
            if (isNarrowPanel(panelWidthDp)) NARROW_ROW_PAD_H_DP else ROW_PAD_H_DP

        internal fun trailingGapDp(panelWidthDp: Int): Int =
            if (isNarrowPanel(panelWidthDp)) NARROW_TRAILING_GAP_DP else TRAILING_GAP_DP
    }
}

package io.easebeam.app.ui

import android.animation.TimeInterpolator
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.annotation.DimenRes
import androidx.core.content.ContextCompat
import io.easebeam.app.R

/**
 * 卡片型焦点组件（spec §3.2 全局焦点三件套之一型）：accent 描边 + scale 1.06 + 非焦点邻居压暗 .55，
 * 120ms FastOutSlowIn（时长/插值/倍数全走 [M3FocusMath] 定稿值与 Task 2 token）。
 *
 * 用法（W2-W4 页面 task 消费）：
 * ```kotlin
 * cardView.applyM3CardFocus(pageRootFrame) // container=承载描边层的祖先容器
 * ```
 *
 * 实现与契约：
 * - 描边层=编程式 [GradientDrawable]（stroke 3dp m3_accent / 透明填充；圆角默认 13dp，
 *   pill 形目标经 [applyM3CardFocus] 的 cornerRadiusPx 覆写），挂 `container.overlay`
 *   （ViewOverlay，API 18+，minSdk 21 安全）——不进布局流、盖于同级内容之上；聚焦 add /
 *   失焦 remove（=可见性语义切换；spec §5.3-1 红线：描边不参与几何动画）。
 * - **宿主层级契约（M9-D1 ①席）**：环带 overlay 绘于 container 全部 children 之上——
 *   container 之上还有更高层内容时（首启引导卡/对话框层在 content 之上），环带须被遮住：
 *   消费面须保证 container 的 z 序紧贴获焦内容层之上、浮层之下（M3HomeActivity 以
 *   tabContainer 本体为行卡环带宿主——其 z 序恰在行内容之上/首启卡浮层之下，见其 buildContent 注）。
 *   overlay 恒顶层宿主（如 content 本身有浮层兄弟）+ 残环=用户实拍「环带横穿引导卡」复现链。
 * - 描边 bounds=卡片 **1.06 终态足迹** 外扩 4dp offset（spec §2.3「offset 4px」落在焦点终态几何上）——
 *   若按未缩放足迹外扩，放大后的卡片会盖住环带（288dp 卡 1.06 横向每侧外扩 8.64dp，环带外缘仅 5.5dp）。
 * - 缩放/邻居压暗只动 scale/alpha（View.animate，硬件加速层；spec §5.3-1 红线：禁
 *   width/height/margin/top/left 动画）。
 * - **restart-safe**：View.animate() 返回绑定该 View 的单例 ViewPropertyAnimator，重复调用即取消前一
 *   动画并从当前值重启——连按 DPAD 焦点游走不叠加、不回弹（M1 applyTvFocus 已验证的同款语义）。
 * - 邻居压暗=直接 parent 的同级 View 遍历 `animate().alpha(0.55)`，失焦还原 1f（页面按行/组组织
 *   parent 即可控制压暗域）；焦点移动的新旧回调以 animate() 重启收敛，终态恒为「聚焦者外全压暗」。
 * - container 须为本 View 祖先且边界覆盖卡片+7dp（描边外扩余量）；本函数对 container 设
 *   clipChildren=false / clipToPadding=false，更上层祖先由页面根容器统一关裁切（页面 task 义务）。
 * - **卡片 pivot 须保持默认（中心）**：描边 bounds 按 1.06 终态足迹+中心 pivot 计算，消费者自定义
 *   pivotX/pivotY 会导致环带错位（T8 T3 ①席 I-3 契约）。
 * - 本组件接管 onFocusChangeListener（覆盖既有监听器）；聚焦期间经 **OnLayoutChangeListener +
 *   ViewTreeObserver.OnScrollChangedListener + OnGlobalLayoutListener** 三事件跟随重排/滚动/
 *   显隐重摆描边（事件驱动重设 bounds，非逐帧几何动画）——ListView/RecyclerView 滚动走
 *   offsetChildren 直改 mTop 不触发 layout()，仅挂 layout 监听环带会 stale（T8 T3 ①席 M-1
 *   修正，W3 浏览页滚动场景依赖此）；GlobalLayout 兼管可见性切换摘环（M9-D1 ②席）。
 */
object M3Focus {

    /** 宽卡/全宽列表卡聚焦缩放（避免 1080p@240/21:9/4K 下 1.06 缩放左右外溢 34dp+）。 */
    const val FULL_WIDTH_CARD_FOCUS_SCALE = 1.015f

    /**
     * 给卡片 View 挂焦点三件套。container=描边宿主（本 View 的祖先容器，见类 KDoc 契约）；
     * cornerRadiusPx=环带圆角 px（缺省 13dp 卡片圆角；pill 形目标（tab 胶囊）传 高度/2 的
     * 全圆角——M9-D1 ③席形状错配修复：13dp 矩形环叠 pill 上环缘切过胶囊弧边）；
     * focusScale=聚焦缩放系数（缺省 [M3FocusMath.scaleFocused]=1.06f 保持网格卡不变，
     * 全宽列表卡传 [FULL_WIDTH_CARD_FOCUS_SCALE]）。
     */
    fun View.applyM3CardFocus(
        container: ViewGroup,
        cornerRadiusPx: Int = context.px(R.dimen.m3_radius_focus),
        focusScale: Float = M3FocusMath.scaleFocused(),
    ) {
        container.clipChildren = false
        container.clipToPadding = false

        val stroke = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(
                context.px(R.dimen.m3_focus_stroke),
                ContextCompat.getColor(context, R.color.m3_accent),
            )
            cornerRadius = cornerRadiusPx.toFloat()
        }

        val dur = M3FocusMath.focusDuration(context)
        val interp = M3FocusMath.fastOutSlowIn()
        var strokeShown = false

        onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                placeStroke(container, stroke, focusScale)
                container.overlay.add(stroke)
                strokeShown = true
                animate()
                    .scaleX(focusScale)
                    .scaleY(focusScale)
                    .setDuration(dur)
                    .setInterpolator(interp)
                    .start()
            } else {
                container.overlay.remove(stroke)
                strokeShown = false
                animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(dur)
                    .setInterpolator(interp)
                    .start()
            }
            dimNeighbors(this, hasFocus, dur, interp)
        }

        // 聚焦中滚动/重排跟随：layout 事件 + scroll 事件双驱动重设 bounds（不逐帧，非几何动画）
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (strokeShown && isFocused && isAttachedToWindow) placeStroke(container, stroke, focusScale)
        }
        // 滚动（offsetChildren 直改 mTop）不触发 layout——挂 ViewTreeObserver 补事件源（T8 T3 ①席 M-1）
        val scrollListener = ViewTreeObserver.OnScrollChangedListener {
            if (strokeShown && isFocused && isAttachedToWindow) placeStroke(container, stroke, focusScale)
        }
        // 可见性切换残环清理（M9-D1 ②席）：GONE/VISIBLE 经祖先链（switchTab 切页/引导卡
        // 显隐/idle 光聚替身旁）不触发本 View 的 focus 变更也不触发自身 layout——旧 stroke
        // 滞留 overlay 即用户实拍「全宽环带横穿首启卡」（足迹=旧获焦卡 bounds）。GlobalLayout
        // 补第三事件源：不 shown=摘环（焦点保留语义不动——框架对 GONE 祖先不清焦，摘环即可
        // 视觉正确；恢复 shown 且仍持焦=重挂环+重摆 bounds，切回复显路径零残留）。
        val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!strokeShown) return@OnGlobalLayoutListener
            // isAttachedToWindow 门卫（M9-D1 修复波实崩加固）：renderRows removeAllViews 移除
            // 聚焦卡时 detached View 的 isShown/isFocused 标志位不清零（isShown 对 detached
            // 视图恒走自身 visibility 短路=true）——无门卫则 placeStroke 在非后代上
            // offsetDescendantRectToMyCoords 抛 IllegalArgumentException（模拟器 19:17:26 实崩）。
            if (!isShown || !isAttachedToWindow) {
                container.overlay.remove(stroke)
            } else if (isFocused) {
                container.overlay.add(stroke)
                placeStroke(container, stroke, focusScale)
            }
        }
        // VTO 生命周期（T8 T3 ②席 M：detach 时 dispatchDetachedFromWindow 首行已置 mAttachInfo=null，
        // 父先子后——此刻 container.viewTreeObserver 是新建 floating 实例，对其 remove=静默 no-op；
        // 且无重挂则回收场景滚动跟随首轮即死。正确形态=attach 时保存 live 引用，remove 用同引用）
        var liveVto: ViewTreeObserver? = null
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                liveVto = container.viewTreeObserver // ViewGroup 先自 attach，此处必为 ViewRootImpl 单例
                liveVto!!.addOnScrollChangedListener(scrollListener)
                liveVto!!.addOnGlobalLayoutListener(globalLayoutListener)
            }

            // 兜底（T8 T3 ②席 I-7）：applyM3CardFocus 于卡片已 attached 后才调用的写法（异步回填动态
            // addView 且先 add 后配置），attach-state 转移型回调不触发——此处直挂补齐，调用时序解除约束。
            init {
                if (isAttachedToWindow) {
                    liveVto = container.viewTreeObserver
                    liveVto!!.addOnScrollChangedListener(scrollListener)
                    liveVto!!.addOnGlobalLayoutListener(globalLayoutListener)
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                // M9-D1 修复波加固：整窗拆除竞态下 liveVto 可能已被 ViewRootImpl kill
                // （Activity finish 与晚到 render 回调 removeAllViews 竞速——模拟器实崩
                // IllegalStateException "This ViewTreeObserver is not alive"，栈=本行
                // removeOnScrollChangedListener）——isAlive 门卫化（旧码同 hazard，新
                // GlobalLayout remove 同面一并守卫）。
                if (liveVto?.isAlive == true) {
                    liveVto?.removeOnScrollChangedListener(scrollListener)
                    liveVto?.removeOnGlobalLayoutListener(globalLayoutListener)
                }
                liveVto = null
                // detach-while-focused：stroke 残留 overlay 清理（T8 T3 ②席 §3 边角）
                if (strokeShown) container.overlay.remove(stroke).also { strokeShown = false }
            }
        })
    }

    /** 描边 bounds=卡片 [focusScale] 终态足迹外扩 offset（每侧再让出缩放增量，环不被放大卡盖住）。 */
    private fun View.placeStroke(container: ViewGroup, stroke: GradientDrawable, focusScale: Float) {
        val r = Rect()
        // W2 出口验收 P1 根因：offsetDescendantRectToMyCoords 语义=「就地变换 rect 到宿主
        // 坐标系」——传入 Rect 必须先灌卡片自身 bounds(0,0,width,height)，空 Rect(0,0,0,0)
        // 只做点变换 → 环缩成 ~42px 小圆（模拟器 logcat rectInHost=Rect(144,148-144,148)
        // 零尺寸实证——W1 起 M3Focus 即带此缺陷，①席几何推导未核 API 语义）。
        r.set(0, 0, width, height)
        container.offsetDescendantRectToMyCoords(this, r)
        val offset = context.px(R.dimen.m3_focus_offset)
        val growX = (width * (focusScale - 1f) / 2f).toInt()
        val growY = (height * (focusScale - 1f) / 2f).toInt()
        r.inset(-(offset + growX), -(offset + growY))
        stroke.bounds = r
    }
}

/** dp 资源换算 px（包内共享，M3FocusRow 复用）。 */
internal fun Context.px(@DimenRes id: Int): Int = resources.getDimensionPixelSize(id)

/**
 * 邻居压暗/还原（spec §3.2「非焦点邻居压暗 .55」）：遍历直接 parent 的同级 View，
 * 只动 alpha（View.animate，restart-safe——重复调用即从当前值重启，见 M3Focus KDoc）。
 * dim=true 压暗到 [M3FocusMath.dimAlpha]，false 还原 1f（聚焦者自身不在遍历域内）。
 */
internal fun dimNeighbors(view: View, dim: Boolean, durationMs: Long, interp: TimeInterpolator) {
    val parent = view.parent as? ViewGroup ?: return
    val target = if (dim) M3FocusMath.dimAlpha() else 1f
    for (i in 0 until parent.childCount) {
        val sibling = parent.getChildAt(i)
        if (sibling !== view) {
            sibling.animate().alpha(target).setDuration(durationMs).setInterpolator(interp).start()
        }
    }
}

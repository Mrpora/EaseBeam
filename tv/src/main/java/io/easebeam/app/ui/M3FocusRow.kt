package io.easebeam.app.ui

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import io.easebeam.app.R

/**
 * 行型焦点组件（spec §3.2 全局焦点三件套之一型 / §4.5 浏览行）：行底 m3_surface_2 + 左缘 4dp
 * accent 条 + 非焦点邻居压暗 .55，邻居压暗与卡片型同用 120ms FastOutSlowIn（[M3FocusMath] 定稿值）。
 *
 * 用法（W3 浏览页 / W2 主页资源行等列表 task 消费）：
 * ```kotlin
 * rowFrame.applyM3RowFocus(px(R.dimen.m3_row_height)) // rowFrame=FrameLayout 行容器
 * ```
 *
 * 实现与契约：
 * - 行容器=编程式 FrameLayout（行高 86dp 口径经 rowHeight 传入；本函数设 minimumHeight，调用方
 *   需要精确高度时以 LayoutParams 覆盖）。
 * - 底色切换=捕获失焦原背景 + 聚焦换装 [GradientDrawable]（m3_surface_2 / 圆角 10dp，spec §4.5
 *   行圆角 10）；左缘条=宽 m3_row_bar(4dp) accent 子 View，VISIBLE/GONE 切换——两者均为可见性
 *   语义切换，无几何动画（spec §5.3-1 红线）；「全行 120ms 同步」由邻居压暗的同一 dur/interp 承载。
 * - **restart-safe**：底色/左缘条为幂等可见性切换；邻居压暗走 View.animate()——同一 View 重复调用
 *   即取消前动画从当前值重启，连按 DPAD 不叠加、不回弹（M1 已验证的同款语义，见 M3Focus KDoc）。
 * - 本组件接管 onFocusChangeListener（覆盖既有监听器）；行容器须为 FrameLayout（左缘条以
 *   FrameLayout.LayoutParams 叠放，不占行内布局空间）。
 */
object M3FocusRow {

    /** 给行容器挂行型焦点（底色+左缘条+邻居压暗）。rowHeight=行高 px（86dp 口径）。 */
    fun View.applyM3RowFocus(rowHeight: Int) {
        val row = this
        require(row is FrameLayout) {
            "M3FocusRow: 行容器须为 FrameLayout（左缘条以 FrameLayout.LayoutParams 叠放）"
        }
        row.minimumHeight = rowHeight
        row.clipChildren = false
        row.clipToPadding = false

        val idleBackground = row.background
        val focusBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface_2))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        val bar = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                context.px(R.dimen.m3_row_bar),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ).apply {
                val inset = M3Dim.dp(context, BAR_INSET_DP)
                topMargin = inset
                bottomMargin = inset
            }
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.m3_accent))
                cornerRadius = M3Dim.dp(context, BAR_RADIUS_DP).toFloat()
            }
            visibility = View.GONE
        }
        row.addView(bar)

        val dur = M3FocusMath.focusDuration(context)
        val interp = M3FocusMath.fastOutSlowIn()

        onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            // 底色/左缘条=可见性语义切换（幂等、无几何动画，spec §5.3-1 红线）
            row.background = if (hasFocus) focusBackground else idleBackground
            bar.visibility = if (hasFocus) View.VISIBLE else View.GONE
            // 全行 120ms 同步=非焦点邻居压暗/还原，同一 dur/interp（卡片型同参）
            dimNeighbors(row, hasFocus, dur, interp)
        }
    }

    /** 左缘 accent 条上下内缩 8dp、圆角 2dp（对齐 PlayerDrawer.kt 行条几何）。 */
    private const val BAR_INSET_DP = 8
    private const val BAR_RADIUS_DP = 2
}

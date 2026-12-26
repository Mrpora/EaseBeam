package io.easebeam.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import androidx.core.content.ContextCompat
import io.easebeam.app.R

/**
 * 面板行共享绘制件（UI-17 收敛自 PlayerDrawer / VodPlaylistOverlay / LiveChannelOverlay
 * 三处同构实现）：全静态 GradientDrawable 换装，零几何动画。
 * - 常态：选中项 `m3_surface_2` 底、非选中透明（圆角 `m3_radius_card`）；
 * - 聚焦：`m3_surface_2` 底 + `m3_focus_stroke` `m3_accent` 描边（经 [focusInsetDp] 内缩，
 *   `cornerRadius` 做 `coerceAtLeast(0f)` 防负圆角）；
 * - 左缘 accent 条：选中或聚焦时 `m3_accent`，否则透明（圆角 [barRadiusDp]）。
 * - 颜色一律 `ContextCompat.getColor`。
 */
internal object PanelRowDrawables {

    const val ROW_BAR_RADIUS_DP = 2
    const val FOCUS_INSET_DP = 2

    fun rowBackground(
        context: Context,
        selected: Boolean,
        focusInsetDp: Int = FOCUS_INSET_DP,
    ): StateListDrawable {
        val density = context.resources.displayMetrics.density
        val radius = context.resources.getDimensionPixelSize(R.dimen.m3_radius_card).toFloat()
        val insetPx = M3Dim.dp(context, focusInsetDp)
        val insetF = focusInsetDp.toFloat() * density
        val stroke = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(
                context.resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
                ContextCompat.getColor(context, R.color.m3_accent),
            )
            cornerRadius = (radius - insetF).coerceAtLeast(0f)
        }
        val focused = LayerDrawable(
            arrayOf(
                rowFill(context, R.color.m3_surface_2, radius),
                InsetDrawable(stroke, insetPx),
            ),
        )
        val normal = if (selected) {
            rowFill(context, R.color.m3_surface_2, radius)
        } else {
            GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = radius
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun rowBarBackground(
        context: Context,
        selected: Boolean,
        barRadiusDp: Int = ROW_BAR_RADIUS_DP,
    ): StateListDrawable {
        val radius = barRadiusDp.toFloat() * context.resources.displayMetrics.density
        fun accentBar(): GradientDrawable = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_accent))
            cornerRadius = radius
        }
        val normal = if (selected) accentBar() else GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radius
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), accentBar())
            addState(intArrayOf(), normal)
        }
    }

    private fun rowFill(context: Context, colorRes: Int, radius: Float): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(context, colorRes))
        cornerRadius = radius
    }
}

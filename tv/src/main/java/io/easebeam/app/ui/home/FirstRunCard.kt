package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.dp
import io.easebeam.app.R
import io.easebeam.app.ui.px

/**
 * 首启引导卡（M3-W2 Task 4 Step 2，spec §4.1/R-V5）：m3_surface 底圆角 10
 * （[R.dimen] m3_radius_card）+标题「欢迎使用逸映」+引导句（AP-V4 双协议句同文）+
 * 「知道了」accent 文字按钮。
 *
 * 语义=M1 MainActivity 首启引导卡平移（R-V5「firstRunDone 语义不变」）：[onConfirmed]
 * 由 M3HomeActivity 接线——写 `Prefs.firstRunDone=true`（现状键 first_run_done 照抄）
 * +卡片永久隐藏；键位条常驻引导句仍显（并存语义，KeyBarView 右侧句不受本卡影响）。
 *
 * 焦点（M1 语义平移——引导卡默认焦点）：attached 且可见时 [okButton] 自动 requestFocus
 * （首启场景=唯一可聚焦面——空态光聚替身旁行区隐藏；行区可见的混合态=M1 defaultFocusView
 * 同序，引导卡先于行持焦）。按钮=**文字按钮**（spec §4.6「不引入实体按钮底，TV 焦点描边
 * 直接作用文字按钮」）：聚焦=m3_focus_stroke accent 描边环（无缩放/压暗——卡片三件套
 * 归卡片型组件 M3Focus，单按钮只挂描边）。
 */
class FirstRunCard(context: Context) : LinearLayout(context) {

    /** 「知道了」确认挂点（M3HomeActivity 接线：写 Prefs.firstRunDone+永久隐藏）。 */
    var onConfirmed: (() -> Unit)? = null

    private val okButton: TextView

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        val pad = context.dp(CARD_PAD_DP)
        setPadding(pad, pad, pad, pad)

        addView(TextView(context, null, 0, R.style.M3Text_TitleM).apply {
            text = context.getString(R.string.m3_firstrun_title)
        })

        addView(TextView(context, null, 0, R.style.M3Text_BodyS2).apply {
            text = context.getString(R.string.m3_firstrun_body)
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(BODY_GAP_DP)
        })

        okButton = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            text = context.getString(R.string.m3_firstrun_ok)
            setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
            // 常驻内边距=描边环与文字的间隙（聚焦环画在自身 bounds 内，文字不贴环）
            val padH = context.dp(BUTTON_PAD_H_DP)
            setPadding(padH, context.dp(BUTTON_PAD_V_DP), padH, context.dp(BUTTON_PAD_V_DP))
            isFocusable = true
            // M9-D1 修复波加固（U20 全链复跑实证）：focusableInTouchMode——E2E/前序交互
            // 的 tap 会把窗口打入 touch mode，attach 持焦的 requestFocus 对非
            // focusableInTouchMode 视图**静默失败**（spec §2.5 真首启=首启卡持焦被破，
            // 后续 DPAD 首按=框架兜底寻焦直落设置按钮）；置位后 touch mode 下持焦成立，
            // 文字按钮语义不变（tap 即确认，环带=焦点可见性反馈）。
            isFocusableInTouchMode = true
            isClickable = true
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) focusRing() else null
            }
            setOnClickListener { onConfirmed?.invoke() }
            // Touch/air-mouse first-tap fix (BUG-BB-06): keep isFocusableInTouchMode=true for
            // requestFocus() compatibility, and fire click on first ACTION_UP inside bounds
            // when unfocused (otherwise Android consumes the first tap solely to request focus).
            setOnTouchListener { v, event ->
                if (event.action == android.view.MotionEvent.ACTION_UP &&
                    !v.isFocused && v.isFocusableInTouchMode &&
                    event.x in 0f..v.width.toFloat() && event.y in 0f..v.height.toFloat()
                ) {
                    v.requestFocus()
                    v.performClick()
                    true
                } else {
                    false
                }
            }
        }
        addView(okButton, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(BUTTON_GAP_DP) })
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        maybeTakeFocus()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // 双路持焦（W2 出口验收 P2）：attach 时本卡 GONE（refreshAll 首调晚于 setContentView
        // 的 attach）→持焦跳过后无人补——有记录设备引导卡永不持焦=用户无法确认→firstRunDone
        // 永不置位、卡常驻遮挡内容。可见性翻转为 VISIBLE 时补持焦（GONE 不介入不抢焦）。
        if (changedView === this) maybeTakeFocus()
    }

    private fun maybeTakeFocus() {
        if (visibility == View.VISIBLE && isAttachedToWindow) okButton.requestFocus()
    }

    /**
     * 入口自动落焦点（D-M10-1 真机修复）：真首启混合态下 onResume/onWindowFocusChanged
     * 的自动落焦路径经本方法把焦点**显式归还**引导卡——post 到队列尾（晚于 discovery
     * 异步重渲染/框架兜底寻焦的任何 requestFocus），无条件持焦（真首启=引导卡持焦，
     * spec §2.5；仅在入口自动路径消费，用户主动走出内容区后本方法不会被再次调用）。
     * 可见性/attach 复查防时序竞态（refreshAll 重排中调用时卡尚未挂回）。
     */
    fun takeFocusNow() {
        post {
            if (visibility == View.VISIBLE && isAttachedToWindow) okButton.requestFocus()
        }
    }

    /** 文字按钮聚焦环（m3_focus_stroke accent 描边+圆角 6——键位条键名盒同族几何）。 */
    private fun focusRing() = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(
            context.px(R.dimen.m3_focus_stroke),
            ContextCompat.getColor(context, R.color.m3_accent),
        )
        cornerRadius = context.dp(BUTTON_RING_RADIUS_DP).toFloat()
    }

    private companion object {
        const val CARD_PAD_DP = 16
        const val BODY_GAP_DP = 6
        const val BUTTON_GAP_DP = 10
        const val BUTTON_PAD_H_DP = 14
        const val BUTTON_PAD_V_DP = 4
        const val BUTTON_RING_RADIUS_DP = 6
    }
}

package io.easebeam.app.ui.player

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.R
import io.easebeam.domain.lan.LanErrorCategory

/**
 * 播放页内嵌错误视图（M3 spec §4.3，W3 T2）：全屏 m3_bg 底+错误色图标位+错误人话
 * （BodyS2 字号/m3_text_primary 色）+「按 OK 重试 · BACK 返回」提示（Caption）。
 *
 * **语义边界（M2 §12-7 现状映射只取不重写红线）**：
 * - 人话文案=M2 §12-7 lan_err 12 键现状映射**平移**（[M3ErrorCopy]，原表位于
 *   PlayerActivity.resIdFor，逐字不动随迁；category=null=非 RTSP 异常回落通用
 *   player_error——原 playerErrorText 回落语义同构平移）；
 * - 「按 OK 重试」=**纯文案渲染（披露）**：播放页错误态现状无按键级重试入口——OK
 *   走既有 togglePlayPause（错误态下 session 通常 STOPPED→session.play() 重播上一条
 *   =事实重试语义），本视图不设 clickable/不挂任何回调，键位区零触碰；BACK=既有
 *   停止返回语义零变更；
 * - 视觉 token（W1）：m3_bg 底 / m3_error 图标位 / m3_text_primary 人话 / Caption 提示；
 *   颜色一律 ContextCompat.getColor（W3 ①席 M-1 纪律，禁裸 getColor）。
 */
object M3ErrorCopy {

    /**
     * 类别→strings 键显式映射（12 键穷举表，编译期钉死不查运行时表——**平移自
     * PlayerActivity.resIdFor（W5 时点实码），表内容逐字不动**；与
     * NetworkActivity.resIdFor/AddServerDialog.resIdOf 三站同构，扩表三处同步）。
     *
     * [category]=null → [fallbackRes]（原 playerErrorText「RTSP 异常经
     * RtspProbe.playbackCategory 归类，其余异常经 LanErrors.findLanCategory 回退归类，
     * 均未命中回落 player_error」的消费语义平移——归类判别仍在 PlayerActivity 调用侧，
     * 本层只承接已归类结果）。
     */
    fun messageRes(category: LanErrorCategory?, fallbackRes: Int): Int = when (category) {
        null -> fallbackRes
        LanErrorCategory.UNREACHABLE -> R.string.lan_err_unreachable
        LanErrorCategory.AUTH_FAILED -> R.string.lan_err_auth_failed
        LanErrorCategory.NOT_FOUND -> R.string.lan_err_not_found
        LanErrorCategory.TIMEOUT -> R.string.lan_err_timeout
        LanErrorCategory.UNSUPPORTED -> R.string.lan_err_unsupported
        LanErrorCategory.SERVER_ERROR -> R.string.lan_err_server_error
        LanErrorCategory.SERVER_DELETED -> R.string.lan_err_server_deleted
        LanErrorCategory.SOURCE_EXPIRED -> R.string.lan_err_source_expired
        LanErrorCategory.DESCRIBE_FAILED -> R.string.lan_err_describe_failed
        LanErrorCategory.STREAM_TIMEOUT -> R.string.lan_err_stream_timeout
        LanErrorCategory.ALGO_UNSUPPORTED -> R.string.lan_err_algo_unsupported
        LanErrorCategory.NFS_EXPORT_INSECURE -> R.string.lan_err_nfs_insecure
    }
}

/**
 * 全屏错误视图（编程式构建，无 layout XML——W1 纪律；W4 出口挂账「M3ErrorView KDoc」
 * 用途/入口/态三类级注补全——E-5）：
 *
 * - **用途**：播放页错误态持久说明面——错误色圆环图标位+人话文案（[M3ErrorCopy]
 *   12 键映射）+「按 OK 重试 · BACK 返回」提示行；宿主 PlayerActivity 挂在 PlayerView
 *   之上（错误态下 MENU 不打开抽屉——由 PlayerActivity `hasPlaybackError()` 单点
 *   判定守卫 `openDrawer`，错误说明面优先；A3a.6 起该守卫仅 VOD——LIVE Failed 允许
 *   开抽屉，抽屉优先于错误面）；
 * - **入口**：PlayerActivity 单实例装配（构建期 new 后字段持有），内容装配唯一公开
 *   入口=[render]（每次 runTick 重入安全，纯文本覆写无状态累积）；**键位区零触碰
 *   红线**：遥控键位由 Activity 分派承接（VOD OK=既有 togglePlayPause、BACK=既有停止；
 *   LIVE OK=LiveModePack D7 分派重试）——A3a.6 可选动作区（[render] 的
 *   primaryLabel/onPrimary/hintLine）仅新增触屏点击面与提示行文案，视图恒
 *   isFocusable=false 不抢遥控焦点，VOD 调用点不传参数零变化；
 * - **态**：显隐=持久面语义（PlayerActivity.runTick 状态收敛链驱动——错误说明不受
 *   OSD 自动隐藏影响，黑屏上需保留解释，原中央 pill 错误态同款）；内容=圆环图标/
 *   人话/提示三行静态装配（零动画，§5.3 红线无涉）。
 *
 * 视觉 token（W1）：m3_bg 底 / m3_error 图标位 / m3_text_primary 人话 / Caption 提示；
 * 颜色一律 ContextCompat.getColor（W3 ①席 M-1 纪律，禁裸 getColor）。
 */
class M3ErrorView(context: Context) : FrameLayout(context) {

    private val messageView: TextView

    /** 提示行（VOD=「按 OK 重试 · BACK 返回」；直播传 hintLine 键帽行——internal 供测试断言）。 */
    internal val hintView: TextView

    /** 直播主动作钮（默认 GONE；VOD 不传 primaryLabel 恒隐藏——internal 供测试断言）。 */
    internal val primaryView: TextView

    /** 直播次动作钮（如「频道列表」，默认 GONE；VOD 不传 secondaryLabel 恒隐藏）。 */
    internal val secondaryView: TextView

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.m3_bg))
        layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.MATCH_PARENT,
        )

        // 图标位：3dp m3_error 描边圆环+「!」（spec §4.3「全屏图标」——无矢量资产，
        // 编程式字形位；色面全走 token）
        val icon = TextView(context, null, 0, R.style.M3Text_TitleS).apply {
            text = "!"
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.m3_error))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(ICON_RING_DP), ContextCompat.getColor(context, R.color.m3_error))
            }
            layoutParams = LinearLayout.LayoutParams(dp(ICON_BOX_DP), dp(ICON_BOX_DP))
        }

        messageView = TextView(context, null, 0, R.style.M3Text_BodyS2).apply {
            // 人话=m3_text_primary（BodyS2 样式自带 secondary 色按 §4.3 错误态覆写）
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            gravity = Gravity.CENTER
            setLineSpacing(0f, LINE_SPACING)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ICON_MESSAGE_GAP_DP) }
        }

        hintView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            text = context.getString(R.string.m3_player_error_hint)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(MESSAGE_HINT_GAP_DP) }
        }

        // A3a.6/QA-3 BB-10 直播主动作钮（默认 GONE——VOD 现状零变化）：
        // 直播错误态可聚焦并展示青瓷焦点环，未获焦态为 m3_divider 描边键帽盒。
        primaryView = TextView(context, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            background = primaryButtonBackground()
            val padH = dp(PRIMARY_PAD_H_DP)
            setPadding(padH, dp(PRIMARY_PAD_V_DP), padH, dp(PRIMARY_PAD_V_DP))
            isFocusable = false
            isClickable = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            )
        }

        // 直播次动作钮（默认 GONE——仅直播 CHANNEL_UNAVAILABLE 传「频道列表」供触屏/鼠标直达）
        secondaryView = TextView(context, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            background = primaryButtonBackground()
            val padH = dp(PRIMARY_PAD_H_DP)
            setPadding(padH, dp(PRIMARY_PAD_V_DP), padH, dp(PRIMARY_PAD_V_DP))
            isFocusable = false
            isClickable = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(BUTTON_GAP_DP) }
        }

        val buttonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(primaryView)
            addView(secondaryView)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(PRIMARY_TOP_GAP_DP) }
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(icon)
            addView(messageView)
            addView(hintView)
            addView(buttonsRow)
        }
        addView(column, LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.MATCH_PARENT,
        ).apply {
            // 横向 overscan 守卫（spec §2.3 ≥48dp），内容居中于安全区
            setMargins(dp(EDGE_MARGIN_DP), 0, dp(EDGE_MARGIN_DP), 0)
        })
    }

    /**
     * 内容装配（每次 runTick 重入安全）：人话走 [M3ErrorCopy] 映射表（category=null
     * 回落 [fallbackMessageRes]），提示恒 [retryHintRes]（现状调用面只传
     * m3_player_error_hint 一键——「按 OK 重试 · BACK 返回」，无行为接线，类 KDoc 披露）。
     *
     * A3a.6 直播动作区（spec §2.3 ⑤/§3.4，可选参数——**VOD 不传保持现状零变化**）：
     * - [hintLine] 非空时提示行改显直播键帽行（「确认 重试 · 左右 换线 · 菜单 选项」等，
     *   由调用方按 G6 经 CastKeycaps 组装传入；错误面显示时底栏主态键位提示由本行承接）；
     * - [primaryLabel] 非空时显示主动作钮（m3_divider 描边键帽盒样式）；[onPrimary] 非空时
     *   挂点击回调（触屏面；**遥控 OK 键重试由 PlayerActivity LIVE 分派承接，本视图恒
     *   isFocusable=false 不抢焦点**——键位区零触碰红线不变）。
     */
    fun render(
        category: LanErrorCategory?,
        fallbackMessageRes: Int,
        retryHintRes: Int,
        primaryLabel: String? = null,
        onPrimary: (() -> Unit)? = null,
        hintLine: String? = null,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
    ) {
        messageView.text = context.getString(M3ErrorCopy.messageRes(category, fallbackMessageRes))
        hintView.text = hintLine ?: context.getString(retryHintRes)
        bindActionButton(primaryView, primaryLabel, onPrimary)
        bindActionButton(secondaryView, secondaryLabel, onSecondary)
        val showButtonsGap = primaryLabel != null && secondaryLabel != null
        (secondaryView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.marginStart = if (showButtonsGap) dp(BUTTON_GAP_DP) else 0
            secondaryView.layoutParams = lp
        }
    }

    private fun bindActionButton(view: TextView, label: String?, onClick: (() -> Unit)?) {
        if (label != null) {
            view.text = label
            view.visibility = VISIBLE
            view.isFocusable = true
            view.isClickable = true
            view.setOnClickListener(onClick?.let { callback -> { callback() } })
        } else {
            view.visibility = GONE
            view.isFocusable = false
            view.isClickable = false
            view.setOnClickListener(null)
        }
    }

    private fun primaryButtonBackground(): StateListDrawable {
        val radius = dp(PRIMARY_RADIUS_DP).toFloat()
        val focused = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_accent_dim))
            setStroke(
                context.resources.getDimensionPixelSize(R.dimen.m3_focus_stroke),
                ContextCompat.getColor(context, R.color.m3_accent),
            )
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(PRIMARY_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
            cornerRadius = radius
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun dp(v: Int): Int = M3Dim.dp(context, v)

    private companion object {
        /** 图标位 64dp 圆环、描边 3dp（图标位量值——spec 未钉数值，代码披露）。 */
        const val ICON_BOX_DP = 64
        const val ICON_RING_DP = 3

        /** 图标位→人话 20dp、人话→提示 12dp（纵向节奏披露）。 */
        const val ICON_MESSAGE_GAP_DP = 20
        const val MESSAGE_HINT_GAP_DP = 12

        /** 横向 overscan 边距 48dp（spec §2.3）。 */
        const val EDGE_MARGIN_DP = 48

        /** 人话行距 1.4（PlayerActivity LINE_SPACING 同款）。 */
        const val LINE_SPACING = 1.4f

        /** 直播主动作钮：描边 1dp/圆角 6/内距 12×6/与提示行间距 12（键帽盒族量值披露）。 */
        const val PRIMARY_STROKE_DP = 1
        const val PRIMARY_RADIUS_DP = 6
        const val PRIMARY_PAD_H_DP = 12
        const val PRIMARY_PAD_V_DP = 6
        const val PRIMARY_TOP_GAP_DP = 12
        const val BUTTON_GAP_DP = 12
    }
}

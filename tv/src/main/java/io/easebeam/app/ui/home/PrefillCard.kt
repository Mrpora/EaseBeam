package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.dp
import io.easebeam.app.R
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.px

/**
 * SMB 预填卡（M3-W2 Task 3 Step 2 → **M9 Task 5 套富卡视觉语义零变更**）：「IP · 需凭据」
 * 形态升级为全宽富卡分区族同款视觉——SMB 徽章块（发现候选 dim 态，同发现卡降级语义）+
 * 题=发现主机 IP BodyM+元信息=「需凭据」Caption+右侧 CTA=「填写凭据 ▸」（m3_keybar_ok_creds
 * 既有键+「▸」既有 glyph 拼接，零新文案键/G7 零义务）。OK=预填添加对话框（**语义零变更**，
 * 挂点=ResourceRowView.onPrefillRequested，本卡只挂点）。
 *
 * 焦点=W1 applyM3CardFocus（HistoryCardView/ServerCardView 同款契约：pivot 中心、
 * container=滚动容器祖先；键位条联动经 [onCardFocusChange] 内部钩子旁路）+焦点卡底色
 * tint=accent-dim token 双态（M9 §2.2 D6 附，EmptyGuideView 同款自持 drawable 直改）。
 */
class PrefillCard(context: Context) : LinearLayout(context) {

    /** OK 压下（预填添加对话框请求——分派归 ResourceRowView，本卡只挂点）。 */
    var onOk: ((PrefillCard) -> Unit)? = null

    /** 焦点变化旁路通知（键位条动词短语更新；行侧再做同载荷去重）。 */
    var onCardFocusChange: ((PrefillCard, Boolean) -> Unit)? = null

    private val cardBackground: GradientDrawable
    private val badgeBackground: GradientDrawable
    private val titleView: TextView
    private val metaView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        cardBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = cardBackground
        val padH = context.dp(CARD_PAD_H_DP)
        val padV = context.dp(CARD_PAD_V_DP)
        setPadding(padH, padV, padH, padV)

        // 富卡分区①徽章块（SMB，dim 态——发现候选未经在库确认）
        badgeBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            setStroke(context.dp(BADGE_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
            cornerRadius = context.dp(BADGE_RADIUS_DP).toFloat()
        }
        addView(TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            text = BADGE_TEXT // 协议字样拉丁字面量（LanProtocol.SMB 同名，徽章 glyph 非 UI 文案）
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
            background = badgeBackground
        }, LayoutParams(
            context.dp(BADGE_W_DP), context.dp(BADGE_H_DP),
        ).apply { marginEnd = context.dp(BADGE_GAP_DP) })

        // 富卡分区②中列：题+元信息
        val middle = LinearLayout(context).apply { orientation = VERTICAL }
        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        middle.addView(titleView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ))
        metaView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        }
        middle.addView(metaView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(META_GAP_DP) })
        addView(middle, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })

        // 富卡分区③CTA（m3_keybar_ok_creds 既有键拼「▸」既有 glyph——零新文案键）
        addView(TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            text = context.getString(R.string.m3_keybar_ok_creds) + CTA_SUFFIX
            maxLines = 1
            setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
        }, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = context.dp(CTA_GAP_DP) })

        isFocusable = true
        isClickable = true
    }

    /** 绑定预填行（title=host（发现 IP）；meta=「需凭据」；[container]=焦点环宿主）。 */
    fun bind(host: String, meta: String, container: ViewGroup) {
        titleView.text = host
        metaView.text = meta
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
        const val CARD_PAD_H_DP = 20
        const val CARD_PAD_V_DP = 18
        const val BADGE_W_DP = 64
        const val BADGE_H_DP = 56
        const val BADGE_GAP_DP = 16
        const val BADGE_STROKE_DP = 1
        const val BADGE_RADIUS_DP = 6
        const val META_GAP_DP = 4
        const val CTA_GAP_DP = 16
        const val CTA_SUFFIX = " ▸"
        const val BADGE_TEXT = "SMB"
    }
}

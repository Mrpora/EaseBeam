package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.dp
import io.easebeam.app.R
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.px

/**
 * 网络资源 tab 全宽富信息卡（M9 §2.3 R6 v4 定稿三分区，Task 5 重写——M3 横排小卡形态退役）：
 * [协议徽章块 64×56dp（m9 口径 192×168px@1080p 随 D6-l 统一）]｜[中列=名称行+地址行+信息
 * chips wrap]｜[右侧 CTA]。
 *
 * - 徽章块=协议字样（WEBDAV/SMB/FTP/SFTP/NFS/RTSP/DLNA——LanProtocol/发现源 kind 直取）
 *   accent 描边+淡青底（accent-dim token）；**发现卡 dim 态**（[bind] dimBadge=true：底
 *   surface+描边 divider+字 secondary——发现候选未经在库确认的视觉降级，spec §2.3「发现卡
 *   dim 态」）；
 * - chips=[ServerCardView.Chip] 规格列表（真值组装归 [ResourceRowView] §5 数据源映射表；
 *   RTSP 型传空列表=D6-o 子集）；点标记（可达青点/未验证灰点）=自绘 8dp 圆点 View（不用
 *   「●」字符——G7 字体子集/禁字符纪律，D6-m 同源）；
 * - CTA=文案直显（浏览 ▸/直接播放 ▸/填写凭据 ▸——m9_cta_* 与 m3_keybar_ok_creds 既有键），
 *   本卡不挂 CTA 点击（整卡即 OK 面，M3 卡语义惯例）。
 *
 * 复用面（形态语义零变更沿 M3）：SERVER/DLNA_DEVICE/SMB_GUEST 三行型共用（发现卡
 * dimBadge=true+零 chips）；长按 OK 仅 SERVER 行挂（编辑/删除菜单）。
 *
 * 焦点=W1 applyM3CardFocus（**勿动上游契约**：container=调用侧注入的滚动容器祖先；pivot
 * 保持默认中心=M3Focus KDoc I-3；键位条联动经 [onCardFocusChange]——applyM3CardFocus 接管
 * OnFocusChangeListener，本类覆 View 内部钩子 [onFocusChanged] 旁路通知+**焦点卡底色
 * tint=accent-dim token 双态**（M9 §2.2 D6 附钉死，EmptyGuideView 同款自持 drawable 直改，
 * 仅 gain=true 上报键位条）。
 */
class ServerCardView(context: Context) : LinearLayout(context) {

    /** 单枚信息 chip 渲染规格：[text]=文案；[dotColorRes]=可选圆点色资源（可达青点/未验证灰点）。 */
    data class Chip(val text: String, @ColorRes val dotColorRes: Int? = null)

    /** OK 压下（分派归 ResourceRowView 按 row 分卡——本卡只挂点）。 */
    var onOk: ((ServerCardView) -> Unit)? = null

    /** 长按 OK（仅 SERVER 行装配；编辑/删除菜单挂点）。 */
    var onLongPress: ((ServerCardView) -> Unit)? = null

    /** 焦点变化旁路通知（键位条动词短语更新；行侧再做同载荷去重）。 */
    var onCardFocusChange: ((ServerCardView, Boolean) -> Unit)? = null

    // 自持 drawable 引用（焦点 tint 双态直改——EmptyGuideView 同款，无防御 cast）
    private val cardBackground: GradientDrawable
    private val badgeBackground: GradientDrawable
    private val badgeView: TextView
    private val titleView: TextView
    private val addressView: TextView
    private val chipsFlow: ChipFlowLayout
    private val ctaView: TextView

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

        // 分区①协议徽章块：64×56dp 定尺寸块+协议字样居中（accent 描边+accent-dim 淡青底）
        badgeBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_accent_dim))
            setStroke(context.dp(BADGE_STROKE_DP), ContextCompat.getColor(context, R.color.m3_accent))
            cornerRadius = context.dp(BADGE_RADIUS_DP).toFloat()
        }
        badgeView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            // 徽章字样（WEBDAV 六字符）在 64dp 块内不放 BodyS——降 Caption（截图实证截断）
        }
        addView(badgeView, LayoutParams(
            context.dp(BADGE_W_DP), context.dp(BADGE_H_DP),
        ).apply { marginEnd = context.dp(BADGE_GAP_DP) })

        // 分区②中列（weight 1）：名称行+地址行+chips wrap
        val middle = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        middle.addView(titleView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ))
        addressView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        }
        middle.addView(addressView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(ADDRESS_GAP_DP) })
        chipsFlow = ChipFlowLayout(context)
        middle.addView(chipsFlow, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(CHIPS_GAP_DP) })
        addView(middle, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })

        // 分区③右侧 CTA（accent 字 BodyS）
        ctaView = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            maxLines = 1
            setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
        }
        addView(ctaView, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = context.dp(CTA_GAP_DP) })

        isFocusable = true
        isClickable = true
    }

    /**
     * 绑定一行（SERVER/DLNA_DEVICE/SMB_GUEST 三行型共用）：[badge]=协议名；[address]=
     * 地址行（scheme://host:port+根路径/DLNA=desc URL）；[chips]=信息 chips（RTSP 型传
     * 空=D6-o 子集）；[cta]=右侧 CTA 文案；[dimBadge]=发现卡 dim 态徽章；[longPressEnabled]=
     * 仅 SERVER 行 true。[container]=applyM3CardFocus 描边宿主。
     */
    fun bind(
        badge: String,
        title: String,
        address: String,
        chips: List<Chip>,
        cta: String,
        container: ViewGroup,
        longPressEnabled: Boolean,
        dimBadge: Boolean = false,
    ) {
        badgeView.text = badge
        badgeView.background = badgeBackground
        if (dimBadge) {
            badgeBackground.setColor(ContextCompat.getColor(context, R.color.m3_surface))
            badgeBackground.setStroke(
                context.dp(BADGE_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider),
            )
            badgeView.setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        } else {
            badgeBackground.setColor(ContextCompat.getColor(context, R.color.m3_accent_dim))
            badgeBackground.setStroke(
                context.dp(BADGE_STROKE_DP), ContextCompat.getColor(context, R.color.m3_accent),
            )
            badgeView.setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
        }
        titleView.text = title
        addressView.text = address
        addressView.visibility = if (address.isEmpty()) View.GONE else View.VISIBLE
        chipsFlow.setChips(chips)
        chipsFlow.visibility = if (chips.isEmpty()) View.GONE else View.VISIBLE
        ctaView.text = cta
        ctaView.visibility = if (cta.isEmpty()) View.GONE else View.VISIBLE
        setOnClickListener { onOk?.invoke(this) }
        if (longPressEnabled) {
            setOnLongClickListener {
                onLongPress?.invoke(this)
                true
            }
        } else {
            setOnLongClickListener(null)
        }
        with(M3Focus) { applyM3CardFocus(container, focusScale = M3Focus.FULL_WIDTH_CARD_FOCUS_SCALE) }
    }

    /** applyM3CardFocus 接管 OnFocusChangeListener——键位条联动走本内部钩子旁路（不互斥）。 */
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        // 焦点卡底色 tint（M9 §2.2 D6 附钉死 accent-dim token；EmptyGuideView 同款双路并存）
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
        const val BADGE_W_DP = 76 // 徽章块（留足 WEBDAV 六字符左右内边距，BUG-BB-11）
        const val BADGE_H_DP = 56
        const val BADGE_GAP_DP = 16
        const val BADGE_STROKE_DP = 1
        const val BADGE_RADIUS_DP = 6
        const val ADDRESS_GAP_DP = 4
        const val CHIPS_GAP_DP = 10
        const val CTA_GAP_DP = 16
    }
}

/**
 * 信息 chips wrap 流式行（Task 5 富卡分区②，internal 供 [ServerCardView] 与
 * [ResourceRowView] 的添加卡复用）：子 chip 逐个左排、超宽换行（单行 LinearLayout 会把溢出
 * chip 挤出视口——chips 数最多五枚+长文案「上次浏览 x 天前」，wrap 是 spec §2.3 钉面形态）。
 * 零平滑/零动画（信息行静态）。
 */
internal class ChipFlowLayout(context: Context) : ViewGroup(context) {

    private val chipGapPx = context.dp(CHIP_GAP_DP)
    private val rowGapPx = context.dp(ROW_GAP_DP)

    /** 重建 chips 子视图（点标记=自绘 8dp 圆点 View，不用「●」字符——G7 纪律）。 */
    fun setChips(chips: List<ServerCardView.Chip>) {
        removeAllViews()
        for (chip in chips) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(ContextCompat.getColor(context, R.color.m3_divider))
                    cornerRadius = context.dp(CHIP_RADIUS_DP).toFloat()
                }
                val padH = context.dp(CHIP_PAD_H_DP)
                val padV = context.dp(CHIP_PAD_V_DP)
                setPadding(padH, padV, padH, padV)
                chip.dotColorRes?.let { res ->
                    addView(View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(ContextCompat.getColor(context, res))
                        }
                    }, MarginLayoutParams(
                        context.dp(DOT_SIZE_DP), context.dp(DOT_SIZE_DP),
                    ).apply { rightMargin = context.dp(DOT_GAP_DP) })
                }
                addView(TextView(context, null, 0, R.style.M3Text_Caption).apply {
                    text = chip.text
                    setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
                    maxLines = 1
                })
            }
            addView(row)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0
        var rowHeight = 0
        var totalHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val lp = child.layoutParams as MarginLayoutParams
            val w = lp.leftMargin + child.measuredWidth + lp.rightMargin
            val h = lp.topMargin + child.measuredHeight + lp.bottomMargin
            if (x > 0 && x + w > maxW) { // 换行（首枚超宽也放下——单枚恒占一行）
                totalHeight += rowHeight + rowGapPx
                x = 0
                rowHeight = 0
            }
            x += w + chipGapPx
            rowHeight = maxOf(rowHeight, h)
        }
        totalHeight += rowHeight
        setMeasuredDimension(maxW, totalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0
        var y = 0
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val lp = child.layoutParams as MarginLayoutParams
            val w = lp.leftMargin + child.measuredWidth + lp.rightMargin
            val h = lp.topMargin + child.measuredHeight + lp.bottomMargin
            if (x > 0 && x + w > maxW) {
                y += rowHeight + rowGapPx
                x = 0
                rowHeight = 0
            }
            child.layout(
                x + lp.leftMargin, y + lp.topMargin,
                x + lp.leftMargin + child.measuredWidth, y + lp.topMargin + child.measuredHeight,
            )
            x += w + chipGapPx
            rowHeight = maxOf(rowHeight, h)
        }
    }

    override fun generateDefaultLayoutParams(): MarginLayoutParams =
        MarginLayoutParams(MarginLayoutParams.WRAP_CONTENT, MarginLayoutParams.WRAP_CONTENT)

    private companion object {
        const val CHIP_GAP_DP = 6
        const val ROW_GAP_DP = 4
        const val CHIP_RADIUS_DP = 6
        const val CHIP_PAD_H_DP = 8
        const val CHIP_PAD_V_DP = 3
        const val DOT_SIZE_DP = 8
        const val DOT_GAP_DP = 6
    }
}

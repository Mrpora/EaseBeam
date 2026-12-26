package io.easebeam.app.ui.home

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.ui.dp

/**
 * 发现分区头（M3-W2 Task 3 Step 2，spec §4.1「分区卡显示扫描态」；UI-13 去卡片化）：
 * DLNA/SMB 分区的轻量排印标题行（透明底 + 底部细分隔线）——扫描态文案流转由
 * [ResourceRowModel] 头行 text 直供，避免与可交互服务器卡混淆为「禁用态卡片」。
 *
 * 非 focusable（M2 分区标题行语义平移——DPAD 走焦跳过，分区头不占焦点序；邻居压暗随
 * M3Focus 同 parent 遍历自然覆盖）。
 */
class DiscoverSectionCard(context: Context) : LinearLayout(context) {

    private val textView: TextView

    init {
        orientation = VERTICAL
        val padH = context.dp(HEADER_PAD_H_DP)
        setPadding(padH, context.dp(HEADER_PAD_TOP_DP), padH, context.dp(HEADER_PAD_BOTTOM_DP))

        textView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_tertiary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END // W4 折行回归——单行语义（分区标）
        }
        addView(textView, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        ))
        addView(
            View(context).apply {
                setBackgroundColor(ContextCompat.getColor(context, R.color.m3_divider))
            },
            LayoutParams(LayoutParams.MATCH_PARENT, context.dp(HAIRLINE_DP)).apply {
                topMargin = context.dp(HAIRLINE_GAP_DP)
            },
        )
    }

    /** 绑定扫描态文案（ResourceRowModel.Row.DlnaHeader/SmbHeader.text 直供）。 */
    fun bind(text: String) {
        textView.text = text
    }

    private companion object {
        const val HEADER_PAD_H_DP = 4
        const val HEADER_PAD_TOP_DP = 12
        const val HEADER_PAD_BOTTOM_DP = 4
        const val HAIRLINE_GAP_DP = 6
        const val HAIRLINE_DP = 1
    }
}

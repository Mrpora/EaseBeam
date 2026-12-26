package io.easebeam.app.ui.browse

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.ClockView
import io.easebeam.app.ui.dp
import io.easebeam.app.R

/**
 * 浏览页顶部面包屑栏（M3-W3 Task 4；spec §4.5/p5 稿 .sb 带）：
 *
 * - 左=路径面包屑（单行 Spannable）：非当前段 text_secondary 常规、当前段（末段）
 *   text_primary 加重（StyleSpan BOLD——CustomTypefaceSpan 系 API 28+，minSdk 21
 *   不可达，假粗体披露）、「 / 」分隔段 m3_browse_crumb_sep（#37434B，spec §4.5）；
 *   单行 END 截断（现状 browseTitle maxLines=1 ellipsize=END 口径平移——DLNA objectId
 *   段超宽场景同现状诚实截断）；
 * - 右=源信息行「N 项 · 协议 · IP」（BodyS disabled 色面——p5 稿 .srcline；文本由
 *   M3BrowseActivity 以 lan_entry_count+[BrowseModel.statusTail] 拼装）；
 * - 高度=m3_statusbar_height 96dp（p5 稿 .sb 带高），水平 padding=m3_page_margin 72dp
 *   （spec §2.3 页面左右安全边距）。
 *
 * 编程式构建无 layout XML（W1 纪律）；颜色一律 ContextCompat.getColor（W3 ①席 M-1）。
 */
class BreadcrumbBar(context: Context) : LinearLayout(context) {

    private val crumbView: TextView
    private val sourceView: TextView

    init {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = resources.getDimensionPixelSize(R.dimen.m3_statusbar_height) // p5 .sb 96dp 带
        val padH = resources.getDimensionPixelSize(R.dimen.m3_page_margin)
        setPadding(padH, 0, padH, 0)

        crumbView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        sourceView = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_disabled))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END // W4 折行一致性——补尾省略防静默截断
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = context.dp(CRUMB_SOURCE_GAP_DP) }
        }
        addView(crumbView)
        addView(sourceView)
        // M12：行尾全局 24h 时钟（父容器已含 72dp 左右页边距，此处仅 16dp 推离）
        addView(ClockView(context), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = context.dp(CLOCK_GAP_DP) })
    }

    /** 内容装配（每次 renderBrowse 重入安全）：面包屑分段+右缘源信息。 */
    fun render(crumbs: List<BrowseModel.Crumb>, sourceText: String) {
        crumbView.text = buildCrumbSpan(crumbs)
        sourceView.text = sourceText
    }

    /**
     * 面包屑 Spannable：「A / B / C」——分段与分隔 range 按 join 序精确切分；当前段
     * （[BrowseModel.Crumb.isCurrent]）=primary+BOLD，其余=secondary；分隔段=sep 色。
     */
    private fun buildCrumbSpan(crumbs: List<BrowseModel.Crumb>): CharSequence {
        if (crumbs.isEmpty()) return ""
        val builder = StringBuilder()
        val ranges = ArrayList<Triple<Int, Int, BrowseModel.Crumb>>(crumbs.size)
        crumbs.forEachIndexed { i, crumb ->
            if (i > 0) builder.append(SEPARATOR)
            val start = builder.length
            builder.append(crumb.label)
            ranges.add(Triple(start, builder.length, crumb))
        }
        val spannable = SpannableString(builder)
        val secondary = ContextCompat.getColor(context, R.color.m3_text_secondary)
        val primary = ContextCompat.getColor(context, R.color.m3_text_primary)
        val sepColor = ContextCompat.getColor(context, R.color.m3_browse_crumb_sep)
        // 分隔段上色（首段之前无分隔；每处分隔 range=前段末→次段首）
        var sepStart = ranges[0].second
        for (i in 1 until ranges.size) {
            spannable.setSpan(
                ForegroundColorSpan(sepColor),
                sepStart,
                ranges[i].first,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            sepStart = ranges[i].second
        }
        for ((start, end, crumb) in ranges) {
            spannable.setSpan(
                ForegroundColorSpan(if (crumb.isCurrent) primary else secondary),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            if (crumb.isCurrent) {
                spannable.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return spannable
    }

    private companion object {
        /** 分隔形态（spec §4.5「/」分隔；含两侧空格模拟 p5 稿 margin 12px）。 */
        const val SEPARATOR = " / "

        /** 面包屑→源信息横向推离间距 24dp（p5 稿 .sb 两端布局，代码披露）。 */
        const val CRUMB_SOURCE_GAP_DP = 24

        /** 源信息→时钟横向推离间距 16dp（M12）。 */
        const val CLOCK_GAP_DP = 16
    }
}

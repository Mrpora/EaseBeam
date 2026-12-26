package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.WidthClass
import io.easebeam.app.ui.dp
import io.easebeam.app.R
import io.easebeam.app.ui.cast.CastKeycaps

/**
 * 主页底部键位条底座（M3-W2 Task 1，spec §4.1 / p2 稿 .keybar）：高 88dp
 * （m3_keybar_height），左右安全边距 72dp。
 * - 左=动态键位动词短语组（[setActions]，各行焦点变化时由行组件更新——行级接线归
 *   W2 Task 2/3；本底座默认=主页级「MENU 菜单 · 返回 切后台」）；键名=描边小盒
 *   （p2 稿 .keys b：1px 边框圆角 6 盒 14px）+动词短语 16px tertiary（p2 稿 .keys=#7B8790）；
 * - 右=常驻引导句 BodyS m3_text_disabled（AP-V4 双协议句，p2 稿 .hint=#5C6870）；
 * - 底=黑色淡出遮罩（渐变豁免②可读性语义，spec §2.1）：p2 稿 linear-gradient(180deg,
 *   rgba(11,15,18,0) 0%, rgba(11,15,18,.85) 45%)——透明顶→85% 近黑 (#0B0F12) 止于 45% 高度。
 */
class KeyBarView(context: Context) : FrameLayout(context) {

    private val hintsContainer: LinearLayout

    init {
        // 多色等距渐变（API 21 可用；positions 参数化版本系 API 29+，minSdk 21 不可用——
        // 透明→85% 黑的止点以等距三停点近似为 50%，偏离披露见 commit/TDR）
        // E-4：遮罩数组收编 CastKeycaps.FADE_SCRIM_BOTTOM 单点（原本类 GRADIENT_COLORS
        // 重复字面量——四文件同值等价替换，W3/W4 挂账清偿）
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, CastKeycaps.FADE_SCRIM_BOTTOM)

        // M9-D3（提示面层次感）：上缘 1px 分隔线——键位条与内容面分层（常驻底栏非悬浮，
        // elevation 恒 0；黑底上 1px m3_divider 提供与内容区的边界语义）
        addView(View(context).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.m3_divider))
        }, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(1)))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = context.dp(FormFactors.from(context.resources).pageMarginDp)
            setPadding(padH, 0, padH, 0)
        }

        hintsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // W4 出口实跑挤压次序修正：键位动词=功能面优先完整显示（WRAP 不让位），
        // 右侧常驻引导句=装饰性长句承接收缩（weight 1f+单行 END 截断——原次序
        // （动词组 weight 1f+引导句 WRAP）会把「继续播放」挤成「继续…」，动词语义受损）
        row.addView(hintsContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        // 右：常驻引导句（仅宽屏 ≥840dp 展示，避免 640dp/720dp 截断成「同一 Wi-Fi 下可...」）
        val ff = FormFactors.from(context.resources)
        if (ff.widthClass == WidthClass.EXPANDED) {
            row.addView(TextView(context, null, 0, R.style.M3Text_BodyS).apply {
                text = context.getString(R.string.m3_guide_persistent)
                setTextColor(ContextCompat.getColor(context, R.color.m3_text_disabled))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = context.dp(GUIDE_GAP_DP) })
        }

        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /**
     * 更新键位动词短语组（各行焦点变化时调用；Pair.first=键名——「OK」「MENU」为遥控
     * 物理键名拉丁字面量（spec §8 键名基准），「返回」类中文键名走字符串资源），
     * Pair.second=动词短语（真实对象名，反 AI 味 R9）。
     */
    fun setActions(vararg hints: Pair<String, String>) {
        hintsContainer.removeAllViews()
        hints.forEachIndexed { i, (key, verb) ->
            if (i > 0) {
                hintsContainer.addView(View(context), LinearLayout.LayoutParams(
                    0, 0,
                ).apply { marginStart = context.dp(HINT_GAP_DP) })
            }
            hintsContainer.addView(buildHint(key, verb))
        }
    }

    /** 单条提示=键名盒（Caption 14sp+m3_divider 描边圆角 6）+动词短语（BodyS tertiary）。 */
    private fun buildHint(key: String, verb: String): LinearLayout {
        val keyView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            text = key
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_primary))
            maxLines = 1 // 键名盒恒单行（同 verbView 折行防回归）
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(context.dp(CastKeycaps.KEY_BOX_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
                cornerRadius = context.dp(CastKeycaps.KEY_BOX_RADIUS_DP).toFloat()
            }
            val padH = context.dp(CastKeycaps.KEY_BOX_PAD_H_DP)
            setPadding(padH, context.dp(CastKeycaps.KEY_BOX_PAD_V_DP), padH, context.dp(CastKeycaps.KEY_BOX_PAD_V_DP))
        }
        val verbView = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            text = verb
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_tertiary))
            // W4 出口实跑用户指摘：右侧常驻引导句挤压行区时动词短语折行（「继续播放」
            // →「继续播/放」）——动词短语恒单行（短语级宽度设计内，折行即视觉缺陷）
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END // 同族折行一致性：超宽尾省略防静默截断
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(keyView)
            addView(verbView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = context.dp(KEY_VERB_GAP_DP) })
        }
    }

    private companion object {
        const val GUIDE_GAP_DP = 24
        const val HINT_GAP_DP = 34 // p2 稿 .keys gap:34px
        const val KEY_VERB_GAP_DP = 9 // p2 稿 .keys b margin-right:9px
        // E-4：遮罩数组/键帽盒四常量收编 CastKeycaps 单点（本 companion 原重复字面量删除）
    }
}

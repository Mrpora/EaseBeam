package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dp
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.M3Fonts

/**
 * 主页双排顶栏·第二排胶囊 tab 条（M9 spec §2.1，2026-12-12 设计增量 R4「胶囊式」裁决）：
 * 三枚 pill TextView=[最近播放][网络资源][直播]（A2.1 直播功能第三 tab）——前两枚复用既有键
 * m3_recent_title/m3_res_title（实现时逐字核对相同，见 task-2-report 裁量记录），第三枚
 * 新增键 m3_live_tab（直播）。
 *
 * 选中态样式（spec §2.1 / M3 §2.2 层级规则）：
 * - 未选中=bg m3_surface + 字 m3_text_secondary + Regular；
 * - 选中=m3_accent_dim 淡青填充（accent@α token 同源）+ m3_accent 青瓷描边 + **Medium 字重**
 *   （MiSans 仅 Regular/Medium，禁 bold——M2 设计 §12-10）。
 * - 获焦态与选中态分离：获焦=M3Focus.applyM3CardFocus 环挂宿主 [focusHost]
 *   （沿 RecentRowView(this, content) 同形构造惯例：宿主 container 调用侧注入）。
 *
 * 键位（spec §3 tab 条域）：
 * - DPAD ←→ =即切即换页：切 selected 并回调 [onTabSelected]（用户驱动换页回调）；
 *   **端点驻留**——最左按 ←、最右按 → 不环绕不回调，仍返回 true 消费（防焦点逃逸）。
 * - nextFocusUp 语义指向第一排设置按钮 id m9_settings_btn（按钮本体归 Task 3 创建，
 *   本组件仅声明 nextFocusUp=id——ids.xml 单点，声明先于实体是 Android 焦点惯例合法形态）。
 * - ↓=进内容区：消费在本组件（恒消费防逃逸），落点目标（该页首个可聚焦件）经
 *   [onDownRequested] 回调由 Task 3 容器（M3HomeActivity）接线。
 *
 * [selected] setter 仅切态不发回调（程序化复原路径，如 D3 默认落点重置）；用户 ←→ 驱动才回调。
 */
class TabBarView(context: Context, private val focusHost: ViewGroup) : LinearLayout(context) {

    private val formFactors = FormFactors.from(resources)
    private val tabHeightDp = formFactors.tabHeightDp
    private val tabPadHDp = if (formFactors.heightClass == HeightClass.COMPACT) TAB_PAD_H_COMPACT_DP else TAB_PAD_H_DP

    // 初始化顺序依赖（审查 Minor 2 披露）：pills（pill 视图+drawable 配对）必须声明于 selected
    // 之前——selected 属性默认值赋值会经 setter 调 applySelectionVisuals()，须先完成初始化。
    private val pills: List<Pair<PillView, GradientDrawable>> = listOf(
        buildPill(0, R.string.m3_recent_title),
        buildPill(1, R.string.m3_res_title),
        buildPill(2, R.string.m3_live_tab),
    )
    // pill 背景 GradientDrawable 所有权单点化（审查 Minor 1）：buildPill 先建 drawable 配对返回，
    // 本列表直持引用——不经 `it.background as GradientDrawable` 强转取回（解耦视角职责）。
    private val pillViews: List<TextView> = pills.map { it.first }
    private val pillDrawables: List<GradientDrawable> = pills.map { it.second }

    /** 当前选中 tab 下标（setter 仅切态不发回调——见类 KDoc；幂等短路：同值赋不重刷视觉）。 */
    var selected: Int = 0
        set(value) {
            val coerced = value.coerceIn(0, pills.lastIndex)
            if (field == coerced) return
            field = coerced
            applySelectionVisuals()
        }

    /** 用户 DPAD ←→ 换页回调（程序化 [selected] 复原不触发）。 */
    var onTabSelected: ((Int) -> Unit)? = null

    /**
     * tab 条获焦/失焦通知（M9 Task 5 ledger 义务③——keybar 动词组联动修复，spec §4
     * 「tab 条=无动词，键位条显示全局引导句」）：M3HomeActivity 接线——gain=true 时复位
     * 主页默认键位组（此前聚焦行卡的动作组滞留=h3 截图实证缺陷）。applyM3CardFocus 接管
     * pill 的 OnFocusChangeListener，故经 [PillView.onFocusChanged] 内部钩子旁路（卡族
     * 同款双路并存模式）。
     */
    var onPillFocusChanged: ((Boolean) -> Unit)? = null

    /**
     * DPAD ↓ 进内容区请求挂点（M9 Task 3 容器接线，spec §3 tab 条域「↓=进内容区」）：
     * M3HomeActivity 注入——焦点落当前选中页首个可聚焦件；**空页不移动=tab 条持焦不切**
     * （D6-a 防陷阱）：↓ 恒消费（本监听返回 true），回调体内无可聚焦件即自然零效果。
     */
    var onDownRequested: (() -> Unit)? = null

    init {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        pills.forEachIndexed { i, (pill, _) ->
            addView(pill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(tabHeightDp),
            ).apply { if (i > 0) marginStart = context.dp(TAB_GAP_DP) })
        }
        applySelectionVisuals()
    }

    /** 请求焦点到当前选中 tab（tab 条获焦态=焦点环落选中 tab——spec §2.1）。 */
    fun focusSelectedTab() {
        pillViews.getOrNull(selected)?.requestFocus()
    }

    /** 按选中态与获焦态刷新三枚 pill 的底/描边/字色/字重（获焦时隐去内描边，避免双蓝框）。 */
    private fun applySelectionVisuals() {
        pillViews.forEachIndexed { i, pill ->
            val isSel = i == selected
            val isFoc = pill.isFocused
            val d = pillDrawables[i]
            d.setColor(
                if (isSel) ContextCompat.getColor(context, R.color.m3_accent_dim)
                else ContextCompat.getColor(context, R.color.m3_surface),
            )
            d.setStroke(
                context.dp(TAB_STROKE_DP),
                when {
                    isFoc -> Color.TRANSPARENT
                    isSel -> ContextCompat.getColor(context, R.color.m3_accent)
                    else -> ContextCompat.getColor(context, R.color.m3_divider)
                },
            )
            pill.setTextColor(
                if (isSel) ContextCompat.getColor(context, R.color.m3_text_primary)
                else ContextCompat.getColor(context, R.color.m3_text_secondary),
            )
            pill.typeface =
                if (isSel) M3Fonts.medium(context) else M3Fonts.regular(context)
        }
    }

    /** 单枚 pill：focusable+触控点击切页+DPAD ←→ 消费（端点驻留）+M3Focus 环挂宿主；返回 视图+背景 drawable 配对。 */
    private fun buildPill(index: Int, textRes: Int): Pair<PillView, GradientDrawable> {
        val drawable = GradientDrawable().apply {
            cornerRadius = context.dp(tabHeightDp / 2).toFloat()
        }
        val pill = PillView(context).apply {
            text = context.getString(textRes)
            gravity = Gravity.CENTER
            maxLines = 1
            isFocusable = true
            isClickable = true
            background = drawable
            val padH = context.dp(tabPadHDp)
            setPadding(padH, 0, padH, 0)
            // 触控点击（QA-3 BB-09）：直接切换对应 tab 并回调容器
            setOnClickListener {
                if (index != selected) {
                    selected = index
                    onTabSelected?.invoke(index)
                }
                if (isFocusableInTouchMode) requestFocus()
            }
            // DPAD ←→ 即切即换页；端点驻留（不环绕不回调）也返回 true 消费——spec §2.1
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                ) {
                    val next = TabBarMath.tabIndexAfterKey(
                        selected, keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, pills.size,
                    )
                    if (next != selected) {
                        selected = next
                        // 焦点跟随选中（spec §2.1「获焦=焦点环落当前选中 tab」——←→ 即切即换
                        // 页后环带落新选中 pill；M9 Task 5 补齐，D2「焦点停在 tab 条」不受影响）
                        pillViews.getOrNull(next)?.requestFocus()
                        onTabSelected?.invoke(next)
                    }
                    true
                } else if (event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                ) {
                    // ↓=进内容区（容器接线回调）；空页不移动=持焦（spec §3/§4 tab 条域，D6-a）——
                    // 恒消费防焦点逃逸到键位条等下方非内容件
                    onDownRequested?.invoke()
                    true
                } else {
                    false
                }
            }
            // 获焦=M3Focus 焦点环（历史卡同款契约；宿主=构造参 focusHost，描述外扩越界绘制由宿主关裁切承接）。
            // M9-D1 ③席：环带圆角=pill 全圆角（高/2）——旧默认 13dp 矩形环叠 pill 上环缘切过胶囊弧边
            with(M3Focus) { applyM3CardFocus(focusHost, cornerRadiusPx = context.dp(tabHeightDp / 2)) }
            // 第一排设置按钮（Task 3 实体）——id 先行声明（res/values/ids.xml），↑ 对称回跳（D6-j）
            nextFocusUpId = R.id.m9_settings_btn
            focusNotifier = { gain ->
                applySelectionVisuals()
                onPillFocusChanged?.invoke(gain)
            }
        }
        return pill to drawable
    }

    private companion object {
        const val TAB_GAP_DP = 12
        const val TAB_PAD_H_DP = 28
        const val TAB_PAD_H_COMPACT_DP = 18
        const val TAB_STROKE_DP = 1
    }
}

/**
 * tab 条 ←→ 纯函数（端点驻留语义单点）：右=true 时 index+1、左=true 时 index-1，
 * 结果钳到 [0, count-1]——越界端点返回原值（不环绕），端点驻留单测钉此函数
 * （TabBarMathTest）。
 */
object TabBarMath {
    /** 返回按键后的选中下标；端点（最左按左/最右按右）驻留返回原值。 */
    fun tabIndexAfterKey(index: Int, right: Boolean, count: Int): Int =
        (if (right) index + 1 else index - 1).coerceIn(0, count - 1)
}

/**
 * tab pill 载体（包内私有）：applyM3CardFocus 接管 OnFocusChangeListener 后，获焦/失焦
 * 通知经 [onFocusChanged] 内部钩子旁路（ServerCardView 卡族同款双路并存模式）——供
 * [TabBarView.onPillFocusChanged] 键位条联动（M9 Task 5 ledger 义务③）。
 */
private class PillView(context: Context) : TextView(context, null, 0, R.style.M3Text_BodyM) {

    /** 获焦/失焦旁路通知（宿主 TabBarView 转接 onPillFocusChanged）。 */
    var focusNotifier: ((Boolean) -> Unit)? = null

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        focusNotifier?.invoke(gainFocus)
    }
}

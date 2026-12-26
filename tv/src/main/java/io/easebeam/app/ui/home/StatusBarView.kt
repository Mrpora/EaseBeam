package io.easebeam.app.ui.home

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dp
import io.easebeam.app.R

/**
 * 主页状态三态（spec §4.1 状态胶囊）。包级顶层（plan 测试骨架以无限定名引用）。
 * sealed 消费方=StatusBarView/M3HomeActivity。
 */
sealed class HomeState {
    /** 等待投屏：设备名取 Prefs.deviceName（M1 既有键，MainActivity.refreshStatus 同源）。 */
    data class Waiting(val deviceName: String) : HomeState()

    /** 投屏中：连接方名数据源=W6+ AirPlay ReceiverSession（M1/M2 DLNA 会话无此字段）。 */
    data class Casting(val peerName: String) : HomeState()

    /** 无网络：CastBus.lanIp 为空（CastBus「网络未就绪为 null」语义）。 */
    object NoNetwork : HomeState()
}

/**
 * 主页状态带（M3-W2 Task 1，spec §4.1 / p2 稿 .statusbar）：高 96dp（m3_statusbar_height），
 * M12 起 start 安全边距 72dp（m3_page_margin）、end 0（右端紧邻设置按钮，ClockView 归
 * M3HomeActivity row1 装配）。**M9 起两段**（M9 spec §2.1 双排顶栏第一排 +
 * 修订 L3「状态带右端时钟移除」——2026-12-12 设计增量）：
 * - 左=品牌字标 Logo（M12 spec §4.2：ImageView `ic_brand_wordmark` 高约 30dp/宽≈54dp，
 *   contentDescription=m3_app_brand）+副标 BodyS m3_text_disabled（产品语 m3_app_subtitle）；
 * - 右=状态胶囊（m3_surface 底+m3_divider 描边圆角 999）——内点 View+文案（p2 稿 .pill：
 *   dot span 12px 圆点与文案分离，呼吸动画归点 View 而非文案）；gravity=END——第一排右端
 *   与设置按钮（Task 3 装配，本组件外）相邻。原右端时钟随 L3 移除（Handler 刷新链同步退役）。
 *   设置按钮归 M3HomeActivity row1 装配（本组件不承载，保持纯状态胶囊职责）。
 *
 * 三态数据源（接线归 [M3HomeActivity]，本组件只消费 [HomeState] 渲染）：
 * - Waiting(deviceName)：呼吸点=accent 实心圆，alpha .55↔1 / 2.4s 循环（§5.2 主页唯一品牌层；
 *   p2 稿 @keyframes breath 2.4s ease-in-out）；
 * - Casting(peerName)：绿点=accent 实心圆稳定不呼吸（spec §4.1「连接中绿点」）；
 * - NoNetwork：灰点=空心圆环 m3_text_disabled（spec §4.1「灰点 error 前缀态」）。
 *
 * 文案双通道（诚实披露）：纯映射 [StatusText.of] 走 JVM 可测的默认模板常量
 * （[StatusText.Templates.DEFAULTS]，与 values/strings.xml 的 m3_state_* 逐字一致——
 * 漂移由 StatusBarStateTest 的 ground truth 断言+W4 出口截图核对兜底）；View 渲染经
 * [StatusText.Templates.from] 读资源（运行时唯一文案源，键不落死键）。
 */
class StatusBarView(context: Context) : LinearLayout(context) {

    /**
     * 状态文案纯映射（JVM 可测，StatusBarStateTest ground truth）：text 含点符前缀
     * （「● 」/「○ 」=1 字符+空格，静态字符——动画归 View 层点 View）；View 渲染用
     * [body]（去前缀）。breathing=呼吸点；dotFilled=false=空心灰点（NoNetwork）。
     */
    data class StatusText(val text: String, val breathing: Boolean, val dotFilled: Boolean = true) {
        /** 去点符前缀的正文（前缀恒为 2 字符：点符+空格）。 */
        val body: String get() = text.substring(DOT_PREFIX_LEN)

        companion object {
            private const val DOT_PREFIX_LEN = 2

            /**
             * 三态映射。默认模板=DEFAULTS 常量（与 strings.xml 逐字一致，JVM 测试钉死
             * 文案格式）；View 路径传 [Templates.from]（资源构造）。
             */
            fun of(state: HomeState, tpl: Templates = Templates.DEFAULTS): StatusText = when (state) {
                is HomeState.Waiting ->
                    StatusText("● " + String.format(tpl.waiting, state.deviceName), breathing = true)
                is HomeState.Casting ->
                    StatusText("● " + String.format(tpl.casting, state.peerName), breathing = false)
                HomeState.NoNetwork ->
                    StatusText("○ " + tpl.noNetwork, breathing = false, dotFilled = false)
            }
        }
    }

    /** 三态正文模板（waiting/casting 各一 %s 占位；noNetwork 无占位）。 */
    data class Templates(val waiting: String, val casting: String, val noNetwork: String) {
        companion object {
            /** 与 values/strings.xml m3_state_* 逐字一致（spec §4.1 三态文案）。 */
            val DEFAULTS = Templates(
                waiting = "正在等待投屏 · %s",
                casting = "%s 正在投屏",
                noNetwork = "无网络",
            )

            /** 运行时文案源=D3 资源（values/ 中文直写）。 */
            fun from(context: Context) = Templates(
                waiting = context.getString(R.string.m3_state_waiting),
                casting = context.getString(R.string.m3_state_casting),
                noNetwork = context.getString(R.string.m3_state_no_network),
            )
        }
    }

    private val dotView: View
    private val dotFill = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ContextCompat.getColor(context, R.color.m3_accent))
    }
    private val dotHollow = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(android.graphics.Color.TRANSPARENT)
        setStroke(context.dp(2), ContextCompat.getColor(context, R.color.m3_text_disabled))
    }
    private val statusLabel: TextView

    private var breathing = false
    private var breathAnim: ObjectAnimator? = null

    /** 系统「减少动画」（animator 时长缩放=0）→呼吸降静态首帧（§5.3-5；W4 出口 U9 全量核对）。 */
    private val animationsEnabled: Boolean = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) > 0f

    // 时钟：M9 L3 移除（原 30s Handler 刷新链随钟退役——见类 KDoc）

    init {
        val ff = FormFactors.from(resources)
        val isCompactHeight = ff.heightClass == HeightClass.COMPACT
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        // start 页边距随 FormFactors 响应式收缩，end 0——右端紧邻设置按钮
        val padH = context.dp(ff.pageMarginDp)
        setPadding(padH, 0, 0, 0)

        // 左：品牌字标 Logo+副标（M12 spec §4.2）；窄屏（!showAppSubtitle）隐藏副标防重叠
        val brand = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setBaselineAligned(false) // M12：Logo ImageView 无基线，改垂直居中对齐
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_brand_wordmark)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = context.getString(R.string.m3_app_brand)
            }, LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                context.dp(if (isCompactHeight) BRAND_LOGO_COMPACT_HEIGHT_DP else BRAND_LOGO_HEIGHT_DP),
            ))
            addView(TextView(context, null, 0, R.style.M3Text_BodyS).apply {
                text = context.getString(R.string.m3_app_subtitle)
                setTextColor(ContextCompat.getColor(context, R.color.m3_text_disabled))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = if (ff.showAppSubtitle) View.VISIBLE else View.GONE
            }, LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = context.dp(BRAND_GAP_DP) })
        }

        // 右：状态胶囊宿主（weight=1f 承接剩余宽度，内嵌 WRAP_CONTENT 胶囊右对齐——
        // 窄屏下先收缩胶囊并尾部省略，永不挤压品牌 Logo 也永不与品牌重叠）
        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.m3_surface))
                setStroke(context.dp(PILL_STROKE_DP), ContextCompat.getColor(context, R.color.m3_divider))
                cornerRadius = context.dp(PILL_RADIUS_DP).toFloat()
            }
            val padV = context.dp(if (isCompactHeight) PILL_PAD_V_COMPACT_DP else PILL_PAD_V_DP)
            val padH2 = context.dp(if (isCompactHeight) PILL_PAD_H_COMPACT_DP else PILL_PAD_H_DP)
            setPadding(padH2, padV, padH2, padV)
            dotView = View(context).apply {
                background = dotFill
                visibility = View.GONE // 首次 render 前不渲染（onResume 即首个 render）
            }
            addView(dotView, LayoutParams(context.dp(DOT_SIZE_DP), context.dp(DOT_SIZE_DP)))
            statusLabel = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
                visibility = View.GONE
                maxLines = 1 // W4 折行回归——单行语义（状态胶囊）
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            addView(statusLabel, LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = context.dp(DOT_GAP_DP) })
        }
        val pillHost = FrameLayout(context).apply {
            addView(pill, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END,
            ))
        }

        addView(brand, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        // M9 §2.1：胶囊居第一排右端（与设置按钮相邻——按钮归 row1 装配侧）
        addView(pillHost, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = context.dp(PILL_START_GAP_DP)
            marginEnd = context.dp(PILL_END_GAP_DP)
        })
    }

    /** 三态渲染（数据源接线方=M3HomeActivity.currentHomeState）。 */
    fun render(state: HomeState) {
        val s = StatusText.of(state, Templates.from(context))
        statusLabel.text = s.body
        statusLabel.visibility = View.VISIBLE
        dotView.visibility = View.VISIBLE
        breathing = s.breathing
        dotView.background = if (s.dotFilled) dotFill else dotHollow
        syncBreath()
    }

    private fun syncBreath() {
        val shouldRun = breathing && isAttachedToWindow && animationsEnabled
        if (shouldRun && breathAnim == null) {
            dotView.alpha = BREATH_MIN_ALPHA
            breathAnim = ObjectAnimator.ofFloat(dotView, View.ALPHA, BREATH_MIN_ALPHA, 1f).apply {
                // 2.4s 全循环=.55→1→.55（p2 稿 @keyframes breath）：半程 1.2s REVERSE
                duration = BREATH_HALF_MS
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator() // ease-in-out（p2 稿）
                start()
            }
        } else if (!shouldRun && breathAnim != null) {
            breathAnim!!.cancel()
            breathAnim = null
            dotView.alpha = 1f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncBreath()
    }

    override fun onDetachedFromWindow() {
        breathAnim?.let { it.cancel(); breathAnim = null }
        super.onDetachedFromWindow()
    }

    private companion object {
        /** 呼吸点：2.4s 全循环的半程（.55→1），REVERSE 拼 1→.55。 */
        const val BREATH_HALF_MS = 1_200L
        const val BREATH_MIN_ALPHA = 0.55f

        /** M12 品牌字标 Logo 高约 30dp（紧凑高度档 26dp；宽按 720:402 比例≈54/47dp）。 */
        const val BRAND_LOGO_HEIGHT_DP = 30
        const val BRAND_LOGO_COMPACT_HEIGHT_DP = 26
        const val BRAND_GAP_DP = 14
        const val PILL_START_GAP_DP = 12
        const val PILL_END_GAP_DP = 8
        const val PILL_STROKE_DP = 1
        const val PILL_RADIUS_DP = 500 // 胶囊 999（spec §2.3）
        const val PILL_PAD_V_DP = 14
        const val PILL_PAD_V_COMPACT_DP = 8
        const val PILL_PAD_H_DP = 26
        const val PILL_PAD_H_COMPACT_DP = 16
        const val DOT_SIZE_DP = 12
        const val DOT_GAP_DP = 12
    }
}

package io.easebeam.app.ui.home

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import io.easebeam.app.R
import io.easebeam.app.ui.px

/**
 * 空态「光聚」静态首帧变体（M3-W2 Task 4，spec §4.1/§3.3 路由表末行/§5.2 注）：三层同心
 * 径向渐变静态图层（[GradientDrawable] RADIAL，plan Step 1），同心锚点=水平居中、垂直
 * **20%**（M12 v1.18：原 46% 上移至 20%，使品牌图标位于首启欢迎卡上方可见区；p3 稿
 * `.lumen{left:50%;top:46%;translate(-50%,-50%)}` 为 M9 光聚口径），**零动画**（D7：主页
 * 空态=静态首帧，品牌层动效仅接收页——§5.2 注「静态首帧不占品牌层计数」，§5.3-3
 * 「光斑=径向渐变静态图层」豁免③品牌语义，α≤20% 低透明层不计 accent 面积）。
 *
 * 几何（p3 稿 px@1080 设计稿按 dp 口径 1:1——dimens_m3.xml 头注同源；层径 token
 * m3_lumen_layer_*）：
 * - 大层 640：accent α14% → α5%（p3 停点 42%）→ 透明（68%）；
 * - 中层 400：accent α20% → α6%（40%）→ 透明（66%）；
 * - 小层 220：主文字白 α10% → accent α12%（50%）→ 透明（72%）。
 *
 * Android 实现口径披露：CSS 版渐变半径=farthest-corner（方形盒对角半长）+显式停点
 * （42%/68% 等）；[GradientDrawable] 等距三色分布（[GradientDrawable.setColors] 单参版
 * API 21 可用；带 positions 版 API 29+，minSdk 21 不可用——KeyBarView 黑色淡出遮罩同款
 * 披露）+ gradientRadius=层外接圆半径（层尺寸半长）。停点折算进半径口径：透明止点
 * 68%×对角半长≈48%×层径 ≈ 本实现的 50%（等距中停点），视觉偏差 ≤5% 层径且属低透明
 * 软光斑不敏感面（p2 稿静态示意同族 α 更低）。
 *
 * W4 复用契约：本类=接收页动态版的静态基类——[startBreath] 为待机呼吸挂钩（§4.2 待机
 * 态：scale 1↔1.055 / 2.8s ease-in-out / 三层 delay 0/.4/.8s 错峰照 p3 稿；只动 scale=
 * §5.3-1 红线合规），**主页空态不调用**（零动画红线，plan 硬约束）；W4 接入时须按
 * §5.3-5 在调用侧处理「减少动画」降级（钩子不内检——降级判据属页面装配条件）。
 */
class LumenIdleView(context: Context) : FrameLayout(context) {

    /** 三层同心光斑（大→小；添加顺序即 z 序——小层最上，p3 稿 DOM 同构）。 */
    private val layers: List<View> = listOf(
        buildLayer(
            R.dimen.m3_lumen_layer_large,
            alpha(R.color.m3_accent, LARGE_ALPHA),
            alpha(R.color.m3_accent, LARGE_MID_ALPHA),
            alpha(R.color.m3_accent, 0),
        ),
        buildLayer(
            R.dimen.m3_lumen_layer_medium,
            alpha(R.color.m3_accent, MEDIUM_ALPHA),
            alpha(R.color.m3_accent, MEDIUM_MID_ALPHA),
            alpha(R.color.m3_accent, 0),
        ),
        buildLayer(
            R.dimen.m3_lumen_layer_small,
            alpha(R.color.m3_text_primary, SMALL_ALPHA),
            alpha(R.color.m3_accent, SMALL_MID_ALPHA),
            alpha(R.color.m3_accent, 0),
        ),
    )

    /** W4 呼吸动画持有（主页路径恒 null=零动画；[startBreath] 才创建）。 */
    private var breathAnimators: List<ObjectAnimator>? = null

    /**
     * M12 动态品牌图标（spec §4.2）：与开屏同一无框核心图标（光束+光点，径向渐隐），
     * 96dp（v1.18；原 120dp），与三层光斑同锚点 (w/2, h*0.20) 居中；z 序在光斑之上。静态终帧起步，
     * 常亮微动仅由 [setBrandAnimated] 启停（[startBreath] 仍不调用，不叠加第二套循环）。
     */
    private val brandMarkView: BrandMarkView = BrandMarkView(context).apply {
        // 嵌入待机面：ambient 状态恒 0（页面底色+三层光斑自持），核心静帧由默认参数给出
        ambientAlpha = 0f
        beamProgress = 1f
        initBurst = 0f
        pulse = 1f
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
    }

    init {
        clipChildren = false
        clipToPadding = false
        for (layer in layers) addView(layer) // 尺寸 LayoutParams 已在 buildLayer 携带
        val brandSize = resources.getDimensionPixelSize(R.dimen.m3_lumen_brand_mark)
        addView(brandMarkView, LayoutParams(brandSize, brandSize)) // 后置=z 序最上（光斑之上）
    }

    /** 单层装配：方形 View+RADIAL 渐变底（start=中心/mid/edge=透明，半径=层外接圆半径）。 */
    private fun buildLayer(sizeDimenRes: Int, centerColor: Int, midColor: Int, edgeColor: Int): View {
        val size = resources.getDimensionPixelSize(sizeDimenRes)
        return View(context).apply {
            layoutParams = LayoutParams(size, size)
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                setColors(intArrayOf(centerColor, midColor, edgeColor)) // 等距分布（API 21 口径，见类 KDoc 披露）
                setGradientRadius(size / 2f)
            }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // 同心锚点摆位（v1.18 主页待机 top:20%+translate(-50%,-50%)；原 p3 稿 46%）：覆盖 FrameLayout 默认
        // 左上摆位——三层中心对齐（cx, cy）；每次 layout 重算（幂等，容器尺寸变化跟随）
        val cx = (right - left) / 2
        val cy = ((bottom - top) * CENTER_Y_RATIO).toInt()
        for (layer in layers) {
            val half = layer.measuredWidth / 2
            layer.layout(cx - half, cy - half, cx + half, cy + half)
        }
        // M12：品牌图标与三层光斑同心（同锚点 (w/2, h*CENTER_Y_RATIO)，96dp；锚点上移
        // 使图标/光源点位于首启欢迎卡上方可见区，不被卡片遮挡）
        val brandHalf = brandMarkView.measuredWidth / 2
        brandMarkView.layout(cx - brandHalf, cy - brandHalf, cx + brandHalf, cy + brandHalf)
    }

    /**
     * M12 动态品牌图标启停（spec §4.2 生命周期）：仅光源点局部微呼吸（0.9↔1.08 /
     * 2.8s ease-in-out 往复）；[M3Motion.reducedMotion] 时保持静态帧（BrandMarkView
     * 内检降级）。可见性判定（idle && 当前最近播放 tab && resumed）归 M3HomeActivity。
     */
    fun setBrandAnimated(animate: Boolean) {
        if (animate) brandMarkView.startIdleLoop() else brandMarkView.stopLoop()
    }

    /**
     * 待机呼吸挂钩（**W4 接收页用，主页空态不调用**——本类主页路径零动画）：三层
     * scale 1↔1.055（§4.2 待机态）/ 2.8s ease-in-out 无限往复 / delay 0/.4/.8s 错峰
     * （p3 稿 animation-delay）。pivot=层默认中心（同心锚点）。重复调用幂等。
     */
    fun startBreath() {
        if (breathAnimators != null) return
        // §4.2 待机呼吸曲线=ease-in-out（0.42,0,0.58,1 标准贝塞尔；PathInterpolator API 21+）
        val easeInOut = PathInterpolator(0.42f, 0f, 0.58f, 1f)
        breathAnimators = layers.mapIndexed { i, layer ->
            val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, BREATH_SCALE_MAX)
            val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, BREATH_SCALE_MAX)
            ObjectAnimator.ofPropertyValuesHolder(layer, scaleX, scaleY).apply {
                duration = BREATH_DURATION_MS
                interpolator = easeInOut
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                startDelay = i * BREATH_STAGGER_MS
                start()
            }
        }
    }

    /** 停止呼吸回静态首帧（W4 态切换/降级入口；主页路径不涉及）。 */
    fun stopBreath() {
        breathAnimators?.forEach { it.cancel() }
        breathAnimators = null
        layers.forEach {
            it.animate().cancel()
            it.scaleX = 1f
            it.scaleY = 1f
        }
    }

    override fun onDetachedFromWindow() {
        // 兜底收尾（RecentRowView.postToUi 同族纪律——动画不越过生命周期）
        stopBreath()
        super.onDetachedFromWindow()
    }

    /** token 色+α% 组装（α 值按 §4.2 百分比直书，255 满标换算）。 */
    private fun alpha(colorRes: Int, alphaPercent: Int): Int =
        ColorUtils.setAlphaComponent(
            ContextCompat.getColor(context, colorRes),
            255 * alphaPercent / 100,
        )

    private companion object {
        /** 同心锚点纵位（v1.18：20%，位于首启欢迎卡上方可见区；原 p3 稿 46%）。 */
        const val CENTER_Y_RATIO = 0.20f

        /** §4.2 待机呼吸（dur-lumen 2.8s / scale 1↔1.055；p3 稿 delay .4s 错峰）。 */
        const val BREATH_DURATION_MS = 2_800L
        const val BREATH_SCALE_MAX = 1.055f
        const val BREATH_STAGGER_MS = 400L

        /** 三层 α 口径（p3 稿：大 α14%/α5%，中 α20%/α6%，小 白 α10%/accent α12%）。 */
        const val LARGE_ALPHA = 14
        const val LARGE_MID_ALPHA = 5
        const val MEDIUM_ALPHA = 20
        const val MEDIUM_MID_ALPHA = 6
        const val SMALL_ALPHA = 10
        const val SMALL_MID_ALPHA = 12
    }
}

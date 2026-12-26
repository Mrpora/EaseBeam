package io.easebeam.app.ui.cast

import android.animation.Animator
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
import io.easebeam.app.ui.M3Motion

/**
 * 接收页「光聚」动态光斑（M3-W4 Task 1，spec §5.2 dur-lumen/p3 稿帧 1-2）——全 app
 * **唯一品牌层动效**（§5.2 注：主页空态静态首帧不构成品牌层；§5.3-7 三层同心计单一
 * 合成品牌元素）。
 *
 * 手法复用 W2 [io.easebeam.app.ui.home.LumenIdleView]（**读不改**——该类 final 且任务
 * 书钉面「参考读不改」，本类独立重实现同款渐变层手法：GradientDrawable RADIAL 三色等距
 * + gradientRadius=层外接圆半径+同心锚点=水平居中/垂直 46%；停点折算披露同源——CSS
 * farthest-corner+显式停点 vs 等距三停点，视觉偏差 ≤5% 层径的低透明软光斑不敏感面）。
 *
 * 三段动效（plan Task 1 Produces 钉面；全部 scale/alpha——§5.3-1/3 红线合规：光斑=
 * 径向渐变静态图层的 scale/alpha 变换，零 blur、零 width/height/top/left 动画）：
 * - [breathe]：待机三层呼吸 scale 1↔1.055+view alpha .5↔1 / 2.8s ease-in-out infinite /
 *   三层错峰 delay 0/.4/.8s（p3 稿 @keyframes breath 含 opacity——W2 静态基类 startBreath
 *   只动 scale，本类按 W4 plan 钉面补 alpha 轴）；
 * - [gather]：连接中单层收拢 scale .92↔1+alpha .8↔1 / 1.2s ease-in-out 往复（p3 稿
 *   @keyframes gather 同含 opacity；层径 280dp=m3_lumen_layer_gather）；
 * - [bloomToContent]：已连接「光斑化作内容」——260ms 整体淡出→回调切内容区（Task 2
 *   镜像/音频内容区承接；本 Task 1 骨架已接线消费）。
 *
 * 「减少动画」降级（§5.3-5，W4 Task 3 终装）：三段在 [M3Motion.reducedMotion]
 * （animator 时长缩放==0）下**类内显式降级**（Task 3 落点改派——原 Task 1 契约
 * 「调用侧改派」废止，plan Task 3 Modify 清单钉面本类「降级」）：
 * - [breathe]/[gather]：**必须显式分支**——infinite repeat × 0 时长=框架缩放下每帧
 *   全程翻转（repeatMode REVERSE 死循环频闪+CPU 空耗），不存在「自然瞬时完成」；
 *   降级=只摆静态首帧不起 animator（ensureSegment 已置终态属性，直接 return）。
 * - [bloomToContent]：**显式分支**——内容区切换依赖动画 end 回调（面板互换跨帧等待），
 *   降级=cancel 段+整层置 bloom 终态 alpha 0+回调**同步直派**（框架缩放下 end 虽也
 *   会在下一帧触发，但内容切换不应等帧；同步直派后终态与自然路径逐属性一致：
 *   animators 清、段旗 NONE、整层 alpha 0）。
 */
class LumenView(context: Context) : FrameLayout(context) {

    /** 待机三层（大→小；z 序=添加序，小层最上，p3 稿 DOM 同构）。 */
    private val idleLayers: List<View> = listOf(
        buildLayer(
            R.dimen.m3_lumen_layer_large,
            alpha(R.color.m3_accent, LARGE_ALPHA),
            alpha(R.color.m3_accent, LARGE_MID_ALPHA),
        ),
        buildLayer(
            R.dimen.m3_lumen_layer_medium,
            alpha(R.color.m3_accent, MEDIUM_ALPHA),
            alpha(R.color.m3_accent, MEDIUM_MID_ALPHA),
        ),
        buildLayer(
            R.dimen.m3_lumen_layer_small,
            alpha(R.color.m3_text_primary, SMALL_ALPHA),
            alpha(R.color.m3_accent, SMALL_MID_ALPHA),
        ),
    )

    /** 连接中收拢单层（p3 稿 .lumen.connecting：白 α22%→accent α22% 45%→透明 70%）。 */
    private val gatherLayer: View = buildLayer(
        R.dimen.m3_lumen_layer_gather,
        alpha(R.color.m3_text_primary, GATHER_ALPHA),
        alpha(R.color.m3_accent, GATHER_ALPHA),
    )

    /** 在跑动效持有（段间互斥——换段先 cancel；detach 兜底收尾）。 */
    private var animators: List<Animator>? = null

    /**
     * 当前段（M-1 修复：显式段枚举——①席审查指摘旧「层可见性+animators≠null」代理闸
     * 在 bloom 窗口期失真：bloom 只 cancel 旧段不摆层，260ms 内 breathe()/gather() 误判
     * 「仍在呼吸」早退→旧 bloom 自然跑完 onBloomed→Idle 态渲染出镜像骨架+整层 alpha
     * 滞留 0。段旗为准后 breathe/gather 在 BLOOM 期恒非幂等命中→cancel-and-restart）。
     */
    private var segment: Segment = Segment.NONE

    /** 动效段（互斥；幂等闸与 onAnimationEnd 守卫的唯一判据——不用可见性代理）。 */
    private enum class Segment { NONE, BREATHE, GATHER, BLOOM }

    init {
        clipChildren = false
        clipToPadding = false
        gatherLayer.visibility = GONE
        for (layer in idleLayers) addView(layer) // 尺寸 LayoutParams 已在 buildLayer 携带
        addView(gatherLayer)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // 同心锚点摆位（p3 稿 top:46%+translate(-50%,-50%)）：三层+收拢层同锚；每次
        // layout 重算（幂等，容器尺寸变化跟随）
        val cx = (right - left) / 2
        val cy = ((bottom - top) * CENTER_Y_RATIO).toInt()
        for (layer in idleLayers + gatherLayer) {
            val half = layer.measuredWidth / 2
            layer.layout(cx - half, cy - half, cx + half, cy + half)
        }
    }

    /**
     * 待机呼吸（§4.2 帧 1）：三层 scale 1↔[BREATH_SCALE_MAX]+alpha 1↔[BREATH_ALPHA_MIN] /
     * 2.8s（m3_lumen_breath_ms）ease-in-out 无限往复 / delay 0/.4/.8s 错峰（i×400ms，
     * token 外常量见 companion 披露）。重复调用幂等（已在呼吸中即跳过）。
     *
     * 「减少动画」=显式降级（类 KDoc 判别）：不起 animator，[ensureSegment] 摆好的
     * 静态首帧即终态（三层显/属性复位/收拢层隐）。
     */
    fun breathe() {
        if (segment == Segment.BREATHE) return // 幂等闸=段旗（M-1：非可见性代理）
        ensureSegment(idle = true)
        if (M3Motion.reducedMotion(context)) {
            segment = Segment.BREATHE // 降级也落段旗（T3 ②席 I-1）：静态首帧即本段终态，幂等闸照常命中
            return
        }
        val easeInOut = PathInterpolator(0.42f, 0f, 0.58f, 1f) // CSS ease-in-out 标准贝塞尔
        animators = idleLayers.mapIndexed { i, layer ->
            val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, BREATH_SCALE_MAX)
            val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, BREATH_SCALE_MAX)
            val alphaP = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, BREATH_ALPHA_MIN)
            ObjectAnimator.ofPropertyValuesHolder(layer, scaleX, scaleY, alphaP).apply {
                duration = breathMs()
                interpolator = easeInOut
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                startDelay = i * BREATH_STAGGER_MS
                start()
            }
        }
        segment = Segment.BREATHE
    }

    /**
     * 连接中收拢（§4.2 帧 2）：待机三层隐、收拢层显，scale .92↔1+alpha .8↔1 /
     * 1.2s ease-in-out 往复。重复调用幂等。
     *
     * 「减少动画」=显式降级（判别依据同 [breathe]——infinite 往复禁起）：不起
     * animator，收拢层静态首帧即终态。
     */
    fun gather() {
        if (segment == Segment.GATHER) return // 幂等闸=段旗（M-1：非可见性代理）
        ensureSegment(idle = false)
        if (M3Motion.reducedMotion(context)) {
            segment = Segment.GATHER // 降级也落段旗（T3 ②席 I-1）：静态首帧即本段终态，幂等闸照常命中
            return
        }
        val easeInOut = PathInterpolator(0.42f, 0f, 0.58f, 1f)
        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, GATHER_SCALE_MIN, 1f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, GATHER_SCALE_MIN, 1f)
        val alphaP = PropertyValuesHolder.ofFloat(View.ALPHA, GATHER_ALPHA_MIN, 1f)
        animators = listOf(
            ObjectAnimator.ofPropertyValuesHolder(gatherLayer, scaleX, scaleY, alphaP).apply {
                duration = gatherMs()
                interpolator = easeInOut
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            },
        )
        segment = Segment.GATHER
    }

    /**
     * 已连接「光斑化作内容」（§4.2 帧 3）：260ms（m3_lumen_bloom_ms）整体淡出，结束
     * 回调 [onBloomed] 切内容区（Task 2 内容区接线）。bloom 窗口期 breathe()/gather()
     * 可抢跑（段旗≠幂等命中→本动画被 cancel-and-restart）；cancel 亦触发
     * onAnimationEnd——由「仍为 BLOOM 段」守卫拦截（[cancelSegment] 先摘段旗再 cancel，
     * 被抢跑的 end 事件零回调零清理，清尾归 cancelSegment）。
     */
    fun bloomToContent(onBloomed: () -> Unit) {
        // 「减少动画」=显式降级（类 KDoc 判别）：内容切换依赖 end 回调，不等帧同步直派；
        // 终态对齐自然路径（段清+整层 alpha 0）
        if (M3Motion.reducedMotion(context)) {
            cancelSegment()
            alpha = 0f
            onBloomed()
            return
        }
        cancelSegment()
        segment = Segment.BLOOM
        val bloom = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = bloomMs()
            addListener(object : Animator.AnimatorListener {
                override fun onAnimationStart(animation: Animator) = Unit
                override fun onAnimationRepeat(animation: Animator) = Unit
                override fun onAnimationCancel(animation: Animator) = Unit

                override fun onAnimationEnd(animation: Animator) {
                    // M-1 守卫：段旗已非 BLOOM（被 breathe/gather 抢跑 cancel-and-restart
                    // 或 stopAll/detach 收尾）则跳过——animators 清理由抢跑方负责
                    if (segment != Segment.BLOOM) return
                    animators = null
                    segment = Segment.NONE
                    onBloomed()
                }
            })
            addUpdateListener { anim -> alpha = anim.animatedValue as Float }
            start()
        }
        animators = listOf(bloom)
    }

    /** 停段归静态首帧（待机三层显/收拢层隐/属性复位=alpha 1、scale 1；态切换与降级入口）。 */
    fun stopAll() {
        cancelSegment()
        alpha = 1f // bloom 淡出过整层 alpha——复位防下次段起于黑
        gatherLayer.visibility = GONE
        for (layer in idleLayers) resetStatic(layer)
    }

    override fun onDetachedFromWindow() {
        // 兜底收尾（LumenIdleView/RecentRowView.postToUi 同族纪律——动画不越过生命周期）
        cancelSegment()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------ 段管理（互斥+幂等，判据=段旗）

    /** 段互斥闸：停旧段+按目标段摆层可见性与静态基准属性（breathe=三层显，gather=单层显）。 */
    private fun ensureSegment(idle: Boolean) {
        cancelSegment()
        alpha = 1f // bloom 半程取消后整层 alpha<1——新段恒自满亮起
        gatherLayer.visibility = if (idle) GONE else VISIBLE
        for (layer in idleLayers) {
            if (idle) resetStatic(layer) else layer.visibility = GONE
        }
    }

    private fun cancelSegment() {
        segment = Segment.NONE // 先摘段旗——被 cancel 的 bloom onAnimationEnd 守卫即跳过
        animators?.forEach { it.cancel() }
        animators = null
    }

    private fun resetStatic(layer: View) {
        layer.animate().cancel()
        layer.scaleX = 1f
        layer.scaleY = 1f
        layer.alpha = 1f
        layer.visibility = VISIBLE
    }

    // ------------------------------------------------------------ 层装配（LumenIdleView 手法同源）

    /** 单层装配：方形 View+RADIAL 渐变底（start=中心/mid/edge=透明，半径=层外接圆半径）。 */
    private fun buildLayer(sizeDimenRes: Int, centerColor: Int, midColor: Int): View {
        val size = resources.getDimensionPixelSize(sizeDimenRes)
        return View(context).apply {
            layoutParams = LayoutParams(size, size)
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                setColors(intArrayOf(centerColor, midColor, ColorUtils.setAlphaComponent(midColor, 0)))
                setGradientRadius(size / 2f)
            }
        }
    }

    /** token 色+α% 组装（α 值按 p3 稿百分比直书，255 满标换算——LumenIdleView 同式）。 */
    private fun alpha(colorRes: Int, alphaPercent: Int): Int =
        ColorUtils.setAlphaComponent(
            ContextCompat.getColor(context, colorRes),
            255 * alphaPercent / 100,
        )

    private fun breathMs(): Long =
        resources.getInteger(R.integer.m3_lumen_breath_ms).toLong()

    private fun gatherMs(): Long =
        resources.getInteger(R.integer.m3_lumen_gather_ms).toLong()

    private fun bloomMs(): Long =
        resources.getInteger(R.integer.m3_lumen_bloom_ms).toLong()

    private companion object {
        /** 同心锚点纵位（p3 稿 top:46%——「居中偏上 46%」，LumenIdleView 同值）。 */
        const val CENTER_Y_RATIO = 0.46f

        /** 待机呼吸（§4.2：scale 1↔1.055+alpha .5↔1 / 2.8s / 错峰 .4s——token 外常量披露）。 */
        const val BREATH_SCALE_MAX = 1.055f
        const val BREATH_ALPHA_MIN = 0.5f
        const val BREATH_STAGGER_MS = 400L

        /** 连接中收拢（p3 稿 @keyframes gather：scale .92↔1+opacity .8↔1 / 1.2s）。 */
        const val GATHER_SCALE_MIN = 0.92f
        const val GATHER_ALPHA_MIN = 0.8f

        /** 收拢层 α 口径（p3 稿 .lumen.connecting：白/accent 双 α22%）。 */
        const val GATHER_ALPHA = 22

        /** 待机三层 α 口径（p3 稿：大 α14%/α5%，中 α20%/α6%，小 白 α10%/accent α12%）。 */
        const val LARGE_ALPHA = 14
        const val LARGE_MID_ALPHA = 5
        const val MEDIUM_ALPHA = 20
        const val MEDIUM_MID_ALPHA = 6
        const val SMALL_ALPHA = 10
        const val SMALL_MID_ALPHA = 12
    }
}

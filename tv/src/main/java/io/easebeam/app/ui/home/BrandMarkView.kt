package io.easebeam.app.ui.home

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.Log
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import io.easebeam.app.ui.M3Motion
import kotlin.math.roundToInt

/**
 * 品牌图标核心几何纯函数（spec §4.2 绘制规格；JVM 单测 BrandMarkGeometryTest 钉面）：
 * - 光源点 = 底部中心 (50%W, 80%H)；
 * - 扇形光束顶边最大半宽 = 35%W（总宽 70%W）。
 */
object BrandMarkGeometry {
    fun sourceX(width: Float): Float = width * 0.5f
    fun sourceY(height: Float): Float = height * 0.80f
    fun topHalfWidth(width: Float): Float = width * 0.35f
}

/**
 * 开屏品牌环境光层配色/中心单点（spec §4.1 基础上 ux T1 §3.1.B 重调：径向渐变整体
 * 提亮一档 `#0B3D7A→#082C66→#011A63→#02113E`；ux T5c 2026-12-23 用户反馈对齐：
 * 中心 (50%, 50%) 与光源点严格同心）——SplashView 的 AmbientLayerView 唯一消费方；
 * 颜色表只此一份，避免漂移。
 *
 * ux T1 §3.1.A 对齐口径（R2-P3-6）：动画 0ms 环境光值=窗底常量 `splash_bg_deep`
 * （ambient alpha=0 时露出宿主底色 `splash_bg_deep`，非旧纯黑）；提亮后的 250ms 处
 * 可辨识亮度以截图核对（本模拟器轮 1920×1080/d320；真机核对归 T14）。
 */
object BrandAmbient {
    const val CENTER_X = 0.5f
    const val CENTER_Y = 0.50f
    val COLORS = intArrayOf(
        0xFF0B3D7A.toInt(),
        0xFF082C66.toInt(),
        0xFF011A63.toInt(),
        0xFF02113E.toInt(),
    )
    val POSITIONS = floatArrayOf(0f, 0.35f, 0.68f, 1f)
}

/**
 * 开屏尺寸短边锚定与垂直定位单点（ux T1 spec §3.1.E；ux T5c 2026-12-23 用户反馈：
 * 光源点严格置于屏高 50% 中心点，品牌列紧随图标底边下方 24dp；ux T7b 2026-12-23 用户要求：
 * 开屏中间图标在 18.5% 基础上再放大 30% 至 24.05%）：
 * - 图标 = `min(屏宽,屏高)×24.05%`（原 200dp → T1 18.5% → T7b ×1.30 = 24.05%）；
 * - 图标顶边 = `50%H - sourceY(markSize)`（钳制 ≥0），确保光源点在 (50%W, 50%H)；
 * - 品牌列顶边 = `markTop + markSize + gapPx`（钳制 ≤ `H - brandH`）；
 * - SplashView 品牌列 Logo 宽比例（13.9%）仍归 SplashView companion（Logo 非
 *   BrandMarkView 绘制面）。
 */
object SplashAnchor {

    /** 开屏图标短边锚定比例：T1 `min(屏宽,屏高)×18.5%` → T7b 再放大 30%（`0.185×1.30=0.2405`）——
     *  竖屏/异形比例与任意密度下构图等比（SplashView onMeasure 消费；E2E 经 `splash anchor:` logcat 断言）。 */
    const val SHORT_SIDE_FRACTION = 0.2405f

    /** 开屏图标↔品牌列垂直间距（dp；2026-12-23 收紧：旧 14%/64% 在 1080p 下留白达 340px）。 */
    const val MARK_LOGO_GAP_DP = 24

    /** 开屏图标尺寸纯函数：短边像素×24.05%（四舍五入，至少 1px）。 */
    fun sizePx(shortSidePx: Int): Int =
        (shortSidePx * SHORT_SIDE_FRACTION + 0.5f).toInt().coerceAtLeast(1)

    /** 图标顶边像素（纯函数）：令 `markTop + BrandMarkGeometry.sourceY(markSize)` 恰在 `screenHeightPx * 0.5f`。 */
    fun markTopPx(screenHeightPx: Int, markSizePx: Int): Int =
        (screenHeightPx * 0.5f - BrandMarkGeometry.sourceY(markSizePx.toFloat()))
            .roundToInt()
            .coerceAtLeast(0)

    /** 品牌列顶边像素（纯函数）：紧接图标底边下方 [gapPx]，并钳制到屏内不溢出底边。 */
    fun brandTopPx(
        screenHeightPx: Int,
        markTopPx: Int,
        markSizePx: Int,
        brandHeightPx: Int,
        gapPx: Int,
    ): Int = (markTopPx + markSizePx + gapPx)
        .coerceAtMost((screenHeightPx - brandHeightPx).coerceAtLeast(0))
}

/**
 * 开屏点亮时间线（0–780ms）的纯函数帧状态（JVM 单测 BrandMarkLaunchTest 钉面）：
 * 首帧（t=0）必须全零 = 真正的全黑（无光束 beam=0、无光点 pulse=0、无扩散光晕 burst=0、
 * 无环境光 ambient=0），随后 0–120ms 仅光点闪亮（环境光保持 0），120–650ms 扩散光晕，
 * 150–680ms 光束自下而上揭示，120–700ms 环境光渐亮；780ms 终帧全亮。
 */
data class BrandMarkLaunchFrame(
    val pulse: Float,
    val initBurst: Float,
    val ambientAlpha: Float,
    val beamProgress: Float,
)

object BrandMarkLaunch {
    const val DURATION_MS = 780L
    /** 首帧黑态（无光束/无光点/无扩散光晕/无环境光）。 */
    val BLACK = BrandMarkLaunchFrame(0f, 0f, 0f, 0f)

    fun frameAt(ms: Float): BrandMarkLaunchFrame {
        val t = ms.coerceIn(0f, DURATION_MS.toFloat())
        val pulse = when {
            t <= 0f -> 0f
            t < 40f -> lerp(0f, 1.15f, t / 40f)
            t < 80f -> lerp(1.15f, 0.8f, (t - 40f) / 40f)
            t < 120f -> lerp(0.8f, 1f, (t - 80f) / 40f)
            else -> 1f
        }
        val initBurst = if (t <= 120f) 0f else ((t - 120f) / 530f).coerceIn(0f, 1f)
        val ambient = if (t <= 120f) 0f else easeOutAmbient(((t - 120f) / 580f).coerceIn(0f, 1f))
        val rawBeam = if (t <= 150f) 0f else ((t - 150f) / 530f).coerceIn(0f, 1f)
        val beam = 1f - (1f - rawBeam) * (1f - rawBeam)
        return BrandMarkLaunchFrame(pulse, initBurst, ambient, beam)
    }

    /** ambient 关键值 0→0.18→0.72→1（分段线性，调用侧已做 ease-out 时间映射）。 */
    private fun easeOutAmbient(e: Float): Float = when {
        e <= 0.2f -> e / 0.2f * 0.18f
        e <= 0.6f -> 0.18f + (e - 0.2f) / 0.4f * (0.72f - 0.18f)
        else -> 0.72f + (e - 0.6f) / 0.4f * (1f - 0.72f)
    }

    private fun lerp(from: Float, to: Float, f: Float): Float = from + (to - from) * f
}

/**
 * 品牌图标核心视图（M12 Task 4，spec §4.1/§4.2）：Canvas 自绘**无框核心图标**。
 *
 * 造型（开屏 `min(W,H)×24.05%` / 主页待机 96dp 同一造型，仅尺寸与动画状态不同）：
 * - 无圆角方形底板/描边、无常亮大外晕、无横向亮条、无上移光团；
 * - 扇形光束：顶点在光源点 (sourceX, sourceY=80%H)，向上展开至顶边（半宽 35%W），
 *   垂直渐变 源点白 → 近源 #7FF4FF → 中段 #38B6F0 → 顶部透明蓝；
 * - 光源点：白色圆点 + 局部蓝色径向光晕（[pulse] 驱动呼吸）。
 *
 * 分层铁律：
 * 1. 核心层（光束+光点）画在离屏层（[Canvas.saveLayer]）内，随后以 `PorterDuff.Mode.DST_IN`
 *    径向 alpha 蒙版（圆心=光源点，中心不透明 → 外缘全透明）渐隐，无硬边/无矩形割裂感；
 * 2. 点亮扩散光晕 [initBurst] 在蒙版**之外**单独绘制（核心层之后 restore），圆心恒为
 *    光源点 (sourceX, sourceY) 不移动，半径 0.1W→1.4×W、alpha 1→0，可向四周含下方自由
 *    辐射（宿主容器须 clipChildren=false 才不被视图边界裁切）；
 * 3. [ambientAlpha] 只表达「环境光层当前 alpha 状态」（0=黑 → 1=品牌深蓝径向渐变，配色见
 *    [BrandAmbient]），本视图不自绘背景层——由宿主全屏 ambient 层（SplashView 的
 *    AmbientLayerView）经 [playLaunch] 的 onAmbient 回调驱动绘制，避免核心图标视图内出现
 *    方形底色块。
 *
 * 动画参数全部为绘制参数（无布局/无 blur/无位图）：
 * - [ambientAlpha] 0..1：环境光状态（经 onAmbient 回传宿主）；[beamProgress] 0..1：仅裁剪
 *   光束自下而上揭示；[initBurst] 0..1：点亮瞬间原位扩散光晕；[pulse]：光源点局部光晕呼吸。
 *
 * 点亮帧驱动（ux T1 §3.1.C 改版）：ValueAnimator 编排已整体退役——SplashView 的墙钟
 * pacer（[io.easebeam.app.ui.SplashPacer] + Choreographer frameCallback）每帧调
 * [renderLaunchFrame] 按 `BrandMarkLaunch.frameAt` 原生时间线采样（pulse/initBurst/
 * beamProgress 三参；ambientAlpha 由宿主全屏层经 SplashPacer.ambientAlpha 独立驱动，
 * 不再经 onAmbient 回传）。`M3Motion.reducedMotion` 静态终帧分支由 SplashView 承接
 * （pacer 起点即分流，本视图不再自带判据）。
 */
class BrandMarkView(context: Context) : View(context) {

    private companion object {
        private const val TAG = "BrandMarkView"
        private const val IDLE_HALF_CYCLE_MS = 2_800L
        private const val PULSE_MIN = 0.9f
        private const val PULSE_MAX = 1.08f

        private const val BEAM_TOP_Y = 0.0f
        private const val DOT_RADIUS_RATIO = 0.038f
        private const val LOCAL_GLOW_RADIUS_RATIO = 0.17f
        private const val BURST_RADIUS_FROM = 0.1f
        private const val BURST_RADIUS_TO = 1.4f

        private val WHITE = Color.WHITE
        private val WHITE_SOFT = Color.argb(0xD9, 0xFF, 0xFF, 0xFF)
        private val TRANSPARENT_WHITE = Color.argb(0, 0xFF, 0xFF, 0xFF)

        private const val BEAM_NEAR_CYAN = 0xFF7FF4FF.toInt()
        private const val BEAM_MID_BLUE = 0xFF38B6F0.toInt()
        private const val BEAM_TOP_TRANSPARENT = 0x0038B6F0

        private const val GLOW_CORE = 0xB37FF4FF.toInt()
        private const val GLOW_MID = 0x8038B6F0.toInt()
        private const val GLOW_EDGE = 0x0038B6F0

        private const val BURST_EDGE = 0x0038B6F0
    }

    /**
     * 环境光层当前 alpha 状态（0=黑，1=品牌深蓝径向光层；配色单点 [BrandAmbient]）。
     * 本视图不自绘背景（无方形底色块），pacer 驱动期 ambient 由宿主全屏层独立绘制
     * （ux T1 §3.1.C：宿主经 SplashPacer.ambientAlpha 驱动，不再经 onAmbient 回传）。
     */
    var ambientAlpha: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 光束自下而上揭示进度（0..1；仅裁剪光束，不附加横向亮条/前沿光晕）。 */
    var beamProgress: Float = 1f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 点亮瞬间扩散光晕进度（0..1；圆心=光源点，半径 0.1W→1.4W，alpha 1→0）。 */
    var initBurst: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 光源点局部光晕/圆点呼吸缩放（1=稳亮；待机 0.9↔1.08）。 */
    var pulse: Float = 1f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val localGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val burstPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val beamPath = Path()

    // 尺寸相关 shader 缓存（按 width/height 键控，仅尺寸变化时重建；待机脉冲/开屏逐帧
    // 绘制零 shader 分配——glow/burst 用 canvas.scale 表达半径变化）
    private var cachedW = -1f
    private var cachedH = -1f
    private var beamShader: LinearGradient? = null
    private var maskShader: RadialGradient? = null
    private var glowShader: RadialGradient? = null
    private var burstShader: RadialGradient? = null

    private var idleAnimator: ValueAnimator? = null

    init {
        // 纯绘制视图：不获焦/不拦截按键（开屏按键由 M3HomeActivity.dispatchKeyEvent 统一消费）
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val sx = BrandMarkGeometry.sourceX(w)
        val sy = BrandMarkGeometry.sourceY(h)
        ensureShaders(w, h)

        // 2. 点亮扩散光晕：蒙版之外单独绘制（可向四周含下方自由辐射，圆心=光源点）
        if (initBurst > 0f && initBurst < 1f) {
            drawInitBurst(canvas, w, sx, sy)
        }

        // 1. 核心层（光束+光点）：离屏层内绘制，再叠 DST_IN 径向 alpha 蒙版渐隐
        val save = canvas.saveLayer(0f, 0f, w, h, null)
        drawBeam(canvas, w, h, sx, sy)
        drawSource(canvas, w, sx, sy)
        // 径向渐隐蒙版：中心（光源点）不透明 → 外缘全透明（无硬边/无矩形割裂）
        maskPaint.shader = maskShader
        canvas.drawRect(0f, 0f, w, h, maskPaint)
        canvas.restoreToCount(save)
    }

    /** 按尺寸重建全部 shader（仅在 width/height 变化时；消除逐帧渐变分配）。 */
    private fun ensureShaders(w: Float, h: Float) {
        if (w == cachedW && h == cachedH) return
        cachedW = w
        cachedH = h
        val sx = BrandMarkGeometry.sourceX(w)
        val sy = BrandMarkGeometry.sourceY(h)
        val topY = h * BEAM_TOP_Y
        beamShader = LinearGradient(
            sx, sy, sx, topY,
            intArrayOf(WHITE, BEAM_NEAR_CYAN, BEAM_MID_BLUE, BEAM_TOP_TRANSPARENT),
            floatArrayOf(0f, 0.22f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        )
        maskShader = RadialGradient(
            sx, sy, maxOf(w, h) * 0.95f,
            intArrayOf(WHITE, WHITE_SOFT, TRANSPARENT_WHITE),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        glowShader = RadialGradient(
            sx, sy, w * LOCAL_GLOW_RADIUS_RATIO,
            intArrayOf(GLOW_CORE, GLOW_MID, GLOW_EDGE),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        // 基础半径 = W（实际半径由 canvas.scale 表达：0.1W..1.4W）
        burstShader = RadialGradient(
            sx, sy, w,
            intArrayOf(WHITE, BEAM_NEAR_CYAN, BURST_EDGE),
            floatArrayOf(0f, 0.38f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    /**
     * 扇形光束：自下而上按 [beamProgress] 裁剪揭示（仅裁剪渐变，无横向亮条/前沿光晕）。
     * 顶点=光源点，顶边半宽 35%W，垂直渐变 白→#7FF4FF→#38B6F0→透明蓝。
     */
    private fun drawBeam(canvas: Canvas, w: Float, h: Float, sx: Float, sy: Float) {
        if (beamProgress <= 0f) return
        val topY = h * BEAM_TOP_Y
        val halfTop = BrandMarkGeometry.topHalfWidth(w)
        beamPath.reset()
        beamPath.moveTo(sx - halfTop, topY)
        beamPath.lineTo(sx + halfTop, topY)
        beamPath.lineTo(sx, sy)
        beamPath.close()
        beamPaint.shader = beamShader
        val reveal = (sy - (sy - topY) * beamProgress.coerceIn(0f, 1f))
        val save = canvas.save()
        // 自下而上揭示：裁剪区底=光源点，顶=progress 推进位置（progress=0 空、1 到顶边）
        canvas.clipRect(0f, reveal, w, sy)
        canvas.drawPath(beamPath, beamPaint)
        canvas.restoreToCount(save)
    }

    /** 光源点：局部蓝色径向光晕 + 白色圆点（随 [pulse] 呼吸，仅局部小光晕无大外晕）。 */
    private fun drawSource(canvas: Canvas, w: Float, sx: Float, sy: Float) {
        val p = pulse.coerceIn(0f, 1.3f)
        if (p <= 0f) return
        localGlowPaint.shader = glowShader
        dotPaint.color = WHITE
        // 半径变化用 canvas.scale 围绕光源点表达（缓存 shader 复用，不逐帧新建渐变）
        val save = if (p != 1f) {
            val s = canvas.save()
            canvas.scale(p, p, sx, sy)
            s
        } else {
            -1
        }
        canvas.drawCircle(sx, sy, w * LOCAL_GLOW_RADIUS_RATIO, localGlowPaint)
        canvas.drawCircle(sx, sy, w * DOT_RADIUS_RATIO, dotPaint)
        if (save >= 0) canvas.restoreToCount(save)
    }

    /**
     * 点亮瞬间原位扩散光晕（蒙版之外独立图层）：圆心固定光源点，半径 0.1W→1.4W，
     * alpha 1→0，白青→青蓝→透明。
     */
    private fun drawInitBurst(canvas: Canvas, w: Float, sx: Float, sy: Float) {
        val p = initBurst.coerceIn(0f, 1f)
        val scale = BURST_RADIUS_FROM + (BURST_RADIUS_TO - BURST_RADIUS_FROM) * p
        burstPaint.shader = burstShader
        burstPaint.alpha = (255f * (1f - p)).toInt().coerceIn(0, 255)
        val save = canvas.save()
        canvas.scale(scale, scale, sx, sy)
        canvas.drawCircle(sx, sy, w, burstPaint)
        canvas.restoreToCount(save)
    }

    /**
     * 同步清零全部绘制参数 → 开屏首帧全黑（无光束/无光点/无扩散光晕/无环境光）。
     * 供 SplashView 初建（post 启动时间线前的首帧）调用；待机面（LumenIdleView）
     * 显式设 beamProgress=1/pulse=1，不受影响。
     */
    fun clearToBlack() {
        beamProgress = 0f
        initBurst = 0f
        ambientAlpha = 0f
        pulse = 0f
        invalidate()
    }

    /**
     * 按墙钟 pacer 采样点亮帧（ux T1 §3.1.C）：宿主 SplashView 的 Choreographer 循环
     * 每帧以 [io.easebeam.app.ui.SplashPacer.launchMs]（0..780ms 窗口 clamp）调用——
     * 绘制纯函数 [BrandMarkLaunch.frameAt] 语义不改（BrandMarkLaunchTest 钉面）；
     * ambientAlpha 不在此写入（宿主 ambient 层由 pacer 独立驱动，见类 KDoc）。
     * 重绘由三属性 setter 的判等触发：780ms 终帧后（hold/fade 期）pacer 继续喂帧
     * 时参数恒定 → 零 invalidate（修补轮 P3-3：恢复旧实现 hold 期零重绘口径）。
     */
    fun renderLaunchFrame(ms: Float) {
        val frame = BrandMarkLaunch.frameAt(ms)
        pulse = frame.pulse
        initBurst = frame.initBurst
        beamProgress = frame.beamProgress
    }

    /** 静态终帧：光束全亮、无扩散光晕、环境光 1、光源点稳亮。 */
    fun renderStatic() {
        beamProgress = 1f
        initBurst = 0f
        ambientAlpha = 1f
        pulse = 1f
        invalidate()
    }

    /**
     * 待机微动循环（仅光源点局部呼吸 0.9↔1.08 / 2.8s ease-in-out 往复；无上移光团、
     * 无大外晕）。[M3Motion.reducedMotion] 时保持静态帧（pulse=1）不启动。
     */
    fun startIdleLoop() {
        if (M3Motion.reducedMotion(context)) {
            stopLoop()
            return
        }
        if (idleAnimator != null) return
        beamProgress = 1f
        initBurst = 0f
        pulse = 1f
        // M12 U4 观测面：待机微动启停日志（验收脚本 logcat 断言；动画行为零改动）
        Log.i(TAG, "idle loop start")
        idleAnimator = ValueAnimator.ofFloat(PULSE_MIN, PULSE_MAX).apply {
            duration = IDLE_HALF_CYCLE_MS
            interpolator = AccelerateDecelerateInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { anim ->
                pulse = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 停止待机呼吸并回到静帧（pulse=1）。 */
    fun stopLoop() {
        if (idleAnimator != null) Log.i(TAG, "idle loop stop")
        idleAnimator?.cancel()
        idleAnimator = null
        pulse = 1f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        idleAnimator?.cancel()
        idleAnimator = null
        super.onDetachedFromWindow()
    }
}


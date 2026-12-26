package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.SplashPacer

/**
 * 主页内联开屏覆盖层（M12 Task 4 建立；ux 修复包 T1 按 spec §3.1 重排）：
 * - 全屏 FrameLayout，背景 `splash_bg_deep=#041A3C`（窗口底色同色 → 窗底即画面，
 *   starting window/首帧前不再是「黑」，spec §3.1.A；动画 0ms 值与此对齐=R2-P3-6）；
 * - 层序：全屏 ambient（`splash_bg_deep` 底上径向渐变提亮梯度 #0B3D7A→#082C66→
 *   #011A63→#02113E 随光源点亮渐亮，中心 (50%, 50%) 与光源点同心，配色单点 [BrandAmbient]）→
 *   BrandMarkView 无框核心（短边锚定 `min(屏宽,屏高)×24.05%`，横向居中，光源点严格落在屏高
 *   50%，即 `markTop = 50%H - sourceY(markSize)`，见 [SplashAnchor.markTopPx]）→ 图标下方
 *   品牌列（Logo `ic_brand_wordmark` 宽=短边×13.9% + 产品语 `m3_app_subtitle` BodyS
 *   m3_text_tertiary，Logo 下方 8dp），紧随图标底边下方 [SplashAnchor.MARK_LOGO_GAP_DP]（24dp，
 *   见 [SplashAnchor.brandTopPx]；ux T5c 2026-12-23 用户反馈收紧）。
 *
 * 帧驱动（ux T1 §3.1.C，墙钟 pacer 统一编排，不因设备性能变速）：
 * - [start] 经 post 启动（不阻塞 onCreate）；[beginTimeline] 即锚定
 *   `startUptime=SystemClock.uptimeMillis()` 并落 logcat 观测标记（E2E 阻塞注入
 *   计时锚点，spec §7.1「自 beginTimeline 起测」）；
 * - 单 [Choreographer] frameCallback 每帧取墙钟 progress（[SplashPacer.progress]），
 *   驱动全部视觉参数：ambient（[SplashPacer.ambientAlpha]）、BrandMark 点亮帧
 *   （[SplashPacer.launchMs] → `BrandMarkLaunch.frameAt` 语义不改）、品牌列
 *   （[SplashPacer.brandInFraction]）、整层淡出（[SplashPacer.fadeFraction]）——
 *   旧 2×ValueAnimator（brandMark 首帧锚定/brandIn 独立首帧锚定）+2×Handler postAt
 *   （墙钟锚定）三锚点失步编排整体退役；主线程阻塞恢复后按墙钟跳中间值直达，
 *   终点不被推迟（spec §3.1.C 缺口①②）。
 *
 * 时间线（总时长 1520ms 不变，D3 案 a；重排见 [SplashPacer] KDoc）：
 * - 0-250ms：ambient 渐亮至可辨识（取消旧 0-120ms 全黑段）；
 * - 0-780ms：BrandMark 点亮（光源闪亮→扩散光晕→光束揭示→终帧绘满）；
 * - 400-760ms：品牌列淡入并上移 8dp（起点旧 620→400ms 重排）；
 * - 780-1280ms：停留；1280-1520ms：整层淡出，结束置 GONE 并回调 onFinished
 *   （宿主回调中从根容器移除）。
 *
 * - [M3Motion.reducedMotion]（animator scale=0）：静态终帧停留
 *   [SplashPacer.REDUCED_HOLD_MS] + [SplashPacer.REDUCED_FADE_MS] 淡出分支**显式保留**
 *   （spec §3.1.B：自研 pacer 不经 Animator 缩放管线，删它会改变「减少动画」用户
 *   行为）。淡出按墙钟播放真实 160ms——旧 ValueAnimator 实现在 scale=0 下实际被
 *   缩放为瞬时完成（文档口径 460ms 未真实兑现），本实现与文档口径一致（行为披露）。
 * - 键跳过 [skipToEnd] / [finishImmediately]（onPause 立即终帧移除）行为不变。
 *
 * 跳过/生命周期：不可聚焦；消费全部触摸（[onTouchEvent] 恒 true）；[skipToEnd] 立即置
 * 终帧 + 160ms 淡出后回调（幂等）；[onDetachedFromWindow] 取消 pacer 与延迟任务。
 */
class SplashView(context: Context) : FrameLayout(context) {

    private val ambientLayer: AmbientLayerView
    private val brandMark: BrandMarkView
    private val brandColumn: LinearLayout
    private val logo: ImageView
    private val subtitle: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val pending = mutableListOf<Runnable>()

    /** 首次 post 启动时间线的 runnable（可被 skip/detach 取消，防首帧键位竞态）。 */
    private var startRunnable: Runnable? = null

    private var launchStarted = false
    private var fadeStarted = false
    private var finished = false
    private var onFinishedCallback: (() -> Unit)? = null

    /** 墙钟锚点：[beginTimeline] 即锚定（spec §3.1.C 起点口径；E2E 阻塞注入计时基准）。 */
    private var startUptimeMs = 0L

    /** pacer 运行闸（Choreographer 回调自检，skip/detach 后不得续帧）。 */
    private var pacerActive = false

    /** 惰性获取的主线程 Choreographer（ detach 时统一摘回调）。 */
    private var choreographer: Choreographer? = null

    /** 时间线淡出回调（skip/reduced 墙钟淡出；字段持有以便摘除）。 */
    private var fadeCallback: Choreographer.FrameCallback? = null

    /** 单一 pacer 帧回调（[doTimelineFrame]）。 */
    private val tickCallback = Choreographer.FrameCallback { doTimelineFrame() }

    init {
        // 窗底同色（spec §3.1.A）：0ms ambient 全透明时露出本底色 == 窗口 windowBackground
        setBackgroundColor(ContextCompat.getColor(context, R.color.splash_bg_deep))
        // 开屏期间消费触摸/不获焦（spec §4.1 焦点/生命周期）
        isClickable = true
        isFocusable = false
        setFocusableInTouchMode(false)
        // 扩散光晕可越出图标边界辐射（分层铁律：initBurst 不被裁切）
        clipChildren = false
        clipToPadding = false

        ambientLayer = AmbientLayerView(context)
        addView(ambientLayer, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        brandMark = BrandMarkView(context)
        // 首帧全黑（spec §4.1）：post 启动时间线前即置无光束/无光点/无 ambient，
        // 避免 BrandMarkView 默认终帧参数（beamProgress=1/pulse=1）在首帧露出满光束。
        brandMark.clearToBlack()
        addView(brandMark, LayoutParams(dp(MARK_SIZE_DP), dp(MARK_SIZE_DP)))

        brandColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            alpha = 0f
            translationY = dp(BRAND_RISE_DP).toFloat()
        }
        logo = ImageView(context).apply {
            setImageResource(R.drawable.ic_brand_wordmark)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = context.getString(R.string.m3_app_brand)
        }
        brandColumn.addView(logo, LinearLayout.LayoutParams(
            dp(LOGO_WIDTH_DP), ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        subtitle = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            text = context.getString(R.string.m3_app_subtitle)
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_tertiary))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        brandColumn.addView(subtitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(LOGO_SUBTITLE_GAP_DP)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        addView(brandColumn, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
    }

    // ------------------------------------------------------------ 布局（短边锚定+精确屏高比例）

    /**
     * 短边锚定（ux T1 spec §3.1.E；ux T7b 放大 30%）：图标=`min(屏宽,屏高)×24.05%`
     * （[SplashAnchor.sizePx]）、Logo 宽=短边×13.9%——异形比例/任意密度下
     * 构图等比；光源居中与品牌列紧随间距（24dp）由 [onLayout] 经 [SplashAnchor] 计算。
     *
     * 时机=onMeasure（首测后改子 LayoutParams 并复测）：改参在同一 measure pass 内
     * 重测生效，不依赖「layout 期间 requestLayout 的二趟重排」（E2E 实测该路径在本
     * 场景未生效——mark 滞留 200dp 初值，见 run1 排障；onMeasure 内复测确定性强）。
     * 参数仅在变化时改写（稳态零写零测，无循环：markSize/logoWidth 与参数相等后
     * changed=false 不再复测）。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val shortSide = minOf(measuredWidth, measuredHeight)
        if (shortSide <= 0) return
        val markSize = SplashAnchor.sizePx(shortSide)
        val logoWidth = (shortSide * LOGO_SHORT_SIDE_FRACTION + 0.5f).toInt().coerceAtLeast(1)
        var changed = false
        val markLp = brandMark.layoutParams
        if (markLp != null && (markLp.width != markSize || markLp.height != markSize)) {
            markLp.width = markSize
            markLp.height = markSize
            changed = true
        }
        val logoLp = logo.layoutParams
        if (logoLp != null && logoLp.width != logoWidth) {
            logoLp.width = logoWidth
            changed = true
        }
        if (changed) {
            Log.i(TAG, "splash anchor: shortSide=$shortSide markSize=$markSize logoWidth=$logoWidth")
            super.onMeasure(widthMeasureSpec, heightMeasureSpec) // 子视图按锚定参数重测
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        ambientLayer.layout(0, 0, w, h)

        // 图标：短边锚定尺寸，横向居中，光源点精确落在屏高 50%（ux T5c）
        val markSize = brandMark.measuredWidth
        val markLeft = (w - markSize) / 2
        val markTop = SplashAnchor.markTopPx(h, markSize)
        brandMark.layout(markLeft, markTop, markLeft + markSize, markTop + markSize)

        // 品牌列（Logo+产品语）：紧随图标底边下方 24dp（钳制到屏内不溢出底边）
        val colW = brandColumn.measuredWidth
        val colH = brandColumn.measuredHeight
        val colTop = SplashAnchor.brandTopPx(
            screenHeightPx = h,
            markTopPx = markTop,
            markSizePx = markSize,
            brandHeightPx = colH,
            gapPx = dp(SplashAnchor.MARK_LOGO_GAP_DP),
        )
        val colLeft = (w - colW) / 2
        brandColumn.layout(colLeft, colTop, colLeft + colW, colTop + colH)
    }

    // ------------------------------------------------------------ 触摸消费

    override fun onTouchEvent(event: MotionEvent): Boolean = true

    // ------------------------------------------------------------ 启动/跳过/收尾

    /** 启动开屏时间线（post 启动，不阻塞主线程；结束时回调 [onFinished] 恰一次）。 */
    fun start(onFinished: () -> Unit) {
        if (finished || launchStarted) return
        launchStarted = true
        onFinishedCallback = onFinished
        val r = Runnable {
            startRunnable = null
            // 竞态守卫：首帧 post 执行前已跳过/完成/脱离 → 不得再启动时间线重置终帧
            if (finished || fadeStarted || !isAttachedToWindow) return@Runnable
            beginTimeline()
        }
        startRunnable = r
        post(r)
    }

    private fun beginTimeline() {
        // 竞态守卫：跳过（fadeStarted）或已完成（finished）后绝不再重置绘制参数
        if (finished || fadeStarted) return
        // 墙钟锚点即此（spec §3.1.C：beginTimeline 锚定，首帧前阻塞不推迟终点）；
        // logcat 观测标记 = E2E 阻塞注入计时起点（spec §7.1「自 beginTimeline 起测」）
        startUptimeMs = SystemClock.uptimeMillis()
        Log.i(TAG, "splash timeline begin")
        if (M3Motion.reducedMotion(context)) {
            // 减少动画：静态终帧停留 300ms + 160ms 淡出（spec §3.1.B 分支显式保留）
            applyFinalFrame()
            postAt(SplashPacer.REDUCED_HOLD_MS) { startFade(SplashPacer.REDUCED_FADE_MS) }
            return
        }
        startPacer()
    }

    // ------------------------------------------------------------ 墙钟 pacer（spec §3.1.C）

    private fun startPacer() {
        if (pacerActive) return
        pacerActive = true
        choreographer().postFrameCallback(tickCallback)
    }

    private fun stopPacer() {
        if (!pacerActive) return
        pacerActive = false
        choreographer()?.removeFrameCallback(tickCallback)
    }

    private fun doTimelineFrame() {
        if (!pacerActive || finished || fadeStarted || !isAttachedToWindow) return
        val p = SplashPacer.progress(startUptimeMs, SystemClock.uptimeMillis(), SplashPacer.TOTAL_MS)
        applyTimeline(p * SplashPacer.TOTAL_MS)
        if (p >= 1f) {
            stopPacer()
            complete()
        } else {
            choreographer()?.postFrameCallback(tickCallback)
        }
    }

    /** 单 progress 源驱动三段视觉参数（绘制仍走纯函数，见类 KDoc）。 */
    private fun applyTimeline(elapsedMs: Float) {
        ambientLayer.setAmbientAlpha(SplashPacer.ambientAlpha(elapsedMs))
        brandMark.renderLaunchFrame(SplashPacer.launchMs(elapsedMs))
        val b = SplashPacer.brandInFraction(elapsedMs)
        brandColumn.alpha = b
        brandColumn.translationY = dp(BRAND_RISE_DP) * (1f - b)
        val layer = SplashPacer.fadeFraction(elapsedMs)
        if (alpha != layer) alpha = layer
    }

    /**
     * 墙钟淡出（skip/reduced 共用）：Choreographer frameCallback + uptime 锚定，
     * `alpha = from × (1-decel(t))`——不经 Animator 缩放管线（reducedMotion 下按文档
     * 口径真实播放 160ms，见类 KDoc 行为披露），结束后回调 [complete] 恰一次。
     */
    private fun startFade(durationMs: Long) {
        if (finished || fadeStarted) return
        fadeStarted = true
        stopPacer()
        val cf = choreographer()
        val startedAt = SystemClock.uptimeMillis()
        val fromAlpha = alpha
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (finished || !isAttachedToWindow) return
                val t = ((SystemClock.uptimeMillis() - startedAt).toFloat() / durationMs)
                    .coerceIn(0f, 1f)
                val a = fromAlpha * (1f - SplashPacer.decel(t))
                if (alpha != a) alpha = a
                if (t >= 1f) {
                    fadeCallback = null
                    complete()
                } else {
                    cf.postFrameCallback(this)
                }
            }
        }
        fadeCallback = cb
        cf.postFrameCallback(cb)
    }

    private fun stopFade() {
        val cb = fadeCallback
        fadeCallback = null
        if (cb != null) choreographer()?.removeFrameCallback(cb)
    }

    private fun choreographer(): Choreographer =
        choreographer ?: Choreographer.getInstance().also { choreographer = it }

    /**
     * 跳过：立即置终帧（光束全亮、ambient=1、品牌列全显）+ 160ms 淡出后回调；
     * 幂等（已完成/淡出中再次调用无效果）；reducedMotion 下同样 160ms 淡出。
     */
    fun skipToEnd() {
        if (finished || fadeStarted) return
        removeAllPending()
        stopPacer()
        applyFinalFrame()
        startFade(SplashPacer.SKIP_FADE_MS)
    }

    /**
     * 立即完成（onPause/onDestroy 路径）：取消 pacer/淡出/延迟任务、置终帧、隐藏并
     * 回调 onFinished 恰一次（无淡出动画）。
     */
    fun finishImmediately() {
        if (finished) return
        removeAllPending()
        stopPacer()
        stopFade()
        brandMark.renderStatic()
        ambientLayer.setAmbientAlpha(1f)
        brandColumn.alpha = 1f
        brandColumn.translationY = 0f
        alpha = 0f
        visibility = View.GONE
        complete()
    }

    /** 静态终帧（光束全亮 + ambient 1 + 品牌列全显且回位）。 */
    private fun applyFinalFrame() {
        brandMark.renderStatic()
        ambientLayer.setAmbientAlpha(1f)
        brandColumn.alpha = 1f
        brandColumn.translationY = 0f
        alpha = 1f
    }

    private fun complete() {
        if (finished) return
        finished = true
        stopPacer()
        stopFade()
        Log.i(TAG, "splash complete")
        visibility = View.GONE
        alpha = 0f
        val cb = onFinishedCallback
        onFinishedCallback = null
        cb?.invoke()
    }

    private fun postAt(delayMs: Long, action: () -> Unit) {
        val r = Runnable { action() }
        pending.add(r)
        handler.postDelayed(r, delayMs)
    }

    private fun removeAllPending() {
        for (r in pending) handler.removeCallbacks(r)
        pending.clear()
        startRunnable?.let {
            removeCallbacks(it)
            startRunnable = null
        }
    }

    override fun onDetachedFromWindow() {
        removeAllPending()
        stopPacer()
        stopFade()
        super.onDetachedFromWindow()
    }

    private fun dp(v: Int): Int = M3Dim.dp(context, v)

    /**
     * 全屏 ambient 光层：`splash_bg_deep` 底（宿主背景同色）之上径向渐变（ux T1 §3.1.B
     * 提亮一档配色，见 [BrandAmbient]），中心 (50%, 50%) 与光源点同心，alpha 由 [setAmbientAlpha]
     * 驱动（0ms=0 → 露出窗底深蓝；250ms 至全亮）。
     */
    private class AmbientLayerView(context: Context) : View(context) {
        private var ambientAlpha = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shader: RadialGradient? = null

        fun setAmbientAlpha(value: Float) {
            val v = value.coerceIn(0f, 1f)
            if (ambientAlpha != v) {
                ambientAlpha = v
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) {
                shader = null
                return
            }
            val cx = w * BrandAmbient.CENTER_X
            val cy = h * BrandAmbient.CENTER_Y
            val radius = kotlin.math.hypot(w * 0.5f, h * 0.5f)
            shader = RadialGradient(
                cx, cy, radius,
                BrandAmbient.COLORS,
                BrandAmbient.POSITIONS,
                Shader.TileMode.CLAMP,
            )
        }

        override fun onDraw(canvas: Canvas) {
            if (ambientAlpha <= 0f) return
            paint.shader = shader ?: return
            paint.alpha = (255f * ambientAlpha).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private companion object {
        const val TAG = "SplashView"

        // 构造期占位尺寸（onMeasure 首测后立即被短边锚定值覆盖——1080p 下 260px，spec §3.1.E / T7b）
        const val MARK_SIZE_DP = 200
        const val LOGO_WIDTH_DP = 150

        /** 品牌列 Logo 短边锚定比例（spec §3.1.E：150dp→min(屏宽,屏高)×13.9%）。 */
        const val LOGO_SHORT_SIDE_FRACTION = 0.139f

        const val LOGO_SUBTITLE_GAP_DP = 8
        const val BRAND_RISE_DP = 8

        // 图标↔品牌列间距与垂直定位已收进 [SplashAnchor]（ux T5c：光源居中 50%H + 24dp 间距；
        // 旧 14%/64% 百分比锚线退役）。
        // 时间轴常量（TOTAL/AMBIENT/BRAND_IN/FADE/SKIP/REDUCED/LAUNCH_WINDOW）
        // 统一收进 [SplashPacer]（ux T1 单点；旧 620/1280ms 常量随重排退役）
    }
}

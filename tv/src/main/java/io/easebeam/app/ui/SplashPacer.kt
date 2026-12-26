package io.easebeam.app.ui

import io.easebeam.app.ui.home.BrandMarkLaunch

/**
 * 开屏墙钟 pacer 纯函数层（ux 修复包 T1，spec §3.1.B/§3.1.C）。
 *
 * 设计口径（spec §3.1.C，AOSP 源码裁决）：
 * - 单一墙钟 progress 源：`progress = clamp((uptimeMillis - startUptime) / TOTAL_MS)`，
 *   `startUptime` 在宿主 `beginTimeline()` 即锚定（SystemClock.uptimeMillis）——首帧前
 *   主线程阻塞不再把时间线终点推迟（旧 ValueAnimator 首帧锚定的缺口①），多段编排统一
 *   到一个 progress（缺口②三种锚点失步）；
 * - 驱动方式：宿主 SplashView 以 Choreographer frameCallback 每帧取墙钟 progress，
 *   经本对象分段映射出全部视觉参数（BrandMark 绘制仍走纯函数
 *   `BrandMarkLaunch.frameAt`，语义不改）；
 * - 不经 Animator 缩放管线：`M3Motion.reducedMotion`（animator scale=0）静态终帧分支
 *   在宿主显式保留（spec §3.1.B）。
 *
 * 时间轴（总长 1520ms 不变，D3 案 a 用户确认）：
 * - 0-250ms：ambient 渐亮至全亮（ease-out；取消旧 0-120ms 全黑段。0ms 值=0 → 露出
 *   宿主/窗口 `splash_bg_deep` 底色，窗底即画面，spec §3.1.A 对齐口径 R2-P3-6）；
 * - 0-780ms：BrandMark 点亮窗口（`frameAt` 原生时间线原样采样，仅窗口 clamp）；
 * - 400-760ms：品牌列淡入上移（起点 620→400ms 重排，decelerate 曲线与旧一致）；
 * - 1280-1520ms：整层淡出（与旧一致）；1280ms 前恒 1。
 *
 * 全部函数为纯函数（无 Android 依赖，JVM 单测 SplashPacerTest 钉面）。
 */
object SplashPacer {

    /** 开屏总时长（ms）——与旧编排一致（spec §3.1.B：不人为拖长）。 */
    const val TOTAL_MS = 1520L

    /** ambient 渐亮窗终点（ms）：0-250ms 达可辨识亮度（本实现=ease-out 至全亮）。 */
    const val AMBIENT_RISE_END_MS = 250L

    /** 品牌列淡入起点（ms，重排后 620→400）。 */
    const val BRAND_IN_START_MS = 400L

    /** 品牌列淡入时长（ms，与旧一致 360ms）。 */
    const val BRAND_IN_DURATION_MS = 360L

    /** 整层淡出起点（ms，与旧一致）。 */
    const val FADE_START_MS = 1280L

    /** 整层淡出时长（ms，与旧一致；FADE_START+FADE_DURATION == TOTAL_MS）。 */
    const val FADE_DURATION_MS = 240L

    /** 键跳过淡出时长（ms，行为不变）。 */
    const val SKIP_FADE_MS = 160L

    /** reducedMotion 静态终帧停留（ms，spec §3.1.B 分支保留）。 */
    const val REDUCED_HOLD_MS = 300L

    /** reducedMotion 淡出时长（ms，spec §3.1.B 分支保留）。 */
    const val REDUCED_FADE_MS = 160L

    /** BrandMark 点亮窗口（ms）= `BrandMarkLaunch.frameAt` 原生时间线长度。 */
    const val LAUNCH_WINDOW_MS = BrandMarkLaunch.DURATION_MS

    /**
     * 墙钟 progress（0..1，clamp；spec §3.1.C 面值）：
     * - `now < start` → 0（时钟回拨/竞态防御）；
     * - `now-start >= total` → 1；
     * - total<=0 → 1（防御：非法总长视为已结束，避免除零）。
     */
    fun progress(startUptimeMs: Long, nowUptimeMs: Long, totalMs: Long): Float {
        if (totalMs <= 0L) return 1f
        return ((nowUptimeMs - startUptimeMs).toFloat() / totalMs).coerceIn(0f, 1f)
    }

    /** ambient 层 alpha：0ms=0（露出窗底 `splash_bg_deep`）→ 250ms ease-out 至 1，之后恒 1。 */
    fun ambientAlpha(elapsedMs: Float): Float =
        decel((elapsedMs / AMBIENT_RISE_END_MS).coerceIn(0f, 1f))

    /** 品牌列 fraction：400ms 前恒 0，400-760ms decelerate 0→1，之后恒 1。 */
    fun brandInFraction(elapsedMs: Float): Float =
        decel(((elapsedMs - BRAND_IN_START_MS) / BRAND_IN_DURATION_MS).coerceIn(0f, 1f))

    /** 整层 alpha 系数：1280ms 前恒 1，1280-1520ms decelerate 1→0，之后恒 0。 */
    fun fadeFraction(elapsedMs: Float): Float =
        1f - decel(((elapsedMs - FADE_START_MS) / FADE_DURATION_MS).coerceIn(0f, 1f))

    /** BrandMark 采样窗：墙钟流逝 clamp 到 `frameAt` 原生 [0, 780ms]（语义不改）。 */
    fun launchMs(elapsedMs: Float): Float = elapsedMs.coerceIn(0f, LAUNCH_WINDOW_MS.toFloat())

    /** decelerate（factor=1.0，与旧 ValueAnimator 默认 DecelerateInterpolator 同曲线）。 */
    fun decel(t: Float): Float = 1f - (1f - t) * (1f - t)
}

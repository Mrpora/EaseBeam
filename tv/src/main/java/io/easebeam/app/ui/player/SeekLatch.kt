package io.easebeam.app.ui.player

import kotlin.math.abs

/**
 * 阶梯 seek 松键后的乐观位置保持状态机（纯 Kotlin，可单测）。
 *
 * 根因：KEY_UP 调用 `session.seekTo(target)` 后，播放器完成跳转/缓冲前
 * `positionMs()` 仍会返回旧位置；若立刻撤掉预览位，进度条会先退回原位置再跳回目标。
 * 本类在提交后短暂锁定显示目标，直到播放器实际到达容差内、超时、失焦或换源。
 */
internal class SeekLatch(
    private val holdMs: Long = DEFAULT_HOLD_MS,
    private val settleMinMs: Long = DEFAULT_SETTLE_MIN_MS,
    private val settleToleranceMs: Long = DEFAULT_SETTLE_TOLERANCE_MS,
) {
    var targetMs: Long = UNSET
        private set
    private var startedAtMs: Long = 0L
    private var untilMs: Long = 0L

    fun isActive(nowMs: Long): Boolean = targetMs != UNSET && nowMs < untilMs

    /** 记录一次 seek 提交目标。 */
    fun commit(target: Long, nowMs: Long) {
        targetMs = target.coerceAtLeast(0L)
        startedAtMs = nowMs
        untilMs = nowMs + holdMs
    }

    /** 清空锁定（失焦/换源/出错/开始新 burst 时调用）。 */
    fun clear() {
        targetMs = UNSET
        startedAtMs = 0L
        untilMs = 0L
    }

    /**
     * 计算当前应显示给进度条/时间标签的位置：
     * - 未锁定：直接返回 [reportedPosMs]；
     * - 已锁定但超时或播放器已靠近目标（且已过最短稳定期）：解除锁定并返回 [reportedPosMs]；
     * - 否则维持 [targetMs]，避免回退闪烁。
     */
    fun resolveDisplayPosition(reportedPosMs: Long, nowMs: Long): Long {
        val target = targetMs
        if (target == UNSET) return reportedPosMs
        if (nowMs >= untilMs) {
            clear()
            return reportedPosMs
        }
        val elapsed = nowMs - startedAtMs
        if (elapsed >= settleMinMs && abs(reportedPosMs - target) <= settleToleranceMs) {
            clear()
            return reportedPosMs
        }
        return target
    }

    /** 新 burst 开始时取基准位置：若处于锁定窗口，直接沿用目标值避免连按回跳。 */
    fun basePositionOr(reportedPosMs: Long, nowMs: Long): Long =
        if (isActive(nowMs)) targetMs else reportedPosMs

    companion object {
        const val UNSET = -1L
        const val DEFAULT_HOLD_MS = 2_500L
        const val DEFAULT_SETTLE_MIN_MS = 150L
        const val DEFAULT_SETTLE_TOLERANCE_MS = 1_500L
    }
}

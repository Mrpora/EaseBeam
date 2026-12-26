package io.easebeam.app.ui.player

/**
 * 倍速步进/标签纯函数（M12 §4.7）：上下键按八档逐档步进，到顶/到底停留不循环。
 *
 * - [STEPS]：0.2 / 0.5 / 1.0 / 1.2 / 1.5 / 2.0 / 2.5 / 3.0（用户 2026-11-24 指定八档，
 *   M2 §12.9 修订原 §4.2 五档）；
 * - [up]：第一个 `> current + 1e-3` 的档，否则 3.0f（到顶停留）；
 * - [down]：最后一个 `< current - 1e-3` 的档，否则 0.2f（到底停留）；
 * - [label]：供既有 `osd_speed="倍速 %1$sx"` 的 `%1$s`——整数档去小数（"1"/"2"/"3"），
 *   非整数保留一位（"0.2"/"1.2"/"1.5"/"2.5"），不带尾部 x。
 */
object SpeedSteps {

    val STEPS: List<Float> = listOf(0.2f, 0.5f, 1.0f, 1.2f, 1.5f, 2.0f, 2.5f, 3.0f)

    private const val EPSILON = 1e-3f

    fun up(current: Float): Float =
        STEPS.firstOrNull { it > current + EPSILON } ?: STEPS.last()

    fun down(current: Float): Float =
        STEPS.lastOrNull { it < current - EPSILON } ?: STEPS.first()

    fun label(speed: Float): String =
        if (speed == speed.toLong().toFloat()) speed.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", speed)
}

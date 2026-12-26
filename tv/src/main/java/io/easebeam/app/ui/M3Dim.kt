package io.easebeam.app.ui

import android.content.Context

/**
 * M3 UI 内联尺寸换算单 helper（W4 出口挂账 0c I-C 收敛——plan M6 Task E-5 步骤 2）：
 * W2-W4 各页曾各自定义 file-private `dp()`（W2 期三处并存→W4 出口盘点 17 文件 21 处，
 * 公式同型 `(v * displayMetrics.density).toInt()`）——先收敛为本单点（M6 E-5），
 * 后由 UI-17 收编为文件尾共享 `internal fun Context.dp(v: Int)` 扩展（调用面等价替换，视觉行为 diff 零）。
 *
 * token 具名值仍走 dimens（`dimens_m3.xml` 头注「单点改」口径不变）——本 helper 只收编
 * **token 外微调值**的内联换算公式（p3 稿 px@1080 按 dp 口径直写值，设计稿微调不入
 * token，各文件 companion 常量披露惯例原样）。
 *
 * Float 变体不设（PlayerActivity.dp(Float)=描边/微调无整型化语义，本地保留披露——
 * M3Dim 只收编 Int→px 整型化主型）。
 */
object M3Dim {

    /** dp→px（Context 资源密度；四舍五入截断与既有各页 `toInt()` 逐字同型）。 */
    fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}

/** 共享 Context 扩展（UI-17：替代 ui/ 下各文件重复的 `private fun Context.dp(v: Int)` 一行委托）。 */
internal fun Context.dp(v: Int): Int = M3Dim.dp(this, v)

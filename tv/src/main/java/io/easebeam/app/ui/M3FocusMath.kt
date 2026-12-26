package io.easebeam.app.ui

import android.animation.TimeInterpolator
import android.content.Context
import android.view.animation.PathInterpolator
import io.easebeam.app.R

/**
 * 焦点三件套纯参数（spec §3.2 / §5.1 / §5.3-6 定稿值——勿改）：
 * scale 1.06（调研参考 1.08，暗环境实测调校定稿）/ 邻居压暗 .55（调研参考 .75）/
 * 120ms FastOutSlowIn(0.4,0,0.2,1)。消费 Task 2 token 资源（R.integer.m3_dur_focus）。
 *
 * 无状态纯参数对象（JVM 可测，M3FocusMathTest 锁定三值）；restart-safe 语义属 View.animate() 层
 * （见 M3Focus / M3FocusRow KDoc——同一 View 重复 animate() 即取消前动画从当前值重启，连按不叠加）。
 */
object M3FocusMath {

    /** 焦点放大倍数（spec 定稿 1.06，勿改）。 */
    fun scaleFocused(): Float = 1.06f

    /** 非焦点邻居压暗 alpha（spec 定稿 0.55，勿改）。 */
    fun dimAlpha(): Float = 0.55f

    /** 焦点动效时长 ms（token：R.integer.m3_dur_focus=120，spec §5.1）。 */
    fun focusDuration(ctx: Context): Long = ctx.resources.getInteger(R.integer.m3_dur_focus).toLong()

    /** FastOutSlowIn 插值器（0.4,0,0.2,1；spec §5.1；PathInterpolator 为 API 21+，minSdk 21 覆盖）。 */
    fun fastOutSlowIn(): TimeInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
}

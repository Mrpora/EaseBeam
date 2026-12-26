package io.easebeam.app.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import io.easebeam.app.R

/** M3 界面字体：MiSans 子集两字重 + 系统 sans-serif 回退链（spec §2.2/§10-5：子集漏字降级系统字形）。 */
object M3Fonts {
    @Volatile private var regular: Typeface? = null
    @Volatile private var medium: Typeface? = null

    fun regular(ctx: Context): Typeface =
        regular ?: load(ctx, R.font.misans_regular_subset, Typeface.DEFAULT).also { regular = it }

    fun medium(ctx: Context): Typeface =
        medium ?: load(ctx, R.font.misans_medium_subset, fallbackMedium()).also { medium = it }

    /** Medium 回退：API 28+ 才有带 weight 的 Typeface.create 重载（T8 ①席 C-1——minSdk 21 上急切求值即 NoSuchMethodError）。 */
    private fun fallbackMedium(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create("sans-serif", 500) else Typeface.DEFAULT_BOLD

    private fun load(ctx: Context, resId: Int, fallback: Typeface): Typeface = try {
        // res/font 资源加载；API 23-28 无 font-family XML 系统回退保证，漏字渲染由系统 per-glyph 兜底（spec §10-5）
        androidx.core.content.res.ResourcesCompat.getFont(ctx, resId) ?: fallback
    } catch (t: Throwable) {
        android.util.Log.w("M3Fonts", "font load failed, fallback to system", t)
        fallback
    }
}

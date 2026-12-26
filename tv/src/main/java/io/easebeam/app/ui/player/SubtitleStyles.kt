package io.easebeam.app.ui.player

import android.graphics.Color
import android.util.TypedValue
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import io.easebeam.app.Prefs
import io.easebeam.app.R
import io.easebeam.app.compat.SubtitleOverlayView
import io.easebeam.app.ui.M3Fonts

/**
 * 字幕样式单点配置与两路同步应用（ux 修复包 T5，spec §3.5.A-C）。
 *
 * - 去黑背景：Exo `CaptionStyleCompat(前景=用户色, 背景=TRANSPARENT, 窗色=TRANSPARENT,
 *   edgeType=EDGE_TYPE_OUTLINE, edgeColor=Color.BLACK, typeface=MiSans)` +
 *   `setApplyEmbeddedStyles(false)`；
 * - 字号范围 `[14, 40]` sp、默认 `20` sp、步进 `2` sp；
 * - 预设 3 色：`0=白 #FFFFFF`、`1=黄 #FFD60A`、`2=青 #4DD9E8`。
 */
object SubtitleStyles {

    const val COLOR_WHITE: Int = 0xFFFFFFFF.toInt()
    const val COLOR_YELLOW: Int = 0xFFFFD60A.toInt()
    const val COLOR_CYAN: Int = 0xFF4DD9E8.toInt()
    const val COLOR_COUNT: Int = 3

    fun colorFor(index: Int): Int = when (index) {
        1 -> COLOR_YELLOW
        2 -> COLOR_CYAN
        else -> COLOR_WHITE
    }

    fun labelResFor(index: Int): Int = when (index) {
        1 -> R.string.subtitle_color_yellow
        2 -> R.string.subtitle_color_cyan
        else -> R.string.subtitle_color_white
    }

    fun stepTextSp(current: Int, delta: Int): Int =
        (current + delta * Prefs.STEP_SUBTITLE_TEXT_SP)
            .coerceIn(Prefs.MIN_SUBTITLE_TEXT_SP, Prefs.MAX_SUBTITLE_TEXT_SP)

    /** 兼容 minSdk 21（不使用 API 24 `Math.floorMod`）。 */
    fun cycleColorIndex(current: Int, delta: Int): Int =
        ((current + delta) % COLOR_COUNT + COLOR_COUNT) % COLOR_COUNT

    fun apply(exo: SubtitleView, compat: SubtitleOverlayView?, sp: Int, colorIndex: Int) {
        val safeSp = sp.coerceIn(Prefs.MIN_SUBTITLE_TEXT_SP, Prefs.MAX_SUBTITLE_TEXT_SP)
        val color = colorFor(colorIndex)
        val typeface = M3Fonts.regular(exo.context)
        exo.setStyle(
            CaptionStyleCompat(
                color,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                typeface,
            ),
        )
        exo.setApplyEmbeddedStyles(false)
        exo.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, safeSp.toFloat())
        compat?.applyStyle(safeSp, color)
    }
}

package io.easebeam.app.ui.browse

import android.animation.ObjectAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.widget.ImageViewCompat
import io.easebeam.app.R
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.M3FocusMath
import io.easebeam.app.ui.M3FocusRow
import io.easebeam.app.ui.M3Motion

/**
 * 浏览页单列文件行（M3-W3 Task 4；ux T7 spec §3.8 矢量图标）：行高 86dp（m3_row_height），
 * 图标位 44dp（[BrowseRowKind] 六态自绘矢量图标 `ic_ft_*`）+文件名 BodyL（22sp）+右缘元信息
 * BodyS（16sp tabular-nums——p5 稿 .fmeta font-variant-numeric）。
 *
 * 焦点（M3FocusRow 消费——W1 组件首个消费点）：
 * - 整行=行底 m3_surface_2 + 左缘 4dp accent 条（[M3FocusRow.applyM3RowFocus]——spec
 *   §2.3「行 focus 底 surface-2+左缘条」本页取此型）+非焦点邻居压暗 .55；
 * - **图标位焦点变色**（spec §4.5「焦点态图标位 accent-dim 底 accent 字」）：本组件在
 *   [installFocus] 内对 applyM3RowFocus 接管的 onFocusChangeListener 做**链式包装**
 *   （先转发 M3 焦点视觉，再叠加图标位换装——不覆写、不修改上游组件契约）。
 *
 * 共享列表行/「手动输入共享名…」行以 DIR 样式同型复用（M12 Task 5）；M12 Task 6 起目录
 * 列表不再渲染「返回上一级」父行（BACK 返回语义保留）。
 *
 * 编程式构建无 layout XML（W1 纪律）；颜色一律 ContextCompat.getColor（W3 ①席 M-1）。
 */
class BrowseRowView(context: Context) : FrameLayout(context) {

    private val iconBox: ImageView
    private val nameView: TextView
    private val metaView: TextView

    /** 缩略图落图态（true 时 [applyIconFocus] 不再覆写 background——位图不被焦点换装冲掉）。 */
    private var thumbShown = false

    /** 当前绑定的条目键（path；绑 id 防错绑核对源——重绑/复用场景回调核对）。 */
    private var thumbBindKey: String? = null

    init {
        isFocusable = true
        isClickable = true

        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ROW_PAD_H_DP), 0, dp(ROW_PAD_H_DP), 0)
        }

        iconBox = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(ICON_PAD_DP)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(ICON_BOX_DP), dp(ICON_BOX_DP))
        }

        nameView = TextView(context, null, 0, R.style.M3Text_BodyL).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(ICON_NAME_GAP_DP) }
        }

        metaView = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END // W4 折行一致性——补尾省略防静默截断
            // tabular-nums（spec §4.5 元信息数字等宽——StatusBarView 时钟同手法）
            fontFeatureSettings = TABULAR_NUMS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(NAME_META_GAP_DP) }
        }

        line.addView(iconBox)
        line.addView(nameView)
        line.addView(metaView)
        addView(line, LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.MATCH_PARENT,
        ))
    }

    /** 内容装配（行型/文件名/右缘元信息——空 meta 隐藏）。 */
    fun bind(kind: BrowseRowKind, name: String, meta: String) {
        iconBox.setImageResource(iconRes(kind))
        iconBox.contentDescription = kind.name
        nameView.text = name
        metaView.text = meta
        metaView.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        thumbShown = false // 重绑复位：矢量图标即加载态/恒占位态（spec §1.2 / §3.8）
        applyIconFocus(false)
    }

    // ------------------------------------------------------------ W5 T4 缩略图位接线（spec §1.2）

    /**
     * 绑定缩略图请求身份（渲染侧 [M3BrowseActivity] 对视频行单点调用）：记 [key]
     * （=entry.path）供回调核对（绑 id 防错绑——重绑/过期回调拦截源）。
     */
    fun bindThumb(key: String) {
        thumbBindKey = key
    }

    /** 绑 id 核对（回调派发前调用；key 不一致=false → 调用方 drop-by-id 丢弃）。 */
    fun isThumbBound(key: String): Boolean = thumbBindKey == key

    /**
     * 缩略图命中落图（回调主线程单点）：44dp 图标位 glyph 换 8dp 圆角（
     * [ICON_RADIUS_DP] 同值）位图背景（RoundedBitmapDrawableFactory——T4 ②席 I-1 修复：
     * 其默认按 bounds FILL **非等比拉伸**，非 1:1 位图落 44×44 方框畸变；等比方案落
     * [centerCropSquare]——源位图先中心裁方再进 factory，FILL 即无畸变。注：本仓
     * androidx.core:core:1.12.0 实际产物无 setFixAspectRatio（javap 验证），故取 gravity/
     * 源整形方案二）；alpha 0→1 120ms（dur-focus token [M3FocusMath.focusDuration]），
     * reducedMotion 直切（[M3Motion.reducedMotion]）。glyph 文本清空（位图即内容）；
     * 焦点语义零变更（缩略图位纯展示不参与焦点，整行焦点链不变）。
     */
    fun showThumb(bitmap: Bitmap) {
        thumbShown = true
        iconBox.setImageDrawable(null)
        iconBox.imageTintList = null
        val drawable = RoundedBitmapDrawableFactory.create(context.resources, centerCropSquare(bitmap)).apply {
            cornerRadius = dp(ICON_RADIUS_DP).toFloat()
        }
        if (M3Motion.reducedMotion(context)) {
            drawable.alpha = 255
            iconBox.background = drawable
        } else {
            drawable.alpha = 0
            iconBox.background = drawable
            ObjectAnimator.ofInt(drawable, "alpha", 0, 255)
                .setDuration(M3FocusMath.focusDuration(context))
                .start()
        }
    }

    /**
     * 中心裁方（I-1 修复配套，方案二「源整形」）：短边取方、居中裁切——消掉 factory
     * FILL 非 1:1 拉伸畸变（44dp 行侧落图后视觉=标准 center-crop，无拉伸变形）。
     * 已是方图原样透传（零拷贝）；否则一次小图绘制（≤480px 短边域，开销可忽略）。
     */
    private fun centerCropSquare(src: Bitmap): Bitmap {
        if (src.width == src.height) return src
        val side = minOf(src.width, src.height)
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, Rect(x, y, x + side, y + side), Rect(0, 0, side, side), null)
        return out
    }

    /**
     * 挂行型焦点（M3FocusRow + 图标位变色链）：[rowHeightPx]=行高 86dp px；
     * [onFocused]=聚焦回调（分批渲染续载钩——M3BrowseActivity 传 ensureRevealedAround
     * 驱动，NetworkActivity.focusRow onFocusChangeListener 平移）。本组件接管
     * onFocusChangeListener 与 applyM3RowFocus 同款契约，故在彼侧装好后**链式转发**。
     */
    fun installFocus(rowHeightPx: Int, onFocused: (() -> Unit)? = null) {
        // member extension 调用形态（M3FocusRow 对象内扩展——with 块提供 dispatch receiver）
        with(M3FocusRow) { applyM3RowFocus(rowHeightPx) }
        val m3Listener = onFocusChangeListener
        onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            m3Listener.onFocusChange(v, hasFocus) // M3 焦点视觉（行底/左缘条/邻居压暗）先行
            applyIconFocus(hasFocus)
            if (hasFocus) onFocused?.invoke()
        }
    }

    /** 图标位焦点换装（accent-dim 底 accent 图标 ⇄ surface_2 底 tertiary 图标，幂等）。 */
    private fun applyIconFocus(focused: Boolean) {
        // W5 T4：位图落图态不再覆写 background（focus 环/行底/邻居压暗链路零触碰）
        if (thumbShown) return
        iconBox.background = GradientDrawable().apply {
            cornerRadius = dp(ICON_RADIUS_DP).toFloat()
            setColor(
                ContextCompat.getColor(
                    context,
                    if (focused) R.color.m3_accent_dim else R.color.m3_surface_2,
                ),
            )
        }
        ImageViewCompat.setImageTintList(
            iconBox,
            ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (focused) R.color.m3_accent else R.color.m3_text_tertiary,
                ),
            ),
        )
    }

    private fun dp(v: Int): Int = M3Dim.dp(context, v)

    internal companion object {
        /** 图标位 44dp（dimens m3_icon_box 同值；p5 稿 .icon 44px），圆角 8dp，内边距 10dp 居中承载 24dp 矢量。 */
        const val ICON_BOX_DP = 44
        const val ICON_RADIUS_DP = 8
        const val ICON_PAD_DP = 10

        /** 六态文件类型矢量资源映射（ux T7 spec §3.8 / D5）。 */
        fun iconRes(kind: BrowseRowKind): Int = when (kind) {
            BrowseRowKind.DIR -> R.drawable.ic_ft_directory
            BrowseRowKind.VIDEO -> R.drawable.ic_ft_video
            BrowseRowKind.AUDIO -> R.drawable.ic_ft_audio
            BrowseRowKind.SUBTITLE -> R.drawable.ic_ft_subtitle
            BrowseRowKind.IMAGE -> R.drawable.ic_ft_image
            BrowseRowKind.FILE -> R.drawable.ic_ft_file
        }

        /** 行内横向 padding 24dp（p5 稿 .frow padding 28px 的 dp 口径取整，披露）。 */
        const val ROW_PAD_H_DP = 24

        /** 图标→文件名 20dp、文件名→元信息 16dp（p5 稿 gap 22px 邻域，披露）。 */
        const val ICON_NAME_GAP_DP = 20
        const val NAME_META_GAP_DP = 16

        /** tabular-nums（fontFeatureSettings 手法，StatusBarView 同款）。 */
        const val TABULAR_NUMS = "tnum"
    }
}

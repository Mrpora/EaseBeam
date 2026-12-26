package io.easebeam.app.ui.home

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.BitmapShader
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.dp
import io.easebeam.app.R
import io.easebeam.app.history.HistoryRow
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.M3FocusMath
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.px
import io.easebeam.domain.lan.PlayRecord

/**
 * 最近播放单卡（M3-W2 Task 2 Step 2，spec §4.1 / p2 稿卡片规格；**M9 Task 4 网格化修订
 * ——M9 spec §2.2**）：宽=调用侧注入（3 列网格定宽≈565px@1080p ±10%）=缩略图区
 * m9_card_art_height（≈202px@1080p）灰度影调渐变占位（**豁免①图片区语义**——无海报库
 * spec §10-2，灰度=m3_divider→m3_bg 中性深灰既有 token 不越 R1 蓝紫禁线）+题 BodyM
 * 19sp+元信息 Caption 14sp（来源标注全态+相对时间+「看到 x%」m9_watched，判据见
 * [watchedTextOf]）+迷你进度条 4dp（m3_row_bar；m3_accent 填充 width=进度%，100%=看完
 * 灰化 m3_text_disabled；percent=null 隐藏——duration<=0 直播/未知时长，M2 §4.7 语义
 * 平移）；**获焦 tint=accent-dim（M9 §2.2 钉死）**，卡底色 m3_surface 双态切换。
 *
 * 焦点=W1 applyM3CardFocus（**勿动上游契约**：卡片 pivot 保持默认中心=M3Focus KDoc
 * I-3；container=调用侧注入的描边宿主——RecentRowView 传横向滚动容器，其 bounds 覆盖
 * 卡片+7dp 外扩余量；成员扩展不可 import 直调，消费形态=M3Focus 作用域
 * `with(M3Focus)`）。键位条联动经 [onCardFocusChange]：applyM3CardFocus 接管
 * OnFocusChangeListener，本类覆 View 内部钩子 [onFocusChanged] 旁路通知（两路并存
 * 不互斥；仅 gain=true 上报——setActions 全量重建，调用频率控制=T1 ②席 I 提示）。
 *
 * 交互挂点（§8 主页段，分派归 RecentRowView）：OK=[onOk]（续播分流/红字引导）；长按
 * OK=[onLongPress]（删除请求→确认对话框 Task 5 回接，本 task 先留 callback 参数）；
 * tag=record.id（删除/焦点记忆寻址——HistoryActivity P1-2 同款按 id 不按索引）。
 */
class HistoryCardView(context: Context) : LinearLayout(context) {

    /** OK 压下（续播分流判据在 RecentRowView——本卡只挂点）。 */
    var onOk: ((HistoryCardView) -> Unit)? = null

    /** 长按 OK（删除请求挂点；确认对话框 Task 5 回接）。 */
    var onLongPress: ((HistoryCardView) -> Unit)? = null

    /** 焦点变化旁路通知（键位条动词短语更新；行侧再做同载荷去重）。 */
    var onCardFocusChange: ((HistoryCardView, Boolean) -> Unit)? = null

    private val titleView: TextView
    private val metaView: TextView
    private val cardBackground: GradientDrawable
    private val redHintView: TextView
    private val barRow: View
    private val barFill: View
    private val barFillDrawable: GradientDrawable

    /** 海报区宿主 View + 灰度渐变占位 Drawable（W5 T4 封面位挂点：miss 保渐变）。 */
    private val artView: View
    private val artPlaceholder: GradientDrawable

    /** 当前绑定的 record.id（绑 id 防错绑核对源；bind 前回调到达=[ThumbBind.UNBOUND]）。 */
    var thumbRecordId: Long = io.easebeam.app.ui.thumbs.ThumbBind.UNBOUND
        private set

    init {
        orientation = VERTICAL
        cardBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = cardBackground
        val isCompactHeight = FormFactors.from(context.resources).heightClass == HeightClass.COMPACT
        val padH = context.dp(CARD_PAD_H_DP)
        val padV = context.dp(if (isCompactHeight) CARD_PAD_V_COMPACT_DP else CARD_PAD_V_DP)
        setPadding(padH, 0, padH, padV)

        // 海报区：灰度影调线性渐变（豁免①图片区；顶角随卡圆角 10dp，底角直角）
        val artTopRadius = context.px(R.dimen.m3_radius_card).toFloat()
        artPlaceholder = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                ContextCompat.getColor(context, R.color.m3_divider),
                ContextCompat.getColor(context, R.color.m3_bg),
            ),
        ).apply {
            // setCornerRadii=setter-only 方法（无 getter 不映射属性，Kotlin 直调函数名）
            setCornerRadii(
                floatArrayOf(
                    artTopRadius, artTopRadius, // 左上
                    artTopRadius, artTopRadius, // 右上
                    0f, 0f, // 右下
                    0f, 0f, // 左下
                ),
            )
        }
        val art = View(context).apply { background = artPlaceholder }
        artView = art
        addView(art, LayoutParams(
            LayoutParams.MATCH_PARENT,
            context.px(R.dimen.m9_card_art_height), // M9 §2.2 D6-l：≈202px@1080p（101dp）
        ).apply { topMargin = padV })

        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(titleView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(if (isCompactHeight) TITLE_GAP_COMPACT_DP else TITLE_GAP_DP) })

        val metaGap = context.dp(if (isCompactHeight) META_GAP_COMPACT_DP else META_GAP_DP)
        metaView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(metaView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = metaGap })

        // §8 OK 已删服务器=红字引导（M2 HistoryActivity 行内展开红字同语义平移——非 toast）
        redHintView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(context, R.color.m3_error))
            visibility = View.GONE
            // W4 折行回归——红字引导提示设计内可两行，防长提示溢出卡片
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(redHintView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = metaGap })

        // 迷你进度条：4dp 轨（m3_divider）+填充（m3_accent；100% 灰化 m3_text_disabled）
        barFillDrawable = GradientDrawable().apply {
            cornerRadius = context.dp(BAR_RADIUS_DP).toFloat()
        }
        barFill = View(context).apply { background = barFillDrawable }
        barRow = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.m3_divider))
                cornerRadius = context.dp(BAR_RADIUS_DP).toFloat()
            }
            clipChildren = true
            addView(barFill, FrameLayout.LayoutParams(
                0, FrameLayout.LayoutParams.MATCH_PARENT,
            ))
        }
        addView(barRow, LayoutParams(
            LayoutParams.MATCH_PARENT, context.px(R.dimen.m3_row_bar),
        ).apply { topMargin = context.dp(if (isCompactHeight) BAR_GAP_COMPACT_DP else BAR_GAP_DP) })

        isFocusable = true
        isClickable = true
    }

    /**
     * 绑定一行历史记录（渲染直消费 [HistoryRow]——HistoryState.buildRow 产物）：
     * meta=来源标注+「 · 」+相对时间（LanDeleted 整行红字标注，[SourceLabelView.error]）；
     * 进度条按 [HistoryRow.percent] 三态（null 隐藏/100 灰化/其余 accent 按百分比宽度
     * ——宽度为渲染期一次性赋值，非动画，§5.3-1 红线不涉）。
     *
     * [container]=[M3Focus.applyM3CardFocus] 描边宿主（成员扩展经 M3Focus 作用域消费，
     * 见类 KDoc）；调用时序：先 bind 后挂父容器均可——M3Focus 自带 attach-state 双路
     * VTO 兜底（其 KDoc ②席 I-7）。
     */
    fun bind(
        row: HistoryRow,
        container: ViewGroup,
        tpl: SourceLabelTemplates,
        cardWidthPx: Int,
    ) {
        tag = row.record.id
        titleView.text = row.record.displayTitle
        // W5 T4：重绑复位封面位（绑 id 归零=bind 前回调到达恒丢，[ThumbBind.UNBOUND]）+占位渐变
        thumbRecordId = io.easebeam.app.ui.thumbs.ThumbBind.UNBOUND
        artPlaceholder.alpha = 255
        artView.background = artPlaceholder

        val label = SourceLabelText.of(row.source, tpl)
        // M9 §2.2：「看到 x%」挂元信息行尾（m9_watched；仅 durationMs>0 且 positionMs<
        // 0.90×durationMs——看完/无时长不显；百分比=positionMs/durationMs 整数取整，
        // 沿 progressPercent 同款整数运算防浮点边界漂移）
        val watched = watchedTextOf(row.record)
        metaView.text = label.text + META_SEPARATOR + SourceLabelText.timeText(row.relative, tpl) +
            (if (watched != null) META_SEPARATOR + watched else "")
        metaView.setTextColor(
            if (label.error) ContextCompat.getColor(context, R.color.m3_error)
            else ContextCompat.getColor(context, R.color.m3_text_tertiary),
        )

        val contentWidth = cardWidthPx - 2 * context.dp(CARD_PAD_H_DP)
        // UI-05 + T8：缩略图按 16:9 等比计算，COMPACT 屏高下按可用行高封顶防压底栏
        val targetArtHeight = io.easebeam.app.ui.recentArtHeightPx(
            contentWidth,
            FormFactors.from(resources),
            resources.displayMetrics.density,
        )
        if (targetArtHeight > 0 && artView.layoutParams.height != targetArtHeight) {
            artView.layoutParams = artView.layoutParams.apply { height = targetArtHeight }
        }
        val params = barFill.layoutParams as FrameLayout.LayoutParams
        val pct = row.percent
        if (pct == null) {
            barRow.visibility = View.GONE // duration<=0：隐藏（M2 §4.7 语义平移）
        } else {
            barRow.visibility = View.VISIBLE
            params.width = contentWidth * pct / 100
            barFillDrawable.setColor(
                if (pct >= PERCENT_WATCHED) ContextCompat.getColor(context, R.color.m3_text_disabled) // 看完灰化
                else ContextCompat.getColor(context, R.color.m3_accent),
            )
        }
        barFill.layoutParams = params

        setOnClickListener { onOk?.invoke(this) }
        setOnLongClickListener {
            onLongPress?.invoke(this)
            true
        }
        with(M3Focus) { applyM3CardFocus(container) }
    }

    /** OK 红字引导（已删服务器/重开失败——M2 行内展开同语义；重复压下覆写同槽位）。 */
    fun showRedHint(text: String) {
        redHintView.text = text
        redHintView.visibility = View.VISIBLE
    }

    /**
     * 「看到 x%」文案（M9 spec §2.2，m9_watched）：显示判据=durationMs>0 且
     * positionMs<0.90×durationMs（看完/直播/未知时长不显——进度条 100% 灰化态与
     * 无时长态已有各自呈现，不叠文字）；返回 null=不显。
     */
    private fun watchedTextOf(record: PlayRecord): String? {
        if (record.durationMs <= 0) return null
        if (record.positionMs * 10 >= record.durationMs * 9) return null
        val pct = record.positionMs * 100 / record.durationMs
        return context.getString(R.string.m9_watched, pct.toInt())
    }

    // ------------------------------------------------------------ W5 T4 封面位接线（spec §1.2）

    /**
     * 绑定缩略图请求身份（渲染侧 [RecentRowView] bind 后单点调用）：记 [recordId] 供
     * 回调核对（绑 id 防错绑——U17c drop-by-id 断言源）+ 海报区复位灰度渐变占位
     * （miss/加载中终态=渐变，零造假图）。
     */
    fun bindThumb(recordId: Long) {
        thumbRecordId = recordId
        artPlaceholder.alpha = 255
        artView.background = artPlaceholder
    }

    /**
     * 封面命中落图（回调主线程单点）：background 换顶角圆角位图 Drawable（顶角对齐
     * 10dp 卡圆角、底角直角——shader+Path 裁切，主线程零解码零大位图再分配）；
     * alpha 0→1 120ms（dur-focus token 同参 [M3FocusMath.focusDuration]），
     * reducedMotion 直切（[M3Motion.reducedMotion]）。层级/焦点零变更（纯 background
     * 替换，不加 ImageView）。
     */
    fun showThumb(bitmap: Bitmap) {
        val drawable = RoundedTopArtDrawable(bitmap, context.px(R.dimen.m3_radius_card).toFloat())
        if (M3Motion.reducedMotion(context)) {
            drawable.alpha = 255
            artView.background = drawable
        } else {
            drawable.alpha = 0
            artView.background = drawable
            ObjectAnimator.ofInt(drawable, "alpha", 0, 255)
                .setDuration(M3FocusMath.focusDuration(context))
                .start()
        }
    }

    /** applyM3CardFocus 接管 OnFocusChangeListener——键位条联动走本内部钩子旁路（不互斥）。 */
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        // M9 §2.2 获焦 tint（钉死 accent-dim）：卡底色 m3_surface→m3_accent_dim 落焦/
        // 复原（纯背景色 setter，非几何动画——§5.3-1 红线不涉）
        cardBackground.setColor(
            if (gainFocus) ContextCompat.getColor(context, R.color.m3_accent_dim)
            else ContextCompat.getColor(context, R.color.m3_surface),
        )
        if (gainFocus) onCardFocusChange?.invoke(this, true)
    }

    private companion object {
        const val CARD_PAD_H_DP = 16
        const val CARD_PAD_V_DP = 16
        const val CARD_PAD_V_COMPACT_DP = 10
        const val TITLE_GAP_DP = 14
        const val TITLE_GAP_COMPACT_DP = 8
        const val META_GAP_DP = 6
        const val META_GAP_COMPACT_DP = 4
        const val BAR_GAP_DP = 12
        const val BAR_GAP_COMPACT_DP = 8
        const val BAR_RADIUS_DP = 2
        const val PERCENT_WATCHED = 100
        const val META_SEPARATOR = "·"
    }
}

/**
 * 顶角圆角位图 Drawable（W5 T4 封面位——RoundedBitmapDrawableFactory 只支持全角统一
 * 半径，海报区需顶角 10dp/底角直角的不对称形，故编程式 shader+Path 自绘）：
 * BitmapShader 主线程零位图再分配（满足「主线程只做 Drawable 替换」占位态契约）；
 * alpha 走 Paint（[ObjectAnimator] ofInt("alpha") 可反射直驱，reducedMotion 直切路径
 * 同参）。
 */
private class RoundedTopArtDrawable(bitmap: Bitmap, private val topRadiusPx: Float) : Drawable() {

    private val bitmap: Bitmap = bitmap
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }
    private val path = Path()
    private val rect = RectF()

    /**
     * scale-to-bounds cover 矩阵（T4 ①席 M-1 修复）：BitmapShader 默认恒等矩阵——
     * 位图尺寸 < bounds（如短边≤480 源落 172dp 海报区）时只画左上角局部。draw 前
     * [ensureCoverMatrix]按 bounds/位图尺寸计算居中 cover：scale=max(bw/iw, bh/ih)
     * （填满不露边、不变形），平移=(bw-iw*scale)/2、(bh-ih*scale)/2（溢出对称居中裁除）。
     * onBoundsChange 置脏 + draw 期惰性重算（bounds/位图变化即失效）；Matrix 对象
     * 复用（reset 后重 set），渲染期零分配、位图零再分配（红线=不重分配位图，纯渲染矩阵不涉）。
     */
    private val coverMatrix = Matrix()
    private var matrixDirty = true

    override fun onBoundsChange(bounds: Rect) {
        matrixDirty = true
        super.onBoundsChange(bounds)
    }

    private fun ensureCoverMatrix() {
        if (!matrixDirty) return
        val b = bounds
        val iw = bitmap.width.toFloat()
        val ih = bitmap.height.toFloat()
        if (b.isEmpty || iw <= 0f || ih <= 0f) {
            coverMatrix.reset()
        } else {
            val scale = maxOf(b.width() / iw, b.height() / ih)
            coverMatrix.reset()
            coverMatrix.setScale(scale, scale)
            coverMatrix.postTranslate(
                b.left + (b.width() - iw * scale) / 2f,
                b.top + (b.height() - ih * scale) / 2f,
            )
        }
        paint.shader.setLocalMatrix(coverMatrix)
        matrixDirty = false
    }

    override fun draw(canvas: Canvas) {
        ensureCoverMatrix()
        val b = bounds
        if (b.isEmpty) return
        rect.set(b)
        path.reset()
        path.addRoundRect(
            rect,
            floatArrayOf(
                topRadiusPx, topRadiusPx, // 左上
                topRadiusPx, topRadiusPx, // 右上
                0f, 0f, // 右下
                0f, 0f, // 左下
            ),
            Path.Direction.CW,
        )
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun getAlpha(): Int = paint.alpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

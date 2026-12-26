package io.easebeam.app.ui.home

import android.content.Context
import android.graphics.Rect
import android.text.TextUtils
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.R
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.dp
import io.easebeam.app.ui.M3Focus
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.app.ui.px

/**
 * 主页第三 tab「直播」行视图（A2.1，spec §3.1/D6）：与 [ResourceRowView] 同族的竖排
 * 滚动全宽卡列表（M3 surface 卡 + 焦点环 + 键位条联动 + 首卡 ↑ 回 tab 条）。
 *
 * 内容（模型=[LiveRowModel]）：
 * - 空态（无源）：简洁引导卡（非聚焦）+ 「添加直播源…」虚线卡（默认落点）；
 * - 源卡×N：源名 + 副行 `N 个频道 · M 个分组 · 上次刷新 HH:mm` + 状态徽标
 *   （正常/刷新中/刷新失败：原因/已过期）+ 右侧「进入直播」CTA；
 * - 「添加直播源…」卡恒尾（OK=[onAddRequested]）。
 *
 * 交互（A2.1 挂回调；A2.2 提供 M3Dialogs.liveSourceForm/liveSourceMenu/liveDeleteConfirm，
 * A2.3 主页接线；B.1 菜单合同升 MVP-B）：OK(源卡)=[onSourceClick]；长按 OK(源卡)=
 * [onSourceMenu]；MENU/INFO 由 M3HomeActivity 按行归属路由至 [onMenuRequested]（仅焦点
 * 源卡触发 [onSourceMenu]，添加卡零效果）；菜单项=刷新/[刷新节目单 仅 MVP-B 起且源有
 * epgUrl，由 M3Dialogs 按源 gating]/编辑/删除（A2 语义保留于 LiveRowModel 兼容重载）；
 * 键位条动词组经 [onActionsChange]（G6 键帽 确认/菜单 走 CastKeycaps；返回复用
 * m3_key_name_back）。
 *
 * 渲染/焦点纪律：重建按地址 key（source.id / ADD_KEY）复原焦点，焦点卡消失时回退首卡；
 * [render] 由 M3HomeActivity 载入 LiveSourceStore 后调用（A2.3 刷新/增删/保存回流同入口）；
 * 健康缓存 >24h 的「已过期」徽标由 [LiveRowModel] 派生。
 */
class LiveRowView(context: Context, private val focusHost: ViewGroup) : LinearLayout(context) {

    /** 键位条动作组更新回调（null=焦点离行→主页默认组；同载荷去重）。 */
    var onActionsChange: ((List<Pair<String, String>>?) -> Unit)? = null

    /** OK（添加卡）=添加直播源挂点（A2.2 接 M3Dialogs.liveSourceForm）。 */
    var onAddRequested: (() -> Unit)? = null

    /** OK（源卡）=进入直播挂点（参数 sourceId；A2.3/A3 接 LiveEntry）。 */
    var onSourceClick: ((String) -> Unit)? = null

    /** MENU/长按 OK（源卡）=操作菜单挂点（参数 sourceId；A2.2 接 M3Dialogs.liveSourceMenu）。 */
    var onSourceMenu: ((String) -> Unit)? = null

    /** 首卡 ↑ 回 tab 条挂点（M3HomeActivity 接 tabBar.focusSelectedTab）。 */
    var onTopEdgeReached: (() -> Unit)? = null

    /** 当前来源数（[render] 回写；供容器/后续任务读取）。 */
    var sourceCount: Int = 0

    private val scrollClipper: FrameLayout
    private val scroll: ScrollView
    private val cardsColumn: LinearLayout

    private val texts = LiveRowModel.Texts.from(context)

    /** 键位条同载荷去重（ResourceRowView 同款：同组动作不重发）。 */
    private var lastActionsSig: String? = null

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false

        val pageMargin = context.dp(FormFactors.from(resources).pageMarginDp)
        scrollClipper = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = false
        }
        scroll = ScrollView(context).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            val padV = context.dp(COL_PAD_V_DP)
            setPadding(pageMargin, padV, pageMargin, padV)
        }
        cardsColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(cardsColumn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        scrollClipper.addView(scroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        addView(scrollClipper, LayoutParams(
            LayoutParams.MATCH_PARENT, 0,
        ).apply { weight = 1f })
    }

    /** 去重闸复位（tab 条获焦/键位条默认复位时由 M3HomeActivity 调用）。 */
    fun resetKeyBarDedup() {
        lastActionsSig = null
    }

    /**
     * 渲染源列表（M3HomeActivity 载入 LiveSourceStore 后调用；刷新/增删回流同入口）：
     * 按模型行序重建卡片，按地址 key 复原焦点，重建后强制下一派发键位动作组。
     */
    fun render(sources: List<LiveSource>, refreshingIds: Set<String>) {
        sourceCount = sources.size
        val built = LiveRowModel.rows(sources, refreshingIds, texts)
        val focusedKey = addressKeyOf(cardsColumn.focusedChild?.tag as? LiveRowModel.Row)
        cardsColumn.removeAllViews()
        lastActionsSig = SIG_FORCE_RESEND
        for (row in built) cardsColumn.addView(rowCard(row))
        if (focusedKey != null) {
            findCardByKey(focusedKey)?.let { if (it.isAttachedToWindow) it.requestFocus() }
        }
        if (focusedKey != null && cardsColumn.focusedChild == null) {
            handleCardFocus(null, false)
            // 焦点卡消失（如删除源）：回退落焦首个可聚焦卡，避免行内无焦点。
            restoreFocusOrFirst()
        }
        attachTopEdgeListener()
    }

    /** 行内是否持焦（MENU/INFO 三页路由判定；ScrollView 子焦点经 focusedChild 读取）。 */
    fun isRowFocused(): Boolean = cardsColumn.focusedChild != null

    /** MENU/INFO：焦点源卡→操作菜单；添加卡/空态→零效果。 */
    fun onMenuRequested() {
        val row = cardsColumn.focusedChild?.tag as? LiveRowModel.Row
        if (row is LiveRowModel.Row.SourceRow) onSourceMenu?.invoke(row.source.id)
    }

    /** 落焦添加卡（空态/后续任务让渡链；寻址失败兜底 restoreFocusOrFirst）。 */
    fun focusAddCard() {
        findCardByKey(ADD_KEY)?.let { addCard ->
            addCard.post {
                if (addCard.isAttachedToWindow) addCard.requestFocus()
            }
            return
        }
        restoreFocusOrFirst()
    }

    /**
     * 默认落焦：首张可聚焦卡（有源=首源卡；空态=添加卡）。attached 后 post 落焦，
     * focusedChild 复查防竞态覆盖；已有行内焦点时幂等零副作用。
     */
    fun restoreFocusOrFirst() {
        if (cardsColumn.focusedChild != null) return
        val target = firstFocusableCard() ?: return
        target.post {
            if (cardsColumn.focusedChild == null && target.isAttachedToWindow) target.requestFocus()
        }
    }

    private fun firstFocusableCard(): View? {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (child.isFocusable) return child
        }
        return null
    }

    /** 首个 focusable 卡挂 ↑ 合成键（恒消费防焦点逃逸到 tab 条之外）。 */
    private fun attachTopEdgeListener() {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (child.isFocusable) {
                child.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                        onTopEdgeReached?.invoke()
                        true
                    } else {
                        false
                    }
                }
                return
            }
        }
    }

    private fun rowCard(row: LiveRowModel.Row): View = when (row) {
        is LiveRowModel.Row.SourceRow -> LiveSourceCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(
                row = row,
                cta = context.getString(R.string.m3_live_cta_enter),
                container = focusHost,
            )
            onOk = { onSourceClick?.invoke(row.source.id) }
            onLongPress = { onSourceMenu?.invoke(row.source.id) }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? LiveRowModel.Row, gain) }
        }
        is LiveRowModel.Row.Empty -> emptyGuideCard()
        is LiveRowModel.Row.Add -> LiveAddCardView(context).apply {
            layoutParams = cardParams()
            tag = row
            bind(context.getString(R.string.m3_live_add), focusHost)
            onOk = { onAddRequested?.invoke() }
            onCardFocusChange = { card, gain -> handleCardFocus(card.tag as? LiveRowModel.Row, gain) }
        }
    }

    private fun emptyGuideCard(): View = TextView(context, null, 0, R.style.M3Text_BodyS2).apply {
        layoutParams = cardParams()
        tag = LiveRowModel.Row.Empty
        text = context.getString(R.string.m3_live_empty)
        setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        val bg = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = bg
        val padH = context.dp(CARD_PAD_H_DP)
        val padV = context.dp(CARD_PAD_V_DP)
        setPadding(padH, padV, padH, padV)
        isFocusable = true
        isClickable = true
        setOnClickListener { onAddRequested?.invoke() }
        with(M3Focus) { applyM3CardFocus(focusHost, focusScale = M3Focus.FULL_WIDTH_CARD_FOCUS_SCALE) }
        val prevFocusListener = onFocusChangeListener
        onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            prevFocusListener?.onFocusChange(v, hasFocus)
            bg.setColor(
                ContextCompat.getColor(
                    context,
                    if (hasFocus) R.color.m3_accent_dim else R.color.m3_surface,
                ),
            )
            if (hasFocus) handleCardFocus(LiveRowModel.Row.Empty, true)
        }
    }

    private fun addressKeyOf(row: LiveRowModel.Row?): String? = when (row) {
        is LiveRowModel.Row.SourceRow -> SOURCE_KEY_PREFIX + row.source.id
        is LiveRowModel.Row.Add -> ADD_KEY
        else -> null
    }

    private fun findCardByKey(key: String): View? {
        for (i in 0 until cardsColumn.childCount) {
            val child = cardsColumn.getChildAt(i)
            if (addressKeyOf(child.tag as? LiveRowModel.Row) == key) return child
        }
        return null
    }

    private fun cardParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.dp(CARD_GAP_DP) }

    private fun handleCardFocus(row: LiveRowModel.Row?, gain: Boolean) {
        val desired: List<Pair<String, String>>? = if (gain && row != null) actionsFor(row) else null
        val sig = desired?.joinToString(ACTION_SIG_SEP) { it.first + it.second } ?: ""
        if (sig == lastActionsSig) return
        lastActionsSig = sig
        onActionsChange?.invoke(desired)
    }

    /**
     * 焦点卡动作组（G6 键帽 确认/菜单 走 CastKeycaps；源卡=进入直播/操作；添加卡=
     * 添加直播源；返回恒切后台）。添加卡 MENU 零效果（不排 MENU 键）。
     */
    private fun actionsFor(row: LiveRowModel.Row): List<Pair<String, String>> {
        val okRes = when (row) {
            is LiveRowModel.Row.Add, is LiveRowModel.Row.Empty -> R.string.m3_keybar_live_add
            else -> R.string.m3_keybar_live_enter
        }
        val actions = ArrayList<Pair<String, String>>(3)
        actions += CastKeycaps.KEY_CAP_OK to context.getString(okRes)
        if (row is LiveRowModel.Row.SourceRow) {
            actions += CastKeycaps.KEY_CAP_MENU to context.getString(R.string.m3_keybar_live_menu)
        }
        actions += context.getString(R.string.m3_key_name_back) to
            context.getString(R.string.m3_keybar_back_hint)
        return actions
    }

    private companion object {
        const val CARD_GAP_DP = 16
        const val COL_PAD_V_DP = 10
        const val CARD_PAD_H_DP = 20
        const val CARD_PAD_V_DP = 18
        const val SOURCE_KEY_PREFIX = "source:"
        const val ADD_KEY = "add"
        const val ACTION_SIG_SEP = "\u0000"
        const val SIG_FORCE_RESEND = "\u0001"
    }
}

/**
 * 直播源卡（M3 全宽富卡同族，[ServerCardView] 形态）：左侧「直播」徽章块 + 中列
 * 源名/副行/状态徽标 + 右侧「进入直播」CTA；焦点=M3Focus 卡片三件套 + accent-dim
 * 底色 tint（ServerCardView 同款）。
 */
private class LiveSourceCardView(context: Context) : LinearLayout(context) {

    var onOk: ((LiveSourceCardView) -> Unit)? = null
    var onLongPress: ((LiveSourceCardView) -> Unit)? = null
    var onCardFocusChange: ((LiveSourceCardView, Boolean) -> Unit)? = null

    private val cardBackground: GradientDrawable
    private val badgeView: TextView
    private val titleView: TextView
    private val summaryView: TextView
    private val badgesRow: LinearLayout
    private val ctaView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        cardBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = cardBackground
        val padH = context.dp(CARD_PAD_H_DP)
        val padV = context.dp(CARD_PAD_V_DP)
        setPadding(padH, padV, padH, padV)

        badgeView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            text = context.getString(R.string.m3_live_tab)
            gravity = Gravity.CENTER
            maxLines = 1
            setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.m3_accent_dim))
                setStroke(context.dp(1), ContextCompat.getColor(context, R.color.m3_accent))
                cornerRadius = context.dp(6).toFloat()
            }
        }
        addView(badgeView, LayoutParams(
            context.dp(BADGE_W_DP), context.dp(BADGE_H_DP),
        ).apply { marginEnd = context.dp(BADGE_GAP_DP) })

        val middle = LinearLayout(context).apply { orientation = VERTICAL }
        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        middle.addView(titleView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ))
        summaryView = TextView(context, null, 0, R.style.M3Text_Caption).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
        }
        middle.addView(summaryView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(4) })
        badgesRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        middle.addView(badgesRow, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(CHIPS_GAP_DP) })
        addView(middle, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })

        ctaView = TextView(context, null, 0, R.style.M3Text_BodyS).apply {
            maxLines = 1
            setTextColor(ContextCompat.getColor(context, R.color.m3_accent))
        }
        addView(ctaView, LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = context.dp(CTA_GAP_DP) })

        isFocusable = true
        isClickable = true
    }

    fun bind(row: LiveRowModel.Row.SourceRow, cta: String, container: ViewGroup) {
        titleView.text = row.source.name.ifBlank { row.source.url }
        summaryView.text = row.summary
        ctaView.text = cta
        setBadges(row.badges)
        setOnClickListener { onOk?.invoke(this) }
        setOnLongClickListener {
            onLongPress?.invoke(this)
            true
        }
        with(M3Focus) { applyM3CardFocus(container, focusScale = M3Focus.FULL_WIDTH_CARD_FOCUS_SCALE) }
    }

    private fun setBadges(badges: List<LiveRowModel.Badge>) {
        badgesRow.removeAllViews()
        badges.forEachIndexed { i, badge ->
            if (i > 0) {
                badgesRow.addView(View(context), LayoutParams(
                    0, 0,
                ).apply { marginStart = context.dp(CHIP_GAP_DP) })
            }
            val textColorRes = when (badge.kind) {
                LiveRowModel.BadgeKind.NORMAL -> R.color.m3_text_secondary
                LiveRowModel.BadgeKind.REFRESHING -> R.color.m3_accent
                LiveRowModel.BadgeKind.FAILED -> R.color.m3_error
                LiveRowModel.BadgeKind.STALE -> R.color.m3_text_tertiary
                LiveRowModel.BadgeKind.EPG_FAILED -> R.color.m3_text_secondary
            }
            val bgColor = when (badge.kind) {
                LiveRowModel.BadgeKind.REFRESHING -> R.color.m3_accent_dim
                else -> R.color.m3_divider
            }
            badgesRow.addView(TextView(context, null, 0, R.style.M3Text_Caption).apply {
                text = badge.text
                maxLines = 1
                setTextColor(ContextCompat.getColor(context, textColorRes))
                background = GradientDrawable().apply {
                    setColor(ContextCompat.getColor(context, bgColor))
                    cornerRadius = context.dp(CHIP_RADIUS_DP).toFloat()
                }
                val padH = context.dp(CHIP_PAD_H_DP)
                val padV = context.dp(CHIP_PAD_V_DP)
                setPadding(padH, padV, padH, padV)
            })
        }
        badgesRow.visibility = if (badges.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        cardBackground.setColor(
            ContextCompat.getColor(
                context,
                if (gainFocus) R.color.m3_accent_dim else R.color.m3_surface,
            ),
        )
        if (gainFocus) onCardFocusChange?.invoke(this, true)
    }

    private companion object {
        const val CARD_PAD_H_DP = 20
        const val CARD_PAD_V_DP = 18
        const val BADGE_W_DP = 64
        const val BADGE_H_DP = 56
        const val BADGE_GAP_DP = 16
        const val CHIPS_GAP_DP = 10
        const val CHIP_GAP_DP = 8
        const val CHIP_RADIUS_DP = 6
        const val CHIP_PAD_H_DP = 8
        const val CHIP_PAD_V_DP = 3
        const val CTA_GAP_DP = 16
    }
}

/** 直播「添加直播源…」虚线卡（AddCardView 同族精简形态，无协议 chips）。 */
private class LiveAddCardView(context: Context) : LinearLayout(context) {

    var onOk: ((LiveAddCardView) -> Unit)? = null
    var onCardFocusChange: ((LiveAddCardView, Boolean) -> Unit)? = null

    private val cardBackground: GradientDrawable
    private val titleView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        cardBackground = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.m3_surface))
            setStroke(
                context.dp(BORDER_STROKE_DP),
                ContextCompat.getColor(context, R.color.m3_divider),
                context.dp(DASH_WIDTH_DP).toFloat(),
                context.dp(DASH_GAP_DP).toFloat(),
            )
            cornerRadius = context.px(R.dimen.m3_radius_card).toFloat()
        }
        background = cardBackground
        val padH = context.dp(CARD_PAD_H_DP)
        val padV = context.dp(CARD_PAD_V_DP)
        setPadding(padH, padV, padH, padV)

        addView(TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            text = PLUS_GLYPH
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.m3_text_secondary))
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(
                    context.dp(BORDER_STROKE_DP),
                    ContextCompat.getColor(context, R.color.m3_divider),
                )
                cornerRadius = context.dp(BADGE_RADIUS_DP).toFloat()
            }
        }, LayoutParams(
            context.dp(BADGE_W_DP), context.dp(BADGE_H_DP),
        ).apply { marginEnd = context.dp(BADGE_GAP_DP) })

        titleView = TextView(context, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(titleView, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply { weight = 1f })

        isFocusable = true
        isClickable = true
    }

    fun bind(title: String, container: ViewGroup) {
        titleView.text = title
        setOnClickListener { onOk?.invoke(this) }
        with(M3Focus) { applyM3CardFocus(container, focusScale = M3Focus.FULL_WIDTH_CARD_FOCUS_SCALE) }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        cardBackground.setColor(
            ContextCompat.getColor(
                context,
                if (gainFocus) R.color.m3_accent_dim else R.color.m3_surface,
            ),
        )
        if (gainFocus) onCardFocusChange?.invoke(this, true)
    }

    private companion object {
        const val CARD_PAD_H_DP = 20
        const val CARD_PAD_V_DP = 18
        const val BADGE_W_DP = 64
        const val BADGE_H_DP = 56
        const val BADGE_GAP_DP = 16
        const val BORDER_STROKE_DP = 1
        const val DASH_WIDTH_DP = 6
        const val DASH_GAP_DP = 4
        const val BADGE_RADIUS_DP = 6
        const val PLUS_GLYPH = "+"
    }
}

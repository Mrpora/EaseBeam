package io.easebeam.app.ui.player

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.PlayerActivity
import io.easebeam.app.R
import io.easebeam.app.ui.ClockView
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.HeightClass
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.ui.cast.CastKeycaps
import io.easebeam.domain.lan.LanErrorCategory

/**
 * 播放页共享外壳 · 顶/底 OSD、状态提示 pill、续播 toast、错误视图与右上角时钟
 * （跟随 OSD 显隐，ux T4 §3.3.2；阶段 0，spec D3 / §2.3）。
 *
 * 状态所有权：本类持有纯视图与显隐状态（`osdVisible`、`feedback` 计时、续播 toast
 * 快照、错误面/pill/toast 互斥显隐）；顶栏文案、进度数据、键位提示项与状态面选择
 * 由 `PlayerActivity`（后续为模式包）计算后经 setter 调用；不引入 `PlaybackUiState`。
 *
 * 迁移来源均为 `PlayerActivity` 原实现（逐字保留文本/dp/颜色/动画/时序）：
 * `buildViews` 的 OSD 构建、`buildTopBar/buildStatusPill/buildBottomBar/buildKeyHintRow/
 * buildResumeToastCard/buildClockOverlay/ProgressStrip`、`showOsd/scheduleOsdHide/
 * applyOsdVisibilityOnly/applyOsdVisibility`、`showErrorView/showPill/hideTransientOverlays/
 * showFeedback/showResumeToastCard/hideResumeToastCard` 与 `renderOsd` 的反馈/续播路由。
 */
class PlayerChrome(
    private val activity: PlayerActivity,
    // ViewGroup 而非 PlayerView（A3a.6 复审 I-1 测试支撑放宽）：本类只把 OSD 面按层序
    // addView 进宿主容器——PlayerView 是 FrameLayout(ViewGroup) 子类，生产调用点
    // PlayerActivity.buildViews 传 PlayerView 零变化；JVM 测试可用轻量容器构造（仓库
    // 无 Activity 启动先例，media3 UI 视图不在 Robolectric 装配面）。
    private val root: ViewGroup,
) {

    // ---- 视图（程序化构建，无 XML layout；构建后由 Activity 按原层序挂入 root）----
    lateinit var topBar: LinearLayout
        private set
    private lateinit var deviceLabel: TextView
    /** 直播副标行（A3a.6 §3.4 `[频道号 · ]线路 x/y · 分组`；VOD 不调用恒 GONE）。 */
    private lateinit var topSubtitleLabel: TextView
    private lateinit var titleLabel: TextView
    private lateinit var speedBadge: TextView
    lateinit var statusPill: TextView
        private set
    lateinit var bottomBar: LinearLayout
        private set
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    /** 时间+进度行容器（A3a.6 直播无 EPG 整行隐藏，仅键位提示；VOD 恒 VISIBLE）。 */
    private lateinit var progressRow: LinearLayout
    private lateinit var progressStrip: ProgressStrip
    lateinit var keyHintRow: LinearLayout
        private set
    lateinit var resumeToast: LinearLayout
        private set
    private lateinit var resumeToastTitle: TextView
    private lateinit var resumeToastHint: TextView
    /** 卡片期望显隐（动画 endAction 判终态用——OSD applyOsdVisibility 同款中途反悔守卫口径）。 */
    private var resumeToastCardShown = false
    lateinit var errorView: M3ErrorView
        private set
    /** 播放页右上角时钟（M12 §4.5 常驻设计已被 ux T4 spec §3.3.2 推翻：跟随 OSD 显隐；z 序最上不变）。 */
    lateinit var clockView: ClockView
        private set

    // ---- OSD / 反馈状态 ----
    private var osdVisible = true
    private var feedbackText: String? = null
    private var feedbackUntilUptimeMs = 0L

    /**
     * 续播 toast 文本快照：runTick 据此路由渲染面（feedbackText==本快照→右上角卡片，
     * 其余反馈→中央 pill 原语义）；关窗时判「卡片仍显示本 toast」才撤卡片（窗内后到
     * 按键反馈已接管 pill 则不动它——不截断后到反馈的展示时长）。
     */
    private var resumeToastText: String? = null

    /**
     * 续播 toast 标题中强调的时间片段（Activity 按 `resumeFromMs` 经
     * `PlayRecordPolicy.formatPosition` 现算传入；与旧 `resumeToastTitleText` 同源同参）。
     */
    var resumeToastHighlight: String? = null

    /** 需要立即重算状态面时的同步回调（原 `applyOsdVisibility/showFeedback` 内 `runTick()`）。 */
    var onRequestTick: (() -> Unit)? = null

    /**
     * 抽屉是否打开（原 `PlayerActivity.panelOpen`；`showOsd` 早退与显隐判定读取当前值）。
     * 契约：宿主必须返回抽屉的**实时**状态（VOD 接 `PlayerDrawer.panelOpen`），使
     * `applyOsdVisibilityOnly` 的 fade endAction 守卫与抽屉开关不出现分歧。
     */
    var panelOpenProvider: () -> Boolean = { false }

    private val handler = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------ 构建

    /**
     * 构建并挂载 OSD 视图（层序：topBar → statusPill → bottomBar → resumeToast →
     * errorView → clockView；抽屉由 Activity/Task 0.2 插在 errorView 与 clockView 之间）。
     * 顶栏/底栏显示初始值由后续 setter 与 runTick 填充；keyHint 项由 Activity 显式
     * 调用 [setKeyHintItems] 传入（VOD 默认 5 项）。
     */
    fun build() {
        root.addView(buildTopBar())
        root.addView(buildStatusPill())
        root.addView(buildBottomBar())
        root.addView(buildResumeToastCard())
        // 全屏错误视图盖过 OSD 三面（错误态=全屏接管，spec §4.3）；错误态 MENU 不开抽屉
        // （spec §4.7：抽屉打开条件=无播放错误），层序上抽屉仍位于 OSD/错误视图之上
        errorView = M3ErrorView(activity).apply { isFocusable = false }
        root.addView(errorView)
        // 播放页时钟（根层右上角；ux T4 spec §3.3.2 起跟随 OSD 显隐——显隐写入点唯一
        // 在 applyOsdVisibilityOnly；raiseOsdAboveVideo 恒置最上不变，提层≠可见）
        clockView = buildClockOverlay()
        root.addView(clockView)
    }

    // ------------------------------------------------------------ 数据绑定 setter

    /** 顶栏两行：片名（TitleS 单行省略；空则隐藏）+ 来源/副标（BodyS 单行省略）。 */
    fun setTopText(title: CharSequence, source: CharSequence) {
        deviceLabel.text = source
        titleLabel.text = title
        titleLabel.visibility = if (title.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * 直播副标行（A3a.6 spec §3.4：频道名下第三行 `[频道号 · ]线路 x/y · 分组名`，
     * 设备名保留次要行；单行省略）。VOD 路径不调用——初始 GONE 即 VOD 现状零变化。
     */
    fun setTopSubtitle(text: CharSequence?) {
        topSubtitleLabel.text = text ?: ""
        topSubtitleLabel.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** 副标行当前可见（A3a.6 复审 I-1 测试断言缝，internal 只读）。 */
    internal val topSubtitleVisible: Boolean
        get() = ::topSubtitleLabel.isInitialized && topSubtitleLabel.visibility == View.VISIBLE

    /** 底部进度行当前可见（A3a.6 复审 I-1 测试断言缝，internal 只读）。 */
    internal val progressRowVisible: Boolean
        get() = ::progressRow.isInitialized && progressRow.visibility == View.VISIBLE

    /** 倍速徽标显隐（M12 §4.7：仅 !compatActive() && speed≠1.0 显示）。 */
    fun setSpeedBadgeVisible(visible: Boolean) {
        speedBadge.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** 倍速徽标文本（如 `1.5×`）。 */
    fun setSpeedBadgeText(text: CharSequence) {
        speedBadge.text = text
    }

    /**
     * 键位提示行项（key→verb；按原 `buildKeyHintRow` 布局渲染，首项外前置 `·` 分隔符）。
     * VOD 默认由 Activity 传入原有 5 项。
     */
    fun setKeyHintItems(items: List<Pair<String, String>>) {
        val compact = isCompactKeyHintRow(activity.resources.configuration.screenWidthDp)
        val sepGapDp = if (compact) COMPACT_KEY_SEP_GAP_DP else KEY_SEP_GAP_DP
        val keyStyle = R.style.M3Text_Caption
        val verbStyle = if (compact) R.style.M3Text_Caption else R.style.M3Text_BodyS
        keyHintRow.removeAllViews()
        items.forEachIndexed { i, (key, verb) ->
            if (i > 0) {
                keyHintRow.addView(TextView(activity, null, 0, keyStyle).apply {
                    text = KEY_SEPARATOR
                    // minSdk 21：View.getColor 系 API 23+，统一走 ContextCompat（W1/W2 惯例）
                    setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                    applyOsdShadow()
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(sepGapDp)
                    marginEnd = dp(sepGapDp)
                })
            }
            keyHintRow.addView(buildKeyHintItem(key, verb, compact, keyStyle, verbStyle))
        }
    }

    /** 进度条显隐（原 VOD：直播 `INVISIBLE`、点播 `VISIBLE`；时间两端仍由 setter 更新）。 */
    fun setProgressVisible(visible: Boolean) {
        progressStrip.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    /**
     * 底部「时间+进度」整行显隐（A3a.6 spec §3.4：直播无 EPG 时隐藏节目行与进度条，
     * 底栏仅键位提示行；VOD 路径不调用——默认 VISIBLE 即 VOD 现状零变化）。
     */
    fun setProgressRowVisible(visible: Boolean) {
        progressRow.visibility = if (visible) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------ 直播 EPG HUD 行（B.2，spec §3.4）

    /** 直播 EPG 行容器（buildBottomBar 装配；初始 GONE=VOD/无 EPG 零变化）。 */
    private lateinit var liveEpgRow: LinearLayout
    private lateinit var liveEpgNowTitle: TextView
    private lateinit var liveEpgNextTitle: TextView
    private lateinit var liveEpgProgressBar: android.widget.ProgressBar

    /**
     * 直播 EPG HUD 行：当前节目标题（单行省略）+ 只读进度细条（3dp，不可 seek）/
     * 下一节目（tertiary 单行省略）。仅供 `LiveModePack.renderLiveOsd` LIVE 路径经
     * [setLiveEpg] 填充；VOD 不调用（恒 GONE）。
     */
    private fun buildLiveEpgRow() {
        liveEpgNowTitle = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            applyOsdShadow()
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        liveEpgProgressBar = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(LIVE_EPG_BAR_HEIGHT_DP),
            ).apply { topMargin = dp(LIVE_EPG_BAR_GAP_DP) }
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.m3_accent),
            )
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.m3_divider),
            )
            max = LIVE_EPG_BAR_MAX
            progress = 0
            visibility = View.GONE
        }
        liveEpgNextTitle = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            applyOsdShadow()
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        liveEpgRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            visibility = View.GONE
            addView(liveEpgNowTitle)
            addView(liveEpgProgressBar)
            addView(liveEpgNextTitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(LIVE_EPG_BAR_GAP_DP) })
        }
    }

    /**
     * 直播 EPG HUD 行填充（`LiveModePack` LIVE 路径专用）：[now]/[next] 皆 null=整行
     * GONE（无 EPG/过期不显示假数据）；[progress] 内部 clamp 0..1。
     */
    fun setLiveEpg(now: CharSequence?, next: CharSequence?, progress: Float) {
        val visible = now != null || next != null
        liveEpgRow.visibility = if (visible) View.VISIBLE else View.GONE
        if (now != null) {
            liveEpgNowTitle.text = now
            liveEpgNowTitle.visibility = View.VISIBLE
            liveEpgProgressBar.visibility = View.VISIBLE
            liveEpgProgressBar.progress = (progress.coerceIn(0f, 1f) * LIVE_EPG_BAR_MAX).toInt()
        } else {
            liveEpgNowTitle.visibility = View.GONE
            liveEpgProgressBar.visibility = View.GONE
        }
        if (next != null) {
            liveEpgNextTitle.text = next
            liveEpgNextTitle.visibility = View.VISIBLE
        } else {
            liveEpgNextTitle.visibility = View.GONE
        }
    }

    /** 直播 EPG 行当前可见（B.2 E2E 断言缝，internal 只读）。 */
    internal val liveEpgRowVisible: Boolean
        get() = ::liveEpgRow.isInitialized && liveEpgRow.visibility == View.VISIBLE

    /** 总时长/直播文案（底栏右端）。 */
    fun setTotalTime(text: CharSequence) {
        timeTotal.text = text
    }

    /** 当前时间/预览时间（底栏左端）。 */
    fun setCurrentTime(text: CharSequence) {
        timeCurrent.text = text
    }

    /** 已播占比（ProgressStrip 内部自 clamp 0..1）。 */
    fun setProgressFraction(fraction: Float) {
        progressStrip.fraction = fraction
    }

    /** seek 预览占比（-1=无预览哨兵，ProgressStrip 自保留哨兵语义）。 */
    fun setProgressPreview(previewFraction: Float) {
        progressStrip.previewFraction = previewFraction
    }

    /** 进度条重绘（fraction/previewFraction 变更后）。 */
    fun invalidateProgress() {
        progressStrip.invalidate()
    }

    // ------------------------------------------------------------ OSD 显隐

    /** 唤出 OSD（抽屉打开时早退；原本已可见则只重置 5s 自动隐藏计时）。 */
    fun showOsd() {
        // M12 §4.7 抽屉打开时 OSD 强制隐藏：showOsd 直接早退（不内置错误门）
        if (panelOpenProvider()) return
        if (!osdVisible) {
            osdVisible = true
            applyOsdVisibility()
        }
        scheduleOsdHide()
    }

    /** 隐藏 OSD（瞬态浮层由调用方另行 hideTransientOverlays；不等同于自动隐藏计时）。 */
    fun hideOsd() {
        osdVisible = false
        applyOsdVisibilityOnly(panelOpenProvider())
    }

    /** 重置 OSD 自动隐藏计时（默认 5s，原 `OSD_AUTO_HIDE_MS`）。 */
    fun scheduleOsdHide(delayMs: Long = 5_000L) {
        handler.removeCallbacks(osdHideRunnable)
        handler.postDelayed(osdHideRunnable, delayMs)
    }

    /** 取消挂起的 OSD 自动隐藏。 */
    fun cancelOsdHide() {
        handler.removeCallbacks(osdHideRunnable)
    }

    private val osdHideRunnable = Runnable {
        osdVisible = false
        applyOsdVisibility()
    }

    /**
     * M12 §4.7 抽屉 + tick 收敛（P0 修复）：只按 `osdVisible && !panelOpen` 设/动画
     * topBar/bottomBar/clockView 显隐，**不调 runTick**——renderOsd 内可安全调用（防
     * renderOsd→applyOsdVisibility→runTick→renderOsd 无限递归）。
     */
    fun applyOsdVisibilityOnly(panelOpen: Boolean) {
        // OSD 显隐控制顶部/底部条与右上角时钟（ux T4 spec §3.3.2：时钟跟随 OSD——
        // 有意推翻 M12 §4.5 常驻时钟，D7 确认；显隐与淡入淡出/endAction 守卫与
        // topBar/bottomBar 同状态机共用）；中央状态 pill 由 renderOsd 按状态独立管理
        // （等待/缓冲/停止等持久说明在 OSD 隐藏时仍需可见，解释黑屏）
        // M3（spec §4.3）：唤隐动画 220ms decelerate——只加动画参数，显隐状态机
        // （showOsd/osdHideRunnable 与 5s 自动隐）语义不变。
        if (osdVisible && !panelOpen) {
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            clockView.visibility = View.VISIBLE
            // 中途反悔（隐→显）时 animate() 重入即取消旧动画；残留 endAction 由
            // !osdVisible/当前 panel 状态守卫兜住（终态 VISIBLE 不会被误撤）
            topBar.animate().alpha(1f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE).start()
            bottomBar.animate().alpha(1f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE).start()
            clockView.animate().alpha(1f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE).start()
        } else {
            topBar.animate().alpha(0f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE)
                .withEndAction {
                    if (!osdVisible || panelOpenProvider()) topBar.visibility = View.GONE
                }.start()
            bottomBar.animate().alpha(0f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE)
                .withEndAction {
                    if (!osdVisible || panelOpenProvider()) bottomBar.visibility = View.GONE
                }.start()
            clockView.animate().alpha(0f).setDuration(OSD_FADE_MS).setInterpolator(DECELERATE)
                .withEndAction {
                    if (!osdVisible || panelOpenProvider()) clockView.visibility = View.GONE
                }.start()
        }
    }

    /** 既有外部调用语义：OSD 显隐 + 重算 pill（applyOsdVisibilityOnly + runTick）。 */
    private fun applyOsdVisibility() {
        applyOsdVisibilityOnly(panelOpenProvider())
        requestTick() // 恢复/隐藏后按当前状态重算 pill 内容
    }

    // ------------------------------------------------------------ 状态提示 / 错误 / 反馈 / 续播 toast

    /**
     * 反馈/续播提示优先面路由（原 `renderOsd` 尾部 when 的反馈分支）：反馈期内命中
     * 续播快照→右上角卡片，其余反馈→中央 pill（非错误色）；无反馈时执行 [otherwise]
     * 由调用方按错误/会话状态给出下一面。
     */
    fun renderFeedbackOr(otherwise: () -> Unit) {
        val now = SystemClock.uptimeMillis()
        if (now < feedbackUntilUptimeMs && feedbackText != null) {
            val text = feedbackText!!
            if (resumeToastText != null && text == resumeToastText) showResumeToastCard()
            else showPill(text, error = false)
        } else {
            otherwise()
        }
    }

    /**
     * 播放失败全屏错误视图面（W3 T2 换装——原「中央 pill 红字」面退役）：category
     * 经 `RtspProbe.playbackCategory` 或 `LanErrors.findLanCategory` 回退归类后传入，
     * 人话消费 M3ErrorCopy 12 键平移表，null 回落 [fallbackRes] 同原语义；[retryHintRes]
     * 为提示行文案（VOD 沿用 `m3_player_error_hint`）。
     *
     * A3a.6 直播动作区（可选参数转发 [M3ErrorView.render]——VOD 调用点不传零变化）：
     * [primaryLabel]/[onPrimary] 主动作钮、[hintLine] 直播键帽提示行（错误面显示时
     * 底栏主态键位提示由本行承接，spec §3.4）。
     */
    fun showError(
        category: LanErrorCategory?,
        fallbackRes: Int,
        retryHintRes: Int,
        primaryLabel: String? = null,
        onPrimary: (() -> Unit)? = null,
        hintLine: String? = null,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null,
    ) {
        val wasHidden = errorView.visibility != View.VISIBLE
        errorView.render(
            category,
            fallbackRes,
            retryHintRes,
            primaryLabel,
            onPrimary,
            hintLine,
            secondaryLabel,
            onSecondary,
        )
        errorView.visibility = View.VISIBLE
        syncErrorFocusability()
        if (primaryLabel != null && !panelOpenProvider() && (wasHidden || activity.currentFocus == null)) {
            errorView.primaryView.requestFocus()
        }
        statusPill.visibility = View.GONE
        hideResumeToastCard()
    }

    /** 面板/覆盖层打开期间阻断错误页动作钮获取焦点，防止遥控焦点穿透到抽屉后方的「重试」。 */
    fun syncErrorFocusability() {
        val blocked = panelOpenProvider()
        errorView.descendantFocusability =
            if (blocked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (blocked) {
            if (errorView.primaryView.isFocused) errorView.primaryView.clearFocus()
            if (errorView.secondaryView.isFocused) errorView.secondaryView.clearFocus()
        }
    }

    /** 隐藏全屏错误视图（不改 pill/toast；供状态面收敛调用）。 */
    fun hideError() {
        if (errorView.primaryView.isFocused) errorView.primaryView.clearFocus()
        errorView.visibility = View.GONE
    }

    fun showPill(text: String, error: Boolean = false) {
        statusPill.text = text
        statusPill.setTextColor(
            ContextCompat.getColor(activity, if (error) R.color.m3_error else R.color.m3_text_primary),
        )
        // 持久状态说明不受 OSD 自动隐藏影响（黑屏上需保留解释）；短暂反馈跟随 OSD 显隐
        statusPill.visibility = View.VISIBLE
        // W3 T2 三显示面互斥（runTick 收敛链每 tick 重入）：pill 面出现即撤卡片与错误视图
        hideResumeToastCard()
        errorView.visibility = View.GONE
    }

    /** 无遮罩态收敛（PLAYING 且无反馈）：pill/续播卡片/错误视图三面全隐，单一出口。 */
    fun hideTransientOverlays() {
        statusPill.visibility = View.GONE
        hideResumeToastCard()
        errorView.visibility = View.GONE
    }

    /** 短暂按键反馈（2s，中央 pill 或续播快照路由；会唤出 OSD 并立即重算状态面）。 */
    fun showFeedback(text: String) {
        feedbackText = text
        feedbackUntilUptimeMs = SystemClock.uptimeMillis() + PlayerActivity.FEEDBACK_MS
        showOsd()
        requestTick()
    }

    /**
     * 续播 toast 展示（W5 T4 状态机在 Activity；本方法写反馈快照并渲染卡片）：
     * 5s 反馈期（`RESUME_WINDOW_MS`）+ 唤出 OSD + 立即重算。续播快照命中时
     * [renderFeedbackOr] 路由到右上角卡片。
     */
    fun showResumeToast(text: String) {
        resumeToastText = text
        feedbackText = text
        feedbackUntilUptimeMs = SystemClock.uptimeMillis() + PlayerActivity.RESUME_WINDOW_MS
        showOsd()
        requestTick()
    }

    /**
     * 续播 toast 关闭（计时到点/窗内 BACK/新源换窗）：清快照与强调片段；若当前反馈
     * 仍为本 toast 则清反馈并重算（回落状态说明或隐藏，撤卡片随 renderFeedbackOr 收敛
     * 分支完成——与原 closeResumeWindow 匹配分支一致）；后到按键反馈已接管则不截断其展示。
     */
    fun hideResumeToast() {
        val toast = resumeToastText
        resumeToastText = null
        resumeToastHighlight = null
        if (toast != null && feedbackText == toast) {
            feedbackText = null
            feedbackUntilUptimeMs = 0L
            requestTick()
        }
    }

    private fun requestTick() {
        onRequestTick?.invoke()
    }

    // ------------------------------------------------------------ 续播 toast 右上角卡片（W3 T2 视觉换装，spec §4.3）

    /**
     * 续播 toast 卡片（编程式构建，无 layout XML）：player_surface_80 底（ux T5b spec
     * §3.3.1——由 T3 α0x59 升级为 α0xCC，m3_divider 1dp 描边保留）圆角 10 右上角卡片——
     * 标题「已从 42:15 继续」（时间片段 player_accent_readable 加重）+小字
     * 「BACK 从头播放 · 5 秒后消失」（Caption，player_text_tertiary）。贴边守 overscan
     * （EDGE_MARGIN 四向，①席 M-2 同口径）。初始 GONE；显隐由
     * [showResumeToastCard]/[hideResumeToastCard] 驱动（runTick 收敛链每 tick 重入安全）。
     */
    private fun buildResumeToastCard(): View {
        resumeToastTitle = TextView(activity, null, 0, R.style.M3Text_BodyM).apply {
            maxLines = 1 // W4 折行回归——单行语义（toast 卡标题）
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        resumeToastHint = TextView(activity, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
            maxLines = 1 // W4 折行回归——单行语义（toast 卡提示）
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(TOAST_TITLE_HINT_GAP_DP) }
        }
        resumeToast = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            background = GradientDrawable().apply {
                // ux T5b（spec §3.3.1 续播 toast 卡行）：player_surface_80（α0xCC，描边保留）
                setColor(ContextCompat.getColor(activity, R.color.player_surface_80))
                setStroke(dp(TOAST_STROKE_DP), ContextCompat.getColor(activity, R.color.m3_divider))
                cornerRadius = dp(TOAST_RADIUS_DP).toFloat()
            }
            val padH = dp(TOAST_PAD_H_DP)
            setPadding(padH, dp(TOAST_PAD_V_DP), padH, dp(TOAST_PAD_V_DP))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                // 右上角贴边守 overscan（spec §2.3 ≥48dp；底边距 0——卡片不撑高）；
                // M12 §4.7：顶边距=EDGE_MARGIN+56dp 下移到右上角时钟行下方，不与时钟重叠
                // （ux T4 §3.3.2 起时钟随 OSD 显隐，几何预留维持不变）
                val margins = currentOsdMargins()
                setMargins(
                    dp(margins.horizontalDp),
                    dp(margins.verticalDp + 56),
                    dp(margins.horizontalDp),
                    0,
                )
            }
        }
        resumeToast.addView(resumeToastTitle)
        resumeToast.addView(resumeToastHint)
        return resumeToast
    }

    /**
     * 卡片标题富文本：「已从 **42:15** 继续」的时间片段 accent 色+加重（spec §4.3
     * 「时间 accent em」）。时间串由 Activity 经 `PlayRecordPolicy.formatPosition`
     * 现算传入（与快照同源同参——resumeFromMs 窗内不被改写，onNewIntent 换源前必先
     * 关旧窗），indexOf 定位失败（防御性，键文案改写时兜底）则整串原样返回不 span。
     */
    private fun resumeToastTitleText(): CharSequence {
        val title = feedbackText ?: resumeToastText ?: return ""
        val time = resumeToastHighlight ?: return title
        val start = title.indexOf(time)
        if (start < 0) return title
        val spanned = SpannableString(title)
        val flag = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        spanned.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(activity, R.color.player_accent_readable)),
            start, start + time.length, flag,
        )
        spanned.setSpan(StyleSpan(Typeface.BOLD), start, start + time.length, flag)
        return spanned
    }

    /**
     * 卡片显面（渲染路由命中的唯一入口）：装配标题/小字+三面互斥（撤 pill 与错误
     * 视图）+入场动画 150ms decelerate（token m3_dur_toast，spec §5.1 dur-toast）。
     *
     * **show 无条件重入（①席 M-1，OSD applyOsdVisibility show 分支同款）**：90ms
     * 出场在飞（alpha→0 已 start）时窗内重入（runTick 重算/onNewIntent 再次续播开新
     * 窗）若只在「首次可见」分支动画，在飞 endAction 判 [resumeToastCardShown]（已回
     * true）不撤→卡片 VISIBLE+alpha≈0 卡死整个新窗。修复=每次显面无条件 animate()：
     * 重入 start() 取消在飞出场动画，被取消动画不执行 endAction（ViewPropertyAnimator
     * 取消语义）→不误撤；稳态（已可见 alpha=1）下重入=alpha(1→1) 空动画，runTick
     * 每 500ms 重入零视觉扰动。
     */
    private fun showResumeToastCard() {
        resumeToastCardShown = true
        resumeToastTitle.text = resumeToastTitleText()
        resumeToastHint.text = activity.getString(R.string.m3_player_resume_hint)
        statusPill.visibility = View.GONE
        errorView.visibility = View.GONE
        if (resumeToast.visibility != View.VISIBLE) {
            resumeToast.visibility = View.VISIBLE
            resumeToast.alpha = 0f
        }
        resumeToast.animate().alpha(1f)
            .setDuration(activity.resources.getInteger(R.integer.m3_dur_toast).toLong())
            .setInterpolator(DECELERATE)
            .start()
    }

    /**
     * 卡片隐面：出场 90ms decelerate（[TOAST_EXIT_MS] token 外披露值——spec §5.1
     * dur-toast 只钉 150ms 入/「更快出」，量值以代码常量披露）；endAction 的
     * [resumeToastCardShown] 终态守卫=兜底（正常无残留——show 侧重入 start() 取消在飞
     * 出场动画且被取消动画不执行 endAction，见 showResumeToastCard KDoc ①席 M-1）。
     */
    private fun hideResumeToastCard() {
        if (!resumeToastCardShown) return
        resumeToastCardShown = false
        resumeToast.animate().alpha(0f)
            .setDuration(TOAST_EXIT_MS)
            .setInterpolator(DECELERATE)
            .withEndAction { if (!resumeToastCardShown) resumeToast.visibility = View.GONE }
            .start()
    }

    // ------------------------------------------------------------ 视图构建（spec §4.4 视觉规范）

    /**
     * 播放页右上角时钟浮层：圆角 8dp 衬底 α[CLOCK_SCRIM_ALPHA]——ux T5b
     * spec §3.3.1 时钟衬底行：α0xCC（80% 黑，覆盖 T3 α0x59）+
     * m3_text_primary 文本（不透明+轻阴影），距右/上 EDGE_MARGIN=48dp。
     * 显隐语义（ux T4 spec §3.3.2，已推翻 M12 §4.5 常驻设计）：跟随 OSD——
     * `osdVisible && !panelOpen`，显隐写入点唯一在 [applyOsdVisibilityOnly]。
     */
    private fun buildClockOverlay(): ClockView = ClockView(activity).apply {
        setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
        applyOsdShadow()
        val padH = dp(10)
        val padV = dp(4)
        setPadding(padH, padV, padH, padV)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.argb(CLOCK_SCRIM_ALPHA, 0, 0, 0))
            cornerRadius = dp(8).toFloat()
        }
        isFocusable = false
        isClickable = false
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            val margins = currentOsdMargins()
            setMargins(
                dp(margins.horizontalDp),
                dp(margins.verticalDp),
                dp(margins.horizontalDp),
                0,
            )
        }
    }

    /**
     * 顶部标题栏（M3 spec §4.3：片名 TitleS 24sp+来源 BodyS 16sp，黑色淡出遮罩底）：
     * 遮罩=屏边等宽淡出（豁免②可读性语义，KeyBarView 同款三停点近似）；内容侧
     * 内边距四周守 overscan——贴屏顶侧纵向也用 EDGE_MARGIN（spec §2.3 纵向 ~5%
     * ≈54px，PADDING_OSD 的 20dp 不够；①席 M-2）。
     */
    private fun buildTopBar(): View {
        // W4 出口用户指摘折行回归——单行语义：OSD 顶部片名/来源行超长恒单行尾省略，
        // 防长片名把 TitleS 24sp 挤成两行遮挡视频（单行短文案设计）
        deviceLabel = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
            applyOsdShadow()
            maxLines = 1 // W4 折行回归——单行语义（来源行）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // A3a.6 直播副标行（spec §3.4）：频道名与设备名之间；默认 GONE=VOD 现状零变化
        topSubtitleLabel = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
            applyOsdShadow()
            maxLines = 1 // 单行语义（副标行）
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        titleLabel = TextView(activity, null, 0, R.style.M3Text_TitleS).apply {
            applyOsdShadow()
            maxLines = 1 // W4 折行回归——单行语义（片名）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // M12 §4.7 + ux T5b：片名行尾倍速徽标（player_accent_readable 字；底=player_accent_80）
        speedBadge = TextView(activity, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(activity, R.color.player_accent_readable))
            applyOsdShadow()
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(activity, R.color.player_accent_80))
                cornerRadius = dp(PlayerActivity.SPEED_BADGE_RADIUS_DP).toFloat()
            }
            val padH = dp(8)
            val padV = dp(2)
            setPadding(padH, padV, padH, padV)
            maxLines = 1
            visibility = View.GONE
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(speedBadge, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(PlayerActivity.SPEED_BADGE_GAP_DP) })
        }
        topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            background = osdFadeScrim(fromTop = true)
            // M12 §4.5/§4.7：right = EDGE_MARGIN + 72dp(时钟区) + 16dp 间距——标题/来源单行
            // 省略不伸到右上角时钟下方（不依赖时钟实测宽度；ux T4 起时钟随 OSD 显隐）
            val margins = currentOsdMargins()
            setPadding(
                dp(margins.horizontalDp),
                dp(margins.verticalDp),
                dp(margins.horizontalDp + CLOCK_RESERVE_DP + 16),
                dp(PlayerActivity.PADDING_OSD),
            )
            addView(titleRow)
            addView(topSubtitleLabel)
            addView(deviceLabel)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        }
        return topBar
    }

    /** 中央状态 pill：圆角胶囊衬底，屏幕居中。 */
    private fun buildStatusPill(): View {
        statusPill = TextView(activity).apply {
            isFocusable = false
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
            setLineSpacing(0f, PlayerActivity.LINE_SPACING)
            background = roundedScrim(radiusDp = 24f)
            // M9-D3（提示面层次感）：pill 6dp elevation+背景提亮 surface——黑屏上浮起
            // 可辨为提示面而非画面元素（TV 暗底轻阴影+提亮为主）
            elevation = dp(6).toFloat()
            val padH = dp(PlayerActivity.PADDING_OSD)
            setPadding(padH, dp(12), padH, dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER }
        }
        return statusPill
    }

    /**
     * 底部进度区（M3 spec §4.3）：自绘 ProgressStrip（8dp 轨+m3_accent 填充+knob 光圈）
     * +时间两端 BodyS tabular-nums+键位提示行（§8 播放页行，键帽=1dp m3_divider 描边
     * 圆角小框——KeyBarView 键帽同款）；黑色淡出遮罩底（同 topBar 遮罩语义）。
     */
    private fun buildBottomBar(): View {
        timeCurrent = timeLabel()
        timeTotal = timeLabel()
        progressStrip = ProgressStrip(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(KNOB_DIAMETER_DP + HALO_RING_DP * 2),
                1f,
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timeCurrent)
            addView(progressStrip)
            addView(timeTotal)
        }
        progressRow = row
        bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            background = osdFadeScrim(fromTop = false)
            // UI-10：按 HeightClass 响应式收紧 COMPACT 高度下纵向/横向边距（720p@320 = 24dp V / 28dp H）
            val margins = currentOsdMargins()
            setPadding(
                dp(margins.horizontalDp),
                dp(PlayerActivity.PADDING_OSD),
                dp(margins.horizontalDp),
                dp(margins.verticalDp),
            )
            addView(row)
            // B.2（spec §3.4）：直播 EPG HUD 行（当前节目+只读进度细条/下一节目）——
            // 位于 VOD 时间进度行与键位提示行之间；VOD 路径不触碰（初始 GONE 零变化）。
            buildLiveEpgRow()
            addView(liveEpgRow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(KEY_ROW_GAP_DP) })
            keyHintRow = buildKeyHintRow()
            addView(keyHintRow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(KEY_ROW_GAP_DP) })
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
            }
        }
        return bottomBar
    }

    /**
     * 键位提示行容器（M12 §4.7 播放页行）：键帽（CastKeycaps.KEY_CAP_OK/KEY_CAP_MENU）
     * 与中文键名（上/下/左右）走 Caption 置 1dp m3_divider 描边圆角 6 小框（KeyBarView
     * 键帽同款常量），动词 BodyS tertiary。纯展示行（无焦点无点击），随 bottomBar
     * 一并受 OSD 显隐控制；内容由 [setKeyHintItems] 填充。
     */
    private fun buildKeyHintRow(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /** 单条提示=键帽盒（Caption+m3_divider 描边圆角 6）+动词（宽屏 BodyS / 窄屏 Caption tertiary）。 */
    private fun buildKeyHintItem(
        key: String,
        verb: String,
        compact: Boolean,
        keyStyle: Int,
        verbStyle: Int,
    ): View {
        val boxPadH = dp(if (compact) COMPACT_KEY_BOX_PAD_H_DP else CastKeycaps.KEY_BOX_PAD_H_DP)
        val verbGap = dp(if (compact) COMPACT_KEY_VERB_GAP_DP else KEY_VERB_GAP_DP)
        val keyView = TextView(activity, null, 0, keyStyle).apply {
            text = key
            setTextColor(ContextCompat.getColor(activity, R.color.m3_text_primary))
            applyOsdShadow()
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(
                    dp(CastKeycaps.KEY_BOX_STROKE_DP),
                    ContextCompat.getColor(activity, R.color.m3_divider),
                )
                cornerRadius = dp(CastKeycaps.KEY_BOX_RADIUS_DP).toFloat()
            }
            setPadding(boxPadH, dp(CastKeycaps.KEY_BOX_PAD_V_DP), boxPadH, dp(CastKeycaps.KEY_BOX_PAD_V_DP))
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(keyView)
            addView(TextView(activity, null, 0, verbStyle).apply {
                text = verb
                setTextColor(ContextCompat.getColor(activity, R.color.player_text_tertiary))
                applyOsdShadow()
                // W4 折行回归——动词短语恒单行；不 ellipsize：窄屏已收紧间距/字号保证 5 项全显示
                maxLines = 1
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = verbGap })
        }
    }

    private fun currentOsdMargins(): OsdMargins =
        osdMargins(
            FormFactors.from(activity.resources).heightClass,
            activity.resources.configuration.screenWidthDp,
        )

    /** 时间两端（BodyS 16sp）：tabular-nums 数字等宽（spec §4.3），跳动不窜位。 */
    private fun timeLabel() = TextView(activity, null, 0, R.style.M3Text_BodyS).apply {
        setTextColor(ContextCompat.getColor(activity, R.color.player_text_secondary))
        applyOsdShadow()
        fontFeatureSettings = TIME_TABULAR_NUMS
        minWidth = dp(72)
        gravity = Gravity.CENTER_VERTICAL
    }

    /** 浮层 OSD 文本轻阴影（ux T5b：强化任意亮帧/纹理边缘可读性，不影响主页 KeyBarView）。 */
    private fun TextView.applyOsdShadow() {
        val d = activity.resources.displayMetrics.density
        setShadowLayer(2f * d, 0f, 1f * d, OSD_TEXT_SHADOW_COLOR)
    }

    /**
     * OSD 黑色淡出遮罩（M3 spec §4.3，渐变豁免②可读性语义——KeyBarView 同款）：
     * 屏边等宽，透明→80% 近黑 (#0B0F12)（ux T5b fix：[PLAYER_FADE_COLORS] 7 等距停点
     * 本地数组，过渡带压缩至内缘 1/6≈16.7% ≈40–48px，确保 deviceLabel/timeLabel 全行
     * 均处于 α0xCC 平台或 ≥0.787 带内，纯白帧对比度 ≥6.3:1）；[fromTop]=true 顶栏，
     * false 底栏。
     */
    private fun osdFadeScrim(fromTop: Boolean): android.graphics.drawable.Drawable =
        if (fromTop) {
            // 像素实测确认 GradientDrawable 会在 topBar 底缘 1px 采样回绕出 #CC0B0F12 暗线；
            // 改用 LinearGradient(CLAMP) 并在底缘前 2px 收束到 alpha=0，彻底消除接缝（色值不变）。
            val topColors = PLAYER_FADE_COLORS.reversedArray()
            object : android.graphics.drawable.Drawable() {
                private val paint = Paint(Paint.DITHER_FLAG)
                private var lastH = -1

                override fun draw(canvas: android.graphics.Canvas) {
                    val b = bounds
                    val h = b.height()
                    if (h <= 0 || b.width() <= 0) return
                    if (h != lastH) {
                        lastH = h
                        val endY = (b.bottom - 2).coerceAtLeast(b.top + 1).toFloat()
                        paint.shader = android.graphics.LinearGradient(
                            0f, b.top.toFloat(), 0f, endY,
                            topColors, null, android.graphics.Shader.TileMode.CLAMP,
                        )
                    }
                    canvas.drawRect(b, paint)
                }

                override fun setAlpha(alpha: Int) {
                    paint.alpha = alpha
                }

                override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                    paint.colorFilter = colorFilter
                }

                @Deprecated("Deprecated in Java")
                override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
            }
        } else {
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, PLAYER_FADE_COLORS)
        }

    /** OSD 元素衬底：player_scrim_80（#CC000000，ux T5b osd_scrim 播放器专用化）+ 圆角（默认 16dp，spec §4.4）。 */
    private fun roundedScrim(radiusDp: Float = 16f): GradientDrawable =
        GradientDrawable().apply {
            setColor(ContextCompat.getColor(activity, R.color.osd_scrim))
            cornerRadius = dp(radiusDp)
        }

    private fun dp(v: Int): Int = M3Dim.dp(activity, v)

    private fun dp(v: Float): Float = v * activity.resources.displayMetrics.density

    /**
     * 自绘进度条（brief：底部进度条自绘 View；M3 spec §4.3 + M12 §4.7：8dp 轨、
     * m3_divider 底、m3_accent 填充、白色 22dp knob+4dp 光圈（由 m3_accent 派生）。
     * knob 锚点=已播位置；seek 预览期（previewFraction≥0）knob 锚到预览位置
     * （原预览游标并入 knob 视觉——previewFraction 语义零变更，仅绘制面换装）。
     */
    private inner class ProgressStrip(context: android.content.Context) : View(context) {

        /**
         * 已播占比（E-5 W4 出口挂账「ProgressStrip clamp」——组件级入参防越界：
         * 0..1 clamp 防越界绘制。现调用面 renderOsd 侧已 coerce，双 coerce 幂等等价；
         * 本护栏防未来调用方绕过 caller 侧收敛直接越界）。
         */
        var fraction: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
            }

        /** seek 预览占比（-1=无预览哨兵——负值原样保留哨兵语义，非负值 0..1 clamp 同上）。 */
        var previewFraction: Float = -1f // -1 = 无预览
            set(value) {
                field = if (value < 0f) value else value.coerceIn(0f, 1f)
            }

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // minSdk 21：View.getColor 系 API 23+，统一走 ContextCompat（W1/W2 惯例）
            color = ContextCompat.getColor(context, R.color.m3_divider)
        }
        private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(context, R.color.m3_accent)
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // knob 4dp 光圈：由 m3_accent 资源派生（M12 §4.7 取代旧硬编码青绿）
            val accent = ContextCompat.getColor(context, R.color.m3_accent)
            color = Color.argb(HALO_ALPHA, Color.red(accent), Color.green(accent), Color.blue(accent))
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val barH = dp(PlayerActivity.BAR_HEIGHT_DP).toFloat()
            val top = (height - barH) / 2f
            val radius = barH / 2f
            canvas.drawRoundRect(0f, top, width.toFloat(), top + barH, radius, radius, trackPaint)
            val knobR = dp(KNOB_DIAMETER_DP) / 2f
            val haloR = knobR + dp(HALO_RING_DP)
            // knob 锚点：seek 预览期锚预览位置；常态锚已播位置。夹在光圈内防边缘裁半；
            // min/max 再对 width/2 取向内者，防极窄窗口 haloR>width/2 时 minimum>maximum
            // 抛 IllegalArgumentException（①席 I-2）
            val anchorFraction = if (previewFraction >= 0f) previewFraction else fraction
            val knobCx = (width * anchorFraction).coerceIn(
                minOf(haloR, width / 2f),
                maxOf(width - haloR, width / 2f),
            )
            // 已播填充锚 knob 中心；fraction≈0 时因夹持留 barH 短桩（视觉边角，①席 I-1
            // 接受现状注明：不回退锚点设计，0 宽窗口下 fill 画零宽矩形=无像素无副作用）
            val playedW = knobCx.coerceAtLeast(barH)
            canvas.drawRoundRect(0f, top, playedW, top + barH, radius, radius, playedPaint)
            val cy = top + barH / 2f
            canvas.drawCircle(knobCx, cy, haloR, haloPaint)
            canvas.drawCircle(knobCx, cy, knobR, knobPaint)
        }
    }

    companion object {
        /** OSD 唤隐动画时长（M3 spec §4.3「唤隐 220ms decelerate」；显隐状态机零触碰）。 */
        private const val OSD_FADE_MS = 220L

        /** 续播 toast 卡片：圆角 10/描边 1dp/内边距（spec §4.3 右上角卡片形态）。 */
        private const val TOAST_RADIUS_DP = 10
        private const val TOAST_STROKE_DP = 1
        private const val TOAST_PAD_H_DP = 20
        private const val TOAST_PAD_V_DP = 12

        /** 卡片标题→小字间距（纵向节奏披露）。 */
        private const val TOAST_TITLE_HINT_GAP_DP = 6

        /**
         * 续播 toast 卡片出场时长（spec §5.1 dur-toast=150ms 入/「更快出」——出值
         * token 外披露值，量值以本常量披露；入场走 R.integer.m3_dur_toast 消费 token）。
         */
        private const val TOAST_EXIT_MS = 90L

        /** 时间两端 tabular-nums 数字等宽（spec §4.3）。 */
        private const val TIME_TABULAR_NUMS = "tnum"

        internal data class OsdMargins(val horizontalDp: Int, val verticalDp: Int)

        internal const val COMPACT_OSD_MARGIN_H_DP = 28
        internal const val COMPACT_OSD_MARGIN_V_DP = 24
        internal const val COMPACT_KEY_HINT_WIDTH_DP = 700
        internal const val COMPACT_KEY_BOX_PAD_H_DP = 5
        internal const val COMPACT_KEY_VERB_GAP_DP = 4
        internal const val COMPACT_KEY_SEP_GAP_DP = 5

        /**
         * UI-10：按高度分级与屏宽返回 OSD 安全边距：
         * - COMPACT 高度（720p@320）：28dp H × 24dp V；
         * - 窄宽竖屏（<700dp 但非 COMPACT 高度，如 540×960）：28dp H × 48dp V，保证 5 组键帽不溢出；
         * - MEDIUM/EXPANDED 且宽 ≥700dp：维持 48dp H × 48dp V。
         */
        internal fun osdMargins(
            heightClass: HeightClass,
            screenWidthDp: Int = COMPACT_KEY_HINT_WIDTH_DP,
        ): OsdMargins = OsdMargins(
            horizontalDp = if (heightClass == HeightClass.COMPACT || isCompactKeyHintRow(screenWidthDp)) {
                COMPACT_OSD_MARGIN_H_DP
            } else {
                PlayerActivity.EDGE_MARGIN
            },
            verticalDp = if (heightClass == HeightClass.COMPACT) {
                COMPACT_OSD_MARGIN_V_DP
            } else {
                PlayerActivity.EDGE_MARGIN
            },
        )

        /** UI-10：窄屏 (<700dp) 收紧底部键帽间距，确保 5 组 VOD 提示无裁切完整显示。 */
        internal fun isCompactKeyHintRow(screenWidthDp: Int): Boolean =
            screenWidthDp < COMPACT_KEY_HINT_WIDTH_DP

        // E-4：键帽盒四常量（描边/圆角/内距）收编 CastKeycaps 单点（KeyBarView 同款同值——
        // 原本地常量删除）；键名-动词间距/分隔点间距为本页布局量值保留
        private const val KEY_VERB_GAP_DP = 9
        private const val KEY_SEP_GAP_DP = 12
        private const val KEY_ROW_GAP_DP = 12

        /** 直播 EPG HUD 行（B.2）：只读进度细条 3dp + 行内纵距 4dp + 进度满刻度。 */
        private const val LIVE_EPG_BAR_HEIGHT_DP = 3
        private const val LIVE_EPG_BAR_GAP_DP = 4
        private const val LIVE_EPG_BAR_MAX = 10_000

        /** 提示项分隔符（§8 串的「 · 」）。 */
        private const val KEY_SEPARATOR = "·"

        /** knob 22dp 白圆+外圈 4dp 光圈（M12 §4.7：由 m3_accent 派生 35% 透明度）。 */
        private const val KNOB_DIAMETER_DP = 22
        private const val HALO_RING_DP = 4
        private const val HALO_ALPHA = 0x59 // 0.35*255≈89

        /**
         * OSD 顶/底栏黑色淡出遮罩 7 等距停点（ux T5b fix：API-21 兼容压缩过渡带——
         * `[0x00, 0xCC×6]` 使内缘过渡段仅占栏高 1/6≈16.7%（约 36–48px 柔和淡出），
         * 确保 `deviceLabel`（VOD 0.193 / LIVE 0.164）与 `timeCurrent`/`timeTotal`
         * （0.203）全行落在 α0xCC 平台或 α≥0.787 带内，`#D8E0E6` 在纯白帧上 ≥7.5:1）。
         * **本地新数组**替代共享源——红线：共享数组 [CastKeycaps.FADE_SCRIM_BOTTOM]
         * 本身不改（主页 KeyBarView/浏览页键位条三页联动面维持现状）。
         */
        internal val PLAYER_FADE_COLORS = intArrayOf(
            Color.argb(0x00, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
            Color.argb(0xCC, 0x0B, 0x0F, 0x12),
        )

        /** 浮层 OSD 文本轻阴影色（ux T5b：值同 [R.color.player_scrim_80] = #CC000000；companion 常量无 Context 无法直引资源）。 */
        private const val OSD_TEXT_SHADOW_COLOR = 0xCC000000.toInt()

        /** 唤隐插值器（decelerate；进程级单例复用）。 */
        private val DECELERATE = DecelerateInterpolator()

        /** M12 §4.5/§4.7：topBar 右侧为右上角时钟预留宽度（不依赖时钟实测宽度；ux T4 起时钟随 OSD 显隐）。 */
        private const val CLOCK_RESERVE_DP = 72

        /**
         * M12 §4.5：播放页时钟衬底黑——ux T5b spec §3.3.1 时钟衬底行 α0xCC（80% 黑，
         * 覆盖 T3 α0x59）。internal=PlayerColorsTest 钉面缝。
         */
        internal const val CLOCK_SCRIM_ALPHA = 0xCC
    }
}

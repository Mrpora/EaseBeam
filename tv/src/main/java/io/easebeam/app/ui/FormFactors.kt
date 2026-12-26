package io.easebeam.app.ui

import android.content.res.Configuration
import android.content.res.Resources
import io.easebeam.app.R

/**
 * 宽类（官方 WindowSizeClass，spec §3.2.1）：COMPACT(<600dp) / MEDIUM(600-840dp) /
 * EXPANDED(≥840dp)。断点只改参数不改布局树（spec §3.2 方案 A 路线）。
 */
enum class WidthClass { COMPACT, MEDIUM, EXPANDED }

/**
 * 高类（补充 WindowSizeClass 纵向维度）：COMPACT(<450dp) / MEDIUM(450-649dp) /
 * EXPANDED(≥650dp)。供主页 chrome 压缩与排版密度分级，避免 720p@320（360dp 高）过度占空。
 */
enum class HeightClass { COMPACT, MEDIUM, EXPANDED }

/**
 * 断点纯函数（宽度 dp→宽类；600/840 为官方两档边界值，测试逐字钉面 599/600/839/840）。
 */
fun classOf(widthDp: Int): WidthClass = when {
    widthDp < 600 -> WidthClass.COMPACT
    widthDp < 840 -> WidthClass.MEDIUM
    else -> WidthClass.EXPANDED
}

/**
 * 高度断点纯函数（高度 dp→高类；450/650 为两档边界值）。
 */
fun heightClassOf(heightDp: Int): HeightClass = when {
    heightDp < 450 -> HeightClass.COMPACT
    heightDp < 650 -> HeightClass.MEDIUM
    else -> HeightClass.EXPANDED
}

/**
 * FormFactors 单点（T2 spec §3.2.1）：宽类 + 高类 + isTv 形态 + overscan 安全区 +
 * 响应式 Home Chrome 度量，供本轮 splash 锚定、主页响应式布局与后续迁移统一取用。
 *
 * - 断点由 [Resources.getConfiguration] 的 `screenWidthDp`/`screenHeightDp` 计算（官方口径：
 *   类值随窗口而非设备变化——TV 设备 rotation 恒定，断点仅冷启计算；**非 TV 迁移期须响应
 *   onConfigurationChanged 动态重算**，入口=[FormFactors.recalc]）。
 * - isTv=`UI_MODE_TYPE_TELEVISION`（uiMode 类型位）。
 * - overscanMarginDp：TV=48dp（现状观感不变）/ 非 TV=0（迁移期入口）。
 */
data class FormFactors(
    val widthClass: WidthClass,
    val isTv: Boolean,
    val screenWidthDp: Int = defaultWidthDp(widthClass),
    val screenHeightDp: Int = DEFAULT_SCREEN_HEIGHT_DP,
) {

    /** 高度分级（<450 COMPACT / 450..649 MEDIUM / ≥650 EXPANDED）。 */
    val heightClass: HeightClass
        get() = heightClassOf(screenHeightDp)

    /** overscan 安全区（spec §3.2.3 参数化：TV=48 维持现状，非 TV=0）。 */
    val overscanMarginDp: Int
        get() = if (isTv) TV_OVERSCAN_DP else NON_TV_OVERSCAN_DP

    /** 主页水平页边距 dp：窄屏收紧保内容宽度，TV 宽屏保留 72dp 呼吸与 overscan 安全区。 */
    val pageMarginDp: Int
        get() = when {
            widthClass == WidthClass.COMPACT -> 16
            widthClass == WidthClass.MEDIUM -> 28
            screenWidthDp < 960 -> 48
            else -> 72
        }

    /** 顶栏状态带高度 dp（按高度分级压缩，720p@320 留足内容区）。 */
    val statusBarHeightDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 56
            HeightClass.MEDIUM -> 72
            HeightClass.EXPANDED -> 96
        }

    /** 底部键位条高度 dp（按高度分级压缩）。 */
    val keyBarHeightDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 48
            HeightClass.MEDIUM -> 64
            HeightClass.EXPANDED -> 88
        }

    /** 胶囊 Tab 条高度 dp（按高度分级微调）。 */
    val tabHeightDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 36
            HeightClass.MEDIUM -> 40
            HeightClass.EXPANDED -> 44
        }

    /** 顶栏 ↔ Tab 条间距 dp。 */
    val topBarGapDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 6
            HeightClass.MEDIUM -> 8
            HeightClass.EXPANDED -> 12
        }

    /** Tab 条 ↔ 内容区间距 dp。 */
    val tabBarGapDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 6
            HeightClass.MEDIUM -> 8
            HeightClass.EXPANDED -> 8
        }

    /** 内容区顶部内边距 dp。 */
    val contentTopPadDp: Int
        get() = when (heightClass) {
            HeightClass.COMPACT -> 4
            HeightClass.MEDIUM -> 8
            HeightClass.EXPANDED -> 12
        }

    /** 品牌副标题是否展示（宽屏 ≥840dp 展示，窄屏隐藏防顶栏挤压重叠）。 */
    val showAppSubtitle: Boolean
        get() = widthClass == WidthClass.EXPANDED

    /** 最近播放网格列数：可用宽 <600dp→2 列 / 600..999dp→3 列 / ≥1000dp→4 列。 */
    fun recentColumns(availWidthDp: Int): Int = when {
        availWidthDp < 600 -> 2
        availWidthDp < 1000 -> 3
        else -> 4
    }

    /**
     * 迁移期重算入口（onConfigurationChanged 接线预留，spec §3.2.1 注记）：以新
     * configuration 重算并返回新实例（不可变数据类，调用方持有 var 引用自行替换）。
     */
    fun recalc(res: Resources): FormFactors = from(res)

    companion object {
        /** TV overscan（spec §3.3「内容守 48dp overscan」单点；EDGE_MARGIN 语义源）。 */
        const val TV_OVERSCAN_DP = 48

        /** 非 TV overscan（迁移期入口，本轮全链无消费——TV=48 观感不变红线）。 */
        const val NON_TV_OVERSCAN_DP = 0

        /** 兼容双参构造时的缺省屏高（1080p@320 基准）。 */
        const val DEFAULT_SCREEN_HEIGHT_DP = 540

        private fun defaultWidthDp(widthClass: WidthClass): Int = when (widthClass) {
            WidthClass.COMPACT -> 411
            WidthClass.MEDIUM -> 720
            WidthClass.EXPANDED -> 960
        }

        fun from(res: Resources): FormFactors {
            val c = res.configuration
            val isTv = (c.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
                Configuration.UI_MODE_TYPE_TELEVISION
            return FormFactors(
                widthClass = classOf(c.screenWidthDp),
                isTv = isTv,
                screenWidthDp = c.screenWidthDp,
                screenHeightDp = c.screenHeightDp,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 屏幕度量换算单点（四直除点收敛口，spec §3.2.2/§3.2.5）
//
// 本文件是 check_ux_units.sh 白名单内唯一允许消费 widthPixels/heightPixels 的主源文件：
// 所有「屏宽/屏高相关布局计算」必须经本节纯函数（dp 口径，密度只在最终 px 换算出现）。
// ---------------------------------------------------------------------------

/** 抽屉固定宽（spec §3.2.2：`widthPixels/3`→340dp）。 */
const val DRAWER_WIDTH_DP = 340

/** 抽屉 clamp 最小可视余量（spec §3.2.2/R2-P3-3 参考值 72dp，真机观感微调归真机轮）。 */
const val DRAWER_MIN_VISIBLE_DP = 72

/** 许可证滚动区固定高上限（spec §3.2.2：`heightPixels×0.55`→520dp 上限+内容滚动）。 */
const val LICENSE_SCROLL_MAX_DP = 520

/**
 * 许可证滚动区屏幕防溢出余量：AlertDialog 不自动收缩固定高子 View，滚动区一概不得
 * 超出「屏高−余量」（标题/按钮/padding 的保守预留），否则关闭按钮被裁出屏幕。
 */
const val LICENSE_SCROLL_SCREEN_RESERVE_DP = 200

/** 弹窗最大宽度 dp（UI-03：大屏不拉成贴边长条）。 */
const val DIALOG_WIDTH_MAX_DP = 560

/** 弹窗宽度相对屏宽预留安全边距 dp（左右各 32dp）。 */
const val DIALOG_WIDTH_RESERVE_DP = 64

/** 弹窗最小宽度 dp（极窄屏保可读）。 */
const val DIALOG_WIDTH_MIN_DP = 240

/** 弹窗滚动体最大高度 dp（UI-03：1080p/720p 下标题与底栏恒常可见）。 */
const val DIALOG_SCROLL_MAX_DP = 520

/** 弹窗滚动体相对屏高预留给固定标题/底栏/边距的余量 dp（实测 header+footer 约 130dp）。 */
const val DIALOG_SCROLL_RESERVE_DP = 148

/** 弹窗滚动体最小高度 dp（极矮屏保至少可见数行内容）。 */
const val DIALOG_SCROLL_MIN_DP = 140

/** 弹窗宽度 dp 纯函数：`min(560, screenWidthDp - 64)`（保底 240dp）。 */
fun dialogWidthDp(screenWidthDp: Int): Int =
    minOf(DIALOG_WIDTH_MAX_DP, (screenWidthDp - DIALOG_WIDTH_RESERVE_DP).coerceAtLeast(DIALOG_WIDTH_MIN_DP))

/** 弹窗宽度 px 运行时入口。 */
fun dialogWidthPx(res: Resources): Int =
    dpPx(res, dialogWidthDp(res.configuration.screenWidthDp))

/** 弹窗滚动体最大高度 dp 纯函数：`min(520, screenHeightDp - 168)`（保底 140dp）。 */
fun dialogScrollMaxHeightDp(screenHeightDp: Int): Int =
    minOf(DIALOG_SCROLL_MAX_DP, screenHeightDp - DIALOG_SCROLL_RESERVE_DP).coerceAtLeast(DIALOG_SCROLL_MIN_DP)

/** 弹窗滚动体最大高度 px 运行时入口。 */
fun dialogScrollMaxHeightPx(res: Resources): Int =
    dpPx(res, dialogScrollMaxHeightDp(res.configuration.screenHeightDp))

/**
 * 抽屉宽 dp 纯函数：340dp，clamp ≤ 屏宽−72dp（窄屏保右侧最小可视余量）。
 * 单测钉面见 FormFactorsTest（960→340 / 412→340 / 411→339 / 300→228）。
 */
fun drawerWidthDp(screenWidthDp: Int): Int =
    DRAWER_WIDTH_DP.coerceAtMost(screenWidthDp - DRAWER_MIN_VISIBLE_DP)

/** 抽屉宽 px（运行时入口：screenWidthDp 断点语义 + 密度终换算）。 */
fun drawerWidthPx(res: Resources): Int =
    dpPx(res, drawerWidthDp(res.configuration.screenWidthDp))

/**
 * 最近行卡宽 px 纯函数：**m3_card_width token（288dp）封顶**，超宽屏不再随屏放大；
 * 窄屏回退=「token 与 columns 列均分」取小（可用宽−列距×(columns-1) 后 columns 等分）。
 * TV 三档分辨率下 token 不触发（3 列时回退值=旧 `widthPixels` 直除公式逐值等价，
 * 主页构图无回归；FormFactorsTest 逐值钉面 517/304/410）。
 */
fun recentCardWidthPx(widthAvailablePx: Int, colGapPx: Int, cardMaxPx: Int, columns: Int): Int =
    minOf(cardMaxPx, (widthAvailablePx - (columns - 1) * colGapPx) / columns)

/** 最近行缩略图在紧凑屏高（COMPACT <450dp）下预留的垂直外框 dp：卡内非图高度(90)+滚区上下余量(28)。 */
const val COMPACT_RECENT_NON_ART_DP = 118

/** 最近行缩略图在紧凑屏高下的最小可读高度 dp。 */
const val COMPACT_RECENT_ART_MIN_DP = 56

/**
 * 最近行缩略图 16:9 等比高度 px（按内容宽等比缩放，消除固定 m9_card_art_height
 * 在各分辨率与列数下的 18–52% 裁切）。
 */
fun recentArtHeightPx(artWidthPx: Int): Int = (artWidthPx * 9) / 16

/**
 * 最近行缩略图高度 px（带屏高防溢出）：MEDIUM/EXPANDED 保持严格 16:9；
 * COMPACT（<450dp，如 720p@320=360dp / 1920x810@320=405dp）额外按可用行高封顶，
 * 避免卡片正文/进度条被底栏 KeyBarView 裁切或焦点环越界叠画。
 */
fun recentArtHeightPx(artWidthPx: Int, ff: FormFactors, density: Float): Int {
    val ratioHeight = recentArtHeightPx(artWidthPx)
    if (ff.heightClass != HeightClass.COMPACT) return ratioHeight
    val availHeightDp = ff.screenHeightDp - (
        ff.statusBarHeightDp + ff.topBarGapDp + ff.tabHeightDp +
            ff.tabBarGapDp + ff.contentTopPadDp + ff.keyBarHeightDp
    )
    val maxArtDp = (availHeightDp - COMPACT_RECENT_NON_ART_DP).coerceAtLeast(COMPACT_RECENT_ART_MIN_DP)
    val maxArtPx = (maxArtDp * density).toInt()
    return minOf(ratioHeight, maxArtPx)
}

/** 最近行卡宽 px 运行时入口（token=dimens m3_card_width，页边距=FormFactors.pageMarginDp；
 *  columns=调用方网格列数单点，防列数双源漂移）。 */
fun recentCardWidthPx(res: Resources, colGapPx: Int, columns: Int): Int {
    val pageMargin = dpPx(res, FormFactors.from(res).pageMarginDp)
    val cardMax = res.getDimensionPixelSize(R.dimen.m3_card_width)
    return recentCardWidthPx(
        res.displayMetrics.widthPixels - 2 * pageMargin,
        colGapPx,
        cardMax,
        columns,
    )
}

/**
 * 许可证滚动区高 dp 纯函数：520dp 上限，且不超出屏高−200dp 防溢出（见常量注）。
 * 单测钉面见 FormFactorsTest（540→340 / 1800→520 / 360→160 / 450→250）。
 */
fun licenseScrollHeightDp(screenHeightDp: Int): Int =
    LICENSE_SCROLL_MAX_DP.coerceAtMost(screenHeightDp - LICENSE_SCROLL_SCREEN_RESERVE_DP)

/** 许可证滚动区高 px 运行时入口。 */
fun licenseScrollHeightPx(res: Resources): Int =
    dpPx(res, licenseScrollHeightDp(res.configuration.screenHeightDp))

/** dp→px 终换算（密度只在最后一步出现；截断口径与 M3Dim 同型）。 */
private fun dpPx(res: Resources, v: Int): Int = (v * res.displayMetrics.density).toInt()

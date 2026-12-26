package io.easebeam.app.ui.home

import android.content.Context
import io.easebeam.app.R
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.LiveSourceValidator
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 直播 tab（A2.1）行型/文案/徽标/菜单纯模型（spec §3.1/D6）：
 * - 源卡副行 `N 个频道 · M 个分组 · 上次刷新 HH:mm`（未刷过显示 `--:--`）；
 * - 状态徽标：正常 / 刷新中 / 刷新失败：原因（保留旧缓存时追加「已过期」）；
 *   健康缓存 `updatedAtMs` 超过 24h 追加「已过期」（spec §6，nowMs 可注入供确定性单测）；
 * - 行序：空态=Empty+Add；有源=Source*+Add（添加卡恒尾）；
 * - A2 菜单项仅 刷新/编辑/删除（**无「刷新节目单」**——MVP-B 起才按 epgUrl 追加）。
 *
 * 纯 Kotlin 零 Android 业务依赖（Texts.from 例外沿 ResourceRowModel 双通道惯例：
 * DEFAULTS 与 strings.xml m3_live_* 逐字一致供 JVM 单测，运行时统一经 Texts.from 取资源）。
 */
object LiveRowModel {

    enum class Kind { SOURCE, EMPTY, ADD }

    enum class BadgeKind { NORMAL, REFRESHING, FAILED, STALE, EPG_FAILED }

    /** 单枚状态徽标（视图层按 kind 选色：失败红/刷新中青/已过期灰/正常次要色）。 */
    data class Badge(val kind: BadgeKind, val text: String)

    /**
     * 源卡 MENU 动作枚举（单一来源；A2 默认仅 刷新/编辑/删除；[REFRESH_EPG] 仅
     * MVP-B `showRefreshEpg=true` 且源有 `epgUrl` 时由 [menuItems] 追加，A2 不显示/不请求）。
     */
    enum class MenuAction { REFRESH, REFRESH_EPG, EDIT, DELETE }

    /** 菜单项（action=分派键；label=中文文案）。 */
    data class MenuItem(val action: MenuAction, val label: String)

    /** 行模型：Source（源卡）/ Empty（空态引导）/ Add（添加直播源卡）。 */
    sealed class Row {
        abstract val kind: Kind

        data class SourceRow(
            val source: LiveSource,
            val summary: String,
            val badges: List<Badge>,
        ) : Row() {
            override val kind: Kind get() = Kind.SOURCE
        }

        object Empty : Row() {
            override val kind: Kind get() = Kind.EMPTY
        }

        object Add : Row() {
            override val kind: Kind get() = Kind.ADD
        }
    }

    /** 文案模板束（DEFAULTS 与 values/strings.xml m3_live_* 逐字一致；运行时由资源构造）。 */
    data class Texts(
        val summary: String,
        val normal: String,
        val refreshing: String,
        val failed: String,
        val stale: String,
        val menuRefresh: String,
        val menuEdit: String,
        val menuDelete: String,
        val menuRefreshEpg: String = "刷新节目单",
        val epgFailed: String = "节目单失败：%1\$s",
    ) {
        companion object {
            val DEFAULTS = Texts(
                summary = "%1\$d 个频道 · %2\$d 个分组 · 上次刷新 %3\$s",
                normal = "正常",
                refreshing = "刷新中",
                failed = "刷新失败：%1\$s",
                stale = "已过期",
                menuRefresh = "刷新",
                menuEdit = "编辑",
                menuDelete = "删除",
                menuRefreshEpg = "刷新节目单",
                epgFailed = "节目单失败：%1\$s",
            )

            /** 运行时文案源=D3 资源（values/ 中文直写，G7）。 */
            fun from(context: Context) = Texts(
                summary = context.getString(R.string.m3_live_summary),
                normal = context.getString(R.string.m3_live_badge_normal),
                refreshing = context.getString(R.string.m3_live_badge_refreshing),
                failed = context.getString(R.string.m3_live_badge_failed),
                stale = context.getString(R.string.m3_live_badge_stale),
                menuRefresh = context.getString(R.string.m3_live_menu_refresh),
                menuEdit = context.getString(R.string.m3_live_menu_edit),
                menuDelete = context.getString(R.string.m3_live_menu_delete),
                menuRefreshEpg = context.getString(R.string.m3_live_menu_refresh_epg),
                epgFailed = context.getString(R.string.m3_live_badge_epg_failed),
            )
        }
    }

    /** 源卡整行模型序列（空态=Empty+Add；有源=Source*+Add）。 */
    fun rows(
        sources: List<LiveSource>,
        refreshingIds: Set<String>,
        texts: Texts = Texts.DEFAULTS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Row> {
        val out = ArrayList<Row>(sources.size + 2)
        if (sources.isEmpty()) out += Row.Empty
        for (source in sources) {
            out += Row.SourceRow(
                source = source,
                summary = summary(source, texts),
                badges = badges(source, source.id in refreshingIds, texts, nowMs),
            )
        }
        out += Row.Add
        return out
    }

    /** 源卡副行文案：`N 个频道 · M 个分组 · 上次刷新 HH:mm`。 */
    fun summary(
        source: LiveSource,
        texts: Texts = Texts.DEFAULTS,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = String.format(
        Locale.ROOT,
        texts.summary,
        source.channelCount,
        source.groupCount,
        formatRefreshTime(source.updatedAtMs, timeZone),
    )

    /** `HH:mm`（24 小时制）；未刷新（<=0）显示 `--:--`（诚实占位，不造假时间）。 */
    fun formatRefreshTime(updatedAtMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (updatedAtMs <= 0L) return "--:--"
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = updatedAtMs }
        return String.format(
            Locale.ROOT,
            "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
    }

    /**
     * 状态徽标：刷新中优先（覆盖失败/旧状态）；失败带人话原因，若仍有旧缓存
     * （频道数>0 或曾刷新过）追加「已过期」；健康源若缓存超过 24h（spec §6
     * `fetchedAtMs` 过期判断）追加「已过期」；否则仅正常。
     */
    fun badges(
        source: LiveSource,
        refreshing: Boolean,
        texts: Texts = Texts.DEFAULTS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Badge> {
        if (refreshing) return listOf(Badge(BadgeKind.REFRESHING, texts.refreshing))
        val error = source.lastError?.takeIf { it.isNotBlank() }
        if (error != null) {
            val out = ArrayList<Badge>(2)
            out += Badge(
                BadgeKind.FAILED,
                String.format(Locale.ROOT, texts.failed, error),
            )
            if (source.channelCount > 0 || source.updatedAtMs > 0L) {
                out += Badge(BadgeKind.STALE, texts.stale)
            }
            return out
        }
        val out = ArrayList<Badge>(3)
        out += Badge(BadgeKind.NORMAL, texts.normal)
        if (isCacheStale(source, nowMs)) out += Badge(BadgeKind.STALE, texts.stale)
        val epgError = source.epgLastError?.takeIf { it.isNotBlank() }
        if (epgError != null) {
            out += Badge(
                BadgeKind.EPG_FAILED,
                String.format(Locale.ROOT, texts.epgFailed, epgError),
            )
        }
        return out
    }

    /** 健康缓存过期判定（spec §6）：成功刷新时间存在且距今严格超过 24h。 */
    private fun isCacheStale(source: LiveSource, nowMs: Long): Boolean =
        source.updatedAtMs > 0L &&
            nowMs > source.updatedAtMs &&
            nowMs - source.updatedAtMs > STALE_AFTER_MS

    /** 源卡缓存过期阈值（spec §6「>24h 标已过期」）。 */
    const val STALE_AFTER_MS = 24L * 60L * 60L * 1000L

    /**
     * 源卡 MENU 项（动作/顺序/文案单一来源；M3Dialogs.liveSourceMenu 直接消费）：
     * 刷新 / [刷新节目单 仅 showRefreshEpg=true；A2 传 false 恒不显示] / 编辑 / 删除。
     */
    fun menuItems(showRefreshEpg: Boolean, texts: Texts = Texts.DEFAULTS): List<MenuItem> {
        val out = ArrayList<MenuItem>(4)
        out += MenuItem(MenuAction.REFRESH, texts.menuRefresh)
        if (showRefreshEpg) out += MenuItem(MenuAction.REFRESH_EPG, texts.menuRefreshEpg)
        out += MenuItem(MenuAction.EDIT, texts.menuEdit)
        out += MenuItem(MenuAction.DELETE, texts.menuDelete)
        return out
    }

    /** A2 兼容重载：默认不显示「刷新节目单」（等价 `menuItems(showRefreshEpg = false, texts)`）。 */
    fun menuItems(texts: Texts = Texts.DEFAULTS): List<MenuItem> =
        menuItems(showRefreshEpg = false, texts = texts)

    /**
     * 表单 EPG 预填（spec §3.1/§3.2 x-tvg-url/url-tvg 口径）：纯函数，只选第一条合法建议
     * URL 作为输入框预填值，不发起任何 EPG 请求；用户已手动填写（非空白）时不覆盖返回
     * null；无合法建议返回 null。预填值仅在用户确认保存时落库为 `epgUrl`（清空即 null）。
     */
    fun prefillEpg(current: String, suggestions: List<String>): String? {
        if (current.isNotBlank()) return null
        return suggestions.asSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && LiveSourceValidator.validateEpgUrl(it) }
    }
}

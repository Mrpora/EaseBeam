package io.easebeam.app.live.controller

import io.easebeam.app.live.model.EpgProgram
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * 单频道 EPG 数据快照（B.2，spec §3.3/§3.4）：`LiveModePack` 按频道供给——
 * [programs]=保留窗内全部节目（多日，`LiveCache.readEpg` 同源）；[catchupDays]=频道
 * `catchup-days`（≤0 视作不可回看）；[catchupSourceAvailable]=模板可用判定（catchup
 * 非空、days>0、按当前线路 URL 干跑 `CatchupUrlBuilder` 成功——与控制器 `selectCatchup`
 * 门同口径）。
 */
data class LiveChannelEpg(
    val programs: List<EpgProgram>,
    val catchupDays: Int,
    val catchupSourceAvailable: Boolean,
)

/**
 * 直播 EPG 多日列表纯模型（B.2，spec §3.3 EPG 列 / §3.4 抽屉节目单 / L-B-3/4）：
 * **覆盖层第三列与抽屉节目单共用同一输出**。
 *
 * - [rows]：按 `startMs` 升序；跨自然日（[timeZone] 当地日界）插入日期分隔行——
 *   分隔行不承载焦点（`initialFocusIndex` 永不返回、焦点移动自动跳过）；
 * - 三态判定（spec §3.3）：已结束且 `catchup-days` 内且模板可用 → `canCatchup=true`
 *   （OK=回看）；已结束不可回看（catchup=null / days≤0 / 超窗 / 模板失败）→ 灰显
 *   （OK=提示「该节目不支持回看」，`okAction` 单一映射源）；当前/未来 → OK 静默忽略；
 * - 日期标签全部由调用方经 strings.xml 注入（[DateLabels]；G6：模型零中文字面量，
 *   labels 缺省回退纯数字 `yyyy-MM-dd` 形态）；
 * - 窗口化复用 [LiveListWindow]（>200 行不一次建全量 View，spec §3.3/§5）。
 *
 * 不依赖 Android UI（JVM 可测）；输入节目表来自 EPG 缓存（解析器已按保留窗/裁剪序产出，
 * 本模型不重复保留窗过滤，仅防御性跳过 `endMs<=startMs` 畸形条目）。
 */
object LiveEpgListModel {

    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /**
     * 日期标签提供（G6：文案由调用方经 strings.xml 解析注入）。[other] 参数=该日当地
     * 年/月/日与星期（`Calendar.DAY_OF_WEEK` 口径：1=周日..7=周六），如「M月d日 星期X」。
     */
    class DateLabels(
        val today: String,
        val tomorrow: String,
        val yesterday: String,
        val other: (year: Int, month: Int, day: Int, dayOfWeek: Int) -> String,
    )

    /** EPG 列表行：[program] 仅节目行非空；[isDateHeader] 行不可聚焦（[dateLabel] 非空）。 */
    data class EpgRow(
        val program: EpgProgram?,
        val isDateHeader: Boolean,
        val dateLabel: String?,
        val canCatchup: Boolean,
        val isCurrent: Boolean,
        /** 已结束（`endMs<=nowMs`）：三态分派第二态（已结束不可回看 → 提示态）判据。 */
        val isPast: Boolean,
    )

    /** [refreshForChannel] 产物：行集 + 默认焦点（当前 → 下一即将开始 → 最后一个）。 */
    data class EpgList(val rows: List<EpgRow>, val focusIndex: Int)

    /** 节目行 OK 三态（spec D7「EPG 列 OK」；覆盖层与抽屉共用单一映射源）。 */
    enum class EpgOkAction { SELECT_CATCHUP, CATCHUP_UNAVAILABLE, IGNORE }

    /**
     * 构建多日行集（升序 + 日期分隔行 + 三态）。[catchupSourceAvailable]=频道级模板可用
     * （见 [LiveChannelEpg]）；[dateLabels]=null 时分隔行标签回退纯数字 `yyyy-MM-dd`。
     */
    fun rows(
        programs: List<EpgProgram>,
        nowMs: Long,
        catchupDays: Int,
        catchupSourceAvailable: Boolean,
        timeZone: TimeZone = TimeZone.getDefault(),
        dateLabels: DateLabels? = null,
    ): List<EpgRow> {
        val sorted = programs
            .filter { it.endMs > it.startMs }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.title }))
        if (sorted.isEmpty()) return emptyList()
        val todayStart = dayStartMs(nowMs, timeZone)
        val windowStartMs = if (catchupDays > 0) nowMs - catchupDays.toLong() * DAY_MS else Long.MIN_VALUE
        val out = ArrayList<EpgRow>(sorted.size + 4)
        var lastDayKey = Long.MIN_VALUE
        for (program in sorted) {
            val dayStart = dayStartMs(program.startMs, timeZone)
            if (dayStart != lastDayKey) {
                out.add(
                    EpgRow(
                        program = null,
                        isDateHeader = true,
                        dateLabel = dateLabelFor(dayStart, todayStart, program.startMs, timeZone, dateLabels),
                        canCatchup = false,
                        isCurrent = false,
                        isPast = false,
                    ),
                )
                lastDayKey = dayStart
            }
            val isPast = program.endMs <= nowMs
            val canCatchup = isPast &&
                catchupDays > 0 &&
                catchupSourceAvailable &&
                program.endMs >= windowStartMs
            out.add(
                EpgRow(
                    program = program,
                    isDateHeader = false,
                    dateLabel = null,
                    canCatchup = canCatchup,
                    isCurrent = program.startMs <= nowMs && nowMs < program.endMs,
                    isPast = isPast,
                ),
            )
        }
        return out
    }

    /**
     * OK 三态映射（spec D7/§3.4）：可回看 → `SELECT_CATCHUP`；已结束不可回看 →
     * `CATCHUP_UNAVAILABLE`（提示「该节目不支持回看」，文案 `live_error_no_catchup`）；
     * 当前/未来 → `IGNORE`（静默忽略，不提示）。分隔行/空行返回 `IGNORE`。
     */
    fun okAction(row: EpgRow?): EpgOkAction = when {
        row == null || row.isDateHeader || row.program == null -> EpgOkAction.IGNORE
        row.canCatchup -> EpgOkAction.SELECT_CATCHUP
        row.isPast -> EpgOkAction.CATCHUP_UNAVAILABLE
        else -> EpgOkAction.IGNORE
    }

    /**
     * 默认焦点三级回退（spec §3.3「默认滚动并聚焦到当前节目；无当前节目则聚焦下一即将开始
     * 节目（若全为过去则最后一个）并居中」）：日期分隔行永不成为焦点（节目行序插入保证
     * 末行必为节目行）。空行集返回 -1。
     */
    fun initialFocusIndex(rows: List<EpgRow>, nowMs: Long): Int {
        var firstFuture = -1
        for (i in rows.indices) {
            val row = rows[i]
            if (row.isDateHeader || row.program == null) continue
            if (row.isCurrent) return i
            if (firstFuture < 0 && row.program.startMs > nowMs) firstFuture = i
        }
        if (firstFuture >= 0) return firstFuture
        for (i in rows.indices.reversed()) {
            if (!rows[i].isDateHeader && rows[i].program != null) return i
        }
        return -1
    }

    /**
     * 聚焦频道变化后的刷新（spec §3.3「聚焦频道变化时刷新列内容」）：重建行集并返回
     * 默认焦点——覆盖层第三列与抽屉节目单共用同一入口（同 [rows] + [initialFocusIndex]）。
     */
    fun refreshForChannel(
        programs: List<EpgProgram>,
        nowMs: Long,
        catchupDays: Int,
        catchupSourceAvailable: Boolean,
        timeZone: TimeZone = TimeZone.getDefault(),
        dateLabels: DateLabels? = null,
    ): EpgList {
        val rows = rows(programs, nowMs, catchupDays, catchupSourceAvailable, timeZone, dateLabels)
        return EpgList(rows, initialFocusIndex(rows, nowMs))
    }

    /** 可见窗口（复用 [LiveListWindow]：≤200 全量、>200 以焦点为中心 200 窗）。 */
    fun visibleIndices(focusIndex: Int, total: Int, maxRows: Int = LiveListWindow.MAX_ROWS): IntRange =
        LiveListWindow.visibleIndices(focusIndex, total, maxRows)

    /** 节目开始时间 `HH:mm`（24 小时制、[timeZone] 当地分量；纯数字无文案）。 */
    fun timeLabel(program: EpgProgram, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = GregorianCalendar(timeZone, Locale.ROOT)
        cal.timeInMillis = program.startMs
        return String.format(
            Locale.ROOT,
            "%02d:%02d",
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
        )
    }

    // ---------------------------------------------------------------- 日期与标签

    /** [ms] 所在自然日的当地零点时刻（DST 日历安全：经 [GregorianCalendar] 清零分量）。 */
    private fun dayStartMs(ms: Long, timeZone: TimeZone): Long {
        val cal = GregorianCalendar(timeZone, Locale.ROOT)
        cal.timeInMillis = ms
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * 分隔行标签：与今天相差 -1/0/+1 天 → yesterday/today/tomorrow；其余 → [DateLabels.other]
     * （labels 缺省回退 `yyyy-MM-dd` 纯数字）。天数差经零点时刻毫秒差四舍五入（DST 23/25h
     * 日安全），同日界与 [rows] 的分隔判定一致。
     */
    private fun dateLabelFor(
        dayStart: Long,
        todayStart: Long,
        dayMs: Long,
        timeZone: TimeZone,
        labels: DateLabels?,
    ): String {
        val offsetDays = Math.round((todayStart - dayStart).toDouble() / DAY_MS.toDouble())
        // offsetDays = 今天零点 - 该日零点（毫秒差/日长，DST 四舍五入）：+1=昨天、0=今天、-1=明天。
        return when (offsetDays) {
            -1L -> labels?.tomorrow ?: fallbackLabel(dayMs, timeZone)
            0L -> labels?.today ?: fallbackLabel(dayMs, timeZone)
            1L -> labels?.yesterday ?: fallbackLabel(dayMs, timeZone)
            else -> labels?.other?.invoke(
                year(dayMs, timeZone),
                month(dayMs, timeZone),
                day(dayMs, timeZone),
                dayOfWeek(dayMs, timeZone),
            ) ?: fallbackLabel(dayMs, timeZone)
        }
    }

    /** 缺省回退标签：`yyyy-MM-dd`（Locale.ROOT，纯数字无文案）。 */
    private fun fallbackLabel(ms: Long, timeZone: TimeZone): String =
        String.format(
            Locale.ROOT,
            "%04d-%02d-%02d",
            year(ms, timeZone),
            month(ms, timeZone),
            day(ms, timeZone),
        )

    private fun calendar(ms: Long, timeZone: TimeZone): GregorianCalendar =
        GregorianCalendar(timeZone, Locale.ROOT).apply { timeInMillis = ms }

    private fun year(ms: Long, timeZone: TimeZone): Int = calendar(ms, timeZone).get(Calendar.YEAR)
    private fun month(ms: Long, timeZone: TimeZone): Int = calendar(ms, timeZone).get(Calendar.MONTH) + 1
    private fun day(ms: Long, timeZone: TimeZone): Int = calendar(ms, timeZone).get(Calendar.DAY_OF_MONTH)
    private fun dayOfWeek(ms: Long, timeZone: TimeZone): Int = calendar(ms, timeZone).get(Calendar.DAY_OF_WEEK)
}

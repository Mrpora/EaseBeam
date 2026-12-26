package io.easebeam.app.ui.player

/**
 * 播放器抽屉「播放列表」分区的长目录定位纯函数（M12 §4.7 / U22）。
 *
 * 目录播放时抽屉分区标题显示 `播放列表 · 序号/总数`（[label]），列表默认全量渲染；
 * 超大目录（> [MAX_ROWS] 项）改用窗口渲染：初始窗口必须包含当前播放项并尽量居中
 * （[windowStart]/[visibleIndices]），禁止固定 `0..N` 开头截断。
 */
object PlaylistDock {

    /** 抽屉播放列表全量渲染的项数上限；超过则窗口渲染。 */
    const val MAX_ROWS = 200

    /**
     * 标题序号片段：`当前序号/总数`（1 起序号，如 currentIndex=88,total=100 → "89/100"）。
     * 越界下标钳到 `[0, total-1]`，`total <= 0` 返回 `"0/0"`（异常入参不产出越界序号、
     * 不抛异常）。
     */
    fun label(currentIndex: Int, total: Int): String {
        if (total <= 0) return "0/0"
        val safeCurrent = currentIndex.coerceIn(0, total - 1)
        return "${safeCurrent + 1}/$total"
    }

    /**
     * 窗口起始下标：以 [currentIndex] 为中心（`maxRows/2` 偏移），并夹在
     * `[0, total - maxRows]` 内（尾部/头部附近贴边对齐，窗口恒不越界）。
     * `total <= maxRows` 时返回 0（全量）。
     */
    fun windowStart(currentIndex: Int, total: Int, maxRows: Int = MAX_ROWS): Int {
        if (total <= maxRows || maxRows <= 0) return 0
        val current = currentIndex.coerceIn(0, total - 1)
        return (current - maxRows / 2).coerceIn(0, total - maxRows)
    }

    /** 焦点距窗口边缘 ≤ 该行数时平移窗口（以焦点行居中重排，焦点行不丢）。 */
    const val SHIFT_EDGE = 20

    /**
     * 窗口边缘焦点平移策略（U22）：focusedIndex 落在当前窗口前/后 [edge] 行内且该侧
     * 仍有未渲染项时，返回以 focusedIndex 居中的新窗口起点（夹在 `[0, total-maxRows]`）；
     * 无需平移/小列表/越界入参返回 null。
     */
    fun shiftWindowOnFocus(
        windowStart: Int,
        focusedIndex: Int,
        total: Int,
        maxRows: Int = MAX_ROWS,
        edge: Int = SHIFT_EDGE,
    ): Int? {
        if (total <= maxRows || maxRows <= 0) return null
        if (focusedIndex !in 0 until total) return null
        val start = windowStart.coerceIn(0, total - maxRows)
        val end = start + maxRows - 1
        val next = when {
            focusedIndex <= start + edge && start > 0 ->
                (focusedIndex - maxRows / 2).coerceIn(0, total - maxRows)
            focusedIndex >= end - edge && end < total - 1 ->
                (focusedIndex - maxRows / 2).coerceIn(0, total - maxRows)
            else -> return null
        }
        return if (next == start) null else next
    }

    /**
     * 可见下标窗口（闭区间 IntRange）：`total <= maxRows` → 全量 `0 until total`；
     * 否则以 [currentIndex] 为中心的 `maxRows` 大小窗口，恒包含 [currentIndex] 且
     * 不越出 `0 until total`。空列表/非法上限返回 [IntRange.EMPTY]。
     */
    fun visibleIndices(currentIndex: Int, total: Int, maxRows: Int = MAX_ROWS): IntRange {
        if (total <= 0 || maxRows <= 0) return IntRange.EMPTY
        if (total <= maxRows) return 0 until total
        val start = windowStart(currentIndex, total, maxRows)
        return start until (start + maxRows)
    }
}

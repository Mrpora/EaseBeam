package io.easebeam.app.live.controller

/**
 * 直播频道/节目列表的长目录窗口化纯函数（spec §5 / §3.3）。
 *
 * 语义与既有 VOD 播放列表抽屉 `PlaylistDock` 保持一致：
 * - `total <= maxRows` 时全量渲染 `0 until total`；
 * - 超过 `maxRows` 时以焦点行为中心取 `maxRows` 项窗口，头尾贴边对齐；
 * - 焦点距窗口边缘 `<= SHIFT_EDGE` 行且该侧仍有未渲染项时，以焦点为中心平移窗口。
 * 空列表、非法 `total`/`focusIndex`/`maxRows` 均安全（返回 0/null/[IntRange.EMPTY]）。
 */
object LiveListWindow {

    /** 全量渲染的项数上限；超过则窗口渲染。 */
    const val MAX_ROWS = 200

    /** 焦点距窗口边缘 ≤ 该行数时平移窗口（以焦点行居中重排，焦点行不丢）。 */
    const val SHIFT_EDGE = 20

    /**
     * 窗口起始下标：以 [focusIndex] 为中心（`maxRows/2` 偏移），并夹在
     * `[0, total - maxRows]` 内（头尾附近贴边对齐，窗口恒不越界）。
     * `total <= maxRows` 或 `maxRows <= 0` 时返回 0。
     */
    fun windowStart(focusIndex: Int, total: Int, maxRows: Int = MAX_ROWS): Int {
        if (total <= maxRows || maxRows <= 0) return 0
        val focus = focusIndex.coerceIn(0, total - 1)
        return (focus - maxRows / 2).coerceIn(0, total - maxRows)
    }

    /**
     * 窗口边缘焦点平移策略：[focusedIndex] 落在当前窗口前/后 [edge] 行内且该侧
     * 仍有未渲染项时，返回以 [focusedIndex] 居中的新窗口起点（夹在 `[0, total-maxRows]`）；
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
     * 否则以 [focusIndex] 为中心的 `maxRows` 大小窗口，恒包含 [focusIndex] 且
     * 不越出 `0 until total`。空列表/非法上限返回 [IntRange.EMPTY]。
     */
    fun visibleIndices(focusIndex: Int, total: Int, maxRows: Int = MAX_ROWS): IntRange {
        if (total <= 0 || maxRows <= 0) return IntRange.EMPTY
        if (total <= maxRows) return 0 until total
        val start = windowStart(focusIndex, total, maxRows)
        return start until (start + maxRows)
    }
}

package io.easebeam.app.live.controller

import io.easebeam.app.live.model.LiveChannel

/**
 * 直播频道菜单/分组/线路列表纯模型（spec §3.3 / §3.4 / §2.1 规则 9）。
 * 不依赖 Android UI，可作为 `LiveModePack` 的纯对象依赖。
 */
object LiveChannelMenuModel {

    /** 分组列合成首组：全部频道。 */
    const val ALL_GROUP = "全部频道"

    /** 空/空白分组名归一后的分组名（spec §2.1 `group` 空 =「未分组」）。 */
    const val UNGROUPED = "未分组"

    data class GroupRow(val name: String, val count: Int)

    data class LineRow(
        val index: Int,
        val label: String?,
        val url: String,
        val failed: Boolean,
    )

    /** 分组名归一：trim；空/空白 → [UNGROUPED]。 */
    fun normalizeGroup(raw: String?): String = raw?.trim().orEmpty().ifEmpty { UNGROUPED }

    /**
     * 分组列数据：首行恒为合成「全部频道」组（计数 = 频道总数，空列表时为 0），
     * 其后按频道首次出现顺序列出各实际分组计数（空/空白分组归「未分组」）。
     * 「全部频道」为保留名：真实分组名恰为「全部频道」（trim 后）的频道只计入合成组，
     * 不再产出重复行；这些频道仅在「全部频道」下可见（见 [channelsInGroup]）。
     */
    fun groupRows(channels: List<LiveChannel>): List<GroupRow> {
        val counts = LinkedHashMap<String, Int>()
        for (channel in channels) {
            val name = normalizeGroup(channel.group)
            if (name == ALL_GROUP) continue
            counts[name] = (counts[name] ?: 0) + 1
        }
        val rows = ArrayList<GroupRow>(counts.size + 1)
        rows.add(GroupRow(ALL_GROUP, channels.size))
        for ((name, count) in counts) rows.add(GroupRow(name, count))
        return rows
    }

    /**
     * 组内频道过滤：`group == null` 或 [ALL_GROUP] 返回全部频道（保持原顺序）；
     * 其余按归一后的分组名精确匹配（空白视作「未分组」，与 [groupRows] 一致）。
     */
    fun channelsInGroup(channels: List<LiveChannel>, group: String?): List<LiveChannel> {
        if (group == null) return channels
        if (group.trim() == ALL_GROUP) return channels
        val target = normalizeGroup(group)
        return channels.filter { normalizeGroup(it.group) == target }
    }

    /** 线路行：保持频道线路顺序，`index` 即 `lineIdx`（0 起），失败按 URL 命中标记。 */
    fun lineRows(channel: LiveChannel, failedLineUrls: Set<String>): List<LineRow> =
        channel.lines.mapIndexed { idx, line ->
            LineRow(
                index = idx,
                label = normalizeLabel(line.label),
                url = line.url,
                failed = line.url in failedLineUrls,
            )
        }

    /**
     * 上次线路恢复顺序（spec §2.1 规则 9）：URL 命中 → label 命中 → 0。
     * 空/空白历史值跳过；频道无线路或无命中返回 0。
     */
    fun currentLineIndex(channel: LiveChannel, lastLineUrl: String?, lastLineLabel: String?): Int {
        val url = lastLineUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (url != null) {
            val hit = channel.lines.indexOfFirst { it.url == url }
            if (hit >= 0) return hit
        }
        val label = normalizeLabel(lastLineLabel)
        if (label != null) {
            val hit = channel.lines.indexOfFirst { normalizeLabel(it.label) == label }
            if (hit >= 0) return hit
        }
        return 0
    }

    /**
     * 频道显示标题：有非空线路标签时 `频道名 · 线路名`，否则仅频道名；
     * 越界 [lineIdx] 按无标签处理，不抛异常。
     */
    fun channelTitle(channel: LiveChannel, lineIdx: Int): String {
        val label = channel.lines.getOrNull(lineIdx)?.let { normalizeLabel(it.label) } ?: return channel.name
        return "${channel.name} · $label"
    }

    private fun normalizeLabel(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
}

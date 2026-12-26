package io.easebeam.app.ui.live

import io.easebeam.app.live.controller.LiveChannelMenuModel
import io.easebeam.app.live.controller.LiveEpgListModel
import io.easebeam.app.live.controller.LiveListWindow
import io.easebeam.app.live.model.LiveChannel

/**
 * 频道覆盖层纯模型（A4.1，spec §3.3/§5/D7）：分组/频道两列的选中、焦点、窗口化状态机。
 * 不依赖 Android UI（JVM 可测）；数据全部来自内存频道快照（打开 <300ms 目标，L-A4-4）。
 *
 * 职责边界：
 * - 分组数据复用 A1.8 [LiveChannelMenuModel.groupRows]/[LiveChannelMenuModel.channelsInGroup]
 *   （合成「全部频道」首组、保留名、空组归「未分组」）；
 * - 窗口化复用 A1.8 [LiveListWindow]（≤200 全量、>200 以焦点为中心 200 窗、边缘 20 行平移）；
 * - 键位语义按 D7「覆盖层打开时键位」：UP/DOWN 列内焦点移动（端点钳止不回绕）、
 *   LEFT/RIGHT 切列（端点停留）、分组列 OK=[selectGroup]（切组保留覆盖层、焦点进频道列
 *   当前项/首项）、频道列 OK=选中换台并关闭（View 侧回调）；
 * - MVP-B 第三列（EPG 列，B.2）：[Column.EPG] + [OverlayState.epgColumnEnabled]
 *   （`includeEpgColumn` 且当前频道有 EPG 数据时启用）+ [OverlayState.epgRows]/[epgFocus]
 *   （[LiveEpgListModel] 共用输出；日期分隔行不可聚焦，焦点移动自动跳过，spec §3.3）。
 */
object LiveChannelOverlayModel {

    /** 覆盖层列（MVP-A 两列；[EPG] 为 MVP-B 预留，`epgColumnEnabled=false` 时不参与切列）。 */
    enum class Column { GROUPS, CHANNELS, EPG }

    /**
     * 覆盖层状态（不可变；键位操作返回新状态）。[allChannels] 为打开时的全量频道快照
     * （分组切换过滤的数据源），[channels] 为当前分组可见频道（渲染按 [visibleChannelIndices]
     * 窗口取），[currentChannelKey] 为正在播放的频道（`● 当前` 高亮锚点，跨组保留）。
     *
     * B.2（spec §3.3 EPG 列）：[epgRows]/[epgFocus] 为第三列数据与焦点——
     * [epgRows] 来自 [LiveEpgListModel]（覆盖层/抽屉共用输出），[epgFocus] 永不指向
     * 日期分隔行（`updateEpg` 以 `initialFocusIndex` 定位、`moveFocus` 自动跳过）。
     */
    data class OverlayState(
        val allChannels: List<LiveChannel>,
        val groups: List<LiveChannelMenuModel.GroupRow>,
        val channels: List<LiveChannel>,
        val currentGroup: String,
        val currentChannelKey: String?,
        val column: Column = Column.CHANNELS,
        val groupFocus: Int = 0,
        val channelFocus: Int = 0,
        val epgColumnEnabled: Boolean = false,
        val epgRows: List<LiveEpgListModel.EpgRow> = emptyList(),
        val epgFocus: Int = 0,
    )

    /** 频道行（渲染单元）：[index] 为当前分组列表下标（窗口/焦点锚点）。 */
    data class ChannelRow(
        val key: String,
        val index: Int,
        val title: String,
        val lineBadge: String?,
        val isCurrent: Boolean,
    )

    /**
     * 打开态初始状态（spec §3.3「打开时默认聚焦当前频道并滚动居中」）：
     * - [currentGroup] 归一后不在分组列（null/空白/未知组）→ 回落合成「全部频道」组；
     * - [currentChannelKey] 在当前分组列表内定位焦点，缺失 → 首项；
     * - 初始焦点列恒为频道列（spec §3.3「初始焦点=频道列当前频道」）。
     */
    fun initialState(
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
        currentGroup: String?,
        epgColumnEnabled: Boolean = false,
    ): OverlayState {
        val group = currentGroup
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(LiveChannelMenuModel::normalizeGroup)
            ?.takeIf { name -> groups.any { it.name == name } }
            ?: LiveChannelMenuModel.ALL_GROUP
        val groupFocus = groups.indexOfFirst { it.name == group }.coerceAtLeast(0)
        val groupChannels = LiveChannelMenuModel.channelsInGroup(channels, group)
        val channelFocus = groupChannels.indexOfFirst { it.key == currentChannelKey }.coerceAtLeast(0)
        return OverlayState(
            allChannels = channels,
            groups = groups,
            channels = groupChannels,
            currentGroup = group,
            currentChannelKey = currentChannelKey,
            column = Column.CHANNELS,
            groupFocus = groupFocus,
            channelFocus = channelFocus,
            epgColumnEnabled = epgColumnEnabled,
        )
    }

    /**
     * 分组列 OK（spec D7「分组列：切当前分组并把焦点移到频道列当前项/首项，覆盖层保留」）：
     * 当前分组与频道列数据切换；焦点列=频道列，焦点=当前频道在新列中的下标（不在则首项）；
     * 非法 [groupIndex] 原状态返回（覆盖层保留）。
     */
    fun selectGroup(state: OverlayState, groupIndex: Int): OverlayState {
        val row = state.groups.getOrNull(groupIndex) ?: return state
        val channels = LiveChannelMenuModel.channelsInGroup(state.allChannels, row.name)
        val channelFocus = channels.indexOfFirst { it.key == state.currentChannelKey }.coerceAtLeast(0)
        return state.copy(
            currentGroup = row.name,
            channels = channels,
            column = Column.CHANNELS,
            groupFocus = groupIndex.coerceIn(0, state.groups.lastIndex.coerceAtLeast(0)),
            channelFocus = channelFocus,
        )
    }

    /**
     * 触屏点击分组行（I-2 回归）：先置列状态为分组列再提交选中——视图的选中分派按
     * [OverlayState.column] 走，缺列状态会把分组行点击误派到「换台并关闭」分支。
     * 仅置焦点/列（不提交切组，等价遥控 UP/DOWN 焦点预览 + OK 的两步语义）。
     */
    fun focusGroup(state: OverlayState, groupIndex: Int): OverlayState = state.copy(
        column = Column.GROUPS,
        groupFocus = groupIndex.coerceIn(0, state.groups.lastIndex.coerceAtLeast(0)),
    )

    /** 触屏点击频道行（I-2 回归，对称 [focusGroup]）：置频道列焦点，保证分派到「换台并关闭」。 */
    fun focusChannel(state: OverlayState, channelIndex: Int): OverlayState = state.copy(
        column = Column.CHANNELS,
        channelFocus = channelIndex.coerceIn(0, state.channels.lastIndex.coerceAtLeast(0)),
    )

    /** UP/DOWN 列内焦点移动：端点钳止不回绕；空列表安全；EPG 列（B.2）经 [moveEpgFocus] 跳日期分隔行。 */
    fun moveFocus(state: OverlayState, dir: Int): OverlayState = when (state.column) {
        Column.GROUPS -> state.copy(groupFocus = (state.groupFocus + dir).coerceIn(0, state.groups.lastIndex.coerceAtLeast(0)))
        Column.CHANNELS -> state.copy(channelFocus = (state.channelFocus + dir).coerceIn(0, state.channels.lastIndex.coerceAtLeast(0)))
        Column.EPG -> moveEpgFocus(state, dir)
    }

    /**
     * EPG 列（MVP-B，spec §3.3）UP/DOWN：焦点只在节目行间移动、**日期分隔行自动跳过**
     * （同向直落下一节目行）；端点钳止不回绕；空行集（无数据）no-op（A4.1 预留语义保持）。
     */
    fun moveEpgFocus(state: OverlayState, dir: Int): OverlayState {
        if (state.epgRows.isEmpty()) return state
        var idx = state.epgFocus + dir
        while (idx in state.epgRows.indices && (state.epgRows[idx].isDateHeader || state.epgRows[idx].program == null)) {
            idx += dir
        }
        if (idx !in state.epgRows.indices) return state
        return state.copy(epgFocus = idx)
    }

    /**
     * EPG 列数据更新（B.2，spec §3.3「聚焦频道变化时刷新列内容/默认滚动并聚焦当前节目」）：
     * [rows] 来自 [LiveEpgListModel.refreshForChannel]（覆盖层/抽屉共用），[focusIndex]
     * 为默认焦点（当前 → 下一即将开始 → 最后一个）；非法/空行集防御夹止。
     */
    fun updateEpg(
        state: OverlayState,
        rows: List<LiveEpgListModel.EpgRow>,
        focusIndex: Int,
    ): OverlayState = state.copy(
        epgRows = rows,
        epgFocus = if (rows.isEmpty()) 0 else focusIndex.coerceIn(0, rows.lastIndex),
    )

    /**
     * LEFT/RIGHT 切列（spec D7「列端点不回绕，ACTIVITY 吞键」）：分组列 ↔ 频道列 ↔
     * EPG 列[仅 `epgColumnEnabled`，MVP-B]；端点停留（返回原状态）。
     */
    fun moveColumn(state: OverlayState, dir: Int): OverlayState {
        val next = when {
            dir < 0 && state.column == Column.CHANNELS -> Column.GROUPS
            dir > 0 && state.column == Column.GROUPS -> Column.CHANNELS
            dir > 0 && state.column == Column.CHANNELS && state.epgColumnEnabled -> Column.EPG
            dir < 0 && state.column == Column.EPG -> Column.CHANNELS
            else -> return state
        }
        return state.copy(column = next)
    }

    /** 频道行主文案：`[频道号] 频道名`（无频道号仅频道名，spec §3.3 频道列行）。 */
    fun channelTitle(number: Int?, name: String): String =
        if (number != null) "[$number] $name" else name

    /**
     * 当前分组可见行的渲染模型（仅窗口内，绝不全量构建 10k 行）：
     * [lineBadgeFormat] 由调用方注入资源格式（`live_overlay_line_badge`=「%1$d 线」），
     * 线路数 ≤1 无徽标（spec §3.3「线路数 >1 时右侧小徽标」）。
     */
    fun channelRows(
        state: OverlayState,
        lineBadgeFormat: (Int) -> String? = { null },
    ): List<ChannelRow> {
        val range = visibleChannelIndices(state)
        if (range.isEmpty()) return emptyList()
        return range.map { idx ->
            val channel = state.channels[idx]
            ChannelRow(
                key = channel.key,
                index = idx,
                title = channelTitle(channel.number, channel.name),
                lineBadge = if (channel.lines.size > 1) lineBadgeFormat(channel.lines.size) else null,
                isCurrent = channel.key == state.currentChannelKey,
            )
        }
    }

    /** 频道列可见窗口（[LiveListWindow.visibleIndices] 同源：≤200 全量 / >200 焦点居中 200 窗）。 */
    fun visibleChannelIndices(state: OverlayState, maxRows: Int = LiveListWindow.MAX_ROWS): IntRange =
        LiveListWindow.visibleIndices(state.channelFocus, state.channels.size, maxRows)

    /** EPG 列可见窗口（B.2，[LiveEpgListModel.visibleIndices] 同源；>200 行窗口化）。 */
    fun visibleEpgIndices(state: OverlayState, maxRows: Int = LiveListWindow.MAX_ROWS): IntRange =
        LiveEpgListModel.visibleIndices(state.epgFocus, state.epgRows.size, maxRows)

    /** 分组列可见窗口（>1000 组已按 §2.1 规则 7 裁剪，窗口化仍按同策略防御）。 */
    fun visibleGroupIndices(state: OverlayState, maxRows: Int = LiveListWindow.MAX_ROWS): IntRange =
        LiveListWindow.visibleIndices(state.groupFocus, state.groups.size, maxRows)

    /** 焦点移动后的窗口平移策略（[LiveListWindow.shiftWindowOnFocus] 同源；无需平移返回 null）。 */
    fun shiftChannelWindow(
        state: OverlayState,
        windowStart: Int,
        focusedIndex: Int,
        maxRows: Int = LiveListWindow.MAX_ROWS,
    ): Int? = LiveListWindow.shiftWindowOnFocus(windowStart, focusedIndex, state.channels.size, maxRows)

    /**
     * 当前频道/线路变化后的数据重绑（覆盖层打开中 `rebindChannels`）：分组记忆保留
     * （组消失/非法回落「全部频道」，见 [initialState]）、分组列重建、焦点按新当前频道
     * 重定位（缺失 → 首项）。
     */
    fun rebindChannels(
        state: OverlayState,
        groups: List<LiveChannelMenuModel.GroupRow>,
        channels: List<LiveChannel>,
        currentChannelKey: String?,
    ): OverlayState = initialState(
        groups = groups,
        channels = channels,
        currentChannelKey = currentChannelKey,
        currentGroup = state.currentGroup,
        epgColumnEnabled = state.epgColumnEnabled,
    )
}

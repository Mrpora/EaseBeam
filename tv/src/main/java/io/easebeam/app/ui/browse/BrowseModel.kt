package io.easebeam.app.ui.browse

import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanProtocol
import java.util.Locale

/**
 * 浏览页行模型（M3-W3 Task 4；spec §4.5）——纯 Kotlin、零 Android import（裁决 3-B
 * 同款可测边界，ServerListState 先例）：
 *
 * - [kindOf]：行型六态（目录/视频/音频/字幕/图片/其他——ux T7 spec §3.8；M12 Task 6
 *   移除「返回上一级」父行后不再有 BACK 行型）；
 * - [metaText]：右缘元信息格式化（「8.4 GB · 上次看到 52%」）——大小分档**逐字平移**
 *   NetworkActivity.humanSize（GB 1 位小数/MB 1 位小数/KB 整数/B 原值、<=0 空隐藏）；
 *   「上次看到」段=模板注入（[seenTemplate]，ResourceRowModel.Texts 同款零 Android
 *   边界——现状数据面 LanEntry 无进度字段，运行时接线恒传 null，spec 形态预铺披露见
 *   M3BrowseActivity 类 KDoc）；大小段为空且记忆存在时只出记忆段；
 * - [crumbs]：面包屑分段数组（根段=服务器名（displayName 空白回退 host——现状
 *   browseBreadcrumb 口径），后接 BrowseState.breadcrumbSegments 同口径 split('/');
 *   filter 空段；末段=当前段）；
 * - [statusTail]：右缘源信息「协议 · IP」（lan_entry_count 的 %2$s 实参——保 E2E
 *   「items ·」锚与「N 项 · 协议 · IP」spec 形态的拼装点）；
 * - [glyph]：图标位回退字形（ux T7 起 UI 渲染改由 BrowseRowView 自绘矢量 drawable 承载）。
 */
/** 行型六态（ux T7 spec §3.8；M12 Task 6 去掉父行后 BACK 行型移除）。 */
enum class BrowseRowKind { DIR, VIDEO, AUDIO, SUBTITLE, IMAGE, FILE }

object BrowseModel {

    /** 面包屑分段（[isCurrent]=当前目录段——text-primary 加重段）。 */
    data class Crumb(val label: String, val isCurrent: Boolean)

    /**
     * 条目行型映射（判定序：isDir→isVideo→isAudio→isSubtitle→isImage→FILE）。
     * 字幕隐藏责任仍在 BrowseState 渲染层（数据保留契约不变）。
     */
    fun kindOf(entry: LanEntry): BrowseRowKind = when {
        entry.isDir -> BrowseRowKind.DIR
        entry.isVideo -> BrowseRowKind.VIDEO
        entry.isAudio -> BrowseRowKind.AUDIO
        entry.isSubtitle -> BrowseRowKind.SUBTITLE
        entry.isImage -> BrowseRowKind.IMAGE
        else -> BrowseRowKind.FILE
    }

    /** 图标位回退字形（ux T7 起 BrowseRowView 改用矢量 drawable `ic_ft_*`）。 */
    fun glyph(kind: BrowseRowKind): String = when (kind) {
        BrowseRowKind.DIR -> "▸"
        BrowseRowKind.VIDEO -> "▶"
        BrowseRowKind.AUDIO -> "♪"
        BrowseRowKind.SUBTITLE -> "≡"
        BrowseRowKind.IMAGE -> "▣"
        BrowseRowKind.FILE -> "·"
    }

    /**
     * 右缘元信息（spec §4.5「8.4 GB · 上次看到 52%」）：大小分档逐字平移
     * NetworkActivity.humanSize（Locale.US 显式格式化——现状口径）；[resumePercent]
     * 非 null 追加「上次看到 N%」段（模板 [seenTemplate] 注入含 %d 占位）。现状
     * LanEntry 无进度字段——运行时恒传 null（纯形态预铺，披露见类 KDoc）。
     */
    fun metaText(sizeBytes: Long, resumePercent: Int?, seenTemplate: String): String {
        val sizePart = humanSize(sizeBytes)
        return when {
            resumePercent == null -> sizePart
            sizePart.isEmpty() -> seenTemplate.format(Locale.US, resumePercent)
            else -> "$sizePart · ${seenTemplate.format(Locale.US, resumePercent)}"
        }
    }

    /**
     * 面包屑分段数组：根段=服务器名（[serverName] 空白回退 [serverHost]——现状
     * browseBreadcrumb 口径），后续段=BrowseState.breadcrumbSegments 同口径
     * （path split '/' 过滤空段）；末段=当前段（渲染层 text-primary 加重）。
     */
    fun crumbs(serverName: String, serverHost: String, path: String): List<Crumb> {
        val root = serverName.takeIf { it.isNotBlank() } ?: serverHost
        val segments = path.split('/').filter { it.isNotEmpty() }
        val labels = listOf(root) + segments
        return labels.mapIndexed { i, label -> Crumb(label, isCurrent = i == labels.lastIndex) }
    }

    /** 右缘源信息尾段（lan_entry_count 的 %2$s 实参）：「协议 · IP」。 */
    fun statusTail(protocol: LanProtocol, host: String): String = "${protocol.name} · $host"

    /** 人类可读大小（§4.3 视频行副标题；0/未知→空隐藏——NetworkActivity.humanSize 逐字平移）。 */
    private fun humanSize(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes >= GB -> String.format(Locale.US, "%.1f GB", bytes / GB.toDouble())
        bytes >= MB -> String.format(Locale.US, "%.1f MB", bytes / MB.toDouble())
        bytes >= KB -> String.format(Locale.US, "%.0f KB", bytes / KB.toDouble())
        else -> "$bytes B"
    }

    private const val KB = 1024L
    private const val MB = KB * 1024
    private const val GB = MB * 1024
}

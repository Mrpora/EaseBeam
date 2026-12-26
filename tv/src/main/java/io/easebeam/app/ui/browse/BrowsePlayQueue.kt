package io.easebeam.app.ui.browse

import io.easebeam.app.SubtitleLoadContext
import io.easebeam.app.history.RecordContext
import io.easebeam.domain.lan.LanEntry

/** 自动连播队列条目（M12 Task 2）：浏览页视频列表的一帧播放上下文。 */
data class QueueItem(
    val entry: LanEntry,
    val uri: String,
    val title: String,
    val subtitleContext: SubtitleLoadContext,
    val recordDraft: RecordContext?,
)

/** 自动连播下一项裁决结果。 */
sealed class NextResult {
    data class Next(val item: QueueItem) : NextResult()
    object EndOfQueue : NextResult()
    object NotInQueue : NextResult()
}

/**
 * 浏览页自动连播队列（纯逻辑，M12 Task 2）：按 [ownerToken] 归属当前播放会话，
 * 播放结束询问 [nextAfter] 取下一项。
 */
class BrowsePlayQueue(
    /** 当前目录有序播放队列（M12 §4.7 抽屉播放列表分区按此渲染，只读暴露）。 */
    val items: List<QueueItem>,
    val ownerToken: Any,
) {
    fun nextAfter(currentUri: String): NextResult {
        val idx = items.indexOfFirst { it.uri == currentUri }
        return when {
            idx < 0 -> NextResult.NotInQueue
            idx == items.lastIndex -> NextResult.EndOfQueue
            else -> NextResult.Next(items[idx + 1])
        }
    }

    companion object {
        /** 过滤出可自动连播的视频条目（跳过目录/字幕/非视频）。 */
        fun videoEntries(entries: List<LanEntry>): List<LanEntry> = entries.filter { it.isVideo }
    }
}

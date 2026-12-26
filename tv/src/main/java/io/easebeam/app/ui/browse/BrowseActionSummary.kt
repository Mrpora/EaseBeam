package io.easebeam.app.ui.browse

import java.util.Locale

/**
 * 浏览页动作行左侧摘要文本（M12 Task 6；spec §4.6）——纯 Kotlin、零 Android import：
 * - [query] 非空 → 搜索摘要（`搜索“<query>” · <count> 项`）；
 * - 否则 [sortLabel] 非空 → 排序摘要（`排序：<label>`）；
 * - 否则空串（默认 NAME_ASC 且无搜索时动作行只显示按钮）。
 *
 * 模板由调用方以 strings 资源值注入（m3_browse_search_summary / m3_browse_sort_summary），
 * 本 object 不做文案合成、不持有资源。
 */
object BrowseActionSummary {

    fun text(
        query: String?,
        sortLabel: String?,
        count: Int,
        searchTemplate: String,
        sortTemplate: String,
    ): String = when {
        !query.isNullOrEmpty() -> String.format(Locale.ROOT, searchTemplate, query, count)
        !sortLabel.isNullOrEmpty() -> String.format(Locale.ROOT, sortTemplate, sortLabel)
        else -> ""
    }
}

package io.easebeam.app.ui.browse

import java.util.Locale

/**
 * SMB 共享名合并纯逻辑：
 * 过滤空白与 `$` 结尾的管理/隐藏共享（如 `IPC$`、`ADMIN$`、`F$`、`G$`），
 * 大小写不敏感去重（优先保留 [enumerated] > [current] > [remembered] 的原始大小写），
 * 按大小写不敏感字典序输出。
 */
object SmbShares {

    /** 合并 [remembered] 与 [current]：过滤管理共享、忽略大小写去重并排序。 */
    fun merge(remembered: List<String>, current: String?): List<String> =
        merge(emptyList(), remembered, current)

    /** 合并枚举结果 [enumerated]、当前配置 [current] 与记忆集合 [remembered]。 */
    fun merge(enumerated: List<String>, remembered: List<String>, current: String?): List<String> {
        val candidates = ArrayList<String>()
        candidates.addAll(enumerated)
        current?.let { candidates.add(it) }
        candidates.addAll(remembered)
        return candidates
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.endsWith("$") }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}

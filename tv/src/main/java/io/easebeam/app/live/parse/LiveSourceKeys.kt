package io.easebeam.app.live.parse

/**
 * 直播频道稳定 key（spec §2.1 规则 4/5）：
 * - tvg-id 非空时 key = `tvgId.trim().lowercase()`；
 * - 否则 key = `group.trim() + "|" + name.trim()`；
 * - 碰撞按首次出现追加 `#2`、`#3`……。
 */
object LiveSourceKeys {

    /** tvg-id 归一：trim + lowercase；null/空白返回 null。匹配用（EPG 关联键不区分大小写）。 */
    fun normalizeTvgId(raw: String?): String? {
        val id = raw?.trim()?.lowercase() ?: return null
        return id.ifEmpty { null }
    }

    /**
     * 名称归一：trim + 连续空白折叠为单个半角空格。仅做显示保留（display-preserving）
     * 与大小写保留（case-preserving），不改变显示名；频道合并的同名判定必须按
     * spec §2.1 规则 4 在此结果之外另行 `lowercase()` 做大小写折叠（大小写不敏感比较）。
     */
    fun normalizeName(raw: String): String {
        val sb = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw.trim()) {
            if (ch.isWhitespace()) {
                pendingSpace = true
            } else {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** 合并完成后的基础 key（尚无碰撞后缀）。 */
    fun baseKey(group: String, name: String, tvgId: String?): String {
        return normalizeTvgId(tvgId) ?: (group.trim() + "|" + name.trim())
    }

    /** 在 [used] 中分配唯一 key：首次原样；后续依次 `#2`、`#3`……（跳过已占用）。 */
    fun uniqueKey(base: String, used: MutableSet<String>): String {
        if (used.add(base)) return base
        var n = 2
        while (true) {
            val candidate = "$base#$n"
            if (used.add(candidate)) return candidate
            n++
        }
    }
}

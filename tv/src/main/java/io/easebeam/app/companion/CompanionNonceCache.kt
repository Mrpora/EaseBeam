package io.easebeam.app.companion

/**
 * 有界防重放 Nonce 缓存（120s TTL + LRU 容量上限，纯 synchronized LinkedHashMap，API 21 兼容）。
 */
class CompanionNonceCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val entries = LinkedHashMap<String, Long>()

    /** 若 [nonce] 未在 TTL 内出现则登记并返回 true；否则返回 false（判定为重放）。 */
    @Synchronized
    fun recordIfFresh(deviceId: String, nonce: String): Boolean {
        val key = "$deviceId|$nonce"
        val now = clockMs()
        pruneExpiredLocked(now)
        val existing = entries[key]
        if (existing != null && now - existing < ttlMs) return false
        if (entries.size >= maxEntries) {
            val iter = entries.entries.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        entries[key] = now
        return true
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (nowMs - e.value >= ttlMs) iter.remove() else break
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 120_000L
        const val DEFAULT_MAX_ENTRIES = 2048
    }
}

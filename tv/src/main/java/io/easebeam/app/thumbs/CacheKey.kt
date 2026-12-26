package io.easebeam.app.thumbs

import java.security.MessageDigest

/**
 * 缩略图缓存双键（W5 spec T-D4/C-D2，plan T2）：
 * - **主键** `idHash` = `PlayRecordPolicy.identityKey`（RecordContext.kt:78-134 分类逻辑，
 *   HistoryStore.kt:24-27 identity_key 冗余列语义）的 SHA-256 规范化 hex——与历史身份
 *   归并对齐，同 identityKey 的重复 PUSH 投屏/同源 DLNA 记录归并命中；
 * - **校验键** `resHash` = `lastResUrl` 的 SHA-256 hex——DLNA res URL 常带会话 token，
 *   同 identityKey 而 lastResUrl 变 = **源变**：`get` 视为 miss（不返回旧图），由
 *   fetcher 重抓后更新校验键。
 *
 * 纯值对象（data class），线程无关；零新依赖（`java.security.MessageDigest`）。
 */
data class CacheKey private constructor(val idHash: String, val resHash: String) {

    /** entry 落盘名（分目录 entry：<idHash 前 2 位>/<idHash>-<resHash>）。 */
    fun entryName(): String = "$idHash-$resHash"

    companion object {
        fun from(identityKey: String, lastResUrl: String): CacheKey =
            CacheKey(sha256Hex(identityKey), sha256Hex(lastResUrl))

        /** SHA-256 → 64 位小写 hex（规范化：UTF-8 字节序列，零 locale/平台差异）。 */
        fun sha256Hex(input: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

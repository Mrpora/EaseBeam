package io.easebeam.domain.cast

/**
 * 媒体类型推断。
 *
 * 经验：国内 CDN（优酷等）经常把 m3u8 藏在 URL 路径中部甚至查询串里，
 * 所以必须在整条 URL 里搜 "m3u8"，而不是只看扩展名。
 */
object Mime {
    fun guessFromUrl(url: String): String? {
        val lower = url.lowercase()
        return when {
            lower.contains("m3u8") -> "application/x-mpegURL"
            lower.substringBefore('?').endsWith(".mpd") -> "application/dash+xml"
            else -> null // 交给播放器嗅探
        }
    }
}

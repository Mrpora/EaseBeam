package io.easebeam.app.live.parse

/**
 * 播放路由（spec D4.1 / §2.6）：唯一路由纯函数输出。
 */
enum class LiveRoute { RTSP, HLS, PROGRESSIVE, DEFAULT_FACTORY }

/**
 * 路由判定纯函数（spec D4.1，唯一调用点为 ExoPlayerPort）：
 *
 * - 直播（`compatAllowed == false`）：忽略 `resolvedMime` 与 `subtitlesEmpty`，仅按 URL 判定；
 *   `rtsp://` → RTSP；`http/https` 路径/查询 lowercase 含 `m3u8` 或路径以 `.m3u` 结尾 → HLS；
 *   其余（http/https `.ts/.flv/.mp4/.mkv/.webm` 与无后缀、rtmp/udp/其它）→ PROGRESSIVE。
 * - VOD（`compatAllowed == true`）：保持既有空字幕显式分支——`rtsp://` → RTSP；
 *   `resolvedMime` ∈ HLS_MIME_TYPES → HLS；其余（含 `.mpd`）→ PROGRESSIVE；
 *   有字幕（`subtitlesEmpty == false`）→ DEFAULT_FACTORY。
 */
object LiveRouteResolver {

    private const val SCHEME_RTSP = "rtsp"
    private const val SCHEME_HTTP = "http"
    private const val SCHEME_HTTPS = "https"
    private val HLS_MIME_TYPES = setOf(
        "application/x-mpegurl",
        "application/vnd.apple.mpegurl",
    )

    fun resolve(
        url: String,
        resolvedMime: String?,
        subtitlesEmpty: Boolean,
        compatAllowed: Boolean,
    ): LiveRoute {
        if (!compatAllowed) return resolveLive(url)
        if (!subtitlesEmpty) return LiveRoute.DEFAULT_FACTORY
        if (schemeOf(url) == SCHEME_RTSP) return LiveRoute.RTSP
        if (resolvedMime != null && resolvedMime.trim().lowercase() in HLS_MIME_TYPES) {
            return LiveRoute.HLS
        }
        return LiveRoute.PROGRESSIVE
    }

    private fun resolveLive(url: String): LiveRoute {
        val scheme = schemeOf(url)
        if (scheme == SCHEME_RTSP) return LiveRoute.RTSP
        if (scheme == SCHEME_HTTP || scheme == SCHEME_HTTPS) {
            val sep = url.indexOf("://")
            val rest = url.substring(sep + 3)
            val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val remainder = if (authEnd >= 0) rest.substring(authEnd) else ""
            val noFragment = remainder.substringBefore('#')
            val qIdx = noFragment.indexOf('?')
            val path = (if (qIdx >= 0) noFragment.substring(0, qIdx) else noFragment).lowercase()
            val query = (if (qIdx >= 0) noFragment.substring(qIdx + 1) else "").lowercase()
            if (path.contains("m3u8") || query.contains("m3u8") || path.endsWith(".m3u")) {
                return LiveRoute.HLS
            }
        }
        return LiveRoute.PROGRESSIVE
    }

    private fun schemeOf(url: String): String {
        val idx = url.indexOf("://")
        return if (idx <= 0) "" else url.substring(0, idx).lowercase()
    }
}

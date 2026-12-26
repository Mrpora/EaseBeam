package io.easebeam.companion.contract

object ConfigValidator {

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty()) return true
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if (path.contains('\u0000') || path.contains('\r') || path.contains('\n')) return false
        val normalized = path.replace('\\', '/')
        val segments = normalized.split('/')
        return segments.none { it == ".." }
    }

    fun isHttpUrl(url: String): Boolean {
        val low = url.trim().lowercase()
        return (low.startsWith("http://") || low.startsWith("https://")) && url.trim().length > 10
    }

    fun isPrivateLanHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (h.isEmpty()) return false
        if (h.endsWith(".local")) return true
        val parts = h.split('.')
        if (parts.size == 4) {
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val b0 = octets[0]
            val b1 = octets[1]
            return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168) || (b0 == 169 && b1 == 254)
        }
        return h.startsWith("fd") || h.startsWith("fc") || h.startsWith("fe80:")
    }

    fun validateServer(s: ServerTemplate): String? {
        if (s.host.isBlank()) return "主机地址不能为空"
        if (s.protocol == LanProtocolDto.DLNA) {
            if (s.port != 0) return "DLNA 端口必须为 0（端口包含在描述 URL 内）"
            if (!isHttpUrl(s.host)) return "DLNA 主机须为 http/https 完整描述 URL"
        } else {
            if (s.port !in 0..65535) return "端口范围须在 0~65535"
        }
        if (s.rootPath.isNotEmpty() && !isSafeRelativePath(s.rootPath)) {
            return "相对路径不能以 / 开头且不能包含 .."
        }
        return null
    }

    fun validateLiveSource(l: LiveSourceTemplate): String? {
        if (l.name.isBlank()) return "直播源名称不能为空"
        if (l.name.length > 40) return "名称不能超过 40 个字符"
        if (!isHttpUrl(l.url)) return "订阅地址必须以 http:// 或 https:// 开头"
        val epg = l.epgUrl?.trim().orEmpty()
        if (epg.isNotEmpty() && !isHttpUrl(epg)) return "EPG 地址必须以 http:// 或 https:// 开头"
        val ua = l.userAgent.orEmpty()
        if (ua.contains('\r') || ua.contains('\n')) return "User-Agent 不能包含换行"
        if (ua.length > 512) return "User-Agent 不能超过 512 字符"
        val ref = l.referer.orEmpty()
        if (ref.contains('\r') || ref.contains('\n')) return "Referer 不能包含换行"
        if (ref.length > 512) return "Referer 不能超过 512 字符"
        return null
    }

    /** 从 M3U 文本首行提取 x-tvg-url / url-tvg（供预检自动预填 EPG）。 */
    fun extractM3uStats(content: String): M3uPreviewStats {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
        var epgUrl: String? = null
        var channels = 0
        val groups = LinkedHashSet<String>()
        val groupRegex = Regex("""group-title="([^"]*)"""")
        val epgRegex = Regex("""(?:x-tvg-url|url-tvg)="([^"]+)"""")
        for (line in lines) {
            if (line.startsWith("#EXTM3U")) {
                if (epgUrl == null) {
                    val found = epgRegex.find(line)?.groupValues?.getOrNull(1)?.split(',')?.firstOrNull()?.trim()
                    if (!found.isNullOrEmpty() && isHttpUrl(found)) epgUrl = found
                }
            } else if (line.startsWith("#EXTINF")) {
                channels++
                val g = groupRegex.find(line)?.groupValues?.getOrNull(1)?.trim()
                if (!g.isNullOrEmpty()) groups.add(g)
            }
        }
        return M3uPreviewStats(channelCount = channels, groupCount = groups.size, epgUrl = epgUrl)
    }
}

data class M3uPreviewStats(
    val channelCount: Int,
    val groupCount: Int,
    val epgUrl: String?,
)

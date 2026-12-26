package io.easebeam.app

/**
 * URL 日志脱敏（spec D4.5 / §4.1 / §2.5）：
 * - 打码 userinfo（整段替换为 `***`，保留 scheme/host/port）；
 * - 打码 query 值（保留键名，值替换为 `***`）；
 * - 打码 fragment（`#***`）；
 * - 打码已知 Xtream 路径凭据：`/live/`、`/movie/`、`/series/`、`/timeshift/`、`/hls/` 后
 *   最多 2 个非空路径段（大小写不敏感匹配前缀，保留其余 path）。
 *
 * 已知限制：任意非上述前缀的路径内嵌 token 无法通用识别（保留 path）。
 */
object UrlRedactor {

    private const val MASK = "***"
    private val CREDENTIAL_PREFIXES = setOf("live", "movie", "series", "timeshift", "hls")

    fun redact(uri: String): String {
        if (uri.isEmpty()) return uri

        val hashIdx = uri.indexOf('#')
        val withoutFragment = if (hashIdx >= 0) uri.substring(0, hashIdx) else uri
        val fragmentSuffix = if (hashIdx >= 0) "#$MASK" else ""

        val sepIdx = withoutFragment.indexOf("://")
        val schemeAndAuthority: String
        val pathAndQuery: String
        if (sepIdx >= 0) {
            val schemePrefix = withoutFragment.substring(0, sepIdx + 3)
            val rest = withoutFragment.substring(sepIdx + 3)
            val authEnd = rest.indexOfFirst { it == '/' || it == '?' }
                .let { if (it < 0) rest.length else it }
            val authority = redactUserInfo(rest.substring(0, authEnd))
            schemeAndAuthority = schemePrefix + authority
            pathAndQuery = rest.substring(authEnd)
        } else {
            schemeAndAuthority = ""
            pathAndQuery = withoutFragment
        }

        val qIdx = pathAndQuery.indexOf('?')
        val rawPath = if (qIdx >= 0) pathAndQuery.substring(0, qIdx) else pathAndQuery
        val rawQuery = if (qIdx >= 0) pathAndQuery.substring(qIdx + 1) else null

        val path = redactXtreamPath(rawPath)
        val querySuffix = if (rawQuery != null) "?" + redactQuery(rawQuery) else ""

        return schemeAndAuthority + path + querySuffix + fragmentSuffix
    }

    private fun redactUserInfo(authority: String): String {
        val at = authority.lastIndexOf('@')
        if (at < 0) return authority
        return "$MASK@" + authority.substring(at + 1)
    }

    private fun redactXtreamPath(path: String): String {
        if (path.isEmpty()) return path
        val parts = path.split('/').toMutableList()
        for (i in parts.indices) {
            if (parts[i].lowercase() !in CREDENTIAL_PREFIXES) continue
            var masked = 0
            var j = i + 1
            while (j < parts.size && masked < 2) {
                if (parts[j].isNotEmpty()) {
                    parts[j] = MASK
                    masked++
                }
                j++
            }
        }
        return parts.joinToString("/")
    }

    private fun redactQuery(query: String): String {
        if (query.isEmpty()) return query
        return query.split('&').joinToString("&") { part ->
            val eq = part.indexOf('=')
            if (eq >= 0) part.substring(0, eq) + "=" + MASK else part
        }
    }
}

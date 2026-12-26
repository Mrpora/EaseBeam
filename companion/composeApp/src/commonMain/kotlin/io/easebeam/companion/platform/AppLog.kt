package io.easebeam.companion.platform

/**
 * 跨平台本地脱敏诊断日志缓冲（零外联、零上传、内存有界 500 行）。
 */
object AppLog {
    private const val MAX_LINES = 500
    private const val MAX_LINE_LEN = 400
    private const val MASK = "***"

    private val URL_REGEX = Regex(
        """(?i)\b(?:https?|smb|webdavs?|ftps?|sftp|nfs|rtsp|rtmp)://[^\s"'<>)\]]+""",
    )
    private val HEADER_REGEX = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-EaseBeam-[A-Za-z0-9_-]+)\s*[:=]\s*[^\r\n,;]+""",
    )
    private val KV_REGEX = Regex(
        """(?i)("?(?:token|access_token|refresh_token|auth|api[_-]?key|secret|password|passwd|pass|pwd|pin|pairing[_-]?key|sig|signature|credential|creds|session(?:_?id)?|bssid|ssid|mac)"?)\s*([:=])\s*("([^"\\]|\\.)*"|'[^']*'|[^\s&,;}\]]+)""",
    )
    private val MAC_REGEX = Regex(
        """\b[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}\b|\b[0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5}\b""",
    )
    private val XTREAM_PREFIXES = setOf("live", "movie", "series", "timeshift", "hls")

    private val buffer = ArrayDeque<String>()

    fun info(tag: String, msg: String) = append("I", tag, msg)

    fun warn(tag: String, msg: String) = append("W", tag, msg)

    fun error(tag: String, msg: String) = append("E", tag, msg)

    fun clear() = withLogLock { buffer.clear() }

    fun snapshot(): List<String> = withLogLock { buffer.toList() }

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = URL_REGEX.replace(raw) { redactUrl(it.value) }
        out = HEADER_REGEX.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = if (m.value.contains(':')) ":" else "="
            "$key$sep $MASK"
        }
        out = KV_REGEX.replace(out) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            val rawVal = m.groupValues[3]
            if (rawVal.startsWith('"') && rawVal.endsWith('"')) "$key$sep\"$MASK\"" else "$key$sep$MASK"
        }
        out = MAC_REGEX.replace(out, MASK)
        return out
    }

    private fun redactUrl(uri: String): String {
        val hashIdx = uri.indexOf('#')
        val withoutFrag = if (hashIdx >= 0) uri.substring(0, hashIdx) else uri
        val fragSuffix = if (hashIdx >= 0) "#$MASK" else ""
        val sepIdx = withoutFrag.indexOf("://")
        if (sepIdx < 0) return withoutFrag + fragSuffix
        val schemePrefix = withoutFrag.substring(0, sepIdx + 3)
        val rest = withoutFrag.substring(sepIdx + 3)
        val authEnd = rest.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) rest.length else it }
        val rawAuth = rest.substring(0, authEnd)
        val at = rawAuth.lastIndexOf('@')
        val authority = if (at >= 0) "$MASK@${rawAuth.substring(at + 1)}" else rawAuth
        val tail = rest.substring(authEnd)
        val qIdx = tail.indexOf('?')
        val rawPath = if (qIdx >= 0) tail.substring(0, qIdx) else tail
        val rawQuery = if (qIdx >= 0) tail.substring(qIdx + 1) else null
        val path = redactXtreamPath(rawPath)
        val querySuffix = if (rawQuery != null) {
            "?" + rawQuery.split('&').joinToString("&") { part ->
                val eq = part.indexOf('=')
                if (eq >= 0) part.substring(0, eq) + "=" + MASK else part
            }
        } else ""
        return schemePrefix + authority + path + querySuffix + fragSuffix
    }

    private fun redactXtreamPath(path: String): String {
        if (path.isEmpty()) return path
        val parts = path.split('/').toMutableList()
        for (i in parts.indices) {
            if (parts[i].lowercase() !in XTREAM_PREFIXES) continue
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

    private fun append(level: String, tag: String, msg: String) {
        val clean = redact(msg).let {
            if (it.length > MAX_LINE_LEN) it.substring(0, MAX_LINE_LEN) else it
        }
        val ts = currentEpochMs()
        val line = "$ts $level/$tag: $clean"
        withLogLock {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) {
                buffer.removeFirst()
            }
        }
    }
}

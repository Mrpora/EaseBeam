package io.easebeam.app.live.parse

/**
 * 直播 URL/host 校验（spec §2.1 规则 10 / §4.1 / §2.2 规则 12）。
 *
 * host 校验为严格字面值解析（不做 DNS 解析）：
 * - host 小写、去尾点、IPv6 去方括号后；
 * - 拒 `localhost` 与 `*.localhost`；含冒号必按 IPv6 16 字节解析（失败即拒），拒全零 `::`、
 *   `::1`、IPv4-mapped（`::ffff:0:0/96`）及 IPv4-compatible loopback/unspecified；
 * - IPv4 仅接受标准四段十进制（每段 1–3 位、无前导零除非 `0`、值 0..255）；任何 numeric-like
 *   （全数字/点或含 `0x` 十六进制段）主机若非该严格形式一律拒绝；标准四段中 `127.0.0.0/8`、
 *   `0.0.0.0` 拒绝；
 * - 允许私网/LAN 地址。
 *
 * 主机名仅接受 ASCII/punycode 形式（`xn--` 前缀同样按 ASCII 标签校验）；非 ASCII IDN 主机名
 * 刻意不支持并一律拒绝，用户需自行输入 punycode 形式。
 */
object LiveSourceValidator {

    private const val SCHEME_HTTP = "http"
    private const val SCHEME_HTTPS = "https"
    private const val SCHEME_RTSP = "rtsp"
    private const val SCHEME_RTMP = "rtmp"
    private const val SCHEME_UDP = "udp"

    private val PLAYBACK_SCHEMES = setOf(SCHEME_HTTP, SCHEME_HTTPS, SCHEME_RTSP, SCHEME_RTMP, SCHEME_UDP)
    private val HTTP_SCHEMES = setOf(SCHEME_HTTP, SCHEME_HTTPS)
    private val CATCHUP_SCHEMES = setOf(SCHEME_HTTP, SCHEME_HTTPS, SCHEME_RTMP)

    private val HEX_SEGMENT = Regex("^0[xX][0-9a-fA-F]*$")

    /**
     * 严格字面 host 拒绝判定：返回 true 表示该 host 被拒绝（含空/非法/loopback/localhost/
     * numeric-like 绕过形式）；私网/LAN 与正常域名/非 loopback IPv6 返回 false。
     */
    fun isRejectedHost(host: String?): Boolean {
        if (host.isNullOrEmpty()) return true
        if (host.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return true
        var h = host.lowercase()

        // IPv6 方括号：仅允许 [含冒号的 IPv6] 形式
        if (h.startsWith("[") || h.endsWith("]")) {
            if (!(h.startsWith("[") && h.endsWith("]"))) return true
            val inner = h.substring(1, h.length - 1)
            if (!inner.contains(':')) return true
            h = inner
        }

        h = h.trimEnd('.')
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost")) return true

        // 含冒号必按 IPv6 解析（失败即拒）
        if (h.contains(':')) return isRejectedIpv6(h)

        if (isNumericLike(h)) {
            val octets = parseStrictIpv4(h) ?: return true
            if (octets[0] == 127) return true
            if (octets[0] == 0 && octets[1] == 0 && octets[2] == 0 && octets[3] == 0) return true
            return false
        }

        return !isValidDomainName(h)
    }

    /** 订阅源 URL（仅 http/https；严格 host）。 */
    fun validateSourceUrl(raw: String): Boolean = validateHttpUrl(raw, HTTP_SCHEMES) != null

    /** EPG URL（仅 http/https；严格 host）。 */
    fun validateEpgUrl(raw: String): Boolean = validateHttpUrl(raw, HTTP_SCHEMES) != null

    /**
     * 线路播放 URL：scheme ∈ http/https/rtsp/rtmp/udp；返回规范化 URL（udp 去 `@` 并重写为
     * `udp://host:port`）或 null。
     */
    fun validatePlaybackUrl(raw: String): String? = normalizeLineUrl(raw)

    /**
     * 线路 URL 规范化/校验：udp 接受 `udp://@239.x.x.x:port` 与 `udp://239.x.x.x:port`，
     * 统一返回 `udp://239.x.x.x:port`（严格 IPv4/端口）；其它允许 scheme 原样返回。
     */
    fun normalizeLineUrl(raw: String): String? {
        if (!isCleanUrlText(raw)) return null
        val sep = raw.indexOf("://")
        if (sep <= 0) return null
        val schemeRaw = raw.substring(0, sep)
        if (!isSchemeSyntax(schemeRaw)) return null
        val scheme = schemeRaw.lowercase()
        if (scheme !in PLAYBACK_SCHEMES) return null
        return if (scheme == SCHEME_UDP) validateUdpUrl(raw) else validateHttpUrl(raw, PLAYBACK_SCHEMES)
    }

    /**
     * 回看输出 URL：仅 http/https/rtmp；拒绝 CR/LF/空白/控制字符、空 host、loopback 等；
     * 合法返回原 URL，否则 null。
     */
    fun validateCatchupUrl(raw: String): String? = validateHttpUrl(raw, CATCHUP_SCHEMES)

    // ------------------------------------------------------------------ URL 解析

    private fun validateHttpUrl(raw: String, allowedSchemes: Set<String>): String? {
        if (!isCleanUrlText(raw)) return null
        val sep = raw.indexOf("://")
        if (sep <= 0) return null
        val schemeRaw = raw.substring(0, sep)
        if (!isSchemeSyntax(schemeRaw)) return null
        if (schemeRaw.lowercase() !in allowedSchemes) return null

        val after = raw.substring(sep + 3)
        val authEnd = after.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) after.length else it }
        var authority = after.substring(0, authEnd)
        if (authority.isEmpty()) return null

        // 去 userinfo（最后一个 '@' 之后为 host[:port]）；裸 '@' 不允许多个
        val at = authority.lastIndexOf('@')
        if (at >= 0) {
            if (authority.indexOf('@') != at) return null
            authority = authority.substring(at + 1)
            if (authority.isEmpty()) return null
        }

        val host: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            val inner = authority.substring(1, close)
            if (!inner.contains(':')) return null
            val tail = authority.substring(close + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) return null
                if (parsePort(tail.substring(1)) == null) return null
            }
            host = inner
        } else {
            val colonCount = authority.count { it == ':' }
            if (colonCount > 1) return null
            host = if (colonCount == 1) {
                val c = authority.indexOf(':')
                if (parsePort(authority.substring(c + 1)) == null) return null
                authority.substring(0, c)
            } else {
                authority
            }
        }
        if (host.isEmpty()) return null
        if (isRejectedHost(host)) return null
        return raw
    }

    private fun validateUdpUrl(raw: String): String? {
        if (!isCleanUrlText(raw)) return null
        val sep = raw.indexOf("://")
        if (sep <= 0) return null
        val schemeRaw = raw.substring(0, sep)
        if (!isSchemeSyntax(schemeRaw)) return null
        if (!schemeRaw.equals(SCHEME_UDP, ignoreCase = true)) return null
        val after = raw.substring(sep + 3)
        if (after.isEmpty()) return null
        // udp 线路无路径/查询/fragment
        if (after.any { it == '/' || it == '?' || it == '#' }) return null
        val auth = if (after.startsWith("@")) after.substring(1) else after
        if (auth.isEmpty() || auth.contains('@')) return null
        val colon = auth.indexOf(':')
        if (colon <= 0) return null
        val host = auth.substring(0, colon)
        val port = parsePort(auth.substring(colon + 1)) ?: return null
        if (parseStrictIpv4(host) == null) return null
        if (isRejectedHost(host)) return null
        return "$SCHEME_UDP://$host:$port"
    }

    /**
     * URL 原始文本：非空、不含空白/Unicode 空格/C0 与 C1 控制字符/反斜杠
     * （防解析歧义与 CRLF 注入）。
     */
    internal fun isCleanUrlText(raw: String): Boolean {
        if (raw.isEmpty()) return false
        return raw.none { ch ->
            val code = ch.code
            ch.isWhitespace() || Character.isSpaceChar(ch) ||
                code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\\'
        }
    }

    private fun isSchemeSyntax(s: String): Boolean {
        if (s.isEmpty()) return false
        val first = s[0]
        if (!(first in 'a'..'z' || first in 'A'..'Z')) return false
        return s.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '+' || it == '-' || it == '.'
        }
    }

    private fun parsePort(p: String): Int? {
        if (p.isEmpty() || p.length > 5) return null
        if (p.any { it !in '0'..'9' }) return null
        val v = p.toIntOrNull() ?: return null
        return if (v in 1..65535) v else null
    }

    // ------------------------------------------------------------------ host 字面解析

    private fun isNumericLike(h: String): Boolean {
        if (h.all { it in '0'..'9' || it == '.' }) return true
        return h.split('.').any { HEX_SEGMENT.matches(it) }
    }

    /** 标准四段十进制 IPv4：每段 1–3 位、无前导零除非 `0`、值 0..255。 */
    private fun parseStrictIpv4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.any { it !in '0'..'9' }) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    private fun isValidDomainName(h: String): Boolean {
        if (h.length > 253) return false
        val labels = h.split('.')
        return labels.all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                !label.startsWith("-") && !label.endsWith("-") &&
                label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
        }
    }

    /** ipv6 字面量（已去方括号/小写）：解析 16 字节并按规则判定是否拒绝。 */
    private fun isRejectedIpv6(h: String): Boolean {
        val b = parseIpv6(h) ?: return true
        // 全零 ::
        if (b.all { it == 0.toByte() }) return true
        // ::1
        if ((0 until 15).all { b[it] == 0.toByte() } && b[15] == 1.toByte()) return true
        // IPv4-mapped ::ffff:0:0/96（所有嵌入地址一律拒）
        if ((0 until 10).all { b[it] == 0.toByte() } &&
            b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
        ) return true
        // IPv4-compatible ::/96：仅拒 loopback 127/8 与 unspecified 0.0.0.0
        if ((0 until 12).all { b[it] == 0.toByte() }) {
            val a = b[12].toInt() and 0xFF
            if (a == 127 || (a == 0 && b[13] == 0.toByte() && b[14] == 0.toByte() && b[15] == 0.toByte())) {
                return true
            }
        }
        return false
    }

    private fun parseIpv6(s: String): ByteArray? {
        if (s.isEmpty() || s.contains('%')) return null
        val dbl = s.indexOf("::")
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return null
        val leftText = if (dbl >= 0) s.substring(0, dbl) else s
        val rightText = if (dbl >= 0) s.substring(dbl + 2) else null
        val leftParts = if (leftText.isEmpty()) emptyList() else leftText.split(':')
        val rightParts = when {
            rightText == null || rightText.isEmpty() -> emptyList()
            else -> rightText.split(':')
        }
        if (leftParts.any { it.isEmpty() } || rightParts.any { it.isEmpty() }) return null

        val allRaw = leftParts + rightParts
        val lastIndex = allRaw.lastIndex
        val groups = ArrayList<Int>(8)
        for ((i, part) in allRaw.withIndex()) {
            if (part.contains('.')) {
                // 内嵌 IPv4 必须位于整个地址最右端（`::` 存在时必须在右半部分）
                if (i != lastIndex || (dbl >= 0 && i < leftParts.size)) return null
                val v4 = parseStrictIpv4(part) ?: return null
                groups.add((v4[0] shl 8) or v4[1])
                groups.add((v4[2] shl 8) or v4[3])
            } else {
                if (part.length !in 1..4) return null
                if (part.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
                groups.add(part.toInt(16))
            }
        }

        val result = IntArray(8)
        if (dbl >= 0) {
            if (groups.size >= 8) return null
            var leftGroupCount = 0
            for (part in leftParts) leftGroupCount += if (part.contains('.')) 2 else 1
            val zeros = 8 - groups.size
            for (i in 0 until leftGroupCount) result[i] = groups[i]
            // 中间 zeros 保持 0
            val rightCount = groups.size - leftGroupCount
            for (i in 0 until rightCount) result[leftGroupCount + zeros + i] = groups[leftGroupCount + i]
        } else {
            if (groups.size != 8) return null
            for (i in 0 until 8) result[i] = groups[i]
        }

        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((result[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (result[i] and 0xFF).toByte()
        }
        return bytes
    }
}

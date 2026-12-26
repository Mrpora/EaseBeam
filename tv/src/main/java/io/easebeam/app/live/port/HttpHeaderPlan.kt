package io.easebeam.app.live.port

import io.easebeam.app.live.model.LiveLine
import io.easebeam.app.live.model.LiveSource
import java.net.URI
import java.util.Locale

/**
 * 一次请求/播放的有效头计划（spec D4.1 头计划）：
 * [userAgent] 单独交给播放器的 `setUserAgent`（Media3 1.3.1 会在 headers 之后覆盖 UA，
 * 故 UA 不得放进 [headers]）；[headers] 仅含其余 canonical 头（可选 `Referer` 等）。
 */
data class HeaderPlan(
    val userAgent: String,
    val headers: Map<String, String>,
)

/**
 * 直播源 HTTP 头合并与校验纯函数（spec D4.1 头计划 / §2.1 规则 8 / §4.1 HTTP 头）。
 *
 * 优先级：行属性 > `LiveSource.defaultHeaders` > 表单 UA/Referer；缺省 UA=SPOOFED_USER_AGENT，
 * 缺省 Referer 不发送。非法/禁用/超限头丢弃并保留其余；key 大小写不敏感去重（先出现者胜）。
 */
object HttpHeaderPlan {

    /** 缺省伪装 UA（与 ExoPlayerPort 既有值逐字一致）。 */
    const val SPOOFED_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private const val MAX_HEADER_VALUE_LEN = 4096
    private const val MAX_FORM_VALUE_LEN = 512
    private const val MAX_HEADER_COUNT = 16
    private const val KEY_USER_AGENT = "User-Agent"
    private const val KEY_REFERER = "Referer"

    /**
     * 跨源转发/重定向/跨源 EPG 时允许保留的安全头白名单（小写）。
     * `Referer`、`Authorization`、`Cookie`、`X-*` 等一律剥离，避免敏感头或来源泄露。
     */
    internal val SAFE_CROSS_ORIGIN_HEADERS = setOf(
        "user-agent",
        "accept",
        "accept-language",
        "range",
    )

    private val HEADER_NAME = Regex("^[A-Za-z0-9-]+$")
    private val BANNED_HEADERS = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
    )

    /** 判断两个 HTTP(S) URL 是否严格同源（scheme、host、effectivePort 全等）。 */
    internal fun isSameOrigin(a: String?, b: String?): Boolean {
        val oa = extractOrigin(a) ?: return false
        val ob = extractOrigin(b) ?: return false
        return oa == ob
    }

    private fun extractOrigin(url: String?): Triple<String, String, Int>? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT)
                ?: return null
            if (host.isEmpty()) return null
            val port = when {
                uri.port > 0 -> uri.port
                scheme == "https" -> 443
                scheme == "http" -> 80
                else -> return null
            }
            Triple(scheme, host, port)
        } catch (_: Exception) {
            null
        }
    }

    /** 按安全白名单过滤跨源请求头（保留 User-Agent 字段本身及白名单头，剥离 Referer/凭据/自定义头）。 */
    internal fun filterSafeCrossOriginHeaders(plan: HeaderPlan): HeaderPlan {
        val filtered = plan.headers.filterKeys { name ->
            name.lowercase(Locale.ROOT) in SAFE_CROSS_ORIGIN_HEADERS
        }
        return if (filtered.size == plan.headers.size) plan else plan.copy(headers = filtered)
    }

    /**
     * 规范化头名：`http-user-agent`→`User-Agent`、`http-referer`/`http-referrer`→`Referer`；
     * 其它仅接受 `[A-Za-z0-9-]+` 且拒绝 `Host/Content-Length/Transfer-Encoding/Connection`
     * （大小写不敏感）。非法返回 null。
     */
    fun normalizeHeaderName(raw: String): String? {
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        return when (lower) {
            "http-user-agent" -> KEY_USER_AGENT
            "http-referer", "http-referrer" -> KEY_REFERER
            else -> {
                if (!HEADER_NAME.matches(raw)) return null
                if (lower in BANNED_HEADERS) return null
                raw
            }
        }
    }

    /**
     * 清洗原始头：非法名/禁用头/含控制字符的值/超长值/超数量条目丢弃，其余保留原顺序。
     * key 大小写不敏感去重（首个合法条目生效）；[maxCount] 按已接受条目计数。
     *
     * [onDropped] 对每个被丢弃条目回调 `(name, reason)`，`name` 为原始 key，`reason` 为：
     * `"invalid-name"`（非法头名）、`"forbidden"`（禁用头）、`"invalid-value"`（控制字符/CRLF）、
     * `"too-long"`（值超长）、`"too-many"`（超过 [maxCount]）。默认空实现，保持本函数纯净、
     * 不依赖 Android Log；调用方可传入日志记录器。
     */
    fun sanitizeHeaders(
        raw: Map<String, String>,
        maxValueLen: Int = MAX_HEADER_VALUE_LEN,
        maxCount: Int = MAX_HEADER_COUNT,
        onDropped: (name: String, reason: String) -> Unit = { _, _ -> },
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (maxValueLen < 0 || maxCount <= 0) {
            raw.forEach { (rawKey, _) ->
                onDropped(rawKey, if (maxCount <= 0) "too-many" else "too-long")
            }
            return out
        }
        for ((rawKey, value) in raw) {
            if (out.size >= maxCount) {
                onDropped(rawKey, "too-many")
                continue
            }
            val key = normalizeHeaderName(rawKey)
            if (key == null) {
                onDropped(
                    rawKey,
                    if (rawKey.lowercase() in BANNED_HEADERS) "forbidden" else "invalid-name",
                )
                continue
            }
            if (out.keys.any { it.equals(key, ignoreCase = true) }) continue
            if (value.length > maxValueLen) {
                onDropped(rawKey, "too-long")
                continue
            }
            if (!isSafeHeaderValue(value)) {
                onDropped(rawKey, "invalid-value")
                continue
            }
            out[key] = value
        }
        return out
    }

    /**
     * 订阅源拉取头：仅表单 UA/Referer（不读 `defaultHeaders`）；表单值另限 512 字符；
     * 缺省 UA=SPOOFED、缺省 Referer 不发送。
     */
    fun forSourceFetch(source: LiveSource): HeaderPlan =
        toPlan(formHeaders(source))

    /**
     * EPG 拉取头：`source.defaultHeaders` 覆盖表单 UA/Referer（其余 defaultHeaders 一并携带）；
     * 若 `source.epgUrl` 非空且与 `source.url` 跨源，则对合并后的完整头映射（含表单 `Referer`）
     * 仅保留 [SAFE_CROSS_ORIGIN_HEADERS]，绝不向跨源 EPG 主机泄露 `Authorization`/`Cookie`/`Referer`/自定义头。
     * 缺省 UA=SPOOFED、缺省 Referer 不发送。
     */
    fun forEpgFetch(source: LiveSource): HeaderPlan {
        val merged = mergeLayers(
            sanitizeHeaders(source.defaultHeaders),
            formHeaders(source),
        )
        val effective = if (!source.epgUrl.isNullOrBlank() && !isSameOrigin(source.url, source.epgUrl)) {
            merged.filterKeys { it.lowercase(Locale.ROOT) in SAFE_CROSS_ORIGIN_HEADERS }
        } else {
            merged
        }
        return toPlan(effective)
    }

    /**
     * 线路/回看播放头：行属性 > `defaultHeaders` > 表单；返回 UA 与不含 UA 的 headers。
     */
    fun forPlayback(source: LiveSource, line: LiveLine?): HeaderPlan =
        toPlan(mergedPlaybackHeaders(source, line))

    /**
     * 合并后的 canonical 有效头（含有效 `User-Agent`，缺省 SPOOFED；可选 `Referer`），
     * 供控制器传入 `setUriIfRevision(headers=...)`。
     */
    fun effectiveHeaders(source: LiveSource, line: LiveLine?): Map<String, String> {
        val merged = mergedPlaybackHeaders(source, line)
        val out = LinkedHashMap<String, String>()
        out[KEY_USER_AGENT] = extractUserAgent(merged)
        for ((k, v) in merged) {
            if (!k.equals(KEY_USER_AGENT, ignoreCase = true)) out[k] = v
        }
        return out
    }

    /**
     * 从已合并 headers 中拆出 `User-Agent`（大小写不敏感），headers 不再含 UA；
     * 缺失/空白 UA 回退 [SPOOFED_USER_AGENT]。
     */
    fun split(headers: Map<String, String>): HeaderPlan {
        val rest = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            if (!k.equals(KEY_USER_AGENT, ignoreCase = true)) rest[k] = v
        }
        return HeaderPlan(extractUserAgent(headers), rest)
    }

    // ------------------------------------------------------------------ 内部合并

    private fun mergedPlaybackHeaders(source: LiveSource, line: LiveLine?): Map<String, String> =
        mergeLayers(
            sanitizeHeaders(line?.headers ?: emptyMap()),
            sanitizeHeaders(source.defaultHeaders),
            formHeaders(source),
        )

    /** 表单 UA/Referer（≤512，name 固定 canonical）；空白/非法/超长则忽略。 */
    private fun formHeaders(source: LiveSource): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        source.userAgent?.let { v ->
            if (isSafeFormValue(v)) out[KEY_USER_AGENT] = v
        }
        source.referer?.let { v ->
            if (isSafeFormValue(v)) out[KEY_REFERER] = v
        }
        return out
    }

    private fun isSafeFormValue(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_FORM_VALUE_LEN && isSafeHeaderValue(value)

    private fun isSafeHeaderValue(value: String): Boolean = value.none { it.isISOControl() }

    /** 高优先级层在前：同名（大小写不敏感）由高层胜出；总数上限 16 优先保留高层。 */
    private fun mergeLayers(vararg highToLow: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (layer in highToLow) {
            for ((k, v) in layer) {
                if (out.size >= MAX_HEADER_COUNT) return out
                if (out.keys.any { it.equals(k, ignoreCase = true) }) continue
                out[k] = v
            }
        }
        return out
    }

    private fun extractUserAgent(headers: Map<String, String>): String {
        for ((k, v) in headers) {
            if (k.equals(KEY_USER_AGENT, ignoreCase = true) && v.isNotBlank()) return v
        }
        return SPOOFED_USER_AGENT
    }

    private fun toPlan(merged: Map<String, String>): HeaderPlan {
        val headers = LinkedHashMap<String, String>()
        for ((k, v) in merged) {
            if (!k.equals(KEY_USER_AGENT, ignoreCase = true)) headers[k] = v
        }
        return HeaderPlan(extractUserAgent(merged), headers)
    }
}

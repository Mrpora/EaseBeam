package io.easebeam.app.live.parse

import io.easebeam.app.live.model.CatchupInfo
import io.easebeam.app.live.model.CatchupMode
import io.easebeam.app.live.model.LiveChannel
import io.easebeam.app.live.model.LiveErrorCode
import io.easebeam.app.live.model.LiveLine
import io.easebeam.app.live.port.HttpHeaderPlan
import io.easebeam.domain.lan.CharsetDetector
import java.nio.charset.Charset

/**
 * 解析结果（spec §2.1）：[channels] 为合并完成后的稳定顺序；
 * [defaultHeaders] 仅 M3U 顶层 http-user-agent/http-referer(r)（规范化 key）；
 * [epgSuggestions] 仅顶层 x-tvg-url/url-tvg 建议（不自动拉取）；
 * [skippedCount] 被跳过的无效频道条目数；[truncated] 命中 20,000 频道上限。
 */
data class ParsedLiveSource(
    val channels: List<LiveChannel>,
    val defaultHeaders: Map<String, String>,
    val epgSuggestions: List<String>,
    val skippedCount: Int,
    val truncated: Boolean,
)

/** 解析结果三态（spec §2.1/§3.2）：成功 / FongMi 一层转发 / 稳定错误码。 */
sealed class LiveParseOutcome {
    data class Success(val value: ParsedLiveSource) : LiveParseOutcome()
    data class NeedForward(val url: String, val epgHint: String?) : LiveParseOutcome()
    data class Error(val code: LiveErrorCode) : LiveParseOutcome()
}

/**
 * 直播订阅源解析器（spec §2.1 规则 1–10、§3.2、§4.1）：
 * - 解码复用 domain `CharsetDetector`（BOM/UTF-16/UTF-8 严格/GBK 回退），剥前导 BOM/空白；
 * - 格式识别顺序：`#EXTM3U`（含 `#EXT-X-` → SINGLE_STREAM）→ `{`（TVBox 内联 / FongMi 转发）
 *   → 其余按 TXT；`depth > 0` 再遇 JSON 一律 UNSUPPORTED_FORMAT（转发深度仅 1 层）；
 * - M3U 顶层属性作频道默认、行属性覆盖；`$线路名` 后缀；显示名取最后引号外逗号后的子串；
 * - 两阶段合并：tvg-id 跨组、同组同名（trim/空白归一/大小写不敏感）、URL 去重保序、
 *   number/logo/tvgId/catchup 取首个非空、最终 key 重算 + `#2`/`#3`；
 * - catchup 归并/钳制 0..30；组 >1000 归「其他」；频道上限 20,000 截断；
 * - 头经 `HttpHeaderPlan.sanitizeHeaders` 规范化（非法/禁用/超限丢弃）。
 */
object LiveSourceParser {

    private const val UNGROUPED = "未分组"
    private const val OTHER_GROUP = "其他"
    private const val MAX_CHANNELS = 20_000
    private const val MAX_GROUPS = 1_000
    private const val MAX_JSON_DEPTH = 64

    private const val TAG_EXTM3U = "#EXTM3U"
    private const val TAG_EXTINF = "#EXTINF"
    private const val TAG_HLS_EXT_X = "#EXT-X-"

    private const val ATTR_TVG_ID = "tvg-id"
    private const val ATTR_TVG_NAME = "tvg-name"
    private const val ATTR_TVG_LOGO = "tvg-logo"
    private const val ATTR_TVG_CHNO = "tvg-chno"
    private const val ATTR_GROUP_TITLE = "group-title"
    private const val ATTR_CATCHUP = "catchup"
    private const val ATTR_CATCHUP_SOURCE = "catchup-source"
    private const val ATTR_CATCHUP_DAYS = "catchup-days"
    private const val ATTR_HTTP_UA = "http-user-agent"
    private const val ATTR_HTTP_REFERER = "http-referer"
    private const val ATTR_HTTP_REFERRER = "http-referrer"
    private const val ATTR_X_TVG_URL = "x-tvg-url"
    private const val ATTR_URL_TVG = "url-tvg"

    /**
     * 解析订阅源原始字节；[depth] > 0 时不再接受 JSON/转发（深度仅 1 层）。
     * [onDroppedHeader] 对每个被丢弃的 header 回调 `(name, reason)`（reason 口径同
     * `HttpHeaderPlan.sanitizeHeaders`）；回调保持纯函数，调用方（如 LiveFetcher）可接入日志。
     */
    fun parse(
        raw: ByteArray,
        depth: Int = 0,
        onDroppedHeader: (String, String) -> Unit = { _, _ -> },
    ): LiveParseOutcome {
        val text = decode(raw)
        val clean = stripLeadingBomAndWhitespace(text)
        if (clean.isEmpty()) return LiveParseOutcome.Error(LiveErrorCode.NO_CHANNELS)

        return when {
            clean.startsWith(TAG_EXTM3U) -> {
                if (clean.contains(TAG_HLS_EXT_X)) {
                    LiveParseOutcome.Error(LiveErrorCode.SINGLE_STREAM)
                } else {
                    parseM3uOutcome(clean, onDroppedHeader)
                }
            }
            clean.startsWith("{") -> parseJsonOutcome(clean, depth)
            else -> parseTxtOutcome(clean)
        }
    }

    // ------------------------------------------------------------------ 解码

    private fun decode(raw: ByteArray): String {
        val charsetName = CharsetDetector.detect(raw)
        return String(raw, Charset.forName(charsetName))
    }

    private fun stripLeadingBomAndWhitespace(text: String): String {
        var i = 0
        while (i < text.length && (text[i] == '\uFEFF' || text[i].isWhitespace())) i++
        return if (i == 0) text else text.substring(i)
    }

    // ------------------------------------------------------------------ 公共模型

    private data class LineSpec(val url: String, val label: String?)

    private class RawEntry(
        val name: String,
        val group: String,
        val tvgId: String?,
        val number: Int?,
        val logoUrl: String?,
        val catchup: CatchupInfo?,
        val lines: List<LiveLine>,
    )

    private class ChannelBuilder(
        val group: String,
        val name: String,
        var tvgId: String?,
        var number: Int?,
        var logoUrl: String?,
        var catchup: CatchupInfo?,
    ) {
        val lines = LinkedHashMap<String, LiveLine>()

        fun addLine(line: LiveLine) {
            if (!lines.containsKey(line.url)) lines[line.url] = line
        }
    }

    /**
     * 两阶段合并（spec §2.1 规则 4）：
     * 第一阶段按首次出现顺序合并并维护 tvg-id / 同组同名索引；第二阶段重算分组映射与 key。
     */
    private class MergeState {
        private val channels = ArrayList<ChannelBuilder>()
        private val idIndex = HashMap<String, ChannelBuilder>()
        private val nameIndex = HashMap<String, ChannelBuilder>()
        var truncated: Boolean = false
            private set

        fun add(raw: RawEntry) {
            val normId = LiveSourceKeys.normalizeTvgId(raw.tvgId)
            val nKey = nameKey(raw.group, raw.name)
            val target: ChannelBuilder? = if (normId != null) {
                idIndex[normId] ?: nameIndex[nKey]?.takeIf { it.tvgId == null }
            } else {
                nameIndex[nKey]
            }

            if (target == null) {
                if (channels.size >= MAX_CHANNELS) {
                    truncated = true
                    return
                }
                val channel = ChannelBuilder(
                    group = raw.group,
                    name = raw.name,
                    tvgId = raw.tvgId,
                    number = raw.number,
                    logoUrl = raw.logoUrl,
                    catchup = raw.catchup,
                )
                raw.lines.forEach { channel.addLine(it) }
                channels.add(channel)
                if (!nameIndex.containsKey(nKey)) nameIndex[nKey] = channel
                if (normId != null && !idIndex.containsKey(normId)) idIndex[normId] = channel
                return
            }

            if (target.number == null && raw.number != null) target.number = raw.number
            if (target.logoUrl == null && raw.logoUrl != null) target.logoUrl = raw.logoUrl
            if (target.catchup == null && raw.catchup != null) target.catchup = raw.catchup
            if (target.tvgId == null && raw.tvgId != null) {
                target.tvgId = raw.tvgId
                val finalNorm = LiveSourceKeys.normalizeTvgId(raw.tvgId)
                if (finalNorm != null && !idIndex.containsKey(finalNorm)) idIndex[finalNorm] = target
            }
            raw.lines.forEach { target.addLine(it) }
        }

        fun build(): List<LiveChannel> {
            if (channels.isEmpty()) return emptyList()
            // 分组上限 1000 含合成组「其他」：>1000 个输入分组时仅保留前 999 个，其余归「其他」。
            val distinctGroups = LinkedHashSet<String>()
            for (channel in channels) distinctGroups.add(channel.group)
            val allowedGroups = if (distinctGroups.size <= MAX_GROUPS) {
                distinctGroups
            } else {
                distinctGroups.take(MAX_GROUPS - 1).toHashSet()
            }
            val usedKeys = HashSet<String>()
            val out = ArrayList<LiveChannel>(channels.size)
            for ((idx, channel) in channels.withIndex()) {
                val finalGroup = if (channel.group in allowedGroups) channel.group else OTHER_GROUP
                val baseKey = LiveSourceKeys.baseKey(finalGroup, channel.name, channel.tvgId)
                val key = LiveSourceKeys.uniqueKey(baseKey, usedKeys)
                out.add(
                    LiveChannel(
                        key = key,
                        name = channel.name,
                        number = channel.number ?: (idx + 1),
                        logoUrl = channel.logoUrl,
                        group = finalGroup,
                        lines = channel.lines.values.toList(),
                        tvgId = channel.tvgId,
                        catchup = channel.catchup,
                    )
                )
            }
            return out
        }

        private fun nameKey(group: String, name: String): String =
            LiveSourceKeys.normalizeName(group).lowercase() + "\u0000" +
                LiveSourceKeys.normalizeName(name).lowercase()
    }

    private fun successOrNoChannels(
        channels: List<LiveChannel>,
        defaultHeaders: Map<String, String>,
        epgSuggestions: List<String>,
        skippedCount: Int,
        truncated: Boolean,
    ): LiveParseOutcome {
        if (channels.isEmpty()) return LiveParseOutcome.Error(LiveErrorCode.NO_CHANNELS)
        return LiveParseOutcome.Success(
            ParsedLiveSource(
                channels = channels,
                defaultHeaders = defaultHeaders,
                epgSuggestions = epgSuggestions,
                skippedCount = skippedCount,
                truncated = truncated,
            )
        )
    }

    // ------------------------------------------------------------------ M3U

    private class PendingExtinf(val name: String, val attrs: Map<String, String>)

    private fun parseM3uOutcome(
        text: String,
        onDroppedHeader: (String, String) -> Unit,
    ): LiveParseOutcome {
        var topAttrs: Map<String, String> = emptyMap()
        val merge = MergeState()
        var skipped = 0
        var pending: PendingExtinf? = null

        val lines = text.split('\n')
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trimEnd('\r').trim()
            if (line.isEmpty()) continue

            if (index == 0 && line.startsWith(TAG_EXTM3U)) {
                topAttrs = parseAttributes(line, TAG_EXTM3U.length, line.length)
                continue
            }
            if (line.startsWith("#")) {
                if (line.startsWith(TAG_EXTINF)) {
                    if (pending != null) skipped++
                    pending = parseExtinf(line, topAttrs)
                }
                continue
            }

            val ext = pending ?: continue
            pending = null
            val spec = parseLineSpec(line)
            if (ext.name.isEmpty() || spec == null) {
                skipped++
                continue
            }
            val attrs = ext.attrs
            val tvgId = effectiveAttr(attrs, topAttrs, ATTR_TVG_ID)?.trim()?.ifEmpty { null }
            val group = normalizeGroupTitle(effectiveAttr(attrs, topAttrs, ATTR_GROUP_TITLE))
            val logo = effectiveAttr(attrs, topAttrs, ATTR_TVG_LOGO)?.trim()?.ifEmpty { null }
            val number = effectiveAttr(attrs, topAttrs, ATTR_TVG_CHNO)?.trim()?.toIntOrNull()
            val catchup = parseCatchup(attrs, topAttrs)
            val headers = extractHeaders(attrs, onDroppedHeader)
            merge.add(
                RawEntry(
                    name = ext.name,
                    group = group,
                    tvgId = tvgId,
                    number = number,
                    logoUrl = logo,
                    catchup = catchup,
                    lines = listOf(LiveLine(spec.url, spec.label, headers)),
                )
            )
        }
        if (pending != null) skipped++

        val defaultHeaders = extractHeaders(topAttrs, onDroppedHeader)
        val epgSuggestions = parseEpgSuggestions(topAttrs)
        val channels = merge.build()
        return successOrNoChannels(channels, defaultHeaders, epgSuggestions, skipped, merge.truncated)
    }

    private fun parseExtinf(line: String, topAttrs: Map<String, String>): PendingExtinf {
        val colon = line.indexOf(':')
        val bodyStart = if (colon >= 0) colon + 1 else TAG_EXTINF.length
        val lastComma = lastCommaOutsideQuotes(line, bodyStart)
        val attrsEnd = if (lastComma >= 0) lastComma else line.length

        var i = bodyStart
        while (i < attrsEnd && line[i].isWhitespace()) i++
        while (i < attrsEnd && !line[i].isWhitespace() && line[i] != ',') i++
        val attrs = parseAttributes(line, i, attrsEnd)

        val rawTitle = if (lastComma >= 0) line.substring(lastComma + 1).trim() else ""
        val name = rawTitle.ifEmpty {
            effectiveAttr(attrs, topAttrs, ATTR_TVG_NAME)?.trim().orEmpty()
        }
        return PendingExtinf(name, attrs)
    }

    /** 引号外属性 `key=value`（大小写不敏感；值可带引号或无引号直至空白/逗号）。 */
    private fun parseAttributes(line: String, start: Int, endExclusive: Int): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = start
        while (i < endExclusive) {
            val c = line[i]
            if (!isAttrNameChar(c)) {
                i++
                continue
            }
            val nameStart = i
            while (i < endExclusive && isAttrNameChar(line[i])) i++
            val name = line.substring(nameStart, i).lowercase()
            while (i < endExclusive && line[i].isWhitespace()) i++
            if (i >= endExclusive || line[i] != '=') continue
            i++
            while (i < endExclusive && line[i].isWhitespace()) i++
            if (i >= endExclusive) {
                out[name] = ""
                break
            }
            if (line[i] == '"') {
                i++
                val valueStart = i
                while (i < endExclusive && line[i] != '"') i++
                out[name] = line.substring(valueStart, i)
                if (i < endExclusive && line[i] == '"') i++
            } else {
                val valueStart = i
                while (i < endExclusive && !line[i].isWhitespace() && line[i] != ',') i++
                out[name] = line.substring(valueStart, i)
            }
        }
        return out
    }

    private fun isAttrNameChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

    private fun lastCommaOutsideQuotes(line: String, start: Int): Int {
        var inQuotes = false
        var last = -1
        var i = start
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                inQuotes = !inQuotes
            } else if (c == ',' && !inQuotes) {
                last = i
            }
            i++
        }
        return last
    }

    private fun effectiveAttr(
        lineAttrs: Map<String, String>,
        topAttrs: Map<String, String>,
        key: String,
    ): String? = if (lineAttrs.containsKey(key)) lineAttrs[key] else topAttrs[key]

    private fun normalizeGroupTitle(raw: String?): String {
        val first = raw?.substringBefore(';')?.trim().orEmpty()
        return first.ifEmpty { UNGROUPED }
    }

    private fun parseCatchup(
        lineAttrs: Map<String, String>,
        topAttrs: Map<String, String>,
    ): CatchupInfo? {
        val modeRaw = effectiveAttr(lineAttrs, topAttrs, ATTR_CATCHUP)?.trim()?.lowercase()
        val source = effectiveAttr(lineAttrs, topAttrs, ATTR_CATCHUP_SOURCE)?.trim()?.ifEmpty { null }
        val days = (effectiveAttr(lineAttrs, topAttrs, ATTR_CATCHUP_DAYS)?.trim()?.toIntOrNull() ?: 0)
            .coerceIn(0, 30)
        return when (modeRaw) {
            "default" -> if (source != null) CatchupInfo(CatchupMode.DEFAULT, source, days) else null
            "append" -> if (source != null) CatchupInfo(CatchupMode.APPEND, source, days) else null
            "shift", "timeshift" -> CatchupInfo(CatchupMode.SHIFT, source, days)
            else -> null
        }
    }

    private fun extractHeaders(
        attrs: Map<String, String>,
        onDroppedHeader: (String, String) -> Unit,
    ): Map<String, String> {
        val accepted = LinkedHashMap<String, String>()
        for ((key, value) in attrs) {
            val headerName = headerNameForAttr(key) ?: continue
            // 已接受 canonical 头先出现者胜（与 sanitizeHeaders 重复键语义一致，静默跳过）
            if (accepted.keys.any { it.equals(headerName, ignoreCase = true) }) continue
            // 逐候选校验：首个非法候选丢弃并回调，后续同名别名仍可成为首个有效值
            val valid = HttpHeaderPlan.sanitizeHeaders(
                mapOf(headerName to value),
                onDropped = onDroppedHeader,
            )
            if (valid.isEmpty()) continue
            val entry = valid.entries.first()
            accepted[entry.key] = entry.value
        }
        if (accepted.isEmpty()) return emptyMap()
        // 最终统一 sanitize 以执行合并后的计数上限/优先级
        return HttpHeaderPlan.sanitizeHeaders(accepted, onDropped = onDroppedHeader)
    }

    /**
     * M3U `http-*` 行/顶层属性 → header 名：`http-user-agent`→`User-Agent`、
     * `http-referer(r)`→`Referer`；其它 `http-xxx-yyy` 转 `Xxx-Yyy`（交给
     * `HttpHeaderPlan.sanitizeHeaders` 校验/禁用/计数丢弃）。非 `http-*` 属性不是头。
     */
    private fun headerNameForAttr(attrKey: String): String? {
        if (!attrKey.startsWith("http-")) return null
        return when (attrKey) {
            ATTR_HTTP_UA -> "User-Agent"
            ATTR_HTTP_REFERER, ATTR_HTTP_REFERRER -> "Referer"
            else -> attrKey.substring("http-".length)
                .split('-')
                .joinToString("-") { part ->
                    if (part.isEmpty()) part else part.replaceFirstChar { it.uppercaseChar() }
                }
        }
    }

    private fun parseEpgSuggestions(topAttrs: Map<String, String>): List<String> {
        val out = LinkedHashSet<String>()
        for ((key, value) in topAttrs) {
            if (key != ATTR_X_TVG_URL && key != ATTR_URL_TVG) continue
            for (part in value.split(',')) {
                val url = part.trim()
                if (url.isNotEmpty() && LiveSourceValidator.validateEpgUrl(url)) out.add(url)
            }
        }
        return out.toList()
    }

    // ------------------------------------------------------------------ 线路 URL / label

    /**
     * 共享 `url$线路名` 解析（M3U/TXT/TVBox 共用）：
     * 最后 `$` 后非空且不含空白、`$` 前为合法 scheme URL 时拆出 label；否则整串按 URL 校验。
     */
    private fun parseLineSpec(rawInput: String): LineSpec? {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return null
        val dollar = raw.lastIndexOf('$')
        if (dollar > 0) {
            val label = raw.substring(dollar + 1)
            if (label.isNotEmpty() && label.none { it.isWhitespace() || Character.isSpaceChar(it) }) {
                val base = raw.substring(0, dollar)
                val normalized = LiveSourceValidator.validatePlaybackUrl(base)
                if (normalized != null) return LineSpec(normalized, label)
            }
        }
        val normalized = LiveSourceValidator.validatePlaybackUrl(raw) ?: return null
        return LineSpec(normalized, null)
    }

    // ------------------------------------------------------------------ TXT

    private fun parseTxtOutcome(text: String): LiveParseOutcome {
        val merge = MergeState()
        var skipped = 0
        var currentGroup: String? = null

        for (rawLine in text.split('\n')) {
            val line = rawLine.trimEnd('\r').trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            val comma = line.indexOf(',')
            if (comma >= 0) {
                val after = line.substring(comma + 1).trim()
                if (after.equals("#genre#", ignoreCase = true)) {
                    val group = line.substring(0, comma).trim()
                    currentGroup = group.ifEmpty { null }
                    continue
                }
            }
            if (comma <= 0) {
                skipped++
                continue
            }
            val name = line.substring(0, comma).trim()
            if (name.isEmpty()) {
                skipped++
                continue
            }
            val addressPart = line.substring(comma + 1).trim()
            if (addressPart.isEmpty()) {
                skipped++
                continue
            }
            val lines = ArrayList<LiveLine>()
            for (token in addressPart.split('#')) {
                val part = token.trim()
                if (part.isEmpty()) continue
                val spec = parseLineSpec(part) ?: continue
                lines.add(LiveLine(spec.url, spec.label))
            }
            if (lines.isEmpty()) {
                skipped++
                continue
            }
            merge.add(
                RawEntry(
                    name = name,
                    group = currentGroup ?: UNGROUPED,
                    tvgId = null,
                    number = null,
                    logoUrl = null,
                    catchup = null,
                    lines = lines,
                )
            )
        }

        val channels = merge.build()
        return successOrNoChannels(channels, emptyMap(), emptyList(), skipped, merge.truncated)
    }

    // ------------------------------------------------------------------ TVBox / FongMi JSON

    private fun parseJsonOutcome(text: String, depth: Int): LiveParseOutcome {
        // 转发深度仅 1 层：二次响应再以 '{' 开头一律不支持（spec §2.1 规则 2）
        if (depth > 0) return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)

        val root = try {
            MiniJsonParser(text).parse()
        } catch (e: JsonParseException) {
            return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
        }
        val rootObj = root as? JsonValue.Obj
            ?: return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
        val livesVal = rootObj["lives"] as? JsonValue.Arr
            ?: return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
        if (livesVal.items.isEmpty()) return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)

        val first = livesVal.items[0] as? JsonValue.Obj
            ?: return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)

        if (first.containsKey("type")) {
            return parseFongmiForward(first)
        }
        return parseTvBoxInline(livesVal)
    }

    private fun parseFongmiForward(first: JsonValue.Obj): LiveParseOutcome {
        val typeVal = first["type"]
        val url = (first["url"] as? JsonValue.Str)?.value?.trim().orEmpty()
        if (!isZeroJsonType(typeVal) || url.isEmpty()) {
            return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
        }
        if (!LiveSourceValidator.validateSourceUrl(url)) {
            return LiveParseOutcome.Error(LiveErrorCode.INVALID_URL)
        }
        val epgHint = (first["epg"] as? JsonValue.Str)?.value?.trim()?.ifEmpty { null }
            ?.takeIf { LiveSourceValidator.validateEpgUrl(it) }
        return LiveParseOutcome.NeedForward(url, epgHint)
    }

    private fun isZeroJsonType(value: JsonValue?): Boolean = when (value) {
        is JsonValue.Num -> value.raw.toDoubleOrNull() == 0.0
        is JsonValue.Str -> value.value.trim() == "0"
        else -> false
    }

    private fun parseTvBoxInline(lives: JsonValue.Arr): LiveParseOutcome {
        val merge = MergeState()
        var skipped = 0

        for (groupVal in lives.items) {
            val groupObj = groupVal as? JsonValue.Obj
                ?: return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
            val channelsArr = groupObj["channels"] as? JsonValue.Arr
                ?: return LiveParseOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
            val rawGroup = (groupObj["group"] as? JsonValue.Str)?.value?.trim().orEmpty()
            val group = rawGroup.ifEmpty { UNGROUPED }

            for (channelVal in channelsArr.items) {
                val channelObj = channelVal as? JsonValue.Obj
                if (channelObj == null) {
                    skipped++
                    continue
                }
                val name = (channelObj["name"] as? JsonValue.Str)?.value?.trim().orEmpty()
                if (name.isEmpty()) {
                    skipped++
                    continue
                }
                val urlsArr = channelObj["urls"] as? JsonValue.Arr
                val lines = ArrayList<LiveLine>()
                if (urlsArr != null) {
                    for (urlVal in urlsArr.items) {
                        val rawUrl = (urlVal as? JsonValue.Str)?.value?.trim() ?: continue
                        val spec = parseLineSpec(rawUrl) ?: continue
                        lines.add(LiveLine(spec.url, spec.label))
                    }
                }
                if (lines.isEmpty()) {
                    skipped++
                    continue
                }
                merge.add(
                    RawEntry(
                        name = name,
                        group = group,
                        tvgId = null,
                        number = null,
                        logoUrl = null,
                        catchup = null,
                        lines = lines,
                    )
                )
            }
        }

        val channels = merge.build()
        return successOrNoChannels(channels, emptyMap(), emptyList(), skipped, merge.truncated)
    }

    // ------------------------------------------------------------------ 轻量纯 Kotlin JSON 解析

    private sealed class JsonValue {
        class Obj(val values: LinkedHashMap<String, JsonValue>) : JsonValue() {
            operator fun get(key: String): JsonValue? = values[key]
            fun containsKey(key: String): Boolean = values.containsKey(key)
        }

        class Arr(val items: List<JsonValue>) : JsonValue()
        class Str(val value: String) : JsonValue()
        class Num(val raw: String) : JsonValue()
        class Bool(val value: Boolean) : JsonValue()
        object Null : JsonValue()
    }

    private class JsonParseException : Exception()

    private class MiniJsonParser(private val s: String) {
        private var i = 0

        fun parse(): JsonValue {
            skipWs()
            val value = parseValue(0)
            skipWs()
            if (i != s.length) throw JsonParseException()
            return value
        }

        private fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_JSON_DEPTH) throw JsonParseException()
            skipWs()
            if (i >= s.length) throw JsonParseException()
            return when (s[i]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonValue.Str(parseString())
                't' -> {
                    expectWord("true")
                    JsonValue.Bool(true)
                }
                'f' -> {
                    expectWord("false")
                    JsonValue.Bool(false)
                }
                'n' -> {
                    expectWord("null")
                    JsonValue.Null
                }
                else -> parseNumber()
            }
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            i++ // {
            val map = LinkedHashMap<String, JsonValue>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') throw JsonParseException()
                val key = parseString()
                skipWs()
                if (i >= s.length || s[i] != ':') throw JsonParseException()
                i++
                map[key] = parseValue(depth + 1)
                skipWs()
                if (i >= s.length) throw JsonParseException()
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return JsonValue.Obj(map)
                    }
                    else -> throw JsonParseException()
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            i++ // [
            val list = ArrayList<JsonValue>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return JsonValue.Arr(list)
            }
            while (true) {
                list.add(parseValue(depth + 1))
                skipWs()
                if (i >= s.length) throw JsonParseException()
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return JsonValue.Arr(list)
                    }
                    else -> throw JsonParseException()
                }
            }
        }

        private fun parseString(): String {
            if (i >= s.length || s[i] != '"') throw JsonParseException()
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= s.length) throw JsonParseException()
                        when (s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw JsonParseException()
                                var code = 0
                                for (k in 0 until 4) {
                                    val d = hexDigit(s[i + k])
                                    if (d < 0) throw JsonParseException()
                                    code = (code shl 4) or d
                                }
                                i += 4
                                sb.append(code.toChar())
                            }
                            else -> throw JsonParseException()
                        }
                    }
                    c.code < 0x20 -> throw JsonParseException()
                    else -> sb.append(c)
                }
            }
            throw JsonParseException()
        }

        private fun parseNumber(): JsonValue.Num {
            val start = i
            if (i < s.length && s[i] == '-') i++
            if (i >= s.length || s[i] !in '0'..'9') throw JsonParseException()
            if (s[i] == '0') {
                i++
                if (i < s.length && s[i] in '0'..'9') throw JsonParseException()
            } else {
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && s[i] == '.') {
                i++
                if (i >= s.length || s[i] !in '0'..'9') throw JsonParseException()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') throw JsonParseException()
                while (i < s.length && s[i] in '0'..'9') i++
            }
            return JsonValue.Num(s.substring(start, i))
        }

        private fun expectWord(word: String) {
            if (i + word.length > s.length || s.substring(i, i + word.length) != word) {
                throw JsonParseException()
            }
            i += word.length
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }
    }
}

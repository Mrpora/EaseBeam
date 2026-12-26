package io.easebeam.app.live.parse

import io.easebeam.app.live.model.CatchupInfo
import io.easebeam.app.live.model.CatchupMode
import io.easebeam.app.live.model.EpgProgram
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * 回看 URL 构造（spec §2.2 规则 12，M3U/Kodi/SIPTV 标准）：
 *
 * - DEFAULT：`CatchupInfo.source` 即完整模板，不拼 base；
 * - APPEND：`base` + 模板（按 `?`/`&` 规则拼接）；
 * - SHIFT（SIPTV）：无需 source，`base` + `?`/`&` + `utc={utc}&lutc={lutc}`；
 * - Kodi 占位符整 token 单次左→右替换（不递归、不重复替换）；不支持的形式原样保留；
 * - 输出必须通过 [LiveSourceValidator.validateCatchupUrl]（http/https/rtmp、host 非空且
 *   非 loopback、无 CR/LF/空白），否则返回 null。
 */
object CatchupUrlBuilder {

    fun build(
        baseUrl: String?,
        info: CatchupInfo,
        program: EpgProgram,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        onUnsupportedToken: ((String) -> Unit)? = null,
    ): String? {
        val raw = when (info.mode) {
            CatchupMode.DEFAULT -> {
                val source = info.source
                if (source.isNullOrBlank()) return null
                substitute(source, program, nowMs, timeZone, onUnsupportedToken)
            }

            CatchupMode.APPEND -> {
                val base = baseUrl
                val source = info.source
                if (base.isNullOrBlank() || source.isNullOrBlank()) return null
                appendTemplate(base, substitute(source, program, nowMs, timeZone, onUnsupportedToken))
            }

            CatchupMode.SHIFT -> {
                val base = baseUrl
                if (base.isNullOrBlank()) return null
                val template = substitute("utc={utc}&lutc={lutc}", program, nowMs, timeZone, onUnsupportedToken)
                appendTemplate(base, template)
            }
        }
        return LiveSourceValidator.validateCatchupUrl(raw)
    }

    private fun appendTemplate(base: String, template: String): String {
        val baseHasQuery = base.contains('?')
        return when {
            template.startsWith("?") ->
                if (baseHasQuery) base + "&" + template.substring(1) else base + template

            template.startsWith("&") ->
                if (baseHasQuery) base + template else base + "?" + template.substring(1)

            else ->
                base + (if (baseHasQuery) "&" else "?") + template
        }
    }

    /** 单次左→右扫描：整 token 替换（未知/不支持的原样拷贝并回调 [onUnsupportedToken]——
     *  spec §2.2 规则 12「原样保留并记脱敏调试日志」的 A1.4 挂账清账缝；回调收整 token
     *  原文，脱敏由调用方负责——builder 保持纯 JVM 零日志依赖）。 */
    private fun substitute(
        template: String,
        program: EpgProgram,
        nowMs: Long,
        timeZone: TimeZone,
        onUnsupportedToken: ((String) -> Unit)? = null,
    ): String {
        val startSec = program.startMs / 1000L
        val endSec = program.endMs / 1000L
        val nowSec = nowMs / 1000L
        val durationSec = (program.endMs - program.startMs) / 1000L
        // ${offset} = now - programStart 整秒差（毫秒差除数，负值夹止为 0）
        val offsetSec = ((nowMs - program.startMs) / 1000L).coerceAtLeast(0L)

        val out = StringBuilder(template.length + 16)
        var i = 0
        while (i < template.length) {
            val ch = template[i]
            val dollar = ch == '$' && i + 1 < template.length && template[i + 1] == '{'
            if (dollar || ch == '{') {
                val openBrace = if (dollar) i + 1 else i
                val close = template.indexOf('}', openBrace + 1)
                if (close < 0) {
                    out.append(template, i, template.length)
                    break
                }
                val token = template.substring(i, close + 1)
                val inner = template.substring(openBrace + 1, close)
                val replacement = resolveToken(
                    dollar = dollar,
                    inner = inner,
                    program = program,
                    nowMs = nowMs,
                    timeZone = timeZone,
                    startSec = startSec,
                    endSec = endSec,
                    nowSec = nowSec,
                    durationSec = durationSec,
                    offsetSec = offsetSec
                )
                if (replacement == null) onUnsupportedToken?.invoke(token)
                out.append(replacement ?: token)
                i = close + 1
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun resolveToken(
        dollar: Boolean,
        inner: String,
        program: EpgProgram,
        nowMs: Long,
        timeZone: TimeZone,
        startSec: Long,
        endSec: Long,
        nowSec: Long,
        durationSec: Long,
        offsetSec: Long
    ): String? {
        if (dollar) {
            return when {
                inner == "start" -> startSec.toString()
                inner == "end" -> endSec.toString()
                inner == "now" || inner == "timestamp" -> nowSec.toString()
                inner == "duration" -> durationSec.toString()
                inner == "offset" -> offsetSec.toString()
                inner.startsWith("start:") ->
                    formatLocal(program.startMs, inner.substring(6), timeZone)
                inner.startsWith("end:") ->
                    formatLocal(program.endMs, inner.substring(4), timeZone)
                inner.startsWith("now:") ->
                    formatLocal(nowMs, inner.substring(4), timeZone)
                inner.startsWith("timestamp:") ->
                    formatLocal(nowMs, inner.substring(10), timeZone)
                // ${offset:N}/${duration:N}/${utc} 等非支持形式原样保留
                else -> null
            }
        }

        return when {
            inner == "utc" -> startSec.toString()
            inner == "utcend" -> endSec.toString()
            inner == "lutc" -> nowSec.toString()
            inner == "duration" -> durationSec.toString()
            inner == "Y" -> formatLocal(program.startMs, "Y", timeZone)
            inner == "m" -> formatLocal(program.startMs, "m", timeZone)
            inner == "d" -> formatLocal(program.startMs, "d", timeZone)
            inner == "H" -> formatLocal(program.startMs, "H", timeZone)
            inner == "M" -> formatLocal(program.startMs, "M", timeZone)
            inner == "S" -> formatLocal(program.startMs, "S", timeZone)
            inner.startsWith("utc:") ->
                formatLocal(program.startMs, inner.substring(4), timeZone)
            inner.startsWith("utcend:") ->
                formatLocal(program.endMs, inner.substring(7), timeZone)
            inner.startsWith("lutc:") ->
                formatLocal(nowMs, inner.substring(5), timeZone)
            inner.startsWith("offset:") -> {
                val unit = parsePositiveUnit(inner.substring(7)) ?: return null
                (offsetSec / unit).toString()
            }
            inner.startsWith("duration:") -> {
                val unit = parsePositiveUnit(inner.substring(9)) ?: return null
                (durationSec / unit).toString()
            }
            // plain {offset}、{catchup-id} 及未知 token 原样保留
            else -> null
        }
    }

    /** N 为正整数（纯十进制数字且 > 0）；非法返回 null（调用方原样保留 token）。 */
    private fun parsePositiveUnit(text: String): Long? {
        if (text.isEmpty()) return null
        for (ch in text) {
            if (ch !in '0'..'9') return null
        }
        val value = text.toLongOrNull() ?: return null
        return if (value > 0L) value else null
    }

    /**
     * 本地时区分量格式化（与 locale 无关，ASCII 数字）：`Y`=4 位年，`m/d/H/M/S`=2 位；
     * 其它字符原样输出（对应 strftime 字面量）。
     */
    private fun formatLocal(ms: Long, pattern: String, timeZone: TimeZone): String {
        val cal = GregorianCalendar(timeZone, Locale.ROOT)
        cal.timeInMillis = ms
        val out = StringBuilder(pattern.length + 8)
        for (ch in pattern) {
            when (ch) {
                'Y' -> appendPadded(out, cal.get(Calendar.YEAR), 4)
                'm' -> appendPadded(out, cal.get(Calendar.MONTH) + 1, 2)
                'd' -> appendPadded(out, cal.get(Calendar.DAY_OF_MONTH), 2)
                'H' -> appendPadded(out, cal.get(Calendar.HOUR_OF_DAY), 2)
                'M' -> appendPadded(out, cal.get(Calendar.MINUTE), 2)
                'S' -> appendPadded(out, cal.get(Calendar.SECOND), 2)
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun appendPadded(out: StringBuilder, value: Int, minWidth: Int) {
        val text = value.toString()
        var pad = minWidth - text.length
        while (pad > 0) {
            out.append('0')
            pad--
        }
        out.append(text)
    }
}

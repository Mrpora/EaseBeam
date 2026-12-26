package io.easebeam.app.live.parse

import android.util.Log
import android.util.Xml
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveErrorCode
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.LinkedHashMap
import java.util.Locale
import java.util.SimpleTimeZone
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * EPG 解析稳定错误（spec §4.1/§5）：携带 [code]：
 * - [LiveErrorCode.DTD_FORBIDDEN]：文档含 DOCTYPE/DOCDECL（含外部实体声明）即整体拒绝；
 * - [LiveErrorCode.EPG_PARSE_FAILED]：XML 破损、元素深度超限、单属性超长、gzip 破损等；
 * - [LiveErrorCode.TOO_LARGE]：解压流式超限（gzip 路径，64MB）。
 */
class EpgError(val code: LiveErrorCode, detail: String? = null) :
    RuntimeException(if (detail != null) "${code.name}: $detail" else code.name)

/** EPG 解析结果（spec §5）：[programsByTvgId] 键为匹配归一化后的 `tvg-id`（trim+lowercase）。 */
data class EpgParseResult(
    val programsByTvgId: Map<String, List<EpgProgram>>,
    val partial: Boolean,
    val programCount: Int,
)

/**
 * XMLTV EPG 流式解析器（spec §4.1 XML 安全 / §5 EPG（MVP-B）/ §7.1 L-B-1）。
 *
 * **gzip 分工（钉死）**：生产路径 `LiveFetcher.fetchEpg` 已完成 gzip 嗅探/限长/解压，仓库把
 * **已解压体**交给本解析器并传 `gzip=false`（[gzip] 参数语义=「input 为原始压缩体、需由本
 * 解析器嗅探魔数并解压一次」；`false`=已解压体直读，绝不二次解压）。`gzip=true` 时魔数
 * `1f 8b` 命中才解压（只解压一次），解压流式计数超 [MAX_DECODED_BYTES] 即中止（`TOO_LARGE`，
 * 不将整包读入堆）；未命中魔数按明文 XML 处理。
 *
 * **解析规则（spec §5 逐条）**：
 * - XmlPullParser 流式解析（`android.util.Xml.newPullParser()`）；DOCTYPE/DOCDECL 一律
 *   拒绝：输入流经 [DtdSniffingInputStream] 字节级嗅探 `<!doctype`（大小写折叠、UTF-8
 *   直排与 UTF-16 交错形态皆覆盖；不依赖 XmlPullParser 实现是否上报 DOCDECL 事件——
 *   KXml `next()` 可能静默跳过 docdecl，事件分支仅兜底），命中即抛
 *   `EpgError(DTD_FORBIDDEN)`，绝不处理内部子集/外部实体；
 * - 元素深度 ≤ [MAX_DEPTH]（16）；单属性值长度 ≤ [MAX_ATTRIBUTE_LENGTH]（4096）——超限
 *   整体拒绝（`EPG_PARSE_FAILED`）；
 * - 仅保留 `<programme channel start stop>` 中 `channel`（trim+lowercase）命中
 *   [matchTvgIds]（同归一化）的节目；`stop` 缺失回退 `end` 属性；title/desc 取首个文本
 *   （trim）；start/stop 时间非法（不足 14 位数字/字段越界/结束早于开始）或无 title →
 *   丢弃该条（不算 partial）；
 * - 时间：前 14 位 `yyyyMMddHHmmss`；其后可选偏移 `±HHMM`/`±HH:MM`/`Z`（显式偏移优先，
 *   固定 rawOffset，无 DST）；无偏移按设备本地时区解释；
 * - 保留窗（按频道自身 catchupDays，键同归一化）：`[nowMs - max(days,1)天, nowMs + 24h]`
 *   （`endMs >= 下界 && startMs <= 上界` 保留；无 days 条目按 1 天——覆盖跨当前的长节目；
 *   days<=0 同样按 1 天；可回看性（days=0 不可回看）由播放链路另行判定，本类只管保留）；
 * - 裁剪顺序（spec §4.1 钉死）：①解析+匹配（含保留窗过滤）→ ②每频道按 startMs 升序
 *   ≤ [MAX_PER_CHANNEL]（2000，丢弃最早并标 partial）→ ③全局按 endMs 升序
 *   ≤ [MAX_TOTAL_PROGRAMS]（50,000，丢弃最早结束并标 partial；**不再回头重平衡每频道**）；
 * - 输出每频道列表按 startMs 升序（同刻按 endMs/title 稳定排序）。
 *
 * 线程模型：无共享状态，可在单一 IO 线程串行调用（spec §2.5）。
 */
object EpgParser {

    internal const val MAX_DEPTH = 16
    internal const val MAX_ATTRIBUTE_LENGTH = 4096
    internal const val MAX_TITLE_CHARS = 512
    internal const val MAX_DESC_CHARS = 4096
    internal const val MAX_PER_CHANNEL = 2000
    internal const val MAX_TOTAL_PROGRAMS = 50000

    /** 全局保留字符预算（A-6）：防大量长 desc 节目把 TV 进程堆打爆（约 16MB UTF-16）。 */
    internal const val MAX_TOTAL_EPG_CHARS = 8_000_000

    /** EPG 解压流式上限（spec §2.5/§5：解压后 ≤64MB，gzip 嗅探只解压一次）。 */
    internal const val MAX_DECODED_BYTES = 64L * 1024 * 1024

    /** 保留窗未来长度（spec §5：now+24h）。 */
    internal const val FUTURE_KEEP_MS = 24L * 60L * 60L * 1000L

    private const val TAG = "EpgParser"
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** brief 权威签名：`parse(input, gzip, matchTvgIds, nowMs, catchupDaysByTvgId)`。 */
    fun parse(
        input: ByteArray,
        gzip: Boolean,
        matchTvgIds: Set<String>,
        nowMs: Long,
        catchupDaysByTvgId: Map<String, Int>,
    ): EpgParseResult = parse(input, gzip, matchTvgIds, nowMs, catchupDaysByTvgId, MAX_DECODED_BYTES)

    /**
     * 内部测试接缝：注入解压流式上限（默认 [MAX_DECODED_BYTES]）以便用小体量 gzip 炸弹
     * 确定性覆盖 64MB 中止路径；生产恒走公共签名。
     */
    internal fun parse(
        input: ByteArray,
        gzip: Boolean,
        matchTvgIds: Set<String>,
        nowMs: Long,
        catchupDaysByTvgId: Map<String, Int>,
        maxDecodedBytes: Long,
        maxTotalChars: Int = MAX_TOTAL_EPG_CHARS,
    ): EpgParseResult = parse(
        input = ByteArrayInputStream(input),
        gzip = gzip,
        matchTvgIds = matchTvgIds,
        nowMs = nowMs,
        catchupDaysByTvgId = catchupDaysByTvgId,
        maxDecodedBytes = maxDecodedBytes,
        maxTotalChars = maxTotalChars,
    )

    /** 流式重载（A-6）：直接消费 InputStream（如网络响应流），避免双缓冲整包 ByteArray。 */
    fun parse(
        input: InputStream,
        gzip: Boolean,
        matchTvgIds: Set<String>,
        nowMs: Long,
        catchupDaysByTvgId: Map<String, Int>,
        maxDecodedBytes: Long = MAX_DECODED_BYTES,
        maxTotalChars: Int = MAX_TOTAL_EPG_CHARS,
    ): EpgParseResult {
        val matchSet = matchTvgIds
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
        val daysById = LinkedHashMap<String, Int>()
        for ((key, days) in catchupDaysByTvgId) {
            val norm = key.trim().lowercase(Locale.ROOT)
            if (norm.isNotEmpty()) daysById[norm] = days
        }

        val channelPrograms = LinkedHashMap<String, MutableList<EpgProgram>>()
        val budget = CharBudget(maxTotalChars)
        try {
            parseStream(openStream(input, gzip, maxDecodedBytes), matchSet, nowMs, daysById, channelPrograms, budget)
        } catch (e: EpgError) {
            throw e
        } catch (e: DecodedLimitExceededException) {
            throw EpgError(LiveErrorCode.TOO_LARGE, "decoded stream over $maxDecodedBytes bytes")
        } catch (e: DoctypeForbiddenException) {
            throw EpgError(LiveErrorCode.DTD_FORBIDDEN, "doctype/external entities are forbidden")
        } catch (e: XmlPullParserException) {
            Log.w(TAG, "epg parse failed (${e.javaClass.simpleName})")
            throw EpgError(LiveErrorCode.EPG_PARSE_FAILED, e.message?.take(120))
        } catch (e: IOException) {
            Log.w(TAG, "epg io failed (${e.javaClass.simpleName})")
            throw EpgError(LiveErrorCode.EPG_PARSE_FAILED, e.javaClass.simpleName)
        }
        return trimAndBuild(channelPrograms, budget.exceeded)
    }

    private class CharBudget(val maxChars: Int) {
        var usedChars: Long = 0L
        var exceeded: Boolean = false

        fun tryConsume(chars: Int): Boolean {
            if (exceeded || usedChars + chars > maxChars.toLong()) {
                exceeded = true
                return false
            }
            usedChars += chars
            return true
        }
    }

    // ---------------------------------------------------------------- 事件循环

    private enum class Phase { NONE, TITLE, DESC }

    /** `<programme>` 捕获态：Active=已匹配待收 title/desc；Skip=未匹配/时间非法，扫到配对闭标签为止。 */
    private sealed class Capture {
        class Active(
            val channelTvgId: String,
            val startMs: Long,
            val endMs: Long,
        ) : Capture() {
            var phase: Phase = Phase.NONE
            var title: String? = null
            val titleText: StringBuilder = StringBuilder()
            var desc: String? = null
            val descText: StringBuilder = StringBuilder()
        }

        object Skip : Capture()
    }

    private fun parseStream(
        stream: InputStream,
        matchSet: Set<String>,
        nowMs: Long,
        daysById: Map<String, Int>,
        out: MutableMap<String, MutableList<EpgProgram>>,
        budget: CharBudget,
    ) {
        val parser = Xml.newPullParser()
        // F-M1（B.1 复审，字节码实证 android-all 14）：`next()` 契约不上报 DOCDECL——KXml
        // next(false) 消费 docdecl 后永不上报且与 feature 取值无关。主拒面=DtdSniffingInputStream
        // （解析器读到 DOCTYPE 之前拦截）；下方 DOCDECL 事件分支仅为非契约实现兜底（防御性死代码）。
        try {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, true)
        } catch (_: XmlPullParserException) {
            // 个别实现不支持该 feature：无碍——DOCTYPE 拒绝由流嗅探主拒面承担。
        }
        parser.setInput(stream, null)

        var depth = 0
        var capture: Capture? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.DOCDECL -> throw EpgError(
                    LiveErrorCode.DTD_FORBIDDEN,
                    "doctype/external entities are forbidden",
                )
                XmlPullParser.START_TAG -> {
                    depth++
                    if (depth > MAX_DEPTH) {
                        throw EpgError(LiveErrorCode.EPG_PARSE_FAILED, "element depth over $MAX_DEPTH")
                    }
                    checkAttributes(parser)
                    val name = parser.name
                    val cap = capture
                    when {
                        cap == null && name == "programme" -> capture = beginProgramme(parser, matchSet)
                        cap is Capture.Active -> cap.phase = when (name) {
                            "title" -> if (cap.title == null) Phase.TITLE else Phase.NONE
                            "desc" -> if (cap.desc == null) Phase.DESC else Phase.NONE
                            else -> Phase.NONE
                        }
                        else -> {}
                    }
                }
                XmlPullParser.TEXT -> {
                    val cap = capture
                    if (cap is Capture.Active) {
                        when (cap.phase) {
                            Phase.TITLE -> appendCapped(cap.titleText, parser.text, MAX_TITLE_CHARS)
                            Phase.DESC -> appendCapped(cap.descText, parser.text, MAX_DESC_CHARS)
                            Phase.NONE -> {}
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    depth--
                    val name = parser.name
                    val cap = capture
                    when {
                        cap is Capture.Active && name == "programme" -> {
                            finalizeProgramme(cap, nowMs, daysById, out, budget)
                            capture = null
                        }
                        cap is Capture.Active && name == "title" && cap.phase == Phase.TITLE -> {
                            if (cap.title == null) cap.title = cap.titleText.toString().trim()
                            cap.phase = Phase.NONE
                        }
                        cap is Capture.Active && name == "desc" && cap.phase == Phase.DESC -> {
                            if (cap.desc == null) cap.desc = cap.descText.toString().trim()
                            cap.phase = Phase.NONE
                        }
                        cap is Capture.Skip && name == "programme" -> capture = null
                        else -> {}
                    }
                }
                else -> {}
            }
            event = parser.next()
        }
    }

    private fun appendCapped(sb: StringBuilder, text: String?, maxLen: Int) {
        if (text.isNullOrEmpty()) return
        val remaining = maxLen - sb.length
        if (remaining <= 0) return
        if (text.length <= remaining) {
            sb.append(text)
        } else {
            var end = remaining
            if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
                end--
            }
            if (end > 0) sb.append(text, 0, end)
        }
    }

    private fun checkAttributes(parser: XmlPullParser) {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeValue(i).length > MAX_ATTRIBUTE_LENGTH) {
                throw EpgError(
                    LiveErrorCode.EPG_PARSE_FAILED,
                    "attribute '${parser.getAttributeName(i).take(32)}' over $MAX_ATTRIBUTE_LENGTH chars",
                )
            }
        }
    }

    /** 读 `<programme>` 三属性；未匹配/时间非法 → Skip（消费到配对闭标签）。 */
    private fun beginProgramme(parser: XmlPullParser, matchSet: Set<String>): Capture {
        val channel = attr(parser, "channel") ?: return Capture.Skip
        val norm = channel.trim().lowercase(Locale.ROOT)
        if (norm.isEmpty() || norm !in matchSet) return Capture.Skip
        val startMs = parseXmltvTime(attr(parser, "start")) ?: return Capture.Skip
        val stopRaw = attr(parser, "stop") ?: attr(parser, "end")
        val endMs = parseXmltvTime(stopRaw) ?: return Capture.Skip
        return Capture.Active(norm, startMs, endMs)
    }

    private fun attr(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == name) return parser.getAttributeValue(i)
        }
        return null
    }

    private fun finalizeProgramme(
        cap: Capture.Active,
        nowMs: Long,
        daysById: Map<String, Int>,
        out: MutableMap<String, MutableList<EpgProgram>>,
        budget: CharBudget,
    ) {
        val title = cap.title ?: cap.titleText.toString().trim()
        if (title.isEmpty()) return
        if (cap.endMs <= cap.startMs) return
        val days = (daysById[cap.channelTvgId] ?: 0).coerceAtLeast(0)
        val lowerBound = nowMs - maxOf(days, 1) * DAY_MS
        val upperBound = nowMs + FUTURE_KEEP_MS
        if (cap.endMs < lowerBound || cap.startMs > upperBound) return
        val desc = cap.desc?.takeIf { it.isNotEmpty() }
        val entryChars = cap.channelTvgId.length + title.length + (desc?.length ?: 0)
        if (!budget.tryConsume(entryChars)) return
        val program = EpgProgram(
            channelTvgId = cap.channelTvgId,
            startMs = cap.startMs,
            endMs = cap.endMs,
            title = title,
            desc = desc,
        )
        out.getOrPut(cap.channelTvgId) { ArrayList() }.add(program)
    }

    // ---------------------------------------------------------------- 时间解析

    /** `±HHMM` / `±HH:MM` 显式偏移（XMLTV 规范形态，空格分隔已被上层 trim）。 */
    private val OFFSET = Regex("^([+-])(\\d{2}):?(\\d{2})$")

    /**
     * XMLTV 时间 → epoch 毫秒：前 14 位 `yyyyMMddHHmmss`；偏移 `±HHMM`/`±HH:MM`/`Z`
     * 显式优先（固定 rawOffset，无 DST）；无偏移按设备本地时区。非法返回 null。
     */
    private fun parseXmltvTime(raw: String?): Long? {
        if (raw == null) return null
        val s = raw.trim()
        if (s.length < 14) return null
        for (i in 0 until 14) {
            if (s[i] !in '0'..'9') return null
        }
        val year = s.substring(0, 4).toInt()
        val month = s.substring(4, 6).toInt()
        val day = s.substring(6, 8).toInt()
        val hour = s.substring(8, 10).toInt()
        val minute = s.substring(10, 12).toInt()
        val second = s.substring(12, 14).toInt()
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return null

        val rest = s.substring(14).trim()
        val zone: TimeZone = when {
            rest.isEmpty() -> TimeZone.getDefault()
            rest == "Z" || rest.equals("UTC", ignoreCase = true) || rest.equals("GMT", ignoreCase = true) ->
                SimpleTimeZone(0, "xmltv-utc")
            else -> {
                val m = OFFSET.matchEntire(rest) ?: return null
                val sign = if (m.groupValues[1] == "-") -1 else 1
                val hh = m.groupValues[2].toInt()
                val mm = m.groupValues[3].toInt()
                if (hh > 23 || mm > 59) return null
                SimpleTimeZone(sign * (hh * 3600 + mm * 60) * 1000, "xmltv-off")
            }
        }
        val cal = GregorianCalendar(zone).apply {
            isLenient = false
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return try {
            cal.timeInMillis
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    // ---------------------------------------------------------------- 裁剪与装配（顺序钉死）

    private fun trimAndBuild(
        channelPrograms: LinkedHashMap<String, MutableList<EpgProgram>>,
        budgetExceeded: Boolean,
    ): EpgParseResult {
        var partial = budgetExceeded

        // ② 每频道 ≤2000：按 startMs 升序丢最早（同刻按 endMs/title 稳定）。
        val programOrder = compareBy({ p: EpgProgram -> p.startMs }, { p: EpgProgram -> p.endMs }, { p: EpgProgram -> p.title })
        for (list in channelPrograms.values) {
            if (list.size > MAX_PER_CHANNEL) {
                list.sortWith(programOrder)
                list.subList(0, list.size - MAX_PER_CHANNEL).clear()
                partial = true
            }
        }

        // ③ 全局 ≤50000：按 endMs 升序丢最早结束；不再回头重平衡每频道。
        val total = channelPrograms.values.sumOf { it.size }
        val kept: Map<String, MutableList<EpgProgram>> = if (total > MAX_TOTAL_PROGRAMS) {
            partial = true
            val drop = total - MAX_TOTAL_PROGRAMS
            val all = ArrayList<EpgProgram>(total)
            for (list in channelPrograms.values) all.addAll(list)
            all.sortWith(
                compareBy(
                    { p: EpgProgram -> p.endMs },
                    { p: EpgProgram -> p.startMs },
                    { p: EpgProgram -> p.channelTvgId },
                    { p: EpgProgram -> p.title },
                ),
            )
            val keptById = LinkedHashMap<String, MutableList<EpgProgram>>()
            for (i in drop until all.size) {
                val p = all[i]
                keptById.getOrPut(p.channelTvgId) { ArrayList(MAX_PER_CHANNEL) }.add(p)
            }
            keptById
        } else {
            channelPrograms
        }

        // 装配：每频道 startMs 升序（仅非空频道）。
        var count = 0
        val result = LinkedHashMap<String, List<EpgProgram>>(kept.size)
        for ((id, list) in kept) {
            if (list.isEmpty()) continue
            list.sortWith(programOrder)
            result[id] = list
            count += list.size
        }
        return EpgParseResult(programsByTvgId = result, partial = partial, programCount = count)
    }

    // ---------------------------------------------------------------- 流与限长

    /**
     * 打开输入流：`gzip=true` 时嗅探魔数 `1f 8b`（只解压一次）；**解压后的流**再经限长计数
     * （`Limit(GZIP(x))`，超限即中止，不整包入堆）——限长必须包在解压输出侧，若包在压缩侧
     * 计到的是压缩字节数。所有路径外层再包 [DtdSniffingInputStream] 做 DOCTYPE 拒绝
     * （不依赖具体 XmlPullParser 实现是否上报 DOCDECL 事件）。
     */
    private fun openStream(input: InputStream, gzip: Boolean, maxDecodedBytes: Long): InputStream {
        val buffered = BufferedInputStream(input)
        if (!gzip) return DtdSniffingInputStream(buffered)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1F && second == 0x8B) {
            DtdSniffingInputStream(LimitedDecodedStream(GZIPInputStream(buffered), maxDecodedBytes))
        } else {
            DtdSniffingInputStream(buffered)
        }
    }

    /** 解压后字节计数（gzip=true 路径专用）；超限抛 [DecodedLimitExceededException]。 */
    private class LimitedDecodedStream(
        source: java.io.InputStream,
        private val limit: Long,
    ) : FilterInputStream(source) {
        private var count = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                count++
                checkLimit()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = super.read(b, off, len)
            if (n > 0) {
                count += n
                checkLimit()
            }
            return n
        }

        private fun checkLimit() {
            if (count > limit) throw DecodedLimitExceededException()
        }
    }

    private class DecodedLimitExceededException : IOException()

    /**
     * DOCTYPE 嗅探流（spec §4.1「DOCTYPE/外部实体禁用」的实现机制）：对**流经的每个字节**
     * 做滑动窗口模式检查，命中即抛 [DoctypeForbiddenException]（由 [parse] 统一映射为
     * `EpgError(DTD_FORBIDDEN)`）。不依赖具体 XmlPullParser 是否上报 DOCDECL 事件
     * （KXml `next()` 在 `FEATURE_PROCESS_DOCDECL` 各取值下均可能静默跳过 docdecl，
     * 事件分支仅作兜底）。
     *
     * 匹配形态（大小写折叠，模式=`<!doctype` 9 字节）：
     * - 单字节序列（UTF-8/单字节编码直排）；
     * - UTF-16LE/BE 交错形式（ASCII 字符间夹 0x00，2k±1 布局双奇偶校验）。
     *
     * 已知取舍（保守方向）：模式命中不区分是否处于 CDATA/注释/属性值内——含
     * `<!DOCTYPE` 字面量的极端内容会被一并拒绝；对 EPG 场景可忽略并符合「DOCTYPE 禁用」
     * 的安全方向。快速路径：仅当流经字节可能是模式收尾字符（`e`/`0x00`）才做全窗比对，
     * 稳态开销≈每字节一次比较。
     */
    private class DtdSniffingInputStream(
        source: java.io.InputStream,
    ) : FilterInputStream(source) {

        private val window = ByteArray(WINDOW)
        private var count = 0

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) feed(b)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = super.read(b, off, len)
            for (i in 0 until n) feed(b[off + i].toInt() and 0xFF)
            return n
        }

        private fun feed(byte: Int) {
            window[count % WINDOW] = byte.toByte()
            count++
            when {
                byte == FOLD_LAST_UPPER || byte == FOLD_LAST_LOWER -> {
                    if (count >= PLAIN.size) matchPlain()
                    if (count >= PLAIN.size * 2) matchInterleaved(parity = 0)
                }
                byte == 0x00 -> if (count >= PLAIN.size * 2) matchInterleaved(parity = 1)
            }
        }

        /** 窗口末 9 字节（ASCII 折叠后）与折叠模式逐一比对（窗口最新字节=模式末字符）。 */
        private fun matchPlain() {
            for (k in PLAIN.indices) {
                if (fold(window[(count - 1 - k).mod(WINDOW)]) != PLAIN[PLAIN.size - 1 - k]) return
            }
            throw DoctypeForbiddenException()
        }

        /**
         * 窗口末 18 字节（ASCII 折叠后）与「模式字节夹 0x00」比对：
         * - parity=0（UTF-16BE）：`[0x00, b0, ..., 0x00, b8]`（最新字节=b8）；
         * - parity=1（UTF-16LE）：`[b0, 0x00, ..., b8, 0x00]`（最新字节=0x00）。
         */
        private fun matchInterleaved(parity: Int) {
            for (k in PLAIN.indices) {
                val bytePos = (count - 1 - 2 * k - parity).mod(WINDOW)
                val zeroPos = (count - (if (parity == 0) 2 else 1) - 2 * k).mod(WINDOW)
                if (fold(window[bytePos]) != PLAIN[PLAIN.size - 1 - k] || window[zeroPos] != 0.toByte()) {
                    return
                }
            }
            throw DoctypeForbiddenException()
        }

        private fun fold(b: Byte): Byte = if (b in 'A'.code..'Z'.code) (b.toInt() + 32).toByte() else b

        companion object {
            private const val WINDOW = 20
            private const val FOLD_LAST_UPPER = 'E'.code
            private const val FOLD_LAST_LOWER = 'e'.code

            /** `<!doctype` 折叠形态（索引 8 = 最后流经字节）。 */
            private val PLAIN = ByteArray(9) { i ->
                val c = "<!DOCTYPE"[i]
                if (c in 'A'..'Z') (c.code + 32).toByte() else c.code.toByte()
            }
        }
    }

    private class DoctypeForbiddenException : IOException()
}

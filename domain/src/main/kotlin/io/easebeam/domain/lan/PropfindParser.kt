package io.easebeam.domain.lan

import java.io.StringReader
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.text.Charsets.UTF_8
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

/**
 * WebDAV PROPFIND multistatus 解析（spec §3.1 浏览条目模型 / §5 不可信 XML 护栏；M2-W2 Task 5）。
 *
 * 护栏（spec §5「不可信服务器响应」，沿 M1 [io.easebeam.domain.upnp.Soap] 经验）：
 * - **禁 DOCTYPE**：解析前大小写无关预检，命中即抛 [IllegalArgumentException]
 *   （护栏在解析器之外，不依赖 kxml2 对 DOCDECL 实体展开的行为——billion-laughs 防线）；
 * - **条目数上限 10000**：第 10001 个 response 元素即抛 [IllegalStateException]
 *   （计数在字段校验之前，畸形条目不能绕过上限；上限由本层执行——**单响应 2MB 字节
 *   上限由调用方执行**，本解析器不感知输入长度）；
 * - **前缀无关**：只匹配冒号后的局部名（`<D:href>`/`<d:href>`/`<href>` 同样解析），
 *   不校验命名空间 URI，也不要求前缀已声明。
 *
 * 行为要点：
 * - 每块 response 取 href/resourcetype/getcontentlength/getlastmodified/displayname 的
 *   首个出现（propstat/prop 嵌套层次不敏感，多 propstat 取首个——206 部分状态不回读）；
 * - isDir = resourcetype 下出现 collection 子元素（WebDAV 规范中 collection 仅出现于此，
 *   response 内任意深度出现即判目录）；size = getcontentlength 整数（缺失/非法置 0）；
 *   mtimeMs = getlastmodified 按 RFC 1123（`EEE, dd MMM yyyy HH:mm:ss zzz`，美式 locale，
 *   非宽泛模式）解析，失败置 0；
 * - path = href 剥离 `scheme://host` 后百分号解码、去 selfHref 前缀，再经
 *   [LanPaths.normalize]（'..' 段折叠——spec §5 路径规范化防穿越的客户端侧）；
 *   结果恒为服务器相对路径（无前导 '/'，selfHref 带不带尾斜杠结果一致——前缀按字符
 *   比对，selfHref 不带尾斜杠时同名前缀兄弟目录如 /media2 存在被误判界内的理论边
 *   ——RFC 4918 服务器不应越界返回，接受此限）；
 * - name = href 末段解码（目录 href 常以 '/' 结尾，取末段前先去尾斜杠），空则回退
 *   displayname，仍空视为畸形跳过；
 * - selfHref 自身对应的目录条目不进列表；selfHref 前缀不匹配的条目（其它目录的
 *   越界条目）跳过；
 * - 畸形条目（缺 href/缺名）跳过不失败；单条 href 的畸形 % 转义抛中文
 *   [IllegalArgumentException]（不静默，沿 W1 台账 L87/L89 可诊断性口径）；
 *   整篇结构畸形/截断同样包装为中文 [IllegalArgumentException]。
 *
 * 已知边界：href 与 selfHref 均按 [URLDecoder] 解码（'+' 解码为空格——与 [LanUri]
 * 同款惯例；服务端按 RFC 3986 编码时 '%2B' 不受影响，字面 '+' 文件名属已知牺牲）。
 */
object PropfindParser {

    /** 条目数上限（spec §5：条目数上限 10000——不可信服务器响应护栏）。 */
    private const val MAX_ENTRIES = 10000

    /**
     * 解析 PROPFIND multistatus。
     *
     * @param xml multistatus XML 原文（2MB 截断由调用方负责，见类 KDoc）
     * @param selfHref 请求目录的完整 href（路径形态或绝对 URL 形态均可——比较前同款解码）
     */
    fun parse(xml: String, selfHref: String): List<LanEntry> {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw IllegalArgumentException(
                "PROPFIND 响应含 DOCTYPE，拒绝解析（不可信 XML 护栏：禁 DTD，防实体展开）",
            )
        }
        val selfPath = decodeHref(selfHref)
        val entries = ArrayList<LanEntry>()
        try {
            val parser = newPullParser(xml)
            var inResponse = false
            var responseDepth = -1
            var href: String? = null
            var displayname: String? = null
            var contentLength: String? = null
            var lastModified: String? = null
            var isDir = false
            var seen = 0
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> {
                        // 未闭合元素下的 END_DOCUMENT = 报文被截断（kxml2 对此静默返回而非报错，
                        // 须显式判 depth；调用方 2MB 截断失误同样在此暴露）
                        if (parser.depth > 0 || inResponse) {
                            throw IllegalArgumentException("PROPFIND 响应 XML 畸形/被截断，无法解析")
                        }
                        break
                    }
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (name == "response") {
                            seen++
                            if (seen > MAX_ENTRIES) {
                                throw IllegalStateException(
                                    "PROPFIND 响应条目数超上限（>10000），拒绝解析（不可信 XML 护栏）",
                                )
                            }
                            if (!inResponse) {
                                inResponse = true
                                responseDepth = parser.depth
                                href = null
                                displayname = null
                                contentLength = null
                                lastModified = null
                                isDir = false
                            }
                            // 嵌套 response（畸形报文）：只计数，不打断外层条目
                        } else if (inResponse) {
                            when (name) {
                                "href" -> if (href == null) href = captureText(parser)
                                "displayname" -> if (displayname == null) displayname = captureText(parser)
                                "getcontentlength" -> if (contentLength == null) contentLength = captureText(parser)
                                "getlastmodified" -> if (lastModified == null) lastModified = captureText(parser)
                                "collection" -> isDir = true
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (inResponse && name == "response" && parser.depth == responseDepth) {
                            inResponse = false
                            buildEntry(href, displayname, contentLength, lastModified, isDir, selfPath)
                                ?.let { entries.add(it) }
                        }
                    }
                }
            }
        } catch (e: XmlPullParserException) {
            // 整体结构畸形/截断：包装为中文可诊断异常（畸形"条目"才逐条跳过，整篇破碎不可跳过）
            throw IllegalArgumentException("PROPFIND 响应 XML 畸形/被截断，无法解析", e)
        }
        return entries
    }

    /** 由 response 块字段组装条目；畸形/越界/self 本体返回 null（跳过）。 */
    private fun buildEntry(
        href: String?,
        displayname: String?,
        contentLength: String?,
        lastModified: String?,
        isDir: Boolean,
        selfPath: String,
    ): LanEntry? {
        val rawHref = href?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val decoded = decodeHref(rawHref)
        if (!decoded.startsWith(selfPath)) return null
        // 去前导 '/' 再规范化：selfHref 尾斜杠有无不影响结果，path 恒为相对路径
        val relative = decoded.removePrefix(selfPath).trimStart('/')
        if (relative.isEmpty()) return null // selfHref 自身的目录条目，不进列表
        var name = decoded.trimEnd('/').substringAfterLast('/')
        if (name.isEmpty()) name = displayname?.trim().orEmpty()
        if (name.isEmpty()) return null
        val size = (contentLength?.trim()?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
        return LanEntry(name, LanPaths.normalize(relative), isDir, size, parseHttpDate(lastModified))
    }

    /** 剥离绝对 URL 形态 href 的 scheme://host 部分（部分服务器返回绝对 URL），路径形态原样。 */
    private fun stripUrlOrigin(href: String): String {
        val schemeEnd = href.indexOf("://")
        if (schemeEnd < 0) return href
        val pathStart = href.indexOf('/', schemeEnd + 3)
        return if (pathStart < 0) "" else href.substring(pathStart)
    }

    /** href 解码：畸形 % 转义的 JDK 裸 IAE 包装为中文人话，原文片段保留（W1 台账 L89 同款）。 */
    private fun decodeHref(raw: String): String =
        try {
            URLDecoder.decode(stripUrlOrigin(raw), "UTF-8")
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("PROPFIND href 解码失败（畸形 % 转义?）: $raw", e)
        }

    /** RFC 1123（HTTP-date）解析；缺失/空/失败一律 0（mtime 缺失只影响排序展示，不影响播放）。 */
    private fun parseHttpDate(raw: String?): Long {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return 0L
        return try {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            fmt.isLenient = false
            fmt.parse(s)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * 拼接 leaf 元素的 TEXT 事件直到其闭合标签并 trim（沿 Soap.kt 惯例：
     * pretty-printed 报文的元素内空白与转义实体都由 TEXT 事件到达）。
     */
    private fun captureText(parser: XmlPullParser): String {
        if (parser.isEmptyElementTag) return ""
        val depth = parser.depth
        val out = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.TEXT -> out.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.depth == depth) return out.toString().trim()
                XmlPullParser.END_DOCUMENT -> return out.toString()
            }
        }
    }

    /** 关闭命名空间处理时 name 是原始限定名，局部名 = 最后一段（前缀无关）。 */
    private fun newPullParser(xml: String): XmlPullParser {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        return parser
    }
}

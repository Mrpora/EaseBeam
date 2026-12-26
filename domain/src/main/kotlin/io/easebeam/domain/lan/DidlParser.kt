package io.easebeam.domain.lan

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

/**
 * DIDL-Lite 元数据解析（spec §3.4 DLNA 浏览链路 / §5 不可信 XML 护栏；M2-W2 Task 5）。
 *
 * SOAP Browse 响应 `<Result>` 内的 DIDL-Lite 由调用方（DlnaBrowser）经转义还原后
 * 传入本对象——本对象只处理裸 DIDL 文本，不感知 SOAP 信封。
 *
 * 护栏（spec §5「不可信服务器响应」，沿 M1 [io.easebeam.domain.upnp.Soap] 经验）：
 * - **禁 DOCTYPE**：解析前大小写无关预检，命中即抛 [IllegalArgumentException]；
 * - **条目数上限 10000**：第 10001 个 container/item 元素（含嵌套畸形元素）即抛
 *   [IllegalStateException]（计数在分类过滤之前，非 video 条目不能绕过上限；
 *   2MB 字节上限由调用方执行，本解析器不感知输入长度）；
 * - **前缀无关**：只匹配冒号后的局部名，不校验命名空间 URI（`dc:`/`upnp:` 前缀
 *   未声明也能解析）。
 *
 * 抽取规则（spec §3.1 浏览条目模型；Browse DirectChildren 语义）：
 * - `container`（`upnp:class` 文本以 `object.container` 开头）→ LanEntry(isDir=true)，
 *   path = 其 `id` 属性（DLNA 浏览按 objectId 逐层 Browse，path 即 objectId——§3.1）；
 * - `item`（`upnp:class` 以 `object.item.videoItem` 开头，含 `videoItem.*` 子类）→
 *   LanEntry(isDir=false)，path = id；首个 `res` 元素文本 → [DidlResult.resUrls]（key=id，
 *   播放走 res URL 直连——D-M2-3；后续 res 为备用流，不覆盖首个）；
 * - 非 video 的 item（audioItem/imageItem/泛型 `object.item` 等）跳过；畸形对象
 *   （缺 id 属性或缺/空 dc:title 的 container、videoItem）跳过不失败；
 * - 条目对任意深度匹配（部分 sender 把 container/item 包在 `desc` 厂商元数据内，
 *   规范外但可容忍）；size/mtimeMs DIDL 不提供，恒 0。
 */
object DidlParser {

    /** 条目数上限（spec §5：条目数上限 10000——不可信服务器响应护栏）。 */
    private const val MAX_ENTRIES = 10000

    /** 解析结果：entries=可浏览条目；resUrls=key=objectId → 首个 res 的 URI 文本。 */
    data class DidlResult(val entries: List<LanEntry>, val resUrls: Map<String, String>)

    /** 解析 DIDL-Lite 原文。 */
    fun parse(xml: String): DidlResult {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw IllegalArgumentException(
                "DIDL-Lite 含 DOCTYPE，拒绝解析（不可信 XML 护栏：禁 DTD，防实体展开）",
            )
        }
        val entries = ArrayList<LanEntry>()
        val resUrls = LinkedHashMap<String, String>()
        try {
            val parser = newPullParser(xml)
            var objectCount = 0
            var inObject = false
            var objDepth = -1
            var objKind = ""
            var id: String? = null
            var upnpClass: String? = null
            var title: String? = null
            var firstRes: String? = null
            var albumArt: String? = null
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> {
                        // 未闭合元素下的 END_DOCUMENT = 报文被截断（kxml2 对此静默返回而非报错，
                        // 须显式判 depth；调用方 2MB 截断失误同样在此暴露）
                        if (parser.depth > 0 || inObject) {
                            throw IllegalArgumentException("DIDL-Lite XML 畸形/被截断，无法解析")
                        }
                        break
                    }
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (name == "container" || name == "item") {
                            objectCount++
                            if (objectCount > MAX_ENTRIES) {
                                throw IllegalStateException(
                                    "DIDL-Lite 条目数超上限（>10000），拒绝解析（不可信 XML 护栏）",
                                )
                            }
                            if (!inObject) {
                                inObject = true
                                objDepth = parser.depth
                                objKind = name
                                id = attrValue(parser, "id")
                                upnpClass = null
                                title = null
                                firstRes = null
                                albumArt = null
                            }
                            // 嵌套 container/item（畸形报文）：计数但只采集最外层对象
                        } else if (inObject && parser.depth == objDepth + 1) {
                            // 字段仅采对象元素的直接子级（T5 R1 M-2）：真实 DIDL 的
                            // class/title/res 恒为直接子级，约束后 desc 包裹容错保持
                            //（desc 内对象的字段恰在 objDepth+1），更深层级的报文垃圾
                            // 不再污染外层对象状态
                            when {
                                name == "class" -> if (upnpClass == null) upnpClass = captureText(parser)
                                name == "title" -> if (title == null) title = captureText(parser)
                                name == "res" -> if (firstRes == null) firstRes = captureText(parser)
                                // W5 T4：upnp:albumArtURI（大小写宽容——部分服务器写 albumArtUri）
                                name.lowercase() == "albumarturi" ->
                                    if (albumArt == null) albumArt = captureText(parser)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (inObject) {
                            val name = parser.name?.substringAfterLast(':') ?: continue
                            if (name == objKind && parser.depth == objDepth) {
                                inObject = false
                                collect(id, upnpClass, title, firstRes, albumArt, objKind, entries, resUrls)
                            }
                        }
                    }
                }
            }
        } catch (e: XmlPullParserException) {
            // 整体结构畸形/截断：包装为中文可诊断异常（畸形"对象"才逐条跳过）
            throw IllegalArgumentException("DIDL-Lite XML 畸形/被截断，无法解析", e)
        }
        return DidlResult(entries, resUrls)
    }

    /** 按 upnp:class 分类一个对象；非 video/畸形（缺 id、缺 title）静默丢弃。 */
    private fun collect(
        id: String?,
        upnpClass: String?,
        title: String?,
        firstRes: String?,
        albumArt: String?,
        kind: String,
        entries: ArrayList<LanEntry>,
        resUrls: LinkedHashMap<String, String>,
    ) {
        val objId = id?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val name = title?.trim().orEmpty()
        if (name.isEmpty()) return
        val cls = upnpClass?.trim().orEmpty()
        when {
            kind == "container" && cls.startsWith("object.container") ->
                entries.add(LanEntry(name, objId, isDir = true, size = 0L, mtimeMs = 0L))
            kind == "item" && cls.startsWith("object.item.videoItem") -> {
                // W5 T4：albumArtURI 随条目落行模型（LanEntry.albumArtUri）——缩略图
                // 先查后抓通路（命中即不触发首帧抓取）的字段来源
                entries.add(LanEntry(
                    name, objId, isDir = false, size = 0L, mtimeMs = 0L,
                    albumArtUri = albumArt?.trim().orEmpty(),
                ))
                val res = firstRes?.trim().orEmpty()
                if (res.isNotEmpty()) resUrls[objId] = res
            }
            // audioItem/imageItem/泛型 object.item/未知 class：跳过（spec §3.1 只浏览视频树）
        }
    }

    /** 属性按局部名匹配（关闭命名空间处理时属性名可能带前缀）。 */
    private fun attrValue(parser: XmlPullParser, local: String): String? {
        for (i in 0 until parser.attributeCount) {
            val attrName = parser.getAttributeName(i) ?: continue
            if (attrName.substringAfterLast(':') == local) return parser.getAttributeValue(i)
        }
        return null
    }

    /** 拼接 leaf 元素的 TEXT 事件直到其闭合标签并 trim（沿 Soap.kt 惯例）。 */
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

    private fun newPullParser(xml: String): XmlPullParser {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        return parser
    }
}

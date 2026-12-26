package io.easebeam.domain.upnp

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

// ---------------------------------------------------------------- SOAP 1.1 协议命名空间标识符
//
// XML namespace 是协议中的字符串标识符：UPnP/UDA 强制响应 envelope 按 SOAP 1.1 规范 ns
// 声明，严格 SOAP 栈（发送端）会校验——协议正确性优先（控制者裁决 2026-11-20）。
// 它们不是网络端点：代码从不解析、连接或访问这些主机；零外联规则（spec §6 修订版）
// 豁免 schemas.xmlsoap.org 这一 host，grep 命中行应仅限本文件这两个常量与
// SoapTest 中的规范 ns 断言。
private const val SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/"
private const val SOAP_ENC = "http://schemas.xmlsoap.org/soap/encoding/"

// UPnP 控制命名空间：fault 中 UPnPError 元素的规范 xmlns（urn: 形式，非豁免项）
private const val UPNP_CONTROL_NS = "urn:schemas-upnp-org:control-1-0"

/**
 * SOAP 控制请求解析 / 响应与 fault 渲染 / DIDL 标题提取（UPnP AVTransport/RenderingControl 控制）。
 *
 * 解析要点（对应 spec §5.9 与 task-2 brief）：
 * - 前缀无关：只匹配"冒号后的局部名"，不校验命名空间 URI，也不要求前缀已声明
 *   （关闭 FEATURE_PROCESS_NAMESPACES，`<u1:Body>`/`<x:SetAVTransportURI>` 照样解析）；
 * - 容忍参数里未转义的内嵌 XML（部分 sender 的 DIDL 是裸塞的）：解析不抛错，
 *   args 中该参数保留 TEXT 事件的拼接（纯文本，标签不保留），结构化提取交给 [DidlTitle]；
 * - 拒绝 DOCTYPE（G-2，大小写无关预检）：内部 DTD 实体（billion-laughs）在
 *   解析器之外被挡下，依赖不明确的 kxml2 DOCDECL 行为不做假设；
 * - 任何解析异常一律返回 null，由调用方（SoapRouter）回 400/fault。
 */
class SoapRequest(val serviceType: String, val action: String, val args: Map<String, String>) {

    companion object {

        /**
         * 解析 SOAP 控制请求。
         *
         * @param soapActionHeader HTTP 头 SOAPACTION 的值，形如
         *   `urn:schemas-upnp-org:service:AVTransport:1#Play`（容忍包裹引号与空白）。
         *   serviceType 与 action 均以头为准；头缺失/无 `#`/两侧为空 → null。
         * @param bodyXml SOAP envelope 原文；参数表取 `Body` 下第一个子元素的全部子元素。
         *   含 DOCTYPE（大小写无关）→ 直接 null（G-2：DOCTYPE 在解析器之外被拒，
         *   见方法内注释）。
         */
        fun parse(soapActionHeader: String?, bodyXml: String): SoapRequest? {
            // G-2（billion-laughs 挂账项收口）：body 含 DOCTYPE 一律拒绝，解析器
            // 之外的最外层预检。理由：内部 DTD 子集的实体展开行为不受本实现控制
            // （kxml2 对 DOCDECL 事件的处理不保证"零展开"，实测挂账项不做依赖），
            // 合法 SOAP envelope 也不该携带 DTD（SOAP 1.1 规范禁止 DTD 引用；
            // XML 规范里 DOCTYPE 也只能出现在根元素之前）。大小写无关匹配覆盖
            // <!DOCTYPE / <!doctype 等变体；转义后的 &lt;!DOCTYPE 不命中——参数
            // 里合法携带的文本不受影响。返回 null → SoapRouter 按既有解析失败
            // 路径回 fault（UPnP 402 Invalid Args），sender 可见明确拒绝。
            if (bodyXml.contains("<!doctype", ignoreCase = true)) return null
            return try {
                val header = soapActionHeader?.trim()?.trim('"')?.trim() ?: return null
                val idx = header.lastIndexOf('#')
                if (idx <= 0 || idx == header.length - 1) return null
                val serviceType = header.substring(0, idx).trim()
                val action = header.substring(idx + 1).trim()
                if (serviceType.isEmpty() || action.isEmpty()) return null
                SoapRequest(serviceType, action, bodyArgs(bodyXml) ?: return null)
            } catch (_: Exception) {
                null
            }
        }

        /** 取 `Body` 下第一个子元素（action 元素）的全部子元素作为参数表。 */
        private fun bodyArgs(bodyXml: String): Map<String, String>? {
            if (bodyXml.isBlank()) return null
            val parser = newPullParser(bodyXml)
            var inBody = false
            var action: String? = null
            var actionDepth = -1
            val args = LinkedHashMap<String, String>()
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val name = parser.name ?: continue
                        if (!inBody) {
                            if (localName(name) == "Body") inBody = true
                        } else if (action == null) {
                            action = localName(name)
                            actionDepth = parser.depth
                        } else if (parser.depth == actionDepth + 1) {
                            args[localName(name)] = captureText(parser)
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name ?: continue
                        if (inBody && localName(name) == "Body") break
                    }
                }
            }
            return action?.let { args }
        }

        /**
         * 拼接参数元素的 TEXT 事件直到其闭合标签。内嵌裸 XML 的子元素被跳过（只留文本），
         * 转义过的 XML（`&lt;DIDL-Lite…&gt;`）以 TEXT 事件到达，拼接后还原为原始 XML 文本。
         * 返回前 trim：XML 允许 leaf 元素内空白，pretty-printed sender 会发
         * `<InstanceID>\n 0\n </InstanceID>`，不 trim 会让 T7 侧 `toIntOrNull()` 静默失败
         * （质量审查 Important 修复；转义 DIDL 场景首尾无空白，行为保持）。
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

        /** 关闭命名空间处理时 name 是原始限定名，局部名 = 最后一段。 */
        private fun localName(name: String): String = name.substringAfterLast(':')

        private fun newPullParser(xml: String): XmlPullParser {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            // 不处理命名空间：局部名匹配即可，且能容忍未声明前缀的报文（更宽容）
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))
            return parser
        }
    }
}

/** 渲染 SOAP 1.1 规范命名空间的响应与 fault envelope（命名空间常量见文件顶部）。 */
object SoapResponses {

    /**
     * `{action}Response` envelope。XML 声明顶格（第 0 字符，无前导空行/空白——
     * 部分 sender 的解析器对此敏感），arg 名原样、arg 值经 XML 转义。
     */
    fun response(serviceType: String, action: String, args: Map<String, String>): String {
        val inner = StringBuilder()
        inner.append("<u:").append(action).append("Response xmlns:u=\"").append(serviceType).append("\">")
        for ((name, value) in args) {
            inner.append('<').append(name).append('>').append(escape(value)).append("</").append(name).append('>')
        }
        inner.append("</u:").append(action).append("Response>")
        return envelope(inner.toString())
    }

    /**
     * UPnP 标准 fault：`faultstring` 固定 UPnPError，错误码与描述在 `detail/UPnPError` 内。
     * serviceType/action 是 brief 固定的调用签名（Task 7 依赖），fault 报文本身按 UPnP
     * 规范不携带它们，故保留参数但不使用。
     */
    @Suppress("UNUSED_PARAMETER")
    fun fault(serviceType: String, action: String, errorCode: Int, errorDescription: String): String {
        val inner = "<s:Fault>" +
            "<faultcode>s:Client</faultcode>" +
            "<faultstring>UPnPError</faultstring>" +
            "<detail><UPnPError xmlns=\"$UPNP_CONTROL_NS\">" +
            "<errorCode>$errorCode</errorCode>" +
            "<errorDescription>${escape(errorDescription)}</errorDescription>" +
            "</UPnPError></detail>" +
            "</s:Fault>"
        return envelope(inner)
    }

    /** 单行拼接（不用三引号模板）：保证声明顶格、无缩进噪音。 */
    private fun envelope(body: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"$SOAP_NS\" s:encodingStyle=\"$SOAP_ENC\">" +
            "<s:Body>$body</s:Body>" +
            "</s:Envelope>"

    private fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
}

/**
 * 从 DIDL-Lite 元数据中提取标题：任意命名空间下的 `<dc:title>` / `<title>`。
 * null/空白/解析失败一律返回 null（标题缺失只影响 UI 展示，不影响播放）。
 */
object DidlTitle {

    fun extract(metadataXml: String?): String? {
        if (metadataXml.isNullOrBlank()) return null
        if (metadataXml.contains("<!doctype", ignoreCase = true) ||
            metadataXml.contains("<!entity", ignoreCase = true)
        ) {
            return null
        }
        return try {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            // 不处理命名空间：`dc:` 前缀即使未声明也不会抛错，raw name 直接匹配
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(metadataXml))
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                val name = parser.name ?: continue
                if (name != "title" && !name.endsWith(":title")) continue
                val text = parser.nextText().trim()
                if (text.isNotEmpty()) return text
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}

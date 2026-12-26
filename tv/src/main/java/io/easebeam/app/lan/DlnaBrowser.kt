package io.easebeam.app.lan

import android.util.Log
import io.easebeam.app.discovery.DlnaDiscoveryAgent
import io.easebeam.app.live.parse.LiveSourceValidator
import io.easebeam.domain.lan.DidlParser
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanServerConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.text.Charsets.UTF_8
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

// ---------------------------------------------------------------- SOAP 1.1 协议命名空间标识符（客户端侧本地副本）
//
// domain Soap.kt（M1，服务端/解析侧）的 SOAP_NS/SOAP_ENC 为 private 文件级常量；本 task
// 约束零既有文件改动、不改其可见性——客户端侧按同值本地声明。值为 SOAP 1.1 规范强制的
// XML namespace 标识符：协议正确性优先（M1 控制者裁决 2026-11-20 同源），代码从不解析、
// 连接或访问这些主机；零外联规则豁免 schemas.xmlsoap.org 这一 host（check_no_outbound.sh
// 白名单），命中行应仅限本文件这两个常量与 domain Soap.kt 各自的常量行（②席 I-1）。
private const val SOAP_NS = "http://schemas.xmlsoap.org/soap/envelope/"
private const val SOAP_ENC = "http://schemas.xmlsoap.org/soap/encoding/"

/**
 * UPnP ContentDirectory v1 serviceType 常量：**防御性兜底**（②席 I-2）——现契约下
 * DlnaDescriptionParser 对同一 `<service>` 同置 controlUrl/serviceType，controlUrl 命中
 * 则 serviceType 必非空，本常量理论不可达；保留作防御位，防解析器契约漂移。
 */
private const val DEFAULT_CONTENT_DIRECTORY_TYPE = "urn:schemas-upnp-org:service:ContentDirectory:1"

/** host 只填 `http://host:port` 形态时自动补的默认描述路径（KDoc 披露的宽容语义）。 */
private const val DEFAULT_DESCRIPTION_PATH = "/description.xml"

/** spec §5 单响应 2MB 上限（设备描述与 Browse 响应全量读护栏，调用方——即本文件——执行）。 */
private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

/** 响应体全量读分块（readXmlBodyCapped 循环粒度）。 */
private const val READ_CHUNK_BYTES = 16 * 1024

/** Browse 响应 `<Result>` 原文切片（裸塞 DIDL 兜底路径，见 soapBrowseResult）。 */
private val RAW_RESULT_REGEX =
    Regex("(?is)<(?:[A-Za-z_][\\w.-]*:)?Result(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z_][\\w.-]*:)?Result>")

/** Browse SOAP POST 的 Content-Type（SOAP 1.1 惯例形态）。 */
private val SOAP_MEDIA_TYPE = "text/xml; charset=\"utf-8\"".toMediaType()

/**
 * 设备描述解析产物（[DlnaBrowser] 与 [io.easebeam.app.discovery.DlnaDiscoveryAgent] 共享）。
 * [controlUrl] 为描述内 `controlURL` **原文**（可能相对路径）——由调用方各自对基 URL
 * （描述 URL / SSDP LOCATION）解析（`java.net.URL(base, ref)` 构造，Task 7 裁决）。
 */
internal data class DlnaDeviceInfo(
    val friendlyName: String?,
    val controlUrl: String?,
    val serviceType: String?,
    val udn: String?,
)

/**
 * UPnP 设备描述解析（spec §3.1 DlnaBrowser 行 / §5 不可信 XML 护栏；DlnaBrowser 与
 * DlnaDiscoveryAgent 共享——两文件约束下的单源实现）。
 *
 * 护栏（沿 M1 [io.easebeam.domain.upnp.Soap] / domain [DidlParser] 惯例）：
 * - 禁 DOCTYPE（大小写无关预检，命中抛 [IllegalArgumentException]——防 DTD 实体展开）；
 * - 前缀无关：只匹配冒号后局部名，不校验命名空间 URI（FEATURE_PROCESS_NAMESPACES off）；
 * - 截断检测：END_DOCUMENT 时 depth>0 即报「畸形/被截断」（kxml2 对未闭合文档静默
 *   返回 END_DOCUMENT，须显式判 depth——T5 两解析器同款纪律）。
 *
 * 抽取规则：friendlyName/UDN 取文档序第一个（首个 `<device>` 即根设备）；controlURL 取
 * **首个** `serviceType` 含 "ContentDirectory"（大小写无关）且 controlURL 非空的
 * `<service>`（根设备 service 在嵌入子设备之前，天然优先根设备）。
 * 解析失败抛 IAE，由调用方映射（browser→SERVER_ERROR / discovery→静默跳过该设备）。
 */
internal object DlnaDescriptionParser {

    fun parse(xml: String): DlnaDeviceInfo {
        if (xml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw IllegalArgumentException(
                "设备描述 XML 含 DOCTYPE，拒绝解析（不可信 XML 护栏：禁 DTD，防实体展开）",
            )
        }
        var friendlyName: String? = null
        var udn: String? = null
        var controlUrl: String? = null
        var serviceType: String? = null
        try {
            val parser = newPullParser(xml)
            var inService = false
            var serviceDepth = -1
            var tmpServiceType: String? = null
            var tmpControlUrl: String? = null
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> {
                        // 未闭合元素下的 END_DOCUMENT = 报文被截断（kxml2 静默返回，须显式判 depth）
                        if (parser.depth > 0) {
                            throw IllegalArgumentException("设备描述 XML 畸形/被截断，无法解析")
                        }
                        break
                    }
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        when {
                            name == "service" -> {
                                inService = true
                                serviceDepth = parser.depth
                                tmpServiceType = null
                                tmpControlUrl = null
                            }
                            inService && parser.depth == serviceDepth + 1 -> when (name) {
                                "serviceType" -> if (tmpServiceType == null) tmpServiceType = captureText(parser)
                                "controlURL" -> if (tmpControlUrl == null) tmpControlUrl = captureText(parser)
                            }
                            friendlyName == null && name == "friendlyName" -> friendlyName = captureText(parser)
                            udn == null && name == "UDN" -> udn = captureText(parser)
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (inService && name == "service" && parser.depth == serviceDepth) {
                            inService = false
                            val st = tmpServiceType?.trim().orEmpty()
                            val cu = tmpControlUrl?.trim().orEmpty()
                            if (controlUrl == null &&
                                st.contains("ContentDirectory", ignoreCase = true) &&
                                cu.isNotEmpty()
                            ) {
                                controlUrl = cu
                                serviceType = st
                            }
                        }
                    }
                }
            }
        } catch (e: XmlPullParserException) {
            throw IllegalArgumentException("设备描述 XML 畸形/被截断，无法解析", e)
        }
        return DlnaDeviceInfo(friendlyName, controlUrl, serviceType, udn)
    }
}

/** 全量读响应体，>2MB 即抛 UNSUPPORTED（spec §5 单响应上限护栏；设备描述与 Browse 响应共用）。 */
internal fun readXmlBodyCapped(body: ResponseBody?, label: String): String {
    if (body == null) return ""
    val charset = body.contentType()?.charset(UTF_8) ?: UTF_8
    val src = body.byteStream()
    val buf = ByteArrayOutputStream()
    val chunk = ByteArray(READ_CHUNK_BYTES)
    while (true) {
        val n = src.read(chunk)
        if (n <= 0) break // EOF（阻塞流 len>0 时 0 不可达，一并防死循环）
        if (buf.size() + n > MAX_RESPONSE_BYTES) {
            throw LanIoException(
                "$label：响应超 2MB 上限，拒绝解析（不可信服务器响应护栏）",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        buf.write(chunk, 0, n)
    }
    return buf.toString(charset.name())
}

/** 拼接 leaf 元素的 TEXT 事件直到其闭合标签并 trim（沿 Soap.kt 惯例；实体转义由解析器还原）。 */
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

/** 关闭命名空间处理（局部名匹配、容忍未声明前缀——Soap.kt 惯例）。 */
private fun newPullParser(xml: String): XmlPullParser {
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setInput(StringReader(xml))
    return parser
}

/**
 * DLNA ContentDirectory 浏览器（spec §3.1 DlnaBrowser 行 / M2-W2 Task 7）：设备描述 GET +
 * Browse SOAP POST（**客户端侧**——构造请求+解析响应，沿 M1 Soap.kt 的护栏惯例；其
 * SOAP_NS 为 private 文件级常量，本文件按同值本地声明、不改其可见性）。DIDL 解析交
 * domain [DidlParser]（禁 DOCTYPE/条目上限 10000/畸形跳过在彼侧执行）。
 *
 * 存储映射（spec §4.4 DLNA 手动添加）：cfg.host=完整设备描述 URL（port/share/rootPath
 * 留空，[LanServerConfig] init 已强制 DLNA port=0），[descriptionUrl] 拆解；**容忍**用户
 * 只填 `http://host:port` 形态——URL 无路径时自动补 `/description.xml`（KDoc 披露的宽容
 * 语义，T10 对话框提示仍引导填完整 URL）。
 *
 * path 语义（§3.1 DLNA 契约）：path 即 objectId（[DidlParser] 产出的 LanEntry.path 原样
 * 回流），`""`=根（Browse ObjectID=0）。**不执行** LanPaths.isSafeRelative——objectId 非
 * 文件系统路径，仅作 XML 转义后的 SOAP 参数承载，目录穿越语义不存在（LanBrowser 接口
 * KDoc 的 isSafeRelative 前置要求系 SMB/WebDAV 文件路径语义，对 DLNA 不适用）。
 *
 * list 流程：设备描述 GET（2MB 上限/禁 DOCTYPE；ContentDirectory service 按 serviceType
 * 含 "ContentDirectory" 选取，controlURL 相对路径经 `java.net.URL(base, ref)` 对描述 URL
 * 基解析）→ Browse SOAP POST → `<Result>` 反转义（XmlPullParser TEXT 事件自动解码）→
 * [DidlParser.parse]。设备描述按 cfg.id 实例级缓存（下钻免重复 GET）；list 失败即逐出
 * 缓存（IP 漂移/设备重启自愈——下次调用重新 GET，多一次往返换新鲜度）。调用方（T10）
 * 以单实例贯穿浏览与播放，缓存才可跨调用命中。
 *
 * resUrls 缓存（列表级现场缓存）：键=cfg.id → 最近一次 list 所列目录的 objectId→res URL
 * （W2 播放路径从现场目录直接取得——spec §3.6 ①）；换目录浏览**整体替换**。
 * [resUrl] miss 时受控 BrowseMetadata 补拉一次（W5 历史续播消费——spec §3.6 ②），merge
 * 只增不覆盖现场表；补拉失败一律返回 null 不抛（W5 按其 last_res_url 降级链处理，
 * 需要类别化错误的场景用 [list]）。
 *
 * 播放豁免（D-M2-3）：openStream 显式抛 UnsupportedOperationException——DLNA 播放走
 * res URL 直连（http 伪装栈路由），不经 lan://，亦不经本方法。
 *
 * 超时两层（沿 [WebDavBrowser] 纪律）：提交级 [LanIoExecutor]——list/描述/resUrl 补拉
 * 全部 LIST_TIMEOUT_MS 单段预算（描述 GET+Browse POST 两个往返同预算，阶段边界
 * CancelFlag 自检）；OkHttp 层 connect 5s / read 10s（空闲语义）。NumberReturned 不校验
 * ——条目数按 Result 内 DIDL 实际解析为准（部分 sender 该计数不可靠，规范亦不强制）。
 *
 * 错误映射（沿 [LanErrors] 模式本地构造 [LanIoException]——其类型表无 HTTP/SOAP 分支）：
 * HTTP 非 2xx→SERVER_ERROR（描述 404→NOT_FOUND）、SOAP fault→SERVER_ERROR（含
 * errorCode/errorDescription/faultstring 可诊断消息）、畸形 XML/无 Result→SERVER_ERROR
 * （IAE 包装）、无 ContentDirectory 服务（controlURL 缺失）→UNSUPPORTED、controlURL
 * 对描述 URL 解析失败→SERVER_ERROR、DIDL 条目超限→UNSUPPORTED、响应 >2MB→UNSUPPORTED、
 * SocketTimeout→TIMEOUT、Connect/UnknownHost→UNREACHABLE、预算超时→TIMEOUT
 * （②席 I-3 补全两分支）。零遥测：message 不含凭据（DLNA 无凭据语义），只含操作名、
 * URL 与 objectId。
 */
class DlnaBrowser(private val io: LanIoExecutor) : LanBrowser {

    /**
     * 归一化 client（自建——构造契约只注入 [io]）：补两层超时的 OkHttp 侧——connect 5s
     * （[LanIoExecutor.CONNECT_TIMEOUT_MS] 同值）、read/write 10s（空闲语义）。
     * 禁用自动重定向，避免描述 GET / SOAP POST 被跳转到非预期地址。
     */
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** 设备描述缓存（friendlyName/controlURL 已对描述 URL 解析/serviceType/UDN），键=cfg.id。 */
    private val deviceInfoCache = ConcurrentHashMap<String, DlnaDeviceInfo>()

    /** res URL 列表级缓存：键=cfg.id → 最近一次 list 所列目录的 objectId→res URL（类 KDoc）。 */
    private val resUrlsCache = ConcurrentHashMap<String, Map<String, String>>()

    // ------------------------------------------------------------ LanBrowser

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> {
        val objectId = normalizeObjectId(path)
        val label = "DLNA 浏览失败(${cfg.host} id=$objectId)"
        return try {
            mapIoErrors(label) {
                io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    flag.check(label) // 队列中被孤儿化的任务在起点自清理
                    val device = endpoints(cfg, flag, label)
                    flag.check(label) // 描述 GET 与 Browse POST 之间的阶段边界自检
                    val result = browse(device, objectId, BROWSE_DIRECT_CHILDREN, flag, label)
                    val safeResUrls = result.resUrls.filterValues { isAllowedDlnaMediaUrl(it) }
                    resUrlsCache[cfg.id] = safeResUrls // 现场替换（类 KDoc 列表级语义；仅缓存安全 http(s) URL）
                    result.entries
                }
            }
        } catch (e: LanIoException) {
            // 失败即逐出设备描述缓存（IP 漂移/设备重启后描述可能过期），下次调用重新 GET
            deviceInfoCache.remove(cfg.id)
            throw e
        }
    }

    override fun openStream(cfg: LanServerConfig, path: String, offset: Long): LanInputStream {
        throw UnsupportedOperationException("DLNA 播放走 res URL 直连，不经 openStream（D-M2-3）")
    }

    override fun close() {
        resUrlsCache.clear()
        deviceInfoCache.clear()
        Log.i(TAG, "browse close：清设备描述/resUrls 缓存（无长连接，缓存即全部状态）")
    }

    // ------------------------------------------------------------ 扩展 API（T10 测试连接 / W5 历史续播消费）

    /**
     * 回读设备 friendlyName（T10 测试连接「获取设备描述成功并回读 friendlyName」语义）：
     * 查实例缓存，miss 时受控 GET 一次。**成功但描述无 friendlyName 字段返回 null**；
     * 网络/HTTP/解析失败抛 [LanIoException]（类别化——T10 失败红字经 LanErrorCategory 映射）。
     */
    fun friendlyName(cfg: LanServerConfig): String? {
        val label = "DLNA 设备名读取失败(${cfg.host})"
        return try {
            mapIoErrors(label) {
                io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    flag.check(label)
                    endpoints(cfg, flag, label).friendlyName?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
        } catch (e: LanIoException) {
            deviceInfoCache.remove(cfg.id)
            throw e
        }
    }

    /**
     * res URL **零 IO 只读窥视**（W5 T4 缩略图接线——[resUrl] 的缓存面切出）：只查
     * list 现场缓存，miss 不补拉不抛（主线程安全——map 读）。浏览页视频行缩略图
     * 请求编排用：命中即得缓存键校验链（identityKey+lastResUrl 与历史记录同键族），
     * miss=本行不发起缩略图请求（glyph 即加载态，不为主线程 IO 开口子）。
     */
    fun peekResUrl(cfg: LanServerConfig, objectId: String): String? =
        resUrlsCache[cfg.id]?.get(objectId.trim())?.takeIf { isAllowedDlnaMediaUrl(it) }

    /**
     * 查 objectId 的 res URL：先查 list 现场缓存；miss 且 host 可构成描述 URL 时受控
     * BrowseMetadata 补拉一次（同 id 单对象元数据——BrowseDirectChildren 对 videoItem 无
     * 子级，取不到自身 res）。**W2 播放路径主要走现场缓存**（list 后立即播放，命中零
     * IO）；补拉为 W5 历史续播消费（spec §3.6 ②）。补拉 merge 进现场表（只增不覆盖）。
     * 失败一律返回 null 不抛（W5 按 null 走 last_res_url 降级链——类 KDoc）。
     */
    fun resUrl(cfg: LanServerConfig, objectId: String): String? {
        val oid = objectId.trim()
        resUrlsCache[cfg.id]?.get(oid)?.takeIf { isAllowedDlnaMediaUrl(it) }?.let { return it }
        if (oid.isEmpty() || !cfg.host.trim().startsWith("http", ignoreCase = true)) return null
        val label = "DLNA res URL 补拉失败(${cfg.host} id=$oid)"
        return try {
            mapIoErrors(label) {
                io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    flag.check(label)
                    val device = endpoints(cfg, flag, label)
                    flag.check(label)
                    val result = browse(device, oid, BROWSE_METADATA, flag, label)
                    val safeResUrls = result.resUrls.filterValues { isAllowedDlnaMediaUrl(it) }
                    // merge 只增不覆盖（①席 M-1 优先级修正）：Map.plus 后者胜出——rhs=现场表
                    // （old）压过 lhs=补拉结果（new）的同键项，现场条目永不被补拉覆盖
                    resUrlsCache.merge(cfg.id, safeResUrls) { old, new -> new + old }
                    safeResUrls[oid]
                }
            }
        } catch (e: Exception) {
            // resUrl 不抛（W5 消费方按 null 走 last_res_url 降级链；类别化错误场景用 list）
            deviceInfoCache.remove(cfg.id)
            null
        }
    }

    // ------------------------------------------------------------ 设备描述与端点

    /** 设备描述缓存端点（miss → 受控 GET 描述并解析；controlURL 在此对描述 URL 基解析）。 */
    private fun endpoints(
        cfg: LanServerConfig,
        flag: LanIoExecutor.CancelFlag,
        label: String,
    ): DlnaDeviceInfo {
        deviceInfoCache[cfg.id]?.let { return it }
        flag.check(label) // 描述 GET 前的阶段边界自检（提交侧已超时孤儿化的任务在此自清理）
        val descUrl = descriptionUrl(cfg)
        val raw = fetchDescription(descUrl, label)
        val resolvedControl = raw.controlUrl?.let { resolveControlUrl(descUrl, it, label) }
        val info = DlnaDeviceInfo(raw.friendlyName, resolvedControl, raw.serviceType, raw.udn)
        deviceInfoCache[cfg.id] = info
        return info
    }

    /** GET 设备描述（2MB 上限/CT 宽松判定沿 [WebDavBrowser]；解析护栏在 DlnaDescriptionParser）。 */
    private fun fetchDescription(descUrl: String, label: String): DlnaDeviceInfo {
        val request = Request.Builder().url(descUrl).get().build()
        val response = httpClient.newCall(request).execute()
        response.use { r ->
            if (r.code == HTTP_NOT_FOUND) {
                throw LanIoException("$label：设备描述不存在（HTTP 404）", LanErrorCategory.NOT_FOUND)
            }
            if (!r.isSuccessful) {
                throw LanIoException("$label：服务器错误（HTTP ${r.code}）", LanErrorCategory.SERVER_ERROR)
            }
            val contentType = r.header("Content-Type")
            if (contentType != null && !contentType.contains("xml", ignoreCase = true)) {
                // 宽松判定（text/xml|application/xml 均过；缺失 CT 不拦）——只拦 HTML
                // 登录页/网关错误页类明显非 XML 响应，解析失败由 DlnaDescriptionParser 兜底
                throw LanIoException(
                    "$label：设备描述响应非 XML（Content-Type=$contentType）",
                    LanErrorCategory.SERVER_ERROR,
                )
            }
            return DlnaDescriptionParser.parse(readXmlBodyCapped(r.body, label))
        }
    }

    /** cfg.host → 设备描述 URL（存储映射 spec §4.4：host 即完整描述 URL）。 */
    private fun descriptionUrl(cfg: LanServerConfig): String {
        val host = cfg.host.trim()
        require(host.isNotEmpty()) { "DLNA host 为空（应为完整设备描述 URL）" }
        require(isAllowedDlnaMediaUrl(host)) {
            "DLNA host 必须为合法非回环的 http(s) 设备描述 URL（host 字段即描述 URL，见设计 §4.4）"
        }
        val url = try {
            URL(host)
        } catch (e: MalformedURLException) {
            throw IllegalArgumentException("DLNA host 不是合法 URL（${e.message ?: "解析失败"}）")
        }
        val path = url.path ?: ""
        // 容忍 http://host:port 形态：无路径（或仅 "/"）时补默认描述路径
        return if (path.isEmpty() || path == "/") host.trimEnd('/') + DEFAULT_DESCRIPTION_PATH else host
    }

    /** controlURL 相对路径对描述 URL 基解析并校验 scheme/host（禁跨主机/回环/链路本地/非 http(s)）。 */
    private fun resolveControlUrl(descUrl: String, controlUrl: String, label: String): String {
        val desc = try {
            URL(descUrl)
        } catch (e: MalformedURLException) {
            throw LanIoException("$label：描述 URL 非法", LanErrorCategory.SERVER_ERROR, e)
        }
        val resolved = try {
            URL(desc, controlUrl)
        } catch (e: MalformedURLException) {
            throw LanIoException(
                "$label：controlURL 无法对描述 URL 解析（controlURL=$controlUrl）",
                LanErrorCategory.SERVER_ERROR,
                e,
            )
        }
        val form = resolved.toExternalForm()
        if (!isAllowedDlnaMediaUrl(form)) {
            throw LanIoException(
                "$label：controlURL 不安全（仅允许非回环 http/https 地址）",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        val descHost = desc.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(java.util.Locale.ROOT).orEmpty()
        val ctrlHost = resolved.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (descHost.isEmpty() || !descHost.equals(ctrlHost, ignoreCase = true)) {
            throw LanIoException(
                "$label：controlURL 主机与设备描述不一致，已拒绝",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        return form
    }

    // ------------------------------------------------------------ Browse SOAP

    /**
     * Browse SOAP POST → [DidlParser.parse]。SOAPAction 用描述内该 service 的**实际
     * serviceType**（v1 设备即计划钉死的 `urn:schemas-upnp-org:service:ContentDirectory:1`
     * 字面形态；ContentDirectory:2 设备严格校验 SOAPAction，按 ：1 发送会被拒收——故以
     * 实际值发送、缺字段时兜底 v1 常量）。参数 XML 转义（[xmlEscape]）。
     */
    private fun browse(
        device: DlnaDeviceInfo,
        objectId: String,
        browseFlag: String,
        flag: LanIoExecutor.CancelFlag,
        label: String,
    ): DidlParser.DidlResult {
        val controlUrl = device.controlUrl
            ?: throw LanIoException(
                "$label：设备描述无 ContentDirectory 服务（controlURL 缺失）",
                LanErrorCategory.UNSUPPORTED,
            )
        val serviceType = device.serviceType?.takeIf { it.isNotEmpty() } ?: DEFAULT_CONTENT_DIRECTORY_TYPE
        flag.check(label) // Browse POST 前的阶段边界自检
        val request = Request.Builder()
            .url(controlUrl)
            .post(browseEnvelope(serviceType, objectId, browseFlag).toRequestBody(SOAP_MEDIA_TYPE))
            .header("SOAPACTION", "\"$serviceType#Browse\"")
            .build()
        val response = httpClient.newCall(request).execute()
        response.use { r ->
            if (!r.isSuccessful) {
                throw LanIoException("$label：服务器错误（HTTP ${r.code}）", LanErrorCategory.SERVER_ERROR)
            }
            val contentType = r.header("Content-Type")
            if (contentType != null && !contentType.contains("xml", ignoreCase = true)) {
                throw LanIoException(
                    "$label：Browse 响应非 XML（Content-Type=$contentType）",
                    LanErrorCategory.SERVER_ERROR,
                )
            }
            val bodyText = readXmlBodyCapped(r.body, label)
            val didl = soapBrowseResult(bodyText, label)
            return DidlParser.parse(didl)
        }
    }

    /** Browse envelope（客户端侧构造；ns 常量见文件顶——与 domain Soap.kt 出站同构）。 */
    private fun browseEnvelope(serviceType: String, objectId: String, browseFlag: String): String {
        val args = StringBuilder()
        soapArg(args, "ObjectID", objectId)
        soapArg(args, "BrowseFlag", browseFlag)
        soapArg(args, "Filter", "*")
        soapArg(args, "StartingIndex", "0")
        soapArg(args, "RequestedCount", "10000")
        soapArg(args, "SortCriteria", "")
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"$SOAP_NS\" s:encodingStyle=\"$SOAP_ENC\">" +
            "<s:Body><u:Browse xmlns:u=\"$serviceType\">$args</u:Browse></s:Body>" +
            "</s:Envelope>"
    }

    /** SOAP 参数元素（值 XML 转义——沿 SoapResponses.escape 同款五实体）。 */
    private fun soapArg(sb: StringBuilder, name: String, value: String) {
        sb.append('<').append(name).append('>').append(xmlEscape(value))
            .append("</").append(name).append('>')
    }

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

    /**
     * 取 BrowseResponse 的 `<Result>`（SOAP 响应 XML → 裸 DIDL 文本）。
     * - 主路径：XmlPullParser TEXT 事件（转义 DIDL 的实体由解析器自动还原）；
     * - 兜底：**裸塞 DIDL**（Soap.kt 接收侧记录过的 sender 现象——Result 内未转义直塞，
     *   TEXT 事件只有碎片）→ 原文正则切片取 Result 内层（未转义即原文，无需反转义）；
     *   判据=解析路径文本不含 "DIDL"；
     * - SOAP fault（Body 首子元素为 Fault）→ 抛 SERVER_ERROR 类别化异常：UPnPError 按
     *   **任意深度**命中提取 errorCode/errorDescription（标准布局 `Fault>detail>
     *   UPnPError` 在 actionDepth+2、部分实现扁平直挂在 +1——不设层深门槛，②席 M-2），
     *   并纳入 faultcode/faultstring 可诊断消息；
     * - DOCTYPE 预检（§5 护栏，禁 DTD）；畸形/截断 XML → IAE（mapIoErrors → SERVER_ERROR）。
     */
    private fun soapBrowseResult(bodyXml: String, label: String): String {
        if (bodyXml.contains("<!DOCTYPE", ignoreCase = true)) {
            throw IllegalArgumentException("SOAP 响应含 DOCTYPE，拒绝解析（不可信 XML 护栏：禁 DTD，防实体展开）")
        }
        var action = ""
        var actionDepth = -1
        var resultText: String? = null
        var upnpErrorDepth = -1
        var faultCode: String? = null
        var faultDesc: String? = null
        var soapFaultcode: String? = null
        var soapFaultstring: String? = null
        try {
            val parser = newPullParser(bodyXml)
            var inBody = false
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (!inBody) {
                            if (name == "Body") inBody = true
                        } else if (actionDepth < 0) {
                            action = name
                            actionDepth = parser.depth
                        } else if (action == "Fault" && name == "UPnPError") {
                            // 任意深度命中：标准布局 detail>UPnPError（actionDepth+2）、
                            // 扁平非规范形态直挂（+1）——不设层深门槛（②席 M-2）
                            upnpErrorDepth = parser.depth
                        } else if (parser.depth == actionDepth + 1) {
                            if (name == "Result") {
                                resultText = captureText(parser)
                            } else if (action == "Fault") {
                                when (name) {
                                    "faultcode" -> soapFaultcode = captureText(parser)
                                    "faultstring" -> soapFaultstring = captureText(parser)
                                }
                            }
                        } else if (upnpErrorDepth >= 0 && parser.depth == upnpErrorDepth + 1) {
                            when (name) {
                                "errorCode" -> faultCode = captureText(parser)
                                "errorDescription" -> faultDesc = captureText(parser)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.substringAfterLast(':') ?: continue
                        if (inBody && name == "Body") break
                    }
                }
            }
        } catch (e: XmlPullParserException) {
            throw IllegalArgumentException("SOAP 响应 XML 畸形/被截断，无法解析", e)
        }
        if (action == "Fault") {
            val detail = ArrayList<String>()
            detail.add("errorCode=${faultCode ?: "?"}")
            faultDesc?.takeIf { it.isNotEmpty() }?.let { detail.add(it) }
            soapFaultstring?.takeIf { it.isNotEmpty() }?.let { detail.add("faultstring=$it") }
            soapFaultcode?.takeIf { it.isNotEmpty() }?.let { detail.add("faultcode=$it") }
            throw LanIoException("$label：SOAP fault（${detail.joinToString(" ")}）", LanErrorCategory.SERVER_ERROR)
        }
        resultText?.takeIf { it.contains("DIDL", ignoreCase = true) }?.let { return it }
        RAW_RESULT_REGEX.find(bodyXml)?.let { return it.groupValues[1] }
        throw IllegalArgumentException("Browse 响应无 Result/DIDL，无法解析")
    }

    // ------------------------------------------------------------ 错误映射与 objectId

    /**
     * 统一异常 → 类别化 [LanIoException]（沿 [WebDavBrowser] 既有模式；HTTP/SOAP 语义
     * 分支本地映射——LanErrors 类型表无 HTTP 分支，见类 KDoc 错误映射段）。
     */
    private inline fun <T> mapIoErrors(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: LanIoException) {
            throw e // 已类别化（404/2MB/SOAP fault/超限等），原样透传
        } catch (e: IllegalArgumentException) {
            // 描述/DIDL/SOAP 畸形 XML（domain 解析器与本文件预检）：message 已是人话，保留原文
            throw LanIoException("$label：${e.message ?: e.javaClass.simpleName}", LanErrorCategory.SERVER_ERROR, e)
        } catch (e: IllegalStateException) {
            // DidlParser 条目超上限（spec §5 护栏）
            throw LanIoException("$label：${e.message ?: e.javaClass.simpleName}", LanErrorCategory.UNSUPPORTED, e)
        } catch (e: SocketTimeoutException) {
            throw LanIoException("$label：网络超时（服务器无响应）", LanErrorCategory.TIMEOUT, e)
        } catch (e: ConnectException) {
            throw LanIoException("$label：无法连接设备（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: UnknownHostException) {
            throw LanIoException("$label：无法解析主机名（检查主机地址）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: IOException) {
            // 含 LanIoExecutor.submit 预算超时：其消息恒含 TIMEOUT_MARKER（防漂移契约
            // 常量，T8 常量化——见 LanIoExecutor.TIMEOUT_MARKER KDoc），按 TIMEOUT 呈现；
            // 其余（SSL/连接中断等）SERVER_ERROR，保留原消息
            val isBudgetTimeout = e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true
            throw LanIoException(
                e.message?.takeIf { it.isNotBlank() } ?: "$label：网络请求失败（${e.javaClass.simpleName}）",
                if (isBudgetTimeout) LanErrorCategory.TIMEOUT else LanErrorCategory.SERVER_ERROR,
                e,
            )
        } catch (e: Exception) {
            throw LanIoException("$label：操作失败（${e.javaClass.simpleName}）", LanErrorCategory.SERVER_ERROR, e)
        }

    /**
     * path → objectId：空=根（ObjectID=0）；非空剥首尾空白并拒绝控制字符（控制字符会
     * 产生非法 XML——防御性前置，防畸形 SOAP 报文发往设备）。不执行 isSafeRelative
     * （objectId 非文件路径语义——类 KDoc）。
     */
    private fun normalizeObjectId(path: String): String {
        val oid = path.trim()
        if (oid.isEmpty()) return ROOT_OBJECT_ID
        require(oid.none { it < ' ' }) { "objectId 含控制字符" }
        return oid
    }

    internal companion object {
        const val TAG = "DlnaBrowser"

        /** UPnP 根容器 objectId（path="" 的 Browse 目标）。 */
        const val ROOT_OBJECT_ID = "0"

        /** Browse 旗标：列直接子级（浏览下钻）。 */
        const val BROWSE_DIRECT_CHILDREN = "BrowseDirectChildren"

        /** Browse 旗标：单对象元数据（resUrl 补拉）。 */
        const val BROWSE_METADATA = "BrowseMetadata"

        /** OkHttp 读空闲超时（两层超时的第二层；与 WebDavBrowser 同值）。 */
        const val READ_TIMEOUT_MS = 10_000L

        const val HTTP_NOT_FOUND = 404

        /**
         * DLNA 客户端媒体/端点 URL 校验（A-2/A-4）：仅允许 http/https，拒绝控制字符、
         * 反斜杠、Unicode 空白、file:// / content:// / asset:// / rawresource:// / data: / lan://，
         * 以及回环（127.0.0.0/8, ::1, localhost）、未指定（0.0.0.0, ::）和链路本地（169.254.* / fe80::/10）。
         * 保留私网 LAN 地址（含模拟器 10.0.2.2）。
         */
        internal fun isAllowedDlnaMediaUrl(rawUrl: String): Boolean {
            if (!LiveSourceValidator.isCleanUrlText(rawUrl)) return false
            val trimmed = rawUrl.trim()
            val colon = trimmed.indexOf(':')
            if (colon <= 0) return false
            val scheme = trimmed.substring(0, colon).lowercase(java.util.Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            if (!trimmed.startsWith("://", startIndex = colon) || trimmed.length <= colon + 3) return false
            val after = trimmed.substring(colon + 3)
            val authEnd = after.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) after.length else it }
            var authority = after.substring(0, authEnd)
            if (authority.isEmpty()) return false
            val at = authority.lastIndexOf('@')
            if (at >= 0) {
                if (authority.indexOf('@') != at) return false
                authority = authority.substring(at + 1)
                if (authority.isEmpty()) return false
            }
            val host = if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) return false
                authority.substring(0, close + 1)
            } else {
                val portSep = authority.indexOf(':')
                if (portSep >= 0) authority.substring(0, portSep) else authority
            }
            if (LiveSourceValidator.isRejectedHost(host)) return false
            val bareHost = host.removePrefix("[").removeSuffix("]")
            val literal = DlnaDiscoveryAgent.parseLiteralIpBytes(bareHost)
            if (literal != null && isLinkLocalBytes(literal)) return false
            return true
        }

        internal fun isLinkLocalBytes(bytes: ByteArray): Boolean = when (bytes.size) {
            4 -> (bytes[0].toInt() and 0xFF) == 169 && (bytes[1].toInt() and 0xFF) == 254
            16 -> (bytes[0].toInt() and 0xFF) == 0xFE && ((bytes[1].toInt() and 0xC0) == 0x80)
            else -> false
        }
    }
}

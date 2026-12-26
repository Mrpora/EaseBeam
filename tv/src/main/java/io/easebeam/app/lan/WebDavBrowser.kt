package io.easebeam.app.lan

import android.util.Log
import io.easebeam.domain.lan.DigestAuth
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.PropfindParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.text.Charsets.UTF_8

/**
 * WebDAV 浏览器（spec §3.1 WebDavBrowser 落位 / §3.3 线程与所有权 / D-M2-3 修订——播放
 * 不走 HttpDataSource，与浏览同轨统一经 [LanInputStream]；M2-W2 Task 6）：OkHttp 手写
 * PROPFIND（Depth 1）/GET+Range，解析交 domain [PropfindParser]（禁 DOCTYPE/条目上限
 * 10000/`..` 折叠护栏在彼侧执行），认证交 [DigestAuth]（401 钩子，Basic 兜底披露见其
 * KDoc）。
 *
 * 与 [SmbBrowser] 的差异（spec §3.3 连接所有权口径）：
 * - **无浏览连接缓存**：OkHttp 连接归注入 client 的共享 ConnectionPool，Response.close
 *   把连接归还池而非拆除——[close] 为显式 no-op（调用方 onDestroy 安全多次调用）；
 * - **播放独立语义**：openStream 每次独立请求（流 cleanup 关 Response 归还连接），与
 *   浏览器生命周期零耦合；seek=reopen 本就是新请求语义（D-M2-3 决策 C）；
 * - **超时两层**（§3.3 同 SMBJ 两层互补纪律）：提交级预算 [LanIoExecutor]——list=10s
 *   单段、openStream=5s 单段（Self-Review 决策：WebDAV 无 SMBJ connect/list 两段语义，
 *   单段 submit + OkHttp 内部超时兜底）；OkHttp 层 connect 5s / read 10s（读为**空闲**
 *   超时语义——服务器停发 >10s 才中断，不限制播放总时长，故不设 callTimeout）；
 * - **重试差异**：SmbBrowser 网络类失败逐出陈旧连接重建重试一次；本类无陈旧缓存可逐出
 *   （连接由 OkHttp 池自管），路由级瞬时故障由 OkHttp 内部重试覆盖——单次尝试不重试。
 *
 * URL/HTTPS 约定（控制者裁决，即 T10 对话框 HTTPS 开关的持久化映射——LanServerConfig 无
 * https 字段）：`port == 443 → https`，否则 http；port<=0（未填）按 http 走协议默认
 * 80、URL 省略端口。路径逐段 RFC 3986 百分号编码（UTF-8，仅保留 unreserved：空格→%20、
 * '%'→%25、'+'→%2B——与 PropfindParser 的 URLDecoder 解码约定精确互逆，含 '%'/'+'
 * 文件名不破往返）。
 *
 * 凭据（T8 ServerStore 已落，构造点接线形态）：构造注入
 * `credentials: (cfg) -> Pair<String,String>?` 提供方，主接线一律
 * `credentials = { cfg -> LanRuntime.resolve(cfg.id)?.let { store.credentials(it.id) } }`
 * （现生产构造点随 Task 10 UI 落地；LanDebugStore 的 SmbBrowser 同款接线见其
 * credentialsFor）；anonymous=true 或提供方返回 null → 无凭据 client（裸请求）；否则按
 * 请求派生带 [DigestAuth] 的 client（`newBuilder()` 共享父 client 连接池/调度器，零额外
 * 资源）。凭据不进 URL、不进日志（零遥测）。
 *
 * 错误映射（沿 [LanErrors] 既有模式本地构造 [LanIoException]——其类型映射无 HTTP
 * 分支，401/404/UNSUPPORTED 语义须本类表达）：401→AUTH_FAILED（人话区分匿名配置/
 * 凭据错误/[DigestAuth.lastError] 可诊断消息）、404→NOT_FOUND、SocketTimeout→
 * TIMEOUT、ConnectException/UnknownHost→UNREACHABLE、其余 IOException→SERVER_ERROR；
 * PROPFIND 条目超限（PropfindParser IllegalStateException）→UNSUPPORTED；响应 >2MB
 * →UNSUPPORTED（spec §5 单响应上限护栏——PropfindParser KDoc 责任边界：字节上限由
 * 调用方执行，即本类）。
 */
class WebDavBrowser(
    private val io: LanIoExecutor,
    client: OkHttpClient = OkHttpClient.Builder().build(),
    private val credentials: (LanServerConfig) -> Pair<String, String>? = { null },
) : LanBrowser {

    /**
     * 归一化 client（共享注入 client 的连接池/调度器）：补 spec §3.3 两层超时的 OkHttp
     * 侧——connect 5s（[LanIoExecutor.CONNECT_TIMEOUT_MS] 同值）、read/write 10s。
     * 禁用自动重定向，改为同源无降级手动跟随（最多 [MAX_REDIRECTS] 跳）。
     */
    private val httpClient: OkHttpClient = client.newBuilder()
        .connectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // ------------------------------------------------------------ LanBrowser

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> {
        LanPaths.requireSafe(path, allowEmpty = true)
        val label = "列目录失败(${cfg.host}:${webdavPort(cfg)} path=$path)"
        val (url, selfHref) = dirTarget(cfg, path)
        val (client, auth) = effectiveClient(cfg, url)
        return mapIoErrors(label) {
            io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                flag.check(label) // 队列中被孤儿化的任务在起点自清理
                propfind(client, auth, url, selfHref, label)
            }
        }
    }

    override fun openStream(cfg: LanServerConfig, path: String, offset: Long): LanInputStream {
        LanPaths.requireSafe(path, allowEmpty = false)
        val label = "打开文件失败(${cfg.host}:${webdavPort(cfg)} path=$path offset=$offset)"
        val url = fileTarget(cfg, path)
        val (client, auth) = effectiveClient(cfg, url)
        return mapIoErrors(label) {
            io.submit(LanIoExecutor.OPEN_TIMEOUT_MS, label) { flag ->
                flag.check(label)
                val request = Request.Builder().url(url).get().apply {
                    if (offset > 0) header("Range", "bytes=$offset-")
                }.build()
                val response = executeSameOrigin(client, request, url, label)
                val stream = try {
                    toStream(response, cfg, auth, offset, label)
                } catch (e: Throwable) {
                    // 校验任一步失败：响应必须显式关闭（否则连接滞留池占用服务端会话）
                    try {
                        response.close()
                    } catch (ignored: Exception) {
                    }
                    throw e
                }
                // 终检+发布（L126 收留产物协议）：提交侧已超时孤儿化 → publish 抛出、
                // 本地 stream.close 回收（I-1：回收必须走 stream.close → cleanup →
                // Response.close——直接丢弃会把已构造流的底层连接滞留共享池，占用服务端
                // 会话；LanInputStream.close 幂等且吞清理异常）；若发布成功后恰逢超时
                // 置位，提交侧 orphanize 收留本流并 close——两条序皆无泄漏（同锁互斥）
                try {
                    flag.publish(stream, label)
                } catch (e: Throwable) {
                    stream.close()
                    throw e
                }
                stream
            }
        }
    }

    override fun close() {
        // 所有权差异（类 KDoc/spec §3.3）：无浏览连接缓存——连接归注入 client 的共享
        // ConnectionPool，Response.close 归还池而非拆除；播放流随自身 Response.close
        // 独立回收。显式 no-op，可安全多次调用。
        Log.i(TAG, "browse close：no-op（无状态；连接归共享池，播放流独立回收）")
    }

    // ------------------------------------------------------------ PROPFIND

    /** PROPFIND Depth 1 → [PropfindParser] 条目（2MB 上限与 Content-Type 宽松判定在本侧）。 */
    private fun propfind(
        client: OkHttpClient,
        auth: DigestAuth?,
        url: String,
        selfHref: String,
        label: String,
    ): List<LanEntry> {
        val request = Request.Builder()
            .url(url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml".toMediaType()))
            .header("Depth", "1")
            .build()
        val response = executeSameOrigin(client, request, url, label)
        response.use { r ->
            if (r.code == HTTP_UNAUTHORIZED) throw authFailure(label, auth)
            if (r.code == HTTP_NOT_FOUND) {
                throw LanIoException("$label：路径不存在", LanErrorCategory.NOT_FOUND)
            }
            if (!r.isSuccessful) {
                throw LanIoException("$label：服务器错误（HTTP ${r.code}）", LanErrorCategory.SERVER_ERROR)
            }
            val contentType = r.header("Content-Type")
            if (contentType != null && !contentType.contains("xml", ignoreCase = true)) {
                // 宽松判定（text/xml|application/xml 均过；缺失 CT 不拦）——只拦 HTML
                // 登录页/网关错误页类明显非 XML 响应，解析失败由 PropfindParser 兜底
                throw LanIoException(
                    "$label：服务器响应非 XML（Content-Type=$contentType）",
                    LanErrorCategory.SERVER_ERROR,
                )
            }
            val xml = readBodyCapped(r.body, label)
            return PropfindParser.parse(xml, selfHref)
        }
    }

    /** 全量读响应体，>2MB 即抛 UNSUPPORTED（spec §5 单响应上限护栏，本类执行）。 */
    private fun readBodyCapped(body: ResponseBody?, label: String): String {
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

    // ------------------------------------------------------------ GET + Range

    /** 校验 GET/Range 响应并包装 [LanInputStream]（连接归 Response，cleanup 关闭归还池）。 */
    private fun toStream(
        response: Response,
        cfg: LanServerConfig,
        auth: DigestAuth?,
        offset: Long,
        label: String,
    ): LanInputStream {
        if (response.code == HTTP_UNAUTHORIZED) throw authFailure(label, auth)
        if (response.code == HTTP_NOT_FOUND) {
            throw LanIoException("$label：文件不存在", LanErrorCategory.NOT_FOUND)
        }
        if (response.code == HTTP_RANGE_NOT_SATISFIABLE) {
            throw LanIoException("$label：Range 超出文件末尾（offset=$offset）", LanErrorCategory.SERVER_ERROR)
        }
        if (response.code == HTTP_OK && offset > 0) {
            // 披露性错误：服务器忽略 Range 顺序发全量，LanInputStream 的 offset 定位必错位
            throw LanIoException(
                "$label：服务器不支持 Range 请求（offset=$offset 会被忽略，seek 错位），拒绝打开",
                LanErrorCategory.SERVER_ERROR,
            )
        }
        if (response.code != HTTP_OK && response.code != HTTP_PARTIAL_CONTENT) {
            throw LanIoException("$label：服务器错误（HTTP ${response.code}）", LanErrorCategory.SERVER_ERROR)
        }
        val body = response.body ?: throw LanIoException("$label：响应无实体", LanErrorCategory.SERVER_ERROR)
        val length = if (response.code == HTTP_PARTIAL_CONTENT) {
            parseContentRange(response.header("Content-Range"), offset, label)
        } else {
            // 200 且 offset==0：Content-Length 即文件总长；缺失（chunked 等罕见形态）以
            // Long.MAX_VALUE 兜底——LanInputStream 的 EOF 由 read 返回 -1 承载，不依赖 length
            body.contentLength().takeIf { it >= 0 }?.toLong() ?: Long.MAX_VALUE
        }
        val src = body.byteStream()
        return LanInputStream(
            // 顺序流：Range 已定位到 offset，fileOffset 不再参与（LanInputStream 的随机读
            // 语义对 HTTP 退化为顺序读）；EOF=read 返回 -1，流内 <=0 同化（LanInputStream KDoc 约定）；
            // 读中异常由流内 LanErrors.toIo 统一映射（SocketTimeout→TIMEOUT 等）
            readFn = { buffer, _, bufferOffset, readLength ->
                src.read(buffer, bufferOffset, readLength)
            },
            cleanup = {
                try {
                    response.close()
                } catch (ignored: Exception) {
                }
            },
            length = length,
            ownerTag = "play:${cfg.id}",
            protocolLabel = LanProtocol.WEBDAV.name,
            startOffset = offset,
        )
    }

    /** 解析 206 的 Content-Range：校验起始字节==offset（brief 钉死校验），返回文件总长。 */
    private fun parseContentRange(header: String?, offset: Long, label: String): Long {
        if (header == null) {
            throw LanIoException("$label：206 响应缺 Content-Range", LanErrorCategory.SERVER_ERROR)
        }
        val m = CONTENT_RANGE_REGEX.find(header.trim())
            ?: throw LanIoException(
                "$label：服务器 Range 响应异常（Content-Range=$header）",
                LanErrorCategory.SERVER_ERROR,
            )
        val start = m.groupValues[1].toLongOrNull()
        if (start != offset) {
            throw LanIoException(
                "$label：服务器 Range 响应异常（起始 $start ≠ 请求 offset=$offset）",
                LanErrorCategory.SERVER_ERROR,
            )
        }
        val end = m.groupValues[2].toLongOrNull()
            ?: throw LanIoException(
                "$label：服务器 Range 响应异常（Content-Range=$header）",
                LanErrorCategory.SERVER_ERROR,
            )
        val total = m.groupValues[3]
        return if (total == "*") {
            end + 1 // 服务端未声明总长：open-ended Range 下 end 即文件尾字节，+1 兜底
        } else {
            total.toLongOrNull()
                ?: throw LanIoException(
                    "$label：服务器 Range 响应异常（Content-Range=$header）",
                    LanErrorCategory.SERVER_ERROR,
                )
        }
    }

    // ------------------------------------------------------------ 认证与错误

    /** 401 → 类别化人话（区分匿名配置 / lastError 可诊断消息 / 凭据错误三态）。 */
    private fun authFailure(label: String, auth: DigestAuth?): LanIoException {
        // 局部绑定（②席 M-2）：lastError 为 @Volatile 可被并发 authenticate 覆写，
        // 多重直读存在读隙（is 判真后 as 强转读到另一实例 → CCE 劣化可诊断性）——
        // 单读快照后按局部 val 判定，smart cast 免强转与 !!
        val le = auth?.lastError
        return when {
            auth == null ->
                LanIoException(
                    "$label：服务器要求认证（当前配置为匿名访问或未提供凭据）",
                    LanErrorCategory.AUTH_FAILED,
                )
            le is LanIoException -> le // auth-int/SHA-256 等 UNSUPPORTED 原样透传
            le != null ->
                LanIoException("$label：${le.message}", LanErrorCategory.SERVER_ERROR, le)
            else ->
                // Digest/Basic 已试且服务器仍 401（循环防护放弃）——凭据本身错误
                LanIoException("$label：用户名或密码错误", LanErrorCategory.AUTH_FAILED)
        }
    }

    /** anonymous 或提供方未给凭据 → 无凭据 client；否则派生带 [DigestAuth]（绑定同源）的 client。 */
    private fun effectiveClient(cfg: LanServerConfig, originUrl: String): Pair<OkHttpClient, DigestAuth?> {
        if (cfg.anonymous) return httpClient to null
        val cred = credentials(cfg) ?: return httpClient to null
        val auth = DigestAuth(cred.first, cred.second, allowedOrigin = originUrl)
        return httpClient.newBuilder()
            .authenticator(auth)
            .followRedirects(false)
            .followSslRedirects(false)
            .build() to auth
    }

    /** 仅跟随同源且无协议降级的重定向（最多 [MAX_REDIRECTS] 跳）；跨源/降级拒绝。 */
    private fun executeSameOrigin(
        client: OkHttpClient,
        initialRequest: Request,
        originUrl: String,
        label: String,
    ): Response {
        val origin = originUrl.toHttpUrlOrNull()
            ?: throw LanIoException("$label：目标 URL 非法", LanErrorCategory.SERVER_ERROR)
        var currentReq = initialRequest
        var hops = 0
        while (true) {
            val response = client.newCall(currentReq).execute()
            if (response.code !in REDIRECT_STATUSES) return response
            val location = response.header("Location")?.trim()
            val nextUrl = if (!location.isNullOrEmpty()) currentReq.url.resolve(location) else null
            response.close()
            if (hops >= MAX_REDIRECTS) {
                throw LanIoException("$label：重定向次数超限", LanErrorCategory.SERVER_ERROR)
            }
            if (nextUrl == null || !isSameOrigin(origin, nextUrl)) {
                throw LanIoException("$label：拒绝跨源或协议降级重定向", LanErrorCategory.AUTH_FAILED)
            }
            val nextBuilder = currentReq.newBuilder().url(nextUrl)
            if (response.code == 303 && currentReq.method != "GET" && currentReq.method != "HEAD") {
                nextBuilder.method("GET", null)
            }
            currentReq = nextBuilder.build()
            hops++
        }
    }

    private fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    /**
     * 统一异常 → 类别化 [LanIoException]（沿 [LanErrors] 既有 message 模式；HTTP 语义
     * 分支本地映射——toCategoryIo 的类型表无 HTTP 分支，见类 KDoc 错误映射段）。
     */
    private inline fun <T> mapIoErrors(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: LanIoException) {
            throw e // 已类别化（401/404/2MB/Range/超限等），原样透传
        } catch (e: IllegalArgumentException) {
            // PropfindParser 畸形 XML/% 转义、URL 构造非法等：message 已是人话，保留原文
            throw LanIoException(
                "$label：${e.message ?: e.javaClass.simpleName}",
                LanErrorCategory.SERVER_ERROR,
                e,
            )
        } catch (e: IllegalStateException) {
            // PropfindParser 条目超上限（spec §5 护栏）
            throw LanIoException(
                "$label：${e.message ?: e.javaClass.simpleName}",
                LanErrorCategory.UNSUPPORTED,
                e,
            )
        } catch (e: SocketTimeoutException) {
            throw LanIoException("$label：网络超时（服务器无响应）", LanErrorCategory.TIMEOUT, e)
        } catch (e: ConnectException) {
            throw LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: UnknownHostException) {
            throw LanIoException("$label：无法解析主机名（检查主机地址）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: IOException) {
            // 含 LanIoExecutor.submit 预算超时：其消息恒含 TIMEOUT_MARKER（防漂移契约
            // 常量，T8 常量化——见 LanIoExecutor.TIMEOUT_MARKER KDoc），按 TIMEOUT 呈现；
            // 其余（SSL/连接中断等）SERVER_ERROR，保留原消息可诊断
            val isBudgetTimeout = e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true
            throw LanIoException(
                e.message?.takeIf { it.isNotBlank() } ?: "$label：网络请求失败（${e.javaClass.simpleName}）",
                if (isBudgetTimeout) LanErrorCategory.TIMEOUT else LanErrorCategory.SERVER_ERROR,
                e,
            )
        } catch (e: Exception) {
            throw LanIoException("$label：操作失败（${e.javaClass.simpleName}）", LanErrorCategory.SERVER_ERROR, e)
        }

    // ------------------------------------------------------------ 路径与 URL

    // 路径安全前置校验（spec §5 客户端侧双保险）：list/openStream 前置
    // LanPaths.requireSafe（七协议共用入口闸，W3 T2 收敛——原与 SmbBrowser 逐字重复
    // 的私有副本已合并至 domain）。

    /** 目录请求：返回（URL，selfHref）——selfHref=同形编码路径，PropfindParser 解码比对。 */
    private fun dirTarget(cfg: LanServerConfig, path: String): Pair<String, String> {
        val encoded = encodedHref(cfg, path, trailingSlash = true)
        return buildUrl(cfg, encoded) to encoded
    }

    /** 文件请求 URL（无尾斜杠）。 */
    private fun fileTarget(cfg: LanServerConfig, path: String): String =
        buildUrl(cfg, encodedHref(cfg, path, trailingSlash = false))

    /**
     * rootPath+path 叠加后逐段编码；目录带尾 '/'（RFC 4918 collection 形态，同时让
     * PropfindParser 的前缀剥离对同名前缀兄弟目录（/media vs /media2）判界安全）。
     */
    private fun encodedHref(cfg: LanServerConfig, path: String, trailingSlash: Boolean): String {
        val rel = listOf(cfg.rootPath.trim('/'), path.trim('/'))
            .filter { it.isNotEmpty() }
            .joinToString("/")
        return when {
            rel.isEmpty() -> "/"
            else -> "/" + rel.split('/').joinToString("/") { encodeSegment(it) } +
                if (trailingSlash) "/" else ""
        }
    }

    /**
     * scheme://host[:port] + 编码路径。HTTPS 判定=端口约定（类 KDoc）：
     * port==443 → https，其余 http；port<=0 省略端口（协议默认 80）。
     */
    private fun buildUrl(cfg: LanServerConfig, encodedPath: String): String {
        val scheme = if (cfg.port == HTTPS_PORT) "https" else "http"
        val authority = if (cfg.port in 1..65535) "${cfg.host}:${cfg.port}" else cfg.host
        return "$scheme://$authority$encodedPath"
    }

    /** RFC 3986 path 段百分号编码（UTF-8）：仅保留 unreserved，其余一律大写 %XX（Locale.US 防本地化数字）。 */
    private fun encodeSegment(seg: String): String {
        val bytes = seg.toByteArray(UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (UNRESERVED_CHARS.contains(c.toChar())) {
                out.append(c.toChar())
            } else {
                out.append('%').append(String.format(Locale.US, "%02X", c))
            }
        }
        return out.toString()
    }

    /** label/日志展示用端口（0=协议默认 80）。 */
    private fun webdavPort(cfg: LanServerConfig): Int = if (cfg.port in 1..65535) cfg.port else 80

    private companion object {
        const val TAG = "WebDavBrowser"

        /** 端口约定（类 KDoc）：443 → https（T10 HTTPS 开关的持久化映射）。 */
        const val HTTPS_PORT = 443

        /** spec §5 单响应 2MB 上限（PROPFIND 全量读护栏，PropfindParser 责任边界外侧）。 */
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        /** 响应体全量读分块（readBodyCapped 循环粒度）。 */
        const val READ_CHUNK_BYTES = 16 * 1024

        /** OkHttp 读空闲超时（两层超时的第二层；流式播放不限总时长，仅限停顿）。 */
        const val READ_TIMEOUT_MS = 10_000L

        const val HTTP_OK = 200
        const val HTTP_PARTIAL_CONTENT = 206
        const val HTTP_NOT_FOUND = 404
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val HTTP_UNAUTHORIZED = 401
        const val MAX_REDIRECTS = 3
        val REDIRECT_STATUSES = setOf(300, 301, 302, 303, 307, 308)

        /**
         * PROPFIND 请求体（计划钉死的元素形态 + xmlns:D 声明——前缀未绑定的文档非良构
         * XML，mod_dav/IIS 类严格服务端按 400 拒收；沿 M1 Soap.kt 出站报文声明命名空间
         * 惯例，"DAV:" 为 RFC 4918 协议标识符而非网络端点；PropfindParser 前缀无关解析
         * 与出站声明与否解耦）。
         */
        const val PROPFIND_BODY =
            "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:resourcetype/>" +
                "<D:getlastmodified/><D:getcontentlength/></D:prop></D:propfind>"

        /** 206 Content-Range：`bytes start-end/total`（total 可为 '*'；单段 Range）。 */
        val CONTENT_RANGE_REGEX = Regex("""(?i)bytes\s+(\d+)-(\d+)/(\S+)""")

        /** RFC 3986 unreserved（百分号编码保留字符集）。 */
        const val UNRESERVED_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~"
    }
}

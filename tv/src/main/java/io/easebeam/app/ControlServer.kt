package io.easebeam.app

import android.util.Log
import io.easebeam.app.companion.CompanionApiHandler
import io.easebeam.domain.upnp.LastChange
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 手写 raw socket HTTP 服务器：UPnP 设备描述 / SCPD / SOAP 控制 / GENA 订阅的统一传输层。
 *
 * 为什么手写（spec D1）：NanoHTTPD 等库的动词白名单收不了 SUBSCRIBE/UNSUBSCRIBE，
 * GENA 走不通——raw socket、任意动词直接解析正是本组件存在的目的（brief）。
 *
 * 路由表（brief）：
 * - GET/HEAD /desc.xml → descXml()；
 * - GET/HEAD /scpd/{AVT|RCS|CM}.xml → scpd(name)（大小写不敏感；null → 404）；
 * - POST /ctl/{AVT|RCS|CM} → router.handle（SOAPACTION 头 + body 透传）；
 * - SUBSCRIBE/UNSUBSCRIBE /evt/{AVT|RCS|CM} → GENA（fix 轮裁决③：CM 接受订阅，
 *   订阅即回一次性初始事件——三个 sendEvents=yes 变量的静态当前值；静态能力声明
 *   无状态变化，CM 不做后续广播）。
 *
 * GENA 规则（brief）：新订阅（无 SID）要求 NT=upnp:event（否则 400）、CALLBACK 尖括号
 * 包裹的 host 私网校验（非私网 → 412）、TIMEOUT Second-x clamp 60..86400（infinite → 1800）；
 * 响应头 SID + TIMEOUT 先回，随后 dispatchInitial SEQ 0 初始事件（AVT 用当前 session 渲染
 * LastChange.avt，RCS 用当前音量渲染 LastChange.rcs，CM 渲染三个静态变量）。续订
 * （带 SID 无 CALLBACK）→ renew，未知 SID → 400。UNSUBSCRIBE → unregister → 200（无 SID → 400）。
 *
 * 解析限制（spec §7）：head 16KB / body 256KB / soTimeout 10s，超限即 400 断开；
 * 请求行方法与头名大小写不敏感；报文仅支持 Content-Length（DLNA sender 事实标准，
 * Transfer-Encoding: chunked → 400）；Expect: 100-continue 按规范先回 100 再收 body。
 * 每个响应均带 Connection: close，一连接一请求。
 *
 * 线程模型（spec §3，fix 轮 I-3 调整）：ctl-accept 单接收线程 + 有界连接池
 * （core 8 / max 32，SynchronousQueue 直递无内部队列，空闲线程 60s 回收）：并发连接
 * 超过 32 即拒绝——直接关闭该 socket 并记日志（防数千慢连接耗尽线程/内存）；
 * SOAP 在连接线程同步完成后写回；GENA 初始事件的网络推送由 SubscriptionRegistry 的
 * 单派发线程异步完成（响应先回、事件后派）。
 * 解析设 30s 总预算墙（独立于单次 read 的 soTimeout=10s；fix 轮 3 M-b 将其硬化为
 * 真 30s 封顶：head 逐字节、body 逐 read 调用做预算检查并把每次 read 的 soTimeout
 * 设为 min(10s, 剩余预算)——slowloris 式滴水字节流在预算内被切断，不存在跨预算的
 * 检查窗口）。
 * 响应写出不做写超时（零窗口对端可挂住连接线程的写路径）——暴露面上限 = 池上限 32
 * 且 Connection: close 一连接一请求，可接受，不引入 NIO（fix 轮 I-3③ 裁定）。
 * start()/stop() @Synchronized 串行化，网络重绑路径 = stop → start（同 SsdpAgent 模式）；
 * 接收线程以 "running && !本会话server.isClosed" 为退出条件（会话护栏防重绑自旋）。
 */
class ControlServer(
    private val descXml: () -> String,
    private val scpd: (String) -> String?,
    private val router: SoapRouter,
    private val registry: SubscriptionRegistry,
    private val companionHandler: CompanionApiHandler? = null,
) {

    @Volatile
    private var running = false

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    /** 存量连接跟踪：stop() 时统一关闭，避免线程在 soTimeout 内滞留 */
    private val liveConnections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    /** 单来源 IP 活跃连接计数（A-5）：防单台设备打满 MAX_CONNECTIONS=32 池 */
    private val activeConnectionsPerIp = HashMap<String, Int>()

    /**
     * 绑定并开始监听：优先 49152（reuseAddress + 有限退避重试防 rebind 竞态），持续占用则回退 ephemeral 端口。
     * @return 实际监听端口；已在运行时幂等返回当前端口；完全失败（无网络等）返回 -1。
     */
    @Synchronized
    fun start(): Int {
        if (running) return server?.localPort ?: -1
        val bound = bindPreferredOrEphemeral(PREFERRED_PORT) ?: return -1
        val exec: ExecutorService = ThreadPoolExecutor(
            CORE_CONNECTIONS, MAX_CONNECTIONS,
            IDLE_THREAD_KEEPALIVE_SEC, TimeUnit.SECONDS,
            // 直递队列（无内部缓冲）：并发连接 > MAX_CONNECTIONS 时 execute 立即拒绝
            // （默认 AbortPolicy 抛 RejectedExecutionException），由 acceptLoop 关闭该 socket
            SynchronousQueue(),
            { r -> Thread(r, "ctl-conn").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) } // 空闲线程 60s 回收，闲时零常驻
        server = bound
        pool = exec
        running = true
        val t = Thread({ acceptLoop(bound, exec) }, "ctl-accept").apply {
            isDaemon = true
            start()
        }
        acceptThread = t
        Log.i(TAG, "ControlServer started on port ${bound.localPort}")
        return bound.localPort
    }

    /** 退场：关 server socket → 关全部存量连接 → 有界等待 accept 线程与线程池释放。幂等；未启动为 no-op。 */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        runCatching { server?.close() }
        server = null
        for (sock in liveConnections) runCatching { sock.close() }
        liveConnections.clear()
        val t = acceptThread
        acceptThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(STOP_DRAIN_MS) }
        }
        val exec = pool
        pool = null
        if (exec != null) {
            exec.shutdownNow()
            runCatching { exec.awaitTermination(STOP_DRAIN_MS, TimeUnit.MILLISECONDS) }
        }
        Log.i(TAG, "ControlServer stopped")
    }

    // ---- 接收与分发 ----

    private fun acceptLoop(serverSocket: ServerSocket, exec: ExecutorService) {
        // 会话护栏（同 SsdpAgent I-1）：stop→start 重绑后，旧线程按本会话 socket 判定退出
        while (running && !serverSocket.isClosed) {
            val sock = try {
                serverSocket.accept()
            } catch (_: Throwable) {
                if (!running || serverSocket.isClosed) break
                try {
                    Thread.sleep(ACCEPT_ERROR_BACKOFF_MS) // 罕见的瞬时 accept 失败：退避防自旋
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            if (!running) {
                runCatching { sock.close() }
                break
            }
            val peerIpKey = sock.inetAddress?.let { Net.normalizeAddressKey(it) }
            if (peerIpKey != null && !tryAcquireIpSlot(peerIpKey)) {
                Log.w(TAG, "connection rejected (per-IP cap max=$MAX_CONNECTIONS_PER_IP): $peerIpKey")
                runCatching { sock.close() }
                continue
            }
            // 入池前先登记到 liveConnections 并复查 running，防止 stop() 遗漏刚 accept 但尚未进入 handleConnection 的 socket
            liveConnections.add(sock)
            if (!running) {
                liveConnections.remove(sock)
                if (peerIpKey != null) releaseIpSlot(peerIpKey)
                runCatching { sock.close() }
                break
            }
            var submitted = false
            try {
                exec.execute { handleConnection(sock, peerIpKey) }
                submitted = true
            } catch (_: RejectedExecutionException) {
                // 池满（并发连接超上限，fix 轮 I-3 拒绝路径）或 stop() 竞态：直接关闭该连接
                Log.w(TAG, "connection rejected (pool full max=$MAX_CONNECTIONS or stopping): $peerIpKey")
            } finally {
                if (!submitted) {
                    liveConnections.remove(sock)
                    if (peerIpKey != null) releaseIpSlot(peerIpKey)
                    runCatching { sock.close() }
                }
            }
        }
    }

    internal fun tryAcquireIpSlot(ipKey: String): Boolean = synchronized(activeConnectionsPerIp) {
        val current = activeConnectionsPerIp[ipKey] ?: 0
        if (current >= MAX_CONNECTIONS_PER_IP) return@synchronized false
        activeConnectionsPerIp[ipKey] = current + 1
        true
    }

    internal fun releaseIpSlot(ipKey: String) = synchronized(activeConnectionsPerIp) {
        val current = activeConnectionsPerIp[ipKey] ?: return@synchronized
        if (current <= 1) {
            activeConnectionsPerIp.remove(ipKey)
        } else {
            activeConnectionsPerIp[ipKey] = current - 1
        }
    }

    internal fun activeIpCount(ipKey: String): Int = synchronized(activeConnectionsPerIp) {
        activeConnectionsPerIp[ipKey] ?: 0
    }

    private fun handleConnection(sock: Socket, peerIpKey: String?) {
        liveConnections.add(sock)
        try {
            sock.soTimeout = IO_TIMEOUT_MS
            sock.tcpNoDelay = true
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            // fix 轮 I-3② + 轮 3 M-b：解析总预算墙（30s，自本连接处理开始计）——
            // parseRequest 逐字节（head）/逐 read 调用（body）做预算检查并自适应设置
            // soTimeout=min(10s, 剩余预算)，真 30s 封顶；slowloris 式滴水字节流
            // （每 9.9s 送 1 字节）在预算内被切断
            val parseDeadline = System.nanoTime() + PARSE_TOTAL_BUDGET_NANOS
            val req = try {
                parseRequest(sock, input, out, parseDeadline)
            } catch (_: SocketTimeoutException) {
                null // 预算耗尽或单次 read 超时：400 断开（spec §7）
            }
            if (req == null) {
                writeStatus(out, 400, "Bad Request")
            } else {
                route(out, req, sock.inetAddress)
            }
        } catch (t: Throwable) {
            // 客户端中途断开 / stop() 竞态关闭 socket：预期内
            Log.d(TAG, "connection error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            liveConnections.remove(sock)
            if (peerIpKey != null) releaseIpSlot(peerIpKey)
            runCatching { sock.close() }
        }
    }

    // ---- 请求解析 ----

    /** 已解析请求：method 大写、path 去掉 query、头名小写（同名头首个生效）、body 原始字节。 */
    private class Request(
        val method: String,
        val path: String,
        val hasQuery: Boolean,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /**
     * 解析请求头与报文体。返回 null 表示拒绝（超限/畸形/中断/超时/超总预算墙），
     * 调用方回 400。head 逐字节读到 CRLFCRLF（或裸 LFLF）终止符；body 按
     * Content-Length 精确读满。
     *
     * fix 轮 3 M-b：总预算墙真 30s 封顶——逐字节（head）/逐 read 调用（body）检查
     * 剩余预算，并把每次 read 的 soTimeout 设为 min(10s, 剩余预算)：任何一次阻塞读
     * 都不可能越过预算墙（fix 轮 2 的 64 字节粒度存在 slowloris 场景 overrun 放大
     * 窗口：预算耗尽后最多还可送 63 字节 × 9.9s ≈ 10 分钟）。
     */
    private fun parseRequest(sock: Socket, input: BufferedInputStream, out: OutputStream, deadline: Long): Request? {
        // 预算检查 + 自适应单次读超时：预算耗尽直接抛（handleConnection 统一回 400）
        fun armRead() {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0) throw SocketTimeoutException("parse budget exhausted")
            sock.soTimeout = minOf(IO_TIMEOUT_MS.toLong(), remainingMs).toInt()
        }
        // 1) head，上限 16KB
        val head = ByteArray(HEADER_LIMIT_BYTES)
        var n = 0
        var terminated = false
        while (n < head.size) {
            armRead() // 逐字节预算检查（M-b：nanoTime 调用 ~16K 次，亚毫秒级成本可忽略）
            val b = input.read()
            if (b < 0) return null // 连接中断
            head[n++] = b.toByte()
            val endedBareLf = n >= 2 && head[n - 1].toInt() == LF_BYTE && head[n - 2].toInt() == LF_BYTE
            val endedCrLfLfCr = n >= 4 &&
                head[n - 1].toInt() == LF_BYTE && head[n - 2].toInt() == CR_BYTE &&
                head[n - 3].toInt() == LF_BYTE && head[n - 4].toInt() == CR_BYTE
            if (endedBareLf || endedCrLfLfCr) {
                terminated = true
                break
            }
        }
        if (!terminated) return null // 16KB 内无终止符 → 超限

        val headText = String(head, 0, n, Charsets.ISO_8859_1)
        val lines = headText.replace("\r\n", "\n").split('\n').filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        // 2) 请求行：METHOD SP TARGET [SP VERSION]；方法大小写不敏感
        val requestLine = lines[0].trim()
        val sp1 = requestLine.indexOf(' ')
        if (sp1 <= 0) return null
        val method = requestLine.substring(0, sp1).trim().uppercase()
        val target = requestLine.substring(sp1 + 1).trim().substringBefore(' ')
        if (target.isEmpty()) return null
        val qIdx = target.indexOf('?')
        val hasQuery = qIdx >= 0
        val path = if (hasQuery) target.substring(0, qIdx) else target

        // 3) 头：头名大小写不敏感（统一小写键）
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers.putIfAbsent(line.substring(0, colon).trim().lowercase(), line.substring(colon + 1).trim())
        }

        // 4) body：仅 Content-Length（DLNA sender 事实标准）；chunked 不支持 → 400
        if (headers.containsKey("transfer-encoding")) return null
        val rawContentLength = headers["content-length"]
        val contentLength = if (rawContentLength == null) {
            0
        } else {
            rawContentLength.toIntOrNull() ?: return null
        }
        val companionLimit = CompanionApiHandler.bodyLimitForPath(path.lowercase())
        val bodyLimit = if (companionLimit > 0) companionLimit else BODY_LIMIT_BYTES
        if (contentLength < 0 || contentLength > bodyLimit) return null
        if (contentLength > 0 && headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            // 规范行为：先回 100 再收 body（部分 HTTP 客户端大 body 时等待此响应）
            out.write(CONTINUE_RESPONSE.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            armRead() // 逐 read 调用预算检查（chunk 粒度下的最细检查点）
            val r = input.read(body, read, contentLength - read)
            if (r < 0) return null // 客户端声明的 body 没发够 → 拒绝
            read += r
        }
        return Request(method, path, hasQuery, headers, body)
    }

    // ---- 路由 ----

    private fun route(out: OutputStream, req: Request, peerAddress: InetAddress?) {
        val pathKey = req.path.lowercase()
        if (pathKey.startsWith(CompanionApiHandler.PATH_PREFIX)) {
            val handler = companionHandler
            if (handler == null) {
                writeStatus(out, 404, "Not Found")
            } else {
                val resp = handler.handle(req.method, req.path, req.hasQuery, req.headers, req.body, peerAddress)
                writeJson(out, resp.status, resp.reason, resp.jsonBody)
            }
            return
        }
        when {
            (req.method == "GET" || req.method == "HEAD") && pathKey == DESC_PATH ->
                writeXml(out, headOnly = req.method == "HEAD", descXml())

            (req.method == "GET" || req.method == "HEAD") &&
                pathKey.startsWith(SCPD_PREFIX) && pathKey.endsWith(SCPD_SUFFIX) -> {
                val name = pathKey.removePrefix(SCPD_PREFIX).removeSuffix(SCPD_SUFFIX).uppercase()
                val xml = if (name in SCPD_NAMES) scpd(name) else null
                if (xml != null) writeXml(out, headOnly = req.method == "HEAD", xml)
                else writeStatus(out, 404, "Not Found")
            }

            req.method == "POST" && CONTROL_PATHS.containsKey(pathKey) -> {
                val resp = router.handle(
                    CONTROL_PATHS.getValue(pathKey),
                    req.headers["soapaction"],
                    String(req.body, Charsets.UTF_8),
                )
                val statusLine = if (resp.contains("<s:Fault>")) {
                    "HTTP/1.1 500 Internal Server Error\r\n"
                } else {
                    "HTTP/1.1 200 OK\r\n"
                }
                writeXml(out, headOnly = false, resp, statusLine = statusLine)
            }

            req.method == "SUBSCRIBE" && EVENT_PATHS.containsKey(pathKey) ->
                handleSubscribe(out, req, EVENT_PATHS.getValue(pathKey), peerAddress)

            req.method == "UNSUBSCRIBE" && EVENT_PATHS.containsKey(pathKey) -> {
                val sid = req.headers["sid"]?.trim()
                if (sid.isNullOrEmpty()) {
                    writeStatus(out, 400, "Bad Request")
                } else {
                    registry.unregister(sid)
                    writeStatus(out, 200, "OK")
                }
            }

            // 其它一切未知路径/动词组合
            else -> writeStatus(out, 404, "Not Found")
        }
    }

    // ---- GENA 订阅 ----

    /**
     * SUBSCRIBE 处理。新订阅（无 SID）：NT 必须 upnp:event（否则 400）；CALLBACK 取第一个
     * 尖括号包裹的 URL（GENA 允许多 URL），解析失败 → 400，host 非私网 → 412；TIMEOUT
     * clamp 60..86400 / infinite → 1800。响应（SID + TIMEOUT）先回，随后 dispatchInitial
     * 相应的 SEQ 0 初始事件（brief 时序）。续订（带 SID）：不得再带 CALLBACK（GENA 规定，
     * 否则 400）；renew 失败（未知 SID）→ 400。
     */
    private fun handleSubscribe(
        out: OutputStream,
        req: Request,
        service: String,
        peerAddress: InetAddress?,
    ) {
        val sid = req.headers["sid"]?.trim()
        val callback = req.headers["callback"]?.trim()
        val timeoutSec = parseTimeout(req.headers["timeout"])

        if (!sid.isNullOrEmpty()) {
            if (!callback.isNullOrEmpty()) {
                writeStatus(out, 400, "Bad Request") // 续订不允许重发 CALLBACK
                return
            }
            if (registry.renew(sid, timeoutSec)) writeSubscribeOk(out, sid, timeoutSec)
            else writeStatus(out, 400, "Bad Request")
            return
        }

        // ---- 新订阅 ----
        val nt = req.headers["nt"]?.trim()
        if (nt == null || !nt.equals("upnp:event", ignoreCase = true)) {
            writeStatus(out, 400, "Bad Request")
            return
        }
        val url = parseCallback(callback)
        if (url == null) {
            writeStatus(out, 400, "Bad Request")
            return
        }
        val host = url.host ?: ""
        val pinned = if (peerAddress != null) {
            Net.resolvePinnedPrivateCallbackAddress(host, peerAddress)
        } else {
            Net.resolvePrivateCallbackAddress(host)
        }
        if (pinned == null) {
            writeStatus(out, 412, "Precondition Failed")
            return
        }
        val newSid = try {
            registry.register(service, url, timeoutSec, peerAddress)
        } catch (_: IllegalArgumentException) {
            // registry 入口防御拒绝（正常路径不会到这：上面已 412 过）
            writeStatus(out, 412, "Precondition Failed")
            return
        } catch (_: IllegalStateException) {
            // 订阅表满或单 IP 配额满（fix 轮 I-2① / A-5）：过载语义 503
            Log.w(TAG, "subscription rejected: table/per-IP full, service=$service")
            writeStatus(out, 503, "Service Unavailable")
            return
        }
        writeSubscribeOk(out, newSid, timeoutSec)

        // 初始事件 payload（响应已回，推送由 registry 单派发线程异步完成）：
        // AVT 用当前 session 渲染 LastChange.avt；RCS 用当前音量渲染 LastChange.rcs；
        // CM 回一次性静态初始事件（fix 轮裁决③），此后无广播。
        val payload = when (service) {
            "AVT" -> router.session.let { s ->
                LastChange.avt(
                    s.state, s.uri, s.uriMetadata, s.title,
                    s.durationMs(), s.positionMs(), s.transportActions(),
                )
            }
            "RCS" -> LastChange.rcs(router.volume.volume, router.volume.muted)
            "CM" -> buildCmInitialEvent()
            else -> null
        } ?: return
        registry.dispatchInitial(service, payload)
    }

    /**
     * CM 的 GENA 一次性初始事件（SEQ 0）：propertyset 包含 CM SCPD 中全部三个
     * sendEvents=yes 状态变量的当前值——SourceProtocolInfo=""（空）、
     * SinkProtocolInfo=SINK_PROTOCOL_INFO（与 SoapRouter.GetProtocolInfo 共享同一
     * 常量，不复制第二份）、CurrentConnectionIDs="0"。变量名与 T3 SCPD 的
     * stateVariable 一致；三个值均为静态能力声明，无状态变化 → 不做后续广播
     * （新订阅者永远拿到相同 payload，registry 按 lastPayload 对旧订阅者 dedup）。
     *
     * propertyset 信封结构与 domain LastChange 的 propertyset 相同（domain 无 CM
     * builder 且按禁令不可改动，故按同一 XML 结构在 app 侧拼接；urn ns 为协议
     * 标识符非网络端点，grep 豁免口径不受影响）；变量值经 domain LastChange.escape
     * 转义后写入（Sink 清单仅含星号/冒号/逗号等安全字符，转义为恒等操作，统一走
     * 转义防疏漏）。
     */
    private fun buildCmInitialEvent(): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
            "<e:property><SourceProtocolInfo>${LastChange.escape("")}</SourceProtocolInfo></e:property>" +
            "<e:property><SinkProtocolInfo>${LastChange.escape(SINK_PROTOCOL_INFO)}</SinkProtocolInfo></e:property>" +
            "<e:property><CurrentConnectionIDs>${LastChange.escape("0")}</CurrentConnectionIDs></e:property>" +
            "</e:propertyset>"
    }

    /** CALLBACK 头 → URL：取第一个尖括号包裹项，仅接受协议为 http 的绝对 URL（host 非空）。 */
    private fun parseCallback(header: String?): URL? {
        if (header.isNullOrEmpty()) return null
        val start = header.indexOf('<')
        val end = header.indexOf('>')
        if (start < 0 || end <= start + 1) return null
        val spec = header.substring(start + 1, end).trim()
        if (spec.isEmpty()) return null
        val url = try {
            URL(spec)
        } catch (_: Exception) {
            return null
        }
        if (url.protocol != "http") return null
        if (url.host.isNullOrBlank()) return null
        return url
    }

    /** TIMEOUT 头：Second-x → clamp 60..86400；Second-infinite / infinite / 缺失 / 畸形 → 1800。 */
    private fun parseTimeout(header: String?): Int {
        val v = header?.trim()
        if (v.isNullOrEmpty()) return DEFAULT_TIMEOUT_SEC
        val stripped = if (v.length > TIMEOUT_PREFIX.length &&
            v.substring(0, TIMEOUT_PREFIX.length).equals(TIMEOUT_PREFIX, ignoreCase = true)
        ) {
            v.substring(TIMEOUT_PREFIX.length)
        } else {
            v
        }
        if (stripped.isEmpty() || stripped.equals("infinite", ignoreCase = true)) return DEFAULT_TIMEOUT_SEC
        val n = stripped.toIntOrNull() ?: return DEFAULT_TIMEOUT_SEC
        return n.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
    }

    // ---- 响应写出 ----

    private fun writeResponse(out: OutputStream, statusLine: String, headers: String, body: ByteArray?, headOnly: Boolean) {
        out.write((statusLine + headers + "\r\n").toByteArray(Charsets.ISO_8859_1))
        if (body != null && !headOnly) out.write(body)
        out.flush()
    }

    private fun writeStatus(out: OutputStream, code: Int, reason: String) {
        writeResponse(
            out,
            "HTTP/1.1 $code $reason\r\n",
            "CONTENT-LENGTH: 0\r\nCONNECTION: close\r\n",
            body = null,
            headOnly = false,
        )
    }

    /** SUBSCRIBE 成功响应：响应头 SID + TIMEOUT（brief）。 */
    private fun writeSubscribeOk(out: OutputStream, sid: String, timeoutSec: Int) {
        writeResponse(
            out,
            "HTTP/1.1 200 OK\r\n",
            "SID: $sid\r\nTIMEOUT: Second-$timeoutSec\r\nCONTENT-LENGTH: 0\r\nCONNECTION: close\r\n",
            body = null,
            headOnly = false,
        )
    }

    /** XML 响应（desc/SCPD/SOAP）：CONTENT-TYPE text/xml + CONTENT-LENGTH；HEAD 不带 body。 */
    private fun writeXml(
        out: OutputStream,
        headOnly: Boolean,
        xml: String,
        statusLine: String = "HTTP/1.1 200 OK\r\n",
    ) {
        val body = xml.toByteArray(Charsets.UTF_8)
        writeResponse(
            out,
            statusLine,
            "CONTENT-TYPE: $XML_CONTENT_TYPE\r\nCONTENT-LENGTH: ${body.size}\r\nCONNECTION: close\r\n",
            body = body,
            headOnly = headOnly,
        )
    }

    /** JSON 响应（companion-v1）：UTF-8 + Content-Length + Connection: close。 */
    private fun writeJson(out: OutputStream, status: Int, reason: String, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        writeResponse(
            out,
            "HTTP/1.1 $status $reason\r\n",
            "CONTENT-TYPE: $JSON_CONTENT_TYPE\r\nCONTENT-LENGTH: ${body.size}\r\nCONNECTION: close\r\n",
            body = body,
            headOnly = false,
        )
    }

    internal companion object {
        const val TAG = "ControlServer"

        const val PREFERRED_PORT = 49152
        const val BACKLOG = 50
        const val BIND_MAX_ATTEMPTS = 4
        const val BIND_RETRY_BACKOFF_MS = 50L
        const val STOP_DRAIN_MS = 200L

        /**
         * T13 端口粘性绑定：先以 `reuseAddress=true` 绑定 [preferredPort]，遇瞬时
         * [BindException]（rebind 时旧 socket 尚未完全释放）做有界退避重试；持续占用或
         * 其他异常则回退 ephemeral 端口，全部失败返回 null。
         */
        internal fun bindPreferredOrEphemeral(
            preferredPort: Int = PREFERRED_PORT,
            maxAttempts: Int = BIND_MAX_ATTEMPTS,
            retryDelayMs: Long = BIND_RETRY_BACKOFF_MS,
        ): ServerSocket? {
            var lastError: Throwable? = null
            for (attempt in 1..maxAttempts.coerceAtLeast(1)) {
                val candidate = ServerSocket()
                try {
                    candidate.reuseAddress = true
                    candidate.bind(InetSocketAddress(preferredPort), BACKLOG)
                    if (attempt > 1) {
                        Log.i(TAG, "ControlServer rebound preferred port $preferredPort on attempt $attempt")
                    }
                    return candidate
                } catch (e: BindException) {
                    lastError = e
                    runCatching { candidate.close() }
                    if (attempt < maxAttempts && retryDelayMs > 0L) {
                        try {
                            Thread.sleep(retryDelayMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { candidate.close() }
                    break
                }
            }
            Log.i(
                TAG,
                "port $preferredPort occupied, falling back to ephemeral: ${lastError?.javaClass?.simpleName}",
            )
            return try {
                ServerSocket(0)
            } catch (t2: Throwable) {
                Log.w(TAG, "ControlServer bind failed: ${t2.javaClass.simpleName}: ${t2.message}")
                null
            }
        }
        const val HEADER_LIMIT_BYTES = 16 * 1024
        const val BODY_LIMIT_BYTES = 256 * 1024
        const val IO_TIMEOUT_MS = 10_000
        const val ACCEPT_ERROR_BACKOFF_MS = 200L

        // ---- fix 轮 I-3 ----
        /** 连接池核心/上限线程数：直递拒绝制，上限即"同时服务的最大连接数" */
        const val CORE_CONNECTIONS = 8
        const val MAX_CONNECTIONS = 32
        const val MAX_CONNECTIONS_PER_IP = 8
        const val IDLE_THREAD_KEEPALIVE_SEC = 60L

        /** 请求解析总预算（读头+读体合计）：独立于单次 read 的 soTimeout，防滴水慢速攻击 */
        val PARSE_TOTAL_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(30)

        const val CR_BYTE = 13
        const val LF_BYTE = 10

        const val DESC_PATH = "/desc.xml"
        const val SCPD_PREFIX = "/scpd/"
        const val SCPD_SUFFIX = ".xml"
        const val MIN_TIMEOUT_SEC = 60
        const val MAX_TIMEOUT_SEC = 86_400
        const val DEFAULT_TIMEOUT_SEC = 1800
        const val TIMEOUT_PREFIX = "second-"

        val SCPD_NAMES = setOf("AVT", "RCS", "CM")
        val CONTROL_PATHS = mapOf("/ctl/avt" to "AVT", "/ctl/rcs" to "RCS", "/ctl/cm" to "CM")
        val EVENT_PATHS = mapOf("/evt/avt" to "AVT", "/evt/rcs" to "RCS", "/evt/cm" to "CM")

        const val CONTINUE_RESPONSE = "HTTP/1.1 100 Continue\r\n\r\n"
        const val XML_CONTENT_TYPE = "text/xml; charset=\"utf-8\""
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    }
}

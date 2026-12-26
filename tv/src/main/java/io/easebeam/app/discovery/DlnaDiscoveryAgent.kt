package io.easebeam.app.discovery

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import io.easebeam.app.Net
import io.easebeam.app.lan.DlnaDescriptionParser
import io.easebeam.app.lan.LanIoExecutor
import io.easebeam.app.lan.readXmlBodyCapped
import io.easebeam.domain.ssdp.Ssdp
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MalformedURLException
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.Charset
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * DLNA SSDP M-SEARCH 发现载体（spec §3.1 DiscoveryAgent 行 / §3.3 F22 自持 MulticastLock /
 * M2-W2 Task 7）：3s 预算窗口内发 M-SEARCH、收单播应答、逐台 GET 设备描述后经 [search] 的
 * onFound 渐进回调。ST 策略（Task 7 裁决）：`MediaServer:1` 与 `MediaServer:2` 两条各发
 * 一次（间隔 500ms）——v1 覆盖绝大多数存量设备、v2 覆盖新栈；不用 `ssdp:all`（应答洪泛
 * 拖长窗口且混入非 MediaServer 目标）。MX=2：v2 于 t≈0.5s 错峰发出，MX=2 使其最晚应答
 * 2.5s 仍落 3s 收包窗内（MX=3 会把 v2 应答截在窗外——算术披露见 MX_SECONDS，①席 M-2）。
 *
 * 发现源身份（spec §3.5/§3.6 裁决）：DLNA 发现设备是「免添加发现源」——本类只产出
 * [DiscoveredDevice] 供 UI（Task 10）展示，**不写 ServerStore/LanSessionRegistry**；播放
 * 走 res URL 直连（http 伪装栈路由），不经 lan://（D-M2-3）。
 *
 * 线程模型：
 * - dlna-discovery-recv 守护线程：窗口内发 M-SEARCH（t=0 ST:1、t=500ms ST:2）+ 收包解析
 *   + USN+Location 去重 + 派发描述拉取；绝不在收包线程做 HTTP；
 * - dlna-discovery-desc 守护线程（每台新设备一个）：阻塞等待 [LanIoExecutor.submit] 的
 *   描述 GET 结果（实际 HTTP 在 io 池执行，受 LIST_TIMEOUT_MS 提交预算兜底），完成后
 *   **在后台线程回调 onFound**——UI 线程切换由调用方做（runOnUiThread）；
 * - search()/stop() 已 @Synchronized 串行化，可从任意线程调用；running 中再 search
 *   =先 stop 再开新窗口（T10 MENU 重扫语义），旧窗口 onDone 不触发。
 *
 * 连接所有权（spec §3.3 第三类所有权的 DLNA 侧）：扫描 socket+MulticastLock+在途描述
 * GET 全部随本类生命周期——预算到点或 [stop]（页面退出取消，§3.3 浏览动作可取消语义）
 * 即关 socket/放锁；在途描述 GET 由 io.submit 提交预算兜底自尽。预算到点收尾：关
 * socket → **有界等待 ≤2s** 在途描述 GET（让其 onFound 送达）→ **锁内窗口身份复核**
 * （收尾裁决键=window 身份，①席 I-1）：复核前新 search() 已开新窗 → 旧会话静默退场
 * （不置收尾位、不窒息新窗、不触发旧 onDone）；复核前 [stop] 已介入置收尾位 → 按取消
 * 语义同样不触发 onDone；复核通过才置收尾位 → onDone。收尾位之后迟到的拉取/回调一律
 * 丢弃（onDone 之后不再 onFound）。[stop] 为页面退出即时取消：不等在途、迟到回调丢弃、
 * **不触发 onDone**（含收尾等待期间介入——即时置收尾位截断在途回调）。
 * **已披露例外（T10 消费契约，①席 M-4）**：stop→立即重扫路径下，旧窗口 desc 线程的
 * 收尾位检查若恰落在新 search() 复位收尾位=false 之后，可携旧窗口引用投递一次 onFound
 * （同设备新旧窗口各投一次，数据良性）——UI 侧须按 UDN 去重行。
 *
 * 端口策略：socket 绑定**短暂端口**而非 1900——本进程渲染器 SsdpAgent 常驻 1900
 * （MulticastSocket 默认 SO_REUSEADDR 下双绑 1900 会让两 socket 争抢单播应答路由）；
 * M-SEARCH 应答为单播回源端口，无需 join 组播组（出向组播发送不需成员资格）。出向
 * 接口按 SsdpAgent 同款 pickInterface 惯例（Net.primaryLanIp 所在 NIC）。
 *
 * MulticastLock（§3.3 F22）：自申请/自释放（搜索窗口内持有，Wi-Fi 多播锁；以太网场景
 * 无害）——不依赖接收服务是否运行。Context 经构造注入（传 applicationContext），
 * null（纯 JVM 测试环境）时跳过锁申请：M-SEARCH 应答为单播，锁缺失仅影响极少数
 * 组播应答形态的设备。
 *
 * 去重与过滤：ST 含 "MediaServer" 才收（大小写无关）；USN+Location 键去重（同设备对
 * v1/v2 两查各答一次）；单设备描述 GET 失败（非 2xx/超时/畸形 XML）静默跳过——尽力
 * 而为语义；缺 friendlyName 或 ContentDirectory controlURL 的设备不上屏（无可用浏览/
 * 播放面）。
 *
 * 描述解析/2MB 读护栏复用 app.lan 包 internal 共享实现（DlnaDescriptionParser/
 * readXmlBodyCapped，同模块内可见——两新文件约束下的单源）。
 */
class DlnaDiscoveryAgent(
    private val io: LanIoExecutor,
    private val budgetMs: Long = 3_000,
    /** 仅用于自持 MulticastLock（applicationContext）；null（纯 JVM 测试）时跳过锁申请。 */
    private val context: Context? = null,
) {

    /** 发现结果行（Task 10 列表态 DLNA_DEVICE 行模型；friendlyName/controlUrl 缺失的设备不产出）。 */
    data class DiscoveredDevice(
        val friendlyName: String,
        val locationUrl: String,
        val controlUrl: String,
        val udn: String,
        val ip: String,
    )

    /**
     * 单次搜索窗口的资源持有（socket+锁+本窗两 map——防 stop/重扫竞态误释放新窗口资源）。
     * seen/inFlight 为**窗口作用域**（②席 M-1）：desc 线程失败路径的 finally 清理只能动
     * 本窗 map，跨窗时序（W1 慢拉取失败 × MENU 重扫 × W2 同设备再应答）不再清掉新窗在途
     * 标记导致漏屏；状态分组随 Window 自洽，search 开窗即得全新 map（无需手工 clear）。
     */
    private class Window(
        val sock: MulticastSocket,
        val lock: WifiManager.MulticastLock?,
    ) {
        /** 本窗口 USN+Location 去重键（同设备对 v1/v2 两查各答一次）。 */
        val seen = ConcurrentHashMap<String, Boolean>()

        /** 本窗口在途描述拉取键（预算收尾有界等待的依据）。 */
        val inFlight = ConcurrentHashMap<String, Boolean>()
    }

    /**
     * 窗口活动标志。不变量：`running ⇔ window ≠ null`——两者仅在 monitor（this）内同步
     * 翻转（search 开窗置 true、stop/finish 收窗置 false），锁外读到的组合只会是
     * 「running && window≠null」或「!running && window==null」之一（②席 I-5）。
     */
    @Volatile
    private var running = false

    /** 收尾位：置位后迟到的描述拉取/onFound 一律丢弃（类 KDoc 预算收尾语义）。 */
    @Volatile
    private var finished = false

    /** finish 的 drain 等待期标记：[stop] 在此期间介入可即时置收尾位（I-1 时序③）。 */
    @Volatile
    private var draining = false

    /**
     * 当前搜索窗口资源（socket/锁/本窗两 map，见 [Window]）；null=无活动窗口。
     * **收尾裁决键**（①席 I-1）：finish 护栏置 null 后锁外 drain，结束后锁内复核
     * `window != null` 即新窗已开 → 旧会话静默退场（不置收尾位、不触发旧 onDone）。
     */
    @Volatile
    private var window: Window? = null

    @Volatile
    private var ownAddresses: Set<InetAddress> = emptySet()

    private val group: InetAddress by lazy { InetAddress.getByName(Ssdp.MULTICAST_ADDR) }

    /** 描述 GET client：connect 5s / read 5s，禁自动重定向（每跳需重新校验 SSDP LOCATION 安全约束）。 */
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DESC_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * 开一个搜索窗口：发 M-SEARCH（ST v1/v2 各一次，间隔 500ms）→ 收包 [budgetMs] →
     * 有界收尾 → onDone。running 中调用=先 stop 再开新窗口（重扫）。新设备在后台线程
     * 经 onFound 渐进回调；[onDone] 恰好一次（socket 打开失败立即回调；[stop] 取消路径
     * 不回调）。onFound/onDone 均不在 UI 线程——调用方自行切换。
     */
    @Synchronized
    fun search(onFound: (DiscoveredDevice) -> Unit, onDone: () -> Unit) {
        if (window != null) stop() // 重扫语义（T10 MENU）：先收旧窗口；旧 onDone 不触发
        finished = false
        ownAddresses = refreshOwnAddresses()
        val lock = acquireMulticastLock()
        val s = try {
            openSocket()
        } catch (t: Throwable) {
            Log.w(TAG, "discovery socket open failed: ${t.javaClass.simpleName}: ${t.message}")
            releaseMulticastLock(lock)
            finished = true
            onDone()
            return
        }
        val w = Window(s, lock) // 本窗 seen/inFlight 随 Window 新建（②席 M-1：无需手工 clear）
        window = w
        running = true
        Thread({ recvLoop(w, onFound, onDone) }, RECV_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 页面退出取消（§3.3 浏览动作可取消）：置取消位+关 socket+放锁；不触发 onDone。
     * 预算收尾的 drain 等待期间（窗口已撤）介入同样有效：即时置收尾位截断在途回调，
     * 收尾方锁内复核后按取消语义不触发 onDone（I-1 时序③）。
     */
    @Synchronized
    fun stop() {
        val cur = window
        if (cur != null) {
            running = false
            finished = true // 在途描述 GET 不等待，迟到回调全部丢弃
            window = null
            runCatching { cur.sock.close() }
            releaseMulticastLock(cur.lock)
        } else if (draining) {
            finished = true // 收尾等待期介入：即时截断（收尾方锁内复核后不触发 onDone）
        }
    }

    // ------------------------------------------------------------ 收包窗口

    private fun recvLoop(w: Window, onFound: (DiscoveredDevice) -> Unit, onDone: () -> Unit) {
        val s = w.sock
        try {
            val startNanos = System.nanoTime()
            sendMSearch(s, ST_MEDIA_SERVER_V1)
            try {
                Thread.sleep(SECOND_SEND_DELAY_MS) // ST v1/v2 间隔 500ms（Task 7 裁决）
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (running && !s.isClosed) {
                sendMSearch(s, ST_MEDIA_SERVER_V2)
                val deadlineNanos = startNanos + budgetMs * 1_000_000 // 预算自窗口起点计（含 500ms 错峰）
                val buf = ByteArray(RECV_BUF_SIZE)
                val packet = DatagramPacket(buf, buf.size)
                while (running && !s.isClosed && System.nanoTime() < deadlineNanos) {
                    packet.length = buf.size // 复用 packet：小包会收窄 length，必须复位（SsdpAgent 同款）
                    try {
                        s.receive(packet)
                        handlePacket(w, packet, onFound)
                    } catch (_: SocketTimeoutException) {
                        // 周期醒转，回循环头检查 running / 预算
                    } catch (_: Throwable) {
                        // stop() 关闭 socket 的迟到异常等竞态：预期内，回循环头由护栏判定退出
                    }
                }
            }
        } finally {
            finish(w, onDone)
        }
    }

    /**
     * 预算到点收尾（会话护栏——仅当 [w] 仍是当前窗口才收，防 stop→重扫后旧窗口线程误杀
     * 新窗口，SsdpAgent I-1 同款纪律）：关 socket → 放锁 → 有界等待 ≤2s 在途描述 GET →
     * **锁内窗口身份复核**（①席 I-1：drain 在锁外等待，期间新 search() 可能已开新窗复位
     * 收尾位、或 [stop] 已介入置收尾位——两者都不得置位/回调）→ 置收尾位 → onDone。
     * 时序图例（I-1 修后自查）：
     * - ① 正常收尾：复核 `window==null && !finished` → 置收尾位 → onDone 恰好一次；
     * - ② MENU 重扫介入：新窗已开（`window≠null`）→ 静默退场——新窗收尾位不被窒息，
     *   旧 onDone 不触发（新窗 onDone 由其自身 finish 投递）；
     * - ③ stop 介入：stop 于 drain 期间即时置收尾位 → 复核见 finished → 不触发 onDone。
     */
    private fun finish(w: Window, onDone: () -> Unit) {
        synchronized(this) {
            if (running && window === w) {
                running = false
                window = null
                draining = true // 标记收尾等待期：stop 在此期间介入可即时置收尾位（时序③）
            } else {
                return // stop() 已先行收尾或本窗口已被新窗口替换：不触发 onDone
            }
        }
        runCatching { w.sock.close() }
        releaseMulticastLock(w.lock)
        drainInFlight(w.inFlight)
        synchronized(this) {
            draining = false
            if (window != null || finished) return // 新窗已开（时序②）/stop 已介入（时序③）：旧会话静默退场
            finished = true // 收尾位之后迟到的拉取/回调丢弃（onDone 之后不再 onFound）
        }
        onDone()
    }

    /**
     * 有界等待 ≤2s（类 KDoc）：在途描述 GET 完成其 onFound；超时/期间被 [stop] 置收尾位
     * 即提前退出（迟到者被收尾位丢弃）。只等**本窗** [inFlight]（②席 M-1 窗口作用域）。
     */
    private fun drainInFlight(inFlight: ConcurrentHashMap<String, Boolean>) {
        val deadline = System.nanoTime() + DESC_DRAIN_NANOS
        while (inFlight.isNotEmpty() && !finished && System.nanoTime() < deadline) {
            try {
                Thread.sleep(DRAIN_POLL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    // ------------------------------------------------------------ 收包解析与描述拉取

    private fun handlePacket(w: Window, packet: DatagramPacket, onFound: (DiscoveredDevice) -> Unit) {
        val from = packet.address ?: return
        if (from.isLoopbackAddress) return
        if (from in ownAddresses) return // 本机自身发包（其他 DLNA 程序/回环副本）
        val raw = String(packet.data, packet.offset, packet.length, WIRE_CHARSET)
        if (!raw.startsWith("HTTP/", ignoreCase = true)) return // 只收 M-SEARCH 单播应答（NOTIFY 等噪音忽略）
        val headers = parseHeaders(raw)
        val st = headers["st"] ?: return
        if (!st.contains("MediaServer", ignoreCase = true)) return
        val location = headers["location"]?.trim().orEmpty()
        if (location.isEmpty()) return
        val ip = from.hostAddress ?: return
        if (!isValidSsdpLocation(location, ip)) {
            Log.d(TAG, "reject unsafe SSDP location=$location from=$ip")
            return
        }
        val usn = headers["usn"]?.trim().orEmpty()
        if (usn.isEmpty()) return
        // USN+Location 去重（同设备对 v1/v2 两查各答一次）；键随 [Window] 窗口作用域（②席 M-1）
        val key = "$usn|$location"
        if (w.seen.putIfAbsent(key, true) != null) return
        w.inFlight[key] = true
        Thread({
            try {
                fetchAndEmit(location, usn, ip, onFound)
            } finally {
                w.inFlight.remove(key) // 只动本窗 map：跨窗失败清理不再误删新窗在途标记（②席 M-1）
            }
        }, DESC_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    /** GET 设备描述 → friendlyName+controlURL → onFound（后台线程；收尾位后丢弃）。 */
    private fun fetchAndEmit(location: String, usn: String, ip: String, onFound: (DiscoveredDevice) -> Unit) {
        if (finished) return
        val label = "DLNA 发现描述读取失败($location)"
        try {
            val (finalLocation, info) = io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                flag.check(label)
                val (resolvedUrl, xml) = fetchDescriptionWithRedirects(location, ip, label, httpClient)
                resolvedUrl to DlnaDescriptionParser.parse(xml)
            }
            val name = info.friendlyName?.trim().orEmpty()
            val control = info.controlUrl?.trim().orEmpty()
            if (name.isEmpty() || control.isEmpty()) return // 无 friendlyName/ContentDirectory：不上屏
            // controlURL 相对路径对最终描述 URL 基解析（与 DlnaBrowser 同规则：java.net.URL 构造）
            // 并用 isValidSsdpLocation 复检（拒绝跨主机/回环/非 http(s) controlURL）。
            val resolvedControl = try {
                URL(URL(finalLocation), control).toExternalForm()
            } catch (_: MalformedURLException) {
                return
            }
            if (!isValidSsdpLocation(resolvedControl, ip)) {
                Log.d(TAG, "reject unsafe controlURL=$resolvedControl from=$ip")
                return
            }
            val udn = info.udn?.trim()?.takeIf { it.isNotEmpty() }
                ?: usn.substringBefore("::").removePrefix("uuid:") // 描述缺 UDN 时从 USN 头派生
            if (!finished) onFound(DiscoveredDevice(name, finalLocation, resolvedControl, udn, ip))
        } catch (e: Exception) {
            // 尽力而为：单设备描述失败（非 2xx/超时/畸形 XML）静默跳过，不中断发现窗口
            Log.i(TAG, "describe $location failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** 响应头小写键表（LOCATION/USN/ST 大小写不敏感——Task 7 裁决；重复头取首个）。 */
    private fun parseHeaders(raw: String): Map<String, String> {
        val out = HashMap<String, String>()
        val lines = raw.split("\r\n", "\n")
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().lowercase(Locale.US)
            val value = line.substring(idx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) out.putIfAbsent(name, value)
        }
        return out
    }

    /** M-SEARCH 组播发送（HOST 指向 SSDP 组播端点；单次失败不终止窗口——网络瞬断容忍）。 */
    private fun sendMSearch(s: MulticastSocket, st: String) {
        try {
            val text = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: ${Ssdp.MULTICAST_ADDR}:${Ssdp.MULTICAST_PORT}\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: $MX_SECONDS\r\n" +
                "ST: $st\r\n" +
                "\r\n"
            val data = text.toByteArray(WIRE_CHARSET)
            s.send(DatagramPacket(data, data.size, group, Ssdp.MULTICAST_PORT))
        } catch (t: Throwable) {
            Log.w(TAG, "M-SEARCH send failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------ MulticastLock / socket / NIC（SsdpAgent 惯例）

    /** 自持 MulticastLock（§3.3 F22）：自申请；Wi-Fi 多播锁，以太网/无 Wi-Fi 服务场景无害跳过。 */
    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        if (context == null) return null
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock(LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "acquireMulticastLock failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 自释放（成对持有于 [Window]——stop/重扫竞态下不误释放新窗口的锁）。 */
    private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
        try {
            lock?.takeIf { it.isHeld }?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "releaseMulticastLock failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 短暂端口 socket（不绑 1900——与本机渲染器 SsdpAgent 冲突，见类 KDoc 端口策略）。 */
    private fun openSocket(): MulticastSocket = MulticastSocket().also { s ->
        s.soTimeout = RECV_POLL_MS.toInt() // 周期醒转检查 running/预算（可取消收包）
        runCatching { s.timeToLive = UPNP_MULTICAST_TTL } // UPnP 约定 TTL=2，失败不影响功能
        pickInterface()?.let { nif -> runCatching { s.networkInterface = nif } } // 出向组播走主 LAN NIC
    }

    /** joinGroup 目标接口：主 LAN IP 所在接口；无候选（未连网等）返回 null 走默认路由（SsdpAgent 同款）。 */
    private fun pickInterface(): NetworkInterface? {
        val ip = Net.primaryLanIp() ?: return null
        return runCatching {
            Net.lanInterfaces().firstOrNull { nif ->
                Collections.list(nif.inetAddresses).any { it.hostAddress == ip }
            }
        }.getOrNull()
    }

    /** 本机地址集合（跳过自身发出的组播包回环副本；窗口起点刷新一次——3s 窗口内足够）。 */
    private fun refreshOwnAddresses(): Set<InetAddress> = runCatching {
        val set = HashSet<InetAddress>()
        for (nif in Net.lanInterfaces()) {
            Collections.list(nif.inetAddresses).forEach { addr -> set.add(addr) }
        }
        set
    }.getOrDefault(emptySet())

    internal companion object {
        const val TAG = "DlnaDiscoveryAgent"
        const val MAX_REDIRECTS = 3
        val REDIRECT_STATUSES = setOf(300, 301, 302, 303, 307, 308)

        /**
         * 执行描述 XML GET 并手动跟随最多 [MAX_REDIRECTS] 跳重定向；每一跳均新建请求
         * （不携带 Authorization/Cookie），并经 [isValidSsdpLocation] 重新校验仅允许
         * http/https + 匹配 UDP 源 IP 的非回环私网字面量地址。
         */
        internal fun fetchDescriptionWithRedirects(
            initialLocation: String,
            ip: String,
            label: String,
            client: OkHttpClient,
        ): Pair<String, String> {
            val safeClient = if (client.followRedirects || client.followSslRedirects) {
                client.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            } else {
                client
            }
            var currentUrl = initialLocation
            var redirectsFollowed = 0
            while (true) {
                val request = Request.Builder().url(currentUrl).get().build()
                safeClient.newCall(request).execute().use { r ->
                    if (r.code in REDIRECT_STATUSES) {
                        if (redirectsFollowed >= MAX_REDIRECTS) {
                            throw IOException("redirect limit exceeded")
                        }
                        val locationHeader = r.header("Location")?.trim().orEmpty()
                        if (locationHeader.isEmpty()) {
                            throw IOException("redirect missing Location")
                        }
                        val nextUrl = try {
                            URL(URL(currentUrl), locationHeader).toExternalForm()
                        } catch (_: MalformedURLException) {
                            throw IOException("redirect malformed Location")
                        }
                        if (!isValidSsdpLocation(nextUrl, ip)) {
                            throw IOException("redirect rejected unsafe Location: $nextUrl")
                        }
                        redirectsFollowed++
                        currentUrl = nextUrl
                    } else {
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        return currentUrl to readXmlBodyCapped(r.body, label)
                    }
                }
            }
        }

        /**
         * 校验 SSDP LOCATION：仅允许 http/https，host 须为字面量 IP（不做 DNS 解析，防阻塞收包线程）、
         * 严格匹配 UDP 源 IP，且为非回环私网/链路本地地址（RFC1918 / 169.254.0.0/16 / fc00::/7 / fe80::/10）。
         */
        internal fun isValidSsdpLocation(location: String, packetIp: String): Boolean {
            val parsed = try {
                URL(location)
            } catch (_: MalformedURLException) {
                return false
            }
            val scheme = parsed.protocol.lowercase(Locale.US)
            if (scheme != "http" && scheme != "https") return false
            val host = parsed.host?.trim()?.removePrefix("[")?.removeSuffix("]").orEmpty()
            val hostBytes = parseLiteralIpBytes(host) ?: return false
            val rawPacketHost = packetIp.trim().removePrefix("[").removeSuffix("]")
            val packetHost = if (rawPacketHost.contains('%')) {
                val zone = rawPacketHost.substringAfter('%')
                if (zone.isEmpty()) return false
                rawPacketHost.substringBefore('%')
            } else {
                rawPacketHost
            }
            val packetBytes = parseLiteralIpBytes(packetHost) ?: return false
            if (!hostBytes.contentEquals(packetBytes)) return false
            return isPrivateNonLoopbackIp(hostBytes)
        }

        private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private val IPV6_LITERAL = Regex("^[0-9a-fA-F:.]+$")

        /**
         * 严格纯 Kotlin IPv4 / RFC 4291 IPv6 字面量解析（绝不调用 InetAddress.getByName，
         * 零 DNS 风险）。支持 `::` 压缩与末尾 IPv4 映射（如 `::ffff:a.b.c.d`）。
         */
        internal fun parseLiteralIpBytes(raw: String): ByteArray? {
            if (raw.isEmpty()) return null
            if (IPV4_LITERAL.matches(raw)) return parseIpv4LiteralBytes(raw)
            if (raw.contains(':') && IPV6_LITERAL.matches(raw)) return parseIpv6LiteralBytes(raw)
            return null
        }

        private fun parseIpv4LiteralBytes(raw: String): ByteArray? {
            val parts = raw.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3) return null
                val v = part.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                bytes[i] = v.toByte()
            }
            return bytes
        }

        private fun parseIpv6LiteralBytes(raw: String): ByteArray? {
            if (raw.contains(":::")) return null
            val compressedIdx = raw.indexOf("::")
            val groups = IntArray(8)
            if (compressedIdx >= 0) {
                // 仅允许一次 "::" 压缩
                if (raw.indexOf("::", compressedIdx + 2) >= 0) return null
                val headPart = raw.substring(0, compressedIdx)
                val tailPart = raw.substring(compressedIdx + 2)
                val head = parseIpv6Groups(headPart, allowTrailingIpv4 = false) ?: return null
                val tail = parseIpv6Groups(tailPart, allowTrailingIpv4 = true) ?: return null
                if (head.size + tail.size >= 8) return null
                for (i in head.indices) groups[i] = head[i]
                val tailStart = 8 - tail.size
                for (i in tail.indices) groups[tailStart + i] = tail[i]
            } else {
                val full = parseIpv6Groups(raw, allowTrailingIpv4 = true) ?: return null
                if (full.size != 8) return null
                for (i in 0 until 8) groups[i] = full[i]
            }
            val bytes = ByteArray(16)
            for (i in 0 until 8) {
                bytes[i * 2] = (groups[i] ushr 8).toByte()
                bytes[i * 2 + 1] = groups[i].toByte()
            }
            return bytes
        }

        private fun parseIpv6Groups(part: String, allowTrailingIpv4: Boolean): IntArray? {
            if (part.isEmpty()) return IntArray(0)
            if (part.startsWith(':') || part.endsWith(':')) return null
            val tokens = part.split(':')
            val out = ArrayList<Int>(tokens.size + 1)
            for (i in tokens.indices) {
                val token = tokens[i]
                if (token.isEmpty()) return null
                if (token.contains('.')) {
                    if (!allowTrailingIpv4 || i != tokens.lastIndex) return null
                    val v4 = parseIpv4LiteralBytes(token) ?: return null
                    out.add(((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff))
                    out.add(((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff))
                } else {
                    if (token.length !in 1..4) return null
                    val value = token.toIntOrNull(16) ?: return null
                    if (value !in 0..0xFFFF) return null
                    out.add(value)
                }
            }
            return out.toIntArray()
        }

        private fun isPrivateNonLoopbackIp(bytes: ByteArray): Boolean = when (bytes.size) {
            4 -> {
                val b0 = bytes[0].toInt() and 0xff
                val b1 = bytes[1].toInt() and 0xff
                when {
                    b0 == 127 -> false // loopback
                    b0 == 10 -> true // RFC1918 10.0.0.0/8
                    b0 == 172 && b1 in 16..31 -> true // RFC1918 172.16.0.0/12
                    b0 == 192 && b1 == 168 -> true // RFC1918 192.168.0.0/16
                    b0 == 169 && b1 == 254 -> true // link-local 169.254.0.0/16
                    else -> false
                }
            }
            16 -> {
                val isLoopback = (0 until 15).all { bytes[it].toInt() == 0 } && bytes[15].toInt() == 1
                if (isLoopback) {
                    false
                } else {
                    val b0 = bytes[0].toInt() and 0xff
                    val b1 = bytes[1].toInt() and 0xff
                    val isUla = (b0 and 0xfe) == 0xfc // fc00::/7
                    val isLinkLocal = b0 == 0xfe && (b1 and 0xc0) == 0x80 // fe80::/10
                    isUla || isLinkLocal
                }
            }
            else -> false
        }

        /** SSDP 报文纯 ASCII，1:1 无损映射（SsdpAgent 同款）。 */
        val WIRE_CHARSET: Charset = Charsets.ISO_8859_1

        const val RECV_BUF_SIZE = 2048

        /** 收包轮询醒转间隔（stop 可取消性 vs 系统调用开销折衷；SsdpAgent 用 1s——本窗口仅 3s，取 250ms）。 */
        const val RECV_POLL_MS = 250L

        /** ST v1 与 v2 两条 M-SEARCH 的发送间隔（Task 7 裁决）。 */
        const val SECOND_SEND_DELAY_MS = 500L

        /**
         * M-SEARCH MX（设备应答最大随机延迟秒数）=2（①席 M-2 截尾修正）。窗口算术：
         * v1 于 t=0 发出（应答最晚 2.0s）、v2 于 t≈0.5s 发出（应答最晚 2.5s），均落 3s
         * 收包窗内全覆盖；MX=3 时 v2 应答最晚 3.5s 会落窗后被丢弃。
         */
        const val MX_SECONDS = 2

        /** UPnP 约定组播 TTL=2（SsdpAgent 同款）。 */
        const val UPNP_MULTICAST_TTL = 2

        /** 精确 ST：MediaServer v1（存量主力）与 v2（新栈）各发一次——裁决见类 KDoc。 */
        const val ST_MEDIA_SERVER_V1 = "urn:schemas-upnp-org:device:MediaServer:1"
        const val ST_MEDIA_SERVER_V2 = "urn:schemas-upnp-org:device:MediaServer:2"

        const val RECV_THREAD_NAME = "dlna-discovery-recv"
        const val DESC_THREAD_NAME = "dlna-discovery-desc"

        /**
         * 描述 GET 读空闲超时：小报文尽快决出，大概率落入 2s drain 等待内送达 onFound；
         * 超出者由收尾位丢弃（类 KDoc 收尾语义）（②席 I-4）。
         */
        const val DESC_READ_TIMEOUT_MS = 5_000L

        /** 在途拉取轮询间隔。 */
        const val DRAIN_POLL_MS = 50L

        /** 预算收尾对在途描述 GET 的有界等待上限（Task 7 裁决：≤2s）。 */
        const val DESC_DRAIN_NANOS = 2_000_000_000L

        const val LOCK_TAG = "easebeam-dlna-discovery"
    }
}

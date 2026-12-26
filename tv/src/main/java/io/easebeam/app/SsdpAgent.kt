package io.easebeam.app

import android.os.Build
import android.util.Log
import io.easebeam.domain.ssdp.MSearchParser
import io.easebeam.domain.ssdp.Ssdp
import io.easebeam.domain.ssdp.SsdpMessages
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * SSDP 组播代理：绑定 UDP 1900 组播组，应答 M-SEARCH（单播 200 OK），
 * 周期通告 ssdp:alive / 退场 ssdp:byebye。报文构造与解析全部来自 domain
 * （Ssdp / MSearchParser / SsdpMessages），本类只负责网络 IO 半边。
 *
 * 线程模型（spec §3）：
 * - ssdp-receive 守护线程：只收包、解析、投递任务，绝不在接收线程内延迟应答
 *   （MX 随机延迟经 scheduler 执行，防止堵塞收包）；
 * - ssdp-timer 单线程调度器：延迟单播应答、周期 alive、alive 三连发全部串行
 *   经它执行，实现 socket 写入单线程化；stop() 在调用线程上同步发 byebye；
 * - start()/stop()/aliveBurst() 已 @Synchronized 内部串行化，可安全从任意线程
 *   调用（Service 主线程 / NetWatcher）；网络重绑路径 = stop → start
 *   （T8 对接契约：aliveBurst 只补通告，不改变组播组绑定接口）。
 *
 * 竞态与错误面：stop() 置 running=false 先于 close，接收线程以
 * "running && !本会话socket.isClosed" 为退出条件（会话护栏防 stop→start
 * 重绑下旧线程自旋）；close/shutdown 后迟到的 receive/send 异常属预期竞态，
 * 一律静默。日志只在生命周期节点（start 成功/失败、stop），不进 per-packet
 * 热路径。
 */
class SsdpAgent(
    private val udn: String,
    private val locationProvider: () -> String?,
    private val maxAgeSec: Int = 1800,
) {

    @Volatile
    private var running = false

    @Volatile
    private var socket: MulticastSocket? = null

    @Volatile
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var receiveThread: Thread? = null

    /** 本机地址集合缓存，用于跳过自身发出的组播包回环副本；start/aliveBurst 时刷新。 */
    @Volatile
    private var ownAddresses: Set<InetAddress> = emptySet()

    private val group: InetAddress by lazy { InetAddress.getByName(Ssdp.MULTICAST_ADDR) }

    /**
     * 绑定 1900 + 加入组播组 + 启动接收线程与调度器 + alive 三连发 + 周期 alive。
     * 绑定失败（端口占用等）返回 false，不抛异常（失败原因记 Log.w，见 I-3）；
     * 已在运行时幂等返回 true。生命周期方法已 @Synchronized 串行化（I-2）。
     */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        var created: MulticastSocket? = null
        val nif = pickInterface()
        try {
            val s = MulticastSocket(Ssdp.MULTICAST_PORT)
            created = s
            if (Build.VERSION.SDK_INT >= 24 && nif != null) {
                // 新 API：按接口加入组播组，出向通告也固定走同一 NIC
                s.joinGroup(InetSocketAddress(group, Ssdp.MULTICAST_PORT), nif)
                runCatching { s.networkInterface = nif }
            } else {
                // 低版本回退旧 API（通配 join）
                s.joinGroup(group)
            }
            runCatching { s.timeToLive = UPNP_MULTICAST_TTL } // UPnP 约定 TTL=2，失败不影响功能
            s.soTimeout = RECEIVE_POLL_MS.toInt() // 让接收线程周期醒转检查 running / 会话护栏
        } catch (t: Throwable) {
            Log.w(TAG, "SSDP start failed: ${t.javaClass.simpleName}: ${t.message}")
            runCatching { created?.close() }
            return false
        }
        val sock: MulticastSocket = created

        refreshOwnAddresses()
        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ssdp-timer").apply { isDaemon = true }
        }
        socket = sock
        scheduler = sched
        running = true

        val rt = Thread({ receiveLoop(sock, sched) }, "ssdp-receive").apply {
            isDaemon = true
            start()
        }
        receiveThread = rt

        aliveBurst()
        val intervalSec = periodicAliveIntervalSec()
        sched.scheduleWithFixedDelay({
            if (running) aliveOnce()
        }, intervalSec, intervalSec, TimeUnit.SECONDS)
        Log.i(TAG, "SSDP agent started: port=${Ssdp.MULTICAST_PORT}, iface=${nif?.name ?: "wildcard"}, maxAge=${maxAgeSec}s")
        return true
    }

    /**
     * 退场：byebye 三连发（byebye 不含 LOCATION，无网络就绪依赖）→ 关 socket →
     * 停调度。未启动时为 no-op；重复调用安全。与 start 同一 monitor 串行（I-2）。
     */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        // 先停调度器并短暂等待在途 aliveOnce/200OK 结束，避免 alive 在 byebye 之后发出
        val sched = scheduler
        scheduler = null
        if (sched != null) {
            runCatching { sched.shutdownNow() }
            runCatching { sched.awaitTermination(150L, TimeUnit.MILLISECONDS) }
        }
        for (st in Ssdp.advertisedTargets(udn)) {
            val text = SsdpMessages.byebye(st, udn, maxAgeSec)
            repeat(ALIVE_BURST_COUNT) { sendMulticast(text) }
        }
        runCatching { socket?.close() }
        socket = null
        val rt = receiveThread
        receiveThread = null
        if (rt != null && rt !== Thread.currentThread()) {
            runCatching { rt.join(150L) }
        }
        Log.i(TAG, "SSDP agent stopped")
    }

    /**
     * alive 三连发（350ms 间隔）。供启动时与 NetWatcher 重绑后调用；
     * 未启动时静默 no-op（重绑前必然先 stop/start，此时 burst 由 start 触发）。
     * 生命周期方法已 @Synchronized 串行化（I-2）；start() 内部调用可重入无死锁。
     */
    @Synchronized
    fun aliveBurst() {
        refreshOwnAddresses()
        val sched = scheduler ?: return
        for (i in 0 until ALIVE_BURST_COUNT) {
            sched.schedule({
                if (running) aliveOnce()
            }, (i * ALIVE_BURST_INTERVAL_MS).toLong(), TimeUnit.MILLISECONDS)
        }
    }

    // ---- 内部实现 ----

    private fun receiveLoop(s: MulticastSocket, sched: ScheduledExecutorService) {
        val buf = ByteArray(RECV_BUF_SIZE)
        val packet = DatagramPacket(buf, buf.size)
        // 退出条件含 socket 会话护栏 !s.isClosed（I-1）：全局 running 标志无法表达
        // "本线程的会话已结束"——stop→start 快速重绑下，旧线程醒来时新 start 可能
        // 已把 running 置回 true。护栏按本线程捕获的 s 判定，推理（重绑时序）：
        // ① stop()（@Synchronized）先置 running=false 再 close 旧 S1，随后才会执行
        //    新 start()（同一 monitor 互斥，新会话不可能在 stop 完成前开始）；
        // ② 旧线程在任一时刻醒来检查循环条件：若 stop 尚未发生 → running==true 且
        //    S1 未关，正常继续循环（非自旋）；若 stop 已置 running==false（新 start
        //    尚未执行）→ 退出；若 running==true 则 stop 必然已完成（monitor 互斥下
        //    该 true 只能来自新 start）、S1 已被 close → s.isClosed==true → 退出。
        //    重绑场景下两分支均必然退出；
        // ③ 若旧线程仍阻塞在 receive(S1)，close 使其抛 SocketException → catch-all
        //    → 回循环头 → 同②退出。不存在对已关闭 socket 的单核自旋路径。
        while (running && !s.isClosed) {
            packet.length = buf.size // 复用 packet：小包会收窄 length，必须复位
            try {
                s.receive(packet)
                handleDatagram(packet, sched)
            } catch (_: SocketTimeoutException) {
                // 周期醒转，回循环头检查 running / 会话护栏
            } catch (_: Throwable) {
                // stop() 关闭 socket 的迟到异常等竞态：预期内，静默忽略；
                // 回循环头后由会话护栏/running 标志判定退出
            }
        }
    }

    private fun handleDatagram(packet: DatagramPacket, sched: ScheduledExecutorService) {
        val from = packet.address ?: return
        if (from.isLoopbackAddress) return
        if (from in ownAddresses) return // 本机自身发包（其他 DLNA 程序 / alive 回环副本）
        val raw = String(packet.data, packet.offset, packet.length, WIRE_CHARSET)
        val msearch = MSearchParser.parse(raw) ?: return // 非 M-SEARCH 直接忽略
        val st = msearch.searchTarget
        val hit = st == "ssdp:all" ||
            st == "uuid:$udn" ||
            Ssdp.advertisedTargets(udn).contains(st)
        if (!hit) return
        val replyTo: SocketAddress = packet.socketAddress ?: return
        val delayMs = SsdpMessages.responseDelayMs(msearch.maxDelaySec)
        runCatching {
            sched.schedule({
                if (!running) return@schedule
                val location = locationProvider() ?: return@schedule // 无 IP 不得应答（不通告 0.0.0.0）
                sendUnicast(SsdpMessages.searchResponse(st, udn, location, maxAgeSec), replyTo)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /** 一轮 alive：全部通告目标各发一次组播；locationProvider 为 null（无 IP）时跳过。 */
    private fun aliveOnce() {
        val location = locationProvider() ?: return
        for (st in Ssdp.advertisedTargets(udn)) {
            sendMulticast(SsdpMessages.alive(st, udn, location, maxAgeSec))
        }
    }

    private fun sendMulticast(text: String) {
        try {
            val s = socket ?: return
            val data = text.toByteArray(WIRE_CHARSET)
            s.send(DatagramPacket(data, data.size, group, Ssdp.MULTICAST_PORT))
        } catch (_: Throwable) {
            // stop 竞态 / 网络瞬断：静默
        }
    }

    private fun sendUnicast(text: String, to: SocketAddress) {
        try {
            val s = socket ?: return
            val data = text.toByteArray(WIRE_CHARSET)
            s.send(DatagramPacket(data, data.size, to))
        } catch (_: Throwable) {
            // 搜索者已离开等：静默
        }
    }

    /** joinGroup 目标接口：主 LAN IP 所在接口；无候选（未连网等）返回 null 走通配 join。 */
    private fun pickInterface(): NetworkInterface? {
        val ip = Net.primaryLanIp() ?: return null
        return runCatching {
            Net.lanInterfaces().firstOrNull { nif ->
                Collections.list(nif.inetAddresses).any { it.hostAddress == ip }
            }
        }.getOrNull()
    }

    /** 周期 alive 间隔：maxAgeSec/2 且 ≥30s（秒）。 */
    private fun periodicAliveIntervalSec(): Long = (maxAgeSec / 2).coerceAtLeast(MIN_ALIVE_INTERVAL_SEC).toLong()

    private fun refreshOwnAddresses() {
        ownAddresses = runCatching {
            val set = HashSet<InetAddress>()
            for (nif in Net.lanInterfaces()) {
                Collections.list(nif.inetAddresses).forEach { addr -> set.add(addr) }
            }
            set
        }.getOrDefault(emptySet())
    }

    private companion object {
        const val TAG = "SsdpAgent"
        val WIRE_CHARSET: Charset = Charsets.ISO_8859_1 // SSDP 报文纯 ASCII，1:1 无损映射
        const val RECV_BUF_SIZE = 2048
        const val RECEIVE_POLL_MS = 1000L
        const val ALIVE_BURST_COUNT = 3
        const val ALIVE_BURST_INTERVAL_MS = 350
        const val MIN_ALIVE_INTERVAL_SEC = 30
        const val UPNP_MULTICAST_TTL = 2
    }
}

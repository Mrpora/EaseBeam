package io.easebeam.app

import android.util.Log
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * GENA 订阅表 + NOTIFY 推送：SID → 回调地址/超时的内存登记表，并把事件 payload
 * 以 raw Socket NOTIFY 推给订阅者（HttpURLConnection 发不了任意动词的请求，
 * raw socket 是硬要求——brief）。
 *
 * 线程模型（spec §3，fix 轮 I-2 调整）：
 * - 单后台派发线程 gena-notify（守护，init 启动 / stop() 中断退出）：有界任务队列
 *   （容量 [TASK_QUEUE_CAPACITY]）+ 按 service 合并的 broadcast 快照池
 *   （pendingSnapshots：每个服务至多一个待发快照，新值原子覆盖旧值）；慢回调/死订阅者
 *   绝不阻塞 ControlServer 的 SUBSCRIBE 响应路径；
 * - gena-guard 单线程调度器（守护，fix 轮 3 N-1①）：为每条 NOTIFY 的"connect+写+读"
 *   全程启动 [WRITE_GUARD_MS] 守护——Java 阻塞写不可被 interrupt 解除，慢/恶订阅者
 *   （accept 后永不读）可把 worker 永久挂死在 out.write 上；守护到点仍未完成则 close()
 *   该 socket（close 以 SocketException 解除阻塞写），本帧计失败（三败剔除）；
 * - register/renew/unregister 在 ControlServer 连接线程调用：订阅表为 ConcurrentHashMap；
 *   lastPayload/seq/consecutiveFailures 三个字段只在派发线程读写（单线程所有者语义，
 *   无需加锁）；timeoutSec 为 @Volatile（连接线程写、派发线程读）；
 * - stop() 幂等，可从任意线程调用（ReceiverService.onDestroy）；worker 最坏再阻塞
 *   一个守护周期（≤5s）后随 close 解除退出。
 *
 * 背压设计（fix 轮 I-2，fix 轮 3 N-1③ 收口）：
 * - 订阅表容量上限 [MAX_SUBSCRIPTIONS]：LAN 任意设备可无限 SUBSCRIBE（CALLBACK 指向
 *   可握手地址即永久存活）会让派发被 N 个死订阅拖成 N×5s/任务、队列永久积压、
 *   T8 的 broadcast 被无限期堵死；register 超限抛 IllegalStateException，
 *   ControlServer 捕获回 503（过载语义）；
 * - broadcast（状态快照语义）入队 = 原子覆盖 pendingSnapshots 同服务旧快照（旧快照
 *   丢弃安全）+ 尽力入队一条 Wake 唤醒信号；Wake 满队列丢弃也安全：快照仍在池中，
 *   worker 下次醒转（任何队列条目出队）必然 flush 全部快照——队列满蕴含 worker 有活
 *   可干，不会漏发；同服务快照至多一个待发 → 送达必为最新值，根治台账 M5（快照反序）；
 * - initial（SEQ 0 初始事件）不可合并但也不可永久阻塞入队线程：offer 超时
 *   [INITIAL_ENQUEUE_TIMEOUT_MS] 后丢弃并 Log.w（N-1③ 裁定——订阅者靠重订阅或下一
 *   条 broadcast（同为全量状态快照、lastPayload 仍 null → SEQ 0）自愈，好于派发链路
 *   反压把 32 条连接线程全部挂死、accept 全灭）；
 * - initial 与快照的交错时序用入队时间戳排序：早于初始事件入队的快照先送、晚于的
 *   后送，保证同服务帧按状态发生序到达（见 workerLoop/flushBroadcasts 注释）。
 *
 * SEQ 语义（brief + fix 轮 I-1）：SEQ 从 0 起，dispatchInitial 恒 SEQ 0；从未成功
 * 送达过任何帧（lastPayload==null）的订阅，无论 initial/broadcast 都发 SEQ 0
 * （WiFi power save 下首帧丢失后的重发不得以 SEQ 1 开场，严格控制点会判订阅失效）；
 * 此后按订阅各自递增。renew 只刷新 timeoutSec，不触碰 seq/lastPayload——续订不重置
 * SEQ。同一订阅与上次 payload 相同则跳过（不重发）。SEQ/lastPayload 仅在发送成功后
 * 推进（失败重试不产生序号空洞）。
 *
 * 安全（spec §6 SSRF 反射面修正）：CALLBACK 目标 host 双重校验——ControlServer 在
 * 订阅入口校验一次（非私网 → 412），本类 register() 再防御一次（非私网直接拒绝），
 * 且派发时对存量订阅再校验一次（非私网丢弃该次 NOTIFY 并剔除订阅）。
 *
 * 可靠性（spec §7）：connect/写/读失败计连续失败 1 次，成功归零；连续 3 次失败剔除
 * 订阅者（含被写守护 close 判死的）。事件 payload 的尺寸防御在源头：SoapRouter 入库
 * 时把 uriMetadata 钳制到 8KB（N-1② 纵深防御，覆盖 ControlServer 初始事件与 T8 的
 * broadcast 两条构造路径）；本类对任意尺寸 payload 由写守护兜底（≤5s/帧），不依赖
 * payload 尺寸假设（CurrentURI 本身未钳制，最坏 256KB body 上限 → 转义后 ~2 倍，
 * 落入守护预算内）。
 */
class SubscriptionRegistry(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {

    /** 派发任务。 */
    private sealed interface Task

    /** 初始事件任务：不可合并、尽力投递（offer 超时丢弃降级，N-1③），按入队顺序 FIFO。 */
    private class InitialTask(
        val service: String,
        val payload: String,
        val enqueuedAtNanos: Long,
    ) : Task

    /** 唤醒信号：不携带数据，仅驱动 worker flush 快照池；队列满时丢弃是安全的。 */
    private object WakeTask : Task

    /** broadcast 快照：payload + 入队时间戳（用于相对初始事件保持状态发生序）。 */
    private class Snapshot(val payload: String, val enqueuedAtNanos: Long)

    private class Subscription(
        val sid: String,
        val service: String,
        val callback: URL,
        val pinnedAddress: InetAddress,
        val ownerIpKey: String,
        @Volatile var timeoutSec: Int,
        @Volatile var expiresAtMs: Long,
    ) {
        // ---- 以下字段仅 gena-notify 派发线程访问（单线程所有者）----
        /** 上次成功推送的 payload；null = 尚未成功送达过任何帧 */
        var lastPayload: String? = null
        /** 下一个 broadcast 事件使用的 SEQ（首帧/初始事件恒 0，不消耗此计数） */
        var seq: Int = 0
        var consecutiveFailures: Int = 0
    }

    private val subs = ConcurrentHashMap<String, Subscription>()

    /** service → 最新 broadcast 快照（原子覆盖；flush 时经 compute 原子取走） */
    private val snapshotLock = Any()
    private val pendingSnapshots = HashMap<String, Snapshot>()
    /** NOTIFY 响应 best-effort 读取的每实例暂存区（仅本实例 gena-notify 派发线程使用）。 */
    private val responseScratch = ByteArray(64)

    /** 有界任务队列：InitialTask（offer 超时丢弃）+ WakeTask（满则丢） */
    private val tasks = LinkedBlockingQueue<Task>(TASK_QUEUE_CAPACITY)

    /** NOTIFY 写守护调度器（单线程守护；fix 轮 3 N-1①） */
    private val guardPool = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gena-guard").apply { isDaemon = true }
    }

    @Volatile
    private var stopped = false

    @Volatile
    private var worker: Thread? = null

    init {
        worker = Thread({ workerLoop() }, "gena-notify").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 登记新订阅，返回新 SID（uuid: 形式）。callbackUrl.host 非私网或与 [peerAddress]
     * （若提供）不一致时抛 IllegalArgumentException（入口防御；正常路径 ControlServer 已回 412）；
     * 订阅表达 [MAX_SUBSCRIPTIONS] 上限或单 IP 订阅表达 [MAX_SUBSCRIPTIONS_PER_IP] 上限时抛
     * IllegalStateException（ControlServer 捕获回 503 过载语义）。
     * timeoutSec 在此再 clamp 一次（60..86400）。
     * @Synchronized 使容量判定与插入原子，并发注册不会越限（I-2①）。
     */
    @Synchronized
    fun register(
        service: String,
        callbackUrl: URL,
        timeoutSec: Int,
        peerAddress: InetAddress? = null,
    ): String {
        if (stopped) {
            throw IllegalStateException("subscription registry already stopped")
        }
        val host = callbackUrl.host
        require(!host.isNullOrBlank()) {
            "GENA callback host is empty"
        }
        val pinned = if (peerAddress != null) {
            Net.resolvePinnedPrivateCallbackAddress(host, peerAddress)
                ?: throw IllegalArgumentException("GENA callback host does not match subscriber IP or is not private: $host")
        } else {
            Net.resolvePrivateCallbackAddress(host)
                ?: throw IllegalArgumentException("GENA callback host is not a private address: $host")
        }
        require(isValidCallbackPath(callbackUrl)) {
            "GENA callback path contains illegal characters"
        }
        val now = clockMs()
        pruneExpired(now)
        if (subs.size >= MAX_SUBSCRIPTIONS) {
            throw IllegalStateException("subscription table full: ${subs.size}/$MAX_SUBSCRIPTIONS")
        }
        val ownerIpKey = Net.normalizeAddressKey(peerAddress ?: pinned)
        val perIpCount = subs.values.count { it.ownerIpKey == ownerIpKey }
        if (perIpCount >= MAX_SUBSCRIPTIONS_PER_IP) {
            throw IllegalStateException("per-IP subscription cap reached: $perIpCount/$MAX_SUBSCRIPTIONS_PER_IP")
        }
        val clampedTimeout = timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
        val sid = "uuid:" + UUID.randomUUID()
        subs[sid] = Subscription(sid, service, callbackUrl, pinned, ownerIpKey, clampedTimeout, now + clampedTimeout * 1000L)
        return sid
    }

    /** 续订：SID 未知或已过期返回 false（调用方回 400）；成功刷新超时与 expiresAtMs 返回 true。不触碰 SEQ/lastPayload。
     *  @Synchronized 与 [register]/[pruneExpired] 互斥，避免过期订阅在被清理的同时返回 true。 */
    @Synchronized
    fun renew(sid: String, timeoutSec: Int): Boolean {
        if (stopped) return false
        val now = clockMs()
        val sub = subs[sid] ?: return false
        if (sub.expiresAtMs <= now) {
            subs.remove(sid, sub)
            return false
        }
        val clampedTimeout = timeoutSec.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
        sub.timeoutSec = clampedTimeout
        sub.expiresAtMs = now + clampedTimeout * 1000L
        return true
    }

    private fun pruneExpired(nowMs: Long) {
        val it = subs.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAtMs <= nowMs) {
                it.remove()
            }
        }
    }

    private fun isValidCallbackPath(url: URL): Boolean {
        val path = url.file ?: return true
        return path.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
    }

    /** 退订：SID 未知为 no-op（调用方仍回 200，GENA 退订幂等）。 */
    fun unregister(sid: String) {
        subs.remove(sid)
    }

    /**
     * 初始事件（SEQ 恒 0）：投递给该服务的全部订阅者。新订阅者 lastPayload 为 null
     * 必然发送；旧订阅者 payload 未变化时被 dedup 跳过，有变化时以 SEQ 0 重发
     * （自愈刷新——订阅者以此重新对齐当前状态，无碍 GENA 语义）。
     *
     * 入队为 offer + [INITIAL_ENQUEUE_TIMEOUT_MS] 超时（fix 轮 3 N-1③）：初始事件
     * 不可合并，但也不可为它挂死连接线程——派发队列饱和超时即丢弃降级（LastChange
     * payload 均为全量状态快照：订阅者重订阅或下一条 broadcast（SEQ 0）即可补齐状态）。
     */
    fun dispatchInitial(service: String, payload: String) {
        if (stopped) return
        val offered = try {
            tasks.offer(InitialTask(service, payload, System.nanoTime()), INITIAL_ENQUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt() // stop() 竞态：恢复中断标记并视为丢弃
            false
        }
        if (!offered) {
            Log.w(TAG, "initial event dropped: dispatch queue saturated >${INITIAL_ENQUEUE_TIMEOUT_MS}ms (service=$service)")
        }
    }

    /**
     * 状态变化事件：按订阅各自 SEQ 递增推送；payload 与上次相同则跳过。
     * 快照语义：同服务连续 broadcast 合并为最新一份（原子覆盖），旧快照丢弃安全。
     */
    fun broadcast(service: String, payload: String) {
        if (stopped) return
        val enqueuedAt = System.nanoTime()
        synchronized(snapshotLock) {
            if (stopped) return
            val existing = pendingSnapshots[service]
            // 拒绝时间戳较早的乱序旧快照覆盖新快照（如并发 SetVolume）
            if (existing == null || enqueuedAt >= existing.enqueuedAtNanos) {
                pendingSnapshots[service] = Snapshot(payload, enqueuedAt)
            }
        }
        tasks.offer(WakeTask) // 满则丢：快照仍在池中，worker 下次醒转必然 flush（见类 KDoc）
    }

    /** 停止派发线程/守护调度器并清空订阅表/队列/快照池；幂等。stop 之后入队静默丢弃。 */
    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        subs.clear()
        synchronized(snapshotLock) { pendingSnapshots.clear() }
        tasks.clear() // 解放可能阻塞在 offer 超时等待上的入队线程
        runCatching { worker?.interrupt() } // 卡在 sendNotify 里的写由写守护 close 解除（≤5s）
        worker = null
        runCatching { guardPool.shutdownNow() }
    }

    // ---- 内部实现 ----

    /**
     * 派发主循环（仅 gena-notify 线程）。每次出队后无条件 flush 全部快照——这保证
     * 被丢弃的 Wake 信号对应的快照不漏发（队列非空 ⇒ worker 必然再次醒转并 flush）。
     */
    private fun workerLoop() {
        while (!stopped) {
            val t = try {
                tasks.take()
            } catch (_: InterruptedException) {
                break // stop() 中断退出
            }
            if (t is InitialTask) {
                // 同服务帧按状态发生序到达（fix 轮 I-2）：早于该初始事件入队的快照
                // 必然是更旧的状态，先于初始事件送出，避免"新状态被旧快照回滚"
                flushBroadcasts(beforeNanos = t.enqueuedAtNanos)
                deliver(t.service, t.payload, initial = true)
            }
            // 常规 flush：剩余全部快照（含晚于初始事件入队的——它们必须排在初始事件之后）
            flushBroadcasts(beforeNanos = Long.MAX_VALUE)
        }
    }

    /**
     * 取走并投递入队时间早于 [beforeNanos] 的全部快照（时间戳相同的视为"不早于"，
     * 留给本轮之后的 flush，保证在初始事件之后送达）。跨服务之间无顺序约束
     * （GENA 各订阅相互独立）。
     *
     * fix 轮 3 M-a：取走必须与判定原子——原实现 remove → 判定 → put-back 在两步之间
     * 有窗口，期间 broadcast 的新快照会被 put-back 的旧值覆盖丢失；改为对同 service
     * 的 compute 原子"满足则取走（置 null）/不满足则原样保留"，broadcast 的普通 put
     * 与 compute 在 CHM 同键上串行化，任一侧后到都表现为对最新值的正确处理。
     * deliver（网络 IO）在 compute 返回之后调用，绝不在 CHM 桶锁内做 IO。
     */
    private fun flushBroadcasts(beforeNanos: Long) {
        // 使用显式锁替代 API 24+ ConcurrentHashMap.compute（兼容 minSdk=21 且与 broadcast() 乱序保护原子协同）
        val ready = ArrayList<Pair<String, Snapshot>>()
        synchronized(snapshotLock) {
            val it = pendingSnapshots.entries.iterator()
            while (it.hasNext()) {
                val (service, snap) = it.next()
                if (snap.enqueuedAtNanos < beforeNanos) {
                    ready.add(service to snap)
                    it.remove()
                }
            }
        }
        for ((service, snap) in ready) {
            deliver(service, snap.payload, initial = false)
        }
    }

    /** 仅在 gena-notify 派发线程执行（单线程所有者）。 */
    private fun deliver(service: String, payload: String, initial: Boolean) {
        val now = clockMs()
        for (sub in subs.values) {
            if (sub.expiresAtMs <= now) {
                subs.remove(sub.sid)
                continue
            }
            if (sub.service != service) continue
            // 派发时直接使用注册期固定的 pinnedAddress（零 DNS 阻塞、防 DNS rebinding），并复检私网属性
            val resolvedAddr = sub.pinnedAddress
            if (resolvedAddr.isLoopbackAddress ||
                (!resolvedAddr.isSiteLocalAddress && !resolvedAddr.isLinkLocalAddress)
            ) {
                Log.w(TAG, "drop + remove non-private callback: sid=${sub.sid} host=${sub.callback.host}")
                subs.remove(sub.sid)
                continue
            }
            // 相同 payload 不重发
            if (sub.lastPayload == payload) continue
            // fix 轮 I-1：首帧恒 SEQ 0——从未成功送达过任何帧（lastPayload==null）的
            // 订阅，无论 initial/broadcast 都从 0 发（初始帧丢失后的重发不得以 SEQ 1
            // 开场，严格控制点会判订阅失效）；成功送达过则按订阅各自递增
            val seq = if (initial || sub.lastPayload == null) 0 else sub.seq + 1
            if (sendNotify(sub, resolvedAddr, payload, seq)) {
                sub.seq = seq
                sub.lastPayload = payload
                sub.consecutiveFailures = 0
            } else {
                sub.consecutiveFailures++
                if (sub.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    Log.w(TAG, "remove subscriber after $MAX_CONSECUTIVE_FAILURES consecutive failures: sid=${sub.sid}")
                    subs.remove(sub.sid)
                }
            }
        }
    }

    /**
     * raw Socket 发送一帧 NOTIFY。成功判定 = TCP 连接建立 + 报文写入完成；
     * 订阅方的 200 响应做 best-effort 读取（2s 超时），读不到不影响成功判定
     * （订阅方响应慢是常态，报文已交付 TCP 栈即认为送达）。
     *
     * fix 轮 3 N-1① 写守护：connect 有 2s 超时、读有 2s soTimeout，唯独 Java 阻塞
     * 写无超时且不可被 interrupt 解除——"accept 后永不读"的订阅者（零窗口）可把
     * gena-notify 单线程永久挂死在 out.write，派发停摆进而反压全服务器（N-1 攻击
     * 链）。故每条 NOTIFY 启动 [WRITE_GUARD_MS] 守护：到点仍未完成则 close 该
     * socket，阻塞写以 SocketException 解除，本帧按失败计（三败剔除）。正常完成后
     * cancel 守护；守护晚到的 close 只作用于即将/已被 finally 关闭的 socket，无副作用。
     */
    private fun sendNotify(sub: Subscription, resolvedAddr: InetAddress, payload: String, seq: Int): Boolean {
        val host = sub.callback.host ?: return false
        if (!isValidCallbackPath(sub.callback)) {
            Log.w(TAG, "drop + remove invalid callback path: sid=${sub.sid}")
            subs.remove(sub.sid)
            return false
        }
        val port = if (sub.callback.port in 1..65535) sub.callback.port else DEFAULT_CALLBACK_PORT
        val body = payload.toByteArray(Charsets.UTF_8)
        val path = sub.callback.file?.takeIf { it.isNotEmpty() } ?: "/"
        if (stopped) return false
        val sock = Socket()
        val guard = try {
            guardPool.schedule({ runCatching { sock.close() } }, WRITE_GUARD_MS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // 守护池已关闭（stop() 竞态）：绝不发起无超时保护的阻塞 connect/write
            runCatching { sock.close() }
            return false
        }
        try {
            sock.connect(InetSocketAddress(resolvedAddr, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = RESPONSE_READ_TIMEOUT_MS
            val head = buildString {
                append("NOTIFY ").append(path).append(" HTTP/1.1\r\n")
                append("HOST: ").append(host)
                if (port != DEFAULT_CALLBACK_PORT) append(':').append(port)
                append("\r\n")
                append("CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n")
                append("CONTENT-LENGTH: ").append(body.size).append("\r\n")
                append("NT: upnp:event\r\n")
                append("NTS: upnp:propchange\r\n")
                append("SID: ").append(sub.sid).append("\r\n")
                append("SEQ: ").append(seq).append("\r\n")
                append("CONNECTION: close\r\n")
                append("\r\n")
            }
            val out = sock.getOutputStream()
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
            try {
                sock.getInputStream().read(responseScratch)
            } catch (_: Exception) {
                // 订阅方不回/慢回/守护 close：不影响成功判定（写已完成即视为送达）
            }
            return true
        } catch (t: Exception) {
            Log.d(TAG, "NOTIFY failed: sid=${sub.sid} host=$host:$port ${t.javaClass.simpleName}: ${t.message}")
            return false
        } finally {
            guard?.cancel(false)
            runCatching { sock.close() }
        }
    }

    private companion object {
        const val TAG = "SubRegistry"
        const val MIN_TIMEOUT_SEC = 60
        const val MAX_TIMEOUT_SEC = 86_400
        const val MAX_CONSECUTIVE_FAILURES = 3
        const val CONNECT_TIMEOUT_MS = 2_000
        const val RESPONSE_READ_TIMEOUT_MS = 2_000
        const val DEFAULT_CALLBACK_PORT = 80

        /** 订阅表容量上限（fix 轮 I-2①）：超限 register 抛 IllegalStateException → 503 */
        const val MAX_SUBSCRIPTIONS = 32

        /** 单来源 IP 订阅数上限（A-5）：防单台设备占满全局 32 个订阅槽位 */
        const val MAX_SUBSCRIPTIONS_PER_IP = 4

        /** 派发任务队列容量（fix 轮 I-2②）：initial offer 超时降级、Wake 满则丢，内存有界 */
        const val TASK_QUEUE_CAPACITY = 64

        /** NOTIFY 写守护（fix 轮 3 N-1①）：全程（connect+写+读）超过即 close socket 解除阻塞 */
        const val WRITE_GUARD_MS = 5_000L

        /** 初始事件入队超时（fix 轮 3 N-1③）：超时丢弃降级，不挂死连接线程 */
        const val INITIAL_ENQUEUE_TIMEOUT_MS = 10_000L
    }
}

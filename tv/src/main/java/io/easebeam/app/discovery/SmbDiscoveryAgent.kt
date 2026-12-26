package io.easebeam.app.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import io.easebeam.app.Net
import io.easebeam.app.lan.SmbProber
import io.easebeam.domain.lan.DiscoveryGate
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanSessionRegistry
import io.easebeam.domain.lan.SmbDiscovery
import java.net.Inet4Address
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SMB 自动发现编排载体（spec §3.3 第三类连接所有权=DlnaDiscoveryAgent T7 同款生命周期
 * 惯例；D-M2-11 运行时模型，M2 W2 Task 9）：mDNS（NsdManager `_smb._tcp.`）∥ 445 子网
 * 扫描（[DiscoveryExecutor.scan]）双源 → [SmbDiscovery.merge] 合并 → [SmbProber] 逐主机
 * 轻客户端探测 → 谓词分类 → listener 渐进回调。
 *
 * 隐私门控（D-M2-11 R1 P3-3a）：[DiscoveryGate]（T4 落位，KDoc 引用）驱动
 * pageEnter/[start]、menuPress/[restart]、pageExit/[stop]——start 恒 START_SCAN、
 * IDLE 中 MENU 忽略（未进页面不扫=隐私边界）、PAGE_EXIT 仅 RUNNING 时 STOP_SCAN。
 * gate 在 agent monitor 内驱动（@Synchronized start/restart/stop 串行化，T7 search/stop
 * 同款），满足其「UI 线程串行驱动、无自身同步」的前提约定。
 *
 * 编排时序（D-M2-11 R2 P2-3 时钟钉死）：发现段= mDNS 收集窗口 2s（含串行 resolve 排队
 * ——pre-12 单 resolve 限制，单 resolver 线程逐个）+ 在途宽限 ≤1s ∥ 445 扫描 ≤5s
 * （254×300ms÷64×2 轮≈2.4s），两闩各自到点即走、整体锚 ≈5s（提前全 done 则提前进探测
 * 段——渐进优先）；探测段总预算 10s 自发现段结束起算（8 线程探测池自然限并发，逐主机
 * 随流水线即到即探，端到端 ≤15s 成立）；超预算剩余主机静默弃（MENU 重扫可再探）。
 *
 * 回调契约：listener 每主机出结果即回调一次**当前累计快照**（非纯增量 delta——调用方
 * 整表替换渲染即可幂等上屏；「渐进」指无需等全段结束）。**回调在后台线程**（探测调度
 * 线程），UI 切换归调用方（runOnUiThread）。stop 后迟到回调一律丢弃（窗口身份+收尾位
 * 复核，T7 finish/收尾裁决惯例）；无 onDone 信号（计划钉死 listener 单参契约——终态
 * 合成归 Task 10 UI 状态机，经扫描标记自行推断）。
 *
 * 候选落位：Guest.cfg 写入 [LanSessionRegistry]（`disc-` 临时 serverId，不落 ServerStore
 * ——「结果不持久化」隐私边界；protocol=SMB/port=445/share=首个命中/displayName=host/
 * anonymous=false）；重扫产出新 disc- 条目（旧条目进程内存自然共存，无清理口——量级
 * 个位数无害，LanSessionRegistry 随进程消亡）。
 *
 * 线程模型：
 * - `smb-discovery-agent`（daemon，编排线程）：驱动发现段等待/探测段派发；
 * - `smb-discovery-mdns`（daemon，单 resolver）：pre-12 单 resolve 串行（逐名 settle
 *   交接 1.2s 上限）；
 * - `smb-discovery-mdns-win`（daemon）：窗口线程（2s 到点 stopServiceDiscovery→宽限收
 *   resolver→mdnsDone）；
 * - 扫描在 DiscoveryExecutor 专属 `smb-discovery-scan` 线程、探测经其 8 线程池执行
 *   （**不经 LanIoExecutor**——设计禁令），每主机另派 `smb-discovery-probe-host-N`
 *   调度线程阻塞等待探测结果（T7 desc 线程同款「每目标一线程阻塞等池内结果」形态）；
 * - 所有回调（onOpen 收集/探测分类/listener）均不在 UI 线程。
 *
 * NsdManager 事实注（D-M2-11 R1 P3-2）：无需 MulticastLock（系统守护进程代收组播，
 * 勿与 SSDP 自持锁混用）；[context] 传 applicationContext；null（纯 JVM 测试环境）时
 * mDNS 段降级跳过（扫描+探测兜底——spike 实测此类家用 LAN 的 mDNS 段预计恒空）。
 * [scanHostsProvider] 为测试缝（模拟器 NAT 拓扑下本机网卡枚举=10.0.2.x 不可达真实
 * 网段，整机联调自证注入目标集；生产路径不受影响——见 T9 报告披露）。
 */
class SmbDiscoveryAgent(
    /** NsdManager 载体（applicationContext）；null（纯 JVM 测试）时跳过 mDNS 段。 */
    private val context: Context? = null,
    private val executor: DiscoveryExecutor = DiscoveryExecutor(),
    private val prober: SmbProber = SmbProber(executor),
    /** 扫描目标源（测试缝）：默认 null → 活动网卡枚举→subnetCidr→allCidrHosts 展开。 */
    private val scanHostsProvider: (() -> List<String>?)? = null,
) {

    /** 发现候选行（Task 10 列表态 SMB 分区行模型）。 */
    sealed class DiscoveryCandidate {
        /**
         * guest 可播候选：cfg 已入 [LanSessionRegistry]（`disc-` 临时 id），UI 直播浏览/
         * 播放（lan:// URI 经 LanRuntime.resolve 命中）。displayName=host 口径。
         */
        data class Guest(
            val displayName: String,
            val host: String,
            val cfg: LanServerConfig,
            /** 探测命中的全部共享名（D-M10-4：UI 共享选择对话框的候选源）。 */
            val shares: List<String> = emptyList(),
        ) : DiscoveryCandidate()

        /** 预填行：会话被拒或零命中（存名的盒子型主机）——host/port 供 AddServerDialog 预填。 */
        data class NeedsCreds(val host: String, val port: Int) : DiscoveryCandidate()
    }

    private val gate = DiscoveryGate()

    @Volatile
    private var listener: ((List<DiscoveryCandidate>) -> Unit)? = null

    /** 当前活动会话（窗口身份裁决键——T7 window 字段同款；null=无活动窗口）。 */
    @Volatile
    private var session: Session? = null

    /** 设置候选回调（后台线程渐进整表快照；见类 KDoc 回调契约）。 */
    fun setListener(l: (List<DiscoveryCandidate>) -> Unit) {
        listener = l
    }

    /** 进页面（PAGE_ENTER）：恒 START_SCAN。RUNNING 中再调即重扫（gate 状态不变）。 */
    @Synchronized
    fun start() {
        gate.on(DiscoveryGate.Event.PAGE_ENTER) // 恒 START_SCAN（gate 状态机契约）
        launchSession()
    }

    /** MENU 重扫（MENU_PRESS）：仅 RUNNING 时 START_SCAN；IDLE 中 IGNORE（隐私边界）。 */
    @Synchronized
    fun restart() {
        if (gate.on(DiscoveryGate.Event.MENU_PRESS) == DiscoveryGate.Action.START_SCAN) {
            launchSession()
        }
    }

    /** 页面退出（PAGE_EXIT）：取消扫描/探测并全量 close（执行侧=DiscoveryExecutor 两入口）。 */
    @Synchronized
    fun stop() {
        if (gate.on(DiscoveryGate.Event.PAGE_EXIT) == DiscoveryGate.Action.STOP_SCAN) {
            cancelSession()
        }
    }

    // ------------------------------------------------------------ 会话生命周期

    /** 开新会话（monitor 内）：先收旧会话（T7 search 先 stop 再开窗同款；旧回调全丢弃）。 */
    private fun launchSession() {
        cancelSession()
        val w = Session()
        session = w
        Thread({ orchestrate(w) }, AGENT_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 取消当前会话（monitor 内；stop/restart/launchSession 共用收口）。幂等。
     *
     * 探测旗标**双扫**（T9 R1 I-1——stop 与探测提交间漏扫竞态窗）：probeHost 的
     * cancelled 检查与 [DiscoveryExecutor.probe] 内 liveFlags 注册之间存在残窗，stop
     * 的即时单扫可能扫不到刚要注册的旧会话旗标（连接多存活至多一个预算周期）。即时扫
     * 在 monitor 内执行（stop 调用方可能持 UI 线程，**不睡眠**）；延迟补扫由 daemon
     * 线程小憩 [PROBE_SWEEP_DELAY_MS]=200ms（覆盖提交路径耗时）后按**同一旧会话 tag**
     * 定向补扫——tag 归属隔离保证 restart 后新会话已注册旗标不被误伤（新会话探测段
     * 最早也需经 mDNS/扫描段后才提交，补扫误伤本就不可达，tag 为双保险）。
     */
    private fun cancelSession() {
        val cur = session ?: return
        session = null
        cur.cancelled.set(true) // 迟到的发现/探测结果一律丢弃
        stopMdns(cur)
        cur.probeDispatchPool?.shutdownNow()
        executor.cancelScan()
        executor.cancelAllProbes(cur) // 即时扫（monitor 内）：已注册的在途旧会话旗标全置位
        Thread({
            try {
                Thread.sleep(PROBE_SWEEP_DELAY_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            executor.cancelAllProbes(cur) // 延迟补扫（按旧会话 tag 定向）：闭合「注册前残窗」
        }, PROBE_SWEEP_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 会话收尾（编排线程 finally，T7 finish 收尾裁决惯例）：窗口身份复核——本会话已被
     * stop/重扫收走则静默退场（不置收尾位）；复核通过置收尾位（迟到探测回调丢弃）。
     */
    private fun finishSession(w: Session) {
        synchronized(this) {
            if (session !== w) return // 旧会话静默退场
            session = null
        }
        w.finished.set(true)
        w.probeDispatchPool?.shutdownNow()
        stopMdns(w) // 幂等 CAS：窗口正常收尾与页面退出共用一个 stopServiceDiscovery 入口
    }

    // ------------------------------------------------------------ 编排（发现段 → 探测段）

    private fun orchestrate(w: Session) {
        try {
            startMdns(w)
            startScan(w)
            val segmentStart = System.nanoTime()
            // —— 发现段锚（D-M2-11 R2 P2-3）：mDNS 2s+1s 宽限 ∥ 扫描 ≤5s，锚 ≈5s ——
            awaitOrCancel(w.mdnsDone, MDNS_TOTAL_WINDOW_MS, w)
            awaitOrCancel(w.scanDone, remainingMs(segmentStart, SEGMENT_ANCHOR_MS), w)
            if (w.cancelled.get()) return
            // —— 探测段：总预算 10s 自发现段结束起算（R2 P2-3：5+10=15 成立）——
            val mdnsSnapshot = synchronized(w.mdnsHosts) { w.mdnsHosts.toList() }
            val scanSnapshot = synchronized(w.scanHosts) { w.scanHosts.toList() }
            val merged = SmbDiscovery.merge(mdnsSnapshot, scanSnapshot)
            Log.i(TAG, "probe segment start: mdns=${mdnsSnapshot.size} scan=${scanSnapshot.size} merged=${merged.size}")
            val probeDeadline = System.nanoTime() + PROBE_SEGMENT_BUDGET_MS * 1_000_000L
            // 两段式派发（T9 R2 I-3）：先按预算/取消规则裁出实际派发集，闩再按其实际
            // 数目计数——break 跳过的槽位不占闩，收尾等待不再空转至多 12s
            val dispatch = ArrayList<Dispatch>(merged.size)
            for ((i, h) in merged.withIndex()) {
                if (w.cancelled.get()) return
                val remainingMs = (probeDeadline - System.nanoTime()) / 1_000_000
                if (remainingMs < PROBE_MIN_REMAINING_MS) {
                    // 总预算耗尽/不足一次有效探测：剩余主机静默弃（本轮不补探，MENU 手动重扫可再探）
                    Log.i(TAG, "探测段预算耗尽，剩余 ${merged.size - i} 主机静默弃")
                    break
                }
                // 每主机硬预算 6s（D-M2-11 R2 P2-3 钉死）与段剩余额取 min（T9 R1 M-1：
                // 段内预算仅作总墙，不得放大单主机上界）
                dispatch.add(Dispatch(h, minOf(SmbProber.PER_HOST_BUDGET_MS, remainingMs), i))
            }
            val latch = CountDownLatch(dispatch.size)
            if (dispatch.isNotEmpty()) {
                val poolSize = minOf(dispatch.size, PROBE_DISPATCH_MAX_THREADS)
                val seq = AtomicInteger(0)
                val pool = Executors.newFixedThreadPool(poolSize) { r ->
                    Thread(r, "$PROBE_HOST_THREAD_PREFIX-${seq.incrementAndGet()}").apply { isDaemon = true }
                }
                w.probeDispatchPool = pool
                try {
                    for (d in dispatch) {
                        if (w.cancelled.get()) {
                            latch.countDown()
                            continue
                        }
                        try {
                            pool.execute {
                                val rem = (probeDeadline - System.nanoTime()) / 1_000_000
                                val budget = minOf(d.budgetMs, rem)
                                if (budget < PROBE_MIN_REMAINING_MS) {
                                    latch.countDown()
                                    return@execute
                                }
                                probeHost(w, d.host, budget, latch)
                            }
                        } catch (_: RejectedExecutionException) {
                            latch.countDown()
                        }
                    }
                    pool.shutdown()
                    awaitProbeSettle(w, latch)
                } finally {
                    pool.shutdownNow()
                    if (w.probeDispatchPool === pool) w.probeDispatchPool = null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "orchestration aborted: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            finishSession(w)
        }
    }

    /** 闩等待（可取消轮询：200ms 粒度察觉页面退出，stop 响应性优于整段 await）。 */
    private fun awaitOrCancel(latch: CountDownLatch, timeoutMs: Long, w: Session): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!w.cancelled.get() && System.nanoTime() < deadline) {
            if (latch.await(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) return true
        }
        return latch.count == 0L
    }

    private fun awaitProbeSettle(w: Session, latch: CountDownLatch) {
        awaitOrCancel(latch, PROBE_SEGMENT_BUDGET_MS + PROBE_LATCH_SLACK_MS, w)
    }

    private fun remainingMs(from: Long, budgetMs: Long): Long =
        (budgetMs * 1_000_000 - (System.nanoTime() - from)) / 1_000_000

    // ------------------------------------------------------------ 探测段（每主机调度线程）

    /**
     * 单主机探测（调度线程阻塞等待池内结果——T7 desc 线程同款）：探测 → 谓词分类 →
     * 候选入累计表 → listener 回调整表快照（后台线程）。取消/收尾后迟到结果丢弃。
     * [ownerTag] 携带会话身份：stop 延迟补扫按本会话 tag 定向置位（T9 R1 I-1）。
     */
    private fun probeHost(w: Session, h: SmbDiscovery.Host, budgetMs: Long, latch: CountDownLatch) {
        try {
            if (w.cancelled.get() || w.finished.get()) return
            val verdict = prober.probe(h.host, h.port, budgetMs, ownerTag = w)
            if (w.cancelled.get() || w.finished.get()) return // 取消/收尾后迟到结果丢弃（不刷 UI）
            val candidate = classify(h, verdict) ?: return // NotSmb：不上屏
            w.candidates.add(candidate)
            if (!w.cancelled.get() && !w.finished.get()) {
                listener?.invoke(synchronized(w.candidates) { w.candidates.toList() })
            }
        } catch (t: Throwable) {
            Log.w(TAG, "probe host ${h.host} 异常: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            latch.countDown()
        }
    }

    /**
     * 谓词分类（D-M2-11 R2 P2-1 钉死）：Open 非空→Guest（cfg 入 [LanSessionRegistry]）；
     * Open 空（会话可建零命中）或 AuthRejected→NeedsCreds 预填行；NotSmb→不上屏（null）。
     */
    private fun classify(h: SmbDiscovery.Host, v: SmbProber.ProbeVerdict): DiscoveryCandidate? = when (v) {
        is SmbProber.ProbeVerdict.Open ->
            if (v.shares.isEmpty()) {
                DiscoveryCandidate.NeedsCreds(h.host, h.port)
            } else {
                val base = LanServerConfig(
                    id = "",
                    protocol = LanProtocol.SMB,
                    host = h.host,
                    port = h.port,
                    share = v.shares.first(),
                    displayName = h.host,
                    anonymous = false,
                )
                val id = LanSessionRegistry.put(base)
                DiscoveryCandidate.Guest(
                    displayName = h.host,
                    host = h.host,
                    cfg = base.copy(id = id),
                    shares = v.shares,
                )
            }
        SmbProber.ProbeVerdict.AuthRejected -> DiscoveryCandidate.NeedsCreds(h.host, h.port)
        SmbProber.ProbeVerdict.NotSmb -> null
    }

    // ------------------------------------------------------------ mDNS 段（NsdManager）

    private fun startMdns(w: Session) {
        val nsd = context?.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            Log.i(TAG, "NsdManager 不可用，mDNS 段跳过（扫描+探测兜底）")
            w.mdnsDone.countDown()
            return
        }
        w.nsd = nsd
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "mdns discovery started: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mdns start failed: $serviceType code=$errorCode")
                w.mdnsDone.countDown()
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (w.cancelled.get()) return
                Log.d(TAG, "mdns found: ${serviceInfo.serviceName}")
                w.resolveQueue.offer(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                // 窗口内上下线抖动不回删已记录主机（本轮 merge 已含；下轮重扫自然修正）
            }

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mdns stop failed: $serviceType code=$errorCode（宽限自尽——resolver 到点退出）")
            }
        }
        w.discoveryListener = listener
        try {
            nsd.discoverServices(SMB_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            Log.w(TAG, "discoverServices 失败: ${t.javaClass.simpleName}: ${t.message}")
            w.mdnsDone.countDown()
            return
        }
        Thread({ resolveLoop(w, nsd) }, MDNS_RESOLVER_THREAD_NAME).apply {
            isDaemon = true
            w.resolverThread = this
            start()
        }
        Thread({ mdnsWindow(w) }, MDNS_WINDOW_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    }

    /** mDNS 窗口线程：2s 到点 stopServiceDiscovery（宽限开始）→ 收 resolver（≤1s）→ mdnsDone。 */
    private fun mdnsWindow(w: Session) {
        try {
            Thread.sleep(MDNS_WINDOW_MS)
        } catch (_: InterruptedException) {
            // 页面退出不经此线程（cancel 走 CAS+停止入口）；窗口自然到点无害
        }
        stopMdns(w)
        val r = w.resolverThread
        if (r != null && r !== Thread.currentThread()) {
            try {
                r.join(MDNS_GRACE_MS)
            } catch (_: InterruptedException) {
            }
        }
        w.mdnsDone.countDown()
    }

    /**
     * 串行 resolve 循环（pre-12 单 resolve 并发限制 → 单线程逐个）：发现集逐个
     * resolveService，每名 settle（或 1.2s 无人应答放弃）才下一个；宽限到点（窗口+1s）
     * 退出。迟到的 resolve 回调由 [recordMdns] 宽限检查丢弃。
     */
    @Suppress("DEPRECATION") // 经典 resolveService 覆盖 minSdk 21 全量（Executor 变体仅 API 34+）
    private fun resolveLoop(w: Session, nsd: NsdManager) {
        val graceDeadline = System.nanoTime() + MDNS_TOTAL_WINDOW_MS * 1_000_000
        while (!w.cancelled.get() && System.nanoTime() < graceDeadline) {
            val info = w.resolveQueue.poll(RESOLVE_POLL_MS, TimeUnit.MILLISECONDS) ?: continue
            if (w.cancelled.get()) break
            val settled = CountDownLatch(1)
            val rl = object : NsdManager.ResolveListener {
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    recordMdns(w, serviceInfo)
                    settled.countDown()
                }

                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.d(TAG, "resolve failed: ${serviceInfo.serviceName} code=$errorCode")
                    settled.countDown()
                }
            }
            try {
                nsd.resolveService(info, rl)
            } catch (t: Throwable) {
                Log.d(TAG, "resolveService 异常: ${t.javaClass.simpleName}: ${t.message}")
                continue
            }
            try {
                settled.await(RESOLVE_SETTLE_MS, TimeUnit.MILLISECONDS) // 串行交接（超时=放弃该名）
            } catch (_: InterruptedException) {
                break
            }
        }
        w.mdnsDone.countDown() // resolver 退出兜底（与窗口线程双保险，latch 幂等）
    }

    @Suppress("DEPRECATION") // NsdServiceInfo.host 于 API 34 标记废弃但仍可用（minSdk 21 无替代面）
    private fun recordMdns(w: Session, info: NsdServiceInfo) {
        if (w.cancelled.get() || System.nanoTime() > w.mdnsGraceEndNanos) return // 宽限外迟到回调丢弃
        val addr = info.host ?: return // 未解析出地址：扫描兜底路径覆盖
        val ip = addr.hostAddress ?: return
        val port = info.port
        if (port <= 0) return
        w.mdnsHosts.add(SmbDiscovery.Host(ip, port, fromMdns = true))
        Log.d(TAG, "mdns resolved: ${info.serviceName} → $ip:$port")
    }

    /** stopServiceDiscovery（幂等 CAS：仅首次生效）；系统服务在位才调。 */
    private fun stopMdns(w: Session) {
        if (!w.mdnsStopped.compareAndSet(false, true)) return
        val nsd = w.nsd ?: return
        val l = w.discoveryListener ?: return
        try {
            nsd.stopServiceDiscovery(l)
        } catch (t: Throwable) {
            Log.w(TAG, "stopServiceDiscovery 失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------ 扫描段（DiscoveryExecutor NIO）

    private fun startScan(w: Session) {
        val hosts = scanHosts()
        if (hosts.isEmpty()) {
            Log.i(TAG, "无活动网卡网段可扫（未连网/仅 IPv6）——扫描段空过")
            w.scanDone.countDown()
            return
        }
        Log.i(TAG, "scan start: ${hosts.size} hosts")
        executor.scan(
            hosts,
            port = SMB_PORT,
            timeoutMs = SCAN_CONNECT_TIMEOUT_MS,
            rounds = SCAN_ROUNDS,
            onOpen = { ip ->
                if (!w.cancelled.get()) w.scanHosts.add(SmbDiscovery.Host(ip, SMB_PORT, fromMdns = false))
            },
            onDone = { w.scanDone.countDown() },
        )
    }

    /**
     * 扫描目标集：活动网卡逐个 [SmbDiscovery.subnetCidr] → [SmbDiscovery.allCidrHosts]
     * 展开（254/网段，D-M2-11 编排算式），多网卡并集去重；本机自身地址剔除（不产自指
     * 候选）。[scanHostsProvider] 非空时取其返回（测试缝，见类 KDoc）。
     */
    private fun scanHosts(): List<String> {
        scanHostsProvider?.let { provider -> return (provider() ?: emptyList()).distinct() }
        val selfIps = HashSet<String>()
        val out = LinkedHashSet<String>()
        for (nif in Net.lanInterfaces()) {
            for (addr in Collections.list(nif.inetAddresses)) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    addr.hostAddress?.let { selfIps.add(it) }
                }
            }
        }
        for (nif in Net.lanInterfaces()) {
            for (addr in Collections.list(nif.inetAddresses)) {
                val ip = (addr as? Inet4Address)?.hostAddress ?: continue
                val cidr = SmbDiscovery.subnetCidr(ip) ?: continue
                out.addAll(SmbDiscovery.allCidrHosts(cidr))
            }
        }
        out.removeAll(selfIps)
        return out.toList()
    }

    /** 探测段单主机派发项（两段式派发中间态——先裁集后建闩，T9 R2 I-3）。 */
    private data class Dispatch(val host: SmbDiscovery.Host, val budgetMs: Long, val index: Int)

    /**
     * 单轮发现会话（窗口作用域——T7 Window 同款：状态随会话新建自洽，防 stop/重扫竞态
     * 误操作新会话状态）。
     */
    private class Session {
        /** 页面退出/重扫取消位：置位后迟到的发现/探测结果一律丢弃。 */
        val cancelled = AtomicBoolean(false)

        /** 收尾位：正常收尾（finishSession 复核通过）后迟到的探测回调丢弃。 */
        val finished = AtomicBoolean(false)

        /** mDNS 段已执行 stopServiceDiscovery（幂等 CAS——窗口到点收尾与页面退出共用入口）。 */
        val mdnsStopped = AtomicBoolean(false)

        /**
         * mDNS 宽限线（**Session 构造时刻起**窗口+宽限）：过线 resolve 回调丢弃。
         * 双时钟并存披露（T9 R2 I-2）：resolver 循环另有自记 graceDeadline（线程启动
         * 时刻锚）——构造锚早于线程启动，本线略更保守（先到者生效，方向安全）。
         */
        val mdnsGraceEndNanos = System.nanoTime() + MDNS_TOTAL_WINDOW_MS * 1_000_000

        /** 候选累计（渐进回调=当前累计快照整表替换）。 */
        val candidates: MutableList<DiscoveryCandidate> = Collections.synchronizedList(ArrayList())

        /** mDNS resolve 命中主机（fromMdns=true，merge 优先）。 */
        val mdnsHosts: MutableList<SmbDiscovery.Host> = Collections.synchronizedList(ArrayList())

        /** 445 扫描开放主机。 */
        val scanHosts: MutableList<SmbDiscovery.Host> = Collections.synchronizedList(ArrayList())

        /** 发现集 resolve 排队（单 resolver 串行消费）。 */
        val resolveQueue = LinkedBlockingQueue<NsdServiceInfo>()

        /** mDNS 段收尾闩（窗口+宽限到点 / resolver 退出 / 启动失败任一）。 */
        val mdnsDone = CountDownLatch(1)

        /** 扫描段收尾闩（DiscoveryExecutor.scan onDone）。 */
        val scanDone = CountDownLatch(1)

        // mDNS 内部载体（NsdManager 不可用为 null）
        @Volatile
        var nsd: NsdManager? = null

        @Volatile
        var discoveryListener: NsdManager.DiscoveryListener? = null

        @Volatile
        var resolverThread: Thread? = null

        @Volatile
        var probeDispatchPool: ExecutorService? = null
    }

    private companion object {
        const val TAG = "SmbDiscoveryAgent"

        /** DNS-SD 服务类型（D-M2-11 R2 核正：广播方为 Samba/NAS 类，Windows 不广播——扫描兜底必要）。 */
        const val SMB_SERVICE_TYPE = "_smb._tcp."

        /** SMB 端口（扫描/候选口径）。 */
        const val SMB_PORT = 445

        /** mDNS 收集窗口 2s（含串行 resolve 排队——R2 P2-3 钉死）。 */
        const val MDNS_WINDOW_MS = 2_000L

        /** 在途 resolve 宽限 ≤1s（窗口到即停收、在途完成即止，不延长总预算）。 */
        const val MDNS_GRACE_MS = 1_000L

        /** mDNS 段总窗（窗口+宽限）——orchestrator await 上限与 resolver 退出线。 */
        const val MDNS_TOTAL_WINDOW_MS = MDNS_WINDOW_MS + MDNS_GRACE_MS

        /** 单名 resolve 交接上限（无人应答即放弃该名，串行不悬挂）。 */
        const val RESOLVE_SETTLE_MS = 1_200L

        /** resolve 队列轮询醒转间隔。 */
        const val RESOLVE_POLL_MS = 200L

        /** 445 扫描单连接超时 300ms（254×300ms÷64×2 轮≈2.4s——D-M2-11 扫描预算算式）。 */
        const val SCAN_CONNECT_TIMEOUT_MS = 300

        /** 扫描轮数（次轮仅对无响应地址）。 */
        const val SCAN_ROUNDS = 2

        /** 发现段锚 ≈5s=max(mDNS 2s+1s 宽限, 扫描 ≤5s)；两闩提前 done 则提前进探测段。 */
        const val SEGMENT_ANCHOR_MS = 5_000L

        /** 探测段总预算 10s 自发现段结束起算（R2 P2-3）。 */
        const val PROBE_SEGMENT_BUDGET_MS = 10_000L

        /**
         * 探测段派发门槛（T9 R1 M-2）= [SmbProber.CONNECT_TIMEOUT_MS] + [SmbProber.MIN_NAME_BUDGET_MS]
         * = 3s+2s=5s：段尾剩余不足 5s 不再派发新主机（=设计「预算耗尽静默弃」），而任何
         * 被派发主机保证至少可尝试一次建连+一个名单名——原 1s 门槛会让段尾派发主机零名
         * 可试即判 NeedsCreds，违背 M2-32「guest 通=可播候选」精神。
         */
        const val PROBE_MIN_REMAINING_MS = SmbProber.CONNECT_TIMEOUT_MS + SmbProber.MIN_NAME_BUDGET_MS

        /** probeLatch 安全等待弹性（探测预算有界 +slack）。 */
        const val PROBE_LATCH_SLACK_MS = 2_000L

        /** 闩等待取消轮询粒度（stop 响应性）与探测补扫延迟（I-1 双扫：覆盖提交路径耗时）。 */
        const val POLL_INTERVAL_MS = 200L
        const val PROBE_SWEEP_DELAY_MS = 200L

        const val AGENT_THREAD_NAME = "smb-discovery-agent"
        const val MDNS_RESOLVER_THREAD_NAME = "smb-discovery-mdns"
        const val MDNS_WINDOW_THREAD_NAME = "smb-discovery-mdns-win"
        const val PROBE_HOST_THREAD_PREFIX = "smb-discovery-probe-host"
        const val PROBE_SWEEP_THREAD_NAME = "smb-discovery-sweep"
        const val PROBE_DISPATCH_MAX_THREADS = 8
    }
}

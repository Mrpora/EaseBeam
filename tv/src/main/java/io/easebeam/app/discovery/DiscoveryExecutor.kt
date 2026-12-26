package io.easebeam.app.discovery

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * SMB 自动发现专用执行器（spec §3.3「SMB 发现不走 LanIoExecutor」/ D-M2-11 运行时模型，
 * M2 W2 Task 9；设计禁令：扫描与探测**绝不进 LanIoExecutor**——后者固定 4 线程，扫描
 * 序列化会饿死浏览 IO）。两类载体：
 *
 * - **扫描相**（[scan]）：单线程 NIO selector 非阻塞 connect（**不是** 64 线程——低内存
 *   投影仪约束，D-M2-11 R2 P2-5 载体钉死），在途连接上限 [IN_FLIGHT_LIMIT]=64、单连接
 *   300ms 超时；rounds=2 第二轮**仅对超时（无响应）地址**重试（connect 拒绝/不可达属
 *   确定性裁决，不重试——失败不重试无退避风暴纪律）。专用 daemon 线程
 *   `smb-discovery-scan`（selector 在该线程跑）；onOpen/onDone 均在扫描线程回调，UI
 *   切换归调用方；onDone 恰好一次（[cancelScan] 取消路径不触发——T7 stop 语义同款）。
 * - **探测相**（[probe]）：8 线程池（daemon `smb-discovery-probe-N`）submit-timeout——
 *   沿 `LanIoExecutor` 纪律（提交级预算兜底 + CancelFlag 阶段自检）**自实现**（自行决策，
 *   T9 报告披露；差异见 [CancelFlag] KDoc：探测产物为值对象无资源型收留机制）。探测池
 *   与扫描线程互不阻塞（各自独立线程集）。
 *
 * 生命周期（D-M2-11「页面退出即取消并全量 close 探测连接」的执行侧）：SmbDiscoveryAgent
 * 的 stop → [cancelScan] + [cancelAllProbes]（在途 CancelFlag 全置位，各 op 于下一阶段
 * 边界自检抛出并经自身 finally 全链 close 连接/会话/share）；[shutdown] 另停探测池
 * （进程退出/测试收尾路径）。
 *
 * 进程单例语义由调用方持有（SmbDiscoveryAgent 默认参每实例一池仅供测试自包含，沿
 * LanIoExecutor 注入纪律）；本类允许多实例构造（测试隔离），无全局可变态。
 */
class DiscoveryExecutor {

    private val probeExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        PROBE_POOL_SIZE,
        PROBE_POOL_SIZE,
        THREAD_KEEPALIVE_SECONDS,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        object : ThreadFactory {
            private val seq = AtomicInteger(0)
            override fun newThread(r: Runnable): Thread =
                Thread(r, "$PROBE_THREAD_PREFIX-${seq.incrementAndGet()}").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    /** 在途探测 CancelFlag 登记表（[cancelAllProbes] 全置位的依据；CHM 键集并发读写）。 */
    private val liveFlags = ConcurrentHashMap<CancelFlag, Boolean>()

    /** 当前活动扫描会话（单活动扫描防御：重入 scan 先收旧会话）。 */
    @Volatile
    private var activeScan: ScanSession? = null

    /**
     * 非阻塞 TCP 445 扫描：hosts 分批（每批 ≤[IN_FLIGHT_LIMIT] 在途）非阻塞 connect，
     * select 轮询 finishConnect，300ms 内就绪即判开放（onOpen 回调，扫描线程）；超时
     * 地址集在下一轮重扫（rounds 轮，后续轮只含上轮超时集——拒绝/不可达不重试）。
     * 全部批次完成（或整体失败）后 onDone 恰好一次；取消路径不触发。
     */
    fun scan(
        hosts: List<String>,
        port: Int = 445,
        timeoutMs: Int = 300,
        rounds: Int = 2,
        onOpen: (String) -> Unit,
        onDone: () -> Unit,
    ) {
        cancelScan() // 防御性单活动扫描（编排层正常时序已先行 cancel）
        val s = ScanSession()
        activeScan = s
        Thread({ runScan(s, hosts.distinct(), port, timeoutMs, rounds, onOpen, onDone) }, SCAN_THREAD_NAME)
            .apply {
                isDaemon = true
                start()
            }
    }

    /** 取消在途扫描（页面退出/重扫）：唤醒+关闭全部在途通道，select 循环 50ms 内察觉退出；不触发 onDone。 */
    fun cancelScan() {
        activeScan?.let { s ->
            s.cancelled = true
            runCatching { s.selector?.wakeup() }
            for (ch in s.channels.keys) {
                runCatching { ch.close() }
            }
        }
    }

    /**
     * 探测提交（submit-timeout）：op 须在 budgetMs 内完成；超时即孤儿化——[CancelFlag]
     * 置位（op 于阶段边界 check 抛 IOException，经自身 finally 回收资源）+ future.cancel(true)
     * （阻塞中的 SMBJ Socket 调用不响应中断，由 smbj 请求级超时兜底自尽）。执行异常原样
     * 重抛（SMBApiException 等类型供探测分类）；超时抛 [IOException]（message 含预算值，
     * 供日志归因）。[ownerTag] 为取消归属标记（T9 R1 I-1）：调用方携带会话身份，
     * [cancelAllProbes] 按 tag 定向扫——补扫不误伤重扫新会话的旗标。
     */
    fun <T> probe(host: String, budgetMs: Long, op: (CancelFlag) -> T, ownerTag: Any? = null): T {
        val flag = CancelFlag(budgetMs, ownerTag)
        liveFlags[flag] = true
        val future = probeExecutor.submit(Callable { op(flag) })
        return try {
            future.get(budgetMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            flag.orphanize()
            throw IOException("probe $host 探测预算超时（>${budgetMs}ms），孤儿任务自清理")
        } catch (e: ExecutionException) {
            throw when (val c = e.cause) {
                is Exception -> c
                else -> IOException("probe $host 执行失败", c)
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            flag.orphanize()
            Thread.currentThread().interrupt()
            throw IOException("probe $host 被中断", e)
        } finally {
            liveFlags.remove(flag)
        }
    }

    /**
     * 在途探测 CancelFlag 全置位（页面退出全量 close 语义）：各 op 于下一阶段边界自检
     * 退出并 close。[ownerTag] 非空时仅命中同 tag 旗标（T9 R1 I-1 双扫的归属隔离：
     * stop/restart 的延迟补扫按旧会话 tag 定向，不误伤新会话已注册旗标）；null 全扫
     * （[shutdown]/测试收尾口径）。
     */
    fun cancelAllProbes(ownerTag: Any? = null) {
        for (f in liveFlags.keys) {
            if (ownerTag == null || f.ownerTag === ownerTag) f.orphanize()
        }
    }

    /** 仅测试/进程退出路径调用：取消扫描+全置位在途探测+停探测池。 */
    fun shutdown() {
        cancelScan()
        cancelAllProbes()
        probeExecutor.shutdownNow()
    }

    // ------------------------------------------------------------ 扫描相（NIO selector 单线程）

    /** 单次扫描会话：selector + 取消位 + 在途通道登记（cancel 强制 close 的依据）。 */
    private class ScanSession {
        /** selector 由扫描线程惰性打开（open 抛 IOException 归 runScan 失败路径）。 */
        @Volatile
        var selector: Selector? = null

        val channels = ConcurrentHashMap<SocketChannel, String>()

        @Volatile
        var cancelled = false
    }

    private fun runScan(
        s: ScanSession,
        hosts: List<String>,
        port: Int,
        timeoutMs: Int,
        rounds: Int,
        onOpen: (String) -> Unit,
        onDone: () -> Unit,
    ) {
        try {
            if (hosts.isEmpty()) {
                if (!s.cancelled) onDone()
                return
            }
            val selector = Selector.open()
            s.selector = selector
            var pending = hosts
            var round = 1
            while (round <= rounds && pending.isNotEmpty()) {
                if (s.cancelled) return
                pending = driveOneRound(s, selector, pending, port, timeoutMs, onOpen)
                round++
            }
            if (!s.cancelled) onDone()
        } catch (t: Throwable) {
            // selector 打开失败等基础设施异常：本轮扫描整体失败仍收尾（onDone 让编排锚不悬挂）
            Log.w(TAG, "scan aborted: ${t.javaClass.simpleName}: ${t.message}")
            if (!s.cancelled) onDone()
        } finally {
            if (activeScan === s) activeScan = null // 身份复核：重扫已换会话时不误清新会话登记
            for (ch in s.channels.keys) {
                runCatching { ch.close() }
            }
            runCatching { s.selector?.close() }
        }
    }

    /** 按批驱动一轮（每批 ≤[IN_FLIGHT_LIMIT] 在途），返回本轮超时（无响应）地址集=下轮重试集。 */
    private fun driveOneRound(
        s: ScanSession,
        selector: Selector,
        hosts: List<String>,
        port: Int,
        timeoutMs: Int,
        onOpen: (String) -> Unit,
    ): List<String> {
        val timedOut = LinkedHashSet<String>()
        for (batch in hosts.chunked(IN_FLIGHT_LIMIT)) {
            if (s.cancelled) break
            timedOut.addAll(driveBatch(s, selector, batch, port, timeoutMs, onOpen))
        }
        return timedOut.toList()
    }

    /**
     * 单批驱动：注册 OP_CONNECT → select(50ms) 轮询 → finishConnect 成功 onOpen、异常
     * （拒绝/不可达）确定性出局不重试；整批超时到点，残余通道关闭并归入超时集（重试候选）；
     * 取消路径残余不归集（结果全弃）。
     */
    private fun driveBatch(
        s: ScanSession,
        selector: Selector,
        batch: List<String>,
        port: Int,
        timeoutMs: Int,
        onOpen: (String) -> Unit,
    ): List<String> {
        val registered = LinkedHashMap<String, SocketChannel>()
        val timedOutHosts = ArrayList<String>()
        for (host in batch) {
            if (s.cancelled) break
            var ch: SocketChannel? = null
            try {
                val opened = SocketChannel.open()
                ch = opened
                opened.configureBlocking(false)
                if (opened.connect(InetSocketAddress(host, port))) {
                    onOpen(host) // 本地立即完成（罕见）：直接判开放
                    runCatching { opened.close() }
                    ch = null
                } else {
                    opened.register(selector, SelectionKey.OP_CONNECT, host)
                    registered[host] = opened
                    s.channels[opened] = host
                }
            } catch (e: Exception) {
                runCatching { ch?.close() }
                // 解析失败/本地资源异常：确定性不可达，不进重试集
                Log.d(TAG, "scan connect $host:$port failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (registered.isNotEmpty() && !s.cancelled) {
            if (System.nanoTime() >= deadlineNanos) break // 残余由下方统一收尾归入超时集
            val ready = try {
                selector.select(SELECT_POLL_MS)
            } catch (e: Exception) {
                Log.w(TAG, "select failed: ${e.javaClass.simpleName}: ${e.message}")
                break
            }
            if (s.cancelled) break
            if (ready == 0) continue
            val it = selector.selectedKeys().iterator()
            while (it.hasNext()) {
                val key = it.next()
                it.remove()
                key.cancel()
                val ch = key.channel() as SocketChannel
                val host = key.attachment() as String
                registered.remove(host)
                s.channels.remove(ch)
                try {
                    if (ch.finishConnect()) {
                        onOpen(host)
                    } else {
                        timedOutHosts.add(host)
                    }
                } catch (e: Exception) {
                    // connect 拒绝/网络不可达：确定性不开放，不进重试集
                    Log.d(TAG, "scan refused $host:$port: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    runCatching { ch.close() }
                }
            }
        }
        for ((host, ch) in registered) {
            runCatching { ch.close() }
            s.channels.remove(ch)
            if (!s.cancelled) timedOutHosts.add(host)
        }
        return timedOutHosts
    }

    // ------------------------------------------------------------ 探测相（8 线程池 submit-timeout）

    /**
     * 探测取消可见旗标（时间预算型）。与 `LanIoExecutor.CancelFlag` 的差异（自实现决策
     * 披露）：**无产物收留机制**——探测产物为值对象（Open 名单/裁决枚举）无资源，op 的
     * 连接/会话/share 全部在 op 自身 finally 内 close；提交侧超时孤儿化只置位，op 尚未
     * 结束的阻塞调用由 smbj 请求级超时兜底解除后走 finally。close 语义不变量不依赖收留。
     * [ownerTag]=取消归属标记（T9 R1 I-1）：[cancelAllProbes] 按 tag 定向扫描的依据。
     */
    class CancelFlag internal constructor(budgetMs: Long, val ownerTag: Any? = null) {

        private val deadlineNanos = System.nanoTime() + budgetMs * 1_000_000L

        @Volatile
        private var orphaned = false

        /** 阶段边界调用：已孤儿化或预算耗尽即抛 IOException（op 自身 catch/finally 全链 close）。 */
        fun check(label: String) {
            if (orphaned) throw IOException("$label 已取消（探测提交超时，孤儿任务自清理）")
            if (System.nanoTime() >= deadlineNanos) {
                throw IOException("$label 探测预算耗尽（每主机硬预算，D-M2-11 R2 P2-3）")
            }
        }

        /** 剩余预算毫秒（负值=已耗尽；逐名裁尾判据——剩余不足即按序弃剩余名词）。 */
        fun budgetLeftMs(): Long = (deadlineNanos - System.nanoTime()) / 1_000_000

        internal fun orphanize() {
            orphaned = true
        }
    }

    private companion object {
        const val TAG = "DiscoveryExecutor"

        const val SCAN_THREAD_NAME = "smb-discovery-scan"
        const val PROBE_THREAD_PREFIX = "smb-discovery-probe"

        /** D-M2-11 R2 P2-5：在途连接上限 64（254 地址分 4 批）。 */
        const val IN_FLIGHT_LIMIT = 64

        /** select 轮询醒转间隔（超时判定与取消察觉的粒度）。 */
        const val SELECT_POLL_MS = 50L

        /** 探测相并发=8（主机级并发 ≤8、每主机内部串行——D-M2-11 运行时模型）。 */
        const val PROBE_POOL_SIZE = 8

        /** 空闲探测线程回收（allowCoreThreadTimeOut，沿 LanIoExecutor 口径）。 */
        const val THREAD_KEEPALIVE_SECONDS = 30L
    }
}

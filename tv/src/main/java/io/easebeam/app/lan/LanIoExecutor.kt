package io.easebeam.app.lan

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * LAN 阻塞 IO 专用线程池（spec §3.3）。
 *
 * 容量语义（审查 R1/I-1 修正）：**core=max=4 + allowCoreThreadTimeOut(true)**。
 * 无界 LinkedBlockingQueue 下 ThreadPoolExecutor 永不扩容过 core（JDK 契约：队列满才
 * 建超 core 线程），core<max 只是名义容量——core=max 才能真正提供 4 并发；
 * allowCoreThreadTimeOut 让空闲线程经 keepAlive(30s) 自动回收，浏览器/数据源实例
 * 反复创建销毁不累积常驻线程。
 *
 * LAN 操作（SMB 连接/列目录/打开）是长阻塞调用，绝不允许跑在主线程或 ExoPlayer
 * loading 线程里无限期挂死——[submit] 以固定超时兜底：超时即孤儿化（[CancelFlag]
 * 置位）+ IOException。超时后工作线程未必立刻终止（SMBJ 阻塞 Socket 不响应中断，
 * 由 SMBJ 请求超时/soTimeout 兜底自尽），池容量 4 保证少量滞留线程不饿死后续操作。
 *
 * 生命周期：守护线程、空闲自动回收——[SmbBrowser.close] 只关连接缓存，**不** shutdown
 * 本池（播放路径 openStream 在 browse close 后仍需经本池建连，spec §3.3 独立建连语义）。
 * 测试需彻底回收时可显式调 [shutdown]。
 *
 * 超时常量（spec §3.3 三档，v2 真接线）：[CONNECT_TIMEOUT_MS] 作用于 browse 建连段
 * （SmbBrowser.list 两段提交的第一段）；[LIST_TIMEOUT_MS] 作用于列表段（第二段）；
 * [OPEN_TIMEOUT_MS] 作用于播放 openStream 全链（connect+auth+open 一个预算）。
 * SMBJ 0.13.0 无 dial timeout（spike 已核实），连接阶段超时由本类 submit 超时承担；
 * 连接后的单请求超时由 SmbConfig withTimeout/withSoTimeout（10s）承担，两层互补。
 */
class LanIoExecutor {

    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        POOL_SIZE,
        POOL_SIZE,
        THREAD_KEEPALIVE_SECONDS,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        object : ThreadFactory {
            private val seq = AtomicInteger(0)
            override fun newThread(r: Runnable): Thread =
                Thread(r, "lan-io-${seq.incrementAndGet()}").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    /**
     * 取消可见旗标 + 孤儿产物收留（W1 顺带 L126 TOCTOU，T8 落地）。
     *
     * 「submit 超时与 op 终检间残窗」：`check` 通过（cancelled 仍 false）→ op 构造完
     * 产物 → 恰逢提交侧 `get` 超时返回——调用方永远收不到该产物（如已建连的
     * LanInputStream），若无人收留即泄漏连接。核对结论：W1 实现**无**任何产物收留
     * 机制（仅 cancel+置位+抛出），收留产物机制为 T8 新增（原 check+return 纪律的
     * 资源型扩展）：
     *
     * - `check`：阶段边界自检（cancelled 已置位即抛，op 既有 catch 链自清理）；
     * - `publish`：资源型产物的**终检+发布**合一同一次 `gate` 锁临界区——提交侧
     *   [orphanize]（置位+收留扫描）同锁执行，两序皆确定闭合：
     *   ① publish 先行：产物已入收留位，orphanize 扫到当场回收（close）；
     *   ② orphanize 先行：publish 见 cancelled=true 即抛，产物未入收留位，由 op 既有
     *      catch 链就地回收；
     *   相比裸 AtomicReference 扫描（check→set 与置位→扫之间仍存第三序竞态窗），
     *   同锁互斥是确定性闭合，且杜绝「双收留」双重 close。
     */
    class CancelFlag internal constructor() {

        /** 互斥体：cancelled 置位与产物发布的 happens-before 边界（残窗关闭机制）。 */
        private val gate = Any()

        /** 是否已被提交侧孤儿化（仅 gate 临界区内读写）。 */
        private var cancelled: Boolean = false

        /** op 已发布、尚待认领的产物（仅 gate 临界区内读写；孤儿化时收留回收）。 */
        private var product: Any? = null

        /** 阶段边界调用：已超时孤儿化即抛 IOException（由 op 的 catch 链回收资源）。 */
        fun check(label: String) {
            synchronized(gate) {
                if (cancelled) throw IOException("$label 已取消（提交超时，孤儿任务自清理）")
            }
        }

        /**
         * 资源型产物终检+发布（资源型 op 的最后一步，替代「check+return」两步写法）：
         * 孤儿化已置位 → 抛 IOException（产物交 op catch 链就地回收）；否则产物入
         * 收留位并返回——此后即使提交侧超时，[orphanize] 必扫到并回收，调用方永不
         * 认领孤儿产物。非资源型产物（List 等）无需 publish，照旧直接 return。
         */
        internal fun <T> publish(product: T, label: String): T {
            synchronized(gate) {
                if (cancelled) throw IOException("$label 已取消（提交超时，孤儿产物就地回收）")
                this.product = product
                return product
            }
        }

        /**
         * 提交侧超时：置位+收留扫描同临界区（残窗闭合的另一半）。回收约定内联于本体：
         * 产物按 `is AutoCloseable` 判定（LanInputStream 即此形态），命中则尽力而为
         * close（close 幂等且吞清理异常），非 AutoCloseable 产物（List 等）无资源 no-op。
         */
        internal fun orphanize() {
            synchronized(gate) {
                cancelled = true
                val orphaned = product
                product = null
                if (orphaned is AutoCloseable) {
                    try {
                        orphaned.close()
                    } catch (ignored: Exception) {
                        // 收留回收尽力而为：LanInputStream.close 幂等且吞清理异常
                    }
                }
            }
        }
    }

    /**
     * 带超时的阻塞提交。执行异常原样重抛（保持 IAE/SMBApiException 类型供上层映射），
     * 超时抛 [IOException]（message 含 [TIMEOUT_MARKER] 与超时值，便于定位是哪个阶段
     * 超时；消费方按 contains(TIMEOUT_MARKER) 归因——防漂移契约见常量 KDoc）。
     *
     * 超时语义：[CancelFlag] 孤儿化（置位+产物收留）+ future.cancel(true)——阻塞中的
     * SMBJ Socket 调用不响应中断，op 须在阶段边界 [CancelFlag.check] 自检并抛出，让
     * 既有 catch 链回收连接（目标盒子类 SMB 实现并发容量有限，孤儿连接会占住其会话表
     * 拖垮后续建连）；资源型产物以 [CancelFlag.publish] 终检发布，超时残窗产物由
     * [CancelFlag.orphanize] 收留回收（W1 顺带 L126）。
     */
    fun <T> submit(timeoutMs: Long, label: String, op: (CancelFlag) -> T): T {
        val flag = CancelFlag()
        val future = executor.submit(Callable { op(flag) })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            flag.orphanize() // 置位与 publish 同锁互斥：终检已过的孤儿产物在此收留回收
            throw IOException("$label $TIMEOUT_MARKER${timeoutMs}ms）")
        } catch (e: ExecutionException) {
            throw when (val c = e.cause) {
                is Exception -> c
                else -> IOException("$label 执行失败", c)
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            flag.orphanize()
            Thread.currentThread().interrupt()
            throw IOException("$label 被中断", e)
        }
    }

    /** 仅测试/进程退出路径调用：中断在跑任务并停池。 */
    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        /**
         * spec §3.3 上限 4：无界队列下 core<max 永不扩容（见类 KDoc），故固定 4 并
         * allowCoreThreadTimeOut——"2-4 线程池"以 4 为实际并发、空闲归零。
         */
        const val POOL_SIZE = 4

        /** 空闲线程回收阈值（allowCoreThreadTimeOut 生效时的存活上限）。 */
        const val THREAD_KEEPALIVE_SECONDS = 30L

        /** spec §3.3：连接超时 5s——browse 建连段（connect+authenticate+connectShare）预算。 */
        const val CONNECT_TIMEOUT_MS = 5_000L

        /** spec §3.3：列表超时 10s——列表段（share.list 大目录枚举可能多次往返）预算。 */
        const val LIST_TIMEOUT_MS = 10_000L

        /** spec §3.3：打开超时 5s——播放路径 openStream 全链预算。 */
        const val OPEN_TIMEOUT_MS = 5_000L

        /**
         * 超时消息标记（T8 常量化，W1 顺带 M-2 防漂移契约）：submit 超时产出的
         * IOException message 恒为 `"<label> ${TIMEOUT_MARKER}<timeoutMs>ms）"`。
         * 消费方（WebDavBrowser/DlnaBrowser 的预算超时归因→TIMEOUT 类别）一律
         * `contains(LanIoExecutor.TIMEOUT_MARKER)` 引用本常量，**不得回退为字面量**——
         * 改本常量值必须 grep 全部引用点同步（当前消费方：WebDavBrowser、DlnaBrowser）。
         */
        const val TIMEOUT_MARKER = "超时（>"
    }
}

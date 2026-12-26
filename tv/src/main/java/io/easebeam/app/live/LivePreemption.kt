package io.easebeam.app.live

import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 直播预抢占门（spec D5.1 / §2.6，A3a.5 骨架）：由 `LivePreemption.onBeforeTeardown`
 * （A3b.2 已实现）在 teardown 同步路径标记，规则 16 stop listener 读取 `isPreempted()`
 * 抑制抢占期间的 DLNA Stop 二次清理/回调。
 *
 * 线程模型：字段 `AtomicBoolean`/`AtomicReference`，任意线程可安全读写。
 */
class PreemptionGate {

    private val preempted = AtomicBoolean(false)
    private val reasonRef = AtomicReference<String?>(null)

    /** 最近一次抢占原因（调试/测试可读；`reset()` 后为 null）。 */
    val reason: String?
        get() = reasonRef.get()

    fun isPreempted(): Boolean = preempted.get()

    fun markPreempted(reason: String) {
        reasonRef.set(reason)
        preempted.set(true)
    }

    fun reset() {
        preempted.set(false)
        reasonRef.set(null)
    }
}

/**
 * 进程级预抢占状态（spec D5.1 / §2.6）：
 * - [gate]：仅新 LIVE 入口由 [beginLiveSession] 复位（退出/抢占流程内绝不复位）；
 * - [epoch]：进程级抢占纪元（[onBeforeTeardown] 每次自增并随 dispatch 传递；
 *   控制器按 `dispatchEpoch > entryEpoch` 丢弃旧会话延迟抢占）；
 * - [onBeforeTeardown]/[installPreemptHook]（A3b.2）：`DlnaReceiverSessionAdapter`
 *   teardown 的 `firstCall` 后、`castSession.stop()` 前同步调用 [onBeforeTeardown]——
 *   同步段只做 epoch 递增 + gate 标记（非阻塞），主线程派发经 [postToMain]。
 *
 * 主线程安装处：`ReceiverService.newDlnaAdapter` 工厂（A3b.3 接线，初始装配与
 * `restoreDlnaSlot` 共用）调用 [installPreemptHook]。
 */
object LivePreemption {

    val gate: PreemptionGate = PreemptionGate()

    val epoch: AtomicLong = AtomicLong(0L)

    /** [onBeforeTeardown] 同步临界区锁：epoch 递增与 gate 标记原子成对（任意 teardown 线程）。 */
    private val preemptLock = Any()

    /** 主线程派发 Handler（lazy：JVM 单测注入 [postToMain] 后不触 Android 类）。 */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 主线程派发缝（A3b.2，spec D5.1）：默认 `mainHandler.post`；JVM 单测注入队列
     * （`@VisibleForTesting`——生产读取方 [onBeforeTeardown] 与测试写入共用同一属性，
     * 注入在测试 setUp/tearDown 存取）。
     */
    @Volatile
    @VisibleForTesting
    var postToMain: ((Runnable) -> Unit) = { r -> mainHandler.post(r) }

    /**
     * 新 LIVE 入口（注册监听前）复位 [gate] 并返回本次入口纪元。
     * 纪元单调递增，保证后续抢占 dispatch epoch 严格大于入口 epoch。
     */
    fun beginLiveSession(): Long = synchronized(preemptLock) {
        gate.reset()
        epoch.incrementAndGet()
    }

    /**
     * DLNA teardown 预抢占入口（A3b.2，spec D5.1）：同步段（[preemptLock] 内）epoch
     * 递增 + [gate] 标记（返回前即生效——规则 16 stop listener 抑制前提），随后经
     * [postToMain] 在主线程 `LivePreemptionBus.dispatch(reason, dispatchEpoch)`。
     * 可能持 `CastBus.slotLock` 被调用（`CastBus.claim` teardown 路径）——全程非阻塞，
     * 不等待主线程完成。
     */
    fun onBeforeTeardown(reason: String) {
        val dispatchEpoch: Long = synchronized(preemptLock) {
            val e = epoch.incrementAndGet()
            gate.markPreempted(reason)
            e
        }
        postToMain { LivePreemptionBus.dispatch(reason, dispatchEpoch) }
    }

    /**
     * 装 DLNA 适配器预抢占钩子（A3b.2，spec D5.1）：ReceiverService 工厂唯一安装处，
     * 使适配器 teardown 的 `firstCall` 后、`castSession.stop()` 前同步进入
     * [onBeforeTeardown]。
     */
    fun installPreemptHook(adapter: DlnaReceiverSessionAdapter) {
        adapter.onBeforeTeardown = ::onBeforeTeardown
    }
}

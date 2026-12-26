package io.easebeam.app.thumbs

import android.graphics.Bitmap
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 缩略图域专用线程池（W5 spec C-D3 / plan T3，**与 LanIoExecutor 域隔离**）。
 *
 * **域隔离裁决（C-D3，独立增补裁决非顺手另开池）**：LanIoExecutor 4 槽由 SMB 浏览/
 * 播放 openStream 独占；MMRetriever 挂死孤儿线程若与建连抢槽，批量刷历史时最坏 2 个
 * moov-at-end 孤儿即吃掉一半并发。纪律形态逐条复刻 `LanIoExecutor.kt:37+`：
 * core=max=2 + allowCoreThreadTimeOut(true) + daemon 线程工厂——无界 LinkedBlockingQueue
 * 下 core<max 永不扩容（JDK 契约），core=max 才是真实并发；空闲 30s 回收。
 *
 * **8s submit 超时孤儿化语义（与 LanIoExecutor 收留语义的差异点=有意为之，plan T3
 * 契约钉明）**：[executeFrame] 内 `Future.get(timeoutMs)` 超时即 `future.cancel(true)`
 * ——MMRetriever 无中断能力（阻塞在 native 解码/下载，不响应 interrupt），孤儿线程
 * 会继续跑到自然终态；其产物留在已 cancel 的 Future 里**永不消费=丢弃不收留**。
 * 差异依据：LanIoExecutor 收留的是资源型产物（LanInputStream 连接，不 close 即泄漏）；
 * 缩略图产物是位图/缓存字节——过期无价值、收留只浪费内存，故超时后缓存写入/回调
 * （在 waiter 回执侧）不再发生，盘上由负缓存兜住重试节奏。孤儿线程若最终自然完成/
 * 抛出，MMRetriever 经 FrameSource 内 finally `release()` 释放；若永久挂死（moov-at-end
 * 且服务器无 Range 不闭流）release 不可达=真机挂账项（spec §4 注记①）。
 *
 * **缓存盘 IO 归属（全局约束）**：缩略图抓取 + 缓存盘 IO 全走本池域——抓取跑
 * thumb-io 池线程，超时等待与回执（回调/缓存 put/负缓存写入）跑 thumb-wait 线程；
 * 二者均属缩略图域后台线程，主线程零 IO。不向 UI 暴露 submit 原语（只暴露语义化
 * 入口 [executeFrame] / [submit]，后者 internal 仅供 Fetcher 编排层使用）。
 */
class ThumbnailExecutor {

    private val pool: ThreadPoolExecutor = ThreadPoolExecutor(
        POOL_SIZE,
        POOL_SIZE,
        THREAD_KEEPALIVE_SECONDS,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        daemonFactory("thumb-io"),
    ).apply { allowCoreThreadTimeOut(true) }

    /** 超时等待/回执线程（每请求一个短暂阻塞的 waiter；daemon、空闲即消亡）。 */
    private val waiters =
        Executors.newCachedThreadPool(daemonFactory("thumb-wait"))

    @Volatile
    private var released = false

    /** 通用提交（编排层缓存查/负缓存查用；fire-and-forget，不等待）。internal：不对 UI 暴露。 */
    internal fun <T> submit(task: () -> T): Future<T> = pool.submit(Callable(task))

    /**
     * 8s 孤儿化抓取：task 在 thumb-io 池执行，waiter 线程 `Future.get(timeoutMs)`——
     * 完成→[onDone]（null=业务失败）；超时→`cancel(true)` 孤儿化 + [onTimeout]；
     * 异常→[onError]。回执一律在 thumb-wait 线程（调用方回调非主线程，T4 主线程
     * 切换自担）。
     */
    fun executeFrame(
        timeoutMs: Long,
        task: () -> Bitmap?,
        onDone: (Bitmap?) -> Unit,
        onTimeout: () -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val future = try {
            pool.submit(Callable(task))
        } catch (e: RejectedExecutionException) {
            if (!released) onError(e)
            return
        }
        try {
            waiters.execute {
                try {
                    onDone(future.get(timeoutMs, TimeUnit.MILLISECONDS))
                } catch (e: TimeoutException) {
                    // 孤儿化：产物丢弃不收留（类 KDoc 差异点），MMRetriever 不响应中断
                    future.cancel(true)
                    if (!released) onTimeout()
                } catch (e: ExecutionException) {
                    if (!released) onError(e.cause ?: e)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    // 停池中断不是媒体失败：绝不触发 onError 污染负缓存
                    if (!released) onError(e)
                }
            }
        } catch (e: RejectedExecutionException) {
            future.cancel(true)
            if (!released) onError(e)
        }
    }

    /** 仅测试/进程退出路径调用：中断在跑任务并停池（对齐 LanIoExecutor.shutdown 惯例）。 */
    fun shutdown() {
        released = true
        pool.shutdownNow()
        waiters.shutdownNow()
    }

    private fun daemonFactory(name: String) = object : ThreadFactory {
        private val seq = AtomicInteger(0)
        override fun newThread(r: Runnable): Thread =
            Thread(r, "$name-${seq.incrementAndGet()}").apply { isDaemon = true }
    }

    companion object {
        /** C-D3 裁决：2 线程天然限并发（批量抓取并发限 2，单图峰值内存 <2MB）。 */
        const val POOL_SIZE = 2

        /** 空闲线程回收阈值（对齐 LanIoExecutor 形态）。 */
        const val THREAD_KEEPALIVE_SECONDS = 30L
    }
}

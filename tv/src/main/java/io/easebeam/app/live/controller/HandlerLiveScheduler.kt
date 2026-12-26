package io.easebeam.app.live.controller

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主线程 Handler 实现（spec §2.2 规则 13/15）：`postDelayed` 投递，取消幂等。
 * `isOnMainThread()` 用于跨线程回调判定：主线程回调内联执行，外部线程经 0ms 主线程任务投递。
 */
class HandlerLiveScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : LiveScheduler {

    override fun isOnMainThread(): Boolean = Looper.myLooper() == handler.looper

    override fun schedule(delayMs: Long, action: () -> Unit): LiveScheduledTask {
        val cancelled = AtomicBoolean(false)
        val runnable = Runnable {
            if (!cancelled.get()) action()
        }
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return LiveScheduledTask {
            if (cancelled.compareAndSet(false, true)) {
                handler.removeCallbacks(runnable)
            }
        }
    }
}

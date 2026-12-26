package io.easebeam.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import android.os.Build
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 网络变化监听：IP 变化 / 断连重连 → [onNetworkReady] 回调（服务侧重绑 SSDP +
 * 更新 CastBus.lanIp，解决"开机 DHCP 未就绪"与"WiFi 掉线重连后 socket 绑死旧 NIC"）。
 *
 * 探测策略（brief）：
 * - API≥24：`ConnectivityManager.registerDefaultNetworkCallback`（onAvailable /
 *   onCapabilitiesChanged / onLost 均触发一次探测）+ 启动后前 60s 每 5s 兜底轮询
 *   （覆盖"网络已在但地址尚未就绪"的 DHCP 竞态——回调只报连接事件，不报 IP 就绪）；
 * - API 21-23（minSdk 21）：无 registerDefaultNetworkCallback，退化为 5s 定时轮询
 *   长期运行（探测成本 = 接口枚举，亚毫秒级）。
 *
 * 触发语义：`Net.primaryLanIp()` 结果与上次不同（含 null→有值）→ 回调；
 * 另有 onLost 置位的"网络复位"标记——同 IP 掉线重连（DHCP 续租同址）也回调，
 * 保证组播 socket 重建（普通 IP 判等会漏掉这种场景）。
 *
 * 线程模型（契约：SsdpAgent.stop() 同步发 byebye 网络包，严禁主线程调用）：
 * 全部探测与回调都在本类单线程调度器 net-watch 上串行执行——回调（ReceiverService
 * 的重绑任务）不在主线程、也不在 NetWatcher 内并发；ReceiverService 侧再把它
 * post 到自己的生命周期单线程执行器，与 start/stop 任务全序串行。
 * ip 读取经 @Volatile，NetworkCallback 线程只做 execute 投递不做探测本身。
 *
 * M3 新增语义（plan T-C3，主 spec §1.2——「沿用 M1」仅指回调→生命周期线程模式，
 * 会话 teardown 是 M3 新增）：探测判变后另发 [onNetworkChanged] 通道，经
 * [NetworkChangeDebouncer] 3s 防抖合并抖动（Wi-Fi disable/enable 会连发多个事件）
 * 尾沿交付一次；消费方=AirPlayService（T-E1：会话 teardown + mDNS 重注册 +
 * PortGate 重跑，A15）。交付仍在 net-watch 线程（消费侧自行切生命周期线程）。
 * 本 task 只落通道与策略，消费接线归 T-E1。
 */
class NetWatcher(
    context: Context,
    private val onNetworkReady: () -> Unit,
    private val onNetworkChanged: () -> Unit = {},
) {

    private val appContext: Context = context.applicationContext

    /** 单线程调度器：探测 + 回调交付全在这条线程上串行。 */
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "net-watch").apply { isDaemon = true }
    }

    /** 上次探测到的主 LAN IP（null = 无 IP）；net-watch 线程独占写，任意线程读。 */
    @Volatile
    private var lastIp: String? = null

    /** onLost 置位的复位标记：同 IP 重连也要重绑（socket 可能绑死旧 NIC）。原子 getAndSet 防读后清丢失 onLost。 */
    private val pendingReset = AtomicBoolean(false)

    private val cbLock = Any()

    @Volatile
    private var stopped: Boolean = false

    @Volatile
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    /** M3 新语义防抖器：3s 窗口合并网络切换抖动，尾沿交付 onNetworkChanged（net-watch 线程）。 */
    private val changeDebouncer = NetworkChangeDebouncer(
        debounceMs = NET_CHANGE_DEBOUNCE_MS,
        nowMs = { android.os.SystemClock.elapsedRealtime() },
        scheduleDelayed = { delayMs, task ->
            if (stopped) null
            else try {
                val f = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                val cancel: () -> Unit = { f.cancel(false) } // ①席 I-2：新窗口续期时撤旧任务
                cancel
            } catch (_: RejectedExecutionException) {
                null
            }
        },
        deliver = {
            Log.i(TAG, "onNetworkChanged delivered (debounced ${NET_CHANGE_DEBOUNCE_MS}ms)")
            try {
                onNetworkChanged()
            } catch (t: Throwable) {
                Log.w(TAG, "onNetworkChanged callback failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        },
    )

    /** 启动探测。幂等（重复调用只刷新基线，不重复注册）。 */
    fun start() {
        if (stopped) return
        lastIp = Net.primaryLanIp() // 基线：服务装配时已按当前 IP 完成首绑
        if (Build.VERSION.SDK_INT >= 24) {
            registerNetworkCallback()
            // 前 60s 每 5s 兜底探测（DHCP 未就绪竞态窗口），此后依赖回调
            for (i in 1..BURST_PROBE_COUNT) {
                if (stopped) break
                try {
                    executor.schedule({ probe("burst") }, (i * PROBE_INTERVAL_MS).toLong(), TimeUnit.MILLISECONDS)
                } catch (_: RejectedExecutionException) {
                    break
                }
            }
        } else {
            // 低版本退化：5s 定时轮询长期运行
            try {
                executor.scheduleWithFixedDelay(
                    { probe("poll") },
                    PROBE_INTERVAL_MS, PROBE_INTERVAL_MS, TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {
                // stop() 竞态：静默
            }
        }
        Log.i(TAG, "started: baseline ip=$lastIp mode=${if (Build.VERSION.SDK_INT >= 24) "callback+burst60s" else "poll5s"}")
    }

    /** 退场：注销回调 + 停调度线程；幂等；stop 后探测与回调全部静默（含未决防抖窗口作废）。 */
    fun stop() {
        val cbToUnregister: ConnectivityManager.NetworkCallback?
        synchronized(cbLock) {
            stopped = true
            cbToUnregister = registeredCallback
            registeredCallback = null
        }
        changeDebouncer.cancel()
        cbToUnregister?.let { cb ->
            try {
                val cm = connectivityManager()
                cm?.unregisterNetworkCallback(cb)
            } catch (t: Throwable) {
                Log.w(TAG, "unregisterNetworkCallback failed: ${t.javaClass.simpleName}")
            }
        }
        executor.shutdownNow()
        Log.i(TAG, "stopped")
    }

    // ------------------------------------------------------------ 内部实现

    private fun connectivityManager(): ConnectivityManager? =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** API≥24：注册默认网络回调；事件 → 投递探测任务到 net-watch 线程。 */
    private fun registerNetworkCallback() {
        val cm = connectivityManager() ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // 不置复位标记：注册时框架会立即回报当前网络状态，
                // 若置位会导致装配后立刻空转一轮重绑（byebye 紧跟 alive，徒劳）
                scheduleProbe()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                scheduleProbe()
            }

            override fun onLost(network: Network) {
                // 掉线必须置位：同 IP 掉线重连（DHCP 续租同址）IP 判等不触发，
                // 但旧组播 socket 可能已绑死失效 NIC，必须重绑
                pendingReset.set(true)
                scheduleProbe()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            val stale = synchronized(cbLock) {
                if (stopped) {
                    true
                } else {
                    registeredCallback = callback
                    false
                }
            }
            if (stale) {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "registerDefaultNetworkCallback failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun scheduleProbe() {
        if (stopped) return
        try {
            executor.execute { probe("cb") }
        } catch (_: RejectedExecutionException) {
            // stop() 竞态：静默
        }
    }

    /** 一次探测（仅 net-watch 线程）：IP 变化或网络复位 → onNetworkReady()。 */
    private fun probe(origin: String) {
        if (stopped) return
        val ip = Net.primaryLanIp()
        val reset = pendingReset.getAndSet(false)
        val changed = ip != lastIp
        lastIp = ip
        if (changed || reset) {
            Log.i(TAG, "network change ($origin): ip=$ip reset=$reset")
            changeDebouncer.onNetworkEvent()
            try {
                onNetworkReady()
            } catch (t: Throwable) {
                Log.w(TAG, "onNetworkReady callback failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private companion object {
        const val TAG = "NetWatcher"

        /** 兜底/退化轮询间隔。 */
        const val PROBE_INTERVAL_MS = 5_000L

        /** 启动后兜底探测次数（60s / 5s）。 */
        const val BURST_PROBE_COUNT = 12

        /** M3 新语义（A15）：网络切换→会话 teardown 通道防抖窗口（plan C-3 步骤 2 钉 3s）。 */
        const val NET_CHANGE_DEBOUNCE_MS = 3_000L
    }
}

/**
 * 网络切换防抖合并器（plan T-C3 步骤 2 策略单测的纯逻辑落点；零 Android 依赖）。
 *
 * 语义：**尾沿防抖**——窗口（3000ms，plan 钉值）内每次 [onNetworkEvent] 都重置计时，
 * 窗口静默期满交付一次 [deliver]（多次抖动合并为一）。交付后窗口重开，后续事件进入新窗口。
 * [cancel] 作废未决窗口（stop 竞态）。
 *
 * 时钟 [nowMs] 与调度 [scheduleDelayed] 注入（生产侧=SystemClock.elapsedRealtime +
 * net-watch 调度器，调度器须返回旧任务撤销句柄；单测=fake clock + no-op 调度 +
 * [pollDue] 手动驱动）。窗口续期时撤销上一任延时任务（①席 I-2：连续抖动不积压空跑任务）。
 */
class NetworkChangeDebouncer(
    private val debounceMs: Long,
    private val nowMs: () -> Long,
    private val scheduleDelayed: (delayMs: Long, task: Runnable) -> (() -> Unit)?,
    private val deliver: () -> Unit,
) {

    private var dueAtMs: Long = Long.MIN_VALUE // MIN_VALUE=无未决窗口
    private var pendingCancel: (() -> Unit)? = null

    /** 一次网络变化事件：开/续 3s 窗口（尾沿重置并撤旧任务）。net-watch 线程独占调（synchronized 防御）。 */
    fun onNetworkEvent() {
        val dueAt = synchronized(this) {
            dueAtMs = nowMs() + debounceMs
            dueAtMs
        }
        val deliverTask = Runnable {
            val fire = synchronized(this) {
                // 早到的旧任务（窗口被续期）静默退场；到期任务清窗并交付
                if (dueAtMs == Long.MIN_VALUE || nowMs() < dueAtMs) false
                else {
                    dueAtMs = Long.MIN_VALUE
                    true
                }
            }
            if (fire) deliver()
        }
        synchronized(this) { pendingCancel?.invoke() }
        val cancel = scheduleDelayed(debounceMs, deliverTask)
        synchronized(this) { pendingCancel = cancel }
    }

    /** 作废未决窗口（stop 竞态：清窗并撤任内延时任务）。 */
    fun cancel() {
        val c = synchronized(this) {
            dueAtMs = Long.MIN_VALUE
            pendingCancel
        }
        c?.invoke()
    }

    /**
     * 单测驱动：假定 fake 时钟已推进到 [nowMs]，窗口到期则清窗并执行 deliver。
     * 生产侧（scheduleDelayed 真）不使用此法。
     */
    fun pollDue(nowMs: Long) {
        val fire = synchronized(this) {
            if (dueAtMs == Long.MIN_VALUE || nowMs < dueAtMs) return
            dueAtMs = Long.MIN_VALUE
            true
        }
        if (fire) deliver()
    }

    /** 未决窗口到期时刻（单测断言用；MIN_VALUE=无未决）。 */
    @Synchronized
    fun pendingDueAtMs(): Long = dueAtMs
}

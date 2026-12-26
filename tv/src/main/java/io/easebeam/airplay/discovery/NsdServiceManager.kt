package io.easebeam.airplay.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import io.easebeam.airplay.network.AirPlayDiagnostics
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * mDNS 双服务注册（主 spec §3.1；plan M6 Task C-1/C-3）：
 * `_airplay._tcp` @ 7000 + `_raop._tcp` @ 7000——**双服务同公告 RTSP 端口 7000**
 * （D-AP6 端口组 7000 组；v1.5 勘误 M-2 裁决口径①，plan T-D5 步骤 2 落地：
 * T-C1 旧口径 _raop@7001 与 D-1 引擎单 httpd@7000 矛盾——真实 RAOP 客户端按公告
 * 连接，公告端口必须=引擎监听面；上游 UxPlay dnssd_register_raop/register_airplay
 * 同端口惯例同款。PortGate 清单不动（D-AP6 六端口预占检查含 7001））。
 *
 * - NsdManager.PROTOCOL_DNS_SD registerService ×2，成功/失败回调经 [Listener] 上抛。
 * - **注册自检（T-C3，spec §3.1/R4 观测点）**：双服务注册回调收齐后启动一次自发现
 *   （[SelfDiscoveryPolicy] 聚合），双命中=`OK`；超时/未命中=`PARTIAL`/`FAILED` →
 *   诊断事件（AirPlayDiagnostics）+ [Listener.onSelfDiscovery]。**单次不重试**——观测点非
 *   看门狗（plan 披露取舍）。
 * - **MulticastLock 失败归因（I-C1b，C-2 顺延）**：acquire 失败经
 *   [Listener.onMulticastLockFailed] 上抛并计诊断事件，归因链闭合。
 * - **注册门（I-C1g，C-1 顺延）**：[RegistrationGate] 纯逻辑管双服务注册相位——双失败半态
 *   （旧实现 registered=true 封死重注册）回落 IDLE 允许重注册；半失败态（一成一败）保持
 *   LIVE 封锁重入，须先 unregister（重注册入口=T-E1 网络切换消费）。
 * - **线程契约（I-C1e）**：NsdManager 回调**非主线程**且平台不保证固定线程——全部回调只做
 *   任务投递，注册/发现操作一律在单线程 worker（`airplay-mdns`）上串行执行（沿 M1
 *   「回调→生命周期线程」模式；消费侧 [Listener] 回调同样产自该 worker，非主线程）。
 * - 专用 MulticastLock：tag `easebeam-airplay`，与 M1 ReceiverService 的 `easebeam` 锁并列（spec §1.2）。
 * - mDNS 不落 C 层（§1.1 裁剪注记）：发现/注册全 Kotlin。
 * - 红线：`_dacp._tcp` browse 不做（§7 M3）；cn 静态全量（I7）；自发现失败禁阻塞服务运行
 *   （降级诊断区文案，plan C-3 红线）。
 */
class NsdServiceManager(
    private val context: Context,
    private val listener: Listener? = null,
) {

    interface Listener {
        /** 单服务注册成功（serviceType 形如 "_airplay._tcp."）。**worker 线程回调（非主线程，I-C1e）**。 */
        fun onServiceRegistered(serviceType: String)

        /** 单服务注册失败（NsdManager failure code；throw 兜底=-1）。**worker 线程回调**。 */
        fun onServiceRegistrationFailed(serviceType: String, errorCode: Int)

        /** MulticastLock acquire 失败（I-C1b 归因链）。**worker 线程回调**。 */
        fun onMulticastLockFailed(detail: String) {}

        /**
         * 注册自检自发现终局（T-C3，每次注册闭环至多一次）。**worker 线程回调**。
         * 失败形态仅观测披露（诊断区文案），不阻塞服务运行（plan C-3 红线）。
         */
        fun onSelfDiscovery(result: SelfDiscoveryResult) {}
    }

    companion object {
        /**
         * D-AP6 固定端口组（7000 组基端口）：TCP 7000=AirPlay RTSP 引擎单监听面。
         * [_raop 公告端口]=同 7000（v1.5 勘误 M-2 口径①：双服务同公告 RTSP 端口，
         * 上游 UxPlay 同端口惯例；7001 不再公告、PortGate 预占清单不动）。
         */
        const val AIRPLAY_PORT = 7000
        const val RAOP_PORT = 7000

        const val AIRPLAY_TYPE = "_airplay._tcp."
        const val RAOP_TYPE = "_raop._tcp."

        /** 自发现单次超时（两类型发现收齐或超时即出终局；plan 未钉值——实现席取 10s 披露）。 */
        const val SELF_DISCOVERY_TIMEOUT_MS = 10_000L

        /** 专用 MulticastLock tag（与 M1 "easebeam" 键并列，spec §1.2）。 */
        private const val MULTICAST_LOCK_TAG = "easebeam-airplay"
        private const val TAG = "airplay-mdns"
    }

    private val nsdManager: NsdManager by lazy {
        context.getSystemService(Context.NSD_SERVICE) as NsdManager
    }

    /** 单线程 worker：注册/发现/回调交付全串行（I-C1e 线程切换纪律落点）。 */
    private val worker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "airplay-mdns").apply { isDaemon = true } }

    private var multicastLock: WifiManager.MulticastLock? = null
    private val gate = RegistrationGate()

    /** 已注册的终名（NsdManager 同名冲突会改名——以回调回执名为准）+端口，自发现配对用。 */
    private val registeredNames = HashMap<String, Pair<String, Int>>() // type -> (instanceName, port)

    /** 自发现一循环内已收齐结果的类型集合（worker 线程独占）。 */
    private var selfDiscoveryActive = false
    private var selfDiscoveryGeneration = 0
    private var selfDiscoveryHits = HashSet<String>()
    private var selfDiscoveryMissing = HashSet<String>()

    /**
     * 注册双服务（幂等门= [RegistrationGate]；I-C1g：双失败后可重入，半失败态封锁须先注销）。
     *
     * @param deviceName   实例名基名「逸映-XXXX」（与 DLNA friendlyName 一致，D-AP5）——_airplay 实例名
     * @param mac          设备 MAC（T-C2 AirPlayIdentity 派生）——deviceid 键 + RAOP 实例名前缀
     * @param featuresHex  features 位串（[AirPlayTxtRecords.featuresBitmask] 产物；位值钉面归 T-D5）
     * @param pk           Ed25519 公钥 hex（T-D2 真实派生前占位）
     */
    /** 安全向 worker 提交任务：close() 后迟到的 NSD binder 回调静默丢弃。 */
    private fun submit(task: () -> Unit) {
        if (worker.isShutdown) return
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            // close() 与迟到 NSD 回调竞态：静默丢弃
        }
    }

    fun registerServices(
        deviceName: String,
        mac: String,
        featuresHex: String,
        pk: String,
        pi: String,
    ) {
        submit { registerServicesOnWorker(deviceName, mac, featuresHex, pk, pi) }
    }

    private fun registerServicesOnWorker(
        deviceName: String,
        mac: String,
        featuresHex: String,
        pk: String,
        pi: String,
    ) {
        // 在单线程 airplay-mdns worker 内判定门控，确保 unregisterServices()→registerServices() 严格串行，
        // 不会在网络切换时因异步注销尚未 reset gate 而被同步 tryBegin() 误丢弃。
        if (!gate.tryBegin()) {
            Log.w(TAG, "registerServices: gate=$gate, skip")
            return
        }
        AirPlayDiagnostics.reset() // 重注册入口显式清零（C-2 I-C1c 预留通道）
        acquireMulticastLock()

        val airplayTxt = AirPlayTxtRecords.build(
            deviceId = AirPlayTxtRecords.deviceId(mac),
            featuresHex = featuresHex,
            pk = pk,
            pi = pi,
        )
        registerOne(
            info = serviceInfo(AIRPLAY_TYPE, deviceName, AIRPLAY_PORT, airplayTxt),
            type = AIRPLAY_TYPE,
            port = AIRPLAY_PORT,
        )
        val raopTxt = AirPlayTxtRecords.buildRaop(featuresHex = featuresHex, pk = pk)
        registerOne(
            info = serviceInfo(
                RAOP_TYPE,
                AirPlayTxtRecords.raopInstanceName(mac, deviceName),
                RAOP_PORT,
                raopTxt,
            ),
            type = RAOP_TYPE,
            port = RAOP_PORT,
        )
    }

    /** 注销双服务+释放锁（幂等；服务收敛序先 _airplay 后 _raop）。可从任意线程调用；worker 保持存活以支持重注册。 */
    fun unregisterServices() {
        submit { unregisterServicesOnWorker() }
    }

    /** 终态销毁（注销双服务+释放锁+关闭 per-instance worker 线程；调用后不可再注册）。 */
    fun close() {
        submit { unregisterServicesOnWorker() }
        worker.shutdown()
    }

    private fun unregisterServicesOnWorker() {
        gate.awaitingUnregister()?.forEach { type ->
            activeListeners.remove(type)?.let { safeUnregister(it) }
        }
        registeredNames.clear()
        stopSelfDiscoveryIfActive()
        releaseMulticastLock()
    }

    // ------------------------------------------------------------ 注册自检：自发现（T-C3）

    /**
     * 双服务注册回调收齐后的单次自发现（R4 观测点，spec §3.1）：
     * `discoverServices` ×2 找自身——配对键=注册回调回执的终名（同名冲突改名安全），
     * 兜底=端口相等。收齐或 [SELF_DISCOVERY_TIMEOUT_MS] 超时→ [SelfDiscoveryPolicy] 聚合
     * → 诊断事件 + [Listener.onSelfDiscovery]。单次不重试。
     */
    private fun onRegistrationSettled() {
        if (gate.phase() != RegistrationGate.Phase.SETTLING) return
        gate.concludeSettling()
        if (gate.liveTypes().isEmpty()) {
            Log.w(TAG, "self-check: no service registered, skip self-discovery")
            return
        }
        if (selfDiscoveryActive) return
        selfDiscoveryActive = true
        selfDiscoveryGeneration += 1
        selfDiscoveryHits = HashSet()
        selfDiscoveryMissing = HashSet()
        val generation = selfDiscoveryGeneration
        Log.i(TAG, "self-check: start self-discovery (single-shot, gen=$generation)")
        gate.liveTypes().forEach { type -> discoverSelf(type) }
        if (!worker.isShutdown) {
            try {
                worker.schedule({ onSelfDiscoveryTimeout(generation) }, SELF_DISCOVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                // close() 竞态：静默丢弃
            }
        }
    }

    /** 活跃自发现 listener 表（type→listener；worker 线程独占写，settle 时逐型 stop）。 */
    private val activeDiscoveryListeners = HashMap<String, NsdManager.DiscoveryListener>()

    private fun discoverSelf(type: String) {
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {
                Log.i(TAG, "self-discovery started: $type")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                submit { matchSelf(type, serviceInfo) }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(type: String) = Unit

            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                submit {
                    Log.w(TAG, "self-discovery start failed: $type errorCode=$errorCode")
                    recordSelfDiscoveryMiss(type)
                }
            }

            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
        }
        try {
            activeDiscoveryListeners[type] = discoveryListener
            nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (t: Throwable) {
            activeDiscoveryListeners.remove(type)
            Log.w(TAG, "discoverServices threw: $type ${t.javaClass.simpleName}: ${t.message}")
            recordSelfDiscoveryMiss(type)
        }
    }

    /**
     * 自身配对：**仅回执名精确命中计 hit**（终名来自注册回调，平台同名冲突改名的形态已含）；
     * 端口相符但名字不符 → 仅日志不计 hit（①席 M-1：业内 AirPlay 接收器默认同占 7000/7001，
     * 端口兜底在真实局域网对他机接收器假阳性）。worker 线程调用。
     */
    private fun matchSelf(type: String, found: NsdServiceInfo) {
        if (type in selfDiscoveryHits) return // 已命中：忽略同型后续回调
        val expected = registeredNames[type] ?: return
        when (SelfDiscoveryPolicy.isSelf(expected.first, found.serviceName, expected.second, found.port)) {
            SelfDiscoveryPolicy.SelfNameMatch.HIT -> {
                selfDiscoveryHits += type
                Log.i(TAG, "self-check: found self $type as \"${found.serviceName}\" port=${found.port}")
                settleSelfDiscoveryIfDone()
            }
            SelfDiscoveryPolicy.SelfNameMatch.PORT_ONLY ->
                Log.i(TAG, "self-check: port ${found.port} match but name \"${found.serviceName}\" != self \"${expected.first}\" — not counted (M-1)")
            SelfDiscoveryPolicy.SelfNameMatch.NO -> Unit
        }
    }

    private fun recordSelfDiscoveryMiss(type: String) {
        if (selfDiscoveryMissing.contains(type) || selfDiscoveryHits.contains(type)) return
        selfDiscoveryMissing += type
        settleSelfDiscoveryIfDone()
    }

    private fun onSelfDiscoveryTimeout(generation: Int) {
        if (!selfDiscoveryActive || generation != selfDiscoveryGeneration) return // 陈旧超时任务静默
        gate.liveTypes().forEach { type ->
            if (type !in selfDiscoveryHits) selfDiscoveryMissing += type
        }
        Log.w(TAG, "self-check: timeout after ${SELF_DISCOVERY_TIMEOUT_MS}ms")
        settleSelfDiscovery()
    }

    private fun settleSelfDiscoveryIfDone() {
        gate.liveTypes().forEach { type ->
            if (type !in selfDiscoveryHits && type !in selfDiscoveryMissing) return
        }
        settleSelfDiscovery()
    }

    /** 终局：聚合→诊断事件→listener 上抛→stop discovery（单次不重试）。 */
    private fun settleSelfDiscovery() {
        if (!selfDiscoveryActive) return
        selfDiscoveryActive = false
        // 时序钉点（①席 Critical）：聚合读数必须发生在清场之前——编排由
        // SelfDiscoveryPolicy.settle 钉死（先 aggregate 后 stop 回调），快照兜底双保险。
        val hitsSnapshot = selfDiscoveryHits.toSet()
        val result = SelfDiscoveryPolicy.settle(hitsSnapshot, gate.liveTypes()) {
            stopSelfDiscoveryIfActive()
        }
        Log.i(TAG, "self-check: result=$result")
        AirPlayDiagnostics.reportSelfDiscovery(result)
        listener?.onSelfDiscovery(result)
    }

    /** 停发现（只停框架订阅；**不清 hits/missing**——清场仅发生在下一轮 cycle 起点，
     *  解除 unregister 无条件清读数的语义耦合（①席 I-1）。worker 线程调用。 */
    private fun stopSelfDiscoveryIfActive() {
        activeDiscoveryListeners.forEach { (type, l) ->
            try {
                nsdManager.stopServiceDiscovery(l)
            } catch (t: Throwable) {
                // 尽力而为：观测面非资源闸门，失败静默（log 只留痕）
                Log.w(TAG, "stopDiscovery failed: $type ${t.javaClass.simpleName}")
            }
        }
        activeDiscoveryListeners.clear()
    }

    // ------------------------------------------------------------ 注册实现

    private fun serviceInfo(
        type: String,
        serviceName: String,
        port: Int,
        txt: Map<String, String>,
    ): NsdServiceInfo = NsdServiceInfo().apply {
        serviceType = type
        this.serviceName = serviceName // 限定接收者：裸赋值命中同名 val 形参（Val cannot be reassigned）
        setPort(port)
        txt.forEach { (k, v) -> setAttribute(k, v) }
    }

    /** 活跃注册 listener 表（type→listener；worker 线程独占写）。 */
    private val activeListeners = HashMap<String, NsdManager.RegistrationListener>()

    private fun registrationListenerFor(type: String): NsdManager.RegistrationListener? = activeListeners[type]

    private fun registerOne(
        info: NsdServiceInfo,
        type: String,
        port: Int,
    ) {
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                submit {
                    Log.i(TAG, "registered: ${serviceInfo.serviceName} ($type)")
                    registeredNames[type] = serviceInfo.serviceName to port
                    gate.onSuccess(type)
                    listener?.onServiceRegistered(type)
                    onRegistrationSettled()
                }
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                submit {
                    Log.w(TAG, "registration failed: $type errorCode=$errorCode")
                    gate.onFailure(type)
                    listener?.onServiceRegistrationFailed(type, errorCode)
                    onRegistrationSettled()
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "unregistered: ${serviceInfo.serviceName} ($type)")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "unregistration failed: $type errorCode=$errorCode")
            }
        }
        activeListeners[type] = regListener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (t: Throwable) {
            Log.w(TAG, "registerService threw: $type ${t.javaClass.simpleName}: ${t.message}")
            activeListeners.remove(type)
            gate.onFailure(type)
            listener?.onServiceRegistrationFailed(type, -1)
            onRegistrationSettled()
        }
    }

    private fun safeUnregister(l: NsdManager.RegistrationListener) {
        try {
            nsdManager.unregisterService(l)
        } catch (t: Throwable) {
            Log.w(TAG, "unregisterService threw: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock(MULTICAST_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "multicast lock acquired ($MULTICAST_LOCK_TAG)")
        } catch (t: Throwable) {
            val detail = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "acquireMulticastLock failed: $detail")
            AirPlayDiagnostics.reportMulticastLockFailed(detail) // I-C1b 归因链闭合（T-C3）
            listener?.onMulticastLockFailed(detail)
        }
    }

    private fun releaseMulticastLock() {
        multicastLock?.let {
            try {
                if (it.isHeld) it.release()
                Log.i(TAG, "multicast lock released ($MULTICAST_LOCK_TAG)")
            } catch (t: Throwable) {
                Log.w(TAG, "releaseMulticastLock failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        multicastLock = null
    }
}

/**
 * 注册自检自发现终局（T-C3；纯 Kotlin 可单测）。
 */
sealed class SelfDiscoveryResult {
    /** 双服务均被自身发现（R4 观测点 PASS）。 */
    data class Ok(val types: Set<String>) : SelfDiscoveryResult()

    /** 单命中（缺另一型）——R4 半态观测。 */
    data class Partial(val hit: Set<String>, val missing: Set<String>) : SelfDiscoveryResult()

    /** 超时/零命中/发现启动失败。 */
    data class Failed(val reason: String) : SelfDiscoveryResult()
}

/**
 * 自发现聚合策略（plan C-3 步骤 3「双命中/单命中/超时三例」的纯逻辑落点）+
 * 终局编排与自身配对判定（①席 C-3 Critical/M-1 修复的时序/语义钉点，纯 Kotlin 可单测）。
 */
object SelfDiscoveryPolicy {

    fun aggregate(expectedTypes: Set<String>, hitTypes: Set<String>): SelfDiscoveryResult = when {
        hitTypes.containsAll(expectedTypes) && expectedTypes.isNotEmpty() ->
            SelfDiscoveryResult.Ok(expectedTypes)
        hitTypes.isEmpty() ->
            SelfDiscoveryResult.Failed(
                if (expectedTypes.isEmpty()) "no-discovery" else "timeout-or-not-found",
            )
        else -> SelfDiscoveryResult.Partial(
            hit = hitTypes.filterTo(LinkedHashSet()) { it in expectedTypes },
            missing = expectedTypes.filterTo(LinkedHashSet()) { it !in hitTypes },
        )
    }

    /**
     * 终局编排（时序钉点，①席 Critical）：**先聚合读数、后执行 stop/清场回调**——
     * 顺序由本函数钉死（清场回调若清空读数集合，聚合结果不受影响）；manager 层
     * 生产路径必须经此编排，禁自行先 stop 后 aggregate。
     */
    fun settle(
        hitsSnapshot: Set<String>,
        expectedTypes: Set<String>,
        stopAndClear: () -> Unit,
    ): SelfDiscoveryResult {
        val result = aggregate(expectedTypes, hitsSnapshot)
        stopAndClear()
        return result
    }

    /** 配对判定结果。 */
    enum class SelfNameMatch {
        /** 回执名精确命中 → 计 hit。 */
        HIT,

        /** 端口相符但名字不符 → 仅日志不计 hit（M-1：他机接收器默认同占 7000/7001 假阳性防线）。 */
        PORT_ONLY,

        /** 无关服务。 */
        NO,
    }

    /**
     * 自身配对判定（M-1 收紧）：**仅终名精确匹配计 HIT**——终名来自注册回调回执，
     * 平台同名冲突改名（如追加 " (2)"）的形态天然包含在终名里；端口兜底降级为
     * PORT_ONLY（仅日志观测，不计 hit，防他机同端口接收器假阳性）。
     */
    fun isSelf(finalName: String, foundName: String, ourPort: Int, foundPort: Int): SelfNameMatch = when {
        foundName == finalName -> SelfNameMatch.HIT
        foundPort == ourPort -> SelfNameMatch.PORT_ONLY
        else -> SelfNameMatch.NO
    }
}

/**
 * 双服务注册门（I-C1g 顺延修复：C-1 实现 `registered=true` 在双失败半态封死重注册）。
 *
 * 相位：IDLE（可发起）→ REGISTERING（双注册在途）→ SETTLING（回调收齐判定）→
 * LIVE（≥1 成功在册，重入封锁，须先 unregister）或回 IDLE（双失败→允许重注册）。
 * 半失败态（一成一败）=LIVE：不自动补注（单次不重试纪律），重注册须消费方先全量注销
 * （T-E1 网络切换入口）。纯 Kotlin + synchronized（NsdManager 回调线程无保证，I-C1e）。
 */
class RegistrationGate {
    enum class Phase { IDLE, REGISTERING, SETTLING, LIVE }

    private val live = LinkedHashSet<String>()
    private var settled = LinkedHashSet<String>()
    private var phase: Phase = Phase.IDLE

    @Synchronized
    fun phase(): Phase = phase

    /** 发起注册：IDLE（含双失败回落）方可通过；REGISTERING/SETTLING/LIVE 一律拒绝。 */
    @Synchronized
    fun tryBegin(): Boolean {
        if (phase != Phase.IDLE) return false
        phase = Phase.REGISTERING
        settled = LinkedHashSet()
        return true
    }

    @Synchronized
    fun onSuccess(type: String) {
        if (phase != Phase.REGISTERING) return
        live += type
        settled += type
        if (settled.size >= 2) phase = Phase.SETTLING
    }

    @Synchronized
    fun onFailure(type: String) {
        if (phase != Phase.REGISTERING) return
        settled += type
        if (settled.size >= 2) {
            // 双失败全态（I-C1g 半态修复点）：无 live → 回 IDLE 允许重注册
            if (live.isEmpty()) {
                phase = Phase.IDLE
                settled = LinkedHashSet()
            } else {
                phase = Phase.SETTLING
            }
        }
    }

    /** SETTLING → LIVE 判定（由自检流程收口调用；LIVE 封锁重入直到 unregister）。 */
    @Synchronized
    fun concludeSettling() {
        if (phase == Phase.SETTLING) phase = if (live.isEmpty()) Phase.IDLE else Phase.LIVE
    }

    @Synchronized
    fun liveTypes(): Set<String> = live.toSet()

    /** 注销收口：返回须注销的类型集合并回 IDLE（幂等；无 live 返回 null）。 */
    @Synchronized
    fun awaitingUnregister(): Set<String>? {
        val out = live.toSet()
        live.clear()
        settled = LinkedHashSet()
        phase = Phase.IDLE
        return out.ifEmpty { null }
    }
}

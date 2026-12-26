package io.easebeam.airplay.network

import android.os.Handler
import android.os.Looper
import android.util.Log
import io.easebeam.airplay.discovery.SelfDiscoveryResult
import java.util.concurrent.CopyOnWriteArrayList

/**
 * AirPlay 诊断状态聚合单例（plan C-2 步骤 3「经轻量单例 AirPlayDiagnostics，观察者模式」；
 * AP-V5 设置行卡诊断区数据源）。
 *
 * 事件源（plan C-2/C-3）：PortGate 自检结果（[reportPortGate]）+ NsdServiceManager
 * 注册回调（[reportRegistrationOk]/[reportRegistrationFailed]）+ **T-C3 自发现终局**
 * （[reportSelfDiscovery]，R4 观测点）+ **MulticastLock 失败归因**（[reportMulticastLockFailed]，
 * I-C1b 挂账闭合——T-C3 起 NsdServiceManager 直接上报本单例，T-E1 装配驱动）。
 *
 * 聚合语义（取舍披露）：「最新事件胜出」——PortGate 重跑/注册回调各自覆盖当前态；
 * T-C3/T-E1 接线后序归 RegistrationFailed/PortBlocked 按发生序覆盖。轻量够用，禁看门狗
 * 重试（spec R4 观测点非自愈面）。
 *
 * 线程模型（I-C1e 线程切换桩）：NsdManager 回调**非主线程**——写入口无锁线程安全
 * （@Volatile 状态原子换值）；观察者通知统一经主线程 Handler 投递（消费侧 M3HomeActivity
 * 主线程渲染）。单测不触碰本类（Android 依赖面），策略断言归消费侧。
 */
object AirPlayDiagnostics {

    private const val TAG = "airplay-diagnostics"

    /** 诊断态（AP-V5 两态文案归因：正常/禁用+原因）。 */
    sealed class State {
        /** 尚未自检/服务未启动（T-E1 装配前常态）。 */
        object NotRun : State()

        /** 端口组全过+注册成功=广播正常。 */
        object Ready : State()

        /** 端口组任一被占=AirPlay 整体禁用（D-AP6；不回退不重通告）。 */
        data class PortBlocked(val port: Int, val tcp: Boolean) : State()

        /** mDNS 双服务任一注册失败（NsdManager failure code 原样透传归因）。 */
        data class RegistrationFailed(val serviceType: String, val errorCode: Int) : State()

        /**
         * 注册自检自发现失败/半态（T-C3 R4 观测点；reason 归因串形如
         * `timeout-or-not-found` / `missing:_raop._tcp.` / `multicast-lock:…`）。
         * 仅观测披露（AP-V5 诊断区文案），不阻塞服务运行（plan C-3 红线）。
         */
        data class SelfDiscoveryFailed(val reason: String) : State()

        /**
         * 引擎不可用（T-E1 挂账⑦ loadLibrary 容错面：ExceptionInInitializerError/
         * UnsatisfiedLinkError/引擎 start 失败——服务降级不崩，DLNA 不受影响；
         * detail 归因串）。AP-V5 诊断区文案=`airplay_diag_engine_failed`（G7 中文）。
         */
        data class EngineUnavailable(val detail: String) : State()
    }

    @Volatile
    private var current: State = State.NotRun

    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private val regLock = Any()
    private val registeredTypes: MutableSet<String> = LinkedHashSet()
    private val failedRegistrations: MutableMap<String, Int> = LinkedHashMap()
    private val mainHandler = Handler(Looper.getMainLooper())

    private const val EXPECTED_REGISTRATION_COUNT = 2

    fun state(): State = current

    /** 观察者（主线程回调）。 */
    fun addObserver(observer: () -> Unit) {
        observers += observer
    }

    fun removeObserver(observer: () -> Unit) {
        observers -= observer
    }

    /** PortGate 自检结果上报（T-E1 服务装配前置自检/M3HomeActivity 诊断自检）。 */
    fun reportPortGate(result: PortGate.Result) {
        when (result) {
            is PortGate.Result.Ready -> setState(State.Ready, "PortGate all ports free")
            is PortGate.Result.Disabled -> setState(
                State.PortBlocked(result.port, result.tcp),
                "PortGate blocked port=${result.port} tcp=${result.tcp}",
            )
        }
    }

    /** 单服务注册成功（NsdServiceManager.Listener.onServiceRegistered 桥接）。 */
    fun reportRegistrationOk(serviceType: String) {
        val next: State
        val log: String
        synchronized(regLock) {
            failedRegistrations.remove(serviceType)
            registeredTypes += serviceType
            val firstFailure = failedRegistrations.entries.firstOrNull()
            if (firstFailure != null) {
                next = State.RegistrationFailed(firstFailure.key, firstFailure.value)
                log = "registered $serviceType (${registeredTypes.size}/$EXPECTED_REGISTRATION_COUNT), keeping failure ${firstFailure.key} code=${firstFailure.value}"
            } else if (registeredTypes.size >= EXPECTED_REGISTRATION_COUNT) {
                next = State.Ready
                log = "registered $serviceType (${registeredTypes.size}/$EXPECTED_REGISTRATION_COUNT)"
            } else {
                // 等待另一项服务注册回调完成，避免单服务成功过早置 Ready
                Log.i(TAG, "registered $serviceType (${registeredTypes.size}/$EXPECTED_REGISTRATION_COUNT), awaiting peer")
                return
            }
        }
        setState(next, log)
    }

    /** 单服务注册失败（NsdServiceManager.Listener.onServiceRegistrationFailed 桥接）。 */
    fun reportRegistrationFailed(serviceType: String, errorCode: Int) {
        synchronized(regLock) {
            registeredTypes.remove(serviceType)
            failedRegistrations[serviceType] = errorCode
        }
        setState(State.RegistrationFailed(serviceType, errorCode), "register failed $serviceType code=$errorCode")
    }

    /** 重置（服务收敛/重注册入口——I-C1c 半态语境下的显式清零通道）。 */
    fun reset() {
        synchronized(regLock) {
            registeredTypes.clear()
            failedRegistrations.clear()
        }
        setState(State.NotRun, "reset")
    }

    /** 自发现终局上报（T-C3 R4 观测点：OK→Ready；PARTIAL/FAILED→SelfDiscoveryFailed）。 */
    fun reportSelfDiscovery(result: SelfDiscoveryResult) {
        when (result) {
            is SelfDiscoveryResult.Ok -> {
                val firstFailure = synchronized(regLock) { failedRegistrations.entries.firstOrNull() }
                if (firstFailure != null) {
                    setState(
                        State.RegistrationFailed(firstFailure.key, firstFailure.value),
                        "self-discovery ok ${result.types}, keeping failed ${firstFailure.key} code=${firstFailure.value}",
                    )
                } else {
                    setState(State.Ready, "self-discovery ok ${result.types}")
                }
            }
            is SelfDiscoveryResult.Partial -> setState(
                State.SelfDiscoveryFailed("missing:${result.missing.joinToString(",")}"),
                "self-discovery partial hit=${result.hit}",
            )
            is SelfDiscoveryResult.Failed ->
                setState(State.SelfDiscoveryFailed(result.reason), "self-discovery failed")
        }
    }

    /** MulticastLock acquire 失败归因（I-C1b 挂账，T-C3 闭合）。 */
    fun reportMulticastLockFailed(detail: String) {
        setState(State.SelfDiscoveryFailed("multicast-lock:$detail"), "multicast lock failed")
    }

    /** 引擎不可用上报（T-E1 挂账⑦：loadLibrary 失败/引擎 start 失败——服务降级面）。 */
    fun reportEngineUnavailable(detail: String) {
        setState(State.EngineUnavailable(detail), "engine unavailable")
    }

    private fun setState(next: State, log: String) {
        current = next
        Log.i(TAG, "state=${next::class.java.simpleName} $log")
        mainHandler.post {
            observers.forEach { it() }
        }
    }
}

package io.easebeam.app.live

import io.easebeam.app.CastBus

/**
 * AirPlay 槽恢复纯策略（spec D5.1「AirPlay 逻辑会话 token 与槽安全」恢复矩阵，A3b.2）：
 * 三函数真值表逐字钉死，供 A3b.3 的 `AirPlayService` 装配（`onLogicalEnded` 转发过滤、
 * 待机重启抑制）与 `ReceiverService.restoreDlnaSlot`（恢复门卫）委托消费。
 *
 * reason 集（D5.1）：
 * - [REASON_PREEMPTED]（=`CastBus.PREEMPT_REASON_SWITCH`「已切换到新设备」）：槽已由 DLNA
 *   claim 接管 → 不转发/不恢复；
 * - [REASON_SERVICE_STOP]（「服务停止」）：ReceiverService 收敛中 → 不转发/不恢复；
 * - 其余 reason（网络切换/用户取消/用户停止/`claim窗口取消` 等）转发并恢复；
 *   `REASON_CLAIM_ABORTED` **不**被 PREEMPTED 过滤（由槽空/服务存活守卫决定恢复）。
 *
 * 纯函数 object：无状态、无 Android 依赖，JVM 可测（`AirPlaySlotPolicyTest` 真值表全积）。
 */
object AirPlaySlotPolicy {

    /** 抢占字面（与 DLNA/AirPlay 抢占通知同源——spec D5.1 `REASON_PREEMPTED=PREEMPT_REASON_SWITCH`）。 */
    const val REASON_PREEMPTED = CastBus.PREEMPT_REASON_SWITCH

    /** 服务停止字面（spec D5.1 `REASON_SERVICE_STOP`；A3b.3 `AirPlaySession` reason 常量同源引用）。 */
    const val REASON_SERVICE_STOP = "服务停止"

    /** 不转发/不恢复 reason 集（D5.1 恢复矩阵否定集）。 */
    private val NO_FORWARD_REASONS = setOf(REASON_PREEMPTED, REASON_SERVICE_STOP)

    /**
     * `handleEnded`/`teardown` 的 `onLogicalEnded(session, token, reason)` 转发门卫：
     * 会话降级（degraded）不转发；PREEMPTED/SERVICE_STOP 不转发（槽另有归属/服务收敛中）。
     */
    fun shouldForwardEnded(degraded: Boolean, reason: String): Boolean =
        !degraded && reason !in NO_FORWARD_REASONS

    /** 会话观察者待机重启门卫：stopping（正在停止）/switching（网络切换进行中）/degraded 任一为真即抑制。 */
    fun shouldRestartStandby(stopping: Boolean, switching: Boolean, degraded: Boolean): Boolean =
        !stopping && !switching && !degraded

    /**
     * `ReceiverService.restoreDlnaSlot` 恢复门卫：会话已销毁（destroyed）或已按序收敛
     * （tornDown）不恢复；PREEMPTED/SERVICE_STOP 不恢复（D5.1 恢复矩阵）。
     */
    fun shouldRestore(destroyed: Boolean, tornDown: Boolean, reason: String): Boolean =
        !destroyed && !tornDown && reason !in NO_FORWARD_REASONS
}

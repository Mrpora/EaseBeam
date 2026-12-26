package io.easebeam.app

import io.easebeam.app.session.ReceiverSession
import io.easebeam.domain.cast.PlayerPort
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级桥：ReceiverService（后台装配/生命周期）与 Activity（UI）之间的共享状态。
 * 单进程单实例（object），字段全部 @Volatile——写方在 Service/Activity 主线程，
 * 读方可能在 HTTP 连接线程 / 派发线程，volatile 保证可见性。
 *
 * 使用纪律：所有读取方必须对可空字段做 null 检查兜底（进程早期/销毁后字段为 null
 * 是常态而非异常，例如 ControlServer 已启动但 ReceiverService 尚未完成装配）。
 * ReceiverService 负责在装配/销毁时经 [claim]/[clearSlot] 写入/清空槽位。
 *
 * B-2 换型（主 spec §1.2 C1）：[session] 槽类型由具体类 `CastSession?` 换为
 * [ReceiverSession] 抽象（domain 零改动）。DLNA 会话经
 * `io.easebeam.app.session.DlnaReceiverSessionAdapter` 薄适配器入槽；需要 CastSession
 * 语义的读方走 `adapter.castSession` 显式解包通道（`(CastBus.session as? DlnaReceiverSessionAdapter)?.castSession`）。
 *
 * A-LIVE-2b（live-tv spec D5.1）：新增私有 [slotToken]（槽内逻辑会话 token，0=槽空哨兵）
 * 与 token 化 [claim]/[claimIfEmpty]/[clearSlotIf] 重载——既有调用（默认参数/单参清槽）
 * 零改动。token 判据支持 D5.1 顺序安全性：`clearSlotIf(ended, token)` 身份+token 双条件，
 * 关闭 AirPlay 延迟清槽与 restore/clear 交错窗口。
 */
object CastBus {

    /** 抢占通知 reason（spec §1.2 抢占协议字面/D-AP4——toast 文案同源，姊妹 spec §4.2）。 */
    const val PREEMPT_REASON_SWITCH = "已切换到新设备"

    /**
     * 当前接收会话槽；未装配或服务已停止为 null。类型=ReceiverSession 抽象（B-2 换型）。
     * 写入只经 [claim]（抢占协议）/ [clearSlot]（清槽）——外部禁直写（private set 纪律）。
     */
    @Volatile
    var session: ReceiverSession? = null
        private set

    /** 槽内逻辑会话的 deviceid（D-AP4 抢占单元=逻辑会话；DLNA 侧用 [io.easebeam.app.session.DlnaReceiverSessionAdapter.DLNA_DEVICE_ID] 常量）。与 [session] 同锁守卫。 */
    private var slotDeviceId: String? = null

    /**
     * 单调递增 token 发号器（A-LIVE-2b，spec D5.1）：永不回落 0L（[clearSlot] /
     * [clearSlotIf] 绝不重置），避免清槽后重发旧 token 误命中延迟清槽闭包。
     */
    private val slotToken = AtomicLong(0L)

    /** 当前在槽逻辑会话 token（0=槽空哨兵）；与 [session] 同受 [slotLock] 守卫。 */
    private var activeSlotToken: Long = 0L

    private fun mintSlotToken(provided: Long?): Long =
        if (provided != null) {
            slotToken.accumulateAndGet(provided) { cur, p -> if (p > cur && p < Long.MAX_VALUE) p else cur }
            provided
        } else {
            slotToken.incrementAndGet()
        }

    /** 槽协议锁：claim 判槽→通知→收敛→清槽→入槽 五步在此临界区内全序完成。 */
    private val slotLock = Any()

    /**
     * 抢占协议结果（D-AP4，供 W6-E 状态机消费）：
     * - [TOOK_OVER]：不同 deviceid 且槽非空——旧会话 teardown→旧侧 Ended 收敛→清槽→新入槽；
     * - [MERGED]：同 deviceid 重复 claim（含 CONNECTING 窗口同 deviceid 去重 I-3）——
     *   归并不抢占，槽不动、旧会话不 teardown（归并通道并入归 W6-E 状态机，本槽协议只判同）；
     * - [REPLACED_IDLE]：槽空——直接入槽。
     */
    enum class PreemptResult { TOOK_OVER, MERGED, REPLACED_IDLE }

    /**
     * 单槽抢占协议（spec §1.2 逐字流程：持锁判槽→旧 teardown(reason)→旧侧
     * onEvent(Ended) 收敛→清槽→新会话入槽）。
     *
     * **取舍披露（plan B-2 步骤 2 签名勘误）**：签名取 `claim(session, deviceId)` 而非
     * plan 字面 `claim(config, session)`——抢占单元=逻辑会话，判同键是**发送端 deviceid**
     * （ReceiverSessionEvent.Starting.deviceId 同源），ReceiverSessionConfig 五字段全部
     * 描述接收端自身（端口组/设备名/MAC/features/公钥），不含发送端身份，字面签名无法判同。
     *
     * 旧侧收敛顺序契约：旧会话 [ReceiverSession.teardown] 须同步（返回前）上抛
     * [ReceiverSessionEvent.Ended]（B-1 KDoc 必达语义，DLNA 适配器同样落实）——
     * 因此 Ended 消费方观察到 Ended 时槽仍指向旧会话，「Ended 先于槽易主」可断言。
     *
     * A-LIVE-2b token 规则（live-tv spec D5.1）：
     * - 空槽入槽/抢占入槽：写 [token]（调用方提供，如 AirPlay `acceptClaim` 进程级 token）
     *   或新发（`slotToken.incrementAndGet()`，恒非 0）；
     * - `incumbent === session`（MERGED 同实例）：`token != null` 时**原子刷新** `slotToken`
     *   （D5.1 ⑦「同实例 T1 延迟 restore 与 T2」——MERGED 刷新关闭 restore/clear 交错），
     *   不 teardown、不改 session/deviceId；`token == null` 纯 MERGED，slotToken 不动；
     * - 同 `slotDeviceId` 不同实例 MERGED：完全 no-op（不改槽/token——判同键仍是 deviceid）。
     *
     * @param deviceId 新逻辑会话的发送端 deviceid（判同键）。
     * @param reason 旧会话 teardown 通知 reason（默认抢占字面「已切换到新设备」）。
     * @param token 槽内逻辑会话 token（默认 null=新发；仅 AirPlay 侧 token 化 claim 提供）。
     *   调用方不得传 0（0 为空槽哨兵）——传入即 `IllegalArgumentException`（校验先于入槽，槽状态不变）。
     */
    fun claim(
        session: ReceiverSession,
        deviceId: String,
        reason: String = PREEMPT_REASON_SWITCH,
        token: Long? = null,
    ): PreemptResult {
        require(token == null || token != 0L) { "slot token must not be 0（0=空槽哨兵）" }
        synchronized(slotLock) {
            val incumbent = this.session
            val incumbentId = slotDeviceId
            if (incumbent == null) {
                this.session = session
                slotDeviceId = deviceId
                activeSlotToken = mintSlotToken(token)
                return PreemptResult.REPLACED_IDLE
            }
            if (incumbent === session) {
                // 仅允许单调递增更新 activeSlotToken，防止竞态下的较小 token 降级活跃会话令牌
                if (token != null && token > activeSlotToken) {
                    activeSlotToken = mintSlotToken(token)
                }
                return PreemptResult.MERGED
            }
            if (incumbentId == deviceId) {
                return PreemptResult.MERGED // 归并/去重：不通知、不清槽、不入槽、token 不动
            }
            // 抢占：通知→（teardown 返回前旧侧 Ended 已收敛）→清槽→入槽
            incumbent.teardown(reason)
            this.session = session
            slotDeviceId = deviceId
            activeSlotToken = mintSlotToken(token)
            return PreemptResult.TOOK_OVER
        }
    }

    /**
     * 空槽入槽（A-LIVE-2b，spec D5.1）：仅槽空时写入 [session]/[deviceId]/[token]
     * （提供或新发），槽非空（含同实例重入）返回 false、不触碰在槽会话——
     * `restoreDlnaSlot` 恢复路径用（D5.1 ⑦：claimIfEmpty 失败丢弃新适配器）。
     *
     * @return true=空槽入槽成功；false=槽非空未动。
     *   [token] 调用方不得传 0（0 为空槽哨兵）——传入即 `IllegalArgumentException`（槽状态不变）。
     */
    fun claimIfEmpty(session: ReceiverSession, deviceId: String, token: Long? = null): Boolean {
        require(token == null || token != 0L) { "slot token must not be 0（0=空槽哨兵）" }
        synchronized(slotLock) {
            if (this.session != null) return false
            this.session = session
            slotDeviceId = deviceId
            activeSlotToken = mintSlotToken(token)
            return true
        }
    }

    /** 清槽（服务停止/会话终了——ReceiverService teardown 路径与单测复位共用）。 */
    fun clearSlot() {
        synchronized(slotLock) {
            session = null
            slotDeviceId = null
            activeSlotToken = 0L // 发号器 slotToken 保持严格单调，不重置
        }
    }

    /**
     * 条件清槽：仅当槽内会话 === [session] 时清空（T-E1 新增，plan Files 清单外——披露见
     * evidence m6-e1）。AirPlaySession ended→清槽（spec §3.2「ended = 清槽」）须身份条件化：
     * DLNA 适配器长期在槽（ReceiverService 装配 claim），AirPlay 会话终了的**无条件**
     * [clearSlot] 会误清 DLNA 槽位/与其 claim 竞态（START_STICKY 重启窗）。判 identity 在
     * 槽锁内原子完成；调用方须在槽协议锁外（Ended 延迟清槽纪律——挂账⑥）。
     *
     * @return true=已清（槽原持本会话）；false=槽未动（持他方会话或空）。
     */
    fun clearSlotIf(session: ReceiverSession): Boolean = clearSlotIf(session, null)

    /**
     * 条件清槽 token 版（A-LIVE-2b，spec D5.1）：[token] 非 null 时要求身份**且**
     * `slotToken == token` 双条件（D5.1 ⑦——旧延迟清槽闭包 `clearSlotIf(S, T1)` 对
     * 已被 T2 刷新的槽 no-op）；[token] 为 null 等价单参重载（仅身份）。清槽置空 token
     * （回 0 哨兵）。identity+token 判定在槽锁内原子完成。
     *
     * @return true=已清；false=槽未动（身份不符、token 不匹配或槽空）。
     */
    fun clearSlotIf(session: ReceiverSession, token: Long?): Boolean {
        synchronized(slotLock) {
            if (this.session === session && (token == null || activeSlotToken == token)) {
                this.session = null
                slotDeviceId = null
                activeSlotToken = 0L // 发号器 slotToken 保持严格单调，不重置
                return true
            }
            return false
        }
    }

    /** 播放器端口（ExoPlayerPort），供 PlayerActivity 取用渲染器；未装配为 null。 */
    @Volatile
    var playerPort: PlayerPort? = null

    /** ControlServer 实际监听端口（49152 优先，占用回退 ephemeral）；0 = 未启动。 */
    @Volatile
    var httpPort: Int = 0

    /** 当前主 LAN IPv4；网络未就绪为 null（SSDP LOCATION 与 UI 展示共用）。 */
    @Volatile
    var lanIp: String? = null

    /**
     * UI 可见性标记：M3HomeActivity（T6 入口平移，原 MainActivity）/PlayerActivity/
     * M3BrowseActivity（M8 P-B 起，befeba6）在 onResume/onPause 维护。
     * Task 8 的 ReceiverService 负责在装配/销毁时写入/清空这些字段。
     */
    @Volatile
    var uiVisible: Boolean = false
}

package io.easebeam.app.session

import io.easebeam.domain.cast.CastSession

/**
 * DLNA 侧薄适配器（主 spec §1.2 I-2）：包装既有 [CastSession] AVT 状态机，委托实现
 * [ReceiverSession] 三方法，使 DLNA 会话可与 AirPlay 会话（W6-E）共占 [io.easebeam.app.CastBus]
 * 单槽（D-AP4 抢占单元=逻辑会话，跨协议互斥）。
 *
 * 桥接面（plan B-2 步骤 1「事件桥接最小集」取舍披露）：DLNA 侧**现状只有 Ended 产生点**
 * ——push 路径（SoapRouter 直调 CastSession.setUri）不注入 Starting（M1 装配写槽语义保行为，
 * 不新增产生点）；teardown→Ended 必达语义（B-1 KDoc）在本适配器落实：每次 teardown 恰好
 * 上抛一次 [ReceiverSessionEvent.Ended]（幂等守卫，重复 teardown 不重放），且**同步收敛**
 * ——teardown 返回前 Ended 已经由 [onEvent] 派发（CastBus.claim「Ended 先于槽易主」断言前提）。
 *
 * 事件消费：[onEvent] 为 I-1 字面入口，本适配器把事件原样转发给 [eventConsumer]（W6-E/
 * 测试侧注册）；无 consumer 时事件静默丢弃（与 M1「槽无通知机制」现状一致）。
 *
 * 红线遵守：不持有任何 UI 引用；DLNA 播放行为零变化（teardown 之外不动 CastSession）。
 */
class DlnaReceiverSessionAdapter(
    /** 被包装的 AVT 会话（PlayerPort 语义读方的显式解包通道——plan B-2 步骤 3）。 */
    val castSession: CastSession,
) : ReceiverSession {

    private val lock = Any()

    /** Ended 恰一次守卫（teardown 幂等：首调生效，重调 no-op）。 */
    private var ended = false

    /** 事件消费通道（teardown 产出的 Ended 及未来 DLNA 事件桥接的唯一下游）。 */
    @Volatile
    var eventConsumer: ((ReceiverSessionEvent) -> Unit)? = null

    /**
     * teardown 前同步钩子（A-LIVE-2b，live-tv spec D5.1）：ReceiverService 唯一工厂
     * （`newDlnaAdapter`，初始装配与 `restoreDlnaSlot` 共用）安装
     * `LivePreemption.installPreemptHook`；DLNA 外部 Stop/supersede/AirPlay 抢占触发的
     * 本适配器 teardown 在停 AVT **之前**同步标记预抢占 gate（规则 16 stop listener 抑制
     * 前提）。
     *
     * **契约（钉死）**：hook 在 `firstCall` 守卫后、`castSession.stop()` 前同步调用，
     * 每次 teardown 至多一次（重复 teardown 不重放）；调用点**可能持 `CastBus.slotLock`**
     * ——hook 必须快且禁止阻塞等待主线程（生产 hook 只做 `LivePreemption` 的 gate 标记/
     * epoch 递增/主线程 post 三步，全部非阻塞）；**hook 必须快速且不得抛出**——teardown
     * 侧已 `runCatching` 隔离（本适配器零 Android 依赖不落日志；同 `LivePreemptionBus`
     * 逐监听隔离口径），保证 `castSession.stop()`/`Ended(reason)` 必达不阻断；可为 null
     * （无 hook 直停）。
     */
    @Volatile
    var onBeforeTeardown: ((String) -> Unit)? = null

    /**
     * 会话启动入口。DLNA 会话的装配走 ReceiverService（CastSession(port)→回填 sessionRef→
     * CastBus.claim），config 五字段是 AirPlay 接收端自描述——DLNA 侧 no-op（披露）。
     */
    override fun start(config: ReceiverSessionConfig) = Unit

    /**
     * 会话拆除入口（必达语义）：`firstCall` 守卫 → [onBeforeTeardown] 同步钩子 →
     * 停 AVT（STOPPED 迁移→GENA 同步感知）→恰一次上抛 [ReceiverSessionEvent.Ended]。
     * [reason] 原样透传（人读中文，spec I-1 字面 String）。
     */
    override fun teardown(reason: String) {
        val firstCall = synchronized(lock) {
            if (ended) false else {
                ended = true
                true
            }
        }
        if (!firstCall) return
        // D5.1：firstCall 后、castSession.stop() 前同步恰一次；runCatching 隔离 hook 抛出
        // （hook 契约=不得抛出），stop/Ended 必达（复审 I-1：防僵尸适配器/僵尸槽）
        runCatching { onBeforeTeardown?.invoke(reason) }
        castSession.stop()
        onEvent(ReceiverSessionEvent.Ended(reason))
    }

    /** 事件上抛入口（I-1 字面）：原样转发 [eventConsumer]，无 consumer 静默丢弃。 */
    override fun onEvent(event: ReceiverSessionEvent) {
        eventConsumer?.invoke(event)
    }

    companion object {
        /** DLNA 逻辑会话 deviceid（D-AP4 判同键：DLNA 无发送端 deviceid 概念，用常量占位——
         *  与任何 AirPlay 发送端 deviceid 异或即构成抢占；同键重复 claim=MERGED 归并）。 */
        const val DLNA_DEVICE_ID = "dlna"
    }
}

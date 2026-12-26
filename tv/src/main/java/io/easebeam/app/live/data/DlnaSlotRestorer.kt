package io.easebeam.app.live.data

import io.easebeam.app.session.ReceiverSession
import io.easebeam.domain.cast.CastSession

/**
 * DLNA 槽恢复纯 helper（spec D5.1 `restoreDlnaSlot`，A3b.2；A3b.3 用真实 CastBus 接线）：
 *
 * 固定序列（D5.1 顺序安全性 ①②）：
 * 1. `clearSlotIf(ended, token)`——身份+token 条件清槽（AirPlay 槽仍在本会话名下时先清；
 *    返回 false=清槽竞态已被对方执行（②），**不**中止恢复）；
 * 2. `adapterFactory(cast)`——以 AirPlay 会话 underlying `CastSession` 新建 DLNA 适配器
 *    （生产接线=ReceiverService.newDlnaAdapter：装 onBeforeTeardown hook）；
 * 3. `claimIfEmpty(newAdapter, token)`——仅空槽入槽；失败（槽被并发 claim 占据，
 *    D5.1 ⑦ MERGED 窗口）→ 丢弃新适配器返回 null（调用方仅在此返回非 null 时更新
 *    `dlnaAdapter` 字段——「仅成功更新」契约在调用方，本 helper 无字段副作用）。
 *
 * 丢弃语义（D5.1 ⑦）：未入槽适配器仅是 CastSession 薄包装，**不调用其 teardown**
 * （teardown 会 stop 共享 CastSession、误杀在播流）；无泄漏面（未注册任何全局状态）。
 *
 * token 传参：helper 将 [token] 透传两个 lambda；A3b.3 生产接线按 D5.1 决定
 * `CastBus.claimIfEmpty(newAdapter, DLNA_DEVICE_ID, token=null)`（新槽新发 token），
 * `clearSlotIf` lambda 固定转发 token（身份+token 双条件）。
 *
 * 纯 JVM 可测（`DlnaSlotRestorerTest` 锁定顺序/丢弃/竞态续行三契约）。
 */
object DlnaSlotRestorer {

    /**
     * @param cast AirPlay 会话解包的 `CastSession`（`session ?: return` 已由调用方守卫）。
     * @param ended 触发恢复的已终结 ReceiverSession（清槽身份键）。
     * @param token AirPlay 逻辑会话 token（`onLogicalEnded(session, token, reason)` 捕获值）。
     * @param adapterFactory 新建 DLNA 适配器工厂（生产=装 hook 的 `newDlnaAdapter`）。
     * @param claimIfEmpty 空槽入槽谓词（签名=ReceiverSession+token； deviceId 由接线绑定）。
     * @param clearSlotIf 身份+token 条件清槽谓词。
     * @return 恢复成功（claimIfEmpty true）返回新适配器；失败返回 null（丢弃，无副作用）。
     */
    fun restore(
        cast: CastSession,
        ended: ReceiverSession,
        token: Long,
        adapterFactory: (CastSession) -> ReceiverSession,
        claimIfEmpty: (ReceiverSession, Long?) -> Boolean,
        clearSlotIf: (ReceiverSession, Long?) -> Boolean,
    ): ReceiverSession? {
        clearSlotIf(ended, token)
        val newAdapter = adapterFactory(cast)
        return if (claimIfEmpty(newAdapter, token)) newAdapter else null
    }
}

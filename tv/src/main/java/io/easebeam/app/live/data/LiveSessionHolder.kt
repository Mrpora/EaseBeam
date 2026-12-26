package io.easebeam.app.live.data

import io.easebeam.app.ReceiverService
import io.easebeam.app.live.model.LivePlaybackContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 直播会话进程槽（spec D5.1/§2.6，A3a.4）：`ReceiverService` 通知/拉起与 `PlayerActivity`
 * D3 模式状态机共享的运行时真相。
 *
 * 字段语义：
 * - [context]：当前直播上下文（控制器每次自身 `setUri` 同步更新；Waiting/Idle 阶段可为 null）；
 * - [liveLaunchId]：当前直播 launchId（进入 LIVE 入口（含 WaitingService）即写，后台/HOME 不清，
 *   供 `ReceiverService.playerActivityIntent()` 生成 live 通知意图）；
 * - [pendingReturnLiveTab]：后台退出直播待主页消费的落点标记（与 [context] 独立，
 *   `clearContext()` 不清它；仅 Home 消费 / 显式切 tab / `onTaskRemoved` 复位）。
 *
 * 线程模型：全部状态为 `@Volatile`/`AtomicBoolean`，无锁、不持锁跨服务调用；
 * [clearLiveSession] 先清字段再调 [ReceiverService.refreshLiveNotification]（线程安全入口，
 * 服务未运行 no-op）。
 */
object LiveSessionHolder {

    /** 当前直播上下文；Waiting/Idle 或已退出为 null。 */
    @Volatile
    var context: LivePlaybackContext? = null

    /** 当前直播 launchId；纯 VOD 为 null。 */
    @Volatile
    var liveLaunchId: String? = null

    /** 后台退出直播待主页落点的独立标记（AtomicBoolean：consume 恰一次）。 */
    val pendingReturnLiveTab = AtomicBoolean(false)

    /**
     * 清空完整直播会话（context + liveLaunchId）并刷新常驻通知。
     * 不清 [pendingReturnLiveTab]（与 context 独立，仅 Home 消费/显式切 tab/onTaskRemoved 清）。
     */
    fun clearLiveSession() {
        context = null
        liveLaunchId = null
        ReceiverService.refreshLiveNotification()
    }

    /** 只清 context（不清 liveLaunchId 与 pending）。 */
    fun clearContext() {
        context = null
    }

    /** 只清 liveLaunchId（不清 context 与 pending）。 */
    fun clearLiveLaunchId() {
        liveLaunchId = null
    }

    /** 置位后台退出落点标记（下一次 Home onResume / resumed 实例直接消费）。 */
    fun setPendingReturnLiveTab() {
        pendingReturnLiveTab.set(true)
    }

    /** 原子消费落点标记：返回是否曾置位，并复位为 false。 */
    fun consumePendingReturnLiveTab(): Boolean = pendingReturnLiveTab.getAndSet(false)

    /** 清掉落点标记（显式切 tab / onTaskRemoved / 重建复位）。 */
    fun clearPendingReturnLiveTab() {
        pendingReturnLiveTab.set(false)
    }
}

package io.easebeam.app.live

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 预抢占监听总线（spec D5.1 / §2.6，A3a.5 骨架）：
 * 控制器只在 LIVE 入口向本总线注册、`release()` 注销；A3b.2 `onBeforeTeardown` 在主线程
 * 调用 `dispatch(reason, epoch)`，监听器逐个 `runCatching` 隔离。
 */
object LivePreemptionBus {

    private val listeners = CopyOnWriteArrayList<(reason: String, dispatchEpoch: Long) -> Unit>()

    fun register(listener: (reason: String, dispatchEpoch: Long) -> Unit) {
        listeners.add(listener)
    }

    fun unregister(listener: (reason: String, dispatchEpoch: Long) -> Unit) {
        listeners.remove(listener)
    }

    /** 别名（A3b.4/D5.1 计划口径 add/remove）。 */
    fun add(listener: (reason: String, dispatchEpoch: Long) -> Unit) = register(listener)

    /** 别名（A3b.4/D5.1 计划口径 add/remove）。 */
    fun remove(listener: (reason: String, dispatchEpoch: Long) -> Unit) = unregister(listener)

    fun dispatch(reason: String, dispatchEpoch: Long) {
        val snapshot = listeners.toList()
        if (snapshot.isEmpty()) return
        snapshot.forEach { listener ->
            runCatching { listener(reason, dispatchEpoch) }
        }
    }

    /** 测试清理入口（生产不调用）：移除全部监听。 */
    internal fun clearForTest() {
        listeners.clear()
    }

    internal fun listenerCount(): Int = listeners.size
}

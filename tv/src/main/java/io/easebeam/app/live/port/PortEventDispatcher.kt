package io.easebeam.app.live.port

import java.util.concurrent.CopyOnWriteArrayList

/**
 * PortEvent 异步投递器（spec §2.6）：
 * - 注入 [post]（生产为主线程 Handler post），保证事件按投递顺序送达；
 * - 投递时对 listener 列表做快照，逐 listener 以 `runCatching` 隔离异常；
 * - `addListener/removeListener/clear` 线程安全（CopyOnWriteArrayList）。
 */
class PortEventDispatcher(private val post: (() -> Unit) -> Unit) {

    private val listeners = CopyOnWriteArrayList<(PortEvent) -> Unit>()

    fun addListener(listener: (PortEvent) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (PortEvent) -> Unit) {
        listeners.remove(listener)
    }

    fun clear() {
        listeners.clear()
    }

    fun dispatch(event: PortEvent) {
        val snapshot = listeners.toList()
        if (snapshot.isEmpty()) return
        post {
            snapshot.forEach { listener ->
                runCatching { listener(event) }
            }
        }
    }
}

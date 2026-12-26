package io.easebeam.app.live.data

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * 进程级直播单线程 IO 执行器（spec §2.5 钉死：源拉取/解析、EPG、快照/缓存读写共用**同一**
 * `live-io` 单线程 daemon，FIFO 顺序；A3a.5 复审统一——LiveSourceRepository 与 LiveModePack
 * （入口目标解析）共用本唯一实例，不再各自起执行器）。测试注入缝不变（构造参数 Executor）。
 *
 * 线程随进程存活（daemon 不阻塞退出）；仓库实例随 Activity/对话框创建不各自起线程。
 */
internal object LiveIoExecutor {
    val single: Executor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "live-io").apply { isDaemon = true }
        }
    }
}

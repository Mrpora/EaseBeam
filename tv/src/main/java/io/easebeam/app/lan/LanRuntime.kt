package io.easebeam.app.lan

import io.easebeam.app.discovery.DiscoveryExecutor
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanSessionRegistry

/**
 * LAN 进程级共享单例图（W1 顺带 L129 收敛点）：LAN 各浏览器（Smb/WebDav/Dlna）默认
 * 参数「每实例一池」的反模式在主接线中不出现——生产构造点一律显式注入
 * `io = LanRuntime.ioExecutor`（默认参仅供测试自包含实例，见 [LanIoExecutor] KDoc）。
 *
 * **resolve 回退链**（spec §3.5：ServerStore 优先、miss 回退 [LanSessionRegistry]）：
 * - 持久配置（用户添加，ServerStore/l prefs）→ 发现源临时配置（`disc-` 前缀，进程内存
 *   态不持久化）→ null；
 * - **miss 路由不在此层抛**：`disc-` 前缀 id →「发现的源已失效，请重新扫描」、其余 →
 *   「该服务器已删除」的分派由 UI 侧 Task 10 按 `id.startsWith("disc-")` 前缀做
 *   （D-M2-11/§4.6 ②），本层仅按契约返回 null。
 *
 * [install] 接线时机（自行决策，T8 报告披露）：**首需接线**而非 App.onCreate 强装——
 * 当前唯一存活接线点是 debug 变体 [LanDebugStore.ensureInit]（有 Context、进程级单次
 * 执行）；release 正式接线随 Task 10 UI 落地（store 未装时 resolve 仍可命中 registry，
 * 行为渐进可用）。后装覆盖先装（@Volatile 单写）；未装时 store 侧一律 null 透传。
 *
 * 零遥测：本对象无日志；resolve 结果不含凭据（凭据查询由构造点凭据钩子单独走
 * [ServerStore.credentials]，见 [SmbAuth]/[WebDavBrowser] 构造点接线形态）。
 */
object LanRuntime {

    /**
     * 进程级 LAN 阻塞 IO 执行器（单例）：守护线程、core=max=4、空闲 30s 自动回收，
     * 生命周期与进程一致（shutdown 仅测试/进程退出路径调用）。
     */
    val ioExecutor: LanIoExecutor = LanIoExecutor()

    /**
     * SMB 自动发现专用执行器的**进程级持有点**（M2-W2 Task 10 强制输入⑥——禁默认参
     * 每实例一池，DiscoveryExecutor KDoc 同 LanIoExecutor 注入纪律）：NetworkActivity
     * 构造 SmbDiscoveryAgent 时显式传本单例（`SmbDiscoveryAgent(executor = LanRuntime.discoveryExecutor)`）。
     * 扫描/探测线程均 daemon 且空闲自回收，实例随进程常驻、生命周期与进程一致。
     * 独立于 [ioExecutor] 是设计禁令（D-M2-11：SMB 发现绝不进 LanIoExecutor——扫描
     * 序列化会饿死固定 4 线程的浏览 IO 池）。
     */
    val discoveryExecutor: DiscoveryExecutor = DiscoveryExecutor()

    @Volatile
    private var store: ServerStore? = null

    /** 装配持久配置存储（进程级单次；重复调用后装覆盖先装——见类 KDoc 接线时机）。 */
    fun install(store: ServerStore) {
        this.store = store
    }

    /**
     * serverId → 配置回退链（`val` 而非 `fun`：以函数值形态直接注入 LanDataSource /
     * 浏览器凭据钩子等 `resolve: (String) -> LanServerConfig?` 形参位）。
     * store 未装/miss → [LanSessionRegistry.resolve] 回退；两者皆 miss 返回 null。
     */
    val resolve: (String) -> LanServerConfig? = { id ->
        store?.resolve(id) ?: LanSessionRegistry.resolve(id)
    }
}

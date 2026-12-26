package io.easebeam.domain.lan

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 发现源进程内存态注册表（D-M2-11 R1 P1-1 裁决=方案①内存态会话注册表）：
 * 自动发现产出的 guest 可播候选临时配置**不落 ServerStore**（与"结果不持久化"
 * 隐私边界自洽），随进程消亡。
 *
 * `disc-` 前缀临时 serverId 供两条下游链路分派：§3.5 URI 解析链（ServerStore 优先、
 * miss 回退本表）与 §4.6 ②路由（`disc-` 前缀→「发现的源已失效，请重新扫描」、
 * 其余→「该服务器已删除」）。凭据不入 [LanServerConfig]（D-M2-7 口径不变）。
 *
 * 线程模型：CHM 支持发现线程写/UI 线程读；与 DiscoveryGate（UI 线程串行、无同步）
 * 的不对称系各自事件源不同——见 SmbDiscovery.kt Gate KDoc。
 */
object LanSessionRegistry {

    private val map = ConcurrentHashMap<String, LanServerConfig>()

    /** 写入并返回分配的临时 serverId（`disc-` + UUID，id 唯一）；存入 cfg 的 id 副本。 */
    fun put(cfg: LanServerConfig): String {
        val id = "disc-" + UUID.randomUUID().toString()
        map[id] = cfg.copy(id = id)
        return id
    }

    fun resolve(id: String): LanServerConfig? = map[id]

    /**
     * 覆盖既有条目（D-M10-4：用户在共享选择对话框里就地改 share 后写回——播放/浏览
     * 侧经 [resolve] 读到的即新配置；id 未命中=无操作，不新建条目）。
     */
    fun replace(cfg: LanServerConfig) {
        if (map.containsKey(cfg.id)) map[cfg.id] = cfg
    }

    fun clear() = map.clear()

    fun size(): Int = map.size
}

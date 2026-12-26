package io.easebeam.app.lan

import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanServerConfig

/**
 * LAN 文件树浏览器端口（spec §3.3）。W2 浏览页与 W1 [LanDataSource] 播放路径共用；
 * 各协议实现（W1 仅 [SmbBrowser]）负责：
 * - path 语义：share（/根）内相对路径，`'/'` 分隔；`""` 为根；
 * - 前置 [io.easebeam.domain.lan.LanPaths.isSafeRelative] 路径安全校验，拒绝抛
 *   IllegalArgumentException（spec §5 双保险的客户端侧）；
 * - 连接所有权：openStream 每次独立建连（播放路径，流由调用方 close），close() 只关
 *   浏览连接缓存。
 */
interface LanBrowser {

    /**
     * 列目录。path 为空列根；其余必须通过 isSafeRelative（空段折叠后任意分隔符切分
     * 不含 `..`、非绝对），否则 IllegalArgumentException。
     */
    fun list(cfg: LanServerConfig, path: String): List<LanEntry>

    /**
     * 打开读流，[offset] 为文件内起始字节（DataSpec.position 语义）。
     * 返回的 [LanInputStream] 连接独立于浏览缓存，**由调用方负责 close**。
     */
    fun openStream(cfg: LanServerConfig, path: String, offset: Long): LanInputStream

    /** 关闭浏览连接缓存；不影响已产出的播放流（独立建连），浏览器可继续复用（懒重建）。 */
    fun close()
}

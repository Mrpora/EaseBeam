package io.easebeam.domain.lan

/**
 * 局域网服务器配置模型（spec §3.1）。
 *
 * 凭据不进本模型——按 serverId 键控独立 prefs 条目加密存储（D-M2-7，app 层 ServerStore）。
 *
 * [hostKeyFingerprint] 为 SFTP 主机密钥 TOFU 指纹（spec §3.1/审查 F13：首连确认后存入，
 * 后续不符→强警告）；仅 SFTP 会写值，其余协议恒 null。无格式校验（指纹格式 W3 定）。
 *
 * DLNA 手动配置（重审 R2 P3-3①）：host=完整设备描述 URL（如
 * `http://192.168.1.5:2869/description.xml`），端口含在 URL 内，**port 强制 0**
 * （strict require 校验，非 0 抛 IllegalArgumentException；share/rootPath 留空，
 * 拆解在 app 层 DlnaBrowser 内完成，本字段模型不改）。
 */
data class LanServerConfig(
    val id: String,
    val protocol: LanProtocol,
    val host: String,
    val port: Int = 0,
    val share: String = "",
    val rootPath: String = "",
    val displayName: String = "",
    val anonymous: Boolean = false,
    val hostKeyFingerprint: String? = null,
    // M9 T1（主页 tab 富卡 chips 数据面）：上次成功连接时标（0=从未成功）与上次回写
    // 条目数缓存（-1=未知，≥0=上次成功扫描条目数）——展示态缓存，非配置事实源，缺省
    // 值即「从未/未知」，Codec 键值≤0 省略（见 LanServerConfigCodec）
    val lastSuccessAt: Long = 0,
    val rootEntryCount: Int = -1,
) {
    init {
        if (protocol == LanProtocol.DLNA) {
            require(port == 0) {
                "DLNA 手动配置 host 必须为完整描述 URL，port 强制为 0（端口含在 URL 内），实际 port=$port"
            }
        }
    }
}

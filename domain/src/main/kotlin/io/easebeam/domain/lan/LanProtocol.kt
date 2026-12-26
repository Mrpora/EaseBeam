package io.easebeam.domain.lan

/**
 * 局域网协议枚举（spec §3.1）。
 *
 * RTSP 亦为枚举值但无 LanBrowser 实现——仅播放类型（host=完整 rtsp:// URL，
 * 选即播放，重审 R1 P3-6 闭合）；[LanUri] 对 RTSP 拒产 lan:// URI。
 */
enum class LanProtocol {
    SMB, WEBDAV, DLNA, FTP, SFTP, NFS, RTSP
}

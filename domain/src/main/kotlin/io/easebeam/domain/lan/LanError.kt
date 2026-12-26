package io.easebeam.domain.lan

import java.io.IOException

/** LAN 错误类别（spec §4.6 三分类的 machine-readable 形态；UI 经 resKey 查 strings.xml——裁决 3-B）。 */
enum class LanErrorCategory(val resKey: String) {
    UNREACHABLE("lan_err_unreachable"),
    AUTH_FAILED("lan_err_auth_failed"),
    NOT_FOUND("lan_err_not_found"),
    TIMEOUT("lan_err_timeout"),
    UNSUPPORTED("lan_err_unsupported"),
    SERVER_ERROR("lan_err_server_error"),
    SERVER_DELETED("lan_err_server_deleted"),
    SOURCE_EXPIRED("lan_err_source_expired"),

    /** 流描述不可得（§4.6①「RTSP：描述失败」——DESCRIBE 阶段失败，人话引导检查 rtsp:// 地址）。 */
    DESCRIBE_FAILED("lan_err_describe_failed"),

    /** 流传输超时（§4.6①「RTSP：UDP 超时」——传输层无数据，人话引导检查 UDP 可达性）。 */
    STREAM_TIMEOUT("lan_err_stream_timeout"),

    /**
     * 服务器加密算法不受支持（W3 T4 新增：SFTP KEX/主机密钥/cipher/MAC 算法协商无
     * 交集——设计 §5「老服务器 KEX 长尾明确报错」+ 计划 Task 7 映射表行「服务器加密
     * 算法不受支持」。独立于 UNSUPPORTED 的理由：UNSUPPORTED 语义是「设备不支持该
     * 格式」（内容编码面），本类别语义是「服务器加密算法面无交集」，人话文案由
     * 设计钉死且不可混用）。
     */
    ALGO_UNSUPPORTED("lan_err_algo_unsupported"),

    /**
     * NFS 导出需启用 insecure（W3 T5 新增：内核 nfsd 对无 `insecure` 导出项的特权
     * 源端口拒绝——mount 协议 MNT3ERR_ACCES(13)，W3 T1 spike 实测形态，计划 Task 7
     * 映射表行「服务端导出需启用 insecure（NAS 管理员设置）」。独立于 SERVER_ERROR
     * 的理由同 ALGO_UNSUPPORTED：人话文案由设计钉死（引导用户改 NAS 导出设置），
     * 通用「服务器错误」文案会吞掉唯一的可行动指引；spike A4 已披露 ACCES 亦覆盖
     * host-ACL 拒绝形态，文案按计划钉死的主形态呈现）。
     */
    NFS_EXPORT_INSECURE("lan_err_nfs_insecure"),
}

/** 携带类别的 LAN IOException；message 仍为人话（日志可读），UI 优先用 [category]。 */
class LanIoException(
    message: String,
    val category: LanErrorCategory,
    cause: Throwable? = null,
) : IOException(message, cause)

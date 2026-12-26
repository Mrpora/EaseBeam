package io.easebeam.app.lan

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanProtocol
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * SMBJ 异常 → 人话 IOException + 错误类别映射（spec §4.6 错误三分类；M2 类别化：
 * UI 优先用 [LanIoException.category] 经 resKey 查 strings.xml——裁决 3-B，
 * message 仍为人话供日志与既有调用方）。零遥测：message 不含凭据，只含操作名与状态码。
 *
 * 协议字样（W2 留档 M-1 消费，W3 T2）：兜底分支的「N 操作失败」协议名由调用方经
 * [toIo]/[toCategoryIo] 的 `protocol` 参数传入——SMB 之外产出的 [LanInputStream] 流中
 * 读异常不再硬带「SMB 操作失败」字样。默认 SMB：本映射器的类型分支全为 SMBJ 异常，
 * SMB 是本命协议（既有 SmbBrowser 调用点零改动）。
 *
 * SERVER_DELETED / SOURCE_EXPIRED / DESCRIBE_FAILED / STREAM_TIMEOUT / ALGO_UNSUPPORTED /
 * NFS_EXPORT_INSECURE
 * 六类别**不由异常映射**——前两者不是 IO 失败而是配置态（serverId 解析 miss / 发现源已
 * 过期），由调用方（W2 Task 10 UI 的 serverId 分派路由）直接构造 [LanIoException]；中间
 * 两者是 RTSP 专属失败形态（描述失败/流传输超时，§4.6①），由 T6 RtspProbe 直接构造
 * （本表类型分支无 RTSP 概念）；再次者是 SFTP 专属失败形态（KEX/算法协商无交集，W3 T4
 * 计划 Task 7 映射表行），由 SftpBrowser.errorOf 直接构造（本表类型分支无 SSH 概念）；
 * 末者是 NFS 专属失败形态（导出无 insecure 的 mount 拒绝 MNT3ERR_ACCES，W3 T5 计划
 * Task 7 映射表行），由 NfsBrowser.errorOf 直接构造（本表类型分支无 nfs-client 概念）。
 *
 * **双表同构契约（T3 ②I-2 留档，扩表防漂移）**：[smbStatusToCategory] 与
 * [smbStatusToMessage] 两表分支一一对应（同 NTSTATUS 码集、同分支序），扩 NTSTATUS 码
 * 必须双表同步；上述四类别非 NTSTATUS 可映射，**不入双表**。
 */
internal object LanErrors {

    /** 统一入口：包装为人话 IOException（原异常作 cause 保留，栈不丢）。委托 [toCategoryIo]。 */
    fun toIo(e: Throwable, op: String, protocol: String = LanProtocol.SMB.name): IOException =
        toCategoryIo(e, op, protocol)

    /** 类别化包装：message=人话、category 供 UI 映射 strings 键（裁决 3-B）。protocol 必填（T2 ②M-3：默认值只声明于 toIo，防双声明漂移）。 */
    fun toCategoryIo(
        e: Throwable,
        op: String,
        protocol: String,
    ): LanIoException = LanIoException("$op：${describe(e, protocol)}", category(e), e)

    /** 错误类别（与 [describe] 同构分支；兜底 SERVER_ERROR）。 */
    fun category(e: Throwable): LanErrorCategory = when (e) {
        is SMBApiException -> smbStatusToCategory(e.statusCode)
        is TransportException, is SocketTimeoutException -> LanErrorCategory.TIMEOUT
        is ConnectException -> LanErrorCategory.UNREACHABLE
        else -> LanErrorCategory.SERVER_ERROR
    }

    /**
     * 沿 `Throwable.cause` 链查找首个 [LanIoException.category]（spec §3.6.2，T12）。
     *
     * 严格类型化判断，**禁止**解析异常 message 前缀；带环路保护（[IdentityHashMap]）
     * 与最大深度上限（[MAX_CAUSE_DEPTH] = 16，检查节点 0..15）。未命中或输入为 null 返回 null。
     */
    fun findLanCategory(t: Throwable?): LanErrorCategory? {
        var cur = t
        var depth = 0
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        while (cur != null && depth < MAX_CAUSE_DEPTH && visited.add(cur)) {
            if (cur is LanIoException) return cur.category
            cur = cur.cause
            depth++
        }
        return null
    }

    private const val MAX_CAUSE_DEPTH = 16

    /** 人话描述（供日志与既有调用方；UI W2 起优先走类别键）。协议名由调用方传入（见类 KDoc）。 */
    private fun describe(e: Throwable, protocol: String): String = when (e) {
        is SMBApiException -> smbStatusToMessage(e.statusCode)
        is TransportException -> "网络传输失败（连接中断或超时）"
        is SocketTimeoutException -> "网络超时（服务器无响应）"
        is ConnectException -> "无法连接服务器（检查主机地址与网络）"
        else -> "$protocol 操作失败（${e.javaClass.simpleName}）"
    }

    /** SMB2 NTSTATUS → 类别（W1 常见 6 码；W2 扩表）。 */
    private fun smbStatusToCategory(status: Long): LanErrorCategory = when (status) {
        // 登录/权限类：guest 被拒、账号密码错、共享级 ACL 拒绝
        NtStatus.STATUS_ACCESS_DENIED.value,
        NtStatus.STATUS_LOGON_FAILURE.value,
        NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED.value,
        -> LanErrorCategory.AUTH_FAILED

        // 名称/路径类：共享名错、文件/目录不存在
        NtStatus.STATUS_BAD_NETWORK_NAME.value,
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value,
        -> LanErrorCategory.NOT_FOUND

        else -> LanErrorCategory.SERVER_ERROR
    }

    /** SMB2 NTSTATUS → 人话（W1 常见 4 类；W2 扩表）。 */
    private fun smbStatusToMessage(status: Long): String = when (status) {
        // 登录/权限类：guest 被拒、账号密码错、共享级 ACL 拒绝
        NtStatus.STATUS_ACCESS_DENIED.value,
        NtStatus.STATUS_LOGON_FAILURE.value,
        NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED.value,
        -> "访问被拒绝（凭据不正确或共享不允许该账号访问）"

        // 名称/路径类：共享名错、文件/目录不存在
        NtStatus.STATUS_BAD_NETWORK_NAME.value,
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value,
        -> "共享或路径不存在"

        else -> "SMB 错误（0x%08X）".format(status)
    }
}

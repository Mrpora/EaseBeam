package io.easebeam.app.lan

import java.io.IOException
import java.io.InputStream

/**
 * 协议无关 LAN 读原语（审查 R2/I-1）：[LanBrowser.openStream] 的五协议共享产出类型，
 * 由各协议浏览器把自家随机读 API 适配成 [LanReadFn]——本流对协议零依赖，后续
 * WebDAV/FTP 等浏览器无需改动本类即可产出（W1 SMB 适配见 [SmbBrowser]，T2 spike
 * D-M2-3 结论②路线：SMBJ offset-read 语义正确，无需 reopen@offset 兜底）。
 *
 * [LanReadFn] 契约：读 readLength 字节写入 buffer 的 bufferOffset 起（于文件内 fileOffset
 * 处），返回实际字节数；异常抛给流内统一映射（[LanErrors.toIo]）。返回值约定：
 * >0=读到的字节数；0=无进展（不允许）；<=0=EOF（与 InputStream.read 的 -1 同化——
 * W2 起 WebDAV/FTP 流同样走此约定）。
 */
typealias LanReadFn = (buffer: ByteArray, fileOffset: Long, bufferOffset: Int, readLength: Int) -> Int

/**
 * LAN 文件输入流（spec §3.3，协议无关）：随机读原语包装成顺序 InputStream。
 *
 * - [length]：文件大小（open 时采样，读尽即 EOF）；
 * - [ownerTag]：连接归属标记（`play:<serverId>`），日志排查用；
 * - [protocolLabel]：流中读异常人话的协议名（调用方浏览器传入，如 "SMB"/"WEBDAV"）——
 *   流内 [LanErrors.toIo] 的兜底分支按它组「N 操作失败」文案（W3 T2：协议字样参数化，
 *   非 SMB 流的读异常不再误带「SMB 操作失败」字样——W2 留档 M-1 消费）；
 * - [skip] 为纯逻辑推进（随机读直接改内部位置，零网络往返）；
 * - close 幂等：[cleanup] 回调全链回收（读句柄+独立连接，由产出方浏览器适配）；
 *   由调用方（LanDataSource / 浏览器消费方）负责关闭。
 *
 * 零遥测：异常 message 只含 ownerTag/位置，不含凭据。
 */
class LanInputStream internal constructor(
    private val readFn: LanReadFn,
    private val cleanup: () -> Unit,
    /** 文件总大小（字节）。 */
    val length: Long,
    /** 连接归属标记（W1：play 前缀 + serverId）。 */
    val ownerTag: String,
    /** 流中读异常人话的协议名（调用方浏览器传入；必填防新协议浏览器漏传回退 SMB 字样）。 */
    private val protocolLabel: String,
    startOffset: Long,
) : InputStream() {

    private var pos: Long = startOffset.coerceIn(0, length)

    // D-M10-8 预读缓冲（小读合并成一次大读——容器逐字节解析不再放大成逐字节网络往返）
    private val buf = ByteArray(PREFETCH_BYTES)
    private var bufStart: Long = -1
    private var bufLen: Int = 0
    private var closed = false

    @Synchronized
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkOpen()
        if (len == 0) return 0
        if (pos >= length) return -1
        // D-M10-8 真机修复（20GB MKV 缓冲卡死根因）：容器解析会逐字节读取（SMB 实测
        // len=1 + 一次网络往返 ≈6ms → 166 B/s，MTK/Matroska cues 区永远读不完）。
        // 小读一律走预读缓冲（一次网络拉 [PREFETCH_BYTES]），大读直通避免二次拷贝。
        if (len >= PREFETCH_BYTES) return directRead(b, off, len)
        if (pos < bufStart || pos >= bufStart + bufLen) {
            if (!refillBuffer()) return -1
        }
        val inBuf = (pos - bufStart).toInt()
        val n = minOf(len, bufLen - inBuf)
        System.arraycopy(buf, inBuf, b, off, n)
        pos += n
        return n
    }

    /** 大读直通（省一次拷贝；异常仍走统一人话映射）。 */
    private fun directRead(b: ByteArray, off: Int, len: Int): Int {
        val n = try {
            readFn(b, pos, off, len)
        } catch (e: Exception) {
            throw LanErrors.toIo(e, "读文件失败(owner=$ownerTag pos=$pos)", protocolLabel)
        }
        if (n <= 0) return -1 // 协议 EOF（SMBJ: STATUS_END_OF_FILE→-1）与 0 一并同化为 EOF
        pos += n
        return n
    }

    /** 预读填充（以当前 pos 起拉 [PREFETCH_BYTES]，EOF 返回 false）。 */
    private fun refillBuffer(): Boolean {
        // 固定请求 PREFETCH（不按 length-pos 截断）：顺序流适配器（FTP RETR）忽略
        // fileOffset 语义、按网络流位置返回——截断请求会丢掉已到达的尾部字节
        // （FtpBrowserTest.openStreamSkipIsLogicalOnlyUnderlyingFlowContinues 钉面）
        val want = PREFETCH_BYTES
        if (length - pos <= 0) return false
        val n = try {
            readFn(buf, pos, 0, want)
        } catch (e: Exception) {
            throw LanErrors.toIo(e, "读文件失败(owner=$ownerTag pos=$pos)", protocolLabel)
        }
        if (n <= 0) return false
        bufStart = pos
        bufLen = n
        return true
    }

    @Synchronized
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1
    }

    /** 随机读语义：纯逻辑推进，不产生网络往返。 */
    @Synchronized
    override fun skip(n: Long): Long {
        checkOpen()
        val advanced = n.coerceIn(0, length - pos)
        pos += advanced
        return advanced
    }

    /** 保守返回 0（InputStream 契约允许：非阻塞可用字节数未知）。 */
    override fun available(): Int = 0

    /** mark/reset 不支持（远程流默认语义）。 */
    override fun markSupported(): Boolean = false

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            cleanup()
        } catch (ignored: Exception) {
            // 资源回收失败尽力而为：close 语义不外泄清理异常（服务端空闲句柄自行过期）
        }
    }

    private companion object {
        /**
         * 单次网络预读字节数。largeHeap 已在 Manifest 启用；单个复用 512KB 缓冲
         * （不随每次读重复分配）可将 SMB 往返次数降为 1/4，实测可满足 56–100Mbps
         * 4K UHD BluRay 顺序播放吞吐需求。
         */
        const val PREFETCH_BYTES = 512 * 1024
    }

    private fun checkOpen() {
        if (closed) throw IOException("流已关闭（owner=$ownerTag）")
    }
}

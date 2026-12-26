package io.easebeam.app.lan

import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SMB 浏览器（spec §3.3 连接所有权）：
 * - **浏览连接缓存**：per `host:port/share` 复用（列表导航高频）；[close] 只关缓存；
 * - **播放独立建连**：[openStream] 每次新建 SMBClient+Connection（连接生命周期与流绑定，
 *   LanInputStream.close 全链回收），绝不入浏览缓存——浏览器 close 不影响播放流；
 * - 必配 `withDialects(SMB_2_1)`：目标盒子类 SMB 实现 SMB3 空会话密钥派生 NPE 的
 *   兼容缓解（deriveKeys 仅 isSmb3x 执行）；
 * - 路径安全：list/openStream 前置 [LanPaths.requireSafe]（七协议共用入口闸，W3 T2 收敛），
 *   拒绝抛 IllegalArgumentException；
 * - 凭据：[SmbAuth] 路径序 账号→guest→anonymous（凭据钩子非空时插入首路径），日志不含凭据；
 * - 超时（spec §3.3 三档真接线，审查 R1/I-2）：list=连接段 5s+列表段 10s 两段提交，
 *   openStream=全链 5s（[LanIoExecutor] 提交级）+ SMBJ 请求级 10s 互补；
 * - 播放产物以 [LanIoExecutor.CancelFlag.publish] 终检发布（W1 顺带 L126：超时与终检
 *   间残窗产物由提交侧收留回收，T8 落地）。
 *
 * **执行器注入纪律（W1 顺带 L129）**：`io` 默认参（每实例一池）仅供测试自包含实例；
 * 生产主接线一律显式注入 `io = LanRuntime.ioExecutor` 进程单例（现接线点：
 * LanDebugStore，W2 正式接线随 Task 10）。
 */
class SmbBrowser(
    private val io: LanIoExecutor = LanIoExecutor(),
    private val auth: SmbAuth = SmbAuth(),
    private val shareFetcher: ((LanServerConfig, LanIoExecutor.CancelFlag) -> List<String>)? = null,
) : LanBrowser {

    /** 浏览缓存条目：connection 关闭即带动 session/share 全链释放（SMBJ 生命周期）。 */
    private class BrowseConn(
        val connection: com.hierynomus.smbj.connection.Connection,
        val share: DiskShare,
    )

    private val browseConns = ConcurrentHashMap<String, BrowseConn>()
    private val browseClient: SMBClient = SMBClient(smbConfig())

    // ------------------------------------------------------------ LanBrowser

    /**
     * 枚举 SMB 共享列表（ux T11，spec §3.6.1）：IPC$ 树连接 → SRVSVC `NetShareEnumAll`
     * Level 1（`dcerpc:0.12.13` 实际方法名为 [ServerService.getShares1]，T8 spike 核验）。
     * 返回全部非空共享名（含管理类共享，按名排序去重，用户自选）。
     *
     * 独立短命 SMBClient，不影响 [browseConns] 与播放独立流；`SMBTransportFactories.SRVSVC.getTransport`
     * 会抛出非受检 `SMBRuntimeException`，因此统一捕获 `Throwable` 并经 [LanErrors.toIo] 映射。
     */
    fun listShares(cfg: LanServerConfig): List<String> =
        listSharesWithTimeout(cfg, LanIoExecutor.LIST_TIMEOUT_MS)

    internal fun listSharesWithTimeout(cfg: LanServerConfig, timeoutMs: Long): List<String> {
        val label = "枚举共享失败(${cfg.host}:${smbPort(cfg)})"
        return try {
            io.submit(timeoutMs, label) { flag ->
                try {
                    val raw = shareFetcher?.invoke(cfg, flag) ?: fetchSharesOverSrvsvc(cfg, flag, label)
                    normalizeShareNames(raw)
                } catch (e: Throwable) {
                    throw LanErrors.toIo(e, label)
                }
            }
        } catch (e: LanIoException) {
            throw e
        } catch (e: IOException) {
            // 与 openStream 及其他浏览器对齐：submit 预算超时统一归因 TIMEOUT 类别
            if (e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true) {
                throw LanIoException(e.message ?: label, LanErrorCategory.TIMEOUT, e)
            }
            throw e
        }
    }

    private fun fetchSharesOverSrvsvc(
        cfg: LanServerConfig,
        flag: LanIoExecutor.CancelFlag,
        label: String,
    ): List<String> {
        val client = SMBClient(smbConfig())
        var session: com.hierynomus.smbj.session.Session? = null
        try {
            flag.check(label)
            var t0 = System.nanoTime()
            val connection = client.connect(cfg.host, smbPort(cfg))
            phaseMs("enum connect", cfg, t0)
            flag.check(label)
            t0 = System.nanoTime()
            session = auth.authenticate(connection, cfg)
            phaseMs("enum auth", cfg, t0)
            flag.check(label)
            t0 = System.nanoTime()
            val transport = SMBTransportFactories.SRVSVC.getTransport(session)
            val shares = ServerService(transport).getShares1()
            phaseMs("enum srvsvc", cfg, t0)
            flag.check(label)
            return shares
                .filter { it != null && isBrowsableDiskShare(it.netName, it.type) }
                .map { it.netName.trim() }
        } finally {
            try {
                session?.close()
            } catch (ignored: Exception) {
            }
            try {
                client.close()
            } catch (ignored: Exception) {
            }
        }
    }

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> =
        listWithTimeouts(cfg, path, LanIoExecutor.CONNECT_TIMEOUT_MS, LanIoExecutor.LIST_TIMEOUT_MS)

    internal fun listWithTimeouts(
        cfg: LanServerConfig,
        path: String,
        connectTimeoutMs: Long,
        listTimeoutMs: Long,
    ): List<LanEntry> {
        LanPaths.requireSafe(path, allowEmpty = true)
        val label = "列目录失败(${cfg.host}:${smbPort(cfg)}/${cfg.share} path=$path)"
        // spec §3.3 三档超时真接线（审查 R1/I-2）：connect(5s)→list(10s) 两段提交——
        // connect 挂死时按连接超时失败，不吃列表预算；每段网络类失败逐出重建重试一次
        // （服务端明确状态 SMBApiException 与预算超时 TIMEOUT_MARKER 不重试；attempt=2 后必返/必抛）
        for (attempt in 1..2) {
            // —— 连接段（5s）：connect+authenticate+connectShare ——
            val share = try {
                io.submit(connectTimeoutMs, label) { flag ->
                    browseShare(cfg, flag)
                }
            } catch (e: Exception) {
                if (attempt == 1 && !isServerVerdict(e) && !isBudgetTimeout(e)) {
                    evict(cfg)
                    continue
                }
                throw toListIo(e, label)
            }
            // —— 列表段（10s）：目录枚举 ——
            try {
                return io.submit(listTimeoutMs, label) { _ ->
                    share.list(toSmbPath(cfg, path))
                        .mapNotNull { info -> info.toLanEntry(parentPath = path) }
                }
            } catch (e: Exception) {
                if (attempt == 1 && !isServerVerdict(e) && !isBudgetTimeout(e)) {
                    evict(cfg) // 连接取到后、枚举前死亡：逐出重建再试一次
                    continue
                }
                throw toListIo(e, label)
            }
        }
        throw IOException("$label 重试耗尽（不可达：两次尝试均应已返回或抛出）")
    }

    private fun isBudgetTimeout(e: Exception): Boolean =
        e is IOException && e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true

    private fun toListIo(e: Exception, label: String): Throwable = when {
        e is LanIoException -> e
        isBudgetTimeout(e) -> LanIoException(e.message ?: label, LanErrorCategory.TIMEOUT, e)
        else -> LanErrors.toIo(e, label)
    }

    override fun openStream(cfg: LanServerConfig, path: String, offset: Long): LanInputStream {
        LanPaths.requireSafe(path, allowEmpty = false)
        val label = "打开文件失败(${cfg.host}:${smbPort(cfg)}/${cfg.share} offset=$offset)"
        return try {
            io.submit(LanIoExecutor.OPEN_TIMEOUT_MS, label) { flag ->
                openStreamInternal(cfg, path, offset, label, flag)
            }
        } catch (e: LanIoException) {
            throw e
        } catch (e: IOException) {
            // 与 Dlna/Ftp/Nfs/Sftp/WebDav 浏览器对齐：submit 预算超时统一归因 TIMEOUT 类别
            if (e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true) {
                throw LanIoException(e.message ?: label, LanErrorCategory.TIMEOUT, e)
            }
            throw e
        }
    }

    override fun close() {
        val toClose = synchronized(browseConns) {
            val copy = browseConns.values.toList()
            browseConns.clear()
            copy
        }
        for (entry in toClose) {
            try {
                entry.connection.close()
            } catch (ignored: Exception) {
                // 陈旧连接关闭失败无碍：TCP 自愈，资源随进程回收
            }
        }
        try {
            browseClient.close()
        } catch (ignored: Exception) {
        }
        // close 后浏览侧仍可复用（审查 R1/M-2 字节码核证）：SMBClient.close() 仅对表内
        // 条目逐一 Connection.close()，不清 connectionTable、不置死态——getEstablishedOrConnect
        // 对 !isConnected() 条目懒重建并放回，后续浏览操作照常建连；播放连接走独立 client 不受影响
        Log.i(TAG, "browse cache closed（播放连接不受影响——独立建连语义 spec §3.3）")
    }

    // ------------------------------------------------------------ 播放路径（独立建连）

    private fun openStreamInternal(
        cfg: LanServerConfig,
        path: String,
        offset: Long,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): LanInputStream {
        // 播放独立 SMBClient：其连接池只含本条连接，close 即全链回收（浏览缓存不受任何影响）
        val client = SMBClient(smbConfig())
        try {
            flag.check(label)
            var t0 = System.nanoTime()
            val connection = client.connect(cfg.host, smbPort(cfg))
            phaseMs("play connect", cfg, t0)
            flag.check(label)
            t0 = System.nanoTime()
            val session = auth.authenticate(connection, cfg)
            phaseMs("play auth", cfg, t0)
            flag.check(label)
            t0 = System.nanoTime()
            val share = session.connectShare(cfg.share) as DiskShare
            val file = openForRead(share, toSmbPath(cfg, path))
            phaseMs("play open", cfg, t0)
            flag.check(label)
            t0 = System.nanoTime()
            val size = try {
                file.getFileInformation(FileStandardInformation::class.java).endOfFile
            } catch (e: Exception) {
                try {
                    file.close()
                } catch (ignored: Exception) {
                }
                throw e
            }
            phaseMs("play size", cfg, t0)
            flag.check(label)
            val stream = LanInputStream(
                // R2/I-1：流构造改协议无关读原语——SMB 侧把 File.read 适配为 LanReadFn
                // （字节码级核验：read(buffer, fileOffset,
                // bufferOffset, readLength)，STATUS_END_OF_FILE 返回 -1 → 流内 <=0 同化 EOF）
                readFn = { buffer, fileOffset, bufferOffset, readLength ->
                    file.read(buffer, fileOffset, bufferOffset, readLength)
                },
                cleanup = {
                    try {
                        file.close()
                    } catch (ignored: Exception) {
                    }
                    try {
                        client.close()
                    } catch (ignored: Exception) {
                    }
                },
                length = size,
                ownerTag = "play:${cfg.id}",
                protocolLabel = LanProtocol.SMB.name,
                startOffset = offset,
            )
            // 终检+发布（L126 收留产物协议）：提交侧已超时孤儿化 → publish 抛出、本函数
            // catch 链回收 client；若发布成功后恰逢超时置位，提交侧 orphanize 收留本流
            // 并 close（LanInputStream.close 幂等）——两条序皆无泄漏（同锁互斥确定性闭合）
            return flag.publish(stream, label)
        } catch (e: Throwable) {
            // 建连/认证/打开任一步失败（含孤儿取消）：整 client 回收防泄漏（spike R2/I-1 同款纪律）
            try {
                client.close()
            } catch (ignored: Exception) {
            }
            throw LanErrors.toIo(e, label)
        }
    }

    // ------------------------------------------------------------ 浏览路径（缓存复用）

    /**
     * 取浏览缓存 share，缓存缺失/陈旧时按 [SmbAuth] 重建；失败路径关半成品防泄漏。
     *
     * 锁窄化（W1 顺带 L127，T8 落地）：建连（connect+auth+connectShare，预算最长达
     * 5s）**移出 synchronized**——原实现锁内建连会把 [close] 与其他服务器的浏览串行化
     * 在单锁后（≤5s 级阻塞放大）；现仅在 CHM 原子读上查缓存，miss 时锁外建连，落缓存
     * 用 `putIfAbsent` 裁决并发：**败者 close 自己刚建的连接**（连接 close 即带动
     * session/share 全链释放）、返回 winner 的 share。双建连良性披露：同 key 并发首
     * 浏会瞬时出现两条连接，败者全链自清理、winner 供后续复用——换取的是 close/跨
     * 服务器浏览互不再被 5s 级建连卡住。
     */
    private fun browseShare(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): DiskShare {
        val key = browseKey(cfg)
        browseConns[key]?.let { return it.share }
        // —— 建连段（锁外）：仅阶段边界自检（超时孤儿化时由 catch 链关半成品）——
        flag.check("browse ${cfg.host}")
        var t0 = System.nanoTime()
        val connection = browseClient.connect(cfg.host, smbPort(cfg))
        phaseMs("browse connect", cfg, t0)
        flag.check("browse ${cfg.host}")
        try {
            t0 = System.nanoTime()
            val session = auth.authenticate(connection, cfg)
            phaseMs("browse auth", cfg, t0)
            flag.check("browse ${cfg.host}")
            val share = session.connectShare(cfg.share) as DiskShare
            val winner = synchronized(browseConns) {
                browseConns.putIfAbsent(key, BrowseConn(connection, share))
            }
            if (winner != null) {
                // 并发建连败者：自清理刚建的连接（全链释放），复用 winner
                try {
                    connection.close()
                } catch (ignored: Exception) {
                }
                return winner.share
            }
            return share
        } catch (e: Throwable) {
            try {
                connection.close()
            } catch (ignored: Exception) {
            }
            throw e
        }
    }

    /**
     * 服务端明确裁决（SMBApiException）：重试无意义（同一请求结果不变），直接映射人话抛出；
     * 其余（IOException/TransportException 等网络类）视为连接陈旧/瞬时故障，逐出重建重试一次。
     */
    private fun isServerVerdict(e: Exception): Boolean = e is SMBApiException

    private fun evict(cfg: LanServerConfig) {
        val key = browseKey(cfg)
        synchronized(browseConns) {
            browseConns.remove(key)?.let { entry ->
                try {
                    entry.connection.close()
                } catch (ignored: Exception) {
                }
            }
        }
        Log.d(TAG, "browse conn evicted (stale) host=${cfg.host}")
    }

    // ------------------------------------------------------------ 路径与映射

    /**
     * 域内 `'/'` 相对路径 → SMB 反斜杠形态，并叠加 cfg.rootPath 子树前缀（spec §3.1，
     * rootPath 为进入共享后的起始目录；输入已过 requireSafe，rootPath 为配置可信值）。
     */
    private fun toSmbPath(cfg: LanServerConfig, path: String): String {
        val full = when {
            cfg.rootPath.isEmpty() -> path
            path.isEmpty() -> cfg.rootPath
            else -> "${cfg.rootPath}/$path"
        }
        return full.replace('/', '\\')
    }

    /** SMB 目录项 → 域模型（过滤 `.`/`..`/隐藏/系统项；目录 size 恒 0；mtime=lastAccessTime）。 */
    private fun FileIdBothDirectoryInformation.toLanEntry(parentPath: String): LanEntry? {
        val name = fileName
        if (shouldHideSmbEntry(name, fileAttributes)) return null
        val isDir = (fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
        return LanEntry(
            name = name,
            path = if (parentPath.isEmpty()) name else "$parentPath/$name",
            isDir = isDir,
            size = if (isDir) 0L else endOfFile,
            mtimeMs = fileTimeToEpochMs(lastAccessTime),
        )
    }

    /**
     * Windows FILETIME → epoch 毫秒（私有纯函数，SMB 概念不入 domain——brief 裁决）。
     * 时间戳缺失（raw=0，部分盒子实现如此）钳为 0，防 toEpochMillis 产出负 epoch。
     */
    private fun fileTimeToEpochMs(t: com.hierynomus.msdtyp.FileTime?): Long {
        if (t == null) return 0L
        if (t.windowsTimeStamp == 0L) return 0L
        return t.toEpochMillis()
    }

    // ------------------------------------------------------------ SMBJ 装配

    /**
     * SMBJ 最小可用配置：
     * `SMB_2_1` 单 dialect（SMB3 空会话密钥派生 NPE 缓解）+ 请求 10s 超时。
     * 0.13.0 无 dial timeout——连接阶段预算由 [LanIoExecutor] submit 超时承担。
     */
    private fun smbConfig(): SmbConfig = SmbConfig.builder()
        .withDialects(SMB2Dialect.SMB_2_1)
        .withTimeout(10, TimeUnit.SECONDS)
        .withSoTimeout(10_000)
        .build()

    /** spike 核验过的 6 参 openFile（只读；GENERIC_READ + FILE_OPEN）。 */
    private fun openForRead(share: DiskShare, smbPath: String): SmbFile = share.openFile(
        smbPath,
        setOf(AccessMask.GENERIC_READ),
        setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL),
        SMB2ShareAccess.ALL,
        SMB2CreateDisposition.FILE_OPEN,
        null as Set<SMB2CreateOptions>?,
    )

    private fun browseKey(cfg: LanServerConfig): String =
        "${cfg.host}:${smbPort(cfg)}/${cfg.share}"

    /** 阶段耗时日志（诊断目标盒子类实现的建连卡顿；不含凭据）。 */
    private fun phaseMs(phase: String, cfg: LanServerConfig, t0: Long) {
        Log.i(TAG, "$phase host=${cfg.host} ${ (System.nanoTime() - t0) / 1_000_000 }ms")
    }

    /** SMB 默认 445；配置 port<=0（未填）时兜底。 */
    private fun smbPort(cfg: LanServerConfig): Int =
        if (cfg.port in 1..65535) cfg.port else DEFAULT_SMB_PORT

    internal companion object {
        const val TAG = "SmbBrowser"
        const val DEFAULT_SMB_PORT = 445

        internal const val STYPE_DISKTREE = 0x00000000
        internal const val STYPE_TYPE_MASK = 0x000000FF
        internal const val STYPE_SPECIAL = 0x80000000.toInt()

        private val HIDDEN_OR_SYSTEM_ATTR_MASK =
            FileAttributes.FILE_ATTRIBUTE_HIDDEN.value or FileAttributes.FILE_ATTRIBUTE_SYSTEM.value

        private val HIDDEN_SYSTEM_ENTRY_NAMES = setOf(
            "\$RECYCLE.BIN",
            "RECYCLER",
            "RECYCLED",
            "SYSTEM VOLUME INFORMATION",
            "DESKTOP.INI",
            "THUMBS.DB",
        )

        /** 仅保留可浏览的普通磁盘共享，过滤 IPC$/ADMIN$/C$/G$/打印队列等管理与非磁盘共享。 */
        internal fun isBrowsableDiskShare(name: String?, type: Int): Boolean {
            val trimmed = name?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.endsWith("$")) return false
            if ((type and STYPE_SPECIAL) != 0) return false
            if ((type and STYPE_TYPE_MASK) != STYPE_DISKTREE) return false
            return true
        }

        /** 过滤 `.`/`..`、带 HIDDEN/SYSTEM 属性项及常见 Windows 系统隐藏项（回收站等）。 */
        internal fun shouldHideSmbEntry(name: String, fileAttributes: Long): Boolean {
            if (name.isEmpty() || name == "." || name == "..") return true
            if ((fileAttributes and HIDDEN_OR_SYSTEM_ATTR_MASK) != 0L) return true
            return name.uppercase(Locale.ROOT) in HIDDEN_SYSTEM_ENTRY_NAMES
        }

        internal fun normalizeShareNames(raw: List<String>): List<String> =
            raw.map { it.trim() }
                .filter { it.isNotEmpty() && !it.endsWith("$") }
                .distinctBy { it.lowercase(Locale.ROOT) }
                .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}

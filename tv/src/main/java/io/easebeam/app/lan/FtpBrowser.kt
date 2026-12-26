package io.easebeam.app.lan

import android.util.Log
import io.easebeam.domain.lan.FtpListParser
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap

/**
 * FTP 浏览器（W3 Task 3，commons-net 3.10；spec §5 FTP 行 + §3.3 连接所有权口径）：
 *
 * - **连接**：被动模式（[FTPClient.enterLocalPassiveMode]——数据端口由服务端 PASV 应答
 *   给出，客户端不约束端口范围；passive host 失配的处理按库默认双机制：默认装配的
 *   NatServerResolverImpl 仅在「PASV 地址为私网地址且控制对端非私网」时以控制对端
 *   替换 PASV 地址；其余失配由默认开启的 remoteVerificationEnabled 在数据连接建立时
 *   抛 IOException（fail-closed 防 FTP bounce，经 mapIoErrors 归 SERVER_ERROR 诚实可
 *   恢复）——字节码实证见 T3 ①席审查）；控制通道 UTF-8（[FTPClient.setControlEncoding]，
 *   连接前设置）；登录成功即置 BINARY 类型（REST/SIZE 字节语义前提）。
 * - **FTPClient 生命周期 = per-session**（T1 NetMgr 进程级全局单例反面教训）：浏览连接
 *   按 [browseKey] 缓存于**本浏览器实例**（页面级，onDestroy close 全量回收），绝不
 *   进程级共享可变 client；播放**独立建连**（[openStream] 每次新建 client，随流
 *   cleanup 全量 disconnect），与浏览缓存零耦合——浏览器 close 不影响播放流。
 * - **超时两层**（对齐 W1 SmbBrowser connect(5s)/list(10s) 两段提交先例）：提交级由
 *   [LanIoExecutor] 承担——list=连接段（connect+login）5s + 列表段（MLSD→LIST+解析）
 *   10s 两段；openStream=全链 5s 单段（WebDAV 同型）。库内层互补：TCP connect 5s、
 *   控制通道 SO_TIMEOUT 10s、数据通道空闲超时 10s（[FTPClient.setDataTimeout] 为
 *   空闲停顿语义，不限制播放总时长）。
 * - **列表**：MLSD（[FTPCmd.MLSD]）优先；服务器不支持（应答 500..504——命令未识别/
 *   未实现/停用类）→ LIST 兜底；行解析走 domain [FtpListParser] 纯函数（本类不做任何
 *   行解析）。FTP **路径口径 = 服务器根相对全路径（与 SMB 同型，无前导 `/`）**：
 *   list 入参 parentPath、条目 `LanEntry.path=parentPath+"/"+name`
 *   （BrowseState.lanEntryAbsolutePath FTP 行=原样返回分支；[LanPaths.requireSafe]
 *   非绝对不变式禁前导斜杠，服务端指令侧由 [toFtpPath] 恒补前导 `/`）；rootPath
 *   （初始目录）子树前缀在服务端指令侧叠加，不进条目 path（浏览侧稳定身份）。
 * - **open(offset)**：REST 语义 = [FTPClient.setRestartOffset]（commons-net 在数据连接
 *   建立时先发 `REST <offset>`、350 才继续 RETR——字节码核验：`_openDataConnection_`
 *   restart 失败即关闭数据 socket 返 null）+ 顺序读适配 [LanReadFn]（fileOffset 不
 *   参与，LanInputStream.skip 纯逻辑推进）；流内读异常由 LanInputStream 经
 *   `protocolLabel="FTP"` 组「FTP 操作失败」人话（本类自身的操作映射走本地
 *   mapIoErrors——LanErrors 类型表为 SMBJ 专属，非 SMB 不复用，T2 ②席指引）。
 * - **close 全失败路径纪律**（W1 spike M-1 双认证全拒教训）：登录被拒/建链中途失败
 *   一律全量 [FTPClient.disconnect] 再抛，不留半开连接入缓存。
 * - **凭据**：构造注入 `credentials: (cfg) -> Pair<String,String>?` 提供方
 *   （SmbBrowser/WebDavBrowser 同款形态；生产接线 `credentials = ::credentialsFor`
 *   经 LanRuntime.resolve → ServerStore 加密 prefs）。cfg.anonymous=true →
 *   `login("anonymous","")`（FTP 惯例邮箱式密码可用空串）；提供方给出凭据 →
 *   `login(user, pass)`，**被拒不回退匿名**（显式 AUTH_FAILED，防密码错配静默降级
 *   为匿名浏览）；anonymous=false 且无凭据 → 匿名兜底（SmbAuth 路径序的末档语义）。
 *   无 guest 档（FTP 无独立 guest 概念）。凭据不进日志/异常（零遥测）。
 *
 * 错误映射（本地 mapIoErrors，WebDavBrowser 同型）：ConnectException/UnknownHost →
 * UNREACHABLE、SocketTimeout → TIMEOUT、预算超时（TIMEOUT_MARKER）→ TIMEOUT、
 * 登录拒绝（530/421）→ AUTH_FAILED/服务不可用、路径/文件不存在（550）→ NOT_FOUND、
 * REST 被拒（offset>0 且 500..504）→ UNSUPPORTED、其余 IOException/异常 →
 * SERVER_ERROR。重试差异：浏览缓存命中可陈旧（服务端空闲断链常见），网络类失败逐出
 * 重建**重试一次**（SmbBrowser 同型）；服务端裁决（[LanIoException]）与预算超时
 * （预算已烧满）不重试。
 *
 * 已知取舍（如实披露）：MLSD type 非 file/dir（符号链接等）与 LIST `l` 行按
 * 「跳过/按文件」口径处理（详见 [FtpListParser] KDoc）；LIST 年份缺失（近档时刻形态）
 * mtime=0；数据收尾负向应答一律报错（部分条目不静默呈现）；**列表段失败即逐出缓存
 * client**（1xx 已消费后的失败可能残留未消费挂起应答，复用即 reply 错配——M-1，
 * 详见 [list] 列表段 catch 注）；缓存 client 由 per-key 锁
 * 串行化（FTPClient 非线程安全——孤儿超时任务滞留期会挡住同服务器后续列表，至多阻塞
 * 至其 SO_TIMEOUT 自尽，跨服务器互不影响）。
 *
 * **执行器注入纪律**（[SmbBrowser] 同款）：`io` 默认参（每实例一池）仅供测试自包含
 * 实例；生产主接线一律显式注入 `io = LanRuntime.ioExecutor`（T7 browserFor 落地）。
 */
class FtpBrowser(
    private val io: LanIoExecutor = LanIoExecutor(),
    private val credentials: (LanServerConfig) -> Pair<String, String>? = { null },
) : LanBrowser {

    /** 浏览连接缓存：key=[browseKey]，value=已连接+已登录+BINARY 的 client。 */
    private val browseConns = ConcurrentHashMap<String, RawListingClient>()

    /** per-key 命令锁：FTPClient 非线程安全，同一服务器的控制通道指令串行化。 */
    private val keyLocks = ConcurrentHashMap<String, Any>()

    // ------------------------------------------------------------ LanBrowser

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> {
        LanPaths.requireSafe(path, allowEmpty = true)
        val label = "列目录失败(${cfg.host}:${ftpPort(cfg)}${toFtpPath(cfg, "")} path=$path)"
        // 两段提交（SmbBrowser 同型）：连接段（connect+login）5s → 列表段 10s；
        // 网络类失败逐出重建重试一次，服务端裁决/预算超时不重试（类 KDoc 重试差异段）
        for (attempt in 1..2) {
            // —— 连接段（5s）——
            val client = try {
                io.submit(LanIoExecutor.CONNECT_TIMEOUT_MS, label) { flag ->
                    flag.check(label)
                    obtainBrowseClient(cfg, flag)
                }
            } catch (e: Exception) {
                if (retryWorthy(e, attempt)) {
                    evict(cfg)
                    continue
                }
                throw mapIoErrors(label) { throw e }
            }
            // —— 列表段（10s）：控制通道指令经 per-key 锁串行化 ——
            try {
                return io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    synchronized(lockFor(browseKey(cfg))) {
                        flag.check(label)
                        browseList(client, cfg, path, label, flag)
                    }
                }
            } catch (e: Exception) {
                // 确定性 NOT_FOUND（如冷启动并发 list("Subs") 不存在）不驱逐共享连接，避免误杀并发的根目录 list()
                val isNotFound = (e as? LanIoException)?.category == LanErrorCategory.NOT_FOUND
                if (!isNotFound) evictIfSame(cfg, client)
                if (retryWorthy(e, attempt)) {
                    continue
                }
                throw mapIoErrors(label) { throw e }
            }
        }
        throw IOException("$label 重试耗尽（不可达：两次尝试均应已返回或抛出）")
    }

    override fun openStream(cfg: LanServerConfig, path: String, offset: Long): LanInputStream {
        LanPaths.requireSafe(path, allowEmpty = false)
        val label = "打开文件失败(${cfg.host}:${ftpPort(cfg)} path=$path offset=$offset)"
        return mapIoErrors(label) {
            io.submit(LanIoExecutor.OPEN_TIMEOUT_MS, label) { flag ->
                flag.check(label)
                openStreamInternal(cfg, path, offset, label, flag)
            }
        }
    }

    override fun close() {
        val toClose = synchronized(browseConns) {
            val copy = browseConns.values.toList()
            browseConns.clear()
            copy
        }
        for (client in toClose) {
            try {
                client.disconnect()
            } catch (ignored: Exception) {
                // 陈旧连接关闭失败无碍：TCP 自愈，资源随进程回收
            }
        }
        Log.i(TAG, "browse cache closed（播放连接不受影响——独立建连语义 spec §3.3）")
    }

    // ------------------------------------------------------------ 建连与登录

    /**
     * 取浏览缓存 client；miss/陈旧（服务端空闲断链）时新建（connect+login+BINARY）落
     * 缓存。失败路径全量 disconnect（M-1 纪律）；并发首建用 `putIfAbsent` 裁决，败者
     * 自清理刚建的连接、复用 winner（SmbBrowser 同款）。
     */
    private fun obtainBrowseClient(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): RawListingClient {
        val key = browseKey(cfg)
        val cached = browseConns[key]
        if (cached != null) {
            if (cached.isConnected) return cached
            evict(cfg) // 陈旧（已断链但仍在表）：逐出后新建
        }
        val fresh = newClient(cfg)
        flag.check("browse ${cfg.host}")
        val winner = synchronized(browseConns) {
            browseConns.putIfAbsent(key, fresh)
        }
        if (winner != null) {
            try {
                fresh.disconnect()
            } catch (ignored: Exception) {
            }
            return winner
        }
        return fresh
    }

    /**
     * 全新已登录 client（浏览/播放共用）：UTF-8 控制编码 → 两层库内超时 → 被动模式 →
     * connect → login（见类 KDoc 凭据段）→ BINARY。任一失败**全量 disconnect 后**抛
     * （M-1 纪律）；connect 失败无连接可断，异常交上层 mapIoErrors。
     */
    private fun newClient(cfg: LanServerConfig): RawListingClient {
        val client = RawListingClient()
        client.setControlEncoding("UTF-8") // 必须先于 connect（编码影响命令与 PASV 解析）
        client.setConnectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS.toInt())
        client.setDefaultTimeout(CONTROL_TIMEOUT_MS)
        client.setDataTimeout(DATA_TIMEOUT_MS)
        client.connect(cfg.host, ftpPort(cfg))
        // 字节码核验：FTPClient._connectAction_ 在 connect 时跑 initDefaults()（重置
        // dataConnectionMode→ACTIVE 与 fileType→ASCII）——被动模式与 BINARY 必须在
        // connect 之后设置，否则数据连接走 PORT 主动模式（本仓 JVM 假服务端实测踩中）
        client.enterLocalPassiveMode()
        val user: String
        val pass: String
        if (cfg.anonymous) {
            user = ANONYMOUS_USER
            pass = ANONYMOUS_PASSWORD
        } else {
            val cred = credentials(cfg)
            if (cred != null) {
                user = cred.first
                pass = cred.second
            } else {
                user = ANONYMOUS_USER
                pass = ANONYMOUS_PASSWORD
            }
        }
        val ok = try {
            client.login(user, pass)
        } catch (e: IOException) {
            try {
                client.disconnect()
            } catch (ignored: Exception) {
            }
            throw e
        }
        if (!ok) {
            val code = client.replyCode
            try {
                client.disconnect() // 全失败路径：登录拒绝也全量断开（W1 spike M-1 教训）
            } catch (ignored: Exception) {
            }
            throw LanIoException(
                "登录被拒绝（FTP $code）：${if (code == REPLY_SERVICE_NOT_AVAILABLE) "服务暂不可用" else "用户名或密码错误"}",
                if (code == REPLY_SERVICE_NOT_AVAILABLE) LanErrorCategory.SERVER_ERROR else LanErrorCategory.AUTH_FAILED,
            )
        }
        if (!client.setFileType(FTP.BINARY_FILE_TYPE)) {
            try {
                client.disconnect()
            } catch (ignored: Exception) {
            }
            throw LanIoException(
                "服务器拒绝二进制模式（FTP ${client.replyCode}）",
                LanErrorCategory.SERVER_ERROR,
            )
        }
        return client
    }

    // ------------------------------------------------------------ 列表（MLSD→LIST 兜底）

    /** 单次列表：MLSD 优先，不支持类应答（500..504）→ LIST 兜底（解析入 domain）。 */
    private fun browseList(
        client: RawListingClient,
        cfg: LanServerConfig,
        path: String,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): List<LanEntry> {
        val serverPath = toFtpPath(cfg, path)
        flag.check(label)
        val mlsdLines = readRawListing(client, FTPCmd.MLSD, serverPath)
        if (mlsdLines != null) {
            finalizeDataCommand(client, mlsdLines.isEmpty(), label)
            return FtpListParser.parseMlsd(mlsdLines, path)
        }
        when (client.replyCode) {
            in MLSD_FALLBACK_REPLIES -> Log.i(TAG, "MLSD unsupported (FTP ${client.replyCode})，LIST 兜底 host=${cfg.host}")
            REPLY_FILE_UNAVAILABLE ->
                throw LanIoException("$label：路径不存在（FTP 550）", LanErrorCategory.NOT_FOUND)
            else ->
                throw LanIoException(
                    "$label：服务器错误（FTP ${client.replyCode}）",
                    LanErrorCategory.SERVER_ERROR,
                )
        }
        flag.check(label)
        val listLines = readRawListing(client, FTPCmd.LIST, serverPath)
            ?: throw LanIoException(
                "$label：服务器错误（FTP ${client.replyCode}）",
                LanErrorCategory.SERVER_ERROR,
            )
        finalizeDataCommand(client, listLines.isEmpty(), label)
        return FtpListParser.parseList(listLines, path)
    }

    /**
     * 读目录数据连接原始行（MLSD/LIST 共用；commons-net 解析器整体绕过，行解析归
     * domain [FtpListParser]）。返回 null = 命令/数据连接被服务端拒绝（**无 1xx
     * 挂起**，不需要也不应 completePendingCommand——replyCode 即拒绝码，交调用方
     * 分派）；返回非 null = 1xx 已应答、行已读尽，调用方必须
     * [FTPClient.completePendingCommand] 收尾（缓存复用前必须清空控制通道挂起应答）。
     */
    private fun readRawListing(client: RawListingClient, cmd: FTPCmd, serverPath: String): List<String>? {
        val socket = client.openRawDataConnection(cmd, serverPath) ?: return null
        try {
            val lines = ArrayList<String>()
            BufferedReader(
                InputStreamReader(socket.getInputStream(), Charset.forName(client.controlEncoding)),
            ).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (lines.size >= MAX_DIR_ENTRIES) {
                        throw LanIoException(
                            "目录条目过多（超过 $MAX_DIR_ENTRIES 项），已中止列举",
                            LanErrorCategory.SERVER_ERROR,
                        )
                    }
                    lines.add(line)
                }
            }
            return lines
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * 数据连接收尾：负向最终应答一律报错（部分条目不静默呈现——截断/中止形态不可与
     * 完整列表区分）；其中「空列表 + 550」按 NOT_FOUND（少数服务器对空目录回 550
     * 而非 226，与「路径不存在」不可区分，统一按路径不存在呈现——空目录多一次点进
     * 的代价可接受）。
     */
    private fun finalizeDataCommand(client: FTPClient, empty: Boolean, label: String) {
        if (client.completePendingCommand()) return
        val code = client.replyCode
        if (empty && code == REPLY_FILE_UNAVAILABLE) {
            throw LanIoException("$label：路径不存在（FTP 550）", LanErrorCategory.NOT_FOUND)
        }
        throw LanIoException("$label：服务器错误（FTP $code）", LanErrorCategory.SERVER_ERROR)
    }

    // ------------------------------------------------------------ 播放（独立建连 + REST）

    private fun openStreamInternal(
        cfg: LanServerConfig,
        path: String,
        offset: Long,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): LanInputStream {
        // 播放独立 client：其连接只服务本流，cleanup 全量 disconnect（浏览缓存零影响）
        val client = newClient(cfg)
        try {
            flag.check(label)
            val serverPath = toFtpPath(cfg, path)
            // SIZE（二进制模式字节语义）：旧服务器可拒 → Long.MAX_VALUE 兜底，EOF 由
            // read 返回 -1 承载（WebDAV chunked 形态同款口径）
            var length = Long.MAX_VALUE
            if (client.sendCommand(FTPCmd.SIZE, serverPath) == REPLY_FILE_STATUS) {
                client.replyString?.trim()?.substringAfter(' ')?.toLongOrNull()?.takeIf { it >= 0 }
                    ?.let { length = it }
            }
            if (offset > 0) client.setRestartOffset(offset) // 数据连接建立时先发 REST（350 才继续）
            flag.check(label)
            val src = client.retrieveFileStream(serverPath)
                ?: throw openFailure(label, client.replyCode, offset)
            flag.check(label)
            val stream = LanInputStream(
                // 顺序流：REST 已定位 offset，fileOffset 不参与（LanInputStream 随机读
                // 语义对 FTP 退化为顺序读）；EOF=read 返回 -1，流内 <=0 同化（约定见
                // LanInputStream KDoc）；读中异常由流内 LanErrors.toIo 统一映射（protocolLabel="FTP"）
                readFn = { buffer, _, bufferOffset, readLength ->
                    src.read(buffer, bufferOffset, readLength)
                },
                cleanup = {
                    try {
                        src.close()
                    } catch (ignored: Exception) {
                    }
                    // 恒全量断开（不回读 226/426 挂起应答）：本 client 一次性使用，断开
                    // 即让服务端自清会话；免 ABOR 兼容性长尾（杂厂商服务器 ABOR 行为不一）
                    try {
                        client.disconnect()
                    } catch (ignored: Exception) {
                    }
                },
                length = length,
                ownerTag = "play:${cfg.id}",
                protocolLabel = LanProtocol.FTP.name,
                startOffset = offset,
            )
            // 终检+发布（L126 收留产物协议，WebDAV 同款）：发布失败（提交侧已超时孤儿化）
            // → 本地 stream.close 回收（cleanup：src.close+disconnect）；发布成功后恰逢
            // 超时 → orphanize 收留本流并 close——两条序皆无泄漏
            return try {
                flag.publish(stream, label)
            } catch (e: Throwable) {
                stream.close()
                throw e
            }
        } catch (e: Throwable) {
            // 建链/登录/TYPE/SIZE/打开任一步失败（含孤儿取消）：整 client 回收防泄漏
            try {
                client.disconnect()
            } catch (ignored: Exception) {
            }
            throw e
        }
    }

    /** RETR 失败分派：REST 被拒（offset>0 且不支持类应答）→ UNSUPPORTED；550 → NOT_FOUND。 */
    private fun openFailure(label: String, code: Int, offset: Long): LanIoException = when {
        offset > 0 && code in MLSD_FALLBACK_REPLIES -> LanIoException(
            "$label：服务器不支持断点续传（REST，FTP $code）",
            LanErrorCategory.UNSUPPORTED,
        )
        code == REPLY_FILE_UNAVAILABLE ->
            LanIoException("$label：文件不存在（FTP 550）", LanErrorCategory.NOT_FOUND)
        else ->
            LanIoException("$label：服务器错误（FTP $code）", LanErrorCategory.SERVER_ERROR)
    }

    // ------------------------------------------------------------ 重试与逐出

    /**
     * 重试裁决（类 KDoc 重试差异段）：服务端裁决（[LanIoException]）与预算超时
     * （TIMEOUT_MARKER，预算已烧满）不重试；其余网络类 IOException 视为缓存连接
     * 陈旧/瞬时故障，attempt=1 时逐出重建重试一次。
     */
    private fun retryWorthy(e: Exception, attempt: Int): Boolean =
        attempt == 1 && e !is LanIoException &&
            e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) != true

    private fun evictIfSame(cfg: LanServerConfig, expected: RawListingClient) {
        val key = browseKey(cfg)
        val removed = synchronized(browseConns) {
            if (browseConns[key] === expected) browseConns.remove(key) else null
        } ?: return
        try {
            removed.disconnect()
        } catch (ignored: Exception) {
        }
        Log.d(TAG, "browse conn evicted (stale) host=${cfg.host}")
    }

    private fun evict(cfg: LanServerConfig) {
        val removed = synchronized(browseConns) { browseConns.remove(browseKey(cfg)) }
        if (removed == null) {
            // 无缓存可逐（纯建连失败路径等）：如实记录，不冒充实逐出
            Log.d(TAG, "evict skipped (absent) host=${cfg.host}")
            return
        }
        try {
            removed.disconnect()
        } catch (ignored: Exception) {
        }
        Log.d(TAG, "browse conn evicted (stale) host=${cfg.host}")
    }

    // ------------------------------------------------------------ 映射与工具

    /**
     * 统一异常 → 类别化 [LanIoException]（本地 mapIoErrors，WebDavBrowser 同型——
     * LanErrors 类型表为 SMBJ 专属不复用，见类 KDoc 错误映射段）。
     */
    private inline fun <T> mapIoErrors(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: LanIoException) {
            throw e // 已类别化（登录拒/路径不存在/REST 拒等），原样透传
        } catch (e: SocketTimeoutException) {
            throw LanIoException("$label：网络超时（服务器无响应）", LanErrorCategory.TIMEOUT, e)
        } catch (e: ConnectException) {
            throw LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: UnknownHostException) {
            throw LanIoException("$label：无法解析主机名（检查主机地址）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: IOException) {
            // 含 LanIoExecutor.submit 预算超时（TIMEOUT_MARKER 防漂移契约）→ TIMEOUT；
            // 其余（连接中断/SSL 等）SERVER_ERROR，保留原消息可诊断
            val isBudgetTimeout = e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true
            throw LanIoException(
                e.message?.takeIf { it.isNotBlank() } ?: "$label：网络操作失败（${e.javaClass.simpleName}）",
                if (isBudgetTimeout) LanErrorCategory.TIMEOUT else LanErrorCategory.SERVER_ERROR,
                e,
            )
        } catch (e: Exception) {
            throw LanIoException("$label：操作失败（${e.javaClass.simpleName}）", LanErrorCategory.SERVER_ERROR, e)
        }

    /**
     * 浏览侧路径 → 服务器根绝对路径：rootPath（初始目录）+ path 叠加，恒带前导 `/`
     * （MLSD/LIST/SIZE/RETR 服务器指令口径；条目 path 组合在 [FtpListParser] 侧用
     * 浏览侧 parentPath，不叠加 rootPath——与 SmbBrowser.toSmbPath 同型分工）。
     */
    private fun toFtpPath(cfg: LanServerConfig, path: String): String {
        val full = listOf(cfg.rootPath, path)
            .flatMap { it.split('/') }
            .filter { it.isNotEmpty() }
            .joinToString("/")
        return "/" + full
    }

    /** 缓存键：host:port/rootPath（页面级会话内复用，见类 KDoc 生命周期段）。 */
    private fun browseKey(cfg: LanServerConfig): String =
        "${cfg.host}:${ftpPort(cfg)}/${cfg.rootPath}"

    private fun lockFor(key: String): Any = keyLocks.getOrPut(key) { Any() }

    /** FTP 默认 21；配置 port 越界 [1, 65535]（含未填 0）时兜底。 */
    private fun ftpPort(cfg: LanServerConfig): Int =
        if (cfg.port in 1..65535) cfg.port else DEFAULT_FTP_PORT

    /**
     * 暴露 [FTPClient._openDataConnection_] 的最小子类：目录行原始读（MLSD/LIST 绕过
     * commons-net 解析器）所需——数据连接建立含被动 socket 创建+指令应答，属 protected
     * 库内管线，子类只开一个口不复制任何协议逻辑。restartOffset 语义随库内实现自动
     * 生效（本类仅在播放路径设置且浏览 client 恒 0，互不干扰）。
     */
    private class RawListingClient : FTPClient() {
        fun openRawDataConnection(cmd: FTPCmd, path: String): Socket? =
            _openDataConnection_(cmd, path)
    }

    private companion object {
        const val TAG = "FtpBrowser"
        const val DEFAULT_FTP_PORT = 21

        /** 控制通道 SO_TIMEOUT（connect 时生效；库内层与提交级 10s 列表预算互补）。 */
        const val CONTROL_TIMEOUT_MS = 10_000

        /** 数据通道空闲超时（停顿语义：服务器停发 >10s 才中断，不限制播放总时长）。 */
        const val DATA_TIMEOUT_MS = 10_000

        /** 匿名登录惯例（邮箱式密码可用空串；类 KDoc 凭据段）。 */
        const val ANONYMOUS_USER = "anonymous"
        const val ANONYMOUS_PASSWORD = ""

        /** SIZE 应答「文件状态」（三个 reply 常量与 commons-net FTPReply/字面应答同值，
         *  重声明系免依赖库常量面——不可变字面量，与库语义漂移风险为零）。 */
        const val REPLY_FILE_STATUS = 213

        /** 550：路径/文件不存在（另有空目录 LIST 语义，见 [finalizeDataCommand]）。 */
        const val REPLY_FILE_UNAVAILABLE = 550

        /** 目录枚举条目上限（对齐 DidlParser/PropfindParser）。 */
        const val MAX_DIR_ENTRIES = 10_000

        /** 421：服务不可用（连接数上限等）——非凭据问题，归 SERVER_ERROR。 */
        const val REPLY_SERVICE_NOT_AVAILABLE = 421

        /** 命令不支持类应答（500..504：未识别/语法/未实现/停用）→ MLSD 降级 LIST、REST 判 UNSUPPORTED。 */
        val MLSD_FALLBACK_REPLIES = 500..504
    }
}

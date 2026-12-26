package io.easebeam.app.lan

import android.util.Log
import io.easebeam.app.compat.Rfc4648Base64
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * TOFU（Trust On First Use）主机密钥裁决形态（spec §5 SFTP 行/F13）——纯状态机的输出值，
 * 由 [SftpTofu.evaluate] 产出、UI 层消费（模态确认框的两种形态）：
 * - [FirstUse]：服务器无存指纹（首连）→ 展示 SHA-256 指纹的普通确认框；
 * - [Mismatch]：存指纹与到访指纹不符 → 红字 #FF5D5D 强警告框（「主机密钥已变更，
 *   可能存在中间人风险」），显式确认才继续。
 *
 * 「Trusted（存指纹一致）」不需要值——evaluate 直接返回 null 表示放行，绝不出现在
 * UI 流（零交互静默通过，这是 TOFU 的正常稳态）。
 */
sealed interface SftpTofuVerdict {

    /** 到访指纹（两形态共有——确认框/强警告框的展示值与确认后的落库值）。 */
    val fingerprint: String

    /** 首次到访（无存指纹）：确认后信任并把 [fingerprint] 持久化进 hostKeyFingerprint。 */
    data class FirstUse(override val fingerprint: String) : SftpTofuVerdict

    /** 指纹不符：强警告；显式确认=更新存指纹为 [fingerprint] 后继续，拒绝=断开。 */
    data class Mismatch(override val fingerprint: String, val stored: String) : SftpTofuVerdict
}

/**
 * TOFU 纯状态机（本 task 单测面，W3 T4）：
 *
 * - [evaluate]：stored=null → [SftpTofuVerdict.FirstUse]；相等 → null（Trusted，静默
 *   放行）；不等 → [SftpTofuVerdict.Mismatch]——三态穷举，无第四路径；
 * - [fingerprintOf]：OpenSSH 展示口径 `SHA256:<base64 无填充>`——SHA-256 摘基对象=
 *   **SSH 线格式公钥 blob**（sshj `Buffer.PlainBuffer.putPublicKey(key).getCompactData()`，
 *   字节码实证同 [net.schmizz.sshj.common.SecurityUtils.getFingerprint] 的 MD5 版取基
 *   逻辑），**不是** X.509 `PublicKey.getEncoded()`（两者摘要不同——单测以独立实现
 *   交叉验证钉死）；选 OpenSSH 口径的理由：用户可在 NAS/PC 的 `ssh-keygen -l` 输出里
 *   逐字符核对同一指纹（用户侧可验证性优先）；
 * - 用户确认后的落库裁决：FirstUse/Mismatch 确认都把 presented 指纹写入
 *   `hostKeyFingerprint`（Mismatch 确认=用户明示「密钥变更属实」，不更新则每次连接
 *   永久重警告）；拒绝=不落库（保持旧值或 null，下次连接继续走确认/警告）。
 *
 * **拒绝 AcceptAll**（spec §5 安全红线）：本对象与 [SftpHostKeyGate] 无「无条件放行」
 * 形态——stored=null 且无用户确认即连接的唯一通道是确认框，静默信任没有代码路径。
 */
object SftpTofu {

    /** 三态裁决（见类 KDoc）。 */
    fun evaluate(stored: String?, fingerprint: String): SftpTofuVerdict? = when {
        stored == null -> SftpTofuVerdict.FirstUse(fingerprint)
        stored == fingerprint -> null
        else -> SftpTofuVerdict.Mismatch(fingerprint, stored)
    }

    /**
     * 服务器公钥 SHA-256 指纹（OpenSSH 展示口径，见类 KDoc 取基对象证据）。
     * base64 无填充（32 字节摘要→43 字符），`SHA256:` 前缀大小写与 OpenSSH 输出一致。
     */
    fun fingerprintOf(key: PublicKey): String {
        val blob = net.schmizz.sshj.common.Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Rfc4648Base64.encode(digest).trimEnd('=')
    }
}

/**
 * 主机密钥裁决钩子（浏览器构造注入，凭据钩子同款形态）：SSHClient 的 KEX 阶段在
 * **transport reader 线程**回调 [accept]——实现必须快且非阻塞（UI 模态确认绝不能在此
 * 等待，会拖死 reader 线程并撞穿提交预算）。
 *
 * **UI 确认的接线形态（本 task 裁决，报告披露）=「拒绝即记录、连接即失败、确认后重驱」**：
 * - [accept] 返回 false 且 [pendingVerdict] 记下裁决 → 浏览器在连接失败路径把它包装为
 *   [SftpTofuRequiredException] 抛给调用方（KEX 已被 sshj 以 HOST_KEY_NOT_VERIFIABLE
 *   断开，半开连接零残留）；
 * - UI 层捕获该异常 → 弹确认框/强警告框（TV 模态，BACK=拒绝）→ 用户确认 → 落库指纹 →
 *   **重新发起同一操作**（第二次连接 gate 见存指纹一致，静默放行）。重驱是显式动作，
 *   不藏在浏览器里（浏览器对 UI 无感知，T7 NetworkActivity 浏览路径复用同一形态）。
 */
interface SftpHostKeyGate {

    /**
     * 指纹裁决：true=放行本次连接；false=拒绝（sshj 随即以密钥校验失败断开 KEX）。
     * 拒绝时实现方应把待确认裁决交给 [pendingVerdict]（无 UI 确认需求的纯拒绝不必记）。
     */
    fun accept(cfg: LanServerConfig, fingerprint: String): Boolean

    /**
     * 指纹裁决（支持每连接独立 TOFU 持有者）：并发建连时由调用方传入 [onVerdict] 接收本次
     * 连接专属裁决，避免共享 [pendingVerdict] 互相覆盖/串扰。默认委托 [accept]。
     */
    fun acceptWithVerdict(
        cfg: LanServerConfig,
        fingerprint: String,
        onVerdict: (SftpTofuVerdict) -> Unit,
    ): Boolean = accept(cfg, fingerprint)

    /**
     * 读回待确认裁决（**读后即清**，单次连接语义）：null=纯拒绝（fail-closed）；
     * 非 null=[SftpTofuVerdict.FirstUse]/[SftpTofuVerdict.Mismatch]，调用方包装为
     * [SftpTofuRequiredException] 交 UI 确认流。
     */
    fun pendingVerdict(): SftpTofuVerdict?

    companion object {

        /**
         * 缺省 gate（无 UI 注入时的生产兜底，如 T7 播放路径漏接线的形态）：存指纹一致才
         * 放行；FirstUse/Mismatch 一律拒绝且**不产生**待确认裁决——无 UI 就没有确认框，
         * 连接诚实失败而不是静默信任（fail-closed；AcceptAll 的反面）。
         */
        fun failClosed(): SftpHostKeyGate = object : SftpHostKeyGate {
            override fun accept(cfg: LanServerConfig, fingerprint: String): Boolean =
                SftpTofu.evaluate(cfg.hostKeyFingerprint, fingerprint) == null

            override fun pendingVerdict(): SftpTofuVerdict? = null
        }
    }
}

/**
 * 需 UI 确认的 TOFU 结构化出口（[SftpHostKeyGate] 拒绝+记录形态）：浏览器在连接失败
 * 路径抛出，UI 层捕获后按 [verdict] 弹确认框/强警告框。继承 IOException 是为穿过
 * sshj 的声明面与既有 mapIoErrors 捕获链——本异常必须原样透传（绝不类别化吞掉），
 * 语义=「连接未建立，等用户裁决后重驱」而非网络故障。
 */
class SftpTofuRequiredException(val verdict: SftpTofuVerdict) :
    IOException("主机密钥需确认（TOFU ${verdict.javaClass.simpleName}），连接未建立")

/**
 * SFTP 浏览器（W3 Task 4，sshj 0.37.0；spec §5 SFTP 行 + §3.3 连接所有权口径）：
 *
 * - **连接**：[SSHClient] connect（TCP+版本交换+KEX）→ authPassword → newSFTPClient
 *   （sftp 子系统通道）。KEX 期间的 TOFU 主机密钥裁决走构造注入的 [SftpHostKeyGate]
 *   （见其 KDoc 接线形态；**拒绝 AcceptAll**——缺省 [SftpHostKeyGate.failClosed]，
 *   无存指纹的连接一律失败，静默信任没有代码路径）。
 * - **超时两层**（FtpBrowser/SmbBrowser 同款纪律）：提交级由 [LanIoExecutor] 承担——
 *   list=连接段（connect+auth+sftp 通道）5s + 列表段 10s；openStream=全链 5s 单段。
 *   库内层互补：TCP connect 5s（`setConnectTimeout`）、socket SO_TIMEOUT 10s
 *   （`setTimeout`——空闲停顿语义，不限制播放总时长）；SFTPEngine 的 promise 等待
 *   默认 30s 是最深一层兜底（提交预算先到，正常触不到它——如实披露）。
 * - **列表**：[SFTPClient.ls] → [LanEntry]（sshj RemoteDirectory 已跳过 `.`/`..`
 *   条目——字节码实证，本类不做二次过滤）；行解析无（SFTP 二进制协议，无 FTP/LIST
 *   文本格式长尾，故 domain 无解析器）。SFTP **路径口径 = 服务器根相对全路径（与
 *   SMB/FTP 同型，无前导 `/`）**：list 入参 parentPath、条目
 *   `LanEntry.path=parentPath+"/"+name`（BrowseState.lanEntryAbsolutePath SFTP 行=
 *   原样返回分支）；[LanPaths.requireSafe] 非绝对不变式禁前导斜杠，服务端指令侧由
 *   [toSftpPath] 恒补前导 `/` 并叠 rootPath（初始目录）。
 * - **open(offset)**：[net.schmizz.sshj.sftp.RemoteFile.read] 定位读语义
 *   （`read(fileOffset, buffer, off, len)`——字节码实证：每次调用按入参 fileOffset 下发
 *   SSH_FXP_READ，EOF 回 STATUS/EOF 返 -1、部分到达返部分字节数）——与 [LanReadFn]
 *   的 fileOffset 逐调用携带契约精确同形，RandomAccessFile 语义零适配损耗（弃用
 *   ReadAheadRemoteFileInputStream 的理由：它是顺序流形态，skip 纯逻辑推进后无定位
 *   读能力，见其 KDoc 语义对比披露）；SIZE→[RemoteFile.length]（fstat，失败以
 *   Long.MAX_VALUE 兜底，EOF 由 read -1 承载——FTP SIZE 拒绝同款口径）。
 * - **生命周期 = per-session**（FtpBrowser 同款）：浏览连接按 [browseKey] 缓存于**本
 *   浏览器实例**（页面级，close 全量回收），绝不进程级共享可变 SSHClient；播放**独立
 *   建连**（openStream 每次新 session，随流 cleanup 全量断开），与浏览缓存零耦合。
 *   列表段失败**无条件逐出**（T3 M-1 纪律：失败后的通道状态不可猜，重建成本远低于
 *   错配面）；网络类失败逐出重建重试一次，服务端裁决/预算超时/TOFU 确认流不重试。
 * - **close 全失败路径纪律**（T1 M-1 教训）：connect/auth/通道任一步失败一律全量
 *   [SSHClient.disconnect] 再抛，不留半开连接入缓存。
 * - **凭据**：构造注入 `credentials: (cfg) -> Pair<String,String>?` 提供方
 *   （FtpBrowser/WebDavBrowser 同款；生产接线经 LanRuntime.resolve → ServerStore）。
 *   SFTP 无匿名语义（对话框匿名整行已隐藏）——anonymous=true 的旧配置不特殊对待，
 *   提供方给出凭据 → authPassword(user, pass)；无凭据 → 空口令尝试
 *   authPassword("", "")（个别 NAS 的免密账号可用；服务器要求凭据时 sshj 抛
 *   UserAuthException → AUTH_FAILED 人话）。凭据不进日志/异常（零遥测）。
 *
 * 错误映射（本地 mapIoErrors，WebDavBrowser/FtpBrowser 同型——LanErrors 类型表为
 * SMBJ 专属不复用，T2 ②席指引）：UserAuthException → AUTH_FAILED、SFTPException
 * NO_SUCH_FILE/NO_SUCH_PATH → NOT_FOUND、PERMISSION_DENIED → AUTH_FAILED（对齐
 * SMBJ STATUS_ACCESS_DENIED 先例）、OP_UNSUPPORTED → UNSUPPORTED、**KEX/算法协商
 * 失败（TransportException 消息含 `Unable to reach a settlement`——字节码实证
 * Proposal.firstMatch 的唯一协商失败抛点）→ ALGO_UNSUPPORTED「服务器加密算法不受
 * 支持」**（W3 T4 新类别：设计/计划映射表钉死的人话文案，穷举表+双语同步）、
 * 指纹校验失败（fail-closed 拒绝的 `Could not verify`）→ SERVER_ERROR 人话、
 * ConnectException/UnknownHost → UNREACHABLE、SocketTimeout → TIMEOUT、
 * 预算超时（TIMEOUT_MARKER）→ TIMEOUT、其余 → SERVER_ERROR。
 *
 * 已知取舍（如实披露）：
 * - sshj 对真实服务端的传输面（KEX 长尾/TOFU 全链/offset 读）**真机手动兜底**（设计
 *   D-M2-9：Windows OpenSSH 需 admin 不可用；本 task 裁决不引入 Apache MINA sshd
 *   测试依赖——新测试依赖+slf4j 噪音+环境长尾，与「从简自证」纪律相抵；单测面=
 *   TOFU 状态机全路径+指纹格式交叉验证+错误分类器+路径闸，传输集成面归 §11 真机
 *   验收 M2-9/M2-22。无造假测试）；
 * - 主机密钥算法的已知主机过滤（findExistingAlgorithms）返回空列表=不过滤（本类无
 *   known_hosts 文件面，过滤无意义——sshj 仅用它裁剪 host key 算法提案）；
 * - BouncyCastle 由 sshj SecurityUtils 懒注册（bcprov-jdk18on 与 smbj 既有 1.75
 *   完全同版本，无重复打包）。
 *
 * **执行器注入纪律**（SmbBrowser/FtpBrowser 同款）：`io` 默认参（每实例一池）仅供
 * 测试自包含实例；生产主接线一律显式注入 `io = LanRuntime.ioExecutor`（T7 落地）。
 */
class SftpBrowser(
    private val io: LanIoExecutor = LanIoExecutor(),
    private val credentials: (LanServerConfig) -> Pair<String, String>? = { null },
    private val hostKeyGate: SftpHostKeyGate = SftpHostKeyGate.failClosed(),
) : LanBrowser {

    /** 浏览连接缓存：key=[browseKey]，value=已连接+已认证+sftp 通道就绪的 session。 */
    private val browseConns = ConcurrentHashMap<String, BrowseSession>()

    /** per-key 命令锁：同一服务器的 sftp 通道指令串行化（SFTPClient 非线程安全）。 */
    private val keyLocks = ConcurrentHashMap<String, Any>()

    // ------------------------------------------------------------ LanBrowser

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> {
        LanPaths.requireSafe(path, allowEmpty = true)
        val label = "列目录失败(${cfg.host}:${sftpPort(cfg)} path=$path)"
        // 两段提交（FtpBrowser 同型）：连接段（connect+auth+sftp）5s → 列表段 10s；
        // 网络类失败逐出重建重试一次，服务端裁决/预算超时/TOFU 确认流不重试
        for (attempt in 1..2) {
            val session = try {
                io.submit(LanIoExecutor.CONNECT_TIMEOUT_MS, label) { flag ->
                    flag.check(label)
                    obtainBrowseSession(cfg, flag)
                }
            } catch (e: Exception) {
                if (retryWorthy(e, attempt)) {
                    evict(cfg)
                    continue
                }
                throw mapIoErrors(label) { throw e }
            }
            try {
                return io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    synchronized(lockFor(browseKey(cfg))) {
                        flag.check(label)
                        browseList(session, cfg, path, label, flag)
                    }
                }
            } catch (e: Exception) {
                val isNotFound = (e as? LanIoException)?.category == LanErrorCategory.NOT_FOUND
                if (!isNotFound) evictIfSame(cfg, session)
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
        val label = "打开文件失败(${cfg.host}:${sftpPort(cfg)} path=$path offset=$offset)"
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
        for (session in toClose) {
            session.disconnectQuietly()
        }
        Log.i(TAG, "browse cache closed（播放连接不受影响——独立建连语义 spec §3.3）")
    }

    // ------------------------------------------------------------ 建连与认证

    /**
     * 取浏览缓存 session；miss/陈旧（transport 已停）时新建（connect+auth+sftp 通道）
     * 落缓存。失败路径全量 disconnect（M-1 纪律）；并发首建用 `putIfAbsent` 裁决，败者
     * 自清理刚建的连接、复用 winner（FtpBrowser/SmbBrowser 同款）。
     */
    private fun obtainBrowseSession(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): BrowseSession {
        val key = browseKey(cfg)
        val cached = browseConns[key]
        if (cached != null) {
            if (cached.client.isConnected) return cached
            evict(cfg) // 陈旧（已断链但仍在表）：逐出后新建
        }
        val fresh = newSession(cfg, flag)
        flag.check("browse ${cfg.host}")
        val winner = synchronized(browseConns) {
            browseConns.putIfAbsent(key, fresh)
        }
        if (winner != null) {
            fresh.disconnectQuietly()
            return winner
        }
        return fresh
    }

    /**
     * 全新已认证 session（浏览/播放共用）：两层库内超时 → TOFU verifier（KEX 中回调，
     * 拒绝即记裁决）→ connect → authPassword → sftp 通道。任一失败**全量 disconnect
     * 后**抛（M-1 纪律）；gate 记有待确认裁决时抛 [SftpTofuRequiredException]（结构化
     * 出口，UI 确认后重驱——见 [SftpHostKeyGate] KDoc）。
     */
    private fun newSession(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): BrowseSession {
        val client = SSHClient()
        client.setConnectTimeout(CONNECT_SOCKET_TIMEOUT_MS)
        client.setTimeout(SO_TIMEOUT_MS)
        val callVerdict = AtomicReference<SftpTofuVerdict?>(null)
        client.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean =
                hostKeyGate.acceptWithVerdict(cfg, SftpTofu.fingerprintOf(key)) { v ->
                    callVerdict.set(v)
                }

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                emptyList() // 无 known_hosts 面：不过滤 host key 算法提案（类 KDoc 已知取舍段）
        })
        try {
            client.connect(cfg.host, sftpPort(cfg))
            flag.check("auth ${cfg.host}")
            val cred = credentials(cfg)
            if (cred != null) {
                client.authPassword(cred.first, cred.second)
            } else {
                // SFTP 无匿名语义：无凭据=空口令尝试（免密账号可用；否则 UserAuthException
                // → AUTH_FAILED 人话，见类 KDoc 凭据段）
                client.authPassword("", "")
            }
            flag.check("sftp ${cfg.host}")
            return BrowseSession(client, client.newSFTPClient())
        } catch (e: Throwable) {
            try {
                client.disconnect()
            } catch (ignored: Exception) {
            }
            // 仅使用本次连接专属 TOFU 裁决；若为空不再回落共享 pendingVerdict()，避免并发串台
            callVerdict.get()?.let { throw SftpTofuRequiredException(it) }
            throw e
        }
    }

    // ------------------------------------------------------------ 列表

    private fun browseList(
        session: BrowseSession,
        cfg: LanServerConfig,
        path: String,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): List<LanEntry> {
        val serverPath = toSftpPath(cfg, path)
        flag.check(label)
        val items = try {
            session.sftp.ls(serverPath)
        } catch (e: SFTPException) {
            throw classifySftpException(e, label)
        }
        return items.map { toEntry(it, path) }
    }

    /** SFTP 状态码 → 类别化人话（见类 KDoc 错误映射段）。 */
    private fun classifySftpException(e: SFTPException, label: String): LanIoException = when (e.statusCode) {
        StatusCode.NO_SUCH_FILE, StatusCode.NO_SUCH_PATH ->
            LanIoException("$label：路径不存在（SFTP ${e.statusCode}）", LanErrorCategory.NOT_FOUND, e)
        StatusCode.PERMISSION_DENIED ->
            LanIoException("$label：访问被拒绝（凭据不正确或权限不足）", LanErrorCategory.AUTH_FAILED, e)
        StatusCode.OP_UNSUPPORTED ->
            LanIoException("$label：服务器不支持该操作（SFTP ${e.statusCode}）", LanErrorCategory.UNSUPPORTED, e)
        else ->
            LanIoException("$label：服务器错误（SFTP ${e.statusCode}）", LanErrorCategory.SERVER_ERROR, e)
    }

    /** 目录项 → 条目：path=浏览侧 parentPath 拼名（口径契约见类 KDoc 列表段）。 */
    private fun toEntry(info: RemoteResourceInfo, parentPath: String): LanEntry = LanEntry(
        name = info.name,
        path = if (parentPath.isEmpty()) info.name else "$parentPath/${info.name}",
        isDir = info.isDirectory,
        size = info.attributes.size.coerceAtLeast(0), // 负值归 0（对齐 T3 SIZE>=0 护栏）
        mtimeMs = info.attributes.mtime * 1000L, // SFTP mtime=秒粒度
    )

    // ------------------------------------------------------------ 播放（独立建连 + 定位读）

    private fun openStreamInternal(
        cfg: LanServerConfig,
        path: String,
        offset: Long,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): LanInputStream {
        // 播放独立 session：其连接只服务本流，cleanup 全量断开（浏览缓存零影响）
        val session = newSession(cfg, flag)
        try {
            flag.check(label)
            val file = session.sftp.open(toSftpPath(cfg, path))
            // length（fstat 字节语义）：失败 → Long.MAX_VALUE 兜底，EOF 由 read -1 承载
            val length = try {
                file.length()
            } catch (ignored: IOException) {
                Long.MAX_VALUE
            }
            flag.check(label)
            val stream = LanInputStream(
                // 定位读：fileOffset 逐调用携带（LanInputStream skip 纯逻辑推进后随读
                // 下发——RandomAccessFile 语义同形，见类 KDoc open(offset) 段）；EOF=read
                // 返 -1，流内 <=0 同化（LanInputStream KDoc 约定）；读中异常由流内
                // LanErrors.toIo 统一映射（protocolLabel="SFTP"）
                readFn = { buffer, fileOffset, bufferOffset, readLength ->
                    file.read(fileOffset, buffer, bufferOffset, readLength)
                },
                cleanup = {
                    try {
                        file.close()
                    } catch (ignored: Exception) {
                    }
                    try {
                        session.sftp.close()
                    } catch (ignored: Exception) {
                    }
                    session.disconnectQuietly()
                },
                length = length,
                ownerTag = "play:${cfg.id}",
                protocolLabel = LanProtocol.SFTP.name,
                startOffset = offset,
            )
            // 终检+发布（L126 收留产物协议，FTP/WebDAV 同款）：两条序皆无泄漏
            return try {
                flag.publish(stream, label)
            } catch (e: Throwable) {
                stream.close()
                throw e
            }
        } catch (e: Throwable) {
            // 建链/认证/通道/打开任一步失败（含孤儿取消）：整 session 回收防泄漏
            session.disconnectQuietly()
            throw e
        }
    }

    // ------------------------------------------------------------ 重试与逐出

    /**
     * 重试裁决（类 KDoc 重试差异段）：服务端裁决（[LanIoException]）、预算超时
     * （TIMEOUT_MARKER）、**TOFU 确认流**（[SftpTofuRequiredException]——裁决未变，
     * 重试必然同因复失败且白烧一次 KEX）不重试；其余网络类失败视为缓存连接陈旧/
     * 瞬时故障，attempt=1 时逐出重建重试一次。
     */
    internal fun retryWorthy(e: Exception, attempt: Int): Boolean =
        attempt == 1 && e !is LanIoException && e !is SftpTofuRequiredException &&
            e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) != true

    private fun evictIfSame(cfg: LanServerConfig, expected: BrowseSession) {
        val key = browseKey(cfg)
        val removed = synchronized(browseConns) {
            if (browseConns[key] === expected) browseConns.remove(key) else null
        } ?: return
        removed.disconnectQuietly()
        Log.d(TAG, "browse conn evicted (stale) host=${cfg.host}")
    }

    private fun evict(cfg: LanServerConfig) {
        val removed = synchronized(browseConns) { browseConns.remove(browseKey(cfg)) }
        if (removed == null) {
            Log.d(TAG, "evict skipped (absent) host=${cfg.host}") // 无缓存可逐：如实记录
            return
        }
        removed.disconnectQuietly()
        Log.d(TAG, "browse conn evicted (stale) host=${cfg.host}")
    }

    // ------------------------------------------------------------ 映射与工具

    private inline fun <T> mapIoErrors(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: LanIoException) {
            throw e // 已类别化，原样透传
        } catch (e: SftpTofuRequiredException) {
            throw e // TOFU 确认流：结构化出口禁吞（UI 层按 verdict 弹框后重驱）
        } catch (e: Exception) {
            throw errorOf(e, label)
        }

    /**
     * 异常 → 类别化 [LanIoException]（纯函数形态独立成 [errorOf] 供单测直击——无 in-JVM
     * 假服务端时分类器是本类可测面，见类 KDoc 已知取舍段）。分支序即捕获优先级：
     * 已类别化透传 → SFTP 状态码 → 认证 → SSH 层（KEX settlement/指纹拒绝）→ 网络类 →
     * 兜底（[SftpTofuRequiredException] 的透传在 [mapIoErrors] 前置分支，不入本表——
     * 它是「等用户裁决」的结构化出口，不是可类别化的失败）。
     */
    internal fun errorOf(e: Throwable, label: String): LanIoException = when (e) {
        is LanIoException -> e // 已类别化，原样透传（单点不变式）
        is SFTPException -> classifySftpException(e, label)
        is UserAuthException ->
            LanIoException("$label：用户名或密码错误（认证被拒绝）", LanErrorCategory.AUTH_FAILED, e)
        is SSHException -> when {
            // KEX/cipher/MAC/compression 无交集（字节码实证 Proposal.firstMatch 唯一
            // 抛点，消息形态 "Unable to reach a settlement of <类目>: <client> and <server>"）
            e.message?.contains(KEX_SETTLEMENT_MARKER) == true -> LanIoException(
                "$label：服务器加密算法不受支持（KEX 协商失败：${e.message}）",
                LanErrorCategory.ALGO_UNSUPPORTED,
                e,
            )
            // fail-closed 拒绝后的 sshj 原生失败（verifier 全拒 → HOST_KEY_NOT_VERIFIABLE）
            e.message?.contains(HOST_KEY_VERIFY_MARKER) == true -> LanIoException(
                "$label：主机密钥校验未通过，连接被拒绝",
                LanErrorCategory.SERVER_ERROR,
                e,
            )
            else -> LanIoException(
                e.message?.takeIf { it.isNotBlank() } ?: "$label：SSH 连接失败（${e.javaClass.simpleName}）",
                LanErrorCategory.SERVER_ERROR,
                e,
            )
        }
        is SocketTimeoutException ->
            LanIoException("$label：网络超时（服务器无响应）", LanErrorCategory.TIMEOUT, e)
        is ConnectException ->
            LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
        is UnknownHostException ->
            LanIoException("$label：无法解析主机名（检查主机地址）", LanErrorCategory.UNREACHABLE, e)
        is IOException -> {
            // 含 LanIoExecutor.submit 预算超时（TIMEOUT_MARKER 防漂移契约）→ TIMEOUT；
            // 其余（连接中断等）SERVER_ERROR，保留原消息可诊断
            val isBudgetTimeout = e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) == true
            LanIoException(
                e.message?.takeIf { it.isNotBlank() } ?: "$label：网络操作失败（${e.javaClass.simpleName}）",
                if (isBudgetTimeout) LanErrorCategory.TIMEOUT else LanErrorCategory.SERVER_ERROR,
                e,
            )
        }
        else ->
            LanIoException("$label：操作失败（${e.javaClass.simpleName}）", LanErrorCategory.SERVER_ERROR, e)
    }

    /**
     * 浏览侧路径 → 服务器根绝对路径：rootPath（初始目录）+ path 叠加，恒带前导 `/`
     * （SSH_FXP_OPENDIR/OPEN 服务器指令口径；条目 path 组合用浏览侧 parentPath，不叠
     * rootPath——与 FtpBrowser.toFtpPath 同型分工）。
     */
    private fun toSftpPath(cfg: LanServerConfig, path: String): String {
        val full = listOf(cfg.rootPath, path)
            .flatMap { it.split('/') }
            .filter { it.isNotEmpty() }
            .joinToString("/")
        return "/" + full
    }

    /** 缓存键：host:port/rootPath（页面级会话内复用，见类 KDoc 生命周期段）。 */
    private fun browseKey(cfg: LanServerConfig): String =
        "${cfg.host}:${sftpPort(cfg)}/${cfg.rootPath}"

    private fun lockFor(key: String): Any = keyLocks.getOrPut(key) { Any() }

    /** SFTP 默认 22；配置 port 越界 [1, 65535]（含未填 0）时兜底。 */
    private fun sftpPort(cfg: LanServerConfig): Int =
        if (cfg.port in 1..65535) cfg.port else DEFAULT_SFTP_PORT

    /** 浏览/播放共用的连接组：SSHClient（传输+连接）+ 其 sftp 子系统通道。 */
    private class BrowseSession(val client: SSHClient, val sftp: SFTPClient) {
        /** 全量断开（通道随 transport 关闭）：陈旧连接关闭失败无碍，TCP 自愈。 */
        fun disconnectQuietly() {
            try {
                client.disconnect()
            } catch (ignored: Exception) {
            }
        }
    }

    private companion object {
        const val TAG = "SftpBrowser"
        const val DEFAULT_SFTP_PORT = 22

        /** TCP connect 库内层（与提交级 CONNECT_TIMEOUT_MS 同值互补）。 */
        const val CONNECT_SOCKET_TIMEOUT_MS = 5_000

        /** socket SO_TIMEOUT（空闲停顿语义；SFTP promise 等待的传输层兜底，10s）。 */
        const val SO_TIMEOUT_MS = 10_000

        /**
         * KEX/算法协商失败消息标记（字节码实证：sshj 0.37.0 Proposal.firstMatch 对
         * KEX/host key/cipher/MAC/compression 五类目无交集时唯一抛点，消息形态
         * `"Unable to reach a settlement of <类目>: <client> and <server>"`）。
         * 防漂移契约：改 sshj 版本必须 javap 复核此常量（升级入验证清单）。
         */
        const val KEX_SETTLEMENT_MARKER = "Unable to reach a settlement"

        /**
         * 主机密钥校验失败消息标记（字节码实证：KeyExchanger 在全部 verifier 拒绝后
         * 抛 `TransportException(HOST_KEY_NOT_VERIFIABLE, "Could not verify ...")`；
         * 本类的 TOFU 确认流在 prior 层拦截，此标记只服务 fail-closed 缺省 gate 的
         * 人话兜底）。防漂移契约同上。
         */
        const val HOST_KEY_VERIFY_MARKER = "Could not verify"
    }
}

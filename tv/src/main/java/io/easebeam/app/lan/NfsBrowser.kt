package io.easebeam.app.lan

import android.util.Log
import com.emc.ecs.nfsclient.mount.MountException
import com.emc.ecs.nfsclient.mount.MountStatus
import com.emc.ecs.nfsclient.nfs.NfsDirectoryPlusEntry
import com.emc.ecs.nfsclient.nfs.NfsException
import com.emc.ecs.nfsclient.nfs.NfsGetAttributes
import com.emc.ecs.nfsclient.nfs.NfsStatus
import com.emc.ecs.nfsclient.nfs.NfsType
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import com.emc.ecs.nfsclient.rpc.RpcException
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * NFS v3 浏览器（W3 Task 5，EMC nfs-client 1.0.3；spec §5 NFS 行 + §3.3 连接所有权口径，
 * NFS v3 兼容路径）：
 *
 * - **连接**：[Nfs3] 构造器即 mount（字节码实证：`prepareRootFhAndNfsPort()` =
 *   Portmapper 查询（程序号 100005）解析 mountd/NFS 端口 → MOUNT RPC（MOUNTRequest →
 *   lookupRootHandle 取根句柄）；**无 NFS null call**——`nullCall()` 是 public 方法但
 *   构造器不调用）；cfg.share=NFS export 路径（AddServerDialog NFS 的 shareField
 *   → share 映射），空 share 按根导出 `"/"` mount，非空恒补前导 `/`。
 *   **Nfs3 无 port 参数**（T5 fix r1 勘误，①席字节码实锤：构造器尾 int 是
 *   **maxRetry 重试上限**（"maxRetry must be positive." 校验赋 `_maximumRetries`），
 *   非 port——T1 spike A3.2「port 参数只是 hint」系误读，勘误已回写 spike-w3.md）；
 *   **连接端口恒由 portmapper 解析，cfg.port 对连接零效果**——本类不读 cfg.port
 *   （对话框侧保留端口字段预填 2049 作记录/备忘，见 AddServerDialog KDoc）。
 *   库内重试裁决：maxRetry 恒传 **1**（保守值——浏览器层已有「逐出重建重试一次」
 *   纪律，库内再叠多重试会放大网络类失败的挂死面；maxRetry=1 时库内行为=失败后至多
 *   一轮重试+privileged port 降级尝试，与 T1 spike 设备面观测的「自动重试一次」一致；
 *   mountd/portmapper 阶段的重试各有独立界，不受本参数影响）。
 * - **NetMgr 生命周期纪律（T1 spike A3.1 强制输入，本类裁决并披露）**：nfs-client 的
 *   `NetMgr.getInstance()` 是**进程级全局单例**（netty worker 池承载，通道按
 *   host:port 地址缓存共享）；库无 per-session 释放 API（[Nfs3] 无 close/unmount，
 *   `Connection.close` 为 protected 且通道归 NetMgr 地址表）；`NetMgr.shutdown()`
 *   是**进程级核按钮**——shutdown 后 worker 池永久死亡，后续一切 connect 报
 *   RejectedExecutionException（表现为“快速失败”假象，T1 设备面实测教训）。
 *   **裁决：产品代码全路径零调用 shutdown**——非 per-session（每 session shutdown 即
 *   核按钮）、非浏览器 close（多服务器并存时另一服务器的通道同池），亦无进程退出
 *   显式释放（Android 无可靠进程退出钩子，`Application.onTerminate` 真机不回调）；
 *   netty worker 池（数线程量级）随进程存续，与 [LanIoExecutor]「close 不 shutdown
 *   池」先例同型，进程死亡即全量回收。多服务器并存语义：通道按地址隔离共享，本类
 *   close 只弃缓存引用绝不动 NetMgr 通道；“播放独立建连”（spec §3.3）在 NFS 域如实
 *   退化为**独立 mount 实例**（新 [Nfs3] 每流一次，文件句柄/读位互不可见），底层
 *   netty 通道复用由库架构决定（通道本身无会话态，复用无隔离破坏面）。
 * - **生命周期 = per-session（对齐 T3/T4，库允许的最大对齐面）**：浏览 mount 按
 *   [browseKey] 缓存于**本浏览器实例**（页面级，close 全量弃引用回收），绝不进程级
 *   共享可变 client；播放**独立 mount**（openStream 每次新 [Nfs3]，随流弃置）。
 *   与 T3/T4 的差异（如实披露）：FTP/SFTP 的「全量 disconnect」在 NFS 域无对应物
 *   （库无 per-session 公共卸载 API——[Nfs3] 无 close/unmount 方法；UMNT RPC 技术上
 *   可经 public 面（[com.emc.ecs.nfsclient.mount.UnmountRequest] + `NetMgr.sendAndWait`/
 *   `Portmapper.queryPortFromPortMap`）组装，但那是对库内部 mountd 会话管线的自建
 *   复刻（自行管理 mountd 连接生命周期/应答解析），超出浏览器层职责——本类裁决不
 *   做，服务端 mountd 表项残留对只读浏览无害（mountd 表项不持文件句柄，NFSv3 READ
 *   无状态）。释放面=引用弃置（GC 承载）+ NetMgr 地址通道自然复用。缓存陈旧检测无
 *   本地 isConnected 旗标可查——首条 RPC 失败（RpcException 断链）→ 逐出重建重试
 *   一次兜底（同 T3「缓存命中可陈旧」口径，本地旗标判定只是优化不是正确性前提）。
 * - **超时（提交级档位裁决，与三协议 5s/10s/5s 偏差披露；T5 fix r1 论证修正）**：
 *   库内 netty CONNECT_TIMEOUT 硬编码 10s（Connection.java:63 sipush 10000 实证，
 *   无对外旋钮），mount 链路按需串行建连（portmapper(:111)→mountd→nfs，各 ≤10s，
 *   库内失败重试每轮再叠 ~1s sleep + 可能的 privileged port 降级重试——多连接叠加
 *   形态的库内自然完成时间可达 ~83s（①席算术 2×10+3×11+3×11 在案），**任何有限
 *   预算都不可能全覆盖**。故 35s 的准确定位=**主形态覆盖+其余形态兜底预算**：
 *   主形态=不可达主机（T1 spike A2 实测 10-20s，portmapper 阶段 1-2 次建连超时）——
 *   35s 覆盖其库内自然完成，失败由库自报→[errorOf] 精确映射 UNREACHABLE；其余深链
 *   慢形态（mountd/nfs 逐跳超时叠加）超预算即孤儿化+TIMEOUT 人话（诚实降级，不无限
 *   挂死）——与「预算只做最后兜底防无限挂死」的提交级预算本职一致。沿用 5s 会在
 *   主形态上先于库内超时孤儿化——把库自己能报的 UNREACHABLE 错误地变成预算
 *   TIMEOUT。list=连接段（mount+根 LOOKUP）35s + 列表段（readdirplus 纯 RPC 往返）
 *   10s（对齐 [LanIoExecutor.LIST_TIMEOUT_MS]）；openStream=全链（mount 在路径上）
 *   35s。
 * - **列表**：READDIRPLUS 直驱（[Nfs3File.readdirplus] 分页循环，镜像库内
 *   NfsFileBase.list() 的 cookie/cookieverf 分页模式字节码实证）——**不走
 *   `listFiles()`**（字节码实证=list()+每子项构造 Nfs3File 逐个 LOOKUP，O(2n) 次
 *   RPC；READDIRPLUS 单轮回即带 POST 属性，条目名+类型+大小+mtime 一次取齐）。
 *   `.`/`..` 过滤对齐库内 list() 语义；分页轮数护栏（服务端 eof 永假/零进展死循环
 *   防护，提交级 10s 预算之上的第二道护栏）。NFS **路径口径 = export 相对路径
 *   （无前导 `/`，SMB/FTP/SFTP 同型）**：list 入参 parentPath、条目
 *   `LanEntry.path=parentPath+"/"+name`（BrowseState.lanEntryAbsolutePath NFS 行=
 *   原样返回分支）；[LanPaths.requireSafe] 非绝对不变式禁前导斜杠，服务端指令侧由
 *   [toNfsPath] 恒补前导 `/`。cfg.rootPath 对 NFS 恒空（初始目录语义由 export 即
 *   cfg.share 承载），无 rootPath 叠加面。
 * - **open(offset)**：[com.emc.ecs.nfsclient.nfs.io.NfsFileBase.read] 定位读语义
 *   （NFSv3 READ 无状态 RPC+文件句柄，天然随机读）。**T1 spike A3.3 教训（防后人
 *   误用，T5 fix r1 勘误后正确口径）：`read(offset, size, bytes, position)` 的第 4
 *   参是「写入 buffer 的偏移」而非 bufferSize——传 32768 即 AIOOBE（spike 实测）；
 *   本类**恒透传 [LanReadFn] 调用方的 bufferOffset**（契约=数据写入 buffer 的
 *   bufferOffset 起，五浏览器统一遵守；写死 0 会把数据错写到缓冲区头部，当
 *   bufferOffset>0 时产生静默数据错位）**。readLength 以
 *   [MAX_READ_CHUNK] 封顶（防超 maxread 的巨型 RPC；值依据=T1 spike A3.3 AIOOBE
 *   样本隐含 32KB 缓冲已设备面实证+主流 NAS rsize 档位保守封顶；NFS3 服务端本就
 *   允许少给——
 *   返回 bytesRead 即实读数，RFC 1813 READ 返 0 字节=EOF，与 [LanInputStream]
 *   `<=0 同化 EOF` 约定精确同形）。SIZE→[Nfs3File.getAttributes]（GETATTR 显式调用；
 *   **不用 [Nfs3File.length]**——字节码实证其吞 IOException 归 0，瞬时错误会产出
 *   length=0 的流→首读即假 EOF；显式 getattr 失败以 Long.MAX_VALUE 兜底，EOF 由
 *   read 0 承载——FTP SIZE 拒绝同款口径）。读中异常由流内 [LanErrors.toIo] 统一
 *   映射（protocolLabel="NFS"，本类自身的操作映射走本地 mapIoErrors——LanErrors
 *   类型表为 SMBJ 专属，非 SMB 不复用，T2 ②席指引）。
 * - **close 全失败路径纪律（T1 M-1 教训）**：mount 中途失败不留半开 mount 入缓存
 *   （[Nfs3] 构造失败即无实例可留，引用面天然闭合）；列表段失败**无条件逐出**
 *   （T3 M-1 同款：失败后的通道状态不可猜，重建成本远低于错配面）。
 * - **凭据（NFS 保留匿名整行=免凭据访问 export，spec §4.4 R2 P3-3②）**：NFSv3
 *   AUTH_SYS 无口令语义——访问控制实为服务端 export ACL + uid 映射裁决，anonymous
 *   开关是「免凭据访问」的表单声明而非客户端动作。uid/gid 裁决（纯函数
 *   [nfsUidGid] 供单测）：anonymous=true → 65534（nobody/nogroup 惯例无特权身份）；
 *   anonymous=false 且凭据提供方 username 为正整数（1..65535）→ uid=该值、gid=uid
 *   （受限导出的 uid 逃逸口——如群晖默认 admin uid=1024；无独立 gid 输入面，gid
 *   跟随）；其余 → 1000（主流首用户 uid，T1 spike 实测值）。密码字段对 NFS 无语义，
 *   忽略；组列表恒空集（附加组映射长尾披露）。凭据不进日志/异常（零遥测）。
 *
 * 错误映射（本地 mapIoErrors + [errorOf] 纯分类器，WebDavBrowser/FtpBrowser/SftpBrowser
 * 同型）：**mount 特权端口拒 MNT3ERR_ACCES(13) → [LanErrorCategory.NFS_EXPORT_INSECURE]
 * 「服务端导出需启用 insecure（NAS 管理员设置）」**（W3 T5 新类别，T1 spike 实测形态
 * state 13/3ms——kernel nfsd 对无 insecure 导出项的服务端强制行为；计划 Task 7 映射表
 * 行。spike A4 已披露 ACCES 亦覆盖 host-ACL 拒绝形态，文案按计划钉死的主形态呈现）；
 * mount MNT3ERR_NOENT → NOT_FOUND（export 不存在）、MNT3ERR_PERM → AUTH_FAILED（export
 * ACL 拒主机）、其余 mount 失败 → SERVER_ERROR；NfsException：NFS3ERR_NOENT → NOT_FOUND、
 * NFS3ERR_ACCES → AUTH_FAILED（对齐 T4 PERMISSION_DENIED 先例——修复手段在服务端权限/
 * uid 映射而非密码，但「访问被拒绝」的人话归类同族）、**NFS3ERR_IO 且消息含连接建立
 * 失败标记 → UNREACHABLE**（RpcWrapper 字节码实证：把 RpcException 包为
 * NfsException(NFS3ERR_IO, "network error, server: %s, RPC error: %s")——标记穿透
 * 内层消息）、其余 → SERVER_ERROR；**mount 路径不可达=普通 IOException**（T1 spike
 * A2 实测样本 `java.io.IOException: rpc error, server: ..., RPC error: waiting for
 * connection to be established, but failed /...`——Portmapper 字节码实证其把
 * Connection 的 RpcException 重包为普通 IOException，非 RpcException 类型）→ 消息含
 * 连接建立失败标记 → UNREACHABLE、SocketTimeout → TIMEOUT、预算超时（TIMEOUT_MARKER）
 * → TIMEOUT、其余 → SERVER_ERROR。重试差异（T3/T4 同型）：浏览缓存陈旧（会话断链
 * NfsException(NFS3ERR_IO) 等——原始异常在 mapIoErrors 分类前先经重试裁决，不因最终
 * 类别是 SERVER_ERROR 而失去重试机会）逐出重建**重试一次**；服务端裁决
 * （[LanIoException]）、预算超时不重试。
 *
 * 已知取舍（如实披露）：readdirplus 属性缺失（isLoaded=false，RFC 上 READDIRPLUS 恒带
 * POST 属性，防御分支）→ 条目保留、按文件呈现（size/mtime=0）——名字是导航身份，
 * 不静默隐藏条目；符号链接按 NFS_LNK 类型=文件呈现（不跟随，打开失败诚实报错——
 * 与 FTP LIST `l` 行「按文件」口径同型）；**传输面（真实 NFS 服务端 mount/列表/offset
 * 读）= T1 spike 已证协议面 + §11 真机 NAS 手动验收兜底（M2-10），in-JVM 假服务端
 * 不做**——轻量 JVM 内嵌 NFS 服务端不存在（既有 Java NFS server 项目均已死/非内嵌
 * 形态；WSL2 nfsd 是真服务但非 JVM 内嵌=不稳定基建，spike 已证其结论由协议面证据
 * 承载，产品传输面诚实归真机）。无造假测试。
 *
 * **执行器注入纪律**（[SmbBrowser]/[FtpBrowser]/[SftpBrowser] 同款）：`io` 默认参
 * （每实例一池）仅供测试自包含实例；生产主接线一律显式注入 `io = LanRuntime.ioExecutor`
 * （T7 browserFor 落地）。
 */
class NfsBrowser(
    private val io: LanIoExecutor = LanIoExecutor(),
    private val credentials: (LanServerConfig) -> Pair<String, String>? = { null },
    /**
     * mount 工厂缝（T5 fix r1 M-2 可测面）：生产缺省=库构造器直连（构造即 mount）；
     * 单测注入记录型工厂钉死构造参数面（maxRetry=1/export 归一——Nfs3 构造器有网络
     * 行为，JVM 单测不可直建，经本缝捕获参数即掷探针异常断言）。生产接线零感知。
     */
    internal val mountFactory: (server: String, export: String, credential: CredentialUnix, maxRetry: Int) -> Nfs3 =
        { server, export, credential, maxRetry -> Nfs3(server, export, credential, maxRetry) },
) : LanBrowser {

    /** 浏览 mount 缓存：key=[browseKey]，value=已 mount 的 [Nfs3] 实例。 */
    private val browseConns = ConcurrentHashMap<String, Nfs3>()

    /** per-key 命令锁：同一服务器（同 mount）的 readdirplus 分页循环串行化。 */
    private val keyLocks = ConcurrentHashMap<String, Any>()

    // ------------------------------------------------------------ LanBrowser

    override fun list(cfg: LanServerConfig, path: String): List<LanEntry> {
        LanPaths.requireSafe(path, allowEmpty = true)
        // label 无端口（T5 fix r1 C-2：cfg.port 对连接零效果——连接端口恒 portmapper
        // 解析，label 带 port 是死配置的伪信息）
        val label = "列目录失败(${cfg.host} path=$path)"
        // 两段提交：连接段（mount+根 LOOKUP）35s → 列表段 10s（类 KDoc 超时段裁决）；
        // 网络类失败逐出重建重试一次，服务端裁决/预算超时不重试（类 KDoc 重试差异段）
        for (attempt in 1..2) {
            // —— 连接段（35s）——
            val nfs = try {
                io.submit(MOUNT_TIMEOUT_MS, label) { flag ->
                    flag.check(label)
                    obtainBrowseMount(cfg, flag)
                }
            } catch (e: Exception) {
                if (retryWorthy(e, attempt)) {
                    evict(cfg)
                    continue
                }
                throw mapIoErrors(label) { throw e }
            }
            // —— 列表段（10s）：同 mount 的 readdirplus 分页经 per-key 锁串行化 ——
            try {
                return io.submit(LanIoExecutor.LIST_TIMEOUT_MS, label) { flag ->
                    synchronized(lockFor(browseKey(cfg))) {
                        flag.check(label)
                        browseList(nfs, path, label, flag)
                    }
                }
            } catch (e: Exception) {
                val isNotFound = (e as? LanIoException)?.category == LanErrorCategory.NOT_FOUND
                if (!isNotFound) evictIfSame(cfg, nfs)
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
        val label = "打开文件失败(${cfg.host} path=$path offset=$offset)" // 无端口（C-2，同 list）
        return mapIoErrors(label) {
            // 全链 35s 单段（mount 在播放路径上——类 KDoc 超时段裁决）
            io.submit(MOUNT_TIMEOUT_MS, label) { flag ->
                flag.check(label)
                openStreamInternal(cfg, path, offset, label, flag)
            }
        }
    }

    override fun close() {
        synchronized(browseConns) {
            // NFS 无 close/unmount API（类 KDoc NetMgr 纪律段）：弃引用即回收（GC 面）；
            // 绝不调 NetMgr.shutdown（进程级核按钮）/dropConnection（按地址拆通道会
            // 波及播放路径复用的同地址通道）
            browseConns.clear()
        }
        Log.i(TAG, "browse cache closed（播放 mount 不受影响——独立 mount 语义 spec §3.3）")
    }

    // ------------------------------------------------------------ mount 缓存

    /**
     * 取浏览缓存 mount；miss 时新建（[Nfs3] 构造即 mount）落缓存。无本地 isConnected
     * 旗标——陈旧（断链）由首条 RPC 失败暴露，逐出重建重试一次兜底（类 KDoc 生命周期
     * 段）；并发首建用 `putIfAbsent` 裁决，败者弃引用复用 winner（引用面无资源可清，
     * T3/T4 的败者 disconnect 在此无对应物——披露）。
     */
    private fun obtainBrowseMount(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): Nfs3 {
        val key = browseKey(cfg)
        browseConns[key]?.let { return it }
        val fresh = newMount(cfg, flag)
        flag.check("browse ${cfg.host}")
        return synchronized(browseConns) {
            browseConns.putIfAbsent(key, fresh) ?: fresh
        }
    }

    /**
     * 全新 mount（浏览/播放共用）：[Nfs3] 构造器即 mount（Portmapper 查询 → MOUNT RPC，
     * 无 NFS null call——字节码实证见类 KDoc 连接段）。**尾 int=maxRetry 恒 1**（T5
     * fix r1 C-2：该参非 port——端口恒 portmapper 解析；保守值防库内 2049 轮重试
     * 环烧穿提交预算楔死执行池，见类 KDoc 连接段裁决）。失败原样抛
     * （[MountException]/[RpcException]/IOException）交上层 mapIoErrors 分类；构造
     * 失败无实例可留（引用面天然闭合，M-1 纪律）。
     */
    private fun newMount(cfg: LanServerConfig, flag: LanIoExecutor.CancelFlag): Nfs3 {
        flag.check("mount ${cfg.host}")
        val (uid, gid) = nfsUidGid(cfg.anonymous, credentials(cfg)?.first)
        return mountFactory(cfg.host, exportOf(cfg), CredentialUnix(uid, gid, null), MAX_RETRY)
    }

    // ------------------------------------------------------------ 列表（READDIRPLUS 直驱）

    /**
     * 单次列表：READDIRPLUS 分页循环（镜像库内 list() 的 cookie/cookieverf 模式，
     * 类 KDoc 列表段）；`..`/`.` 过滤对齐库内语义；错误原样抛（NfsException 由
     * 调用方 mapIoErrors 分类）。
     */
    private fun browseList(
        nfs: Nfs3,
        path: String,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): List<LanEntry> {
        flag.check(label)
        val dir: Nfs3File = nfs.newFile(toNfsPath(path))
        var eof = false
        var cookie = 0L
        var cookieverf = 0L
        val sink = ArrayList<NfsDirectoryPlusEntry>(32)
        var rounds = 0
        while (!eof) {
            flag.check(label)
            val resp = dir.readdirplus(cookie, cookieverf, DIR_COUNT_BYTES, DIR_MAX_COUNT, sink)
            eof = resp.isEof()
            cookie = resp.cookie
            cookieverf = resp.cookieverf
            // 护栏（提交级 10s 预算之上的第二道）：服务端 eof 永假或零进展死循环防护
            if (++rounds > MAX_READDIR_ROUNDS) {
                throw LanIoException("$label：目录枚举异常终止（分页护栏触发）", LanErrorCategory.SERVER_ERROR)
            }
            if (sink.size > MAX_DIR_ENTRIES) {
                throw LanIoException(
                    "$label：目录条目过多（超过 $MAX_DIR_ENTRIES 项），已中止列举",
                    LanErrorCategory.SERVER_ERROR,
                )
            }
        }
        return sink.mapNotNull { entry ->
            val name = entry.fileName
            if (name == "." || name == "..") return@mapNotNull null // 库内 list() 同款过滤
            toEntry(name, entry.attributes, path)
        }
    }

    /** 目录项 → 条目：path=浏览侧 parentPath 拼名（口径契约见类 KDoc 列表段）。 */
    private fun toEntry(name: String, attrs: NfsGetAttributes, parentPath: String): LanEntry {
        // 属性缺失防御（RFC 上 READDIRPLUS 恒带 POST 属性——防御分支，披露见类 KDoc）：
        // 条目保留按文件呈现（名字是导航身份，不静默隐藏）
        val loaded = attrs.isLoaded
        return LanEntry(
            name = name,
            path = if (parentPath.isEmpty()) name else "$parentPath/$name",
            isDir = loaded && attrs.type == NfsType.NFS_DIR,
            size = if (loaded) attrs.size.coerceAtLeast(0) else 0L, // 负值归 0（对齐 T3/T4 SIZE>=0 护栏）
            mtimeMs = if (loaded) attrs.mtime?.timeInMillis ?: 0L else 0L, // 秒/毫秒粒度由 NfsTime 承载
        )
    }

    // ------------------------------------------------------------ 播放（独立 mount + 定位读）

    private fun openStreamInternal(
        cfg: LanServerConfig,
        path: String,
        offset: Long,
        label: String,
        flag: LanIoExecutor.CancelFlag,
    ): LanInputStream {
        // 播放独立 mount：其状态只服务本流（浏览缓存零影响；底层 netty 地址通道由
        // NetMgr 承载复用——类 KDoc NetMgr 纪律段）。失败路径无 disconnect 面：
        // mount/LOOKUP/getattr 任一步失败（含孤儿取消）时本 mount 引用随作用域弃置
        // 即 GC 回收（M-1 纪律的 NFS 域等价形态——无半开对象可入任何缓存）
        val nfs = newMount(cfg, flag)
        flag.check(label)
        val file: Nfs3File = nfs.newFile(toNfsPath(path))
        // SIZE（GETATTR 显式调用，不用 length()——其吞错归 0，类 KDoc open(offset) 段）：
        // 失败 → Long.MAX_VALUE 兜底，EOF 由 read 0 承载（FTP SIZE 拒绝同款口径）
        val length = try {
            val attrs = file.attributes
            if (attrs.isLoaded) attrs.size.coerceAtLeast(0) else Long.MAX_VALUE
        } catch (ignored: IOException) {
            Long.MAX_VALUE
        }
        flag.check(label)
        val stream = LanInputStream(
            // 定位读：fileOffset 逐调用携带（NFSv3 READ 无状态，天然随机读——
            // LanInputStream skip 纯逻辑推进后随读下发）；**第 4 参=写入 buffer 的
            // 偏移，非 bufferSize（T1 spike A3.3 教训，传 32768 即 AIOOBE——防后人
            // 误用）——恒透传调用方 bufferOffset（LanReadFn 契约=写入 buffer 的
            // bufferOffset 起；写死 0 在 bufferOffset>0 时静默数据错位，T5 fix r1
            // C-1 勘误）**；readLength 封顶 [MAX_READ_CHUNK]（防超 maxread 巨型 RPC，
            // 服务端本就允许少给）；EOF=read 返 0，流内 <=0 同化（LanInputStream
            // 约定）；读中异常由流内 LanErrors.toIo 统一映射（protocolLabel="NFS"）
            readFn = { buffer, fileOffset, bufferOffset, readLength ->
                file.read(fileOffset, minOf(readLength, MAX_READ_CHUNK), buffer, bufferOffset).bytesRead
            },
            // NFSv3 READ 无服务端会话态（无状态 RPC+句柄）——无句柄/会话可关；
            // netty 地址通道由 NetMgr 进程级承载（绝不逐流拆除，会波及同地址其他
            // mount），Nfs3 引用随本流闭包生命周期自然弃置（类 KDoc NetMgr 纪律段）
            cleanup = {},
            length = length,
            ownerTag = "play:${cfg.id}",
            protocolLabel = LanProtocol.NFS.name,
            startOffset = offset,
        )
        // 终检+发布（L126 收留产物协议，FTP/SFTP 同款）：两条序皆无泄漏
        return try {
            flag.publish(stream, label)
        } catch (e: Throwable) {
            stream.close()
            throw e
        }
    }

    // ------------------------------------------------------------ 重试与逐出

    /**
     * 重试裁决（类 KDoc 重试差异段）：服务端裁决（[LanIoException]）与预算超时
     * （TIMEOUT_MARKER，预算已烧满）不重试；其余网络类失败（含断链 RpcException——
     * 缓存 mount 陈旧的主要形态）视为缓存陈旧/瞬时故障，attempt=1 时逐出重建重试一次。
     * internal=单测直击面（SftpBrowser 同款）。
     */
    internal fun retryWorthy(e: Exception, attempt: Int): Boolean =
        attempt == 1 && e !is LanIoException &&
            e.message?.contains(LanIoExecutor.TIMEOUT_MARKER) != true

    private fun evictIfSame(cfg: LanServerConfig, expected: Nfs3) {
        val key = browseKey(cfg)
        val removed = synchronized(browseConns) {
            if (browseConns[key] === expected) browseConns.remove(key) else null
        } ?: return
        if (removed != null) {
            Log.d(TAG, "browse mount evicted (stale) host=${cfg.host}")
        }
    }

    private fun evict(cfg: LanServerConfig) {
        val removed = synchronized(browseConns) { browseConns.remove(browseKey(cfg)) }
        if (removed == null) {
            // 无缓存可逐（纯建连失败路径等）：如实记录，不冒充实逐出
            Log.d(TAG, "evict skipped (absent) host=${cfg.host}")
            return
        }
        // 无 disconnect 面：弃引用（GC 回收）；通道归 NetMgr 地址表（见类 KDoc）
        if (removed != null) {
            Log.d(TAG, "browse mount evicted (stale) host=${cfg.host}")
        }
    }

    // ------------------------------------------------------------ 映射与工具

    private inline fun <T> mapIoErrors(label: String, block: () -> T): T =
        try {
            block()
        } catch (e: LanIoException) {
            throw e // 已类别化（mount 拒/路径不存在/护栏等），原样透传
        } catch (e: Exception) {
            throw errorOf(e, label)
        }

    /**
     * 异常 → 类别化 [LanIoException]（纯函数形态独立成 [errorOf] 供单测直击——无
     * in-JVM 假服务端时分类器是本类可测面，见类 KDoc 已知取舍段）。分支序即捕获
     * 优先级：已类别化透传 → mount 协议（特权端口拒=新类别主打形态）→ NFS 协议 →
     * RPC 层 → 网络类（mount 不可达=普通 IOException 形态，标记判定）→ 兜底。
     */
    internal fun errorOf(e: Throwable, label: String): LanIoException = when (e) {
        is LanIoException -> e // 已类别化，原样透传（单点不变式）
        is MountException -> when (e.status.value) {
            // T1 spike 实测主打形态：kernel nfsd 对无 insecure 导出项拒绝（3ms 即返）；
            // ACCES 亦覆盖 host-ACL 拒绝形态（spike A4 披露），文案按计划 Task 7 钉死主形态
            MNT3ERR_ACCES -> LanIoException(
                "$label：服务端导出需启用 insecure（NAS 管理员设置）（mount ${e.status.value}）",
                LanErrorCategory.NFS_EXPORT_INSECURE,
                e,
            )
            MNT3ERR_NOENT ->
                LanIoException("$label：export 不存在（mount ${e.status.value}）", LanErrorCategory.NOT_FOUND, e)
            MNT3ERR_PERM ->
                LanIoException("$label：导出访问被拒绝（服务器 export ACL 限制本机）", LanErrorCategory.AUTH_FAILED, e)
            else ->
                LanIoException("$label：mount 失败（mount ${e.status.value}）", LanErrorCategory.SERVER_ERROR, e)
        }
        is NfsException -> when {
            // 会话断链/连接建立失败的 RpcWrapper 包装形态（字节码实证：RpcException 被
            // 包为 NfsException(NFS3ERR_IO, "network error, server: %s, RPC error: %s")，
            // 标记穿透内层消息）——连接建立失败按不可达归类（与 mount 路径同型）
            e.status.value == NFS3ERR_IO && e.message?.contains(CONNECT_WAIT_MARKER) == true ->
                LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
            e.status.value == NFS3ERR_NOENT ->
                LanIoException("$label：路径不存在（NFS ${e.status.value}）", LanErrorCategory.NOT_FOUND, e)
            e.status.value == NFS3ERR_ACCES ->
                LanIoException(
                    "$label：访问被拒绝（服务器权限或 uid 映射限制）",
                    LanErrorCategory.AUTH_FAILED,
                    e,
                )
            else ->
                LanIoException("$label：NFS 操作失败（NFS ${e.status.value}）", LanErrorCategory.SERVER_ERROR, e)
        }
        is RpcException -> when {
            // Connection 直接抛出的 RpcException（未被上层重包的裸形态，defensive——
            // mount/portmapper 路径实测已被重包为普通 IOException，见下方 IOException 分支）
            e.message?.contains(CONNECT_WAIT_MARKER) == true ->
                LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
            else ->
                LanIoException(
                    e.message?.takeIf { it.isNotBlank() } ?: "$label：RPC 失败（${e.javaClass.simpleName}）",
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
            val msg = e.message
            when {
                // T1 spike A2 实测 mount 不可达形态：Portmapper 把 Connection 的
                // RpcException 重包为普通 IOException（"rpc error, server: %s, RPC
                // error: waiting for connection to be established, but failed /..."，
                // javaClass=java.io.IOException 非 RpcException——spike 样本实锤）；
                // 防漂移契约：改 nfs-client 版本须复核此标记（升级入验证清单）
                msg?.contains(CONNECT_WAIT_MARKER) == true ->
                    LanIoException("$label：无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
                // 含 LanIoExecutor.submit 预算超时（TIMEOUT_MARKER 防漂移契约）→ TIMEOUT
                msg?.contains(LanIoExecutor.TIMEOUT_MARKER) == true ->
                    LanIoException("$label：网络超时（服务器无响应）", LanErrorCategory.TIMEOUT, e)
                // 其余（连接中断/SSL 等）SERVER_ERROR，保留原消息可诊断
                else ->
                    LanIoException(
                        msg?.takeIf { it.isNotBlank() } ?: "$label：网络操作失败（${e.javaClass.simpleName}）",
                        LanErrorCategory.SERVER_ERROR,
                        e,
                    )
            }
        }
        else ->
            LanIoException("$label：操作失败（${e.javaClass.simpleName}）", LanErrorCategory.SERVER_ERROR, e)
    }

    /**
     * NFS uid/gid 裁决（纯函数供单测，见类 KDoc 凭据段）：anonymous → 65534；
     * username 正整数（1..65535）→ uid=该值 gid=uid；其余 → 1000。密码无语义忽略。
     */
    internal fun nfsUidGid(anonymous: Boolean, username: String?): Pair<Int, Int> {
        val parsed = username?.toIntOrNull()?.takeIf { it in 1..MAX_UID }
        return when {
            anonymous -> NOBODY_UID to NOBODY_UID
            parsed != null -> parsed to parsed
            else -> DEFAULT_UID to DEFAULT_UID
        }
    }

    /**
     * export 路径：cfg.share（AddServerDialog NFS 的 shareField→share 映射）；空=根
     * 导出 `"/"`，非空恒补前导 `/`（mountd 协议口径）。
     */
    private fun exportOf(cfg: LanServerConfig): String {
        val raw = cfg.share.trim()
        if (raw.isEmpty()) return "/"
        return if (raw.startsWith('/')) raw else "/$raw"
    }

    /**
     * 浏览侧路径（export 相对，无前导 `/`——[LanPaths.requireSafe] 非绝对不变式）→
     * export 根绝对路径（NFS RPC LOOKUP/READ 口径）：恒补前导 `/`。cfg.rootPath 对
     * NFS 恒空（初始目录语义由 export=cfg.share 承载），无叠加面（口径契约见类 KDoc）。
     */
    private fun toNfsPath(path: String): String = "/$path"

    /**
     * 缓存键：host/export（同 host 同 export 同 mount；页面级会话内复用，见类 KDoc
     * 生命周期段）。**不含 port**（T5 fix r1 C-2：连接端口恒 portmapper 解析，
     * cfg.port 对连接零效果——入键会让死配置分裂缓存；host+export 已唯一标识 mount）。
     */
    private fun browseKey(cfg: LanServerConfig): String =
        "${cfg.host}/${exportOf(cfg)}"

    private fun lockFor(key: String): Any = keyLocks.getOrPut(key) { Any() }

    private companion object {
        const val TAG = "NfsBrowser"

        /**
         * Nfs3 构造器尾 int 传入值=maxRetry 重试上限（T5 fix r1 C-2 勘误：该参非
         * port——端口恒 portmapper 解析）。恒 1：浏览器层已有「逐出重建重试一次」
         * 纪律，库内再叠多重试会放大网络类失败的挂死面（曾误传 2049 的形态=库内
         * 重试环 2049×(~1s sleep+10s connect)≈6h，提交预算必先烧完且孤儿线程楔死
         * 执行池——①席字节码实锤的修复动因）；mountd/portmapper 阶段的重试各有
         * 独立界不受本参影响。
         */
        const val MAX_RETRY = 1

        /**
         * mount 类操作提交预算（list 连接段 + openStream 全链）：主形态（不可达
         * portmapper 阶段 10-20s，spike A2 实测）库内自然完成覆盖 + 其余深链慢形态
         * 兜底预算（类 KDoc 超时段裁决，T5 fix r1 I-1 论证修正——有限预算不可能
         * 覆盖多连接叠加的最坏自然完成 ~83s，超预算=孤儿化+TIMEOUT 诚实降级）。
         */
        const val MOUNT_TIMEOUT_MS = 35_000L

        /** 单轮 READDIRPLUS 的 dircount/maxcount（字节口径；镜像库内 list() 的 8192 惯例）。 */
        const val DIR_COUNT_BYTES = 8192
        const val DIR_MAX_COUNT = 8192

        /** 目录枚举条目上限（对齐 DidlParser/PropfindParser）。 */
        const val MAX_DIR_ENTRIES = 10_000

        /** readdirplus 分页轮数护栏（单轮 8192 字节×万轮≈巨目录 pathology 上限）。 */
        const val MAX_READDIR_ROUNDS = 10_000

        /** 单次 READ 封顶（RFC 1813 服务端允许少给；防超 maxread 巨型 RPC——见类 KDoc）。 */
        const val MAX_READ_CHUNK = 32_768

        /** AUTH_SYS uid/gid 裁决值（类 KDoc 凭据段）：nobody 惯例身份/主流首用户 uid/uid 合法界。 */
        const val NOBODY_UID = 65534
        const val DEFAULT_UID = 1000
        const val MAX_UID = 65535

        /** mount 协议错误值（取库常量 .value，不写魔法数：MNT3ERR_ACCES/NOENT/PERM）。 */
        val MNT3ERR_ACCES: Int = MountStatus.MNT3ERR_ACCES.value
        val MNT3ERR_NOENT: Int = MountStatus.MNT3ERR_NOENT.value
        val MNT3ERR_PERM: Int = MountStatus.MNT3ERR_PERM.value

        /** NFS 协议错误值（取库常量 .value：NFS3ERR_NOENT/ACCES/IO）。 */
        val NFS3ERR_NOENT: Int = NfsStatus.NFS3ERR_NOENT.value
        val NFS3ERR_ACCES: Int = NfsStatus.NFS3ERR_ACCES.value
        val NFS3ERR_IO: Int = NfsStatus.NFS3ERR_IO.value

        /**
         * RpcException 不可达消息标记（T1 spike A2 实测形态：netty 10s 连接超时后
         * Connection 抛 "rpc error, server: ..., RPC error: waiting for connection to
         * be established, but failed ..."）。防漂移契约：改 nfs-client 版本必须
         * javap 复核此常量（升级入验证清单，SftpBrowser KEX 标记同款纪律）。
         */
        const val CONNECT_WAIT_MARKER = "waiting for connection to be established"
    }
}

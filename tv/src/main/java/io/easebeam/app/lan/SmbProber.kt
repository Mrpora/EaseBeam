package io.easebeam.app.lan

import android.util.Log
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.socket.ProxySocketFactory
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.Share
import io.easebeam.app.discovery.DiscoveryExecutor
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.SmbDiscovery
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * SMB 轻客户端探测（D-M2-11 R2 P0-1 钉死路径，M2 W2 Task 9）：**显式不经
 * [SmbBrowser].list**——其浏览缓存键=`host:port/share`（R2 代码级核证），逐名换 share
 * 即逐名新会话，与单 session 模型冲突且击穿防爆破界。
 *
 * 探测路径（每主机）：单 SMBClient 单 connect → 认证 → 同 session 逐名
 * [SmbDiscovery.SHARE_CANDIDATES] connectShare → 根 list 成功判据（非 connectShare 成功
 * ——tree connect 过但 ACL 拒读的共享不得产出候选，D-M2-11 R1 P2-1）→ 命中记入 hits。
 *
 * 超时三载（T1 spike 勘误兑现 + D-M2-11 时钟钉死）：
 * - **TCP 建连超时显式钉死 [CONNECT_TIMEOUT_MS]=3s**（T1 强制勘误注 1，反汇编实证见
 *   说明：smbj 0.13.0 无 dial timeout，
 *   默认 ProxySocketFactory 无参构造硬编码 5000ms 且 withTimeout 只作用于请求层
 *   read/write/transact）——以 `withSocketFactory(ProxySocketFactory(3000))` 显式传超时，
 *   防 smbj 升级时 5000ms 硬编码静默漂移；
 * - 每名语义超时 2s（[PER_NAME_TIMEOUT_MS]）=请求级 withTimeout/withSoTimeout 载体
 *   （单名 connectShare+list 的每次 SMB 往返各 ≤2s 上界）；
 * - 每主机硬预算 [PER_HOST_BUDGET_MS]=6s：[DiscoveryExecutor.probe] submit-timeout 硬墙
 *   + 逐名前置裁尾（剩余预算 <[MIN_NAME_BUDGET_MS] 即按序弃剩余名词——病态服务器仅够
 *   前几名属可接受降级，D-M2-11 R2 P3-3b 注）。
 *
 * 分类（预填谓词 R2 P2-1 钉死）：[ProbeVerdict.Open]（含空列表=会话可建零命中→预填
 * 谓词一支）、[ProbeVerdict.AuthRejected]（STATUS_LOGON_FAILURE/ACCESS_DENIED/
 * LOGON_TYPE_NOT_GRANTED 三态→预填行）、[ProbeVerdict.NotSmb]（connect 失败/协商协议
 * 错/认证异常非 NT 三态→不上屏）。硬预算耗尽的孤儿探测同归 NotSmb 兜=静默弃（设计
 * 「预算耗尽未探测→静默弃」同效）；probe-result Log 归因分流（T9 R1 M-4）：IOException
 * 口径=预算/取消/中断、其他 Exception=`unexpected-error <类名: message>` 单列供排障。
 *
 * 防爆破不变量（NAS auto-block 计次对象=认证失败，逐字兑现）：每主机 **1 连接**、会话
 * 建立 **≤2**（guest 1 次被拒才 anonymous 1 次）、每会话树连接 **≤9**（名单长度上界）、
 * 失败不重试无退避。计数经 [ProbeCounters] 逐例暴露（**断言面**=该测试缝，SmbProberTest
 * 经注入断言）；`probe-result` tag 汇总 Log（conn/sessions/treeConnects/hits）为
 * **可观测性/人工排障载体，非断言面**——测试无 logcat 断言（T9 R2 I-1 措辞纠正）。
 *
 * 全路径 finally 全量 close（T1 强制输入②：连接/会话/share 全链）——connect 失败/
 * 认证全拒/预算耗尽各路径均经外层 finally `client.close()` 收口（SMBClient.close 逐条
 * Connection.close 带动 session/share 全链，SmbBrowser.close 同款字节码核证）。
 *
 * 凭据路径序复用 [SmbAuth].contexts 单一事实源（T9 自行决策）：临时 cfg(anonymous=false)
 * →guest→anonymous；以**无凭据钩子**的 SmbAuth 实例驱动（探测绝不使用用户存储凭据打
 * 未知主机）。零遥测：日志不含凭据，认证失败只报路径序号+异常类名/message（含 NT
 * status，T1 强制输入③）。
 */
class SmbProber(private val probePool: DiscoveryExecutor) {

    sealed class ProbeVerdict {
        /**
         * 会话可建；shares=根 list 成功的共享名（按 SHARE_CANDIDATES 序）。空列表=会话
         * 可建但 9 名零命中（存名的盒子型主机常见）→UI 预填谓词一支。
         */
        data class Open(val shares: List<String>) : ProbeVerdict()

        /** 双认证全拒（NT 三态）→预填行（host 预填，只差凭据）。 */
        object AuthRejected : ProbeVerdict()

        /** 445 开但非 SMB 共享服务（connect 失败/协商协议错/认证异常非 NT 三态）→不上屏。 */
        object NotSmb : ProbeVerdict()
    }

    /**
     * 防爆破计数（**断言面**——测试经 [probe] 的 counters 注入缝逐例断言 conn==1、
     * sessions≤2、treeConnects≤9，D-M2-9 行）。`probe-result` tag Log 为可观测性/人工
     * 排障载体（非断言面，T9 R2 I-1）。sessions=会话建立**尝试**数（guest 1 次被拒才
     * anonymous 1 次；NAS auto-block 计次对象=认证，成功/被拒均计）。
     */
    class ProbeCounters {
        val connections = AtomicInteger(0)
        val sessions = AtomicInteger(0)
        val treeConnects = AtomicInteger(0)

        override fun toString(): String =
            "conn=${connections.get()} sessions=${sessions.get()} treeConnects=${treeConnects.get()}"
    }

    /**
     * 探测单主机（阻塞，调用方线程/探测池线程均可——agent 侧经探测池 submit 驱动）。
     * budgetMs/counters/ownerTag 为默认参扩展（源兼容计划钉死的 probe(host)/probe(host,
     * port) 调用形态；测试经 counters 注入断言防爆破计数；agent 经 ownerTag 携带会话
     * 身份供 stop 双扫定向——T9 R1 I-1）。
     */
    fun probe(
        host: String,
        port: Int = 445,
        budgetMs: Long = PER_HOST_BUDGET_MS,
        counters: ProbeCounters = ProbeCounters(),
        ownerTag: Any? = null,
    ): ProbeVerdict {
        val verdict = try {
            probePool.probe(host, budgetMs, { flag -> probeOnce(host, port, budgetMs, flag, counters) }, ownerTag)
        } catch (e: IOException) {
            // 预算/取消/中断口径（submit-timeout 孤儿化与 flag.check 产出的 IOException、
            // 执行器包装的中断）：预算耗尽未定裁=静默弃（D-M2-11），归 NotSmb 兜底
            Log.i(
                PROBE_RESULT_TAG,
                "probe-result host=$host 预算耗尽或中断（静默弃）: ${e.javaClass.simpleName}: ${e.message} ($counters)",
            )
            ProbeVerdict.NotSmb
        } catch (e: Exception) {
            // 非预算类意外异常（代码缺陷候选）：分类不变（NotSmb 静默不上屏），但归因
            // 单列供排障区分「预算弃」vs「unexpected-error」（T9 R1 M-4）
            Log.i(
                PROBE_RESULT_TAG,
                "probe-result host=$host unexpected-error ${e.javaClass.simpleName}: ${e.message}（静默弃）($counters)",
            )
            ProbeVerdict.NotSmb
        }
        return verdict
    }

    // ------------------------------------------------------------ 单主机探测路径（单 session 模型）

    private fun probeOnce(
        host: String,
        port: Int,
        budgetMs: Long,
        flag: DiscoveryExecutor.CancelFlag,
        counters: ProbeCounters,
    ): ProbeVerdict {
        val client = SMBClient(probeSmbConfig())
        val result: ProbeVerdict = try {
            flag.check("probe-connect")
            val connection = try {
                client.connect(host, port).also { counters.connections.incrementAndGet() }
            } catch (e: Exception) {
                // TCP 建连失败（拒绝/超时）：非 SMB 共享服务面 → 不上屏
                Log.d(TAG, "connect $host:$port failed: ${e.javaClass.simpleName}: ${e.message}")
                return ProbeVerdict.NotSmb
            }
            // 认证：路径序复用 SmbAuth.contexts 单一事实源（临时 cfg anonymous=false → guest→anonymous）
            val contexts = SmbAuth().contexts(
                LanServerConfig(
                    id = "probe",
                    protocol = LanProtocol.SMB,
                    host = host,
                    port = port,
                    anonymous = false,
                ),
            )
            var session: Session? = null
            var lastAuth: Exception? = null
            for ((i, ctx) in contexts.withIndex()) {
                flag.check("probe-auth")
                counters.sessions.incrementAndGet() // 认证尝试计次（NAS auto-block 计次对象，成功/被拒均计）
                try {
                    session = connection.authenticate(ctx)
                    break
                } catch (e: Exception) {
                    lastAuth = e
                    // 不打印 ctx（含凭据）：只报路径序号与异常类名/message（含 NT status）
                    Log.d(TAG, "auth path ${i + 1}/${contexts.size} on $host rejected: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            val s = session ?: return classifyAuthFailure(host, lastAuth)
            try {
                val hits = ArrayList<String>()
                for (name in SmbDiscovery.SHARE_CANDIDATES) {
                    if (flag.budgetLeftMs() < MIN_NAME_BUDGET_MS) {
                        Log.i(TAG, "probe $host 名单裁尾（剩余预算不足，已命中 $hits）")
                        break
                    }
                    flag.check("probe-share:$name")
                    var share: Share? = null
                    try {
                        counters.treeConnects.incrementAndGet() // 树连接尝试计次（≤9 由名单长度保证）
                        share = s.connectShare(name)
                        try {
                            (share as DiskShare).list("") // 根 list 成功判据（R1 P2-1，非 connectShare 成功）
                            hits.add(name)
                            Log.i(TAG, "probe $host share 命中: $name")
                        } catch (e: Exception) {
                            // tree connect 过但 ACL 拒读：不产出候选（成功判据=根 list）
                            Log.d(TAG, "probe $host share $name 根 list 拒读: ${e.javaClass.simpleName}: ${e.message}")
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "probe $host share $name 树连接拒绝: ${e.javaClass.simpleName}: ${e.message}")
                    } finally {
                        share?.let { sh -> runCatching { sh.close() } }
                    }
                }
                Log.i(
                    PROBE_RESULT_TAG,
                    "probe-result host=$host:$port $counters hits=$hits (budget=${budgetMs}ms)",
                )
                ProbeVerdict.Open(hits)
            } finally {
                runCatching { s.close() }
            }
        } finally {
            // 全路径全量 close（连接/会话/share 全链——connect 失败/认证全拒/预算耗尽各路径同收）
            try {
                client.close()
            } catch (ignored: Exception) {
            }
        }
        return result
    }

    /**
     * 认证失败分类：NT 三态（LOGON_FAILURE/ACCESS_DENIED/LOGON_TYPE_NOT_GRANTED）→
     * AuthRejected（预填行）；其余（传输中断等非裁决类）→NotSmb（不上屏）。
     */
    private fun classifyAuthFailure(host: String, last: Exception?): ProbeVerdict {
        val status = (last as? SMBApiException)?.statusCode
        return if (status != null && status in AUTH_REJECTED_STATUSES) {
            Log.i(PROBE_RESULT_TAG, "probe-result host=$host auth rejected status=0x%08X".format(status))
            ProbeVerdict.AuthRejected
        } else {
            Log.i(TAG, "auth failed non-NT host=$host: ${last?.javaClass?.simpleName}: ${last?.message}")
            ProbeVerdict.NotSmb
        }
    }

    /**
     * 探测专用 SMB 配置（W1 必配口径 SMB_2_1 + 探测收紧，见类 KDoc 超时三载）：
     * `withSocketFactory(ProxySocketFactory(...))` 为 TCP 建连超时显式钉死载体（T1 勘误注 1）。
     */
    private fun probeSmbConfig(): SmbConfig = SmbConfig.builder()
        .withDialects(SMB2Dialect.SMB_2_1)
        .withSocketFactory(ProxySocketFactory(CONNECT_TIMEOUT_MS.toInt()))
        .withTimeout(PER_NAME_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .withSoTimeout(PER_NAME_TIMEOUT_MS.toInt())
        .build()

    companion object {
        private const val TAG = "SmbProber"

        /**
         * 防爆破计数汇总 tag——**可观测性/人工排障载体，非断言面**（断言面=ProbeCounters
         * 测试缝，T9 R2 I-1 措辞纠正）。
         */
        const val PROBE_RESULT_TAG = "probe-result"

        /** 每主机硬预算 6s（D-M2-11 R2 P2-3；超预算弃剩余名词=名单按序裁尾）。 */
        const val PER_HOST_BUDGET_MS = 6_000L

        /** TCP 建连超时显式钉死 3s（spike 勘误注 1：smbj 默认 ProxySocketFactory 硬编码 5000ms 不可依赖）。 */
        const val CONNECT_TIMEOUT_MS = 3_000L

        /** 每名语义超时 2s（请求级 read/write/transact + SO_TIMEOUT；D-M2-11「每名 2s」）。 */
        const val PER_NAME_TIMEOUT_MS = 2_000L

        /** 逐名前置预算门槛：剩余不足 2s 即裁尾（防尾名半程超时拖满硬预算）。 */
        const val MIN_NAME_BUDGET_MS = 2_000L

        /** AuthRejected NT 三态（任务钉死口径）。 */
        private val AUTH_REJECTED_STATUSES: Set<Long> = setOf(
            NtStatus.STATUS_LOGON_FAILURE.value,
            NtStatus.STATUS_ACCESS_DENIED.value,
            NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED.value,
        )
    }
}

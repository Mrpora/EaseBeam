package io.easebeam.app.lan

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.media3.datasource.DataSource
import io.easebeam.app.Prefs
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanServerConfigCodec
import java.util.concurrent.ConcurrentHashMap

/**
 * W1 debug 配置占位存储（spec §10 W1 行"以测试注入配置驱动 UI-less 全链路"）：
 * 仅存在于 debug 变体（app/src/debug 源集）——release 零此类、零攻击面。
 *
 * 存储：内存 map（serverId → 配置）+ SharedPreferences 备份（进程重启后
 * [DebugConfigReceiver] 首次触发时经 [ensureInit] 回放）。T8 ServerStore 已实体化：
 * [ensureInit] 顺带装配 [ServerStore]（Prefs+CredVault）并挂入 [LanRuntime]（进程级
 * resolve/凭据来源），**本类的 resolve 来源仍是注入 map**（W2 正式接线后本类不退役
 * ——与 production 路径 last-writer-wins 互覆：进过 M3BrowseActivity（浏览页）
 * production 工厂接管，任一注入广播再夺回；DebugConfigReceiver KDoc 互覆段同口径）。
 *
 * **共享执行器收敛点（T5② M-4 → T8 L129 迁移）**：[SmbBrowser] 构造点显式注入
 * `io = LanRuntime.ioExecutor` 进程单例（本类不再私养第二口池）。
 *
 * **SmbAuth 凭据接线（T8）**：`auth = SmbAuth(credentials = ::credentialsFor)`——
 * [credentialsFor] 沿 brief 钉死形态 `LanRuntime.resolve(cfg.id)?.let { store.credentials(it.id) }`
 * （resolve 命中——ServerStore 或 LanSessionRegistry——才查凭据；未命中返回 null 走
 * guest→anonymous 既有路径）。
 *
 * 线程模型：replaceAll 在 receiver 主线程触发；resolve 在 ExoPlayer 单一 loading
 * 线程触发（LanDataSource.open）——ConcurrentHashMap @Volatile 语义足够；prefs 读写
 * 本身线程安全。
 *
 * 凭据零遥测：日志只含 serverId/协议，不含 host 之外的网络细节、不含凭据字段。
 */
object LanDebugStore {

    private const val TAG = "LanDebugStore"
    private const val PREFS_FILE = "lan_debug_store"
    private const val KEY_SERVERS_JSON = "servers_json"

    private val servers = ConcurrentHashMap<String, LanServerConfig>()

    /** T8 装配的正式存储（ensureInit 单次装配；@Volatile 供凭据钩子读取）。 */
    @Volatile
    private var serverStore: ServerStore? = null

    /** 共享浏览/播放浏览器：懒建 + LanRuntime 进程单例执行器 + 凭据钩子注入。 */
    private val sharedBrowser: LanBrowser by lazy {
        SmbBrowser(
            io = LanRuntime.ioExecutor,
            auth = SmbAuth(credentials = ::credentialsFor),
        )
    }

    @Volatile
    private var prefs: SharedPreferences? = null

    /**
     * receiver 首次触发时初始化 prefs 备份通道并回放上次注入。
     *
     * 回放语义（审查 R1/I-1 纠正，与 DebugConfigReceiver KDoc / 报告疑虑 2 口径统一）：
     * 回放**仅在收到下一条注入广播时生效**——播放接线（ExoPlayerPort.lanFactoryProvider
     * 进程级静态钩子）随进程死亡消散，重启后 lan:// 仍需重新注入一次方可播放；且回放
     * 数据会被紧随其后的 replaceAll 立即覆盖。故 prefs 备份在 W1 不构成"免注入"播放
     * 通道，仅承载注入历史留档（排查/比对用）。未初始化时 replaceAll 仅内存生效。
     */
    fun ensureInit(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val appContext = context.applicationContext
            // T8：正式存储装配并挂入 LanRuntime（进程级 resolve 回退链头节点+凭据来源；
            // release 侧正式接线随 Task 10——见 LanRuntime KDoc 接线时机决策）
            val store = ServerStore(Prefs(appContext), CredVault(appContext))
            LanRuntime.install(store)
            serverStore = store
            val p = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            p.getString(KEY_SERVERS_JSON, null)?.let { json ->
                try {
                    LanServerConfigCodec.fromJson(json).forEach { servers[it.id] = it }
                    Log.i(TAG, "prefs 备份回放：${servers.size} 台（ids=${idsLog()}）")
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "prefs 备份损坏，忽略：${e.message}")
                }
            }
            prefs = p
        }
    }

    /** 注入（覆盖式）：内存 map 全量替换 + prefs 备份持久化。 */
    fun replaceAll(configs: List<LanServerConfig>) {
        servers.clear()
        configs.forEach { servers[it.id] = it }
        prefs?.edit()?.putString(KEY_SERVERS_JSON, LanServerConfigCodec.toJson(configs))?.apply()
        Log.i(TAG, "debug 配置注入：${configs.size} 台（ids=${idsLog()}）")
    }

    /** LanDataSource.Factory 的 resolve 注入点（serverId → 配置；未命中返回 null）。 */
    fun resolve(id: String): LanServerConfig? = servers[id]

    /**
     * SmbAuth 凭据钩子（T8 接线，brief 钉死形态）：LanRuntime.resolve 命中（ServerStore
     * 优先、registry 回退，命中返回的 cfg 与入参 cfg 同 id）才查凭据；未命中返回 null
     * （guest→anonymous 既有路径兜底）。零遥测：无凭据相关日志。
     */
    private fun credentialsFor(cfg: LanServerConfig): Pair<String, String>? {
        val store = serverStore ?: return null
        return LanRuntime.resolve(cfg.id)?.let { store.credentials(it.id) }
    }

    /**
     * lan:// 数据源工厂（LanDataSource.Factory：共享浏览器 + [resolve] 注入）。
     * 每次 play 经 ExoPlayerPort.lanFactoryProvider 钩子调用，属低频路径，直接构造。
     */
    fun dataSourceFactory(): DataSource.Factory =
        LanDataSource.Factory(sharedBrowser, ::resolve)

    private fun idsLog(): String = servers.keys.sorted().joinToString(",")
}

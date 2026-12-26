package io.easebeam.app.history

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.easebeam.app.CastBus
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.domain.cast.Mime
import io.easebeam.domain.cast.TransportState
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanUri
import io.easebeam.domain.lan.PlayRecord
import io.easebeam.domain.lan.PlayRecordPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 播放记录分型（W5 T3 计划钉死枚举）：LAN=有持久身份（ServerStore 持久 serverId，断点
 * 可续播）；PUSH=无持久身份（外部推送 / `disc-`·`ui-dlna-` 临时发现源，身份退化为
 * 标题+URL）。与 domain [PlayRecord.IdentityType] 一一对应（forPlay 构造处映射）。
 */
enum class RecordKind { LAN, PUSH }

/**
 * 单次播放的记录上下文（W5 T3）：播放入口构造的 [PlayRecord] 初稿 + 续播起点。
 *
 * - [record]：**初稿**——进入播放时构造，`positionMs=0`/`durationMs=0`（入口时刻
 *   播放器未 prepared 无时长；后续每次补写经 [PlayRecorder.flushNow] 以播放器实时
 *   时长整行刷新，duration 随播放收敛）；
 * - [resumeFromMs]：LAN 自动续播起点（无记录=0）。**T3 恒 0（只写不读）**；T4 起
 *   playLanUri 在 [PlayRecorder.begin] 前查库回填（时序钉面见
 *   [PlayRecorder.resumeStartMsOf]）——playDlna/SoapRouter 推送路径仍恒 0
 *   （DLNA/推送自动续播不在 T4 钉面，字段形状不变）。
 */
data class RecordContext(
    val record: PlayRecord,
    val resumeFromMs: Long,
) {
    companion object {

        /**
         * 播放入口构造初稿（分型判据计划钉死，判别本体见 [classify]）：RTSP 入口返回
         * **null 不构造**（不落记录，设计 P1-1；调用侧以 `PlayRecorder.begin(null)`
         * 仅终止前一条记录，不安装新记录）。
         *
         * 各入口传参形态：
         * - M3BrowseActivity.playLanUri（lan:// 持久/发现源）：[uri]=lan:// 全文、
         *   [lanProtocol]=cfg.protocol、[serverId]=cfg.id、[sourceName]=显示名兜底主机；
         * - M3BrowseActivity.playDlna：[uri]=resUrl、[lanProtocol]=DLNA、[objectPath]=
         *   entry.path（LAN 型 pathOrUri）、[resUrl]=[uri]（LAN 型 lastResUrl 降级重开键）；
         * - SoapRouter SetAVTransportURI（PUSH 投屏）：[lanProtocol]=null、[serverId]=""
         *   （[serverIdInStore]=false）；
         * - ResourceRowView.playRtsp（RTSP 直接直播，W3 T6 随 M3BrowseActivity 退役改指
         *   主页资源行——②席 T4 挂账死符号清偿）：不调用本函数（RTSP 不构造）。
         *
         * 字段口径（PlayRecord KDoc 对齐）：
         * - LAN lan:// 源：pathOrUri=lan:// 内 path（[LanUri.decode] 取段；畸形 lan://
         *   走 PUSH 退化形态——内容仍会起播，按标题+URL 诚实记录，披露口径）；
         * - LAN DLNA 手动：pathOrUri=objectPath、lastResUrl=resUrl（降级重开键）；
         * - PUSH：pathOrUri=uri 全文（http(s)/lan:// 临时源/resUrl）、lastResUrl 恒空串
         *   （PlayRecord KDoc「非 DLNA 来源恒空串」——PUSH 型 resUrl 已在 pathOrUri 内，
         *   不双写）；displayTitle 空时退化为 URL 末段（PUSH 身份键组成字段，同 URL 同键
         *   可归并，披露口径）；
         * - **PUSH serverId 列=来源标签**（计划钉死："cast"/"dlna:<设备名>"/"disc:<主机名>"，
         *   T5 历史页读出映射文案）。分型与身份归并说明：标签仅作来源标注消费（T5 读
         *   出），[PlayRecordPolicy.identityKey] 的 PUSH 分支不读 serverId
         *   （title+pathOrUri），分型查询走 identityType+identityKey 双条件
         *   （HistoryStore KDoc）——身份归并零影响；domain PlayRecord KDoc 已同步订正
         *   为标签语义（874e9ad，T3 ①席 C-1），两侧一致无双源。
         *
         * 返回值 [resumeFromMs] 恒 0——真实续播起点由调用侧按查库结果 `copy` 回填
         * （T4 起仅 playLanUri 消费，时序披露见 [PlayRecorder.resumeStartMsOf]）；
         * positionMs/durationMs 初稿 0（补写收敛见 [PlayRecorder.flushNow]）。
         */
        fun forPlay(
            uri: String,
            lanProtocol: LanProtocol?,
            serverId: String,
            serverIdInStore: Boolean,
            title: String,
            sourceName: String = "",
            objectPath: String = "",
            resUrl: String = "",
            nowMs: Long = System.currentTimeMillis(),
        ): RecordContext? {
            val kind = classify(uri, lanProtocol, serverId, serverIdInStore) ?: return null
            val mime = Mime.guessFromUrl(uri) ?: ""
            val record = when (kind) {
                RecordKind.LAN ->
                    if (lanProtocol == LanProtocol.DLNA) {
                        // DLNA 手动（ServerStore 持久）：serverId+objectPath 三件+lastResUrl
                        PlayRecord(
                            identityType = PlayRecord.IdentityType.LAN,
                            serverId = serverId,
                            pathOrUri = objectPath,
                            lastResUrl = resUrl,
                            displayTitle = title,
                            positionMs = 0,
                            durationMs = 0,
                            lastPlayedAt = nowMs,
                            videoMime = Mime.guessFromUrl(resUrl) ?: mime,
                        )
                    } else {
                        // lan:// 持久源：pathOrUri=lan:// 内 path（SMB 非空共享名经 ?share= 编码保留）
                        PlayRecord(
                            identityType = PlayRecord.IdentityType.LAN,
                            serverId = serverId,
                            pathOrUri = lanRecordPathOrNull(uri) ?: uri,
                            lastResUrl = "",
                            displayTitle = title,
                            positionMs = 0,
                            durationMs = 0,
                            lastPlayedAt = nowMs,
                            videoMime = mime,
                        )
                    }
                RecordKind.PUSH -> PlayRecord(
                    identityType = PlayRecord.IdentityType.PUSH,
                    serverId = pushSourceLabel(uri, lanProtocol, sourceName),
                    pathOrUri = uri,
                    lastResUrl = "",
                    displayTitle = title.ifBlank { fallbackTitle(uri) },
                    positionMs = 0,
                    durationMs = 0,
                    lastPlayedAt = nowMs,
                    videoMime = mime,
                )
            }
            return RecordContext(record = record, resumeFromMs = 0)
        }

        /** PUSH 空标题退化：URL 末段（去查询串；PUSH 身份键=标题+URL，同 URL 同键）。 */
        private fun fallbackTitle(uri: String): String =
            uri.substringBefore('?').substringAfterLast('/').ifBlank { uri }
    }
}

/**
 * PUSH 来源标签（计划钉死三形态，T5 历史页读出映射文案）：PUSH 投屏="cast"；
 * 发现 DLNA 源自由浏览="dlna:<设备名>"；`disc-` SMB 发现源="disc:<主机名>"。与
 * LanSessionRegistry 的 `disc-` 临时 serverId 语义对齐：两者同指「进程内临时发现源、
 * 不可持久续播」——标签复用同名前缀使 T5 文案与 §4.6②「发现的源已失效」语义同源。
 */
internal fun pushSourceLabel(uri: String, lanProtocol: LanProtocol?, sourceName: String): String =
    when {
        lanProtocol == LanProtocol.DLNA -> "dlna:$sourceName"
        uri.startsWith("lan://") -> "disc:$sourceName"
        else -> "cast"
    }

/**
 * 身份分型纯函数（W5 T3 计划钉死判据，JVM 可测——判别逻辑独立成可测形态；
 * ServerStore/发现源语境由调用侧注入布尔查询结果，本函数零 Android 依赖）：
 *
 * - [lanProtocol]==RTSP 或 [uri] 为 `rtsp://` → **null 不构造**（RTSP 不落记录，设计
 *   P1-1；调用侧 begin(null) 仅终止前记录）；
 * - [lanProtocol]==DLNA：[serverIdInStore]（=ServerStore.resolve(serverId)!=null）→
 *   **LAN**（手动添加的 DLNA，持久可续播）；否则 → **PUSH**（发现 DLNA 设备为
 *   `ui-dlna-` UI 本地 id，不写 ServerStore/LanSessionRegistry——ServerListState KDoc
 *   契约，进程内临时、断点不可续播，诚实退化 PUSH 形态）；
 * - [uri] 为 `lan://`：[LanUri] 解析成功 且 [serverId] 非 `disc-` 前缀 且
 *   [serverIdInStore] → **LAN**；任一不满足 → **PUSH**（`disc-`=SMB 发现源进程内存
 *   态、删源后 inStore=false 同此——临时身份不可续播）；
 * - 其余（PUSH 投屏 http(s) 等）→ **PUSH**（标签 "cast"）。
 */
fun classify(
    uri: String,
    lanProtocol: LanProtocol?,
    serverId: String,
    serverIdInStore: Boolean,
): RecordKind? {
    if (lanProtocol == LanProtocol.RTSP) return null
    if (uri.substringBefore("://", "").lowercase() == "rtsp") return null
    return when {
        lanProtocol == LanProtocol.DLNA ->
            if (serverIdInStore) RecordKind.LAN else RecordKind.PUSH
        uri.startsWith("lan://") ->
            if (!serverId.startsWith("disc-") && serverIdInStore && lanUriDecodable(uri)) {
                RecordKind.LAN
            } else {
                RecordKind.PUSH
            }
        else -> RecordKind.PUSH
    }
}

/** lan:// 解析成功判据（计划钉面「LanUri 解析成功」；畸形 lan:// 走 PUSH 退化形态）。 */
private fun lanUriDecodable(uri: String): Boolean =
    lanPathOrNull(uri) != null

/** lan:// 内 path 取段（SMB 保留 ?share=）：decode 失败返回 null（不抛——分型判别容忍畸形输入）。 */
private fun lanRecordPathOrNull(uri: String): String? =
    try {
        val d = LanUri.decode(uri)
        LanUri.encodeRecordPath(d.path, d.share)
    } catch (_: IllegalArgumentException) {
        null
    }

private fun lanPathOrNull(uri: String): String? =
    try {
        LanUri.decode(uri).path
    } catch (_: IllegalArgumentException) {
        null
    }

/**
 * 播放记录进程级装配点 + 四处补写钩子的统一收口（W5 T3）。
 *
 * **HistoryStore 单一持有**（上游审查 T2 ②席 I-3 钉面①）：进程级 object 双检 lazy
 * 构造，applicationContext 落库（Room 磁盘库进程单实例——NetworkActivity/PlayerActivity/
 * SoapRouter/T3 钩子共消费，禁各 Activity 独立 lazy 重复开库）。形态仿既有先例
 * （object Net 的无状态 object + LanRuntime 的 @Volatile 装配语义）：M1 无自定义
 * Application（manifest 裸 application，PlayerActivity.kt 缓存治理段同结论），Context
 * 经 [init] 首需接线注入——ReceiverService.assemble 与 NetworkActivity.wireLanRuntimeOnce
 * 双入口幂等注入（先到先得，均传 applicationContext）。未 init 时 [history]=null，
 * 补写静默 no-op（渐进可用，不炸）。
 *
 * **消费 scope**（钉面②）：进程级 `CoroutineScope(SupervisorJob() + Dispatchers.IO
 * .limitedParallelism(1))`——HistoryStore.recordPosition 为「查→收口→upsert」三步非
 * 事务序列（T2 ①席 I-3），limitedParallelism(1) 限制 worker 同时执行但 suspend 挂起
 * 点释放 permit——**DB 步仍可交错**：并发补写（30s 节拍与 pause/stop 撞车）按完成序
 * 落库，乱序最多产生 ≤30s 窗口的瞬时位置回退，下一笔 flush 的 nextPosition 对新旧行
 * 值再判前进即自愈（同帧来源 pos 同值幂等）；如需严格串行可外层套 Mutex（T2 ②席建
 * 议），现状后果良性有界故取披露口径。生命周期=进程（fire-and-forget，
 * 显式不取消）：**末次写纪律**（钉面③）——onDestroy/stop 的补写绝不挂 lifecycleScope
 * （回调时 scope 可能已取消丢末帧），一律走本 scope。
 *
 * **四钩子落点**（设计 R2 P3-7；全部走 RecordContext 存在 + shouldRecord 门 +
 * HistoryStore.recordPosition + 本 scope launch，钩子不自判回退——nextPosition 收口
 * 在 T2 内）：
 * 1. 30s 节拍：ExoPlayerPort.pollTask → [tickFlush]（**选型=时间闸**，披露：相对
 *    tick 计数 60×500ms，时间闸以单调实钟差判定——真实差异=pause/stop 等事件补写
 *    天然顺延下一节拍基线（基线重置在 [flushNow] 内统一顺延）+钟漂免疫；注意暂停期 pollTask 照跑下
 *    两者同样每 30s 写一条位置同值行（后果良性：upsert 位置不变仅刷新 last_played_at，
 *    LRU 保鲜语义反而正确）；
 *    窗口常量 [TICK_WRITE_INTERVAL_MS]）；
 * 2. pause：ExoPlayerPort.pause → [flushNow]；
 * 3. stopPlayer/顶替：ExoPlayerPort.stopPlayer → [flushNow]（归零缓存前补写）；新
 *    setUri 到来的抢占补写挂**播放入口**（SoapRouter.SetAVTransportURI /
 *    NetworkActivity 三入口）经 [begin] ——挂 port.play 会双补写：begin 先换 current
 *    再异步 marshal 到 play，play 内 flush 会拿新记录+旧位置写脏（位置回退门拦不住
 *    前进方向的脏值），故收口在入口，披露口径；
 * 4. PlayerActivity.onDestroy → [flushNow]。
 *
 * **TRANSITIONING 闸**（flushNow/tickFlush 共用）：会话处于 TRANSITIONING/NO_MEDIA_PRESENT
 * 时一律不补写——新源换装窗口内 position 缓存仍是旧内容残值，此时写=把旧位置灌进新
 * 记录初稿（nextPosition 回退门拦不住「前进方向」的脏值）；READY→PLAYING 后位置即新
 * 内容真值，节拍自然接管。onPlayerEnded 的 stop 补写不受影响（stopPlayer 先于
 * transitionTo(STOPPED) 执行，闸看到 PLAYING/PAUSED_PLAYBACK 放行）。
 *
 * positionMs 口径=全片内容位置（CastSession.positionMs 同源，非会话时长）；落库门
 * shouldRecord（>=5 分钟正式阈；debug 构建降 10s——[recordThresholdMs] W5 T7 E2E
 * debug overlay 阈）在本处判定，T2 recordPosition 不二次设门（其 KDoc 契约）。
 * durationMs 随补写以播放器实时时长刷新（初稿 0 → prepared 后收敛；-1 未知保持初稿）。
 *
 * **断言日志**（T7 E2E 面，钉死格式）：Tag=`PlayRecorder`，消息含 `record pos=<ms>ms`
 * +origin 来源标记（tick/pause/stop/replace/destroy）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
object PlayRecorder {

    private const val TAG = "PlayRecorder"

    /** 30s 节拍写窗口（时间闸选型披露见类 KDoc 钩子①）。 */
    private const val TICK_WRITE_INTERVAL_MS = 30_000L

    private val recordWrittenListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addOnRecordWrittenListener(listener: () -> Unit) {
        recordWrittenListeners.add(listener)
    }

    fun removeOnRecordWrittenListener(listener: () -> Unit) {
        recordWrittenListeners.remove(listener)
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var store: HistoryStore? = null

    /**
     * 进程级补写 scope（钉面②③）：SupervisorJob 隔离失败（单个补写异常不杀 scope）+
     * limitedParallelism(1) 串行化读-改-写（T2 ①席 I-3）。fire-and-forget：随进程
     * 存亡，不与任何 Activity/Service 生命周期绑定（末次写纪律）。
     */
    private val writeScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private val stateLock = Any()

    /** 当前播放记录上下文；null=无记录面播放（RTSP/进程早期）。受 [stateLock] 保护，@Volatile 供快读。 */
    @Volatile
    private var current: RecordContext? = null

    /** 时间闸基线（SystemClock.elapsedRealtime 单调钟；0=进程启动以来未写过）。受 [stateLock] 保护。 */
    @Volatile
    private var lastWriteElapsedMs = 0L

    /** 绑定当前记录对应的 CastSession playbackRevision（-1=未绑定/兼容测试路径）。 */
    @Volatile
    private var boundPlaybackRevision: Long = -1L

    /** 清空代数：clearAll() 时递增，丢弃清空前已入队但尚未落库的补写任务（防复活）。 */
    private val clearEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    fun notifyHistoryCleared() {
        clearEpoch.incrementAndGet()
    }

    /** 当前播放记录的缩略图缓存键目标（无记录/音频轨返回 null）。 */
    data class ThumbTarget(val identityKey: String, val thumbUrl: String, val videoMime: String)

    fun currentThumbTarget(): ThumbTarget? {
        val rec = synchronized(stateLock) { current?.record } ?: return null
        if (rec.videoMime.trim().lowercase().startsWith("audio/")) return null
        val url = rec.lastResUrl.ifBlank { rec.pathOrUri }
        if (url.isBlank()) return null
        return ThumbTarget(PlayRecordPolicy.identityKey(rec), url, rec.videoMime)
    }

    /** 绑定最近一次成功 setUri 的 revision（供 SoapRouter / M3BrowseActivity 紧接 setUri 后调用）。 */
    fun bindRevision(uri: String, revision: Long) {
        synchronized(stateLock) {
            val rec = current?.record ?: return
            if (rec.lastResUrl == uri || rec.pathOrUri == uri || uri.endsWith(rec.pathOrUri)) {
                boundPlaybackRevision = revision
            }
        }
    }

    /** 首需接线（幂等，先到先得；调用方一律传 applicationContext——ReceiverService/NetworkActivity）。 */
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    /** HistoryStore 进程单例（双检 lazy；未 init=null，补写静默 no-op——渐进可用）。 */
    private val history: HistoryStore?
        get() {
            store?.let { return it }
            return synchronized(this) {
                store ?: appContext?.let { ctx -> HistoryStore(ctx).also { store = it } }
            }
        }

    /**
     * 进程级 HistoryStore 只读访问（W5 T5 历史页/主页卡片消费）：读取与补写共用同一
     * 进程单例（类 KDoc「禁各 Activity 独立 lazy 重复开库」的读侧兑现）。未 init=null
     * （渐进可用，调用侧诚实降级空列表）。读面（allByRecent/deleteById/clearAll）由
     * 调用侧在 daemon 线程 runBlocking 消费（suspend 契约），与补写 writeScope 不共享
     * 调度面——并发安全由 HistoryStore 的 withContext(IO)+Room 串行化保证（T2 KDoc）。
     */
    fun storeOrNull(): HistoryStore? = history

    /**
     * 续播起点查询（W5 T4；**强制输入①时序钉面**：播放入口在 [begin] **之前**单次
     * await——begin 的「先补写旧记录再换装」时序不可倒置，换装后再查会把新初稿当
     * 旧行）。按初稿身份查旧记录→[PlayRecordPolicy.shouldResume] 判门：true→旧记录
     * positionMs（续播起点）；false/无记录→0（既有零起点路径）。
     *
     * **resumeFromMs 只进 play 参数**（强制输入②）：初稿 record.positionMs 保持 0
     * 惰性不参与落库（T2 recordPosition 位置取独立参数）——查询结果只回填
     * RecordContext.resumeFromMs 供起播 intent/播放通道消费，落库面不读它。
     *
     * 并发披露（强制输入③）：writeScope limitedParallelism(1) 的「DB 步可交错、瞬时
     * 自愈」口径不涉本查询——begin 前单次执行无并发补写撞面，无需额外锁；查询到
     * begin 之间旧记录若被并发补写改位置，起点取查询时刻值即设计内（T3 披露的
     * ≤30s 窗口面）。store 未装配（进程早期未 init）→0、查询异常 catch→0 诚实降级
     * （渐进可用不炸，T3 同款纪律）。
     *
     * JVM 不可测面披露：查询依赖 Room（androidTest 面）；门判定本体
     * [PlayRecordPolicy.shouldResume] 已有 domain 单测覆盖（含 90% 严格小于边界）。
     *
     * **落库阈透传（T7 fix r1——①席 C 级发现修复）**：shouldResume 内嵌落库门与
     * flushNow 同用 [recordThresholdMs]（debug 构建 10s 短阈/release 正式阈 5 分钟）
     * ——debug 短阈落库（flushNow 过 10s 门）后重进续播查询若恒绑正式阈，则
     * 10s 级 debug 记录过不了续播门→resumeFromMs 恒 0→resume window 永不输出的
     * 结构性必挂面（T7 E2E 四组消费）；release 双门同阈不变，语义=「落库阈贯穿
     * 落库门与续播门」。本处=shouldResume 阈参全仓唯一 app 侧调用点（flushNow=
     * shouldRecord 阈参唯一调用点，两点同 helper 单一事实源）。
     */
    suspend fun resumeStartMsOf(record: PlayRecord): Long = try {
        val old = history?.findByIdentity(record)
        if (old != null && PlayRecordPolicy.shouldResume(old)) {
            old.positionMs
        } else {
            0L
        }
    } catch (t: Throwable) {
        Log.w(TAG, "resume lookup failed ${t.javaClass.simpleName}: ${t.message}")
        0L
    }

    /**
     * 播放入口换装（钩子③抢占挂点）：**先补写旧记录再换装**（「新播放前补写旧记录」
     * 计划钉面）——旧内容位置此刻仍在播放器缓存内可取；[ctx]=null 为 RTSP 等不落记录
     * 入口的终止语义（只补写+清槽，不安装新记录）。节拍基线同时重置：新内容起播后
     * 满 30s 才落第一笔（换装窗口内旧位置残值被 TRANSITIONING 闸+节拍基线双保险挡住）。
     */
    fun begin(ctx: RecordContext?) {
        flushNow("replace")
        synchronized(stateLock) {
            current = ctx
            boundPlaybackRevision = -1L
            lastWriteElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    /** 30s 节拍（钩子①）：时间闸判到窗满才补写（选型披露见类 KDoc）；无记录面早退。 */
    fun tickFlush() {
        val shouldFlush = synchronized(stateLock) {
            if (current == null) return@synchronized false
            SystemClock.elapsedRealtime() - lastWriteElapsedMs >= TICK_WRITE_INTERVAL_MS
        }
        if (shouldFlush) flushNow("tick")
    }

    /**
     * 事件补写（钩子②③④共用）：[origin] 入日志作来源标记。门序=记录存在 → TRANSITIONING
     * 闸 → shouldRecord（>=5 分钟正式阈；debug 构建降 10s）→ 串行 scope 异步写。
     */
    fun flushNow(origin: String) {
        val ctx: RecordContext
        val boundRev: Long
        val epochAtEnqueue: Long
        synchronized(stateLock) {
            ctx = current ?: return
            boundRev = boundPlaybackRevision
            epochAtEnqueue = clearEpoch.get()
        }
        val activeSession = CastBus.session
        // 若已被非 DLNA 会话（如 AirPlay）抢占接管，不再用旧上下文绕过闸门误写
        if (activeSession != null && activeSession !is DlnaReceiverSessionAdapter) return
        val dlna = (activeSession as? DlnaReceiverSessionAdapter)?.castSession
        if (dlna != null) {
            when (dlna.state) {
                TransportState.TRANSITIONING, TransportState.NO_MEDIA_PRESENT -> return
                else -> Unit
            }
            if (boundRev >= 0L && dlna.playbackRevision != boundRev) return
        }
        val port = CastBus.playerPort ?: return
        val pos = port.positionMs().coerceAtLeast(0)
        if (!PlayRecordPolicy.shouldRecord(pos)) return
        val dur = port.durationMs()
        val draft = ctx.record.copy(
            durationMs = if (dur > 0) dur else ctx.record.durationMs,
            lastPlayedAt = System.currentTimeMillis(),
        )
        synchronized(stateLock) {
            // 若期间已被 begin() 换装，丢弃旧补写以免把旧位置记入新基线
            if (current !== ctx) return
            lastWriteElapsedMs = SystemClock.elapsedRealtime()
        }
        writeScope.launch {
            try {
                if (clearEpoch.get() != epochAtEnqueue) return@launch
                val h = history ?: return@launch
                h.recordPosition(draft, pos)
                Log.i(TAG, "record pos=${pos}ms origin=$origin title=${draft.displayTitle}")
                recordWrittenListeners.forEach { listener -> runCatching { listener() } }
            } catch (t: Throwable) {
                Log.w(TAG, "record write failed origin=$origin ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }
}

package io.easebeam.airplay.session

import android.util.Log
import io.easebeam.airplay.AirPlayEngine
import io.easebeam.airplay.audio.AudioPipeline
import io.easebeam.airplay.audio.CoverArtCodec
import io.easebeam.airplay.discovery.AirPlayTxtRecords
import io.easebeam.airplay.render.MirrorPipeline
import io.easebeam.app.CastBus
import io.easebeam.app.live.AirPlaySlotPolicy
import io.easebeam.app.session.Channel
import io.easebeam.app.session.ReceiverSession
import io.easebeam.app.session.ReceiverSessionConfig
import io.easebeam.app.session.ReceiverSessionEvent
import io.easebeam.app.session.SessionStreamType
import io.easebeam.app.ui.cast.CastUiBus
import io.easebeam.app.ui.cast.CastUiState
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

/**
 * AirPlay 会话状态机（主 spec §3.2 / plan M6 Task E-1 步骤 1-3）——[ReceiverSession] 的
 * AirPlay 侧实现（B-1 ②席注记的归属 task）。单实例长驻（AirPlayService 装配创建），引擎
 * 事件驱动：
 *
 * ```
 * IDLE → CONNECTING(Starting，pair-verify 过) → NEGOTIATING(SETUP/流参数) → MIRRORING | AUDIO_ONLY
 *        ↘ 任意态 ← Ended → IDLE（落点按态分派：已连接断开/抢占→回主页+toast 原因；
 *          连接中取消/失败→回待机+toast——姊妹 UI §4.2 收窄口径）
 * ```
 *
 * ## 抢占/归并/去重（D-AP4+§3.2 C2/I-3）
 * - Starting 到达即经 [CastBus.claim] 判槽——判同键=**发送端 deviceid**
 *   （`Starting.deviceId`，与 B-2 披露的 claim 签名口径一致；plan 步骤 1「Starting→
 *   CONNECTING（CastBus.claim 判抢占/归并/去重）」字面）。
 * - 同 deviceid 重复 Starting（镜像 RTSP+RAOP 音频双连接重复发射，D-5 §5c 形态③）→
 *   **按已连接态吞并**（门卫③，I-3 归并窗）——不重 claim、不变更流型（后到通道并入既有
 *   逻辑会话，包路径共用 [dispatchPacket] 门）。
 * - 不同 deviceid 在任意非 IDLE 态到达 → 旧逻辑会话先行收敛（落点 GoHome+「已切换到新设备」）
 *   再接受新会话（**防御分支**——正常时序引擎先发旧连接 Ended 再发新 Starting，C 侧
 *   s_sess 单槽 conn_init 先于 SETUP；乱序/丢 Ended 时本分支兜底，语义与 D-AP4 一致）。
 * - 槽协议 MERGED 且本会话处于 IDLE = 槽内滞留自身上一代陈旧条目（ended→清槽延迟窗）——
 *   [CastBus.clearSlotIf] 身份清槽后重 claim（REPLACED_IDLE）。
 *
 * ## 三形态门卫（D-5 ②席后账 I-3 移交，m6-d5 evidence §5c——C 引擎 s_sess 全局单槽渗漏）
 * 1. **无 Starting 前导的 Ended 丢弃**：裸连接（OPTIONS 探针/端口扫描）经 conn_init/
 *    conn_destroy 产出 Ended 而逻辑会话不存在（IDLE）→ 原样丢弃（不落点不清槽）；
 * 2. **Ended reason 丢失兜底「客户端断开」**：nohold 第三连接 conn_init 清
 *    conn_reset_reason 可致旧 Ended 失 reason（载荷空白）→ 以「客户端断开」兜底；
 * 3. **Starting 重复按已连接态吞并**：见上（I-3）。
 *
 * ## 双模式包路径（挂账①，m6-d5 evidence §5c「PacketSink 三注记」——显式定义）
 * - **Fake 注入模式**：包经 [EngineEvents] 包回调（[EngineBridge.onVideoPacket]/
 *   [onAudioPacketAudio]）→ sealed 事件 → [onEvent] → [dispatchPacket]——仅服务 Fake
 *   （真引擎的 native 包从不走 listener，直通 PacketSink——T-D5 实况）。
 * - **真引擎模式**：构造注入 [packetSinkBridge]（生产=JniAirPlayEngine.setPacketSink 桥，
 *   由 AirPlayService 装配；Fake 注入=null）→ start 时 attach → 包直达 [dispatchPacket]。
 * - 两路汇聚于 [dispatchPacket] 单门：会话非活跃（IDLE/无 peer）即丢弃——陈帧/裸连接
 *   面零外泄。**[packetConsumer] 挂点默认装双路由**（E-2 起 video→[mirrorPipeline]；
 *   E-3 起 audio→[audioPipeline] AudioPipeline，plan E-2 字面「音频路由交 E-3」兑现）；
 *   测试可覆写（E-1 用例同款）。teardown 摘桥先于 engine.stop（挂账②，见 [submitStopOp]）。
 *
 * ## 通道事件分路（E-2 video 面+E-3 audio 面）
 * - StreamReady/StreamParams/VideoReset/Flush(VIDEO) 经 [onEvent] 处理器路由
 *   [mirrorPipeline]（事件类回调两模式同路——listener 必达，只有包有双路径）；活跃会话门
 *   与 E-1 handleChannelEvent 同口径（IDLE/无 peer 丢弃挂日志）。
 * - **StreamParams 活跃期重复到达合法**（旋转/亮屏同 codec 重发只触发
 *   video_report_size——v1.5 勘误）：MIRRORING 态照常路由（重建键=params 变化，
 *   去重在管线裁决器，不等 codec 事件）。
 * - **Flush(AUDIO) → [audioPipeline.onFlush]**（E-3——丢 AudioTrack 缓冲，M2① 挂点；
 *   Flush(VIDEO) 已归 E-2 同路径，勿重接——控制者注记）。
 *
 * ## 音频锚安装（E-3——plan「安装 audioAnchorNtp 锚」义务）
 * init 将 [audioPipeline.anchorNtpNs] 装入 [mirrorPipeline.audioAnchorNtp]——E-2 R7
 * 丢帧门基准在此激活：锚=AudioTrack 实际播放位映射本机 CLOCK_REALTIME ns 线（口径
 * 自裁披露：音频包时间戳=RTP 域，与 video ptsNtp 本机钟线无相关面，JNI 契约无运行时
 * RTP→NTP 换算 upcall——首包 ptsNtp 选项不可用，见 AudioPipeline.anchorNtpNs KDoc）。
 * 未起播返回 null=E-2 门冬眠（无锚不丢帧——E-2 字面）。
 *
 * ## UI 四态事件桥（E-4 终接线——plan E-4 步骤 1）
 * 状态迁移点向 [uiStatePoster]（默认=[CastUiBus.post]）投递 UI 四态——**消费侧桥**，状态机
 * 迁移语义零改动（红线「禁触碰 session 状态机」自守：只读迁移结果追加 post，不迁移不 post）：
 * - acceptClaim（CONNECTING 落定）→ post `Connecting(peer, addr=peerAddr ?: deviceId)`
 *   ——**addr 口径（M8 P-C 清偿——姊妹 spec v1.5 勘误①闭账）**：Starting.peerAddr=
 *   C 引擎 conn_init accept 面对端 IP（vendored patch 0005 签名扩展通道，上游回调面
 *   cls-only 无对端地址）；null=兼容路径（捕获失败/Fake 注入/AirPlaySessionDebugReceiver
 *   广播面不含 peerAddr）以 deviceId（发送端 MAC 形态）兜底展示；
 * - StreamParams 迁移 MIRRORING → post `Mirroring(peer)`；
 * - 首音频包迁移 AUDIO_ONLY（无元数据前导——RAOP 元数据晚于首帧常态）→ post
 *   `AudioOnly(peer, null, null, null)`（空元数据=UI 歌名/歌手隐行+光斑残影，诚实省略）；
 *   元数据路径（handleMetadata）E-3 已 post；
 * - Ended 落点 → 不自本类 post（[landingSink] 消费侧=服务桥，plan「Ended→按落点分派
 *   post(Idle) 或导航事件」——[uiLanding] 纯映射单点，AirPlayService 终接）。
 *
 * ## 元数据/封面链（E-3——plan 步骤 4）
 * onMetadata→会话状态更新（AUDIO_ONLY 流型守卫）→[uiStatePoster] 投递
 * [CastUiState.AudioOnly]（默认=CastUiBus.post——plan 字面接线点；E-1/E-2 期「CastUiBus
 * 本体零触碰」红线由本席 E-4 依 plan Files 面解除——post 无锁收口等见 CastUiBus KDoc）；
 * 封面 art 非空→单线程后台 executor 解码+像素预算
 * （[CoverArtCodec]，超限降采样后 post 主线程 Handler 交付）；art 空→null（UI 光斑
 * 残影兜底）。**M-2 红线：progress payload 禁解析**（C 侧已弃 audio_set_progress，
 * Kotlin 侧同样不解析；AudioOnly 载荷无 progress 字段——单测回归钉面）。
 *
 * ## 槽生命周期（spec §3.2「ended = 清槽」+ D5.1 token 化 + 挂账⑤⑥纪律）
 * - Ended（引擎断链/teardown）→ 落点分派 → **activeToken==0 守卫延迟清槽**（D5.1）：清槽
 *   闭包在引擎串行线程上按 `activeToken==0`（新逻辑会话未 claim）守卫 + endedToken
 *   身份+token 双条件 [CastBus.clearSlotIf]——restore 先清则本闭包 no-op（D5.1 ①）、
 *   T2 已 MERGED 刷新则旧 T1 闭包 no-op（⑦）——不在槽协议锁内同步再入 claim/clearSlot
 *   （挂账⑥，EngineEvents KDoc 纪律；claim 抢占路径槽将由 claim 重指派，身份检查天然跳过）。
 *   注：单测注入直通执行器时闭包内联执行（同一调用栈重入 Java 监视器锁可重入、且先清后
 *   由 claim 重指派，终态不变）——生产为引擎串行线程，纪律严格执行。
 *
 * ## 线程纪律（挂账⑥ + D5.1 锁序）
 * - 引擎级变更（setListener/attach/start/stop/清槽闭包）全部经 [engineOps] 串行执行器
 *   （生产=专用单线程；单测=直通）——调用方串行即无 stop-before-start 残窗（EngineEvents
 *   线程纪律段字面）；[teardown] 的状态收敛与 Ended 派发**同步**完成（ReceiverSession
 *   契约：返回前 Ended 必达），引擎停止为入队串行操作。
 * - 状态读写守 [smLock]；**禁持 [smLock] 调 CastBus**（槽锁序反转防线）。
 * - 锁序（D5.1 钉死）：`CastBus.slotLock → [stateGate] → [smLock]`——[stateGate] 护
 *   accepting/landing 投递与收敛全序；**禁持 [stateGate] 跨 CastBus.claim/clearSlotIf**
 *   （acceptClaim 在 claim 前后全部释放锁，见 [acceptClaim] 全序注释）。
 *
 * 纯 Kotlin 面（android.util.Log 除外，JVM 单测 returnDefaultValues 覆盖）；引擎只依赖
 * [AirPlayEngine] 接口——A10/A14 注入 [io.easebeam.airplay.FakeAirPlayEngine] 不经 JNI。
 */
class AirPlaySession(
    private val engine: AirPlayEngine,
    /** 引擎操作串行执行器（null=自建单线程 airplay-engine-ops；单测注入直通求确定性）。 */
    engineOps: Executor? = null,
    /**
     * 真引擎 setPacketSink 桥（挂账①双模式包路径——生产侧 AirPlayService 以
     * JniAirPlayEngine.setPacketSink 装配 attach/detach；Fake 注入=null 包走 EngineEvents）。
     */
    private val packetSinkBridge: PacketSinkBridge? = null,
    /**
     * 镜像解码管线（E-2——surface 直解/sync 丢帧/颜色键预案全在管线内；渲染目标
     * attach(surface) 归 E-4 接收页接线，§9-9 detach 同面）。默认自建真管线
     * （MediaCodec 面——构造零 Android 副作用，解码线程懒起+surface 门兜底）；
     * 单测注入 Fake-decoder 管线断言路由。
     */
    val mirrorPipeline: MirrorPipeline = MirrorPipeline(),
    /**
     * 音频解码管线（E-3——AAC-ELD/ALAC 按会话二选一+AudioTrack+播放位锚+Flush(AUDIO)
     * 丢缓冲；plan Files Create 面）。默认自建真管线（构造零 Android 副作用——解码线程
     * 懒起+首包才触 MediaCodec/AudioTrack）；单测注入 Fake factory 管线断言路由/锚。
     */
    val audioPipeline: AudioPipeline = AudioPipeline(),
) : ReceiverSession {

    /** 状态机相位（spec §32 图五态；SESSION_ENDED 为转移非驻留相）。 */
    enum class Phase { IDLE, CONNECTING, NEGOTIATING, MIRRORING, AUDIO_ONLY }

    /** 包载荷载体（引擎→管线汇聚面；[kind]=video type（实况恒 0）/audio RAOP ct；
     *  [codec]=sealed AudioPacket 事件路径携带（sink 路径为 null，ct→mime 映射归 E-3
     *  自建单点——m6-d5 §5c 注③）。 */
    class Packet(
        val isVideo: Boolean,
        val kind: Int,
        val codec: String?,
        val data: ByteArray,
        val timestamp: Long,
    )

    /**
     * setPacketSink 桥（真引擎模式注入面；挂账①）。[attach] 注册包处理器（引擎派发线程
     * 回调——禁解码/重对象，§2.2 线程模型）；[detach] 撤销注册（**teardown 先于 engine.stop
     * 调用**——挂账②：stop 的 packetQueue.clear 与 poll→deliver 竞态可漏 ≤1 陈帧给未摘除
     * sink，先摘桥即派发面无门）。
     */
    class PacketSinkBridge(
        val attach: ((Packet) -> Unit) -> Unit,
        val detach: () -> Unit,
    )

    /** Ended 落点分派（spec §3.2 按态收窄；E-1 服务面仅日志消费，E-4 接 CastUiBus/导航）。 */
    sealed class Landing {
        /** 已连接（MIRRORING/AUDIO_ONLY）断开/抢占 → 回主页 + toast 原因。 */
        data class GoHome(val reason: String) : Landing()

        /** 连接中（CONNECTING/NEGOTIATING——UI 四态无 NEGOTIATING 面，映射 Connecting）取消/失败 → 回待机 + toast。 */
        data class BackToIdle(val toast: String) : Landing()
    }

    /**
     * 落点 UI 处置（E-4 纯映射——plan E-4 步骤 1「Ended→按落点分派 post(Idle) 或导航事件」
     * 的单点翻译，JVM 单测面 [AirPlaySessionStateMachineTest]）：服务桥消费
     * `landingSink` → [uiLanding] → CastUiBus.post(Idle) + LandingNotice 派发。
     * [toastText]=null 表**用户主动发起**（BACK 取消/停止——本页本地面已 toast+finish，
     * 通知免重复派发=单 toast 纪律）；非 null=引擎/服务侧收敛，携带人读原因原文
     * （主 spec §3.2「toast 原因」字面——抢占 reason「已切换到新设备」与 toast 文案键同源）。
     */
    sealed class UiLanding {
        /** 回待机（连接中取消/失败；无导航——页面留守）。 */
        data class ToIdle(val toastText: String?) : UiLanding()

        /** 回主页（已连接断开/抢占——Activity 消费 toast+finish）。 */
        data class ToHome(val toastText: String?) : UiLanding()
    }

    private val engineOpsExecutor: Executor = engineOps
        ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "airplay-engine-ops").apply { isDaemon = true }
        }

    /** 封面 art 解码执行器（E-3/W4 挂账——**单线程后台，禁主线程**；守护线程零残留）。
     *  ExecutorService 型=[releaseRenderers] shutdown 面（E-3 ②席移交显式化——E-4 落）。 */
    private val artDecodeExecutor: java.util.concurrent.ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "airplay-art-decode").apply { isDaemon = true }
        }

    /** art 解码代次（新元数据递增——在途解码完成时 stale 守卫弃旧）。 */
    private val artSeq = AtomicLong(0)

    init {
        // E-3 锚安装（plan 义务——E-2 丢帧门基准激活）：音频播放位→MirrorPipeline R7 门。
        // null（未起播）=门冬眠全数渲染（E-2 字面「无锚不丢帧」）；契约四点见协调者注记/
        // AudioPipeline.anchorNtpNs KDoc（纳秒/本机 CLOCK_REALTIME 线/判定在 E-2 侧）。
        mirrorPipeline.audioAnchorNtp = { audioPipeline.anchorNtpNs() }
    }

    private val smLock = Any()

    private var phase: Phase = Phase.IDLE
    private var peerName: String? = null
    private var peerDeviceId: String? = null
    private var streamType: SessionStreamType? = null

    /**
     * 短临界区门（D5.1「AirPlay 逻辑会话 token 与槽安全」）：护 [accepting] 的翻转与
     * Ended/teardown 的收敛全序，并串行化 landing 与 Connecting 两类 UI 投递（全序——
     * acceptClaim 的 Connecting 与 handleEnded/teardown 的 landing 同门投递，观察者
     * 看到的顺序即投递顺序）。锁序纪律（钉死）：`CastBus.slotLock → stateGate → smLock`
     * ——禁持本门跨 `CastBus.claim`/`clearSlotIf`（claim 窗口⑥依赖锁全部释放后才入槽）。
     */
    private val stateGate = Any()

    /**
     * 当前活跃逻辑会话 token（D5.1）：companion 进程级 [Companion.nextSessionToken] 发放
     * （从 1 起，0=无活跃逻辑会话）。读写受 [smLock]（写全部发生在
     * stateGate→smLock 的 acceptClaim 校验/收敛临界区内）；延迟清槽闭包在引擎串行线程
     * 按 `synchronized(smLock)` 短读——token 是跨逻辑会话的槽身份凭据
     * （`CastBus.claim(token=)`/`clearSlotIf(, token)` 消费）。
     */
    private var activeToken: Long = 0L

    /**
     * 新连接接受门（D5.1）：[start] 最早置 true（幂等重臂——teardown 后网络切换/
     * 待机重启路径）；[teardown] 置 false——acceptClaim 校验以此拒绝 claim 前窗口的
     * 幽灵 Starting（不调用 claim，旧 DLNA 保持）。stateGate 守卫。
     */
    private var accepting = false

    /** 音频会话元数据快照（E-3——art 解码完成回填 post 用；smLock 守卫）。 */
    @Volatile private var metaTitle: String? = null
    @Volatile private var metaArtist: String? = null

    /** 引擎是否在跑（引擎串行线程独占写；[dispatchPacket] 门读）。 */
    @Volatile
    private var engineStarted = false

    /** 生命周期代次（start() 单调递增；按代次对 stop 去重，避免 teardown(A)->start->teardown(B) 丢 stop(B)）。 */
    private val lifecycleEpoch = AtomicLong(0L)

    /** 已入队 stop 的最新生命周期代次（-1=尚未入队）。 */
    private val queuedStopEpoch = AtomicLong(-1L)

    /**
     * 渲染面显式终止（E-4——E-3 ②席移交「artDecodeExecutor.shutdown()+双管线 release()
     * 接线显式化」）：封面解码执行器关停+镜像/音频管线 release（解码线程退出）。幂等
     * （release 管线自幂等；shutdown 后 execute 抛 RejectedExecutionException 由
     * [scheduleArtDecode] 防御面吞）。调用点=服务收敛（AirPlayService.teardownSynchronously
     * ——teardown("服务停止") 之后；进程级终止面，单会话 Ended 路径**不调**——管线存活
     * 供下一逻辑会话复用，见 [handleEnded] 两管线 onSessionEnded 分路）。
     *
     * **披露（E-3 ②席随批落一句）**：系统级 pause（设备休眠/系统静默期）下音频解码
     * daemon 线程可能长期滞留 AudioTrack 阻塞 write——本方法关停的执行器/管线线程均为
     * daemon，不阻进程退出；管线 release 的 Quit 指令在滞留 write 之后排队，收敛延迟
     * =一次 write 上限（预期内）。
     */
    fun releaseRenderers() {
        artDecodeExecutor.shutdown()
        mirrorPipeline.release()
        audioPipeline.release()
        Log.i(TAG, "renderers released (art executor + mirror/audio pipelines)")
    }

    /** Ended 落点分派钩子（E-4 终接线；E-1=AirPlayService 日志面）。 */
    @Volatile
    var landingSink: ((Landing) -> Unit)? = null

    /**
     * 逻辑会话终结通知（D5.1）：[handleEnded]/[teardown] 收敛完成后（捕获的
     * endedToken != 0）锁外调用。AirPlayService 装配侧经
     * [AirPlaySlotPolicy.shouldForwardEnded] 过滤（degraded/PREEMPTED/SERVICE_STOP
     * 不转发）后转 `AirPlayService.onSessionEnded` → ReceiverService.restoreDlnaSlot
     * （恢复矩阵：网络切换/用户取消/用户停止恢复 DLNA；PREEMPTED/服务停止不恢复）。
     * 消费侧禁阻塞（可能在 CastBus.claim 的 teardown 路径上被调）。
     */
    @Volatile
    var onLogicalEnded: ((session: AirPlaySession, token: Long, reason: String) -> Unit)? = null

    /**
     * 槽废弃通知（D5.1）：acceptClaim post-check 失败（claim 窗口⑥被 teardown 抢先
     * 收敛）且锁外 `CastBus.clearSlotIf(this, token)` 返回 true——槽原属本会话且已
     * 清空——时调用。AirPlayService 装配侧转
     * `onSessionEnded(session, token, REASON_CLAIM_ABORTED)`（不被 PREEMPTED 过滤，
     * 由槽空/服务存活守卫决定恢复）→ ReceiverService.restoreDlnaSlot。
     */
    @Volatile
    var onSlotAbandoned: ((session: AirPlaySession, token: Long) -> Unit)? = null

    /** 事件观察钩子（内部分派后原样回调；线程=事件到达线程，消费侧禁重活）。
     *  AirPlayService 消费 Ended 驱动待机重启/通知刷新；E-4 换 CastUiBus.post。 */
    @Volatile
    var eventObserver: ((ReceiverSessionEvent) -> Unit)? = null

    /**
     * UI 态投递缝（E-3 起——plan「CastUiBus.post(...))」字面接线点；E-4 终接全四态）：
     * 默认=[CastUiBus.post]（主线程 Handler 交付）；测试注入记录缝。投递面=Connecting
     * （E-4）/Mirroring（E-4）/AudioOnly（E-3 元数据路径+E-4 首包路径）三态——Idle 不自
     * 本缝投递（Ended 落点归 [landingSink] 消费侧服务桥，见 [uiLanding]）。
     */
    @Volatile
    var uiStatePoster: ((CastUiState) -> Unit)? = { CastUiBus.post(it) }

    /**
     * 包管线挂点（引擎派发线程回调，禁解码——§2.2 线程模型红线）。**默认装双路由**：
     * video→[mirrorPipeline]（E-2）；audio→[audioPipeline]（E-3——plan E-2 字面
     * 「音频路由交 E-3」兑现）。测试可覆写（E-1 用例/汇聚门断言同款）。
     */
    @Volatile
    var packetConsumer: ((isVideo: Boolean, kind: Int, codec: String?, data: ByteArray, timestamp: Long) -> Unit)? =
        { isVideo, kind, codec, data, ts -> routePacket(isVideo, kind, codec, data, ts) }

    /** 引擎操作失败上报（start rc!=0/异常；AirPlayService 报诊断面）。 */
    @Volatile
    var onError: ((detail: String) -> Unit)? = null

    // ------------------------------------------------------------ 观测面（诊断/单测）

    /** 当前相位快照（诊断/单测观测面）。 */
    fun phase(): Phase = synchronized(smLock) { phase }

    /** 当前逻辑会话发送端 deviceid（无活跃会话为 null；诊断观测面）。 */
    fun peerDeviceId(): String? = synchronized(smLock) { peerDeviceId }

    // ------------------------------------------------------------ ReceiverSession 三方法

    /**
     * 会话启动（引擎监听面拉起）：入队 start 操作——setListener（[EngineBridge]）→
     * 真引擎模式 attach [packetSinkBridge]（挂账①）→ engine.start(config)。幂等
     * （engineStarted 门）；失败经 [onError] 上报（不抛——引擎串行线程无同步消费方）。
     * teardown 后可重入（服务网络切换/待机重启路径）。
     *
     * D5.1：start 幂等且**最早**置 `accepting=true`（[stateGate] 内——teardown 置
     * false 后的重臂点，先于引擎操作入队，保证后续 Starting 可被 acceptClaim 接受）。
     */
    override fun start(config: ReceiverSessionConfig) {
        synchronized(stateGate) {
            accepting = true
            lifecycleEpoch.incrementAndGet()
            submitEngineOp {
                if (engineStarted) {
                    Log.d(TAG, "start: engine already running, skip")
                    return@submitEngineOp
                }
                engine.setListener(engineBridge)
                packetSinkBridge?.let { bridge -> bridge.attach { p -> dispatchPacket(p) } }
                try {
                    engine.start(config)
                    engineStarted = true
                    Log.i(TAG, "engine started portGroup=${config.portGroup}")
                } catch (t: Throwable) {
                    packetSinkBridge?.let { bridge -> bridge.detach() }
                    Log.w(TAG, "engine start failed: ${t.javaClass.simpleName}: ${t.message}")
                    onError?.invoke("engine start failed: ${t.message}")
                }
            }
        }
    }

    /**
     * 会话拆除（ReceiverSession 契约——**返回前同步收敛 Ended**；D5.1 teardown 固定
     * 顺序）：[stateGate] 内置 `accepting=false` 并做与 [handleEnded] 相同收敛
     * （捕获 endedToken、activeToken=0、清 phase/peer、landing 在 stateGate 内投递；
     * 管线释放与 artSeq++ 锁外），[stateGate] 内 ① [submitStopOp](stopEpoch) 入队引擎停止
     * （先摘 [packetSinkBridge] 再 engine.stop——挂账②；与 start 入队串行防跨线程旧 teardown
     * 抢排到新 start 后）；释放锁后固定顺序：
     * → ② `wasActive && endedToken != 0` 调 [onLogicalEnded]（服务装配侧经
     * [AirPlaySlotPolicy.shouldForwardEnded] 过滤）
     * → ③ `wasActive` 派发 `eventObserver(Ended(reason))`（**不走 [onEvent]**，避免
     * 重复 handleEnded；`wasActive=false` 只 ①）。
     * 延迟清槽闭包照常（activeToken==0 守卫 + endedToken 条件）。
     * 幂等：无活跃逻辑会话时不再收敛/派发（DlnaReceiverSessionAdapter 同款恰一次守卫），
     * stop 操作去重；reason 人读中文（「用户取消」M-1/「已切换到新设备」抢占/
     * [REASON_NETWORK_SWITCH] A15/[REASON_SERVICE_STOP]）。
     */
    override fun teardown(reason: String) {
        var wasActive = false
        var prior: Phase? = null
        var endedToken = 0L
        var stopEpoch: Long
        synchronized(stateGate) {
            accepting = false
            stopEpoch = lifecycleEpoch.get()
            synchronized(smLock) {
                wasActive = phase != Phase.IDLE || peerDeviceId != null
                if (wasActive) {
                    prior = phase
                    endedToken = activeToken
                    activeToken = 0L
                    phase = Phase.IDLE
                    peerName = null
                    peerDeviceId = null
                    streamType = null
                    metaTitle = null
                    metaArtist = null
                }
            }
            if (wasActive) {
                // landing 在 stateGate 内投递（与 acceptClaim 的 Connecting 全序）
                val r = reason.ifBlank { REASON_CLIENT_DISCONNECT }
                val landing: Landing = when (prior!!) {
                    Phase.MIRRORING, Phase.AUDIO_ONLY -> Landing.GoHome(r) // 已连接断开/抢占→回主页+toast 原因
                    else -> Landing.BackToIdle(r) // 连接中取消/失败→回待机+toast
                }
                Log.i(TAG, "session teardown: reason=\"$r\" prior=$prior landing=$landing token=$endedToken")
                landingSink?.invoke(landing)
            }
            submitStopOp(stopEpoch) // ①（stateGate 内与 start 入队串行，防跨线程旧 teardown 抢排到新 start 后）
        }
        if (wasActive) {
            // artSeq++ 先于释放并在 smLock 内执行，防新会话刚启动时旧封面异步解码串台
            synchronized(smLock) { artSeq.incrementAndGet() }
            mirrorPipeline.onSessionEnded()
            audioPipeline.onSessionEnded()
        }
        if (wasActive) {
            val r = reason.ifBlank { REASON_CLIENT_DISCONNECT }
            if (endedToken != 0L) onLogicalEnded?.invoke(this, endedToken, r) // ②（服务侧 policy 过滤）
            eventObserver?.invoke(ReceiverSessionEvent.Ended(r)) // ③（不走 onEvent）
            submitDelayedSlotClear(endedToken) // 延迟清槽闭包照常
        }
    }

    /** 事件上抛入口（I-1 字面）：引擎桥/sealed 驱动侧统一入口，内部分派后通知观察者。
     *  D5.1 门卫①：丢弃的 Ended 不通知 [eventObserver]；其它事件照旧通知。 */
    override fun onEvent(event: ReceiverSessionEvent) {
        var notifyObserver = true
        when (event) {
            is ReceiverSessionEvent.Starting -> handleStarting(event)
            is ReceiverSessionEvent.StreamReady -> handleStreamReady()
            is ReceiverSessionEvent.StreamParams -> handleStreamParams(event)
            is ReceiverSessionEvent.VideoPacket ->
                dispatchPacket(Packet(isVideo = true, kind = event.type, codec = null, data = event.data, timestamp = event.ptsNtp))
            is ReceiverSessionEvent.AudioPacket ->
                dispatchPacket(Packet(isVideo = false, kind = -1, codec = event.codec, data = event.data, timestamp = event.rtpTs))
            is ReceiverSessionEvent.Metadata -> handleMetadata(event)
            is ReceiverSessionEvent.Flush -> handleFlush(event.channel)
            is ReceiverSessionEvent.VideoReset -> handleVideoReset()
            is ReceiverSessionEvent.FeedbackTimeout -> handleFeedbackTimeout()
            is ReceiverSessionEvent.FormatQuery -> Unit // 同步问询在 EngineBridge 直答；sealed 形态仅 Fake 驱动面
            is ReceiverSessionEvent.Ended -> notifyObserver = handleEnded(event.reason)
        }
        if (notifyObserver) eventObserver?.invoke(event)
    }

    // ------------------------------------------------------------ 状态机内部分派

    /** Starting 判定（门卫③/防御抢占分支——先于 claim）。 */
    private fun handleStarting(event: ReceiverSessionEvent.Starting) {
        val decision = synchronized(smLock) {
            when {
                phase == Phase.IDLE && peerDeviceId == null -> Decision.ACCEPT_NEW
                peerDeviceId == event.deviceId -> Decision.DEDUP
                else -> Decision.SWITCH
            }
        }
        when (decision) {
            Decision.DEDUP -> {
                // 门卫③：Starting 重复按已连接态吞并（I-3 归并窗；后到通道并入既有逻辑会话）
                Log.d(TAG, "Starting dedup (guard-3): id=${event.deviceId} phase=${phase()} swallowed")
                return
            }
            Decision.SWITCH ->
                // 防御分支：不同 deviceid 非法到达=立即抢占语义（D-AP4）——旧逻辑会话先收敛
                // （正常时序引擎先发旧 Ended，此处为乱序/丢 Ended 兜底）
                onEvent(ReceiverSessionEvent.Ended(REASON_PREEMPTED))
            Decision.ACCEPT_NEW -> Unit
        }
        acceptClaim(event)
    }

    /**
     * claim 判槽入槽（D5.1 acceptClaim 全序）：
     * ① [stateGate]→[smLock] 校验（accepting && IDLE 且无 peer）并写新 token
     * （[Companion.nextSessionToken] 从 1 起）/CONNECTING/peer；
     * ② 释放锁后短复检 `accepting && activeToken==token && phase==CONNECTING`——不成立
     * 直接 return（claim 前窗口被 teardown 抢先收敛：不调用 claim，旧 DLNA 保持）；
     * ③ 成立释放全部锁调 `CastBus.claim(this, deviceId, reason=PREEMPT_REASON_SWITCH,
     * token=token)`（**不持 stateGate 跨 claim**——锁序纪律；MERGED 同实例=CastBus 原子
     * 刷 slotToken，不 teardown 不改槽）；
     * ④ 复检 `activeToken==token && phase==CONNECTING`：ok 则在 stateGate 内投递
     * `uiStatePoster(Connecting)`（与 landing 全序）；否则锁外
     * `CastBus.clearSlotIf(this, token)`，仅返回 true（槽原属于我们且已清空）才
     * [onSlotAbandoned] → ReceiverService.restoreDlnaSlot 恢复 DLNA（claim 窗口⑥）。
     */
    private fun acceptClaim(event: ReceiverSessionEvent.Starting) {
        // ① 校验并写新 token/CONNECTING/peer
        val token: Long = synchronized(stateGate) {
            synchronized(smLock) {
                if (!accepting || phase != Phase.IDLE || peerDeviceId != null) {
                    Log.d(TAG, "acceptClaim rejected: accepting=$accepting phase=$phase peer=$peerDeviceId")
                    return
                }
                val t = nextSessionToken.incrementAndGet()
                activeToken = t
                phase = Phase.CONNECTING
                peerName = event.peerName
                peerDeviceId = event.deviceId
                streamType = event.streamType
                t
            }
        }
        // ② 释放锁后短复检（claim 前窗口：teardown 已收敛则放弃——旧 DLNA 保持）
        val preCheck = synchronized(stateGate) {
            synchronized(smLock) { accepting && activeToken == token && phase == Phase.CONNECTING }
        }
        if (!preCheck) {
            Log.d(TAG, "acceptClaim pre-claim recheck failed — skip claim (slot untouched)")
            return
        }
        // ③ 释放全部锁调 CastBus.claim（token 化；MERGED 同实例原子刷 slotToken）
        val result = CastBus.claim(this, event.deviceId, reason = CastBus.PREEMPT_REASON_SWITCH, token = token)
        // ④ post-check（claim 窗口⑥：teardown 落在 claim 期间 → clearSlotIf → onSlotAbandoned）
        val postCheck = synchronized(stateGate) {
            synchronized(smLock) {
                if (activeToken == token && phase == Phase.CONNECTING) {
                    // E-4 UI 桥：CONNECTING 落定→Connecting 态——addr=peerAddr ?: deviceId
                    // （M8 P-C 清偿：peerAddr=C 引擎 conn_init accept 面对端 IP，patch 0005
                    // 通道；null=兼容路径兜底 deviceId）。stateGate 内投递——与 landing 全序。
                    uiStatePoster?.invoke(CastUiState.Connecting(event.peerName, event.peerAddr ?: event.deviceId))
                    true
                } else {
                    false
                }
            }
        }
        if (postCheck) {
            Log.i(
                TAG,
                "session connecting: peer=${event.peerName} id=${event.deviceId} " +
                    "addr=${event.peerAddr ?: "-"} type=${event.streamType} claim=$result token=$token",
            )
            return
        }
        Log.w(TAG, "claim window aborted (post-check failed) — clearSlotIf ours: token=$token claim=$result")
        if (CastBus.clearSlotIf(this, token)) {
            // 槽原属我们且已清空 → onSlotAbandoned → ReceiverService.restoreDlnaSlot 恢复 DLNA
            onSlotAbandoned?.invoke(this, token)
        }
    }

    /** StreamReady（SETUP 完成，镜像路径）→ NEGOTIATING；E-2 分路通知 MirrorPipeline。 */
    private fun handleStreamReady() {
        val active = synchronized(smLock) {
            if (phase == Phase.CONNECTING && streamType == SessionStreamType.MIRRORING) {
                phase = Phase.NEGOTIATING
                Log.d(TAG, "phase CONNECTING -> NEGOTIATING (mirror stream ready)")
            }
            peerDeviceId != null
        }
        if (active) mirrorPipeline.onStreamReady()
    }

    /**
     * StreamParams（镜像协商完成）→ MIRRORING（落点按 streamType——D-AP9 fps=30 白名单面）；
     * E-2 分路 MirrorPipeline（MediaFormat 依据）。**活跃期重复到达合法**（旋转/亮屏同 codec
     * 重发只触发 video_report_size——v1.5 勘误）：MIRRORING 态照常路由，重建键=params 变化
     * （去重在管线裁决器，不等 codec 事件）。
     */
    private fun handleStreamParams(event: ReceiverSessionEvent.StreamParams) {
        var announceMirror: String? = null
        var expectedToken = 0L
        val active = synchronized(smLock) {
            val isActive = peerDeviceId != null
            if (isActive && (phase == Phase.CONNECTING || phase == Phase.NEGOTIATING) &&
                streamType == SessionStreamType.MIRRORING
            ) {
                phase = Phase.MIRRORING
                announceMirror = peerName // E-4 UI 桥：MIRRORING 落定→Mirroring 态（锁内取名防读撕裂）
                expectedToken = activeToken
                Log.i(TAG, "phase -> MIRRORING (${event.width}x${event.height}@${event.fps})")
            }
            isActive
        }
        announceMirror?.let { name ->
            synchronized(stateGate) {
                val stillSame = synchronized(smLock) { activeToken == expectedToken && phase == Phase.MIRRORING }
                if (stillSame) uiStatePoster?.invoke(CastUiState.Mirroring(name))
            }
        }
        if (!active) {
            Log.d(TAG, "StreamParams dropped (no active session)")
            return
        }
        mirrorPipeline.onStreamParams(event.width, event.height, event.fps)
    }

    /**
     * 元数据（RAOP）——AUDIO_ONLY 态进入判据之一（首元数据/首帧先到者生效）；E-3 起
     * 会话状态更新+UI 投递+封面 art 解码链（plan 步骤 4 全项）。**M-2 红线：progress
     * payload 禁解析**（C 侧已弃 audio_set_progress；本面只消费 title/artist/art 三键）。
     */
    private fun handleMetadata(event: ReceiverSessionEvent.Metadata) {
        var deliverNow: CastUiState.AudioOnly? = null
        var scheduleArt: ByteArray? = null
        var expectedToken = 0L
        synchronized(smLock) {
            if (streamType == SessionStreamType.AUDIO_ONLY &&
                (phase == Phase.CONNECTING || phase == Phase.NEGOTIATING)
            ) {
                phase = Phase.AUDIO_ONLY
                Log.i(TAG, "phase -> AUDIO_ONLY (first metadata)")
            }
            if (streamType == SessionStreamType.AUDIO_ONLY &&
                phase == Phase.AUDIO_ONLY && peerDeviceId != null
            ) {
                // 会话状态更新（E-3）——快照供 art 解码回填 post
                metaTitle = event.title
                metaArtist = event.artist
                expectedToken = activeToken
                deliverNow = CastUiState.AudioOnly(
                    peer = peerName ?: "",
                    title = event.title,
                    artist = event.artist,
                    art = null, // art 走后台 executor 解码链回填（见 scheduleArtDecode）
                )
                scheduleArt = event.art?.takeIf { it.isNotEmpty() }
            }
        }
        deliverNow?.let { state ->
            val posted = synchronized(stateGate) {
                val stillSame = synchronized(smLock) { activeToken == expectedToken && phase == Phase.AUDIO_ONLY }
                if (stillSame) {
                    uiStatePoster?.invoke(state) // 默认 CastUiBus.post（主线程 Handler 交付）
                    true
                } else {
                    false
                }
            }
            if (!posted) return@let
            Log.d(
                TAG,
                "metadata posted: title=${event.title} artist=${event.artist} art=${event.art?.size ?: 0}B",
            )
            scheduleArtDecode(scheduleArt, expectedToken)
        }
    }

    /**
     * 封面 art 解码链（E-3/W4 挂账——**单线程后台 executor 解码，禁主线程**）：
     * art 非空→[CoverArtCodec.decodeToPayload]（像素预算=目标视图尺寸×2 上限
     * [CoverArtCodec.DEFAULT_BUDGET_PX]，超限降采样）→stale 守卫（新元数据已到/会话
     * 已收敛即弃）→[uiStatePoster] 主线程交付（预算内字节回填 post）；解码失败→null
     * （UI 光斑残影兜底——姊妹 spec §4.2 音频行）。art 空=不入链（首投递已 art=null）。
     */
    private fun scheduleArtDecode(art: ByteArray?, expectedToken: Long) {
        if (art == null) return
        val seq = artSeq.incrementAndGet()
        val budgetPx = CoverArtCodec.DEFAULT_BUDGET_PX
        try {
            artDecodeExecutor.execute {
                val payload = runCatching { CoverArtCodec.decodeToPayload(art, budgetPx) }
                    .onFailure {
                        Log.w(TAG, "cover art decode failed: ${it.javaClass.simpleName}: ${it.message}")
                    }
                    .getOrNull() // 解码失败→null（残影兜底）
                if (seq != artSeq.get()) return@execute // 陈旧 art（新元数据已到）——弃
                synchronized(stateGate) {
                    val state = synchronized(smLock) {
                        if (seq != artSeq.get() || activeToken != expectedToken ||
                            phase != Phase.AUDIO_ONLY || peerDeviceId == null
                        ) {
                            null
                        } else {
                            CastUiState.AudioOnly(peerName ?: "", metaTitle, metaArtist, payload)
                        }
                    } ?: return@synchronized
                    uiStatePoster?.invoke(state)
                    Log.i(TAG, "cover art delivered: ${payload?.size ?: 0}B budget=${budgetPx}px seq=$seq")
                }
            }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "art executor rejected — skip（守护 executor 不预期拒绝，防御面）")
        }
    }

    /**
     * Flush 分路（I-终1——E-2 video 面+E-3 audio 面）：活跃会话门（IDLE 丢弃挂日志）后，
     * VIDEO→[mirrorPipeline.onVideoFlush]（镜像丢帧挂点——E-2 已接线，勿重接）；AUDIO→
     * [audioPipeline.onFlush]（丢 AudioTrack 缓冲，M2① 挂点——E-3 兑现）。
     */
    private fun handleFlush(channel: Channel) {
        val active = synchronized(smLock) { phase != Phase.IDLE && peerDeviceId != null }
        if (!active) {
            Log.d(TAG, "Flush($channel) dropped (no active session)")
            return
        }
        when (channel) {
            Channel.VIDEO -> mirrorPipeline.onVideoFlush()
            Channel.AUDIO -> audioPipeline.onFlush()
        }
    }

    /** VideoReset（镜像流重置——重建解码器不拆会话）：活跃会话门后路由 MirrorPipeline（E-2）。 */
    private fun handleVideoReset() {
        val active = synchronized(smLock) { phase != Phase.IDLE && peerDeviceId != null }
        if (!active) {
            Log.d(TAG, "VideoReset dropped (no active session)")
            return
        }
        mirrorPipeline.onVideoReset()
    }

    /**
     * 包分派路由（[packetConsumer] 默认实现——E-2 video+E-3 audio 双路由）：video→
     * [mirrorPipeline.onVideoPacket]；audio→[audioPipeline.onAudioPacket]（管线入队门，
     * 回调线程禁解码；codec 双路径收敛在管线——sealed 事件路径带名/sink 路径 ct 查表）。
     */
    private fun routePacket(isVideo: Boolean, kind: Int, codec: String?, data: ByteArray, timestamp: Long) {
        if (isVideo) {
            mirrorPipeline.onVideoPacket(kind, data, timestamp)
        } else {
            audioPipeline.onAudioPacket(kind, codec, data, timestamp)
        }
    }

    /** 反馈超时（§3.5：连缺 15 次→会话 ended——终结判定落本状态机，引擎不拆连接）。 */
    private fun handleFeedbackTimeout() {
        val active = synchronized(smLock) { phase != Phase.IDLE && peerDeviceId != null }
        if (active) {
            // 以 Ended("反馈超时") 收敛；随后的 conn_destroy Ended 由门卫①丢弃
            onEvent(ReceiverSessionEvent.Ended(REASON_FEEDBACK_TIMEOUT))
        }
    }

    /** 包汇聚单门（挂账①双模式汇聚点）：非活跃丢弃；AUDIO_ONLY 首帧态迁移；管线挂点。 */
    private fun dispatchPacket(packet: Packet) {
        var announceAudioPeer: String? = null
        var expectedToken = 0L
        val active = synchronized(smLock) {
            val isLive = phase != Phase.IDLE && peerDeviceId != null
            if (isLive && !packet.isVideo &&
                streamType == SessionStreamType.AUDIO_ONLY &&
                (phase == Phase.CONNECTING || phase == Phase.NEGOTIATING)
            ) {
                phase = Phase.AUDIO_ONLY
                announceAudioPeer = peerName // E-4 UI 桥：迁移即投递（锁内取名防读撕裂）
                expectedToken = activeToken
                Log.i(TAG, "phase -> AUDIO_ONLY (first audio packet)")
            }
            isLive
        }
        // E-4 UI 桥：首音频包迁移（在 stateGate 内复查同会话 token 后再投递，防 teardown 后复活 UI）
        announceAudioPeer?.let { name ->
            synchronized(stateGate) {
                val stillSame = synchronized(smLock) { activeToken == expectedToken && phase == Phase.AUDIO_ONLY }
                if (stillSame) uiStatePoster?.invoke(CastUiState.AudioOnly(name, null, null, null))
            }
        }
        if (!active) return
        packetConsumer?.invoke(packet.isVideo, packet.kind, packet.codec, packet.data, packet.timestamp)
    }

    /**
     * Ended 收敛（引擎断链/teardown/防御抢占共用单路；D5.1 handleEnded 全序）：
     * `stateGate→smLock` 门卫①收敛（捕获 endedToken、activeToken=0、phase/peer 清空、
     * landing 在 stateGate 内投递；门卫②reason 兜底）→ 管线释放与 artSeq++ 锁外 →
     * `endedToken != 0` 调 [onLogicalEnded] → 延迟清槽闭包（`activeToken==0` 守卫 +
     * endedToken 条件清槽——D5.1 ①③⑦）。返回 accepted：门卫①丢弃返回 false
     * （[onEvent] 不通知 [eventObserver]）。
     */
    private fun handleEnded(rawReason: String): Boolean {
        var prior: Phase? = null
        var endedToken = 0L
        synchronized(stateGate) {
            synchronized(smLock) {
                val current = phase
                if (current == Phase.IDLE && peerDeviceId == null) {
                    // 门卫①：无 Starting 前导（裸连接渗漏）——丢弃
                    Log.d(TAG, "Ended discarded (guard-1, no Starting preamble): \"$rawReason\"")
                    return false
                }
                prior = current
                endedToken = activeToken
                activeToken = 0L
                phase = Phase.IDLE
                peerName = null
                peerDeviceId = null
                streamType = null
                metaTitle = null
                metaArtist = null
                artSeq.incrementAndGet()
            }
            // landing 在 stateGate 内投递（与 acceptClaim 的 Connecting 全序）
            val reason = rawReason.ifBlank { REASON_CLIENT_DISCONNECT } // 门卫②：reason 丢失兜底
            val landing: Landing = when (prior!!) {
                Phase.MIRRORING, Phase.AUDIO_ONLY -> Landing.GoHome(reason) // 已连接断开/抢占→回主页+toast 原因
                else -> Landing.BackToIdle(reason) // 连接中取消/失败→回待机+toast（NEGOTIATING 映射 Connecting）
            }
            Log.i(TAG, "session ended: reason=\"$reason\" prior=$prior landing=$landing token=$endedToken")
            landingSink?.invoke(landing)
        }
        val reason = rawReason.ifBlank { REASON_CLIENT_DISCONNECT }
        // E-2 分路：镜像解码器释放（管线存活——下一逻辑会话全新协商；surface 生命周期归 E-4 detach）
        mirrorPipeline.onSessionEnded()
        // E-3 分路：音频解码器+AudioTrack 释放、二选一重臂；在途 art 解码已在 smLock 内翻代
        audioPipeline.onSessionEnded()
        // D5.1：endedToken != 0 调 onLogicalEnded（服务装配侧经 shouldForwardEnded 过滤后恢复 DLNA）
        if (endedToken != 0L) onLogicalEnded?.invoke(this, endedToken, reason)
        submitDelayedSlotClear(endedToken)
        return true
    }

    /**
     * 延迟清槽闭包（ended=清槽 spec §3.2 + D5.1 延迟守卫）：入队引擎串行线程（挂账⑥——
     * 禁槽锁内同步再入 claim/clearSlot），执行时按 `activeToken==0` 守卫（新逻辑会话
     * 已 claim 即跳过——D5.1 ③ AirPlay→AirPlay / ⑦ MERGED 刷新窗），清槽按 endedToken
     * 身份+token 双条件（D5.1 ①⑦：restore 先清时本闭包 no-op 不误清恢复出的 DLNA 槽；
     * T2 已刷新 slotToken 时旧 T1 闭包 no-op）。
     */
    private fun submitDelayedSlotClear(endedToken: Long) {
        submitEngineOp {
            val idle = synchronized(smLock) { activeToken == 0L }
            if (!idle) return@submitEngineOp
            if (endedToken != 0L) {
                CastBus.clearSlotIf(this@AirPlaySession, endedToken)
            } else {
                CastBus.clearSlotIf(this@AirPlaySession)
            }
        }
    }

    // ------------------------------------------------------------ 引擎串行操作面

    /**
     * 引擎串行操作面（服务级复合流程入口——如网络切换的 PortGate 重跑）：op 在
     * [engineOpsExecutor] 上与 start/stop 操作全序执行（挂账⑥调用方串行纪律）。
     * 生产序（A15）：teardown（入队 stop）→ 本入口（入队 portgate）→ start（入队重启）。
     */
    fun postEngineOp(op: () -> Unit) = submitEngineOp(op)

    /** 引擎操作入队（串行执行器；拒绝态=独立兜底线程，终态收尾语义）。 */
    private fun submitEngineOp(op: () -> Unit) {
        try {
            engineOpsExecutor.execute(op)
        } catch (_: RejectedExecutionException) {
            Thread {
                try {
                    op()
                } catch (t: Throwable) {
                    Log.w(TAG, "engine op failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }.apply {
                isDaemon = true
                name = "airplay-engineops-fallback"
                start()
            }
        }
    }

    /** stop 操作（挂账②次序钉点：先摘 sink 桥再 engine.stop；按代次去重防丢 stop）。 */
    private fun submitStopOp(epoch: Long) {
        while (true) {
            val prev = queuedStopEpoch.get()
            if (prev >= epoch) return
            if (queuedStopEpoch.compareAndSet(prev, epoch)) break
        }
        submitEngineOp {
            if (!engineStarted) return@submitEngineOp
            packetSinkBridge?.let { bridge -> bridge.detach() } // 挂账②：派发无门竞态——先摘桥（≤1 陈帧防线）
            engineStarted = false
            try {
                engine.stop()
                Log.i(TAG, "engine stopped")
            } catch (t: Throwable) {
                Log.w(TAG, "engine stop threw: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    // ------------------------------------------------------------ 引擎上行桥（§2.2 上行表 → sealed 事件）

    /**
     * 引擎回调 → sealed 事件映射（载荷同源 [io.easebeam.airplay.FakeAirPlayEngine.dispatch]
     * 映射表）。**包回调仅服务 Fake 注入模式**（挂账①）：真引擎 native 包直通 PacketSink
     * 桥，从不进本 listener；本桥包回调照实现（契约面完整+防御路由同一汇聚门）。
     */
    private val engineBridge: io.easebeam.airplay.EngineEvents = object : io.easebeam.airplay.EngineEvents {
        override fun onSessionStarting(name: String, deviceId: String, streamType: SessionStreamType, peerAddr: String?) {
            // peerAddr 只读透传（M8 P-C——G5 载荷扩展，状态机判定面仍按 deviceId）
            onEvent(ReceiverSessionEvent.Starting(name, deviceId, streamType, peerAddr))
        }

        override fun onMirrorStreamReady() = onEvent(ReceiverSessionEvent.StreamReady)

        override fun onVideoPacket(type: Int, data: ByteArray, ptsNtp: Long) {
            onEvent(ReceiverSessionEvent.VideoPacket(type, data, ptsNtp))
        }

        override fun onAudioPacket(codec: String, data: ByteArray, rtpTs: Long) {
            onEvent(ReceiverSessionEvent.AudioPacket(codec, data, rtpTs))
        }

        override fun onMetadata(title: String?, artist: String?, album: String?, art: ByteArray?) {
            onEvent(ReceiverSessionEvent.Metadata(title, artist, album, art))
        }

        override fun onFeedbackTimeout() = onEvent(ReceiverSessionEvent.FeedbackTimeout)

        override fun onSessionEnded(reason: String) = onEvent(ReceiverSessionEvent.Ended(reason))

        override fun onAudioFlush() = onEvent(ReceiverSessionEvent.Flush(Channel.AUDIO))

        override fun onVideoFlush() = onEvent(ReceiverSessionEvent.Flush(Channel.VIDEO))

        override fun onVideoReset() = onEvent(ReceiverSessionEvent.VideoReset)

        override fun onStreamParams(width: Int, height: Int, fps: Int) {
            onEvent(ReceiverSessionEvent.StreamParams(width, height, fps))
        }

        /** 静态应答（I7 全量声明，单点=[AirPlayTxtRecords.RAOP_CN]——与 TXT cn 键同源）。 */
        override fun onAudioFormatQuery(): String = AirPlayTxtRecords.RAOP_CN
    }

    /** Starting 判定枚举（内部）。 */
    private enum class Decision { ACCEPT_NEW, DEDUP, SWITCH }

    companion object {
        private const val TAG = "airplay-session"

        /**
         * 进程级逻辑会话 token 发放器（D5.1）：`AtomicLong` 从 1 起（`incrementAndGet()`
         * 首值 1；0=CastBus 空槽哨兵不发放）。AirPlayService 跨逻辑会话复用同一
         * AirPlaySession 实例（服务重启才新建实例），**不以对象身份作会话身份**——
         * token 是逻辑会话唯一凭据（`CastBus.claim(token=)`/`clearSlotIf(, token)`
         * 消费；服务重建后旧实例 token 天然失效，D5.1 ④）。
         */
        val nextSessionToken = AtomicLong(0L)

        /** [Landing]→[UiLanding] 翻译（纯函数；用户发起 reason 判别单点）。companion 面——服务桥/单测静态可达。 */
        fun uiLanding(landing: Landing): UiLanding = when (landing) {
            is Landing.BackToIdle ->
                UiLanding.ToIdle(landing.toast.takeUnless { it == REASON_USER_CANCEL })
            is Landing.GoHome ->
                UiLanding.ToHome(landing.reason.takeUnless { it == REASON_USER_STOP })
        }

        /** 门卫②兜底 reason（m6-d5 §5c 形态②字面）。 */
        const val REASON_CLIENT_DISCONNECT = "客户端断开"

        /** 防御抢占分支收敛 reason（spec §3.2 抢占 toast 文案同源）。 */
        const val REASON_PREEMPTED = CastBus.PREEMPT_REASON_SWITCH

        /** §3.5 反馈超时收敛 reason（人读中文）。 */
        const val REASON_FEEDBACK_TIMEOUT = "反馈超时"

        /** M-1 连接中 BACK=取消会话 reason（plan E-4 步骤 2 字面；uiLanding 判别键）。 */
        const val REASON_USER_CANCEL = "用户取消"

        /** M-1 已连接 BACK=停止会话 reason（plan E-4 步骤 2 字面；uiLanding 判别键）。 */
        const val REASON_USER_STOP = "用户停止"

        /** D5.1 网络切换 reason（AirPlayService.performNetworkSwitch teardown 同源字面）。 */
        const val REASON_NETWORK_SWITCH = "网络切换"

        /**
         * D5.1 服务停止 reason。**alias [AirPlaySlotPolicy.REASON_SERVICE_STOP]**（单源
         * 字面，避免双 const 漂移——A3b.2 交接②）；恢复矩阵否定集成员（shouldForwardEnded/
         * shouldRestore 均不恢复）。
         */
        const val REASON_SERVICE_STOP = AirPlaySlotPolicy.REASON_SERVICE_STOP

        /**
         * D5.1 内部 reason：acceptClaim claim 窗口取消（post-check 失败清槽后的恢复
         * 通道——经 [AirPlaySlotPolicy.shouldForwardEnded]/shouldRestore 时**不**被
         * PREEMPTED 过滤，由槽空/服务存活守卫决定恢复）。
         */
        const val REASON_CLAIM_ABORTED = "claim窗口取消"
    }
}

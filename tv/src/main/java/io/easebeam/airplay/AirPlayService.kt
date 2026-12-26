package io.easebeam.airplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.easebeam.airplay.discovery.NsdServiceManager
import io.easebeam.airplay.network.AirPlayDiagnostics
import io.easebeam.airplay.network.AirPlayIdentity
import io.easebeam.airplay.network.PortGate
import io.easebeam.airplay.session.AirPlaySession
import io.easebeam.app.CastBus
import io.easebeam.app.Prefs
import io.easebeam.app.ReceiverService
import io.easebeam.app.live.AirPlaySlotPolicy
import io.easebeam.app.ui.cast.CastUiBus
import io.easebeam.app.ui.cast.CastUiState
import io.easebeam.app.ui.cast.M3CastActivity
import io.easebeam.app.session.ReceiverSession
import io.easebeam.app.session.ReceiverSessionConfig
import io.easebeam.app.session.ReceiverSessionEvent
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * AirPlay 前台服务（主 spec §1.1/§1.2 M4 / plan M6 Task E-1 步骤 4）：PortGate 自检 →
 * NsdServiceManager 双服务注册 → 引擎 start（经 [AirPlaySession]）——由 ReceiverService
 * **装配末尾拉起**（同 autoStart 闸门同生命周期：BootReceiver 只启 ReceiverService 的现状
 * 不动，AirPlay 生命周期随宿主服务）。
 *
 * ## 服务接线五点（M4 逐条）
 * 1. ReceiverService 装配末尾 `AirPlayService.start(context)`（同 autoStart 闸门）；
 * 2. 前台通知**并入 CHANNEL_RUNTIME**（同渠道同通知 id=[ReceiverService.FOREGROUND_NOTIF_ID]，
 *    单通知双能力描述——禁第二条常驻通知，plan E-1 红线）；
 * 3. MulticastLock 由 [NsdServiceManager] 专用持有（tag `easebeam-airplay`，与 M1 "easebeam"
 *    键并列——spec §1.2），本服务不重复持锁；
 * 4. `onTaskRemoved`/崩溃收敛顺序=**AirPlayService 先 teardown 再 ReceiverService**
 *    （ReceiverService.teardownComponents 首步 [Companion.teardownNow] 同步收敛，M4 顺序
 *    由调用序结构化保证；本服务自身 onTaskRemoved/onDestroy 幂等兜底）；
 * 5. NetWatcher `onNetworkChanged` 消费（T-C3 通道）：会话 teardown（「网络切换」）→
 *    PortGate 重跑（**引擎等价工厂**，挂账④——TIME_WAIT 残面不误禁，m6-d5 §7-3 移交口径）
 *    → 引擎重启 → mDNS 重注册（A15）；
 * 6. **会话页面拉起**（E-5 修正案扩项 7——姊妹 spec §3.3「AirPlay 逻辑会话建立即全屏」）：
 *    uiStatePoster 桥 Connecting/Mirroring→[pullUpCastPage]（startActivity 主路径；
 *    app 无可见窗时 API 29+ FSI 全屏意图通知兜底/29- 前台服务直启）——真机会话建立
 *    页面自动全屏（A7/A8 真机走查前置条件）。
 *
 * ## loadLibrary 失败容错（挂账⑦，B-3 ②席）
 * [JniAirPlayEngine] 为 object 单例，`System.loadLibrary` 在其 init——首引用抛
 * ExceptionInInitializerError/UnsatisfiedLinkError 时**降级不崩**：诊断面
 * [AirPlayDiagnostics.reportEngineUnavailable] + 服务保持前台（DLNA 不受影响），
 * 跳过注册与引擎拉起（degraded 态，网络切换/待机重启全部 no-op）。
 *
 * ## 线程模型
 * - `airplay-lifecycle` 单线程执行器：assemble/网络切换/teardown 串行（沿 M1 回调→生命周期
 *   线程模式）；NetWatcher onNetworkChanged 回调（net-watch 线程）经 submitLifecycle 投递；
 * - AirPlaySession 自持引擎操作串行线程（airplay-engine-ops，见其类 KDoc 挂账⑥）；
 * - 通知刷新/诊断观察者回调在主线程（AirPlayDiagnostics 主 Handler 投递）。
 *
 * ## 诊断订阅配对（C-2 ②席挂账——循 CastUiBus lifecycle 模式）
 * [AirPlayDiagnostics.addObserver] 在 onCreate 注册、onDestroy **配对 removeObserver**；
 * 观察者仅刷通知文案（诊断态→双能力描述后缀）。诊断聚合「最新事件胜出」天然收敛主页
 * 自检与服务闸门的 TOCTOU 窗（服务闸门结果后到覆盖——C-2 evidence 挂账⑥口径）。
 */
class AirPlayService : Service() {

    // ---- 装配句柄（airplay-lifecycle 线程写，读取方各异）----
    @Volatile
    private var session: AirPlaySession? = null

    @Volatile
    private var nsd: NsdServiceManager? = null

    @Volatile
    private var config: ReceiverSessionConfig? = null

    @Volatile
    private var deviceName: String = ""

    /** 引擎不可用降级态（挂账⑦：degraded 下注册/拉起/切换全部 no-op）。 */
    @Volatile
    private var degraded = false

    /** 收敛中标记（teardown 路径抑制待机自动重启）。 */
    @Volatile
    private var stopping = false

    /** 网络切换流程中标记（抑制 Ended 观察者的待机自动重启——切换流自带 start）。 */
    @Volatile
    private var switching = false

    private val torn = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var started = false

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 生命周期单线程执行器：assemble/网络切换/收敛在此串行。 */
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "airplay-lifecycle").apply { isDaemon = true }
    }

    // ------------------------------------------------------------ Service 生命周期

    override fun onCreate() {
        super.onCreate()
        active = this
        createNotificationChannel()
        // 诊断订阅（C-2 ②席挂账：与 onDestroy removeObserver 配对——CastUiBus lifecycle 模式）
        AirPlayDiagnostics.addObserver(diagObserver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 契约：5s 内 startForeground（主线程立即执行）
        startForeground(FOREGROUND_NOTIF_ID, buildRuntimeNotification())
        if (!started) {
            started = true
            submitLifecycle { assemble() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved: airplay teardown first (M4 收敛序)")
        teardownSynchronously()
        stopSelf()
    }

    override fun onDestroy() {
        teardownSynchronously()
        // 诊断订阅配对解除（C-2 ②席挂账——CastUiBus lifecycle 模式）
        AirPlayDiagnostics.removeObserver(diagObserver)
        if (active === this) active = null
        lifecycleExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 装配（airplay-lifecycle 线程）

    private fun assemble() {
        if (torn.get()) return
        try {
            val prefs = Prefs(this)
            deviceName = prefs.deviceName

            // 0. 引擎可用性（挂账⑦ loadLibrary 容错）：首引用捕获 init 异常——降级不崩
            val engine: AirPlayEngine = try {
                JniAirPlayEngine
            } catch (t: Throwable) {
                Log.e(TAG, "airplay engine unavailable (degraded, non-fatal): " +
                    "${t.javaClass.name}: ${t.message}")
                AirPlayDiagnostics.reportEngineUnavailable("${t.javaClass.simpleName}: ${t.message}")
                degraded = true
                refreshRuntimeNotification()
                return
            }

            // 1. 身份解析（M10 MAC + T-D2 Ed25519 公钥；keyfile 装配 T-D5 契约）
            val store = AirPlayIdentity.prefsStore(prefs)
            val mac = AirPlayIdentity.resolveMac(AirPlayIdentity.androidMacSource(), store)
            val keyfile = File(filesDir, AirPlayIdentity.KEYSTORE_FILENAME).absolutePath
            val pkHex = AirPlayIdentity.resolvePublicKeyHex(
                store, keyfile, AirPlayIdentity.androidKeyProvider(),
            )
            if (pkHex.length != 64) {
                Log.e(TAG, "ed25519 identity unavailable (degraded, non-fatal): pkHexLen=${pkHex.length}")
                AirPlayDiagnostics.reportEngineUnavailable("ed25519 identity unavailable")
                degraded = true
                refreshRuntimeNotification()
                return
            }
            if (engine === JniAirPlayEngine) {
                JniAirPlayEngine.identityKeystorePath = keyfile
            }

            // 2. 端口组自检（D-AP6；引擎等价工厂——判据=「引擎此刻可绑定」，TIME_WAIT 残面
            //    不误伤（挂账④），他进程活动监听仍正确拒绝）
            val gate = PortGate.check(PortGate.engineEquivalentFactory())
            AirPlayDiagnostics.reportPortGate(gate)
            if (gate is PortGate.Result.Disabled) {
                Log.w(TAG, "port gate disabled: port=${gate.port} tcp=${gate.tcp}（D-AP6 整体禁用，不回退）")
                refreshRuntimeNotification()
                return
            }

            // 3. 会话装配（ReceiverSession 实现——抢占/归并/落点分派全在 session 内）
            if (torn.get()) return // 收敛竞态：装配中服务已入终态——不再建会话/引擎
            val cfg = ReceiverSessionConfig(
                portGroup = NsdServiceManager.AIRPLAY_PORT,
                deviceName = deviceName,
                mac = mac,
                featuresBitmask = AirPlayFeatures.bitmaskString(),
                ed25519PublicKey = pkHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            )
            config = cfg
            val s = AirPlaySession(
                engine = engine,
                // 挂账①：真引擎 setPacketSink 桥（Fake 注入=不装桥，包走 EngineEvents）
                packetSinkBridge = if (engine === JniAirPlayEngine) {
                    AirPlaySession.PacketSinkBridge(
                        attach = { handler ->
                            JniAirPlayEngine.setPacketSink { p ->
                                handler(AirPlaySession.Packet(p.isVideo, p.kind, null, p.data, p.timestamp))
                            }
                        },
                        detach = { JniAirPlayEngine.setPacketSink(null) },
                    )
                } else {
                    null
                },
            )
            s.landingSink = { landing ->
                Log.i(TAG, "landing: $landing")
                // C-0（M7——出口复核轮两遍复现缺陷清偿）：FSI 拉起通知（id=CAST_PULLUP_NOTIF_ID=3）
                // 修复前全库零撤挂位（autoCancel=true 仅用户点击撤——会话 Ended 后残留托盘过期
                // 邀请行）。用户停止/取消/抢占/异常/服务停止各 Ended 路径归本 sink 单点撤挂；
                // 门卫①丢弃的裸 Ended 不落本点——单线程序内成立（会话未建立即无 FSI 在挂）；
                // 跨线程 cancel-before-notify 乱序窗经 mainHandler 入队闭合（撤挂与 uiStatePoster
                // 桥 pullUp 同主队列 FIFO——acceptClaim 因果先于本会话任何 Ended→cancel 入队必
                // 晚于 pullUp；T5 序：Ended 先落→cancel 入队晚于 pullUp→FSI 短暂挂出后必被撤）。
                // 无条件撤挂最简形态——cancel 不存在的 id 为 no-op（取舍披露）；与 DLNA id=2
                // 双 cancel 先例（ReceiverService.kt L304/L339）对称语义（只读参照，DLNA 栈零
                // 触碰）。
                mainHandler.post {
                    runCatching { NotificationManagerCompat.from(this).cancel(CAST_PULLUP_NOTIF_ID) }
                        .onFailure { Log.w(TAG, "fsi cancel failed", it) }
                }
                // E-4 终接（plan E-4 步骤 1「Ended→按落点分派 post(Idle) 或导航事件」）：
                // [AirPlaySession.uiLanding] 纯映射→post(Idle)（两落点共通——bus 状态归零）
                // +导航通知（GoHome→Activity toast 原因+finish；用户主动发起 reason
                // toastText=null 不派——BACK 本地面已处置，单 toast 纪律）。
                when (val ui = AirPlaySession.uiLanding(landing)) {
                    is AirPlaySession.UiLanding.ToIdle -> {
                        CastUiBus.post(CastUiState.Idle)
                        ui.toastText?.let {
                            CastUiBus.onLandingNotice?.invoke(CastUiBus.LandingNotice.BackToIdle(it))
                        }
                    }
                    is AirPlaySession.UiLanding.ToHome -> {
                        CastUiBus.post(CastUiState.Idle)
                        ui.toastText?.let {
                            CastUiBus.onLandingNotice?.invoke(CastUiBus.LandingNotice.GoHome(it))
                        }
                    }
                }
            }
            s.onError = { detail -> AirPlayDiagnostics.reportEngineUnavailable(detail) }
            s.eventObserver = sessionObserver
            // D5.1/A-LIVE-2b 槽恢复装配：onLogicalEnded 经 shouldForwardEnded 过滤
            // （degraded/PREEMPTED/SERVICE_STOP 不转发）→ onSessionEnded →
            // ReceiverService.restoreDlnaSlot（恢复矩阵）；onSlotAbandoned 以
            // REASON_CLAIM_ABORTED 走同一出口（claim 窗口⑥恢复通道）。
            s.onLogicalEnded = { ended, token, reason ->
                forwardLogicalEnded(degraded, reason, ended, token)
            }
            s.onSlotAbandoned = { ended, token -> forwardSlotAbandoned(ended, token) }
            // E-5 页面拉起桥（修正案扩项 7——姊妹 spec §3.3「AirPlay 逻辑会话建立即
            // 全屏」+②席 E-4 终裁立账）：uiStatePoster 装配=CastUiBus.post 前置默认
            // 语义原样保留+Connecting/Mirroring 两迁移点拉起判别（会话事件侧字面
            // 「Starting/MIRRORING」；AudioOnly 首包/元数据迁移不重拉——连接中 Starting
            // 已拉，FSI 被用户划掉后音频态不二次打扰，披露）。落点取舍：**服务桥侧**
            // （uiStatePoster 装配处）而非 AirPlaySession 事件侧——①AirPlaySession 纯
            // Kotlin 面（android.util.Log 例外），startActivity/PendingIntent 依赖
            // Context 天然归服务；②uiStatePoster 是会话既有的投递缝，装配侧组合不触
            // session 状态机迁移语义（G5 红线自守）；③与 landingSink 桥同位对称。
            s.uiStatePoster = { state ->
                CastUiBus.post(state)
                when (state) {
                    is CastUiState.Connecting, is CastUiState.Mirroring ->
                        mainHandler.post { pullUpCastPage() }
                    else -> Unit
                }
            }
            session = s
            debugSession = s

            // 4. 引擎 start（经 session 串行操作面）
            s.start(cfg)

            // 5. mDNS 双服务注册（T-C1/C-3：RegistrationGate+自发现自检+诊断汇聚）
            val manager = NsdServiceManager(
                this,
                object : NsdServiceManager.Listener {
                    override fun onServiceRegistered(serviceType: String) {
                        AirPlayDiagnostics.reportRegistrationOk(serviceType)
                    }

                    override fun onServiceRegistrationFailed(serviceType: String, errorCode: Int) {
                        AirPlayDiagnostics.reportRegistrationFailed(serviceType, errorCode)
                    }
                    // 自发现终局/MulticastLock 失败已由 manager 内部直报诊断单例（T-C3 落地）
                },
            )
            nsd = manager
            manager.registerServices(
                deviceName = deviceName,
                mac = mac,
                featuresHex = AirPlayFeatures.bitmaskString(),
                pk = pkHex,
                pi = prefs.airplayPi(),
            )

            refreshRuntimeNotification()
            Log.i(TAG, "assembled: device=$deviceName mac=$mac portGroup=${cfg.portGroup}")

            // 装配完成双检（onDestroy/收敛竞态）：torn 已翻转即立即收敛刚装配的组件
            // （teardown→stop 操作在 session 引擎串行线程有序执行，防漏挂引擎）
            if (torn.get()) {
                Log.i(TAG, "assemble finished after teardown began — converge immediately")
                runCatching { s.teardown(AirPlaySession.REASON_SERVICE_STOP) }
                runCatching { CastBus.clearSlotIf(s) }
                runCatching { s.releaseRenderers() }
                runCatching { manager.close() }
                session = null
                debugSession = null
                nsd = null
                config = null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "airplay assemble failed (degraded, non-fatal): " +
                "${t.javaClass.simpleName}: ${t.message}")
            AirPlayDiagnostics.reportEngineUnavailable("assemble: ${t.message}")
            degraded = true
            refreshRuntimeNotification()
        }
    }

    // ------------------------------------------------------------ 网络切换（A15，T-C3 通道消费）

    /** NetWatcher onNetworkChanged 入口（companion 路由；net-watch 线程 → 生命周期线程）。 */
    private fun submitNetworkSwitch() {
        submitLifecycle { performNetworkSwitch() }
    }

    private fun performNetworkSwitch() {
        if (torn.get() || stopping || degraded) return
        val s = session ?: return
        val cfg = config ?: return
        val manager = nsd ?: return
        switching = true // 抑制 Ended 观察者待机重启（切换流自带重启）
        try {
            Log.i(TAG, "network switch: teardown -> portgate -> engine restart -> re-register")
            // ① 会话 teardown（「网络切换」）——活跃逻辑会话同步收敛+引擎停止入队
            // （D5.1 恢复矩阵：经 onLogicalEnded → shouldForwardEnded 转发恢复 DLNA）
            s.teardown(AirPlaySession.REASON_NETWORK_SWITCH)
            // ② PortGate 重跑（挂账④：引擎等价工厂——引擎已停，TIME_WAIT 残面不误判；
            //    引擎串行序=stop → 本操作 → start）
            s.postEngineOp {
                val gate = PortGate.check(PortGate.engineEquivalentFactory())
                AirPlayDiagnostics.reportPortGate(gate)
                Log.i(TAG, "network switch portgate: $gate")
            }
            // ③ 引擎重启（引擎自身监听面 SO_REUSEADDR——TIME_WAIT 无碍，m6-d5 §7-3）
            s.start(cfg)
            // ④ mDNS 重注册（RegistrationGate：先全量注销解 LIVE 封锁再注册）
            manager.unregisterServices()
            manager.registerServices(
                deviceName = deviceName,
                mac = cfg.mac,
                featuresHex = AirPlayFeatures.bitmaskString(),
                pk = cfg.ed25519PublicKey.joinToString("") { "%02x".format(it) },
                pi = Prefs(this).airplayPi(),
            )
            refreshRuntimeNotification()
        } catch (t: Throwable) {
            Log.w(TAG, "network switch failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            switching = false
        }
    }

    // ------------------------------------------------------------ 会话观察与待机重启

    /**
     * 会话事件观察（线程=事件到达线程——只做投递禁重活）：Ended → 待机自动重启判定
     * 经 [AirPlaySlotPolicy.shouldRestartStandby]（D5.1 委托——stopping/switching/
     * degraded 任一为真即抑制）。teardown 路径（[AirPlaySession.teardown]）已入队引擎
     * 停止——除服务收敛/网络切换外重启待机监听面（引擎重启幂等：在跑即跳过）。
     */
    private val sessionObserver: (ReceiverSessionEvent) -> Unit = { event ->
        if (event is ReceiverSessionEvent.Ended &&
            AirPlaySlotPolicy.shouldRestartStandby(stopping, switching, degraded)
        ) {
            submitLifecycle {
                if (!AirPlaySlotPolicy.shouldRestartStandby(stopping, switching, degraded)) return@submitLifecycle
                val cfg = config ?: return@submitLifecycle
                session?.start(cfg) // 幂等（engineStarted 门 + accepting 重臂）——teardown 停止后恢复待机监听
            }
        }
    }

    // ------------------------------------------------------------ 页面拉起（E-5，姊妹 spec §3.3；DLNA push 先例 ReceiverService.kt 抄型）

    /**
     * 主线程：会话 Connecting/Mirroring 迁移且接收页不在前台 → 拉起 M3CastActivity。
     * 修正案字面「startActivity(M3CastActivity)+FSI 兜底」——**startActivity 主路径+
     * FSI 仅后台兜底**（DLNA push 先例抄型+判别面差异披露）：
     *
     * - 判别面：DLNA 双检读 [CastBus.uiVisible]（其拉起目标 PlayerActivity 参与
     *   uiVisible 维护，前台页自跳导航承接前台态——M8 P-B 起 home/浏览页双页承接）；
     *   本拉起目标 M3CastActivity **不参与
     *   uiVisible**——裸复用会把「主页前台」误判为「无需拉起」，故判别收窄到页面级
     *   旗标 [M3CastActivity.pageInForeground]；
     * - 分支面（修正案字面取向，DLNA 先例 29+=无条件 FSI 的形态差异披露）：app 有
     *   可见窗（uiVisible=true——主页/播放页/浏览页前台（浏览页 M8 P-B 起，befeba6：
     *   onResume/onPause 对称维护；E-5 期「浏览页不参与」表述系时点记录，由 m8-pb
     *   evidence §4 勘误版承载）时 BAL
     *   豁免成立，直接 startActivity 兑现 §3.3「逻辑会话建立即全屏」（TV 系统镜像对
     *   FSI 不做全屏自动展开——E-5 冒烟实测：通知挂出成功但 NMS 不派发全屏意图，
     *   in-use 设备面仅 heads-up/通知行，直接拉起才是「建立即全屏」的唯一兑现路径）；
     *   app 无可见窗（TV launcher/他应用/熄屏）时 API 29+ 后台启动受限 →
     *   USE_FULL_SCREEN_INTENT 全屏意图通知兜底（API 29- 前台服务直接启动不受限
     *   ——设备面 API 23-28 主路径）；
     * - CHANNEL_PULLUP HIGH 渠道复用（ReceiverService 同渠道，渠道创建先于本服务装配
     *   ——M4 装配序）；通知 id 独立防 DLNA 撤除互踩。
     */
    private fun pullUpCastPage() {
        if (torn.get() || stopping) return // 收敛中不再拉起（post 排队窗双检）
        if (M3CastActivity.pageInForeground) return // 接收页已前台——零动作（防通知重复打扰）
        if (Build.VERSION.SDK_INT >= 29 && !CastBus.uiVisible) {
            notifyCastFullScreenIntent() // app 无可见窗：BAL 限制——FSI 兜底（修正案字面）
            return
        }
        try {
            startActivity(castActivityIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity(M3CastActivity) failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** M3CastActivity 组件引用（组件字符串先例=ReceiverService.PLAYER_ACTIVITY_CLASS 同型）。 */
    private fun castActivityIntent(): Intent =
        Intent().setClassName(packageName, M3CAST_ACTIVITY_CLASS)

    /** 全屏意图通知（API 29+ 兜底；单拉起提醒通知——autoCancel，用户划掉即止）。 */
    private fun notifyCastFullScreenIntent() {
        try {
            val fi = PendingIntent.getActivity(
                this, REQUEST_CODE_CAST_PULLUP, castActivityIntent(),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(this, ReceiverService.CHANNEL_PULLUP)
                .setSmallIcon(io.easebeam.app.R.drawable.ic_notification)
                .setContentTitle("收到投屏")
                .setContentText("点击进入投屏接收页 · $deviceName")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(fi, true)
                .setContentIntent(fi)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(this).notify(CAST_PULLUP_NOTIF_ID, notification)
        } catch (t: Throwable) {
            Log.w(TAG, "cast full screen intent notify failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------ 收敛（M4 先于 ReceiverService）

    /**
     * 同步收敛（幂等；ReceiverService.teardownComponents 首步与自身 onTaskRemoved/
     * onDestroy 共用）：会话 teardown（先）→ 身份条件清槽（后——挂账⑤顺序；
     * [CastBus.clearSlotIf] 不误清 DLNA 槽位）→ mDNS 注销 → 退出前台。
     * 线程：调用线程同步执行（ReceiverService svc-lifecycle / 主线程）——不得持任何
     * 槽协议锁进入（本方法调用点均锁外）。
     */
    private fun teardownSynchronously() {
        if (!torn.compareAndSet(false, true)) return
        stopping = true
        runCatching { nsd?.close() }
            .onFailure { Log.w(TAG, "nsd close failed: ${it.message}") }
        val s = session
        runCatching { s?.teardown(AirPlaySession.REASON_SERVICE_STOP) } // ReceiverSession 契约：返回前 Ended 同步收敛
            .onFailure { Log.w(TAG, "session teardown failed: ${it.message}") }
        if (s != null) {
            runCatching { CastBus.clearSlotIf(s) } // 挂账⑤：先 session 后清槽（身份条件化）
                .onFailure { Log.w(TAG, "clearSlotIf failed: ${it.message}") }
            runCatching { s.releaseRenderers() } // E-3 挂账显式化（E-4）：art executor+双管线 release
                .onFailure { Log.w(TAG, "releaseRenderers failed: ${it.message}") }
        }
        session = null
        debugSession = null
        nsd = null
        config = null
        if (Build.VERSION.SDK_INT >= 24) {
            // 同通知 id 双服务共用：不摘除（ReceiverService 前台仍引用），仅脱离本服务
            stopForeground(Service.STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(false)
        }
        Log.i(TAG, "airplay torn down (M4: airplay first, receiver follows)")
    }

    /** 生命周期任务投递（执行器已 shutdown 时独立线程兜底）。 */
    private fun submitLifecycle(task: () -> Unit) {
        try {
            lifecycleExecutor.execute { task() }
        } catch (_: RejectedExecutionException) {
            Thread {
                try {
                    task()
                } catch (t: Throwable) {
                    Log.w(TAG, "lifecycle task failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }.apply {
                isDaemon = true
                name = "airplay-lifecycle-fallback"
                start()
            }
        }
    }

    // ------------------------------------------------------------ 通知（CHANNEL_RUNTIME 单通知双能力）

    /** 诊断观察者（onCreate 注册/onDestroy 配对解除——C-2 ②席挂账）。 */
    private val diagObserver: () -> Unit = {
        // AirPlayDiagnostics 已 marshal 主线程；notify 幂等轻操作
        runCatching { NotificationManagerCompat.from(this).notify(FOREGROUND_NOTIF_ID, buildRuntimeNotification()) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        // 渠道 id 与 ReceiverService 同（CHANNEL_RUNTIME="easebeam"）——createNotificationChannel 幂等
        nm.createNotificationChannel(
            NotificationChannel(ReceiverService.CHANNEL_RUNTIME, "逸映运行状态", NotificationManager.IMPORTANCE_LOW),
        )
    }

    /** 单通知双能力描述（同 id 同渠道——ReceiverService 通知的内容面刷新互覆为文案级，披露）。 */
    private fun buildRuntimeNotification(): Notification {
        val contentPi = runCatching {
            val launchId = io.easebeam.app.live.data.LiveSessionHolder.liveLaunchId
            val ctx = if (launchId != null) io.easebeam.app.live.data.LiveSessionHolder.context else null
            PendingIntent.getActivity(
                this, ReceiverService.REQUEST_CODE_PLAYER,
                ReceiverService.buildPlayerActivityIntent(packageName, launchId, ctx),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
        val builder = NotificationCompat.Builder(this, ReceiverService.CHANNEL_RUNTIME)
            .setSmallIcon(io.easebeam.app.R.drawable.ic_notification)
            .setContentTitle(ReceiverService.NOTIF_TITLE_RUNTIME)
            .setContentText(runtimeStatusText())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
        contentPi?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    /** 双能力文案：DLNA+AirPlay 并列；AirPlay 降级/禁用时诊断后缀（airplay_diag_* 同源语义）。 */
    private fun runtimeStatusText(): String {
        val base = "$deviceName · DLNA + AirPlay"
        return when (val state = AirPlayDiagnostics.state()) {
            is AirPlayDiagnostics.State.PortBlocked -> "$base · AirPlay 已禁用：端口 ${state.port} 被占用"
            is AirPlayDiagnostics.State.EngineUnavailable -> "$base · AirPlay 已禁用：引擎不可用"
            is AirPlayDiagnostics.State.RegistrationFailed -> "$base · AirPlay 广播异常"
            is AirPlayDiagnostics.State.SelfDiscoveryFailed -> base
            is AirPlayDiagnostics.State.Ready, AirPlayDiagnostics.State.NotRun ->
                if (CastBus.lanIp.isNullOrEmpty()) base else "$base · ${CastBus.lanIp}"
        }
    }

    private fun refreshRuntimeNotification() {
        runCatching { NotificationManagerCompat.from(this).notify(FOREGROUND_NOTIF_ID, buildRuntimeNotification()) }
    }

    companion object {
        private const val TAG = "airplay-service"

        /**
         * 逻辑会话终结出口（D5.1/A-LIVE-2b）：[AirPlaySession.onLogicalEnded]（经
         * [AirPlaySlotPolicy.shouldForwardEnded] 过滤）与 [AirPlaySession.onSlotAbandoned]
         * （以 [AirPlaySession.REASON_CLAIM_ABORTED]）两路汇聚——ReceiverService 在
         * `AirPlayService.start` 前设置为本侧 `restoreDlnaSlot`（teardown 清空）。
         * 恢复矩阵（D5.1）：网络切换/用户取消/用户停止/claim窗口取消 → 恢复 DLNA；
         * REASON_PREEMPTED（槽由 DLNA claim 接管）/REASON_SERVICE_STOP（收敛中）→ 不恢复。
         */
        @Volatile
        var onSessionEnded: ((session: ReceiverSession, token: Long, reason: String) -> Unit)? = null

        /**
         * onLogicalEnded 装配转发（D5.1 策略委托单点）：[AirPlaySlotPolicy.shouldForwardEnded]
         * 为真才投递 [onSessionEnded]。companion internal——装配闭包与 JVM 组合单测
         * （CastBusSlotRestoreTest）共用同一生产函数。
         */
        internal fun forwardLogicalEnded(
            degraded: Boolean,
            reason: String,
            session: ReceiverSession,
            token: Long,
        ) {
            if (AirPlaySlotPolicy.shouldForwardEnded(degraded, reason)) {
                onSessionEnded?.invoke(session, token, reason)
            }
        }

        /**
         * onSlotAbandoned 装配转发（D5.1）：以 [AirPlaySession.REASON_CLAIM_ABORTED] 投递
         * [onSessionEnded]（claim 窗口⑥恢复通道；REASON_CLAIM_ABORTED 不被 PREEMPTED
         * 过滤——由 shouldRestore 的槽空/服务存活守卫决定恢复）。
         */
        internal fun forwardSlotAbandoned(session: ReceiverSession, token: Long) {
            onSessionEnded?.invoke(session, token, AirPlaySession.REASON_CLAIM_ABORTED)
        }

        /**
         * 活跃 AirPlaySession 缝（E-5——debug 会话事件注入门消费面：
         * AirPlaySessionDebugReceiver 静止期取活会话——会话仅在 Starting 时才经
         * CastBus.claim 入槽，静止期 [CastBus.session] 为空，注入门无从取实例；
         * internal=同模块 debug 源集可达，生产零其他消费方；生命周期与 [session]
         * 字段同步写（assemble 赋值/teardownSynchronously 清空））。
         */
        @Volatile
        internal var debugSession: AirPlaySession? = null
            private set

        /** 与 ReceiverService 同一常驻通知（单通知双能力——plan E-1 红线：禁第二条常驻）。 */
        const val FOREGROUND_NOTIF_ID = ReceiverService.FOREGROUND_NOTIF_ID

        /**
         * 接收页组件引用（E-5 拉起接线；组件字符串先例=ReceiverService.PLAYER_ACTIVITY_CLASS
         * 同型——非本包类，相对名误解析防线）。
         */
        private const val M3CAST_ACTIVITY_CLASS = "io.easebeam.app.ui.cast.M3CastActivity"

        /** 拉起 FSI 通知 id（独立于 DLNA PULLUP_NOTIF_ID=2——防两栈撤除互踩；非常驻通知）。 */
        private const val CAST_PULLUP_NOTIF_ID = 3

        /** 拉起 PendingIntent request code（独立于 REQUEST_CODE_PLAYER=1）。 */
        private const val REQUEST_CODE_CAST_PULLUP = 2

        /** 活跃实例（进程内单服务；companion 路由 NetWatcher 通道与收敛入口）。 */
        @Volatile
        private var active: AirPlayService? = null

        /** 拉起入口（ReceiverService 装配末尾调用——M4 同 autoStart 闸门同生命周期）。 */
        fun start(context: Context) {
            val intent = Intent(context, AirPlayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** NetWatcher onNetworkChanged 通道（T-C3 → T-E1 消费；net-watch 线程调用）。 */
        fun onNetworkChanged() {
            active?.submitNetworkSwitch()
        }

        /** ReceiverService 收敛序入口（M4：AirPlayService 先 teardown——调用线程同步）。 */
        fun teardownNow() {
            active?.teardownSynchronously()
        }
    }
}

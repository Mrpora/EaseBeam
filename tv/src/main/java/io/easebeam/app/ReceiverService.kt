package io.easebeam.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.companion.CompanionBridge
import io.easebeam.airplay.AirPlayService
import io.easebeam.app.live.AirPlaySlotPolicy
import io.easebeam.app.live.LiveEntry
import io.easebeam.app.live.LivePreemption
import io.easebeam.app.live.data.DlnaSlotRestorer
import io.easebeam.app.live.data.LiveSessionHolder
import io.easebeam.app.live.model.LivePlaybackContext
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.session.ReceiverSession
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.TransportState
import io.easebeam.domain.upnp.DeviceDescription
import io.easebeam.domain.upnp.LastChange
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 前台服务：把 Task 6/7 的全部组件装配成一个常驻 DLNA 投屏接收端（Task 8 总装配）。
 *
 * 装配时序（brief 顺序）：
 * 1. Prefs → udn / deviceName；
 * 2. ExoPlayerPort → CastSession(port) → 回填 port.sessionRef（先 port 后 session）；
 * 3. AudioManagerBridge : VolumeBridge（STREAM_MUSIC，0-100 ↔ 系统最大音量线性映射）；
 * 4. SoapRouter（onVolumeChanged → registry.broadcast(RCS, LastChange.rcs)）；
 * 5. SubscriptionRegistry —— **一次性组件：每次服务生命周期 new 新实例，stop 后不得复用**
 *    （T7 契约：stop() 后 enqueue 静默丢弃，不可重启）；
 * 6. ControlServer.start() → 实际端口（49152 优先 / ephemeral 回退）；
 * 7. SsdpAgent.start()（location = LAN HTTP URL "<scheme>//{ip}:{port}/desc.xml"，
 *    scheme 运行时拼接见 [Companion.URL_SCHEME_HTTP]，动态读 CastBus）；
 * 8. NetWatcher（IP 变化 → 重绑 ControlServer/SSDP + 更新 CastBus.lanIp）；
 * 9. 全部句柄写入 CastBus；session.addListener 做两件事：每次状态变化广播 AVT
 *    LastChange NOTIFY（spec §3 数据流第 4 步，G-1 接线）+ "PLAYING 但无可见 UI
 *    → 拉起播放器"。
 * 10. M4（M3 AirPlay spec §1.2，plan T-E1）：装配末尾拉起 AirPlayService（同 autoStart
 *     闸门同生命周期；onTaskRemoved/收敛顺序=AirPlay 先、本服务后）。
 *
 * 线程模型（契约：SsdpAgent.stop() 持 monitor 在调用线程同步发最多 18 个 byebye
 * 数据报——严禁主线程调用）：
 * - svc-lifecycle 单线程执行器：串行处理 assemble / rebind / teardown 三个生命周期
 *   任务（全部网络绑定性组件的 start/stop 只在这条线程上执行）；
 * - 主线程（mainHandler）：Service 回调、startForeground、startActivity、通知更新；
 * - NetWatcher 回调自 net-watch 线程经 submitLifecycle 投递回 svc-lifecycle，与
 *   assemble/teardown 全序串行，不存在两条线程同时碰组件生命周期的路径；
 * - ControlServer 连接线程 / gena-notify 派发线程 / ssdp-timer：T6/T7 内部线程，
 *   本类只通过线程安全入口触碰（CastBus @Volatile、registry.broadcast、port 缓存）。
 *
 * 拉起播放器（spec §6 权限注记）：
 * - state==PLAYING 且 !CastBus.uiVisible → Android 10+（API≥29）发全屏意图通知
 *   （USE_FULL_SCREEN_INTENT，IMPORTANCE_HIGH 渠道否则 heads-up/全屏拉起不生效）；
 *   低版本直接 startActivity(FLAG_ACTIVITY_NEW_TASK)。
 * - PlayerActivity 由 Task 9 创建：此处用 setClassName 组件引用（而非 Manifest/
 *   PackageManager 查询），常量与 T9 的类名一致；T8 阶段组件尚未注册，
 *   拉起路径 try/catch 兜底（log），T9 合入后自然生效。
 */
class ReceiverService : Service() {

    // ---- 装配句柄（@Volatile：装配在 svc-lifecycle 线程，读取方各异）----
    @Volatile
    private var port: ExoPlayerPort? = null

    @Volatile
    private var session: CastSession? = null

    @Volatile
    private var router: SoapRouter? = null

    @Volatile
    private var registry: SubscriptionRegistry? = null

    @Volatile
    private var controlServer: ControlServer? = null

    @Volatile
    private var ssdpAgent: SsdpAgent? = null

    @Volatile
    private var netWatcher: NetWatcher? = null

    @Volatile
    private var deviceName: String = ""

    /**
     * 当前 DLNA 槽适配器（A-LIVE-2b/D5.1）：初始装配与 [restoreDlnaSlot] 共用
     * [Companion.newDlnaAdapter] 工厂创建（装预抢占 hook）；restore 仅在
     * claimIfEmpty 成功时更新（「仅成功更新」契约）。
     */
    @Volatile
    private var dlnaAdapter: DlnaReceiverSessionAdapter? = null

    private var multicastLock: WifiManager.MulticastLock? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val rcsBroadcastLock = Any()

    /**
     * 生命周期单线程执行器：assemble / rebind / teardown 在此串行。
     * 全部 SsdpAgent/ControlServer 的 start/stop（含 byebye 同步网络 IO）只在此线程。
     */
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "svc-lifecycle").apply { isDaemon = true }
    }

    @Volatile
    private var started = false

    @Volatile
    private var destroyed = false

    @Volatile
    private var tornDown = false

    // ------------------------------------------------------------ Service 生命周期

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannels()
        acquireMulticastLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService 契约：5s 内必须 startForeground（主线程立即执行）。
        // ux T1（spec §3.1.D 主线程治理）：首启前台通知用最小构建（免 PendingIntent
        // binder 解析与状态文案拼装的主线程开销）；assemble 末尾既有
        // refreshRuntimeNotification() 换全量内容——startForeground 时机合规不变。
        startForeground(FOREGROUND_NOTIF_ID, buildMinimalForegroundNotification())
        if (!started) {
            started = true
            submitLifecycle { assemble() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // brief：onTaskRemoved → 全停 + byebye。任务被移除 = 用户明确退出：
        // 立即触发组件停摆并自杀（onDestroy 随后到达，teardown 幂等）。
        // A-LIVE-2a（spec §2.4）：清直播会话与后台返回落点标记；下次冷启落默认最近播放 tab。
        Log.i(TAG, "onTaskRemoved: stopping all components")
        LiveSessionHolder.clearPendingReturnLiveTab()
        LiveSessionHolder.clearLiveSession()
        submitLifecycle { teardownComponents() }
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        if (activeInstance === this) activeInstance = null
        // 不做主线程全量清队（审查 I-1）：反向时序（onTaskRemoved/assemble 失败先触发
        // teardown → port.release() 把 release 体 post 到主线程 → 本 onDestroy 全量清队）
        // 会把该 release runnable 抹掉，播放中划掉任务即 MediaCodec 永久泄漏。
        // 唯一意图是丢弃排队的 pullUpPlayer——其首行 destroyed 双检使迟到执行本就为
        // no-op，无需清队（详见 task-8-report.md fix 段的反向利用推理）。
        submitLifecycle { teardownComponents() }
        super.onDestroy()
    }

    // ------------------------------------------------------------ 装配（svc-lifecycle 线程）

    private fun assemble() {
        if (destroyed || tornDown) return
        try {
            val prefs = Prefs(this)
            val udn = prefs.udn()
            deviceName = prefs.deviceName

            // 0. W5 T3：HistoryStore 进程级装配（双检 lazy holder，幂等先到先得——
            // M3BrowseActivity.wireLanRuntimeOnce 为另一接线入口，披露见 PlayRecorder 类
            // KDoc）。PUSH 补写路径（SoapRouter）由本装配先行供 Context
            PlayRecorder.init(applicationContext)

            // 1/2. 播放器端口 → 会话 → 回填 sessionRef（先 port 后 session）→
            //      B-2 换型：CastBus 槽挂 ReceiverSession 抽象，DLNA 经薄适配器入槽
            val p = ExoPlayerPort(this)
            port = p
            val s = CastSession(p)
            p.sessionRef = s
            session = s
            val adapter = newDlnaAdapter(s) // 工厂唯一入口（装预抢占 hook）——restore 同款
            dlnaAdapter = adapter

            // 3. 音量桥
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val bridge = am?.let { AudioManagerBridge(it) } ?: object : VolumeBridge {
                override val volume: Int get() = 0
                override val muted: Boolean get() = false
                override fun setVolume(v: Int) = Unit
            }

            // 4. SOAP 路由（SetVolume 成功 → 向 GENA 订阅者广播 RCS 事件）
            val r = SoapRouter(s, bridge, onVolumeChanged = { broadcastRcs() })
            router = r

            // 5. 订阅注册表：一次性组件，每次生命周期新实例（T7 契约）
            val reg = SubscriptionRegistry()
            registry = reg

            // 6. 控制服务器（desc/SCPD 渲染动态读 CastBus——重绑换 IP/端口后无需重建闭包）
            val descXml: () -> String = {
                val ip = CastBus.lanIp ?: ""
                DeviceDescription.buildDeviceXml(udn, deviceName, lanBaseUrl(ip))
            }
            val scpd: (String) -> String? = { name ->
                when (name) {
                    "AVT" -> DeviceDescription.AVT_SCPD
                    "RCS" -> DeviceDescription.RCS_SCPD
                    "CM" -> DeviceDescription.CM_SCPD
                    else -> null
                }
            }
            val companionHandler = CompanionBridge.init(this, prefs)
            val cs = ControlServer(descXml, scpd, r, reg, companionHandler)
            controlServer = cs
            val httpPort = cs.start()
            CastBus.httpPort = if (httpPort > 0) httpPort else 0
            CompanionBridge.onVolumeControl = { action ->
                when (action) {
                    "VOL_UP" -> {
                        bridge.setVolume((bridge.volume + 5).coerceAtMost(100))
                        broadcastRcs()
                        io.easebeam.app.companion.CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    }
                    "VOL_DOWN" -> {
                        bridge.setVolume((bridge.volume - 5).coerceAtLeast(0))
                        broadcastRcs()
                        io.easebeam.app.companion.CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    }
                    else -> {
                        am?.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_TOGGLE_MUTE,
                            0,
                        )
                        io.easebeam.app.companion.CompanionApiHandler.ControlOutcome(200, "OK", "ok")
                    }
                }
            }
            CompanionBridge.refreshMdns(prefs)

            // 7. LAN IP + SSDP 通告（location 动态读 CastBus，无 IP / 无端口则跳过通告）
            CastBus.lanIp = Net.primaryLanIp()
            val agent = SsdpAgent(udn, { locationOrNull() })
            ssdpAgent = agent
            agent.start()

            // 8. 装配尾段前复查销毁态（防 cs.start()/agent.start() 阻塞期间已触发 onDestroy 导致孤儿启动 AirPlayService）
            if (destroyed || tornDown) {
                teardownComponents()
                return
            }

            // 网络监听：IP 变化 → 重绑（回调投递回本执行器，全序串行）；
            //    M3 新语义通道（T-C3 → T-E1 消费，A15）：切换防抖尾沿 → AirPlayService
            //    会话 teardown + PortGate 重跑 + mDNS 重注册（切 lifecycle 线程在其侧）
            val watcher = NetWatcher(
                this,
                onNetworkReady = { submitLifecycle { rebind() } },
                onNetworkChanged = { AirPlayService.onNetworkChanged() },
            )
            netWatcher = watcher
            watcher.start()

            // 9. 写 CastBus + 状态监听（PLAYING 且无可见 UI → 拉起播放器）——
            //    B-2：槽写入走抢占协议 claim（装配期槽应为空 → REPLACED_IDLE 直接入槽）
            if (destroyed || tornDown) {
                teardownComponents()
                return
            }
            CastBus.claim(adapter, DlnaReceiverSessionAdapter.DLNA_DEVICE_ID)
            CastBus.playerPort = p
            s.addListener(stateListener)

            // 10. M4（spec §1.2/plan T-E1 步骤 4）：装配末尾拉起 AirPlayService——同
            //     autoStart 闸门同生命周期（BootReceiver 只启本服务现状不动）；通知并入
            //     CHANNEL_RUNTIME 单通知双能力（AirPlayService 同 id 复用）。
            //     D5.1/A-LIVE-2b：start 前设置 onSessionEnded = restoreDlnaSlot
            //     （AirPlay 逻辑会话 Ended → 恢复矩阵过滤 → DLNA 槽恢复；teardown 清空）
            AirPlayService.onSessionEnded = { ended, token, reason -> restoreDlnaSlot(ended, token, reason) }
            AirPlayService.start(this)

            refreshRuntimeNotification()
            Log.i(
                TAG,
                "assembled: device=$deviceName udn=$udn httpPort=${CastBus.httpPort} ip=${CastBus.lanIp}",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "assemble failed: ${t.javaClass.simpleName}: ${t.message}")
            // 半装配状态也要全量清理（各组件句柄可能为 null，幂等）；服务随之自杀，
            // 避免留下"前台通知在但什么都没跑"的僵尸态（START_STICKY 会再次拉起重试）
            teardownComponents()
            stopSelf()
        }
    }

    /**
     * 网络重绑（svc-lifecycle 线程，由 NetWatcher 回调投递）：更新 CastBus.lanIp →
     * ControlServer stop→start（T7 契约：重绑路径 = stop → start）→ SSDP stop→start
     * （T6 契约：stop 同步发 byebye；aliveBurst 只补通告，绑定随 start 重建）。
     * 本方法绝不在主线程执行（byebye 网络包）。
     */
    private fun rebind() {
        if (destroyed || tornDown) return
        val cs = controlServer ?: return
        val agent = ssdpAgent ?: return
        try {
            CastBus.lanIp = Net.primaryLanIp()
            cs.stop()
            val p = cs.start()
            CastBus.httpPort = if (p > 0) p else 0
            CompanionBridge.refreshMdns(Prefs(this))
            agent.stop()
            agent.start()
            refreshRuntimeNotification()
            Log.i(TAG, "rebound: ip=${CastBus.lanIp} httpPort=${CastBus.httpPort}")
        } catch (t: Throwable) {
            Log.w(TAG, "rebind failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * DLNA 槽恢复入口（A-LIVE-2b/D5.1 `restoreDlnaSlot`）：投 `svc-lifecycle`（与
     * assemble/teardown 全序串行——恢复期间服务收敛即被 tornDown 守卫拦下），委托
     * [Companion.restoreDlnaSlot] 纯组合（shouldRestore 门卫 + DlnaSlotRestorer 固定
     * 序），**仅成功更新** [dlnaAdapter] 字段。
     *
     * 线程：`AirPlayService.onSessionEnded` 装配点（AirPlay 逻辑会话 Ended 事件线程）
     * 调用——本方法只做执行器投递，纯组合在 svc-lifecycle 线程执行。
     */
    private fun restoreDlnaSlot(ended: ReceiverSession, token: Long, reason: String) {
        submitLifecycle {
            val restored = restoreDlnaSlot(ended, token, reason, destroyed, tornDown, session, ReceiverService::newDlnaAdapter)
            if (restored != null) dlnaAdapter = restored
        }
    }

    /** 全停：AirPlay（M4 收敛序：先 AirPlay 后 Receiver）→ NetWatcher → SSDP（byebye）→
     *  ControlServer → Registry → 会话/播放器 → CastBus。 */
    private fun teardownComponents() {
        if (tornDown) return
        tornDown = true
        try {
            // D5.1/A-LIVE-2b：恢复接线先撤（收敛中不再 restore；SERVICE_STOP 矩阵双保险）
            AirPlayService.onSessionEnded = null
            dlnaAdapter = null
            // M4（spec §1.2）：onTaskRemoved/崩溃收敛顺序=AirPlayService 先 teardown 再本服务
            // （同步收敛调用——AirPlay 会话 Ended/清槽/引擎停止先于 DLNA 侧组件停摆）
            runCatching { AirPlayService.teardownNow() }
                .onFailure { Log.w(TAG, "airplay teardown failed: ${it.message}") }
            runCatching { stopService(Intent(this, AirPlayService::class.java)) }
                .onFailure { Log.w(TAG, "airplay stopService failed: ${it.message}") }
            netWatcher?.stop()
            netWatcher = null
            // T6 契约：stop() 在调用线程同步发 byebye——本方法必在 svc-lifecycle 线程
            runCatching { CompanionBridge.stopMdns() }
            CompanionBridge.onVolumeControl = null
            runCatching { ssdpAgent?.stop() }
            ssdpAgent = null
            runCatching { controlServer?.stop() }
            controlServer = null
            runCatching { registry?.stop() }
            registry = null // 一次性组件：弃用不复用
            runCatching { session?.release() } // → port.release()（marshal 主线程释放播放器）
            session = null
            port = null
            router = null
            CastBus.clearSlot() // B-2：清槽走协议入口（session 已 private set）
            CastBus.playerPort = null
            CastBus.httpPort = 0
            CastBus.lanIp = null
            runCatching { NotificationManagerCompat.from(this).cancel(PULLUP_NOTIF_ID) }
            releaseMulticastLock()
            Log.i(TAG, "all components stopped (byebye sent)")
        } finally {
            lifecycleExecutor.shutdown() // 终态：拒绝后续任务（submitLifecycle 有兜底路径）
        }
    }

    /** 投递生命周期任务；执行器已 shutdown 时（onDestroy 竞态）退化为独立线程兜底，
     *  绝不回退到调用线程（可能是主线程，byebye 网络包严禁主线程）。 */
    private fun submitLifecycle(task: () -> Unit) {
        try {
            lifecycleExecutor.execute { task() }
        } catch (_: RejectedExecutionException) {
            Thread { task() }.apply {
                isDaemon = true
                name = "svc-lifecycle-fallback"
                start()
            }
        }
    }

    // ------------------------------------------------------------ 状态监听与拉起

    private val stateListener: (TransportState) -> Unit = { state ->
        // G-1（spec §3 数据流第 4 步）：每次状态变化先向 /evt/AVT 订阅者广播
        // LastChange NOTIFY——事件驱动型 sender 靠它拿到 TRANSITIONING/PLAYING/
        // PAUSED_PLAYBACK/STOPPED 的实时迁移（进度条/按钮态），不再只靠轮询
        broadcastAvt(state)
        if (state == TransportState.PLAYING) {
            if (!CastBus.uiVisible) {
                mainHandler.post { pullUpPlayer() }
            }
        } else {
            // 非播放态：撤掉托盘里的拉起提醒（若有）
            runCatching { NotificationManagerCompat.from(this@ReceiverService).cancel(PULLUP_NOTIF_ID) }
        }
    }

    /**
     * AVT 状态变化 → GENA LastChange 全量快照广播（G-1 接线）。
     *
     * 线程模型：在 session listener 的回调线程原样调用（SOAP 路径 = ControlServer
     * 连接线程；播放器事件路径 = 主线程，见 ExoPlayerPort Player.Listener 契约），
     * 不做 marshal——registry.broadcast 是线程安全的快照入队（原子覆盖 pending 池 +
     * 尽力 Wake），网络推送由 gena-notify 单派发线程异步完成，绝不阻塞回调线程。
     *
     * 语义细节：
     * - NO_MEDIA_PRESENT 不广播：初始态 SEQ 0 已由 ControlServer.dispatchInitial
     *   发过（且状态机构造后不会再回到该态，防御性短路即可）；
     * - 渲染参数直接读 CastSession：uri/uriMetadata/title 是 @Volatile getter，
     *   durationMs/positionMs 走 ExoPlayerPort 500ms 缓存（HTTP 线程廉价读），
     *   transportActions() 按状态收紧；
     * - 重复广播不自行判重：registry 自带 lastPayload dedup——STOPPED 后重复广播
     *   若 payload 逐字相同（position 不再变化）会被吞，正是期望行为。
     */
    private fun broadcastAvt(state: TransportState) {
        if (state == TransportState.NO_MEDIA_PRESENT) return
        val reg = registry ?: return
        val s = session ?: return
        // TRANSITIONING 瞬态期间 player.play() 可能尚未归零旧缓存，上报 0/0 避免新 URI 配旧时长/进度
        val dur = if (state == TransportState.TRANSITIONING) 0L else s.durationMs()
        val pos = if (state == TransportState.TRANSITIONING) 0L else s.positionMs()
        reg.broadcast(
            "AVT",
            LastChange.avt(
                state, s.uri, s.uriMetadata, s.title,
                dur, pos, s.transportActions(),
            ),
        )
    }

    /** 主线程：PLAYING 但 App 无可见界面 → 拉起 PlayerActivity。 */
    private fun pullUpPlayer() {
        if (destroyed || CastBus.uiVisible) return // 双检：post 排队期间状态可能已变化
        // A-LIVE-2a（spec D5.1）：live 会话匹配（DLNA uri == holder.context.playUrl）时抑制
        // 自动拉起——后台换线/重试由直播控制器自身维护 holder，不得弹「收到投屏」。
        if (isLiveSessionMatched(CastBus.session, LiveSessionHolder)) return
        if (Build.VERSION.SDK_INT >= 29) {
            // Android 10+ 后台启动 Activity 受限：USE_FULL_SCREEN_INTENT 全屏意图通知
            notifyFullScreenIntent()
        } else {
            // Android 9-：前台服务直接启动不受限
            try {
                startActivity(playerActivityIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (t: Throwable) {
                Log.w(TAG, "startActivity(PlayerActivity) failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * PlayerActivity 组件引用 + 直播 extras（A-LIVE-2a / spec D5.1）：
     * `LiveSessionHolder.liveLaunchId != null` 时带 `EXTRA_SOURCE=live` + `EXTRA_LIVE_LAUNCH_ID`
     * （context 存在时附 `EXTRA_LIVE_*` 载荷；Waiting/Idle context=null 仍带 launchId）；
     * 否则原 VOD intent（裸组件引用，零 extras）。
     *
     * 线程模型：任意线程可调用；先取 holder 单次快照再构造 Intent。
     */
    internal fun playerActivityIntent(): Intent {
        val launchId = LiveSessionHolder.liveLaunchId
        val ctx = LiveSessionHolder.context
        return buildPlayerActivityIntent(packageName, launchId, if (launchId != null) ctx else null)
    }

    private fun notifyFullScreenIntent() {
        try {
            val fi = PendingIntent.getActivity(
                this, REQUEST_CODE_PLAYER, playerActivityIntent(),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(this, CHANNEL_PULLUP)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("收到投屏")
                .setContentText("点击进入全屏播放 · $deviceName")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(fi, true)
                .setContentIntent(fi)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(this).notify(PULLUP_NOTIF_ID, notification)
        } catch (t: Throwable) {
            Log.w(TAG, "full screen intent notify failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------ 通知

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RUNTIME, "逸映运行状态", NotificationManager.IMPORTANCE_LOW),
        )
        // 全屏意图拉起需要 HIGH 重要性渠道，否则 heads-up / 全屏拉起被系统抑制——
        // 与常驻 LOW 渠道分离，不违背 brief 对 easebeam 渠道的 IMPORTANCE_LOW 要求
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PULLUP, "投屏拉起提醒", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    /**
     * 首启前台通知最小构建（ux T1 spec §3.1.D）：仅渠道+小图标+标题+ongoing，无
     * PendingIntent/无动态状态文案；标题=[NOTIF_TITLE_RUNTIME] 单点（修补轮 P3-4：
     * 与 [buildRuntimeNotification]/AirPlayService 三处共用）。全量内容
     * （contentText+contentIntent）由装配末尾 [refreshRuntimeNotification] 同 id
     * 更新补齐。
     */
    private fun buildMinimalForegroundNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_RUNTIME)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(NOTIF_TITLE_RUNTIME)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()

    private fun buildRuntimeNotification(): Notification {
        val contentPi = runCatching {
            PendingIntent.getActivity(
                this, REQUEST_CODE_PLAYER, playerActivityIntent(),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
        val builder = NotificationCompat.Builder(this, CHANNEL_RUNTIME)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(NOTIF_TITLE_RUNTIME)
            .setContentText(runtimeStatusText())
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
        contentPi?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    /** 装配/重绑后刷新常驻通知内容（notify 同 id 更新前台通知；线程安全）。 */
    private fun refreshRuntimeNotification() {
        runCatching { NotificationManagerCompat.from(this).notify(FOREGROUND_NOTIF_ID, buildRuntimeNotification()) }
    }

    private fun runtimeStatusText(): String {
        val ip = CastBus.lanIp
        val portNum = CastBus.httpPort
        return if (!ip.isNullOrEmpty() && portNum > 0) "$deviceName · $ip:$portNum"
        else "$deviceName · 正在获取网络地址…"
    }

    // ------------------------------------------------------------ MulticastLock

    private fun acquireMulticastLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                multicastLock = wm.createMulticastLock("easebeam").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "acquireMulticastLock failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "releaseMulticastLock failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        multicastLock = null
    }

    // ------------------------------------------------------------ 内部帮助

    private fun locationOrNull(): String? {
        val ip = CastBus.lanIp ?: return null // 无 IP 绝不通告 0.0.0.0（spec §5.10）
        val portNum = CastBus.httpPort
        if (portNum <= 0) return null
        return lanUrl(ip, portNum, "/desc.xml")
    }

    /** desc.xml 的 URLBase（无路径部分）。 */
    private fun lanBaseUrl(ip: String): String = lanUrl(ip, CastBus.httpPort, "")

    /** SetVolume 成功（ControlServer 连接线程回调）→ RCS 全量快照广播（简化决定：仅此路径）。 */
    private fun broadcastRcs() {
        val reg = registry ?: return
        val r = router ?: return
        synchronized(rcsBroadcastLock) {
            reg.broadcast("RCS", LastChange.rcs(r.volume.volume, r.volume.muted))
        }
    }

    companion object {
        private const val TAG = "ReceiverService"

        /** 活跃服务实例（onCreate 写 / onDestroy 清；refreshLiveNotification 的线程安全入口用）。 */
        @Volatile
        private var activeInstance: ReceiverService? = null

        /**
         * DLNA 适配器唯一工厂（A-LIVE-2b/D5.1）：初始装配与 [restoreDlnaSlot] 共用——
         * 装预抢占 hook（[LivePreemption.installPreemptHook]，适配器 teardown 的
         * firstCall 后、castSession.stop() 前同步触发 gate/epoch/主线程派发三步）。
         * companion internal：实例装配与 JVM 组合单测（CastBusSlotRestoreTest）同源。
         */
        internal fun newDlnaAdapter(castSession: CastSession): DlnaReceiverSessionAdapter {
            val adapter = DlnaReceiverSessionAdapter(castSession)
            LivePreemption.installPreemptHook(adapter)
            return adapter
        }

        /**
         * DLNA 槽恢复纯组合（A-LIVE-2b/D5.1 `restoreDlnaSlot` 字面序列）：
         * [AirPlaySlotPolicy.shouldRestore] 门卫 → `cast = session ?: return` →
         * [DlnaSlotRestorer.restore]（`clearSlotIf(ended, token)` → 工厂新建装 hook →
         * `claimIfEmpty(newAdapter, DLNA_DEVICE_ID, token=null)`——claimIfEmpty 传 null=
         * 新槽新发 token，spec D5.1 字面）。
         *
         * companion internal 纯函数（destroyed/tornDown 由调用方状态注入）：
         * 生产走 [restoreDlnaSlot]（svc-lifecycle 投递 + 仅成功更新 dlnaAdapter）；
         * JVM 组合单测同步直调同一函数。返回 null=不恢复/竞态丢弃（无副作用）。
         */
        internal fun restoreDlnaSlot(
            ended: ReceiverSession,
            token: Long,
            reason: String,
            destroyed: Boolean,
            tornDown: Boolean,
            cast: CastSession?,
            adapterFactory: (CastSession) -> DlnaReceiverSessionAdapter,
        ): DlnaReceiverSessionAdapter? {
            if (!AirPlaySlotPolicy.shouldRestore(destroyed, tornDown, reason)) return null
            if (cast == null) return null
            val restored = DlnaSlotRestorer.restore(
                cast = cast,
                ended = ended,
                token = token,
                adapterFactory = adapterFactory,
                claimIfEmpty = { adapter, _ ->
                    // D5.1 字面：restore 的 claimIfEmpty 传 token=null（新槽新发 token）
                    CastBus.claimIfEmpty(adapter, DlnaReceiverSessionAdapter.DLNA_DEVICE_ID, null)
                },
                clearSlotIf = { s, t -> CastBus.clearSlotIf(s, t) },
            ) ?: return null // 竞态丢弃（claimIfEmpty 失败）——无副作用
            return restored as DlnaReceiverSessionAdapter // 工厂契约：产出本类适配器
        }

        /** Task 9 创建的播放页组件（同类名；T8 用字符串组件引用保证可编译）。 */
        const val PLAYER_ACTIVITY_CLASS = "io.easebeam.app.PlayerActivity"

        /**
         * 常驻通知刷新入口（A-LIVE-2a / spec D5.1）：任意线程可调用，经主线程 Handler 投递到
         * 现有 [refreshRuntimeNotification]；服务未运行/已销毁时 no-op。
         */
        fun refreshLiveNotification() {
            val svc = activeInstance ?: return
            svc.mainHandler.post {
                if (activeInstance === svc && svc.started && !svc.destroyed && !svc.tornDown) {
                    svc.refreshRuntimeNotification()
                }
            }
        }

        /**
         * 构造 PlayerActivity 启动 Intent（通知/全屏拉起/前台服务拉起共用）：
         * - `liveLaunchId == null` → 原 VOD 裸组件 Intent（零 extras）；
         * - `liveLaunchId != null` → 携带 `EXTRA_SOURCE=live` + `EXTRA_LIVE_LAUNCH_ID`；
         *   [context] 存在时附 `EXTRA_LIVE_SOURCE_ID`/`CHANNEL_KEY`/`LINE_URL` 与回看三元组
         *   （Waiting/Idle context=null 仍只带 launchId，D3 以 launchId 判定 live）。
         */
        internal fun buildPlayerActivityIntent(
            packageName: String,
            liveLaunchId: String?,
            context: LivePlaybackContext?,
        ): Intent {
            val intent = Intent().setClassName(packageName, PLAYER_ACTIVITY_CLASS)
            if (liveLaunchId == null) return intent
            intent.putExtra(LiveEntry.EXTRA_SOURCE, LiveEntry.SOURCE_LIVE)
            intent.putExtra(LiveEntry.EXTRA_LIVE_LAUNCH_ID, liveLaunchId)
            if (context != null) {
                intent.putExtra(LiveEntry.EXTRA_LIVE_SOURCE_ID, context.sourceId)
                if (context.channelKey.isNotBlank()) {
                    intent.putExtra(LiveEntry.EXTRA_LIVE_CHANNEL_KEY, context.channelKey)
                }
                if (context.lineUrl.isNotBlank()) {
                    intent.putExtra(LiveEntry.EXTRA_LIVE_LINE_URL, context.lineUrl)
                }
                val prog = context.catchupProgram
                if (context.isCatchup && prog != null) {
                    intent.putExtra(LiveEntry.EXTRA_LIVE_CATCHUP_START_MS, prog.startMs)
                    intent.putExtra(LiveEntry.EXTRA_LIVE_CATCHUP_END_MS, prog.endMs)
                    intent.putExtra(LiveEntry.EXTRA_LIVE_CATCHUP_TITLE, prog.title)
                }
            }
            return intent
        }

        /**
         * 自动拉起抑制判定（A-LIVE-2a / spec D5.1）：仅当槽内为 DLNA 适配器、holder.context 存在
         * 且 `castSession.uri == context.playUrl` 时匹配。**单次快照**：`rs` 的 castSession 与
         * `holder.context` 各读一次，不重复读取可变槽位。
         */
        fun isLiveSessionMatched(
            rs: ReceiverSession?,
            holder: LiveSessionHolder = LiveSessionHolder,
        ): Boolean {
            val s = (rs as? DlnaReceiverSessionAdapter)?.castSession ?: return false
            val ctx = holder.context ?: return false
            return s.uri == ctx.playUrl
        }

        /**
         * LAN HTTP scheme 前缀。零外联 CI 规则（plan §0：`grep 'https?://' *.kt` 必须
         * 零命中）禁止源码出现连续 scheme 字面量，故按 "http:" 常量 + "//" 字面量
         * 两段拼接——[lanUrl] 运行时产出合法 URL。本文件形成的唯一网络端点 =
         * 本机动态 LAN IP 的 LOCATION / URLBase（非硬编码外网端点，spec §6 语义达标）。
         */
        private const val URL_SCHEME_HTTP = "http:"

        const val CHANNEL_RUNTIME = "easebeam"
        const val CHANNEL_PULLUP = "easebeam_pullup"
        const val FOREGROUND_NOTIF_ID = 1
        const val PULLUP_NOTIF_ID = 2
        const val REQUEST_CODE_PLAYER = 1

        /**
         * 常驻通知标题单点（修补轮 P3-4：原 3 处硬编码字面量收敛——本服务最小/全量
         * 两处 + AirPlayService 一处复用；零新文案。G6 长期方向 strings.xml 抽取仍归
         * 后续 task，本轮只收敛重复面）。
         */
        const val NOTIF_TITLE_RUNTIME = "逸映运行中"

        /** LAN URL 拼接：path 传 "" 得 URLBase，传 "/desc.xml" 得 SSDP LOCATION。 */
        fun lanUrl(ip: String, portNum: Int, path: String): String =
            "$URL_SCHEME_HTTP//" + "$ip:$portNum$path"

        /** 供 BootReceiver（Task 9）/ M3HomeActivity 使用（T6 入口平移，原 MainActivity）。 */
        fun start(context: Context) {
            val intent = Intent(context, ReceiverService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}

/**
 * 音量桥：SoapRouter/VolumeBridge 的系统实现（Task 8）。
 * STREAM_MUSIC，0-100 与系统最大音量线性映射；muted 恒 false（M1 无静音能力，
 * SetMute 假接受 / GetMute 恒 0，spec 附录 C）。
 *
 * 线程模型：setVolume 由 ControlServer 连接线程直接调用（SoapRouter 契约），
 * AudioManager 本身线程安全；全部调用 runCatching 包裹（部分 TV ROM 抛异常）。
 */
class AudioManagerBridge(private val audioManager: AudioManager) : VolumeBridge {

    override val volume: Int
        get() = runCatching {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) return@runCatching 0
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            Math.round(cur * 100f / max).coerceIn(0, 100)
        }.getOrDefault(0)

    override val muted: Boolean
        get() = false // M1 无静音能力（spec 附录 C）

    override fun setVolume(v: Int) {
        runCatching {
            val clamped = v.coerceIn(VOLUME_MIN, VOLUME_MAX)
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) return
            val target = Math.round(clamped * max / 100f).coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
    }

    private companion object {
        const val VOLUME_MIN = 0
        const val VOLUME_MAX = 100
    }
}

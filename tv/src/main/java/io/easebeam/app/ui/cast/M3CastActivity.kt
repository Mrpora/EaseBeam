package io.easebeam.app.ui.cast

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.ViewOutlineProvider
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.easebeam.app.ui.ClockView
import io.easebeam.app.ui.M3Dim
import io.easebeam.app.CastBus
import io.easebeam.app.companion.CompanionWindowTracker
import io.easebeam.app.Prefs
import io.easebeam.app.R
import io.easebeam.airplay.session.AirPlaySession
import io.easebeam.app.ui.M3Fonts
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.home.KeyBarView
import io.easebeam.app.ui.home.M3Dialogs
import java.util.concurrent.Executors

/**
 * M3 投屏接收页（M3-W4 Task 1+2，spec §4.2 四态表/p3 稿帧 1-3/§8 接收态键位段）：
 * 观察事件总线桩 [CastUiBus] 渲染接收四态——待机/连接中两态（品牌「轻 投」+设备名/
 * IP:端口+状态胶囊+引导句+keybar；连接方名+地址）与已连接镜像形态（全幅 SurfaceView
 * 预留+castbar 顶栏+OK 显隐）/已连接音频形态（封面/残影+歌名/歌手+音量提示行）；
 * 「光聚」三段动效由 [LumenView] 承载。编程式 View（无 layout XML，W2 惯例）。
 *
 * **接线边界（E-5 更新）**：W4 期本页为纯桩（debug 注入门唯一生产者）；E-4 起
 * AirPlaySession/服务桥为真源（见文末终接线清单），debug 注入门并行保留（A12 走查
 * 通道）；**E-5 页面拉起接线落地**（姊妹 spec §3.3「AirPlay 逻辑会话建立即全屏」——
 * AirPlayService 桥侧 Connecting/Mirroring→[pageInForeground] 判定
 * startActivity/FSI 兜底；本页 manifest singleTask 复用形态+onNewIntent 重演生效；
 * debug 冒烟通道=AirPlaySessionDebugReceiver 会话事件注入门）。
 *
 * **宿主形态披露（LifecycleOwner）**：本页沿用 M3 页面先例=plain `Activity`（非
 * androidx ComponentActivity/LifecycleOwner），而 [CastUiBus.observe] 按 plan 钉面
 * 绑定 LifecycleOwner——内置最小 registry 宿主（lifecycle-runtime 经 appcompat 传递
 * 依赖在编译类路径，零新依赖），随本页 onCreate/onStart/onResume/onPause/onStop/
 * onDestroy 六点逐派事件，ON_DESTROY 自动解绑观察回调。
 *
 * 动画生命周期纪律：onStop 停光效归静态首帧（动画不越过后台——LumenIdleView 同族
 * 纪律），onStart/onResume 按 bus 现态重入（breathe/gather 幂等闸防重启动画）。
 * 「减少动画」降级判据（§5.3-5）在调用侧处理——M3Motion 落地归 Task 3 改派静态首帧。
 *
 * 键位（§8 接收态段逐键，G6 终装）：MENU/INFO（待机/连接中）=设置对话框（M3Dialogs
 * .settings 复用，M3HomeActivity 同接线）；BACK 待机=最小化 moveTaskToBack（不走
 * exitTarget——CastUiState KDoc 口径）；BACK 连接中=取消会话→回待机+toast
 * 「已取消连接」（M-1 取消派）；BACK 已连接=停止会话→清 bus 态+finish 回主页+toast；
 * OK 已连接镜像=castbar 显隐；音频态 OK 无行为；音量键=系统音量（不拦截）；字幕/
 * 音轨/MENU/倍速不适用（主 spec §7——MENU 已连接=消费级 no-op 恒定，T1 ②席钉面）。
 *
 * **E-4 终接线（本类当前态）**：
 * - 真源切换：四态由 AirPlaySession/服务桥经 [CastUiBus] 投递（Connecting/Mirroring/
 *   AudioOnly 自会话状态迁移点；Idle 自 Ended 落点桥——调试注入门并行保留）；
 * - [CastUiBus.onStopRequested] 停止挂点=槽内会话 teardown（M-1 分态：连接中
 *   「用户取消」/已连接「用户停止」；DLNA 适配器在槽时经 ReceiverSession.teardown
 *   跨协议一致——plan E-4 步骤 2）；onCreate 装/onDestroy 置 null 配对；
 * - [CastUiBus.onLandingNotice] 落点导航消费（非用户发起的收敛：回待机 toast 原因/
 *   回主页 toast 原因+finish）；
 * - surface 生命周期（spec §3.3 渲染目标+§9-9 红线）：holder 回调与 onResume 补挂
 *   attach（幂等）、surfaceDestroyed/onDestroy 双路 detach；
 * - onNewIntent 光聚重演（W4 挂账清偿：单实例复用 breathe/gather 重启+胶囊重置）；
 * - 音频封面解码自裸 Thread 收敛单线程 executor（E-3 §10 移交——JPEG 预算字节二次解码）。
 */
class M3CastActivity : Activity() {

    private val prefs by lazy { Prefs(this) }

    /**
     * 内置 LifecycleOwner（类 KDoc 披露）：[CastUiBus.observe] 的绑定宿主；registry
     * 事件由本页生命周期回调逐点派发（[dispatchLifecycle]）。
     */
    private val lifecycleOwner = object : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override fun getLifecycle(): Lifecycle = registry
        fun dispatch(event: Lifecycle.Event) = registry.handleLifecycleEvent(event)
    }

    private lateinit var lumen: LumenView
    private lateinit var keyBar: KeyBarView
    private lateinit var idlePanel: LinearLayout
    private lateinit var deviceLine: TextView
    private lateinit var connectingPanel: LinearLayout
    private lateinit var peerLabel: TextView
    private lateinit var addrLabel: TextView

    // ---- 已连接镜像形态（Task 2 终装）：全幅 SurfaceView 预留 + debug 提示 + castbar 顶栏
    private lateinit var mirrorPanel: FrameLayout
    private lateinit var castBar: LinearLayout
    private lateinit var castBarText: TextView
    private var castBarVisible = true

    // ---- E-4 surface 生命周期接线（spec §3.3 渲染目标 + §9-9 detach 红线）：
    // 镜像解码渲染面持有（holder 回调 attach/detach——E-2 MirrorPipeline 契约：
    // attach(surface) 幂等、detachSurface() 释放解码器+入队门丢弃直至再 attach）
    private lateinit var mirrorSurface: SurfaceView

    /** 渲染面在窗标志（surfaceCreated/Destroyed 维护——attach 只在面有效窗口发生）。 */
    @Volatile
    private var surfaceReady = false

    /**
     * 会话绑定句柄（E-4）：[CastBus.session] 中最新的 [AirPlaySession] 快照——onDestroy
     * detach 时槽可能已被 Ended 延迟清槽窗清空（landingSink 桥先 post(Idle) 再清槽），
     * 快照兜底保证 §9-9「Activity 销毁即 detach」恒可达（pipeline release 后 detach 指令
     * 恒入队不执行——线程退出后队列沉睡，无害）。
     */
    private var boundSession: AirPlaySession? = null

    /** 音频封面后台解码执行器（E-4——E-3 挂账「M3CastActivity raw-Thread 收敛」：单线程
     *  daemon 替换裸 Thread；会话侧解码链产出 JPEG 预算字节，本页只做二次解码回填）。 */
    private val artExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "m3-cast-art-apply").apply { isDaemon = true }
        }

    /**
     * 停止挂点（E-5 I-7 挂点重叠窗守卫——onCreate 内联 lambda 字段化）：进程级单槽
     * [CastUiBus.onStopRequested]，旧实例 onDestroy 晚于新实例 onCreate 时裸 `= null`
     * 会摘掉新实例挂点（BACK 取消/停止双双失灵）；字段化后 onDestroy 以引用同一性
     * 守卫清除（槽仍指本实例闭包才置 null）。M-1 分态语义逐字不动（连接中「用户取消」/
     * 已连接「用户停止」；DLNA 适配器在槽时经 ReceiverSession.teardown 跨协议一致）。
     * 槽空（调试注入形态）=无远端动作，W4 UI 面语义保留。
     */
    private val stopHook: () -> Unit = {
        val session = CastBus.session
        when (CastUiBus.current) {
            is CastUiState.Connecting -> session?.teardown(AirPlaySession.REASON_USER_CANCEL)
            else -> session?.teardown(AirPlaySession.REASON_USER_STOP)
        }
    }

    /**
     * 落点导航消费挂点（E-5 同 [stopHook] 身份守卫字段化）：服务桥派发——非用户主动
     * 发起的会话收敛：BackToIdle=留守 toast 原因；GoHome=toast 原因+finish 回主页。
     * runOnUiThread=landingSink 在引擎/服务收敛线程触发时 marshal 主线程（UI 面安全）。
     */
    private val landingHook: (CastUiBus.LandingNotice) -> Unit = { notice ->
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (notice) {
                is CastUiBus.LandingNotice.BackToIdle -> toastText(notice.toast)
                is CastUiBus.LandingNotice.GoHome -> {
                    toastText(notice.toast)
                    finish() // 回主页（任务栈落回——BACK 同款落点，D7 不支持后台化）
                    M3Motion.applyNavTransition(this, isEnter = false)
                }
            }
        }
    }

    // ---- 已连接音频形态（Task 2 终装；M-1 修复补标签+连接方行）：封面/光斑残影 +
    // 「正在音频投屏」标签 + 歌名/歌手 + 连接方名 + 音量提示行（spec §4.2 音频行五要素）
    private lateinit var audioPanel: LinearLayout
    private lateinit var audioResidual: View
    private lateinit var audioArt: ImageView
    private lateinit var audioLabel: TextView
    private lateinit var audioTitle: TextView
    private lateinit var audioArtist: TextView
    private lateinit var audioPeer: TextView
    private lateinit var audioHint: TextView

    /** 音频封面解码回填闸（异步解码完成时 bus 态已易主/已离开本态则弃图——防串图）。 */
    private var audioRenderToken: CastUiState.AudioOnly? = null

    /** 面板互换的目标引用（淡出 withEndAction 的竞态闸——见 [swapPanels]）。 */
    private var visiblePanel: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleOwner.dispatch(Lifecycle.Event.ON_CREATE)
        setContentView(buildContent())
        // 页面转场挂接（M3-W4 T3 fade-through 唯一转场；减少动画=直切。plan Task 3
        // Modify 清单未列本页——spec §5.2「主页→各页」口径含接收页，披露补挂）
        M3Motion.applyNavTransition(this, isEnter = true)
        applyIdleTexts()
        // 事件接线：粘性补发现态（am start 晚于注入广播时状态不丢）；ON_DESTROY 随
        // registry 派发自动解绑
        CastUiBus.observe(lifecycleOwner) { state -> render(state) }
        // E-4 终接（W4 空→真源）+E-5 字段化：停止/落点挂点装槽（onCreate 装——
        // onDestroy 引用同一性守卫清除，见 [stopHook]/[landingHook] KDoc）
        CastUiBus.onStopRequested = stopHook
        CastUiBus.onLandingNotice = landingHook
    }

    override fun onStart() {
        super.onStart()
        lifecycleOwner.dispatch(Lifecycle.Event.ON_START)
        // C-1 挂账披露（②席 W4 T2 顺手清偿，行为零改）：onCreate 里 observe 的粘性补发
        // （主线程异步）与本行 render(current) 对同一态构成**双重渲染**——正确性依赖两个
        // 幂等闸兜住：①LumenView breathe/gather 段旗幂等（二次 render 不重启动画）；
        // ②swapPanels 幂等（同目标面板 wasHidden=false 且 alpha==1 时零动画、异面板互斥
        // 淡入淡出收敛同一 visiblePanel）。任何一闸失效即现闪烁/动画重入，改动此二者时
        // 必须回核本双重渲染路径。
        render(CastUiBus.current) // 后台回来重入光效（onStop 已停段）
    }

    override fun onResume() {
        super.onResume()
        lifecycleOwner.dispatch(Lifecycle.Event.ON_RESUME)
        // E-5 拉起判别旗标置位（AirPlayService 会话拉起双检读取——见 companion KDoc）
        pageInForeground = true
        CompanionWindowTracker.onActivityResumed(this, "CAST")
        CompanionWindowTracker.onHomeStopRequest = {
            runCatching { CastUiBus.onStopRequested?.invoke() }
            if (!isFinishing) finish()
        }
        // E-4 surface 接线（spec §3.3 渲染目标）：后台回来重入时面已有效则补 attach
        // （幂等——E-2 契约「重复 attach 同 surface 幂等」；面未就绪由 holder 回调承接）
        if (CastUiBus.current is CastUiState.Mirroring) tryAttachMirrorSurface()
    }

    override fun onPause() {
        super.onPause()
        lifecycleOwner.dispatch(Lifecycle.Event.ON_PAUSE)
        // E-5 拉起判别旗标复位（finish 路径 onPause 先于 onDestroy——覆盖完整）
        pageInForeground = false
        CompanionWindowTracker.onActivityPaused(this)
        CompanionWindowTracker.onHomeStopRequest = null
    }

    override fun onStop() {
        super.onStop()
        lifecycleOwner.dispatch(Lifecycle.Event.ON_STOP)
        // 动画不越过生命周期（LumenIdleView 同族纪律）：后台不停光效空耗
        lumen.stopAll()
    }

    override fun onDestroy() {
        lifecycleOwner.dispatch(Lifecycle.Event.ON_DESTROY) // bus 观察自动解绑
        // E-4 配对解除（进程级 bus 挂点——Activity 引用防泄漏，onCreate 安装配对）。
        // E-5 I-7 挂点重叠窗守卫：仅当槽仍指**本实例**闭包才置 null——旧实例 onDestroy
        // 晚于新实例 onCreate 的重叠窗（如停机 finish 与服务拉起新实例交叠）裸置 null
        // 会摘掉新实例挂点（BACK 停止/落点导航双双失灵）。singleTask 复用路径（onNewIntent）
        // 不产生第二实例，本守卫为跨任务残余窗保险。
        if (CastUiBus.onStopRequested === stopHook) CastUiBus.onStopRequested = null
        if (CastUiBus.onLandingNotice === landingHook) CastUiBus.onLandingNotice = null
        // §9-9 红线：Activity 销毁即 detach（E-2 契约——释放解码器+surface 置空；后续帧
        // 入队门丢弃直至再 attach）。槽已清（延迟清槽窗）由 boundSession 快照兜底。
        detachMirrorSurface()
        artExecutor.shutdownNow() // 封面解码执行器配对关停（在途任务中断——弃图闸兜底）
        super.onDestroy()
    }

    /**
     * E-4 挂账清偿「onNewIntent 光聚重演」（W4 出口备忘——plan E-4 步骤 4）：单实例复用
     * 路径（CLEAR_TOP|SINGLE_TOP/singleTask 形态——W4 惯例同 PlayerActivity）二次拉起本页
     * 时重演光聚段+状态胶囊重置。stopAll 段旗归 NONE——breathe/gather 幂等闸放行重启；
     * 已连接态重入 bloom 淡出重演（面板互换幂等闸收敛同一 visiblePanel）。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        applyIdleTexts() // 状态胶囊/设备行重置（设备名/IP 现值回读）
        lumen.stopAll()
        render(CastUiBus.current)
    }

    // ------------------------------------------------------------ 四态渲染

    private fun render(state: CastUiState) {
        // M-4 后台守卫：STOPPED/CREATED 态不渲染（动画不越过生命周期——类 KDoc 纪律；
        // TV 接收端常态后台，moveTaskToBack 后 bus post 照常派发即后台空转光效）。
        // 补渲染由 onStart 的 render(CastUiBus.current) 天然承接——bus 现态恒可重放，
        // 粘性语义无损（onCreate→onStart 窗口的粘性补发早退亦被 onStart 兜住）。
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        when (state) {
            is CastUiState.Idle -> {
                applyIdleTexts()
                lumen.breathe()
                keyBar.visibility = View.VISIBLE
                keyBar.setActions(*idleKeyActions().toTypedArray())
                swapPanels(idlePanel)
            }
            is CastUiState.Connecting -> {
                peerLabel.text = state.peer
                addrLabel.text = getString(R.string.m3_cast_connecting_addr, state.addr)
                lumen.gather()
                keyBar.visibility = View.GONE
                swapPanels(connectingPanel)
            }
            is CastUiState.Mirroring -> {
                // 光斑化作内容（260ms 淡出→镜像形态，spec §4.2 帧 3）：全幅 SurfaceView
                // （E-4 接线 MirrorPipeline surface——holder 回调 attach；重入面已有效时
                // 此处补挂，幂等）+castbar 顶栏；castbar 恒随态重入复位为显（OK 显隐只在
                // 本态会话内有效，不跨态记忆）
                keyBar.visibility = View.GONE
                castBarText.text = getString(R.string.m3_cast_mirroring_line, state.peer)
                showCastBar()
                lumen.bloomToContent {
                    swapPanels(mirrorPanel)
                    tryAttachMirrorSurface()
                }
            }
            is CastUiState.AudioOnly -> {
                // 光斑收拢后不化作画面（AP-V1）：标签+封面/残影+歌名/歌手+连接方名+
                // 音量提示行（spec §4.2 音频行五要素；无进度条——姊妹 spec §9 诚实省略）
                keyBar.visibility = View.GONE
                applyAudioContent(state)
                lumen.bloomToContent { swapPanels(audioPanel) }
            }
        }
    }

    /** 待机文案（设备名/IP:端口——排障信息，spec §4.2 待机行/T8 ①席 I2；网络未就绪降级）。 */
    private fun applyIdleTexts() {
        val ip = CastBus.lanIp
        val addr = when {
            ip == null -> null
            CastBus.httpPort > 0 -> "$ip:${CastBus.httpPort}"
            else -> ip
        }
        deviceLine.text = if (addr != null) {
            getString(R.string.m3_cast_device_line, prefs.deviceName, addr)
        } else {
            prefs.deviceName
        }
    }

    /** 面板互换：目标淡入/其余淡出（220ms dur-osd decelerate，spec §5.1；纯 alpha 红线合规）。 */
    private fun swapPanels(target: View) {
        val osdMs = resources.getInteger(R.integer.m3_dur_osd).toLong()
        visiblePanel = target
        for (panel in listOf(idlePanel, connectingPanel, mirrorPanel, audioPanel)) {
            if (panel === target) {
                // M-2 重入修（①席审查：A→B→A <220ms 目标面板永久不可见）：目标分支先
                // cancel 旧 VPA——A 淡出中途再成目标时旧淡出仍在驱 alpha→0，旧实现
                // 「仅 visibility != VISIBLE 才起淡入」跳过、A 停在 VISIBLE+alpha 0 卡死。
                // VPA cancel 不触发 withEndAction（cancel 安全侧）——GONE 化 end 动作不误发。
                panel.animate().cancel()
                val wasHidden = panel.visibility != View.VISIBLE
                if (wasHidden) {
                    panel.alpha = 0f
                    panel.visibility = View.VISIBLE
                }
                if (wasHidden || panel.alpha < 1f) {
                    // 无条件动画回 alpha 1（新显=0→1 全程；重入=现值→1 补完，无闪跳）
                    panel.animate().alpha(1f).setDuration(osdMs)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
            } else if (panel.visibility == View.VISIBLE) {
                panel.animate().alpha(0f).setDuration(osdMs)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        // 竞态闸：淡出中途目标易主则不隐藏（cancel 路径不进本 end 动作）
                        if (visiblePanel !== panel) panel.visibility = View.GONE
                    }
                    .start()
            }
        }
    }

    // ------------------------------------------------------------ 音频形态内容（Task 2）

    /**
     * 音频形态文本/封面装配（plan Task 2 Produces；M-1 修复：标签恒显+peer 非空装配）：
     * 标签（[audioLabel]，m3_cast_audio_placeholder「正在音频投屏」——spec §4.2 行首要素）
     * 恒显；peer「连接方：<peer>」非空即显（空/blank 诚实省略，同歌名空省略惯例）；
     * 歌名 PanelS/歌手 BodyS2 均可空（RAOP 元数据不保证齐全——空即隐行，诚实省略）；
     * 封面 art 有则**主线程外解码**（后台线程解码防 ANR，plan 钉面）成功回填 ImageView，
     * 无则光斑残影静态（[audioResidual] 径向渐变——LumenView 同源手法、零动画，品牌层
     * 纪律见 LumenView 类注）。回填闸=[audioRenderToken]（态易主弃图）+STARTED 守卫
     * （M-4 同款：解码完成晚于 onStop 则弃，粘性补发/本行兜底重放）。
     *
     * E-4 挂账清偿（①席 C-2 收敛+E-3 §10 移交）：裸 `Thread`+runOnUiThread 收敛为
     * [artExecutor] 单线程 daemon executor——E-3 会话侧解码链已产出像素预算内 JPEG(q90)
     * 字节（220dp 槽×2 上界），本页只做二次解码回填（成本有界）；单线程=封面交付天然
     * 串行（多帧元数据乱序解码防线——FIFO 交付序=元数据到达序），行为面不变。
     */
    private fun applyAudioContent(state: CastUiState.AudioOnly) {
        audioRenderToken = state
        audioPeer.text = getString(R.string.m3_cast_audio_peer, state.peer)
        audioPeer.visibility =
            if (state.peer.isNotBlank()) View.VISIBLE else View.GONE
        audioTitle.text = state.title ?: ""
        audioTitle.visibility = if (state.title != null) View.VISIBLE else View.GONE
        audioArtist.text = state.artist ?: ""
        audioArtist.visibility = if (state.artist != null) View.VISIBLE else View.GONE
        // 复位为残影分支（上一次会话残留封面清面——防跨会话串图）
        audioArt.setImageBitmap(null)
        audioArt.visibility = View.GONE
        audioResidual.visibility = View.VISIBLE
        val bytes = state.art ?: return
        try {
            artExecutor.execute {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val bitmap = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    val sample = io.easebeam.airplay.audio.CoverArtCodec.sampleSizeFor(
                        bounds.outWidth,
                        bounds.outHeight,
                        io.easebeam.airplay.audio.CoverArtCodec.DEFAULT_BUDGET_PX,
                    )
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } else {
                    null
                }
                runOnUiThread {
                    if (bitmap == null) return@runOnUiThread // 坏字节→残影分支兜底
                    if (audioRenderToken !== state) return@runOnUiThread // 态已易主
                    if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        return@runOnUiThread // 后台不渲染（onStart 重放接管）
                    }
                    audioArt.setImageBitmap(bitmap)
                    audioArt.visibility = View.VISIBLE
                    audioResidual.visibility = View.GONE
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 页面销毁竞态（onDestroy shutdownNow 后迟到的 render 面不可达——防御面，
            // AirPlaySession.scheduleArtDecode 同款纪律）
        }
    }

    // ------------------------------------------------------------ surface 生命周期（E-4，spec §3.3/§9-9）

    /**
     * 当前活跃 AirPlay 会话快照（[boundSession] 刷新单点）：槽内是本协议会话即取并记录
     * （销毁期 detach 兜底句柄）；DLNA 适配器在槽/槽空返回快照（可能 null——无可挂面）。
     */
    private fun currentAirPlaySession(): AirPlaySession? =
        (CastBus.session as? AirPlaySession)?.also { boundSession = it } ?: boundSession

    /** 渲染目标接入（面有效且会话可达才 attach——E-2 契约幂等，重复调用无害）。 */
    private fun tryAttachMirrorSurface() {
        if (!surfaceReady) return
        currentAirPlaySession()?.mirrorPipeline?.attach(mirrorSurface.holder.surface)
    }

    /** 渲染目标摘除（§9-9：surface 销毁/Activity 销毁即 detach——释放解码器+面置空）。 */
    private fun detachMirrorSurface() {
        boundSession?.mirrorPipeline?.detachSurfaceAndAwait()
    }

    // ------------------------------------------------------------ castbar 显隐（Task 2，OK 键行为面）

    /** 态重入复位为显（不动画——render 路径同族：可见性直派，OK 交互路径才走 220ms alpha）。 */
    private fun showCastBar() {
        castBarVisible = true
        castBar.animate().cancel()
        castBar.visibility = View.VISIBLE
        castBar.alpha = 1f
    }

    /**
     * OK 显隐 castbar（plan Task 2 Produces：220ms=token dur-osd；纯 alpha+visibility
     * ——§5.3 红线合规，与 [swapPanels] 同款 cancel/竞态闸纪律）。
     */
    private fun toggleCastBar() {
        val osdMs = resources.getInteger(R.integer.m3_dur_osd).toLong()
        castBarVisible = !castBarVisible
        castBar.animate().cancel()
        if (castBarVisible) {
            castBar.visibility = View.VISIBLE
            castBar.animate().alpha(1f).setDuration(osdMs)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            castBar.animate().alpha(0f).setDuration(osdMs)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (!castBarVisible) castBar.visibility = View.GONE
                }
                .start()
        }
    }

    // ------------------------------------------------------------ 键位（§8 接收态段逐键）

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                val state = CastUiBus.current
                if (state is CastUiState.Idle) {
                    // 待机=最小化到后台（M1 主页语义；不走 exitTarget——纯函数口径）
                    moveTaskToBack(true)
                    return true
                }
                when (val target = CastUiState.exitTarget(state)) {
                    is CastUiState.ExitTarget.Stay -> {
                        // 连接中 BACK=取消会话→回待机（R3-1 取消派——最小化违 D7）；
                        // E-4：挂点=teardown(「用户取消」)（同步收敛 Ended→落点桥 post(Idle)
                        // 去重合并，本行 post 为调试注入/槽空形态兜底）
                        CastUiBus.onStopRequested?.invoke()
                        CastUiBus.post(CastUiState.Idle)
                        toast(R.string.m3_toast_cast_cancelled)
                    }
                    is CastUiState.ExitTarget.GoHome -> {
                        // 已连接 BACK=停止会话→回主页（不支持后台化，D7）；E-4：挂点=
                        // teardown(「用户停止」)——落点桥对该 reason 免派导航通知（BACK 本地
                        // 面已 toast+finish，单 toast 纪律）
                        CastUiBus.onStopRequested?.invoke()
                        CastUiBus.post(CastUiState.Idle) // 清 bus 状态（调试注入/槽空形态兜底）
                        toast(target.toastRes)
                        finish() // 任务栈落回主页
                        M3Motion.applyNavTransition(this, isEnter = false) // 退出侧挂接（BACK 回主页 fade-through）
                    }
                }
                return true
            }
            // MENU/INFO 等价键别名（M2 规则）：待机/连接中=设置对话框（M3HomeActivity
            // 无焦点上下文同款接线）；已连接（镜像/音频）=**消费级 no-op 恒定口径**
            // （D7：本页 MENU 不开字幕音轨面板——镜像流无轨、音频传输控制走源端；
            // §8 键位表已连接行零 MENU 项）。**钉面（①席审查 M-4 顺手项）：Task 2
            // castbar/音频形态终装不得翻面改派**——MENU 恒不出面板、不开 castbar、
            // 不开设置；行为面归 OK（castbar 显隐）与 BACK（停止会话）。
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                if (CastUiBus.current is CastUiState.Idle || CastUiBus.current is CastUiState.Connecting) {
                    M3Dialogs.settings(this, null) { applyIdleTexts() } // 设备名落盘回显
                }
                return true
            }
            // OK：待机/连接中无键位定义（§3.2 接收态无焦点 UI）；已连接镜像=castbar 显隐
            // （Task 2 终装接线——[toggleCastBar]，220ms alpha）；音频态=无行为（§8，传输
            // 控制走源端）。音量键不拦截=系统音量（§8，父类默认路径）。
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (CastUiBus.current is CastUiState.Mirroring) toggleCastBar()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show() // M3BrowseActivity 同款
    }

    /** 动态文案 toast（E-4 落点导航——会话 reason 人读中文原文，主 spec §3.2「toast 原因」）。 */
    private fun toastText(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------ 编程式装配（p3 稿帧 1-2）

    private fun buildContent(): View {
        val margin = resources.getDimensionPixelSize(R.dimen.m3_page_margin)

        // 中央态面板列（四面板叠放，互斥可见性+alpha 互换；z 序在光效之上）
        idlePanel = buildIdlePanel(margin)
        connectingPanel = buildConnectingPanel(margin)
        mirrorPanel = buildMirrorPanel(margin)
        audioPanel = buildAudioPanel(margin)
        val stateColumn = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            addView(idlePanel, centerParams())
            addView(connectingPanel, centerParams())
            addView(mirrorPanel, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(audioPanel, centerParams())
        }

        lumen = LumenView(this)
        keyBar = KeyBarView(this)

        return FrameLayout(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_bg)) // M-3：裸 getColor 系 API 23+，minSdk 21 崩
            // z 序：光效底层（品牌层唯一——三层同心计单一合成元素，§5.3-7）→ 态面板 → 键位条
            addView(lumen, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(stateColumn, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(keyBar, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.m3_keybar_height),
                Gravity.BOTTOM,
            ))
            // M12：根 FrameLayout 右上角独立时钟浮层（z 序最后 addView——四态面板/键位条/
            // castBar 显隐均不覆盖；不挂 mirrorPanel/castBar，四态常驻）
            addView(buildClockOverlay(), FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = this@M3CastActivity.dp(CLOCK_MARGIN_DP)
                marginEnd = this@M3CastActivity.dp(CLOCK_MARGIN_DP)
            })
        }
    }

    /** 投屏页右上角时钟浮层（M12）：rgba(0,0,0,.42) 圆角 8dp 衬底 + m3_text_primary 文本。 */
    private fun buildClockOverlay(): ClockView = ClockView(this).apply {
        setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_primary))
        setPadding(
            this@M3CastActivity.dp(CLOCK_PAD_H_DP), this@M3CastActivity.dp(CLOCK_PAD_V_DP),
            this@M3CastActivity.dp(CLOCK_PAD_H_DP), this@M3CastActivity.dp(CLOCK_PAD_V_DP),
        )
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(android.graphics.Color.argb((0.42f * 255).toInt(), 0, 0, 0))
            cornerRadius = this@M3CastActivity.dp(CLOCK_CORNER_RADIUS_DP).toFloat()
        }
        isFocusable = false
        isClickable = false
    }

    /** 待机面板（p3 稿帧 1）：品牌+设备/IP+状态胶囊+引导句（双面板共容见 buildContent）。 */
    private fun buildIdlePanel(margin: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        visibility = View.GONE // 首个 render 淡入（粘性补发驱动）
        setPadding(margin, 0, margin, 0)

        addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_Display).apply {
            text = getString(R.string.m3_app_brand) // 字距 .14em 在 Display 档（p3 稿同值）
        })

        // 设备名 · IP:端口（20px tertiary——token 表 20px 档仅 PanelS Medium：字号取档、
        // 字重/色按 p3 稿 .dev 覆盖=Regular+tertiary，披露口径）
        deviceLine = TextView(this@M3CastActivity, null, 0, R.style.M3Text_PanelS).apply {
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_tertiary))
            typeface = M3Fonts.regular(this@M3CastActivity)
            letterSpacing = DEVICE_LINE_LETTER_SPACING // p3 稿 .dev .06em
            // W4 折行回归——单行语义（设备名·地址行）
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(deviceLine, columnParams(DEV_LINE_TOP_DP))

        // 状态胶囊（m3_surface 底+m3_divider 描边圆角 999+静态 accent 点；p3 稿 .st。
        // 点不呼吸——§5.2 动效清单本页唯一动效=光聚（红线每屏品牌层 ≤1），p3 稿 .dot
        // 的 2.4s 呼吸系 p2 主页样式带入，以 §5.2 规范表为准，偏离披露）
        val pill = LinearLayout(this@M3CastActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_surface))
                setStroke(dp(PILL_STROKE_DP), ContextCompat.getColor(this@M3CastActivity, R.color.m3_divider))
                cornerRadius = dp(PILL_RADIUS_DP).toFloat() // 胶囊 999（spec §2.3，500dp 近似）
            }
            val padV = dp(PILL_PAD_V_DP)
            val padH = dp(PILL_PAD_H_DP)
            setPadding(padH, padV, padH, padV)
            addView(View(this@M3CastActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_accent))
                }
            }, LinearLayout.LayoutParams(dp(DOT_SIZE_DP), dp(DOT_SIZE_DP)))
            addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_PanelS).apply {
                text = getString(R.string.m3_cast_idle_pill)
                setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_primary))
                typeface = M3Fonts.regular(this@M3CastActivity) // p3 稿 .st 400 字重（20px 档取 PanelS，同 deviceLine 口径）
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(DOT_GAP_DP) })
        }
        addView(pill, columnParams(WAIT_TOP_DP).apply { gravity = Gravity.CENTER_HORIZONTAL })

        // 引导句（AP-V3 双协议句=m3_guide_persistent 同文复用；18px→BodyS2）
        addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            text = getString(R.string.m3_guide_persistent)
            gravity = Gravity.CENTER
        }, columnParams(GUIDE_TOP_DP))
    }

    /** 连接中面板（p3 稿帧 2）：品牌+连接方名 TitleM+地址 BodyS2（色 tertiary 按 p3 稿 .connname span）。 */
    private fun buildConnectingPanel(margin: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        visibility = View.GONE
        setPadding(margin, 0, margin, 0)

        addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_Display).apply {
            text = getString(R.string.m3_app_brand)
        })

        peerLabel = TextView(this@M3CastActivity, null, 0, R.style.M3Text_TitleM).apply {
            maxLines = 1 // W4 折行回归——单行语义（连接方名）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(peerLabel, columnParams(PEER_TOP_DP))

        addrLabel = TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_tertiary))
        }
        addView(addrLabel, columnParams(ADDR_TOP_DP))
    }

    /**
     * 已连接·镜像形态（spec §4.2 帧 3/p3 稿帧 3，Task 2 终装）：全幅 SurfaceView 预留
     * （**本 wave 不接解码**——W6+ MirrorPipeline 下行 surface；现状=窗口底色黑帧）+
     * 居中提示「镜像画面渲染面」（**仅 debug 构建显示**——plan Task 2 Interfaces 钉面，
     * 门=ApplicationInfo.FLAG_DEBUGGABLE 而非 BuildConfig.DEBUG——io.easebeam.app
     * .BuildConfig 类不存在，RecordContext.kt 同款实测核物口径）+castbar 顶栏（绿点+
     * 「%s 正在镜像 · 局域网直连」+键位提示「OK 控制条 · BACK 停止镜像」，spec §4.2
     * 帧 3 列 3 逐字）。
     *
     * **SurfaceView×alpha 披露**：SurfaceView 揭示层不参与 View alpha 合成（API 24 前
     * 完全豁免）——本 wave 面板黑帧期 swapPanels 淡入只影响提示与 castbar 透明度语义，
     * W6+ 真实画面接入时 surface 首帧直显（无淡入），行为差异如实披露归 W6+ 承接。
     */
    private fun buildMirrorPanel(margin: Int): FrameLayout = FrameLayout(this).apply {
        visibility = View.GONE
        // 全幅渲染面（SurfaceView z 序=窗口揭露层，天然在面板兄弟 View 之下——提示/
        // castbar 不被遮挡）。E-4 接线：holder 回调 attach/detach（E-2 MirrorPipeline
        // 契约——面有效窗口内 attach 幂等；面板 GONE→surface 销毁→detach 释放解码器）
        mirrorSurface = SurfaceView(this@M3CastActivity).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = true
                    tryAttachMirrorSurface()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    tryAttachMirrorSurface() // 同面尺寸变化幂等（重建键=params 变化归管线裁决器）
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    detachMirrorSurface() // 面销毁先于系统回收——解码器先行释放（§9-9 同语义）
                }
            })
        }
        addView(mirrorSurface, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        // debug 提示（居中；release 零此 View 可见面）
        val debugHint = TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            text = getString(R.string.m3_cast_mirror_placeholder)
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_disabled))
            letterSpacing = MIRROR_HINT_LETTER_SPACING // p3 稿帧 3 .film 提示 .08em
            visibility = if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                View.VISIBLE
            } else {
                View.GONE
            }
            setPadding(margin, 0, margin, 0)
        }
        addView(debugHint, centerParams())
        // castbar 顶栏（spec §4.2 帧 3「顶栏」——贴上边=overscan 贴边侧 ≥48dp 红线落点
        // [CASTBAR_OVERSCAN_TOP_DP]；底衬=KeyBarView 同款黑色淡出遮罩镜像（.85 黑→透明
        // 等距三停点近似 50%，偏离披露同源——GradientDrawable positions 参数 API 29+）
        castBar = LinearLayout(this@M3CastActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 遮罩基色/满标 α 收编 CastKeycaps 单点（E-4 挂账——原本地色值字面量删除；
            // 停点曲线 217/108/0 系顶栏向渐变独立值，与底栏三停点语义不同——本地保留）
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    ColorUtils.setAlphaComponent(CastKeycaps.SCRIM_COLOR, CastKeycaps.SCRIM_ALPHA_FULL),
                    ColorUtils.setAlphaComponent(CastKeycaps.SCRIM_COLOR, CastKeycaps.SCRIM_ALPHA_FULL / 2),
                    ColorUtils.setAlphaComponent(CastKeycaps.SCRIM_COLOR, 0),
                ),
            )
            // M12 §4.5：右 padding 让位右上角时钟（m3_page_margin + 48 + 72 + 16 = 208dp，
            // 与播放页 topBar 同参），行尾键位提示不与时钟重叠
            setPadding(
                margin,
                dp(CASTBAR_OVERSCAN_TOP_DP),
                margin + dp(CLOCK_MARGIN_DP) + dp(CLOCK_RESERVE_DP) + dp(CLOCK_GAP_DP),
                dp(CASTBAR_PAD_BOTTOM_DP),
            )
            // 绿点（accent 静态——光聚是本页唯一动效，castbar 点不呼吸，§5.2 同待机胶囊口径）
            addView(View(this@M3CastActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_accent))
                }
            }, LinearLayout.LayoutParams(dp(DOT_SIZE_DP), dp(DOT_SIZE_DP)))
            addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_PanelS).apply {
                setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_primary))
                castBarText = this // 文本随 Mirroring 态 peer 逐次装配（render 分支）
                maxLines = 1 // W4 折行回归——单行语义（投屏条状态短语）
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = dp(DOT_GAP_DP) })
            addView(TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
                text = getString(R.string.m3_cast_mirroring_keys)
                setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_tertiary))
            })
        }
        addView(castBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ))
    }

    /**
     * 已连接·纯音频形态（AP-V1，spec §4.2 音频行文本稿，Task 2 终装；spec-only 无独立
     * 设计稿——以 §4.2 行文本为准）：「正在音频投屏」标签（M-1 修复复用孤儿键
     * m3_cast_audio_placeholder，BodyS2 tertiary——与歌名 PanelS/歌手 secondary 层级区分）
     * +封面（art 有则 Bitmap 显示——解码回填见 [applyAudioContent]）/无则光斑残影静态
     * （径向渐变零动画）+歌名 PanelS+歌手 BodyS2+连接方名行（M-1 修复新增键
     * m3_cast_audio_peer）+音量提示行（**无进度条**——M-2/R3-2 诚实省略）。
     */
    private fun buildAudioPanel(margin: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        visibility = View.GONE
        setPadding(margin, 0, margin, 0)

        // 顶部标签「正在音频投屏」（spec §4.2 行首要素；M3Text_BodyS2 tertiary + .08em
        // 字距——渲染面提示同款微调口径，与歌名/歌手层级区分）
        audioLabel = TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            text = getString(R.string.m3_cast_audio_placeholder)
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_tertiary))
            letterSpacing = AUDIO_LABEL_LETTER_SPACING
        }
        addView(audioLabel, columnParams(AUDIO_LABEL_TOP_DP))

        // 封面槽（220dp=m3_lumen_layer_small 层径同值 token 外复用披露；圆角 m3_radius_card）
        val artSize = resources.getDimensionPixelSize(R.dimen.m3_lumen_layer_small)
        val radius = resources.getDimensionPixelSize(R.dimen.m3_radius_card).toFloat()
        val artSlot = FrameLayout(this@M3CastActivity).apply {
            clipChildren = false
            clipToPadding = false
            // 残影分支（LumenView 同源径向渐变手法——静态，零动画，品牌层纪律同 §5.2）
            audioResidual = View(this@M3CastActivity).apply {
                background = GradientDrawable().apply {
                    gradientType = GradientDrawable.RADIAL_GRADIENT
                    setColors(intArrayOf(
                        ColorUtils.setAlphaComponent(
                            ContextCompat.getColor(this@M3CastActivity, R.color.m3_accent), RESIDUAL_ALPHA,
                        ),
                        0x00000000,
                    ))
                    setGradientRadius(artSize / 2f)
                }
            }
            addView(audioResidual, FrameLayout.LayoutParams(artSize, artSize))
            // 封面分支（解码完成回填显；圆角裁切=outline 系 View 属性零动画红线无涉）
            audioArt = ImageView(this@M3CastActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                visibility = View.GONE
            }
            addView(audioArt, FrameLayout.LayoutParams(artSize, artSize))
        }
        addView(artSlot, FrameLayout.LayoutParams(artSize, artSize).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(AUDIO_ART_TOP_DP) // 标签→封面间距（标签行新插后补）
        })

        audioTitle = TextView(this@M3CastActivity, null, 0, R.style.M3Text_PanelS).apply {
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（曲目名）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(audioTitle, columnParams(AUDIO_TITLE_TOP_DP))

        audioArtist = TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_secondary))
            maxLines = 1 // W4 折行回归——单行语义（歌手名）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(audioArtist, columnParams(AUDIO_ARTIST_TOP_DP))

        // 连接方名行（M-1 修复：spec §4.2 音频行「连接方名」要素——文本随态装配于
        // [applyAudioContent]，peer 空/blank 诚实省略；TitleS primary，与歌手层级区分）
        audioPeer = TextView(this@M3CastActivity, null, 0, R.style.M3Text_TitleS).apply {
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_primary))
            maxLines = 1 // W4 折行回归——单行语义（连接方名行）
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        addView(audioPeer, columnParams(AUDIO_PEER_TOP_DP))

        // 音量提示行（§7 音量键=系统音量；BodyS2 tertiary）
        audioHint = TextView(this@M3CastActivity, null, 0, R.style.M3Text_BodyS2).apply {
            text = getString(R.string.m3_cast_audio_volume_hint)
            setTextColor(ContextCompat.getColor(this@M3CastActivity, R.color.m3_text_tertiary))
        }
        addView(audioHint, columnParams(AUDIO_HINT_TOP_DP))
    }

    private fun centerParams(): FrameLayout.LayoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.CENTER,
    )

    private fun columnParams(topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topDp) }

    private fun idleKeyActions(): List<Pair<String, String>> = listOf(
        CastKeycaps.KEY_CAP_MENU to getString(R.string.m3_keybar_menu_settings),
        getString(R.string.m3_key_name_back) to getString(R.string.m3_keybar_back_hint),
    )

    private fun dp(v: Int): Int = M3Dim.dp(this, v)

    /**
     * companion 放开为默认可见（E-5）：[pageInForeground] 跨文件消费方=AirPlayService
     * 拉起判别；既有常量随 companion 放开为默认可见（零跨文件消费方，grep 核对在案
     * ——他文件同名常量系独立声明先例：PlayerActivity.KEY_NAME_MENU/StatusBarView
     * pill 系，非本类成员消费方）。
     */
    companion object {

        /**
         * 接收页前台旗标（E-5 页面拉起判别——姊妹 spec §3.3「逻辑会话建立即全屏」）：
         * onResume 置 true / onPause 复位 false（finish 路径 onPause 先于 onDestroy
         * ——覆盖完整）；AirPlayService 拉起双检读取（post 排队窗防重复拉起——DLNA
         * push 先例 CastBus.uiVisible 同型，判别面收窄到**本页前台**：uiVisible 语义
         * =主页/播放页/浏览页前台（浏览页 M8 P-B 起，befeba6 参与维护），本页不参与
         * uiVisible（接手即拉起目标），裸复用会把
         * 「主页前台」误判为「无需拉起」）。@Volatile：服务侧主线程读、本页主线程写。
         */
        @Volatile
        var pageInForeground: Boolean = false
            private set

        // M9-D2 键帽中文化：原 KEY_NAME_MENU 拉丁字面量退役——CastKeycaps.KEY_CAP_MENU 单点

        /** token 外排版常量（p3 稿 px@1080 按 dp 口径直写——设计稿微调值不入 token）。 */
        const val DEV_LINE_TOP_DP = 14      // .brandmark .dev margin-top
        const val DEVICE_LINE_LETTER_SPACING = 0.06f // .dev letter-spacing .06em
        const val WAIT_TOP_DP = 46          // .wait margin-top
        const val GUIDE_TOP_DP = 26         // .guide margin-top
        const val PEER_TOP_DP = 40          // .connname margin-top
        const val ADDR_TOP_DP = 12          // .connname span margin-top
        const val MIRROR_HINT_LETTER_SPACING = 0.08f // p3 稿帧 3 渲染面提示 .08em

        // ---- Task 2 已连接两态 token 外常量（p3 稿帧 3/spec §4.2 文本稿微调值披露）
        const val CASTBAR_OVERSCAN_TOP_DP = 48 // overscan 贴边侧 ≥48dp 红线落点（顶栏贴上边）
        const val CASTBAR_PAD_BOTTOM_DP = 14   // castbar 下内距（KeyBarView 行高感近似）
        // E-4：遮罩基色/满标 α 收编 CastKeycaps（原 CASTBAR_SCRIM_COLOR/ALPHA 删除；
        // 中间停点=满标半值/末停点=0 系本页顶栏向曲线，见 buildMirrorPanel）
        const val RESIDUAL_ALPHA = 18           // 音频残影 accent α%（光斑手法低透明同族）
        const val AUDIO_LABEL_TOP_DP = 0        // 标签与面板上缘间距（面板整体居中，0 即首列）
        const val AUDIO_LABEL_LETTER_SPACING = 0.08f // 标签字距（渲染面提示 .08em 同款口径）
        const val AUDIO_ART_TOP_DP = 16         // 封面与标签间距（标签行新插后补）
        const val AUDIO_TITLE_TOP_DP = 24       // 歌名与封面间距
        const val AUDIO_ARTIST_TOP_DP = 8       // 歌手与歌名间距
        const val AUDIO_PEER_TOP_DP = 14        // 连接方名与歌手间距
        const val AUDIO_HINT_TOP_DP = 26        // 音量提示行间距
        const val PILL_STROKE_DP = 1        // .st border 1px
        const val PILL_PAD_V_DP = 14        // .st padding 14px 30px
        const val PILL_PAD_H_DP = 30
        const val PILL_RADIUS_DP = 500      // 胶囊 999（StatusBarView 同款近似）
        const val DOT_SIZE_DP = 12          // .st .dot 12px
        const val DOT_GAP_DP = 12           // .st gap 12px

        // ---- M12 全局时钟浮层（根 FrameLayout 右上角独立 overlay）
        const val CLOCK_MARGIN_DP = 48        // 距上/右安全边距 48dp（overscan 红线同族）
        const val CLOCK_RESERVE_DP = 72       // 时钟区预留宽（与播放页 topBar 同参）
        const val CLOCK_GAP_DP = 16           // 内容与时钟区间距
        const val CLOCK_PAD_H_DP = 10         // 衬底水平内距
        const val CLOCK_PAD_V_DP = 4          // 衬底垂直内距
        const val CLOCK_CORNER_RADIUS_DP = 8  // 衬底圆角 8dp
    }
}

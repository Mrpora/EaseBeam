package io.easebeam.app.ui.cast

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 接收页四态（M3-W4 Task 1，spec §4.2 四态表）：**纯 UI 状态桩**——W6+ AirPlay
 * ReceiverSession/会话逻辑直接 post 本态驱动 [M3CastActivity]（plan Architecture：
 * gate 前 W4 用 adb broadcast 注入测试事件验证 UI，注入门见 debug 源集
 * `CastUiDebugReceiver`）。本 sealed 与 AirPlay 协议零接触（「AirPlay 零接触」红线：
 * `io.easebeam.airplay` 包 W6+ gate 后才存在，CastUiBus 是唯一未来接缝）。
 *
 * - [Idle]：待机等待（三层光斑 breathe，品牌「轻 投」+设备/IP:端口+状态胶囊+引导句）；
 * - [Connecting]：连接中（单层光斑 gather；连接方名+地址）；
 * - [Mirroring]：已连接·镜像（骨架占位归 W4 Task 2——SurfaceView+castbar）；
 * - [AudioOnly]：已连接·纯音频（AP-V1：封面+歌名/歌手+音量提示行，无进度条——Task 2）；
 *   [AudioOnly.art] 为 DMAP 封面字节（可空；data class 等值按内容计——equals 覆写披露）。
 *
 * 键位口径钉面（①席审查 M-4 顺手项，防 Task 2 终装静默翻面）：**MENU/INFO 已连接
 * （镜像/音频）=消费级 no-op 恒定**（D7：本页 MENU 不开字幕音轨面板——镜像流无轨可切、
 * 音频传输控制走源端；§8 键位表已连接行零 MENU 项）——Task 2 castbar/音频形态落地时
 * MENU 不得改派开 castbar/面板/设置，行为面只归 OK（castbar 显隐）与 BACK（停止会话）。
 * 逐键执行面见 M3CastActivity.onKeyDown（§8 接收态段逐键对照）。
 */
sealed class CastUiState {

    /** 待机等待投屏。 */
    object Idle : CastUiState()

    /** 连接中：[peer]=连接方名（W6+ 会话报出；broadcast 注入=调试名）、[addr]=对端地址。 */
    data class Connecting(val peer: String, val addr: String) : CastUiState()

    /** 已连接·镜像（AirPlay Screen Mirroring，spec §4.2 帧 3；D7 唯一已连接承载之一）。 */
    data class Mirroring(val peer: String) : CastUiState()

    /**
     * 已连接·纯音频（RAOP，AP-V1）。[title]/[artist]/[art] 均可空（RAOP 元数据不保证
     * 齐全）；**equals/hashCode 覆写**：ByteArray 引用等值破坏 data class 值语义
     * （[CastUiBus.post] 去重依赖值等），art 按 contentEquals 计。
     */
    data class AudioOnly(
        val peer: String,
        val title: String?,
        val artist: String?,
        val art: ByteArray?,
    ) : CastUiState() {
        override fun equals(other: Any?): Boolean = other is AudioOnly &&
            other.peer == peer && other.title == title && other.artist == artist &&
            (other.art?.contentEquals(art) ?: (art == null))

        override fun hashCode(): Int {
            var result = peer.hashCode()
            result = 31 * result + (title?.hashCode() ?: 0)
            result = 31 * result + (artist?.hashCode() ?: 0)
            result = 31 * result + (art?.contentHashCode() ?: 0)
            return result
        }
    }

    /** BACK 落点映射结果（spec §3.3 接收态段；纯值——Activity 侧执行）。 */
    sealed class ExitTarget {
        /** 留在本页：连接中取消→回待机态。 */
        object Stay : ExitTarget()

        /** 结束本页回主页，携带 toast 文案键（spec §4.2 toast 清单）。 */
        data class GoHome(val toastRes: Int) : ExitTarget()
    }

    companion object {

        /**
         * BACK 落点纯映射（plan Task 1 Step 1 钉面，先测后实现——CastUiStateTest）：
         * Connecting→Stay（取消回待机）；Mirroring/AudioOnly→GoHome(停止 toast)；
         * **Idle=兜底 Stay 不经此消费**（待机 BACK=最小化 moveTaskToBack，spec §3.2——
         * Activity 按态直派，不走本映射；分支保留防 when 增删静默漂移）。
         */
        fun exitTarget(state: CastUiState): ExitTarget = when (state) {
            is Idle, is Connecting -> ExitTarget.Stay
            is Mirroring, is AudioOnly ->
                ExitTarget.GoHome(io.easebeam.app.R.string.m3_toast_cast_stopped)
        }
    }
}

/**
 * 接收页 UI 状态总线（M3-W4 Task 1，plan Architecture「事件总线桩」）：进程级单例
 * （object）——W6+ AirPlay 会话/逻辑 post 四态，[M3CastActivity] observe 渲染；W4 gate
 * 前唯一生产者=debug 源集 broadcast 注入门（`CastUiDebugReceiver`，release 零此门）。
 *
 * 线程口径：[post] 任意线程可调（W6+ 会话线程预期）；状态暂存 [current]（@Volatile）
 * + 投递经主线程 [Handler]（plan 钉面「主线程 Handler 投递」）；观察回调恒主线程。
 * 同值 post 去重（值等比较——AudioOnly art 按 contentEquals）不重投，防 W6+ 会话
 * 高频 tick 重复触发态切换动画。
 *
 * 生命周期口径：[observe] 绑定 [LifecycleOwner]（[M3CastActivity] 内置 registry 持有
 * ——本 app 页面先例=plain `Activity` 非 LifecycleOwner，registry 随页生命周期驱动，
 * M3CastActivity 类 KDoc 披露），ON_DESTROY 自动解绑防泄漏；订阅即粘性补发 [current]
 * （主线程异步——controller `am start` 晚于注入广播时状态不丢）。
 *
 * 「停止会话」挂点：[onStopRequested] 由 W6+ 会话接入方安装（真实 teardown——E-4 终接，
 * M-1 分态 reason 由接入方按 bus 现态裁决）；挂点为空即无远端动作（W4/调试注入形态）。
 *
 * 「会话落点导航」（E-4 终接，plan E-4 步骤 1「导航事件（回主页由 Activity 消费）」）：
 * 服务桥（AirPlayService landingSink）经 [onLandingNotice] 派协议中立化的落点通知——
 * BackToIdle=回待机（toast 失败原因）；GoHome=回主页（toast 原因+finish）。用户主动
 * 发起的落点（BACK 取消/停止）不派通知（本页本地面已 toast+finish，单 toast 纪律）。
 *
 * ## post 无锁收口（E-4，plan 步骤 3——W4 挂账）
 * W4 实现为「读-比-写」三步裸序列：并发 post 可撕裂（两线程同读旧态各写过态值——后写
 * 覆盖先写，最终态非「最后 post 者胜」）。E-4 收口=**synchronized 单槽原子换值**（plan
 * 二选一，取舍披露：①主线程 Handler 串行化需 post 依赖主 looper 活性——会话引擎串行
 * 线程/服务收敛线程在进程早期（looper 未起/服务收敛期）也须可 post，synchronized 微
 * 临界区无此依赖；②粘性读 [current] 保持无锁，临界区只含「值等判重+换值」两步）。
 * 投递合并语义不变：投递任务读**交付时刻的 [current]**（非 post 时刻快照）——同窗多态
 * 只投最新（UI 单读者语义，W4 同款）；并发单测=[CastUiBusPostConcurrencyTest]。
 */
object CastUiBus {

    /** W6+ 停止会话挂点（BACK 取消/停止时由 Activity 触发；空=仅 UI 面动作——调试注入）。 */
    @Volatile
    var onStopRequested: (() -> Unit)? = null

    /**
     * 会话落点导航通知（E-4——plan E-4 步骤 1；服务桥派发，Activity 接入方消费）。
     * 生命周期：Activity onCreate 装、onDestroy 引用同一性守卫清除（E-5 I-7 挂点
     * 重叠窗——[onStopRequested] 同款配对纪律）。
     */
    @Volatile
    var onLandingNotice: ((LandingNotice) -> Unit)? = null

    /** 当前态（粘性——晚订阅补发；@Volatile 跨线程可见；换值在 [postLock] 内原子完成）。 */
    @Volatile
    var current: CastUiState = CastUiState.Idle
        private set

    private val postLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<(CastUiState) -> Unit>()

    /**
     * 投递缝（单测注入——JVM mockable jar 下 Handler.post 不执行，并发换值测试换同步
     * 直派；生产恒 null 走主 Handler）。internal 同模块测试源集可达。
     */
    @Volatile
    internal var deliverer: ((() -> Unit) -> Unit)? = null

    /**
     * 投递新态：去重（值等跳过）+**原子换值**（[postLock]）后主线程广播（观察方回调恒
     * 主线程；投递读交付时刻 [current]——同窗多态合并投最新，W4 合并语义不变）。
     */
    fun post(state: CastUiState) {
        val changed = synchronized(postLock) {
            if (state == current) false else {
                current = state
                true
            }
        }
        if (!changed) return
        dispatch { for (cb in observers) cb(current) }
    }

    private fun dispatch(block: () -> Unit) {
        val d = deliverer
        if (d != null) d(block) else mainHandler.post(block)
    }

    /**
     * 会话落点通知（协议中立形态——[io.easebeam.airplay.session.AirPlaySession.Landing]
     * 由服务桥翻译，bus 零协议接触）。仅**非用户主动发起**的落点派发（用户取消/停止
     * 由 BACK 本地面处置，防双 toast/双 finish——uiLanding 纯映射单点判别）。
     */
    sealed class LandingNotice {

        /** 回待机（连接中失败/服务侧收敛——非用户取消）。[toast]=失败原因（人读中文）。 */
        data class BackToIdle(val toast: String) : LandingNotice()

        /** 回主页（已连接断开/抢占/网络切换——非用户停止）。[toast]=断开原因（人读中文）。 */
        data class GoHome(val toast: String) : LandingNotice()
    }

    /**
     * 订阅（粘性：注册后主线程异步补发 [current]；同 owner 重复订阅=重复回调，调用方
     * 自律）。ON_DESTROY 自动解绑（含粘性补发排队中的待投回调——已解绑即跳过）。
     */
    fun observe(owner: LifecycleOwner, cb: (CastUiState) -> Unit) {
        if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
        observers.add(cb)
        owner.lifecycle.addObserver(object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_DESTROY) {
                    observers.remove(cb)
                    source.lifecycle.removeObserver(this)
                }
            }
        })
        dispatch {
            // 粘性补发（仍在册才投——ON_DESTROY 后排队副本作废；in-flight 期间二次
            // observe 同 cb 的重复投递由调用方自律规避，本类不代去重）。E-4：经 dispatch
            // 缝（生产=主 Handler 同前；测试缝同步直派——JVM mockable jar 下 Handler
            // 不可用，并发单测面）
            if (observers.contains(cb)) cb(current)
        }
    }
}

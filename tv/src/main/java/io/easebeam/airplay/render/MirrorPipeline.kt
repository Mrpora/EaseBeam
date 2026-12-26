package io.easebeam.airplay.render

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 镜像解码管线（主 spec §3.3 全项 / plan M6 Task E-2）：MediaCodec decoder **surface 直解**
 * ——avcC 拆 csd-0/csd-1 按需 configure、type0 帧 queueInputBuffer（ptsNtp 基）、NTP 主时钟
 * 基播放+晚于基准丢帧（R7）、颜色键预案 BT709+FULL（R6，默认关）。
 *
 * ## 包契约（§2.2 上行表 v1.5 勘误终裁——EngineEvents KDoc 权威面）
 * - **type 0（实况恒型）**：唯一到达形态。解密后 Annex-B；**前一 type1 的 SPS/PPS 以
 *   prepend 布局随 type0 帧到达（一次性——`prepend_sps_pps` 置 false，仅 type1 后首帧携带）**，
 *   布局 hex 双证（m6-d4 §2）：`[0:4]SC [4:8]SPS [8:12]SC [12:16]PPS [16:20]SC [20]IDR…`
 *   （SC=00 00 00 01 四字节起始码）。首含参数集帧由 [AvcNalScanner.splitParameterSets]
 *   拆 csd-0/csd-1 后 configure；后续帧参数集缺失（一次性 prepend）→ 复用缓存 csd。
 * - **type 1（avcC）**：无独立包上行（vendored 内部缓存+触发 codec/params 出口）；
 * - **type 2（心跳）**：vendored 内部全消费，不上行——本管线防御性仅日志丢弃。
 *
 * ## 解码器重建键（v1.5 勘误 T-D4——不得等 codec 事件）
 * `video_set_codec` 仅 codec 首定/错配触发（raop_rtp_mirror.c:711-725）；旋转/亮屏同 codec
 * 重发只触发 video_report_size。**重建键 = StreamParams 变化（[MirrorFrameDecider] 的
 * params 键）或自去重（csd 字节指纹变化）**——[MirrorFrameDecider] 每帧纯函数裁决，
 * MediaCodec 释放重建仅在决策为 CONFIGURE 且已有配置基线时发生（rebuilds 计数）。
 * **CONFIGURE 执行面（M-1，②席终审回账）：创建 fresh 前必先 releaseDecoder() 释放旧实例**
 * （存活态重建不释放则旧 MediaCodec 靠 GC finalizer 非确定性回收——TV 盒 HW AVC 实例配额
 * 小旋转反复即耗尽；且旧实例仍连 surface 时同面 configure 部分设备即败）。
 * [onVideoReset] 走同一路径（释放解码器+复用缓存 csd 等下一 IDR 重建），**不拆会话**。
 *
 * ## 同步策略（R7——NTP 主时钟基播放+丢视频帧保音画同步）
 * - **ptsNtp 单位/钟线（vendored 实况裁决）**：`ntp_time_local` =
 *   `raop_ntp_convert_remote_time()`（7011 sync_offset 已 vendored 换算）→ **本机钟线
 *   （CLOCK_REALTIME epoch 纳秒）**——即 `System.currentTimeMillis()×1e6` 同线，直接可比；
 *   客户端时间未同步时 vendored 回 0（管线按「无 NTP 基」降级按到达时刻渲染，计数披露）。
 * - **基播放**：输出帧经 `releaseOutputBuffer(index, nanoTimestamp)` 定时渲染（API 23+；
 *   minSdk 21 降级即时渲染，披露）——帧在 pts 时刻上屏（早到帧由 MediaCodec 持有）。
 * - **晚于基准阈值丢帧**：帧 pts 早于基准 > [SYNC_LATE_DROP_THRESHOLD_NS] →
 *   `releaseOutputBuffer(index, render=false)`。基准=[audioAnchorNtp]（音频播放位置，
 *   **E-3 AudioPipeline 接线点；本 task 默认 null——无锚不丢帧全数渲染**：spec 字面
 *   「晚于音频基准」的判定面即音频时钟，无锚即无「晚」的定义；instrumented 实测硬件
 *   解码器流水线缓冲 1-2 帧（输出滞后 ~300ms），按本机钟线防陈帧会误杀缓冲帧——
 *   延迟收敛归 E-3 锚接线。
 *
 * ## 颜色键预案（R6——默认关，披露）
 * 灰屏/发灰联调预案：置 [COLOR_KEY_FIX_ENABLED]=true → MediaFormat 显式
 * `KEY_COLOR_STANDARD=BT709` + `KEY_COLOR_RANGE=FULL`（注释位见
 * [MediaCodecVideoDecoder.configure]）。默认不设（颜色面交给流内 VUI/解码器默认）。
 *
 * ## 线程纪律（spec §2.2 红线——回调线程禁解码）
 * [onVideoPacket]（引擎派发线程/Fake 事件线程）仅入队（单门 [cmds]，溢出丢最旧）；
 * 全部 MediaCodec 操作在自持解码线程 `airplay-mirror-decode` 上执行。attach/detach/
 * params/flush/reset 同门排队，与帧保持全序。
 *
 * ## Surface 生命周期（spec §9-9 红线）
 * [attach] 由接收页（E-4 终接线，W4 交付面 SurfaceView 预留）在 surface 可用时调用；
 * **Activity 销毁即 [detachSurface]**——管线不后台持有 surface；surface 未附期间帧在
 * 入队门丢弃（计数披露），解码器不创建。会话 Ended（[onSessionEnded]）释放解码器但
 * 管线存活（AirPlaySession 单实例长驻，下一逻辑会话按需重建）。
 *
 * ## 错误恢复（D-5 ②席 I-1 挂账容忍面）
 * 上游 PacketSink drop-oldest 不识别 IDR → 丢参考帧花屏至下一 IDR（本管线容忍不修——
 * 解码器异常/丢帧后 awaiting-idr 门禁参考帧脏喂）；本管线自身队列溢出丢最旧同口径披露
 * （溢出计数）。解码器异常（CodecException）→ 释放+awaiting-idr：缓存 csd 在位等下一
 * IDR（或参数集前缀帧）重建——恢复路径单测钉面（MirrorPipelinePacketTest）。
 *
 * ## 红线自守
 * - G3/D-AP3 零捆绑解码：仅平台 MediaCodec；`createDecoderByType(MIME_AVC)` 按类型
 *   查找，**禁硬编码解码器组件名**（M7 同款判据）。
 * - 会话级回调线程零 MediaCodec 接触（见线程纪律）。
 *
 * 纯函数抽法（plan E-2 步骤 5——JVM 单测面）：[AvcNalScanner]（avcC 拆分）/
 * [MirrorFrameDecider]（params 键去重/await-idr 语义）为纯 Kotlin；MediaCodec 面
 * 经 [VideoDecoder] 缝隙注入（真实现 [MediaCodecVideoDecoder]，测试 Fake 记录调用序）。
 */
class MirrorPipeline(
    /** 解码器工厂（真实现=MediaCodec 同步模式；单测注入 Fake 记录面）。 */
    private val decoderFactory: (DecoderSpec) -> VideoDecoder = { MediaCodecVideoDecoder() },
) {

    companion object {
        private const val TAG = "mirror-pipeline"

        /** H.264 AVC（D-AP9 30fps 白名单面；4K/H.265 不声明——bit42=0）。 */
        const val MIME_AVC = "video/avc"

        /**
         * R6 灰屏/发灰联调预案开关（**默认关——披露**）：置 true 后 configure 显式
         * `KEY_COLOR_STANDARD=COLOR_STANDARD_BT709` + `KEY_COLOR_RANGE=COLOR_RANGE_FULL`。
         */
        const val COLOR_KEY_FIX_ENABLED = false

        /**
         * R7 同步丢帧阈值（纳秒）：帧 pts 早于基准（音频锚/本机钟线）超过该值 →
         * render=false 丢帧。30fps 帧距 33ms 的 3 倍≈100ms——网络抖动裕量内。
         * 联调可调（spec §10 R7 预置值，非硬门）。
         */
        const val SYNC_LATE_DROP_THRESHOLD_NS = 100_000_000L

        /** 入队单门容量（≈8s@30fps；溢出丢最旧——上游 PacketSink 同口径，I-1 容忍披露）。 */
        private const val CMD_QUEUE_CAPACITY = 256

        /** 解码线程轮询间隔（毫秒）——空闲期输出排空节奏。 */
        private const val POLL_INTERVAL_MS = 16L

        /** KEY_MAX_INPUT_SIZE（纯函数——单测断言面）：宽×高×3/2（YUV420 帧上限）下限 64KiB，防溢出与非法尺寸。 */
        fun maxInputSizeFor(width: Int, height: Int): Int {
            if (width <= 0 || height <= 0) return 64 * 1024
            val bytes = (width.toLong() * height.toLong() * 3L) / 2L
            return bytes.coerceIn(64L * 1024L, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    // ------------------------------------------------------------ 诊断快照（A8 判据/单测观测面）

    /** 管线计数快照（全部原子量——快照读不求一致，单测用轮询 await）。 */
    data class Snapshot(
        val framesIn: Long,
        val framesFed: Long,
        val configured: Long,
        val rebuilds: Long,
        val outputsRendered: Long,
        val lateDrops: Long,
        val queueOverflows: Long,
        val dropsNoSurface: Long,
        val dropsNoParams: Long,
        val dropsNoCsd: Long,
        val dropsAwaitIdr: Long,
        val dropsBadType: Long,
        val ptsMissing: Long,
        val flushes: Long,
        val resets: Long,
        val codecErrors: Long,
        val decoderAlive: Boolean,
        val hasSurface: Boolean,
        val hasParams: Boolean,
        val cachedCsd: Boolean,
    )

    private val framesIn = AtomicLong()
    private val framesFed = AtomicLong()
    private val configured = AtomicLong()
    private val rebuilds = AtomicLong()
    private val outputsRendered = AtomicLong()
    private val lateDrops = AtomicLong()
    private val queueOverflows = AtomicLong()
    private val dropsNoSurface = AtomicLong()
    private val dropsNoParams = AtomicLong()
    private val dropsNoCsd = AtomicLong()
    private val dropsAwaitIdr = AtomicLong()
    private val dropsBadType = AtomicLong()
    private val ptsMissing = AtomicLong()
    private val flushes = AtomicLong()
    private val resets = AtomicLong()
    private val codecErrors = AtomicLong()

    @Volatile private var decoderAlive = false
    @Volatile private var hasSurface = false
    @Volatile private var hasParams = false
    @Volatile private var cachedCsd = false

    fun snapshot(): Snapshot = Snapshot(
        framesIn.get(), framesFed.get(), configured.get(), rebuilds.get(),
        outputsRendered.get(), lateDrops.get(), queueOverflows.get(),
        dropsNoSurface.get(), dropsNoParams.get(), dropsNoCsd.get(),
        dropsAwaitIdr.get(), dropsBadType.get(), ptsMissing.get(),
        flushes.get(), resets.get(), codecErrors.get(),
        decoderAlive, hasSurface, hasParams, cachedCsd,
    )

    // ------------------------------------------------------------ 时钟缝隙（同步面——单测注入）

    /** 本机钟线当前时刻（纳秒）——vendored ptsNtp 同线（CLOCK_REALTIME）。 */
    @Volatile
    var wallNowNs: () -> Long = { System.currentTimeMillis() * 1_000_000L }

    /** 单调钟线当前时刻（纳秒）——releaseOutputBuffer(nanoTimestamp) 的 API 基线。 */
    @Volatile
    var elapsedNowNs: () -> Long = { System.nanoTime() }

    /**
     * 音频播放位置基准（本机钟线纳秒）——**E-3 AudioPipeline 接线点；本 task 默认 null**
     * （无锚=R7 丢帧门关闭，全数渲染——spec 字面「晚于音频基准」判定面即音频时钟；
     * 硬件解码器流水线缓冲属常态，无基准不得按本机钟线误杀缓冲帧）。
     */
    @Volatile
    var audioAnchorNtp: (() -> Long?)? = null

    // ------------------------------------------------------------ 指令单门（回调线程仅入队）

    /** 单门指令（帧与控制全序——解码线程逐一消费）。 */
    private sealed class Cmd {
        class Frame(val type: Int, val data: ByteArray, val ptsNtp: Long) : Cmd()
        class Params(val width: Int, val height: Int, val fps: Int) : Cmd()
        class Attach(val surface: Surface) : Cmd()
        class Detach(val done: java.util.concurrent.CountDownLatch? = null) : Cmd()
        object Flush : Cmd()
        object Reset : Cmd()
        object EndSession : Cmd()
        object Quit : Cmd()
    }

    private val cmds = ArrayDeque<Cmd>()
    private val queueLock = Object()
    private var queuedFrames = 0

    /** 解码线程（首次入队懒起；守护线程——进程退出零残留）。 */
    private val threadStarted = AtomicBoolean(false)

    private fun submit(cmd: Cmd) {
        ensureThread()
        // 溢出仅丢最旧 Frame，绝不丢控制指令（Detach/EndSession/Quit/Params/Attach/Flush/Reset）
        synchronized(queueLock) {
            if (cmd is Cmd.Frame) {
                while (queuedFrames >= CMD_QUEUE_CAPACITY) {
                    val it = cmds.iterator()
                    var dropped: Cmd? = null
                    while (it.hasNext()) {
                        val candidate = it.next()
                        if (candidate is Cmd.Frame) {
                            it.remove()
                            dropped = candidate
                            queuedFrames--
                            break
                        }
                    }
                    if (dropped == null) break
                    queueOverflows.incrementAndGet()
                    Log.w(TAG, "cmd queue overflow — drop oldest (${dropped.javaClass.simpleName})")
                }
                queuedFrames++
            }
            cmds.addLast(cmd)
            queueLock.notifyAll()
        }
    }

    private fun pollCmd(timeoutMs: Long): Cmd? {
        synchronized(queueLock) {
            if (cmds.isEmpty()) {
                try {
                    queueLock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            val next = cmds.removeFirstOrNull() ?: return null
            if (next is Cmd.Frame && queuedFrames > 0) queuedFrames--
            return next
        }
    }

    private fun ensureThread() {
        if (threadStarted.compareAndSet(false, true)) {
            Thread({ loop() }, "airplay-mirror-decode").apply {
                isDaemon = true
                start()
            }
        }
    }

    // ------------------------------------------------------------ 会话侧入口（E-2 分路接线面）

    /**
     * 视频包入口（[io.easebeam.airplay.session.AirPlaySession.packetConsumer] video 路由；
     * 引擎派发线程/Fake 事件线程回调——仅入队禁解码，§2.2 线程红线）。type 实况恒 0
     * （v1.5 勘误：type1/2 无独立包上行）；type≠0 防御日志丢弃。
     */
    fun onVideoPacket(type: Int, data: ByteArray, ptsNtp: Long) {
        framesIn.incrementAndGet()
        if (type != 0) {
            dropsBadType.incrementAndGet()
            Log.d(TAG, "video packet type=$type dropped (实况恒 type0——v1.5 勘误防御面)")
            return
        }
        submit(Cmd.Frame(type, data, ptsNtp))
    }

    /** 镜像协商参数（MediaFormat 创建依据；重复/旋转重发合法——重建键去重在裁决器）。 */
    fun onStreamParams(width: Int, height: Int, fps: Int) {
        hasParams = true
        submit(Cmd.Params(width, height, fps))
    }

    /** 镜像流就绪（SETUP 110）——语义通知面（csd 随 type0 首帧 prepend 到达，无独立动作）。 */
    fun onStreamReady() {
        Log.d(TAG, "stream ready (csd 以 type0 首帧 prepend 布局到达——EngineEvents 权威面)")
    }

    /**
     * 渲染目标接入（接收页 SurfaceView——E-4 终接线；spec §3.3 渲染目标）。
     * 解码器以 attach 后的首个可 configure 帧创建；重复 attach 同 surface 幂等。
     */
    fun attach(surface: Surface) {
        submit(Cmd.Attach(surface))
    }

    /**
     * 渲染目标摘除（spec §9-9 红线：Activity 销毁即 detach——E-4 生命周期接线调用）。
     * 释放解码器+surface 置空；后续帧入队门丢弃（计数披露）直至再 attach。
     */
    fun detachSurface() {
        submit(Cmd.Detach())
    }

    /**
     * 同步栅栏版摘面（供 `SurfaceHolder.Callback.surfaceDestroyed()` 调用）：
     * 入队 `Cmd.Detach` 后有界等待解码线程释放 `MediaCodec` 与 `Surface` 引用，
     * 避免 Android 销毁 `BufferQueue` 时仍在 `configure()`/`releaseOutputAt()` 导致崩溃。
     */
    fun detachSurfaceAndAwait(timeoutMs: Long = 500L) {
        if (!threadStarted.get() || Thread.currentThread().name == "airplay-mirror-decode") {
            submit(Cmd.Detach())
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        submit(Cmd.Detach(latch))
        try {
            if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "detachSurfaceAndAwait timed out after ${timeoutMs}ms")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** FLUSHBUFFERED（视频）——I-终1 VIDEO 分路：清待解码队列+codec flush+等下一 IDR。 */
    fun onVideoFlush() {
        flushes.incrementAndGet()
        submit(Cmd.Flush)
    }

    /** 镜像流重置（NOHOLD 接管/RTP 关停等）——释放重建同路径，不拆会话（plan 步骤 2）。 */
    fun onVideoReset() {
        resets.incrementAndGet()
        submit(Cmd.Reset)
    }

    /** 逻辑会话收敛（Ended）——释放解码器（管线存活，下一会话按需重建）。 */
    fun onSessionEnded() {
        submit(Cmd.EndSession)
    }

    /** 终止（进程/服务收敛——解码线程退出；幂等）。 */
    fun release() {
        submit(Cmd.Quit)
    }

    // ------------------------------------------------------------ 解码线程（全部 MediaCodec 操作在此线程）

    /** 裁决器（解码线程独占——纯状态机，单测面 [MirrorFrameDecider]）。 */
    private val decider = MirrorFrameDecider()

    private var decoder: VideoDecoder? = null

    /** 已过入队门待喂帧（解码线程独占 ArrayDeque）。 */
    private val pendingFrames = ArrayDeque<PendingFrame>()

    private class PendingFrame(val data: ByteArray, val ptsNtpNs: Long)

    @Volatile
    private var currentSurface: Surface? = null

    private fun loop() {
        var quit = false
        while (!quit) {
            val cmd = pollCmd(POLL_INTERVAL_MS)
            try {
                when (cmd) {
                    is Cmd.Frame -> handleFrame(cmd)
                    is Cmd.Params -> handleParams(cmd)
                    is Cmd.Attach -> handleAttach(cmd.surface)
                    is Cmd.Detach -> handleDetach(cmd.done)
                    is Cmd.Flush -> handleFlush()
                    is Cmd.Reset -> handleReset()
                    is Cmd.EndSession -> handleEndSession()
                    is Cmd.Quit -> quit = true
                    null -> Unit
                }
                pump() // 每轮喂入可接受输入+排空输出（空闲期输出照排）
            } catch (t: Throwable) {
                codecErrors.incrementAndGet()
                Log.w(TAG, "decode loop error: ${t.javaClass.simpleName}: ${t.message} — release+await-idr")
                releaseDecoder()
                decider.markDecoderDown()
                decoderAlive = false
            }
        }
        releaseDecoder()
        Log.i(TAG, "mirror decode thread exit")
    }

    private fun handleFrame(cmd: Cmd.Frame) {
        // 入队门①：无渲染目标（E-4 未接线/Activity 已 detach）——丢弃计数（§9-9 不后台持有）
        if (currentSurface == null) {
            dropsNoSurface.incrementAndGet()
            return
        }
        // 入队门②：pts 有效性（vendored 未同步回 0/负——降级按到达时刻渲染，计数披露）
        val pts = if (cmd.ptsNtp > 0) cmd.ptsNtp else {
            ptsMissing.incrementAndGet()
            wallNowNs()
        }
        pendingFrames.addLast(PendingFrame(cmd.data, pts))
    }

    private fun handleParams(cmd: Cmd.Params) {
        decider.updateParams(cmd.width, cmd.height, cmd.fps)
        hasParams = true
        Log.i(TAG, "stream params: ${cmd.width}x${cmd.height}@${cmd.fps}（MediaFormat 依据/D-AP9 fps 白名单）")
    }

    private fun handleAttach(surface: Surface) {
        if (currentSurface === surface) return // 幂等
        // 换面：释放旧解码器（旧面绑定失效），新面在下一可 configure 帧生效
        if (currentSurface != null && decoder != null) {
            Log.i(TAG, "surface replaced — release decoder for rebuild on new surface")
            releaseDecoder()
            decider.markDecoderDown()
            decoderAlive = false
        }
        currentSurface = surface
        hasSurface = true
        Log.i(TAG, "surface attached（渲染目标=接收页 SurfaceView——§3.3）")
    }

    private fun handleDetach(done: java.util.concurrent.CountDownLatch?) {
        try {
            currentSurface = null
            hasSurface = false
            releaseDecoder()
            decider.markDecoderDown()
            decoderAlive = false
            pendingFrames.clear()
            Log.i(TAG, "surface detached（§9-9：Activity 销毁即摘——禁后台持有）")
        } finally {
            done?.countDown()
        }
    }

    private fun handleFlush() {
        pendingFrames.clear() // FLUSHBUFFERED：待解码队列先清（丢帧挂点）
        decoder?.let { d ->
            runCatching { d.flush() }
                .onFailure { Log.w(TAG, "codec flush threw: ${it.message}") }
        }
        decider.markAwaitIdr() // flush 后参考帧已失——等下一 IDR（恢复语义）
        Log.i(TAG, "flush(VIDEO): pending cleared + codec flushed + await-idr（I-终1 VIDEO 分路）")
    }

    private fun handleReset() {
        releaseDecoder()
        decider.markDecoderDown() // 缓存 csd/params 保留——等下一帧（IDR 或参数前缀）重建
        decoderAlive = false
        pendingFrames.clear()
        Log.i(TAG, "video reset: decoder released, session intact（同路径不拆会话——plan 步骤 2）")
    }

    private fun handleEndSession() {
        releaseDecoder()
        decider.markDecoderDown()
        decider.clearStreamState()
        decoderAlive = false
        pendingFrames.clear()
        Log.i(TAG, "session ended: decoder released (pipeline alive for next session)")
    }

    private fun releaseDecoder() {
        decoder?.let { d ->
            runCatching { d.release() }
                .onFailure { Log.w(TAG, "codec release threw: ${it.message}") }
        }
        decoder = null
        decoderAlive = false
    }

    /** 喂入+排空（解码线程每轮调用；非阻塞——帧不足/输入忙/输出未就绪即返回）。 */
    private fun pump() {
        // —— 喂入：裁决→（按需）configure→feed ——
        if (currentSurface != null) {
            while (pendingFrames.isNotEmpty()) {
                val head = pendingFrames.first()
                val split = AvcNalScanner.splitParameterSets(head.data)
                val remainderHasIdr = AvcNalScanner.containsIdr(split.remainder)
                val decision = decider.decide(split, remainderHasIdr)
                when (decision.kind) {
                    MirrorDecision.Kind.DROP -> {
                        pendingFrames.removeFirst()
                        recordDrop(decision)
                        continue
                    }
                    MirrorDecision.Kind.CONFIGURE -> {
                        // M-1（②席终审 NEEDS_FIX 回账）：同面重建前必释旧实例——存活态重建
                        // （params 变化/csd 指纹变）若直接覆盖 decoder，旧 MediaCodec 靠 GC
                        // finalizer 非确定性回收（TV 盒 HW AVC 实例配额小，旋转反复即耗尽），
                        // 且旧实例仍连 currentSurface 时 fresh 对同一 surface configure 在
                        // 部分设备即败；Reset/换面路径同语义（releaseDecoder null 安全——
                        // 首建/死态重建路径 no-op）。
                        releaseDecoder()
                        val spec = DecoderSpec(
                            width = decider.width,
                            height = decider.height,
                            fps = decider.fps,
                            maxInputSize = maxInputSizeFor(decider.width, decider.height),
                            csd0 = decision.csd0 ?: ByteArray(0),
                            csd1 = decision.csd1 ?: ByteArray(0),
                            colorKeyFix = COLOR_KEY_FIX_ENABLED,
                        )
                        val fresh = decoderFactory(spec)
                        var configureOk = true
                        runCatching { fresh.configure(spec, currentSurface!!) }
                            .onFailure {
                                configureOk = false
                                codecErrors.incrementAndGet()
                                Log.w(TAG, "configure failed: ${it.message} — release+await-idr")
                                runCatching { fresh.release() }
                                decider.markAwaitIdr()
                                decider.markDecoderDown() // 状态一致性：解码器已不在位（禁 FEED 分支空喂挂头）
                                decoderAlive = false
                            }
                        if (!configureOk) {
                            pendingFrames.removeFirst()
                            continue
                        }
                        if (decision.hadDecoderBefore) rebuilds.incrementAndGet()
                        decoder = fresh
                        decoderAlive = true
                        configured.incrementAndGet()
                        decider.commitConfigured(decision)
                        Log.i(
                            TAG,
                            "decoder configured: ${spec.width}x${spec.height}@${spec.fps} " +
                                "maxInput=${spec.maxInputSize} " +
                                "csd0=${spec.csd0.size}B csd1=${spec.csd1.size}B " +
                                (if (decision.reuseCachedCsd) "(cached csd)" else "(in-band csd)"),
                        )
                        // configure 后本帧继续喂入（fallthrough FEED）
                    }
                    MirrorDecision.Kind.FEED -> Unit
                }
                // FEED / CONFIGURE 后：移除队头并喂入；输入缓冲忙则保头下轮重试
                if (decoder?.feed(split.remainder, head.ptsNtpNs / 1000) == true) {
                    pendingFrames.removeFirst()
                    framesFed.incrementAndGet()
                } else {
                    break // 输入缓冲未就绪——帧留队头（下一轮 pump 重试）
                }
            }
        }

        // —— 排空输出：pts 基定时渲染/晚帧丢弃（R7） ——
        while (true) {
            val d = decoder ?: break
            val out = try {
                d.pollOutput()
            } catch (t: Throwable) {
                codecErrors.incrementAndGet()
                Log.w(TAG, "pollOutput threw: ${t.javaClass.simpleName}: ${t.message} — release+await-idr")
                releaseDecoder()
                decider.markDecoderDown()
                decoderAlive = false
                break
            } ?: break
            releaseRendered(d, out)
        }
    }

    /**
     * 输出帧处置（R7——**基准=音频锚**，spec §3.3「视频晚于音频基准阈值→丢帧」字面）：
     * 锚在位且帧 pts 早于锚超阈值 → render=false；否则 pts 定时渲染（API 23+）/即时。
     * **无锚（E-2 默认，E-3 AudioPipeline 接线前）不丢帧**——硬件解码器流水线缓冲 1-2 帧
     * 属常态（instrumented 实测：单帧入列输出滞后 ~300ms），无基准即无「晚」的定义面，
     * 全数渲染（延迟面归 E-3 锚接线后收敛）。
     */
    private fun releaseRendered(d: VideoDecoder, out: VideoDecoder.OutputFrame) {
        val framePtsNs = out.ptsUs * 1000L
        val anchorNs = audioAnchorNtp?.invoke()
        if (anchorNs != null && anchorNs - framePtsNs > SYNC_LATE_DROP_THRESHOLD_NS) {
            d.releaseOutput(out.index, render = false)
            lateDrops.incrementAndGet()
            Log.d(TAG, "late frame dropped: lateBy=${(anchorNs - framePtsNs) / 1_000_000}ms (R7 丢视频帧保音画同步)")
            return
        }
        // 定时渲染：pts（本机钟线）→ nanoTime（单调钟线）映射；早到帧由 MediaCodec 持有
        val renderAtElapsedNs = framePtsNs + (elapsedNowNs() - wallNowNs())
        d.releaseOutputAt(out.index, renderAtElapsedNs)
        outputsRendered.incrementAndGet()
    }

    private fun recordDrop(decision: MirrorDecision) {
        when (decision.dropReason) {
            MirrorDropReason.NO_PARAMS -> dropsNoParams.incrementAndGet()
            MirrorDropReason.NO_CSD -> dropsNoCsd.incrementAndGet()
            MirrorDropReason.AWAIT_IDR -> dropsAwaitIdr.incrementAndGet()
            MirrorDropReason.NONE -> Unit
        }
    }
}

// ============================================================ 纯函数面（JVM 单测直接覆盖）

/**
 * Annex-B NAL 扫描（纯函数——plan E-2 步骤 5「csd 拆分断言」）。
 *
 * m6-d4 hex 双证布局：`[0:4]SC [4:8]SPS [8:12]SC [12:16]PPS [16:20]SC [20]IDR…`
 * （SC=00 00 00 01；vendor prepend 仅 type1 后首帧一次性——raop_rtp_mirror.c `prepend_sps_pps`
 * 置 false）。扫描同时容忍三字节 SC（00 00 01）——上游换 SC 长度不破面。
 */
object AvcNalScanner {

    /** 拆分产物：csd-0（SC+SPS）/csd-1（SC+PPS）/余部（slice 等）；[hasParams]=本帧含参数集。 */
    class Split(
        val hasParams: Boolean,
        val csd0: ByteArray?,
        val csd1: ByteArray?,
        /** 除掉已拆参数集后的余部（无参数集帧=原帧整体）。 */
        val remainder: ByteArray,
    )

    /**
     * 拆帧头 SPS/PPS：**仅当帧头最先两 NAL 为 type7→type8 相邻对**（vendor prepend 布局恒
     * 此形）时拆 csd（各含自身起始码）并以余部为 [Split.remainder]；其余形态（非 SPS 头/
     * 孤立 SPS）原帧整体返回（不破 in-band 面）。
     */
    fun splitParameterSets(frame: ByteArray): Split {
        val nals = scanNals(frame)
        if (nals.size >= 2 && nals[0].type == 7 && nals[1].type == 8) {
            val first = nals[0]
            val second = nals[1]
            val csd0 = frame.copyOfRange(first.start, first.end)
            val csd1 = frame.copyOfRange(second.start, second.end)
            val remainder = frame.copyOfRange(second.end, frame.size)
            return Split(true, csd0, csd1, remainder)
        }
        return Split(false, null, null, frame)
    }

    /** 数据中是否存在 IDR slice（NAL type 5）——await-idr 门与重建等待用。 */
    fun containsIdr(data: ByteArray): Boolean = scanNals(data).any { it.type == 5 }

    private class Nal(val type: Int, val start: Int, val end: Int) // [start,end) 含 SC

    /**
     * 扫描全部 NAL（offset+type；[start,end) 含起始码）。零串计数法：连续 ≥2 零后接 0x01
     * 即 SC；SC 起点取零串末尾 min(零数,3)+1 字节（SC 归一化为 3/4 字节——NAL 尾部内容零
     * 不并入下一 SC，边界确定性）。
     */
    private fun scanNals(data: ByteArray): List<Nal> {
        val starts = ArrayList<Int>()
        val lens = ArrayList<Int>()
        var zeros = 0
        for (i in data.indices) {
            val b = data[i].toInt() and 0xFF
            if (b == 0) {
                zeros++
                continue
            }
            if (b == 1 && zeros >= 2) {
                val scLen = minOf(zeros, 3) + 1
                starts.add(i + 1 - scLen)
                lens.add(scLen)
            }
            zeros = 0
        }
        if (starts.isEmpty()) return emptyList()
        val result = ArrayList<Nal>(starts.size)
        for (k in starts.indices) {
            val scLen = lens[k]
            val typeIdx = starts[k] + scLen
            if (typeIdx >= data.size) continue
            val type = data[typeIdx].toInt() and 0x1F
            val end = if (k + 1 < starts.size) starts[k + 1] else data.size
            result.add(Nal(type, starts[k], end))
        }
        return result
    }
}

/** 流参数键（重建键第一半——v1.5 勘误：params 变化即重建，不等 codec 事件）。 */
data class StreamParamsKey(val width: Int, val height: Int, val fps: Int)

/** csd 字节指纹（自去重键——SPS/PPS 内容变化同参重建，second-half）。 */
internal fun csdDigest(csd0: ByteArray?, csd1: ByteArray?): Int =
    (csd0?.contentHashCode() ?: 0) * 31 + (csd1?.contentHashCode() ?: 0)

/** 单帧裁决 drop 归因（计数面）。 */
enum class MirrorDropReason { NONE, NO_PARAMS, NO_CSD, AWAIT_IDR }

/** 单帧裁决（[MirrorFrameDecider.decide] 产物——解码线程按其执行）。 */
class MirrorDecision internal constructor(
    val kind: Kind,
    internal val csd0: ByteArray?,
    internal val csd1: ByteArray?,
    internal val reuseCachedCsd: Boolean,
    internal val hadDecoderBefore: Boolean,
    internal val dropReason: MirrorDropReason = MirrorDropReason.NONE,
    internal val reason: String = "",
) {
    enum class Kind { CONFIGURE, FEED, DROP }

    override fun toString(): String = "MirrorDecision($kind,$reason)"
}

/**
 * 每帧裁决状态机（纯 Kotlin——plan 步骤 1/2「以 params 变化为键去重」+自去重分支+
 * await-idr 恢复语义；单测面）。解码线程独占，无锁。
 *
 * 裁决矩阵（surface/pts 门在管线入队面已过）：
 * - 无 params → DROP(NO_PARAMS)（race 窗 ~ms，下一帧 33ms 后自愈——StreamParams 先于
 *   首帧按协议序到达：type1→video_report_size→prepend 帧后续至）；
 * - 帧含参数集（type7→type8 头部对，一次性 prepend 首帧）：
 *   - csd 指纹或 params 键变化 / 无活解码器 → CONFIGURE（新 csd）+FEED 余部（await-idr 解除）；
 *   - 全同（重复参数集防御）→ FEED 余部（去重——不重建；**await-idr 在位时余部仍须 IDR**
 *     ——I-1 硬化：flush 后去重帧不解除恢复门）；
 * - 帧无参数集：
 *   - 解码器活 → FEED 整帧（await-idr 时须 IDR——flush 后参考帧失，禁脏喂）；
 *   - 解码器死 + 缓存 csd + IDR → CONFIGURE（缓存 csd）+FEED（VideoReset/错误恢复路径）；
 *   - 解码器死 + 缓存 csd + 非 IDR → DROP(AWAIT_IDR)（恢复语义——I-1 容忍至 IDR）；
 *   - 解码器死 + 无缓存 csd → DROP(NO_CSD)（首 prepend 帧未到）。
 */
class MirrorFrameDecider {

    var width = 0; internal set
    var height = 0; internal set
    var fps = 0; internal set

    private var paramsKey: StreamParamsKey? = null
    private var configuredKey: StreamParamsKey? = null
    private var configuredCsdDigest: Int = 0
    private var cachedCsd0: ByteArray? = null
    private var cachedCsd1: ByteArray? = null
    private var decoderAlive = false
    private var awaitingIdr = false

    /** StreamParams 更新（重复/旋转重发合法——键不变即零动作）。 */
    fun updateParams(width: Int, height: Int, fps: Int) {
        this.width = width; this.height = height; this.fps = fps
        paramsKey = StreamParamsKey(width, height, fps)
    }

    /** 解码器已失活（reset/error/detach）——缓存 csd/params 保留。 */
    fun markDecoderDown() {
        decoderAlive = false
    }

    /** flush 后参考帧已失——等下一 IDR（活解码器分支也拦非 IDR）。 */
    fun markAwaitIdr() {
        awaitingIdr = true
    }

    /** 会话收敛——清流态（缓存 csd/params 一并作废，下一逻辑会话全新协商）。 */
    fun clearStreamState() {
        paramsKey = null; configuredKey = null; configuredCsdDigest = 0
        cachedCsd0 = null; cachedCsd1 = null
        width = 0; height = 0; fps = 0
        awaitingIdr = false
    }

    /** 每帧裁决（输入=[AvcNalScanner.Split]+余部 IDR 探测；输出=解码线程执行面）。 */
    fun decide(split: AvcNalScanner.Split, remainderHasIdr: Boolean): MirrorDecision {
        if (paramsKey == null) {
            return MirrorDecision(
                MirrorDecision.Kind.DROP, null, null, false, false,
                MirrorDropReason.NO_PARAMS, "no stream params yet",
            )
        }
        if (split.hasParams && split.csd0 != null && split.csd1 != null) {
            cachedCsd0 = split.csd0
            cachedCsd1 = split.csd1
            val digest = csdDigest(split.csd0, split.csd1)
            val hadDecoder = decoderAlive || configuredKey != null
            val needsConfigure = !decoderAlive ||
                configuredKey != paramsKey ||
                configuredCsdDigest != digest
            return if (needsConfigure) {
                awaitingIdr = false // 参数集到达=fresh 解码器重建面，恢复解除（余部经无引用新解码器）
                MirrorDecision(
                    MirrorDecision.Kind.CONFIGURE, split.csd0, split.csd1, false, hadDecoder,
                    MirrorDropReason.NONE, "params/csd changed or fresh decoder",
                )
            } else if (awaitingIdr && !remainderHasIdr) {
                // I-1 硬化（②席终审顺手项）：flush 后去重帧（同 csd 防御形态）不解除
                // await-idr 门——余部非 IDR 照旧拦截（原实现无条件清门即放行脏喂）。
                MirrorDecision(
                    MirrorDecision.Kind.DROP, null, null, false, false,
                    MirrorDropReason.AWAIT_IDR, "await-idr (dedup frame post-flush)",
                )
            } else {
                awaitingIdr = false // 余部含 IDR（或本无 await-idr）——放行即恢复
                MirrorDecision(
                    MirrorDecision.Kind.FEED, null, null, false, false,
                    MirrorDropReason.NONE, "duplicate param set — dedup (no rebuild)",
                )
            }
        }
        // 无参数集帧
        if (decoderAlive) {
            if (awaitingIdr && !remainderHasIdr) {
                return MirrorDecision(
                    MirrorDecision.Kind.DROP, null, null, false, false,
                    MirrorDropReason.AWAIT_IDR, "await-idr (post-flush)",
                )
            }
            awaitingIdr = false
            return MirrorDecision(
                MirrorDecision.Kind.FEED, null, null, false, false,
                MirrorDropReason.NONE, "in-band slice",
            )
        }
        // 解码器死：缓存 csd 在位 + IDR 才重建（恢复路径——I-1 容忍至 IDR）
        if (cachedCsd0 != null && cachedCsd1 != null && remainderHasIdr) {
            awaitingIdr = false
            return MirrorDecision(
                MirrorDecision.Kind.CONFIGURE, cachedCsd0, cachedCsd1, true,
                configuredKey != null, MirrorDropReason.NONE, "rebuild at IDR with cached csd",
            )
        }
        return MirrorDecision(
            MirrorDecision.Kind.DROP, null, null, false, false,
            if (cachedCsd0 == null) MirrorDropReason.NO_CSD else MirrorDropReason.AWAIT_IDR,
            "decoder down (${if (cachedCsd0 == null) "no csd" else "await-idr"})",
        )
    }

    /** CONFIGURE 执行后回填（解码线程调用——配置基线记账）。 */
    fun commitConfigured(decision: MirrorDecision) {
        configuredKey = paramsKey
        configuredCsdDigest = csdDigest(decision.csd0, decision.csd1)
        decoderAlive = true
        awaitingIdr = false
    }
}

// ============================================================ 解码器缝隙（MediaCodec 同步模式）

/**
 * 解码器规格（纯数据——MediaFormat 构造收拢在真实现 [MediaCodecVideoDecoder.configure]，
 * JVM 测试经 Fake 记录断言）。
 */
data class DecoderSpec(
    val width: Int,
    val height: Int,
    val fps: Int,
    val maxInputSize: Int,
    val csd0: ByteArray,
    val csd1: ByteArray,
    /** R6 预案开关快照（[MirrorPipeline.COLOR_KEY_FIX_ENABLED]）。 */
    val colorKeyFix: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is DecoderSpec &&
        width == other.width && height == other.height && fps == other.fps &&
        maxInputSize == other.maxInputSize && csd0.contentEquals(other.csd0) &&
        csd1.contentEquals(other.csd1) && colorKeyFix == other.colorKeyFix

    override fun hashCode(): Int = (((width * 31 + height) * 31 + fps) * 31 + maxInputSize) * 31 +
        csd0.contentHashCode() * 31 + csd1.contentHashCode() + colorKeyFix.hashCode()
}

/** 解码器缝隙（MediaCodec 面——真实现同步模式；测试 Fake 记录调用序）。 */
interface VideoDecoder {
    class OutputFrame(val index: Int, val ptsUs: Long)

    /** configure（MediaFormat 构造+csd 注入+surface 绑定+start）。 */
    fun configure(spec: DecoderSpec, surface: Surface)

    /** 喂入一帧（Annex-B 余部；pts=本机钟线微秒）。输入缓冲忙返回 false（管线保头重试）。 */
    fun feed(payload: ByteArray, ptsUs: Long): Boolean

    /** 轮询一输出帧（无则 null；FORMAT_CHANGED 记日志内部消化）。 */
    fun pollOutput(): OutputFrame?

    /** 输出帧处置（render=false=R7 晚帧丢）。 */
    fun releaseOutput(index: Int, render: Boolean)

    /** 输出帧定时渲染（pts→nanoTime 映射后；真实现 API 23+，以下即时渲染——披露）。 */
    fun releaseOutputAt(index: Int, renderAtElapsedNs: Long)

    /** FLUSHBUFFERED 语义：flush+resume（MediaCodec flush 后须回 Running）。 */
    fun flush()

    /** 释放（幂等）。 */
    fun release()
}

/**
 * 平台 MediaCodec 解码器（**G3/D-AP3 零捆绑**——仅系统解码器；`createDecoderByType`
 * 按类型查找禁硬编码组件名，M7 同款判据）。同步模式（专线程独占，§2.2 线程模型）。
 */
class MediaCodecVideoDecoder : VideoDecoder {

    private var codec: MediaCodec? = null

    override fun configure(spec: DecoderSpec, surface: Surface) {
        val format = MediaFormat.createVideoFormat(MirrorPipeline.MIME_AVC, spec.width, spec.height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, spec.maxInputSize)
            setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            // ---- R6 颜色键预案注释位（默认关——COLOR_KEY_FIX_ENABLED=false，披露）----
            // 灰屏/发灰联调时置 COLOR_KEY_FIX_ENABLED=true 即生效：
            if (spec.colorKeyFix) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }
            setByteBuffer("csd-0", ByteBuffer.wrap(spec.csd0))
            setByteBuffer("csd-1", ByteBuffer.wrap(spec.csd1))
        }
        val c = MediaCodec.createDecoderByType(MirrorPipeline.MIME_AVC) // 按类型查找——禁硬编码组件名
        c.configure(format, surface, null, 0)
        c.start()
        codec = c
    }

    override fun feed(payload: ByteArray, ptsUs: Long): Boolean {
        val c = codec ?: return false
        val index = c.dequeueInputBuffer(0L)
        if (index < 0) return false // 输入缓冲忙——管线保头重试
        val buffer = c.getInputBuffer(index) ?: return false
        buffer.clear()
        if (payload.size > buffer.remaining()) {
            Log.w(TAG, "video input buffer too small: payload=${payload.size} remaining=${buffer.remaining()}")
            c.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return true
        }
        buffer.put(payload)
        c.queueInputBuffer(index, 0, payload.size, ptsUs, 0)
        return true
    }

    override fun pollOutput(): VideoDecoder.OutputFrame? {
        val c = codec ?: return null
        val info = MediaCodec.BufferInfo()
        val index = c.dequeueOutputBuffer(info, 0L)
        return when {
            index >= 0 -> VideoDecoder.OutputFrame(index, info.presentationTimeUs)
            index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                Log.i(TAG, "output format changed: ${c.outputFormat}") // A8 判据面（颜色/尺寸协商）
                null
            }
            else -> null // INFO_TRY_AGAIN / INFO_OUTPUT_BUFFERS_CHANGED
        }
    }

    override fun releaseOutput(index: Int, render: Boolean) {
        codec?.releaseOutputBuffer(index, render)
    }

    override fun releaseOutputAt(index: Int, renderAtElapsedNs: Long) {
        val c = codec ?: return
        if (Build.VERSION.SDK_INT >= 23) {
            c.releaseOutputBuffer(index, renderAtElapsedNs) // pts 基定时渲染（早到帧由 codec 持有）
        } else {
            @Suppress("DEPRECATION")
            c.releaseOutputBuffer(index, true) // minSdk 21 降级即时渲染（披露）
        }
    }

    override fun flush() {
        // 同步模式下 flush() 后直接 dequeueInputBuffer() 即可恢复，调 start() 仅异步模式需要且可能抛 IllegalStateException
        codec?.flush()
    }

    override fun release() {
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
    }

    private companion object {
        const val TAG = "mirror-pipeline"
    }
}

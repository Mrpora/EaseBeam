package io.easebeam.airplay.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** RAOP 音频时钟参数（spec §3.4「AAC-ELD，44.1k」+ vendored raop_rtp.c 实况——44.1k 双声道）。 */
const val RAOP_SAMPLE_RATE = 44100
const val RAOP_CHANNELS = 2

/**
 * 音频解码管线（主 spec §3.4 全项 / plan M6 Task E-3 步骤 2-3）：AAC-ELD 与 ALAC
 * **按会话类型二选一实例化**（首音频包 codec 裁决——codec 信息只在包面，SETUP 期
 * vendored 不上抛 spf/ct 通报；披露），解码输出直写 AudioTrack（16bit PCM），
 * **播放位锚**供 MirrorPipeline R7 丢帧门消费（E-2 预埋 [io.easebeam.airplay.render.MirrorPipeline.audioAnchorNtp]
 * 接线点——AirPlaySession init 安装）。
 *
 * ## 包契约（§2.2 onAudioPacket）
 * 载荷=AES 解密后裸 codec 帧（ALAC/AAC-ELD，vendored 不剥帧头）；时间戳=RTP 域
 * （44.1k tick）——**rtpTs 不能直接当 NTP 锚**（RTP 钟线与本机 CLOCK_REALTIME 线无
 * 相关面），锚口径=**AudioTrack 实际播放位映射到本机钟线**（口径自裁披露：
 * 首包 ptsNtp 选项因钟线不通不可用，见 [anchorNtpNs]）。音频按到达即播（非 pts 定时
 * 播放——§9-3 操作延迟 ~0.25s 属预期不修）。
 *
 * ## csd（解码器初始化字节）
 * ALAC=36B atom cookie / AAC-ELD=4B ASC（AOT39+44.1k+双声道）/ AAC-LC=2B ASC——
 * 构造纯函数在 [RaopCodec.buildCsd]（单测钉面）；字节口径=参考实现 refs_airplay_server
 * audio_decoder.h 同源，A9 真机联调核对点。
 *
 * ## Flush(AUDIO)（plan 步骤 3，M2① 暂停/切歌即时性挂点）
 * 清待解帧队列 + codec flush + AudioTrack pause/flush/play **丢缓冲**——
 * §9-3 语义下 flush 响应=解码队列+AudioTrack 缓冲时延（缓冲=minBuf×2≈40-90ms，
 * 远小于 0.25s 预期）。Flush(VIDEO) 归 MirrorPipeline（E-2 同路径，不在此处理）。
 *
 * ## 会话生命周期
 * Ended→解码器+AudioTrack 释放、二选一裁决重臂（sessionCodec=null）——管线对象存活
 * （AirPlaySession 单实例长驻，下一逻辑会话首包重新实例化，MirrorPipeline 同款）。
 *
 * ## 线程纪律（spec §2.2 红线——回调线程禁解码）
 * [onAudioPacket]（引擎派发线程/Fake 事件线程）仅解析 mime（纯查表）+入队（单门
 * [cmds]，溢出丢最旧）；全部 MediaCodec/AudioTrack 操作在自持解码线程
 * `airplay-audio-decode` 执行。写 AudioTrack 为阻塞写（背压自然传导到解码器输入，
 * 缓冲小时 flush 时延有界——见上）。
 *
 * ## 红线自守
 * - G3/D-AP3 零捆绑解码：仅平台 MediaCodec；`createDecoderByType(mime)` 按类型查找；
 *   组件名仅来自 [DecoderFinder.find]（MediaCodecList）**禁硬编码**（M7——源码 grep
 *   判据见 DecoderFinderTest）。
 * - 锚/时钟双缝可注入（[wallNowNs]/[elapsedNowNs]/decoderFactory/outputFactory）——
 *   JVM 单测全 Fake 面（MirrorPipelinePacketTest 同款先例）。
 */
class AudioPipeline(
    /** 解码器工厂（真实现=平台 MediaCodec 同步模式；单测注入 Fake 记录面）。 */
    private val decoderFactory: (RaopCodec) -> AudioDecoder = ::MediaCodecAudioDecoder,
    /** 输出工厂（真实现=AudioTrack MODE_STREAM；单测注入 Fake）。参数=(sampleRate, channels)。 */
    private val outputFactory: (Int, Int) -> AudioOutput = { sr, ch -> AudioTrackOutput(sr, ch) },
) {

    companion object {
        private const val TAG = "audio-pipeline"

        /** 入队单门容量（音频包 ~350 样本/包@44.1k ≈8ms/包——256 包 ≈2s 余量；溢出丢最旧）。 */
        private const val CMD_QUEUE_CAPACITY = 256

        /** 解码线程轮询间隔（毫秒）——空闲期输出排空节奏。 */
        private const val POLL_INTERVAL_MS = 16L

        /** MediaFormat KEY_MAX_INPUT_SIZE（RAOP 帧远小于此——64KiB 防御上限）。 */
        private const val MAX_INPUT_SIZE = 64 * 1024
    }

    // ------------------------------------------------------------ 诊断快照（A9 判据/单测观测面）

    /** 管线计数快照（全部原子量/@Volatile——快照读不求一致，单测用轮询 await）。 */
    data class Snapshot(
        val packetsIn: Long,
        val framesFed: Long,
        val configured: Long,
        val flushes: Long,
        val codecErrors: Long,
        val queueOverflows: Long,
        val dropsBadCodec: Long,
        val dropsWrongCodec: Long,
        val dropsBadFormat: Long,
        val pcmFramesWritten: Long,
        val decoderAlive: Boolean,
        val outputStarted: Boolean,
        val sessionCodec: String?,
    )

    private val packetsIn = AtomicLong()
    private val framesFed = AtomicLong()
    private val configured = AtomicLong()
    private val flushes = AtomicLong()
    private val codecErrors = AtomicLong()
    private val queueOverflows = AtomicLong()
    private val dropsBadCodec = AtomicLong()
    private val dropsWrongCodec = AtomicLong()
    private val dropsBadFormat = AtomicLong()
    private val pcmFramesWritten = AtomicLong()

    @Volatile private var decoderAlive = false
    @Volatile private var outputStarted = false

    fun snapshot(): Snapshot = Snapshot(
        packetsIn.get(), framesFed.get(), configured.get(), flushes.get(),
        codecErrors.get(), queueOverflows.get(), dropsBadCodec.get(),
        dropsWrongCodec.get(), dropsBadFormat.get(), pcmFramesWritten.get(),
        decoderAlive, outputStarted, sessionCodec?.wireName,
    )

    // ------------------------------------------------------------ 时钟缝隙（锚/同步面——单测注入）

    /** 本机钟线当前时刻（纳秒）——CLOCK_REALTIME epoch 线（video ptsNtp 同线）。 */
    @Volatile
    var wallNowNs: () -> Long = { System.currentTimeMillis() * 1_000_000L }

    /** 单调钟线当前时刻（纳秒）——AudioTimestamp.nanoTime 同线。 */
    @Volatile
    var elapsedNowNs: () -> Long = { System.nanoTime() }

    // ------------------------------------------------------------ 会话侧入口（E-3 接线面）

    /**
     * 音频包入口（[io.easebeam.airplay.session.AirPlaySession.packetConsumer] audio 路由；
     * 引擎派发线程/Fake 事件线程回调——仅查表+入队禁解码，§2.2 线程红线）。
     * codec 双路径收敛：sealed 事件路径带 codec 名（Fake/§2.2 载荷），sink 路径 codec=null
     * 靠 kind=ct 查表（[RaopCodec.fromCt]）——D-5 §5c 注③「ct→mime 映射自建单点」。
     */
    fun onAudioPacket(kind: Int, codec: String?, data: ByteArray, timestamp: Long) {
        packetsIn.incrementAndGet()
        val resolved = codec?.let(RaopCodec::fromName) ?: RaopCodec.fromCt(kind)
        if (resolved == null) {
            dropsBadCodec.incrementAndGet()
            Log.w(TAG, "audio packet dropped: unknown codec name=$codec ct=$kind (${RaopCodec.fallbackName(kind)})")
            return
        }
        submit(Cmd.Frame(resolved, data, rtpToPtsUs(timestamp)))
    }

    /** RTP tick（44.1k 钟线）→ 微秒（codec 内部 pts——音频按到达即播，pts 仅保序；防 Long 溢出）。 */
    internal fun rtpToPtsUs(rtpTs: Long): Long {
        val unsigned = if (rtpTs < 0L) rtpTs and 0xFFFF_FFFFL else rtpTs
        val q = unsigned / RAOP_SAMPLE_RATE
        val r = unsigned % RAOP_SAMPLE_RATE
        return q * 1_000_000L + (r * 1_000_000L) / RAOP_SAMPLE_RATE
    }

    /**
     * **音频播放位锚**（E-2 R7 丢帧门基准——plan E-3「安装 audioAnchorNtp 锚」接线点；
     * AirPlaySession init: `mirrorPipeline.audioAnchorNtp = { audioPipeline.anchorNtpNs() }`）。
     *
     * 返回「当前正被听到的音频帧」的本机钟线时刻（纳秒）；未起播返回 null（=E-2 丢帧门
     * 关闭全数渲染——spec 字面「晚于音频基准」判定面即音频时钟，无锚即无「晚」的定义）。
     *
     * 口径自裁（plan 给出两选项，取后者）：
     * - ~~首 AudioPacket ptsNtp~~：音频包时间戳=RTP 域（vendored rtsp_glue 实况 cb_audio_process
     *   传 rtp_time），RTP 钟线与本机 CLOCK_REALTIME 线无相关面（无 RTCP NTP 映射上抛），
     *   直接当锚会与 video ptsNtp 比错钟线——不可用；
     * - **AudioTrack 实际播放位（采用）**：AudioTimestamp 精确面（monotonic nanoTime+frame）
     *   映射本机钟线 `wallNowNs()-(elapsedNowNs()-ts.nanoTime)`；无 stamp（起播初期）回退
     *   `起播时刻+已播帧数/sr`（不含 AudioTrack 预缓冲延迟 ~几十 ms——锚略早=丢帧门保守
     *   方向，披露）。
     */
    fun anchorNtpNs(): Long? {
        val out = output ?: return null // 未起播——E-2 丢帧门关闭（无锚不丢帧）
        val stamp = out.presentationStamp()
        return if (stamp != null) {
            wallNowNs() - (elapsedNowNs() - stamp.elapsedNs)
        } else {
            val t0 = playStartWallNs ?: return null
            t0 + out.playedFrames() * 1_000_000_000L / currentRate
        }
    }

    /** Flush(AUDIO)——见类 KDoc（M2① 丢 AudioTrack 缓冲）。 */
    fun onFlush() {
        submit(Cmd.Flush)
    }

    /** 逻辑会话收敛（Ended）——释放解码器+输出、二选一重臂（管线存活）。 */
    fun onSessionEnded() {
        submit(Cmd.EndSession)
    }

    /** 终止（进程/服务收敛——解码线程退出；幂等）。 */
    fun release() {
        submit(Cmd.Quit)
    }

    // ------------------------------------------------------------ 指令单门（回调线程仅入队）

    private sealed class Cmd {
        class Frame(val codec: RaopCodec, val data: ByteArray, val ptsUs: Long) : Cmd()
        object Flush : Cmd()
        object EndSession : Cmd()
        object Quit : Cmd()
    }

    private val cmds = ArrayDeque<Cmd>()
    private val queueLock = Object()
    private var queuedFrames = 0

    private val threadStarted = AtomicBoolean(false)

    private fun submit(cmd: Cmd) {
        ensureThread()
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
            Thread({ loop() }, "airplay-audio-decode").apply {
                isDaemon = true
                start()
            }
        }
    }

    // ------------------------------------------------------------ 解码线程（全部 MediaCodec/AudioTrack 操作在此线程）

    /** 会话编解码裁决（二选一锁——首包定，中段换 codec 丢弃计数；EndSession 重臂）。 */
    @Volatile
    private var sessionCodec: RaopCodec? = null

    private var decoder: AudioDecoder? = null

    @Volatile
    private var output: AudioOutput? = null

    @Volatile
    private var currentRate: Int = RAOP_SAMPLE_RATE

    @Volatile
    private var currentChannels: Int = RAOP_CHANNELS

    @Volatile
    private var playStartWallNs: Long? = null

    private val pendingFrames = ArrayDeque<PendingFrame>()

    private class PendingFrame(val data: ByteArray, val ptsUs: Long)

    private fun loop() {
        var quit = false
        while (!quit) {
            val cmd = pollCmd(POLL_INTERVAL_MS)
            try {
                when (cmd) {
                    is Cmd.Frame -> handleFrame(cmd)
                    is Cmd.Flush -> handleFlush()
                    is Cmd.EndSession -> handleEndSession()
                    is Cmd.Quit -> quit = true
                    null -> Unit
                }
                pump()
            } catch (t: Throwable) {
                codecErrors.incrementAndGet()
                Log.w(TAG, "audio loop error: ${t.javaClass.simpleName}: ${t.message} — release decoder + drop pending")
                releaseDecoder()
                // 解码面异常=当前批帧不可解（无解码器/configure 败）——丢弃防逐 tick 重试刷屏；
                // 输入缓冲忙路径不受影响（feed 返回 false 不抛，帧留队头重试）——新包再重臂
                pendingFrames.clear()
            }
        }
        val oldOutput = output
        output = null
        outputStarted = false
        playStartWallNs = null
        oldOutput?.let { runCatching { it.release() } }
        releaseDecoder()
        Log.i(TAG, "audio decode thread exit")
    }

    private fun handleFrame(cmd: Cmd.Frame) {
        val locked = sessionCodec
        if (locked == null) {
            sessionCodec = cmd.codec
            Log.i(
                TAG, "audio pipeline instantiated: codec=${cmd.codec.wireName} " +
                    "mime=${cmd.codec.mime} spf=${cmd.codec.spf}（按会话类型二选一——首包裁决）",
            )
        } else if (locked != cmd.codec) {
            dropsWrongCodec.incrementAndGet()
            Log.d(TAG, "audio packet codec=${cmd.codec.wireName} dropped (session locked ${locked.wireName})")
            return
        }
        pendingFrames.addLast(PendingFrame(cmd.data, cmd.ptsUs))
    }

    private fun handleFlush() {
        pendingFrames.clear() // FLUSH（音频）：待解队列先清
        decoder?.let { d ->
            runCatching { d.flush() }
                .onFailure { Log.w(TAG, "codec flush threw: ${it.message}") }
        }
        output?.let { o ->
            runCatching { o.dropBuffered() }
                .onFailure { Log.w(TAG, "output dropBuffered threw: ${it.message}") }
        }
        flushes.incrementAndGet()
        Log.i(TAG, "flush(AUDIO): pending cleared + codec flushed + AudioTrack 缓冲丢弃（M2① 挂点）")
    }

    private fun handleEndSession() {
        val oldOutput = output
        output = null
        outputStarted = false
        playStartWallNs = null
        oldOutput?.let { runCatching { it.release() } }
        pendingFrames.clear()
        releaseDecoder()
        sessionCodec = null // 二选一重臂——下一逻辑会话首包重新实例化
        Log.i(TAG, "audio session ended: decoder+output released (pipeline alive for next session)")
    }

    private fun releaseDecoder() {
        decoder?.let { d ->
            runCatching { d.release() }
                .onFailure { Log.w(TAG, "codec release threw: ${it.message}") }
        }
        decoder = null
        decoderAlive = false
    }

    /** 喂入+排空（解码线程每轮调用；阻塞写 AudioTrack——背压自然限流）。 */
    private fun pump() {
        val codec = sessionCodec ?: return
        if (codec == RaopCodec.PCM) {
            // PCM（ct=0）不经 MediaCodec——直写（16bit/44.1k/双声道假设，§2.2 契约披露）
            while (pendingFrames.isNotEmpty()) {
                val head = pendingFrames.removeFirst()
                ensureOutput(RAOP_SAMPLE_RATE, RAOP_CHANNELS)
                val out = output ?: continue
                if (out.write(head.data, head.data.size)) {
                    pcmFramesWritten.addAndGet(head.data.size.toLong() / (2 * RAOP_CHANNELS))
                }
            }
            return
        }
        if (decoder == null) {
            val fresh = decoderFactory(codec)
            fresh.configure() // 无解码器/配置失败=抛出→loop 兜底计数（不硬造回退）
            decoder = fresh
            decoderAlive = true
            configured.incrementAndGet()
        }
        while (pendingFrames.isNotEmpty()) {
            val head = pendingFrames.first()
            if (decoder!!.feed(head.data, head.ptsUs)) {
                pendingFrames.removeFirst()
                framesFed.incrementAndGet()
            } else {
                break // 输入缓冲未就绪——帧留队头（下一轮 pump 重试）
            }
        }
        while (true) {
            val d = decoder ?: break
            val chunk = d.pollOutput() ?: break
            consumePcm(chunk)
        }
    }

    private fun consumePcm(chunk: PcmChunk) {
        if (chunk.size <= 0) return
        if (chunk.encoding != AudioFormat.ENCODING_PCM_16BIT) {
            dropsBadFormat.incrementAndGet()
            Log.w(TAG, "pcm chunk dropped: non-16bit output (encoding=${chunk.encoding})")
            return
        }
        ensureOutput(chunk.sampleRate, chunk.channels)
        val out = output ?: return
        if (out.write(chunk.data, chunk.size)) {
            pcmFramesWritten.addAndGet(chunk.size.toLong() / (2 * chunk.channels))
        }
    }

    /** 输出懒起/格式重建（解码线程独占；起播锚点在此取本机钟线）。 */
    private fun ensureOutput(rate: Int, channels: Int) {
        val existing = output
        if (existing != null) {
            if (rate == currentRate && channels == currentChannels) return
            // 输出格式变化重建（罕见——RAOP 恒 44.1k；锚基线重置披露）
            Log.i(TAG, "output format changed ${currentRate}Hz/${currentChannels}ch -> ${rate}Hz/${channels}ch — rebuild")
            runCatching { existing.release() }
            output = null
            outputStarted = false
            playStartWallNs = null
        }
        currentRate = rate
        currentChannels = channels
        val fresh = outputFactory(rate, channels)
        fresh.start()
        playStartWallNs = wallNowNs() // 起播锚点（fallback 公式基点）——先置位再发布 output/outputStarted
        output = fresh
        outputStarted = true
        Log.i(TAG, "audio output started: ${rate}Hz ${channels}ch 16bit（A9 模拟器侧判据——AudioTrack 启动）")
    }
}

// ============================================================ 解码器缝隙（MediaCodec 同步模式）

/** 解码器输出 PCM 块（16bit 假设面由消费侧 [AudioPipeline.consumePcm] 防御）。 */
class PcmChunk(
    val data: ByteArray,
    val size: Int,
    val sampleRate: Int,
    val channels: Int,
    val encoding: Int,
)

/** 音频解码器缝隙（MediaCodec 面——真实现同步模式；测试 Fake 记录调用序）。 */
interface AudioDecoder {

    /** 创建+configure+start（mime/csd/profile 全在实现内——按构造传入的 [RaopCodec]）。 */
    fun configure()

    /** 喂入一帧（裸 codec 帧；pts=RTP 换算微秒）。输入缓冲忙返回 false（管线保头重试）。 */
    fun feed(payload: ByteArray, ptsUs: Long): Boolean

    /** 轮询一块输出 PCM（无则 null；FORMAT_CHANGED 内部消化并反映在后续 chunk 格式字段）。 */
    fun pollOutput(): PcmChunk?

    /** FLUSH（音频）语义：flush+resume（MediaCodec flush 后须回 Running）。 */
    fun flush()

    /** 释放（幂等）。 */
    fun release()
}

/**
 * 平台 MediaCodec 音频解码器（**G3/D-AP3 零捆绑**——仅系统解码器；`createDecoderByType`
 * 按类型查找；组件名仅来自 [DecoderFinder.find] 诊断日志——**禁硬编码组件名**，M7）。
 * AAC 家族设 `KEY_AAC_PROFILE`（ELD=39/LC=2）+csd-0=ASC；ALAC 设 csd-0=36B atom cookie。
 */
class MediaCodecAudioDecoder(private val codec: RaopCodec) : AudioDecoder {

    private var media: MediaCodec? = null

    private var sampleRate = RAOP_SAMPLE_RATE
    private var channels = RAOP_CHANNELS
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

    override fun configure() {
        // mime 候选探测（生态拼写分裂——RaopCodec.mimeCandidates；M7：mime 级查找，
        // 组件名零硬编码）。全部候选落空=目标盒无解码器（如实计数，不硬造回退）。
        var resolved: Pair<String, String>? = null // (mime, componentName)
        for (candidate in codec.mimeCandidates) {
            val found = DecoderFinder.find(candidate)
            Log.i(TAG, "decoder lookup mime=$candidate found=${found ?: "<none>"} (MediaCodecList REGULAR_CODECS)")
            if (found != null) {
                resolved = Pair(candidate, found)
                break
            }
        }
        val (mime, component) = resolved ?: throw IllegalStateException(
            "no platform decoder for ${codec.wireName} (candidates=${codec.mimeCandidates})",
        )
        val format = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            codec.aacProfile?.let { setInteger(MediaFormat.KEY_AAC_PROFILE, it) }
            codec.buildCsd(sampleRate, channels)?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
        }
        Log.i(TAG, "decoder resolved mime=$mime component=$component (lookup-selected, 禁硬编码)")
        val c = MediaCodec.createDecoderByType(mime) // 按类型创建——平台按列表优先级自选组件
        c.configure(format, null, null, 0)
        c.start()
        media = c
    }

    override fun feed(payload: ByteArray, ptsUs: Long): Boolean {
        val c = media ?: return false
        val index = c.dequeueInputBuffer(0L)
        if (index < 0) return false // 输入缓冲忙——管线保头重试
        val buffer = c.getInputBuffer(index) ?: return false
        buffer.clear()
        if (payload.size > buffer.remaining()) {
            Log.w(TAG, "audio input buffer too small: payload=${payload.size} remaining=${buffer.remaining()}")
            c.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return true
        }
        buffer.put(payload)
        c.queueInputBuffer(index, 0, payload.size, ptsUs, 0)
        return true
    }

    override fun pollOutput(): PcmChunk? {
        val c = media ?: return null
        val info = MediaCodec.BufferInfo()
        val index = c.dequeueOutputBuffer(info, 0L)
        return when {
            index >= 0 -> {
                val buf = c.getOutputBuffer(index)
                var chunk: PcmChunk? = null
                if (buf != null && info.size > 0) {
                    val out = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(out)
                    chunk = PcmChunk(out, info.size, sampleRate, channels, pcmEncoding)
                }
                runCatching { c.releaseOutputBuffer(index, false) }
                chunk
            }
            index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val f = c.outputFormat
                sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                pcmEncoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
                Log.i(TAG, "audio output format: ${sampleRate}Hz ${channels}ch encoding=$pcmEncoding")
                null
            }
            else -> null // INFO_TRY_AGAIN / INFO_OUTPUT_BUFFERS_CHANGED
        }
    }

    override fun flush() {
        // 同步模式下 flush() 后直接 dequeueInputBuffer() 即可恢复，调 start() 仅异步模式需要且可能抛 IllegalStateException
        media?.flush()
    }

    override fun release() {
        media?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        media = null
    }

    private companion object {
        const val TAG = "audio-pipeline"
    }
}

// ============================================================ 输出缝隙（AudioTrack MODE_STREAM）

/** 精确播放位戳（frame 在 elapsedNs 单调钟线时刻已被呈现——AudioTimestamp 同构）。 */
class AudioOutputStamp(val framePosition: Long, val elapsedNs: Long)

/** 音频输出缝隙（AudioTrack 面——真实现 MODE_STREAM；测试 Fake 记录面）。 */
interface AudioOutput {

    /** 起播（play）。 */
    fun start()

    /** 阻塞写 PCM（16bit 小端交错；返回 false=输出面死/不可用）。 */
    fun write(pcm: ByteArray, size: Int): Boolean

    /** 已播放帧数（累计口径——dropBuffered 后不回退，真实现内部记账）。 */
    fun playedFrames(): Long

    /** 精确播放位戳；未就绪（起播初期/暂停态）返回 null——管线回退 fallback 公式。 */
    fun presentationStamp(): AudioOutputStamp?

    /** 丢缓冲（Flush(AUDIO)——pause+flush+play）。 */
    fun dropBuffered()

    /** 释放（幂等）。 */
    fun release()
}

/**
 * 平台 AudioTrack 输出（USAGE_MEDIA/CONTENT_TYPE_MUSIC，16bit PCM MODE_STREAM）。
 * 缓冲=minBufferSize×2（~40-90ms@44.1k——flush 响应时延有界，§9-3 0.25s 预期内）。
 */
class AudioTrackOutput(sampleRate: Int, channels: Int) : AudioOutput {

    private val track: AudioTrack
    private val trackLock = Any()
    @Volatile
    private var released = false
    private var playedBase = 0L // dropBuffered 前 head 累计（flush 清 head——记账保连续）

    init {
        val channelMask =
            if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        require(minBuf > 0) {
            "AudioTrack.getMinBufferSize failed: $minBuf (rate=$sampleRate ch=$channels)"
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(channelMask)
            .build()
        val bufferSize = maxOf(minBuf, 1024) * 2
        track = AudioTrack(attrs, format, bufferSize, AudioTrack.MODE_STREAM, 0)
    }

    override fun start() {
        synchronized(trackLock) {
            if (released) return
            runCatching { track.play() }
                .onFailure { Log.w(TAG, "audio track play threw: ${it.message}") }
        }
    }

    override fun write(pcm: ByteArray, size: Int): Boolean {
        var written = 0
        while (written < size) {
            if (released) return false
            val n = try {
                track.write(pcm, written, size - written) // 阻塞写（MODE_STREAM）
            } catch (_: IllegalStateException) {
                return false
            }
            if (n <= 0) {
                Log.w(TAG, "audio track write failed: $n")
                return false
            }
            written += n
        }
        return true
    }

    override fun playedFrames(): Long = synchronized(trackLock) {
        if (released) return@synchronized playedBase
        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
        playedBase + head
    }

    override fun presentationStamp(): AudioOutputStamp? = synchronized(trackLock) {
        if (released) return@synchronized null
        val ts = AudioTimestamp()
        val ok = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
        if (ok) AudioOutputStamp(ts.framePosition, ts.nanoTime) else null
    }

    override fun dropBuffered() {
        synchronized(trackLock) {
            if (released) return
            // 先暂停再记账+flush，防止跨线程读 playedFrames 在 flush 前双倍计数
            track.pause()
            playedBase += runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
            track.flush()
            track.play()
        }
    }

    override fun release() {
        synchronized(trackLock) {
            if (released) return
            released = true
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private companion object {
        const val TAG = "audio-pipeline"
    }
}

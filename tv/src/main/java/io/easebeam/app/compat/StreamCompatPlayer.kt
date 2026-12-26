package io.easebeam.app.compat

import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import io.easebeam.app.R
import io.easebeam.app.codec.CodecPack
import io.easebeam.app.codec.CodecPackSession
import io.easebeam.domain.cast.SubtitleSpec
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference

/**
 * 流式兼容播放器（M11 合规版，无 libVLC）：
 *
 * 4K HEVC 等 Exo 解不动的 Matroska 片源：
 *  - 视频：原始 HEVC 码流经自有 MKV 分片器（关键帧切片 / seek / 蓝牙延迟补偿 / 单音轨过滤）
 *    直通给系统 MediaPlayer（HiPlayer，VO 直通，本机唯一流畅 4K 通路）。
 *  - 音频：
 *      · 已安装外置解码包（独立 APK `io.easebeam.codec`，LGPL FFmpeg + 本方桥）→
 *        Matroska 分片经本机回环 socket 送入解码桥：音频软解 DTS/AC3/TrueHD 等并重编 AAC，
 *        视频 ES copy，输出 MKV 经本机 HTTP 喂 HiPlayer；
 *      · 未安装解码包且所选音轨为系统可解（AAC/MP3/MP2）→ 分片直接喂 HiPlayer；
 *      · 未安装解码包且音轨不可解 → 明确中文错误提示安装解码包。
 *
 * 线程契约：公开方法仅主线程；索引解析/切片/桥接在后台线程；
 * generation 代际号丢弃迟到回调。
 */
class StreamCompatPlayer(context: Context) : CompatBackend {

    private val appContext: Context = context.applicationContext
    private val ui = Handler(Looper.getMainLooper())

    private fun submitSerial(task: () -> Unit) {
        try {
            sharedTeardownExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            // 进程退出兜底
        }
    }
    private val subtitleAsync = SubtitleAsyncLoader(ui)

    private val root = FrameLayout(context)
    private val surfaceView = SurfaceView(context)
    private val subtitleView = SurfaceView(context)
    private val overlay = SubtitleOverlayView(context)
    override val videoView: View get() = root
    override val subtitleOverlayView: SubtitleOverlayView get() = overlay

    override var onReady: (() -> Unit)? = null
    override var onEnded: (() -> Unit)? = null
    override var onError: ((String) -> Unit)? = null
    override var onFallback: ((String) -> Unit)? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var released = false

    private var source: StreamSource? = null
    private val pendingOpenSource = AtomicReference<StreamSource?>(null)
    private var index: MkvIndex? = null

    private var surfaceReady = false
    private var surfaceHolder: SurfaceHolder? = null
    private var subtitleSurface: Surface? = null
    private var pendingStartMs = 0L
    private var pendingSeekMs: Long? = null
    private var pendingKf: Keyframe? = null
    private var pendingKfGen = -1
    private var selectedAudioIdx = 0
    private var selectedSubtitleIdx = -1
    private var subtitleSelectionInit = false

    override var audioTracks: List<CompatAudioTrack> = emptyList()
        private set

    override val selectedAudioTrack: Int get() = selectedAudioIdx

    override var subtitleTracks: List<CompatSubtitleTrack> = emptyList()
        private set

    override val selectedSubtitleTrack: Int get() = selectedSubtitleIdx

    @Volatile
    private var paused = false
    private var readyReported = false
    private var endedReported = false
    @Volatile
    private var sessionPrepared = false
    private var sessionBaseMs = 0L
    private var sessionSliceDurMs = 0L
    private var sessionVideoDelayMs = 0
    private var sessionSeq = 0

    /** 4K HEVC 输出节流模式（见 [MkvOutputPacer]）。 */
    @Volatile
    private var sessionPaceMode = false

    /**
     * 4K HEVC 输出节流平滑锁相时钟（PLL）：
     * 真机实测 HiPlayer 的 MediaPlayer.currentPosition 本身存在 ~140ms 粗粒度阶梯更新
     * （即使高频轮询也会呈现“静止 140ms → 跳变 +140ms”）。直接透传或短上限插值都会让
     * 节流器每隔 ~160ms 扎堆放行多帧再停顿。这里用软锁相锚点结合单调时钟连续推进：
     * - 每次硬件位置前进时按 err/4 轻柔纠偏（稳态无跳变、长期零漂移）；
     * - 跳变 >400ms（起播/seek）立即硬对齐；
     * - 若硬件位置连续 >350ms 未动（真实卡顿/缓冲），自动停止推进防失控。
     */
    private class PaceClock(
        val anchorMediaMs: Long,
        val anchorWallMs: Long,
        val lastRawPosMs: Long,
        val lastRawChangeWallMs: Long,
    ) {
        fun estimate(nowWallMs: Long, running: Boolean): Long {
            if (!running || lastRawPosMs <= 0L || anchorWallMs <= 0L) return lastRawPosMs
            val effectiveNow = if (lastRawChangeWallMs > 0L) {
                minOf(nowWallMs, lastRawChangeWallMs + PACE_STALL_FREEZE_MS)
            } else nowWallMs
            val elapsed = (effectiveNow - anchorWallMs).coerceAtLeast(0L)
            return anchorMediaMs + elapsed
        }
    }

    @Volatile
    private var paceClock = PaceClock(0L, 0L, 0L, 0L)

    @Volatile
    private var cachedPositionMs = 0L

    @Volatile
    private var cachedDurationMs = -1L

    @Volatile
    private var currentMp: MediaPlayer? = null
    private var currentSlice: SliceServer? = null
    private var currentPipeServer: OutputPipeServer? = null
    private var currentPipeIn: PipedInputStream? = null
    private var currentPipeOut: PipedOutputStream? = null
    private var currentTcpInput: SliceTcpInput? = null
    private var currentOutTcp: ServerSocket? = null
    private var currentOutTcpClient: Socket? = null
    private var currentOutTcpThread: Thread? = null
    private var currentPack: CodecPackSession? = null
    private var currentBridgeThread: Thread? = null

    private class OldSession(
        val mp: MediaPlayer?,
        val slice: SliceServer?,
        val pipeServer: OutputPipeServer?,
        val pipeIn: PipedInputStream?,
        val pipeOut: PipedOutputStream?,
        val tcpInput: SliceTcpInput?,
        val outTcp: ServerSocket?,
        val outTcpClient: Socket?,
        val outTcpThread: Thread?,
        val pack: CodecPackSession?,
        val bridgeThread: Thread?,
    )

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceHolder = holder
            surfaceReady = true
            val mp = currentMp
            if (mp != null && !released) {
                runCatching { mp.setDisplay(holder) }
            } else {
                val kf = pendingKf
                if (kf != null && pendingKfGen == generation && currentMp == null && !released) {
                    pendingKf = null
                    beginSession(generation, kf)
                }
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            surfaceHolder = null
            runCatching { currentMp?.setDisplay(null) }
        }
    }

    /** 内嵌字幕 Surface（HiPlayer 把 PGS 等字幕位图绘制到这层透明 SurfaceView 上）。 */
    private val subtitleSurfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            subtitleSurface = holder.surface
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            subtitleSurface = null
        }
    }

    init {
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 系统 HiVideoPlayer 同款字幕层：RGBA_8888 透明 SurfaceView 叠在视频层上方（VLC 时代同层次）
        subtitleView.setZOrderMediaOverlay(true)
        subtitleView.holder.setFormat(PixelFormat.RGBA_8888)
        root.addView(subtitleView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(surfaceCallback)
        subtitleView.holder.addCallback(subtitleSurfaceCallback)
    }

    // ------------------------------------------------------------ 公开 API

    override fun play(
        media: NativeMedia,
        sourceUri: String,
        startPositionMs: Long,
        subtitles: List<SubtitleSpec>,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "StreamCompatPlayer 仅主线程" }
        if (released) return
        val myGen = ++generation
        val old = detachSession()
        paused = false
        readyReported = false
        endedReported = false
        pendingSeekMs = null
        pendingStartMs = startPositionMs.coerceAtLeast(0)
        pendingKf = null
        index = null
        subtitleTracks = emptyList()
        selectedSubtitleIdx = -1
        subtitleSelectionInit = false
        cachedDurationMs = -1
        cachedPositionMs = pendingStartMs
        val oldSrc = source
        source = null
        subtitleAsync.cancelPending()
        overlay.setCues(emptyList())

        submitSerial {
            teardownOld(old)
            runCatching { oldSrc?.close() }
            try {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val src = StreamSources.open(appContext, sourceUri)
                if (myGen != generation || released) {
                    runCatching { src.close() }
                    return@submitSerial
                }
                val (idx, cues) = try {
                    MkvIndexParser.parse(src) to SubtitleAsyncLoader.loadPreferredCues(subtitles)
                } catch (t: Throwable) {
                    runCatching { src.close() }
                    throw t
                }
                val parseMs = android.os.SystemClock.elapsedRealtime() - t0
                pendingOpenSource.getAndSet(src)?.let { stale -> runCatching { stale.close() } }
                if (myGen != generation || released) {
                    if (pendingOpenSource.compareAndSet(src, null)) {
                        runCatching { src.close() }
                    }
                    return@submitSerial
                }
                val posted = ui.post {
                    if (!pendingOpenSource.compareAndSet(src, null)) {
                        // 已被 release()/stop()/更新一轮 open 接管并关闭
                        return@post
                    }
                    if (myGen != generation || released) {
                        runCatching { src.close() }
                        return@post
                    }
                    source = src
                    index = idx
                    cachedDurationMs = idx.durationMs
                    audioTracks = idx.audioTracks.mapIndexed { i, t ->
                        CompatAudioTrack(i, t.language, t.name, t.codecId)
                    }
                    if (selectedAudioIdx !in audioTracks.indices) selectedAudioIdx = 0
                    subtitleTracks = idx.subtitleTracks.mapIndexed { i, t ->
                        CompatSubtitleTrack(i, t.language, t.name, t.codecId)
                    }
                    if (!subtitleSelectionInit) {
                        selectedSubtitleIdx = SubtitleSelection.defaultIndex(idx.subtitleTracks)
                        subtitleSelectionInit = true
                    }
                    if (selectedSubtitleIdx >= subtitleTracks.size) selectedSubtitleIdx = -1
                    Log.i(
                        TAG,
                        "index parsed duration=${idx.durationMs} kfs=${idx.keyframes.size} took=${parseMs}ms " +
                            "audio=" + audioTracks.joinToString { "${it.index}:${it.language}/${it.codec}" } +
                            " subtitle=" + subtitleTracks.joinToString { "${it.index}:${it.language}/${it.codec}" } +
                            " subSel=$selectedSubtitleIdx",
                    )
                    overlay.setCues(cues)
                    val desired = pendingSeekMs ?: pendingStartMs
                    pendingSeekMs = null
                    val kf = idx.keyframeAtOrBefore(desired) ?: idx.keyframes.first()
                    cachedPositionMs = kf.timeMs
                    if (surfaceReady) beginSession(myGen, kf) else {
                        pendingKf = kf
                        pendingKfGen = myGen
                    }
                }
                if (!posted && pendingOpenSource.compareAndSet(src, null)) {
                    runCatching { src.close() }
                }
            } catch (t: Throwable) {
                if (myGen == generation && !released) {
                    val reason = "${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "index/start failed: $reason")
                    ui.post {
                        if (myGen == generation && !released) {
                            val fb = onFallback
                            if (fb != null) fb(reason) else onError?.invoke("内置解码器播放失败")
                        }
                    }
                }
            }
        }
    }

    override fun setSubtitles(subtitles: List<SubtitleSpec>) {
        if (released) return
        val myGen = generation
        subtitleAsync.loadAsync(subtitles) { cues, _ ->
            if (released || myGen != generation) return@loadAsync
            overlay.setCues(cues)
            overlay.updatePosition((cachedPositionMs - sessionVideoDelayMs).coerceAtLeast(0))
            Log.i(TAG, "subtitles updated cues=${cues.size}")
        }
    }

    override fun selectAudioTrack(index: Int) {
        if (released) return
        if (index < 0 || (audioTracks.isNotEmpty() && index >= audioTracks.size)) return
        if (index == selectedAudioIdx) return
        selectedAudioIdx = index
        Log.i(TAG, "select audio track $index/${audioTracks.size} -> rebuild session")
        val mkv = this.index ?: return
        val target = cachedPositionMs.coerceAtLeast(0)
        val kf = mkv.keyframeNearest(target)
        if (kf != null) restartAt(kf)
    }

    override fun selectSubtitleTrack(index: Int) {
        if (released) return
        if (index < -1 || index >= subtitleTracks.size) return
        if (index == selectedSubtitleIdx) return
        selectedSubtitleIdx = index
        subtitleSelectionInit = true
        Log.i(TAG, "select subtitle track $index/${subtitleTracks.size} -> rebuild session")
        val mkv = this.index ?: return
        val target = cachedPositionMs.coerceAtLeast(0)
        val kf = mkv.keyframeNearest(target)
        if (kf != null) restartAt(kf)
    }

    override fun pause() {
        if (released) return
        paused = true
        ui.removeCallbacks(paceClockTask)
        updatePositionFromMp()
        runCatching { currentMp?.pause() }
        Log.i(TAG, "pause at ${cachedPositionMs}")
    }

    override fun resume() {
        if (released) return
        paused = false
        runCatching { currentMp?.start() }
        if (sessionPaceMode && sessionPrepared) {
            val now = android.os.SystemClock.elapsedRealtime()
            val cur = paceClock
            val resumedPos = cur.lastRawPosMs.coerceAtLeast(0L)
            paceClock = PaceClock(resumedPos, now, resumedPos, now)
            ui.removeCallbacks(paceClockTask)
            ui.post(paceClockTask)
        }
        Log.i(TAG, "resume at ${cachedPositionMs}")
    }

    override fun seekTo(ms: Long) {
        if (released) return
        val dur = cachedDurationMs
        var target = ms.coerceAtLeast(0)
        if (dur > 0) target = target.coerceAtMost((dur - 500).coerceAtLeast(0))
        paused = false
        cachedPositionMs = target
        val idx = index
        if (idx == null) {
            pendingSeekMs = target
            pendingStartMs = target
            Log.i(TAG, "seek while parsing -> pending $target")
            return
        }
        val kf = idx.keyframeNearest(target)
        if (kf == null) {
            onError?.invoke("内置解码器播放失败")
            return
        }
        Log.i(TAG, "seek target=$target -> keyframe=${kf.timeMs} cluster=${kf.clusterOffset}")
        restartAt(kf)
    }

    override fun stop() {
        if (released) return
        generation++
        val old = detachSession()
        val oldSrc = source
        source = null
        val orphanSrc = pendingOpenSource.getAndSet(null)
        index = null
        pendingKf = null
        subtitleAsync.cancelPending()
        overlay.setCues(emptyList())
        cachedPositionMs = 0
        cachedDurationMs = -1
        submitSerial {
            teardownOld(old)
            runCatching { oldSrc?.close() }
            runCatching { orphanSrc?.close() }
        }
    }

    override fun positionMs(): Long {
        val mp = currentMp
        if (mp != null) {
            val raw = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
            if (raw >= 0) cachedPositionMs = sessionBaseMs + raw
        }
        return cachedPositionMs
    }

    override fun durationMs(): Long = cachedDurationMs

    override fun release() {
        if (released) return
        released = true
        generation++
        subtitleAsync.release()
        val old = detachSession()
        val oldSrc = source
        source = null
        index = null
        ui.removeCallbacksAndMessages(null)
        val orphanSrc = pendingOpenSource.getAndSet(null)
        submitSerial {
            teardownOld(old)
            runCatching { oldSrc?.close() }
            runCatching { orphanSrc?.close() }
        }
        runCatching { surfaceView.holder.removeCallback(surfaceCallback) }
        runCatching { subtitleView.holder.removeCallback(subtitleSurfaceCallback) }
        runCatching { root.removeView(surfaceView) }
        runCatching { root.removeView(subtitleView) }
        runCatching { root.removeView(overlay) }
        Log.i(TAG, "released")
    }

    // ------------------------------------------------------------ 会话

    private fun restartAt(kf: Keyframe) {
        val myGen = ++generation
        pendingKf = null
        val old = detachSession()
        submitSerial {
            teardownOld(old)
            ui.post {
                if (myGen != generation || released) return@post
                cachedPositionMs = kf.timeMs
                if (surfaceReady) beginSession(myGen, kf) else {
                    pendingKf = kf
                    pendingKfGen = myGen
                }
            }
        }
    }

    private fun beginSession(gen: Int, kf: Keyframe) {
        if (gen != generation || released) return
        val idx = index ?: return
        val src = source ?: return
        val holder = surfaceHolder ?: return
        val seq = ++sessionSeq
        sessionBaseMs = kf.timeMs
        sessionSliceDurMs = (idx.durationMs - kf.timeMs).coerceAtLeast(0)
        sessionPrepared = false
        endedReported = false
        readyReported = false
        pendingKf = null
        val videoDelayMs = bluetoothAudioDelayMs()
        sessionVideoDelayMs = videoDelayMs
        paceClock = PaceClock(0L, 0L, 0L, 0L)
        val subtitleOrdinal = selectedSubtitleIdx.coerceIn(-1, idx.subtitleTracks.size - 1)
        val subtitleTrackNum = if (subtitleOrdinal >= 0) idx.subtitleTracks[subtitleOrdinal].number else -1L
        val header = idx.sliceHeader(selectedAudioIdx, subtitleOrdinal)

        val pack = CodecPackSession.load(appContext)
        val audioCodec = idx.audioTracks.getOrNull(selectedAudioIdx)?.codecId.orEmpty()
        val direct = pack == null && isSystemDecodableAudio(audioCodec)
        if (pack == null && !direct) {
            val errRes = when (CodecPackSession.lastLoadError) {
                CodecPackSession.LoadError.UNTRUSTED_FIRST_USE -> R.string.player_codec_pack_untrusted
                CodecPackSession.LoadError.TRUSTED_MISMATCH -> R.string.player_codec_pack_mismatch
                else -> R.string.player_codec_pack_missing
            }
            Log.w(TAG, "no usable codec pack (reason=${CodecPackSession.lastLoadError}) for audio codec=$audioCodec")
            onError?.invoke(appContext.getString(errRes))
            return
        }
        // 4K HEVC 走桥输出节流：把视频时间戳额外后移 (LEAD − DECODE_LAT)，使节流放行时刻
        // 恰好落在应有显示时刻（蓝牙延迟仍由 videoDelayMs 决定）；其余格式保持原时间戳。
        val paceMode = !direct && idx.isUhdHevc
        sessionPaceMode = paceMode
        val sliceShiftMs = if (paceMode) {
            videoDelayMs + PACE_LEAD_MS - PACE_DECODE_LATENCY_MS
        } else {
            videoDelayMs
        }
        Log.i(
            TAG,
            "session=$seq begin kf=${kf.timeMs} sliceDur=$sessionSliceDurMs delay=$videoDelayMs " +
                "paceMode=$paceMode shift=$sliceShiftMs audio=$selectedAudioIdx sub=$subtitleOrdinal " +
                "video=${idx.videoCodecId} ${idx.videoWidth}x${idx.videoHeight} direct=$direct",
        )

        val mp = MediaPlayer()
        try {
            mp.setDisplay(holder)
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
        } catch (t: Throwable) {
            runCatching { mp.release() }
            onError?.invoke("内置解码器启动失败")
            return
        }

        if (direct) {
            var slice: SliceServer? = null
            try {
                val s = SliceServer(
                    src, header, kf.clusterOffset, idx.videoTrackNumber, videoDelayMs,
                    subtitleTrackNumber = subtitleTrackNum, subtitleDelayMs = videoDelayMs,
                )
                slice = s
                s.start()
                mp.setDataSource(s.url)
            } catch (t: Throwable) {
                Log.e(TAG, "direct slice start failed: ${t.javaClass.simpleName}: ${t.message}")
                runCatching { slice?.stop() }
                runCatching { mp.release() }
                onError?.invoke("内置解码器启动失败")
                return
            }
            currentMp = mp
            currentSlice = slice
            Log.i(TAG, "session=$seq mode=direct url=${slice?.url}")
        } else {
            val packageSession = pack!!
            val useTokenAuth = packageSession.supportsTokenAuth
            val bridgeToken = if (useTokenAuth) newLoopbackToken() else null
            if (!useTokenAuth) {
                Log.w(TAG, "session=$seq codec pack lacks transcodeWithToken; using legacy loopback mode")
            }
            val tcpInput = SliceTcpInput(
                src, header, kf.clusterOffset, idx.videoTrackNumber, sliceShiftMs,
                subtitleTrack = subtitleTrackNum, subtitleDelayMs = videoDelayMs,
                authToken = bridgeToken,
            )
            var outTcp: ServerSocket? = null
            var pipeOut: PipedOutputStream? = null
            var pipeIn: PipedInputStream? = null
            var pipeServer: OutputPipeServer? = null
            try {
                tcpInput.start()
                val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
                outTcp = ss
                val po = PipedOutputStream()
                pipeOut = po
                val pi = PipedInputStream(po, 256 * 1024)
                pipeIn = pi
                val ps = OutputPipeServer(pi)
                pipeServer = ps
                ps.start()
                mp.setDataSource(ps.url)
            } catch (t: Throwable) {
                Log.e(TAG, "bridge pipeline start failed: ${t.javaClass.simpleName}: ${t.message}")
                runCatching { mp.release() }
                runCatching { packageSession.stop() }
                runCatching { tcpInput.stop() }
                runCatching { outTcp?.close() }
                runCatching { pipeOut?.close() }
                runCatching { pipeIn?.close() }
                runCatching { pipeServer?.stop() }
                onError?.invoke("内置解码器启动失败")
                return
            }
            val outTcpLocal = outTcp!!
            val pipeOutLocal = pipeOut!!
            val pipeServerLocal = pipeServer!!
            val outTcpThread = Thread({
                try {
                    val c = acceptWithToken(outTcpLocal, bridgeToken) { gen != generation || released }
                        ?: return@Thread
                    synchronized(this@StreamCompatPlayer) {
                        if (gen == generation && !released) currentOutTcpClient = c else {
                            runCatching { c.close() }
                            return@Thread
                        }
                    }
                    c.tcpNoDelay = true
                    val ins = c.getInputStream()
                    if (sessionPaceMode) {
                        val pacer = MkvOutputPacer(
                            posMs = { rawPosNow() },
                            leadMs = PACE_LEAD_MS.toLong(),
                            startupThresholdMs = (sliceShiftMs + PACE_STARTUP_VIDEO_MS).toLong(),
                            shouldStop = { gen != generation || released },
                            debugStats = if ((appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                                { msg -> Log.i(TAG, "pace[$seq] $msg") }
                            } else null,
                        )
                        pacer.forward(ins, pipeOutLocal)
                    } else {
                        val buf = ByteArray(64 * 1024)
                        while (gen == generation && !released) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            pipeOutLocal.write(buf, 0, n)
                            pipeOutLocal.flush()
                        }
                    }
                    Log.i(TAG, "bridge output EOF")
                } catch (t: Throwable) {
                    if (gen == generation && !released) Log.i(TAG, "bridge out end: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    runCatching { pipeOutLocal.close() }
                }
            }, "BridgeOutPipe").apply {
                isDaemon = true
                start()
            }
            val bridgeThread = Thread({
                // 避免 stop()/release() 已先触发但线程刚调度起来时仍误入 native transcode() 阻塞 connect_loopback
                if (gen != generation || released) return@Thread
                val ret = try {
                    if (bridgeToken != null) {
                        packageSession.transcodeWithToken(tcpInput.port, outTcpLocal.localPort, bridgeToken)
                    } else {
                        packageSession.transcode(tcpInput.port, outTcpLocal.localPort)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "bridge transcode threw: ${t.javaClass.simpleName}: ${t.message}")
                    -999
                }
                Log.i(TAG, "bridge exit ret=$ret session=$seq")
                if (ret != 0 && gen == generation && !released) {
                    ui.post { if (gen == generation && !released) onError?.invoke("内置解码器播放失败") }
                }
            }, "CodecBridge").apply {
                isDaemon = true
                start()
            }
            currentMp = mp
            currentTcpInput = tcpInput
            currentOutTcp = outTcpLocal
            currentOutTcpThread = outTcpThread
            currentPack = packageSession
            currentBridgeThread = bridgeThread
            currentPipeOut = pipeOutLocal
            currentPipeIn = pipeIn
            currentPipeServer = pipeServerLocal
            Log.i(TAG, "session=$seq mode=bridge in=${tcpInput.port} out=${outTcpLocal.localPort} http=${pipeServerLocal.port} tokenAuth=${bridgeToken != null}")
        }

        // 内嵌字幕：系统 HiVideoPlayer 同款顺序——setDataSource/setDisplay 之后、prepareAsync 之前
        // 指定字幕 Surface 并切到独立字幕层模式（mode=1）；字幕轨选择/关闭已体现在分片头 Tracks。
        if (subtitleOrdinal >= 0) {
            val subSurface = subtitleSurface
            if (subSurface != null) {
                val okSurface = HiPlayerInvoke.setSubtitleSurface(mp, subSurface)
                val okMode = HiPlayerInvoke.setSubtitleMode(mp, 1)
                Log.i(TAG, "session=$seq subtitle surface ok=$okSurface mode=$okMode track=$subtitleOrdinal")
            } else {
                Log.w(TAG, "session=$seq subtitle track=$subtitleOrdinal selected but surface not ready; skipped")
            }
        }

        mp.setOnPreparedListener { player ->
            if (gen != generation || currentMp !== player) return@setOnPreparedListener
            val tracks = runCatching { player.trackInfo.orEmpty() }.getOrElse { t ->
                Log.w(TAG, "trackInfo failed: ${t.javaClass.simpleName}: ${t.message}")
                emptyArray()
            }
            val hasAudio = tracks.any { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }
            Log.i(TAG, "prepared session=$seq tracks=" + tracks.withIndex().joinToString { (i, t) -> "$i:${t.trackType}" })
            if (!hasAudio) {
                Log.e(TAG, "prepared without audio track")
                onError?.invoke("内置解码器播放失败")
                return@setOnPreparedListener
            }
            sessionPrepared = true
            // HiPlayer 音画同步：AUD 时钟 + 同步起始区域覆盖视频时间戳后移量（蓝牙补偿 / 节流模式）
            HiPlayerInvoke.applyAvSync(player, if (sessionPaceMode) shiftForPace(sessionVideoDelayMs) else sessionVideoDelayMs)
            if (!paused) runCatching { player.start() }
            if (sessionPaceMode && !paused) {
                val now = android.os.SystemClock.elapsedRealtime()
                paceClock = PaceClock(0L, now, 0L, now)
                ui.removeCallbacks(paceClockTask)
                ui.postDelayed(paceClockTask, PACE_CLOCK_INTERVAL_MS)
            }
            Log.i(TAG, "hiplayer start base=$sessionBaseMs sliceDur=$sessionSliceDurMs")
            if (!readyReported) {
                readyReported = true
                onReady?.invoke()
            }
        }
        mp.setOnCompletionListener { if (gen == generation) handleEnded() }
        mp.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "hiplayer error what=$what extra=$extra")
            if (gen == generation) onError?.invoke("内置解码器播放失败")
            true
        }
        mp.setOnInfoListener { _, what, extra ->
            if (what == 701 || what == 702 || what == 703 || what == 1003) {
                Log.i(TAG, "hiplayer info what=$what extra=$extra")
            }
            true
        }
        try {
            mp.prepareAsync()
        } catch (t: Throwable) {
            Log.e(TAG, "prepareAsync failed: ${t.javaClass.simpleName}: ${t.message}")
            val failed = detachSession()
            if (failed != null) {
                submitSerial { teardownOld(failed) }
            } else {
                runCatching { mp.release() }
            }
            if (gen == generation) onError?.invoke("内置解码器启动失败")
            return
        }
        Log.i(TAG, "hiplayer prepare session=$seq")
        ui.removeCallbacks(pollTask)
        ui.postDelayed(pollTask, 250)
    }

    private fun handleEnded() {
        if (endedReported) return
        endedReported = true
        val dur = cachedDurationMs
        if (dur > 0) cachedPositionMs = dur
        Log.i(TAG, "ended at ${cachedPositionMs}")
        onEnded?.invoke()
    }

    private fun updatePositionFromMp() {
        val mp = currentMp ?: return
        val raw = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
        if (raw >= 0) {
            cachedPositionMs = sessionBaseMs + raw
            updatePaceClock(raw)
        }
    }

    /** 仅主线程调用：将硬件 MediaPlayer.currentPosition 采样柔和锁相到连续平滑时钟。 */
    private fun updatePaceClock(raw: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = paceClock
        if (raw <= 0L) {
            paceClock = PaceClock(0L, now, 0L, now)
            return
        }
        if (prev.lastRawPosMs <= 0L || prev.anchorWallMs <= 0L) {
            paceClock = PaceClock(raw, now, raw, now)
            return
        }
        if (raw == prev.lastRawPosMs) {
            // 硬件阶梯尚未推进，保持平滑锚点不变（由 estimate() 自动在 >350ms 后冻结）
            return
        }
        val est = prev.estimate(now, running = !paused && sessionPrepared)
        val err = raw - est
        val nextAnchor = if (kotlin.math.abs(err) > PACE_SNAP_ERR_MS) {
            raw
        } else {
            est + err / 4L
        }
        paceClock = PaceClock(nextAnchor.coerceAtLeast(0L), now, raw, now)
    }

    /**
     * 节流器用：读取主线程 [paceClockTask] 发布的平滑锁相时钟（绝不跨线程调用 MediaPlayer.currentPosition），
     * 消除 HiPlayer 自身 ~140ms 粗粒度位置阶梯导致的 4K HEVC 扎堆放行与停顿。
     */
    private fun rawPosNow(): Long =
        paceClock.estimate(android.os.SystemClock.elapsedRealtime(), running = !paused && sessionPrepared)

    private fun shiftForPace(desiredDelayMs: Int): Int = desiredDelayMs + PACE_LEAD_MS - PACE_DECODE_LATENCY_MS

    /** 4K HEVC 节流专属主线程时钟采样（仅在 paceMode && prepared && !paused 运行）。 */
    private val paceClockTask = object : Runnable {
        override fun run() {
            val mp = currentMp ?: return
            if (released || paused || !sessionPrepared || !sessionPaceMode) return
            val raw = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
            if (raw >= 0) {
                updatePaceClock(raw)
            }
            ui.postDelayed(this, PACE_CLOCK_INTERVAL_MS)
        }
    }

    private val pollTask = object : Runnable {
        override fun run() {
            val mp = currentMp ?: return
            if (released) return
            val raw = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
            if (raw >= 0) {
                val abs = sessionBaseMs + raw
                cachedPositionMs = abs
                updatePaceClock(raw)
                overlay.updatePosition((abs - sessionVideoDelayMs).coerceAtLeast(0))
                if (sessionPrepared && !endedReported && sessionSliceDurMs > 0 &&
                    raw >= sessionSliceDurMs - 1000
                ) {
                    Log.i(TAG, "near end raw=$raw sliceDur=$sessionSliceDurMs -> ended")
                    handleEnded()
                }
            }
            ui.postDelayed(this, 250)
        }
    }

    private fun detachSession(): OldSession? {
        ui.removeCallbacks(pollTask)
        ui.removeCallbacks(paceClockTask)
        paceClock = PaceClock(0L, 0L, 0L, 0L)
        val mp = currentMp
        val slice = currentSlice
        val pipeServer = currentPipeServer
        val pipeIn = currentPipeIn
        val pipeOut = currentPipeOut
        val tcpInput = currentTcpInput
        val outTcp = currentOutTcp
        val outTcpClient = synchronized(this@StreamCompatPlayer) {
            val c = currentOutTcpClient
            currentOutTcpClient = null
            c
        }
        val outTcpThread = currentOutTcpThread
        val pack = currentPack
        val bridgeThread = currentBridgeThread
        currentMp = null
        currentSlice = null
        currentPipeServer = null
        currentPipeIn = null
        currentPipeOut = null
        currentTcpInput = null
        currentOutTcp = null
        currentOutTcpThread = null
        currentPack = null
        currentBridgeThread = null
        sessionPrepared = false
        if (mp == null && slice == null && pipeServer == null && tcpInput == null) return null
        return OldSession(mp, slice, pipeServer, pipeIn, pipeOut, tcpInput, outTcp, outTcpClient, outTcpThread, pack, bridgeThread)
    }

    private fun teardownOld(old: OldSession?) {
        if (old == null) return
        Log.i(TAG, "teardown begin")
        runCatching { old.pack?.stop() }
        runCatching { old.tcpInput?.stop() }
        runCatching { old.outTcpClient?.close() }
        runCatching { old.outTcp?.close() }
        runCatching { old.pipeOut?.close() }
        runCatching { old.pipeIn?.close() }
        runCatching { old.pipeServer?.stop() }
        runCatching { old.slice?.stop() }
        if (old.bridgeThread != null && old.bridgeThread !== Thread.currentThread()) {
            runCatching { old.bridgeThread.join(1500) }
        }
        runCatching { old.outTcpThread?.interrupt() }
        if (old.mp != null) {
            runCatching { old.mp.reset() }
            runCatching { old.mp.release() }
        }
        Log.i(TAG, "teardown done")
    }

    /**
     * 蓝牙 A2DP 延迟补偿：音频经蓝牙音箱本身有数百 ms~1s 延迟，HiPlayer 不补偿时表现为
     * 「画面快、声音慢」。检测到 A2DP 输出设备时把视频时间戳整体后移固定值。
     */
    private fun bluetoothAudioDelayMs(): Int {
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0
            val a2dp = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            if (a2dp) BT_AUDIO_DELAY_MS else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun isSystemDecodableAudio(codecId: String): Boolean = codecId in SYSTEM_AUDIO_CODECS

    // ------------------------------------------------------------ 桥接管道辅助类

    /** 主应用 → 解码桥：本机回环 TCP 发送 Matroska 分片（含 BT 视频延迟补偿与 B-05 token 鉴权）。 */
    private inner class SliceTcpInput(
        private val source: StreamSource,
        private val header: ByteArray,
        private val clusterOffset: Long,
        private val videoTrack: Long,
        private val delayMs: Int,
        private val subtitleTrack: Long = -1L,
        private val subtitleDelayMs: Int = 0,
        private val authToken: String? = null,
    ) {
        private var serverSocket: ServerSocket? = null
        @Volatile
        private var stopped = false
        @Volatile
        private var client: Socket? = null
        @Volatile
        private var activeStream: ResumableStream? = null

        val port: Int get() = serverSocket?.localPort ?: 0

        fun start() {
            val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            Thread({
                try {
                    val c = acceptWithToken(ss, authToken) { stopped } ?: return@Thread
                    client = c
                    c.tcpNoDelay = true
                    c.getOutputStream().use { outs ->
                        outs.write(header)
                        outs.flush()
                        ResumableStream(source, clusterOffset, shouldStop = { stopped }).use { raw ->
                            activeStream = raw
                            if (stopped) return@use
                            if ((delayMs != 0 && videoTrack > 0) ||
                                (subtitleDelayMs != 0 && subtitleTrack > 0)
                            ) {
                                MkvTimeShifter.copy(raw, outs, videoTrack, delayMs, subtitleTrack, subtitleDelayMs) { stopped }
                            } else {
                                val buf = ByteArray(64 * 1024)
                                while (!stopped) {
                                    val n = raw.read(buf)
                                    if (n < 0) break
                                    outs.write(buf, 0, n)
                                    outs.flush()
                                }
                            }
                        }
                    }
                    Log.i(TAG, "slice tcp stream done cluster=$clusterOffset delay=$delayMs")
                } catch (t: Throwable) {
                    if (!stopped) Log.i(TAG, "slice tcp end: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    activeStream = null
                    runCatching { client?.close() }
                }
            }, "SliceTcpInput").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            stopped = true
            runCatching { activeStream?.close() }
            runCatching { client?.close() }
            runCatching { serverSocket?.close() }
        }
    }

    /**
     * HiPlayer 本机 HTTP 出口：把桥输出的管道字节流送给 MediaPlayer。
     *
     * B-05：每实例生成 128-bit 随机 token，仅放行 `/<token>/out.mkv`；未授权请求返回 403
     * 且仅关闭该未授权连接，不干扰活跃播放流。
     *
     * 关键点（真机实测）：HiPlayer 的 FFmpeg 在 open_input 解析完 Matroska 头后会对
     * 0 偏移再 seek 一次（HTTP 请求带 `Range: bytes=0-`），表现为立即重开第二条连接。
     * 若出口把管道当一次性流消费，重连会丢掉已发出的 MKV 头/首段数据（高码率片源偶发
     * 被 512KB 缓冲吞下而侥幸成功，低码率测试片必现卡在 preroll）。
     * 因此这里把桥输出同时缓存一份前缀（启动阶段 <=12MB，之后退化为最近 8MB 滑窗）：
     * 任意新连接在窗口仍覆盖 0 偏移时从 0 重放并继续跟随直播流；超过窗口后退化为只发直播位。
     */
    private class OutputPipeServer(private val input: InputStream) {
        private class Chunk(var start: Long, val data: ByteArray, var length: Int)

        private val lock = Object()
        private val token: String = newLoopbackToken()
        private val expectedPathBytes: ByteArray = "/$token/out.mkv".toByteArray(Charsets.US_ASCII)
        private val chunks = ArrayDeque<Chunk>()
        private val freeChunks = ArrayDeque<Chunk>()
        private var windowStart = 0L
        private var produced = 0L
        private var eof = false
        private var serverSocket: ServerSocket? = null

        @Volatile
        private var stopped = false

        @Volatile
        private var client: Socket? = null
        private var connSeq = 0

        val port: Int get() = serverSocket?.localPort ?: 0
        val url: String get() = "http://127.0.0.1:$port/$token/out.mkv"

        fun start() {
            val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            Thread({ feed() }, "OutputPipeFeed").apply {
                isDaemon = true
                start()
            }
            Thread({
                while (!stopped) {
                    val c = try { ss.accept() } catch (_: Throwable) { break }
                    c.tcpNoDelay = true
                    Thread({ serve(c) }, "OutputPipeConn").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, "OutputPipeAccept").apply {
                isDaemon = true
                start()
            }
        }

        /** 持续从管道读取并写入可重放缓存（复用定长 32KB 块池消除 LOS GC 抖动）；无客户端消费时由 [MAX_BUFFERED] 反压。 */
        private fun feed() {
            try {
                while (!stopped) {
                    val chunk = synchronized(lock) {
                        while (!stopped && produced - windowStart >= MAX_BUFFERED) lock.wait(200)
                        if (stopped) return
                        if (freeChunks.isNotEmpty()) freeChunks.removeFirst()
                        else Chunk(0L, ByteArray(CHUNK_BYTES), 0)
                    }
                    val n = input.read(chunk.data, 0, chunk.data.size)
                    if (n < 0) {
                        synchronized(lock) {
                            if (freeChunks.size < MAX_FREE_CHUNKS) freeChunks.addLast(chunk)
                        }
                        break
                    }
                    if (n == 0) {
                        synchronized(lock) {
                            if (freeChunks.size < MAX_FREE_CHUNKS) freeChunks.addLast(chunk)
                        }
                        continue
                    }
                    synchronized(lock) {
                        if (!stopped) appendLocked(chunk, n)
                    }
                }
            } catch (t: Throwable) {
                if (!stopped) Log.i(TAG, "pipe feed end: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                synchronized(lock) {
                    eof = true
                    lock.notifyAll()
                }
            }
        }

        private fun serve(c: Socket) {
            var served = 0L
            var authorized = false
            var connNo = 0
            try {
                c.soTimeout = HEADER_READ_TIMEOUT_MS
                val ins = c.getInputStream()
                val req = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b < 0) break
                    req.append(b.toChar())
                    if (req.endsWith("\r\n\r\n")) break
                    if (req.length > 8192) break
                }
                val firstLine = req.lineSequence().firstOrNull().orEmpty().trimEnd('\r')
                val parts = firstLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val reqPath = parts.getOrNull(1).orEmpty().substringBefore('?')
                val validMethod = method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)
                val validPath = MessageDigest.isEqual(reqPath.toByteArray(Charsets.US_ASCII), expectedPathBytes)
                val outs: OutputStream = c.getOutputStream()
                if (!validMethod || !validPath) {
                    outs.write(FORBIDDEN_RESPONSE)
                    outs.flush()
                    return
                }
                authorized = true
                runCatching { c.soTimeout = 0 }
                val isHead = method.equals("HEAD", ignoreCase = true)
                outs.write(
                    ("HTTP/1.0 200 OK\r\n" +
                        "Content-Type: application/octet-stream\r\n" +
                        "Accept-Ranges: none\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                outs.flush()
                if (isHead) return
                // 仅在鉴权通过后替换并关闭旧连接
                val old = synchronized(lock) {
                    connNo = ++connSeq
                    val prev = client
                    client = c
                    prev
                }
                runCatching { old?.close() }
                // 窗口仍覆盖 0 偏移（启动重连）则从头重放；否则从当前直播位开始
                var readPos = synchronized(lock) { if (windowStart == 0L) 0L else produced }
                val buf = ByteArray(64 * 1024)
                while (!stopped) {
                    var len = 0
                    var skipped = false
                    synchronized(lock) {
                        while (!stopped && !eof && produced <= readPos) {
                            lock.wait(200)
                        }
                        if (stopped) return
                        if (produced <= readPos) {
                            len = -1 // EOF
                        } else {
                            if (readPos < windowStart) {
                                // 极端情况：缓存窗口已滑过 readPos，跳到窗口起点
                                readPos = windowStart
                                skipped = true
                            }
                            if (!skipped) len = copyFromCacheLocked(readPos, buf)
                        }
                    }
                    if (skipped) continue
                    if (len < 0) {
                        Log.i(TAG, "pipe EOF conn#$connNo total=${served / 1024}KB")
                        break
                    }
                    if (len == 0) continue
                    outs.write(buf, 0, len)
                    outs.flush()
                    served += len
                    readPos += len
                }
            } catch (t: Throwable) {
                if (!stopped && authorized && served > 0) {
                    Log.i(TAG, "pipe conn#$connNo end served=${served / 1024}KB: ${t.javaClass.simpleName}: ${t.message}")
                }
            } finally {
                if (authorized) {
                    synchronized(lock) {
                        if (client === c) client = null
                    }
                }
                runCatching { c.close() }
            }
        }

        /** 调用方须持有 [lock]：追加一段桥输出；超过启动重放期后只保留最近 [LIVE_WINDOW] 字节，淘汰块归还复用池。 */
        private fun appendLocked(chunk: Chunk, length: Int) {
            chunk.start = produced
            chunk.length = length
            chunks.addLast(chunk)
            produced += length
            if (produced >= REPLAY_LIMIT) {
                val keepFrom = produced - LIVE_WINDOW
                while (chunks.isNotEmpty() && chunks.first().start + chunks.first().length <= keepFrom) {
                    val recycled = chunks.removeFirst()
                    if (freeChunks.size < MAX_FREE_CHUNKS) freeChunks.addLast(recycled)
                }
                windowStart = if (chunks.isEmpty()) produced else chunks.first().start
            }
            lock.notifyAll()
        }

        /** 调用方须持有 [lock]：把从 [from] 起可用的缓存字节拷入 [dst]（至多 dst.size 字节）。 */
        private fun copyFromCacheLocked(from: Long, dst: ByteArray): Int {
            var len = 0
            var idx = 0
            while (idx < chunks.size && len < dst.size) {
                val ch = chunks[idx]
                idx++
                val chEnd = ch.start + ch.length
                if (chEnd <= from) continue
                val off = (from - ch.start).toInt().coerceAtLeast(0)
                val take = minOf(ch.length - off, dst.size - len)
                if (take > 0) {
                    System.arraycopy(ch.data, off, dst, len, take)
                    len += take
                }
            }
            return len
        }

        fun stop() {
            stopped = true
            runCatching { input.close() }
            val c = synchronized(lock) {
                val prev = client
                client = null
                lock.notifyAll()
                prev
            }
            runCatching { c?.close() }
            runCatching { serverSocket?.close() }
        }

        private companion object {
            const val CHUNK_BYTES = 32 * 1024
            const val MAX_FREE_CHUNKS = 512
            const val REPLAY_LIMIT = 12L * 1024 * 1024
            const val LIVE_WINDOW = 8L * 1024 * 1024
            const val MAX_BUFFERED = 16L * 1024 * 1024
            const val HEADER_READ_TIMEOUT_MS = 5000
            val FORBIDDEN_RESPONSE = (
                "HTTP/1.1 403 Forbidden\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
        }
    }

    private companion object {
        const val TAG = "StreamCompatPlayer"
        const val BT_AUDIO_DELAY_MS = 1000
        const val TOKEN_AUTH_READ_TIMEOUT_MS = 2000

        /** 4K HEVC 节流：音频缓冲提前量（ms）。 */
        const val PACE_LEAD_MS = 1500

        /** 4K HEVC 节流：视频到达→显示的解码/传输延迟估计（ms，实测标定）。 */
        const val PACE_DECODE_LATENCY_MS = 640

        /** 4K HEVC 节流：首帧链路建立前额外放行的视频内容时长（ms）。 */
        const val PACE_STARTUP_VIDEO_MS = 300

        /** 4K HEVC 节流：主线程位置采样周期（ms）、硬对齐阈值（ms）及卡顿防失控上限（ms）。 */
        const val PACE_CLOCK_INTERVAL_MS = 50L
        const val PACE_SNAP_ERR_MS = 400L
        const val PACE_STALL_FREEZE_MS = 350L

        val SYSTEM_AUDIO_CODECS = setOf("A_AAC", "A_MPEG/L3", "A_MPEG/L2")

        fun newLoopbackToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val hex = CharArray(32)
            val chars = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hex[i * 2] = chars[v ushr 4]
                hex[i * 2 + 1] = chars[v and 0x0F]
            }
            return String(hex)
        }

        /**
         * 接收回环 TCP 连接并在 [authToken] != null 时常量时间校验 `<token>\n`；
         * 校验失败/超时仅关闭该未授权连接并继续 accept，直至有效连接到达或会话停止。
         */
        fun acceptWithToken(
            ss: ServerSocket,
            authToken: String?,
            shouldStop: () -> Boolean,
        ): Socket? {
            if (authToken == null) {
                return if (shouldStop()) null else ss.accept()
            }
            val expected = (authToken + "\n").toByteArray(Charsets.US_ASCII)
            while (!shouldStop()) {
                val c = ss.accept()
                try {
                    c.soTimeout = TOKEN_AUTH_READ_TIMEOUT_MS
                    val ins = c.getInputStream()
                    val got = ByteArray(expected.size)
                    var read = 0
                    while (read < expected.size) {
                        val n = ins.read(got, read, expected.size - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read == expected.size && MessageDigest.isEqual(got, expected)) {
                        runCatching { c.soTimeout = 0 }
                        return c
                    }
                    Log.w(TAG, "rejecting unauthorized loopback tcp client (read=$read)")
                } catch (_: Throwable) {
                    Log.w(TAG, "rejecting loopback tcp client after auth read failure")
                }
                runCatching { c.close() }
            }
            return null
        }

        /** 进程级共享串行拆卸执行器：确保旧实例 Bridge.stop()+MediaPlayer.release() 先于新实例启动硬解。 */
        private val sharedTeardownExecutor: ExecutorService =
            Executors.newSingleThreadExecutor { r -> Thread(r, "StreamCompat-teardown").apply { isDaemon = true } }
    }
}

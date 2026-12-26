package io.easebeam.app.spike

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.easebeam.app.CastBus
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.PlayerActivity
import io.easebeam.app.ReceiverService
import io.easebeam.app.lan.LanPlaybackWiring
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.ui.browse.M3BrowseActivity
import java.io.File

/**
 * 量化测试探针（**debug 变体专用**）：用 MediaProjection 以 ~60fps 抓屏，解码测试视频左上角
 * 12 位二进制帧号，结合播放器 currentPosition 自动测量：
 *  - 帧节奏：相邻内容帧切换间隔、丢帧/重复帧、最大停顿；
 *  - 音画同步：画面内容帧对应时间 vs 播放器媒体时钟（应等于蓝牙补偿偏移）。
 *
 * 测试片：host 生成 4K HEVC 10-bit 24fps、帧号编码在左上 12 块（黑白块，每帧变化）。
 * 用法：am start -n io.easebeam/.app.spike.PacingProbeActivity --es fileUri file:///data/local/tmp/testpacing10.mkv
 * 首次会弹 MediaProjection 授权框，需点「开始」。
 */
class PacingProbeActivity : Activity() {

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val ui = Handler(Looper.getMainLooper())

    private var fileUri = ""
    private var title = "PacingProbe"
    private var startMs = 0L
    private var probeMs = 25000L
    private var posOnly = false
    private val posPoll = object : Runnable {
        override fun run() {
            if (finished) return
            val port = CastBus.playerPort as? ExoPlayerPort
            val pos = port?.positionMs() ?: -1L
            Log.i(TAG, "POS ${SystemClock.elapsedRealtimeNanos()} $pos")
            ui.postDelayed(this, 50)
        }
    }

    @Volatile private var started = false
    @Volatile private var firstFrameWallNs = 0L
    @Volatile private var lastFrameIdx = -1
    @Volatile private var lastChangeWallNs = 0L
    @Volatile private var changes = 0
    @Volatile private var firstContentIdx = -1
    @Volatile private var lastContentIdx = -1

    // 记录每帧切换：内容帧号 / 帧间隔（相对上一次切换）
    private val intervals = ArrayList<Long>()
    private val offsets = ArrayList<Long>()

    private var finished = false
    private var diagCount = 0

    @Volatile private var saveOne = false
    @Volatile private var savedOne = false

    private val finishTask = object : Runnable {
        override fun run() {
            if (!started || finished) return
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - firstFrameWallNs >= probeMs * 1_000_000L) {
                finishProbe()
            } else {
                ui.postDelayed(this, 500)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileUri = intent.getStringExtra("fileUri").orEmpty()
        title = intent.getStringExtra("title") ?: "PacingProbe"
        startMs = intent.getLongExtra("startMs", 0L)
        probeMs = intent.getLongExtra("probeMs", 25000L)
        if (fileUri.isBlank()) { finish(); return }
        posOnly = intent.getBooleanExtra("posOnly", false)
        if (posOnly) {
            LanPlaybackWiring.ensure(applicationContext)
            startPlayback()
            ui.postDelayed(posPoll, 1000)
            ui.postDelayed({ finished = true; finish() }, probeMs)
            return
        }
        LanPlaybackWiring.ensure(applicationContext)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE || resultCode != RESULT_OK || data == null) {
            Log.e(TAG, "MediaProjection denied resultCode=$resultCode")
            finish(); return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data)
        projection = mp
        startCapture(mp)
        startPlayback()
    }

    private fun testScreenshot() {
        Thread({
            try {
                val sc = Class.forName("android.view.SurfaceControl")
                Log.i(TAG, "SC methods: " + sc.declaredMethods.filter { it.name.contains("screenshot", true) }.joinToString { it.toString() })
                val rect = android.graphics.Rect(0, 0, 1920, 1080)
                val m7 = sc.getMethod("screenshot", android.graphics.Rect::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                val t0 = SystemClock.elapsedRealtimeNanos()
                val bmp = try { m7.invoke(null, rect, 480, 270, 0, 0, false, 0) as? android.graphics.Bitmap } catch (t: Throwable) {
                    Log.w(TAG, "m7 invoke failed: ${t.javaClass.simpleName}: ${t.message} cause=${t.cause}")
                    null
                }
                val t1 = SystemClock.elapsedRealtimeNanos()
                Log.i(TAG, "testScreenshot7 ok=${bmp != null} size=${bmp?.width}x${bmp?.height} took=${(t1 - t0) / 1_000_000}ms")
                if (bmp != null) {
                    File(filesDir, "probe_cap.jpg").outputStream().use { os ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, os)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "testScreenshot failed: ${t.javaClass.simpleName}: ${t.message} cause=${t.cause}")
            }
        }, "SS-test").start()
    }

    private fun startCapture(mp: MediaProjection) {
        val ir = ImageReader.newInstance(CAP_W, CAP_H, PixelFormat.RGBA_8888, 3)
        reader = ir
        val t = HandlerThread("PacingProbe-capture").also { it.start() }
        bgThread = t
        val h = Handler(t.looper)
        bgHandler = h
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { Log.i(TAG, "projection stopped") }
        }, h)
        ir.setOnImageAvailableListener({ r -> onImage(r) }, h)
        vdisplay = mp.createVirtualDisplay(
            "PacingProbe",
            CAP_W, CAP_H, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, h,
        )
        Log.i(TAG, "capture started ${CAP_W}x${CAP_H}")
        ui.postDelayed({ saveOne = true }, 12000)
    }

    private fun startPlayback() {
        startService(Intent(this, ReceiverService::class.java))
        awaitSession(0)
    }

    private fun awaitSession(attempt: Int) {
        val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
        if (session != null) {
            Log.i(TAG, "session ready -> play $fileUri")
            session.setUri(fileUri, null, title, startPositionMs = startMs)
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_SOURCE, PlayerActivity.SOURCE_BROWSE)
                    .putExtra(M3BrowseActivity.EXTRA_PLAY_URI, fileUri)
                    .putExtra(M3BrowseActivity.EXTRA_PLAY_TITLE, title),
            )
            return
        }
        if (attempt > 60) { Log.e(TAG, "session not ready"); finish(); return }
        ui.postDelayed({ awaitSession(attempt + 1) }, 100)
    }

    private fun onImage(r: ImageReader) {
        val acquired: Image? = try { r.acquireLatestImage() } catch (_: Throwable) { null }
        val img: Image = acquired ?: return
        try {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            if (saveOne && !savedOne) {
                savedOne = true
                try {
                    val bmp = android.graphics.Bitmap.createBitmap(img.width, img.height, android.graphics.Bitmap.Config.ARGB_8888)
                    buf.rewind()
                    bmp.copyPixelsFromBuffer(buf)
                    File(filesDir, "probe_cap.jpg").outputStream().use { os ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, os)
                    }
                    Log.i(TAG, "saved probe_cap.jpg ${img.width}x${img.height}")
                } catch (t: Throwable) {
                    Log.w(TAG, "save cap failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            var value = 0
            val lums = IntArray(12)
            for (i in 0 until 12) {
                val x = SAMPLE_X[i]
                val y = SAMPLE_Y[i]
                val off = y * rowStride + x * pixelStride
                val lum = buf.get(off).toInt() and 0xFF
                lums[i] = lum
                if (lum > 128) value = value or (1 shl i)
            }
            if (diagCount < 20) {
                diagCount++
                Log.i(TAG, "diag $diagCount ${img.width}x${img.height} stride=$rowStride pstride=$pixelStride value=$value lums=${lums.toList()}")
            }
            if (value > MAX_FRAME_IDX) return
            if (!started) {
                started = true
                firstFrameWallNs = nowNs
                lastChangeWallNs = nowNs
                firstContentIdx = value
                lastContentIdx = value
                lastFrameIdx = value
                Log.i(TAG, "first frame content=$value")
                ui.postDelayed(finishTask, 1000)
                return
            }
            if (value == lastFrameIdx) return
            val prev = lastFrameIdx
            lastFrameIdx = value
            lastContentIdx = value
            changes++
            val dt = nowNs - lastChangeWallNs
            lastChangeWallNs = nowNs
            // 跳过首帧过渡（UI 切换/缓冲）之前的不稳定阶段由 host 侧过滤 content<=first
            val decodeError = (prev + 1) % FRAME_COUNT != value
            val port = CastBus.playerPort as? ExoPlayerPort
            val pos = port?.positionMs() ?: -1L
            val contentTimeMs = value * 1000L / FPS
            if (!decodeError) {
                intervals.add(dt)
                if (pos >= 0) offsets.add(pos - contentTimeMs)
            }
            Log.i(TAG, "F $value wallMs=${nowNs / 1_000_000L} dtMs=${dt / 1_000_000L} pos=$pos offMs=${if (pos >= 0) pos - contentTimeMs else -9999} jump=${if (decodeError) "1" else "0"}")
        } finally {
            img.close()
        }
    }

    private fun finishProbe() {
        if (finished) return
        finished = true
        ui.removeCallbacks(finishTask)
        val sorted = intervals.sorted()
        val n = sorted.size
        val avg = if (n > 0) sorted.sum() / n else 0
        val min = if (n > 0) sorted.first() else 0
        val max = if (n > 0) sorted.last() else 0
        val p95 = if (n > 0) sorted[(n * 95 / 100).coerceAtMost(n - 1)] else 0
        val expectedIntervalNs = 1_000_000_000L / FPS
        val late150 = sorted.count { it > expectedIntervalNs * 3 / 2 }
        val earlyHalf = sorted.count { it < expectedIntervalNs / 2 }
        val offAvg = if (offsets.isNotEmpty()) offsets.sum() / offsets.size else -9999
        val offMin = if (offsets.isNotEmpty()) offsets.minOrNull() ?: 0 else -9999
        val offMax = if (offsets.isNotEmpty()) offsets.maxOrNull() ?: 0 else -9999
        val skipped = changes + 1 - n
        val sb = StringBuilder()
        sb.append("SUMMARY changes=$changes frames=$firstContentIdx..$lastContentIdx skipped=$skipped\n")
        sb.append("intervalsMs avg=${avg / 1_000_000.0} min=${min / 1_000_000.0} p95=${p95 / 1_000_000.0} max=${max / 1_000_000.0} late150=${late150} earlyHalf=${earlyHalf}\n")
        sb.append("offsetMs avg=$offAvg min=$offMin max=$offMax samples=${offsets.size}\n")
        val text = sb.toString()
        Log.i(TAG, "===PACING_SUMMARY===\n$text===END_SUMMARY===")
        runCatching {
            File(filesDir, "pacing_result.txt").writeText(text)
        }
        runCatching { vdisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        bgHandler?.post { bgThread?.quitSafely() }
        ui.postDelayed({ finish() }, 500)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        runCatching { vdisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        runCatching { bgThread?.quitSafely() }
        super.onDestroy()
    }

    private companion object {
        const val TAG = "PacingProbe"
        const val REQ_CAPTURE = 1001
        const val CAP_W = 960
        const val CAP_H = 540
        const val FPS = 24
        const val FRAME_COUNT = 720
        const val MAX_FRAME_IDX = FRAME_COUNT - 1
        val SAMPLE_X = intArrayOf(106, 174, 241, 305, 368, 429, 488, 545, 601, 655, 708, 759)
        val SAMPLE_Y = intArrayOf(154, 159, 163, 167, 171, 175, 179, 183, 186, 190, 193, 196)
    }
}

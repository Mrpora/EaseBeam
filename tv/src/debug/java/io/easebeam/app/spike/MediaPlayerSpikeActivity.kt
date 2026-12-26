package io.easebeam.app.spike

import android.app.Activity
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout

/**
 * D-M10-13 诊断探针（**debug 变体专用**）：用系统原生 MediaPlayer（本机 HiPlayer 硬解
 * + VO 输出链路）播同一文件，作为设备硬解/渲染链路的基线对照（与 compat 管线对比）。
 *
 * 观测：每秒采样 `currentPosition` 与墙钟对比，1s 内推进 <850ms 记一次 stall。
 * 用法：`am start -n io.easebeam/.app.spike.MediaPlayerSpikeActivity --es uri 'file:///...'`
 */
class MediaPlayerSpikeActivity : Activity() {

    private var mp: MediaPlayer? = null
    private val ui = Handler(Looper.getMainLooper())
    private var lastWall = 0L
    private var lastPos = 0L
    private var stalls = 0

    private val statsTask = object : Runnable {
        override fun run() {
            val p = mp ?: return
            val pos = runCatching { p.currentPosition.toLong() }.getOrDefault(-1L)
            val wall = SystemClock.elapsedRealtime()
            if (lastWall != 0L && pos >= 0) {
                val dPos = pos - lastPos
                val dWall = wall - lastWall
                val stalled = dPos < (dWall * 0.85).toLong()
                if (stalled) stalls++
                Log.i(TAG, "pos=$pos dPos=${dPos}ms dWall=${dWall}ms stalls=$stalls${if (stalled) " STALL" else ""}")
            }
            if (intent.getBooleanExtra("pollInvoke", false)) {
                for (c in intArrayOf(5029, 5032, 5033, 5310)) {
                    Log.i(TAG, "pollInvoke $c -> ${invokeCmd(p, c, false, 0, null)}")
                }
            }
            lastWall = wall
            lastPos = pos
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.getStringExtra("uri").orEmpty()
        if (uri.isBlank()) { finish(); return }
        val root = FrameLayout(this)
        val surface = SurfaceView(this)
        root.addView(surface, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                startPlayer(holder)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
    }

    private fun startPlayer(holder: SurfaceHolder) {
        val uri = intent.getStringExtra("uri").orEmpty()
        try {
                    val p = MediaPlayer()
                    mp = p
                    // 路径法：/data/local/tmp 644 对 mediaserver 可读（FD 法 HiPlayer 不支持）
                    p.setDataSource(uri.removePrefix("file://"))
                    p.setDisplay(holder)
                    p.setAudioStreamType(AudioManager.STREAM_MUSIC)
                    p.setOnPreparedListener {
                        val tracks = it.trackInfo.orEmpty()
                        Log.i(TAG, "tracks: " + tracks.withIndex().joinToString { (i, t) -> "$i:${t.trackType}:$t" })
                        val idx = intent.getIntExtra("trackIndex", -1)
                        if (idx >= 0) {
                            val ok = runCatching { it.selectTrack(idx) }.isSuccess
                            Log.i(TAG, "selectTrack($idx) ok=$ok")
                        }
                        val invokeCmd = intent.getIntExtra("invokeCmd", -1)
                        if (invokeCmd >= 0) {
                            val hasArg = intent.hasExtra("invokeArg")
                            val arg = intent.getIntExtra("invokeArg", 0)
                            val arg2 = if (intent.hasExtra("invokeArg2")) intent.getIntExtra("invokeArg2", 0) else null
                            val out = invokeCmd(p, invokeCmd, hasArg, arg, arg2)
                            Log.i(TAG, "invoke cmd=$invokeCmd arg=${if (hasArg) arg else "none"} arg2=$arg2 -> $out")
                        }
                        val syncMode = intent.getIntExtra("sync", -1)
                        if (syncMode >= 0) {
                            val sp = android.media.SyncParams()
                            when (syncMode) {
                                0 -> sp.setSyncSource(android.media.SyncParams.SYNC_SOURCE_DEFAULT)
                                1 -> sp.setSyncSource(android.media.SyncParams.SYNC_SOURCE_SYSTEM_CLOCK)
                                2 -> sp.setSyncSource(android.media.SyncParams.SYNC_SOURCE_AUDIO)
                                3 -> sp.setSyncSource(android.media.SyncParams.SYNC_SOURCE_VSYNC)
                            }
                            val ok = runCatching { it.syncParams = sp }.isSuccess
                            Log.i(TAG, "setSyncParams($syncMode) ok=$ok actual=" + runCatching { it.syncParams.syncSource }.getOrNull())
                        }
                        val speed = intent.getFloatExtra("speed", 0f)
                        if (speed > 0f) {
                            val ok = runCatching {
                                it.playbackParams = android.media.PlaybackParams().setSpeed(speed)
                            }.isSuccess
                            Log.i(TAG, "setSpeed($speed) ok=$ok actual=" + runCatching { it.playbackParams.speed }.getOrNull())
                        }
                        Log.i(TAG, "prepared, start")
                        it.start(); ui.postDelayed(statsTask, 1000)
                    }
                    p.setOnInfoListener { _, what, extra -> Log.i(TAG, "info what=$what extra=$extra"); true }
                    p.setOnCompletionListener {
                        Log.i(TAG, "completed")
                        if (intent.getBooleanExtra("loop", false)) {
                            runCatching { it.seekTo(0); it.start() }
                        }
                    }
                    p.setOnErrorListener { _, what, extra ->
                        Log.e(TAG, "error what=$what extra=$extra"); true
                    }
                    p.prepareAsync()
        } catch (t: Throwable) {
            Log.e(TAG, "init failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun invokeCmd(p: MediaPlayer, cmd: Int, hasArg: Boolean, arg: Int, arg2: Int? = null): String {
        return try {
            val m = MediaPlayer::class.java.getDeclaredMethod("invoke", android.os.Parcel::class.java, android.os.Parcel::class.java)
            m.isAccessible = true
            val req = android.os.Parcel.obtain()
            val rep = android.os.Parcel.obtain()
            req.writeInterfaceToken("android.media.IMediaPlayer")
            req.writeInt(cmd)
            if (hasArg) req.writeInt(arg)
            if (arg2 != null) req.writeInt(arg2)
            m.invoke(p, req, rep)
            rep.setDataPosition(0)
            val ints = ArrayList<Int>()
            while (rep.dataAvail() >= 4) ints.add(rep.readInt())
            req.recycle(); rep.recycle()
            "reply=$ints"
        } catch (t: Throwable) {
            "FAIL ${t.javaClass.simpleName}: ${t.message} cause=${t.cause?.message}"
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        runCatching { mp?.stop() }
        runCatching { mp?.release() }
        mp = null
        super.onDestroy()
    }

    private companion object { const val TAG = "MediaPlayerSpike" }
}

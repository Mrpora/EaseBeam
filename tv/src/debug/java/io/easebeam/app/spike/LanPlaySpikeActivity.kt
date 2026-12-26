package io.easebeam.app.spike

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.easebeam.app.CastBus
import io.easebeam.app.PlayerActivity
import io.easebeam.app.PlayerActivity.Companion.pendingSubtitleLoad
import io.easebeam.app.Prefs
import io.easebeam.app.ReceiverService
import io.easebeam.app.SubtitleLoadContext
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.LanPlaybackWiring
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.ServerStore
import io.easebeam.app.lan.SmbAuth
import io.easebeam.app.lan.SmbBrowser
import io.easebeam.app.session.DlnaReceiverSessionAdapter
import io.easebeam.app.ui.browse.M3BrowseActivity

/**
 * D-M10-12/13 生产链路 spike（**debug 变体专用**）：把一条 `lan://` URI 走**与浏览页
 * 播放完全相同的生产通路**（LanPlaybackWiring 装配 → CastSession.setUri → PlayerActivity），
 * 用于真机验证「Exo 解不动 → 自动切换 libVLC 兜底」而无需用遥控器逐级导航目录。
 *
 * 用法：
 * ```
 * adb shell am start -n io.easebeam/.app.spike.LanPlaySpikeActivity \
 *   --es lanUri "lan://smb/srv-verify-smb/film%2F...%2Fxx.mkv" --es title "哈利波特1 4K HDR"
 * ```
 * 前置：应用内已在局域网服务器列表中配好该 serverId（凭据在 CredVault）。
 */
class LanPlaySpikeActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private var attempts = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lanUri = intent.getStringExtra("lanUri").orEmpty()
        val fileUri = intent.getStringExtra("fileUri").orEmpty()
        val title = intent.getStringExtra("title") ?: "spike"
        val startMs = intent.getLongExtra("startMs", 0L)
        if (lanUri.isBlank() && fileUri.isBlank()) {
            Log.w(TAG, "no lanUri/fileUri extra")
            finish()
            return
        }
        // 与主页/浏览页同款应用级装配（幂等）
        LanPlaybackWiring.ensure(applicationContext)
        // 调试字幕交接（模拟浏览页写入 pendingSubtitleLoad；仅在给 dirPath 时启用）
        val dirPath = intent.getStringExtra("dirPath").orEmpty()
        if (dirPath.isNotBlank()) {
            try {
                val store = ServerStore(Prefs(applicationContext), CredVault(applicationContext))
                val cfg = store.resolve("srv-verify-smb")
                if (cfg != null) {
                    val creds = store.credentials(cfg.id)
                    val smb = SmbBrowser(io = LanRuntime.ioExecutor, auth = SmbAuth({ creds }))
                    val entries = smb.list(cfg, dirPath)
                    pendingSubtitleLoad = SubtitleLoadContext(
                        cfg = cfg,
                        dirEntries = entries,
                        videoName = intent.getStringExtra("videoName") ?: lanUri.substringAfterLast('/'),
                        currentPath = dirPath,
                        browser = smb,
                        playUri = lanUri,
                    )
                    Log.i(TAG, "subtitle context set entries=${entries.size}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "subtitle context failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        // 接收服务未起时 session 槽为空：显式拉起后轮询等待装配完成
        startService(Intent(this, ReceiverService::class.java))
        awaitSession(fileUri.ifBlank { lanUri }, title, startMs)
    }

    private fun awaitSession(lanUri: String, title: String, startMs: Long) {
        val session = (CastBus.session as? DlnaReceiverSessionAdapter)?.castSession
        if (session != null) {
            Log.i(TAG, "session ready, setUri title=$title")
            session.setUri(lanUri, null, title, startPositionMs = startMs)
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_SOURCE, PlayerActivity.SOURCE_BROWSE)
                    .putExtra(M3BrowseActivity.EXTRA_PLAY_URI, lanUri)
                    .putExtra(M3BrowseActivity.EXTRA_PLAY_TITLE, title),
            )
            finish()
            return
        }
        if (++attempts > 50) {
            Log.e(TAG, "session not ready after 5s")
            Toast.makeText(this, "接收服务未装配", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        ui.postDelayed({ awaitSession(lanUri, title, startMs) }, 100)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        const val TAG = "LanPlaySpike"
    }
}

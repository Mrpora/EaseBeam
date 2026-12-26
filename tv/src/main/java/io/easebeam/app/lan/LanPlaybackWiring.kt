package io.easebeam.app.lan

import android.content.Context
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.Prefs
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig

/**
 * lan:// 播放数据源装配（D-M10-7 真机修复）：旧实现只在 M3BrowseActivity.onCreate 里
 * 装配（ensurePlaybackWired），冷启动后**直接从主页「最近播放」点播 SMB/WebDAV 记录**
 * 会命中 `lan:// 播放未接线` → 播放出错（真机 logcat 定证）。装配提到应用级单点：
 * 主入口（M3HomeActivity）与浏览页任一处先到先装，进程级幂等；后续任意播放入口可用。
 *
 * 浏览器图形态沿 M3BrowseActivity.companionPlaybackBrowser（协议分派复合，DLNA/RTSP
 * 不在此列——它们各有独立路由）。凭据钩子与浏览侧同形。
 */
object LanPlaybackWiring {

    @Volatile
    private var wired = false

    @Volatile
    private var store: ServerStore? = null

    private val playbackBrowser: LanBrowser by lazy {
        val credentials = { cfg: LanServerConfig ->
            store?.let { s -> LanRuntime.resolve(cfg.id)?.let { s.credentials(it.id) } }
        }
        val smb = SmbBrowser(io = LanRuntime.ioExecutor, auth = SmbAuth(credentials))
        val webDav = WebDavBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
        val ftp = FtpBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
        // 播放路径同浏览路径取 failClosed（无 UI 确认流——存指纹一致才放行，SFTP 红线）
        val sftp = SftpBrowser(
            io = LanRuntime.ioExecutor,
            credentials = credentials,
            hostKeyGate = SftpHostKeyGate.failClosed(),
        )
        val nfs = NfsBrowser(io = LanRuntime.ioExecutor, credentials = credentials)
        object : LanBrowser {
            override fun list(cfg: LanServerConfig, path: String): List<LanEntry> = when (cfg.protocol) {
                LanProtocol.WEBDAV -> webDav.list(cfg, path)
                LanProtocol.FTP -> ftp.list(cfg, path)
                LanProtocol.SFTP -> sftp.list(cfg, path)
                LanProtocol.NFS -> nfs.list(cfg, path)
                else -> smb.list(cfg, path)
            }

            override fun openStream(cfg: LanServerConfig, path: String, offset: Long) = when (cfg.protocol) {
                LanProtocol.WEBDAV -> webDav.openStream(cfg, path, offset)
                LanProtocol.FTP -> ftp.openStream(cfg, path, offset)
                LanProtocol.SFTP -> sftp.openStream(cfg, path, offset)
                LanProtocol.NFS -> nfs.openStream(cfg, path, offset)
                else -> smb.openStream(cfg, path, offset)
            }

            override fun close() {
                runCatching { smb.close() }
                runCatching { webDav.close() }
                runCatching { ftp.close() }
                runCatching { sftp.close() }
                runCatching { nfs.close() }
            }
        }
    }

    /**
     * 进程级单次装配（主线程 check-then-act 幂等）。[store] 缺省时自建（prefs 同源，
     * 与既有双写者互覆语义一致——M3BrowseActivity 类 KDoc 已披露 last-writer-wins）。
     */
    fun ensure(context: Context, store: ServerStore? = null) {
        if (wired) return
        synchronized(this) {
            if (wired) return
            val s = store
                ?: ServerStore(Prefs(context.applicationContext), CredVault(context.applicationContext))
            this.store = s
            LanRuntime.install(s)
            ExoPlayerPort.lanFactoryProvider = {
                LanDataSource.Factory(playbackBrowser, LanRuntime.resolve)
            }
            wired = true
        }
    }

    /**
     * 兼容流式后端（D-M10-12/13）：按 `lan://` URI 打开指定偏移的顺序流，复用
     * [playbackBrowser] 的协议实现与凭据钩子（不复制浏览逻辑、不改协议栈）。
     */
    fun openStream(context: Context, lanUri: String, offset: Long): LanInputStream {
        ensure(context)
        val decoded = io.easebeam.domain.lan.LanUri.decode(lanUri)
        val baseCfg = LanRuntime.resolve(decoded.serverId)
            ?: throw java.io.IOException("未找到 LAN 服务器配置（serverId=${decoded.serverId}）")
        val cfg = decoded.applyShareTo(baseCfg)
        return playbackBrowser.openStream(cfg, decoded.path, offset)
    }
}

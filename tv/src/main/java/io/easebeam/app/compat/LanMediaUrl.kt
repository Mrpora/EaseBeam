package io.easebeam.app.compat

import android.content.Context
import io.easebeam.app.Prefs
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.LanRuntime
import io.easebeam.app.lan.ServerStore
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanUri
import java.io.IOException

/**
 * `lan://` → 兼容解码后端使用的原生 URL（D-M10-12/13 兜底播放器数据面）。
 *
 * 背景：主播放链路（ExoPlayer）的所有 LAN 数据都经应用内 SMB/WebDAV/FTP 适配层
 * （[io.easebeam.app.lan.LanInputStream] 等），Exo 只认 `lan://` 抽象 URI。兼容后端
 * 需要把 `lan://` 还原成「host + share + path + 凭据」的原生形态——这不是第二套浏览
 * 逻辑，只是把既有配置（[LanRuntime.resolve]）与凭据（[ServerStore.credentials]）翻译成
 * 原生 URL+选项（M11 流式兼容后端以 `sourceUri` 随机读为主，此翻译保留给协议边界）。
 *
 * 凭据传递方式按协议分流：
 * - SMB：URL 不带凭据，经 media 选项 `:smb-user/:smb-pwd`（libsmb2 读取）；
 * - WEBDAV：URL 不带凭据，经 `:http-user/:http-pwd`；
 * - FTP/SFTP：并入 URL userinfo（VLC 的 ftp/sftp 访问模块无独立凭据选项）；
 * - NFS：无凭据语义，原样。
 *
 * 非 `lan://`（http/file/content/rtsp…）原样返回，零翻译。
 *
 * 零遥测：异常 message 不含凭据。
 */
data class NativeMedia(
    val uri: String,
    val user: String? = null,
    val pass: String? = null,
)

object LanMediaUrl {

    private const val LAN_SCHEME = "lan://"

    /** SMB 默认端口（配置 port<=0 时兜底，与 [io.easebeam.app.lan.SmbBrowser] 同口径）。 */
    private const val SMB_DEFAULT_PORT = 445

    @Throws(IOException::class)
    fun resolve(context: Context, uri: String): NativeMedia {
        if (!uri.startsWith(LAN_SCHEME)) return NativeMedia(uri)
        val decoded = LanUri.decode(uri)
        val baseCfg = LanRuntime.resolve(decoded.serverId)
            ?: throw IOException("兼容播放：未找到 LAN 服务器配置（serverId=${decoded.serverId}）")
        val cfg = decoded.applyShareTo(baseCfg)
        val creds = credentials(context, cfg)
        val path = joinPath(cfg.rootPath, decoded.path)
        return when (cfg.protocol) {
            LanProtocol.SMB -> {
                val port = if (cfg.port > 0) cfg.port else SMB_DEFAULT_PORT
                NativeMedia(
                    uri = "smb://${cfg.host}:$port/${encodePath(cfg.share, path)}",
                    user = creds?.first,
                    pass = creds?.second,
                )
            }
            LanProtocol.WEBDAV -> NativeMedia(
                uri = "http://${cfg.host}${portSuffix(cfg.port)}/${encodePath(null, path)}",
                user = creds?.first,
                pass = creds?.second,
            )
            LanProtocol.FTP -> NativeMedia(
                uri = withUserInfo("ftp://${cfg.host}${portSuffix(cfg.port)}/${encodePath(null, path)}", creds),
                user = null,
                pass = null,
            )
            LanProtocol.SFTP -> NativeMedia(
                uri = withUserInfo("sftp://${cfg.host}${portSuffix(cfg.port)}/${encodePath(null, path)}", creds),
                user = null,
                pass = null,
            )
            LanProtocol.NFS -> NativeMedia(uri = "nfs://${cfg.host}/${encodePath(null, path)}")
            // RTSP 不经 lan://（LanUri.decode 已拒绝）；DLNA 的 host 是完整描述 URL，播放面
            // 由其自身路由承担——两分支到不了这里，编译期兜底。
            else -> throw IOException("兼容播放：协议 ${cfg.protocol} 不支持原生 URL 翻译")
        }
    }

    /** 凭据查询失败视为匿名（与浏览侧 credentials 钩子的 null 语义一致，零异常穿透）。 */
    private fun credentials(context: Context, cfg: LanServerConfig): Pair<String, String>? =
        try {
            ServerStore(Prefs(context.applicationContext), CredVault(context.applicationContext))
                .credentials(cfg.id)
        } catch (ignored: Exception) {
            null
        }

    private fun joinPath(root: String, path: String): String = when {
        root.isEmpty() -> path
        path.isEmpty() -> root
        else -> "$root/$path"
    }.trim('/')

    private fun portSuffix(port: Int): String = if (port > 0) ":$port" else ""

    /**
     * 路径段编码：只转义会破坏 URL 结构的字符（空格/%/#/?），中文与常见 Unicode 原样
     * ——libVLC/libsmb2 按 UTF-8 解析路径，全量百分号编码反而会让部分 NAS 端匹配失败
     * （真机 spike 以中文+空格文件名直读通过）。
     */
    private fun encodePath(share: String?, path: String): String {
        val segments = buildList {
            if (!share.isNullOrEmpty()) add(share)
            if (path.isNotEmpty()) addAll(path.split('/').filter { it.isNotEmpty() })
        }
        return segments.joinToString("/") { escapeSegment(it) }
    }

    private fun escapeSegment(seg: String): String = buildString {
        for (ch in seg) {
            when (ch) {
                ' ' -> append("%20")
                '%' -> append("%25")
                '#' -> append("%23")
                '?' -> append("%3F")
                else -> append(ch)
            }
        }
    }

    private fun withUserInfo(url: String, creds: Pair<String, String>?): String {
        if (creds == null) return url
        val (user, pass) = creds
        val schemeEnd = url.indexOf("://") + 3
        val head = url.substring(0, schemeEnd)
        val tail = url.substring(schemeEnd)
        // userinfo 段对 `:`/`@`/`/` 敏感，走标准百分号编码（凭据通常为 ASCII，无损）
        val u = java.net.URLEncoder.encode(user, "UTF-8").replace("+", "%20")
        val p = java.net.URLEncoder.encode(pass, "UTF-8").replace("+", "%20")
        return "$head$u:$p@$tail"
    }
}

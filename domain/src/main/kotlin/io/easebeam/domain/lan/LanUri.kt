package io.easebeam.domain.lan

import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.text.Charsets.UTF_8

/**
 * lan:// 解码结果（spec §3.1）：protocol/serverId/path 三元组，
 * path 为服务器内相对路径（'/' 分隔，未再解码分裂）。
 */
data class DecodedLan(
    val protocol: LanProtocol,
    val serverId: String,
    val path: String,
    val share: String? = null,
) {
    /** 将 URI 中携带的 SMB 共享名覆盖到 [cfg]（非 SMB 或无 share 时原样返回）。 */
    fun applyShareTo(cfg: LanServerConfig): LanServerConfig =
        if (protocol == LanProtocol.SMB && !share.isNullOrBlank()) cfg.copy(share = share) else cfg
}

/**
 * lan:// 自定义 scheme 编解码（spec §3.1，纯 JVM 可单测）：
 * 形态 `lan://<protocol 小写>/<serverId>/<逐段 URL 编码的相对路径>`。
 *
 * 路径逐段经 [URLEncoder]/[URLDecoder]（UTF-8）后以 `'/'` 连接——段内空格、中文、
 * URI 保留字符往返无损，也不会干扰 scheme 段切分。RTSP 为仅播放类型
 * （host=完整 rtsp:// URL，重审 R1 P3-6；设计 §3.5 独立例外=rtsp:// 走官方 MediaSource
 * 直连）——**encode/decode 双侧拒绝**（W3 T2 钉死：不产也不经 lan://，decode 侧此前
 * 会机械接受 lan://rtsp 段，现同步拒绝使不变量双侧闭合）；非 lan:// scheme 与未知
 * 协议段在 decode 同样拒绝。拒绝路径一律抛中文可诊断的 IllegalArgumentException
 * （未知协议/畸形 % 转义不让 JDK 裸英文异常穿透——W1 台账 L87/L89）。
 */
object LanUri {

    private const val SCHEME = "lan://"
    private const val QUERY_SHARE = "share"

    fun encode(cfg: LanServerConfig, entryPath: String): String {
        if (cfg.protocol == LanProtocol.RTSP) {
            throw IllegalArgumentException("RTSP 为仅播放类型（host=完整 rtsp:// URL），不产 lan:// URI")
        }
        val encodedId = URLEncoder.encode(cfg.id, "UTF-8")
        val encodedPath = entryPath.split('/', '\\')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/") { seg -> URLEncoder.encode(seg, "UTF-8") }
        val base = "$SCHEME${cfg.protocol.name.lowercase()}/$encodedId/$encodedPath"
        return if (cfg.protocol == LanProtocol.SMB && cfg.share.isNotBlank()) {
            "$base?$QUERY_SHARE=${URLEncoder.encode(cfg.share.trim(), "UTF-8")}"
        } else {
            base
        }
    }

    fun decode(uri: String): DecodedLan {
        if (!uri.startsWith(SCHEME)) {
            throw IllegalArgumentException("非 lan:// URI，拒绝解码: $uri")
        }
        val base = uri.substringBefore('?')
        val query = uri.substringAfter('?', "")
        val parts = base.removePrefix(SCHEME).split('/')
        if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw IllegalArgumentException("lan:// URI 缺少 protocol/serverId 段: $uri")
        }
        val protocol = try {
            LanProtocol.valueOf(parts[0].uppercase())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("未知 LAN 协议: ${parts[0]}（合法值见 LanProtocol）")
        }
        if (protocol == LanProtocol.RTSP) {
            throw IllegalArgumentException(
                "RTSP 为仅播放类型（host=完整 rtsp:// URL），不经 lan:// URI: $uri",
            )
        }
        val serverId = decodeSegment(parts[1])
        val path = parts.drop(2).joinToString("/") { seg -> decodeSegment(seg) }
        val share = parseShareQuery(query)
        return DecodedLan(protocol, serverId, path, share)
    }

    /** 记录层路径编码：SMB 共享名非空时附加 `?share=`，为空时保持原 [path]。 */
    fun encodeRecordPath(path: String, share: String?): String =
        if (share.isNullOrBlank()) {
            path
        } else {
            "$path?$QUERY_SHARE=${URLEncoder.encode(share.trim(), "UTF-8")}"
        }

    /** 记录层路径拆分：提取 `?share=` 前的相对路径与合法共享名（无或非法返回 null）。 */
    fun splitRecordPath(pathOrUri: String): Pair<String, String?> {
        val qIdx = pathOrUri.lastIndexOf("?$QUERY_SHARE=")
        if (qIdx < 0) return pathOrUri to null
        val path = pathOrUri.substring(0, qIdx)
        val rawQuery = pathOrUri.substring(qIdx + 1)
        val share = runCatching { parseShareQuery(rawQuery) }.getOrNull()
        return if (share != null) path to share else pathOrUri to null
    }

    private fun parseShareQuery(query: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            if (key == QUERY_SHARE) {
                val decoded = decodeSegment(pair.substring(eq + 1)).trim()
                if (decoded.isEmpty()) return null
                if (decoded.contains('/') || decoded.contains('\\') || !LanPaths.isSafeRelative(decoded)) {
                    throw IllegalArgumentException("非法 SMB 共享名: $decoded")
                }
                return decoded
            }
        }
        return null
    }

    /** 段解码：畸形 % 转义的 JDK 裸 IAE（英文、无上下文）包装为中文人话，原文片段保留（W1 台账 L89）。 */
    private fun decodeSegment(raw: String): String =
        try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("LAN URI 段解码失败（畸形 % 转义?）: $raw", e)
        }
}

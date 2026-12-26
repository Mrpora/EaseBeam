package io.easebeam.app.thumbs

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.easebeam.app.Prefs
import io.easebeam.app.lan.CredVault
import io.easebeam.app.lan.ServerStore
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * 缩略图域装配单例（W5 T4——T3 KDoc 钉面「ThumbnailCache 生产单持有」的落点）：
 * ThumbnailCache（journal/LRU 状态跨调用共享，多实例并存互判 journal 不一致触发无谓
 * 重建——T3 验收钉）+ ThumbnailFetcher 进程级单例，主页历史卡（RecentRowView）与
 * 浏览页视频行（M3BrowseActivity）两消费面共享同一管线。
 *
 * **回调线程契约（T3 ①席 I-3 钉面）**：Fetcher 回调线程不定（thumb-io/thumb-wait/
 * 恒占位同步路径）——本对象**统一 post 主线程**后派发给 UI 回调（UI 侧只做 Drawable
 * 替换与 animator 启动，绑 id 核对/attached 门卫亦在主线程单点完成）。
 *
 * **release 语义（T4 红线「Activity onDestroy 挂 release()」与单例跨页共享的收敛）**：
 * M3HomeActivity/M3BrowseActivity onDestroy 均调 [release]——单例置空+fetcher 释放；
 * 在途回执不再派发（UI 侧占位态终态=灰度渐变/▶ glyph，诚实边界）。**按需重建**：
 * release 后任一入口调用都会惰性重装（cache 重开走 journal 加载既有盘态零损）——
 * 「Home 销毁而 Browse 仍在前台」的系统回收交错下，Browse 后续请求照常可达。
 */
object ThumbGraph {

    private const val CACHE_DIR_NAME = "thumbnails"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var graph: Graph? = null

    private class Graph(context: Context, val cache: ThumbnailCache) {

        /** ServerStore 惰性装配（凭据分派用；prefs 读全部发生在池线程——authFor 仅被
         *  buildHeaders 在缩略图域后台线程调用，主线程零 IO 纪律不破）。 */
        val store by lazy { ServerStore(Prefs(context), CredVault(context)) }

        val fetcher = ThumbnailFetcher(cache, authProvider = ::authFor)
    }

    /**
     * cache 跨 release 重建复用（T4 ①席 I-ThumbGraph 修复）：release 只 shutdown
     * fetcher 的 executor（单持有语义=fetcher 生命周期随 graph），cache 单持有实例
     * 挂在本对象级惰性槽——release 后重建 Graph 时同一 cache 复用，避免新旧实例各持
     * journal 并发读写触发无谓 rebuild（T3 验收钉面）。cache 目录仍进程单例。
     */
    @Volatile
    private var cache: ThumbnailCache? = null

    private fun ensureCache(context: Context): ThumbnailCache {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            return ThumbnailCache(File(context.applicationContext.cacheDir, CACHE_DIR_NAME))
                .also { cache = it }
        }
    }

    /** 惰性单例（release 后重入即重建——见类 KDoc release 语义）。 */
    private fun ensure(context: Context): Graph {
        graph?.let { return it }
        synchronized(this) {
            graph?.let { return it }
            return Graph(context.applicationContext, ensureCache(context)).also { graph = it }
        }
    }

    /**
     * 历史卡缩略图请求（主线程可调；回调 post 主线程）。[mimeType] 透传记录的
     * videoMime（音频恒占位判据）。
     */
    fun requestThumb(
        context: Context,
        recordId: Long,
        identityKey: String,
        lastResUrl: String,
        mimeType: String = "",
        callback: (ThumbnailFetcher.ThumbRequestHandle, ThumbnailFetcher.ThumbOutcome) -> Unit,
    ) {
        val fetcher = ensure(context).fetcher
        try {
            fetcher.request(recordId, identityKey, lastResUrl, mimeType) { h, o ->
                mainHandler.post { callback(h, o) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 与 release() 竞态：静默丢弃，避免在主线程抛出未捕获异常
        }
    }

    /**
     * albumArt 先查后抓入口（spec D4 加分项——命中即不触发首帧抓取，U17a-② 断言序）；
     * 回调 post 主线程。
     */
    fun requestAlbumArt(
        context: Context,
        albumArtUrl: String,
        recordId: Long,
        identityKey: String,
        lastResUrl: String,
        callback: (ThumbnailFetcher.ThumbRequestHandle, ThumbnailFetcher.ThumbOutcome) -> Unit,
    ) {
        val fetcher = ensure(context).fetcher
        try {
            fetcher.fetchFromAlbumArt(albumArtUrl, recordId, identityKey, lastResUrl) { h, o ->
                mainHandler.post { callback(h, o) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 与 release() 竞态：静默丢弃
        }
    }

    // ------------------------------------------------ 设置面缓存统计/清理（W5 T5）

    /**
     * 缓存盘 IO 专用单线程 daemon 执行器（W5 T5 设置面入口——ThumbnailCache 线程纪律
     * 「totalBytes/clear 仅可后台线程调用」，ThumbnailExecutor.submit internal 不对 UI
     * 暴露，故此处自持等价后台线程；与抓取池域隔离，统计/清理不抢 thumb-io 槽）。
     */
    private val cacheIo = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "thumb-cache-io").apply { isDaemon = true }
    }

    /**
     * 异步统计缩略图缓存占用（设置对话框「缓存」行 value 填充）：[ThumbnailCache.totalBytes]
     * 仅可后台线程调用（ThumbnailCache KDoc 线程纪律）——统计跑 [cacheIo]，结果 post
     * 主线程回调（UI 侧只做 setText，主线程零 IO）。
     */
    fun statTotalBytesAsync(context: Context, onResult: (Long) -> Unit) {
        val cache = ensureCache(context)
        cacheIo.execute {
            val bytes = try {
                cache.totalBytes()
            } catch (t: Throwable) {
                // journal 损坏重建竞态等异常诚实降级为 0（§2.1 兜底语义，不假值）——降级必留痕（T5 ②席 C-3）
                Log.w("ThumbFetch", "statTotalBytes fallback to 0", t)
                0L
            }
            mainHandler.post { onResult(bytes) }
        }
    }

    /**
     * 异步清空缩略图缓存（设置面确认后执行；诚实披露——清理范围仅缩略图缓存
     * `cacheDir/thumbnails/`，不触 Room 续播进度/Prefs 服务器配置/filesDir，spec §2.2）。
     * 回调 [onFreed] post 主线程，参数=清理前统计的字节数（toast「已释放 XX MB」用）；
     * clear=删目录+重建空缓存（与 §2.1 journal 损坏兜底共用同一实现，负缓存随之清空）。
     */
    fun clearCacheAsync(context: Context, onFreed: (Long) -> Unit) {
        val cache = ensureCache(context)
        cacheIo.execute {
            val freed = try {
                val before = cache.totalBytes()
                cache.clear()
                before
            } catch (t: Throwable) {
                // 清理失败诚实降级为 0（toast「已释放 0 MB」——不假值不崩）——降级必留痕（T5 ②席 C-3）
                Log.w("ThumbFetch", "clearCache fallback freed=0", t)
                0L
            }
            mainHandler.post { onFreed(freed) }
        }
    }

    /**
     * 后台查询该播放键是否需要抓帧兜底（无有效正缓存即 true），结果 post 主线程。
     * 主线程零 IO，避免在已有封面时分配 PixelCopy 位图。
     */
    fun shouldCaptureFrameAsync(
        context: Context,
        identityKey: String,
        thumbUrl: String,
        onDecision: (Boolean) -> Unit,
    ) {
        val cache = ensureCache(context)
        val key = CacheKey.from(identityKey, thumbUrl)
        cacheIo.execute {
            val need = try {
                !cache.hasPositive(key)
            } catch (t: Throwable) {
                Log.w("ThumbFetch", "shouldCaptureFrame fail", t)
                false
            }
            mainHandler.post { onDecision(need) }
        }
    }

    /**
     * 播中帧回填缩略图缓存（后台编码 JPEG 并自动清除同键旧 .neg 标记）。
     * 调用方移交 [bitmap] 所有权，本方法在后台 `finally` 回收。
     */
    fun saveFrameAsync(
        context: Context,
        identityKey: String,
        thumbUrl: String,
        bitmap: Bitmap,
    ) {
        val cache = ensureCache(context)
        val key = CacheKey.from(identityKey, thumbUrl)
        cacheIo.execute {
            try {
                if (!cache.hasPositive(key)) {
                    val ok = cache.put(key, bitmap)
                    if (ok) Log.i("ThumbFetch", "playback-frame saved")
                }
            } catch (t: Throwable) {
                Log.w("ThumbFetch", "playback-frame save fail", t)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /** Activity onDestroy 挂点：与 ensure() 同步，先置空再释放 fetcher（防止并发拿到即将关闭的 executor）。 */
    fun release() {
        val g = synchronized(this) {
            val old = graph
            graph = null
            old
        }
        g?.fetcher?.release()
    }

    // ------------------------------------------------------------ 凭据分派（池线程）

    /**
     * URL→凭据 best-effort（spec §1.4 通路接线）：仅对 HTTP/HTTPS 协议
     * （[LanProtocol.DLNA] / [LanProtocol.WEBDAV]）按 `(scheme, host, effectivePort)`
     * 精确匹配在库服务器——DLNA 走 Digest，WEBDAV 走 Basic；绝不向 HTTP 发送
     * SMB/FTP/SFTP/NFS/RTSP 凭据。未匹配/读失败=None。仅池线程触达，主线程零 IO。
     */
    private fun authFor(url: String): ThumbnailFetcher.ThumbAuth {
        val g = graph ?: return ThumbnailFetcher.ThumbAuth.None
        return try {
            resolveAuth(url, g.store.all()) { id -> g.store.credentials(id) }
        } catch (t: Throwable) {
            ThumbnailFetcher.ThumbAuth.None
        }
    }

    internal data class HttpOrigin(val scheme: String, val host: String, val port: Int)

    internal fun resolveAuth(
        url: String,
        servers: List<LanServerConfig>,
        credentialsFor: (String) -> Pair<String, String>?,
    ): ThumbnailFetcher.ThumbAuth {
        val target = parseHttpUrlOrigin(url) ?: return ThumbnailFetcher.ThumbAuth.None
        val cfg = servers.firstOrNull { serverOrigin(it) == target }
            ?: return ThumbnailFetcher.ThumbAuth.None
        val creds = credentialsFor(cfg.id) ?: return ThumbnailFetcher.ThumbAuth.None
        return when (cfg.protocol) {
            LanProtocol.DLNA -> ThumbnailFetcher.ThumbAuth.Digest(creds.first, creds.second)
            LanProtocol.WEBDAV -> ThumbnailFetcher.ThumbAuth.Basic(creds.first, creds.second)
            else -> ThumbnailFetcher.ThumbAuth.None
        }
    }

    private fun serverOrigin(cfg: LanServerConfig): HttpOrigin? = when (cfg.protocol) {
        LanProtocol.DLNA -> parseHttpUrlOrigin(cfg.host)
        LanProtocol.WEBDAV -> parseWebDavOrigin(cfg.host, cfg.port)
        else -> null
    }

    private fun parseHttpUrlOrigin(raw: String): HttpOrigin? {
        return try {
            val uri = URI(raw.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty()) return null
            val port = if (uri.port > 0) uri.port else defaultPortFor(scheme)
            HttpOrigin(scheme, host, port)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseWebDavOrigin(rawHost: String, cfgPort: Int): HttpOrigin? {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.contains("://")) {
            val base = parseHttpUrlOrigin(trimmed) ?: return null
            if (cfgPort > 0) base.copy(port = cfgPort) else base
        } else {
            val scheme = if (cfgPort == 443) "https" else "http"
            val candidate = when {
                trimmed.startsWith("[") -> "$scheme://$trimmed"
                trimmed.count { it == ':' } > 1 -> "$scheme://[$trimmed]"
                else -> "$scheme://$trimmed"
            }
            val parsed = parseHttpUrlOrigin(candidate) ?: return null
            val effectivePort = if (cfgPort > 0) cfgPort else parsed.port
            parsed.copy(port = effectivePort)
        }
    }

    private fun defaultPortFor(scheme: String): Int = if (scheme == "https") 443 else 80
}

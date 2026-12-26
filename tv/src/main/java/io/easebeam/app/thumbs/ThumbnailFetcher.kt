package io.easebeam.app.thumbs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.UrlRedactor
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.domain.lan.DigestAuth
import io.easebeam.domain.lan.DigestAuthCore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 缩略图抓取器（W5 spec §1.1-§1.6 / plan T3）：MMRetriever `setDataSource(url, headers)`
 * 首帧抓取 + 8s 超时孤儿化 + 负缓存两层 + 凭据注入 + albumArt 先查后抓入口。
 *
 * **编排顺序（plan T3 契约逐条）**：
 * 1. 源形态分派（[classifySource] 纯函数）：仅 http(s) 且非音频可抓；`lan://`/RTSP/
 *    音频 → 直接回调 [ThumbnailFetcher.ThumbOutcome.PermanentPlaceholder]（不进池、
 *    无抓取日志——恒占位判据，诚实边界 spec T-D2）；
 * 2. 缓存查：`cache.get` 命中 → Frame（log "cache-hit"）；
 * 3. 负缓存查：盘上 marker（cache.isNegative）或进程内 5min 冷却表命中 → NEGATIVE
 *    （log "negative-hit"；冷却表=本类 `ConcurrentHashMap<resHash, timestamp>`，两层
 *    模型盘上层在 [ThumbnailCache]、进程内层在本类）；
 * 4. 进池：[ThumbnailExecutor.executeFrame] 8s 预算（`ExoPlayerPort.HTTP_TIMEOUT_MS`
 *    同源引用非复制）——成功 → cache.put → Frame（"fetch-done"）；
 * 5. 超时/失败 → 负缓存两层写入（盘 marker + 冷却表）→ NEGATIVE（"timeout-orphan"/
 *    "fetch-fail"）。release 三路径纪律：MMRetriever 的 try/finally release 封装在
 *    [MmRetrieverFrameSource]（成功/异常/超时后自然终态三路均过 finally；API 21-28
 *    用 release() 非 close()）。
 *
 * **绑 id 防错绑（T-D3）**：[request] 携带 recordId，回执以
 * [ThumbnailFetcher.ThumbRequestHandle]（含 recordId + urlHash）派发——调用方（T4）
 * 派发前核对当前 bind 的 record.id，不一致即丢（log "drop-by-id" 在 T4 调用方落，
 * 本 task 落句柄契约）。
 *
 * **凭据注入（spec §1.4）**：UA/超时常量引用 `ExoPlayerPort.SPOOFED_USER_AGENT` /
 * `HTTP_TIMEOUT_MS`（不复制第二份值）；Basic 直拼（[basicAuthorization] 纯函数）；
 * Digest 复用 domain 既有面——挑战应答器 [DigestAuth]（OkHttp Authenticator，probe
 * 401 challenge 一次往返）+ 纯拼装 [DigestAuthCore.header]（[digestAuthorization]
 * 薄委托）；跨协议重定向交由框架（OkHttp followSslRedirects = ExoPlayer
 * setAllowCrossProtocolRedirects(true) 同语义）。
 *
 * **线程纪律**：`request`/`fetchFromAlbumArt` 主线程可调（入口零 IO，编排即投池）；
 * 回调在缩略图域后台线程（thumb-io/thumb-wait），T4 负责主线程切换。**ThumbnailCache
 * 生产单持有（T3 验收钉）**：cache 实例须在装配处单例化注入（T4 接线时 M3HomeActivity
 * 侧单例，journal 与 LRU 状态跨调用共享；多实例并存会互判 journal 不一致触发无谓重建）。
 *
 * **日志（spec §4 前置声明④）**：全部生命周期日志统一 `ThumbFetch` tag，经
 * [ThumbLogger] 注入（默认 [ThumbLogger.DEFAULT] 落 android Log.i/Log.w；单测注入
 * 记录器断言）。
 */
/** 回调形态别名（T4 ②席 I-2 in-flight 去重联表形态）。 */
private typealias ThumbCallback = (ThumbnailFetcher.ThumbRequestHandle, ThumbnailFetcher.ThumbOutcome) -> Unit

class ThumbnailFetcher(
    private val cache: ThumbnailCache,
    private val authProvider: AuthProvider = AuthProvider { ThumbAuth.None },
    private val frameSource: FrameSource = MmRetrieverFrameSource,
    private val imageLoader: ImageLoader = OkHttpImageLoader,
    private val logger: ThumbLogger = ThumbLogger.DEFAULT,
    /** 8s 预算（生产默认=ExoPlayerPort.HTTP_TIMEOUT_MS 同源；单测注入短值验超时路径）。 */
    private val timeoutMs: Long = ExoPlayerPort.HTTP_TIMEOUT_MS.toLong(),
) {

    // ------------------------------------------------------------ 契约类型

    /** 回执句柄：绑 id 防错绑的载体（recordId 由 T4 核对；urlHash=冷却/诊断键）。 */
    class ThumbRequestHandle(val recordId: Long, val urlHash: String)

    /** 抓取回执三态（恒占位=诚实边界，无造假图）。 */
    sealed class ThumbOutcome {
        class Frame(val bitmap: Bitmap) : ThumbOutcome()
        object Negative : ThumbOutcome() {
            override fun toString(): String = "Negative"
        }
        object PermanentPlaceholder : ThumbOutcome() {
            override fun toString(): String = "PermanentPlaceholder"
        }
    }

    /** 认证形态（按 URL 由 provider 分派；DLNA res 多为 None，WebDAV/PUSH 视服务器）。 */
    sealed class ThumbAuth {
        object None : ThumbAuth()
        class Basic(val user: String, val pass: String) : ThumbAuth()
        class Digest(val user: String, val pass: String) : ThumbAuth()
    }

    /** 凭据分派入口（T4 接线：按 url 匹配已存服务器凭据）。 */
    fun interface AuthProvider {
        fun authFor(url: String): ThumbAuth
    }

    /**
     * 首帧抓取内核接缝（单测注入假 task 验编排/超时；生产默认 [MmRetrieverFrameSource]，
     * MMRetriever 本身不 mock——真抓真解码归模拟器 U17a）。
     */
    fun interface FrameSource {
        fun grab(url: String, headers: Map<String, String>): Bitmap?
    }

    /** albumArt 小图加载接缝（生产默认 [OkHttpImageLoader]）。 */
    fun interface ImageLoader {
        fun load(url: String, headers: Map<String, String>): Bitmap?
    }

    /** 日志注入面（单测断言 logtag/消息；生产统一 `ThumbFetch` tag——件④约定）。 */
    fun interface ThumbLogger {
        fun log(level: Int, msg: String)

        companion object {
            const val TAG = "ThumbFetch"
            val DEFAULT = ThumbLogger { level, msg ->
                if (level >= Log.WARN) Log.w(TAG, msg) else Log.i(TAG, msg)
            }
        }
    }

    // ------------------------------------------------------------ 状态

    private val executor = ThumbnailExecutor()

    /** 进程内负缓存冷却层：resHash → 上次失败时刻（5min 窗口，spec §1.1 两层模型）。 */
    private val cooldown = ConcurrentHashMap<String, Long>()

    /**
     * in-flight 去重联表（W5 T4 ②席 I-2 清偿）：key=`CacheKey.entryName()`（idHash-
     * resHash 双键全形）→ 在途请求的回执联表。T4 场景评估：历史卡/浏览行**快速重绑
     * 高频**——历史卡重渲染（删除/清空/快照重排）整行重建、浏览页 renderBrowse 在每次
     * 下钻/刷新/分批揭示（ensureRevealedAround→renderBrowseWithFocus）都整列重建并重
     * 发同键请求——不去重则同一 CacheKey 并发重复投池（重复 MMRetriever 抓取/重复盘读）。
     * 同键在途期内的后续请求**联表挂靠**（一次抓取、全部回执；Frame/Negative/恒占位三
     * 态同语义——albumArt 与首帧共缓存键故两入口互通）。联表收口先 `closed=true` 再
     * 派发（join 侧 synchronized 重查 closed 防丢回执），派发前先 `inFlight.remove`
     * （收口后新请求重新走编排=cache-hit/负缓存命中快速路，不再挂死联表）；joiner
     * 回执携带**各自请求句柄**（recordId 各归其主，T4 绑 id 核对不受联表影响）。
     */
    private val inFlight = ConcurrentHashMap<String, JoinList>()

    // ------------------------------------------------------------ 公开 API

    /**
     * 缩略图请求（主线程可调，入口零 IO；回调在缩略图域后台线程）。mimeType 由调用方
     * 传入记录的 videoMime（音频恒占位判据；URL 侧音频扩展名另兜一层）。
     */
    fun request(
        recordId: Long,
        identityKey: String,
        lastResUrl: String,
        mimeType: String = "",
        callback: (ThumbRequestHandle, ThumbOutcome) -> Unit,
    ) {
        val handle = ThumbRequestHandle(recordId, CacheKey.sha256Hex(lastResUrl))
        when (classifySource(lastResUrl, mimeType)) {
            SourceKind.PLACEHOLDER -> {
                // 音频恒占位：不进池、无抓取日志
                logger.log(Log.INFO, "placeholder id=$recordId src=${UrlRedactor.redact(lastResUrl)}")
                callback(handle, ThumbOutcome.PermanentPlaceholder)
                return
            }
            SourceKind.CACHE_ONLY -> {
                // 非 http(s) 视频（如 SMB/WebDAV/FTP/SFTP/NFS）：仅查盘上播中帧缓存，
                // 命中即返 Frame；未命中返 PermanentPlaceholder，绝不走网络抓取或写 .neg。
                if (joinInFlight(identityKey, lastResUrl, handle, callback)) return
                startPrimary(identityKey, lastResUrl, handle, callback) { deliver ->
                    executor.submit {
                        try {
                            val key = CacheKey.from(identityKey, lastResUrl)
                            val cached = cache.get(key)
                            if (cached != null) {
                                logger.log(Log.INFO, "cache-hit local-only id=${handle.recordId}")
                                deliver(handle, ThumbOutcome.Frame(cached))
                            } else {
                                logger.log(Log.INFO, "placeholder id=${handle.recordId} src=${UrlRedactor.redact(lastResUrl)}")
                                deliver(handle, ThumbOutcome.PermanentPlaceholder)
                            }
                        } catch (t: Throwable) {
                            logger.log(Log.WARN, "cache-only-error id=${handle.recordId} err=${t.javaClass.simpleName}")
                            deliver(handle, ThumbOutcome.PermanentPlaceholder)
                        }
                    }
                }
                return
            }
            SourceKind.FETCHABLE -> Unit
        }
        // I-2 in-flight 去重：同键在途→联表挂靠（joiner 回执带自身 handle）
        if (joinInFlight(identityKey, lastResUrl, handle, callback)) return
        startPrimary(identityKey, lastResUrl, handle, callback) { deliver ->
            executor.submit {
                try {
                    orchestrateFrame(handle, identityKey, lastResUrl, deliver)
                } catch (t: Throwable) {
                    logger.log(Log.WARN, "fetch-error id=${handle.recordId} err=${t.javaClass.simpleName}")
                    deliver(handle, ThumbOutcome.Negative)
                }
            }
        }
    }

    /**
     * albumArt 先查后抓入口（spec D4 加分项不依赖）：一次小图 GET 走同池同缓存管线，
     * 命中即不触发 MMRetriever。albumArtUrl 非 http(s) → 恒占位（不进池）。
     */
    fun fetchFromAlbumArt(
        albumArtUrl: String,
        recordId: Long,
        identityKey: String,
        lastResUrl: String,
        callback: (ThumbRequestHandle, ThumbOutcome) -> Unit,
    ) {
        val handle = ThumbRequestHandle(recordId, CacheKey.sha256Hex(albumArtUrl))
        if (!isHttpUrl(albumArtUrl)) {
            logger.log(Log.INFO, "placeholder albumart id=$recordId src=${UrlRedactor.redact(albumArtUrl)}")
            callback(handle, ThumbOutcome.PermanentPlaceholder)
            return
        }
        // I-2 同键去重（albumArt 与首帧共缓存键，两入口互通联表）
        if (joinInFlight(identityKey, lastResUrl, handle, callback)) return
        startPrimary(identityKey, lastResUrl, handle, callback) { deliver ->
            executor.submit {
                try {
                    orchestrateAlbumArt(handle, albumArtUrl, identityKey, lastResUrl, deliver)
                } catch (t: Throwable) {
                    logger.log(Log.WARN, "albumart-error id=${handle.recordId} err=${t.javaClass.simpleName}")
                    deliver(handle, ThumbOutcome.Negative)
                }
            }
        }
    }

    /** 仅测试/进程退出路径调用。 */
    fun shutdown() {
        executor.shutdown()
        cooldown.clear()
        inFlight.clear()
    }

    // ------------------------------------------------------------ 编排实现

    private fun orchestrateFrame(
        handle: ThumbRequestHandle,
        identityKey: String,
        lastResUrl: String,
        callback: (ThumbRequestHandle, ThumbOutcome) -> Unit,
    ) {
        val key = CacheKey.from(identityKey, lastResUrl)
        val cached = cache.get(key)
        if (cached != null) {
            logger.log(Log.INFO, "cache-hit id=${handle.recordId}")
            callback(handle, ThumbOutcome.Frame(cached))
            return
        }
        if (cache.isNegative(key)) {
            enterCooldown(key)
            logger.log(Log.INFO, "negative-hit disk id=${handle.recordId}")
            callback(handle, ThumbOutcome.Negative)
            return
        }
        if (cooldownHit(key)) {
            logger.log(Log.INFO, "negative-hit cooldown id=${handle.recordId}")
            callback(handle, ThumbOutcome.Negative)
            return
        }
        logger.log(Log.INFO, "fetch-start id=${handle.recordId} url=${UrlRedactor.redact(lastResUrl)}")
        val headers = buildHeaders(lastResUrl)
        executor.executeFrame(
            timeoutMs,
            task = { frameSource.grab(lastResUrl, headers) },
            onDone = { bmp ->
                if (bmp != null) {
                    cache.put(key, bmp)
                    logger.log(Log.INFO, "fetch-done id=${handle.recordId}")
                    callback(handle, ThumbOutcome.Frame(bmp))
                } else {
                    logger.log(Log.WARN, "fetch-fail id=${handle.recordId} reason=empty-frame")
                    failNegative(key, handle, callback)
                }
            },
            onTimeout = {
                logger.log(Log.WARN, "timeout-orphan id=${handle.recordId} url=${UrlRedactor.redact(lastResUrl)}")
                failNegative(key, handle, callback)
            },
            onError = { e ->
                logger.log(Log.WARN, "fetch-fail id=${handle.recordId} err=${UrlRedactor.redact(e.message ?: "")}")
                failNegative(key, handle, callback)
            },
        )
    }

    private fun orchestrateAlbumArt(
        handle: ThumbRequestHandle,
        albumArtUrl: String,
        identityKey: String,
        lastResUrl: String,
        callback: (ThumbRequestHandle, ThumbOutcome) -> Unit,
    ) {
        // 缓存键仍挂源记录双键（albumArt 与首帧同管线互替；lastResUrl 为校验键）
        val key = CacheKey.from(identityKey, lastResUrl)
        val cached = cache.get(key)
        if (cached != null) {
            logger.log(Log.INFO, "cache-hit albumart id=${handle.recordId}")
            callback(handle, ThumbOutcome.Frame(cached))
            return
        }
        if (cache.isNegative(key)) {
            enterCooldown(key)
            logger.log(Log.INFO, "negative-hit disk albumart id=${handle.recordId}")
            callback(handle, ThumbOutcome.Negative)
            return
        }
        if (cooldownHit(key)) {
            logger.log(Log.INFO, "negative-hit cooldown albumart id=${handle.recordId}")
            callback(handle, ThumbOutcome.Negative)
            return
        }
        logger.log(Log.INFO, "albumart-start id=${handle.recordId} url=${UrlRedactor.redact(albumArtUrl)}")
        val headers = buildHeaders(albumArtUrl)
        executor.executeFrame(
            timeoutMs,
            task = { imageLoader.load(albumArtUrl, headers) },
            onDone = { bmp ->
                if (bmp != null) {
                    cache.put(key, bmp)
                    logger.log(Log.INFO, "albumart-done id=${handle.recordId}")
                    callback(handle, ThumbOutcome.Frame(bmp))
                } else {
                    logger.log(Log.WARN, "albumart-fail id=${handle.recordId}")
                    failNegative(key, handle, callback)
                }
            },
            onTimeout = {
                logger.log(Log.WARN, "timeout-orphan albumart id=${handle.recordId} url=${UrlRedactor.redact(albumArtUrl)}")
                failNegative(key, handle, callback)
            },
            onError = { e ->
                logger.log(Log.WARN, "albumart-fail id=${handle.recordId} err=${UrlRedactor.redact(e.message ?: "")}")
                failNegative(key, handle, callback)
            },
        )
    }

    /** 负缓存两层写入（盘 marker + 进程内冷却）+ NEGATIVE 回执。 */
    private fun failNegative(
        key: CacheKey,
        handle: ThumbRequestHandle,
        callback: (ThumbRequestHandle, ThumbOutcome) -> Unit,
    ) {
        enterCooldown(key)
        cache.putNegative(key, "fetch-fail@${handle.recordId}")
        callback(handle, ThumbOutcome.Negative)
    }

    // ------------------------------------------------------------ in-flight 去重（T4 ②席 I-2 清偿）

    /** 在途联表：回执=(各自请求句柄, 回调) 对；closed=已收口（派发中/已派发完）。 */
    internal class JoinList {
        val entries = ArrayList<Pair<ThumbRequestHandle, ThumbCallback>>()
        var closed = false
    }

    /** 同键在途联表挂靠（joiner 携自身 handle——绑 id 核对各归其主）；挂靠成功 true。 */
    private fun joinInFlight(
        identityKey: String,
        lastResUrl: String,
        handle: ThumbRequestHandle,
        callback: ThumbCallback,
    ): Boolean {
        val existing = inFlight[CacheKey.from(identityKey, lastResUrl).entryName()] ?: return false
        return tryJoin(existing, handle, callback)
    }

    /** 落主请求：putIfAbsent 竞胜投池（start 收 ThumbCallback，编排回执转联表派发）。 */
    private fun startPrimary(
        identityKey: String,
        lastResUrl: String,
        handle: ThumbRequestHandle,
        callback: ThumbCallback,
        start: (ThumbCallback) -> Unit,
    ) {
        val key = CacheKey.from(identityKey, lastResUrl).entryName()
        while (true) {
            val fresh = JoinList()
            synchronized(fresh) { fresh.entries.add(handle to callback) }
            val raced = inFlight.putIfAbsent(key, fresh)
            if (raced != null) {
                if (tryJoin(raced, handle, callback)) return
                continue // raced 已收口（派发窗口）：重试——此际缓存多半已 put，编排侧快速收敛
            }
            val deliverOnce: ThumbCallback = { _, outcome -> deliverJoinList(key, fresh, outcome) }
            try {
                start(deliverOnce)
            } catch (t: Throwable) {
                deliverJoinList(key, fresh, ThumbOutcome.Negative)
                throw t
            }
            return
        }
    }

    private fun tryJoin(list: JoinList, handle: ThumbRequestHandle, callback: ThumbCallback): Boolean {
        synchronized(list) {
            if (list.closed) return false
            list.entries.add(handle to callback)
            return true
        }
    }

    /** 联表派发：先原子摘 map（identity 校验防误摘新主请求）→ closed 幂等收口 → 全量回执。 */
    internal fun deliverJoinList(key: String, list: JoinList, outcome: ThumbOutcome) {
        inFlight.remove(key, list)
        val targets = synchronized(list) {
            if (list.closed) return
            list.closed = true
            list.entries.toList()
        }
        for ((h, cb) in targets) cb(h, outcome)
    }

    // ------------------------------------------------------------ 冷却层（进程内 5min）

    private fun cooldownHit(key: CacheKey): Boolean {
        val ts = cooldown[key.resHash] ?: return false
        return System.currentTimeMillis() - ts < COOLDOWN_MS
    }

    private fun enterCooldown(key: CacheKey) {
        cooldown[key.resHash] = System.currentTimeMillis()
    }

    // ------------------------------------------------------------ 凭据注入

    /**
     * headers 拼装：UA 恒带（`ExoPlayerPort.SPOOFED_USER_AGENT` 引用，国内 CDN UA 校验
     * 拒流坑同款）；Basic 直拼；Digest 先 probe 401 challenge 再拼 response 头（一次
     * 额外往返可接受——缩略图低频后台动作，spec §1.4）。
     */
    internal fun buildHeaders(url: String): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = ExoPlayerPort.SPOOFED_USER_AGENT
        val auth = authProvider.authFor(url)
        if (auth !is ThumbAuth.None && !DlnaBrowser.isAllowedDlnaMediaUrl(url)) {
            logger.log(Log.WARN, "auth suppressed for disallowed url=${UrlRedactor.redact(url)}")
            return h
        }
        when (auth) {
            is ThumbAuth.Basic -> h["Authorization"] = basicAuthorization(auth.user, auth.pass)
            is ThumbAuth.Digest -> h.putAll(digestProbeHeaders(url, auth.user, auth.pass))
            ThumbAuth.None -> Unit
        }
        return h
    }

    /**
     * HTTP Basic 直拼（纯函数；UTF-8 编码——对齐 app 层 DigestAuth Basic 兜底惯例，
     * RFC 7617 编码未定处的现代服务端主流选择）。
     */
    internal fun basicAuthorization(user: String, pass: String): String =
        "Basic " + io.easebeam.app.compat.Rfc4648Base64.encode(
            "$user:$pass".toByteArray(Charsets.UTF_8),
        )

    /**
     * Digest 纯拼装薄委托（domain [DigestAuthCore.header] 复用，非第二实现；单测纯面）。
     * 引号去引号由挑战解析侧负责（对齐 DigestAuth 职责边界注释）。
     */
    internal fun digestAuthorization(
        username: String,
        password: String,
        method: String,
        uri: String,
        realm: String,
        nonce: String,
        qop: String?,
        nc: Int,
        cnonce: String,
        opaque: String?,
    ): String = DigestAuthCore.header(
        username, password, method, uri, realm, nonce, qop, nc, cnonce, opaque,
    )

    /**
     * Digest probe（网络面，非单测范围）：一次 GET 经 [DigestAuth]（OkHttp
     * Authenticator，绑定初始同源）自动应答 401 challenge——终态响应请求上的
     * Authorization 头即为 MMRetriever 可复用的凭据头（method/uri 与首帧 GET 同型）。
     * 禁用自动重定向，仅手动跟随最多 3 跳同源无降级重定向，防凭据跨源/降级泄露。
     * 401 终态=凭据失败，不带残缺凭据头。
     */
    private fun digestProbeHeaders(url: String, user: String, pass: String): Map<String, String> {
        return try {
            val origin = url.toHttpUrlOrNull() ?: return emptyMap()
            val client = sharedProbeClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .authenticator(DigestAuth(user, pass, allowedOrigin = url))
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            var currentUrl: HttpUrl = origin
            var hops = 0
            while (hops <= MAX_DIGEST_REDIRECTS) {
                val req = Request.Builder().url(currentUrl)
                    .header("User-Agent", ExoPlayerPort.SPOOFED_USER_AGENT).build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code in REDIRECT_STATUSES) {
                        if (hops >= MAX_DIGEST_REDIRECTS) return emptyMap()
                        val location = resp.header("Location")?.trim() ?: return emptyMap()
                        val nextUrl = currentUrl.resolve(location) ?: return emptyMap()
                        if (!isSameOrigin(origin, nextUrl)) return emptyMap()
                        currentUrl = nextUrl
                        hops++
                    } else {
                        if (!isSameOrigin(origin, resp.request.url)) return emptyMap()
                        val auth = resp.request.header("Authorization")
                        return if (resp.code == 401 || auth == null) emptyMap()
                        else mapOf("Authorization" to auth)
                    }
                }
            }
            emptyMap()
        } catch (e: Exception) {
            logger.log(Log.WARN, "digest probe fail: ${UrlRedactor.redact(e.message ?: "")}")
            emptyMap()
        }
    }

    private fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    // ------------------------------------------------------------ 源形态分派（纯面）

    internal enum class SourceKind { FETCHABLE, CACHE_ONLY, PLACEHOLDER }

    /**
     * 源形态分派（纯函数）：
     * - 音频（mime 或扩展名）→ PLACEHOLDER（恒占位）；
     * - http(s) 非音频 → FETCHABLE（查缓存 + 网络首帧抓取）；
     * - 其余（`lan://` / 相对 SMB 路径等）→ CACHE_ONLY（仅查盘上播中帧回填缓存，不抓网不写 .neg）。
     */
    internal fun classifySource(url: String, mimeType: String): SourceKind {
        if (mimeType.isNotBlank() && mimeType.trim().lowercase().startsWith("audio/")) {
            return SourceKind.PLACEHOLDER
        }
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        if (AUDIO_EXTENSIONS.any { path.endsWith(it) }) return SourceKind.PLACEHOLDER
        return if (isHttpUrl(url)) SourceKind.FETCHABLE else SourceKind.CACHE_ONLY
    }

    private fun isHttpUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    // ------------------------------------------------------------ 生命周期

    fun release() {
        executor.shutdown()
        cooldown.clear()
        inFlight.clear()
    }

    companion object {
        /** 共享连接池/调度器：Digest probe 通过 newBuilder() 派生，避免每次新建线程池（B-08）。 */
        private val sharedProbeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        /** 进程内负缓存冷却窗口（spec §1.1 两层模型：5min）。 */
        const val COOLDOWN_MS: Long = 5L * 60 * 1000

        private const val MAX_DIGEST_REDIRECTS = 3
        private val REDIRECT_STATUSES = setOf(300, 301, 302, 303, 307, 308)

        /** 音频诚实边界扩展名（URL 侧兜底；mime 侧优先）。 */
        private val AUDIO_EXTENSIONS =
            arrayOf(".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus", ".wma")
    }
}

/**
 * 生产首帧抓取内核（MMRetriever `setDataSource(url, headers)`，spec §1.1-②）：
 * OPTION_CLOSEST_SYNC 最近关键帧（避免精确帧额外 seek 解码）；短边 ≤480px 由
 * [ThumbnailCache.encodeJpeg] 的 scaleShortSide 在 put 落盘时手工
 * `Bitmap.createScaledBitmap` 收敛（compileSdk 34 stub 无 27+ 尺寸重载，见 grab 内注）。
 * 远端 setDataSource 有抛 IllegalArgumentException 个案史（调研 §1.1）——finally
 * release 三路径纪律封装于此：成功/异常/超时后自然终态均过 finally；MMRetriever
 * 使用限 API 21-28 兼容面（release() 非 close()）。
 */
internal object MmRetrieverFrameSource : ThumbnailFetcher.FrameSource {

    override fun grab(url: String, headers: Map<String, String>): Bitmap? {
        if (!DlnaBrowser.isAllowedDlnaMediaUrl(url)) {
            android.util.Log.w(
                ThumbnailFetcher.ThumbLogger.TAG,
                "frame grab rejected disallowed url: ${UrlRedactor.redact(url)}",
            )
            return null
        }
        val safeHeaders = HashMap(headers)
        val mr = MediaMetadataRetriever()
        try {
            mr.setDataSource(url, safeHeaders)
            // OPTION_CLOSEST_SYNC 最近关键帧（避免精确帧额外 seek 解码）。尺寸重载
            // (timeUs, option, w, h) 在 compileSdk 34 stub 已移除（API 28 起废弃）——
            // 统一两参全帧 + 短边 ≤480px 由 ThumbnailCache.put 编码期 scaleShortSide
            // 手工 createScaledBitmap 收敛（对齐 spec §1.1-② 21-26 手工缩放口径，全
            // API 段一致）
            return mr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (e: Exception) {
            android.util.Log.w(ThumbnailFetcher.ThumbLogger.TAG, "frame grab fail: ${UrlRedactor.redact(e.message ?: "")}")
            return null
        } finally {
            try {
                mr.release()
            } catch (ignored: Exception) {
                // release 兜底吞异常（三路径纪律：不得因 release 失败掩盖主路径结果）
            }
        }
    }
}

/**
 * 生产 albumArt 小图加载（一次 GET 走 OkHttp；UA/超时同源引用；跨协议重定向交由
 * 框架）。非 2xx / 解码失败 → null（负缓存由 Fetcher 落）。
 */
internal object OkHttpImageLoader : ThumbnailFetcher.ImageLoader {

    // I-4（T4 ②席清偿）：client 提升为 lazy 单例——连接池/线程池跨请求复用（原实现
    // 每请求 new OkHttpClient 各建连接池，albumArt 批量场景泄漏面）；超时参数不变。
    // Digest probe 侧（ThumbnailFetcher.digestProbeHeaders）独立 client 保留——probe
    // 需挂 Authenticator（与裸 load 语义不同），不并入本池。
    private val client: OkHttpClient by lazy {
        val timeoutMs = ExoPlayerPort.HTTP_TIMEOUT_MS.toLong()
        OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    override fun load(url: String, headers: Map<String, String>): Bitmap? = try {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                null
            } else {
                val body = resp.body ?: return@use null
                if (body.contentLength() > MAX_ALBUM_ART_BYTES) {
                    android.util.Log.w(
                        ThumbnailFetcher.ThumbLogger.TAG,
                        "albumart rejected: contentLength=${body.contentLength()} > $MAX_ALBUM_ART_BYTES",
                    )
                    return@use null
                }
                val bytes = body.byteStream().use { readBytesCapped(it, MAX_ALBUM_ART_BYTES) }
                    ?: run {
                        android.util.Log.w(
                            ThumbnailFetcher.ThumbLogger.TAG,
                            "albumart rejected: body exceeds $MAX_ALBUM_ART_BYTES bytes",
                        )
                        return@use null
                    }
                decodeSampled(bytes, MAX_ALBUM_ART_DIM)
            }
        }
    } catch (e: Exception) {
        android.util.Log.w(ThumbnailFetcher.ThumbLogger.TAG, "albumart load fail: ${UrlRedactor.redact(e.message ?: "")}")
        null
    }

    internal const val MAX_ALBUM_ART_BYTES = 4 * 1024 * 1024
    internal const val MAX_ALBUM_ART_DIM = 960

    internal fun readBytesCapped(stream: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun computeInSampleSize(outWidth: Int, outHeight: Int, maxDim: Int): Int {
        var sample = 1
        if (outWidth <= 0 || outHeight <= 0 || maxDim <= 0) return sample
        while (outWidth / sample > maxDim || outHeight / sample > maxDim) {
            sample *= 2
        }
        return sample
    }

    internal fun decodeSampled(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}

package io.easebeam.app.live.data

import android.util.Log
import io.easebeam.app.UrlRedactor
import io.easebeam.app.live.model.LiveErrorCode
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.LiveParseOutcome
import io.easebeam.app.live.parse.LiveSourceParser
import io.easebeam.app.live.parse.LiveSourceValidator
import io.easebeam.app.live.parse.ParsedLiveSource
import io.easebeam.app.live.port.HeaderPlan
import io.easebeam.app.live.port.HttpHeaderPlan
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** 源/EPG 安全拉取结果（spec A1.5 接口）。 */
sealed class FetchOutcome {
    data class Ok(val bytes: ByteArray, val finalUrl: String) : FetchOutcome()
    data class Error(val code: LiveErrorCode, val httpStatus: Int? = null) : FetchOutcome()
}

/** 订阅源拉取 + 解析结果（spec A1.5 接口）。 */
sealed class SourceFetchOutcome {
    data class Success(val parsed: ParsedLiveSource, val finalUrl: String) : SourceFetchOutcome()
    data class Error(val code: LiveErrorCode, val httpStatus: Int? = null) : SourceFetchOutcome()
}

/** EPG 流式拉取 + 消费结果（A-6：避免将 64MB 解压体完整双缓冲入堆）。 */
sealed class EpgStreamOutcome<out T> {
    data class Ok<T>(val value: T, val finalUrl: String) : EpgStreamOutcome<T>()
    data class Error(val code: LiveErrorCode, val httpStatus: Int? = null) : EpgStreamOutcome<Nothing>()
}

/**
 * 直播源/EPG 安全拉取（spec §2.1/§2.5/§4.1/§6，L-A1-4）：
 * - OkHttp 4.12.0 默认超时 8s connect/read、关自动重定向，手动最多 3 跳，每跳严格校验
 *   scheme ∈ {http,https} 与字面 host（`LiveSourceValidator.isRejectedHost`；拒 loopback/
 *   `0.0.0.0`/numeric-like，允许 LAN/私网；不做 DNS 解析后校验，信任系统 DNS）；
 * - 请求头按 `HttpHeaderPlan`（订阅 `forSourceFetch`；EPG `forEpgFetch`），并强制
 *   `Accept-Encoding: identity` 关闭 OkHttp 透明 gzip；
 * - 响应流式计数限长：订阅解压后 ≤8MB（原始响应亦 ≤8MB）；EPG 压缩体 ≤8MB、解压后
 *   流式 ≤64MB；`Content-Encoding: gzip` 或体魔数 `1f 8b` 仅解压一次；
 * - 订阅解析走 `LiveSourceParser.parse`（`#EXT-X-`→SINGLE_STREAM 等错误码透传）；
 *   FongMi `NeedForward` 用同一 fetcher 二次拉取（同头/同限长/重定向校验）并按 depth=1
 *   解析（二次 JSON 一律 UNSUPPORTED_FORMAT）；合法 `epgHint` 去重合并进
 *   `ParsedLiveSource.epgSuggestions` 置首（供表单预填，不发起 EPG 请求）；
 * - 日志一律经 `UrlRedactor.redact`，不输出完整查询串/凭据。
 *
 * 线程模型：调用方在单一 IO 线程串行调用；本类无可变共享状态。
 */
class LiveFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, SECONDS)
        .readTimeout(8, SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
    private val maxSourceBytes: Long = 8L * 1024 * 1024,
    private val maxEpgRawBytes: Long = 8L * 1024 * 1024,
    private val maxEpgDecodedBytes: Long = 64L * 1024 * 1024,
) {

    /**
     * 有效客户端：无论注入 client 是否开启自动重定向，都强制关闭跟随，确保手动逐跳校验
     * 与 3 跳上限始终生效（保留注入的 DNS/超时/拦截器配置）。
     */
    private val effectiveClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * 拉取并解析订阅源：校验 `source.url`（失败 INVALID_URL）→ 拉取（重定向/gzip/限长）→
     * 解析；FongMi 一层转发以同一请求头二次拉取并 `depth=1` 解析，成功返回二次响应的最终 URL。
     */
    fun fetchSource(source: LiveSource): SourceFetchOutcome {
        val initialUrl = source.url
        if (!LiveSourceValidator.validateSourceUrl(initialUrl)) {
            Log.w(TAG, "source url rejected url=${UrlRedactor.redact(initialUrl)}")
            return SourceFetchOutcome.Error(LiveErrorCode.INVALID_URL)
        }
        val plan = HttpHeaderPlan.forSourceFetch(source)
        return when (val result = fetchBytes(initialUrl, plan, maxSourceBytes, maxSourceBytes, isEpg = false)) {
            is FetchResult.Error -> SourceFetchOutcome.Error(result.code, result.httpStatus)
            is FetchResult.Ok -> parseSource(result.bytes, result.finalUrl, depth = 0, plan = result.effectivePlan)
        }
    }

    /**
     * 流式拉取 EPG（A-6）：在响应流上直接完成原始字节限长 + 单次 gzip 解压 + 解压后限长，
     * 交给 [consumer] 边读边解析，避免在堆中构造整包 ByteArray 或双缓冲。
     */
    fun <T> fetchEpgStream(
        source: LiveSource,
        consumer: (InputStream, String) -> T,
    ): EpgStreamOutcome<T> {
        val initialUrl = source.epgUrl
        if (initialUrl == null || !LiveSourceValidator.validateEpgUrl(initialUrl)) {
            Log.w(TAG, "epg url rejected url=${UrlRedactor.redact(initialUrl.orEmpty())}")
            return EpgStreamOutcome.Error(LiveErrorCode.INVALID_URL)
        }
        val plan = HttpHeaderPlan.forEpgFetch(source)
        return fetchStream(
            initialUrl = initialUrl,
            plan = plan,
            maxRawBytes = maxEpgRawBytes,
            maxDecodedBytes = maxEpgDecodedBytes,
            isEpg = true,
            consumer = consumer,
        )
    }

    /**
     * 拉取 EPG 原始响应体：校验 `source.epgUrl`（失败 INVALID_URL）→ 按 `forEpgFetch` 头
     * 拉取；压缩体 ≤[maxEpgRawBytes]、解压流式 ≤[maxEpgDecodedBytes]（gzip 头/魔数仅解压一次）。
     * 不解析 XML（B.1 EpgParser 承接）。
     */
    fun fetchEpg(source: LiveSource): FetchOutcome {
        val initialUrl = source.epgUrl
        if (initialUrl == null || !LiveSourceValidator.validateEpgUrl(initialUrl)) {
            Log.w(TAG, "epg url rejected url=${UrlRedactor.redact(initialUrl.orEmpty())}")
            return FetchOutcome.Error(LiveErrorCode.INVALID_URL)
        }
        val plan = HttpHeaderPlan.forEpgFetch(source)
        return when (
            val result = fetchBytes(
                initialUrl,
                plan,
                maxEpgRawBytes,
                maxEpgDecodedBytes,
                isEpg = true,
            )
        ) {
            is FetchResult.Error -> FetchOutcome.Error(result.code, result.httpStatus)
            is FetchResult.Ok -> FetchOutcome.Ok(result.bytes, result.finalUrl)
        }
    }

    private fun parseSource(
        bytes: ByteArray,
        finalUrl: String,
        depth: Int,
        plan: HeaderPlan,
        forwardEpgHint: String? = null,
    ): SourceFetchOutcome = when (
        val parsed = LiveSourceParser.parse(bytes, depth, onDroppedHeader = droppedHeaderLogger)
    ) {
        is LiveParseOutcome.Success -> {
            val base = parsed.value
            val merged = mergeEpgSuggestions(base.epgSuggestions, forwardEpgHint)
            val value = if (merged == base.epgSuggestions) {
                base
            } else {
                base.copy(epgSuggestions = merged)
            }
            SourceFetchOutcome.Success(value, finalUrl)
        }
        is LiveParseOutcome.Error -> {
            Log.w(TAG, "source parse failed code=${parsed.code} url=${UrlRedactor.redact(finalUrl)}")
            SourceFetchOutcome.Error(parsed.code)
        }
        is LiveParseOutcome.NeedForward -> {
            if (depth > 0) {
                SourceFetchOutcome.Error(LiveErrorCode.UNSUPPORTED_FORMAT)
            } else {
                val forwardUrl = parsed.url
                if (!LiveSourceValidator.validateSourceUrl(forwardUrl)) {
                    Log.w(TAG, "forward url rejected url=${UrlRedactor.redact(forwardUrl)}")
                    SourceFetchOutcome.Error(LiveErrorCode.INVALID_URL)
                } else {
                    Log.d(TAG, "fongmi forward url=${UrlRedactor.redact(forwardUrl)}")
                    val forwardPlan = if (HttpHeaderPlan.isSameOrigin(finalUrl, forwardUrl)) {
                        plan
                    } else {
                        HttpHeaderPlan.filterSafeCrossOriginHeaders(plan)
                    }
                    when (
                        val second = fetchBytes(
                            forwardUrl,
                            forwardPlan,
                            maxSourceBytes,
                            maxSourceBytes,
                            isEpg = false,
                        )
                    ) {
                        is FetchResult.Error -> SourceFetchOutcome.Error(second.code, second.httpStatus)
                        is FetchResult.Ok -> parseSource(
                            second.bytes,
                            second.finalUrl,
                            depth = 1,
                            plan = forwardPlan,
                            forwardEpgHint = parsed.epgHint,
                        )
                    }
                }
            }
        }
    }

    /**
     * 合并 FongMi 转发 `epg` 提示：仅接受通过 `validateEpgUrl` 的 URL，去重后置首
     * （表单预填取第一个 URL），并保留二次订阅源自身的 suggestions 顺序。
     */
    private fun mergeEpgSuggestions(existing: List<String>, hint: String?): List<String> {
        if (hint == null || !LiveSourceValidator.validateEpgUrl(hint)) return existing
        val merged = LinkedHashSet<String>(existing.size + 1)
        merged.add(hint)
        merged.addAll(existing)
        return merged.toList()
    }

    // ---------------------------------------------------------------- HTTP 拉取（重定向/限长/gzip）

    private fun fetchBytes(
        initialUrl: String,
        plan: HeaderPlan,
        maxRawBytes: Long,
        maxDecodedBytes: Long,
        isEpg: Boolean,
    ): FetchResult {
        var effectivePlan = plan
        return when (
            val outcome = fetchStream(
                initialUrl = initialUrl,
                plan = plan,
                maxRawBytes = maxRawBytes,
                maxDecodedBytes = maxDecodedBytes,
                isEpg = isEpg,
                onEffectivePlan = { effectivePlan = it },
            ) { decodedStream, _ ->
                readStreamBytes(decodedStream, maxDecodedBytes)
            }
        ) {
            is EpgStreamOutcome.Error -> FetchResult.Error(outcome.code, outcome.httpStatus)
            is EpgStreamOutcome.Ok -> FetchResult.Ok(outcome.value, outcome.finalUrl, effectivePlan)
        }
    }

    private fun <T> fetchStream(
        initialUrl: String,
        plan: HeaderPlan,
        maxRawBytes: Long,
        maxDecodedBytes: Long,
        isEpg: Boolean,
        onEffectivePlan: (HeaderPlan) -> Unit = {},
        consumer: (InputStream, String) -> T,
    ): EpgStreamOutcome<T> {
        if (!LiveSourceValidator.validateSourceUrl(initialUrl)) {
            return EpgStreamOutcome.Error(LiveErrorCode.INVALID_URL)
        }
        Log.d(TAG, "fetch start url=${UrlRedactor.redact(initialUrl)}")
        var currentUrl = initialUrl
        var activePlan = plan
        var redirectsFollowed = 0

        while (true) {
            val request = try {
                buildRequest(currentUrl, activePlan)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "fetch url invalid url=${UrlRedactor.redact(currentUrl)}")
                return EpgStreamOutcome.Error(LiveErrorCode.INVALID_URL)
            }
            val response = try {
                effectiveClient.newCall(request).execute()
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "fetch timeout url=${UrlRedactor.redact(currentUrl)}")
                return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
            } catch (e: InterruptedIOException) {
                Log.w(TAG, "fetch timeout url=${UrlRedactor.redact(currentUrl)}")
                return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
            } catch (e: IOException) {
                Log.w(TAG, "fetch io failed (${e.javaClass.simpleName}) url=${UrlRedactor.redact(currentUrl)}")
                return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
            }

            try {
                val status = response.code
                if (status in REDIRECT_STATUSES) {
                    if (redirectsFollowed >= MAX_REDIRECTS) {
                        Log.w(TAG, "redirect limit exceeded url=${UrlRedactor.redact(currentUrl)}")
                        return EpgStreamOutcome.Error(LiveErrorCode.INVALID_URL)
                    }
                    val nextUrl = resolveRedirect(currentUrl, response.header("Location"))
                    if (nextUrl == null) {
                        Log.w(TAG, "redirect rejected url=${UrlRedactor.redact(currentUrl)}")
                        return EpgStreamOutcome.Error(LiveErrorCode.INVALID_URL)
                    }
                    if (!HttpHeaderPlan.isSameOrigin(currentUrl, nextUrl)) {
                        activePlan = HttpHeaderPlan.filterSafeCrossOriginHeaders(activePlan)
                    }
                    redirectsFollowed++
                    Log.d(TAG, "redirect hop=$redirectsFollowed to=${UrlRedactor.redact(nextUrl)}")
                    currentUrl = nextUrl
                    continue
                }
                if (status !in 200..299) {
                    Log.w(TAG, "http status=$status url=${UrlRedactor.redact(currentUrl)}")
                    return EpgStreamOutcome.Error(LiveErrorCode.HTTP_STATUS, status)
                }
                onEffectivePlan(activePlan)
                return consumeBody(response, currentUrl, maxRawBytes, maxDecodedBytes, isEpg, consumer)
            } finally {
                response.close()
            }
        }
    }

    private fun buildRequest(url: String, plan: HeaderPlan): Request {
        val builder = Request.Builder().url(url).get()
        for ((name, value) in plan.headers) {
            if (name.equals("User-Agent", ignoreCase = true)) continue
            if (name.equals("Accept-Encoding", ignoreCase = true)) continue
            builder.header(name, value)
        }
        builder.header("User-Agent", plan.userAgent)
        // 显式 identity：关闭 OkHttp 透明 gzip，由本类按头/魔数统一解压一次。
        builder.header("Accept-Encoding", "identity")
        return builder.build()
    }

    /**
     * 解析 Location：相对地址按当前 URL 解析；结果必须通过 `validateSourceUrl`
     * （http/https、严格字面 host 非 loopback/`0.0.0.0`/numeric-like、无空白/控制字符）。
     */
    private fun resolveRedirect(currentUrl: String, location: String?): String? {
        val raw = location?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            val candidate = URI(currentUrl).resolve(raw).toString()
            if (LiveSourceValidator.validateSourceUrl(candidate)) candidate else null
        } catch (e: Exception) {
            null
        }
    }

    private fun <T> consumeBody(
        response: Response,
        finalUrl: String,
        maxRawBytes: Long,
        maxDecodedBytes: Long,
        isEpg: Boolean,
        consumer: (InputStream, String) -> T,
    ): EpgStreamOutcome<T> {
        val bodyStream = response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
        val rawLimited = LimitedInputStream(bodyStream, maxRawBytes)
        val headerGzip = isGzipHeader(response)
        var gzipActive = false
        var buffered: BufferedInputStream? = null
        var decodedStream: InputStream? = null
        try {
            val bis = BufferedInputStream(rawLimited)
            buffered = bis
            val stream = if (headerGzip) {
                gzipActive = true
                LimitedInputStream(GZIPInputStream(bis), maxDecodedBytes)
            } else {
                bis.mark(2)
                val first = bis.read()
                val second = if (first >= 0) bis.read() else -1
                bis.reset()
                if (first == 0x1F && second == 0x8B) {
                    gzipActive = true
                    LimitedInputStream(GZIPInputStream(bis), maxDecodedBytes)
                } else {
                    LimitedInputStream(bis, maxDecodedBytes)
                }
            }
            decodedStream = stream
            val value = consumer(stream, finalUrl)
            return EpgStreamOutcome.Ok(value, finalUrl)
        } catch (e: SizeLimitExceededException) {
            return EpgStreamOutcome.Error(LiveErrorCode.TOO_LARGE)
        } catch (e: SocketTimeoutException) {
            return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
        } catch (e: InterruptedIOException) {
            return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
        } catch (e: ZipException) {
            return EpgStreamOutcome.Error(
                if (gzipActive) formatErrorCode(isEpg) else LiveErrorCode.CONNECT_TIMEOUT,
            )
        } catch (e: EOFException) {
            return EpgStreamOutcome.Error(
                if (gzipActive) formatErrorCode(isEpg) else LiveErrorCode.CONNECT_TIMEOUT,
            )
        } catch (e: IOException) {
            return EpgStreamOutcome.Error(LiveErrorCode.CONNECT_TIMEOUT)
        } finally {
            // 显式关闭 GZIPInputStream（end Inflater）及包装流；若构造 GZIPInputStream 抛异常，
            // 亦回退关闭 buffered/rawLimited。response 仍由 fetchStream finally 关闭。
            try {
                (decodedStream ?: buffered ?: rawLimited).close()
            } catch (_: IOException) {
            }
        }
    }

    private fun readStreamBytes(decodedStream: InputStream, maxDecodedBytes: Long): ByteArray {
        val initialChunkSize = minOf(BODY_CHUNK_MAX_BYTES, maxDecodedBytes.coerceAtLeast(1L)).toInt()
        val chunks = ArrayList<ByteArray>()
        var chunk = ByteArray(initialChunkSize)
        var chunkPos = 0
        var total = 0L
        while (true) {
            if (chunkPos == chunk.size) {
                chunks.add(chunk)
                val remaining = maxDecodedBytes - total
                val nextSize = if (remaining <= 0L) {
                    1 // 下一字节即触发超限判定
                } else {
                    minOf(BODY_CHUNK_MAX_BYTES, remaining).toInt()
                }
                chunk = ByteArray(nextSize)
                chunkPos = 0
            }
            val n = decodedStream.read(chunk, chunkPos, chunk.size - chunkPos)
            if (n < 0) break
            if (n == 0) continue
            if (total + n > maxDecodedBytes) throw SizeLimitExceededException()
            chunkPos += n
            total += n
        }
        return if (chunks.isEmpty() && chunkPos == chunk.size) {
            chunk
        } else {
            val out = ByteArray(total.toInt())
            var offset = 0
            for (i in chunks.indices) {
                val c = chunks[i]
                System.arraycopy(c, 0, out, offset, c.size)
                offset += c.size
                chunks[i] = EMPTY_BYTES // 尽早释放已拷贝分块引用
            }
            if (chunkPos > 0) System.arraycopy(chunk, 0, out, offset, chunkPos)
            chunks.clear()
            out
        }
    }

    private fun isGzipHeader(response: Response): Boolean =
        response.headers("Content-Encoding").any { value ->
            value.split(',').any { rawToken ->
                val token = rawToken.trim()
                token.equals("gzip", ignoreCase = true) || token.equals("x-gzip", ignoreCase = true)
            }
        }

    private fun formatErrorCode(isEpg: Boolean): LiveErrorCode =
        if (isEpg) LiveErrorCode.EPG_PARSE_FAILED else LiveErrorCode.UNSUPPORTED_FORMAT

    private val droppedHeaderLogger: (String, String) -> Unit = { name, reason ->
        Log.w(TAG, "header dropped name=${name.take(64)} reason=$reason")
    }

    private sealed class FetchResult {
        data class Ok(val bytes: ByteArray, val finalUrl: String, val effectivePlan: HeaderPlan) : FetchResult()
        data class Error(val code: LiveErrorCode, val httpStatus: Int? = null) : FetchResult()
    }

    private class SizeLimitExceededException : IOException()

    /** 原始流字节计数（压缩体/未压缩体原始上限）。 */
    private class LimitedInputStream(
        source: InputStream,
        private val limit: Long,
    ) : FilterInputStream(source) {
        private var count = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                count++
                if (count > limit) throw SizeLimitExceededException()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val n = super.read(b, off, len)
            if (n > 0) {
                count += n
                if (count > limit) throw SizeLimitExceededException()
            }
            return n
        }
    }

    private companion object {
        private const val TAG = "LiveFetcher"
        private const val MAX_REDIRECTS = 3
        private const val BODY_CHUNK_MAX_BYTES = 64L * 1024L
        private val EMPTY_BYTES = ByteArray(0)
        private val REDIRECT_STATUSES = setOf(300, 301, 302, 303, 307, 308)
    }
}

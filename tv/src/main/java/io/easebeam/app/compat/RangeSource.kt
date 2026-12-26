package io.easebeam.app.compat

import android.content.Context
import android.net.Uri
import io.easebeam.app.lan.LanPlaybackWiring
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** 兼容流式后端可用的源：随机读（索引解析） + 任意偏移顺序流（切片）。 */
interface StreamSource : RandomRange {
    fun openStream(offset: Long): InputStream
    fun close() = Unit
}

/**
 * 源解析（M11）：支持 `lan://`（复用 LanPlaybackWiring）、`file://` 与 `http(s)://`
 * （DLNA 投屏直链，要求服务端支持 HTTP Range 断点续读）。
 */
object StreamSources {

    @Throws(IOException::class)
    fun open(context: Context, uri: String): StreamSource {
        if (uri.indexOf('\u0000') >= 0) throw IOException("非法源 URI")
        val u = Uri.parse(uri)
        return when (u.scheme?.lowercase()) {
            "lan" -> LanStreamSource(context.applicationContext, uri)
            "http", "https" -> HttpStreamSource(uri)
            "file" -> {
                if (!u.authority.isNullOrEmpty()) throw IOException("file URI 不允许远程主机")
                val rawPath = u.path ?: throw IOException("file URI 缺路径")
                val file = File(rawPath).canonicalFile
                val normPath = file.path.replace('\\', '/').lowercase()
                if (normPath.startsWith("/proc/") ||
                    normPath.startsWith("/sys/") ||
                    normPath.startsWith("/dev/") ||
                    normPath.contains("/shared_prefs/") ||
                    normPath.contains("/databases/")
                ) {
                    throw IOException("拒绝访问受保护路径")
                }
                val dataDir = runCatching {
                    File(context.applicationInfo.dataDir).canonicalPath.replace('\\', '/').lowercase()
                }.getOrNull()
                val cacheDir = runCatching {
                    context.cacheDir.canonicalPath.replace('\\', '/').lowercase()
                }.getOrNull()
                if (dataDir != null && normPath.startsWith("$dataDir/") &&
                    (cacheDir == null || !normPath.startsWith("$cacheDir/"))
                ) {
                    throw IOException("拒绝访问应用私有目录")
                }
                if (!file.isFile) throw IOException("文件不存在")
                FileStreamSource(file)
            }
            else -> throw IOException("流式兼容后端不支持该源类型")
        }
    }
}

internal fun clampReadLength(size: Long, offset: Long, len: Int): Int {
    if (offset < 0L) throw IOException("offset must be >= 0: $offset")
    if (len < 0) throw IOException("len must be >= 0: $len")
    if (len == 0 || offset >= size) return 0
    return len.coerceAtMost((size - offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
}

internal fun skipFully(input: InputStream, offset: Long) {
    if (offset < 0L) throw IOException("offset must be >= 0: $offset")
    var remaining = offset
    while (remaining > 0L) {
        val skipped = input.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
            continue
        }
        if (input.read() == -1) break
        remaining -= 1L
    }
}

private class FileStreamSource(private val file: File) : StreamSource {
    private val raf = RandomAccessFile(file, "r")
    override val size: Long = raf.length()

    override fun readAt(offset: Long, dst: ByteArray, off: Int, len: Int): Int {
        val want = clampReadLength(size, offset, len)
        if (want == 0) return 0
        synchronized(raf) {
            raf.seek(offset)
            return raf.read(dst, off, want)
        }
    }

    override fun openStream(offset: Long): InputStream {
        if (offset < 0L) throw IOException("offset must be >= 0: $offset")
        val input = FileInputStream(file)
        try {
            skipFully(input, offset)
            return input
        } catch (t: Throwable) {
            runCatching { input.close() }
            throw t
        }
    }

    override fun close() {
        runCatching { raf.close() }
    }
}

private class LanStreamSource(private val context: Context, private val lanUri: String) : StreamSource {
    override val size: Long = LanPlaybackWiring.openStream(context, lanUri, 0).use { it.length }

    override fun readAt(offset: Long, dst: ByteArray, off: Int, len: Int): Int {
        val want = clampReadLength(size, offset, len)
        if (want == 0) return 0
        return LanPlaybackWiring.openStream(context, lanUri, offset).use { s ->
            var done = 0
            while (done < want) {
                val n = s.read(dst, off + done, want - done)
                if (n <= 0) break
                done += n
            }
            done
        }
    }

    override fun openStream(offset: Long): InputStream {
        if (offset < 0L) throw IOException("offset must be >= 0: $offset")
        return LanPlaybackWiring.openStream(context, lanUri, offset)
    }
}

/**
 * HTTP(S) Range 源（供 DLNA/投屏 HTTP 直链走 StreamCompatPlayer + 外置解码包）：
 * 拒绝非 http(s) 跳转，校验私网/回环或显式用户投屏地址；若服务端不支持 Range（206）则明确报错。
 */
internal class HttpStreamSource(private val url: String) : StreamSource {
    override val size: Long = probeSize()

    private fun probeSize(): Long {
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code == 206) {
                val range = resp.header("Content-Range")
                val total = parseContentRangeTotal(range)
                if (total != null && total > 0L) return total
                throw IOException("HTTP Content-Range 无效: $range")
            }
            if (code in 200..299) {
                throw IOException("HTTP 源不支持 Range 分段读取（返回 $code）")
            }
            throw IOException("HTTP 源探测失败（HTTP $code）")
        }
    }

    override fun readAt(offset: Long, dst: ByteArray, off: Int, len: Int): Int {
        val want = clampReadLength(size, offset, len)
        if (want == 0) return 0
        val end = offset + want - 1L
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=$offset-$end")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code != 206 && !(resp.code == 200 && offset == 0L)) {
                throw IOException("HTTP Range 读取失败（HTTP ${resp.code}）")
            }
            val body = resp.body ?: throw IOException("HTTP 响应体为空")
            val ins = body.byteStream()
            var done = 0
            while (done < want) {
                val n = ins.read(dst, off + done, want - done)
                if (n <= 0) break
                done += n
            }
            return done
        }
    }

    override fun openStream(offset: Long): InputStream {
        if (offset < 0L) throw IOException("offset must be >= 0: $offset")
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=$offset-")
            .get()
            .build()
        val resp = httpClient.newCall(req).execute()
        if (resp.code != 206 && !(resp.code == 200 && offset == 0L)) {
            val code = resp.code
            resp.close()
            throw IOException("HTTP Range 流打开失败（HTTP $code）")
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("HTTP 响应体为空")
        }
        val raw = body.byteStream()
        return object : InputStream() {
            override fun read(): Int = raw.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raw.read(b, off, len)
            override fun close() {
                runCatching { raw.close() }
                runCatching { resp.close() }
            }
        }
    }

    private companion object {
        val CONTENT_RANGE_RE = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

        val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val scheme = req.url.scheme.lowercase()
                if (scheme != "http" && scheme != "https") {
                    throw IOException("拒绝重定向至非 HTTP(S) 协议: $scheme")
                }
                chain.proceed(req)
            }
            .build()

        fun parseContentRangeTotal(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val m = CONTENT_RANGE_RE.find(header.trim()) ?: return null
            return m.groupValues[1].toLongOrNull()
        }
    }
}

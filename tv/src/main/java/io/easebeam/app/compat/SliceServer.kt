package io.easebeam.app.compat

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 本机切片 HTTP 服务器（127.0.0.1 动态端口）：把「EBML 头 + Info + Tracks + 原文件从
 * 目标关键帧 Cluster 到 EOF」作为 `video/x-matroska` 字节流提供给 HiPlayer（直通模式）。
 *
 * B-05：每实例生成 128-bit 随机 token，仅放行 `/<token>/slice.mkv`；未授权请求返回 403
 * 且仅关闭该未授权连接，不干扰活跃播放流。
 * VLC 只读一次（单个 Media），但为断线重连保留“新（已鉴权）连接关闭旧连接”语义。
 * 线程：accept 循环与连接处理各在后台线程；stop() 幂等并唤醒阻塞 accept。
 */
class SliceServer(
    private val source: StreamSource,
    private val header: ByteArray,
    private val clusterOffset: Long,
    /** 视频轨 TrackNumber（时间戳补偿改写用）。 */
    private val videoTrackNumber: Long = -1L,
    /** 视频相对音频后移毫秒数（蓝牙 A2DP 延迟补偿；0=不改写）。 */
    private val videoDelayMs: Int = 0,
    /** 内嵌字幕轨 TrackNumber（随视频一起后移 [subtitleDelayMs]；-1=无字幕轨）。 */
    private val subtitleTrackNumber: Long = -1L,
    /** 字幕相对音频后移毫秒数（与视频 BT 补偿对齐；0=不改写）。 */
    private val subtitleDelayMs: Int = 0,
) {
    private val activeLock = Any()
    private val tokenBytes: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }
    internal val token: String = tokenBytes.joinToString("") { "%02x".format(it) }
    private val expectedPathBytes: ByteArray = "/$token/slice.mkv".toByteArray(Charsets.US_ASCII)

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var connExecutor: ExecutorService? = null

    @Volatile
    private var stopped = false

    @Volatile
    private var activeClient: Socket? = null

    @Volatile
    private var activeStream: InputStream? = null

    @Volatile
    var port: Int = 0
        private set

    val url: String get() = "http://127.0.0.1:$port/$token/slice.mkv"

    fun start() {
        if (serverSocket != null) return
        val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(MAX_CONN_THREADS) { r ->
            Thread(r, "SliceServer-conn").apply { isDaemon = true }
        }
        serverSocket = ss
        connExecutor = pool
        port = ss.localPort
        acceptThread = Thread({
            while (!stopped) {
                val client = try { ss.accept() } catch (_: Throwable) { break }
                client.tcpNoDelay = true
                try {
                    pool.execute { serve(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }, "SliceServer-accept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "slice server on 127.0.0.1:$port cluster=$clusterOffset")
    }

    private fun serve(client: Socket) {
        var authorized = false
        try {
            client.soTimeout = HEADER_READ_TIMEOUT_MS
            val ins = client.getInputStream()
            val req = StringBuilder()
            var b: Int
            while (true) {
                b = ins.read()
                if (b < 0) break
                req.append(b.toChar())
                if (req.endsWith("\r\n\r\n")) break
                if (req.length > 8192) break
            }
            val firstLine = req.lineSequence().firstOrNull().orEmpty().trimEnd('\r')
            val parts = firstLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val reqPath = parts.getOrNull(1).orEmpty().substringBefore('?')
            val validMethod = method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)
            val validPath = MessageDigest.isEqual(reqPath.toByteArray(Charsets.US_ASCII), expectedPathBytes)
            val outs: OutputStream = client.getOutputStream()
            if (!validMethod || !validPath) {
                outs.write(FORBIDDEN_RESPONSE)
                outs.flush()
                return
            }
            authorized = true
            runCatching { client.soTimeout = 0 }
            val isHead = method.equals("HEAD", ignoreCase = true)
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/x-matroska\r\n" +
                "Accept-Ranges: none\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            outs.write(head.toByteArray(Charsets.US_ASCII))
            if (isHead) {
                outs.flush()
                return
            }
            // 最新已鉴权 GET 连接胜出：仅在此处替换并关闭旧连接与旧源流
            val (oldClient, oldStream) = synchronized(activeLock) {
                val oc = activeClient
                val os = activeStream
                activeClient = client
                activeStream = null
                oc to os
            }
            runCatching { oldStream?.close() }
            runCatching { oldClient?.close() }
            outs.write(header)
            outs.flush()
            // 可断线续读源：SMB 长连接中途可能抛 LanIoException（真机 4.5 分钟/580MB 实测），
            // 在网络层异常时按已消费字节偏移重开源流，对 VLC 表现为流无缝继续而不是 EOF。
            val src0 = ResumableStream(source, clusterOffset, shouldStop = { stopped })
            val isCurrent = synchronized(activeLock) {
                if (activeClient === client) {
                    activeStream = src0
                    true
                } else {
                    false
                }
            }
            if (!isCurrent) {
                runCatching { src0.close() }
                return
            }
            src0.use { src ->
                if ((videoDelayMs != 0 && videoTrackNumber > 0) ||
                    (subtitleDelayMs != 0 && subtitleTrackNumber > 0)
                ) {
                    MkvTimeShifter.copy(
                        src, outs,
                        videoTrack = videoTrackNumber, deltaMs = videoDelayMs,
                        subtitleTrack = subtitleTrackNumber, subtitleDeltaMs = subtitleDelayMs,
                    ) { stopped }
                } else {
                    val buf = ByteArray(64 * 1024)
                    while (!stopped) {
                        val n = src.read(buf)
                        if (n < 0) break
                        outs.write(buf, 0, n)
                        outs.flush()
                    }
                }
                Log.i(TAG, "slice stream done cluster=$clusterOffset delay=$videoDelayMs")
            }
        } catch (t: Throwable) {
            if (!stopped && authorized) Log.i(TAG, "slice conn end: ${t.javaClass.simpleName}")
        } finally {
            if (authorized) {
                synchronized(activeLock) {
                    if (activeClient === client) {
                        activeClient = null
                        activeStream = null
                    }
                }
            }
            runCatching { client.close() }
        }
    }

    fun stop() {
        stopped = true
        val (c, s) = synchronized(activeLock) {
            val oc = activeClient
            val os = activeStream
            activeClient = null
            activeStream = null
            oc to os
        }
        runCatching { s?.close() }
        runCatching { c?.close() }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        connExecutor?.shutdownNow()
        connExecutor = null
        Log.i(TAG, "slice server stopped port=$port")
    }

    private companion object {
        private const val TAG = "SliceServer"
        private const val MAX_CONN_THREADS = 4
        private const val HEADER_READ_TIMEOUT_MS = 5000
        private val FORBIDDEN_RESPONSE = (
            "HTTP/1.1 403 Forbidden\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
    }
}


/**
 * Matroska 流式时间戳补偿器（D-M10-12/13 蓝牙 A2DP 延迟补偿）：
 * 字节流级把视频轨 SimpleBlock/Block 的相对时间戳整体后移 [deltaMs]（元素与大小原样保留，
 * 流长度不变），从而让下游 HiPlayer 把画面推迟到与蓝牙音箱实际出声对齐。
 *
 * 只处理 Cluster / BlockGroup 递归结构里 trackNumber==[videoTrack] 的块；其余字节原样透传。
 */
internal object MkvTimeShifter {

    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val MAX_DEPTH = 32

    fun copy(
        src: InputStream,
        dst: OutputStream,
        videoTrack: Long,
        deltaMs: Int,
        subtitleTrack: Long = -1L,
        subtitleDeltaMs: Int = 0,
        shouldStop: () -> Boolean,
    ) {
        val r = Reader(src)
        val out = java.io.BufferedOutputStream(dst, 64 * 1024)
        try {
            while (!shouldStop()) {
                if (!copyElement(r, out, videoTrack, deltaMs, subtitleTrack, subtitleDeltaMs, depth = 0)) break
            }
            out.flush()
        } catch (t: IOException) {
            runCatching { out.flush() }
            throw t
        }
    }

    private fun copyElement(
        r: Reader,
        out: OutputStream,
        videoTrack: Long,
        deltaMs: Int,
        subtitleTrack: Long,
        subtitleDeltaMs: Int,
        depth: Int,
    ): Boolean {
        if (depth > MAX_DEPTH) {
            throw IOException("MKV nesting depth exceeded: $depth")
        }
        val idBytes = r.readId() ?: return false
        val sizeBytes = r.readVintBytes() ?: return false
        val id = decodeId(idBytes)
        val size = decodeSize(sizeBytes)
        out.write(idBytes)
        out.write(sizeBytes)
        when {
            id == ID_CLUSTER || id == ID_BLOCK_GROUP -> {
                if (size < 0) {
                    while (copyElement(r, out, videoTrack, deltaMs, subtitleTrack, subtitleDeltaMs, depth + 1)) { /* until EOF */ }
                } else {
                    if (size > Long.MAX_VALUE - r.pos) throw IOException("MKV element size overflow: $size")
                    val end = r.pos + size
                    while (r.pos < end) {
                        if (!copyElement(r, out, videoTrack, deltaMs, subtitleTrack, subtitleDeltaMs, depth + 1)) break
                    }
                }
            }
            id == ID_SIMPLE_BLOCK || id == ID_BLOCK -> {
                if (size < 0) return false
                patchBlock(r, out, size, videoTrack, deltaMs, subtitleTrack, subtitleDeltaMs)
            }
            else -> {
                if (size < 0) {
                    copyUntilEof(r, out)
                } else {
                    copyN(r, out, size)
                }
            }
        }
        return true
    }

    private fun patchBlock(
        r: Reader,
        out: OutputStream,
        size: Long,
        videoTrack: Long,
        deltaMs: Int,
        subtitleTrack: Long,
        subtitleDeltaMs: Int,
    ) {
        if (size < 3L) throw IOException("block too short: $size")
        val trackBytes = r.readVintBytes() ?: throw IOException("block track EOF")
        if (size < trackBytes.size + 2L) throw IOException("block header truncated: $size")
        val track = decodeSize(trackBytes)
        out.write(trackBytes)
        val ts0 = r.readByte()
        val ts1 = r.readByte()
        if (ts0 < 0 || ts1 < 0) throw IOException("block ts EOF")
        var ts = ((ts0 shl 8) or ts1).toShort().toInt()
        if (track == videoTrack && deltaMs != 0) {
            ts = (ts + deltaMs).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        } else if (subtitleTrack > 0 && track == subtitleTrack && subtitleDeltaMs != 0) {
            ts = (ts + subtitleDeltaMs).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        }
        out.write((ts shr 8) and 0xFF)
        out.write(ts and 0xFF)
        val rest = size - trackBytes.size - 2
        if (rest > 0) copyN(r, out, rest)
    }

    private fun copyN(r: Reader, out: OutputStream, n: Long) {
        val buf = ByteArray(64 * 1024)
        var left = n
        while (left > 0) {
            val want = minOf(left, buf.size.toLong()).toInt()
            val got = r.read(buf, want)
            if (got <= 0) throw IOException("unexpected EOF")
            out.write(buf, 0, got)
            left -= got
        }
    }

    private fun copyUntilEof(r: Reader, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val got = r.read(buf, buf.size)
            if (got <= 0) break
            out.write(buf, 0, got)
        }
    }

    private fun decodeId(b: ByteArray): Long {
        var v = 0L
        for (x in b) v = (v shl 8) or (x.toLong() and 0xFF)
        return v
    }

    private fun decodeSize(b: ByteArray): Long {
        if (b.isEmpty()) return -1
        val first = b[0].toInt() and 0xFF
        var len = 1
        var mask = 0x80
        while ((first and mask) == 0) { len++; mask = mask shr 1 }
        var v = (first and (mask - 1)).toLong()
        var allOnes = v == (mask - 1).toLong()
        for (i in 1 until b.size) {
            val x = b[i].toInt() and 0xFF
            v = (v shl 8) or x.toLong()
            if (x != 0xFF) allOnes = false
        }
        return if (allOnes) -1L else v
    }

    /** 带缓冲字节流读取器（pos 为已读绝对字节数）。 */
    private class Reader(private val ins: InputStream) {
        private val buf = ByteArray(64 * 1024)
        private var len = 0
        private var ptr = 0
        var pos: Long = 0
            private set

        private fun fill(): Boolean {
            if (ptr < len) return true
            val n = ins.read(buf)
            if (n <= 0) return false
            ptr = 0
            len = n
            return true
        }

        fun readByte(): Int {
            if (!fill()) return -1
            pos++
            return buf[ptr++].toInt() and 0xFF
        }

        fun read(dst: ByteArray, max: Int): Int {
            var done = 0
            while (done < max) {
                if (ptr >= len) {
                    if (done > 0) break
                    if (!fill()) return 0
                }
                val n = minOf(max - done, len - ptr)
                System.arraycopy(buf, ptr, dst, done, n)
                ptr += n
                done += n
                pos += n
            }
            return done
        }

        fun readId(): ByteArray? {
            val first = readByte()
            if (first < 0) return null
            var l = 1
            var mask = 0x80
            while ((first and mask) == 0) { l++; mask = mask shr 1 }
            if (l > 4) throw IOException("invalid EBML ID")
            val out = ByteArray(l)
            out[0] = first.toByte()
            for (i in 1 until l) {
                val b = readByte()
                if (b < 0) throw IOException("EOF in EBML ID")
                out[i] = b.toByte()
            }
            return out
        }

        fun readVintBytes(): ByteArray? {
            val first = readByte()
            if (first < 0) return null
            if (first == 0) throw IOException("invalid EBML size")
            var l = 1
            var mask = 0x80
            while ((first and mask) == 0) { l++; mask = mask shr 1 }
            if (l > 8) throw IOException("invalid EBML size")
            val out = ByteArray(l)
            out[0] = first.toByte()
            for (i in 1 until l) {
                val b = readByte()
                if (b < 0) throw IOException("EOF in EBML size")
                out[i] = b.toByte()
            }
            return out
        }
    }
}


/**
 * 源流断线续读包装：记录已消费字节位置，底层 read 抛 IOException（SMB 连接中断等）时
 * 关闭旧流、退避后从 `startOffset + consumed` 重开源流重试；重试耗尽才向上抛错。
 */
internal class ResumableStream(
    private val source: StreamSource,
    private val startOffset: Long,
    private val maxRetries: Int = 8,
    private val shouldStop: () -> Boolean = { false },
) : InputStream() {
    private val streamLock = Any()
    @Volatile
    private var inner: InputStream? = null
    @Volatile
    private var closed = false
    private var pos: Long = 0

    private fun current(): InputStream {
        synchronized(streamLock) {
            if (closed || shouldStop()) throw IOException("stream stopped")
            inner?.let { return it }
        }
        val opened = source.openStream(startOffset + pos)
        val accepted = synchronized(streamLock) {
            if (closed || shouldStop()) {
                false
            } else {
                inner = opened
                true
            }
        }
        if (!accepted) {
            runCatching { opened.close() }
            throw IOException("stream stopped")
        }
        return opened
    }

    private fun resetWithBackoff(failures: Int) {
        val old = synchronized(streamLock) {
            val s = inner
            inner = null
            s
        }
        runCatching { old?.close() }
        try {
            Thread.sleep(minOf(200L * failures, 2000L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        var failures = 0
        while (true) {
            if (closed || shouldStop()) throw IOException("stream stopped")
            try {
                val n = current().read(b, off, len)
                if (n > 0) pos += n
                return n
            } catch (e: IOException) {
                if (closed || shouldStop()) throw e
                failures++
                if (failures > maxRetries) throw IOException("source read failed after $failures retries", e)
                Log.w("SliceServer", "source read error (${e.javaClass.simpleName}), reopen at +$pos retry=$failures")
                resetWithBackoff(failures)
            }
        }
    }

    override fun close() {
        val old = synchronized(streamLock) {
            closed = true
            val s = inner
            inner = null
            s
        }
        runCatching { old?.close() }
    }
}

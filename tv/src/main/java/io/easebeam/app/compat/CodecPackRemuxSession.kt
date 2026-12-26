package io.easebeam.app.compat

import android.util.Log
import io.easebeam.app.codec.CodecPackSession
import io.easebeam.app.lan.LanInputStream
import io.easebeam.app.lan.LanPlaybackWiring
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通用容器 / 纯音频外置解码包转封装桥（支持 AVI / ASF / WMV / WMA / APE / WavPack / TTA 等）。
 *
 * 数据流（全部限本机回环 `127.0.0.1`，随机一次性 token 常量时间验签）：
 *   源（lan:// 或 http(s)://） -> inServer -> CodecPackSession.remuxToMkv -> outServer
 *   -> httpServer (`http://127.0.0.1:<port>/<token>/remux.mkv`) -> ExoPlayer
 *
 * 零捆绑 FFmpeg 二进制：仅在用户安装并信任支持 `remuxToMkv` 的 `io.easebeam.codec` 时启用。
 */
class CodecPackRemuxSession private constructor(
    private val appContext: android.content.Context,
    private val session: CodecPackSession,
    private val uri: String,
    private val headers: Map<String, String>,
    private val inServer: ServerSocket,
    private val outServer: ServerSocket,
    private val httpServer: ServerSocket,
    private val bridgeToken: String,
    private val httpToken: String,
) : AutoCloseable {
    private val httpPath: String = "/$httpToken/remux.mkv"
    private val httpPort: Int = httpServer.localPort
    val playbackUrl: String = "http://127.0.0.1:$httpPort/$httpToken/remux.mkv"
    private val closed = AtomicBoolean(false)
    private val outReady = CountDownLatch(1)
    @Volatile private var bridgeOutSocket: Socket? = null
    @Volatile private var sourceStream: InputStream? = null

    private fun start() {
        Thread({ pumpInputToBridge() }, "remux-in").apply { isDaemon = true; start() }
        Thread({ serveBridgeOutputToHttp() }, "remux-http").apply { isDaemon = true; start() }
        Thread({
            try {
                val ret = session.remuxToMkv(inServer.localPort, outServer.localPort, bridgeToken)
                Log.i(TAG, "remuxToMkv finished ret=$ret")
            } catch (t: Throwable) {
                Log.w(TAG, "remuxToMkv failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                close()
            }
        }, "remux-bridge").apply { isDaemon = true; start() }
    }

    private fun pumpInputToBridge() {
        var sock: Socket? = null
        try {
            inServer.soTimeout = 10_000
            sock = inServer.accept()
            sock.soTimeout = 10_000
            if (!verifyTokenLine(sock.getInputStream(), bridgeToken)) {
                Log.w(TAG, "remux input token mismatch")
                return
            }
            val src = openSourceStream(appContext, uri, headers)
            sourceStream = src
            val out = BufferedOutputStream(sock.getOutputStream(), IO_BUF)
            val buf = ByteArray(IO_BUF)
            while (!closed.get()) {
                val n = src.read(buf)
                if (n < 0) break
                if (n == 0) continue
                out.write(buf, 0, n)
            }
            out.flush()
        } catch (t: Throwable) {
            if (!closed.get()) {
                Log.w(TAG, "remux input pump ended: ${t.javaClass.simpleName}: ${t.message}")
            }
        } finally {
            runCatching { sourceStream?.close() }
            runCatching { sock?.close() }
            runCatching { inServer.close() }
        }
    }

    private fun serveBridgeOutputToHttp() {
        var httpClient: Socket? = null
        var bridgeSock: Socket? = null
        try {
            outServer.soTimeout = 10_000
            bridgeSock = outServer.accept()
            bridgeSock.soTimeout = 20_000
            if (!verifyTokenLine(bridgeSock.getInputStream(), bridgeToken)) {
                Log.w(TAG, "remux output token mismatch")
                return
            }
            bridgeOutSocket = bridgeSock
            outReady.countDown()

            httpServer.soTimeout = 10_000
            while (!closed.get()) {
                val client = httpServer.accept()
                client.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                val reqLine = reader.readLine().orEmpty()
                val parts = reqLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val reqPath = parts.getOrNull(1).orEmpty().substringBefore('?')
                if ((method == "GET" || method == "HEAD") && reqPath == httpPath) {
                    httpClient = client
                    val out = BufferedOutputStream(client.getOutputStream(), IO_BUF)
                    val respHeaders = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: video/x-matroska\r\n" +
                        "Connection: close\r\n" +
                        "Cache-Control: no-store\r\n\r\n"
                    out.write(respHeaders.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    if (method == "HEAD") {
                        client.close()
                        httpClient = null
                        continue
                    }
                    val input = BufferedInputStream(bridgeSock.getInputStream(), IO_BUF)
                    val buf = ByteArray(IO_BUF)
                    while (!closed.get()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                    }
                    out.flush()
                    break
                } else {
                    val body = "404\n".toByteArray(Charsets.US_ASCII)
                    val out = client.getOutputStream()
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.flush()
                    client.close()
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                Log.w(TAG, "remux http pipe ended: ${t.javaClass.simpleName}: ${t.message}")
            }
        } finally {
            outReady.countDown()
            runCatching { httpClient?.close() }
            runCatching { bridgeSock?.close() }
            runCatching { outServer.close() }
            runCatching { httpServer.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { session.stop() }
        runCatching { sourceStream?.close() }
        runCatching { bridgeOutSocket?.close() }
        runCatching { inServer.close() }
        runCatching { outServer.close() }
        runCatching { httpServer.close() }
    }

    companion object {
        private const val TAG = "CodecPackRemux"
        private const val IO_BUF = 64 * 1024

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()
        }

        fun open(
            context: android.content.Context,
            session: CodecPackSession,
            uri: String,
            headers: Map<String, String>,
        ): CodecPackRemuxSession {
            val loopback = InetAddress.getByName("127.0.0.1")
            val inServer = ServerSocket(0, 4, loopback)
            val outServer = ServerSocket(0, 4, loopback)
            val httpServer = ServerSocket(0, 4, loopback)
            val bridgeToken = randomHex(16)
            val httpToken = randomHex(16)
            return CodecPackRemuxSession(
                appContext = context.applicationContext,
                session = session,
                uri = uri,
                headers = headers,
                inServer = inServer,
                outServer = outServer,
                httpServer = httpServer,
                bridgeToken = bridgeToken,
                httpToken = httpToken,
            ).also { it.start() }
        }

        private fun openSourceStream(
            context: android.content.Context,
            uri: String,
            headers: Map<String, String>,
        ): InputStream {
            if (uri.startsWith("lan://", ignoreCase = true)) {
                return LanPlaybackWiring.openStream(context, uri, 0L)
            }
            val rb = Request.Builder().url(uri)
            for ((k, v) in headers) rb.header(k, v)
            val resp = httpClient.newCall(rb.build()).execute()
            if (!resp.isSuccessful) {
                resp.close()
                error("HTTP ${resp.code}")
            }
            val body = resp.body ?: run {
                resp.close()
                error("empty HTTP body")
            }
            return object : InputStream() {
                private val delegate = body.byteStream()
                override fun read(): Int = delegate.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
                override fun close() {
                    runCatching { delegate.close() }
                    runCatching { resp.close() }
                }
            }
        }

        private fun verifyTokenLine(input: InputStream, expected: String): Boolean {
            val sb = StringBuilder()
            while (sb.length <= 256) {
                val b = input.read()
                if (b < 0) return false
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return MessageDigest.isEqual(
                sb.toString().toByteArray(Charsets.US_ASCII),
                expected.toByteArray(Charsets.US_ASCII),
            )
        }

        private fun randomHex(bytes: Int): String {
            val buf = ByteArray(bytes)
            SecureRandom().nextBytes(buf)
            return buf.joinToString("") { "%02x".format(it) }
        }
    }
}

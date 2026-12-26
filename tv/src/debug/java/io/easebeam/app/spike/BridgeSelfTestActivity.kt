package io.easebeam.app.spike

import android.app.Activity
import android.os.Bundle
import android.util.Log
import io.easebeam.app.codec.CodecPackSession
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * M11 解码包自测探针（debug 变体专用）：把输入 MKV 字节经本机回环 socket 送入
 * 解码包 native 桥（音频转码 + 视频 copy），输出 MKV 落盘 cache/bridge_test_out.mkv，
 * 供宿主机 ffprobe/波形校验。验证解码包加载、FFmpeg 解码/AAC 编码/Matroska 重封装整链。
 *
 * extras: inPath（默认 cache/bridge_test_in.mkv）、outPath（默认 cache/bridge_test_out.mkv）。
 */
class BridgeSelfTestActivity : Activity() {

    @Volatile
    private var inputError: Throwable? = null
    @Volatile
    private var outputError: Throwable? = null
    @Volatile
    private var outputBytes: Long = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val inFile = File(intent.getStringExtra("inPath") ?: File(filesDir, "bridge_test_in.mkv").absolutePath)
        val outFile = File(intent.getStringExtra("outPath") ?: File(filesDir, "bridge_test_out.mkv").absolutePath)
        Log.i(TAG, "start in=${inFile.absolutePath} (${inFile.length()}B) out=${outFile.absolutePath}")
        Thread({
            var ret = -999
            var version = "none"
            try {
                val session = CodecPackSession.load(applicationContext)
                if (session == null) {
                    Log.e(TAG, "codec pack not installed/load failed")
                    writeResult(outFile, "pack=null ret=-1")
                    return@Thread
                }
                version = session.version
                Log.i(TAG, "pack version=$version")
                val inSrv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                val outSrv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                val useToken = session.supportsTokenAuth
                val token = if (useToken) {
                    val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                    bytes.joinToString("") { "%02x".format(it) }
                } else null
                fun acceptExpected(srv: ServerSocket): Socket {
                    if (token == null) return srv.accept()
                    val expected = (token + "\n").toByteArray(Charsets.US_ASCII)
                    while (true) {
                        val c = srv.accept()
                        c.soTimeout = 2000
                        val got = ByteArray(expected.size)
                        var read = 0
                        while (read < expected.size) {
                            val n = c.getInputStream().read(got, read, expected.size - read)
                            if (n <= 0) break
                            read += n
                        }
                        if (read == expected.size && java.security.MessageDigest.isEqual(got, expected)) {
                            c.soTimeout = 0
                            return c
                        }
                        runCatching { c.close() }
                    }
                }
                val inThread = Thread({
                    try {
                        val c = acceptExpected(inSrv)
                        c.tcpNoDelay = true
                        c.getOutputStream().use { outs ->
                            FileInputStream(inFile).use { ins ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    outs.write(buf, 0, n)
                                    outs.flush()
                                }
                            }
                        }
                        runCatching { c.close() }
                    } catch (t: Throwable) {
                        inputError = t
                        Log.e(TAG, "input failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }, "SelfTestIn")
                val outThread = Thread({
                    try {
                        val c = acceptExpected(outSrv)
                        c.tcpNoDelay = true
                        FileOutputStream(outFile).use { fos ->
                            c.getInputStream().use { ins ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    fos.write(buf, 0, n)
                                    outputBytes += n
                                }
                            }
                        }
                        runCatching { c.close() }
                    } catch (t: Throwable) {
                        outputError = t
                        Log.e(TAG, "output failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }, "SelfTestOut")
                inThread.start()
                outThread.start()
                ret = if (token != null) {
                    session.transcodeWithToken(inSrv.localPort, outSrv.localPort, token)
                } else {
                    session.transcode(inSrv.localPort, outSrv.localPort)
                }
                Log.i(TAG, "transcode ret=$ret outBytes=$outputBytes")
                runCatching { inSrv.close() }
                runCatching { outSrv.close() }
                inThread.join(3000)
                outThread.join(3000)
            } catch (t: Throwable) {
                Log.e(TAG, "selftest failed: ${t.javaClass.simpleName}: ${t.message}", t)
            } finally {
                val msg = "version=$version ret=$ret outBytes=$outputBytes " +
                    "inErr=${inputError?.javaClass?.simpleName} outErr=${outputError?.javaClass?.simpleName}"
                Log.i(TAG, "result: $msg")
                writeResult(outFile, msg)
            }
        }, "BridgeSelfTest").start()
    }

    private fun writeResult(outFile: File, msg: String) {
        runCatching {
            File(outFile.parentFile, "bridge_test_result.txt").writeText(msg)
        }
    }

    private companion object {
        const val TAG = "BridgeSelfTest"
    }
}

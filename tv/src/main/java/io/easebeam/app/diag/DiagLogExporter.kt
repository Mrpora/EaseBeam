package io.easebeam.app.diag

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.easebeam.app.Prefs
import io.easebeam.app.UrlRedactor
import io.easebeam.app.codec.CodecPack
import io.easebeam.app.codec.CodecPackSession
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地脱敏诊断日志导出（零外联）。
 *
 * 收集：应用/设备/内存/解码包基础信息 + 可选 `:codecpack` 运行时快照（反射读取，零强耦合）
 * + 本进程 filtered/redacted `logcat -d -v threadtime`（API 21 兼容，不用 `--pid`）。
 *
 * 隐私边界：
 * - 不采集 MAC / BSSID / Wi-Fi SSID / 已保存账号口令 / 局域网凭据；
 * - 所有 URL 与敏感键值均经 [redactLine] 自动脱敏；
 * - 文件仅保存在本机应用日志目录（保留最近 5 份）；
 * - 可选开启 3 分钟自动关闭、一次性随机路径 token 的局域网临时下载服务，
 *   绝不向任何外部服务器上传。
 */
object DiagLogExporter {
    private const val TAG = "DiagLogExporter"
    private const val MAX_LOG_LINES = 1500
    private const val MAX_REPORT_BYTES = 1_500_000
    private const val KEEP_FILES = 5
    private const val SERVER_TTL_MS = 3 * 60 * 1000L
    private const val MAX_DOWNLOADS = 8
    private const val DOWNLOAD_FILENAME = "easebeam-tv-diag.txt"
    private const val LOG_DIR_NAME = "logs"
    private const val MASK = "***"

    private val URL_REGEX = Regex(
        """(?i)\b(?:https?|smb|webdavs?|ftps?|sftp|nfs|rtsp|rtmp)://[^\s"'<>)\]]+""",
    )

    // header / query / JSON / log 常见敏感键名脱敏（大小写不敏感）
    private val SENSITIVE_HEADER_REGEX = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-EaseBeam-[A-Za-z0-9_-]+)\s*[:=]\s*[^\r\n,;]+""",
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)("?(?:token|access_token|refresh_token|auth|api[_-]?key|secret|password|passwd|pass|pwd|pin|pairing[_-]?key|sig|signature|credential|creds|session(?:_?id)?|bssid|ssid|mac)"?)\s*([:=])\s*("([^"\\]|\\.)*"|'[^']*'|[^\s&,;}\]]+)""",
    )
    private val MAC_ADDR_REGEX = Regex(
        """\b[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}\b|\b[0-9A-Fa-f]{2}(?:-[0-9A-Fa-f]{2}){5}\b""",
    )
    private val INTERESTING_TAGS = setOf(
        "EaseBeam", "EaseBeamCodec", "CodecPack", "CodecPackAudio", "CodecPackSession",
        "ExoPlayerPort", "PlayerActivity", "StreamCompat", "StreamCompatPlayer", "MkvOutputPacer",
        "MkvTrackSlicer", "ThumbnailFetcher", "ThumbCache", "LanInputStream", "SmbBrowser",
        "WebDavBrowser", "FtpBrowser", "SftpBrowser", "NfsBrowser", "AirPlay", "AirPlayService",
        "ReceiverService", "SoapRouter", "CastBus", "LiveFetcher", "LivePlayer", "MediaViewer",
        "CompanionBridge", "CompanionServer", "AndroidRuntime", "OMXClient", "ACodec",
        "MediaCodec", "AudioTrack", "AudioFlinger", "ExoPlayerImpl", "ExoPlayerImplInternal",
        "DefaultAudioSink", "MediaCodecRenderer", "DiagLogExporter",
    )

    data class ExportResult(
        val file: File,
        val byteCount: Int,
        val lineCount: Int,
        val downloadServer: TempLogServer?,
    ) {
        val downloadUrl: String? get() = downloadServer?.url
    }

    /** 脱敏单行文本：打码常见协议 URL 与敏感 header / kv 值。 */
    fun redactLine(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = URL_REGEX.replace(raw) { match ->
            UrlRedactor.redact(match.value)
        }
        out = SENSITIVE_HEADER_REGEX.replace(out) { match ->
            val key = match.groupValues[1]
            val sep = if (match.value.contains(':')) ":" else "="
            "$key$sep $MASK"
        }
        out = SENSITIVE_KV_REGEX.replace(out) { match ->
            val key = match.groupValues[1]
            val sep = match.groupValues[2]
            val rawVal = match.groupValues[3]
            val wrapped = rawVal.startsWith('"') && rawVal.endsWith('"')
            if (wrapped) "$key$sep\"$MASK\"" else "$key$sep$MASK"
        }
        out = MAC_ADDR_REGEX.replace(out, MASK)
        return out
    }

    /**
     * 过滤 `logcat -v threadtime` 行：
     * 仅保留本进程（[pid]）日志，优先保留 EaseBeam / Media / 音视频 / 错误告警行。
     */
    fun shouldIncludeThreadtimeLine(line: String, pid: Int): Boolean {
        val parts = line.trimStart().split(Regex("""\s+"""), limit = 6)
        if (parts.size < 6) return false
        val linePid = parts[2].toIntOrNull() ?: return false
        if (linePid != pid) return false
        val level = parts[4]
        if (level == "E" || level == "F" || level == "W" || level == "A") return true
        val tagPart = parts[5].substringBefore(':').trim()
        return tagPart in INTERESTING_TAGS ||
            tagPart.startsWith("EaseBeam", ignoreCase = true) ||
            tagPart.startsWith("OMX", ignoreCase = true) ||
            tagPart.startsWith("Media", ignoreCase = true) ||
            tagPart.startsWith("Exo", ignoreCase = true) ||
            tagPart.startsWith("Smb", ignoreCase = true) ||
            tagPart.startsWith("Lan", ignoreCase = true) ||
            tagPart.startsWith("Live", ignoreCase = true) ||
            tagPart.startsWith("AirPlay", ignoreCase = true) ||
            tagPart.startsWith("Companion", ignoreCase = true) ||
            tagPart.startsWith("Audio", ignoreCase = true)
    }

    /** 截断尾部字节并保持 UTF-8 行边界完整。 */
    fun trimTailBytes(lines: List<String>, maxBytes: Int): List<String> {
        if (lines.isEmpty()) return lines
        var bytes = 0
        val out = ArrayDeque<String>()
        for (i in lines.lastIndex downTo 0) {
            val line = lines[i]
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
            if (out.isNotEmpty() && bytes + lineBytes > maxBytes) break
            out.addFirst(line)
            bytes += lineBytes
        }
        return out.toList()
    }

    /** 执行导出（应在后台线程调用）。 */
    fun export(context: Context): ExportResult {
        val appCtx = context.applicationContext
        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        val utcNow = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(now)

        val pkgInfo = runCatching {
            appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
        }.getOrNull()
        val versionName = pkgInfo?.versionName ?: "unknown"
        @Suppress("DEPRECATION")
        val versionCode = pkgInfo?.versionCode ?: 0

        val rt = Runtime.getRuntime()
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val totalMb = rt.totalMemory() / (1024L * 1024L)
        val freeMb = rt.freeMemory() / (1024L * 1024L)

        val codecInfo = CodecPack.info(appCtx)
        val trustedSha = runCatching { Prefs(appCtx).codecPackTrustedSha256 }.getOrNull()
        val codecState = if (codecInfo == null) {
            "not_installed"
        } else {
            CodecPack.trustState(codecInfo.signingSha256, trustedSha).name
        }

        val header = buildList {
            add("=== EaseBeam TV Diagnostic Log ===")
            add("ExportedAtUTC: $utcNow")
            add("App: ${appCtx.packageName} v$versionName ($versionCode)")
            add("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            add("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            add("ABIs: ${Build.SUPPORTED_ABIS.joinToString(",")}")
            add("HeapMB: max=$maxMb total=$totalMb free=$freeMb")
            add("CodecPack: state=$codecState version=${codecInfo?.versionName ?: "-"} abi=${codecInfo?.abi ?: "-"}")
            add("CodecPackLastError: ${CodecPackSession.lastLoadError?.name ?: "none"}")
            add("Privacy: local-only, redacted URLs/credentials/tokens; no MAC/BSSID/SSID/passwords.")
        }

        val codecSnapshot = CodecPackSession.cachedDiagSnapshot()
            ?.lineSequence()
            ?.map { redactLine(it) }
            ?.toList()
            .orEmpty()

        val logcatLines = readOwnPidLogcat(Process.myPid())

        val allBodyLines = buildList {
            if (codecSnapshot.isNotEmpty()) {
                add("")
                add("=== CodecPack Snapshot ===")
                addAll(codecSnapshot)
            }
            add("")
            add("=== Filtered Process Logcat (tail, max $MAX_LOG_LINES lines) ===")
            if (logcatLines.isEmpty()) {
                add("(no matching logcat entries available)")
            } else {
                addAll(logcatLines)
            }
        }

        val headerBytes = header.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        val trimmedBody = trimTailBytes(allBodyLines, (MAX_REPORT_BYTES - headerBytes).coerceAtLeast(16_384))
        val finalLines = header + trimmedBody
        val content = finalLines.joinToString("\n", postfix = "\n")
        val contentBytes = content.toByteArray(Charsets.UTF_8)

        val dir = resolveLogDir(appCtx)
        dir.mkdirs()
        val file = File(dir, "easebeam-tv-diag-$stamp.txt")
        file.writeBytes(contentBytes)
        pruneOldFiles(dir)

        val server = runCatching { TempLogServer.start(contentBytes) }
            .onFailure { Log.w(TAG, "temp log server failed: ${it.javaClass.simpleName}") }
            .getOrNull()

        return ExportResult(
            file = file,
            byteCount = contentBytes.size,
            lineCount = finalLines.size,
            downloadServer = server,
        )
    }

    private fun resolveLogDir(context: Context): File {
        val ext = runCatching { context.getExternalFilesDir(LOG_DIR_NAME) }.getOrNull()
        return ext ?: File(context.filesDir, LOG_DIR_NAME)
    }

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith("easebeam-tv-diag-") && f.name.endsWith(".txt")
        } ?: return
        if (files.size <= KEEP_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(KEEP_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun readOwnPidLogcat(pid: Int): List<String> {
        var proc: java.lang.Process? = null
        return try {
            // 不传 --pid，兼容 API 21–23（在应用侧按 PID 过滤）
            proc = ProcessBuilder("logcat", "-d", "-v", "threadtime")
                .redirectErrorStream(true)
                .start()
            val tail = ArrayDeque<String>()
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (shouldIncludeThreadtimeLine(line, pid)) {
                        tail.addLast(redactLine(line))
                        if (tail.size > MAX_LOG_LINES) tail.removeFirst()
                    }
                    line = reader.readLine()
                }
            }
            proc.waitFor(2, TimeUnit.SECONDS)
            tail.toList()
        } catch (t: Throwable) {
            listOf("(logcat capture failed: ${t.javaClass.simpleName})")
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    /** 局域网临时下载服务：仅暴露单个一次性随机路径，3 分钟自动关闭或随弹窗关闭停止。 */
    class TempLogServer private constructor(
        private val socket: ServerSocket,
        private val tokenPath: String,
        private val payload: ByteArray,
        val url: String,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val served = AtomicInteger(0)
        private val acceptExec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "easebeam-diag-http").apply { isDaemon = true }
        }
        private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "easebeam-diag-ttl").apply { isDaemon = true }
        }

        private fun startAccepting() {
            timer.schedule({ close() }, SERVER_TTL_MS, TimeUnit.MILLISECONDS)
            acceptExec.execute {
                while (!closed.get()) {
                    val client: Socket = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: Throwable) {
                        if (closed.get()) break
                        continue
                    }
                    handleClient(client)
                    if (served.get() >= MAX_DOWNLOADS) {
                        close()
                        break
                    }
                }
            }
        }

        private fun handleClient(client: Socket) {
            try {
                client.soTimeout = 3000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                val reqLine = reader.readLine() ?: return
                val parts = reqLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val path = parts.getOrNull(1).orEmpty().substringBefore('?')
                val out = BufferedOutputStream(client.getOutputStream())
                if ((method == "GET" || method == "HEAD") && path == tokenPath) {
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/plain; charset=utf-8\r\n")
                        append("Content-Disposition: attachment; filename=\"$DOWNLOAD_FILENAME\"\r\n")
                        append("Content-Length: ${payload.size}\r\n")
                        append("Cache-Control: no-store\r\n")
                        append("X-Content-Type-Options: nosniff\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    if (method == "GET") {
                        out.write(payload)
                        served.incrementAndGet()
                    }
                    out.flush()
                } else {
                    val body = "404 Not Found\n".toByteArray(Charsets.US_ASCII)
                    val headers = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.write(body)
                    out.flush()
                }
            } catch (_: Throwable) {
                // 客户端提前断开等可忽略
            } finally {
                runCatching { client.close() }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { socket.close() }
            runCatching { timer.shutdownNow() }
            runCatching { acceptExec.shutdownNow() }
        }

        companion object {
            fun start(payload: ByteArray): TempLogServer? {
                val lanIp = findLanIpv4() ?: return null
                val tokenBytes = ByteArray(16)
                SecureRandom().nextBytes(tokenBytes)
                val token = tokenBytes.joinToString("") { "%02x".format(it) }
                val tokenPath = "/$token/$DOWNLOAD_FILENAME"
                val ss = ServerSocket(0)
                val scheme = "http"
                val url = "$scheme://$lanIp:${ss.localPort}$tokenPath"
                return TempLogServer(ss, tokenPath, payload, url).also { it.startAccepting() }
            }

            private fun findLanIpv4(): String? {
                val candidates = mutableListOf<String>()
                val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip
                            candidates.add(ip)
                        }
                    }
                }
                return candidates.firstOrNull()
            }
        }
    }
}

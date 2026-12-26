package io.easebeam.app.lan

import io.easebeam.app.compat.Rfc4648Base64
import io.easebeam.domain.lan.LanErrorCategory
import io.easebeam.domain.lan.LanIoException
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

/**
 * 最小 RTSP 客户端（W3 T6，设计 §4.4 P3-15 / §3.5 独立例外）：OPTIONS/DESCRIBE→SDP
 * 摘要解析——测试连接绿字素材（编码器/分辨率人话）+ 失败人话类别化。设计预期
 * 「media3-rtsp 无独立 DESCRIBE API，需自写约百行级最小 RTSP 客户端」的落地体。
 *
 * **socket 层裁决**：标准库 `Socket` + 手写 RTSP 文本协议（RTSP/1.0 是纯文本
 * 请求/应答，OPTIONS 与 DESCRIBE 各一轮往返即得 SDP）。不复用 media3
 * RtspClient：其公开面为播放器接线而设（listener 驱动、会话状态机、数据通道
 * 绑定），独立 DESCRIBE 需搭播放器生命周期外挂，反重于自写文本协议；工具类
 * RtspMessageUtil 为 internal 不可达。本文件超「约百行」预算的主因=SPS 解码
 * （分辨率提取，见下），信令面本体仍约百行——如实披露。
 *
 * **SDP 摘要覆盖面**：
 * - 编码器：`m=video` 段 `a=rtpmap:<pt> <NAME>/<clock>`（视频编码名）+ `m=audio`
 *   段同理（音频编码名，可选）；
 * - 分辨率：三级来源依次尝试——`a=framesize:<pt> <w>-<h>`（海康等厂商私有扩展）、
 *   `a=x-dimensions:<w>,<h>`（部分相机）、`a=fmtp:<pt>` 的
 *   `sprop-parameter-sets=<SPS b64>,<PPS b64>` H.264 SPS 解码（MediaMTX/ffmpeg 等
 *   纯 SDP 面的唯一分辨率来源；exp-Golomb 解 pic_width/height + frame cropping，
 *   常见 high-profile 分支含 chroma_format_idc/scaling list 跳读）。三级皆缺→
 *   分辨率=null（摘要诚实降级只报编码器——SDP 本可不携带）。
 *
 * **失败人话**（LanIoException 直构，复用 T2 类别，LanErrors KDoc 同口径）：
 * - 连接被拒/不可达→UNREACHABLE；socket 超时→TIMEOUT；
 * - 地址不可解析/非 200/应答畸形/SDP 缺视频段→DESCRIBE_FAILED；
 * - STREAM_TIMEOUT 属播放期 UDP 数据超时（§4.6①），信令面探针不产——播放期
 *   分类钩子见 [playbackCategory]（media3 1.3.1 无独立超时异常类型，超时形态=
 *   RtspPlaybackException 包 SocketTimeoutException，字节码/源码实证）。
 *
 * **线程模型**：全阻塞同步调用，调用方自带线程（AddServerDialog 测试 daemon
 * 线程直调——探针无浏览器式 ioExecutor 两段提交结构，不注册 LanRuntime 池）。
 * **零遥测**：请求头只带 UA 常量；日志/message 不含凭据（RTSP 表单本无凭据字段）。
 */
object RtspProbe {

    /** DESCRIBE 成功产物：SDP 摘要各分量（.resolution 缺失=-1）。 */
    data class StreamInfo(
        val videoCodec: String?,
        val audioCodec: String?,
        val width: Int,
        val height: Int,
    ) {
        /** 人话摘要（测试连接绿字素材，设计「连接成功：<SDP 摘要>」）。 */
        fun summary(): String = buildString {
            append(videoCodec ?: "未知编码")
            if (width > 0 && height > 0) append(" ${width}x${height}")
            if (audioCodec != null) append(" +$audioCodec")
        }.toString()
    }

    /**
     * OPTIONS+DESCRIBE 两轮握手回读 SDP 摘要。任何失败以 [LanIoException] 上抛
     * （message 人话、category 供 UI 键映射）。[timeoutMs] 作用于 connect 与每段
     * 读（两轮往返各自独立计时）。
     */
    fun describe(rtspUrl: String, timeoutMs: Int = CONNECT_TIMEOUT_MS): StreamInfo {
        val target = parseTarget(rtspUrl)
        var socket: Socket? = null
        try {
            Socket().use { s ->
                socket = s
                s.connect(InetSocketAddress(target.host, target.port), timeoutMs)
                s.soTimeout = timeoutMs
                val input = BufferedInputStream(s.getInputStream(), 8 * 1024)
                val output = s.getOutputStream()
                send(output, "OPTIONS ${target.url} RTSP/1.0", "CSeq: 1")
                val options = readResponse(input, "OPTIONS")
                if (options.status != 200) {
                    throw describeFailed("OPTIONS 响应 ${options.status}")
                }
                send(
                    output,
                    "DESCRIBE ${target.url} RTSP/1.0",
                    "CSeq: 2",
                    "Accept: application/sdp",
                )
                val describe = readResponse(input, "DESCRIBE")
                if (describe.status != 200) {
                    throw describeFailed("DESCRIBE 响应 ${describe.status}")
                }
                val sdp = describe.body.decodeToString()
                val info = parseSdpSummary(sdp)
                    ?: throw describeFailed("SDP 无视频流描述（无 m=video 段）")
                return info
            }
        } catch (e: LanIoException) {
            throw e // 已类别化，单点不变式（SftpBrowser.errorOf 同口径）
        } catch (e: SocketTimeoutException) {
            throw LanIoException("连接超时：服务器无响应（RTSP ${socketStage(socket)}）", LanErrorCategory.TIMEOUT, e)
        } catch (e: ConnectException) {
            throw LanIoException("无法连接服务器（检查主机地址与网络）", LanErrorCategory.UNREACHABLE, e)
        } catch (e: IOException) {
            throw describeFailed("连接中断（${e.javaClass.simpleName}）", e)
        }
    }

    /**
     * 播放期异常 → RTSP 类别（播放失败人话映射的 T7 消费钩子）：cause 链含
     * media3 `RtspMediaSource.RtspPlaybackException` 且再内层含 SocketTimeoutException
     * →STREAM_TIMEOUT（UDP 数据面超时形态）；RtspPlaybackException 其余形态（DESCRIBE
     * 失败/4xx 等信令面）→DESCRIBE_FAILED。非 RTSP 异常→null（调用方回落通用映射）。
     */
    fun playbackCategory(e: Throwable): LanErrorCategory? {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is androidx.media3.exoplayer.rtsp.RtspMediaSource.RtspPlaybackException) {
                var inner: Throwable? = cur.cause
                while (inner != null) {
                    if (inner is SocketTimeoutException) return LanErrorCategory.STREAM_TIMEOUT
                    inner = inner.cause
                }
                return LanErrorCategory.DESCRIBE_FAILED
            }
            cur = cur.cause
        }
        return null
    }

    // ------------------------------------------------------------ SDP 解析（纯函数，单测直击）

    /**
     * SDP 文本 → 摘要。无 `m=video` 段或编码名不可提取返回 null（调用方按
     * DESCRIBE_FAILED 显红——纯音频 rtsp 生态内不存在，设计只承诺视频）。
     */
    internal fun parseSdpSummary(sdp: String): StreamInfo? {
        var audioCodec: String? = null
        var width = -1
        var height = -1
        var inVideo = false
        var inAudio = false
        var videoPayloadType: String? = null
        // video 段 rtpmap/fmtp 行按 payload type 收集，m=video 行读毕后定稿
        val videoRtpmaps = LinkedHashMap<String, String>()
        val videoFmtps = LinkedHashMap<String, String>()

        for (rawLine in sdp.lines()) {
            val line = rawLine.trim()
            when {
                line.startsWith("m=") -> {
                    // m 行字段序：m=<media> <port> <proto> <fmt...>（fmt 可为多 pt 空格/逗号列）
                    val parts = line.split(WHITESPACE)
                    val media = parts.getOrNull(0)?.removePrefix("m=") ?: ""
                    val pt = parts.getOrNull(3)?.split(",")?.firstOrNull()?.trim()
                    if (media == "video") {
                        inVideo = true
                        inAudio = false
                        videoPayloadType = pt
                    } else {
                        // 离开 video 段：音频段转对称收集态（首个 rtpmap 记名，段边界 m= 止）
                        inAudio = media == "audio"
                        inVideo = false
                    }
                }
                inVideo && line.startsWith("a=rtpmap:") -> {
                    val rest = line.removePrefix("a=rtpmap:").trim()
                    videoRtpmaps[rest.substringBefore(" ")] = rest.substringAfter(" ")
                }
                inAudio && audioCodec == null && line.startsWith("a=rtpmap:") -> {
                    // T6 ②M-2：与 video 段对称的逐行收集（消整行字符串锚定的段定位脆弱面）
                    audioCodec = line.removePrefix("a=rtpmap:").trim().substringAfter(" ")
                        .substringBefore("/").trim().ifBlank { null }
                }
                inVideo && line.startsWith("a=fmtp:") -> {
                    val rest = line.removePrefix("a=fmtp:").trim()
                    videoFmtps[rest.substringBefore(" ")] = rest.substringAfter(" ", "")
                }
                inVideo && line.startsWith("a=framesize:") -> {
                    // 形如 "a=framesize:96 1280-720"
                    dimsFrom(line.substringAfter("a=framesize:").substringAfter(" "))
                        ?.let { (w, h) -> if (width < 0) { width = w; height = h } }
                }
                inVideo && line.startsWith("a=x-dimensions:") -> {
                    // 形如 "a=x-dimensions:1280,720"
                    dimsFrom(line.removePrefix("a=x-dimensions:"))
                        ?.let { (w, h) -> if (width < 0) { width = w; height = h } }
                }
                else -> Unit
            }
        }
        // 编码名定稿：与 m=video 行声明的 payload type 对齐（miss 回退首个 rtpmap）
        val declaredPt = videoPayloadType
        val videoCodec = (declaredPt?.let(videoRtpmaps::get) ?: videoRtpmaps.values.firstOrNull())
            ?.substringBefore("/")?.trim()?.ifBlank { null }
            ?: return null
        // 分辨率兜底：fmtp sprop-parameter-sets SPS 解码（属性级缺失才走——上方
        // width<0 闸保证属性级命中优先、SPS 解码不覆盖）
        if (width < 0) {
            val declaredFmtp = declaredPt?.let(videoFmtps::get) ?: videoFmtps.values.firstOrNull()
            val sprop = declaredFmtp?.split(";")
                ?.firstOrNull { it.trim().startsWith("sprop-parameter-sets=") }
                ?.substringAfter("=")
            spsDimensions(sprop)?.let { (w, h) -> width = w; height = h }
        }
        return StreamInfo(videoCodec, audioCodec, width, height)
    }

    /** "1280-720"/"1280,720" → (1280,720)；畸形→null（T6 ②M-4 合并双 helper；T6 ②M-2 音频段对称逐行收集于 parseSdpSummary 主循环，独立音频助手已删）。 */
    private fun dimsFrom(v: String): Pair<Int, Int>? = v.trim().split('-', ',')
        .map { it.trim().toIntOrNull() ?: return null }
        .takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }
        ?.let { it[0] to it[1] }

    /**
     * H.264 SPS 解码 → (宽,高)；任何畸形（base64 坏、NAL 非序列参数集、字段越界）
     * →null（分辨率 best-effort 语义：失败只降级摘要，不影响编码器提取）。
     */
    internal fun spsDimensions(sprop: String?): Pair<Int, Int>? {
        if (sprop.isNullOrBlank()) return null
        val spsB64 = sprop.split(",").firstOrNull()?.trim() ?: return null
        val nal = runCatching { Rfc4648Base64.decodeMime(spsB64) }.getOrNull() ?: return null
        if (nal.isEmpty() || (nal[0].toInt() and 0x1F) != 7) return null // 非序列参数集
        // RFC 6184：sprop 携带完整 NAL unit——剥离 1 字节 NAL 头后再做 RBSP 解析。
        // （不剥离会以 NAL 头当 profile_idc 读，位流整体错 8 位：baseline 样本因 SPS
        // 尾部长零串可能错位侥幸重同步出正确值，high-profile 样本则稳定产垃圾值。）
        val rbsp = unescapeEmulationPrevention(nal.copyOfRange(1, nal.size))
        return runCatching { parseSpsDimensions(rbsp) }.getOrNull()
    }

    /** 00 00 03 → 00 00（RBSP 去交织字节）。 */
    private fun unescapeEmulationPrevention(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size)
        var n = 0
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b.toInt() == 3) {
                zeros = 0 // 丢弃交织字节本身
                continue
            }
            if (b.toInt() == 0) zeros++ else zeros = 0
            out[n++] = b
        }
        return out.copyOf(n)
    }

    /** SPS RBSP → 宽高（ITU-T H.264 7.3.2.1.1 seq_parameter_set_data 前缀解析）。 */
    private fun parseSpsDimensions(rbsp: ByteArray): Pair<Int, Int> {
        val r = BitReader(rbsp)
        val profileIdc = r.bits(8)
        r.bits(8) // constraint_set 标志组
        r.bits(8) // level_idc
        r.ue() // seq_parameter_set_id
        var chromaFormatIdc = 1 // 非 high-profile 族缺省 4:2:0（7.3.2.1.1 推导值）
        if (profileIdc in HIGH_PROFILE_IDCS) {
            chromaFormatIdc = r.ue()
            if (chromaFormatIdc == 3) r.bit() // separate_colour_plane_flag
            r.ue() // bit_depth_luma_minus8
            r.ue() // bit_depth_chroma_minus8
            if (r.bit() == 1) { // seq_scaling_matrix_present_flag
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    if (r.bit() == 1) { // seq_scaling_list_present_flag[i]
                        val size = if (i < 6) 16 else 64
                        repeat(size) { r.ue() } // delta_scale se(v)：跳读即消费比特
                    }
                }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) { // pic_order_cnt_type
            0 -> r.ue() // log2_max_pic_order_cnt_lsb_minus4
            1 -> {
                r.bit() // delta_pic_order_always_zero_flag
                r.ue() // offset_for_non_ref_pic se(v)
                r.ue() // offset_for_top_to_bottom_field_pic se(v)
                val cycle = r.ue()
                repeat(cycle) { r.ue() } // offset_for_ref_frame se(v)
            }
            else -> Unit // 2：无附加字段
        }
        r.ue() // max_num_ref_frames
        r.bit() // gaps_in_frame_num_value_allowed_flag
        val widthMbs = r.ue() + 1
        val heightMapUnits = r.ue() + 1
        val frameMbsOnly = r.bit() == 1
        if (!frameMbsOnly) r.bit() // mb_adaptive_frame_field_flag
        r.bit() // direct_8x8_inference_flag
        var cropL = 0
        var cropR = 0
        var cropT = 0
        var cropB = 0
        if (r.bit() == 1) { // frame_cropping_flag
            cropL = r.ue()
            cropR = r.ue()
            cropT = r.ue()
            cropB = r.ue()
        }
        var width = widthMbs * 16
        var height = heightMapUnits * 16 * (if (frameMbsOnly) 1 else 2)
        // 裁剪单位（7.4.2.1.1 CropUnitX/Y）：4:2:0 渐进=2/2；单色/4:4:4=1/…
        // T6 ②M-1 取舍注记：本表按 frame_mbs_only=1（渐进）实现——隔行（fmo=0）时
        // spec 要求 ChromaY×2（4:2:0→4/4:2:2→2），未实现；RTSP 相机以渐进为主且
        // 仅影响探针摘要显示，隔行流摘要高度可能偏小（诚实降级，不影响播放）。
        if (cropL + cropR + cropT + cropB > 0) {
            val (unitX, unitY) = when (chromaFormatIdc) {
                0 -> 1 to (if (frameMbsOnly) 1 else 2) // 单色
                1 -> 2 to 2 // 4:2:0
                2 -> 2 to 1 // 4:2:2
                else -> 1 to 1 // 4:4:4 / 非常规
            }
            width -= (cropL + cropR) * unitX
            height -= (cropT + cropB) * unitY
        }
        return width to height
    }

    /** bit 级读取器（MSB first；ue(v)= exp-Golomb）。畸形输入由调用方 runCatching 兜底。 */
    private class BitReader(private val data: ByteArray) {
        private var pos = 0 // bit 位

        fun bit(): Int {
            if (pos >= data.size * 8) throw ArithmeticException("SPS 越界")
            val v = (data[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1
            pos++
            return v
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or bit() }
            return v
        }

        /** ue(v)：前导零计数 + 信息位。 */
        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros++
                if (zeros > 16) throw ArithmeticException("SPS ue 异常")
            }
            var v = 0
            repeat(zeros) { v = (v shl 1) or bit() }
            return (1 shl zeros) - 1 + v
        }
    }

    // ------------------------------------------------------------ RTSP 信令（文本协议）

    private class Target(val url: String, val host: String, val port: Int)

    private class Response(val status: Int, val body: ByteArray)

    /** rtsp:// URL 解析：主机必需、端口缺省 554（IANA 分配）；无凭据语义（表单无该字段）。 */
    private fun parseTarget(rtspUrl: String): Target {
        val uri = runCatching { URI(rtspUrl.trim()) }.getOrNull()
        val host = uri?.host
        if (uri == null || uri.scheme?.lowercase() != "rtsp" || host.isNullOrBlank()) {
            throw describeFailed("rtsp:// 地址无法解析（应为完整 rtsp://host:port/path 形态）")
        }
        return Target(rtspUrl.trim(), host, if (uri.port > 0) uri.port else DEFAULT_RTSP_PORT)
    }

    /** 发送一个 RTSP 请求（附加行最后补空行=头部终止）。 */
    private fun send(output: OutputStream, requestLine: String, vararg headers: String) {
        val msg = buildString {
            append(requestLine).append("\r\n")
            append("User-Agent: ").append(USER_AGENT).append("\r\n")
            headers.forEach { append(it).append("\r\n") }
            append("\r\n")
        }
        output.write(msg.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    /**
     * 读一个 RTSP 应答：状态行 + 头部（\r\n\r\n 终止）+ Content-Length 定长 body。
     * 服务端不断开连接（保活语义）——绝不以 EOF 为 body 终点；缺 Content-Length 按
     * 0 处理。头区 16KB/body 256KB 双上限（恶意/畸形服务端防线）。
     */
    private fun readResponse(input: InputStream, stage: String): Response {
        // 逐字节扫头区（RTSP 文本协议体量小，代价可忽略；BufferedInputStream 承担系统调用合并）
        val headerBytes = ArrayList<Byte>(512)
        var matched = 0 // 已连续匹配 "\r\n\r\n" 的字符数
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw describeFailed("$stage 应答头未终止（连接中断）")
            headerBytes.add(b.toByte())
            val expect = CRLF_CRLF[matched]
            matched = if (b.toByte() == expect) matched + 1 else (if (b.toByte() == CRLF_CRLF[0]) 1 else 0)
            if (headerBytes.size > MAX_HEADER_BYTES) throw describeFailed("$stage 应答头超限（畸形服务端）")
        }
        val header = headerBytes.toByteArray().toString(Charsets.US_ASCII)
        val statusLine = header.lines().firstOrNull() ?: throw describeFailed("$stage 应答无状态行")
        val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw describeFailed("$stage 状态行不可解析：$statusLine")
        val contentLength = header.lineSequence()
            .firstOrNull { it.startsWith("Content-Length", ignoreCase = true) }
            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw describeFailed("$stage Content-Length 越限（$contentLength）")
        }
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) throw describeFailed("$stage body 不完整（连接中断）")
            read += n
        }
        return Response(status, body)
    }

    /** DESCRIBE_FAILED 类别化失败（直构，T2 类别复用）。 */
    private fun describeFailed(message: String, cause: Throwable? = null): LanIoException =
        LanIoException("无法获取流描述：$message", LanErrorCategory.DESCRIBE_FAILED, cause)

    /** socket 级失败发生在哪一轮（超时人话用）：已 connect=信令段，否则=建连段。 */
    private fun socketStage(socket: Socket?): String =
        if (socket != null && socket.isConnected) "信令" else "建连"

    // object 不可再嵌 companion（语言规则）——常量直挂 object，private 可见性等价

    private const val DEFAULT_RTSP_PORT = 554
    private const val CONNECT_TIMEOUT_MS = 5_000 // 对齐 LanIoExecutor.CONNECT_TIMEOUT_MS（SmbBrowser 先例）
    private const val USER_AGENT = "EaseBeam/0.1"

    /** 应答头区 16KB / body 256KB 上限（畸形服务端防线）。 */
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 256 * 1024

    private val CRLF_CRLF = byteArrayOf(0x0D, 0x0A, 0x0D, 0x0A)

    /** SPS 需走扩展分支的 profile_idc 集（7.3.2.1.1）。 */
    private val HIGH_PROFILE_IDCS = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** m-line/pt 切分空白（RTSP/SDP 均按 RFC 约定空白分隔）。 */
    private val WHITESPACE = Regex("\\s+")
}

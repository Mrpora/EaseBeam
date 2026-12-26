package io.easebeam.airplay

import android.os.Handler
import android.os.Looper
import android.util.Log
import io.easebeam.airplay.audio.RaopCodec
import io.easebeam.app.session.ReceiverSessionConfig
import io.easebeam.app.session.SessionStreamType
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI 绑定壳（主 spec I-4 / plan T-B3 步骤 3——单例 object；T-D5 契约全表落位）。
 *
 * 红线自守（plan T-B3/T-D5）：**禁含任何协议逻辑**——本类只做 System.loadLibrary +
 * native 方法声明 + 回调 marshal/队列派发；RTSP/RAOP 状态机全在 C 引擎侧。
 *
 * ## 符号归属（plan v1.5 勘误 A2-② I-3 裁决遗留）
 * 「导出名/类名对齐」——C 侧导出名 `Java_io_easebeam_airplay_JniAirPlayEngine_*`，
 * Kotlin 类名 [JniAirPlayEngine]；不取 RegisterNatives（C 面改动最小化原则）。
 *
 * ## 下行（§2.2 下行表，T-D5 填实）
 * - `start(config)`：config 五字段展开经 [nativeStart] 传入 C 监听。**签名披露**：
 *   T-B3 五参占位落地为 **六参**（追加 `keyfilePath`——Ed25519 PEM 在 app 沙箱，
 *   C 引擎无 Context 无法自派路径，plan T-D2「Kotlin 仅持路径」口径的必然通道；
 *   spec §2.2 start 行「五参」语义=业务五元组，keyfile 为 T-D2 增设的身份通道，
 *   变更在此+evidence 披露）且返回 int rc（0/-1/-2/-3，rtsp_glue.h 同码）。
 *   - portGroup=组基端口（RTSP 面）；组内其余端口按 D-AP6 固定常量（airplay_config.h）。
 *   - featuresBitmask 单点=[AirPlayFeatures]（挂账⑤：C 侧逐位经
 *     dnssd_set_airplay_features 落 shim，TXT/server-info 跟随）。
 *   - mac 接受任意分隔形态，入口归一化为冒号小写（C 侧 parse_mac_colon 契约）。
 *   - rc!=0 → [IllegalStateException]（W6-E 消费；单槽冲突 rc=-1 含义=已有引擎在跑）。
 * - `stop()`：先关本侧投递门再 nativeStop（C 侧全通道 teardown+端口释放，幂等）。
 * - `attachSurface`/`setClientVolume` 不在本壳（spec §2.2 下行表：surface 经 Kotlin
 *   管线不透传 C；DACP 回控不做）。
 *
 * ## 上行 marshal（§2.2 线程模型 + 挂账⑧严格执行）
 * - **高频包**（[onNativeVideoPacket]/[onNativeAudioPacket]）：**直通 JNI 线程，
 *   不 marshal 主线程**——入 [packetQueue]（ArrayBlockingQueue 无锁消费面，
 *   滴溢丢最旧=直播面保新鲜帧），由内置派发线程投递 [PacketSink]（解码线程派发
 *   接口，管线 W6-E 消费口径；未注册 sink=排空丢弃）。禁在回调线程做解码。
 * - **事件类回调**（其余九项）：C 直调本 object 方法（JNI 线程）→ 本类主线程
 *   Handler marshal → [EngineEvents] 消费面所见恒主线程。
 * - **停机在途处置（挂账④，与 Fake 同语义披露）**：[stop] 先置投递门 false——
 *   在途事件**丢弃**（不缓存不重放，投递时点二次核门），包队列清空排空；
 *   C 侧上抛门同步关闭（s_active）。FakeAirPlayEngine「stop 后 emit 不投递」同款。
 * - onAudioFormatQuery 为同步问询（SETUP 期 RTSP 线程）：主线程 marshal+有界闩
 *   （800ms，超时回空串，C 侧保 vendored 直通语义）——事件类 marshal 纪律的
 *   唯一同步返回特例（EngineEvents KDoc 披露）。
 *
 * ## 探针面（挂账⑥ T-D5 终裁）
 * - nativeProbeSmokeStart/Stop **已移除**（T-D1 挂账承诺的「换真」路径：冒烟改走
 *   真 [start]/[stop]，EngineRtspSmokeInstrumentedTest 同步迁移）；
 * - pairVerifySelftest/streamChannelSelftest/ntpClockSelftest **保留为 instrumented
 *   资产**（无 Apple 客端口径的密码学/回环 runtime 验证面，非 §2.2 契约；
 *   tools/airplay_smoke.py --pair-verify/--d4 与 androidTest 消费）。
 *
 * 时序（plan T-B3）：`System.loadLibrary("airplay")` 在 object init 块——首次引用
 * 本单例时加载（plan 声明的时序锚）。
 */
object JniAirPlayEngine : AirPlayEngine {

    private const val TAG = "airplay-probe"

    /** nativeVersion 连通探针期望串（airplay_config.h AIRPLAY_ENGINE_VERSION 同源——A-2 契约）。 */
    const val EXPECTED_VERSION = "airplay-engine-0"

    /** 包队列容量（≈8s 镜像码率富余；溢出丢最旧）。 */
    private const val PACKET_QUEUE_CAPACITY = 256

    /** onAudioFormatQuery 主线程闩超时（SETUP 期同步问询，见类 KDoc 特例披露）。 */
    private const val FORMAT_QUERY_TIMEOUT_MS = 800L

    init {
        System.loadLibrary("airplay")
    }

    /**
     * 连通探针（A-3 挂账回补点）：调 native 版本串并 logcat 断言面输出
     * （`adb logcat -s airplay-probe`，G1 允许的 adb 脚本化验证面）。
     * 返回 `airplay-engine-0` 即 JNI 链+OpenSSL/libplist 静态链接面全通
     * （链坏时 native 侧降级返回 `airplay-engine-link-broken`——probe.c 语义）。
     */
    fun probe(): String {
        val version = nativeVersion()
        Log.i(TAG, "engine probe: $version")
        return version
    }

    private external fun nativeVersion(): String

    // ------------------------------------------------------------ 上行包派发面（W6-E 消费口径）

    /**
     * 高频包载荷（引擎→管线）。[isVideo]=video/audio 分路；[kind]=包类型
     * （video：§2.2 type，实况恒 0——对照表见 EngineEvents；audio：RAOP ct
     * 真值域 0=PCM/2=ALAC/8=AAC-ELD——E-3 ①席 C-1 勘误：原 0/1/2/3 系 cn 声明域
     * 混同作废，两域分离禁再混同，映射单点=RaopCodec.fromCt）；[data]=帧字节；[timestamp]=video
     * ntp_time_local（本机钟线，R7 同步直接可用）/ audio rtpTs。
     */
    class AirPlayPacket(
        val isVideo: Boolean,
        val kind: Int,
        val data: ByteArray,
        val timestamp: Long,
    )

    /** 解码线程派发接口（管线 W6-E 消费；实现侧自持解码线程纪律——本回调已在派发线程）。 */
    fun interface PacketSink {
        fun onPacket(packet: AirPlayPacket)
    }

    private val packetQueue = ArrayBlockingQueue<AirPlayPacket>(PACKET_QUEUE_CAPACITY)

    @Volatile
    private var packetSink: PacketSink? = null

    /** 注册包消费面（null=停收——队列照排空丢弃）。可在任意线程调用。 */
    fun setPacketSink(sink: PacketSink?) {
        packetSink = sink
    }

    private val dispatchThread = Thread {
        while (true) {
            val packet = try {
                packetQueue.poll(1, TimeUnit.SECONDS) ?: continue
            } catch (_: InterruptedException) {
                continue
            }
            val sink = packetSink
            if (sink != null) {
                runCatching { sink.onPacket(packet) }
                    .onFailure { Log.w(TAG, "packet sink threw: ${it.message}") }
            } // sink null → 丢弃（包面无事件语义）
        }
    }.apply {
        name = "airplay-packet-dispatch"
        isDaemon = true
        start()
    }

    private fun enqueuePacket(packet: AirPlayPacket) {
        while (!packetQueue.offer(packet)) {
            packetQueue.poll() // 溢出丢最旧（直播面保新鲜帧）
        }
    }

    // ------------------------------------------------------------ 上行事件 marshal 面（C 直调入口，JNI 线程）

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun postEvent(where: String, block: () -> Unit) {
        mainHandler.post {
            // 投递时点二次核门（挂账④：stop 后在途丢弃）
            if (running.get()) {
                runCatching { block() }
                    .onFailure { Log.w(TAG, "event dispatch threw at $where: ${it.message}") }
            }
        }
    }

    /**
     * ct（RAOP codec id）→ codec 字符串（§2.2 onAudioPacket 载荷）——**单点引用**
     * [io.easebeam.airplay.audio.RaopCodec]（E-3 防双写收敛：D-5 挂账②移交，映射唯一
     * 权威面=RaoCodec 枚举；本函数为契约面形态收口——sink 路径实况仍裸传 ct，见
     * onNativeAudioPacket；E-3 前为死代码，现仅供契约一致性维护）。
     */
    private fun codecName(ct: Int): String =
        RaopCodec.fromCt(ct)?.wireName ?: RaopCodec.fallbackName(ct)

    // ---- C 侧直调（jni_bridge.c s_mids 注册面；签名与 C 侧逐字耦合，禁单边改）。
    //    @JvmName 钉 JVM 名（internal 函数默认带模块后缀 mangling——JNI GetMethodID 按裸名查找，
    //    无 @JvmName 即 NoSuchMethodError——instrumented 实证修复）。 ----

    @JvmName("onNativeVideoPacket")
    internal fun onNativeVideoPacket(type: Int, data: ByteArray, ptsNtp: Long) {
        if (!running.get()) return
        enqueuePacket(AirPlayPacket(isVideo = true, kind = type, data = data, timestamp = ptsNtp))
    }

    @JvmName("onNativeAudioPacket")
    internal fun onNativeAudioPacket(ct: Int, data: ByteArray, rtpTs: Long) {
        if (!running.get()) return
        enqueuePacket(AirPlayPacket(isVideo = false, kind = ct, data = data, timestamp = rtpTs))
    }

    @JvmName("onNativeStarting")
    internal fun onNativeStarting(name: ByteArray?, deviceId: ByteArray?, peerAddr: ByteArray?, streamType: Int) {
        val nameStr = name?.let { String(it, Charsets.UTF_8) }
        val idStr = deviceId?.let { String(it, Charsets.UTF_8) }
        val peerStr = peerAddr?.let { String(it, Charsets.UTF_8) } // conn_init accept 面（patch 0005）；空=兼容路径 null
        val type = if (streamType == 1) SessionStreamType.AUDIO_ONLY else SessionStreamType.MIRRORING
        postEvent("onSessionStarting") { listener?.onSessionStarting(nameStr ?: "", idStr ?: "", type, peerStr) }
    }

    @JvmName("onNativeMirrorStreamReady")
    internal fun onNativeMirrorStreamReady() {
        postEvent("onMirrorStreamReady") { listener?.onMirrorStreamReady() }
    }

    @JvmName("onNativeStreamParams")
    internal fun onNativeStreamParams(width: Float, height: Float) {
        // fps 恒 30（D-AP9 白名单——vendored 无 fps 通报面，对照表披露）
        postEvent("onStreamParams") { listener?.onStreamParams(width.toInt(), height.toInt(), 30) }
    }

    @JvmName("onNativeVideoReset")
    internal fun onNativeVideoReset(resetType: Int) {
        postEvent("onVideoReset") { listener?.onVideoReset() }
    }

    @JvmName("onNativeFlush")
    internal fun onNativeFlush(channel: Int) {
        postEvent("onFlush") {
            if (channel == 0) listener?.onAudioFlush() else listener?.onVideoFlush()
        }
    }

    @JvmName("onNativeMetadata")
    internal fun onNativeMetadata(
        title: ByteArray?,
        artist: ByteArray?,
        album: ByteArray?,
        art: ByteArray?,
    ) {
        postEvent("onMetadata") {
            listener?.onMetadata(
                title?.let { String(it, Charsets.UTF_8) },
                artist?.let { String(it, Charsets.UTF_8) },
                album?.let { String(it, Charsets.UTF_8) },
                art,
            )
        }
    }

    @JvmName("onNativeFeedbackTimeout")
    internal fun onNativeFeedbackTimeout() {
        postEvent("onFeedbackTimeout") { listener?.onFeedbackTimeout() }
    }

    @JvmName("onNativeEnded")
    internal fun onNativeEnded(reason: String) {
        postEvent("onSessionEnded") { listener?.onSessionEnded(reason) }
    }

    /** 同步问询（特例，见类 KDoc）：主线程 marshal+有界闩；超时/无 listener 回 ""。 */
    @JvmName("onNativeAudioFormatQuery")
    internal fun onNativeAudioFormatQuery(ct: Int, spf: Int, audioFormat: Long): String {
        listener ?: return ""
        val latch = CountDownLatch(1)
        val answerRef = java.util.concurrent.atomic.AtomicReference("")
        mainHandler.post {
            try {
                val cur = listener
                if (running.get() && cur != null) {
                    answerRef.set(runCatching { cur.onAudioFormatQuery() }.getOrDefault(""))
                }
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(FORMAT_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val answer = if (completed) answerRef.get() else ""
        Log.d(TAG, "audio format query ct=$ct spf=$spf fmt=$audioFormat -> \"$answer\"")
        return answer
    }

    // ------------------------------------------------------------ 下行（§2.2 下行表）

    /** Ed25519 身份 PEM 路径（app filesDir；生产=W6-E 经
     * [io.easebeam.airplay.network.AirPlayIdentity.KEYSTORE_FILENAME] 装配；
     * 冒烟=instrumented 自写 PEM）。未设置即 start 即刻失败（不触 native）。 */
    @Volatile
    var identityKeystorePath: String? = null

    private val running = AtomicBoolean(false)

    @Volatile
    private var listener: EngineEvents? = null

    override fun setListener(l: EngineEvents?) {
        listener = l // start 前注册合法（AirPlayEngine 契约）；C 面不感知（路由全在本类）
    }

    override fun start(config: ReceiverSessionConfig) {
        val keyfile = identityKeystorePath
            ?: throw IllegalStateException("identityKeystorePath not set (filesDir PEM, see AirPlayIdentity.KEYSTORE_FILENAME)")
        require(config.ed25519PublicKey.size == 32) {
            "ed25519PublicKey must be 32B raw, got ${config.ed25519PublicKey.size}"
        }
        val mac = normalizeMacForC(config.mac)
        packetQueue.clear()
        // 门先开：start 成功前 C 上抛门仍关（nativeStart 内先 active=0，成功才置 1），
        // 事件不可能早于 httpd 监听；本门仅防 marshal 窗口期误投。
        running.set(true)
        val rc = nativeStart(
            config.portGroup,
            config.deviceName,
            mac,
            config.featuresBitmask,
            config.ed25519PublicKey,
            keyfile,
        )
        if (rc != 0) {
            running.set(false)
            throw IllegalStateException(
                "engine start failed rc=$rc (-1 参数/单槽冲突, -2 状态机初始化失败, -3 httpd 启动失败)",
            )
        }
        Log.i(TAG, "engine started portGroup=${config.portGroup} features=${config.featuresBitmask}")
    }

    override fun stop() {
        running.set(false) // 挂账④：先关门——在途事件丢弃、包队列排空（与 Fake 同语义）
        packetQueue.clear()
        nativeStop() // C 侧上抛门同步关闭+全通道 teardown+端口释放（幂等）
        packetQueue.clear() // 再次排空 stop 前瞬时入队的残余包
        Log.i(TAG, "engine stopped")
    }

    /** C 引擎监听面在跑（httpd running；冒烟/PortGate 复跑辅助断言面）。 */
    fun isRunning(): Boolean = nativeIsRunning() == 1

    /** MAC 归一化（任意分隔形态→冒号小写 17 字符，C 侧 parse_mac_colon 契约）。 */
    private fun normalizeMacForC(mac: String): String {
        val hex = mac.replace(":", "").replace("-", "").replace(" ", "").lowercase()
        require(hex.length == 12 && hex.all { it.isDigit() || it in 'a'..'f' }) {
            "invalid mac: $mac"
        }
        return hex.chunked(2).joinToString(":")
    }

    private external fun nativeStart(
        portGroup: Int,
        deviceName: String,
        mac: String,
        featuresBitmask: String,
        ed25519PublicKey: ByteArray,
        keyfilePath: String,
    ): Int

    private external fun nativeStop()

    private external fun nativeIsRunning(): Int

    // ------------------------------------------------------------ 身份与 instrumented 自测资产

    // ---- T-D2 Ed25519 长期身份 ensure（plan T-D2 步骤 4；编排骨排=pair_verify_glue.c）。
    //      加载/创建 [keyfilePath] PEM（app filesDir，C 引擎身份存储），返回 32B 原始公钥；
    //      **私钥不出 C 边界**（不进 Kotlin 堆/不落 Prefs——plan T-D2 红线严格执行：
    //      Prefs 仅持久化公钥 hex，见 AirPlayIdentity）。失败返回 null。
    fun ensureEd25519Identity(keyfilePath: String): ByteArray? =
        nativeEnsureEd25519Identity(keyfilePath)

    private external fun nativeEnsureEd25519Identity(keyfilePath: String): ByteArray?

    // ---- T-D2 pair-verify M1-M4 本机回环自测（挂账⑥终裁：保留为 instrumented 资产
    //      ——非 §2.2 上抛契约面；X25519 ECDH→M2 验签→M3 签名→M4 finish→篡改拒绝，
    //      vendored pairing/crypto 全真路径，无 Apple 客端口径的 runtime 验证面）。
    //      0=全过，负值=失败步骤码。
    internal fun pairVerifySelftest(): Int = nativePairVerifySelftest()

    private external fun nativePairVerifySelftest(): Int

    // ---- T-D4 流通道回环自测（挂账⑥终裁：保留为 instrumented 资产，非 §2.2 契约）。
    //      streamChannelSelftest(holdSeconds=0)：镜像 7100 回环全断言（128B 头
    //      type 2/1/0 分路+AES-CTR 解密内容+avcC 缓存 prepend+params/codec 出口）；
    //      holdSeconds>0：保持窗模式（tools/airplay_smoke.py --d4 外部灌包观察，
    //      G1 脚本化）。
    //      ntpClockSelftest()：7011 NTP 主时钟应答交换（vendored raop_ntp 纯客户端
    //      语义，脚本扮演应答方）。
    //      两测 0=全过，负值=失败步骤码（见 stream_glue.c）。
    internal fun streamChannelSelftest(holdSeconds: Int = 0): Int =
        nativeStreamChannelSelftest(holdSeconds)

    internal fun ntpClockSelftest(): Int = nativeNtpClockSelftest()

    private external fun nativeStreamChannelSelftest(holdSeconds: Int): Int

    private external fun nativeNtpClockSelftest(): Int
}

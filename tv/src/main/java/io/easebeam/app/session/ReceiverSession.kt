package io.easebeam.app.session

/**
 * 跨协议接收会话抽象（主 spec §1.2 C1 / T8 ②席 I-1）。
 *
 * AirPlaySession（W6-E）与 DLNA 侧薄适配器 DlnaReceiverSessionAdapter（T-B2）各自实现本接口，
 * [io.easebeam.app.CastBus.session] 槽在 T-B2 换型后挂本接口类型（domain 零改动）。
 *
 * **取舍披露（I-1 二选一）**：按 spec §1.2 字面取 `onEvent(event)` 形态——
 * 会话实现以 `onEvent` 作为事件上抛入口（引擎/内部状态机驱动侧调用，会话实现负责
 * 分派到落点/UI 面），而非 `listener` 属性注册面。字面对齐 spec I-1 三方法签名。
 *
 * 纯 Kotlin 契约面：零 Android framework 依赖（JVM 单测可跑）。
 */
interface ReceiverSession {

    /** 会话启动入口。config 五字段见 [ReceiverSessionConfig]。 */
    fun start(config: ReceiverSessionConfig)

    /**
     * 会话拆除入口。抢占协议（D-AP4）：新逻辑会话入槽前由槽协议调用旧会话
     * `teardown("已切换到新设备")`；旧侧收敛后须上抛 [ReceiverSessionEvent.Ended]。
     * 线程纪律：实现须在 teardown 返回前同步收敛 Ended；Ended 经 onEvent 派发时若处于
     * 槽协议锁内（CastBus.claim 抢占路径），消费方禁止同步再入 claim/clearSlot（自锁）。
     * reason 为人读中文字符串（spec I-1 字面 String，不设枚举——spec 字面为准）。
     */
    fun teardown(reason: String)

    /** 事件上抛入口（I-1 字面）：引擎/状态机驱动侧经此推入 sealed 事件，实现内部分派。 */
    fun onEvent(event: ReceiverSessionEvent)
}

/**
 * 会话启动配置（spec §1.2 I-1 config 五字段）。
 *
 * @param portGroup 端口组基端口（AirPlay 组=7000：7000 RTSP 引擎单监听面，_airplay/_raop
 *   双服务同公告 7000——v1.5 勘误 M-2 口径①（T-D5 落地）；7100 镜像、UDP 6000/6001/7011
 *   由 C 引擎按组内固定常量取用——D-AP6 任一被占即整组禁用）。
 * @param deviceName mDNS 实例名（「逸映-XXXX」，与 DLNA friendlyName 一致——D-AP5）。
 * @param mac 无分隔大写 MAC（进 RAOP 实例名 `<MAC>.<name>@<name>`——D-AP5）。
 * @param featuresBitmask features 位串，格式 `<低32位>,<高32位>`（与 TXT features 键同源——T-D5）。
 * @param ed25519PublicKey Ed25519 长期公钥（pair-verify M1 签名用；T-C2 占位、T-D2 补实）。
 */
data class ReceiverSessionConfig(
    val portGroup: Int,
    val deviceName: String,
    val mac: String,
    val featuresBitmask: String,
    val ed25519PublicKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is ReceiverSessionConfig &&
        portGroup == other.portGroup &&
        deviceName == other.deviceName &&
        mac == other.mac &&
        featuresBitmask == other.featuresBitmask &&
        ed25519PublicKey.contentEquals(other.ed25519PublicKey)

    override fun hashCode(): Int =
        ((portGroup * 31 + deviceName.hashCode()) * 31 + mac.hashCode()) * 31 +
            featuresBitmask.hashCode() * 31 + ed25519PublicKey.contentHashCode()
}

/** 会话流类型（spec §3.2 状态机落点 MIRRORING | AUDIO_ONLY）。 */
enum class SessionStreamType { MIRRORING, AUDIO_ONLY }

/** [ReceiverSessionEvent.Flush] 分路通道（I-终1：镜像丢帧与音频丢缓冲分路）。 */
enum class Channel { AUDIO, VIDEO }

/**
 * 会话事件族（spec §1.2 I-1 sealed class，载荷逐字对齐 §2.2 JNI 回调面）。
 * 全部事件子集穷举消费（when 编译期检查）。
 */
sealed class ReceiverSessionEvent {

    /**
     * 会话开始建链：对端名/设备 id/流类型/对端 IP（CONNECTING 态入口——§3.2）。
     *
     * **peerAddr（M8 P-C / plan I-1——姊妹 spec v1.5 勘误①清偿）**：对端 IP 文本，
     * C 引擎 conn_init accept 面捕获（vendored patch 0005 通道——上游回调面
     * cls-only 无对端地址，见 EngineEvents.onSessionStarting KDoc）。null=兼容
     * 路径（捕获失败/Fake 注入/AirPlaySessionDebugReceiver 广播面），UI 侧连接中
     * 地址行兜底 deviceId（既有 addr=deviceId 口径保持为回退语义，非缺省展示）。
     * 默认值参数=契约面只读扩展（G5：既有三参构造点零改动编译）。
     */
    data class Starting(
        val peerName: String,
        val deviceId: String,
        val streamType: SessionStreamType,
        val peerAddr: String? = null,
    ) : ReceiverSessionEvent()

    /** 镜像流就绪（avcC 已收，可建解码器）。 */
    object StreamReady : ReceiverSessionEvent()

    /** 流参数协商结果（MediaFormat 创建入参）。 */
    data class StreamParams(val width: Int, val height: Int, val fps: Int) : ReceiverSessionEvent()

    /** 视频包（§2.2 onVideoPacket：type 0 视频流/1 avcC/2 心跳；ptsNtp=NTP 时间戳基）。 */
    data class VideoPacket(val type: Int, val data: ByteArray, val ptsNtp: Long) : ReceiverSessionEvent() {
        override fun equals(other: Any?): Boolean = other is VideoPacket &&
            type == other.type && data.contentEquals(other.data) && ptsNtp == other.ptsNtp

        override fun hashCode(): Int = (type * 31 + data.contentHashCode()) * 31 + ptsNtp.hashCode()
    }

    /** 音频帧（§2.2 onAudioPacket：AAC-ELD 或 ALAC 帧；rtpTs=RTP 时间戳）。 */
    data class AudioPacket(val codec: String, val data: ByteArray, val rtpTs: Long) : ReceiverSessionEvent() {
        override fun equals(other: Any?): Boolean = other is AudioPacket &&
            codec == other.codec && data.contentEquals(other.data) && rtpTs == other.rtpTs

        override fun hashCode(): Int = (codec.hashCode() * 31 + data.contentHashCode()) * 31 + rtpTs.hashCode()
    }

    /** RAOP 元数据（纯音频态 UI：标题/艺术家/专辑/封面；art 空时 null——光斑残影兜底）。 */
    data class Metadata(
        val title: String?,
        val artist: String?,
        val album: String?,
        val art: ByteArray?,
    ) : ReceiverSessionEvent() {
        override fun equals(other: Any?): Boolean = other is Metadata &&
            title == other.title && artist == other.artist && album == other.album &&
            (art == null) == (other.art == null) &&
            (art == null || art.contentEquals(other.art))

        override fun hashCode(): Int = ((title.hashCode() * 31 + artist.hashCode()) * 31 + album.hashCode()) * 31 +
            (art?.contentHashCode() ?: 0)
    }

    /** 通道冲刷（I-终1 分路：AUDIO=丢 AudioTrack 缓冲；VIDEO=镜像丢帧/解码器冲刷）。 */
    data class Flush(val channel: Channel) : ReceiverSessionEvent()

    /** 视频硬重置（旋转/亮屏 type 1 重发场景：重建解码器但不拆会话）。 */
    object VideoReset : ReceiverSessionEvent()

    /** 反馈超时（对端心跳丢失）。 */
    object FeedbackTimeout : ReceiverSessionEvent()

    /** 音频格式协商查询（A13 第 5 例面）。 */
    object FormatQuery : ReceiverSessionEvent()

    /** 会话终了（抢占/用户停止/网络切换/异常——落点按态分派 §3.2）。 */
    data class Ended(val reason: String) : ReceiverSessionEvent()
}

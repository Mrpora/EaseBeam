package io.easebeam.airplay

import io.easebeam.app.session.SessionStreamType

/**
 * 引擎级上行回调接口（主 spec §2.2 上行表——plan T-B3 步骤 1「按表逐字」）。
 *
 * **载荷对齐披露**：方法集与 §2.2 上行表逐行一一对应。plan 步骤 1 文字记
 * 「上行 11 项」，但其列名清单与 spec §2.2 上行表均为 **12 行**（onAudioFlush 与
 * onVideoFlush 各占一行；I-终1 Flush 分路的引擎侧形态）——本接口按表取 12 方法，
 * 名称逐字对齐表列（onSessionStarting/onMirrorStreamReady/onVideoPacket/onAudioPacket/
 * onMetadata/onFeedbackTimeout/onSessionEnded/onAudioFlush/onVideoFlush/onVideoReset/
 * onStreamParams/onAudioFormatQuery）。与 session 侧 [io.easebeam.app.session.ReceiverSessionEvent]
 * 十一事件的映射：Flush(channel) 一事件分派到 onAudioFlush/onVideoFlush 两回调，
 * 其余一一对应（映射实现见 [FakeAirPlayEngine.emit]，T-D5 JNI marshal 同表复用）。
 *
 * ## 线程纪律（spec §2.2 线程模型段 + 挂账⑧ v1.5 勘误 B-2 ②席——严格执行）
 * - **高频包直通**：[onVideoPacket]/[onAudioPacket] **不经主线程 marshal**——真实现
 *   （JniAirPlayEngine）直通 JNI 线程入无锁队列（ArrayBlockingQueue），由引擎内置
 *   派发线程（解码线程派发接口 PacketSink，管线 W6-E 消费口径）投递；消费实现
 *   禁在本回调做解码/分配重对象。
 * - **事件类 marshal 主线程**：其余事件（含 [onMetadata]/[onStreamParams]/[onVideoReset]/
 *   [onAudioFlush]/[onVideoFlush]/[onSessionEnded]/[onFeedbackTimeout]/
 *   [onMirrorStreamReady]/[onSessionStarting]）真实现经主线程 Handler marshal，
 *   消费面所见恒主线程。
 * - 同步问询特例：[onAudioFormatQuery] 有返回值契约（SETUP 期 C 侧等应答），真实现
 *   为「主线程 marshal+有界闩（800ms 超时回空串）」——事件类纪律的唯一同步特例。
 * - **停机在途处置（①席挂账，真实现与 Fake 同语义披露）**：stop 后在途事件
 *   **丢弃**（不缓存不重放）——JniAirPlayEngine 投递时点二次核门+C 侧上抛门双关；
 *   FakeAirPlayEngine「stop 后 emit 不投递」同款（FakeAirPlayEngineTest 生命周期
 *   契约用例）。
 *
 * ## 包 type 对照表（挂账⑥/⑦终裁——按 vendored UxPlay 1.73.6 实况，§2.2 表字面 ×
 * D-4 evidence §2-2/§8 移交；映射落点=rtsp_glue.c T-D5 对照表 + [JniAirPlayEngine]）
 * - **type 0（视频流帧）**：唯一经 [onVideoPacket] 到达 Kotlin 的形态——解密后
 *   Annex-B（前一 type1 的 SPS/PPS 已被 vendored 缓存并 **prepend 进本帧头**，
 *   首帧即含参数集 in-band）；ptsNtp=ntp_time_local（本机钟线，§3.3 NTP 基直接可用）。
 * - **type 1（avcC）**：**无独立包上行**——vendored 内部缓存+触发 codec/params
 *   出口（video_set_codec 仅首定/错配，raop_rtp_mirror.c:711-725；尺寸经
 *   video_report_size→[onStreamParams]）。即「解析 avcC 前缀是否实际到达 Kotlin」
 *   终裁=**以 prepend 布局随 type0 帧到达（SPS/PPS 并入 type0 帧）**，Kotlin 侧
 *   T-E2 建解码器扫首帧 SPS/PPS 或直接 in-band 喂 MediaCodec；解码器重建以
 *   params 变化为键（v1.5 勘误，不等 codec 事件）。
 * - **type 2（心跳）**：vendored 内部全消费（仅 DEBUG 行）——终裁=**no-op，
 *   不映射任何 [EngineEvents] 事件**（上游无对应事件面，独立事件不增设）。
 */
interface EngineEvents {

    /**
     * 客户端名/deviceId/流类型/对端 IP——pair-verify 通过后、建链协商期 → UI「连接中」态。
     *
     * T-D5 时点对照（vendored 实况）：report_client_request（SETUP handler 内，
     * 身份已知）只带身份不带流型，流型由本连接首个方向性回调解析
     * （audio_get_format→AUDIO_ONLY / mirror_video_running(true)→MIRRORING）——
     * 发射仍在「建链协商期」（镜像 SETUP 110 在 handler 内即启动 mirror 接收），
     * 恰一次/连接。
     *
     * **peerAddr 口径（M8 P-C / plan I-1——v1.5 勘误①清偿）**：对端 IP 文本，
     * 数据源=C 引擎 conn_init accept 面（vendored patch 0005 签名扩展透传
     * `raop_conn_t.remote`，glue utils_ipaddress_to_string 文本化——上游回调面
     * cls-only 无对端通道，故走 patch 路线）。null=兼容路径（捕获失败/Fake 注入），
     * UI 侧兜底 deviceId（[io.easebeam.app.session.ReceiverSessionEvent.Starting]
     * peerAddr 同口径）。
     */
    fun onSessionStarting(
        name: String,
        deviceId: String,
        streamType: SessionStreamType,
        peerAddr: String? = null,
    )

    /** SETUP 完成（110 分派即启动 mirror 接收），等 Kotlin 侧 surface 就绪确认（surface 经 Kotlin 管线，不透传 C）。 */
    fun onMirrorStreamReady()

    /** 每视频包：**实况恒 type 0**（type1/2 对照表见接口 KDoc）+载荷（Annex-B，
     * SPS/PPS 已 prepend in-band）+NTP 时间戳（ntp_time_local 本机钟线）。 */
    fun onVideoPacket(type: Int, data: ByteArray, ptsNtp: Long)

    /** 每音频帧：AAC-ELD 或 ALAC 帧（codec=ct 映射 pcm/alac/aac-lc/aac-eld）+ RTP 时间戳。
     * **直通派发线程**（接口 KDoc 线程纪律——禁本回调解码）。 */
    fun onAudioPacket(codec: String, data: ByteArray, rtpTs: Long)

    /**
     * DMAP 解析产物（RAOP SET_PARAMETER 元数据包）：C 侧 glue 最小解析
     * minm（歌名）/asar（艺术家）/asal（专辑）三键（uxplay.cpp 同构走查）；
     * 封面 art 非空携带（coverart 晚到时重发本事件携新 art——单事件面更新，披露）。
     * 其余 DMAP 键不解析（**M-2 红线：progress payload 禁解析**——audio_set_progress
     * 在 C 侧即丢弃）。字段可空（缺键/缺封面）。
     */
    fun onMetadata(title: String?, artist: String?, album: String?, art: ByteArray?)

    /**
     * /feedback 心跳静默 >15s（≈1s 节奏连缺 15 次，spec §3.5「UxPlay -reset 语义」）→
     * 判掉线。判定器=引擎 glue 看门狗（vendored lib 无缺漏计时面，1.73.6 实况）；
     * 单次/连接（会话终结判定归 W6-E 状态机，引擎不拆连接）。
     */
    fun onFeedbackTimeout()

    /**
     * 客户端断开/抢占/错误——teardown 或异常。**恰一次/连接**（vendored conn_destroy
     * 单点收敛；conn_reset（镜像 ECONNRESET/断链）与 TEARDOWN 同收敛至此，reason
     * 人读中文）。
     *
     * **线程纪律（对齐 ReceiverSession.teardown KDoc，B-3 ②席挂账延伸）**：真实现
     * 在 teardown 收敛路径上**同步**发出本回调（ Ended 同步收敛语义）；消费方若在
     * 槽协议锁内（CastBus.claim 抢占路径）收到本回调，**禁同步再入 claim/clearSlot**
     * （自锁）——须投递/排队到锁外处理。
     */
    fun onSessionEnded(reason: String)

    /** FLUSH（音频）——Kotlin 侧丢 AudioTrack 缓冲帧挂点（I-终1 AUDIO 分路）。 */
    fun onAudioFlush()

    /** FLUSHBUFFERED（视频）——镜像丢帧挂点（I-终1 VIDEO 分路）。 */
    fun onVideoFlush()

    /** 镜像流重置（区别于会话结束——重建解码器不拆会话；vendored video_reset 全型
     * faithful 透传：NOHOLD 接管/RTP 关停等）。 */
    fun onVideoReset()

    /** 镜像协商完成——MediaFormat 创建依据（jqssun video_report_size 同位）。
     * fps 恒 30（D-AP9 白名单——vendored 无 fps 通报面，常量裁决披露）。 */
    fun onStreamParams(width: Int, height: Int, fps: Int)

    /**
     * 编解码能力问询（`audio_get_format`，SETUP 期同步调用）——返回**静态应答**
     * （cn=0,1,2,3 声明集，I7 全量声明不随会话收窄）。T-D5 落地口径（B-3 披露的
     * 收口）：返回值经 JNI 过界作**声明面校验**（C 侧与 TXT cn 声明一致性核对）；
     * SETUP 数值协商真值保持 vendored 直通不改写（上游 uxplay.cpp 同款）——
     * 声明面与协商面分离，见 evidence m6-d5。
     */
    fun onAudioFormatQuery(): String
}

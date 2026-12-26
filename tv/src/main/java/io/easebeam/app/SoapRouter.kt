package io.easebeam.app

import android.util.Log
import io.easebeam.app.discovery.DlnaDiscoveryAgent
import io.easebeam.app.history.PlayRecorder
import io.easebeam.app.history.RecordContext
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.app.live.parse.LiveSourceValidator
import io.easebeam.domain.cast.CastSession
import io.easebeam.domain.cast.TransportState
import io.easebeam.domain.upnp.DidlTitle
import io.easebeam.domain.upnp.SoapRequest
import io.easebeam.domain.upnp.SoapResponses
import io.easebeam.domain.upnp.UpnpTime
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Sink 协议能力静态清单：与 DeviceDescription.CM_SCPD 的 SinkProtocolInfo defaultValue
 * 逐字一致（SCPD 声明 = 实现承诺，spec 附录 C）。全部为 urn 型协议 token，无网络端点；
 * B 站等 sender 按 Sink 列表子串匹配（*.m3u8 / application/x-mpegURL / video/mp4 等）
 * 决定是否显示投屏按钮。文件级单一常量：SoapRouter（GetProtocolInfo 响应）与
 * ControlServer（CM 的 GENA 一次性初始事件）共享，禁止另拷一份（fix 轮裁决③）。
 */
const val SINK_PROTOCOL_INFO =
    "http-get:*:video/mp4:*," +
        "http-get:*:video/mpeg:*," +
        "http-get:*:audio/mpeg:*," +
        "http-get:*:image/jpeg:*," +
        "http-get:*:image/png:*," +
        "http-get:*:application/x-mpegURL:*," +
        "http-get:*:application/vnd.apple.mpegurl:*," +
        "http-get:*:video/mp2t:*," +
        "http-get:*:audio/mp4:*," +
        "http-get:*:video/x-matroska:*," +
        "http-get:*:video/x-flv:*," +
        "http-get:*:*.m3u8:*"

/**
 * 音量桥：SoapRouter 与真实音量系统之间的最小接口（Task 8 的 AudioManagerBridge 实现，
 * STREAM_MUSIC，0-100 与系统最大音量线性映射）。
 *
 * 实现方要求：volume 返回当前音量（0..100）；setVolume 线程安全——SOAP 请求在
 * ControlServer 连接线程上直接调用；muted 在 M1 恒 false（SetMute 为假接受，
 * GetMute 恒回 0，见 spec 附录 C）。
 */
interface VolumeBridge {
    val volume: Int
    val muted: Boolean
    fun setVolume(v: Int)
}

/**
 * SOAP 分发器：把 ControlServer 送来的控制请求路由到 CastSession 状态机与音量桥。
 * 路由表 = spec 附录 C 全表（AVT 11 action / RCS 6 / CM 3）。
 *
 * 错误码约定（UPnP 标准）：
 * - 未知 action → fault 401 Invalid Action；
 * - SOAP 解析失败 / 关键参数不可解析（Seek 的 Unit/Target、SetVolume 的 DesiredVolume）→ fault 402 Invalid Args；
 * - action 执行期意外异常 → fault 501 Action Failed（兜底，不向 sender 泄漏堆栈）。
 *
 * 渲染契约（T2）：SOAP 解析与响应渲染全部复用 domain（SoapRequest.parse /
 * SoapResponses.response/fault / DidlTitle.extract / UpnpTime）。SoapResponses 的
 * serviceType/action 参数未转义直接拼入 XML，只允许受信常量——本类所有调用点的两个
 * 参数均为本文件硬编码常量或 when 分支字面量，绝不传 sender 提供的内容
 * （req.serviceType/req.action 只用于 when 分发匹配，从不进入渲染参数）。
 *
 * 兼容性要点（spec §5，均在对应分支内注释）：
 * - SetAVTransportURI 后 domain 内自动播放（B 站等从不发 Play）；
 * - Play 的 Speed=1 忽略，显式可解析非 1 倍速才经 setPlaybackSpeed 生效（§5.3）；
 * - Seek 仅 REL_TIME；直播流 seek 由 CastSession.isLive 判定忽略；
 * - TrackMetaData 空时返回空串而非 NOT_IMPLEMENTED（§5.6）；
 * - GetCurrentTransportActions 按状态收紧（§5.5）。
 *
 * 线程模型：ControlServer 每连接一线程并发调用 handle()。CastSession 状态字段
 * @Volatile、PlayerPort 契约（线程安全 + position/duration 读取廉价）、VolumeBridge
 * 实现方保证线程安全，因此本类无锁。onVolumeChanged 由 ReceiverService 注入，
 * SetVolume 成功后回调以向 GENA 订阅者广播 RCS 事件（T8 接线）。
 */
class SoapRouter(
    /** 当前 AVT 会话；ControlServer 渲染 GENA 初始事件时也需读取，故公开为只读属性 */
    val session: CastSession,
    /** 音量桥；ControlServer 渲染 RCS 初始事件时也需读取，故公开为只读属性 */
    val volume: VolumeBridge,
    private val onVolumeChanged: () -> Unit,
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {

    /** 最近一次接受 SetAVTransportURI 的单调时刻（用于抑制起播初期 sender 冗余 Seek(0)）。 */
    @Volatile
    private var lastSetUriElapsedMs: Long = 0L

    /** 串行化 SetAVTransportURI 幂等判定 + setUri + 起播窗口时间戳，防止并发重试/重推 TOCTOU。 */
    private val avtWriteLock = Any()

    /**
     * 处理一次 SOAP 控制请求，返回响应或 fault envelope XML。
     * @param serviceKey 服务键，∈ AVT/RCS/CM（由 ControlServer 按 controlURL 映射）
     * @param soapActionHeader HTTP 头 SOAPACTION 原值（可 null → 解析失败 fault 402）
     * @param bodyXml SOAP envelope 原文
     */
    fun handle(serviceKey: String, soapActionHeader: String?, bodyXml: String): String {
        val service = SERVICE_TYPES[serviceKey.trim().uppercase()]
            ?: return fault(SERVICE_AVT, "UnknownService", FAULT_INVALID_ACTION, "Invalid Action")
        val req = SoapRequest.parse(soapActionHeader, bodyXml)
            ?: return fault(service, "UnknownAction", FAULT_INVALID_ARGS, "Invalid Args")
        return try {
            when (service) {
                SERVICE_AVT -> handleAvt(req)
                SERVICE_RCS -> handleRcs(req)
                else -> handleCm(req)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SOAP dispatch failed: action=${req.action} ${t.javaClass.simpleName}: ${t.message}")
            fault(service, "ActionFailed", FAULT_ACTION_FAILED, "Action Failed")
        }
    }

    // ------------------------------------------------------------ AVTransport（11 action）

    private fun handleAvt(req: SoapRequest): String = when (req.action) {
        "SetAVTransportURI" -> {
            val rawUri = req.args["CurrentURI"].orEmpty()
            val uri = rawUri.trim()
            if (uri.isEmpty() || !isAllowedUri(rawUri)) {
                // CurrentURI 是必需参数且仅允许受控流媒体 scheme（防 file:///content:// 等本地越权读取）；
                // 应用内本地/LAN 播放不走 SoapRouter，不受影响。
                if (uri.isNotEmpty()) {
                    Log.w(TAG, "SetAVTransportURI rejected: disallowed URI scheme")
                }
                fault(SERVICE_AVT, "SetAVTransportURI", FAULT_INVALID_ARGS, "Invalid Args")
            } else {
                synchronized(avtWriteLock) {
                    val (currentUri, currentState) = session.uriAndStateSnapshot()
                    if (
                        // T13 幂等短路：CurrentURI 精确相等且处于 PLAYING/TRANSITIONING → 立即回 OK，
                        // 不触碰 PlayRecorder / setUri / 播放器（消除 sender 超时重试/意外重推导致的从头播）。
                        // STOPPED / PAUSED_PLAYBACK / NO_MEDIA_PRESENT 不短路，保留显式重播意图。
                        uri == currentUri &&
                        (currentState == TransportState.PLAYING || currentState == TransportState.TRANSITIONING)
                    ) {
                        Log.i(TAG, "SOAP SetAVTransportURI: idempotent ok")
                        ok(SERVICE_AVT, "SetAVTransportURI")
                    } else {
                        val meta: String? = req.args["CurrentURIMetaData"]
                        val displayTitle = DidlTitle.extract(meta)
                        PlayRecorder.begin(
                            RecordContext.forPlay(
                                uri = uri,
                                lanProtocol = null,
                                serverId = "",
                                serverIdInStore = false,
                                title = displayTitle.orEmpty(),
                            ),
                        )
                        Log.i(TAG, "SOAP SetAVTransportURI: uri=${UrlRedactor.redact(uri)}")
                        session.setUri(uri, meta?.take(MAX_URI_METADATA_CHARS), displayTitle)
                        PlayRecorder.bindRevision(uri, session.playbackRevision)
                        // 在 setUri 完成后再更新起播时间窗，避免 Seek(0) 误作用到前一 URI
                        lastSetUriElapsedMs = clockMs()
                        ok(SERVICE_AVT, "SetAVTransportURI")
                    }
                }
            }
        }
        // §5.3：标准控制点每次都发 Speed=1，直接忽略以免覆盖遥控器倍速；
        // 只有显式可解析且非 1 的倍速才经 CastSession.setPlaybackSpeed（内含 0.25~4 校验）生效
        "Play" -> {
            val speed = req.args["Speed"]?.toFloatOrNull()
            Log.i(TAG, "SOAP Play: state=${session.state}")
            if (speed != null && speed != 1f) session.setPlaybackSpeed(speed)
            session.play()
            ok(SERVICE_AVT, "Play")
        }
        "Pause" -> {
            Log.i(TAG, "SOAP Pause: state=${session.state}")
            session.pause()
            ok(SERVICE_AVT, "Pause")
        }
        "Stop" -> {
            Log.i(TAG, "SOAP Stop: state=${session.state}")
            session.stop()
            ok(SERVICE_AVT, "Stop")
        }
        "Seek" -> {
            val unit = req.args["Unit"]?.trim()
            if (unit == null || !unit.equals("REL_TIME", ignoreCase = true)) {
                // SCPD 只声明 REL_TIME；其它 Unit（X_DLNA 等）不支持 → 402
                fault(SERVICE_AVT, "Seek", FAULT_INVALID_ARGS, "Invalid Args")
            } else {
                val ms = UpnpTime.parseRelTimeToMs(req.args["Target"])
                if (ms == null) {
                    fault(SERVICE_AVT, "Seek", FAULT_INVALID_ARGS, "Invalid Args")
                } else {
                    val state = session.state
                    val pos = session.positionMs()
                    val elapsed = clockMs() - lastSetUriElapsedMs
                    val inStartupWindow = lastSetUriElapsedMs > 0L &&
                        elapsed in 0L..STARTUP_SEEK_ZERO_GUARD_MS &&
                        pos < STARTUP_SEEK_ZERO_MAX_POS_MS &&
                        (state == TransportState.PLAYING || state == TransportState.TRANSITIONING)
                    if (ms == 0L && inStartupWindow) {
                        Log.i(TAG, "SOAP Seek(0) suppressed in startup window: elapsed=${elapsed}ms pos=${pos}ms")
                        ok(SERVICE_AVT, "Seek")
                    } else {
                        Log.i(TAG, "SOAP Seek: target=${ms}ms pos=${pos}ms state=$state")
                        // 直播流忽略 seek 由 CastSession.isLive 判定；范围 clamp 也在其中
                        session.seekTo(ms)
                        ok(SERVICE_AVT, "Seek")
                    }
                }
            }
        }
        "GetPositionInfo" -> {
            val rel = UpnpTime.formatMs(session.positionMs())
            response(
                SERVICE_AVT, "GetPositionInfo",
                mapOf(
                    "Track" to "1",
                    "TrackDuration" to UpnpTime.formatMs(session.durationMs()),
                    // §5.6：空元数据返回空串而非 NOT_IMPLEMENTED（sender 会拿去喂 XML 解析器）
                    "TrackMetaData" to (session.uriMetadata ?: ""),
                    "TrackURI" to (session.uri ?: ""),
                    "RelTime" to rel,
                    "AbsTime" to rel,
                    "RelCount" to "0",
                    "AbsCount" to "0",
                ),
            )
        }
        "GetTransportInfo" -> response(
            SERVICE_AVT, "GetTransportInfo",
            mapOf(
                "CurrentTransportState" to session.state.upnpValue,
                "CurrentTransportStatus" to "OK",
                "CurrentSpeed" to "1",
            ),
        )
        "GetMediaInfo" -> response(
            SERVICE_AVT, "GetMediaInfo",
            mapOf(
                "NrTracks" to if (session.uri != null) "1" else "0",
                "MediaDuration" to UpnpTime.formatMs(session.durationMs()),
                "CurrentURI" to (session.uri ?: ""),
                "CurrentURIMetaData" to (session.uriMetadata ?: ""),
                "NextURI" to "",
                "NextURIMetaData" to "",
                "PlayMedium" to "NETWORK",
                "RecordMedium" to "NOT_IMPLEMENTED",
                "WriteStatus" to "NOT_IMPLEMENTED",
            ),
        )
        "GetDeviceCapabilities" -> response(
            SERVICE_AVT, "GetDeviceCapabilities",
            mapOf(
                "PlayMedia" to "NETWORK",
                "RecMedia" to "NOT_IMPLEMENTED",
                "RecFormats" to "NOT_IMPLEMENTED",
            ),
        )
        "GetTransportSettings" -> response(
            SERVICE_AVT, "GetTransportSettings",
            mapOf(
                "PlayMode" to "NORMAL",
                "RecQualityMode" to "NOT_IMPLEMENTED",
            ),
        )
        // §5.5：按状态收紧（返回不存在的动作会让 sender 调出 401）；
        // 无媒体时为空列表（渲染为空元素，合法）
        "GetCurrentTransportActions" -> response(
            SERVICE_AVT, "GetCurrentTransportActions",
            mapOf("Actions" to session.transportActions().joinToString(",")),
        )
        else -> fault(SERVICE_AVT, "UnknownAction", FAULT_INVALID_ACTION, "Invalid Action")
    }

    // ------------------------------------------------------------ RenderingControl（6 action）

    private fun handleRcs(req: SoapRequest): String = when (req.action) {
        "GetVolume" -> response(
            SERVICE_RCS, "GetVolume",
            mapOf("CurrentVolume" to volume.volume.toString()),
        )
        "SetVolume" -> {
            val desired = req.args["DesiredVolume"]?.trim()?.toIntOrNull()
            if (desired == null) {
                fault(SERVICE_RCS, "SetVolume", FAULT_INVALID_ARGS, "Invalid Args")
            } else {
                volume.setVolume(desired.coerceIn(VOLUME_MIN, VOLUME_MAX))
                // 通知 ReceiverService 向 GENA 订阅者广播 RCS LastChange（T8 接线）
                onVolumeChanged()
                ok(SERVICE_RCS, "SetVolume")
            }
        }
        // 附录 C：恒 false——M1 无静音能力
        "GetMute" -> response(
            SERVICE_RCS, "GetMute",
            mapOf("CurrentMute" to "0"),
        )
        // 假接受：返回成功但不改变任何状态（部分 sender 会发 SetMute(0) 初始化）
        "SetMute" -> ok(SERVICE_RCS, "SetMute")
        // 空预设列表（SCPD PresetNameList 允许空串）
        "ListPresets" -> response(
            SERVICE_RCS, "ListPresets",
            mapOf("CurrentPresetNameList" to ""),
        )
        // no-op：没有可实现的真实预设
        "SelectPreset" -> ok(SERVICE_RCS, "SelectPreset")
        else -> fault(SERVICE_RCS, "UnknownAction", FAULT_INVALID_ACTION, "Invalid Action")
    }

    // ------------------------------------------------------------ ConnectionManager（3 action）

    private fun handleCm(req: SoapRequest): String = when (req.action) {
        "GetProtocolInfo" -> response(
            SERVICE_CM, "GetProtocolInfo",
            mapOf(
                "Source" to "",
                "Sink" to SINK_PROTOCOL_INFO,
            ),
        )
        // T3 契约：恒返回 "0"（单连接）；CM 服务不发 GENA 初始事件
        "GetCurrentConnectionIDs" -> response(
            SERVICE_CM, "GetCurrentConnectionIDs",
            mapOf("ConnectionIDs" to "0"),
        )
        "GetCurrentConnectionInfo" -> response(
            SERVICE_CM, "GetCurrentConnectionInfo",
            mapOf(
                "RcsID" to "0",
                "AVTransportID" to "0",
                "ProtocolInfo" to "",
                "PeerConnectionManager" to "",
                "PeerConnectionID" to "0",
                "Direction" to "Input",
                "Status" to "OK",
            ),
        )
        else -> fault(SERVICE_CM, "UnknownAction", FAULT_INVALID_ACTION, "Invalid Action")
    }

    // ------------------------------------------------------------ 渲染帮助

    private fun ok(serviceType: String, action: String): String =
        SoapResponses.response(serviceType, action, emptyMap())

    private fun response(serviceType: String, action: String, args: Map<String, String>): String =
        SoapResponses.response(serviceType, action, args)

    private fun fault(serviceType: String, action: String, code: Int, description: String): String =
        SoapResponses.fault(serviceType, action, code, description)

    internal companion object {
        private const val TAG = "SoapRouter"

        // UPnP 标准服务类型（受信常量：SoapResponses 未转义拼 XML，绝不传 sender 内容）
        private const val SERVICE_AVT = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val SERVICE_RCS = "urn:schemas-upnp-org:service:RenderingControl:1"
        private const val SERVICE_CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

        // UPnP 标准 fault 错误码
        private const val FAULT_INVALID_ACTION = 401
        private const val FAULT_INVALID_ARGS = 402
        private const val FAULT_ACTION_FAILED = 501

        private const val VOLUME_MIN = 0
        private const val VOLUME_MAX = 100

        /**
         * uriMetadata 入库钳制上限（fix 轮 3 N-1②，8K 字符≈8KB ASCII/转义 XML）：
         * 防 sender 经 SetAVTransportURI 灌满 256KB 元数据撑爆 GENA 事件 payload。
         */
        private const val MAX_URI_METADATA_CHARS = 8 * 1024

        /** 起播后冗余 Seek(0) 抑制时间窗（ms）。 */
        internal const val STARTUP_SEEK_ZERO_GUARD_MS = 10_000L

        /** 起播后冗余 Seek(0) 抑制最大当前位置（ms）。 */
        internal const val STARTUP_SEEK_ZERO_MAX_POS_MS = 15_000L

        private const val DNS_RESOLVE_TIMEOUT_MS = 1_500L

        private val dnsExecutor = ThreadPoolExecutor(
            0,
            6,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { r -> Thread(r, "soap-uri-dns").apply { isDaemon = true } },
        )

        /**
         * SetAVTransportURI 允许的远端流媒体 scheme 白名单（大小写不敏感，必须包含 `://` 且后续非空）。
         * 阻断 `file://`、`content://`、`asset://`、`rawresource://`、`data:`、`lan://` 等本地/内部协议。
         */
        private val ALLOWED_URI_SCHEMES = setOf("http", "https", "rtsp", "rtmp", "udp")

        internal fun isAllowedUri(
            rawUri: String,
            resolveHost: (String) -> Array<InetAddress>? = ::resolveHostBounded,
        ): Boolean {
            if (!LiveSourceValidator.isCleanUrlText(rawUri)) return false
            val trimmed = rawUri.trim()
            val colon = trimmed.indexOf(':')
            if (colon <= 0) return false
            val scheme = trimmed.substring(0, colon).lowercase(Locale.ROOT)
            if (scheme !in ALLOWED_URI_SCHEMES) return false
            if (!trimmed.startsWith("://", startIndex = colon) || trimmed.length <= colon + 3) return false
            if (scheme == "udp") {
                val normalized = LiveSourceValidator.normalizeLineUrl(trimmed) ?: return false
                val hostPort = normalized.substringAfter("://")
                val host = hostPort.substringBefore(':')
                val literal = DlnaDiscoveryAgent.parseLiteralIpBytes(host) ?: return false
                if (DlnaBrowser.isLinkLocalBytes(literal)) return false
                return true
            }
            val host = extractAuthorityHost(trimmed.substring(colon + 3)) ?: return false
            if (LiveSourceValidator.isRejectedHost(host)) return false
            val bareHost = host.removePrefix("[").removeSuffix("]")
            val literal = DlnaDiscoveryAgent.parseLiteralIpBytes(bareHost)
            if (literal != null) {
                if (DlnaBrowser.isLinkLocalBytes(literal)) return false
            } else {
                val resolved = resolveHost(bareHost)
                if (resolved == null || resolved.isEmpty() || resolved.any { isForbiddenResolvedAddress(it) }) {
                    return false
                }
            }
            return true
        }

        private fun isForbiddenResolvedAddress(addr: InetAddress): Boolean =
            addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress

        private fun resolveHostBounded(host: String): Array<InetAddress>? {
            val future = try {
                dnsExecutor.submit<Array<InetAddress>?> {
                    try {
                        InetAddress.getAllByName(host)
                    } catch (_: UnknownHostException) {
                        null
                    }
                }
            } catch (_: Exception) {
                return null
            }
            return try {
                future.get(DNS_RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                null
            } catch (_: Exception) {
                null
            }
        }

        private fun extractAuthorityHost(afterScheme: String): String? {
            val authEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) afterScheme.length else it }
            var authority = afterScheme.substring(0, authEnd)
            if (authority.isEmpty()) return null
            val at = authority.lastIndexOf('@')
            if (at >= 0) {
                // 拒绝多 '@' 歧义（防止不同解析器对 userinfo/host 边界判定不一致）
                if (authority.indexOf('@') != at) return null
                authority = authority.substring(at + 1)
                if (authority.isEmpty()) return null
            }
            return if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) null else authority.substring(0, close + 1)
            } else {
                val portSep = authority.indexOf(':')
                if (portSep >= 0) authority.substring(0, portSep) else authority
            }
        }

        private val SERVICE_TYPES = mapOf("AVT" to SERVICE_AVT, "RCS" to SERVICE_RCS, "CM" to SERVICE_CM)
    }
}

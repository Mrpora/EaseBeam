package io.easebeam.companion.contract

import androidx.compose.runtime.Composable
import kotlinx.serialization.Serializable

@Serializable
enum class LanProtocolDto(val label: String, val defaultPort: Int) {
    SMB("SMB", 445),
    WEBDAV("WebDAV", 80),
    FTP("FTP", 21),
    SFTP("SFTP", 22),
    NFS("NFS", 2049),
    DLNA("DLNA", 0),
}

@Serializable
data class PlaybackSummaryDto(
    val title: String = "",
    val state: String = "STOPPED",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val speed: Float = 1f,
    val volume: Int = 0,
    val muted: Boolean = false,
    val isLive: Boolean = false,
)

@Serializable
data class CompanionInfoDto(
    val protocolVersion: Int = 1,
    val instanceId: String = "",
    val serverTimeSec: Long = 0L,
    val name: String = "",
    val appVersion: String = "",
    val abi: String = "",
    val codecInstalled: Boolean = false,
    val codecVersion: String? = null,
    val companionEnabled: Boolean = true,
    val activeScreen: String = "HOME",
    val playback: PlaybackSummaryDto? = null,
    val textInputFocused: Boolean = false,
    val textInputIsPassword: Boolean = false,
)

@Serializable
data class PairStartResponse(
    val pairId: String,
    val serverPubB64: String,
    val saltB64: String,
    val expiresInSec: Int = 60,
)

@Serializable
data class PairConfirmResponse(
    val deviceId: String,
    val serverProofB64: String,
)

@Serializable
data class ControlResponse(
    val ok: Boolean = false,
    val action: String = "",
    val message: String = "",
)

@Serializable
data class GcmEnvelopeDto(
    val v: Int = 1,
    val ivB64: String,
    val ctB64: String,
)

@Serializable
data class ServerTemplate(
    val id: String,
    val protocol: LanProtocolDto,
    val host: String,
    val port: Int = 0,
    val share: String = "",
    val rootPath: String = "",
    val displayName: String = "",
    val anonymous: Boolean = false,
    val hostKeyFingerprint: String? = null,
    val user: String = "",
    val pass: String = "",
)

@Serializable
data class LiveSourceTemplate(
    val id: String,
    val name: String,
    val url: String,
    val epgUrl: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val defaultHeaders: Map<String, String> = emptyMap(),
)

@Serializable
data class DeviceSettingsDto(
    val deviceName: String? = null,
    val autoStart: Boolean? = null,
    val subtitleTextSp: Int? = null,
    val subtitleColorIndex: Int? = null,
)

@Serializable
data class ConfigPayloadDto(
    val mode: String = "merge",
    val servers: List<ServerTemplate> = emptyList(),
    val liveSources: List<LiveSourceTemplate> = emptyList(),
    val settings: DeviceSettingsDto? = null,
)

@Serializable
data class ConfigPushResultDto(
    val applied: Int = 0,
    val skipped: Int = 0,
    val errors: List<String> = emptyList(),
)

@Serializable
data class PairedTvRecord(
    val instanceId: String,
    val name: String,
    val host: String,
    val port: Int,
    val appVersion: String = "",
    val abi: String = "",
    val codecInstalled: Boolean = false,
    val codecVersion: String? = null,
    val sessionKeyB64: String,
    val clockOffsetSec: Long = 0L,
    val pairedAtMs: Long = 0L,
    val lastSeenMs: Long = 0L,
)

data class DiscoveredTv(
    val instanceId: String,
    val name: String,
    val host: String,
    val port: Int,
    val appVersion: String = "",
    val abi: String = "",
    val codecInstalled: Boolean = false,
    val codecVersion: String? = null,
    val enabled: Boolean = true,
)

@Serializable
enum class ThemeMode { SYSTEM, DARK, LIGHT }

@Serializable
enum class RemoteMode { DPAD, TOUCHPAD }

@Serializable
data class CompanionPrefs(
    val privacyAccepted: Boolean = false,
    val clientDeviceId: String = "",
    val clientDeviceName: String = "逸映遥控",
    val themeMode: ThemeMode = ThemeMode.DARK,
    val hapticsEnabled: Boolean = true,
    val remoteMode: RemoteMode = RemoteMode.DPAD,
    val activeInstanceId: String? = null,
)

@Serializable
data class VaultSnapshot(
    val prefs: CompanionPrefs = CompanionPrefs(),
    val pairedTvs: List<PairedTvRecord> = emptyList(),
    val servers: List<ServerTemplate> = emptyList(),
    val liveSources: List<LiveSourceTemplate> = emptyList(),
)

/** 折叠屏姿态信息（由 androidApp Jetpack WindowManager 注入；其余平台默认 Flat）。 */
data class FoldPosture(
    val isHalfOpened: Boolean = false,
    val isHorizontalHinge: Boolean = false,
    val hingeTopDp: Float = 0f,
    val hingeBottomDp: Float = 0f,
    val hingeLeftDp: Float = 0f,
    val hingeRightDp: Float = 0f,
) {
    val isTabletop: Boolean get() = isHalfOpened && isHorizontalHinge
    val isBook: Boolean get() = isHalfOpened && !isHorizontalHinge
}

/** 商店版与直装版安装入口隔离接口（store 注入引导，direct 注入 feature-installer）。 */
interface InstallerEntryPoint {
    val supportsDirectAdbInstall: Boolean

    @Composable
    fun RenderInstallerCard()
}

object StoreGuidedInstallerEntryPoint : InstallerEntryPoint {
    override val supportsDirectAdbInstall: Boolean = false

    @Composable
    override fun RenderInstallerCard() {
        // 由 UI 层展示统一图文安装引导（零外部 APK 下载、零 ADB）
    }
}

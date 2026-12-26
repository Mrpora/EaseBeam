package io.easebeam.app.live.model

/**
 * 回看模式（spec §2.1）：未知/flussonic/xtream → 不支持（catchup=null），无 CUSTOM。
 */
enum class CatchupMode { DEFAULT, APPEND, SHIFT }

/**
 * 合并后的直播频道（spec §2.1）。[key] 合并完成后计算（稳定 key，见 LiveSourceKeys）。
 */
data class LiveChannel(
    val key: String,
    val name: String,
    val number: Int?,
    val logoUrl: String?,
    val group: String,
    val lines: List<LiveLine>,
    val tvgId: String? = null,
    val catchup: CatchupInfo? = null
)

/**
 * 频道线路（spec §2.1）：[url] 已规范化（udp 已去 `@`）；[headers] 仅行属性 http-*（已校验）。
 */
data class LiveLine(
    val url: String,
    val label: String? = null,
    val headers: Map<String, String> = emptyMap()
)

/**
 * 回看配置（spec §2.1）：仅 default/append/shift；[days] <=0 视为不可回看。
 */
data class CatchupInfo(
    val mode: CatchupMode,
    val source: String? = null,
    val days: Int = 0
)

/**
 * EPG 节目（spec §2.1）：[channelTvgId] 匹配时 lowercase/trim。
 */
data class EpgProgram(
    val channelTvgId: String,
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val desc: String? = null
)

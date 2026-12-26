package io.easebeam.app.live.model

/**
 * 直播源格式枚举（spec §2.1）：表单不暴露选择，恒 AUTO 自动识别；字段保留给解析结果/调试。
 */
enum class LiveSourceFormat { AUTO, M3U, TXT, TVBOX_JSON }

/**
 * 用户配置的直播源（spec §2.1 逐字字段/默认值；字段只增不改）。
 * [url] 为订阅地址（http/https；M3U/TXT/TVBox JSON 自动识别）。
 */
data class LiveSource(
    val id: String,
    val name: String,
    val url: String,
    val format: LiveSourceFormat = LiveSourceFormat.AUTO,
    val epgUrl: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val defaultHeaders: Map<String, String> = emptyMap(),
    val updatedAtMs: Long = 0L,
    val lastChannelKey: String? = null,
    val lastLineUrl: String? = null,
    val lastLineLabel: String? = null,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    val lastError: String? = null,
    val epgLastError: String? = null,
)

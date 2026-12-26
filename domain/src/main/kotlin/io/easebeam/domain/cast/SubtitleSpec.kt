package io.easebeam.domain.cast

/**
 * 外挂字幕轨描述（spec §3.5/§3.6 播放接口定型的一部分）。
 *
 * [uri] 指向可直接由播放器加载的字幕轨（本地 file:// 或 lan:// 代理）；
 * [mimeType] 为字幕格式（如 application/x-subrip）；[language] 可空（未知语言）。
 */
data class SubtitleSpec(val uri: String, val mimeType: String, val language: String?)

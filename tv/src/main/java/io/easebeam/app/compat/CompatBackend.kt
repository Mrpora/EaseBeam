package io.easebeam.app.compat

import android.view.View
import io.easebeam.domain.cast.SubtitleSpec

/** 兼容后端暴露给播放面板的音轨信息（index 为后端内音轨序号，0 起）。 */
data class CompatAudioTrack(
    val index: Int,
    val language: String?,
    val name: String?,
    val codec: String?,
)

/** 兼容后端暴露给播放面板的内嵌字幕轨信息（index 0 起；-1 表示关闭字幕）。 */
data class CompatSubtitleTrack(
    val index: Int,
    val language: String?,
    val name: String?,
    val codec: String?,
)

/**
 * 兼容解码后端统一接口（D-M10-12/13 → M11 合规版）：
 * - [StreamCompatPlayer]：自研 MKV 分片 +（外置解码包桥音频转码）+ HiPlayer 视频管线
 *   （Matroska 4K 源，本机流畅；主 APK 无 copyleft 解码二进制）。
 *
 * 全部方法主线程调用（由 ExoPlayerPort marshal 保证）；[videoView] 由宿主挂载。
 */
interface CompatBackend {
    val videoView: View

    var onReady: (() -> Unit)?
    var onEnded: (() -> Unit)?
    var onError: ((String) -> Unit)?

    /** 仅流式后端：索引解析/启动失败且尚未开始播放时回调，由宿主改走旧后端。 */
    var onFallback: ((String) -> Unit)?

    /**
     * 起播。[sourceUri] 为原始 URI（如 lan://…，流式后端随机读用）；[media] 为翻译后的
     * 原生 URL + 凭据（旧后端用）；[subtitles] 为外挂字幕轨清单。
     */
    fun play(media: NativeMedia, sourceUri: String, startPositionMs: Long, subtitles: List<SubtitleSpec>)

    /** 播放后晚挂载外挂字幕（SubtitleLoader 预加载完成时调用）；无字幕能力后端可 no-op。 */
    fun setSubtitles(subtitles: List<SubtitleSpec>)

    /** 后端音轨清单（未解析/无音轨为空表）。 */
    val audioTracks: List<CompatAudioTrack>

    /** 当前选中的音轨序号（0 起）。 */
    val selectedAudioTrack: Int

    /** 切换音轨（流式后端会保位重建会话；不支持的旧后端 no-op）。 */
    fun selectAudioTrack(index: Int)

    /** 后端内嵌字幕轨清单（未解析/无字幕轨为空表）。 */
    val subtitleTracks: List<CompatSubtitleTrack>

    /** 当前选中的内嵌字幕轨序号（0 起；-1=关闭字幕）。 */
    val selectedSubtitleTrack: Int

    /** 选择内嵌字幕轨（-1=关闭；流式后端保位重建会话，分片头只保留所选字幕轨）。 */
    fun selectSubtitleTrack(index: Int)

    /** 兼容后端外挂字幕覆盖层（无则 null；仅用于同步字幕字号/颜色样式）。 */
    val subtitleOverlayView: SubtitleOverlayView? get() = null

    fun pause()
    fun resume()
    fun seekTo(ms: Long)
    fun stop()
    fun positionMs(): Long
    fun durationMs(): Long
    fun release()
}

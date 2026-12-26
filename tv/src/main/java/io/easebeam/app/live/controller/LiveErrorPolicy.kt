package io.easebeam.app.live.controller

import androidx.media3.common.PlaybackException
import io.easebeam.app.live.model.LiveChannel

/**
 * 直播错误动作分类（spec §2.2 错误分类表）。
 */
enum class LiveErrorAction { SAME_LINE_RETRY, DIRECT_SWITCH, BEHIND_LIVE_WINDOW, CATCHUP_RETRY }

/**
 * 直播错误分类纯函数（spec §2.2 错误分类表；Media3 1.3.1 `PlaybackException` 常量，
 * 1.3.1 无 `ERROR_CODE_IO_READ_TIMEOUT`，`SocketTimeoutException` 由端口映射为
 * `ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT`）。
 *
 * - 同线重试类：网络连接超时/连接失败/通用超时/IO 未分类；HTTP 状态 408/429/5xx/缺失；
 *   `ERROR_CODE_BEHIND_LIVE_WINDOW` 单列为 `BEHIND_LIVE_WINDOW`（恢复边缘后仍报）；
 * - 直接换线类：其它 4xx/解析/解码/音频/DRM/未知错误码；
 * - 回看上下文：上述网络/超时类 → `CATCHUP_RETRY`；其它类保持 `DIRECT_SWITCH`/
 *   `BEHIND_LIVE_WINDOW`（控制器对回看一律不换线，最终映射 `CATCHUP_FAILED`）。
 */
object LiveErrorPolicy {

    fun classify(errorCode: Int, httpStatus: Int?, catchup: Boolean): LiveErrorAction {
        if (errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            return LiveErrorAction.BEHIND_LIVE_WINDOW
        }
        val retryable = when (errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            -> true

            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                httpStatus == null ||
                    httpStatus == 408 ||
                    httpStatus == 429 ||
                    httpStatus in 500..599

            else -> false
        }
        return when {
            retryable && catchup -> LiveErrorAction.CATCHUP_RETRY
            retryable -> LiveErrorAction.SAME_LINE_RETRY
            else -> LiveErrorAction.DIRECT_SWITCH
        }
    }

    /**
     * 当前频道全部线路均为 `udp://` 时提示组播不可达（spec §2.2/D4.4）；空线路列表返回 false。
     */
    fun isMulticastHint(channel: LiveChannel): Boolean {
        if (channel.lines.isEmpty()) return false
        return channel.lines.all { line ->
            val url = line.url.trim().lowercase()
            url.startsWith("udp://") || url.startsWith("udp:")
        }
    }
}

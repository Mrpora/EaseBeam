package io.easebeam.app.live.port

import androidx.media3.common.C
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/**
 * 直播加载错误策略（spec D4.3 / v0.14.4）：禁用 Media3 内部重试，首错即交控制器。
 *
 * - [getRetryDelayMsFor]：所有 IOException 返回 [C.TIME_UNSET]（不重试、无退避）；
 *   8s 读超时 / 4xx / UDP 超时首错直接 `onPlayerError`，时序与错误分类不被内部重试扭曲。
 * - [getMinimumLoadableRetryCount]：返回 0（不要求任何内部重试次数）。
 * - [getFallbackSelectionFor]：返回 null（无轨/位置 fallback）。
 *
 * 仅注入直播源（`compatAllowed == false`）的 Progressive/HLS MediaSource；
 * VOD 保持 Media3 `DefaultLoadErrorHandlingPolicy` 默认行为不变。
 */
class LiveLoadErrorHandlingPolicy : LoadErrorHandlingPolicy {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        C.TIME_UNSET

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = 0

    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? = null
}

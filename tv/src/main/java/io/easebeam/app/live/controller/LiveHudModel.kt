package io.easebeam.app.live.controller

import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveChannel

/**
 * 播放器直播模式 HUD 纯模型（spec §3.4 / §2.4）：
 * - 顶栏：频道名、频道号（可空）、线路 label/x/y、分组（空归「未分组」）；
 * - 直播底栏：EPG 当前/下一节目 + 当前节目进度；无 EPG 时节目行与进度隐藏（不造假日数据）；
 * - 回看底栏：仅回看节目名；直播 EPG 行隐藏，进度/总时长由播放器提供（模型输出 0，
 *   `durationMs <= 0` 即未知时长，UI 隐藏进度并禁用 seek）。
 */
object LiveHudModel {

    data class HudData(
        val channelName: String,
        val channelNumber: Int?,
        val lineLabel: String?,
        val lineIdx: Int,
        val lineCount: Int,
        val group: String,
        val isCatchup: Boolean,
        val catchupTitle: String?,
        val nowProgram: EpgProgram?,
        val nextProgram: EpgProgram?,
        val progressMs: Long,
        val durationMs: Long,
    )

    /**
     * 过期 EPG 不显示假数据（B.2，spec §6 24h 过期标记 + brief L-B-2）：[stale]=true
     * （缓存 `updatedAtMs` 超 24h）视同无 EPG——HUD 节目行/进度以空表隐藏，不得把过期
     * 节目当「当前节目」展示。新鲜 EPG 原样透传（同一实例，零拷贝）。
     */
    fun displayPrograms(programs: List<EpgProgram>, stale: Boolean): List<EpgProgram> =
        if (stale) emptyList() else programs

    /**
     * 构建 HUD 数据。频道无线路时 `lineIdx=0/lineCount=0/lineLabel=null`；
     * 越界 [lineIdx] 夹到有效线路范围（有线路时取最后一个）。
     */
    fun build(
        channel: LiveChannel,
        lineIdx: Int,
        programs: List<EpgProgram>,
        nowMs: Long,
        isCatchup: Boolean,
        catchupTitle: String?,
    ): HudData {
        val lineCount = channel.lines.size
        val safeLineIdx = if (lineCount <= 0) 0 else lineIdx.coerceIn(0, lineCount - 1)
        val lineLabel = channel.lines.getOrNull(safeLineIdx)?.label?.trim()?.takeIf { it.isNotEmpty() }
        val group = LiveChannelMenuModel.normalizeGroup(channel.group)
        if (isCatchup) {
            return HudData(
                channelName = channel.name,
                channelNumber = channel.number,
                lineLabel = lineLabel,
                lineIdx = safeLineIdx,
                lineCount = lineCount,
                group = group,
                isCatchup = true,
                catchupTitle = catchupTitle?.trim()?.takeIf { it.isNotEmpty() },
                nowProgram = null,
                nextProgram = null,
                progressMs = 0L,
                durationMs = 0L,
            )
        }
        val (nowProgram, nextProgram) = currentAndNext(programs, nowMs)
        val durationMs = nowProgram?.let { safeDurationMs(it) } ?: 0L
        val progressMs = if (nowProgram == null || durationMs <= 0L) {
            0L
        } else {
            val elapsed = nowMs.toDouble() - nowProgram.startMs.toDouble()
            when {
                elapsed <= 0.0 -> 0L
                elapsed >= durationMs.toDouble() -> durationMs
                else -> elapsed.toLong().coerceIn(0L, durationMs)
            }
        }
        return HudData(
            channelName = channel.name,
            channelNumber = channel.number,
            lineLabel = lineLabel,
            lineIdx = safeLineIdx,
            lineCount = lineCount,
            group = group,
            isCatchup = false,
            catchupTitle = null,
            nowProgram = nowProgram,
            nextProgram = nextProgram,
            progressMs = progressMs,
            durationMs = durationMs,
        )
    }

    /**
     * 当前与下一节目：当前 = `startMs <= nowMs < endMs`（重叠时取开始最晚者）；
     * 下一 = 开始时间严格晚于 [nowMs] 的最早节目。不要求输入有序；时长 <= 0 的畸形节目忽略。
     */
    fun currentAndNext(programs: List<EpgProgram>, nowMs: Long): Pair<EpgProgram?, EpgProgram?> {
        var current: EpgProgram? = null
        var next: EpgProgram? = null
        for (program in programs) {
            if (program.endMs <= program.startMs) continue
            if (program.startMs <= nowMs && nowMs < program.endMs) {
                if (current == null || program.startMs > current.startMs) current = program
            } else if (program.startMs > nowMs) {
                if (next == null || program.startMs < next.startMs) next = program
            }
        }
        return current to next
    }

    /**
     * 节目进度：`(nowMs - startMs) / (endMs - startMs)` 夹在 `0f..1f`；
     * 未知/非法时长（`endMs <= startMs`）返回 `0f`。使用 Double 差值避免极端
     * 时间戳（如 `Long.MIN_VALUE..Long.MAX_VALUE`）的 Long 溢出。
     */
    fun programProgress(program: EpgProgram, nowMs: Long): Float {
        val duration = program.endMs.toDouble() - program.startMs.toDouble()
        if (duration <= 0.0) return 0f
        val elapsed = nowMs.toDouble() - program.startMs.toDouble()
        return (elapsed / duration).coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * 节目时长（ms）的溢出安全计算（与 [programProgress] 同用 Double 差值）：
     * `endMs <= startMs` → 0；超出 Long 范围时饱和到 [Long.MAX_VALUE]，恒非负。
     */
    private fun safeDurationMs(program: EpgProgram): Long {
        if (program.endMs <= program.startMs) return 0L
        val duration = program.endMs.toDouble() - program.startMs.toDouble()
        if (duration <= 0.0) return 0L
        return if (duration >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else duration.toLong()
    }
}

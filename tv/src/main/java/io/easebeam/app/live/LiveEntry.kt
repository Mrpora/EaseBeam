package io.easebeam.app.live

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.easebeam.app.PlayerActivity
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.LiveSourceValidator
import java.util.UUID

/**
 * 主页发起直播的统一入口（spec D3/§2.6，A2.3）：
 * - 只负责构建 `PlayerActivity` 的 live extras 并启动，不做会话/历史操作；
 * - **不设置 `pendingReturnTab`、不构建 `EXTRA_RETURN_TAB`**——返回落点由
 *   `PlayerActivity` 退出时唯一产生（后台停止走 `LiveSessionHolder.pendingReturnLiveTab`）；
 * - 每次进入生成新 UUID 放入 [EXTRA_LIVE_LAUNCH_ID]（D3 同 launch 重建/抑制判定依据）；
 * - [targetFromIntent] 严格校验合法 live extras（`EXTRA_SOURCE=live` + 非空
 *   launchId + 非空 sourceId；可选 channelKey/lineUrl/回看三元组须完整合法）。
 */
object LiveEntry {

    /** 沿用现有 `PlayerActivity.EXTRA_SOURCE` 键 `"io.easebeam.extra.SOURCE"`。 */
    const val EXTRA_SOURCE = PlayerActivity.EXTRA_SOURCE

    /** `PlayerActivity.EXTRA_SOURCE` 的直播取值（spec D3；与 PlayerActivity 常量单一来源对齐）。 */
    const val SOURCE_LIVE = PlayerActivity.SOURCE_LIVE

    const val EXTRA_LIVE_LAUNCH_ID = PlayerActivity.EXTRA_LIVE_LAUNCH_ID
    const val EXTRA_LIVE_SOURCE_ID = PlayerActivity.EXTRA_LIVE_SOURCE_ID
    const val EXTRA_LIVE_CHANNEL_KEY = PlayerActivity.EXTRA_LIVE_CHANNEL_KEY
    const val EXTRA_LIVE_LINE_URL = PlayerActivity.EXTRA_LIVE_LINE_URL
    const val EXTRA_LIVE_CATCHUP_START_MS = PlayerActivity.EXTRA_LIVE_CATCHUP_START_MS
    const val EXTRA_LIVE_CATCHUP_END_MS = PlayerActivity.EXTRA_LIVE_CATCHUP_END_MS
    const val EXTRA_LIVE_CATCHUP_TITLE = PlayerActivity.EXTRA_LIVE_CATCHUP_TITLE

    /** 合法 live extras 解析出的进入目标（不含 launchId——由 D3 入口判定单独读取）。 */
    data class LiveEntryTarget(
        val sourceId: String,
        val channelKey: String? = null,
        val lineUrl: String? = null,
        val catchupStartMs: Long? = null,
        val catchupEndMs: Long? = null,
        val catchupTitle: String? = null,
    )

    /**
     * 从 Intent 严格解析 live 目标；任一必需/可选 extra 缺失或畸形返回 null：
     * - 必须 `EXTRA_SOURCE == SOURCE_LIVE` 且 `EXTRA_LIVE_LAUNCH_ID` 非空字符串；
     * - `EXTRA_LIVE_SOURCE_ID` 必填非空字符串；
     * - 可选 `EXTRA_LIVE_CHANNEL_KEY` 若出现须为非空字符串；
     * - 可选 `EXTRA_LIVE_LINE_URL` 若出现须通过 `LiveSourceValidator.validatePlaybackUrl`
     *   （http/https/rtsp/rtmp/udp 非 loopback；udp 规范化后返回）；
     * - 回看三元组 `START/END/TITLE` 必须三者同现或同缺：start/end 为 Long、start>=0、
     *   end>start、title 非空；仅出现其一时视为畸形返回 null。
     */
    fun targetFromIntent(intent: Intent?): LiveEntryTarget? {
        if (intent == null) return null
        if (intent.getStringExtra(EXTRA_SOURCE) != SOURCE_LIVE) return null
        val launchId = intent.getStringExtra(EXTRA_LIVE_LAUNCH_ID)
        if (launchId.isNullOrBlank()) return null
        val sourceId = intent.getStringExtra(EXTRA_LIVE_SOURCE_ID)
        if (sourceId.isNullOrBlank()) return null

        val channelKey = if (intent.hasExtra(EXTRA_LIVE_CHANNEL_KEY)) {
            val value = intent.getStringExtra(EXTRA_LIVE_CHANNEL_KEY)
            if (value.isNullOrBlank()) return null
            value
        } else {
            null
        }

        val lineUrl = if (intent.hasExtra(EXTRA_LIVE_LINE_URL)) {
            val raw = intent.getStringExtra(EXTRA_LIVE_LINE_URL)
            if (raw.isNullOrBlank()) return null
            LiveSourceValidator.validatePlaybackUrl(raw) ?: return null
        } else {
            null
        }

        val hasStart = intent.hasExtra(EXTRA_LIVE_CATCHUP_START_MS)
        val hasEnd = intent.hasExtra(EXTRA_LIVE_CATCHUP_END_MS)
        val hasTitle = intent.hasExtra(EXTRA_LIVE_CATCHUP_TITLE)
        val catchupStart: Long?
        val catchupEnd: Long?
        val catchupTitle: String?
        if (!hasStart && !hasEnd && !hasTitle) {
            catchupStart = null
            catchupEnd = null
            catchupTitle = null
        } else {
            if (!hasStart || !hasEnd || !hasTitle) return null
            val start = strictLongExtra(intent, EXTRA_LIVE_CATCHUP_START_MS) ?: return null
            val end = strictLongExtra(intent, EXTRA_LIVE_CATCHUP_END_MS) ?: return null
            val title = intent.getStringExtra(EXTRA_LIVE_CATCHUP_TITLE)
            if (title.isNullOrBlank()) return null
            if (start < 0L || end <= start) return null
            catchupStart = start
            catchupEnd = end
            catchupTitle = title
        }

        return LiveEntryTarget(
            sourceId = sourceId,
            channelKey = channelKey,
            lineUrl = lineUrl,
            catchupStartMs = catchupStart,
            catchupEndMs = catchupEnd,
            catchupTitle = catchupTitle,
        )
    }

    /**
     * 进入直播：生成新 UUID launchId → 构造 `PlayerActivity` Intent（设置
     * `EXTRA_SOURCE=live`、launchId、sourceId 与可选 channelKey/lineUrl/回看三元组；
     * 不设置 `EXTRA_RETURN_TAB`）→ `startActivity`；返回 launchId。
     */
    fun openLive(
        context: Context,
        source: LiveSource,
        channelKey: String? = null,
        lineUrl: String? = null,
        catchupStartMs: Long? = null,
        catchupEndMs: Long? = null,
        catchupTitle: String? = null,
    ): String {
        val launchId = UUID.randomUUID().toString()
        val intent = buildIntent(
            context = context,
            source = source,
            launchId = launchId,
            channelKey = channelKey,
            lineUrl = lineUrl,
            catchupStartMs = catchupStartMs,
            catchupEndMs = catchupEndMs,
            catchupTitle = catchupTitle,
        )
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return launchId
    }

    /**
     * 构造直播播放 Intent（[openLive] 复用；测试可直接检查 extras）。可选字段仅在
     * 合法非空时写入（空白 channelKey、非法线路 URL、不完整回看三元组一律省略），
     * 保证产物可被 [targetFromIntent] 严格解析；永不写入 `EXTRA_RETURN_TAB`。
     */
    fun buildIntent(
        context: Context,
        source: LiveSource,
        launchId: String,
        channelKey: String? = null,
        lineUrl: String? = null,
        catchupStartMs: Long? = null,
        catchupEndMs: Long? = null,
        catchupTitle: String? = null,
    ): Intent {
        val intent = Intent(context, PlayerActivity::class.java)
        intent.putExtra(EXTRA_SOURCE, SOURCE_LIVE)
        intent.putExtra(EXTRA_LIVE_LAUNCH_ID, launchId)
        intent.putExtra(EXTRA_LIVE_SOURCE_ID, source.id)
        channelKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
            intent.putExtra(EXTRA_LIVE_CHANNEL_KEY, it)
        }
        lineUrl?.trim()?.takeIf { it.isNotEmpty() }?.let {
            LiveSourceValidator.validatePlaybackUrl(it)?.let { normalized ->
                intent.putExtra(EXTRA_LIVE_LINE_URL, normalized)
            }
        }
        if (catchupStartMs != null && catchupEndMs != null &&
            catchupStartMs >= 0L && catchupEndMs > catchupStartMs &&
            !catchupTitle.isNullOrBlank()
        ) {
            intent.putExtra(EXTRA_LIVE_CATCHUP_START_MS, catchupStartMs)
            intent.putExtra(EXTRA_LIVE_CATCHUP_END_MS, catchupEndMs)
            intent.putExtra(EXTRA_LIVE_CATCHUP_TITLE, catchupTitle)
        }
        return intent
    }

    @Suppress("DEPRECATION")
    private fun strictLongExtra(intent: Intent, key: String): Long? {
        val value = intent.extras?.get(key) ?: return null
        return value as? Long
    }
}

package io.easebeam.app.live.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.easebeam.app.Prefs
import io.easebeam.app.live.model.LiveErrorCode
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.model.LiveSourceFormat
import io.easebeam.app.live.parse.EpgError
import io.easebeam.app.live.parse.EpgParser
import io.easebeam.app.live.parse.LiveSourceValidator
import io.easebeam.app.live.parse.ParsedLiveSource
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor

/**
 * 仓库稳定异常：携带稳定错误码（[code]）与可选 HTTP 状态码（[httpStatus]）。
 * 文案映射（`LiveErrorCode` → 中文资源）留给 UI 层（spec §3.2，A2.3）。
 */
class LiveErrorException(
    val code: LiveErrorCode,
    val httpStatus: Int? = null,
) : Exception(if (httpStatus != null) "${code.name}:$httpStatus" else code.name)

/**
 * 添加预览结果（spec §3.1/§3.2，A2.3）：后台拉取+解析后的源数据与计数，
 * **不落库**。`epgSuggestions` 仅来自订阅源顶层 `x-tvg-url`/`url-tvg`/FongMi `epg`
 * 提示（只作表单预填建议，不发起 EPG 请求）；[defaultHeaders] 为 M3U 顶层默认头。
 */
data class PreviewInfo(
    val parsed: ParsedLiveSource,
    val finalUrl: String,
) {
    val channelCount: Int get() = parsed.channels.size
    val groupCount: Int get() = parsed.channels.map { it.group }.distinct().size
    val epgSuggestions: List<String> get() = parsed.epgSuggestions
    val defaultHeaders: Map<String, String> get() = parsed.defaultHeaders
    val skippedCount: Int get() = parsed.skippedCount
    val truncated: Boolean get() = parsed.truncated
}

/**
 * 直播源导入仓库（spec §3.1/§3.2/§6，A2.3）：
 * - [previewAdd]：后台拉取/解析/不落库；回调经主线程 Handler 派发；
 * - [saveAfterPreview]：写 store + 频道快照；`x-tvg-url` 仅按表单确认后的
 *   [LiveSource.epgUrl] 落库（A2 不请求 EPG）；编辑保留 id/记忆字段；成功后清空 `lastError`；
 * - [refresh]：按存量源重新拉取解析；失败保留旧快照并写 `lastError`（文案经 UI 注入的
 *   [errorText] 生成，保持错误码→中文映射集中在 UI 层）；成功更新
 *   `updatedAtMs/channelCount/groupCount/defaultHeaders` + 快照并清空 `lastError`；
 *   同一源并发刷新请求合并为单次拉取，全部回调共享结果；
 * - [refreshEpg]：B.1「刷新节目单」只刷 EPG（fetchEpg→EpgParser→cache.writeEpg）；失败
 *   独立写 `epgLastError` 且保留源旧 EPG 与订阅源 `lastError`；成功清 `epgLastError`；不自动后台拉取；A2 既有路径
 *   （previewAdd/saveAfterPreview/refresh）依旧零 EPG 请求（回归钉住，L-A2-5）；
 * - [delete]：同步删除 store + 快照 + EPG 文件（UI 调用后即可重渲染）；
 * - [loadCached]：读取当前源快照（同步；缓存命中会更新 `lastUsedAtMs`）；
 * - [updateMemory] / [setLastError]：同步委托 store。
 *
 * 线程模型：所有拉取/解析/落库在进程级共享单线程 daemon IO（默认 `live-io`，避免
 * Activity 重建累积线程；测试可注入独立 Executor 隔离），结果 post 主线程回调；
 * store/cache 自身线程安全；Activity 侧回调需自行做生命周期丢弃（A2.3 主页接线）。
 */
class LiveSourceRepository(
    context: Context,
    private val fetcher: LiveFetcher = LiveFetcher(),
    private val store: LiveSourceStore = LiveSourceStore(Prefs(context)),
    private val cache: LiveCache = LiveCache(File(context.filesDir, "live")),
    private val io: Executor = LiveIoExecutor.single,
) {

    /**
     * 错误码→人话文案注入点（UI 层构造时用 applicationContext 注入
     * `LiveErrorCode`→`R.string.live_error_*` 映射，避免捕获 Activity/主线程外取资源）；
     * 未注入时退回稳定错误码名——仅供测试或遗漏注入的调用方兜底，正常 Home 路径必须注入。
     */
    @Volatile
    var errorText: (LiveErrorCode, Int?) -> String = { code, _ -> code.name }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 同源刷新合并：sourceId → 等待同一结果的回调列表。 */
    private val refreshLock = Any()
    private val refreshCallbacks = HashMap<String, MutableList<(Result<LiveSource>) -> Unit>>()

    /** 同源 EPG 刷新合并（B.1）：同 [refresh] 语义，仅作用于 `refreshEpg`。 */
    private val refreshEpgCallbacks = HashMap<String, MutableList<(Result<LiveSource>) -> Unit>>()

    /** 提交锁：串行化 delete 与 refresh 的「复查+upsert/删快照」提交段（防删除后复活）。 */
    private val commitLock = Any()

    /**
     * 测试接缝（internal，默认 null 不执行）：在 `cache.writeSnapshot` 返回后、
     * 提交复查/`upsert` 之前调用，用于确定性覆盖「快照写盘后源被删除」竞态窗口；
     * 不属于公共 API，生产代码从不设置。
     */
    internal var afterSnapshotWriteHook: (() -> Unit)? = null

    /**
     * 添加预览：后台拉取/解析，不写 store/cache；`x-tvg-url` 只作为 `epgSuggestions`
     * 返回供表单预填，绝不发起 EPG 请求。失败以 [LiveErrorException] 携带错误码。
     */
    fun previewAdd(
        name: String,
        url: String,
        epgUrl: String? = null,
        ua: String? = null,
        referer: String? = null,
        onResult: (Result<PreviewInfo>) -> Unit,
    ) {
        val candidate = LiveSource(
            id = "",
            name = name.trim(),
            url = url.trim(),
            format = LiveSourceFormat.AUTO,
            epgUrl = epgUrl?.trim()?.ifEmpty { null },
            userAgent = ua?.trim()?.ifEmpty { null },
            referer = referer?.trim()?.ifEmpty { null },
        )
        io.execute {
            val result: Result<PreviewInfo> = try {
                if (!LiveSourceValidator.validateSourceUrl(candidate.url)) {
                    Result.failure(LiveErrorException(LiveErrorCode.INVALID_URL))
                } else {
                    when (val outcome = fetcher.fetchSource(candidate)) {
                        is SourceFetchOutcome.Success -> Result.success(
                            PreviewInfo(parsed = outcome.parsed, finalUrl = outcome.finalUrl),
                        )
                        is SourceFetchOutcome.Error -> Result.failure(
                            LiveErrorException(outcome.code, outcome.httpStatus),
                        )
                    }
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }
            post { onResult(result) }
        }
    }

    /**
     * 预览成功后保存：写频道快照 + store。快照写盘失败（单源 >16MB）返回
     * `CACHE_TOO_LARGE` 且不写 store（保留旧快照由 [LiveCache] 保证）。
     * `epgUrl` 只取用户确认后的 [raw] 值（不从解析建议自动覆盖）；A2 不请求 EPG。
     */
    fun saveAfterPreview(
        parsed: ParsedLiveSource,
        raw: LiveSource,
        onResult: (Result<LiveSource>) -> Unit,
    ) {
        io.execute {
            val result: Result<LiveSource> = try {
                if (raw.id.isBlank()) {
                    Result.failure(IllegalArgumentException("live source id is blank"))
                } else {
                    val now = System.currentTimeMillis()
                    val previousEpgUrl = store.get(raw.id)?.epgUrl
                    val clearEpgError = raw.epgUrl.isNullOrBlank() || previousEpgUrl != raw.epgUrl
                    val updated = raw.copy(
                        channelCount = parsed.channels.size,
                        groupCount = groupCountOf(parsed),
                        defaultHeaders = parsed.defaultHeaders,
                        updatedAtMs = now,
                        lastError = null,
                        epgLastError = if (clearEpgError) null else raw.epgLastError,
                    )
                    if (!cache.writeSnapshot(updated, parsed.channels, now)) {
                        Result.failure(LiveErrorException(LiveErrorCode.CACHE_TOO_LARGE))
                    } else {
                        store.upsert(updated)
                        Result.success(updated)
                    }
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }
            post { onResult(result) }
        }
    }

    /**
     * 刷新存量源：成功更新 store 字段 + 快照并清空 `lastError`；失败保留旧快照、
     * 写 `lastError` 并返回 [LiveErrorException]。同源并发调用合并为单次拉取。
     */
    fun refresh(sourceId: String, onResult: (Result<LiveSource>) -> Unit) {
        val start: Boolean
        synchronized(refreshLock) {
            val existing = refreshCallbacks[sourceId]
            if (existing != null) {
                existing.add(onResult)
                start = false
            } else {
                refreshCallbacks[sourceId] = mutableListOf(onResult)
                start = true
            }
        }
        if (!start) return
        io.execute {
            val result: Result<LiveSource> = try {
                doRefresh(sourceId)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val callbacks = synchronized(refreshLock) {
                refreshCallbacks.remove(sourceId).orEmpty()
            }
            post {
                for (callback in callbacks) callback(result)
            }
        }
    }

    private fun doRefresh(sourceId: String): Result<LiveSource> {
        val existing = store.get(sourceId)
            ?: return Result.failure(IllegalStateException("live source not found: $sourceId"))
        return when (val outcome = fetcher.fetchSource(existing)) {
            is SourceFetchOutcome.Success -> {
                // 拉取期间源被删除：不复活、不留快照。
                if (store.get(sourceId) == null) {
                    cache.delete(sourceId)
                    return Result.failure(IllegalStateException("live source deleted: $sourceId"))
                }
                val now = System.currentTimeMillis()
                val updated = existing.copy(
                    updatedAtMs = now,
                    channelCount = outcome.parsed.channels.size,
                    groupCount = groupCountOf(outcome.parsed),
                    defaultHeaders = outcome.parsed.defaultHeaders,
                    lastError = null,
                )
                val snapshotWritten = cache.writeSnapshot(updated, outcome.parsed.channels, now)
                afterSnapshotWriteHook?.invoke()
                if (!snapshotWritten) {
                    val error = LiveErrorException(LiveErrorCode.CACHE_TOO_LARGE)
                    // 写快照期间源被删除：清掉可能的新快照且不写 lastError。
                    synchronized(commitLock) {
                        if (store.get(sourceId) == null) {
                            cache.delete(sourceId)
                            Result.failure(IllegalStateException("live source deleted: $sourceId"))
                        } else {
                            store.setLastError(sourceId, errorText(error.code, null))
                            Result.failure(error)
                        }
                    }
                } else {
                    // 写快照后、upsert 前再次复查（与 delete 共用 commitLock）：
                    // delete 可能发生在 writeSnapshot 窗口内，必须清掉刚写快照且不得复活 store。
                    val committed = synchronized(commitLock) {
                        if (store.get(sourceId) == null) {
                            cache.delete(sourceId)
                            false
                        } else {
                            store.upsert(updated)
                            true
                        }
                    }
                    if (committed) {
                        Result.success(updated)
                    } else {
                        Result.failure(IllegalStateException("live source deleted: $sourceId"))
                    }
                }
            }
            is SourceFetchOutcome.Error -> {
                val error = LiveErrorException(outcome.code, outcome.httpStatus)
                synchronized(commitLock) {
                    if (store.get(sourceId) == null) {
                        Result.failure(IllegalStateException("live source deleted: $sourceId"))
                    } else {
                        store.setLastError(sourceId, errorText(outcome.code, outcome.httpStatus))
                        Result.failure(error)
                    }
                }
            }
        }
    }

    /** 删除源：同步清理 store 配置 + 快照 + EPG 缓存文件（与 refresh 提交段互斥）。 */
    fun delete(sourceId: String) {
        synchronized(commitLock) {
            store.delete(sourceId)
            cache.delete(sourceId)
        }
    }

    /**
     * 刷新节目单（B.1，spec §3.2/§6，L-B-11/12；MVP-B 起「保存含 `epgUrl` 的源后/手动
     * MENU→刷新节目单」触发）：**只拉取/解析/落 EPG 缓存，不动订阅源快照与源刷新字段**；
     * 成功清空 `epgLastError`；失败独立写 `epgLastError`（经 [errorText] 映射）并**完整保留旧
     * EPG 与订阅源 `lastError`**。拉取头经 `LiveFetcher.fetchEpg` = `HttpHeaderPlan.forEpgFetch`
     * （`defaultHeaders` 覆盖表单 UA/Referer，缺省伪装 UA）。匹配集/回看天数取自当前频道
     * 快照（tvg-id trim+lowercase 归一化）；快照缺失（尚未成功刷新过）→ 不发起请求直接失败。
     * 无 `epgUrl`/源不存在同样零请求失败（UI 菜单已按 `epgUrl != null` 隐藏入口）。
     * 拉取期间源被删除 → 不复活、不写 EPG（与 [delete] 经 [commitLock] 互斥）。
     * 同源并发调用合并为单次拉取（回调共享结果，同 [refresh]）。
     * 频道快照无任何 tvg-id 时仍按合同拉取（结果为空节目表、照常更新缓存时间戳）。
     * 成功返回 store 中的最新源（`lastError` 已清空）；[onResult] 经主线程派发。
     */
    fun refreshEpg(sourceId: String, onResult: (Result<LiveSource>) -> Unit) {
        val start: Boolean
        synchronized(refreshLock) {
            val existing = refreshEpgCallbacks[sourceId]
            if (existing != null) {
                existing.add(onResult)
                start = false
            } else {
                refreshEpgCallbacks[sourceId] = mutableListOf(onResult)
                start = true
            }
        }
        if (!start) return
        io.execute {
            val result: Result<LiveSource> = try {
                doRefreshEpg(sourceId)
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val callbacks = synchronized(refreshLock) {
                refreshEpgCallbacks.remove(sourceId).orEmpty()
            }
            post {
                for (callback in callbacks) callback(result)
            }
        }
    }

    private fun doRefreshEpg(sourceId: String): Result<LiveSource> {
        val existing = store.get(sourceId)
            ?: return Result.failure(IllegalStateException("live source not found: $sourceId"))
        if (existing.epgUrl?.trim().isNullOrEmpty()) {
            return Result.failure(IllegalStateException("live source has no epg url: $sourceId"))
        }
        val snapshot = cache.readSnapshot(existing)
            ?: return Result.failure(IllegalStateException("live snapshot missing: $sourceId"))
        val matchTvgIds = LinkedHashSet<String>()
        val catchupDays = HashMap<String, Int>()
        for (channel in snapshot.channels) {
            val tvgId = channel.tvgId?.trim()?.lowercase(Locale.ROOT)
            if (tvgId.isNullOrEmpty()) continue
            matchTvgIds.add(tvgId)
            // F-M4（B.1 复审）：归一化后同 id 的多频道取 days 最大值（spec §5「catchupDays
            // 取…最大值」）——保留窗最宽口径，不做后者覆盖。
            catchupDays.merge(tvgId, channel.catchup?.days ?: 0, ::maxOf)
        }
        val parseOutcome = try {
            fetcher.fetchEpgStream(existing) { stream, _ ->
                // fetchEpgStream 已完成 gzip 嗅探/限长/解压（gzip=false=已解压流直读，A-6 零双缓冲）。
                EpgParser.parse(
                    input = stream,
                    gzip = false,
                    matchTvgIds = matchTvgIds,
                    nowMs = System.currentTimeMillis(),
                    catchupDaysByTvgId = catchupDays,
                )
            }
        } catch (e: EpgError) {
            return epgFailure(sourceId, LiveErrorException(e.code))
        }
        return when (parseOutcome) {
            is EpgStreamOutcome.Error -> {
                val error = LiveErrorException(parseOutcome.code, parseOutcome.httpStatus)
                synchronized(commitLock) {
                    if (store.get(sourceId) == null) {
                        Result.failure(IllegalStateException("live source deleted: $sourceId"))
                    } else {
                        store.setEpgLastError(sourceId, errorText(parseOutcome.code, parseOutcome.httpStatus))
                        Result.failure(error)
                    }
                }
            }
            is EpgStreamOutcome.Ok -> {
                val parsed = parseOutcome.value
                synchronized(commitLock) {
                    if (store.get(sourceId) == null) {
                        // 拉取期间源被删除：不复活、不写 EPG（delete 已同步清缓存文件）。
                        Result.failure(IllegalStateException("live source deleted: $sourceId"))
                    } else if (!cache.writeEpg(existing, parsed.programsByTvgId, System.currentTimeMillis(), parsed.partial)) {
                        val error = LiveErrorException(LiveErrorCode.CACHE_TOO_LARGE)
                        store.setEpgLastError(sourceId, errorText(error.code, null))
                        Result.failure(error)
                    } else {
                        store.setEpgLastError(sourceId, null)
                        Result.success(store.get(sourceId) ?: existing)
                    }
                }
            }
        }
    }

    /** EPG 失败独立写状态：保留源旧 EPG 与全部源字段（含订阅源 lastError），仅写人话原因。 */
    private fun epgFailure(sourceId: String, error: LiveErrorException): Result<LiveSource> {
        synchronized(commitLock) {
            if (store.get(sourceId) == null) {
                return Result.failure(IllegalStateException("live source deleted: $sourceId"))
            }
            store.setEpgLastError(sourceId, errorText(error.code, error.httpStatus))
        }
        return Result.failure(error)
    }

    /** 读取源当前频道快照（不存在/指纹失配/损坏返回 null；命中更新 LRU 时间）。 */
    fun loadCached(sourceId: String): LiveCache.Snapshot? {
        val source = store.get(sourceId) ?: return null
        return cache.readSnapshot(source)
    }

    /** 更新上次成功播放记忆三字段（同步委托 store；未知 sourceId no-op）。 */
    fun updateMemory(sourceId: String, channelKey: String?, lineUrl: String?, lineLabel: String?) {
        store.updateMemory(sourceId, channelKey, lineUrl, lineLabel)
    }

    /** 写/清最近一次刷新失败原因（同步委托 store；未知 sourceId no-op）。 */
    fun setLastError(sourceId: String, message: String?) {
        store.setLastError(sourceId, message)
    }

    private fun groupCountOf(parsed: ParsedLiveSource): Int =
        parsed.channels.map { it.group }.distinct().size

    private fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

}

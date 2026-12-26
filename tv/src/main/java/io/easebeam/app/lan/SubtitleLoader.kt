package io.easebeam.app.lan

import android.util.Log
import io.easebeam.app.network.lanEntryAbsolutePath
import io.easebeam.domain.cast.SubtitleSpec
import io.easebeam.domain.lan.CharsetDetector
import io.easebeam.domain.lan.LanEntry
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.SubtitleMatcher
import io.easebeam.domain.lan.VideoTypes
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * 字幕竞速下载候选（ux 修复包 T10）：携带匹配元信息与已按来源目录栈预计算的 [finalPath]。
 */
data class SubtitleCandidate(
    val fileName: String,
    val language: String?,
    val mimeType: String,
    val ext: String,
    val entry: LanEntry,
    val finalPath: String,
)

/**
 * 外挂字幕下载/转码/缓存装载器（设计 §3.4 全链路中段；M2-W4 Task 3；ux 修复包 T10 提速）：
 * 匹配（T2 [SubtitleMatcher] 纯逻辑）→ 并行预列举（根补拉 + `Subs/`）→ 前 3 候选并行竞速
 * （[downloadFirstSuccess]，先完成成功者即取、其余取消）→ [CharsetDetector] 检测转
 * UTF-8 → [SubtitleCache] content 寻址落盘 → [SubtitleSpec]（file uri + mimeType
 * + language）挂载即用列表。
 *
 * ## 线程隔离与取消语义（T10 / Review Focus 5）
 *
 * - **专用下载池**：竞速调度、并行预列举与流读取均运行于本类独立守护线程池
 *   `subtitle-dl-*`（`allowCoreThreadTimeOut=true`），**不投递至 [LanIoExecutor]**
 *   （`lan-io-*`，core=max=4），避免字幕候选争用拖垮起播/seek。
 * - **DLNA HTTP 下载**：经本类自持 [OkHttpClient] 异步 `enqueue`（OkHttp dispatcher）
 *   执行，取消时直接调用 `Call.cancel()` 中止套接字。
 * - **非 HTTP LAN 协议披露**：SMB/FTP/SFTP/NFS/WEBDAV 复用各自 `LanBrowser.openStream`
 *   既有认证/编码/连接路径（不复制第二份协议实现）；调用方传入的浏览器实例内部若共享
 *   `LanRuntime.ioExecutor`，仅握手建立段经该池，竞速编排与 `readCapped` 读体均在本类
 *   `subtitle-dl-*` 池执行。
 * - **取消与代数守卫**：[isCancelled] 置位或已有竞速胜出者时，立即取消其余在途 future、
 *   置位候选级 `cancelled: AtomicBoolean` 并在 `readCapped` 与 `cache.put` 前双检退出。
 *
 * ## 签名披露（对计划四参的调整）
 *
 * - 计划钉面 `load(cfg, dirEntries, videoName, currentPath)` 原样保留；增第五参
 *   `browser: LanBrowser? = null`；
 * - 缓存经构造注入（[SubtitleCache]）；
 * - T10 新增 [downloadFirstSuccess] 与 [loadWithAttempt] 可选 `isCancelled` 代数守卫。
 *
 * ## 优先级让步披露（spec §3.5.D.2）
 *
 * 并行竞速语义钉死为「先完成的非空成功者即取、其余取消」：当同时存在高优先级慢候选与
 * 低优先级快候选时，快候选可能胜出（以速度换取首条字幕更快落屏）。
 *
 * 零遥测：日志只含文件名/协议/HTTP 码，不含凭据。
 */
class SubtitleLoader(
    private val cache: SubtitleCache,
    private val downloadExecutor: ExecutorService = sharedDownloadExecutor,
) {

    /** DLNA res URL 下载自持 client：两层超时 OkHttp 侧（同 WebDavBrowser/DlnaBrowser 口径）。 */
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(LanIoExecutor.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /**
     * 装载 [videoName] 的外挂字幕列表（挂载即用；失败项跳过、全失败空表不抛）。
     */
    fun load(
        cfg: LanServerConfig,
        dirEntries: List<LanEntry>,
        videoName: String,
        currentPath: String,
        browser: LanBrowser? = null,
    ): List<SubtitleSpec> = loadWithAttempt(cfg, dirEntries, videoName, currentPath, browser).first

    /**
     * [load] 的增广形态（W4 T4 全失败判别面 + T10 并行列举/竞速/代数取消守卫）：
     * - attempted>0 且 specs 空 → 全失败 → OSD「字幕加载失败」；
     * - attempted=0 → 无匹配候选（正常态，静默不提示）；
     * - specs 非空 → 成功（竞速首个成功者即取，其余在途任务取消）。
     */
    fun loadWithAttempt(
        cfg: LanServerConfig,
        dirEntries: List<LanEntry>,
        videoName: String,
        currentPath: String,
        browser: LanBrowser? = null,
        isCancelled: () -> Boolean = { false },
    ): Pair<List<SubtitleSpec>, Int> {
        if (isCancelled()) return emptyList<SubtitleSpec>() to 0

        // ①② 目录输入与 Subs/ 预列举（T10：dirEntries 为空且非 DLNA 时并行发起根补拉 + Subs/ 列举）
        val (effective, subsEntries, subsPath) = if (dirEntries.isNotEmpty()) {
            val (subs, sp) = collectSubsEntries(cfg, dirEntries, currentPath, browser)
            Triple(dirEntries, subs, sp)
        } else {
            val b = browser
            if (b == null) {
                Log.i(TAG, "无目录缓存且未传浏览器实例，字幕匹配无输入（返回空表）")
                return emptyList<SubtitleSpec>() to 0
            }
            val loaded = listRootAndSubsConcurrently(cfg, currentPath, b, isCancelled)
                ?: return emptyList<SubtitleSpec>() to 0
            loaded
        }

        if (isCancelled()) return emptyList<SubtitleSpec>() to 0

        // ③ 匹配（T2 纯逻辑：四格式匹配面 + 优先级排序 + language 标注 + 跨表去重）
        val matched = SubtitleMatcher.match(videoName, effective, subsEntries)
            .distinctBy { it.fileName }
        if (matched.isEmpty()) return emptyList<SubtitleSpec>() to 0

        // ④ 候选名 → 条目+下载路径查表（dir 叠 currentPath / Subs 叠 subsPath，WEBDAV C2 防双叠栈）
        val entryByName = HashMap<String, LanEntry>()
        val pathByName = HashMap<String, String>()
        for (e in effective) if (e.isSubtitle) {
            entryByName.putIfAbsent(e.name, e)
            pathByName.putIfAbsent(e.name, lanEntryAbsolutePath(cfg.protocol, currentPath, e.path))
        }
        for (e in subsEntries) {
            entryByName.putIfAbsent(e.name, e)
            pathByName.putIfAbsent(e.name, lanEntryAbsolutePath(cfg.protocol, subsPath, e.path))
        }

        val candidates = ArrayList<SubtitleCandidate>(matched.size)
        for (m in matched) {
            val entry = entryByName[m.fileName] ?: continue
            val finalPath = pathByName[m.fileName] ?: continue
            val ext = m.fileName.substringAfterLast('.', "").lowercase()
            val mime = VideoTypes.subtitleMime(ext) ?: continue
            candidates.add(SubtitleCandidate(m.fileName, m.language, mime, ext, entry, finalPath))
        }
        if (candidates.isEmpty()) return emptyList<SubtitleSpec>() to 0

        // ⑤ 候选并行竞速：非 HTTP/DLNA 协议收紧到 1 路，防止占用共享 LanRuntime.ioExecutor(4 槽) 导致跨协议饥饿
        val parallel = if (cfg.protocol == LanProtocol.NFS || cfg.protocol == LanProtocol.SMB ||
            cfg.protocol == LanProtocol.FTP || cfg.protocol == LanProtocol.SFTP
        ) {
            1
        } else {
            DEFAULT_MAX_PARALLEL
        }
        val winner = downloadFirstSuccess(
            candidates = candidates,
            maxParallel = parallel,
            cfg = cfg,
            browser = browser,
            isCancelled = isCancelled,
        )
        return listOfNotNull(winner) to matched.size
    }

    /**
     * 并行竞速下载（ux 修复包 T10，spec §3.5.D.2）：
     * 最多同时发起 [maxParallel]（默认 3）个候选；首个完成的非空成功者立即胜出并取消
     * 其余在途任务（滑动窗口补位：失败/null 才提交下一候选）。全失败/无候选/取消返回 null。
     */
    fun downloadFirstSuccess(
        candidates: List<SubtitleCandidate>,
        maxParallel: Int = DEFAULT_MAX_PARALLEL,
        cfg: LanServerConfig? = null,
        browser: LanBrowser? = null,
        isCancelled: () -> Boolean = { false },
        downloader: ((SubtitleCandidate, AtomicBoolean) -> ByteArray?)? = null,
    ): SubtitleSpec? {
        if (candidates.isEmpty() || isCancelled()) return null
        val fetch: (SubtitleCandidate, AtomicBoolean) -> ByteArray? = if (downloader != null) {
            downloader
        } else {
            val serverCfg = requireNotNull(cfg) { "downloadFirstSuccess 需要提供 cfg 或 downloader" }
            val defaultFetch: (SubtitleCandidate, AtomicBoolean) -> ByteArray? = { candidate, cancelled ->
                download(serverCfg, candidate.entry, candidate.finalPath, browser, cancelled)
            }
            defaultFetch
        }
        val window = maxParallel.coerceAtLeast(1).coerceAtMost(candidates.size)
        val completion = ExecutorCompletionService<SubtitleSpec?>(downloadExecutor)
        val inFlight = LinkedHashMap<Future<SubtitleSpec?>, AtomicBoolean>(window)
        var nextIndex = 0

        fun cancelAllRemaining() {
            for ((future, flag) in inFlight) {
                flag.set(true)
                future.cancel(true)
            }
            inFlight.clear()
        }

        fun submitNext() {
            if (nextIndex >= candidates.size || isCancelled()) return
            val candidate = candidates[nextIndex++]
            val cancelFlag = AtomicBoolean(false)
            val future = completion.submit {
                if (cancelFlag.get() || Thread.currentThread().isInterrupted || isCancelled()) {
                    return@submit null
                }
                try {
                    val bytes = fetch(candidate, cancelFlag) ?: return@submit null
                    if (cancelFlag.get() || Thread.currentThread().isInterrupted || isCancelled()) {
                        return@submit null
                    }
                    val file = cache.put(toUtf8(bytes), candidate.ext)
                    if (cancelFlag.get() || Thread.currentThread().isInterrupted || isCancelled()) {
                        return@submit null
                    }
                    SubtitleSpec(file.toURI().toString(), candidate.mimeType, candidate.language)
                } catch (e: Exception) {
                    if (!cancelFlag.get() && !Thread.currentThread().isInterrupted) {
                        Log.i(TAG, "字幕候选失败，跳过：${candidate.fileName}（${e.message}）")
                    }
                    null
                }
            }
            inFlight[future] = cancelFlag
        }

        repeat(window) { submitNext() }

        return try {
            while (inFlight.isNotEmpty()) {
                if (isCancelled()) {
                    cancelAllRemaining()
                    return null
                }
                val done = completion.poll(CANCEL_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS) ?: continue
                val doneFlag = inFlight.remove(done)
                val spec = try {
                    if (done.isCancelled) null else done.get()
                } catch (e: Exception) {
                    if (doneFlag?.get() != true) {
                        Log.i(TAG, "字幕竞速任务异常，跳过：${e.message}")
                    }
                    null
                }
                if (spec != null && !isCancelled()) {
                    cancelAllRemaining()
                    return spec
                }
                if (isCancelled()) {
                    cancelAllRemaining()
                    return null
                }
                submitNext()
            }
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelAllRemaining()
            null
        } finally {
            if (inFlight.isNotEmpty()) cancelAllRemaining()
        }
    }

    // ------------------------------------------------------------ 并行预列举

    /**
     * dirEntries 为空时并行发起根补拉与推测性 `Subs/` 列举（仅非 DLNA 协议——DLNA 的
     * currentPath 是 objectId 非目录路径）。根结果回来后：
     * - 存在同名 `Subs` 目录且路径一致 → 直接复用已完成/在途的推测 future（耗时取 max）；
     * - 存在不同大小写（如 `SUBS`）→ 取消推测 future，按实际路径补列一次；
     * - 无 `Subs` 目录 → 取消推测 future，返回空 Subs 表。
     */
    private fun listRootAndSubsConcurrently(
        cfg: LanServerConfig,
        currentPath: String,
        browser: LanBrowser,
        isCancelled: () -> Boolean,
    ): Triple<List<LanEntry>, List<LanEntry>, String>? {
        val canSpeculateSubs = cfg.protocol != LanProtocol.DLNA
        val speculatedPath = if (canSpeculateSubs) speculativeSubsPath(currentPath) else ""
        val rootFuture: Future<List<LanEntry>> = downloadExecutor.submit<List<LanEntry>> {
            Log.i(TAG, "目录缓存为空，独立建连补拉一次（path=$currentPath）")
            browser.list(cfg, currentPath)
        }
        val subsFuture: Future<List<LanEntry>>? = if (canSpeculateSubs) {
            downloadExecutor.submit<List<LanEntry>> {
                try {
                    browser.list(cfg, speculatedPath)
                } catch (e: Exception) {
                    Log.i(TAG, "推测 Subs/ 列表失败（忽略）：${e.message}")
                    emptyList()
                }
            }
        } else {
            null
        }

        val rootEntries = try {
            awaitFutureWithCancel(rootFuture, isCancelled) ?: run {
                subsFuture?.cancel(true)
                return null
            }
        } catch (e: Exception) {
            subsFuture?.cancel(true)
            Log.i(TAG, "独立补拉失败，字幕匹配无输入（返回空表）：${e.message}")
            return null
        }

        if (isCancelled()) {
            subsFuture?.cancel(true)
            return null
        }

        val subsDir = rootEntries.firstOrNull { it.isDir && it.name.equals(SUBS_DIR_NAME, ignoreCase = true) }
        if (subsDir == null) {
            subsFuture?.cancel(true)
            return Triple(rootEntries, emptyList(), "")
        }

        val actualSubsPath = lanEntryAbsolutePath(cfg.protocol, currentPath, subsDir.path)
        if (subsFuture != null && actualSubsPath == speculatedPath) {
            val subsEntries = try {
                awaitFutureWithCancel(subsFuture, isCancelled) ?: return null
            } catch (e: Exception) {
                Log.i(TAG, "Subs/ 列表失败，并入空表（不阻断同目录候选）：${e.message}")
                emptyList()
            }
            return Triple(rootEntries, subsEntries, actualSubsPath)
        }

        subsFuture?.cancel(true)
        val (subsEntries, subsPath) = collectSubsEntries(cfg, rootEntries, currentPath, browser)
        return Triple(rootEntries, subsEntries, subsPath)
    }

    private fun <T> awaitFutureWithCancel(future: Future<T>, isCancelled: () -> Boolean): T? {
        while (true) {
            if (isCancelled()) {
                future.cancel(true)
                return null
            }
            try {
                return future.get(CANCEL_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // 继续轮询取消标志（仅在内存检查 lambda，零外部睡眠）
            }
        }
    }

    private fun speculativeSubsPath(currentPath: String): String {
        val base = currentPath.trim('/')
        return if (base.isEmpty()) SUBS_DIR_NAME else "$base/$SUBS_DIR_NAME"
    }

    // ------------------------------------------------------------ Subs/ 受控请求

    /**
     * Subs/ 目录项存在才发起一次 list（大小写不敏感容差）；无 browser/失败 → 空表。
     */
    private fun collectSubsEntries(
        cfg: LanServerConfig,
        dirEntries: List<LanEntry>,
        currentPath: String,
        browser: LanBrowser?,
    ): Pair<List<LanEntry>, String> {
        val subsDir = dirEntries.firstOrNull { it.isDir && it.name.equals(SUBS_DIR_NAME, ignoreCase = true) }
            ?: return emptyList<LanEntry>() to ""
        val b = browser ?: run {
            Log.i(TAG, "发现 Subs 目录（${subsDir.path}）但未传浏览器实例，跳过 Subs 请求")
            return emptyList<LanEntry>() to ""
        }
        val subsPath = lanEntryAbsolutePath(cfg.protocol, currentPath, subsDir.path)
        return try {
            b.list(cfg, subsPath) to subsPath
        } catch (e: Exception) {
            Log.i(TAG, "Subs/ 列表失败，并入空表（不阻断同目录候选）：${e.message}")
            emptyList<LanEntry>() to ""
        }
    }

    // ------------------------------------------------------------ 下载面

    private fun download(
        cfg: LanServerConfig,
        entry: LanEntry,
        finalPath: String,
        browser: LanBrowser?,
        cancelled: AtomicBoolean,
    ): ByteArray? {
        if (cancelled.get() || Thread.currentThread().isInterrupted) return null
        if (entry.size > MAX_SUBTITLE_BYTES) {
            Log.i(TAG, "字幕超 10MB 上限，跳过：${entry.name}（size=${entry.size}，§3.4 单文件上限）")
            return null
        }
        return when (cfg.protocol) {
            LanProtocol.DLNA -> downloadDlna(cfg, entry, browser, cancelled)
            else -> downloadViaOpenStream(cfg, entry, finalPath, browser, cancelled)
        }
    }

    private fun downloadViaOpenStream(
        cfg: LanServerConfig,
        entry: LanEntry,
        finalPath: String,
        browser: LanBrowser?,
        cancelled: AtomicBoolean,
    ): ByteArray? {
        val b = browser ?: run {
            Log.i(TAG, "未传浏览器实例，无法经 ${cfg.protocol} 下载，跳过：${entry.name}")
            return null
        }
        return b.openStream(cfg, finalPath, 0L).use { readCapped(it, entry.name, cancelled) }
    }

    /**
     * DLNA：resUrl → OkHttp 异步 `enqueue`（OkHttp dispatcher 执行，不经 [LanIoExecutor]）。
     * 取消标志置位或线程中断时立即 `call.cancel()` 中止网络传输。
     */
    private fun downloadDlna(
        cfg: LanServerConfig,
        entry: LanEntry,
        browser: LanBrowser?,
        cancelled: AtomicBoolean,
    ): ByteArray? {
        val dlna = browser as? DlnaBrowser ?: run {
            Log.i(TAG, "DLNA 需 DlnaBrowser 实例取 res URL，实际传入类型不适用，跳过：${entry.name}")
            return null
        }
        val url = dlna.resUrl(cfg, entry.path)
        if (url == null) {
            Log.i(TAG, "DLNA server 未索引字幕 item（res URL 缺失），回落仅内嵌轨：${entry.name}")
            return null
        }
        if (cancelled.get() || Thread.currentThread().isInterrupted) return null
        val call = httpClient.newCall(Request.Builder().url(url).get().build())
        val done = CountDownLatch(1)
        val resultRef = AtomicReference<ByteArray?>(null)
        val errorRef = AtomicReference<Throwable?>(null)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                try {
                    if (!call.isCanceled() && !cancelled.get()) {
                        errorRef.set(e)
                    }
                } finally {
                    done.countDown()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            Log.i(TAG, "DLNA 字幕下载失败（HTTP ${r.code}），跳过：${entry.name}")
                            return
                        }
                        val stream = r.body?.byteStream()
                        resultRef.set(if (stream == null) null else readCapped(stream, entry.name, cancelled))
                    }
                } catch (e: Exception) {
                    errorRef.set(e)
                } finally {
                    done.countDown()
                }
            }
        })
        return try {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DLNA_DOWNLOAD_MAX_WAIT_MS)
            while (true) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    call.cancel()
                    return null
                }
                if (done.await(CANCEL_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    val error = errorRef.get()
                    if (error is Exception) throw error
                    if (error != null) return null
                    return resultRef.get()
                }
                if (System.nanoTime() >= deadlineNs) {
                    call.cancel()
                    Log.i(TAG, "DLNA 字幕下载超时，跳过：${entry.name}")
                    return null
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            call.cancel()
            null
        }
    }

    /** 顺序读至多 [MAX_SUBTITLE_BYTES]；超限或已取消中断返回 null。 */
    private fun readCapped(
        stream: InputStream,
        label: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(READ_CHUNK_BYTES)
        var total = 0
        while (true) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) return null
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_SUBTITLE_BYTES) {
                Log.i(TAG, "字幕超 10MB 上限，中断读并跳过：$label（§3.4 单文件上限）")
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------ 转码

    private fun toUtf8(bytes: ByteArray): ByteArray {
        val charset = runCatching { Charset.forName(CharsetDetector.detect(bytes)) }
            .getOrDefault(Charsets.UTF_8)
        val text = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        return text.removePrefix(BOM_CHAR).toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "SubtitleLoader"

        /** T10 默认最大并行竞速候选数（spec §3.5.D.2）。 */
        const val DEFAULT_MAX_PARALLEL = 3

        /** §3.4 钉死：单文件下载上限 10MB。 */
        const val MAX_SUBTITLE_BYTES: Long = 10L * 1024 * 1024

        /** Subs/ 子目录名（§3.4 P3-4；大小写不敏感容差）。 */
        private const val SUBS_DIR_NAME = "Subs"

        /** OkHttp 读空闲超时（同 WebDavBrowser/DlnaBrowser 第二层口径）。 */
        private const val READ_TIMEOUT_MS = 10_000L

        /** DLNA 异步回调总等待上界（防止回调异常丢失时永久阻塞下载线程）。 */
        private const val DLNA_DOWNLOAD_MAX_WAIT_MS = 60_000L

        /** 下载读分块。 */
        private const val READ_CHUNK_BYTES = 16 * 1024

        /** 竞速/取消标志检查间隔。 */
        private const val CANCEL_POLL_INTERVAL_MS = 25L

        /** 解码产物剥离的 BOM 字符（UTF 系 BOM 解码产物 U+FEFF）。 */
        private const val BOM_CHAR = "\uFEFF"

        /**
         * 独立字幕下载/列举守护线程池（Review Focus 5：与 [LanIoExecutor] `lan-io-*`
         * 彻底隔离；`allowCoreThreadTimeOut=true` 空闲自动回收，零常驻线程泄漏）。
         *
         * 固定上限 6 的权衡披露：部分阻塞式非 HTTP LAN 客户端在慢/挂起服务器下可能短暂不响应
         * 线程中断，因此以 6 封顶（可同时承载 2 路预列举或 3 路竞速 + 少量冗余）防止线程膨胀；
         * 底层请求级超时由各浏览器/OkHttp 超时兜底回收。
         */
        private const val SUBTITLE_POOL_SIZE = 6
        private const val SUBTITLE_POOL_KEEPALIVE_SECONDS = 30L

        private val sharedDownloadExecutor: ExecutorService = ThreadPoolExecutor(
            SUBTITLE_POOL_SIZE,
            SUBTITLE_POOL_SIZE,
            SUBTITLE_POOL_KEEPALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            object : ThreadFactory {
                private val seq = AtomicInteger(0)
                override fun newThread(r: Runnable): Thread =
                    Thread(r, "subtitle-dl-${seq.incrementAndGet()}").apply { isDaemon = true }
            },
        ).apply { allowCoreThreadTimeOut(true) }
    }
}

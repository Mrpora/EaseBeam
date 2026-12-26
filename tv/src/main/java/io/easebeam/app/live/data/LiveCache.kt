package io.easebeam.app.live.data

import android.os.Build
import androidx.annotation.RequiresApi
import io.easebeam.app.live.model.CatchupInfo
import io.easebeam.app.live.model.CatchupMode
import io.easebeam.app.live.model.EpgProgram
import io.easebeam.app.live.model.LiveChannel
import io.easebeam.app.live.model.LiveLine
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.parse.EpgParser
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 直播频道快照 + EPG 节目表磁盘缓存（spec §6，L-A1-5 / B.1 L-B-12）。
 *
 * 快照落盘形态：`<rootDir>/snapshot/<sourceId>.json`（生产 rootDir=`filesDir/live`）——紧凑
 * JSON：头部字段 `schemaVersion`、`sourceUrlFingerprint`、`fetchedAtMs`、`lastUsedAtMs`、
 * `parserVersion` 位于文件起始，正文 `channels` 为频道快照。**不在 Prefs 存快照**。
 *
 * EPG 落盘形态（spec §6）：`<rootDir>/epg/<sourceId>.bin`（裁剪后结构化节目表，紧凑 JSON
 * 经 gzip）+ 同目录 `<sourceId>.meta.json`（`schemaVersion`、`epgUrlFingerprint`、
 * `updatedAtMs`、`partial`、`programCount`、`lastUsedAtMs`）。
 *
 * 约束（快照）：单源序列化后 ≤16MB；超限不落盘、保留旧快照并返回 false（UI 提示
 * 「订阅源缓存过大」）；总量 ≤32MB，超限按头部 `lastUsedAtMs` 升序（同刻按文件名升序，
 * 确定性）淘汰最旧，刚写入的新快照不参与本轮淘汰；头部不可读的坏文件按 0（最先淘汰）；
 * 读取命中更新 `lastUsedAtMs` 并原子回写一次；指纹（URL+格式+parserVersion）、
 * `schemaVersion`、`parserVersion` 不符或文件损坏 → 返回 null（失效重解析）。
 *
 * 约束（EPG）：单源 bin ≤[EPG_MAX_BYTES]（8MB）——超限按「最早结束」逐条裁剪并置
 * `partial=true`（不落盘失败语义，照常保留已裁剪部分）；总量（epg 目录全部文件）
 * ≤[EPG_MAX_TOTAL_BYTES]（16MB），LRU 按 meta `lastUsedAtMs` 淘汰（同刻按 sourceId 升序）；
 * 读取校验 `schemaVersion` 与 `epgUrlFingerprint=hash(epgUrl+parserVersion)`，不符或损坏 →
 * null（失效重拉）；`updatedAtMs` 超 [EPG_STALE_AFTER_MS]（24h）在 [readEpg] 返回值标
 * `stale=true`（**只标记，不自动后台拉取**，spec §6）；命中更新 `lastUsedAtMs` 并回写 meta。
 *
 * 写盘经临时文件 + 原子替换（[replaceFile]；POSIX rename / Windows MoveFileEx）。
 *
 * 线程模型：公开方法 @Synchronized 串行（读-改-写与 LRU 淘汰互斥）。
 */
class LiveCache(
    private val rootDir: File,
    private val maxEpgBytes: Long = EPG_MAX_BYTES,
    private val maxEpgTotalBytes: Long = EPG_MAX_TOTAL_BYTES,
    private val maxEpgDecodedBytes: Long = EpgParser.MAX_DECODED_BYTES,
) {

    /** 频道快照（[fingerprint] = [snapshotFingerprint] 写入时的值）。 */
    data class Snapshot(
        val channels: List<LiveChannel>,
        val fetchedAtMs: Long,
        val fingerprint: String,
    )

    /**
     * EPG 缓存读取结果（spec §6）：[stale] 为读取时刻相对 `updatedAtMs` 的 24h 过期标记
     * （严格大于），**不触发自动拉取**；[programCount] 为实际节目条数（与保留集一致）。
     */
    data class EpgCacheEntry(
        val programsByTvgId: Map<String, List<EpgProgram>>,
        val partial: Boolean,
        val programCount: Int,
        val updatedAtMs: Long,
        val fingerprint: String,
        val stale: Boolean,
    )

    /**
     * 快照指纹：hash(URL + 源格式 + parserVersion)。URL 或格式变化（以及解析器版本
     * 升级）即失效重解析；相同输入恒等。
     */
    fun snapshotFingerprint(source: LiveSource): String =
        sha256Hex("${source.url.length}:${source.url}|${source.format.name}|$PARSER_VERSION")

    /**
     * 读取源快照：文件缺失/损坏、头部 schemaVersion/parserVersion/指纹不符 → null；
     * 命中时更新头部 `lastUsedAtMs` 并原子回写一次。指纹失配时不删除旧文件（不破坏）。
     */
    @Synchronized
    fun readSnapshot(source: LiveSource): Snapshot? {
        val file = snapshotFile(source.id) ?: return null
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        val json = parseJsonObject(text) ?: return null
        val schema = intHeader(json, KEY_SCHEMA_VERSION) ?: return null
        val parserVersion = intHeader(json, KEY_PARSER_VERSION) ?: return null
        if (schema != SNAPSHOT_SCHEMA || parserVersion != PARSER_VERSION) return null
        val fingerprint = stringHeader(json, KEY_SOURCE_URL_FINGERPRINT) ?: return null
        val expected = snapshotFingerprint(source)
        if (fingerprint != expected) return null
        val fetchedAtMs = longHeader(json, KEY_FETCHED_AT_MS) ?: return null
        val channelsArray = json.optJSONArray(KEY_CHANNELS) ?: return null
        val channels = try {
            parseChannels(channelsArray)
        } catch (_: SnapshotFormatException) {
            return null
        }
        // 命中：按节流窗口更新 lastUsedAtMs 并回写一次（跳过高频闪存写放大）
        val nowMs = System.currentTimeMillis()
        val prevLastUsedAtMs = longHeader(json, KEY_LAST_USED_AT_MS) ?: 0L
        if (shouldRefreshLastUsed(prevLastUsedAtMs, nowMs)) {
            json.put(KEY_LAST_USED_AT_MS, nowMs)
            rewriteFile(file, json)
        }
        return Snapshot(channels = channels, fetchedAtMs = fetchedAtMs, fingerprint = expected)
    }

    /**
     * 写入源频道快照（单源序列化 ≤16MB；超限返回 false 且不落盘、保留旧快照）。
     * 成功后执行总量 ≤32MB 的 LRU 淘汰。
     */
    @Synchronized
    fun writeSnapshot(
        source: LiveSource,
        channels: List<LiveChannel>,
        fetchedAtMs: Long,
    ): Boolean {
        val file = snapshotFile(source.id) ?: return false
        val dir = file.parentFile ?: return false
        val text = try {
            buildSnapshotText(source, channels, fetchedAtMs, System.currentTimeMillis())
        } catch (_: Exception) {
            return false
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_SINGLE_BYTES) return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val tmp = File(dir, "${file.name}.tmp")
        try {
            if (tmp.exists()) tmp.delete()
            tmp.writeBytes(bytes)
            if (!replaceFile(tmp, file)) {
                tmp.delete()
                return false
            }
        } catch (_: Exception) {
            tmp.delete()
            return false
        }
        enforceQuotaLocked(keep = file)
        return true
    }

    /** 删除源对应缓存文件（快照 + EPG 目录同名文件，按 spec §6 删除源同步清理）。 */
    @Synchronized
    fun delete(sourceId: String) {
        val file = snapshotFile(sourceId) ?: return
        runCatching { if (file.exists()) file.delete() }
        runCatching {
            File(file.parentFile, "${file.name}.tmp").delete()
        }
        deleteEpg(sourceId)
    }

    // ---------------------------------------------------------------- EPG 缓存（spec §6，B.1）

    /**
     * EPG 指纹：`hash(epgUrl + parserVersion)`（spec §6 `epgUrlFingerprint`）。epgUrl 或
     * 解析器版本变化即失效重拉；相同输入恒等。
     */
    fun epgFingerprint(source: LiveSource): String =
        sha256Hex("epg|${source.epgUrl.orEmpty()}|$PARSER_VERSION")

    /**
     * 读取源 EPG 缓存：文件缺失/损坏、`schemaVersion` 或 `epgUrlFingerprint` 不符 → null
     * （失效重拉，不删除旧文件）；`epgUrl` 为空（未配置 EPG）→ null；命中时更新 meta
     * `lastUsedAtMs` 并原子回写一次。**24h 过期只在返回值标 [EpgCacheEntry.stale]，不自动
     * 后台拉取**（spec §6，手动刷新才拉取）。
     */
    @Synchronized
    fun readEpg(source: LiveSource, nowMs: Long = System.currentTimeMillis()): EpgCacheEntry? {
        if (source.epgUrl?.trim().isNullOrEmpty()) return null
        val file = epgFile(source.id) ?: return null
        val metaFile = File(file.parentFile, epgMetaName(source.id))
        if (!file.isFile || !metaFile.isFile) return null
        val metaText = try {
            metaFile.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return null
        }
        val meta = parseJsonObject(metaText) ?: return null
        if ((intHeader(meta, KEY_SCHEMA_VERSION) ?: return null) != EPG_SCHEMA) return null
        val fingerprint = stringHeader(meta, KEY_EPG_URL_FINGERPRINT) ?: return null
        val expected = epgFingerprint(source)
        if (fingerprint != expected) return null
        val updatedAtMs = longHeader(meta, KEY_UPDATED_AT_MS) ?: return null
        val partial = if (meta.has(KEY_PARTIAL) && !meta.isNull(KEY_PARTIAL)) {
            meta.optBoolean(KEY_PARTIAL)
        } else {
            false
        }
        val binBytes = try {
            file.readBytes()
        } catch (_: Exception) {
            return null
        }
        val json = readGzipUtf8Bounded(binBytes, maxEpgDecodedBytes) ?: return null
        val programs = parseEpgPrograms(json) ?: return null
        // 命中：更新 lastUsedAtMs 并回写一次（失败静默，不影响返回）。
        meta.put(KEY_LAST_USED_AT_MS, nowMs)
        rewriteMetaFile(metaFile, meta)
        val count = programs.values.sumOf { it.size }
        return EpgCacheEntry(
            programsByTvgId = programs,
            partial = partial,
            programCount = count,
            updatedAtMs = updatedAtMs,
            fingerprint = expected,
            stale = nowMs > updatedAtMs && nowMs - updatedAtMs > EPG_STALE_AFTER_MS,
        )
    }

    /**
     * 写入源 EPG 节目表（spec §6）：序列化+gzip 后 ≤[maxEpgBytes]；超限按「最早结束」
     * 逐条裁剪并强制 `partial=true`（HUD/节目单照常显示保留部分）；返回 false 仅在非法
     * sourceId/IO 失败/裁到单条仍超限——失败路径经回滚保留旧文件对（bin/meta 均为旧内容，
     * 见 [rollbackEpgBinLocked]；B.1 复审 F-M5 收口）。成功后执行总量 ≤[maxEpgTotalBytes]
     * 的 LRU 淘汰（meta `lastUsedAtMs` 升序，同刻按 sourceId 升序，刚写入的不参与）。
     */
    @Synchronized
    fun writeEpg(
        source: LiveSource,
        programsByTvgId: Map<String, List<EpgProgram>>,
        updatedAtMs: Long,
        partial: Boolean,
    ): Boolean {
        val file = epgFile(source.id) ?: return false
        val dir = file.parentFile ?: return false
        val metaName = epgMetaName(source.id)
        val binTmp = File(dir, "${file.name}.tmp")
        val binPrev = File(dir, "${file.name}.prev")
        val metaFile = File(dir, metaName)
        val metaTmp = File(dir, "$metaName.tmp")
        var hadOldBin = false
        var binReplaced = false
        try {
            if (!dir.exists() && !dir.mkdirs()) return false
            runCatching { binTmp.delete() }
            runCatching { metaTmp.delete() }
            runCatching { binPrev.delete() }
            var effective = programsByTvgId
            var effectivePartial = partial
            // A-6：直接流式写入 gzip 文件，避免构造整份 JSONObject/String/ByteArray 双缓冲。
            writeEpgGzipFile(binTmp, effective)
            if (binTmp.length() > maxEpgBytes) {
                effective = trimEpgByEarliestEnding(programsByTvgId, maxEpgBytes) ?: run {
                    runCatching { binTmp.delete() }
                    return false
                }
                effectivePartial = true
                writeEpgGzipFile(binTmp, effective)
                if (binTmp.length() > maxEpgBytes) {
                    runCatching { binTmp.delete() }
                    return false
                }
            }
            val meta = JSONObject()
            meta.put(KEY_SCHEMA_VERSION, EPG_SCHEMA)
            meta.put(KEY_EPG_URL_FINGERPRINT, epgFingerprint(source))
            meta.put(KEY_UPDATED_AT_MS, updatedAtMs)
            meta.put(KEY_PARTIAL, effectivePartial)
            meta.put(KEY_PROGRAM_COUNT, effective.values.sumOf { it.size })
            meta.put(KEY_LAST_USED_AT_MS, System.currentTimeMillis())
            val metaBytes = meta.toString().toByteArray(Charsets.UTF_8)
            metaTmp.writeBytes(metaBytes)
            // F-M5（B.1 复审）回滚准备：重命名旧 bin 为独立 .prev（避免最多 8MB 堆拷贝，
            // 且不与 replaceFile 内部 .bak 冲突）；meta 最终失败时恢复 .prev，保留旧文件对。
            if (file.isFile) {
                hadOldBin = file.renameTo(binPrev)
                if (!hadOldBin) {
                    runCatching { binTmp.delete() }
                    runCatching { metaTmp.delete() }
                    return false
                }
            }
            if (!replaceFile(binTmp, file)) {
                runCatching { binTmp.delete() }
                runCatching { metaTmp.delete() }
                rollbackEpgBinLocked(file, binPrev, hadOldBin, binReplaced = false)
                return false
            }
            binReplaced = true
            if (!replaceFile(metaTmp, metaFile)) {
                // meta 替换失败：重试一次；仍失败则回滚 bin 并返回 false。
                if (!replaceFile(metaTmp, metaFile)) {
                    runCatching { metaTmp.delete() }
                    rollbackEpgBinLocked(file, binPrev, hadOldBin, binReplaced = true)
                    return false
                }
            }
            runCatching { binPrev.delete() }
        } catch (_: Exception) {
            runCatching { binTmp.delete() }
            runCatching { metaTmp.delete() }
            rollbackEpgBinLocked(file, binPrev, hadOldBin, binReplaced)
            return false
        }
        enforceEpgQuotaLocked(keepSourceId = source.id)
        return true
    }

    /**
     * F-M5 回滚（[writeEpg] 失败路径）：以 `.prev` 直接恢复旧 bin（零大堆分配，
     * 且不复用 [replaceFile]，避免与 `.bak` 同名冲突）；
     * 旧 bin 不存在且已落入新 bin 时删除新 bin 回到无缓存态。
     */
    private fun rollbackEpgBinLocked(
        binFile: File,
        prevFile: File,
        hadOldBin: Boolean,
        binReplaced: Boolean,
    ) {
        runCatching {
            if (!hadOldBin) {
                if (binReplaced && binFile.exists()) binFile.delete()
            } else if (prevFile.isFile) {
                val restored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching {
                        Api26Move.moveReplace(prevFile, binFile)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!restored) {
                    if (binFile.exists()) binFile.delete()
                    prevFile.renameTo(binFile)
                }
            }
            Unit
        }
    }

    private fun readGzipUtf8Bounded(binBytes: ByteArray, maxBytes: Long): String? = try {
        GZIPInputStream(ByteArrayInputStream(binBytes)).use { gis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = gis.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (total + n > maxBytes) return null
                out.write(buf, 0, n)
                total += n
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    private fun shouldRefreshLastUsed(prevMs: Long, nowMs: Long): Boolean =
        prevMs <= 0L || nowMs < prevMs || nowMs - prevMs >= LAST_USED_REFRESH_INTERVAL_MS

    /** 仅删除源的 EPG 缓存文件（bin/meta/tmp；spec §6 手动清理与删除源联动复用）。 */
    @Synchronized
    fun deleteEpg(sourceId: String) {
        val file = epgFile(sourceId) ?: return
        val dir = file.parentFile ?: return
        runCatching {
            File(dir, "${file.name}.tmp").delete()
            File(dir, "${file.name}.prev").delete()
            File(dir, "${file.name}.bak").delete()
            val metaName = epgMetaName(sourceId)
            File(dir, "$metaName.tmp").delete()
            file.delete()
            File(dir, metaName).delete()
        }
    }

    /** A-6：流式写入 EPG 紧凑 JSON + gzip 到目标文件，避免大 JSON 字符串驻留堆内存。 */
    private fun writeEpgGzipFile(target: File, programsByTvgId: Map<String, List<EpgProgram>>) {
        FileOutputStream(target).use { fos ->
            writeEpgGzipStream(fos, programsByTvgId)
        }
    }

    /** 计算 EPG 序列化+gzip 后的字节数（超限提前中止，零大堆分配）。 */
    private fun epgGzipFits(programsByTvgId: Map<String, List<EpgProgram>>, limitBytes: Long): Boolean {
        val counter = CountingOutputStream(limitBytes)
        return try {
            writeEpgGzipStream(counter, programsByTvgId)
            counter.count <= limitBytes
        } catch (_: CountLimitExceededException) {
            false
        }
    }

    private fun writeEpgGzipStream(
        sink: OutputStream,
        programsByTvgId: Map<String, List<EpgProgram>>,
    ) {
        BufferedWriter(OutputStreamWriter(GZIPOutputStream(sink), Charsets.UTF_8)).use { w ->
            w.write("{\"")
            w.write(KEY_EPG_BIN_VERSION)
            w.write("\":")
            w.write(EPG_BIN_VERSION.toString())
            w.write(",\"")
            w.write(KEY_EPG_PROGRAMS)
            w.write("\":{")
            var firstChannel = true
            for ((id, list) in programsByTvgId) {
                if (list.isEmpty()) continue
                if (!firstChannel) w.write(",")
                firstChannel = false
                writeJsonString(w, id)
                w.write(":[")
                var firstProg = true
                for (p in list) {
                    if (!firstProg) w.write(",")
                    firstProg = false
                    w.write("[")
                    w.write(p.startMs.toString())
                    w.write(",")
                    w.write(p.endMs.toString())
                    w.write(",")
                    writeJsonString(w, p.title)
                    w.write(",")
                    val desc = p.desc
                    if (desc == null) w.write("null") else writeJsonString(w, desc)
                    w.write("]")
                }
                w.write("]")
            }
            w.write("}}")
        }
    }

    private fun writeJsonString(w: BufferedWriter, s: String) {
        w.write("\"")
        for (i in s.indices) {
            val c = s[i]
            when (c) {
                '"' -> w.write("\\\"")
                '\\' -> w.write("\\\\")
                '\b' -> w.write("\\b")
                '\u000C' -> w.write("\\f")
                '\n' -> w.write("\\n")
                '\r' -> w.write("\\r")
                '\t' -> w.write("\\t")
                else -> if (c.code < 0x20) {
                    w.write("\\u")
                    w.write(String.format(java.util.Locale.ROOT, "%04x", c.code))
                } else {
                    w.write(c.code)
                }
            }
        }
        w.write("\"")
    }

    private class CountLimitExceededException : IOException()

    private class CountingOutputStream(private val limit: Long) : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            count++
            if (count > limit) throw CountLimitExceededException()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len.toLong()
            if (count > limit) throw CountLimitExceededException()
        }
    }

    private fun parseEpgPrograms(text: String): Map<String, List<EpgProgram>>? {
        val json = parseJsonObject(text) ?: return null
        if ((intHeader(json, KEY_EPG_BIN_VERSION) ?: return null) != EPG_BIN_VERSION) return null
        val programs = json.optJSONObject(KEY_EPG_PROGRAMS) ?: return null
        val out = LinkedHashMap<String, List<EpgProgram>>()
        val keys = programs.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val arr = programs.optJSONArray(id) ?: return null
            val list = ArrayList<EpgProgram>(arr.length())
            for (i in 0 until arr.length()) {
                val tuple = arr.optJSONArray(i) ?: return null
                if (tuple.length() < 3) return null
                val startMs = jsonTupleLong(tuple, 0) ?: return null
                val endMs = jsonTupleLong(tuple, 1) ?: return null
                val title = if (tuple.isNull(2)) return null else tuple.opt(2) as? String ?: return null
                val desc = if (tuple.length() >= 4 && !tuple.isNull(3)) tuple.opt(3) as? String ?: return null else null
                list.add(EpgProgram(channelTvgId = id, startMs = startMs, endMs = endMs, title = title, desc = desc))
            }
            out[id] = list
        }
        return out
    }

    private fun jsonTupleLong(arr: JSONArray, index: Int): Long? = when (val v = arr.opt(index)) {
        is Long -> v
        is Int -> v.toLong()
        is Double -> if (v == Math.floor(v) && !v.isInfinite() &&
            v >= Long.MIN_VALUE.toDouble() && v < TWO_POW_63
        ) {
            v.toLong()
        } else {
            null
        }
        else -> null
    }

    /**
     * 超 [limitBytes] 裁剪：全部节目按 `endMs` 降序（保留「结束最晚」前缀），二分最大前缀
     * k 使 gzip 序列化 ≤ 限值（等价「逐条丢最早结束」）；每频道列表按 startMs 升序归位。
     * 单条也超限返回 null（调用方不落盘）。
     */
    private fun trimEpgByEarliestEnding(
        programsByTvgId: Map<String, List<EpgProgram>>,
        limitBytes: Long,
    ): Map<String, List<EpgProgram>>? {
        val all = programsByTvgId.values.flatten()
        if (all.isEmpty()) return null
        val byEndDesc = all.sortedWith(
            compareByDescending<EpgProgram> { it.endMs }
                .thenByDescending { it.startMs }
                .thenByDescending { it.channelTvgId }
                .thenByDescending { it.title },
        )
        val order = compareBy({ p: EpgProgram -> p.startMs }, { p: EpgProgram -> p.endMs }, { p: EpgProgram -> p.title })
        fun serializePrefix(k: Int): Map<String, List<EpgProgram>> {
            val grouped = LinkedHashMap<String, MutableList<EpgProgram>>()
            for (p in byEndDesc.take(k)) grouped.getOrPut(p.channelTvgId) { ArrayList() }.add(p)
            for (list in grouped.values) list.sortWith(order)
            return grouped
        }
        var lo = 1
        var hi = byEndDesc.size
        var best: Map<String, List<EpgProgram>>? = null
        while (lo <= hi) {
            val mid = lo + (hi - lo) / 2
            val candidate = serializePrefix(mid)
            if (epgGzipFits(candidate, limitBytes)) {
                best = candidate
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun epgDir(): File = File(rootDir, EPG_DIR)

    private fun epgFile(sourceId: String): File? {
        if (sourceId.isEmpty() || sourceId == "." || sourceId == "..") return null
        if (sourceId.contains('/') || sourceId.contains('\\')) return null
        return File(epgDir(), "$sourceId.bin")
    }

    private fun epgMetaName(sourceId: String): String = "$sourceId.meta.json"

    /** 命中回写：meta 更新后原子覆盖。失败静默（下次命中会再尝试）。 */
    private fun rewriteMetaFile(metaFile: File, meta: JSONObject) {
        try {
            val bytes = meta.toString().toByteArray(Charsets.UTF_8)
            val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
            if (tmp.exists()) tmp.delete()
            tmp.writeBytes(bytes)
            if (!replaceFile(tmp, metaFile)) tmp.delete()
        } catch (_: Exception) {
        }
    }

    /**
     * EPG 总量 ≤[maxEpgTotalBytes]：按源分组（bin/meta/tmp 同组），组大小超限时按 meta
     * `lastUsedAtMs` 升序（缺失/损坏=0；同刻按 sourceId 升序）整组淘汰；刚写入的
     * [keepSourceId] 组不参与本轮。
     */
    private fun enforceEpgQuotaLocked(keepSourceId: String?) {
        val dir = epgDir()
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxEpgTotalBytes) return
        val groups = LinkedHashMap<String, MutableList<File>>()
        for (f in files) {
            val id = epgSourceIdOfFileName(f.name) ?: continue
            groups.getOrPut(id) { ArrayList(2) }.add(f)
        }
        val candidates = groups.entries
            .filter { it.key != keepSourceId }
            .sortedWith(compareBy({ metaLastUsedAtMs(File(dir, epgMetaName(it.key))) }, { it.key }))
        for ((_, groupFiles) in candidates) {
            if (total <= maxEpgTotalBytes) break
            var removed = 0L
            var allDeleted = true
            for (f in groupFiles) {
                val len = f.length()
                if (f.delete()) removed += len else allDeleted = false
            }
            if (allDeleted) total -= removed
        }
    }

    /** 识别 epg 目录文件归属的 sourceId（不认识的文件不参与淘汰分组）。 */
    private fun epgSourceIdOfFileName(name: String): String? = when {
        name.endsWith(".bin.tmp") -> name.removeSuffix(".bin.tmp")
        name.endsWith(".meta.json.tmp") -> name.removeSuffix(".meta.json.tmp")
        name.endsWith(".bin") -> name.removeSuffix(".bin")
        name.endsWith(".meta.json") -> name.removeSuffix(".meta.json")
        else -> null
    }

    /** 读取 EPG meta 头部 `lastUsedAtMs`（缺失/损坏按 0=最先淘汰）。 */
    private fun metaLastUsedAtMs(file: File): Long = try {
        parseJsonObject(file.readText(Charsets.UTF_8))
            ?.let { longHeader(it, KEY_LAST_USED_AT_MS) }
            ?: 0L
    } catch (_: Exception) {
        0L
    }

    // ------------------------------------------------------------------ 路径与序列化

    private fun snapshotDir(): File = File(rootDir, SNAPSHOT_DIR)

    private fun snapshotFile(sourceId: String): File? {
        if (sourceId.isEmpty() || sourceId == "." || sourceId == "..") return null
        if (sourceId.contains('/') || sourceId.contains('\\')) return null
        return File(snapshotDir(), "$sourceId.json")
    }

    /**
     * 组装紧凑快照 JSON 文本：头部字段强制排在文件起始（通道正文在后），
     * 便于 LRU 只读前缀取 `lastUsedAtMs`。
     */
    private fun buildSnapshotText(
        source: LiveSource,
        channels: List<LiveChannel>,
        fetchedAtMs: Long,
        lastUsedAtMs: Long,
    ): String {
        val header = JSONObject()
        header.put(KEY_SCHEMA_VERSION, SNAPSHOT_SCHEMA)
        header.put(KEY_SOURCE_URL_FINGERPRINT, snapshotFingerprint(source))
        header.put(KEY_FETCHED_AT_MS, fetchedAtMs)
        header.put(KEY_LAST_USED_AT_MS, lastUsedAtMs)
        header.put(KEY_PARSER_VERSION, PARSER_VERSION)
        val channelsJson = channelsToJson(channels).toString()
        val headerText = header.toString()
        return buildString(headerText.length + channelsJson.length + 16) {
            // 去掉头部对象的 '}'，追加 channels 后补 '}'
            append(headerText, 0, headerText.length - 1)
            append(',')
            append("\"channels\":")
            append(channelsJson)
            append('}')
        }
    }

    private fun channelsToJson(channels: List<LiveChannel>): JSONArray {
        val arr = JSONArray()
        for (ch in channels) arr.put(channelToJson(ch))
        return arr
    }

    private fun channelToJson(ch: LiveChannel): JSONObject {
        val o = JSONObject()
        o.put(KEY_KEY, ch.key)
        o.put(KEY_NAME, ch.name)
        o.put(KEY_NUMBER, ch.number ?: JSONObject.NULL)
        o.put(KEY_LOGO_URL, ch.logoUrl ?: JSONObject.NULL)
        o.put(KEY_GROUP, ch.group)
        val lines = JSONArray()
        for (line in ch.lines) lines.put(lineToJson(line))
        o.put(KEY_LINES, lines)
        o.put(KEY_TVG_ID, ch.tvgId ?: JSONObject.NULL)
        o.put(KEY_CATCHUP, ch.catchup?.let { catchupToJson(it) } ?: JSONObject.NULL)
        return o
    }

    private fun lineToJson(line: LiveLine): JSONObject {
        val o = JSONObject()
        o.put(KEY_URL, line.url)
        o.put(KEY_LABEL, line.label ?: JSONObject.NULL)
        val headers = JSONObject()
        for ((k, v) in line.headers) headers.put(k, v)
        o.put(KEY_HEADERS, headers)
        return o
    }

    private fun catchupToJson(c: CatchupInfo): JSONObject {
        val o = JSONObject()
        o.put(KEY_MODE, c.mode.name)
        o.put(KEY_SOURCE, c.source ?: JSONObject.NULL)
        o.put(KEY_DAYS, c.days)
        return o
    }

    private fun parseChannels(arr: JSONArray): List<LiveChannel> {
        val out = ArrayList<LiveChannel>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.opt(i) as? JSONObject ?: throw SnapshotFormatException()
            out.add(parseChannel(o))
        }
        return out
    }

    private fun parseChannel(o: JSONObject): LiveChannel {
        val linesArr = o.optJSONArray(KEY_LINES) ?: throw SnapshotFormatException()
        val lines = ArrayList<LiveLine>(linesArr.length())
        for (i in 0 until linesArr.length()) {
            val lo = linesArr.opt(i) as? JSONObject ?: throw SnapshotFormatException()
            lines.add(parseLine(lo))
        }
        return LiveChannel(
            key = reqString(o, KEY_KEY),
            name = reqString(o, KEY_NAME),
            number = optInt(o, KEY_NUMBER),
            logoUrl = optString(o, KEY_LOGO_URL),
            group = reqString(o, KEY_GROUP),
            lines = lines,
            tvgId = optString(o, KEY_TVG_ID),
            catchup = parseCatchup(o),
        )
    }

    private fun parseLine(o: JSONObject): LiveLine {
        val headers = LinkedHashMap<String, String>()
        if (o.has(KEY_HEADERS) && !o.isNull(KEY_HEADERS)) {
            val h = o.optJSONObject(KEY_HEADERS) ?: throw SnapshotFormatException()
            val keys = h.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = h.opt(k) as? String ?: throw SnapshotFormatException()
                headers[k] = v
            }
        }
        return LiveLine(
            url = reqString(o, KEY_URL),
            label = optString(o, KEY_LABEL),
            headers = headers,
        )
    }

    private fun parseCatchup(channel: JSONObject): CatchupInfo? {
        if (!channel.has(KEY_CATCHUP) || channel.isNull(KEY_CATCHUP)) return null
        val o = channel.optJSONObject(KEY_CATCHUP) ?: throw SnapshotFormatException()
        val modeRaw = reqString(o, KEY_MODE)
        val mode = CatchupMode.values().firstOrNull { it.name == modeRaw }
            ?: throw SnapshotFormatException()
        return CatchupInfo(
            mode = mode,
            source = optString(o, KEY_SOURCE),
            days = optInt(o, KEY_DAYS) ?: 0,
        )
    }

    private fun reqString(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) throw SnapshotFormatException()
        return o.opt(key) as? String ?: throw SnapshotFormatException()
    }

    private fun optString(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return null
        return o.opt(key) as? String ?: throw SnapshotFormatException()
    }

    private fun optInt(o: JSONObject, key: String): Int? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else throw SnapshotFormatException()
            is Double -> if (v == Math.floor(v) && !v.isInfinite() &&
                v >= Int.MIN_VALUE.toDouble() && v <= Int.MAX_VALUE.toDouble()
            ) v.toInt() else throw SnapshotFormatException()
            else -> throw SnapshotFormatException()
        }
    }

    private fun parseJsonObject(text: String): JSONObject? {
        return try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue() as? JSONObject ?: return null
            if (tokener.nextClean() != '\u0000') return null
            value
        } catch (_: JSONException) {
            null
        }
    }

    private fun stringHeader(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return null
        return o.opt(key) as? String
    }

    private fun intHeader(o: JSONObject, key: String): Int? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
            else -> null
        }
    }

    private fun longHeader(o: JSONObject, key: String): Long? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            is Double -> if (v == Math.floor(v) && !v.isInfinite() &&
                v >= Long.MIN_VALUE.toDouble() && v < TWO_POW_63
            ) v.toLong() else null
            else -> null
        }
    }

    // ------------------------------------------------------------------ LRU 与原子替换

    /**
     * 总量 ≤32MB 约束：超限时按头部 `lastUsedAtMs` 升序淘汰（同刻按文件名升序），
     * 刚写入的 [keep] 不参与本轮淘汰；头部缺失/不可读按 0 处理（最先淘汰）。
     */
    private fun enforceQuotaLocked(keep: File?) {
        val dir = snapshotDir()
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_TOTAL_BYTES) return
        val keepPath = keep?.absolutePath
        val candidates = files
            .filter { it.absolutePath != keepPath }
            .sortedWith(compareBy({ headerLastUsedAtMs(it) }, { it.name }))
        for (f in candidates) {
            if (total <= MAX_TOTAL_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    /** 读取文件头部 `lastUsedAtMs`（先读前缀 4KB 快速解析；失败回退全文解析；坏文件=0）。 */
    private fun headerLastUsedAtMs(file: File): Long {
        return try {
            val prefix = file.inputStream().use { ins ->
                val buf = ByteArray(4096)
                val n = ins.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }
            val m = LAST_USED_REGEX.find(prefix)
            if (m != null) {
                m.groupValues[1].toLongOrNull() ?: 0L
            } else {
                val json = parseJsonObject(file.readText(Charsets.UTF_8))
                json?.let { longHeader(it, KEY_LAST_USED_AT_MS) } ?: 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    /** 命中回写：更新后的 JSON 原子覆盖（保留未知字段与正文）。失败静默（仍返回命中快照）。 */
    private fun rewriteFile(file: File, json: JSONObject) {
        try {
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_SINGLE_BYTES) return
            val tmp = File(file.parentFile, "${file.name}.tmp")
            if (tmp.exists()) tmp.delete()
            tmp.writeBytes(bytes)
            if (!replaceFile(tmp, file)) tmp.delete()
        } catch (_: Exception) {
            // 命中回写失败不改变读取结果（下次命中会再尝试）
        }
    }

    /**
     * tmp → 目标原子替换（Windows renameTo 对已存在目标恒失败，主路径用
     * `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`；不支持时回退 REPLACE_EXISTING
     * 与 .bak 保序链，失败还原旧目标）。
     */
    private fun replaceFile(src: File, dst: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Api26Move.moveReplace(src, dst)
                return true
            } catch (_: Exception) {
                // fall through to .bak + renameTo fallback
            }
        }
        val bak = File(dst.parentFile, dst.name + ".bak")
        return try {
            if (bak.exists()) bak.delete()
            if (dst.exists() && !dst.renameTo(bak)) return false
            if (src.renameTo(dst)) {
                if (bak.exists()) bak.delete()
                return true
            }
            if (!dst.exists() && bak.exists()) bak.renameTo(dst)
            false
        } finally {
            if (bak.exists() && dst.exists()) bak.delete()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26Move {
        fun moveReplace(src: File, dst: File) {
            try {
                java.nio.file.Files.move(
                    src.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    src.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private class SnapshotFormatException : RuntimeException()

    companion object {
        const val SNAPSHOT_SCHEMA = 1
        const val PARSER_VERSION = 1

        /** EPG 缓存 schema（spec §6；只增不改）。 */
        const val EPG_SCHEMA = 1

        /** EPG 单源 bin 上限（spec §6：单源 ≤8MB，gzip 落盘字节数）。 */
        const val EPG_MAX_BYTES = 8L * 1024 * 1024

        /** EPG 总量上限（spec §6：总量 ≤16MB，epg 目录全部文件）。 */
        const val EPG_MAX_TOTAL_BYTES = 16L * 1024 * 1024

        /** EPG 过期阈值（spec §6：`updatedAtMs` 超 24h 标「已过期」，不自动拉取）。 */
        const val EPG_STALE_AFTER_MS = 24L * 60L * 60L * 1000L

        /** 快照命中回写 `lastUsedAtMs` 的最小间隔（避免频繁读放大闪存写）。 */
        internal const val LAST_USED_REFRESH_INTERVAL_MS = 60_000L

        private const val SNAPSHOT_DIR = "snapshot"
        private const val EPG_DIR = "epg"
        private const val MAX_SINGLE_BYTES = 16L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
        private const val TWO_POW_63 = 9223372036854775808.0

        private const val KEY_SCHEMA_VERSION = "schemaVersion"
        private const val KEY_SOURCE_URL_FINGERPRINT = "sourceUrlFingerprint"
        private const val KEY_FETCHED_AT_MS = "fetchedAtMs"
        private const val KEY_LAST_USED_AT_MS = "lastUsedAtMs"
        private const val KEY_PARSER_VERSION = "parserVersion"
        private const val KEY_CHANNELS = "channels"

        /** EPG meta 字段（spec §6）与 bin 内部版本键。 */
        private const val KEY_EPG_URL_FINGERPRINT = "epgUrlFingerprint"
        private const val KEY_UPDATED_AT_MS = "updatedAtMs"
        private const val KEY_PARTIAL = "partial"
        private const val KEY_PROGRAM_COUNT = "programCount"
        private const val KEY_EPG_BIN_VERSION = "v"
        private const val KEY_EPG_PROGRAMS = "p"
        private const val EPG_BIN_VERSION = 1

        private const val KEY_KEY = "key"
        private const val KEY_NAME = "name"
        private const val KEY_NUMBER = "number"
        private const val KEY_LOGO_URL = "logoUrl"
        private const val KEY_GROUP = "group"
        private const val KEY_LINES = "lines"
        private const val KEY_TVG_ID = "tvgId"
        private const val KEY_CATCHUP = "catchup"
        private const val KEY_URL = "url"
        private const val KEY_LABEL = "label"
        private const val KEY_HEADERS = "headers"
        private const val KEY_MODE = "mode"
        private const val KEY_SOURCE = "source"
        private const val KEY_DAYS = "days"

        private val LAST_USED_REGEX = Regex("\"lastUsedAtMs\"\\s*:\\s*(\\d+)")
    }
}

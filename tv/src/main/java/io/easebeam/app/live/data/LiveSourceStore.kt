package io.easebeam.app.live.data

import io.easebeam.app.Prefs
import io.easebeam.app.live.model.LiveSource
import io.easebeam.app.live.model.LiveSourceFormat
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 直播源配置持久化（spec §6，L-A1-5）。
 *
 * 存储形态：Prefs 键 `liveSources` = 源配置 JSON 数组（字段只增不改；未知字段忽略、
 * 缺失可选字段按模型默认值）。损坏 JSON 回退空表，并把原始损坏串截断到 ≤64KB 备份到
 * `live_sources_corrupt_backup`（供排查）。频道快照/EPG 不进入 Prefs（见 [LiveCache]）。
 *
 * 线程模型：全部公开方法同一把锁串行（读-改-写一致性）；SharedPreferences `apply()`
 * 异步落盘属既有约定，不额外同步提交。
 */
class LiveSourceStore(private val prefs: Prefs) {

    /** 全量源配置（损坏 JSON → 空表 + 原始串备份；不主动覆盖损坏原文）。 */
    fun loadAll(): List<LiveSource> = synchronized(STORE_LOCK) { loadAllLocked() }

    /** 按 id 查找（线性扫；源数量个位数~十位数，无索引必要）。 */
    fun get(id: String): LiveSource? = synchronized(STORE_LOCK) {
        loadAllLocked().firstOrNull { it.id == id }
    }

    /** 新增或更新（按 id 去重保序：更新原地替换、新增尾部追加——列表顺序稳定）。 */
    fun upsert(source: LiveSource) {
        synchronized(STORE_LOCK) {
            val list = loadAllLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == source.id }
            if (idx >= 0) list[idx] = source else list.add(source)
            persist(list)
        }
    }

    /** 按 id 删除；不存在为 no-op。 */
    fun delete(id: String) {
        synchronized(STORE_LOCK) {
            val remaining = loadAllLocked().filterNot { it.id == id }
            persist(remaining)
        }
    }

    /**
     * 更新上次成功播放记忆三字段（仅在 `Playing` 后由调用方节流写入）。
     * 未知 sourceId 为 no-op（不新增幽灵源）。
     */
    fun updateMemory(
        sourceId: String,
        channelKey: String?,
        lineUrl: String?,
        lineLabel: String?,
    ) {
        synchronized(STORE_LOCK) {
            val list = loadAllLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == sourceId }
            if (idx < 0) return
            list[idx] = list[idx].copy(
                lastChannelKey = channelKey,
                lastLineUrl = lineUrl,
                lastLineLabel = lineLabel,
            )
            persist(list)
        }
    }

    /**
     * 写入/清空最近一次订阅源刷新失败的人话原因（`null` = 清空；成功刷新后调用）。
     * 未知 sourceId 为 no-op。
     */
    fun setLastError(sourceId: String, message: String?) {
        synchronized(STORE_LOCK) {
            val list = loadAllLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == sourceId }
            if (idx < 0) return
            list[idx] = list[idx].copy(lastError = message)
            persist(list)
        }
    }

    /**
     * 写入/清空最近一次 EPG 节目单刷新失败的人话原因（`null` = 清空；与订阅源 [lastError]
     * 独立，避免仅 EPG 404/失败时把健康订阅源误标为刷新失败/已过期）。未知 sourceId 为 no-op。
     */
    fun setEpgLastError(sourceId: String, message: String?) {
        synchronized(STORE_LOCK) {
            val list = loadAllLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == sourceId }
            if (idx < 0) return
            list[idx] = list[idx].copy(epgLastError = message)
            persist(list)
        }
    }

    /** 生成新源 id（UUID 字符串）。 */
    fun newId(): String = UUID.randomUUID().toString()

    // ------------------------------------------------------------------ 内部

    private fun loadAllLocked(): List<LiveSource> {
        val raw = prefs.rawGet(KEY_SOURCES) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = parseArray(raw)
        if (arr == null) {
            backupCorrupt(raw)
            return emptyList()
        }
        val result = ArrayList<LiveSource>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.opt(i) as? JSONObject ?: continue
            val source = parseSource(o) ?: continue
            result.add(source)
        }
        return result
    }

    private fun parseArray(raw: String): JSONArray? {
        return try {
            val tokener = JSONTokener(raw)
            val value = tokener.nextValue() as? JSONArray ?: return null
            if (tokener.nextClean() != '\u0000') return null
            value
        } catch (_: JSONException) {
            null
        }
    }

    private fun parseSource(o: JSONObject): LiveSource? {
        val id = stringOrNull(o, KEY_ID) ?: return null
        if (id.isBlank()) return null
        val name = stringOrNull(o, KEY_NAME) ?: ""
        val url = stringOrNull(o, KEY_URL) ?: ""
        val formatRaw = stringOrNull(o, KEY_FORMAT)
        val format = LiveSourceFormat.values().firstOrNull { it.name == formatRaw }
            ?: LiveSourceFormat.AUTO
        return LiveSource(
            id = id,
            name = name,
            url = url,
            format = format,
            epgUrl = stringOrNull(o, KEY_EPG_URL),
            userAgent = stringOrNull(o, KEY_USER_AGENT),
            referer = stringOrNull(o, KEY_REFERER),
            defaultHeaders = parseHeaders(o.optJSONObject(KEY_DEFAULT_HEADERS)),
            updatedAtMs = longOr(o, KEY_UPDATED_AT_MS, 0L),
            lastChannelKey = stringOrNull(o, KEY_LAST_CHANNEL_KEY),
            lastLineUrl = stringOrNull(o, KEY_LAST_LINE_URL),
            lastLineLabel = stringOrNull(o, KEY_LAST_LINE_LABEL),
            channelCount = intOr(o, KEY_CHANNEL_COUNT, 0),
            groupCount = intOr(o, KEY_GROUP_COUNT, 0),
            lastError = stringOrNull(o, KEY_LAST_ERROR),
            epgLastError = stringOrNull(o, KEY_EPG_LAST_ERROR),
        )
    }

    private fun parseHeaders(o: JSONObject?): Map<String, String> {
        if (o == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.opt(k) as? String ?: continue
            map[k] = v
        }
        return map
    }

    private fun persist(list: List<LiveSource>) {
        val arr = JSONArray()
        for (source in list) arr.put(sourceToJson(source))
        prefs.rawPut(KEY_SOURCES, arr.toString())
    }

    private fun sourceToJson(source: LiveSource): JSONObject {
        val o = JSONObject()
        o.put(KEY_ID, source.id)
        o.put(KEY_NAME, source.name)
        o.put(KEY_URL, source.url)
        o.put(KEY_FORMAT, source.format.name)
        o.put(KEY_EPG_URL, source.epgUrl ?: JSONObject.NULL)
        o.put(KEY_USER_AGENT, source.userAgent ?: JSONObject.NULL)
        o.put(KEY_REFERER, source.referer ?: JSONObject.NULL)
        val headers = JSONObject()
        for ((k, v) in source.defaultHeaders) headers.put(k, v)
        o.put(KEY_DEFAULT_HEADERS, headers)
        o.put(KEY_UPDATED_AT_MS, source.updatedAtMs)
        o.put(KEY_LAST_CHANNEL_KEY, source.lastChannelKey ?: JSONObject.NULL)
        o.put(KEY_LAST_LINE_URL, source.lastLineUrl ?: JSONObject.NULL)
        o.put(KEY_LAST_LINE_LABEL, source.lastLineLabel ?: JSONObject.NULL)
        o.put(KEY_CHANNEL_COUNT, source.channelCount)
        o.put(KEY_GROUP_COUNT, source.groupCount)
        o.put(KEY_LAST_ERROR, source.lastError ?: JSONObject.NULL)
        o.put(KEY_EPG_LAST_ERROR, source.epgLastError ?: JSONObject.NULL)
        return o
    }

    /** 原始损坏串截断到 ≤64KB（按 UTF-8 字节计，避免截断出错位码点）后备份。 */
    private fun backupCorrupt(raw: String) {
        prefs.rawPut(KEY_CORRUPT_BACKUP, truncateUtf8(raw, MAX_CORRUPT_BACKUP_BYTES))
    }

    private fun truncateUtf8(raw: String, maxBytes: Int): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return raw
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val chars = Character.charCount(cp)
            val chunk = raw.substring(i, i + chars)
            val n = chunk.toByteArray(Charsets.UTF_8).size
            if (used + n > maxBytes) break
            sb.append(chunk)
            used += n
            i += chars
        }
        return sb.toString()
    }

    private fun stringOrNull(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return null
        return o.opt(key) as? String
    }

    private fun longOr(o: JSONObject, key: String, default: Long): Long {
        if (!o.has(key) || o.isNull(key)) return default
        return o.optLong(key, default)
    }

    private fun intOr(o: JSONObject, key: String, default: Int): Int {
        if (!o.has(key) || o.isNull(key)) return default
        return o.optInt(key, default)
    }

    private companion object {
        /** 进程级锁：防止不同 LiveSourceStore 实例并发读写同一 Prefs KEY_SOURCES 丢失更新。 */
        val STORE_LOCK = Any()
        const val KEY_SOURCES = "liveSources"
        const val KEY_CORRUPT_BACKUP = "live_sources_corrupt_backup"
        const val MAX_CORRUPT_BACKUP_BYTES = 64 * 1024

        const val KEY_ID = "id"
        const val KEY_NAME = "name"
        const val KEY_URL = "url"
        const val KEY_FORMAT = "format"
        const val KEY_EPG_URL = "epgUrl"
        const val KEY_USER_AGENT = "userAgent"
        const val KEY_REFERER = "referer"
        const val KEY_DEFAULT_HEADERS = "defaultHeaders"
        const val KEY_UPDATED_AT_MS = "updatedAtMs"
        const val KEY_LAST_CHANNEL_KEY = "lastChannelKey"
        const val KEY_LAST_LINE_URL = "lastLineUrl"
        const val KEY_LAST_LINE_LABEL = "lastLineLabel"
        const val KEY_CHANNEL_COUNT = "channelCount"
        const val KEY_GROUP_COUNT = "groupCount"
        const val KEY_LAST_ERROR = "lastError"
        const val KEY_EPG_LAST_ERROR = "epgLastError"
    }
}

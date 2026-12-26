package io.easebeam.app.live.model

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 直播播放上下文（spec §2.1/§2.4）：LiveSessionHolder 持有，控制器每次自身 setUri 同步更新，
 * 退出清空；saved-state 保存为紧凑 JSON（[toJson] / [fromJson]）。
 */
data class LivePlaybackContext(
    val sourceId: String,
    val channelKey: String,
    val lineIdx: Int,
    val lineUrl: String,
    val playUrl: String,
    val isCatchup: Boolean = false,
    val catchupProgram: EpgProgram? = null,
    val label: String? = null
) {

    /** 完整字段紧凑 JSON（`org.json` 序列化）。 */
    fun toJson(): String {
        val o = JSONObject()
        o.put(KEY_SOURCE_ID, sourceId)
        o.put(KEY_CHANNEL_KEY, channelKey)
        o.put(KEY_LINE_IDX, lineIdx)
        o.put(KEY_LINE_URL, lineUrl)
        o.put(KEY_PLAY_URL, playUrl)
        o.put(KEY_IS_CATCHUP, isCatchup)
        o.put(KEY_CATCHUP_PROGRAM, catchupProgram?.let { p ->
            JSONObject().apply {
                put(KEY_PROG_CHANNEL_TVG_ID, p.channelTvgId)
                put(KEY_PROG_START_MS, p.startMs)
                put(KEY_PROG_END_MS, p.endMs)
                put(KEY_PROG_TITLE, p.title)
                put(KEY_PROG_DESC, p.desc ?: JSONObject.NULL)
            }
        } ?: JSONObject.NULL)
        o.put(KEY_LABEL, label ?: JSONObject.NULL)
        return o.toString()
    }

    companion object {
        private const val KEY_SOURCE_ID = "sourceId"
        private const val KEY_CHANNEL_KEY = "channelKey"
        private const val KEY_LINE_IDX = "lineIdx"
        private const val KEY_LINE_URL = "lineUrl"
        private const val KEY_PLAY_URL = "playUrl"
        private const val KEY_IS_CATCHUP = "isCatchup"
        private const val KEY_CATCHUP_PROGRAM = "catchupProgram"
        private const val KEY_LABEL = "label"
        private const val KEY_PROG_CHANNEL_TVG_ID = "channelTvgId"
        private const val KEY_PROG_START_MS = "startMs"
        private const val KEY_PROG_END_MS = "endMs"
        private const val KEY_PROG_TITLE = "title"
        private const val KEY_PROG_DESC = "desc"

        /**
         * 解析 [toJson] 产物；非法 JSON、缺必填字段、必填字段类型错误或嵌套 catchupProgram
         * 不完整均返回 null。未知多余字段忽略（向前兼容）。
         */
        fun fromJson(raw: String?): LivePlaybackContext? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            return try {
                val tokener = JSONTokener(trimmed)
                val obj = tokener.nextValue() as? JSONObject ?: return null
                if (tokener.nextClean() != '\u0000') return null
                parse(obj)
            } catch (e: JSONException) {
                null
            }
        }

        private fun parse(o: JSONObject): LivePlaybackContext? {
            val sourceId = requiredString(o, KEY_SOURCE_ID) ?: return null
            val channelKey = requiredString(o, KEY_CHANNEL_KEY) ?: return null
            val lineIdx = requiredInt(o, KEY_LINE_IDX) ?: return null
            val lineUrl = requiredString(o, KEY_LINE_URL) ?: return null
            val playUrl = requiredString(o, KEY_PLAY_URL) ?: return null

            val isCatchup = if (!o.has(KEY_IS_CATCHUP) || o.isNull(KEY_IS_CATCHUP)) {
                false
            } else {
                o.get(KEY_IS_CATCHUP) as? Boolean ?: return null
            }
            val label = if (!o.has(KEY_LABEL) || o.isNull(KEY_LABEL)) {
                null
            } else {
                o.get(KEY_LABEL) as? String ?: return null
            }
            val catchupProgram = if (!o.has(KEY_CATCHUP_PROGRAM) || o.isNull(KEY_CATCHUP_PROGRAM)) {
                null
            } else {
                parseProgram(o.get(KEY_CATCHUP_PROGRAM) as? JSONObject ?: return null) ?: return null
            }
            return LivePlaybackContext(
                sourceId = sourceId,
                channelKey = channelKey,
                lineIdx = lineIdx,
                lineUrl = lineUrl,
                playUrl = playUrl,
                isCatchup = isCatchup,
                catchupProgram = catchupProgram,
                label = label
            )
        }

        private fun parseProgram(p: JSONObject): EpgProgram? {
            val channelTvgId = requiredString(p, KEY_PROG_CHANNEL_TVG_ID) ?: return null
            val startMs = requiredLong(p, KEY_PROG_START_MS) ?: return null
            val endMs = requiredLong(p, KEY_PROG_END_MS) ?: return null
            val title = requiredString(p, KEY_PROG_TITLE) ?: return null
            val desc = if (!p.has(KEY_PROG_DESC) || p.isNull(KEY_PROG_DESC)) {
                null
            } else {
                p.get(KEY_PROG_DESC) as? String ?: return null
            }
            return EpgProgram(
                channelTvgId = channelTvgId,
                startMs = startMs,
                endMs = endMs,
                title = title,
                desc = desc
            )
        }

        private fun requiredString(o: JSONObject, key: String): String? {
            if (!o.has(key) || o.isNull(key)) return null
            return o.get(key) as? String
        }

        private fun requiredInt(o: JSONObject, key: String): Int? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.get(key)) {
                is Int -> v
                is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
                is Double -> if (v == Math.floor(v) && !v.isInfinite() &&
                    v >= Int.MIN_VALUE.toDouble() && v <= Int.MAX_VALUE.toDouble()
                ) v.toInt() else null
                else -> null
            }
        }

        private fun requiredLong(o: JSONObject, key: String): Long? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.get(key)) {
                is Int -> v.toLong()
                is Long -> v
                is Double -> if (v == Math.floor(v) && !v.isInfinite() &&
                    v >= Long.MIN_VALUE.toDouble() && v < TWO_POW_63
                ) v.toLong() else null
                else -> null
            }
        }

        /** 2^63：Long 上界（不可表示），Double 边界判定用。 */
        private const val TWO_POW_63 = 9223372036854775808.0
    }
}

package io.easebeam.domain.lan

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * LanServerConfig ↔ JSON 编解码（spec §3.1，审查 P2-4：序列化下沉 domain 纯 JVM 可单测）。
 *
 * org.json 依赖方式沿 kxml2 既有惯例：`compileOnly`——Android 运行时自带
 * JSONObject/JSONArray 实现；JVM 单测用同坐标真实现（app 层 ServerStore 持久化调用方）。
 *
 * 错误策略：坏 JSON（JSONException）包装为 IllegalArgumentException 抛出；
 * 未知协议名由 LanProtocol.valueOf 天然抛 IllegalArgumentException；
 * 空/空白输入是 prefs 首读正常态，返回空列表。
 *
 * hostKeyFingerprint（SFTP TOFU）：序列化时 null 省略键；反序列化时缺键或显式
 * JSON null 均读为 null——旧版本 JSON 与非 SFTP 配置天然兼容。
 */
object LanServerConfigCodec {

    fun toJson(list: List<LanServerConfig>): String {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("protocol", c.protocol.name)
                    .put("host", c.host)
                    .put("port", c.port)
                    .put("share", c.share)
                    .put("rootPath", c.rootPath)
                    .put("displayName", c.displayName)
                    .put("anonymous", c.anonymous)
                    .also { o ->
                        // null 省略键——非 SFTP 配置不落指纹键，保持 JSON 干净
                        if (c.hostKeyFingerprint != null) o.put("hostKeyFingerprint", c.hostKeyFingerprint)
                    }
                    .also { o ->
                        // M9 T1：lastSuccessAt ≤0 / rootEntryCount <0 省略键——0=从未成功/
                        // -1=未知是缺省非事实态，与旧版本 JSON 天然兼容（fromJson
                        // optLong/optInt 缺省容错）；rootEntryCount=0 是事实态（上次扫描
                        // 空目录）必须落键，有意不按 brief「≤0」字面
                        if (c.lastSuccessAt > 0) o.put("last_success_at", c.lastSuccessAt)
                        if (c.rootEntryCount >= 0) o.put("root_entry_count", c.rootEntryCount)
                    }
            )
        }
        return arr.toString()
    }

    fun fromJson(s: String): List<LanServerConfig> {
        if (s.isBlank()) return emptyList()
        try {
            val arr = JSONArray(s)
            val out = ArrayList<LanServerConfig>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += LanServerConfig(
                    id = o.getString("id"),
                    protocol = LanProtocol.valueOf(o.getString("protocol")),
                    host = o.getString("host"),
                    port = o.optInt("port", 0),
                    share = o.optString("share", ""),
                    rootPath = o.optString("rootPath", ""),
                    displayName = o.optString("displayName", ""),
                    anonymous = o.optBoolean("anonymous", false),
                    hostKeyFingerprint =
                        if (o.isNull("hostKeyFingerprint")) null else o.optString("hostKeyFingerprint"),
                    // M9 T1：缺键（旧版本 JSON）容错缺省——0=从未成功/-1=未知
                    lastSuccessAt = o.optLong("last_success_at", 0L),
                    rootEntryCount = o.optInt("root_entry_count", -1),
                )
            }
            return out
        } catch (e: JSONException) {
            throw IllegalArgumentException("lan 服务器配置 JSON 非法", e)
        }
    }
}

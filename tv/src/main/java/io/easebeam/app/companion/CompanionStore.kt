package io.easebeam.app.companion

import android.util.Log
import io.easebeam.app.Prefs
import io.easebeam.app.lan.CredVault
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 已配对遥控设备持久化存储（会话密钥一律经 [CredVault] 加密落盘，绝不写明文、绝不打日志）。
 *
 * 线程模型：全部公开方法共享 [lock] 串行，保证元数据与密钥条目原子增删改。
 */
class CompanionStore(
    private val prefs: Prefs,
    private val vault: CredVault,
) {

    data class PairedDevice(
        val deviceId: String,
        val deviceName: String,
        val pairedAtMs: Long,
        val lastSeenMs: Long,
    )

    private val lock = Any()

    /** 稳定实例 ID（`eb-` + 8 hex），DHCP 换 IP 后手机端靠此 ID 自动重绑。 */
    fun instanceId(): String = synchronized(lock) {
        prefs.rawGet(KEY_INSTANCE_ID)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = "eb-${CompanionCrypto.randomHex(4)}"
        prefs.rawPut(KEY_INSTANCE_ID, id)
        id
    }

    var enabled: Boolean
        get() = prefs.rawGet(KEY_ENABLED)?.toBooleanStrictOrNull() ?: true
        set(value) {
            prefs.rawPut(KEY_ENABLED, value.toString())
        }

    fun list(): List<PairedDevice> = synchronized(lock) { loadMetaLocked() }

    fun getDevice(deviceId: String): PairedDevice? = synchronized(lock) {
        loadMetaLocked().firstOrNull { it.deviceId == deviceId }
    }

    fun sessionKey(deviceId: String): ByteArray? = synchronized(lock) {
        if (loadMetaLocked().none { it.deviceId == deviceId }) return null
        val raw = prefs.rawGet(keyEntryName(deviceId)) ?: return null
        return try {
            val b64 = vault.decrypt(JSONObject(raw))
            CompanionCrypto.base64Decode(b64).takeIf { it.size == CompanionCrypto.KEY_BYTES }
        } catch (t: Throwable) {
            Log.w(TAG, "decrypt sessionKey failed id=$deviceId err=${t.javaClass.simpleName}")
            null
        }
    }

    fun savePaired(deviceId: String, deviceName: String, sessionKey: ByteArray, nowMs: Long = System.currentTimeMillis()) {
        require(deviceId.isNotBlank()) { "deviceId blank" }
        require(sessionKey.size == CompanionCrypto.KEY_BYTES) { "invalid sessionKey size" }
        val enc = vault.encrypt(CompanionCrypto.base64Encode(sessionKey)).toString()
        synchronized(lock) {
            val list = loadMetaLocked().toMutableList()
            val idx = list.indexOfFirst { it.deviceId == deviceId }
            val record = PairedDevice(
                deviceId = deviceId,
                deviceName = deviceName.trim().ifEmpty { "手机遥控" }.take(MAX_NAME_LEN),
                pairedAtMs = if (idx >= 0) list[idx].pairedAtMs else nowMs,
                lastSeenMs = nowMs,
            )
            if (idx >= 0) list[idx] = record else list.add(record)
            prefs.rawPut(keyEntryName(deviceId), enc)
            saveMetaLocked(list)
        }
    }

    fun touch(deviceId: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val list = loadMetaLocked().toMutableList()
            val idx = list.indexOfFirst { it.deviceId == deviceId }
            if (idx < 0) return
            val old = list[idx]
            if (nowMs - old.lastSeenMs < TOUCH_THROTTLE_MS) return
            list[idx] = old.copy(lastSeenMs = nowMs)
            saveMetaLocked(list)
        }
    }

    fun remove(deviceId: String) {
        synchronized(lock) {
            val remaining = loadMetaLocked().filterNot { it.deviceId == deviceId }
            saveMetaLocked(remaining)
            prefs.rawRemove(keyEntryName(deviceId))
        }
    }

    fun clear() {
        synchronized(lock) {
            val existing = loadMetaLocked()
            existing.forEach { prefs.rawRemove(keyEntryName(it.deviceId)) }
            prefs.rawRemove(KEY_PAIRED_LIST)
        }
    }

    private fun loadMetaLocked(): List<PairedDevice> {
        val raw = prefs.rawGet(KEY_PAIRED_LIST) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    if (id.isEmpty()) continue
                    add(
                        PairedDevice(
                            deviceId = id,
                            deviceName = o.optString("name").ifBlank { "手机遥控" },
                            pairedAtMs = o.optLong("pairedAtMs", 0L),
                            lastSeenMs = o.optLong("lastSeenMs", 0L),
                        ),
                    )
                }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }

    private fun saveMetaLocked(list: List<PairedDevice>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(
                JSONObject()
                    .put("id", d.deviceId)
                    .put("name", d.deviceName)
                    .put("pairedAtMs", d.pairedAtMs)
                    .put("lastSeenMs", d.lastSeenMs),
            )
        }
        prefs.rawPut(KEY_PAIRED_LIST, arr.toString())
    }

    private fun keyEntryName(deviceId: String): String =
        KEY_SESSION_PREFIX + CompanionCrypto.sha256Hex(deviceId.toByteArray(Charsets.UTF_8)).take(24)

    companion object {
        private const val TAG = "CompanionStore"
        const val KEY_INSTANCE_ID = "companion_instance_id"
        const val KEY_ENABLED = "companion_enabled"
        const val KEY_PAIRED_LIST = "companion_paired_devices"
        private const val KEY_SESSION_PREFIX = "companion_key_"
        private const val MAX_NAME_LEN = 48
        private const val TOUCH_THROTTLE_MS = 30_000L
    }
}

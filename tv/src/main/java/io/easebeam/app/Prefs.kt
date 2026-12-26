package io.easebeam.app

import android.content.Context
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/**
 * 设备本地配置（SharedPreferences）：设备名、开机自启开关、稳定 UDN。
 *
 * UDN 稳定性方案：SHA-256("easebeam:" + ANDROID_ID) 截前 16 字节，
 * 按 uuidv5 风格（version=5 / variant=IETF，与 UUID.nameUUIDFromBytes 同构）格式化为
 * UUID 字符串，首次计算后持久化；此后每次直接读取持久化值——即使个别 ROM 的
 * ANDROID_ID 读取异常，UDN 也不漂移。重装后 ANDROID_ID 不变 → UDN 不变。
 *
 * 线程模型：SharedPreferences 读写本身线程安全；udn() 无锁，并发首次计算
 * 因派生确定性会产生相同结果（重复 put 同值无害），不做加锁。
 */
class Prefs(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 对外通告的设备名。默认 "逸映-" + UDN 前 4 位；首次读取时落盘固化。 */
    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null)
            ?: (DEFAULT_DEVICE_NAME_PREFIX + udn().take(4)).also { deviceName = it }
        set(value) {
            if (value.isNotBlank()) prefs.edit().putString(KEY_DEVICE_NAME, value).apply()
        }

    /**
     * 开机自启开关（BOOT_COMPLETED → 启动 ReceiverService 的闸门）。
     * 接收端场景"开机即可被发现"是默认期望，故默认开。
     */
    var autoStart: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START, DEFAULT_AUTO_START)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_START, value).apply()
        }

    /**
     * 首启引导已确认标记（Task 9）：主页首启引导卡显示闸门（M3=M3HomeActivity+
     * FirstRunCard，T6 入口平移；原 M1 MainActivity 三步引导卡已退役）。
     * false = 尚未确认（显示引导卡）；用户点"知道了"后置 true 并永久隐藏。
     */
    var firstRunDone: Boolean
        get() = prefs.getBoolean(KEY_FIRST_RUN_DONE, DEFAULT_FIRST_RUN_DONE)
        set(value) {
            prefs.edit().putBoolean(KEY_FIRST_RUN_DONE, value).apply()
        }

    /**
     * 本机 AirPlay `pi`（设备 UUID，D-M10-5 真机修复）：旧实现固定用 UxPlay 上游常量
     * （dnssdint.h AIRPLAY_PI），与同网其他基于 UxPlay 的接收端（实测「当贝投屏」）
     * 撞值——iOS 按 `pi` 识别设备，同值只列一台（真机：仅当贝出现在隔空播放列表）。
     * 首次取值生成 v4 UUID 持久化，此后稳定（iOS 配对/收藏依赖其稳定）。
     */
    @Synchronized
    fun airplayPi(): String {
        prefs.getString(KEY_AIRPLAY_PI, null)?.let { return it }
        val pi = java.util.UUID.randomUUID().toString()
        prefs.edit().putString(KEY_AIRPLAY_PI, pi).apply()
        return pi
    }

    /** 稳定 UDN（不带 "uuid:" 前缀）。 */
    fun udn(): String {
        prefs.getString(KEY_UDN, null)?.let { return it }
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull() ?: ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("easebeam:" + androidId).toByteArray(Charsets.UTF_8))
            .copyOf(16)
        digest[6] = ((digest[6].toInt() and 0x0F) or 0x50).toByte() // version 5
        digest[8] = ((digest[8].toInt() and 0x3F) or 0x80).toByte() // variant IETF
        val buf = ByteBuffer.wrap(digest)
        val udn = UUID(buf.long, buf.long).toString()
        prefs.edit().putString(KEY_UDN, udn).apply()
        return udn
    }

    // ------ M6 AirPlay 身份持久化（主 spec §3.1 M10 / plan C-2 骨架 + T-D2 真实化） ------
    // 与 deviceid/Ed25519 公钥同批持久化，重启不变（客户端按 MAC 记住设备）。
    // airplay_mac=NetworkInterface 可用 MAC 或兜底随机 MAC（小写冒号分隔，AirPlayIdentity 写入）；
    // airplay_pk=Ed25519 真公钥 64 hex（T-D2 起真实派生；权威源=C 引擎 filesDir PEM 身份，
    // AirPlayIdentity 以 C 为准同步写库，旧 T-C2 占位值被覆盖自愈）。
    // **私钥永不落 Prefs**（plan T-D2 红线）：私钥只在 C 引擎侧（PEM 文件 C 读写+会话期
    // C 内存驻留），Kotlin 仅持路径、只见公钥。

    /** AirPlay 兜底/解析 MAC（小写冒号分隔；null=尚未派生）。 */
    var airplayMac: String?
        get() = prefs.getString(KEY_AIRPLAY_MAC, null)
        set(value) {
            if (value == null) prefs.edit().remove(KEY_AIRPLAY_MAC).apply()
            else prefs.edit().putString(KEY_AIRPLAY_MAC, value).apply()
        }

    /** AirPlay Ed25519 公钥 hex（64 小写 hex，T-D2 真实派生；null=尚未派生）。 */
    var airplayPublicKeyHex: String?
        get() = prefs.getString(KEY_AIRPLAY_PK, null)
        set(value) {
            if (value == null) prefs.edit().remove(KEY_AIRPLAY_PK).apply()
            else prefs.edit().putString(KEY_AIRPLAY_PK, value).apply()
        }

    // ------ 直播模式 D3 抑制键（spec §6；独立于 liveSources JSON） ------

    /**
     * DLNA 抢占翻转 VOD 时的 launchId 抑制标记（D3：同 launch 恢复命中即按 VOD，
     * 新 `EXTRA_LIVE_LAUNCH_ID` 入口清除；默认 null）。
     */
    var liveModeSuppressedLaunchId: String?
        get() = prefs.getString(KEY_LIVE_MODE_SUPPRESSED_LAUNCH_ID, null)
        set(value) {
            if (value == null) prefs.edit().remove(KEY_LIVE_MODE_SUPPRESSED_LAUNCH_ID).apply()
            else prefs.edit().putString(KEY_LIVE_MODE_SUPPRESSED_LAUNCH_ID, value).apply()
        }

    // ------ M2 W2 ServerStore 原始字符串通道（internal：仅 app 模块内 ServerStore 使用） ------
    // 键空间：lan_servers（配置数组 JSON）/ cred_<id>（CredVault 加密条目 JSON，D-M2-7）。
    // 本类不理解内容，只做无解析读写——明文口令永不经此通道（值恒为密文或配置 JSON）。

    internal fun rawGet(key: String): String? = prefs.getString(key, null)

    internal fun rawPut(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    internal fun rawRemove(key: String) {
        prefs.edit().remove(key).apply()
    }

    // ------ M11 外置解码包 TOFU 签名固定（B-04；用户可随时重置/更换以保留 LGPL 可替换性） ------

    /** 已获用户明确信任的 `io.easebeam.codec` 签名证书 SHA-256（小写 64 位 hex；null=尚未信任）。 */
    var codecPackTrustedSha256: String?
        get() = prefs.getString(KEY_CODEC_PACK_TRUSTED_SHA256, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val normalized = value?.trim()?.lowercase()?.replace(":", "")?.takeIf { it.isNotEmpty() }
            if (normalized == null) prefs.edit().remove(KEY_CODEC_PACK_TRUSTED_SHA256).apply()
            else prefs.edit().putString(KEY_CODEC_PACK_TRUSTED_SHA256, normalized).apply()
        }

    // ------ M12 浏览排序与 SMB 已知分享（Task 2；Task 5/6/7 消费） ------

    /** 浏览排序模式原始字符串（键 `browse_sort_mode`；不校验枚举，默认 "NAME_ASC"）。 */
    var browseSortMode: String
        get() = prefs.getString(KEY_BROWSE_SORT_MODE, null) ?: DEFAULT_BROWSE_SORT_MODE
        set(value) {
            prefs.edit().putString(KEY_BROWSE_SORT_MODE, value).apply()
        }

    // ------ 字幕样式偏好（ux 修复包 T5，spec §3.5.B-C） ------

    /** 字幕字号（sp）：默认 20，读写均钳制在 [14, 40]，调整步进 2。 */
    var subtitleTextSp: Int
        get() = prefs.getInt(KEY_SUBTITLE_TEXT_SP, DEFAULT_SUBTITLE_TEXT_SP)
            .coerceIn(MIN_SUBTITLE_TEXT_SP, MAX_SUBTITLE_TEXT_SP)
        set(value) {
            val clamped = value.coerceIn(MIN_SUBTITLE_TEXT_SP, MAX_SUBTITLE_TEXT_SP)
            prefs.edit().putInt(KEY_SUBTITLE_TEXT_SP, clamped).apply()
        }

    /** 字幕颜色预设下标：`0=白 #FFFFFF`、`1=黄 #FFD60A`、`2=青 #4DD9E8`（越界回落 0）。 */
    var subtitleColorIndex: Int
        get() = prefs.getInt(KEY_SUBTITLE_COLOR, DEFAULT_SUBTITLE_COLOR_INDEX)
            .let { if (it in 0..2) it else DEFAULT_SUBTITLE_COLOR_INDEX }
        set(value) {
            val normalized = if (value in 0..2) value else DEFAULT_SUBTITLE_COLOR_INDEX
            prefs.edit().putInt(KEY_SUBTITLE_COLOR, normalized).apply()
        }

    /** 某主机（[smbHostKey] 归一化键）已确认过的 SMB 分享名列表（JSON 数组，损坏→空）。 */
    fun smbKnownShares(hostKey: String): List<String> {
        val raw = prefs.getString(KEY_SMB_SHARES_PREFIX + hostKey, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.opt(i)
                    if (v is String && v.isNotBlank()) add(v)
                }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }

    /** 记住一个 SMB 分享：trim 后忽略空白，去重保序写入 `smb_shares_<hostKey>`。 */
    fun rememberSmbShare(hostKey: String, share: String) {
        val s = share.trim()
        if (s.isEmpty()) return
        val current = smbKnownShares(hostKey)
        if (s in current) return
        val arr = JSONArray()
        (current + s).forEach { arr.put(it) }
        prefs.edit().putString(KEY_SMB_SHARES_PREFIX + hostKey, arr.toString()).apply()
    }

    companion object {
        /** SMB 主机键归一化：host trim+lowercase；端口非法（0/越界）回退 445。 */
        fun smbHostKey(host: String, port: Int): String =
            "${host.trim().lowercase()}:${if (port in 1..65535) port else 445}"

        private const val FILE = "easebeam"
        const val KEY_UDN = "udn"
        const val KEY_AIRPLAY_PI = "airplay_pi"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_FIRST_RUN_DONE = "first_run_done"
        const val KEY_AIRPLAY_MAC = "airplay_mac"
        const val KEY_AIRPLAY_PK = "airplay_pk"
        const val KEY_LIVE_MODE_SUPPRESSED_LAUNCH_ID = "liveModeSuppressedLaunchId"
        const val KEY_CODEC_PACK_TRUSTED_SHA256 = "codec_pack_trusted_sha256"
        const val DEFAULT_DEVICE_NAME_PREFIX = "逸映-"
        const val DEFAULT_AUTO_START = true
        const val DEFAULT_FIRST_RUN_DONE = false
        const val KEY_BROWSE_SORT_MODE = "browse_sort_mode"
        const val DEFAULT_BROWSE_SORT_MODE = "NAME_ASC"
        const val KEY_SMB_SHARES_PREFIX = "smb_shares_"
        const val KEY_SUBTITLE_TEXT_SP = "subtitle_text_sp"
        const val DEFAULT_SUBTITLE_TEXT_SP = 20
        const val MIN_SUBTITLE_TEXT_SP = 14
        const val MAX_SUBTITLE_TEXT_SP = 40
        const val STEP_SUBTITLE_TEXT_SP = 2
        const val KEY_SUBTITLE_COLOR = "subtitle_color"
        const val DEFAULT_SUBTITLE_COLOR_INDEX = 0
    }
}

package io.easebeam.airplay.network

import android.util.Log
import io.easebeam.app.Prefs
import java.net.NetworkInterface
import java.security.SecureRandom

/**
 * AirPlay 设备身份（MAC 来源 M10 + Ed25519 公钥持久化，主 spec §3.1 MAC 段 /
 * plan C-2 步骤 1 骨架 + T-D2 步骤 4 真实化）。
 *
 * MAC 策略（M10 逐字）：
 * 1. `NetworkInterface` 遍历读 wlan/eth 真实 MAC（[MacSource]，Android 面=[androidMacSource]）；
 *    无 location 权限下 Android 6+ 读 Wi-Fi MAC 恒返 `02:00:00:00:00:00`——由 [isUsableMac]
 *    排除（本地段位），不申请 location 权限（plan 红线）。
 * 2. 无可用真实 MAC → Prefs 持久化随机 MAC 兜底（[randomMacBytes] `SecureRandom` 6 字节，
 *    落盘前 [isUsableMac] 校验——清多播位+本地段位保证通过）。
 * 3. 与 deviceid/公钥同批持久化（Prefs `airplay_mac`/`airplay_pk` 键），重启不变——
 *    可用真实 MAC 也落库（存证语义；解析恒优先真实 MAC，库值兜底，取舍披露）。
 *
 * isUsableMac 校验（spec M10「排除多播/本地段」）：非 null/6 字节/非全零/首字节多播位
 * （bit0）=0 且本地段位（bit1，02:xx 掩码）=0。
 *
 * 公钥（T-D2 补实，替换 T-C2 32B 随机占位）：权威源=C 引擎 Ed25519 PEM 身份
 * （[KEYSTORE_FILENAME]，app filesDir；OpenSSL EVP 经 vendored pairing 编排，私钥不出
 * C 边界），Prefs 仅持久化公钥 hex——见 [resolvePublicKeyHex]。
 *
 * JVM 可测面=纯函数+接口注入（[MacSource]/[IdentityStore]/[Ed25519KeyProvider]，plan
 * 自测口径）；Android 面（[androidMacSource]/[androidKeyProvider]）按 plan adb 冒烟
 * （G1 合规）。
 */
object AirPlayIdentity {

    private const val TAG = "airplay-identity"

    /** 真实 MAC 读取源（JVM 测试注入；Android 面=[androidMacSource]）。fun interface=SAM 语法注入。 */
    fun interface MacSource {
        fun hardwareAddresses(): List<ByteArray>
    }

    /** 持久化存储口（JVM 测试注入；Android 面=[prefsStore] 背书 Prefs）。 */
    interface IdentityStore {
        var airplayMac: String?
        var airplayPublicKeyHex: String?
    }

    /** Prefs 背书存储（M10「Prefs 新键：随机 MAC/公钥派生物」，plan C-2 Files）。 */
    fun prefsStore(prefs: Prefs): IdentityStore = object : IdentityStore {
        override var airplayMac: String?
            get() = prefs.airplayMac
            set(value) { prefs.airplayMac = value }
        override var airplayPublicKeyHex: String?
            get() = prefs.airplayPublicKeyHex
            set(value) { prefs.airplayPublicKeyHex = value }
    }

    /**
     * MAC 可用性校验（spec M10）：null/非 6 字节/全零/多播位（首字节 bit0）/本地段位
     * （首字节 bit1——含 Android 6+ 无权限掩码 `02:00:00:00:00:00`）均拒。
     */
    fun isUsableMac(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size != MAC_LEN) return false
        if (bytes.all { it.toInt() == 0 }) return false
        val b0 = bytes[0].toInt() and 0xFF
        if (b0 and 0x01 != 0) return false // 多播位
        if (b0 and 0x02 != 0) return false // 本地段位（02:xx 掩码同拒）
        return true
    }

    /** 兜底随机 MAC（`SecureRandom` 6 字节；首字节清多播位+本地段位——落盘前过 [isUsableMac]）。 */
    fun randomMacBytes(random: SecureRandom = SecureRandom()): ByteArray {
        val bytes = ByteArray(MAC_LEN)
        random.nextBytes(bytes)
        bytes[0] = (bytes[0].toInt() and 0xFC).toByte()
        return bytes
    }

    /**
     * 兜底随机 MAC 生成+落盘前复验（T-E1 顺手补，C-2 ①席挂账：随机兜底 MAC 未按 KDoc
     * 复验 isUsableMac 的 2⁻⁴⁸ 边角）：[randomMacBytes] 生成后 [isUsableMac] 复验，
     * 不合格重生成（上界 8 次——掩码清位后合格概率 ~1，上界仅为防御环）。
     */
    private fun generateUsableRandomMac(random: SecureRandom): String {
        var candidate = randomMacBytes(random)
        repeat(8) {
            if (isUsableMac(candidate)) return formatMac(candidate)
            candidate = randomMacBytes(random)
        }
        return formatMac(candidate) // 掩码清位后不可达——防御环上界兜底
    }

    /** 小写冒号分隔（deviceid 键/TXT 同源形态，[io.easebeam.airplay.discovery.AirPlayTxtRecords.deviceId] 消费）。 */
    fun formatMac(bytes: ByteArray): String =
        bytes.joinToString(":") { "%02x".format(it) }

    /** 解析任意分隔形态 MAC 字符串为字节（非法/长度不符返回 null）。 */
    fun parseMac(text: String?): ByteArray? {
        if (text == null) return null
        val hex = text.replace(":", "").replace("-", "").replace(" ", "")
        if (hex.length != MAC_LEN * 2) return null
        return try {
            hex.chunked(2).map { Integer.parseInt(it, 16).toByte() }.toByteArray()
        } catch (_: NumberFormatException) {
            null
        }
    }

    /**
     * MAC 解析主入口（M10 三段序）：真实可用 MAC（命中即落库存证）→ Prefs 兜底值
     * （仍过 [isUsableMac]）→ 生成随机兜底并持久化。返回小写冒号分隔 MAC。
     */
    fun resolveMac(
        source: MacSource,
        store: IdentityStore,
        random: SecureRandom = SecureRandom(),
    ): String {
        val real = source.hardwareAddresses().firstOrNull { isUsableMac(it) }
        if (real != null) {
            val mac = formatMac(real)
            if (store.airplayMac != mac) {
                store.airplayMac = mac
                Log.i(TAG, "mac resolved from NetworkInterface -> $mac (persisted)")
            }
            return mac
        }
        store.airplayMac?.let { persisted ->
            val bytes = parseMac(persisted)
            if (bytes != null && isUsableMac(bytes)) {
                Log.i(TAG, "mac fallback from prefs -> $persisted")
                return persisted
            }
        }
        val fresh = generateUsableRandomMac(random)
        store.airplayMac = fresh
        Log.i(TAG, "mac generated fallback -> $fresh (persisted)")
        return fresh
    }

    /**
     * C 引擎 Ed25519 公钥来源（JVM 单测注入；Android 面=[androidKeyProvider] 走 JNI）。
     * 语义：加载/创建 [keyfilePath] PEM 长期身份并返回 32B 原始公钥（失败 null）。
     */
    fun interface Ed25519KeyProvider {
        fun ensurePublicKey(keyfilePath: String): ByteArray?
    }

    /** Android 面真实来源：[io.easebeam.airplay.JniAirPlayEngine.ensureEd25519Identity]
     *  （OpenSSL EVP 经 vendored pairing 编排，pair_verify_glue.c）。 */
    fun androidKeyProvider(): Ed25519KeyProvider =
        Ed25519KeyProvider { path -> io.easebeam.airplay.JniAirPlayEngine.ensureEd25519Identity(path) }

    /**
     * Ed25519 公钥解析（T-D2 补实，替换 T-C2 32B 随机占位；plan T-D2 步骤 4）。
     *
     * 权威源=C 引擎 PEM 身份（[KEYSTORE_FILENAME]，app filesDir，C 引擎私有读写）——
     * 每次向 C ensure 取 32B 公钥（与 raop_init2 签名钥同文件同钥，pair-verify M2/M4
     * 签名可与 mDNS TXT pk 对得上）；Prefs **仅持久化公钥 hex**（64 小写 hex）。
     *
     * 私钥口径（plan T-D2 红线严格执行）：私钥不落 Prefs、不进 Kotlin 堆——只在 C 内存
     * 会话期驻留（engine start 装配期即用即装，PEM 为 C 引擎在 app 沙箱内的身份存储，
     * Kotlin 永不读其内容）。
     *
     * 自愈语义：库值漂移/旧占位值被 C 权威值直接覆盖（一次性迁移 T-C2 占位）；
     * C 不可用（JNI 异常/失败）时读库值兜底（仍须 64 hex），双失败返回空串并记 error。
     */
    fun resolvePublicKeyHex(store: IdentityStore, keyfilePath: String, provider: Ed25519KeyProvider): String {
        val fromC = runCatching { provider.ensurePublicKey(keyfilePath) }.getOrNull()
        if (fromC != null && fromC.size == PK_LEN) {
            val hex = fromC.joinToString("") { "%02x".format(it) }
            if (store.airplayPublicKeyHex != hex) {
                store.airplayPublicKeyHex = hex
                Log.i(TAG, "public key synced from C engine identity -> $hex")
            }
            return hex
        }
        store.airplayPublicKeyHex?.let { persisted ->
            if (persisted.length == PK_HEX_LEN) {
                Log.w(TAG, "C identity unavailable (rc=$fromC) — fallback to persisted pk")
                return persisted
            }
        }
        Log.e(TAG, "Ed25519 identity unavailable (C ensure failed + no persisted pk)")
        return ""
    }

    /**
     * Android 面真实 MAC 源（M10）：`NetworkInterface` 遍历——UP+非环回+非虚拟接口的
     * hardwareAddress；权限掩码/读失败面交 [isUsableMac]/runCatching 兜底（禁 location 权限）。
     */
    fun androidMacSource(): MacSource = object : MacSource {
        override fun hardwareAddresses(): List<ByteArray> = runCatching {
            val nis = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            java.util.Collections.list(nis)
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .mapNotNull { it.hardwareAddress }
        }.getOrDefault(emptyList())
    }

    private const val MAC_LEN = 6
    private const val PK_LEN = 32
    private const val PK_HEX_LEN = 64

    /** C 引擎 Ed25519 身份 PEM 文件名（app filesDir 下；C 侧读写，Kotlin 仅持路径）。 */
    const val KEYSTORE_FILENAME = "airplay-ed25519.pem"
}

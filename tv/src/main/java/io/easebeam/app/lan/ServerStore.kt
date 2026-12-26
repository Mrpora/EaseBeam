package io.easebeam.app.lan

import android.util.Log
import io.easebeam.app.Prefs
import io.easebeam.domain.lan.LanPaths
import io.easebeam.domain.lan.LanServerConfig
import io.easebeam.domain.lan.LanServerConfigCodec
import org.json.JSONObject

/**
 * LAN 服务器配置持久化 + 凭据存取壳（spec §3.1 app 层落位）。
 *
 * **存储结构（D-M2-7 裁决）**：
 * - 配置：prefs 键 `lan_servers` = `LanServerConfigCodec.toJson` 数组——模型 JSON
 *   **永不含凭据**（[LanServerConfig] 无凭据字段，凭据按 serverId 键控独立条目）；
 * - 凭据：prefs 键 `cred_<id>` = [CredVault] 加密条目 JSON `{ciphertextB64, ivB64,
 *   algoVer}`——**明文口令任何时刻不入 prefs、不入日志**（spec §5 零遥测：本类日志
 *   仅含 serverId 与异常类名，凭据明文/密文/用户名一律不出现在日志）；
 *   明文 payload 以 `{"u":..,"p":..}` JSON 形态进 [CredVault]（org.json 转义消除
 *   分隔符歧义，用户名/口令含任意字符均可往返）。
 *
 * **错误策略**：
 * - `all()` 脏数据（prefs JSON 损坏/协议名非法）沿 strict 口径上抛
 *   [IllegalArgumentException]（[LanServerConfigCodec] 语义）——**调用方（T10 UI 层）
 *   负责捕获处理**，本类不静默清库（防一次坏数据抹掉用户全部配置）；
 * - `upsert` rootPath 非空时先 [LanPaths.isSafeRelative] 校验（W1 顺带 L119：绝对
 *   路径/含 `..` 段拒绝），非法抛 IllegalArgumentException（中文消息「rootPath 必须是
 *   相对路径」）——rootPath 是拼接进 SMB/DAV 请求路径的配置可信值，入口钳制防穿越；
 * - `credentials` 解密失败（Keystore 被清/ANDROID_ID 漂移/条目损坏）按「凭据不可用」
 *   返回 null 并 Log.w（仅异常类名）——guest/anonymous 兜底路径仍可用，不抛不炸。
 *
 * 线程模型：`all/upsert/delete/resolve` 共享 [lock] 串行（读改写一致性）；凭据两方法
 * 单键原子读写（SharedPreferences 单条 put/remove 原子），无锁。已知窗口：[delete] 的
 * 凭据 rawRemove 在配置锁外执行——与同 id 并发 [setCredentials] 理论上可交错出孤儿凭据
 * 条目（无害残留，resolve 已查不到宿主）。T10 接线纪律（①席 M-1）：UI 单线程串行调用
 * delete/setCredentials 即天然闭合；若届时出现多线程调用面，将 rawRemove 移入共享锁。
 * apply() 异步落盘——进程被杀丢失最近一次写属 SharedPreferences 常规语义，不额外同步提交。
 *
 * 凭据键生命周期：[delete] 连带删 `cred_<id>`（孤儿凭据条目零残留）；
 * [setCredentials] 空 user 且空 pass = 清除条目（UI「匿名访问」开关的持久化形态）。
 */
class ServerStore(private val prefs: Prefs, private val vault: CredVault) {

    private val lock = Any()

    /** 全量配置（prefs `lan_servers` → codec 反序列化；空/未写入 = 空列表）。 */
    fun all(): List<LanServerConfig> = synchronized(lock) {
        LanServerConfigCodec.fromJson(prefs.rawGet(KEY_SERVERS) ?: "")
    }

    /**
     * 新增或更新（按 id 去重保序：更新原地替换、新增尾部追加——UI 列表顺序稳定）。
     * rootPath 非空时先 [LanPaths.isSafeRelative] 校验（W1 顺带 L119），非法抛
     * IllegalArgumentException("rootPath 必须是相对路径")。
     */
    fun upsert(cfg: LanServerConfig) {
        if (cfg.rootPath.isNotEmpty() && !LanPaths.isSafeRelative(cfg.rootPath)) {
            throw IllegalArgumentException("rootPath 必须是相对路径")
        }
        synchronized(lock) {
            val list = all().toMutableList()
            val idx = list.indexOfFirst { it.id == cfg.id }
            if (idx >= 0) list[idx] = cfg else list.add(cfg)
            prefs.rawPut(KEY_SERVERS, LanServerConfigCodec.toJson(list))
        }
    }

    /** 按 id 删除配置，**连带删凭据条目**（cred_<id> 孤儿零残留）。不存在则 no-op。 */
    fun delete(id: String) {
        synchronized(lock) {
            val remaining = all().filterNot { it.id == id }
            prefs.rawPut(KEY_SERVERS, LanServerConfigCodec.toJson(remaining))
        }
        prefs.rawRemove(credKey(id))
    }

    /** 按 id 查找（线性扫；配置量个位数~十位数，无索引必要）。 */
    fun resolve(id: String): LanServerConfig? = synchronized(lock) {
        all().firstOrNull { it.id == id }
    }

    /**
     * 写入凭据（整条覆盖式）：经 [CredVault.encrypt] 落 `cred_<id>`。
     * 空 user 且空 pass = 清除条目（匿名语义）；仅空其一按有值方照常存储
     * （如仅用户名的 SMB guest 变体）。
     */
    fun setCredentials(id: String, user: String, pass: String) {
        if (user.isEmpty() && pass.isEmpty()) {
            prefs.rawRemove(credKey(id))
            return
        }
        val payload = JSONObject().put("u", user).put("p", pass).toString()
        prefs.rawPut(credKey(id), vault.encrypt(payload).toString())
    }

    /**
     * 取凭据（(user, pass)；无条目/解密失败 = null——调用方走 guest/anonymous 兜底）。
     * **零遥测**：任何日志不含明文/密文/用户名（仅 serverId 与异常类名）。
     */
    fun credentials(id: String): Pair<String, String>? {
        val raw = prefs.rawGet(credKey(id)) ?: return null
        if (raw.isBlank()) return null
        return try {
            val payload = vault.decrypt(JSONObject(raw))
            val o = JSONObject(payload)
            Pair(o.getString("u"), o.getString("p"))
        } catch (e: Exception) {
            // 密钥失效（Keystore 清除/ANDROID_ID 漂移）或条目损坏：降级为无凭据，
            // 不炸不抛（AEAD 完整性失败意味着密文不可信，重录凭据即恢复）
            Log.w(TAG, "凭据条目解密失败，按无凭据处理: id=$id cause=${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * 凭据条目存在性检查（M9 T1 主页 tab 富卡 chips 数据面）：只看 `cred_<id>` 键是否
     * 有非空条目，**不解密**（存在≠可解——解密失败仍由 [credentials] 按 null 兜底）。
     * O(1) prefs 读，供 UI 批量刷凭据徽标时不触发 Keystore。
     */
    fun hasCredentials(id: String): Boolean = prefs.rawGet(credKey(id))?.isNotBlank() == true

    private fun credKey(id: String): String = "$KEY_CRED_PREFIX$id"

    private companion object {
        const val TAG = "ServerStore"

        /** prefs 配置数组键（spec §3.1）。 */
        const val KEY_SERVERS = "lan_servers"

        /** prefs 凭据条目键前缀（D-M2-7：cred_<id>）。 */
        const val KEY_CRED_PREFIX = "cred_"
    }
}

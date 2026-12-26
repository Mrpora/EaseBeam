package io.easebeam.app.lan

import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import io.easebeam.domain.lan.LanServerConfig

/**
 * SMB 凭据两条路径封装（验证顺序）：
 * 有显式凭据 → guest（空密码）→ anonymous 依次尝试，首个成功者返回 Session；
 * [LanServerConfig.anonymous]=true 时仅走 anonymous（不尝试 guest）。
 *
 * 凭据来源钩子 [credentials]：W2 已落地（T8，LanDebugStore.credentialsFor 接线——经
 * LanRuntime.resolve 命中后按 serverId 从 ServerStore 加密 prefs 取 (username, password)
 * 注入；提供方返回 null 时无凭据路径），路径序为 账号 → guest → anonymous。
 *
 * 零遥测：日志/异常只报"第几条路径失败"，绝不打印用户名口令。
 */
class SmbAuth(
    private val credentials: (LanServerConfig) -> Pair<String, String>? = { null },
) {

    /** 按配置产出依次尝试的认证上下文（顺序即优先级）。 */
    fun contexts(cfg: LanServerConfig): List<AuthenticationContext> {
        val list = ArrayList<AuthenticationContext>(3)
        credentials(cfg)?.let { (user, pass) ->
            list.add(AuthenticationContext(user, pass.toCharArray(), ""))
        }
        if (cfg.anonymous) {
            return listOf(AuthenticationContext.anonymous())
        }
        list.add(AuthenticationContext.guest())
        list.add(AuthenticationContext.anonymous())
        return list
    }

    /**
     * 依次尝试认证，返回首个成功 Session；全败抛最后一条路径的异常
     * （调用方经 [LanErrors] 映射为人话；全部尝试已在本方法内穷尽）。
     */
    fun authenticate(connection: Connection, cfg: LanServerConfig) : com.hierynomus.smbj.session.Session {
        var last: Exception? = null
        val paths = contexts(cfg)
        for ((i, ctx) in paths.withIndex()) {
            try {
                return connection.authenticate(ctx)
            } catch (e: Exception) {
                // 不打印 ctx（含凭据）：只报路径序号与异常类名
                android.util.Log.d(
                    LOG_TAG,
                    "auth path ${i + 1}/${paths.size} failed on ${cfg.host}: ${e.javaClass.simpleName}",
                )
                last = e
            }
        }
        throw last ?: IllegalStateException("无可用凭据路径（cfg=${cfg.id}）")
    }

    private companion object {
        const val LOG_TAG = "SmbAuth"
    }
}

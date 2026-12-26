package io.easebeam.domain.lan

import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * W2 移交 W-14：字幕下载第二消费方触发抽层（M2-W4 Task 1）。
 *
 * HTTP 认证 401 挑战应答器（spec §5「WebDAV 认证=自实现 Digest-MD5」/设计 §3.1
 * DigestAuth 落位；M2-W2 Task 6）：OkHttp [Authenticator] 钩子——仅在服务器 401 之后
 * 被调用，计算 `Authorization` 头并重发请求。计算本体在 domain [DigestAuthCore]
 * （RFC 2617 附录向量单测覆盖），本类职责=挑战解析（quoted-string 去引号——T5 责任
 * 边界披露：核心按裸 token 精确匹配）+ 重试纪律 + 兜底策略。
 *
 * 行为要点：
 * - **多挑战头取首个 Digest**：兼容单头多挑战（`Basic realm="..", Digest realm=".."`）
 *   与多值头（`response.headers("WWW-Authenticate")` 逐个扫描）；"Digest" 词边界判定
 *   跳过 quoted-string 内部的同名字样（`realm="My Digest Server"` 不误判）；NTLM/
 *   Negotiate-only 等无 Digest 挑战的服务器走 Basic 兜底（被拒即 401 终态）；
 * - **quoted-string 去引号**：realm/nonce/qop/opaque 一律按 RFC 2617 语法解引（含 `\`
 *   转义还原、引号内逗号）后才传 [DigestCore][DigestAuthCore]；
 * - **qop**：挑战声明含 `auth` token → 取 `auth` 传核心；仅 `auth-int`（完整性保护需
 *   请求体摘要，流式播放不适用）→ 构造 UNSUPPORTED 类别 [LanIoException]（经
 *   [lastError] 在 401 时由 WebDavBrowser 透传）；
 * - **Basic 兜底**：无 Digest 挑战（含裸 401 无挑战头的坏实现）→
 *   `Authorization: Basic base64(user:pass)`。**仅在 401 后使用，绝不预发**
 *   （Authenticator 语义天然保证）；编码取 UTF-8——RFC 7617 对 user-pass 编码**未定**
 *   （仅要求 US-ASCII 兼容），此处系按 `; charset=UTF-8` 信号值的现代服务端主流
 *   惯例选择（中文密码场景；非 OkHttp Credentials.basic 默认 ISO-8859-1）；
 * - **401 循环防护**：`priorResponse` 链（含本次 401 对应的请求）上已有 Authorization
 *   头 → 返回 null 放弃（OkHttp 对认证后仍 401 会再次回调 authenticator，上限 20 次
 *   follow-up——本防护在第二次即止，比 `priorResponse?.priorResponse != null` 惯例
 *   更强：显式检测已发送的凭据而非仅链深）；
 * - **SHA-256 / 非 MD5 挑战**（RFC 7616）：`MD5`/`MD5-sess` 以外的算法直接拒绝（抛
 *   UNSUPPORTED 类别 [LanIoException]，由 [authenticate] 捕获记入 [lastError] 并返回 null，
 *   不发 MD5 重试请求）；`MD5-sess` 仍按 MD5 计算并记录可诊断 [lastError]（服务器将以
 *   401 可见拒绝）；401 时 WebDavBrowser 优先取 [lastError] 包装，比「用户名或密码错误」可诊断；
 *   Task 10 UI 可据此提示用户；
 * - **nc**：[AtomicInteger] 线程安全自增（起点 1）；因循环防护每挑战仅试一次，跨
 *   nonce 单调递增无合规影响（nc 仅防重放，服务器不跨 nonce 校验）；
 * - **cnonce**：每挑战 UUID 派生 hex（32 字符）。
 *
 * 异常策略（安全包裹决策）：OkHttp 会把 authenticator 抛出的异常**原样传播**给调用方
 * （RetryAndFollowUpInterceptor 不捕获）——本类 authenticate **从不抛出**：解析/构造
 * 失败（含 auth-int/畸形挑战 IAE）一律捕获存入 [lastError] 并返回 null（放弃重试），
 * 请求以 401 终态返回；WebDavBrowser 在 401 分支读取 [lastError] 包装为人话
 * （LanIoException 原样透传，其余→SERVER_ERROR，null→AUTH_FAILED）。零遥测：异常
 * 与日志均不含凭据。
 */
class DigestAuth(
    private val user: String,
    private val pass: String,
    allowedOrigin: String? = null,
) : Authenticator {

    /** 期望的认证源（scheme, host, effectivePort）；null=未显式指定（仍检查 priorResponse 链）。 */
    private val expectedOrigin: Origin? = allowedOrigin?.let { parseOrigin(it.toHttpUrlOrNull()) }
    private val hasExplicitOrigin: Boolean = allowedOrigin != null

    /** 最近一次 authenticate 内部失败（null=无解析/构造失败——纯凭据错误也为 null）。 */
    @Volatile
    var lastError: Throwable? = null
        private set

    private val ncCounter = AtomicInteger(0)

    override fun authenticate(route: Route?, response: Response): Request? {
        if (alreadyTried(response)) return null
        if (!isSafeAuthTarget(response)) {
            lastError = LanIoException(
                "认证目标跨源或发生协议降级，已拒绝发送凭据",
                LanErrorCategory.AUTH_FAILED,
            )
            return null
        }
        return try {
            buildAuthenticated(response)
        } catch (e: Exception) {
            // 安全包裹（类 KDoc 异常策略）：从不向 OkHttp 抛出——存 lastError 供 401 时包装
            lastError = e
            null
        }
    }

    /** 校验认证目标与初始源同源（scheme/host/effectivePort）且未发生 https→http 降级。 */
    private fun isSafeAuthTarget(response: Response): Boolean {
        val current = parseOrigin(response.request.url) ?: return false
        if (hasExplicitOrigin) {
            val expected = expectedOrigin ?: return false
            if (current != expected) return false
        }
        var prior = response.priorResponse
        while (prior != null) {
            val priorOrigin = parseOrigin(prior.request.url) ?: return false
            // 跨源重定向或 https→http 降级均拒绝回传 Digest/Basic 凭据
            if (priorOrigin.scheme == "https" && current.scheme == "http") return false
            if (priorOrigin.host != current.host || priorOrigin.port != current.port) return false
            prior = prior.priorResponse
        }
        return true
    }

    /** 解析挑战并产出带 Authorization 的重发请求；无 Digest 挑战 → Basic 兜底。 */
    private fun buildAuthenticated(response: Response): Request {
        val challenge = response.headers("WWW-Authenticate")
            .firstNotNullOfOrNull(::extractDigestChallenge)
        if (challenge == null) {
            return response.request.newBuilder()
                .header("Authorization", Credentials.basic(user, pass, Charsets.UTF_8))
                .build()
        }
        val algorithm = challenge["algorithm"]?.trim()
        if (!algorithm.isNullOrEmpty() &&
            !algorithm.equals("MD5", ignoreCase = true) &&
            !algorithm.equals("MD5-sess", ignoreCase = true)
        ) {
            throw LanIoException(
                "服务器要求不支持的摘要算法（$algorithm，当前仅支持 MD5）",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        if (algorithm != null && algorithm.equals("MD5-sess", ignoreCase = true)) {
            // MD5-sess HA1 需会话参，核心仅算 MD5：记录可诊断原因
            lastError = LanIoException(
                "服务器要求不支持的摘要算法（$algorithm，当前仅支持 MD5）",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        val qopRaw = challenge["qop"]
        val qop: String? = when {
            qopRaw == null -> null // RFC 2069 旧式（qop/nc/cnonce 三段整体省略）
            qopRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.contains("auth") -> "auth"
            else -> throw LanIoException(
                "WebDAV 服务器要求的 qop=$qopRaw 不支持（仅支持 auth，auth-int 需请求体摘要，流式播放不适用）",
                LanErrorCategory.UNSUPPORTED,
            )
        }
        val header = DigestAuthCore.header(
            username = user,
            password = pass,
            method = response.request.method,
            uri = response.request.url.encodedPath,
            realm = requireChallengeParam(challenge, "realm"),
            nonce = requireChallengeParam(challenge, "nonce"),
            qop = qop,
            nc = ncCounter.incrementAndGet(),
            cnonce = UUID.randomUUID().toString().replace("-", ""),
            opaque = challenge["opaque"],
        )
        return response.request.newBuilder().header("Authorization", header).build()
    }

    /** 强制参数（RFC 2617 Digest 挑战的 realm/nonce 必备）；缺失按畸形挑战失败。 */
    private fun requireChallengeParam(challenge: Map<String, String>, name: String): String =
        challenge[name]?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Digest 挑战缺 $name（畸形挑战，无法计算 Authorization）")

    /** priorResponse 链（含本次响应的请求）上已有 Authorization → 已认证过仍 401，放弃。 */
    private fun alreadyTried(response: Response): Boolean {
        if (response.request.header("Authorization") != null) return true
        var prior = response.priorResponse
        while (prior != null) {
            if (prior.request.header("Authorization") != null) return true
            prior = prior.priorResponse
        }
        return false
    }

    /** 单个 WWW-Authenticate 值 → Digest 挑战参数表（键小写、值去引号）；无 Digest → null。 */
    private fun extractDigestChallenge(headerValue: String): Map<String, String>? {
        val idx = digestSchemeIndex(headerValue) ?: return null
        var start = idx + SCHEME_DIGEST.length
        while (start < headerValue.length && !headerValue[start].isWhitespace()) start++ // 跳过 scheme token
        return parseChallengeParams(headerValue.substring(start))
    }

    /** 找首个 quoted-string 之外的独立 "Digest" scheme token（大小写无关）；无 → null。 */
    private fun digestSchemeIndex(value: String): Int? {
        var inQuote = false
        var i = 0
        while (i <= value.length - SCHEME_DIGEST.length) {
            val c = value[i]
            if (inQuote && c == '\\' && i + 1 < value.length) {
                i += 2
                continue
            }
            if (c == '"') {
                inQuote = !inQuote
                i++
                continue
            }
            if (!inQuote && value.regionMatches(i, SCHEME_DIGEST, 0, SCHEME_DIGEST.length, ignoreCase = true)) {
                val before = if (i == 0) ' ' else value[i - 1]
                val after = if (i + SCHEME_DIGEST.length >= value.length) ' ' else value[i + SCHEME_DIGEST.length]
                if (!isTokenChar(before) && !isTokenChar(after)) return i
            }
            i++
        }
        return null
    }

    /** RFC 7230 tchar（token 字符）——scheme 词边界判定用。 */
    private fun isTokenChar(c: Char): Boolean = c.isLetterOrDigit() || c in "!#$%&'*+-.^_`|~"

    /**
     * 挑战参数解析：`key=value` 逗号分隔；value 为 quoted-string（支持 `\` 转义、
     * 引号内逗号——qop="auth, auth-int" 多 token 形态在此保形）或裸 token（读到逗号止）。
     * 键小写化（RFC 2617 参数名大小写无关，kotlin lowercase 为 locale 无关的不变映射）。
     * 畸形片段（无 '='、空键）跳过不失败——取到 realm/nonce 即可计算。
     */
    private fun parseChallengeParams(s: String): Map<String, String> {
        val params = HashMap<String, String>()
        var i = 0
        while (i < s.length) {
            while (i < s.length && (s[i] == ',' || s[i] == ' ' || s[i] == '\t')) i++
            if (i >= s.length) break
            val eq = s.indexOf('=', i)
            if (eq < 0) break // 剩余无键值对（尾随杂质），已收集的参数保留
            val key = s.substring(i, eq).trim().lowercase()
            i = eq + 1
            val value = StringBuilder()
            if (i < s.length && s[i] == '"') {
                i++
                while (i < s.length) {
                    val c = s[i]
                    when {
                        c == '\\' && i + 1 < s.length -> {
                            value.append(s[i + 1])
                            i += 2
                        }
                        c == '"' -> {
                            i++
                            break
                        }
                        else -> {
                            value.append(c)
                            i++
                        }
                    }
                }
            } else {
                while (i < s.length && s[i] != ',') {
                    value.append(s[i])
                    i++
                }
            }
            if (key.isNotEmpty()) params[key] = value.toString().trim()
        }
        return params
    }

    private data class Origin(val scheme: String, val host: String, val port: Int)

    private fun parseOrigin(url: HttpUrl?): Origin? {
        if (url == null) return null
        val scheme = url.scheme.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val host = url.host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        if (host.isEmpty()) return null
        return Origin(scheme, host, url.port)
    }

    private companion object {
        const val SCHEME_DIGEST = "Digest"
    }
}

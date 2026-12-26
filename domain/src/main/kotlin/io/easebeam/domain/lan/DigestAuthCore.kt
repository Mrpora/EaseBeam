package io.easebeam.domain.lan

import java.security.MessageDigest
import java.util.Locale
import kotlin.text.Charsets.UTF_8

/**
 * HTTP Digest 认证 Authorization 头构造（RFC 2617；qop 缺失时回落 RFC 2069 旧式；
 * M2-W2 Task 5，spec §5 表「WebDAV 认证=自实现 Digest-MD5」——OkHttp 无内置 Digest）。
 *
 * 计算规则：
 * - HA1 = MD5(`username:realm:password`)，HA2 = MD5(`method:uri`)，均 UTF-8 字节、
 *   小写 hex（RFC 7616 现行建议 charset；纯 ASCII 凭据下与 ISO-8859-1 等价）；
 * - qop 含 `auth` token（容忍 "auth, auth-int" 多 token 协商形态，取 auth）→
 *   response = MD5(`HA1:nonce:<%08x nc>:cnonce:auth:HA2`)；
 * - qop = null → RFC 2069 旧式 response = MD5(`HA1:nonce:HA2`)，头中整体省略
 *   qop/nc/cnonce 三段；
 * - qop 不含 `auth`（如仅 `auth-int`——完整性保护需请求体摘要，浏览器/流场景不适用）
 *   → 抛 [IllegalArgumentException]（中文，"不支持的 qop"）；
 * - opaque 仅在入参非 null 时包含于头中；头形态沿 RFC 2617 §3.5 示例字段序
 *   （qop/nc 不带引号，其余带引号）。
 *
 * 已知边界：仅 MD5 算法（RFC 2617 定义，无升级空间——由服务器协商决定，SHA-256 属 RFC 7616
 * 后续扩展，W2 不做）；服务器声明 algorithm=SHA-256（RFC 7616）时本实现仍按 MD5
 * 计算，握手将以 401 可见失败告终（不静默降级）——Task 6 拦截器可据此提示。
 * Basic 兜底策略（401 无 WWW-Authenticate: Digest 时回落
 * `Authorization: Basic`）在 app 层 DigestAuth（M2-W2 Task 6）实现，不在本对象职责内。
 */
object DigestAuthCore {

    /**
     * 构造完整 `Authorization: Digest ...` 头。
     *
     * @param qop WWW-Authenticate 声明的 qop（null=服务器未声明，走 RFC 2069 旧式；
     *   nc/cnonce 在该形态下不参与计算，仅为保持调用方单一代码路径保留参数）。
     *   头中 quoted-string 的去引号由调用方负责（Task 6 拦截器）——本核心按裸 token
     *   精确匹配，原样带引号传入会误抛「不支持的 qop」；realm/nonce/opaque 同理
     *   （序列化进 quoted-string 时会转义 `\` 与 `"`，拒绝控制字符）。
     * @param nc nonce 计数（本次请求序号，按 RFC 2617/7616 `8LHEX` 格式化为 `%08x`）
     * @param opaque WWW-Authenticate 的 opaque 原样回传（null=省略该段）
     */
    fun header(
        username: String,
        password: String,
        method: String,
        uri: String,
        realm: String,
        nonce: String,
        qop: String?,
        nc: Int,
        cnonce: String,
        opaque: String?,
    ): String {
        val escUser = quoteParam(username, "username")
        val escRealm = quoteParam(realm, "realm")
        val escNonce = quoteParam(nonce, "nonce")
        val escUri = quoteParam(uri, "uri")
        val ha1 = md5Hex("$username:$realm:$password")
        val ha2 = md5Hex("$method:$uri")
        val response: String
        val qopParts: String
        if (qop == null) {
            response = md5Hex("$ha1:$nonce:$ha2")
            qopParts = ""
        } else {
            // 按 token 精确匹配（"auth-int".contains("auth") 为真——禁止子串判断）
            val tokens = qop.split(',').map { it.trim() }
            if (!tokens.contains("auth")) {
                throw IllegalArgumentException("不支持的 qop: $qop（仅支持 auth，auth-int 需请求体摘要不适用）")
            }
            val escCnonce = quoteParam(cnonce, "cnonce")
            // G-3（沿 UpnpTime.kt 既有规矩）：Locale.US 固化拉丁字符——RFC 2617/7616
            // 要求 nc 为 8 位小写十六进制（8LHEX，如 10 -> 0000000a）。
            val ncPadded = String.format(Locale.US, "%08x", nc)
            response = md5Hex("$ha1:$nonce:$ncPadded:$cnonce:auth:$ha2")
            qopParts = ", qop=auth, nc=$ncPadded, cnonce=\"$escCnonce\""
        }
        val opaquePart = opaque?.let { ", opaque=\"${quoteParam(it, "opaque")}\"" } ?: ""
        return "Digest username=\"$escUser\", realm=\"$escRealm\", nonce=\"$escNonce\", " +
            "uri=\"$escUri\", response=\"$response\"$opaquePart$qopParts"
    }

    /** quoted-string 安全序列化：拒绝 C0/DEL 控制字符并按 RFC 7230 转义 `\` 与 `"`。 */
    private fun quoteParam(value: String, name: String): String {
        if (value.any { it.code < 0x20 || it.code == 0x7F }) {
            throw IllegalArgumentException("Digest 参数 $name 含非法控制字符")
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
    }

    /** MD5 → 小写 hex（RFC 2617 的 H() 定义；UTF-8 字节）。 */
    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(UTF_8))
            .joinToString("") { "%02x".format(it) }
}

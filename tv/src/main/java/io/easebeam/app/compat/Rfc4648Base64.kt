package io.easebeam.app.compat

/**
 * 纯 Kotlin RFC 4648 标准 Base64 编解码（零 Android API 依赖，兼容 minSdk 21 与 JVM 单测）。
 *
 * 用于替代 `java.util.Base64`（API 26+，且不被 `desugar_jdk_libs:2.0.4` 脱糖——
 * 在 API 21–25 会触发无法被 `catch (Exception)` 捕获的 `NoClassDefFoundError`）。
 */
internal object Rfc4648Base64 {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    /** 标准 Base64 编码（无换行、带 `=` 填充）。 */
    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            val n = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(n ushr 18) and 0x3F])
            out.append(ALPHABET[(n ushr 12) and 0x3F])
            out.append(if (hasB1) ALPHABET[(n ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) ALPHABET[n and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    /** 严格标准 Base64 解码：拒绝空白、非法字符与非法填充。 */
    fun decode(input: String): ByteArray = decodeInternal(input, ignoreWhitespace = false, allowUnpadded = false)

    /** MIME 宽容 Base64 解码：忽略 ASCII 空白并允许省略尾部 `=` 填充，但仍拒绝非法字符与畸形长度。 */
    fun decodeMime(input: String): ByteArray = decodeInternal(input, ignoreWhitespace = true, allowUnpadded = true)

    private fun decodeInternal(
        input: String,
        ignoreWhitespace: Boolean,
        allowUnpadded: Boolean,
    ): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        // 先收集有效符号（跳过 MIME 空白）
        val cleaned = StringBuilder(input.length)
        var padCount = 0
        var seenPad = false
        for (ch in input) {
            if (ignoreWhitespace && (ch == '\r' || ch == '\n' || ch == ' ' || ch == '\t')) {
                continue
            }
            if (ch == '=') {
                seenPad = true
                padCount++
                if (padCount > 2) throw IllegalArgumentException("Invalid Base64 padding")
                cleaned.append(ch)
                continue
            }
            if (seenPad) throw IllegalArgumentException("Unexpected character after Base64 padding")
            val code = ch.code
            if (code >= 128 || DECODE_TABLE[code] < 0) {
                throw IllegalArgumentException("Illegal Base64 character: $ch")
            }
            cleaned.append(ch)
        }
        if (cleaned.isEmpty()) return ByteArray(0)
        val len = cleaned.length
        val rem = len % 4
        if (rem == 1) throw IllegalArgumentException("Illegal Base64 length: $len")
        if (rem != 0) {
            if (!allowUnpadded || seenPad) {
                throw IllegalArgumentException("Unpadded or malformed Base64 length: $len")
            }
            val missing = 4 - rem
            repeat(missing) {
                cleaned.append('=')
                padCount++
            }
        }
        val outLen = (cleaned.length / 4) * 3 - padCount
        if (outLen < 0) throw IllegalArgumentException("Invalid Base64 padding")
        val out = ByteArray(outLen)
        var i = 0
        var o = 0
        while (i < cleaned.length) {
            val c0 = cleaned[i]
            val c1 = cleaned[i + 1]
            val c2 = cleaned[i + 2]
            val c3 = cleaned[i + 3]
            if (c0 == '=' || c1 == '=') throw IllegalArgumentException("Invalid Base64 padding")
            val v0 = DECODE_TABLE[c0.code]
            val v1 = DECODE_TABLE[c1.code]
            val v2 = if (c2 == '=') 0 else DECODE_TABLE[c2.code]
            val v3 = if (c3 == '=') 0 else DECODE_TABLE[c3.code]
            val n = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out[o++] = ((n ushr 16) and 0xFF).toByte()
            if (c2 != '=') out[o++] = ((n ushr 8) and 0xFF).toByte()
            if (c3 != '=') out[o++] = (n and 0xFF).toByte()
            i += 4
        }
        return out
    }
}

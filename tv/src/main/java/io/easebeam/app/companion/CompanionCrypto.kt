package io.easebeam.app.companion

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * companion-v1 密码学原语（纯 JCE，零第三方依赖，兼容 Android API 21+ 与纯 JVM 单测）。
 *
 * 线格式（与 companion/contract/vectors/ 逐字节对齐）：
 * - ECDH 公钥：secp256r1 X9.63 uncompressed 65 字节（0x04 || X(32B) || Y(32B)）；
 * - Base64：标准 RFC 4648 无换行（自带纯 Kotlin 实现，避开 java.util.Base64 API 26 限制
 *   以及 JVM 单测 android.util.Base64 返回 null 的问题）；
 * - HKDF-SHA256：RFC 5869 Extract + Expand（info = "easebeam-companion-v1"）；
 * - 请求签名：HMAC-SHA256(sessionKey, "METHOD\npath\nts\nnonce\nsha256hex(body)")；
 * - 敏感信封：AES-256-GCM（12B IV、128-bit tag），AAD 绑定方向与请求 nonce。
 */
object CompanionCrypto {

    const val HKDF_INFO = "easebeam-companion-v1"
    const val KEY_BYTES = 32
    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 16
    const val X963_PUB_BYTES = 65
    private const val CURVE_NAME = "secp256r1"
    private const val COORD_BYTES = 32

    private val secureRandom = SecureRandom()

    private val ecParams: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec(CURVE_NAME))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return kpg.generateKeyPair()
    }

    /** 仅用于黄金向量确定性测试。 */
    internal fun privateKeyFromScalar(d: BigInteger): PrivateKey {
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePrivate(ECPrivateKeySpec(d, ecParams))
    }

    fun encodePublicKeyX963(key: PublicKey): ByteArray {
        val ecKey = key as ECPublicKey
        val point = ecKey.w
        val x = toFixedUnsigned(point.affineX, COORD_BYTES)
        val y = toFixedUnsigned(point.affineY, COORD_BYTES)
        val out = ByteArray(X963_PUB_BYTES)
        out[0] = 0x04
        System.arraycopy(x, 0, out, 1, COORD_BYTES)
        System.arraycopy(y, 0, out, 1 + COORD_BYTES, COORD_BYTES)
        return out
    }

    fun decodePublicKeyX963(raw: ByteArray): PublicKey {
        require(raw.size == X963_PUB_BYTES && raw[0] == 0x04.toByte()) {
            "EC public key must be 65-byte uncompressed X9.63 point"
        }
        val x = BigInteger(1, raw.copyOfRange(1, 1 + COORD_BYTES))
        val y = BigInteger(1, raw.copyOfRange(1 + COORD_BYTES, X963_PUB_BYTES))
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams))
    }

    fun ecdhSharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPublicKey, true)
        return ka.generateSecret()
    }

    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray = HKDF_INFO.toByteArray(Charsets.UTF_8),
        length: Int = KEY_BYTES,
    ): ByteArray {
        require(length in 1..(255 * 32)) { "invalid HKDF output length: $length" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            val input = ByteArray(t.size + info.size + 1)
            System.arraycopy(t, 0, input, 0, t.size)
            System.arraycopy(info, 0, input, t.size, info.size)
            input[input.size - 1] = counter.toByte()
            t = hmacSha256(prk, input)
            val copy = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, copy)
            pos += copy
            counter++
        }
        return out
    }

    fun deriveSessionKey(sharedSecret: ByteArray, salt: ByteArray, pin: String): ByteArray {
        val pinBytes = pin.toByteArray(Charsets.UTF_8)
        val fullSalt = ByteArray(salt.size + pinBytes.size)
        System.arraycopy(salt, 0, fullSalt, 0, salt.size)
        System.arraycopy(pinBytes, 0, fullSalt, salt.size, pinBytes.size)
        return hkdfSha256(sharedSecret, fullSalt)
    }

    fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg)
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = toLowerHex(sha256(data))

    fun canonicalString(
        method: String,
        path: String,
        ts: String,
        nonce: String,
        body: ByteArray,
    ): String = listOf(
        method.uppercase(),
        path.lowercase(),
        ts,
        nonce,
        sha256Hex(body),
    ).joinToString("\n")

    fun signRequestB64(
        sessionKey: ByteArray,
        method: String,
        path: String,
        ts: String,
        nonce: String,
        body: ByteArray,
    ): String = base64Encode(
        hmacSha256(sessionKey, canonicalString(method, path, ts, nonce, body).toByteArray(Charsets.UTF_8)),
    )

    fun clientProofB64(sessionKey: ByteArray, pairId: String, deviceId: String): String =
        base64Encode(hmacSha256(sessionKey, "client-confirm|$pairId|$deviceId".toByteArray(Charsets.UTF_8)))

    fun serverProofB64(sessionKey: ByteArray, pairId: String, deviceId: String): String =
        base64Encode(hmacSha256(sessionKey, "server-confirm|$pairId|$deviceId".toByteArray(Charsets.UTF_8)))

    fun requestAad(method: String, path: String, ts: String, nonce: String): ByteArray =
        "REQ|${method.uppercase()}|${path.lowercase()}|$ts|$nonce".toByteArray(Charsets.UTF_8)

    fun responseAad(method: String, path: String, ts: String, nonce: String): ByteArray =
        "RESP|${method.uppercase()}|${path.lowercase()}|$ts|$nonce".toByteArray(Charsets.UTF_8)

    data class GcmEnvelope(val ivB64: String, val ctB64: String)

    fun encryptGcm(
        sessionKey: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
        iv: ByteArray = randomBytes(GCM_IV_BYTES),
    ): GcmEnvelope {
        require(sessionKey.size == KEY_BYTES) { "AES-256 key must be 32 bytes" }
        require(iv.size == GCM_IV_BYTES) { "GCM IV must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return GcmEnvelope(base64Encode(iv), base64Encode(ct))
    }

    fun decryptGcm(
        sessionKey: ByteArray,
        envelope: GcmEnvelope,
        aad: ByteArray,
    ): ByteArray {
        require(sessionKey.size == KEY_BYTES) { "AES-256 key must be 32 bytes" }
        val iv = base64Decode(envelope.ivB64)
        require(iv.size == GCM_IV_BYTES) { "GCM IV must be 12 bytes" }
        val ct = base64Decode(envelope.ctB64)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ct)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { secureRandom.nextBytes(it) }

    fun randomHex(byteCount: Int): String = toLowerHex(randomBytes(byteCount))

    fun randomPin(): String = "%06d".format(secureRandom.nextInt(1_000_000))

    fun toLowerHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "hex length must be even" }
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex char" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun toFixedUnsigned(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == length -> raw
            raw.size > length && raw.size == length + 1 && raw[0] == 0.toByte() ->
                raw.copyOfRange(1, raw.size)
            raw.size < length -> ByteArray(length).also {
                System.arraycopy(raw, 0, it, length - raw.size, raw.size)
            }
            else -> throw IllegalArgumentException("coordinate overflow: ${raw.size} > $length")
        }
    }

    // ---- RFC 4648 Standard Base64 (no wrap, pure Kotlin for API 21 + JVM unit tests) ----

    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val B64_DECODE = IntArray(128) { -1 }.apply {
        for (i in B64_ALPHABET.indices) this[B64_ALPHABET[i].code] = i
    }

    fun base64Encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
            sb.append(B64_ALPHABET[b0 ushr 2])
            sb.append(B64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            sb.append(if (has1) B64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (has2) B64_ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun base64Decode(encoded: String): ByteArray {
        val s = encoded.trim()
        if (s.isEmpty()) return ByteArray(0)
        require(s.length % 4 == 0) { "invalid base64 length" }
        val pad = when {
            s.endsWith("==") -> 2
            s.endsWith("=") -> 1
            else -> 0
        }
        val outLen = (s.length / 4) * 3 - pad
        val out = ByteArray(outLen)
        var outIdx = 0
        var i = 0
        while (i < s.length) {
            val c0 = decodeChar(s[i])
            val c1 = decodeChar(s[i + 1])
            val c2 = if (s[i + 2] == '=') 0 else decodeChar(s[i + 2])
            val c3 = if (s[i + 3] == '=') 0 else decodeChar(s[i + 3])
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (outIdx < outLen) out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (outIdx < outLen) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            if (outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun decodeChar(c: Char): Int {
        val code = c.code
        require(code in 0..127 && B64_DECODE[code] >= 0) { "invalid base64 char" }
        return B64_DECODE[code]
    }
}

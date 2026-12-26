package io.easebeam.companion.crypto

data class EcKeyPairData(
    val privateHandle: Any,
    val publicX963: ByteArray,
)

data class GcmCipherData(
    val iv: ByteArray,
    val ciphertextWithTag: ByteArray,
)

expect object PlatformCrypto {
    fun sha256(data: ByteArray): ByteArray
    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray
    fun generateEcP256KeyPair(): EcKeyPairData
    fun ecdhFromScalarAndPeer(privateScalarHex: String, peerPubX963: ByteArray): ByteArray
    fun ecdhSharedSecret(keyPair: EcKeyPairData, peerPubX963: ByteArray): ByteArray
    fun encryptAesGcm(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decryptAesGcm(key: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray
    fun randomBytes(count: Int): ByteArray
}

object CompanionCrypto {
    const val HKDF_INFO = "easebeam-companion-v1"
    const val KEY_BYTES = 32
    const val GCM_IV_BYTES = 12
    const val NONCE_BYTES = 16

    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray = HKDF_INFO.encodeToByteArray(),
        length: Int = KEY_BYTES,
    ): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = PlatformCrypto.hmacSha256(effectiveSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            val input = ByteArray(t.size + info.size + 1)
            t.copyInto(input, 0)
            info.copyInto(input, t.size)
            input[input.size - 1] = counter.toByte()
            t = PlatformCrypto.hmacSha256(prk, input)
            val copy = minOf(t.size, length - pos)
            t.copyInto(out, pos, 0, copy)
            pos += copy
            counter++
        }
        return out
    }

    fun deriveSessionKey(sharedSecret: ByteArray, salt: ByteArray, pin: String): ByteArray {
        val pinBytes = pin.encodeToByteArray()
        val fullSalt = ByteArray(salt.size + pinBytes.size)
        salt.copyInto(fullSalt, 0)
        pinBytes.copyInto(fullSalt, salt.size)
        return hkdfSha256(sharedSecret, fullSalt)
    }

    fun sha256Hex(data: ByteArray): String = toLowerHex(PlatformCrypto.sha256(data))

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
        PlatformCrypto.hmacSha256(sessionKey, canonicalString(method, path, ts, nonce, body).encodeToByteArray()),
    )

    fun clientProofB64(sessionKey: ByteArray, pairId: String, deviceId: String): String =
        base64Encode(PlatformCrypto.hmacSha256(sessionKey, "client-confirm|$pairId|$deviceId".encodeToByteArray()))

    fun serverProofB64(sessionKey: ByteArray, pairId: String, deviceId: String): String =
        base64Encode(PlatformCrypto.hmacSha256(sessionKey, "server-confirm|$pairId|$deviceId".encodeToByteArray()))

    fun requestAad(method: String, path: String, ts: String, nonce: String): ByteArray =
        "REQ|${method.uppercase()}|${path.lowercase()}|$ts|$nonce".encodeToByteArray()

    fun responseAad(method: String, path: String, ts: String, nonce: String): ByteArray =
        "RESP|${method.uppercase()}|${path.lowercase()}|$ts|$nonce".encodeToByteArray()

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    fun randomHex(byteCount: Int): String = toLowerHex(PlatformCrypto.randomBytes(byteCount))

    fun toLowerHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return out.concatToString()
    }

    fun fromHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "hex length must be even" }
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = s[i * 2].digitToInt(16)
            val lo = s[i * 2 + 1].digitToInt(16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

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

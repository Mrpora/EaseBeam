package io.easebeam.companion.crypto

/**
 * iOS 密码学桥接：通过宿主 Swift `CryptoKit` 注入实现（P256.KeyAgreement / AES.GCM / HMAC / SHA256），
 * 避免维护脆弱的 CommonCrypto cinterop 指针代码，保证 X9.63 与 RFC 5869 逐字节兼容。
 */
interface IosCryptoBridge {
    fun sha256(data: ByteArray): ByteArray
    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray
    fun generateEcP256KeyPair(): EcKeyPairData
    fun ecdhFromScalarAndPeer(privateScalarHex: String, peerPubX963: ByteArray): ByteArray
    fun ecdhSharedSecret(keyPair: EcKeyPairData, peerPubX963: ByteArray): ByteArray
    fun encryptAesGcm(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decryptAesGcm(key: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray
    fun randomBytes(count: Int): ByteArray
}

object IosCryptoRegistry {
    var bridge: IosCryptoBridge? = null
}

actual object PlatformCrypto {
    private fun requireBridge(): IosCryptoBridge =
        checkNotNull(IosCryptoRegistry.bridge) { "IosCryptoRegistry.bridge not installed by iosApp" }

    actual fun sha256(data: ByteArray): ByteArray = requireBridge().sha256(data)
    actual fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray = requireBridge().hmacSha256(key, message)
    actual fun generateEcP256KeyPair(): EcKeyPairData = requireBridge().generateEcP256KeyPair()
    actual fun ecdhFromScalarAndPeer(privateScalarHex: String, peerPubX963: ByteArray): ByteArray =
        requireBridge().ecdhFromScalarAndPeer(privateScalarHex, peerPubX963)
    actual fun ecdhSharedSecret(keyPair: EcKeyPairData, peerPubX963: ByteArray): ByteArray =
        requireBridge().ecdhSharedSecret(keyPair, peerPubX963)
    actual fun encryptAesGcm(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
        requireBridge().encryptAesGcm(key, iv, plaintext, aad)
    actual fun decryptAesGcm(key: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray =
        requireBridge().decryptAesGcm(key, iv, ciphertextWithTag, aad)
    actual fun randomBytes(count: Int): ByteArray = requireBridge().randomBytes(count)
}

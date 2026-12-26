package io.easebeam.companion.crypto

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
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

actual object PlatformCrypto {
    private const val CURVE = "secp256r1"
    private const val COORD_BYTES = 32
    private const val X963_BYTES = 65
    private val rng = SecureRandom()

    private val ecParams: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec(CURVE))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    actual fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    actual fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    actual fun generateEcP256KeyPair(): EcKeyPairData {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE), rng)
        val kp = kpg.generateKeyPair()
        return EcKeyPairData(kp.private, encodeX963(kp.public))
    }

    actual fun ecdhFromScalarAndPeer(privateScalarHex: String, peerPubX963: ByteArray): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(BigInteger(privateScalarHex, 16), ecParams))
        val pub = decodeX963(peerPubX963)
        return ecdh(priv, pub)
    }

    actual fun ecdhSharedSecret(keyPair: EcKeyPairData, peerPubX963: ByteArray): ByteArray {
        val priv = keyPair.privateHandle as PrivateKey
        return ecdh(priv, decodeX963(peerPubX963))
    }

    actual fun encryptAesGcm(key: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    actual fun decryptAesGcm(key: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    actual fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

    private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    private fun encodeX963(key: PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        val out = ByteArray(X963_BYTES)
        out[0] = 0x04
        toFixedUnsigned(w.affineX, COORD_BYTES).copyInto(out, 1)
        toFixedUnsigned(w.affineY, COORD_BYTES).copyInto(out, 1 + COORD_BYTES)
        return out
    }

    private fun decodeX963(raw: ByteArray): PublicKey {
        require(raw.size == X963_BYTES && raw[0] == 0x04.toByte()) { "invalid X9.63 P-256 public key" }
        val x = BigInteger(1, raw.copyOfRange(1, 1 + COORD_BYTES))
        val y = BigInteger(1, raw.copyOfRange(1 + COORD_BYTES, X963_BYTES))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams))
    }

    private fun toFixedUnsigned(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == length -> raw
            raw.size == length + 1 && raw[0] == 0.toByte() -> raw.copyOfRange(1, raw.size)
            raw.size < length -> ByteArray(length).also { raw.copyInto(it, length - raw.size) }
            else -> error("coordinate overflow")
        }
    }
}

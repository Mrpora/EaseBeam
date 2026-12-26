package io.easebeam.companion.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.easebeam.companion.crypto.CompanionCrypto
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual class SecureStorage(context: Context) {
    private val vaultFile = File(context.applicationContext.filesDir, "easebeam_companion_vault.bin")
    private val tmpFile = File(context.applicationContext.filesDir, "easebeam_companion_vault.tmp")

    @Synchronized
    actual fun readEncrypted(): String? {
        if (!vaultFile.exists()) return null
        return runCatching {
            val all = vaultFile.readBytes()
            if (all.size < 13) return null
            val iv = all.copyOfRange(0, 12)
            val ct = all.copyOfRange(12, all.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ct).decodeToString()
        }.getOrNull()
    }

    @Synchronized
    actual fun writeEncrypted(content: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(content.encodeToByteArray())
        val payload = ByteArray(iv.size + ct.size)
        iv.copyInto(payload, 0)
        ct.copyInto(payload, iv.size)
        tmpFile.writeBytes(payload)
        if (!tmpFile.renameTo(vaultFile)) {
            vaultFile.writeBytes(payload)
            tmpFile.delete()
        }
    }

    @Synchronized
    actual fun clear() {
        vaultFile.delete()
        tmpFile.delete()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "easebeam_companion_master_v1"
        @Suppress("unused")
        private fun _touch() = CompanionCrypto.KEY_BYTES
    }
}

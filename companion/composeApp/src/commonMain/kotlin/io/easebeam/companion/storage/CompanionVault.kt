package io.easebeam.companion.storage

import io.easebeam.companion.contract.VaultSnapshot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

expect class SecureStorage {
    fun readEncrypted(): String?
    fun writeEncrypted(content: String)
    fun clear()
}

class CompanionVault(private val storage: SecureStorage) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): VaultSnapshot {
        val raw = storage.readEncrypted() ?: return VaultSnapshot()
        if (raw.isBlank()) return VaultSnapshot()
        return runCatching { json.decodeFromString<VaultSnapshot>(raw) }.getOrDefault(VaultSnapshot())
    }

    fun save(snapshot: VaultSnapshot) {
        storage.writeEncrypted(json.encodeToString(snapshot))
    }

    fun clear() = storage.clear()
}

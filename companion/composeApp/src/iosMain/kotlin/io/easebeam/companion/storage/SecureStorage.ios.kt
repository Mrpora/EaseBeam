package io.easebeam.companion.storage

import platform.Foundation.NSUserDefaults

/**
 * iOS 安全存储桥接：优先使用宿主 Swift Keychain（kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly），
 * 未注入时回退 NSUserDefaults 仅作模拟器冒烟兜底。
 */
interface IosKeychainBridge {
    fun read(): String?
    fun write(content: String)
    fun clear()
}

object IosKeychainRegistry {
    var bridge: IosKeychainBridge? = null
}

actual class SecureStorage {
    private val key = "easebeam_companion_vault_v1"

    actual fun readEncrypted(): String? =
        IosKeychainRegistry.bridge?.read() ?: NSUserDefaults.standardUserDefaults.stringForKey(key)

    actual fun writeEncrypted(content: String) {
        val b = IosKeychainRegistry.bridge
        if (b != null) b.write(content)
        else NSUserDefaults.standardUserDefaults.setObject(content, forKey = key)
    }

    actual fun clear() {
        val b = IosKeychainRegistry.bridge
        if (b != null) b.clear()
        else NSUserDefaults.standardUserDefaults.removeObjectForKey(key)
    }
}

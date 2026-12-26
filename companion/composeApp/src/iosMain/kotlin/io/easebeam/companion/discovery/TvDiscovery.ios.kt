package io.easebeam.companion.discovery

import io.easebeam.companion.contract.DiscoveredTv
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * iOS Bonjour 发现桥接：由宿主 Swift `NWBrowser`（`_easebeam._tcp`）驱动，
 * 配合 `Info.plist` 中 `NSBonjourServices` + `NSLocalNetworkUsageDescription`，
 * 无需申请受限的 multicast entitlement。
 */
interface IosDiscoveryBridge {
    fun start(onUpdate: (List<DiscoveredTv>) -> Unit)
    fun stop()
}

object IosDiscoveryRegistry {
    var bridge: IosDiscoveryBridge? = null
}

actual class TvDiscovery {
    private val _devices = MutableStateFlow<List<DiscoveredTv>>(emptyList())
    actual val devices: StateFlow<List<DiscoveredTv>> = _devices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    actual val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    actual fun start() {
        val b = IosDiscoveryRegistry.bridge ?: return
        _isScanning.value = true
        b.start { list -> _devices.value = list }
    }

    actual fun stop() {
        IosDiscoveryRegistry.bridge?.stop()
        _isScanning.value = false
    }
}

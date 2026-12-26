package io.easebeam.companion.discovery

import io.easebeam.companion.contract.DiscoveredTv
import kotlinx.coroutines.flow.StateFlow

expect class TvDiscovery {
    val devices: StateFlow<List<DiscoveredTv>>
    val isScanning: StateFlow<Boolean>
    fun start()
    fun stop()
}

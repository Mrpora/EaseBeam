package io.easebeam.companion.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.easebeam.companion.contract.DiscoveredTv
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

actual class TvDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager by lazy { appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }
    private val wifiManager by lazy { appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager }
    private val resolveExec = Executors.newSingleThreadExecutor { r -> Thread(r, "eb-nsd-resolve").apply { isDaemon = true } }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val map = ConcurrentHashMap<String, DiscoveredTv>()

    private val _devices = MutableStateFlow<List<DiscoveredTv>>(emptyList())
    actual val devices: StateFlow<List<DiscoveredTv>> = _devices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    actual val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    @Synchronized
    actual fun start() {
        val mgr = nsdManager ?: return
        stop()
        map.clear()
        _devices.value = emptyList()
        runCatching {
            val lock = wifiManager?.createMulticastLock("easebeam-companion-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _isScanning.value = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_easebeam._tcp")) return
                resolveExec.execute {
                    runCatching {
                        mgr.resolveService(
                            service,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    val host = info.host?.hostAddress ?: return
                                    val attrs = info.attributes
                                    fun attr(k: String): String? = attrs[k]?.decodeToString()
                                    val id = attr("id")?.takeIf { it.isNotBlank() } ?: "$host:${info.port}"
                                    val tv = DiscoveredTv(
                                        instanceId = id,
                                        name = attr("name")?.takeIf { it.isNotBlank() } ?: info.serviceName,
                                        host = host,
                                        port = attr("port")?.toIntOrNull() ?: info.port,
                                        appVersion = attr("appVer").orEmpty(),
                                        abi = attr("abi").orEmpty(),
                                        codecInstalled = attr("codec") == "1",
                                        codecVersion = attr("codecVer"),
                                        enabled = attr("enabled") != "0",
                                    )
                                    map[id] = tv
                                    _devices.value = map.values.sortedBy { it.name }
                                }
                            },
                        )
                    }
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val removedKey = map.entries.firstOrNull { it.value.name == service.serviceName }?.key
                if (removedKey != null) {
                    map.remove(removedKey)
                    _devices.value = map.values.sortedBy { it.name }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _isScanning.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isScanning.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isScanning.value = false
            }
        }
        discoveryListener = listener
        runCatching {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
            _isScanning.value = false
        }
    }

    @Synchronized
    actual fun stop() {
        discoveryListener?.let { l ->
            runCatching { nsdManager?.stopServiceDiscovery(l) }
        }
        discoveryListener = null
        _isScanning.value = false
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    companion object {
        const val SERVICE_TYPE = "_easebeam._tcp."
    }
}

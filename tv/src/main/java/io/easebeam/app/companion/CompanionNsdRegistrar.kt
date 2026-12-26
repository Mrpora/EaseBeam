package io.easebeam.app.companion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 独立的 `_easebeam._tcp.` mDNS 服务注册器。
 *
 * **设计纪律**：与 AirPlay 的 `NsdServiceManager` / `RegistrationGate` / `AirPlayDiagnostics`
 * 完全解耦，使用独立 `RegistrationListener`，避免任何一侧失败拖垮另一侧。
 */
class CompanionNsdRegistrar(context: Context) {

    data class TxtSnapshot(
        val instanceId: String,
        val name: String,
        val port: Int,
        val appVersion: String,
        val abi: String,
        val codecInstalled: Boolean,
        val codecVersion: String?,
        val enabled: Boolean,
    )

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? by lazy {
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "companion-mdns").apply { isDaemon = true }
    }
    private var activeListener: NsdManager.RegistrationListener? = null

    fun register(snapshot: TxtSnapshot) {
        submit { registerLocked(snapshot) }
    }

    fun unregister() {
        submit { unregisterLocked() }
    }

    fun close() {
        try {
            worker.execute { unregisterLocked() }
        } catch (_: RejectedExecutionException) {
            // already closed
        }
        worker.shutdown()
    }

    private fun submit(task: () -> Unit) {
        if (worker.isShutdown) return
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            // closing
        }
    }

    private fun registerLocked(s: TxtSnapshot) {
        val mgr = nsdManager ?: return
        if (s.port <= 0) return
        unregisterLocked()

        val info = NsdServiceInfo().apply {
            serviceName = s.name.ifBlank { "逸映" }
            serviceType = SERVICE_TYPE
            port = s.port
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("v", CompanionApiHandler.PROTOCOL_VERSION.toString())
                setAttribute("id", s.instanceId)
                setAttribute("name", s.name)
                setAttribute("port", s.port.toString())
                setAttribute("appVer", s.appVersion)
                setAttribute("abi", s.abi)
                setAttribute("codec", if (s.codecInstalled) "1" else "0")
                if (s.codecInstalled && !s.codecVersion.isNullOrBlank()) {
                    setAttribute("codecVer", s.codecVersion)
                }
                setAttribute("enabled", if (s.enabled) "1" else "0")
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "registered ${serviceInfo.serviceName} (${SERVICE_TYPE}) port=${s.port}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "register failed code=$errorCode")
                submit {
                    if (activeListener === this) activeListener = null
                }
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "unregistered ${serviceInfo.serviceName}")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "unregister failed code=$errorCode")
            }
        }
        activeListener = listener
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            activeListener = null
            Log.w(TAG, "registerService threw: ${t.javaClass.simpleName}")
        }
    }

    private fun unregisterLocked() {
        val l = activeListener ?: return
        activeListener = null
        try {
            nsdManager?.unregisterService(l)
        } catch (_: Throwable) {
            // ignore already unregistered
        }
    }

    companion object {
        private const val TAG = "companion-mdns"
        const val SERVICE_TYPE = "_easebeam._tcp."
    }
}

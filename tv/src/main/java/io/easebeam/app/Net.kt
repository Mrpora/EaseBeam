package io.easebeam.app

import io.easebeam.app.discovery.DlnaDiscoveryAgent
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 局域网网络信息：接口枚举、主 LAN IPv4 选择、GENA 回调目标私网校验。
 *
 * 线程模型：无状态 object，所有方法可在任意线程调用；内部网络枚举/DNS 解析
 * 全部 try/catch 包裹，失败返回空集合 / null / false，绝不向调用方抛异常。
 */
object Net {

    /**
     * 所有"已启用 + 非回环 + 持有 IPv4 地址"的网络接口。
     * 枚举失败或单接口异常均返回已收集部分 / 空列表。
     */
    fun lanInterfaces(): List<NetworkInterface> {
        val out = ArrayList<NetworkInterface>()
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    if (!nif.isUp || nif.isLoopback) continue
                    val hasIpv4 = Collections.list(nif.inetAddresses)
                        .any { it is Inet4Address && !it.isLoopbackAddress }
                    if (hasIpv4) out.add(nif)
                } catch (_: Exception) {
                    // 单个接口查询异常不拖垮整体枚举
                }
            }
        } catch (_: Exception) {
            // getNetworkInterfaces 抛 SocketException 等：返回已收集部分
        }
        return out
    }

    /**
     * 主 LAN IPv4 地址字符串：非回环 site-local（RFC1918）IPv4，
     * wlan/eth 前缀接口优先（稳定排序保持其余接口的原有顺序兜底）。
     *
     * 未连网/飞行模式返回 null——调用方（SSDP 通告/LOCATION 构造）在 null 时
     * 必须跳过通告，绝不通告 0.0.0.0（spec §5.10 / §7）。
     */
    fun primaryLanIp(): String? {
        val interfaces = lanInterfaces()
            .sortedByDescending { it.name.startsWith("wlan") || it.name.startsWith("eth") }
        for (nif in interfaces) {
            try {
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) return addr.hostAddress
                }
            } catch (_: Exception) {
                // 该接口地址枚举失败则跳过
            }
        }
        return null
    }

    private const val DNS_TIMEOUT_MS = 1_500L

    private val callbackDnsExecutor = ThreadPoolExecutor(
        0,
        6,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "gena-cb-dns").apply { isDaemon = true } },
    )

    /** 归一化地址字节：IPv4-mapped IPv6（::ffff:a.b.c.d）解包为 4 字节 IPv4，确保配额与 pinning 一致。 */
    fun normalizeAddressBytes(addr: InetAddress): ByteArray {
        val raw = addr.address
        if (raw.size == 16 &&
            (0 until 10).all { raw[it].toInt() == 0 } &&
            raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()
        ) {
            return raw.copyOfRange(12, 16)
        }
        return raw
    }

    /** 规范化 IP 字符串（IPv4-mapped IPv6 与 IPv4 映射到同一键，用于每 IP 配额计数）。 */
    fun normalizeAddressKey(addr: InetAddress): String {
        val norm = normalizeAddressBytes(addr)
        return try {
            InetAddress.getByAddress(norm).hostAddress ?: addr.hostAddress.orEmpty()
        } catch (_: Exception) {
            addr.hostAddress.orEmpty()
        }
    }

    fun addressesEqual(a: InetAddress, b: InetAddress): Boolean =
        normalizeAddressBytes(a).contentEquals(normalizeAddressBytes(b))

    private fun isPrivateNonLoopback(addr: InetAddress): Boolean =
        !addr.isLoopbackAddress && (addr.isSiteLocalAddress || addr.isLinkLocalAddress)

    /**
     * companion-v1 来源 IP 私网判定（规范化 IPv4-mapped IPv6 后校验）：
     * 放行 RFC1918（10/8、172.16/12、192.168/16）、链路本地（169.254/16、fe80::/10）
     * 及 IPv6 ULA（fc00::/7）。默认拒绝 loopback（仅测试/显式开关放行）。
     */
    fun isPrivateLan(addr: InetAddress, allowLoopback: Boolean = false): Boolean {
        if (addr.isLoopbackAddress) return allowLoopback
        val b = normalizeAddressBytes(addr)
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 10 ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 169 && b1 == 254)
        }
        if (b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
            val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
            return isUla || isLinkLocal
        }
        return false
    }

    /**
     * 解析并校验 GENA NOTIFY 回调目标为非回环私网/链路本地地址（site-local 或 link-local）。
     * 字面量 IP 直接构造（零 DNS 阻塞）；域名经有界线程池 + 超时解析（API 21 兼容）。
     * 拒绝 loopback（127.*、::1）、公网、无法解析/超时的主机名与空 host。
     */
    fun resolvePrivateCallbackAddress(host: String, timeoutMs: Long = DNS_TIMEOUT_MS): InetAddress? {
        val raw = host.trim().removePrefix("[").removeSuffix("]")
        val h = if (raw.contains('%')) {
            val zone = raw.substringAfter('%')
            if (zone.isEmpty()) return null
            raw.substringBefore('%')
        } else {
            raw
        }
        if (h.isEmpty()) return null
        val literal = DlnaDiscoveryAgent.parseLiteralIpBytes(h)
        val addr = if (literal != null) {
            try {
                InetAddress.getByAddress(literal)
            } catch (_: Exception) {
                return null
            }
        } else {
            resolveDnsBounded(h, timeoutMs) ?: return null
        }
        return if (isPrivateNonLoopback(addr)) addr else null
    }

    /**
     * 校验 GENA 回调目标既为非回环私网地址，又与订阅者 TCP 对端 IP 一致（处理 IPv4-mapped IPv6）。
     */
    fun resolvePinnedPrivateCallbackAddress(
        host: String,
        peerAddress: InetAddress,
        timeoutMs: Long = DNS_TIMEOUT_MS,
    ): InetAddress? {
        val resolved = resolvePrivateCallbackAddress(host, timeoutMs) ?: return null
        return if (addressesEqual(resolved, peerAddress)) resolved else null
    }

    private fun resolveDnsBounded(host: String, timeoutMs: Long): InetAddress? {
        val future = try {
            callbackDnsExecutor.submit<InetAddress?> {
                try {
                    InetAddress.getByName(host)
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * GENA NOTIFY 回调目标私网校验（spec §6）：非回环 site-local / link-local（169.254.*）→ true。
     * 拒绝 loopback（127.*、::1）、解析失败与空 host。
     */
    fun isPrivateCallbackHost(host: String): Boolean = resolvePrivateCallbackAddress(host) != null
}

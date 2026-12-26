package io.easebeam.domain.ssdp

/**
 * SSDP 协议常量与报文构造/解析（纯函数，无 IO）。
 *
 * SSDP 是 UPnP 的发现层：UDP 239.255.255.250:1900 组播。
 * 接收端只做两件事：应答 M-SEARCH（搜索），周期广播 alive/byebye（通告）。
 */
object Ssdp {
    const val MULTICAST_ADDR = "239.255.255.250"
    const val MULTICAST_PORT = 1900
    const val SERVER_TOKEN = "Linux/1.0 UPnP/1.0 EaseBeam/1.0"

    /** 我们对外通告的全部搜索目标（SearchTarget） */
    fun advertisedTargets(udn: String): List<String> = listOf(
        "upnp:rootdevice",
        "uuid:$udn",
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "urn:schemas-upnp-org:service:RenderingControl:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1",
    )

    fun usnFor(udn: String, st: String): String =
        if (st == "uuid:$udn") "uuid:$udn" else "uuid:$udn::$st"
}

/** 收到的 M-SEARCH 搜索请求 */
data class MSearch(val searchTarget: String, val maxDelaySec: Int)

/** M-SEARCH 报文解析。非 M-SEARCH（如 NOTIFY/其他）返回 null 直接忽略。 */
object MSearchParser {
    fun parse(raw: String): MSearch? {
        val lines = raw.split("\r\n", "\n")
        val requestLine = lines.firstOrNull()?.trim()?.uppercase() ?: return null
        if (!requestLine.startsWith("M-SEARCH")) return null

        var st: String? = null
        var mx = 1
        var isDiscover = false
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim().uppercase()
            val value = line.substring(idx + 1).trim()
            when (name) {
                "MAN" -> if (value.contains("ssdp:discover")) isDiscover = true
                "ST" -> st = value
                "MX" -> mx = value.toIntOrNull()?.coerceIn(1, 5) ?: 1
            }
        }
        if (!isDiscover || st.isNullOrEmpty()) return null
        return MSearch(searchTarget = st, maxDelaySec = mx)
    }
}

/** SSDP 报文工厂 */
object SsdpMessages {

    /** M-SEARCH 应答（HTTP/1.1 200 OK，单播回给搜索者） */
    fun searchResponse(st: String, udn: String, locationUrl: String, maxAgeSec: Int): String {
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("CACHE-CONTROL: max-age=$maxAgeSec\r\n")
            append("EXT:\r\n")
            append("LOCATION: $locationUrl\r\n")
            append("SERVER: ${Ssdp.SERVER_TOKEN}\r\n")
            append("ST: $st\r\n")
            append("USN: ${Ssdp.usnFor(udn, st)}\r\n")
            append("CONTENT-LENGTH: 0\r\n")
            append("\r\n")
        }
    }

    /** ssdp:alive 组播通告 */
    fun alive(st: String, udn: String, locationUrl: String, maxAgeSec: Int): String {
        return notify("ssdp:alive", st, udn, locationUrl, maxAgeSec)
    }

    /** ssdp:byebye 组播离场通告 */
    fun byebye(st: String, udn: String, maxAgeSec: Int): String {
        return buildString {
            append("NOTIFY * HTTP/1.1\r\n")
            append("HOST: ${Ssdp.MULTICAST_ADDR}:${Ssdp.MULTICAST_PORT}\r\n")
            append("CACHE-CONTROL: max-age=$maxAgeSec\r\n")
            append("NT: $st\r\n")
            append("NTS: ssdp:byebye\r\n")
            append("SERVER: ${Ssdp.SERVER_TOKEN}\r\n")
            append("USN: ${Ssdp.usnFor(udn, st)}\r\n")
            append("\r\n")
        }
    }

    private fun notify(nts: String, st: String, udn: String, locationUrl: String, maxAgeSec: Int): String {
        return buildString {
            append("NOTIFY * HTTP/1.1\r\n")
            append("HOST: ${Ssdp.MULTICAST_ADDR}:${Ssdp.MULTICAST_PORT}\r\n")
            append("CACHE-CONTROL: max-age=$maxAgeSec\r\n")
            append("LOCATION: $locationUrl\r\n")
            append("NT: $st\r\n")
            append("NTS: $nts\r\n")
            append("SERVER: ${Ssdp.SERVER_TOKEN}\r\n")
            append("USN: ${Ssdp.usnFor(udn, st)}\r\n")
            append("\r\n")
        }
    }

    /**
     * 应答延迟：按协议在 [0, min(MX,5)) 秒内随机延迟，避免同一时刻所有设备
     * 挤在一起回包把发送端淹没（内置交换机的旧路由器尤其明显）。
     */
    fun responseDelayMs(mx: Int, random: kotlin.random.Random = kotlin.random.Random): Long {
        if (mx <= 0) return 0L
        return random.nextLong(0, minOf(mx, 5) * 1000L)
    }
}

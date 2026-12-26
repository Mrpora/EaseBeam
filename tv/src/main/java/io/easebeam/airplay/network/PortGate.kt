package io.easebeam.airplay.network

import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * AirPlay 端口组自检（主 spec §0.1 D-AP6 / plan C-2 步骤 2）。
 *
 * 固定端口组：TCP 7100（镜像数据）/7000（AirPlay RTSP）/7001（RAOP RTSP）+
 * UDP 6000（音频数据）/6001（音频控制）/7011（NTP 时序）。启动自检逐端口 bind→close，
 * **组内任一端口被占 = AirPlay 整体禁用**（[Result.Disabled]）——禁端口回退重通告
 * （D-AP6：固定端口组与 mDNS/SDP 通告一致性不值复杂度）。与 M1 端口面（SSDP 1900/
 * ControlServer 49152）零交集（plan 红线：交集断言进 PortGateTest；ephemeral 段
 * 32768-60999 不覆盖 6000-6011/7000-7100——spec I1 前提注）。
 *
 * 纯逻辑+socket 工厂注入（[SocketFactory]，JVM 单测占用注入抛 BindException）；
 * Android 面=[androidFactory]（G1 口径：adb 冒烟 logcat）。
 */
object PortGate {

    /** TCP 侧端口（D-AP6 清单序：7100/7000/7001）。 */
    val TCP_PORTS = listOf(7100, 7000, 7001)

    /** UDP 侧端口（D-AP6 清单序：6000/6001/7011）。 */
    val UDP_PORTS = listOf(6000, 6001, 7011)

    /** M1 既有端口面（SSDP 1900/ControlServer 49152）——零交集自检断言基准。 */
    val M1_PORTS = listOf(1900, 49152)

    /** 自检结果：全过=[Ready]；任一被占=[Disabled]（携带端口+协议侧，诊断区归因）。 */
    sealed class Result {
        object Ready : Result()
        data class Disabled(val port: Int, val tcp: Boolean) : Result()
    }

    /** bind 工厂（占位注入缝：实现须在 bind 失败时抛异常，返回句柄 close 释放）。 */
    interface SocketFactory {
        fun openTcp(port: Int): AutoCloseable
        fun openUdp(port: Int): AutoCloseable
    }

    /**
     * 逐端口 bind 自检：先 TCP 三口后 UDP 三口（D-AP6 清单序），任一失败即整组禁用
     * 早退（后续端口不再探测——「整体禁用」语义）。
     */
    fun check(factory: SocketFactory): Result {
        TCP_PORTS.forEach { port ->
            val handle = try {
                factory.openTcp(port)
            } catch (_: Throwable) {
                return Result.Disabled(port, tcp = true)
            }
            runCatching { handle.close() }
        }
        UDP_PORTS.forEach { port ->
            val handle = try {
                factory.openUdp(port)
            } catch (_: Throwable) {
                return Result.Disabled(port, tcp = false)
            }
            runCatching { handle.close() }
        }
        return Result.Ready
    }

    /** Android 面工厂：真实 ServerSocket/DatagramSocket bind（reuseAddress=false 严判）。 */
    fun androidFactory(): SocketFactory = object : SocketFactory {
        override fun openTcp(port: Int): AutoCloseable =
            ServerSocket().apply {
                reuseAddress = false
                try {
                    bind(InetSocketAddress(port))
                } catch (t: Throwable) {
                    runCatching { close() } // T-E1 顺手补（C-2 ①席挂账：bind 失败 fd 显式释放）
                    throw t
                }
            }

        override fun openUdp(port: Int): AutoCloseable =
            DatagramSocket(null).apply {
                reuseAddress = false
                try {
                    bind(InetSocketAddress(port))
                } catch (t: Throwable) {
                    runCatching { close() } // T-E1 顺手补（C-2 ②席挂账：bind 失败 fd 依赖 finalizer）
                    throw t
                }
            }
    }

    /**
     * 引擎等价 bind 工厂（挂账④，m6-d5 evidence §7-3 TIME_WAIT 移交口径）：TCP
     * reuseAddress=true（vendored netutils.c:117 引擎监听面同款 SO_REUSEADDR=1）+ UDP 严判
     * （UDP 无 TIME_WAIT）。判据语义=「引擎此刻可绑定」——本方 TCP TIME_WAIT 残面（服务端
     * 主动断链 ≤60s）不误禁 AirPlay；他进程活动监听仍正确拒绝（EADDRINUSE）。
     *
     * 消费面：AirPlayService 装配闸门 + 网络切换 PortGate 重跑（T-E1）；主页诊断自检
     * （M3HomeActivity）维持 [androidFactory] 严判（观察面不变）。
     */
    fun engineEquivalentFactory(): SocketFactory = object : SocketFactory {
        override fun openTcp(port: Int): AutoCloseable =
            ServerSocket().apply {
                reuseAddress = true // vendored netutils.c:117 引擎等价
                try {
                    bind(InetSocketAddress(port))
                } catch (t: Throwable) {
                    runCatching { close() }
                    throw t
                }
            }

        override fun openUdp(port: Int): AutoCloseable =
            DatagramSocket(null).apply {
                reuseAddress = false
                try {
                    bind(InetSocketAddress(port))
                } catch (t: Throwable) {
                    runCatching { close() }
                    throw t
                }
            }
    }
}

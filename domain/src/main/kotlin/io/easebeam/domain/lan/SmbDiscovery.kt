package io.easebeam.domain.lan

/**
 * SMB 自动发现纯逻辑（spec §7 单测清单「SmbDiscovery 纯 JVM 逻辑」行；
 * D-M2-11 增量 R1 修复块 P2-5 设计落位）。协议 IO（mDNS/445 扫描/探测）留 app 层
 * SmbDiscoveryAgent，本对象只承载可单测的决策函数：共享名词表、双源合并去重、
 * 子网推导与展开、隐私门控状态机。
 */
object SmbDiscovery {

    /**
     * 精确共享探测名词表（D-M2-11 R1 P3-3b 钉死；R2 P2-2 算术修正），8 名按命中概率
     * 排序。每会话按序逐名 connectShare（树连接不计入 NAS 防爆破计次），预算不足时
     * 按序裁尾（病态服务器仅够前几名属可接受降级）。
     *
     * D-M10-4 真机修正（2026-12-13）：旧表末位硬编码 `g`（开发机盘符共享名）属
     * 机器特定 hack——真机上命中用户 G 盘共享后直接进盘根（$RECYCLE.BIN 等），
     * 用户期望的共享目录不可选。已移除；共享名不在表内时由 UI 共享选择对话框
     * （含手动输入）兜底，不再用猜测名替用户做主。
     *
     * T11 口径更新（2026-12-23，spec §3.6.1）：`SmbBrowser.listShares` 通过单次 SRVSVC
     * `NetShareEnumAll`（Level 1，即 `ServerService.getShares1()`）RPC 枚举设备暴露的
     * 全部共享（非逐名探测），与 `SmbProber` 防爆破约束兼容；UI 共享列表异步拉取真实
     * 列表并永久保留手动输入行作为失败兜底。
     */
    val SHARE_CANDIDATES: List<String> =
        listOf("media", "videos", "video", "movie", "share", "public", "download", "tv")

    /** 发现主机候选（host/port 定位 + 来源标记，供合并时 mDNS 命中优先与 UI 分区标注）。 */
    data class Host(val host: String, val port: Int, val fromMdns: Boolean)

    /**
     * mDNS/扫描双源结果合并：按 `"$host:$port"` 键去重，mDNS 命中优先——同键双源
     * 保留 [Host.fromMdns]=true 版本（mDNS 秒级命中且自带主机名，可信度高于扫描裸 IP）。
     * 结果保序：先按 mdns 出现序，再追加 scan 独有条目按出现序（LinkedHashMap 保插入序）；
     * 同源列表内重复键同样首者胜出（putIfAbsent 语义）。
     */
    fun merge(mdns: List<Host>, scan: List<Host>): List<Host> {
        val byKey = LinkedHashMap<String, Host>()
        fun putIfAbsent(h: Host) { byKey.putIfAbsent("${h.host}:${h.port}", h) }
        mdns.forEach(::putIfAbsent)
        scan.forEach(::putIfAbsent)
        return byKey.values.toList()
    }

    /**
     * 单个 IPv4 地址 → 所在 /24 网段 CIDR（如 `192.0.2.136` → `192.0.2.0/24`）。
     * 非 IPv4（IPv6 冒号形态）或格式非法（段数≠4、段非整数、超 0..255）返回 null；
     * 前导零/正号段按其数值规范化（`192.0.02.1` → `192.0.2.0/24`——输入源自
     * NetworkInterface 恒规范，此句纯契约完整性）。
     *
     * 多接口默认路由优先（设计 §7 R1 P3-3c——双接口 TV 盒场景）：由调用方保证输入
     * 顺序（connect 度量或首接口），本函数只做单地址→网段的纯映射。
     */
    fun subnetCidr(ip: String): String? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it < 0 || it > 255 }) return null
        return "${octets[0]}.${octets[1]}.${octets[2]}.0/24"
    }

    /**
     * /24 CIDR → 全部主机地址展开：`a.b.c.0/24` → `a.b.c.1`..`a.b.c.254` 共 254 个，
     * 不含网络地址 `.0` 与广播地址 `.255`。非法 cidr（非四段整数、段越界、掩码非 /24、
     * 末段非 0 的非规范网络基址）返回空列表——与 [subnetCidr] 的产出形态对齐，调用方
     * 传畸形值安全降级为"零扫描目标"而非异常。
     */
    fun allCidrHosts(cidr: String): List<String> {
        val m = Regex("""^(\d+)\.(\d+)\.(\d+)\.(\d+)/24\z""").find(cidr) ?: return emptyList()
        val octets = m.groupValues.drop(1).map { it.toIntOrNull() ?: return emptyList() }
        if (octets.any { it !in 0..255 } || octets[3] != 0) return emptyList()
        return (1..254).map { "${octets[0]}.${octets[1]}.${octets[2]}.$it" }
    }
}

/**
 * 隐私门控状态机（仅进入页面或手动触发时扫描——D-M2-11 R1 P3-3a；纯 JVM 可单测）。
 *
 * 状态迁移：PAGE_ENTER 恒 START_SCAN（IDLE 转 RUNNING；RUNNING 中即重扫、状态不变）；
 * MENU_PRESS 仅 RUNNING 时 START_SCAN（重扫），IDLE 中 IGNORE（未进页面不扫——隐私边界）；
 * PAGE_EXIT 仅 RUNNING 时 STOP_SCAN 并转 IDLE（页面退出即取消——R1 P1-2 生命周期），
 * IDLE 中 IGNORE。
 *
 * 线程安全：调用方 UI 线程串行驱动（NetworkActivity 生命周期事件天然串行），本类不做
 * 同步、保持纯逻辑可测；不加 @Volatile——后台线程不读取该状态（扫描取消经 STOP_SCAN
 * 返回值驱动，不共享本字段），若未来需跨线程读状态快照再加。
 */
class DiscoveryGate {

    enum class State { IDLE, RUNNING }

    enum class Event { PAGE_ENTER, MENU_PRESS, PAGE_EXIT }

    enum class Action { START_SCAN, STOP_SCAN, IGNORE }

    private var state = State.IDLE

    /** 只读状态快照（测试断言迁移与 UI 状态栏合成用；变更只能经 [on] 驱动）。 */
    val current: State get() = state

    fun on(event: Event): Action = when (event) {
        Event.PAGE_ENTER -> {
            state = State.RUNNING
            Action.START_SCAN
        }
        Event.MENU_PRESS ->
            if (state == State.RUNNING) Action.START_SCAN else Action.IGNORE
        Event.PAGE_EXIT ->
            if (state == State.RUNNING) {
                state = State.IDLE
                Action.STOP_SCAN
            } else {
                Action.IGNORE
            }
    }
}

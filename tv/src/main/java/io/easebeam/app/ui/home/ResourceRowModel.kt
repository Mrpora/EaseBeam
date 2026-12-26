package io.easebeam.app.ui.home

import android.content.Context
import io.easebeam.app.R
import io.easebeam.domain.lan.LanProtocol
import io.easebeam.domain.lan.LanServerConfig

/**
 * 网络资源 tab 行型纯模型文件（M9 Task 5 Minor 清偿：自 ResourceRowView.kt 独立成文件——
 * 模型本体纯 Kotlin 零 Android import JVM 可测（ResourceRowModelTest ground truth 单一钉面）；
 * 文案双通道的 [ResourceRowModel.Texts.from] 资源构造例外带 Context/R——运行时唯一文案源
 * 惯例沿袭，与 ResourceRowView.kt 原单文件时代同构）。
 */

/**
 * 两路发现扫描态（M9 §2.3 D6-e「发现双头保留」沿 M3 §4.1「分区卡显示扫描态」）：
 * [Idle]=未在扫且零发现（分区折叠）；[Scanning]=扫描窗内（found=已到候选数——渐进上屏
 * 期间文案恒「正在搜索…」）；[Done]=窗收尾（found=N →「发现 N 台」；found=0 与 Idle 同
 * folds）。
 */
sealed class DiscoveryState {
    object Idle : DiscoveryState()

    data class Scanning(val found: Int) : DiscoveryState()

    data class Done(val found: Int) : DiscoveryState()
}

/**
 * 网络资源 tab 行型纯模型（M3-W2 Task 3 平移面 + **M9 Task 5 修订**：SETUP 行退役——
 * L4 设置入口移交第一排设置按钮，spec §0.3 L4/§2.3）：行序/分区折叠/发现行去重/扫描态
 * 文案/预填判定的单一所有权（ServerListState 同构——行序 SERVER* → ADD → DLNA 分区 →
 * SMB 分区；去重=DLNA 按 UDN、SMB guest/预填按 host:port、同端点 Guest 优先于预填，
 * M2 语义零变更）。
 *
 * RTSP 分型：SERVER 行 [ResourceRowModel.Row.Server.directPlay]=true（protocol==RTSP）
 * ——OK=直接播放（W3 T6 语义，无浏览语义），视图层按此分派；富卡渲染=D6-o chips 子集
 * （视图层职责，模型不涉）。
 *
 * 纯 Kotlin 零 Android import（JVM 可测——ResourceRowModelTest ground truth）；文案经
 * [ResourceRowModel.Texts] 注入（ServerListState 本地化边界同款），DEFAULTS 与
 * strings.xml m3_res_* 逐字一致（双通道惯例：测试钉默认模板，View 渲染走
 * [ResourceRowModel.Texts.from] 资源构造——运行时唯一文案源，键不落死键）。
 */
class ResourceRowModel private constructor(val rows: List<Row>) {

    /** 行型（M9 Task 5 后七值：M2 Kind 七值——SETUP 已随 L4 退役移除）。 */
    enum class Kind {
        SERVER, ADD, DLNA_HEADER, DLNA_DEVICE, SMB_HEADER, SMB_GUEST, SMB_PREFILL,
    }

    /**
     * 富卡信息 chips 判据枚举（[chipDecisions] 产出；视图层按此映射文案+圆点色——
     * REACHABLE=青点/UNVERIFIED=灰点，其余无点）。
     */
    enum class ChipDecision {
        REACHABLE, UNVERIFIED, ITEMS, LAST_BROWSE, ANONYMOUS, CREDENTIAL, RESUME_COUNT,
    }

    /** 单行模型。[cfg] 供 SERVER/SMB_GUEST（disc- 临时配置）/DLNA_DEVICE（UI 本地 cfg）动作消费。 */
    sealed class Row {
        abstract val kind: Kind

        /** 在库服务器卡（ServerStore 持久配置）；[directPlay]=RTSP 型（OK=直接播放）。 */
        data class Server(val cfg: LanServerConfig, val directPlay: Boolean) : Row() {
            override val kind: Kind get() = Kind.SERVER
        }

        /** 添加服务器卡（OK=添加对话框——M3Dialogs.addServer 挂点）。 */
        object Add : Row() {
            override val kind: Kind get() = Kind.ADD
        }

        /** DLNA 分区头卡（text=扫描态文案：Scanning→「正在搜索…」/Done→「发现 N 台」）。 */
        data class DlnaHeader(val text: String) : Row() {
            override val kind: Kind get() = Kind.DLNA_HEADER
        }

        /** DLNA 发现设备卡（cfg=ui-dlna- UI 本地配置，host=描述 URL——不经 registry）。 */
        data class DlnaDevice(val cfg: LanServerConfig) : Row() {
            override val kind: Kind get() = Kind.DLNA_DEVICE
        }

        /** SMB 分区头卡（text=扫描态文案，同 [DlnaHeader] 流转）。 */
        data class SmbHeader(val text: String) : Row() {
            override val kind: Kind get() = Kind.SMB_HEADER
        }

        /** SMB guest 通行设备卡（cfg=registry `disc-` 临时配置——播放链 LanRuntime.resolve 命中）。 */
        data class SmbGuest(
            val cfg: LanServerConfig,
            /** 探测命中共享名（D-M10-4：OK 时弹共享选择）。 */
            val shares: List<String> = emptyList(),
        ) : Row() {
            override val kind: Kind get() = Kind.SMB_GUEST
        }

        /** SMB 预填卡（「IP · 需凭据」形态——OK=预填添加对话框）。 */
        data class SmbPrefill(val host: String, val port: Int) : Row() {
            override val kind: Kind get() = Kind.SMB_PREFILL
        }
    }

    /** DLNA 发现行输入（视图层从 DlnaDiscoveryAgent.DiscoveredDevice 映射——零 agent import）。 */
    data class DlnaDeviceInput(
        val udn: String,
        val friendlyName: String,
        val ip: String,
        val locationUrl: String,
        val controlUrl: String,
    )

    /** SMB guest 候选行输入（cfg 已入 LanSessionRegistry，`disc-` 临时 id——agent 契约）。 */
    data class SmbGuestInput(
        val host: String,
        val ip: String,
        val cfg: LanServerConfig,
        val shares: List<String> = emptyList(),
    )

    /** SMB 预填行输入（会话被拒或零命中——仅差凭据/共享名的存名主机）。 */
    data class SmbPrefillInput(val host: String, val port: Int)

    /** 扫描态/终态文案模板（调用方从 strings.xml 构造注入；DEFAULTS=测试钉面）。 */
    data class Texts(val dlnaScanning: String, val smbScanning: String, val foundN: String) {
        companion object {
            /** 与 values/strings.xml m3_res_scan_dlna/m3_res_scan_smb/m3_res_found 逐字一致。 */
            val DEFAULTS = Texts(
                dlnaScanning = "正在搜索 DLNA 设备…",
                smbScanning = "正在搜索 SMB 共享…",
                foundN = "发现 %1\$d 台",
            )

            /** 运行时文案源=D3 资源（values/ 中文直写）。 */
            fun from(context: Context) = Texts(
                dlnaScanning = context.getString(R.string.m3_res_scan_dlna),
                smbScanning = context.getString(R.string.m3_res_scan_smb),
                foundN = context.getString(R.string.m3_res_found),
            )
        }
    }

    companion object {

        /** 发现 DLNA 设备浏览用 UI 本地 id 前缀（不写 ServerStore/LanSessionRegistry——agent 契约，ServerListState 同值）。 */
        const val DLNA_DISC_ID_PREFIX = "ui-dlna-"

        /** 「可达」升格判定窗（spec §5：≤24h=可达青点，超时=灰「未验证」；边界=恰 24h 不达）。 */
        const val REACHABLE_WINDOW_MS = 24L * 60 * 60 * 1000

        /**
         * chips 真值纯判定（M9 Task 5 Minor 清偿：判据与文案解耦——本函数只产判据枚举，
         * 文案/圆点色映射归 ResourceRowView.chipsFor；零 Android 依赖，注入 [now] 禁
         * System.currentTimeMillis 直调不可测）：
         * 1. 可达/未验证——`lastSuccessAt ∈ (now-24h, now]`→REACHABLE；≤now-24h 或 =0→
         *    UNVERIFIED；**未来时标守卫（Task 1 ledger 转移消费面）**：>now 视同未验证；
         * 2. ITEMS——rootEntryCount≥0（-1=未知不渲染；0=事实态「空目录」渲染）；
         * 3. LAST_BROWSE——lastSuccessAt>0（相对时间分级/文案归视图，沿 m3_time_* 家族）；
         * 4. ANONYMOUS（anonymous 直取，D6-n）/CREDENTIAL（!anonymous && hasCred）互斥——
         *    非匿名且无凭据=两者皆不产出；
         * 5. RESUME_COUNT——resumeCount>0（continueCountFor LAN 过滤聚合值直传）。
         * RTSP 型（D6-o 子集）在视图层短路省略本函数——判据函数不涉协议分型。
         */
        fun chipDecisions(
            cfg: LanServerConfig,
            hasCred: Boolean,
            resumeCount: Int,
            now: Long,
        ): List<ChipDecision> {
            val out = ArrayList<ChipDecision>()
            val reachable = cfg.lastSuccessAt > now - REACHABLE_WINDOW_MS && cfg.lastSuccessAt <= now
            out += if (reachable) ChipDecision.REACHABLE else ChipDecision.UNVERIFIED
            if (cfg.rootEntryCount >= 0) out += ChipDecision.ITEMS
            if (cfg.lastSuccessAt > 0) out += ChipDecision.LAST_BROWSE
            if (cfg.anonymous) {
                out += ChipDecision.ANONYMOUS
            } else if (hasCred) {
                out += ChipDecision.CREDENTIAL
            }
            if (resumeCount > 0) out += ChipDecision.RESUME_COUNT
            return out
        }

        /**
         * 组装行型序列：SERVER* → ADD → DLNA 分区（扫描中恒展开；收尾有设备才展开，
         * 头卡=扫描态文案）→ SMB 分区（同折叠规则；guest 行先于预填行）。
         * （M9 Task 5：原 SETUP 恒尾行随 L4 退役移除。）
         */
        fun of(
            servers: List<LanServerConfig>,
            dlnaState: DiscoveryState,
            dlnaDevices: List<DlnaDeviceInput> = emptyList(),
            smbState: DiscoveryState,
            smbGuests: List<SmbGuestInput> = emptyList(),
            smbPrefills: List<SmbPrefillInput> = emptyList(),
            texts: Texts = Texts.DEFAULTS,
        ): ResourceRowModel {
            val rows = ArrayList<Row>()
            rows += servers.map { cfg ->
                Row.Server(cfg, directPlay = cfg.protocol == LanProtocol.RTSP)
            }
            rows += Row.Add
            if (sectionVisible(dlnaState)) {
                rows += Row.DlnaHeader(headerText(dlnaState, texts.dlnaScanning, texts.foundN))
                for (d in dedupeDlna(dlnaDevices)) {
                    rows += Row.DlnaDevice(
                        // DLNA 手动形态存储映射：完整描述 URL 存 host、port 强制 0（domain init 校验）
                        LanServerConfig(
                            id = DLNA_DISC_ID_PREFIX + d.udn,
                            protocol = LanProtocol.DLNA,
                            host = d.locationUrl,
                            displayName = d.friendlyName,
                        ),
                    )
                }
            }
            val guests = dedupeGuests(smbGuests)
            // 同 host:port 同时出现 Guest 与预填 → Guest 优先（可播候选语义优先于预填引导）
            val prefills = dedupePrefills(smbPrefills)
                .filter { p -> guests.none { g -> g.host == p.host && g.cfg.port == p.port } }
            val smbHasCandidates = guests.isNotEmpty() || prefills.isNotEmpty()
            if (sectionVisible(smbState) || smbHasCandidates) {
                rows += Row.SmbHeader(headerText(smbState, texts.smbScanning, texts.foundN))
                for (g in guests) rows += Row.SmbGuest(g.cfg, g.shares)
                for (p in prefills) rows += Row.SmbPrefill(p.host, p.port)
            }
            return ResourceRowModel(rows)
        }

        /** 分区可见性：扫描中恒展开（头卡显示扫描态）；收尾零命中/Idle 折叠。 */
        private fun sectionVisible(state: DiscoveryState): Boolean = when (state) {
            is DiscoveryState.Idle -> false
            is DiscoveryState.Scanning -> true
            is DiscoveryState.Done -> state.found > 0
        }

        /** 头卡文案：Scanning→「正在搜索…」；Done→「发现 N 台」（Idle 不可达——已折叠，防御回落计数文案）。 */
        private fun headerText(state: DiscoveryState, scanning: String, foundN: String): String = when (state) {
            is DiscoveryState.Scanning -> scanning
            is DiscoveryState.Done -> String.format(foundN, state.found)
            is DiscoveryState.Idle -> String.format(foundN, 0)
        }

        /** DLNA 行按 UDN 去重（保首个出现序——重扫边界重复投递兜底，ServerListState 平移）。 */
        private fun dedupeDlna(devices: List<DlnaDeviceInput>): List<DlnaDeviceInput> {
            val seen = LinkedHashMap<String, DlnaDeviceInput>()
            for (d in devices) {
                if (d.udn !in seen) seen[d.udn] = d
            }
            return seen.values.toList()
        }

        /** guest 行按 host:port 去重（重扫产出新 disc- 条目共存——同主机新旧快照收敛一行）。 */
        private fun dedupeGuests(guests: List<SmbGuestInput>): List<SmbGuestInput> {
            val seen = LinkedHashSet<String>()
            val out = ArrayList<SmbGuestInput>()
            for (g in guests) {
                val host = g.cfg.host.ifBlank { g.host }
                if (seen.add("$host:${g.cfg.port}")) out += g
            }
            return out
        }

        /** 预填行按 host:port 去重（ServerListState 平移）。 */
        private fun dedupePrefills(prefills: List<SmbPrefillInput>): List<SmbPrefillInput> {
            val seen = LinkedHashSet<String>()
            val out = ArrayList<SmbPrefillInput>()
            for (p in prefills) {
                if (seen.add("${p.host}:${p.port}")) out += p
            }
            return out
        }
    }
}

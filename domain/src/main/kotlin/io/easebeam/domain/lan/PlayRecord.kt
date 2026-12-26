package io.easebeam.domain.lan

import java.util.Locale

/**
 * 播放历史单条记录（M2-W5 历史与断点续播，设计 §3.6 完整版 C；W5 Task 1）——纯模型，
 * 零 IO 零 Android 依赖；持久化（Room play_record 单表）由 W5 T2 承接，本类只钉
 * 身份字段语义与策略口径的事实源。
 *
 * **双身份模型**：LAN 投屏有持久身份（[serverId]+[pathOrUri] 稳定可续播）；
 * PUSH 推送无持久身份（[serverId] 无持久 ID 语义，W5 T3 起存来源标签
 * "cast"/"dlna:<名>"/"disc:<名>"——消费契约见 app 侧 RecordContext.forPlay 与计划
 * Task 5），身份退化为 [displayTitle]+[pathOrUri]
 * ——标题改名即视为新条目（诚实语义，取舍披露见 [PlayRecordPolicy.identityKey]）。
 *
 * 字段口径：
 * - [id]：持久层自增主键占位（domain 侧默认 0=未持久化；策略函数不读它）；
 * - [identityType]：LAN（局域网投屏）/ PUSH（外部推送），决定 [PlayRecordPolicy.identityKey] 取哪对字段；
 * - [serverId]：LAN=持久 serverId；PUSH=来源标签（"cast"/"dlna:<名>"/"disc:<名>"，
 *   无持久 ID 语义——身份键不读它，见 [PlayRecordPolicy.identityKey]）；
 * - [pathOrUri]：LAN=lan:// 内 path；DLNA 手动输入=objectPath；PUSH=http(s) URL；
 * - [lastResUrl]：DLNA 降级重开键（服务端原生 res URL，绕过两级解析直达）；
 *   非 DLNA 来源恒空串（W5 后续 task 消费）；
 * - [displayTitle]：展示标题（历史页 UI 面；PUSH 身份键的组成字段）；
 * - [positionMs]：上次看到的位置（**看到全片第几分钟口径**，非会话时长；可超
 *   durationMs 不钳制——90% 续播门兜底，>100% 呈现归 T5 UI；
 *   [PlayRecordPolicy.shouldRecord]/[PlayRecordPolicy.shouldResume] 的事实源）；
 * - [durationMs]：媒体时长，<=0=未知/直播（续播门一律 false 的防卫口径）；
 * - [lastPlayedAt]：epoch ms，历史 LRU 排序键（W5 持久层消费）；
 * - [videoMime]：视频 MIME，空串=未知。
 */
data class PlayRecord(
    val id: Long = 0,
    val identityType: IdentityType,     // LAN | PUSH 双身份（键面字段选择见 identityKey）
    val serverId: String,               // LAN=持久 serverId；PUSH=来源标签（身份键不读）
    val pathOrUri: String,              // LAN=lan:// 内 path；DLNA 手动=objectPath；PUSH=http(s) URL
    val lastResUrl: String,             // DLNA 降级重开键；非 DLNA=""
    val displayTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val lastPlayedAt: Long,             // epoch ms
    val videoMime: String,              // 空=未知
) {
    /** 记录身份来源：LAN=局域网投屏（有持久身份）；PUSH=外部推送（无持久身份） */
    enum class IdentityType { LAN, PUSH }
}

/**
 * 播放历史纯策略函数（设计 §3.6 完整版 C；W5 Task 1）——模式同 M1 SeekStepPolicy：
 * 纯函数零 IO，判定与写入收口在本对象，调用方不自行复算（见 [nextPosition] 收口契约）。
 *
 * **身份键（[identityKey]）**：两段以 `\n` 分隔拼接防歧义——serverId/path/title 含
 * 空格或冒号不碰撞（以 `:` 拼接则 `("a:b","c")` 与 `("a","b:c")` 同为 `a:b:c`，
 * `\n` 分隔下必异）。LAN=`serverId\npathOrUri`（serverId+path 稳定可续播：同
 * 服务器同文件=同一内容）；PUSH=`displayTitle\npathOrUri`——**取舍披露**：PUSH 无
 * 持久身份（推送方无稳定 ID 可依），title+url 是可得的最强身份；标题改名即键变=
 * 新条目，不与旧条目静默合并（诚实语义：与其错误续播到改名后的另一内容，不如如实
 * 出现新条目）。**残余边界披露**：字段自身含 `
` 仍可跨字段碰撞（serverId="a
b"+
 * path="c" 与 serverId="a"+path="b
c" 同键）——可达性近零（serverId 为生成 ID、
 * path/URL 无裸换行；仅 PUSH 标题理论可含），T6 ①席 I-1 在案。类型字段 [PlayRecord.IdentityType] 不入键（两身份字段对天然不同，
 * 键内不再编码类型冗余位）。
 *
 * **落库门（[shouldRecord]）**：**positionMs 口径**——看到全片第几分钟 >= 5 分钟才
 * 落/续写，非会话播放时长（计划钉面：点开 4 分钟即关、看的是片头 4 分钟，不该
 * 入历史；与「断点」语义一致——记录的是内容位置不是使用行为）。
 *
 * **续播门（[shouldResume]）**：三重条件短路——`shouldRecord(positionMs)`（>=落库
 * 阈，thresholdMs 与 [shouldRecord] 同参透传——正式阈 5 分钟；debug overlay 短阈
 * 见该函数 KDoc，T7 fix r1，顺带拦下 positionMs=0「仅开头」）；`durationMs > 0`
 * （时长未知/直播一律 false，防除零）；`positionMs < durationMs * RESUME_MAX_RATIO`
 * （**严格小于** 90%：等于 90% 即视为看完，不再门自动续播）。
 *
 * **位置回退收口（[shouldAdvance]/[nextPosition]）**（重审 R3 P3-4）：新位置 >=
 * 旧位置判前进可续写；新位置 < 旧位置判回退（典型=从头重看：位置保留旧值、仅
 * lastPlayedAt 时间照常更新）。[nextPosition] 是收口函数
 * （`shouldAdvance ? newPlayedMs : old.positionMs`）——**调用方永远写 nextPosition
 * 的返回值、不自行判回退**，回退规则只在此处一处生效。
 */
object PlayRecordPolicy {

    /** 落/续写阈值：positionMs >= 3 秒才落记录（[shouldRecord] 口径事实源；debug/release 统一） */
    const val RECORD_THRESHOLD_MS: Long = 3_000L

    /** 续播门阈值：positionMs >= 5 秒才自动跳转断点（[shouldResume] 口径事实源） */
    const val RESUME_THRESHOLD_MS: Long = 5_000L

    /** 续播门比例上限：positionMs 严格小于 durationMs 的 90% 才门自动续播 */
    const val RESUME_MAX_RATIO: Double = 0.90           // <90% 才门自动续播

    /** 历史 LRU 上限：持久层裁剪口径（W5 T2 消费），domain 钉常量事实源 */
    const val HISTORY_LIMIT: Int = 200                  // LRU 上限

    /**
     * 身份键（通用规则，非任何单一 sender 专用）：LAN=`serverId\npathOrUri`；
     * **PUSH=`displayTitle\npathOrUri 去查询串`**（D-M10-2 真机裁决 2026-12-13，
     * 取代旧 `title\nurl 全文`）。
     *
     * 通用原则——推流 URL 各段的身份稳定性分层：
     * - **易变段（不入身份）**：scheme/host（CDN/代理端点随会话轮换）、query
     *   （签名/expire/token 等会话参数）——同一内容每次投屏都会变，入键则恒新条目
     *   （真机实拍「同片两条记录」根因）+封面缓存随键 miss 重抓（「封面加载慢」同根因）；
     * - **稳定段（入身份）**：path=内容寻址本体（视频文件路径/内容 id），同内容重投
     *   恒同、异内容恒异——`substringBefore('?')` 取 path。
     *
     * 用户裁决补充：「不能仅以 title 判定」——一批同名 01.mp4 内容各异，path 位
     * 保证同名异片各自成条；title 位保证 sender 改推流端点时仍可归并。
     * 已知取舍（如实披露）：①同片异清晰度重投（path 含清晰度码）仍是新条目；
     * ②sender path 本身含会话 token 的极罕见推流退化为不去重——均诚实降级，
     * 不做启发式猜测。键仅用于历史条目归并比对，不含 [PlayRecord.IdentityType]
     * 冗余位。
     */
    fun identityKey(r: PlayRecord): String = when (r.identityType) {
        PlayRecord.IdentityType.LAN -> "${r.serverId}\n${r.pathOrUri}"
        PlayRecord.IdentityType.PUSH -> "${r.displayTitle}\n${stablePushPath(r.pathOrUri)}"
    }

    /**
     * 落库门：playedMs >= [thresholdMs]（positionMs 口径，非会话时长）。
     *
     * **默认参=既有正式阈**（[RECORD_THRESHOLD_MS]）——既有单测与全部调用方零改动
     * 零行为影响（Kotlin 默认参编译期落点在调用侧，纯函数判定只比较入参）。
     * 可选 [thresholdMs] 为 app 侧 debug overlay 用途预留（W5 T7 E2E）：debug 构建
     * 传短阈值使 40s 级 mock 短视频可过落库门（免等 5 分钟），release 路径不传参
     * 恒走默认值——正式阈 5 分钟与 [shouldResume] 90% 门均不变。
     */
    fun shouldRecord(playedMs: Long, thresholdMs: Long = RECORD_THRESHOLD_MS): Boolean =
        playedMs >= thresholdMs

    /**
     * 续播门：>=落库阈（[thresholdMs]，与 [shouldRecord] 同参透传） &&
     * durationMs>0（未知/直播防卫） && 严格小于 90%（=90% 视为看完）。
     *
     * **默认参=既有正式阈**（[RECORD_THRESHOLD_MS]，T7 fix r1 补默认参——①席 C 级
     * 发现修复：内嵌 shouldRecord 单参调用恒绑正式阈，debug 短阈落库后重进续播门
     * 恒 false→resume window 永不输出的结构性必挂面）；debug overlay（app 侧
     * resumeStartMsOf）传短阈使 10s 级 debug 记录可过续播门，release 路径不传参
     * 恒走默认值零行为影响（既有 domain 单测零改动）。
     */
    fun shouldResume(r: PlayRecord, thresholdMs: Long = RESUME_THRESHOLD_MS): Boolean =
        shouldRecord(r.positionMs, thresholdMs) && r.durationMs > 0 &&
            r.positionMs < r.durationMs * RESUME_MAX_RATIO

    /**
     * PUSH 稳定 path 提取（D-M10-2 通用规则）：scheme/host/query/fragment 均为会话
     * 易变段不入身份，取 scheme 后首个 `/` 起的 path 本体；无 scheme 的裸 path 原样
     * 返回（防御面，不猜协议）。domain 纯 Kotlin 无 Android Uri——手写轻量提取。
     */
    private fun stablePushPath(uri: String): String {
        val noQueryFragment = uri.substringBefore('?').substringBefore('#')
        val schemeIdx = noQueryFragment.indexOf("://")
        if (schemeIdx < 0) return noQueryFragment
        val afterScheme = noQueryFragment.substring(schemeIdx + 3)
        val slashIdx = afterScheme.indexOf('/')
        return if (slashIdx >= 0) afterScheme.substring(slashIdx) else noQueryFragment
    }

    /** 位置回退判定：newPlayedMs >= 旧 positionMs 判前进（回退=从头重看→false） */
    fun shouldAdvance(old: PlayRecord, newPlayedMs: Long): Boolean =
        newPlayedMs >= old.positionMs

    /**
     * 位置收口：前进取新位置、回退保留旧位置（仅更新时间语义）——调用方唯一写入口，
     * 不自行判回退（回退规则只在本处生效）。
     */
    fun nextPosition(old: PlayRecord, newPlayedMs: Long): Long =
        if (shouldAdvance(old, newPlayedMs)) newPlayedMs else old.positionMs

    /**
     * 位置展示格式化（W5 T4 续播 toast 消费；**取舍披露——展示格式策略归 domain**）：
     * 「看到第几分钟」的呈现口径与 [shouldRecord]/[shouldResume] 同属位置语义事实源，
     * 归 Policy 单点收口（app 侧不另起 util 复制秒换算），T4 续播 toast 与后续历史页
     * （T5）同用本函数，格式演进单点改。
     *
     * 形态钉面：`mm:ss`（分、秒各零填充两位，59_999ms→"00:59"）；≥1h 升 `h:mm:ss`
     * （小时不填充，3_600_000ms→"1:00:00"）。**floor 截断**：毫秒余数丢弃不进位
     * （断点时刻展示语义——毫秒精度起播点如实截断；59_999 形态钉面即反证进位不可取）。
     * 与 app 侧 PlayerActivity.formatHms（+500 四舍五入，进度条/总时长惯例）是两个
     * 独立消费面，刻意不共享实现（披露：语义不同——断点时刻截断 vs 进度展示取整），
     * 不互相牵制。负值防卫 [coerceAtLeast]（脏数据归 0 呈现）；Locale.US 固化拉丁
     * 数字（domain G-3 既有规矩，UpnpTime/DigestAuthCore 同款）。
     */
    fun formatPosition(ms: Long): String {
        val totalSec = ms.coerceAtLeast(0) / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }
}

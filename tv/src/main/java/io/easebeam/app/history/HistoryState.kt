package io.easebeam.app.history

import io.easebeam.domain.lan.PlayRecord

/**
 * 历史页列表态模型（W5 T5，设计 §4.7）：行内容四件（标题/来源标注/相对时间/迷你进度
 * 百分比）的纯函数收口——零 Android 依赖（now/ServerStore 查询结果一律注入），JVM 单测
 * 直测（HistoryStateTest）。渲染映射（分类→strings 模板）归 HistoryActivity，本文件不持
 * 资源引用。
 *
 * **来源标注三变体映射（计划钉死，读侧独立实现——写入侧参考=T3 [pushSourceLabel]）**：
 * - LAN（identityType=LAN）=`协议 · 服务器名`——ServerStore **进页时查一次**（不必每帧
 *   轮询），查询结果以 [LanServerInfo] 注入 [sourceLabelOf]；查不到（已删）=「已删除的
 *   服务器」（[HistorySourceLabel.LanDeleted]）。
 * - PUSH：serverId 列存来源标签（T3 起写入三形态）——`"cast"`→[HistorySourceLabel.PushCast]
 *   （「投屏」）；`"dlna:<name>"`→[HistorySourceLabel.PushDlna]（「DLNA · 设备名」）；
 *   `"disc:<host>"`→[HistorySourceLabel.PushDisc]（「SMB · 发现主机名」）。
 * - **畸形标签诚实回落（钉死披露）**：非三形态的标签（旧版本写入/手改 DB）→
 *   [HistorySourceLabel.PushRaw] 原样呈现写入内容，不臆造「未知来源」文案——显示侧对
 *   未知数据诚实的口径与 RecordContext 分型「内容仍起播、按标题+URL 诚实记录」同源；
 *   空标签同走 PushRaw（呈现为空标注行，不崩溃不遮蔽）。
 *
 * **相对时间分级（阈值钉死披露）**：`刚刚`（<1 分钟）/`N 分钟前`（<1 小时）/
 * `N 小时前`（<24 小时）/`昨天`（≥24h 且 <48h）/`N 天前`（≥48h）。**昨天=「满 24h 不满
 * 48h」的时长近似口径**（非历法日切——时区无关、纯函数零历法依赖；跨时区/夏令时语义
 * 漂移 ≤ 数小时的呈现误差，记忆性数据可接受）。未来时间戳（钟偏移）钳为 0 差=「刚刚」。
 *
 * **迷你进度条百分比**：`positionMs/durationMs` 百分比——duration<=0 → null（隐藏进度
 * 条，直播/未知时长）；position>duration → **钳 100**（呈现侧钳制，不改 domain——兑现
 * PlayRecord.kt:26「>100% 呈现归 T5 UI」移交）；position<0 → 钳 0（脏数据防卫）。
 */

/** LAN 行来源标注的已解析件（HistoryActivity 从 ServerStore.resolve/all 组装后注入） */
data class LanServerInfo(val protocolName: String, val serverName: String)

/** 行来源标注分类（五态+畸形回落，语义见文件头 KDoc；文本映射在 Activity 侧） */
sealed class HistorySourceLabel {
    /** LAN 且 ServerStore 查到：协议名+服务器名两件（模板拼接在 Activity 侧 strings） */
    data class LanServer(val protocolName: String, val serverName: String) : HistorySourceLabel()

    /** LAN 且查不到（已删服务器）→「已删除的服务器」灰字标注 */
    object LanDeleted : HistorySourceLabel()

    /** PUSH 投屏（"cast"）→「投屏」 */
    object PushCast : HistorySourceLabel()

    /** PUSH 发现 DLNA（"dlna:<name>"）→「DLNA · 设备名」 */
    data class PushDlna(val deviceName: String) : HistorySourceLabel()

    /** PUSH `disc-` SMB 发现源（"disc:<host>"）→「SMB · 发现主机名」 */
    data class PushDisc(val hostName: String) : HistorySourceLabel()

    /** 畸形/未知标签 → 原样呈现（诚实回落，钉死披露见文件头） */
    data class PushRaw(val raw: String) : HistorySourceLabel()
}

/** 相对时间分级（枚举+计件两段产出，文本模板在 Activity 侧 strings——双语各自自然表达） */
enum class RelativeGrade { JUST_NOW, MINUTES, HOURS, YESTERDAY, DAYS }

data class RelativeTime(val grade: RelativeGrade, val count: Int)

/**
 * 历史列表行（渲染直消费件）：[record]（含 DB id——删除/焦点记忆按 id 寻址）、
 * [source] 来源标注分类、[relative] 相对时间、[percent] 迷你进度百分比
 * （null=隐藏进度条与百分比文本，直播/未知时长）。
 */
data class HistoryRow(
    val record: PlayRecord,
    val source: HistorySourceLabel,
    val relative: RelativeTime,
    val percent: Int?,
)

/** PUSH 来源标签映射（读侧独立实现；三形态+畸形回落判据见文件头 KDoc）。 */
fun pushSourceKindOf(serverId: String): HistorySourceLabel = when {
    serverId == "cast" -> HistorySourceLabel.PushCast
    serverId.startsWith("dlna:") -> HistorySourceLabel.PushDlna(serverId.removePrefix("dlna:"))
    serverId.startsWith("disc:") -> HistorySourceLabel.PushDisc(serverId.removePrefix("disc:"))
    else -> HistorySourceLabel.PushRaw(serverId)
}

/**
 * 行来源标注映射：LAN 按 [lan] 注入件（null=ServerStore 查无=已删服务器）二分；
 * PUSH 走 [pushSourceKindOf]。[nowMs] 不参与来源标注（签名不含，时间归 [relativeTime]）。
 */
fun sourceLabelOf(record: PlayRecord, lan: LanServerInfo?): HistorySourceLabel =
    when (record.identityType) {
        PlayRecord.IdentityType.LAN ->
            if (lan == null) HistorySourceLabel.LanDeleted
            else HistorySourceLabel.LanServer(lan.protocolName, lan.serverName)
        PlayRecord.IdentityType.PUSH -> pushSourceKindOf(record.serverId)
    }

/** 一分钟/一小时/一天的毫秒数（[relativeTime] 分级阈值事实源） */
const val HISTORY_MINUTE_MS: Long = 60_000L
const val HISTORY_HOUR_MS: Long = 60 * HISTORY_MINUTE_MS
const val HISTORY_DAY_MS: Long = 24 * HISTORY_HOUR_MS

/**
 * 相对时间分级（阈值钉死见文件头 KDoc）：注入 [nowMs]（禁 System.currentTimeMillis
 * 直调不可测）；未来时间戳（mtime>now，钟偏移）钳 0 差=「刚刚」。
 */
fun relativeTime(mtimeMs: Long, nowMs: Long): RelativeTime {
    val diffMs = (nowMs - mtimeMs).coerceAtLeast(0L)
    return when {
        diffMs < HISTORY_MINUTE_MS -> RelativeTime(RelativeGrade.JUST_NOW, 0)
        diffMs < HISTORY_HOUR_MS -> RelativeTime(RelativeGrade.MINUTES, (diffMs / HISTORY_MINUTE_MS).toInt())
        diffMs < HISTORY_DAY_MS -> RelativeTime(RelativeGrade.HOURS, (diffMs / HISTORY_HOUR_MS).toInt())
        diffMs < 2 * HISTORY_DAY_MS -> RelativeTime(RelativeGrade.YESTERDAY, 0)
        else -> RelativeTime(RelativeGrade.DAYS, (diffMs / HISTORY_DAY_MS).toInt())
    }
}

/**
 * 迷你进度条百分比：duration<=0 → null（隐藏，直播/未知时长）；>100% 钳 100（呈现侧
 * 钳制——PlayRecord.kt:26 移交兑现）；负位置钳 0（脏数据防卫）。整数运算（浮点防
 * 精度边界漂移）。
 */
fun progressPercent(positionMs: Long, durationMs: Long): Int? =
    if (durationMs <= 0) {
        null
    } else {
        ((positionMs.coerceAtLeast(0) * 100) / durationMs).coerceIn(0, 100).toInt()
    }

/**
 * deferred 分流判据（T5 引入时为占位面，**T6 兑现为真实重开分流**，判据本体不变）：
 * PUSH 条目（重开=setUri 原样 URL）与 **LAN-DLNA 手动条目**（重开=两级解析受控 Browse，
 * §3.6 R2 P2-1）都走重开链（HistoryActivity.reopenDeferred 分流；外层已删红字分支
 * 先于本判据——判据顺序红线）。LAN-DLNA 判据=`lastResUrl` 非空——T3
 * [RecordContext.forPlay] DLNA 分支独有写入形态（lan:// 分支恒空串、PUSH 恒空串，
 * 见 forPlay 字段口径 KDoc）。
 */
fun isReopenDeferred(record: PlayRecord): Boolean =
    record.identityType == PlayRecord.IdentityType.PUSH || record.lastResUrl.isNotEmpty()

// ------------------------------------------------------------ T6 重开决策纯函数（零 Android 依赖，JVM 单测钉面）

/**
 * PUSH 重开失败文案分型（§3.6 P2-1 失败面）：按记录 serverId 列（PUSH 来源标签）前缀
 * 判别——`disc:` 标签（RecordContext KDoc：与 LanSessionRegistry `disc-` 临时 id 语义
 * 同源）与 `disc-` 前缀**两形态**都归 [PushReopenFailure.DiscExpired]（「发现的源已失效，
 * 请重新扫描」——复用既有键 lan_err_source_expired，§4.6② 语义同源）；其余
 * （"cast"/"dlna:<名>"/空串/畸形标签）一律兜底 [PushReopenFailure.SourceInvalid]
 * （「源地址已失效，请从手机重新投送」——新增键 history_source_invalid）。
 * 枚举→strings 模板映射归 HistoryActivity（本文件不持资源引用，文件头纪律）。
 */
enum class PushReopenFailure { DiscExpired, SourceInvalid }

/**
 * PUSH 重开失败分型判别（纯函数）：disc 家族前缀（存储标签 `disc:` / 临时会话 id
 * `disc-` 两形态）→ DiscExpired；其余含畸形/空标签兜底 SourceInvalid（诚实兜底口径
 * 与 [pushSourceKindOf] 畸形标签回落同源——不臆造第三种文案）。
 */
fun pushReopenFailureOf(serverId: String): PushReopenFailure =
    if (serverId.startsWith("disc:") || serverId.startsWith("disc-")) {
        PushReopenFailure.DiscExpired
    } else {
        PushReopenFailure.SourceInvalid
    }

/**
 * DLNA 两级解析决策收口（§3.6 R2 P2-1 三级链判别）：IO 面（①受控 Browse / ②降级直连
 * 探测）由调用侧在 daemon 线程执行后把结果注入本函数——判定与 IO 分离，本函数零 IO
 * 零 Android 依赖（JVM 单测钉面）：
 * - [browseResUrl] 非空 → [DlnaReopenAction.ResumeViaBrowse]（①续播语义：调用侧查
 *   resumeStartMsOf 自动续播+更新 last_res_url）；
 * - 否则 [fallbackReachable]==true 且 [lastResUrl] 非空 →
 *   [DlnaReopenAction.ResumeViaFallback]（②降级直连：**漂移语义=从头播放不报错**，
 *   不更新 last_res_url——last_res_url 即所用 URL 无更新语义）；
 * - 其余 → [DlnaReopenAction.Unavailable]（③「源已不可用，请重新浏览」）。
 *
 * [fallbackReachable] 三态：true=直连探测命中 / false=探测未命中 / null=未探测
 * （[lastResUrl] 空串无可探测——DLNA 手动记录恒非空，null 属脏数据防卫形态）。
 */
sealed class DlnaReopenAction {
    /** ①受控 Browse 重解析命中：[resUrl]=当前 res URL（续播+更新 last_res_url） */
    data class ResumeViaBrowse(val resUrl: String) : DlnaReopenAction()

    /** ②降级直连命中：[resUrl]=last_res_url（漂移语义=从头播放） */
    data class ResumeViaFallback(val resUrl: String) : DlnaReopenAction()

    /** ③仍失败：「源已不可用，请重新浏览」（§4.6① 类，归 lan_err_source_unavailable） */
    object Unavailable : DlnaReopenAction()
}

/** 三级链决策本体（判据钉面见 [DlnaReopenAction] KDoc）。 */
fun dlnaReopenAction(
    browseResUrl: String?,
    lastResUrl: String,
    fallbackReachable: Boolean?,
): DlnaReopenAction =
    when {
        !browseResUrl.isNullOrBlank() -> DlnaReopenAction.ResumeViaBrowse(browseResUrl)
        fallbackReachable == true && lastResUrl.isNotBlank() ->
            DlnaReopenAction.ResumeViaFallback(lastResUrl)
        else -> DlnaReopenAction.Unavailable
    }

// ------------------------------------------------------------ T6.5 LAN 历史续播字幕补拉（纯函数钉面，零 Android 依赖）

/**
 * lan:// 历史续播的字幕装载路径推导（T6.5，设计 §3.6 P3-3 主文兑现）：记录 pathOrUri
 * （lan:// 内**根相对全路径**——LanUri.decode 取段，与 NetworkActivity.playLanUri 的
 * encode 输入同源口径）拆为 SubtitleLoadContext 两件：
 * - [Pair.first]=videoName（SubtitleMatcher 输入）：最后一段（`substringAfterLast('/')`）；
 * - [Pair.second]=currentPath（视频所在目录浏览路径）：去尾段
 *   （`substringBeforeLast('/', "")`）——**""=根**（SubtitleLoader 补拉契约 KDoc 认此
 *   口径：文件协议=share/export 内相对路径、WEBDAV=目录相对栈值）。无斜杠形态=根级
 *   文件，currentPath 自然落 ""。
 *
 * WEBDAV 组合语义（核对披露，补拉路径成立性）：补拉 `list(cfg, currentPath)` 收到的
 * 是 browse 态同形的目录栈值 → PropfindParser 剥 selfHref 产目录相对条目（C2）→
 * 下载路径组合只在 SubtitleLoader 内 lanEntryAbsolutePath 一处完成——「电影/电影/
 * x.srt」双叠栈 404 形态无发生点（条目 path 自 list 原样带出，中间无第二处改写）。
 * 畸形输入不抛：空串 → `(""，"")`，Loader 匹配无输入自然空表（诚实降级仅内嵌轨）。
 */
fun splitPathForSubtitles(path: String): Pair<String, String> =
    path.substringAfterLast('/') to path.substringBeforeLast('/', "")

/**
 * 行模型构造（渲染前一次性组装）：[lan] 为该记录 serverId 的 ServerStore 查询结果
 * （LAN 记录传 null=已删；PUSH 记录传什么都被忽略），[nowMs] 注入当前时刻。
 */
fun buildRow(record: PlayRecord, lan: LanServerInfo?, nowMs: Long): HistoryRow = HistoryRow(
    record = record,
    source = sourceLabelOf(record, lan),
    relative = relativeTime(record.lastPlayedAt, nowMs),
    percent = progressPercent(record.positionMs, record.durationMs),
)

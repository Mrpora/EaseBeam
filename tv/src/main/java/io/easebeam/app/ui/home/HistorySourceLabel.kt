package io.easebeam.app.ui.home

import android.content.Context
import io.easebeam.app.R
import io.easebeam.app.history.HistorySourceLabel
import io.easebeam.app.history.RelativeTime

/**
 * 五态来源标注+畸形标签→人话文案纯映射（M3-W2 Task 2 Step 1，spec §4.1「来源标注五态
 * +PushRaw 全承接」）：ground truth=`io.easebeam.app.history.HistoryState` sealed 实码
 * （本文件只消费不复制——sealed 判别与 PushRaw 诚实回落语义零搬迁零重写），文案对照 M2
 * 语义（values-zh history_source_* / history_time_* 逐字承接；M3 页恒中文按 D3 直写
 * values/ m3_ 键，不再建 values-zh 对应）。
 *
 * **双通道**（StatusBarView.Templates 同款惯例）：纯映射走 JVM 可测默认模板
 * （[SourceLabelTemplates.DEFAULTS]，与 strings.xml 的 m3_source_* 与 m3_time_* 逐字一致，
 * 漂移由 HistorySourceLabelTest ground truth 断言+W4 出口截图核对兜底）；View 渲染经
 * [SourceLabelTemplates.from] 读资源（运行时唯一文案源，键不落死键）。文件名按 plan
 * Files 钉面（HistorySourceLabel.kt）落 ui/home 包；包内与 history 包同名 sealed 无
 * 冲突（import 全限定，映射器命名 [SourceLabelText] 避免同包同名遮蔽）。
 */

/** 五态标注+相对时间的文案模板（lan 两 %s 占位；dlna/disc 各一 %s；时间五级）。 */
data class SourceLabelTemplates(
    val lan: String,
    val deleted: String,
    val cast: String,
    val dlna: String,
    val disc: String,
    val justNow: String,
    val minutes: String,
    val hours: String,
    val yesterday: String,
    val days: String,
) {
    companion object {
        /** 与 values/strings.xml m3_source_* / m3_time_* 逐字一致（spec §4.1 五态文案）。 */
        val DEFAULTS = SourceLabelTemplates(
            lan = "%1\$s · %2\$s",
            deleted = "已删除的服务器",
            cast = "投屏",
            dlna = "DLNA · %1\$s",
            disc = "SMB · %1\$s",
            justNow = "刚刚",
            minutes = "%1\$d 分钟前",
            hours = "%1\$d 小时前",
            yesterday = "昨天",
            days = "%1\$d 天前",
        )

        /** 运行时文案源=D3 资源（values/ 中文直写）。 */
        fun from(context: Context) = SourceLabelTemplates(
            lan = context.getString(R.string.m3_source_lan),
            deleted = context.getString(R.string.m3_source_deleted),
            cast = context.getString(R.string.m3_source_cast),
            dlna = context.getString(R.string.m3_source_dlna),
            disc = context.getString(R.string.m3_source_disc),
            justNow = context.getString(R.string.m3_time_just_now),
            minutes = context.getString(R.string.m3_time_minutes),
            hours = context.getString(R.string.m3_time_hours),
            yesterday = context.getString(R.string.m3_time_yesterday),
            days = context.getString(R.string.m3_time_days),
        )
    }
}

/** 标注渲染件：[text]=人话文案；[error]=true→红字（m3_error）——LanDeleted 红字标注面 */
data class SourceLabelView(val text: String, val error: Boolean)

/** 五态+畸形标签映射本体（plan Step 1 钉面；文案判别子=sealed 类型，不重复实现分型）。 */
object SourceLabelText {

    /**
     * 五态映射（plan 钉面例证）：LanServer=「协议 · 服务器名」；LanDeleted=「已删除的
     * 服务器」+红字标注（error=true——卡片 meta 红字，OK 压下另有红字引导，文案归
     * RecentRowView 的 m3_hint_server_deleted）；PushCast=「投屏」；PushDlna=「DLNA ·
     * 设备名」；PushDisc=「SMB · 发现主机名」；PushRaw=原样字符串（畸形标签诚实回落，
     * 空标签呈现为空标注行——HistoryState KDoc 钉死，不臆造「未知来源」）。
     */
    fun of(
        label: HistorySourceLabel,
        tpl: SourceLabelTemplates = SourceLabelTemplates.DEFAULTS,
    ): SourceLabelView = when (label) {
        is HistorySourceLabel.LanServer ->
            SourceLabelView(String.format(tpl.lan, label.protocolName, label.serverName), error = false)
        HistorySourceLabel.LanDeleted ->
            SourceLabelView(tpl.deleted, error = true)
        HistorySourceLabel.PushCast ->
            SourceLabelView(tpl.cast, error = false)
        is HistorySourceLabel.PushDlna ->
            SourceLabelView(String.format(tpl.dlna, label.deviceName), error = false)
        is HistorySourceLabel.PushDisc ->
            SourceLabelView(String.format(tpl.disc, label.hostName), error = false)
        is HistorySourceLabel.PushRaw ->
            SourceLabelView(label.raw, error = false)
    }

    /** 相对时间五级中文文案（HistoryState.relativeTime 分级结果→meta 行时间段）。 */
    fun timeText(rt: RelativeTime, tpl: SourceLabelTemplates = SourceLabelTemplates.DEFAULTS): String =
        when (rt.grade) {
            io.easebeam.app.history.RelativeGrade.JUST_NOW -> tpl.justNow
            io.easebeam.app.history.RelativeGrade.MINUTES -> String.format(tpl.minutes, rt.count)
            io.easebeam.app.history.RelativeGrade.HOURS -> String.format(tpl.hours, rt.count)
            io.easebeam.app.history.RelativeGrade.YESTERDAY -> tpl.yesterday
            io.easebeam.app.history.RelativeGrade.DAYS -> String.format(tpl.days, rt.count)
        }
}

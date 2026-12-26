package io.easebeam.app.ui.player

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.PanelTrackSections
import io.easebeam.app.PlayerActivity
import io.easebeam.app.Prefs
import io.easebeam.app.R

/**
 * 播放页抽屉「字幕 / 音轨」分区构建（阶段 0 共享外壳，spec D3 / §2.3 / §3.4）。
 *
 * 负责：字幕分区（关闭字幕 + 外挂/内嵌字幕轨，含 compat 后端清单与 `PanelTrackSections`
 * 外挂/内嵌判别）、音轨分区（含 compat 后端清单），以及字幕/音轨选择动作
 * （`TrackSelectionParameters` override / compat 重建会话），选择后经 [onRowsChanged]
 * 通知宿主重建行并保焦。行/分区标样式由宿主 [PlayerDrawer] 提供；轨快照取自
 * `player.currentTracks`（[playerProvider]），compat 清单取自 [portProvider]。
 *
 * 迁移来源均为 `PlayerActivity` 原实现（逐字保留文本/dp/颜色/时序）：
 * `buildPanelRows` 的字幕/音轨分区、`selectTextTrack/disableSubtitles/selectAudioTrack`、
 * `externalTrackLabel/langLabel/trackLabel/languageLabel` 与挂载快照字段。
 */
class TrackSectionBuilder(
    private val activity: PlayerActivity,
    private val portProvider: () -> ExoPlayerPort?,
    private val playerProvider: () -> Player?,
    private val onRowsChanged: () -> Unit,
    private val onSubtitleStyleChanged: ((sp: Int, colorIndex: Int) -> Unit)? = null,
    private val onReloadSubtitles: (() -> Unit)? = null,
) {

    private val drawer: PlayerDrawer get() = activity.drawer

    /**
     * 外挂字幕挂载快照（语言表+所属播放 uri）：面板「外挂/内嵌」分区判别锚（T4 冒烟
     * 缺陷 B fix——原锚 Format.id 的 `ext:` 前缀在 media3 1.3.1 MergingMediaSource 合并
     * 时被改写为子源序号 `i:` 前缀（官方 Javadoc 明言），`startsWith("ext:")` 恒 false，
     * 弃字段锚改语言清单锚；判别纯函数见 [PanelTrackSections]）。uri 守卫：换源后旧
     * 快照失效（appendSubtitleSection 比对会话 uri，防旧挂载清单把新源内嵌轨误归外挂
     * 区）。写读均在主线程（onSubtitlePreloadDone 写 / appendSubtitleSection 读）。
     */
    private var attachedSubtitlesUri: String? = null
    private var attachedSubtitleLanguages: List<String?> = emptyList()

    /**
     * 主线程记录外挂字幕挂载快照（等价原 `onSubtitlePreloadDone` 写
     * `attachedSubtitlesUri`/`attachedSubtitleLanguages`；须在 `attachSubtitles` 前调用，
     * 使 attach 触发的 onTracksChanged 重建即可读）。
     */
    fun recordAttachedSubtitles(uri: String, languages: List<String?>) {
        attachedSubtitlesUri = uri
        attachedSubtitleLanguages = languages
    }

    /**
     * 追加字幕分区到 [content]（原 `buildPanelRows` 字幕分区逐字迁入）：分区标题 +
     * 关闭字幕行 + 外挂/内嵌字幕轨（compat 后端走 MKV 索引清单，Exo 轨组走
     * [PanelTrackSections] 语言清单判别）。
     *
     * [includeExternal]=false（A4 直播）：直播不支持外挂字幕附件，仅隐藏外挂入口与
     * 外挂分区；文本轨全部按内嵌字幕轨列出，其余行为不变。
     *
     * [withAdjusters]（ux 修复包 T5）：默认随 [includeExternal]（VOD 显示「字幕大小」/
     * 「字幕颜色」调节行；LIVE 默认不显示，零回归）。
     *
     * [containerized]（ux 修复包 T6，spec §3.4.2）：默认 true，将标题/关闭字幕/外挂与
     * 内嵌字幕轨/调节行包裹进同一不可聚焦圆角视觉容器，与音轨容器视觉分离且焦点代数不变。
     */
    fun appendSubtitleSection(
        content: LinearLayout,
        includeExternal: Boolean = true,
        withAdjusters: Boolean = includeExternal,
        containerized: Boolean = true,
    ) {
        val player = playerProvider() ?: return
        val target = if (containerized) {
            val topMarginDp = if (content.childCount > 0) {
                PlayerDrawer.PANEL_CONTAINER_GAP_DP
            } else {
                PlayerDrawer.PANEL_CONTAINER_FIRST_TOP_DP
            }
            drawer.sectionContainer(
                topMarginDp = topMarginDp,
                bottomMarginDp = PlayerDrawer.PANEL_CONTAINER_GAP_DP,
            ).also { content.addView(it) }
        } else {
            content
        }
        val titleView = if (containerized) {
            drawer.sectionTitle(
                activity.getString(R.string.m3_player_drawer_section_subtitle),
                topPadDp = PlayerDrawer.PANEL_CONTAINER_TITLE_TOP_DP,
                bottomPadDp = PlayerDrawer.PANEL_CONTAINER_TITLE_BOTTOM_DP,
            )
        } else {
            drawer.sectionTitle(activity.getString(R.string.m3_player_drawer_section_subtitle))
        }
        target.addView(titleView)
        val groups = player.currentTracks.groups
        val compatPort = portProvider()
        val compatSubtitles = compatPort?.compatSubtitleTracks()
        val textGroups = groups.filter { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
        val extGroups: List<Tracks.Group>
        val embeddedGroups: List<Tracks.Group>
        if (includeExternal) {
            // 换源守卫：挂载快照只对当时的播放 uri 有效（uri 不符→挂载清单按空表参与判别）
            val mountedLanguages =
                if (activity.sessionUri == attachedSubtitlesUri) attachedSubtitleLanguages else emptyList()
            val externalIndices =
                PanelTrackSections.externalTextTrackIndices(
                    textGroups.map { it.getTrackFormat(0).language },
                    mountedLanguages,
                )
            extGroups = textGroups.filterIndexed { index, _ -> index in externalIndices }
            embeddedGroups = textGroups.filterIndexed { index, _ -> index !in externalIndices }
        } else {
            extGroups = emptyList()
            embeddedGroups = textGroups
        }
        val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        // 关闭字幕（§4.7「关闭字幕 / 外挂字幕轨 / 内嵌字幕轨」）：选中判据=textDisabled
        // （关闭态即上次显式选择，stop 后 TrackSelectionParameters 仍留存→IDLE 态「保持
        // 上次选择」）或「字幕开启但无任何轨实际选中」的病态兜底。T4 冒烟瑕疵修：
        // 原 `textGroups.none{...}` 无 isNotEmpty 门槛，IDLE/STOPPED（textGroups 空）恒真
        // → 「✓ Turn off」恒亮。
        val offSelected = if (compatPort != null && compatSubtitles != null) {
            compatPort.compatSelectedSubtitleTrack() < 0
        } else {
            textDisabled ||
                (textGroups.isNotEmpty() && textGroups.none { it.isTrackSelected(0) })
        }
        val offRow = drawer.panelRow(activity.getString(R.string.panel_disable_subtitles), offSelected) {
            if (compatPort != null && compatSubtitles != null) {
                compatPort.selectCompatSubtitleTrack(-1)
                onRowsChanged()
            } else {
                disableSubtitles()
            }
        }
        target.addView(offRow)

        fun subSectionTitle(label: String): View = if (containerized) {
            drawer.sectionTitle(
                label,
                topPadDp = PlayerDrawer.PANEL_CONTAINER_SUBTITLE_TOP_DP,
                bottomPadDp = PlayerDrawer.PANEL_CONTAINER_SUBTITLE_BOTTOM_DP,
            )
        } else {
            drawer.sectionTitle(label)
        }

        fun sectionInfo(label: String): View = if (containerized) {
            drawer.infoLine(label, verticalPadDp = PlayerDrawer.PANEL_CONTAINER_INFO_PAD_V_DP)
        } else {
            drawer.infoLine(label)
        }

        if (compatPort != null && compatSubtitles != null) {
            // 兼容解码后端：内嵌字幕轨清单来自 MKV 索引；切换/关闭走后端重建会话（分片头只带所选轨）
            if (compatSubtitles.isEmpty()) {
                target.addView(sectionInfo(activity.getString(R.string.panel_no_subtitle)))
            } else {
                val sel = compatPort.compatSelectedSubtitleTrack()
                target.addView(subSectionTitle(activity.getString(R.string.panel_section_embedded)))
                compatSubtitles.forEach { t ->
                    val selected = t.index == sel
                    val label = t.name?.takeIf { it.isNotBlank() }
                        ?: t.language?.let { langLabel(it) }
                        ?: activity.getString(R.string.panel_track, t.index + 1)
                    val row = drawer.panelRow(label, selected) {
                        compatPort.selectCompatSubtitleTrack(t.index)
                        onRowsChanged()
                    }
                    target.addView(row)
                }
            }
        } else if (extGroups.isEmpty() && embeddedGroups.isEmpty()) {
            // §4.5：无字幕轨显示「无可用字幕轨」，仍列音轨
            target.addView(sectionInfo(activity.getString(R.string.panel_no_subtitle)))
        } else {
            if (extGroups.isNotEmpty()) {
                target.addView(subSectionTitle(activity.getString(R.string.panel_section_ext)))
                extGroups.forEachIndexed { i, g ->
                    val selected = !textDisabled && g.isTrackSelected(0)
                    val row = drawer.panelRow(externalTrackLabel(g, i), selected) { selectTextTrack(g) }
                    target.addView(row)
                }
            }
            if (embeddedGroups.isNotEmpty()) {
                target.addView(subSectionTitle(activity.getString(R.string.panel_section_embedded)))
                embeddedGroups.forEachIndexed { i, g ->
                    val selected = !textDisabled && g.isTrackSelected(0)
                    val row = drawer.panelRow(trackLabel(g, i), selected) { selectTextTrack(g) }
                    target.addView(row)
                }
            }
        }
        if (withAdjusters) {
            appendSubtitleAdjusterRows(target)
            if (includeExternal) {
                target.addView(
                    drawer.panelRow(
                        text = activity.getString(R.string.m3_player_drawer_subtitle_reload),
                        selected = false,
                        trailingOverride = "",
                    ) {
                        onReloadSubtitles?.invoke()
                    },
                )
            }
        }
    }

    /** 追加「字幕大小」「字幕颜色」调节行（原地刷新+即时持久化+两路应用，不重建抽屉）。 */
    private fun appendSubtitleAdjusterRows(content: LinearLayout) {
        val prefs = Prefs(activity)
        var sizeRow: View? = null
        sizeRow = drawer.adjusterRow(
            label = activity.getString(R.string.subtitle_size_label),
            valueText = prefs.subtitleTextSp.toString(),
        ) { delta ->
            val nextSp = SubtitleStyles.stepTextSp(prefs.subtitleTextSp, delta)
            prefs.subtitleTextSp = nextSp
            sizeRow?.let { PlayerDrawer.setAdjusterValue(it, nextSp.toString()) }
            onSubtitleStyleChanged?.invoke(nextSp, prefs.subtitleColorIndex)
        }
        content.addView(sizeRow)

        var colorRow: View? = null
        colorRow = drawer.adjusterRow(
            label = activity.getString(R.string.subtitle_color_label),
            valueText = activity.getString(SubtitleStyles.labelResFor(prefs.subtitleColorIndex)),
        ) { delta ->
            val nextIndex = SubtitleStyles.cycleColorIndex(prefs.subtitleColorIndex, delta)
            prefs.subtitleColorIndex = nextIndex
            colorRow?.let {
                PlayerDrawer.setAdjusterValue(it, activity.getString(SubtitleStyles.labelResFor(nextIndex)))
            }
            onSubtitleStyleChanged?.invoke(prefs.subtitleTextSp, nextIndex)
        }
        content.addView(colorRow)
    }

    /**
     * 追加音轨分区到 [content]（原 `buildPanelRows` 音轨分区逐字迁入；无「关闭音轨」项）。
     *
     * [containerized]（ux 修复包 T6，spec §3.4.2）：默认 true，包裹进独立的不可聚焦音轨
     * 圆角容器，紧随字幕容器之后。
     */
    fun appendAudioSection(
        content: LinearLayout,
        containerized: Boolean = true,
    ) {
        val player = playerProvider() ?: return
        val target = if (containerized) {
            val prevBottomMargin = if (content.childCount > 0) {
                (content.getChildAt(content.childCount - 1).layoutParams as? ViewGroup.MarginLayoutParams)
                    ?.bottomMargin ?: 0
            } else {
                0
            }
            val topMarginDp = when {
                content.childCount == 0 -> PlayerDrawer.PANEL_CONTAINER_FIRST_TOP_DP
                prevBottomMargin > 0 -> 0
                else -> PlayerDrawer.PANEL_CONTAINER_GAP_DP
            }
            drawer.sectionContainer(topMarginDp = topMarginDp, bottomMarginDp = 0)
                .also { content.addView(it) }
        } else {
            content
        }
        val titleView = if (containerized) {
            drawer.sectionTitle(
                activity.getString(R.string.panel_section_audio),
                topPadDp = PlayerDrawer.PANEL_CONTAINER_TITLE_TOP_DP,
                bottomPadDp = PlayerDrawer.PANEL_CONTAINER_TITLE_BOTTOM_DP,
            )
        } else {
            drawer.sectionTitle(activity.getString(R.string.panel_section_audio))
        }
        target.addView(titleView)
        val compatPort = portProvider()
        val compatAudio = compatPort?.compatAudioTracks()
        if (compatPort != null && compatAudio != null) {
            // 兼容解码后端（D-M10-12/13）：音轨清单来自后端 MKV 索引；切换走后端重建会话
            if (compatAudio.isEmpty()) {
                val info = if (containerized) {
                    drawer.infoLine(
                        activity.getString(R.string.panel_no_audio),
                        verticalPadDp = PlayerDrawer.PANEL_CONTAINER_INFO_PAD_V_DP,
                    )
                } else {
                    drawer.infoLine(activity.getString(R.string.panel_no_audio))
                }
                target.addView(info)
            } else {
                val sel = compatPort.compatSelectedAudioTrack()
                compatAudio.forEach { t ->
                    val selected = t.index == sel
                    val label = t.name?.takeIf { it.isNotBlank() }
                        ?: t.language?.let { langLabel(it) }
                        ?: activity.getString(R.string.panel_track, t.index + 1)
                    val row = drawer.panelRow(label, selected) {
                        compatPort.selectCompatAudioTrack(t.index)
                        onRowsChanged()
                    }
                    target.addView(row)
                }
            }
        } else {
            val audioGroups = player.currentTracks.groups.filter {
                it.type == C.TRACK_TYPE_AUDIO && it.length > 0
            }
            if (audioGroups.isEmpty()) {
                val info = if (containerized) {
                    drawer.infoLine(
                        activity.getString(R.string.panel_no_audio),
                        verticalPadDp = PlayerDrawer.PANEL_CONTAINER_INFO_PAD_V_DP,
                    )
                } else {
                    drawer.infoLine(activity.getString(R.string.panel_no_audio))
                }
                target.addView(info)
            } else {
                audioGroups.forEachIndexed { i, g ->
                    val selected = g.isTrackSelected(0)
                    val row = drawer.panelRow(trackLabel(g, i), selected) { selectAudioTrack(g) }
                    target.addView(row)
                }
            }
        }
    }

    // ------------------------------------------------------------ 轨选择（原 Activity 实现逐字迁入）

    /**
     * 字幕轨切换（外挂/内嵌同轨位三态互斥——override 指定具体轨组；M2 §4.5）。
     * API 口径（media3 1.3.1 TrackSelectionParameters.Builder）：无 setTrackTypeOverrides
     * 形态——用 clearOverridesOfType(同型清空)+setOverrideForType(设该轨组)组合达成
     * 「该轨位仅选中此轨」语义；setTrackTypeDisabled(false) 解除关闭态（关闭优先级
     * 高于 override，切换时必须双写）。
     */
    private fun selectTextTrack(group: Tracks.Group) {
        val p = playerProvider() ?: return
        // M12 U14 观测面：字幕轨切换日志（行为零改动）
        Log.i(TAG, "subtitle select: group=${group.mediaTrackGroup.id}")
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
        onRowsChanged() // 刷新选中标记；焦点随重建回落选中行（post 落焦）
    }

    /** 关闭字幕：TEXT 轨位 disabled + 清同型 override（双写卫生，防恢复选中态残留）。 */
    private fun disableSubtitles() {
        val p = playerProvider() ?: return
        Log.i(TAG, "subtitle off")
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        onRowsChanged()
    }

    /** 音轨切换（独立轨位——M2 §4.5「音轨独立轨位」；无「关闭音轨」项，设计中未钉）。 */
    private fun selectAudioTrack(group: Tracks.Group) {
        val p = playerProvider() ?: return
        Log.i(TAG, "audio select: group=${group.mediaTrackGroup.id}")
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
        onRowsChanged()
    }

    // ------------------------------------------------------------ 行标签（原 Activity 实现逐字迁入）

    /**
     * 外挂轨行标签：语言键显示（zho/eng 词典，双语 strings），无语言回落轨道号；W3 T3
     * 换装：徽标前缀「外挂 · 」并入行标签文本（spec §4.4 稿帧「外挂 · 中文/English」徽标
     * 形态——单 TextView 承载，buildPanelRows 调用点零变更；语言词典判定零变更，仅文本
     * 组合层）。词典空缺回落「轨道 N」同样带徽标前缀（无语言外挂轨的稿帧忠实形态）。
     */
    private fun externalTrackLabel(group: Tracks.Group, index: Int): String {
        val lang = group.getTrackFormat(0).language
        val base = when (lang?.lowercase()) {
            "zho", "zh" -> activity.getString(R.string.panel_lang_zho)
            "eng", "en" -> activity.getString(R.string.panel_lang_eng)
            else -> activity.getString(R.string.panel_track, index + 1)
        }
        return activity.getString(R.string.m3_player_panel_ext_badge, base)
    }

    /** 内嵌/音轨行标签：label 优先 → 语言 → 轨道号（§4.5「简体中文 (Track 3)」语义）。 */
    private fun langLabel(lang: String): String = when (lang.lowercase()) {
        "zho", "zh", "chi" -> activity.getString(R.string.panel_lang_zho)
        "eng", "en" -> activity.getString(R.string.panel_lang_eng)
        else -> activity.getString(R.string.panel_track, 1)
    }

    private fun trackLabel(group: Tracks.Group, index: Int): String {
        val f: Format = group.getTrackFormat(0)
        val label = f.label?.takeIf { it.isNotBlank() } ?: f.language?.let { languageLabel(it) }
        return label ?: activity.getString(R.string.panel_track, index + 1)
    }

    private fun languageLabel(lang: String): String? = when (lang.lowercase()) {
        "zho", "zh" -> activity.getString(R.string.panel_lang_zho)
        "eng", "en" -> activity.getString(R.string.panel_lang_eng)
        else -> null
    }

    private companion object {
        /** 沿用原 PlayerActivity 日志 tag（tools/m12_u_series.py 以 `PlayerActivity:*` 过滤）。 */
        private const val TAG = "PlayerActivity"
    }
}

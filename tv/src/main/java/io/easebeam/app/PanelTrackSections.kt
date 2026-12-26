package io.easebeam.app

/**
 * 字幕面板「外挂/内嵌」分区判别（T4 冒烟缺陷 B fix——纯 JVM 函数，无 android 依赖，
 * app 单测源集直测）。
 *
 * **判别锚（弃用声明+替代论证）**：原锚=文本轨 Format.id 的 `ext:` 前缀
 * （ExoPlayerPort SubtitleConfiguration setId 口径），但 media3 1.3.1
 * MergingMediaSource 会把 TrackGroup.id/Format.id 改写为子源序号 `i:` 前缀（官方
 * Javadoc 明言——外挂字幕源是子源 1..n，id 形如 `1:ext:0`），`startsWith("ext:")`
 * 恒 false（冒烟四轮 dump 一致：外挂轨全部误列 Embedded 区）。替代锚=**挂载语言
 * 清单比对**（输入=轨 language 序+挂载快照 language 序，后者由 PlayerActivity 在
 * attach 前快照并带播放 uri 守卫）。
 *
 * **算法**：归一化（小写 + zh→zho / en→eng 别名，与 PlayerActivity.languageLabel
 * 同口径——挂载侧原值与 Track 侧 media3 语言归一化可能一/三字母差异）后按多重集
 * 匹配，**从轨序队尾消耗**。队尾序依据=MergingMediaSource 组序（同官方 Javadoc/
 * 合并语义）：主源组在前、字幕子源按挂载序追加在尾，故外挂组恒位于文本组序列尾段。
 *
 * **所选键的唯一性论证**（KDoc 披露口径）：
 * - 外挂语言与内嵌语言无交集 → 语言键唯一，零歧义；
 * - 同语言碰撞（内嵌 zho + 外挂 zho；双外挂 zho + 单内嵌 zho）→ 由队尾序裁决：
 *   同语言桶消耗恒落在序列尾段=真实外挂组，队首留内嵌，与合并组序一致；
 * - null 语言（挂载侧文件名不可判语言 / 内嵌轨无语言标签）作为独立桶参与同规则，
 *   队尾序同样裁决内外混布；
 * - 已知边界（如实披露）：「外挂组在尾段」锚定 media3 1.3.1 合并语义，若未来
 *   升级把字幕组插到主源文本组之前则队尾序假设破坏——届时需重估锚点。
 *
 * 防御边界：挂载条数多于轨数（media ready 后正常不会发生）→ 消耗到队首为止，
 * 余量作废；挂载语言与轨语言对不上（陈旧快照漏网等病态）→ 宁归内嵌不误标外挂。
 */
object PanelTrackSections {

    /**
     * 外挂文本轨判别：返回被判定为「外挂」的轨下标集合（输入序即 textGroups 序）。
     * 不在集合内的文本轨归「内嵌」区。
     *
     * @param trackLanguages 各文本轨的 Format.language（可空，轨组序）
     * @param mountedLanguages 外挂挂载清单的 language（可空，挂载序——匹配与顺序无关，
     *   仅条数+语言值参与；顺序语义由队尾消耗规则承载）
     */
    fun externalTextTrackIndices(
        trackLanguages: List<String?>,
        mountedLanguages: List<String?>,
    ): Set<Int> {
        val remaining = HashMap<String?, Int>() // null 语言=独立桶（HashMap 允许 null 键）
        for (lang in mountedLanguages) remaining.merge(normalize(lang), 1, Int::plus)
        val external = HashSet<Int>()
        for (i in trackLanguages.indices.reversed()) {
            val key = normalize(trackLanguages[i])
            val count = remaining.getOrDefault(key, 0)
            if (count > 0) {
                external.add(i)
                remaining[key] = count - 1
            }
        }
        return external
    }

    /** 语言归一化：小写 + 常用一/二字母别名对齐（zh→zho、en→eng，languageLabel 同口径）。 */
    private fun normalize(language: String?): String? = when (language?.lowercase()) {
        null -> null
        "zh" -> "zho"
        "en" -> "eng"
        else -> language.lowercase()
    }
}

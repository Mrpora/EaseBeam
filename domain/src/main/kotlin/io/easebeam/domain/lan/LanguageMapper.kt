package io.easebeam.domain.lan

/**
 * 字幕文件名→BCP-47 语言子标签映射（设计 §3.4 language 词典映射一行；M2-W4 Task 1）
 * ——外挂轨标注 language 后 Media3 zho 偏好（ExoPlayerPort.setPreferredTextLanguages
 * 既有）自然选中，D-M2-5 默认选中口径由此成立。
 *
 * 词典（§3.4 原文口径）：zh/chs/sc/简/cht/tc/big5/繁→zho，eng/en→eng；未命中→null
 * （调用方不标 language）。注意 D-M2-5 匹配规则方案 B 的后缀词典（含 gb 等）属 W4
 * SubtitleMatcher 的**匹配面**（哪些文件算候选），彼处词典超集不回灌本映射——本类只
 * 负责 §3.4 的 language 标注。
 *
 * 取段规则：去掉最后一个 '.' 扩展名后，按非字母/非数字字符序列切段（点/下划线/连
 * 字符/空格/全角标点等均算分隔——`S01E01.chs.srt` 取到 chs 而非集数段），段与词典
 * 键全等比对（大小写不敏感，lowercase 为 locale 无关不变映射），从左到右首个命中即
 * 返回。两词典键在同名多段同时命中时按位置序（不做 zho 优先重排——单文件内语言双
 * 标注属罕见命名，Matcher 侧优先级排序承担跨文件选择）。
 */
object LanguageMapper {

    private val ZHO_KEYS = setOf("zh", "chs", "sc", "简", "cht", "tc", "big5", "繁")
    private val ENG_KEYS = setOf("eng", "en")

    fun map(fileName: String): String? {
        // 去最后一个 '.' 扩展名（与 VideoTypes.extOf 同口径：点开头隐藏文件/尾点不算）
        var base = fileName
        val dot = base.lastIndexOf('.')
        if (dot > 0 && dot < base.length - 1) base = base.substring(0, dot)
        // 非字母/非数字序列切段（\p{L} 含 CJK，\p{N} 含全角数字——全角标点为分隔）
        for (segment in base.split(Regex("[^\\p{L}\\p{N}]+"))) {
            if (segment.isEmpty()) continue
            val key = segment.lowercase()
            if (key in ZHO_KEYS) return "zho"
            if (key in ENG_KEYS) return "eng"
        }
        return null
    }
}

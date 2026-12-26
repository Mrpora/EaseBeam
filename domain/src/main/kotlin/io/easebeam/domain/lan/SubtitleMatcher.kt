package io.easebeam.domain.lan

/**
 * 外挂字幕匹配候选（D-M2-5 匹配产出；M2-W4 Task 2）。[fileName] 保留目录列表原名；
 * [language] 为 BCP-47 子标签（zho/eng 或 null）——T3 SubtitleLoader 据此标
 * SubtitleSpec.language，Media3 zho 偏好（M1 既有 setPreferredTextLanguages）自然
 * 完成默认选中（D-M2-5 默认选中口径，本匹配不改选中行为）。
 */
data class MatchedSubtitle(
    val fileName: String,
    val language: String?,
)

/**
 * 外挂字幕匹配纯逻辑（设计 §3.4 / D-M2-5 决策 B；M2-W4 Task 2）。
 *
 * **候选判定（匹配面）**：四格式字幕（.srt/.ass/.ssa/.vtt）且与视频「同名族」——
 * 候选名去扩展名后的段序列（[LanguageMapper] 同款切段口径）以视频名段序列为前缀
 * （大小写不敏感、分隔符归一）。`a.mp4`↔`a.srt`（同名精确）与 `a.mp4`↔`a.chs.srt`
 * （同名带语言段）均命中；不同 basename 的字幕不挂载（D-M2-5 方案 B「同 basename+
 * 语言后缀词典」原文口径——拒绝方案 C 的全目录误配语义）。
 *
 * **`sub` 差异披露**：[LanEntry.isSubtitle] 沿 W1 扩展名表超集含 `sub`，但匹配面=
 * 设计 §3.4 四格式——按 [VideoTypes.subtitleMime](`sub`)→null 的「非字幕候选」
 * 事实源语义排除（VideoTypes KDoc 既定披露，Global Constraints「sub 行按非字幕
 * 候选处理」落地）。
 *
 * **优先级（D-M2-5 方案 B）**：同名精确 > 中文轨 > 英文轨 > 其他（同名带词典未命中
 * 段，如 `a.S01E01.srt`）；同级按文件名字母序稳定。所有候选全部输出不截断（多字幕
 * 共存挂载），输出顺序即优先级顺序（T3 下载/T4 面板展示的消费面）。
 *
 * **language 标注**：优先复用 [LanguageMapper.map]（§3.4 词典，T1 钉面不动）；未
 * 命中落本匹配面扩展词典（[EXTENDED_ZHO_KEYS] KDoc）。两词典键集不相交，扩展不
 * 回灌 LanguageMapper（其 KDoc 钉定「词典超集不回灌本映射」边界——故复合段收编落
 * Matcher 侧而非 LanguageMapper 侧）。
 *
 * **Subs/ 子目录语义（§3.4 P3-4）**：本函数纯函数零 IO——[subsEntries] 由调用方
 * 传入（T3 SubtitleLoader 负责对 `Subs/` 目录的一次受控列表请求后并入，不递归）。
 * Subs/ 候选与同目录候选**同级参与**：同一匹配规则、同一优先级分层，无 Subs/ 加权
 * 或降权（设计未对 Subs/ 特殊分层，此为披露口径）——Emby 抽取轨式序号命名
 * （如 `2_chs.srt`）不属同名族，同样不命中。
 */
object SubtitleMatcher {

    /**
     * 匹配面扩展词典（[LanguageMapper] 词典超集、键集不相交；段全等比对、从左到右
     * 首个命中，同 LanguageMapper 口径）：
     * - `gb`：D-M2-5 方案 B 词典明列项，LanguageMapper KDoc 钉定其归 W4 本匹配面；
     * - 复合语言段：`Movie.简体&繁体.srt` 切段后为 `简体`/`繁体` 等多字段，全非
     *   LanguageMapper 单字/短码词典键（T1 ①席 I-2 移交）——按中文社区常见复合
     *   命名收编为 zho（简繁体/简中繁中/中字/双语等）；含英文的双语段（简英/中英
     *   等）含中文，默认选中面向 zho 偏好，同归 zho；纯英文复合段归 eng。
     *
     * 边界披露：段全等匹配沿 LanguageMapper 口径——连写复合段（如 `简繁双语` 整段）
     * 不命中，不 substring 展开（防误配；`简&繁` 因 `&` 为分隔符切段后走
     * LanguageMapper 单字键，不经本表）。
     */
    private val EXTENDED_ZHO_KEYS = setOf(
        "gb",
        "简体", "簡體", "繁体", "繁體",
        "简繁", "簡繁", "繁简", "繁簡",
        "简中", "簡中", "繁中", "中简", "中繁",
        "中字", "中文",
        "简英", "簡英", "繁英", "中英", "英中",
        "双语", "雙語",
    )
    private val EXTENDED_ENG_KEYS = setOf("英文", "英语", "英語")

    /** 非字母/非数字序列切段（同 [LanguageMapper]：`\p{L}` 含 CJK，全角标点为分隔） */
    private val SEG_SPLIT = Regex("[^\\p{L}\\p{N}]+")

    private const val TIER_SAME_NAME = 0
    private const val TIER_ZHO = 1
    private const val TIER_ENG = 2
    private const val TIER_OTHER = 3

    /**
     * 匹配 [videoName] 的外挂字幕候选，按优先级排序输出（同名 > 中文 > 英文 > 其他，
     * 同级字母序稳定）。无候选返回空表。
     */
    fun match(
        videoName: String,
        dirEntries: List<LanEntry>,
        subsEntries: List<LanEntry> = emptyList(),
    ): List<MatchedSubtitle> {
        val videoSegments = segments(videoName).map { it.lowercase() }
        // 空段序列守卫（T2 fix r1 ②M-2）：病态基名（不含任何字母/数字，如 `！！！.mkv`）
        // 会使 isFamily 前缀检查空真成立→目录内全部字幕过挂载——直接返回空表
        if (videoSegments.isEmpty()) return emptyList()
        data class Candidate(
            val fileName: String,
            val segments: List<String>,
            val language: String?,
            val tier: Int,
        )
        return (dirEntries + subsEntries)
            .filter { it.isSubtitle }
            // 匹配面=四格式：`sub` 系 W1 表超集，按 subtitleMime→null 非字幕候选语义排除
            .filter { VideoTypes.subtitleMime(it.name.substringAfterLast('.', "")) != null }
            .map { entry ->
                val segs = segments(entry.name).map { it.lowercase() }
                val language = resolveLanguage(entry.name)
                Candidate(entry.name, segs, language, tierOf(sameName = segs == videoSegments, language))
            }
            .filter { isFamily(videoSegments, it.segments) }
            .sortedWith(compareBy({ it.tier }, { it.fileName }))
            .map { MatchedSubtitle(it.fileName, it.language) }
    }

    /** 优先级分层（D-M2-5：同名 > 中文轨 > 英文轨 > 其他） */
    private fun tierOf(sameName: Boolean, language: String?): Int = when {
        sameName -> TIER_SAME_NAME
        language == "zho" -> TIER_ZHO
        language == "eng" -> TIER_ENG
        else -> TIER_OTHER
    }

    /** 同名族：候选段序列以视频段序列为前缀（等长即同名精确；逐段比对非字符串前缀） */
    private fun isFamily(videoSegments: List<String>, candidateSegments: List<String>): Boolean {
        if (candidateSegments.size < videoSegments.size) return false
        for (i in videoSegments.indices) {
            if (candidateSegments[i] != videoSegments[i]) return false
        }
        return true
    }

    /** language 标注：LanguageMapper（§3.4 词典）优先，未命中落匹配面扩展词典。
     * 层间交互披露（T2 fix r1 ②M-1）：LM 对任意段全等命中即整体返回并遮蔽扩展词典——
     * `Movie.简体.en.srt`（LM 命中 en）→eng 层，而 `Movie.简体.xyz.srt`（LM 未命中落扩展）
     * →zho 层；同一「中文主+英文标注」语义两种分层系层序既定行为，KDoc 在案非缺陷。 */
    private fun resolveLanguage(fileName: String): String? {
        LanguageMapper.map(fileName)?.let { return it }
        for (segment in segments(fileName)) {
            val key = segment.lowercase()
            if (key in EXTENDED_ZHO_KEYS) return "zho"
            if (key in EXTENDED_ENG_KEYS) return "eng"
        }
        return null
    }

    /**
     * 去扩展名（与 [LanguageMapper]/[VideoTypes] 同口径：点开头隐藏文件/尾点不算）
     * 后切段，保留原名大小写（比较面各自 lowercase——locale 无关不变映射）。
     */
    private fun segments(fileName: String): List<String> {
        var base = fileName
        val dot = base.lastIndexOf('.')
        if (dot > 0 && dot < base.length - 1) base = base.substring(0, dot)
        return base.split(SEG_SPLIT).filter { it.isNotEmpty() }
    }
}

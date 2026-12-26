package io.easebeam.domain.lan

/**
 * 视频/字幕扩展名判定——单一事实源（spec §3.1；UI 图标、LanEntry 标记、
 * W4 SubtitleMatcher 字幕筛选用同一张表）。
 *
 * 判定规则：取最后一个 '.' 之后的扩展名，忽略大小写；无扩展名、点开头隐藏文件
 * （如 `.mkv`）与尾点（如 `a.`）不算。
 */
object VideoTypes {

    val VIDEO_EXTENSIONS: Set<String> = setOf(
        "mkv", "mp4", "avi", "wmv", "ts", "flv", "webm",
        "mov", "m4v", "mpg", "mpeg", "m2ts", "rmvb", "3gp", "vob", "ogv",
    )

    val SUBTITLE_EXTENSIONS: Set<String> = setOf("srt", "ass", "ssa", "vtt", "sub")

    val AUDIO_EXTENSIONS: Set<String> = setOf(
        "mp3", "flac", "m4a", "wav", "ogg", "aac", "wma", "opus",
        "ape", "wv", "tta", "alac", "mka", "amr",
    )

    val IMAGE_EXTENSIONS: Set<String> = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp",
    )

    val MARKDOWN_EXTENSIONS: Set<String> = setOf("md", "markdown")

    val PDF_EXTENSIONS: Set<String> = setOf("pdf")

    /**
     * Media3/ExoPlayer 1.3.1 原生无法解复用或常需外置解码包转封装的容器/音频扩展名。
     */
    val REMUX_EXTENSIONS: Set<String> = setOf("ape", "wv", "tta", "wma", "wmv", "asf", "avi")

    val TEXT_EXTENSIONS: Set<String> = setOf(
        "txt", "log", "json", "xml", "csv", "ini", "conf", "yaml", "yml", "nfo",
    )

    /** 扩展名（小写）；无扩展名/隐藏文件/尾点返回 null */
    private fun extOf(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return null
        return fileName.substring(dot + 1).lowercase()
    }

    fun extensionOf(fileName: String): String? = extOf(fileName)

    fun isVideo(fileName: String): Boolean = extOf(fileName) in VIDEO_EXTENSIONS

    fun isSubtitle(fileName: String): Boolean = extOf(fileName) in SUBTITLE_EXTENSIONS

    fun isAudio(fileName: String): Boolean = extOf(fileName) in AUDIO_EXTENSIONS

    fun isImage(fileName: String): Boolean = extOf(fileName) in IMAGE_EXTENSIONS

    fun isMarkdown(fileName: String): Boolean = extOf(fileName) in MARKDOWN_EXTENSIONS

    fun isPdf(fileName: String): Boolean = extOf(fileName) in PDF_EXTENSIONS

    fun isText(fileName: String): Boolean = extOf(fileName) in TEXT_EXTENSIONS

    fun needsRemux(fileNameOrUri: String): Boolean {
        val clean = fileNameOrUri.substringBefore('?').substringBefore('#')
        val ext = extOf(clean) ?: return false
        return ext in REMUX_EXTENSIONS
    }

    /**
     * 字幕扩展名→Media3 mimeType（设计 §3.4「mimeType 按扩展名表 VideoTypes」；
     * M2-W4 Task 1）：srt→application/x-subrip、vtt→text/vtt、ass/ssa→text/x-ssa，
     * 其余（含 `sub`）→null。入参不区分大小写（与 [extOf] 同口径）。
     *
     * **`sub` 差异披露**：[SUBTITLE_EXTENSIONS] 含 `sub` 系 W1 扩展名表超集（浏览
     * UI 图标/isSubtitle 候选判定沿用），但设计 §3.4 外挂支持格式仅四（.srt/.ass/
     * .ssa/.vtt），且 Media3 无 MicroDVD(.sub) parser——`sub` 无 mimeType 映射，
     * 下游（W4 Matcher/Loader）按非字幕候选处理；本表即四格式口径的事实源。
     */
    fun subtitleMime(ext: String): String? = when (ext.lowercase()) {
        "srt" -> "application/x-subrip"
        "vtt" -> "text/vtt"
        "ass", "ssa" -> "text/x-ssa"
        else -> null
    }
}

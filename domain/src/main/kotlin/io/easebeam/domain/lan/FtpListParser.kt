package io.easebeam.domain.lan

/**
 * FTP 目录行纯函数解析器（spec §3.1 FtpListParser 落位 / §5 FTP 行：MLSD 优先，
 * LIST 仅保证 unix/windows 主流格式，异型行跳过不崩溃）。app 层 FtpBrowser 把
 * MLSD/LIST 数据连接的原始文本行喂入本类，产出 [LanEntry]；行级失败一律返回空/
 * 跳过该行，绝不抛出（不可信服务器响应护栏，与 PropfindParser 同纪律）。
 *
 * **path 口径（与 SmbBrowser 同型，BrowseState.lanEntryAbsolutePath 的 FTP 行依据）**：
 * [parentPath] 为浏览侧目录路径（根为 `""`），条目 path = parentPath 拼名——
 * parentPath 为空 → path 即 name；否则 `"$parentPath/$name"`。rootPath（初始目录）
 * 子树前缀由调用方（FtpBrowser）对服务端指令叠加，不进本类（LanEntry.path 是
 * 浏览侧稳定身份，播放经 FtpBrowser.openStream 同键还原）。
 *
 * MLSD（RFC 3659 facts，优先路径）：
 * - 行形态 `fact=value;fact=value;... 名称`——facts 段与名称以**第一个空格**分隔，
 *   名称原样保留（含空格/中文）；
 * - type：file → 文件、dir → 目录（size 恒 0，SMB 同型）；cdir/pdir（`.`/`..`）、
 *   OS.unix=symlink 等未知/不可判定类型 → 跳过该行；
 * - size：十进制字节，缺失/非法/负值 → 0；modify：UTC `YYYYMMDDHHMMSS`（RFC 3659 允许
 *   降精度），≥8 位有效数字按日期起算，缺失/非法 → 0（确定性换算，无墙钟依赖）。
 *
 * LIST 兜底：
 * - **unix**（GNU `ls -l` 主流形态）：`权限 链数 属主 [组] 大小 月 日 (年|时:分) 名称`——
 *   以「月份名 + 1-2 位日 + (4 位年或 HH:MM)」三连 token 锚定日期列（左→右首个命中），
 *   size 取月份前一 token（缺失列的发行版形态自然兼容）；名称=日期列后余部原样
 *   （含空格）；年份缺失（近档时刻形态）→ mtime=0（不取墙钟，确定性）；`l` 首字符
 *   （符号链接）按文件处理并剥离 ` -> target` 尾巴——链接指向不可判定，按文件开
 *   失败时经 550 人话（指向目录的链接打开报「路径不存在」，可恢复）；权限串 <9 字符
 *   或非主流首字符 → 不判 unix，转 windows 形态再试；
 * - **windows（DOS/IIS）**：`MM-DD-[YY]YY HH:MM(AM|PM) (<DIR>|字节数) 名称`——2 位年
 *   视为 2000+；12AM→00 时、12PM→12 时；名称=尾部余部原样；
 * - 名称 `.`/`..`、空行、无法判定格式的异型行 → 跳过。
 *
 * 线程安全：无共享可变态（纯函数）。零 Android import（domain 纯净）。
 */
object FtpListParser {

    /** MLSD facts 行批量解析；异型行跳过（详见类 KDoc）。 */
    fun parseMlsd(lines: List<String>, parentPath: String): List<LanEntry> =
        lines.mapNotNull { parseMlsdLine(it, parentPath) }

    /** LIST 兜底批量解析（unix/windows 主流格式）；异型行跳过（详见类 KDoc）。 */
    fun parseList(lines: List<String>, parentPath: String): List<LanEntry> =
        lines.mapNotNull { parseListLine(it, parentPath) }

    // ------------------------------------------------------------ MLSD 单行

    private fun parseMlsdLine(line: String, parentPath: String): LanEntry? {
        val space = line.indexOf(' ')
        if (space <= 0) return null // 空行/无名称段（facts 与名称必须以空格分隔）
        val factsPart = line.substring(0, space)
        val name = line.substring(space + 1)
        if (name.isEmpty() || !factsPart.contains(';')) return null // 无名/无 facts 段
        var isDir: Boolean? = null
        var size = 0L
        var mtimeMs = 0L
        for (fact in factsPart.split(';')) {
            val eq = fact.indexOf('=')
            if (eq <= 0) continue // 单个畸形 fact 不株整行（type 缺失时整体仍会跳过）
            val key = fact.substring(0, eq).lowercase()
            val value = fact.substring(eq + 1)
            when (key) {
                "type" -> isDir = when (value.lowercase()) {
                    "file" -> false
                    "dir" -> true
                    else -> return null // cdir/pdir/symlink/未知类型：不可判定 → 跳过整行
                }
                "size" -> size = value.toLongOrNull()?.takeIf { it >= 0 } ?: 0L
                "modify" -> mtimeMs = mlsxTimeToEpochMs(value)
            }
        }
        val dir = isDir ?: return null // type fact 缺失/畸形 → 跳过
        return buildEntry(name, parentPath, isDir = dir, size = size, mtimeMs = mtimeMs)
    }

    /** MLSD modify 时间（UTC；RFC 3659 降精度允许）→ epoch ms。非法/精度不足 → 0。 */
    private fun mlsxTimeToEpochMs(value: String): Long {
        val digits = value.takeWhile { it.isDigit() }
        if (digits.length < 8) return 0L // 至少 YYYYMMDD
        return utcEpochMs(
            y = digits.substring(0, 4).toInt(),
            mo = segOr(digits, 4, 2, 1),
            d = segOr(digits, 6, 2, 1),
            h = segOr(digits, 8, 2, 0),
            mi = segOr(digits, 10, 2, 0),
            s = segOr(digits, 12, 2, 0),
        )
    }

    /** 取 digits[from, from+len) 数字段；越界/非法 → fallback。 */
    private fun segOr(digits: String, from: Int, len: Int, fallback: Int): Int =
        if (digits.length >= from + len) digits.substring(from, from + len).toIntOrNull() ?: fallback
        else fallback

    // ------------------------------------------------------------ LIST 单行（unix/windows）

    private fun parseListLine(line: String, parentPath: String): LanEntry? {
        if (line.isBlank()) return null
        return parseUnixLine(line, parentPath) ?: parseWindowsLine(line, parentPath)
    }

    /** unix `ls -l` 主流形态（细节与锚定规则见类 KDoc）。 */
    private fun parseUnixLine(line: String, parentPath: String): LanEntry? {
        val tokens = tokenize(line) // (text, startOffset) 对：名称段取原行余部保空格
        val perms = tokens.firstOrNull()?.text ?: return null
        if (perms.length < 9) return null // unix 权限串恒 ≥9 字符；过短即非本格式
        val first = perms[0]
        if (first !in "-dlbcpsDLBCPS") return null
        val isDir = first == 'd' || first == 'D'
        // 从第 2 个 token 起锚定「月 日 (年|时:分)」三连；月份前一 token 为 size
        for (i in 1 until tokens.size - 2) {
            val month = MONTHS[tokens[i].text.lowercase()] ?: continue
            val day = tokens[i + 1].text.toIntOrNull()
            if (day == null || day !in 1..31) continue
            val tail = tokens[i + 2].text
            val yearOrTime = tail.toIntOrNull()
            var nameOffset = tokens[i + 2].startOffset + tail.length
            var mtimeMs = 0L
            if (yearOrTime != null && yearOrTime in 1000..2999) {
                // "月 日 年"：日期取 00:00:00 UTC（确定性）
                mtimeMs = utcEpochMs(yearOrTime, month, day, 0, 0, 0)
                nameOffset = tokens.getOrNull(i + 3)?.startOffset ?: return null
            } else if (tail.length == 5 && tail[2] == ':') {
                // "月 日 时:分"：年内近档形态，年份缺失 → mtime=0（不取墙钟）
            } else {
                continue // 第三段既非年份也非时刻 → 不是日期三连，继续扫
            }
            val name = line.substring(nameOffset).trim()
            if (name.isEmpty() || name == "." || name == "..") return null
            val size = if (i >= 2) tokens[i - 1].text.toLongOrNull() ?: 0L else 0L
            return buildEntry(stripLinkTarget(name), parentPath, isDir, size, mtimeMs)
        }
        return null
    }

    /** 符号链接行剥离 " -> target" 尾巴（unix 兜底专用）。 */
    private fun stripLinkTarget(name: String): String {
        val arrow = name.indexOf(" -> ")
        return if (arrow > 0) name.substring(0, arrow).trim() else name
    }

    /** windows（DOS/IIS）形态：`MM-DD-[YY]YY HH:MM(AM|PM) (<DIR>|size) 名称`。 */
    private fun parseWindowsLine(line: String, parentPath: String): LanEntry? {
        val m = WINDOWS_REGEX.find(line.trim()) ?: return null
        val mo = m.groupValues[1].toInt()
        val d = m.groupValues[2].toInt()
        var y = m.groupValues[3].toInt()
        if (y < 100) y += 2000 // 2 位年 → 2000+（DOS/IIS 形态）
        val h = m.groupValues[4].toInt() % 12 + if (m.groupValues[6].equals("PM", true)) 12 else 0
        val mi = m.groupValues[5].toInt()
        val dirMarker = m.groupValues[7].equals("<DIR>", true)
        val name = m.groupValues[8].trim()
        if (mo !in 1..12 || d !in 1..31 || name.isEmpty() || name == "." || name == "..") return null
        val size = if (dirMarker) 0L else m.groupValues[7].toLongOrNull() ?: 0L
        return buildEntry(name, parentPath, isDir = dirMarker, size = size, mtimeMs = utcEpochMs(y, mo, d, h, mi, 0))
    }

    /** `月 日 时:分(AM|PM) (<DIR>|size) 名称`——12h 制（12AM→0、12PM→12 见调用侧）。 */
    private val WINDOWS_REGEX =
        Regex("""(\d{1,2})-(\d{1,2})-(\d{2,4})\s+(\d{1,2}):(\d{2})\s*(AM|PM)\s+(<DIR>|\d+)\s+(.*)""", RegexOption.IGNORE_CASE)

    /** 英文月份名 → 1..12（RFC LIST 用 C locale，英文月份为主流形态）。 */
    private val MONTHS = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
    )

    /** (文本, 原行起始偏移) 对：名称段按原行余部截取，保留内含空格原样。 */
    private data class Token(val text: String, val startOffset: Int)

    private fun tokenize(line: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < line.length) {
            while (i < line.length && line[i].isWhitespace()) i++
            if (i >= line.length) break
            val start = i
            while (i < line.length && !line[i].isWhitespace()) i++
            out.add(Token(line.substring(start, i), start))
        }
        return out
    }

    // ------------------------------------------------------------ 共用

    /** 条目组装：目录 size 恒 0；path=parentPath 拼名（口径见类 KDoc）。 */
    private fun buildEntry(name: String, parentPath: String, isDir: Boolean, size: Long, mtimeMs: Long): LanEntry =
        LanEntry(
            name = name,
            path = if (parentPath.isEmpty()) name else "$parentPath/$name",
            isDir = isDir,
            size = if (isDir) 0L else size,
            mtimeMs = mtimeMs,
        )

    /**
     * UTC 公历 → epoch ms（proleptic Gregorian days-from-civil 换算；无墙钟/无 locale
     * 依赖，线程安全）。非法月日（mo∉1..12 / d∉1..31）→ 0（调用侧未拦截的漏网形态）。
     */
    private fun isLeapYear(y: Int): Boolean =
        (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)

    private fun daysInMonth(y: Int, mo: Int): Int = when (mo) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(y)) 29 else 28
        else -> 0
    }

    private fun utcEpochMs(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long {
        if (y < 1970 || mo !in 1..12 || d !in 1..daysInMonth(y, mo) ||
            h !in 0..23 || mi !in 0..59 || s !in 0..59
        ) return 0L
        val yy = if (mo <= 2) y - 1 else y
        val era = (if (yy >= 0) yy else yy - 399) / 400
        val yoe = yy - era * 400
        val mp = (mo + 9) % 12 // Mar=0
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146097L + doe - 719468L
        return (days * 86400L + h * 3600L + mi * 60L + s) * 1000L
    }
}

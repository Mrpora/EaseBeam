package io.easebeam.app.ui.viewer

/**
 * 轻量纯 Kotlin Markdown 块级 + 行内解析器（零依赖、API 21 兼容、离线零外联）。
 *
 * 支持：
 * - 标题 `#`–`######`
 * - 段落、引用块 `>`、水平分割线 `---` / `***` / `___`
 * - 无序列表 `-` / `*` / `+`、有序列表 `1.`、任务列表 `- [x]` / `- [ ]`
 * - 围栏代码块（triple backticks / tildes）
 * - 管道表格 `| col | col |`
 * - 行内：`**bold**`、`*italic*`、`~~strike~~`、`` `code` ``、`[label](url)`（仅着色下划线，绝不外链打开）
 */
object MarkdownLite {

    sealed class Block {
        data class Heading(val level: Int, val spans: List<InlineSpan>) : Block()
        data class Paragraph(val spans: List<InlineSpan>) : Block()
        data class Quote(val lines: List<List<InlineSpan>>) : Block()
        data class CodeBlock(val language: String, val code: String) : Block()
        data class ListItem(
            val indentLevel: Int,
            val marker: String,
            val spans: List<InlineSpan>,
        ) : Block()
        data class Table(val headers: List<List<InlineSpan>>, val rows: List<List<List<InlineSpan>>>) : Block()
        object Rule : Block()
    }

    sealed class InlineSpan {
        data class Text(val value: String) : InlineSpan()
        data class Bold(val value: String) : InlineSpan()
        data class Italic(val value: String) : InlineSpan()
        data class BoldItalic(val value: String) : InlineSpan()
        data class Strike(val value: String) : InlineSpan()
        data class Code(val value: String) : InlineSpan()
        data class Link(val label: String) : InlineSpan()
    }

    private val HEADING_RE = Regex("^(#{1,6})\\s+(.*?)(?:\\s+#+)?\\s*$")
    private val RULE_RE = Regex("^ {0,3}(?:(\\*\\s*){3,}|(-\\s*){3,}|(_\\s*){3,})$")
    private val FENCE_RE = Regex("^ {0,3}(```+|~~~+)\\s*([A-Za-z0-9_+.-]*)\\s*$")
    private val TASK_RE = Regex("^(\\s*)[-*+]\\s+\\[([ xX])\\]\\s+(.*)$")
    private val BULLET_RE = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val ORDERED_RE = Regex("^(\\s*)(\\d+)\\.\\s+(.*)$")
    private val TABLE_SEP_RE = Regex("^\\s*\\|?(\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?\\s*$")

    fun parse(markdown: String): List<Block> {
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // 围栏代码块
            val fence = FENCE_RE.matchEntire(line)
            if (fence != null) {
                val marker = fence.groupValues[1]
                val fenceChar = marker[0]
                val fenceLen = marker.length
                val lang = fence.groupValues[2]
                val codeLines = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val endLine = lines[i].trim()
                    if (endLine.length >= fenceLen &&
                        endLine.all { it == fenceChar }
                    ) {
                        i++
                        break
                    }
                    codeLines.add(lines[i])
                    i++
                }
                blocks.add(Block.CodeBlock(lang, codeLines.joinToString("\n")))
                continue
            }

            // 标题
            val heading = HEADING_RE.matchEntire(line)
            if (heading != null) {
                blocks.add(Block.Heading(heading.groupValues[1].length, parseInline(heading.groupValues[2])))
                i++
                continue
            }

            // 分割线
            if (RULE_RE.matches(line)) {
                blocks.add(Block.Rule)
                i++
                continue
            }

            // 表格（header + separator）
            if (line.contains('|') && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1])) {
                val headers = splitTableRow(line).map { parseInline(it) }
                i += 2
                val rows = ArrayList<List<List<InlineSpan>>>()
                while (i < lines.size && lines[i].contains('|') && lines[i].trim().isNotEmpty()) {
                    rows.add(splitTableRow(lines[i]).map { parseInline(it) })
                    i++
                }
                blocks.add(Block.Table(headers, rows))
                continue
            }

            // 引用块
            if (trimmed.startsWith(">")) {
                val quoteLines = ArrayList<List<InlineSpan>>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    val body = lines[i].trim().removePrefix(">").removePrefix(" ")
                    quoteLines.add(parseInline(body))
                    i++
                }
                blocks.add(Block.Quote(quoteLines))
                continue
            }

            // 任务列表
            val task = TASK_RE.matchEntire(line)
            if (task != null) {
                val indent = task.groupValues[1].length / 2
                val checked = task.groupValues[2].equals("x", ignoreCase = true)
                blocks.add(Block.ListItem(indent, if (checked) "☑" else "☐", parseInline(task.groupValues[3])))
                i++
                continue
            }

            // 无序列表
            val bullet = BULLET_RE.matchEntire(line)
            if (bullet != null) {
                val indent = bullet.groupValues[1].length / 2
                blocks.add(Block.ListItem(indent, "•", parseInline(bullet.groupValues[2])))
                i++
                continue
            }

            // 有序列表
            val ordered = ORDERED_RE.matchEntire(line)
            if (ordered != null) {
                val indent = ordered.groupValues[1].length / 2
                blocks.add(Block.ListItem(indent, "${ordered.groupValues[2]}.", parseInline(ordered.groupValues[3])))
                i++
                continue
            }

            // 普通段落（合并连续普通行）
            val para = ArrayList<String>()
            while (i < lines.size) {
                val cur = lines[i]
                val curTrim = cur.trim()
                if (curTrim.isEmpty() ||
                    HEADING_RE.matches(cur) ||
                    RULE_RE.matches(cur) ||
                    FENCE_RE.matches(cur) ||
                    TASK_RE.matches(cur) ||
                    BULLET_RE.matches(cur) ||
                    ORDERED_RE.matches(cur) ||
                    curTrim.startsWith(">") ||
                    (cur.contains('|') && i + 1 < lines.size && TABLE_SEP_RE.matches(lines[i + 1]))
                ) {
                    break
                }
                para.add(curTrim)
                i++
            }
            blocks.add(Block.Paragraph(parseInline(para.joinToString(" "))))
        }
        return blocks
    }

    private fun splitTableRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|")) s = s.substring(0, s.length - 1)
        return s.split('|').map { it.trim() }
    }

    fun parseInline(input: String): List<InlineSpan> {
        val out = ArrayList<InlineSpan>()
        val plain = StringBuilder()
        fun flushPlain() {
            if (plain.isNotEmpty()) {
                out.add(InlineSpan.Text(plain.toString()))
                plain.setLength(0)
            }
        }
        var i = 0
        val n = input.length
        while (i < n) {
            val ch = input[i]
            // 行内代码
            if (ch == '`') {
                val end = input.indexOf('`', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    out.add(InlineSpan.Code(input.substring(i + 1, end)))
                    i = end + 1
                    continue
                }
            }
            // 图片或链接：![alt](url) / [label](url)（仅展示文字，绝不外链打开）
            if (ch == '!' && i + 1 < n && input[i + 1] == '[') {
                val closeBr = input.indexOf(']', i + 2)
                if (closeBr > i + 1 && closeBr + 1 < n && input[closeBr + 1] == '(') {
                    val closeParen = input.indexOf(')', closeBr + 2)
                    if (closeParen > closeBr + 1) {
                        flushPlain()
                        val alt = input.substring(i + 2, closeBr).ifBlank { "图片" }
                        out.add(InlineSpan.Link("[$alt]"))
                        i = closeParen + 1
                        continue
                    }
                }
            }
            if (ch == '[') {
                val closeBr = input.indexOf(']', i + 1)
                if (closeBr > i && closeBr + 1 < n && input[closeBr + 1] == '(') {
                    val closeParen = input.indexOf(')', closeBr + 2)
                    if (closeParen > closeBr + 1) {
                        flushPlain()
                        out.add(InlineSpan.Link(input.substring(i + 1, closeBr)))
                        i = closeParen + 1
                        continue
                    }
                }
            }
            // 粗斜体 ***text***
            if (input.startsWith("***", i)) {
                val end = input.indexOf("***", i + 3)
                if (end > i + 3) {
                    flushPlain()
                    out.add(InlineSpan.BoldItalic(input.substring(i + 3, end)))
                    i = end + 3
                    continue
                }
            }
            // 粗体 **text** 或 __text__
            if (input.startsWith("**", i)) {
                val end = input.indexOf("**", i + 2)
                if (end > i + 2) {
                    flushPlain()
                    out.add(InlineSpan.Bold(input.substring(i + 2, end)))
                    i = end + 2
                    continue
                }
            }
            if (input.startsWith("__", i)) {
                val end = input.indexOf("__", i + 2)
                if (end > i + 2) {
                    flushPlain()
                    out.add(InlineSpan.Bold(input.substring(i + 2, end)))
                    i = end + 2
                    continue
                }
            }
            // 删除线 ~~text~~
            if (input.startsWith("~~", i)) {
                val end = input.indexOf("~~", i + 2)
                if (end > i + 2) {
                    flushPlain()
                    out.add(InlineSpan.Strike(input.substring(i + 2, end)))
                    i = end + 2
                    continue
                }
            }
            // 斜体 *text* 或 _text_
            if (ch == '*' && i + 1 < n && input[i + 1] != ' ') {
                val end = input.indexOf('*', i + 1)
                if (end > i + 1 && input[end - 1] != ' ') {
                    flushPlain()
                    out.add(InlineSpan.Italic(input.substring(i + 1, end)))
                    i = end + 1
                    continue
                }
            }
            if (ch == '_' && i + 1 < n && input[i + 1] != ' ' && (i == 0 || !input[i - 1].isLetterOrDigit())) {
                val end = input.indexOf('_', i + 1)
                if (end > i + 1 && input[end - 1] != ' ' && (end + 1 == n || !input[end + 1].isLetterOrDigit())) {
                    flushPlain()
                    out.add(InlineSpan.Italic(input.substring(i + 1, end)))
                    i = end + 1
                    continue
                }
            }
            plain.append(ch)
            i++
        }
        flushPlain()
        return out
    }
}

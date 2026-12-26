package io.easebeam.app.compat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import androidx.annotation.RequiresApi
import io.easebeam.app.Prefs
import io.easebeam.app.lan.SubtitleLoader
import io.easebeam.app.ui.player.SubtitleStyles
import io.easebeam.domain.cast.SubtitleSpec
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/** 外挂字幕 cue（srt/vtt/ass 基础子集）。 */
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * 外挂字幕解析（D-M10-12/13）：StreamCompatPlayer 自绘覆盖层用，不依赖引擎字幕渲染。
 * 支持 .srt / .vtt / .ass/.ssa（Events 文本行）；解析失败返回空表（不阻断播放）。
 */
object SubtitleParser {

    private val BLANK_LINE_SPLIT = Regex("\\n\\s*\\n")
    private val HTML_TAG_REGEX = Regex("<[^>]+>")
    private val SRT_OVERRIDE_REGEX = Regex("\\{\\\\[^}]*\\}")
    private val ASS_OVERRIDE_REGEX = Regex("\\{[^}]*\\}")

    fun parse(content: String, extensionHint: String?): List<SubtitleCue> {
        val ext = extensionHint?.lowercase().orEmpty()
        val text = content.removePrefix("\uFEFF")
        return when {
            ext == "ass" || ext == "ssa" || text.contains("[Events]") -> parseAss(text)
            ext == "vtt" || text.trimStart().startsWith("WEBVTT") -> parseSrtLike(text, allowNoIndex = true)
            else -> parseSrtLike(text, allowNoIndex = false)
        }.filter { it.text.isNotBlank() && it.endMs > it.startMs }
            .sortedBy { it.startMs }
    }

    private val ALLOWED_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")

    /** 从 SubtitleSpec.uri（file URI 或本地路径）读取并解析；非法/越界/非字幕文件返回空表。 */
    fun load(uri: String, mimeType: String?): List<SubtitleCue> {
        return try {
            if (uri.isBlank() || uri.indexOf('\u0000') >= 0) return emptyList()
            val path = if (uri.contains("://") || uri.startsWith("file:", ignoreCase = true)) {
                val parsed = URI(uri)
                if (!parsed.scheme.equals("file", ignoreCase = true)) return emptyList()
                if (!parsed.authority.isNullOrEmpty()) return emptyList()
                File(parsed).absolutePath
            } else {
                uri
            }
            val f = File(path).canonicalFile
            val normPath = f.path.replace('\\', '/').lowercase()
            if (normPath.startsWith("/proc/") ||
                normPath.startsWith("/sys/") ||
                normPath.startsWith("/dev/") ||
                normPath.contains("/shared_prefs/") ||
                normPath.contains("/databases/")
            ) {
                return emptyList()
            }
            if (!f.isFile) return emptyList()
            if (f.length() > SubtitleLoader.MAX_SUBTITLE_BYTES) return emptyList()
            val ext = f.extension.lowercase().ifEmpty { mimeFrom(mimeType).orEmpty() }
            if (ext.isNotEmpty() && ext !in ALLOWED_EXTENSIONS) return emptyList()
            parse(f.readText(Charsets.UTF_8), ext.ifEmpty { null })
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun mimeFrom(mime: String?): String? = when (mime?.lowercase()) {
        "application/x-subrip", "text/srt" -> "srt"
        "text/vtt" -> "vtt"
        "text/x-ssa", "text/ass" -> "ass"
        else -> null
    }

    private fun parseSrtLike(text: String, allowNoIndex: Boolean): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val blocks = text.replace("\r\n", "\n").replace('\r', '\n').split(BLANK_LINE_SPLIT)
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            if (lines[0].startsWith("WEBVTT") || lines[0].startsWith("NOTE") || lines[0].startsWith("STYLE")) continue
            val tl = lines.indexOfFirst { it.contains("-->") }
            if (tl < 0) continue
            if (tl > 1) continue
            if (tl == 1 && !allowNoIndex && lines[0].toLongOrNull() == null) continue
            val parts = lines[tl].split("-->")
            if (parts.size < 2) continue
            val start = parseTime(parts[0].trim()) ?: continue
            val end = parseTime(parts[1].trim().substringBefore(' ')) ?: continue
            val body = lines.drop(tl + 1).joinToString("\n") { stripTags(it) }
            out.add(SubtitleCue(start, end, body.trim()))
        }
        return out
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        var inEvents = false
        var format: List<String>? = null
        for (raw in text.replace("\r\n", "\n").lines()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                format = line.substringAfter(':').split(',').map { it.trim().lowercase() }
            } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val fields = line.substringAfter(':').trim().split(',', limit = (format?.size ?: 10))
                val f = format ?: listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
                val si = f.indexOf("start")
                val ei = f.indexOf("end")
                val ti = f.indexOf("text").let { if (it < 0) fields.size - 1 else it }
                if (si < 0 || ei < 0 || ti >= fields.size) continue
                val start = parseTime(fields[si].trim()) ?: continue
                val end = parseTime(fields[ei].trim()) ?: continue
                val body = stripAss(fields[ti])
                out.add(SubtitleCue(start, end, body))
            }
        }
        return out
    }

    /** 解析 hh:mm:ss,mmm / h:mm:ss.cc / mm:ss.mmm 等。 */
    fun parseTime(s: String): Long? {
        val t = s.trim().replace(',', '.')
        if (t.isEmpty()) return null
        val parts = t.split(':')
        return try {
            when (parts.size) {
                3 -> {
                    val h = parts[0].toLong()
                    val m = parts[1].toLong()
                    val sec = parts[2].toDouble()
                    ((h * 3600 + m * 60) * 1000 + (sec * 1000).toLong())
                }
                2 -> {
                    val m = parts[0].toLong()
                    val sec = parts[1].toDouble()
                    (m * 60 * 1000 + (sec * 1000).toLong())
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun stripTags(s: String): String =
        s.replace(HTML_TAG_REGEX, "").replace(SRT_OVERRIDE_REGEX, "").replace("&nbsp;", " ")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").trim()

    private fun stripAss(s: String): String = s
        .replace(ASS_OVERRIDE_REGEX, "")
        .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        .trim()
}

/** 屏幕底部字幕覆盖层：无 cue 时不绘制、不拦截按键/焦点。 */
class SubtitleOverlayView(context: Context) : View(context) {

    private var cues: List<SubtitleCue> = emptyList()
    private var currentText: String = ""
    private var layoutCache: StaticLayout? = null
    private var layoutText: String = ""
    private var layoutWidth: Int = -1
    private val density = context.resources.displayMetrics.density
    private val textPaint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = android.graphics.Paint.Align.LEFT
        setShadowLayer(4f * density, 0f, 1f, Color.BLACK)
    }

    var currentTextSp: Int = Prefs.DEFAULT_SUBTITLE_TEXT_SP
        private set

    var currentTextColor: Int = SubtitleStyles.COLOR_WHITE
        private set

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val prefs = Prefs(context)
        applyStyle(prefs.subtitleTextSp, SubtitleStyles.colorFor(prefs.subtitleColorIndex))
    }

    /** 同步字幕字号（sp，钳制 14..40）与颜色，并保持黑色描边阴影。 */
    fun applyStyle(sp: Int, color: Int) {
        val safeSp = sp.coerceIn(Prefs.MIN_SUBTITLE_TEXT_SP, Prefs.MAX_SUBTITLE_TEXT_SP)
        currentTextSp = safeSp
        currentTextColor = color
        textPaint.color = color
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            safeSp.toFloat(),
            resources.displayMetrics,
        )
        textPaint.setShadowLayer(4f * density, 0f, 1f, Color.BLACK)
        layoutCache = null
        invalidate()
    }

    internal fun textPaintForTest(): TextPaint = textPaint

    fun setCues(list: List<SubtitleCue>) {
        cues = list
        currentText = ""
        invalidate()
    }

    fun updatePosition(positionMs: Long) {
        if (cues.isEmpty()) {
            if (currentText.isNotEmpty()) { currentText = ""; invalidate() }
            return
        }
        // 二分找第一个 start > position 的 cue，回看是否在区间内
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= positionMs) lo = mid + 1 else hi = mid
        }
        val text = if (lo > 0 && cues[lo - 1].endMs > positionMs) cues[lo - 1].text else ""
        if (text != currentText) {
            currentText = text
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val text = currentText
        if (text.isEmpty() || width <= 0) return
        val margin = (40f * density).toInt()
        val maxW = (width - margin * 2).coerceAtLeast(64)
        if (layoutCache == null || layoutText != text || layoutWidth != maxW) {
            layoutText = text
            layoutWidth = maxW
            layoutCache = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Api23StaticLayout.build(text, textPaint, maxW)
            } else {
                @Suppress("DEPRECATION")
                StaticLayout(text, textPaint, maxW, Layout.Alignment.ALIGN_CENTER, 1f, 0f, false)
            }
        }
        val l = layoutCache ?: return
        val bottom = height - (36f * density).toInt()
        canvas.save()
        canvas.translate(margin.toFloat(), (bottom - l.height).toFloat())
        l.draw(canvas)
        canvas.restore()
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private object Api23StaticLayout {
        fun build(text: String, textPaint: TextPaint, maxW: Int): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, textPaint, maxW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .build()
    }
}

/**
 * 后台外挂字幕解析器（ux 修复包 T10，spec §3.5.D.3）：
 * 将 [SubtitleParser.load] 的整文件 `readText` 与解析移至独立 `HandlerThread`（默认名
 * `subtitle-parse`），完成后通过主线程 [Handler] 投递 cues 到 [SubtitleOverlayView]。
 * 代数守卫丢弃过期解析结果；[release] 安全退出后台线程（`quitSafely`）。
 */
internal class SubtitleAsyncLoader(
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val loader: (List<SubtitleSpec>) -> List<SubtitleCue> = ::loadPreferredCues,
    private val threadName: String = "subtitle-parse",
) {
    private val gen = AtomicInteger(0)

    @Volatile
    private var released = false
    private var handlerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Synchronized
    private fun ensureWorker(): Handler? {
        if (released) return null
        workerHandler?.let { return it }
        val ht = HandlerThread(threadName).apply { start() }
        val h = Handler(ht.looper)
        handlerThread = ht
        workerHandler = h
        return h
    }

    /** 异步解析外挂字幕；新请求会作废未完成的旧请求。返回本次代数。 */
    fun loadAsync(
        subtitles: List<SubtitleSpec>,
        onParsed: (cues: List<SubtitleCue>, parseThread: Thread) -> Unit,
    ): Int {
        val myGen = gen.incrementAndGet()
        if (released) return myGen
        if (subtitles.isEmpty()) {
            val caller = Thread.currentThread()
            if (Looper.myLooper() == mainHandler.looper) {
                onParsed(emptyList(), caller)
            } else {
                mainHandler.post {
                    if (!released && myGen == gen.get()) onParsed(emptyList(), caller)
                }
            }
            return myGen
        }
        val worker = ensureWorker() ?: return myGen
        worker.removeCallbacksAndMessages(null)
        worker.post {
            if (released || myGen != gen.get()) return@post
            val parseThread = Thread.currentThread()
            val cues = loader(subtitles)
            if (released || myGen != gen.get()) return@post
            mainHandler.post {
                if (!released && myGen == gen.get()) {
                    onParsed(cues, parseThread)
                }
            }
        }
        return myGen
    }

    /** 作废进行中的解析请求（切源 / stop 时调用）。 */
    fun cancelPending() {
        gen.incrementAndGet()
        synchronized(this) {
            workerHandler?.removeCallbacksAndMessages(null)
        }
    }

    /** 释放并安全退出后台 HandlerThread（幂等）。 */
    fun release() {
        released = true
        gen.incrementAndGet()
        val ht: HandlerThread?
        synchronized(this) {
            workerHandler?.removeCallbacksAndMessages(null)
            workerHandler = null
            ht = handlerThread
            handlerThread = null
        }
        ht?.quitSafely()
    }

    companion object {
        /** 按中文优先顺序读取并解析首个非空外挂字幕（单点复用）。 */
        fun loadPreferredCues(list: List<SubtitleSpec>): List<SubtitleCue> {
            if (list.isEmpty()) return emptyList()
            val zh = list.filter {
                val l = it.language?.lowercase().orEmpty()
                l.startsWith("zh") || l.startsWith("zho") || l == "chi"
            }
            val ordered = zh + list.filterNot { it in zh }
            for (s in ordered) {
                val cues = SubtitleParser.load(s.uri, s.mimeType)
                if (cues.isNotEmpty()) return cues
            }
            return emptyList()
        }
    }
}

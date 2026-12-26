package io.easebeam.app.ui.viewer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.easebeam.app.ExoPlayerPort
import io.easebeam.app.R
import io.easebeam.app.lan.DlnaBrowser
import io.easebeam.app.lan.LanPlaybackWiring
import io.easebeam.app.ui.FormFactors
import io.easebeam.app.ui.M3Motion
import io.easebeam.app.ui.dp
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网非视频媒体查看器（TV 遥控友好、离线零外联、API 21 兼容）：
 * - [Mode.IMAGE]：双遍采样解码（防 96MB 堆 OOM），支持左右切图、OK 切换适应/放大、BACK 返回；
 * - [Mode.TEXT]：UTF-8 / GB18030 自动识别，1MB 上限防 OOM，支持上下滚动与翻页；
 * - [Mode.MARKDOWN]：纯 Kotlin 富文本解析渲染（标题/粗斜体/删除线/行内代码/代码块/引用/列表/表格/链接着色）。
 */
class MediaViewerActivity : Activity() {

    enum class Mode { IMAGE, TEXT, MARKDOWN, PDF }

    data class Item(
        val title: String,
        val uri: String,
        val isMonospace: Boolean = false,
    )

    data class Request(
        val mode: Mode,
        val items: List<Item>,
        val initialIndex: Int = 0,
    )

    private lateinit var root: FrameLayout
    private lateinit var header: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterView: TextView
    private lateinit var hintView: TextView
    private lateinit var statusView: TextView
    private lateinit var imageView: ImageView
    private lateinit var docScroll: ScrollView
    private lateinit var docContent: LinearLayout

    private var viewerRequest: Request? = null
    private var currentIndex: Int = 0
    private var zoomed: Boolean = false
    private var currentBitmap: Bitmap? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfFd: ParcelFileDescriptor? = null
    private var pdfFile: File? = null
    private var pdfPageIndex: Int = 0
    private var pdfPageCount: Int = 0
    private val loadGen = AtomicInteger(0)

    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val req = pendingRequest
        pendingRequest = null
        if (req == null || req.items.isEmpty()) {
            finish()
            return
        }
        viewerRequest = req
        currentIndex = req.initialIndex.coerceIn(0, req.items.lastIndex)
        buildViews(req.mode)
        setContentView(root)
        M3Motion.applyNavTransition(this, isEnter = true)
        loadCurrent()
    }

    override fun onDestroy() {
        destroyed = true
        loadGen.incrementAndGet()
        imageView.setImageDrawable(null)
        currentBitmap?.let { if (!it.isRecycled) it.recycle() }
        currentBitmap = null
        closePdf()
        super.onDestroy()
    }

    private fun closePdf() {
        runCatching { pdfRenderer?.close() }
        pdfRenderer = null
        runCatching { pdfFd?.close() }
        pdfFd = null
        pdfFile?.let { runCatching { it.delete() } }
        pdfFile = null
        pdfPageIndex = 0
        pdfPageCount = 0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val req = viewerRequest
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                finish()
                M3Motion.applyNavTransition(this, isEnter = false)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (req?.mode == Mode.IMAGE && req.items.size > 1) {
                stepImage(-1)
                return true
            } else if (req?.mode == Mode.PDF) {
                stepPdfPage(-1)
                return true
            } else if (req?.mode != Mode.IMAGE) {
                scrollByPage(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (req?.mode == Mode.IMAGE && req.items.size > 1) {
                stepImage(1)
                return true
            } else if (req?.mode == Mode.PDF) {
                stepPdfPage(1)
                return true
            } else if (req?.mode != Mode.IMAGE) {
                scrollByPage(1)
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP -> if (req?.mode == Mode.PDF) {
                stepPdfPage(-1)
                return true
            } else if (req?.mode != Mode.IMAGE) {
                scrollByPage(-1)
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN -> if (req?.mode == Mode.PDF) {
                stepPdfPage(1)
                return true
            } else if (req?.mode != Mode.IMAGE) {
                scrollByPage(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (req?.mode == Mode.IMAGE || req?.mode == Mode.PDF) {
                toggleImageZoom()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun buildViews(mode: Mode) {
        val ff = FormFactors.from(resources)
        val marginH = dp(ff.pageMarginDp)
        val marginV = dp(24)

        root = FrameLayout(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_bg))
        }

        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = if (mode == Mode.IMAGE || mode == Mode.PDF) View.VISIBLE else View.GONE
        }
        root.addView(imageView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        docContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(marginH, dp(88), marginH, dp(64))
        }
        docScroll = ScrollView(this).apply {
            visibility = if (mode == Mode.IMAGE || mode == Mode.PDF) View.GONE else View.VISIBLE
            isVerticalScrollBarEnabled = true
            isFocusable = true
            addView(docContent, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        root.addView(docScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        statusView = TextView(this, null, 0, R.style.M3Text_BodyL).apply {
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_secondary))
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(statusView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))

        titleView = TextView(this, null, 0, R.style.M3Text_BodyM).apply {
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_primary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        counterView = TextView(this, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_secondary))
            maxLines = 1
        }
        hintView = TextView(this, null, 0, R.style.M3Text_Caption).apply {
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_tertiary))
            text = getString(
                when (mode) {
                    Mode.IMAGE -> R.string.m3_viewer_hint_image
                    Mode.PDF -> R.string.m3_viewer_hint_pdf
                    Mode.TEXT, Mode.MARKDOWN -> R.string.m3_viewer_hint_doc
                },
            )
            maxLines = 1
        }
        header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(marginH, marginV, marginH, dp(16))
            setBackgroundColor(Color.argb(0xCC, 0x0B, 0x0F, 0x12))
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(counterView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(16) })
            addView(hintView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(20) })
        }
        root.addView(header, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ))
    }

    private fun stepImage(delta: Int) {
        val req = viewerRequest ?: return
        val next = (currentIndex + delta + req.items.size) % req.items.size
        if (next == currentIndex) return
        currentIndex = next
        zoomed = false
        imageView.scaleX = 1f
        imageView.scaleY = 1f
        loadCurrent()
    }

    private fun toggleImageZoom() {
        zoomed = !zoomed
        val s = if (zoomed) 1.8f else 1f
        imageView.animate().scaleX(s).scaleY(s).setDuration(180L).start()
    }

    private fun scrollByPage(direction: Int) {
        val step = (docScroll.height * 0.8f).toInt().coerceAtLeast(dp(240))
        docScroll.smoothScrollBy(0, step * direction)
    }

    private fun loadCurrent() {
        val req = viewerRequest ?: return
        val item = req.items[currentIndex]
        val gen = loadGen.incrementAndGet()
        titleView.text = item.title
        counterView.text = if (req.items.size > 1) "${currentIndex + 1} / ${req.items.size}" else ""
        statusView.text = getString(R.string.m3_viewer_loading)
        statusView.visibility = View.VISIBLE
        if (req.mode != Mode.IMAGE && req.mode != Mode.PDF) {
            docContent.removeAllViews()
            docScroll.scrollTo(0, 0)
        }

        val ff = FormFactors.from(resources)
        val maxW = dp(ff.screenWidthDp).coerceAtLeast(1280)
        val maxH = dp(ff.screenHeightDp).coerceAtLeast(720)
        Thread({
            try {
                when (req.mode) {
                    Mode.IMAGE -> {
                        val bytes = readBytes(item.uri, MAX_IMAGE_BYTES)
                        val bmp = decodeSampled(bytes.first, maxW, maxH)
                            ?: throw IllegalStateException("无法解码图片")
                        runOnUiThread {
                            if (destroyed || gen != loadGen.get()) {
                                bmp.recycle()
                                return@runOnUiThread
                            }
                            showImage(bmp)
                        }
                    }
                    Mode.PDF -> {
                        val tmp = File(cacheDir, "viewer_pdf_$gen.pdf")
                        val okSize = downloadToFile(item.uri, tmp, MAX_PDF_BYTES)
                        if (!okSize) {
                            runCatching { tmp.delete() }
                            runOnUiThread {
                                if (destroyed || gen != loadGen.get()) return@runOnUiThread
                                statusView.text = getString(R.string.m3_viewer_pdf_too_large)
                                statusView.visibility = View.VISIBLE
                            }
                            return@Thread
                        }
                        val fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = PdfRenderer(fd)
                        if (renderer.pageCount <= 0) {
                            runCatching { renderer.close() }
                            runCatching { fd.close() }
                            runCatching { tmp.delete() }
                            throw IllegalStateException("empty PDF")
                        }
                        val pageBmp = renderPdfPage(renderer, 0, minOf(maxW, 1440))
                        runOnUiThread {
                            if (destroyed || gen != loadGen.get()) {
                                pageBmp.recycle()
                                runCatching { renderer.close() }
                                runCatching { fd.close() }
                                runCatching { tmp.delete() }
                                return@runOnUiThread
                            }
                            closePdf()
                            pdfFile = tmp
                            pdfFd = fd
                            pdfRenderer = renderer
                            pdfPageIndex = 0
                            pdfPageCount = renderer.pageCount
                            counterView.text = "1 / $pdfPageCount"
                            showImage(pageBmp)
                        }
                    }
                    Mode.TEXT, Mode.MARKDOWN -> {
                        val (bytes, truncated) = readBytes(item.uri, MAX_TEXT_BYTES)
                        val text = decodeSmartText(bytes)
                        runOnUiThread {
                            if (destroyed || gen != loadGen.get()) return@runOnUiThread
                            if (req.mode == Mode.MARKDOWN) renderMarkdown(text, truncated)
                            else renderPlainText(text, item.isMonospace, truncated)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "viewer load failed: ${t.javaClass.simpleName}: ${t.message}")
                runOnUiThread {
                    if (destroyed || gen != loadGen.get()) return@runOnUiThread
                    statusView.text = getString(R.string.m3_viewer_load_failed)
                    statusView.visibility = View.VISIBLE
                }
            }
        }, "media-viewer-load").apply {
            isDaemon = true
            start()
        }
    }

    private fun showImage(bmp: Bitmap) {
        statusView.visibility = View.GONE
        imageView.setImageBitmap(bmp)
        currentBitmap?.let { if (it !== bmp && !it.isRecycled) it.recycle() }
        currentBitmap = bmp
    }

    private fun renderPlainText(text: String, monospace: Boolean, truncated: Boolean) {
        statusView.visibility = View.GONE
        docContent.removeAllViews()
        if (truncated) addTruncatedBanner()
        val tv = TextView(this).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (monospace) 16f else 18f)
            setLineSpacing(0f, 1.45f)
            if (monospace) typeface = Typeface.MONOSPACE
            setTextIsSelectable(false)
        }
        docContent.addView(tv, matchWrap())
        docScroll.requestFocus()
    }

    private fun renderMarkdown(markdown: String, truncated: Boolean) {
        statusView.visibility = View.GONE
        docContent.removeAllViews()
        if (truncated) addTruncatedBanner()
        val blocks = MarkdownLite.parse(markdown)
        for (block in blocks) {
            when (block) {
                is MarkdownLite.Block.Heading -> {
                    val sizeSp = when (block.level) {
                        1 -> 30f
                        2 -> 25f
                        3 -> 22f
                        else -> 19f
                    }
                    val tv = TextView(this).apply {
                        text = buildSpanned(block.spans)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(
                            ContextCompat.getColor(
                                this@MediaViewerActivity,
                                if (block.level <= 2) R.color.m3_text_primary else R.color.m3_accent,
                            ),
                        )
                        setLineSpacing(0f, 1.25f)
                    }
                    docContent.addView(tv, matchWrap(topMarginDp = if (block.level == 1) 18 else 14, bottomMarginDp = 6))
                    if (block.level <= 2) {
                        docContent.addView(View(this).apply {
                            setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_divider))
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                            bottomMargin = dp(8)
                        })
                    }
                }
                is MarkdownLite.Block.Paragraph -> {
                    docContent.addView(bodyText(buildSpanned(block.spans)), matchWrap(bottomMarginDp = 10))
                }
                is MarkdownLite.Block.ListItem -> {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(dp(block.indentLevel * 20), 0, 0, 0)
                    }
                    val marker = TextView(this).apply {
                        text = block.marker
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_accent))
                        minWidth = dp(24)
                    }
                    row.addView(marker, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8) })
                    row.addView(bodyText(buildSpanned(block.spans)), LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ))
                    docContent.addView(row, matchWrap(bottomMarginDp = 6))
                }
                is MarkdownLite.Block.Quote -> {
                    val box = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_surface))
                        setPadding(0, dp(10), dp(16), dp(10))
                    }
                    box.addView(View(this).apply {
                        setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_accent))
                    }, LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                        marginEnd = dp(14)
                    })
                    val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    block.lines.forEach { spans ->
                        val tv = bodyText(buildSpanned(spans)).apply {
                            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_secondary))
                        }
                        textCol.addView(tv, matchWrap(bottomMarginDp = 2))
                    }
                    box.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    docContent.addView(box, matchWrap(topMarginDp = 4, bottomMarginDp = 12))
                }
                is MarkdownLite.Block.CodeBlock -> {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            setColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_surface_2))
                            setStroke(dp(1), ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_divider))
                            cornerRadius = dp(8).toFloat()
                        }
                        setPadding(dp(16), dp(12), dp(16), dp(12))
                    }
                    if (block.language.isNotBlank()) {
                        card.addView(TextView(this).apply {
                            text = block.language
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_tertiary))
                        }, matchWrap(bottomMarginDp = 6))
                    }
                    val codeView = TextView(this).apply {
                        text = block.code
                        typeface = Typeface.MONOSPACE
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_primary))
                        setLineSpacing(0f, 1.35f)
                    }
                    val hScroll = HorizontalScrollView(this).apply {
                        addView(codeView)
                    }
                    card.addView(hScroll, matchWrap())
                    docContent.addView(card, matchWrap(topMarginDp = 4, bottomMarginDp = 12))
                }
                is MarkdownLite.Block.Table -> {
                    val table = TableLayout(this).apply {
                        isShrinkAllColumns = false
                    }
                    table.addView(tableRow(block.headers, isHeader = true))
                    block.rows.forEach { r -> table.addView(tableRow(r, isHeader = false)) }
                    val hScroll = HorizontalScrollView(this).apply { addView(table) }
                    docContent.addView(hScroll, matchWrap(topMarginDp = 4, bottomMarginDp = 12))
                }
                MarkdownLite.Block.Rule -> {
                    docContent.addView(View(this).apply {
                        setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_divider))
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                        topMargin = dp(10)
                        bottomMargin = dp(14)
                    })
                }
            }
        }
        docScroll.requestFocus()
    }

    private fun tableRow(cells: List<List<MarkdownLite.InlineSpan>>, isHeader: Boolean): TableRow =
        TableRow(this).apply {
            setBackgroundColor(
                ContextCompat.getColor(
                    this@MediaViewerActivity,
                    if (isHeader) R.color.m3_surface_2 else R.color.m3_surface,
                ),
            )
            for (cell in cells) {
                val tv = TextView(this@MediaViewerActivity).apply {
                    text = buildSpanned(cell)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    if (isHeader) setTypeface(typeface, Typeface.BOLD)
                    setTextColor(
                        ContextCompat.getColor(
                            this@MediaViewerActivity,
                            if (isHeader) R.color.m3_text_primary else R.color.m3_text_secondary,
                        ),
                    )
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(1), ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_divider))
                    }
                }
                addView(tv)
            }
        }

    private fun addTruncatedBanner() {
        val banner = TextView(this, null, 0, R.style.M3Text_Caption).apply {
            text = getString(R.string.m3_viewer_truncated)
            setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_accent))
            setBackgroundColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_surface))
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        docContent.addView(banner, matchWrap(bottomMarginDp = 12))
    }

    private fun bodyText(text: CharSequence): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTextColor(ContextCompat.getColor(this@MediaViewerActivity, R.color.m3_text_primary))
        setLineSpacing(0f, 1.45f)
    }

    private fun buildSpanned(spans: List<MarkdownLite.InlineSpan>): CharSequence {
        val out = SpannableStringBuilder()
        val accent = ContextCompat.getColor(this, R.color.m3_accent)
        val codeBg = ContextCompat.getColor(this, R.color.m3_surface_2)
        for (sp in spans) {
            val start = out.length
            when (sp) {
                is MarkdownLite.InlineSpan.Text -> out.append(sp.value)
                is MarkdownLite.InlineSpan.Bold -> {
                    out.append(sp.value)
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLite.InlineSpan.Italic -> {
                    out.append(sp.value)
                    out.setSpan(StyleSpan(Typeface.ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLite.InlineSpan.BoldItalic -> {
                    out.append(sp.value)
                    out.setSpan(StyleSpan(Typeface.BOLD_ITALIC), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLite.InlineSpan.Strike -> {
                    out.append(sp.value)
                    out.setSpan(StrikethroughSpan(), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLite.InlineSpan.Code -> {
                    out.append(" ").append(sp.value).append(" ")
                    out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(BackgroundColorSpan(codeBg), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(ForegroundColorSpan(accent), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                is MarkdownLite.InlineSpan.Link -> {
                    out.append(sp.label)
                    out.setSpan(ForegroundColorSpan(accent), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(UnderlineSpan(), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return out
    }

    private fun matchWrap(topMarginDp: Int = 0, bottomMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(bottomMarginDp)
        }

    private fun stepPdfPage(delta: Int) {
        val renderer = pdfRenderer ?: return
        if (pdfPageCount <= 1) return
        val next = (pdfPageIndex + delta).coerceIn(0, pdfPageCount - 1)
        if (next == pdfPageIndex) return
        pdfPageIndex = next
        zoomed = false
        imageView.scaleX = 1f
        imageView.scaleY = 1f
        val ff = FormFactors.from(resources)
        val targetW = minOf(dp(ff.screenWidthDp).coerceAtLeast(1080), 1440)
        val bmp = try {
            renderPdfPage(renderer, next, targetW)
        } catch (t: Throwable) {
            Log.w(TAG, "pdf page render failed: ${t.javaClass.simpleName}")
            return
        }
        counterView.text = "${next + 1} / $pdfPageCount"
        showImage(bmp)
    }

    private fun renderPdfPage(renderer: PdfRenderer, index: Int, maxW: Int): Bitmap {
        renderer.openPage(index).use { page ->
            val scale = (maxW.toFloat() / page.width.coerceAtLeast(1)).coerceIn(0.5f, 3.0f)
            val bmpW = (page.width * scale).toInt().coerceIn(1, 1440)
            val bmpH = (page.height * scale).toInt().coerceIn(1, 2160)
            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        }
    }

    private fun downloadToFile(uri: String, dest: File, maxBytes: Long): Boolean {
        val lower = uri.trim().lowercase()
        val stream: InputStream
        val closer: () -> Unit
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            if (!DlnaBrowser.isAllowedDlnaMediaUrl(uri)) throw SecurityException("disallowed viewer url")
            val req = okhttp3.Request.Builder()
                .url(uri)
                .header("User-Agent", ExoPlayerPort.SPOOFED_USER_AGENT)
                .build()
            val resp = httpClient.newCall(req).execute()
            if (!resp.isSuccessful) {
                resp.close()
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val body = resp.body ?: run {
                resp.close()
                throw IllegalStateException("empty body")
            }
            stream = body.byteStream()
            closer = { resp.close() }
        } else {
            val lanStream = LanPlaybackWiring.openStream(applicationContext, uri, 0L)
            stream = lanStream
            closer = { lanStream.close() }
        }
        try {
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return false
                    out.write(buf, 0, n)
                }
            }
            return true
        } finally {
            runCatching { closer.invoke() }
        }
    }

    private fun readBytes(uri: String, maxBytes: Int): Pair<ByteArray, Boolean> {
        val lower = uri.trim().lowercase()
        val stream: InputStream
        val closer: () -> Unit
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            if (!DlnaBrowser.isAllowedDlnaMediaUrl(uri)) {
                throw SecurityException("disallowed viewer url")
            }
            val req = okhttp3.Request.Builder()
                .url(uri)
                .header("User-Agent", ExoPlayerPort.SPOOFED_USER_AGENT)
                .build()
            val resp = httpClient.newCall(req).execute()
            if (!resp.isSuccessful) {
                resp.close()
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val body = resp.body ?: run {
                resp.close()
                throw IllegalStateException("empty body")
            }
            stream = body.byteStream()
            closer = { resp.close() }
        } else {
            val lanStream = LanPlaybackWiring.openStream(applicationContext, uri, 0L)
            stream = lanStream
            closer = { lanStream.close() }
        }
        try {
            return readCapped(stream, maxBytes)
        } finally {
            runCatching { closer.invoke() }
        }
    }

    private fun readCapped(input: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        var truncated = false
        while (true) {
            val want = minOf(buf.size, maxBytes - total + 1)
            val n = input.read(buf, 0, want)
            if (n < 0) break
            if (total + n > maxBytes) {
                val keep = maxBytes - total
                if (keep > 0) out.write(buf, 0, keep)
                truncated = true
                break
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray() to truncated
    }

    companion object {
        private const val TAG = "MediaViewer"
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private const val MAX_TEXT_BYTES = 1 * 1024 * 1024
        private const val MAX_PDF_BYTES = 50L * 1024 * 1024

        @Volatile
        var pendingRequest: Request? = null

        private val httpClient: OkHttpClient by lazy {
            val timeoutMs = ExoPlayerPort.HTTP_TIMEOUT_MS.toLong()
            OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        fun isMonospaceExt(fileName: String): Boolean {
            val ext = io.easebeam.domain.lan.VideoTypes.extensionOf(fileName) ?: return false
            return ext in setOf("json", "xml", "log", "csv", "ini", "conf", "yaml", "yml")
        }

        fun decodeSmartText(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            // 优先严格 UTF-8 解码，含非法字节则回退 GB18030（兼容中文 Windows GBK/GB2312 文本）
            val clean = if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
            ) {
                bytes.copyOfRange(3, bytes.size)
            } else {
                bytes
            }
            return try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                decoder.decode(ByteBuffer.wrap(clean)).toString()
            } catch (_: CharacterCodingException) {
                try {
                    String(clean, Charset.forName("GB18030"))
                } catch (_: Throwable) {
                    String(clean, Charsets.UTF_8)
                }
            }
        }

        private fun decodeSampled(bytes: ByteArray, reqW: Int, reqH: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > reqW || bounds.outHeight / sample > reqH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    }
}

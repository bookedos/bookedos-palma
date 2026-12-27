// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.style.AlignmentSpan
import android.text.style.ImageSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.camera.core.PageLayout
import com.bookedos.ui.ActionRow
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Palette
import com.bookedos.ui.Ui
import kotlin.concurrent.thread

/**
 * A scan to read, or one page of it. It opens on the page itself, as it looked (a tap brings it close, a drag moves it);
 * Text shows what was read from it, set as it stood on the paper: sizes, bold, alignment, indents and the page's pictures
 * in their places (2026-12-26, "it's just extracting the text and not retaining what it looked like at all"). Reading
 * starts only when Text is asked for, shows the page it is on and can be cancelled; results already read are reused. The
 * text is paged by screenful, never scrolled, and stays selectable; Copy and Share take all of it, plain. The screens are
 * measured with the Previous / Next row already in place, and measured again whenever the text area changes size; the
 * place in the text survives the screen being made again.
 */
class TextActivity : Activity() {
    private class Screen(val source: Int, val text: CharSequence)

    private lateinit var draft: Draft
    private lateinit var header: HeaderView
    private lateinit var sourceLine: TextView
    private lateinit var body: TextView
    private lateinit var bodyBox: FrameLayout
    private lateinit var pager: ActionRow
    private lateinit var actions: ActionRow
    private var pages: List<Draft.Page> = emptyList()
    private var texts: List<String> = emptyList()   // one per source page
    private var rich: List<Spannable> = emptyList()   // the same pages as they were set
    /** The page itself in front (or its text), and which page of [pages]. */
    private var asPage = true; private var pageAt = 0; private var pageSeq = 0
    private lateinit var sheetView: SheetView
    private var screens: List<Screen> = emptyList()
    private var at = 0
    @Volatile private var cancelled = false
    private var reading = false
    private val steps by lazy { Steps(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        draft = Draft.load(this, intent.getStringExtra(DRAFT) ?: return finish()) ?: return finish()
        val one = intent.getStringExtra(PAGE)
        pages = if (one != null) draft.pages.filter { it.id == one } else draft.pages.toList()
        if (pages.isEmpty()) return finish()
        val root = Ui.vertical(this).apply { setBackgroundColor(Palette.PAPER) }
        Ui.insetForSystemBars(root)
        header = HeaderView(this).apply { setNavigation("Back") { stop(); finish() } }
        root.addView(header)
        val m = Ui.dp(this, Ui.MARGIN_DP)
        sourceLine = Ui.text(this, "", Ui.SMALL_SP, 500).apply { setPadding(m, Ui.dp(this@TextActivity, 10f), m, Ui.dp(this@TextActivity, 4f)) }
        root.addView(sourceLine)
        bodyBox = FrameLayout(this)
        body = Ui.text(this, "", Ui.BODY_SP).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START; setTextIsSelectable(true); setLineSpacing(textSize * SPACE, 1f); setPadding(m, Ui.dp(this@TextActivity, 6f), m, 0) }
        bodyBox.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        sheetView = SheetView(this)
        bodyBox.addView(sheetView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(bodyBox, Ui.fill())
        pager = ActionRow(this); actions = ActionRow(this)
        root.addView(pager); root.addView(actions)
        setContentView(root)
        restoreAt = savedInstanceState?.getInt("at", -1) ?: -1
        asPage = savedInstanceState?.getBoolean("asPage", true) ?: true; pageAt = (savedInstanceState?.getInt("pageAt", 0) ?: 0).coerceIn(pages.indices)
        // a change of the text area's height (the row below appearing, large type) measures the screens again, keeping the place
        bodyBox.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!asPage && !reading && texts.isNotEmpty() && bottom - top != oldBottom - oldTop) body.post { repaginate() }
        }
        switchTo(asPage)
    }

    /** The page itself, or its text; the other one is a tap away in the header. */
    private fun switchTo(page: Boolean) {
        // the same page stays in front
        if (page && !asPage) screens.getOrNull(at)?.let { pageAt = it.source }
        asPage = page
        header.setTitle(if (page) "Page" else "Text"); header.clearActions()
        header.addText(if (page) "Text" else "Page") { switchTo(!asPage) }
        sheetView.visibility = if (page) View.VISIBLE else View.GONE; body.visibility = if (page) View.GONE else View.VISIBLE
        if (page) { stop(); steps.let { bodyBox.removeView(it) }; reading = false; showPage(); return }
        if (texts.isEmpty()) { restoreSource = pageAt; read() }
        else { val f = screens.indexOfFirst { it.source == pageAt }; if (f >= 0 && screens.getOrNull(at)?.source != pageAt) at = f; if (screens.isEmpty()) body.post { paginate(); toSource(pageAt); show() } else show() }
    }
    private var restoreSource = 0
    private fun toSource(i: Int) { at = screens.indexOfFirst { it.source == i }.coerceAtLeast(0) }

    /** The page's picture in the scan's look, made off the main thread the first time. */
    private fun showPage() {
        val i = pageAt; val p = pages[i]; val seq = ++pageSeq
        sourceLine.text = "Page ${draft.pages.indexOfFirst { it.id == p.id } + 1} of ${draft.pages.size}"
        pager.set(
            ActionRow.Action("Previous", enabled = i > 0) { pageAt--; showPage() },
            ActionRow.Action("Next", enabled = i < pages.size - 1) { pageAt++; showPage() },
        )
        pager.visibility = if (pages.size > 1) View.VISIBLE else View.GONE
        actions.set()
        sheetView.set(null)
        thread {
            val bmp = runCatching {
                val f = PageWork.picture(draft, p) ?: PageWork.picture(draft, p, PageWork.grayPage(draft, p))
                BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })
            }.getOrNull()
            runOnUiThread { if (seq == pageSeq && !isDestroyed && asPage) { sheetView.set(bmp); if (bmp == null) sourceLine.text = "This page can't be shown." } }
        }
    }

    private var restoreAt = -1

    /** Measures the screens again, staying on the source page and the part of it in view. */
    private fun repaginate() {
        val cur = screens.getOrNull(at)
        val src = cur?.source ?: 0
        val k = if (cur == null) 0 else screens.subList(0, at + 1).count { it.source == src } - 1
        paginate()
        val first = screens.indexOfFirst { it.source == src }.coerceAtLeast(0)
        val parts = screens.count { it.source == src }
        at = (first + minOf(k, maxOf(0, parts - 1))).coerceIn(0, maxOf(0, screens.size - 1))
        show()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("at", at); out.putBoolean("asPage", asPage); out.putInt("pageAt", pageAt) }

    private var readRun = 0

    private fun read() {
        reading = true; cancelled = false; val run = ++readRun
        sourceLine.text = ""
        body.text = "Reading page 1 of ${pages.size}"
        bodyBox.addView(steps, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 14f)).apply {
            topMargin = Ui.dp(this@TextActivity, 44f); leftMargin = Ui.dp(this@TextActivity, Ui.MARGIN_DP); rightMargin = Ui.dp(this@TextActivity, Ui.MARGIN_DP)
        })
        steps.total = pages.size; steps.done = 0
        // the row is there while reading (off), so the text area is measured at its final height
        pager.set(ActionRow.Action("Previous", enabled = false) { }, ActionRow.Action("Next", enabled = false) { })
        actions.set(ActionRow.Action("Cancel") { switchTo(true) })
        thread {
            val result = runCatching {
                Ocr(this).use { ocr ->
                    pages.mapIndexed { i, p ->
                        if (cancelled || run != readRun) throw PageWork.Cancelled()
                        runOnUiThread { if (run == readRun && !asPage) { body.text = "Reading page ${i + 1} of ${pages.size}"; steps.done = i } }
                        val gray = PageWork.grayPage(draft, p)
                        val o = PageWork.cachedOcr(draft, p) ?: PageWork.ocr(draft, p, gray, ocr)
                        val look = PageWork.layout(o, gray)
                        val pics = PageWork.cut(PageWork.picture(draft, p, gray), gray.w, look.items.filterIsInstance<PageLayout.Picture>().map { it.box }, resources.displayMetrics.widthPixels)
                        o.paragraphs().joinToString("\n\n") to typeset(look, pics, gray.w)
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed || cancelled || run != readRun) return@runOnUiThread
                reading = false; bodyBox.removeView(steps)
                result.onSuccess { texts = it.map { r -> r.first }; rich = it.map { r -> r.second }; body.post { if (!asPage) { paginate(); toSource(restoreSource); if (restoreAt in screens.indices) at = restoreAt; restoreAt = -1; show() } } }
                    .onFailure { body.text = "Reading failed. ${it.message ?: ""}"; actions.set(ActionRow.Action("Back") { finish() }) }
            }
        }
    }

    private fun stop() { cancelled = true }

    /** A page's text set as it stood on the paper. The screen is a third of the page's width, so indents are kept small. */
    private fun typeset(look: PageLayout, pics: List<Bitmap>, pageW: Int): Spannable {
        val sb = SpannableStringBuilder(); var k = 0
        val em = body.textSize; val room = resources.displayMetrics.widthPixels - 2 * Ui.dp(this, Ui.MARGIN_DP)
        fun span(what: Any, from: Int) = sb.setSpan(what, from, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        for (item in look.items) {
            if (sb.isNotEmpty()) sb.append("\n").append("\n", RelativeSizeSpan(if (item is PageLayout.Text && item.gap > 1.2) 0.9f else 0.45f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val from = sb.length
            when (item) {
                is PageLayout.Text -> {
                    for ((i, s) in item.spans.withIndex()) { if (i > 0) sb.append(' '); val a = sb.length; sb.append(s.text); if (s.bold) span(StyleSpan(android.graphics.Typeface.BOLD), a) }
                    if (item.size != 1.0) span(RelativeSizeSpan(item.size.toFloat().coerceIn(0.8f, 1.8f)), from)
                    if (item.align != PageLayout.Align.LEFT) span(AlignmentSpan.Standard(if (item.align == PageLayout.Align.CENTER) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_OPPOSITE), from)
                    val all = (item.indent * em * 0.6).toInt(); val first = (all + item.first * em * 0.6).toInt()
                    if (all > 0 || first != 0) span(LeadingMarginSpan.Standard(maxOf(0, first), maxOf(all, if (first < 0) -first else 0)), from)
                }
                is PageLayout.Picture -> {
                    val b = pics[k++]
                    // as wide on the screen as it was on the page, never too small to make out; never taller than a screen
                    val w = (room.toLong() * item.box.w / pageW * 5 / 4).toInt().coerceIn(minOf(room, room * 2 / 5), room)
                    val h = w * b.height / b.width; val f = minOf(1f, resources.displayMetrics.heightPixels * 0.55f / h)
                    val d = android.graphics.drawable.BitmapDrawable(resources, b).apply { setBounds(0, 0, (w * f).toInt(), (h * f).toInt()) }
                    sb.append("\uFFFC"); span(ImageSpan(d, ImageSpan.ALIGN_BOTTOM), from); span(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), from)
                }
            }
        }
        return sb
    }

    /** Screens of whole lines that fit the text area; a long source page takes several. */
    private fun paginate() {
        val w = body.width - body.paddingLeft - body.paddingRight
        val h = bodyBox.height - body.paddingTop - Ui.dp(this, 8f)
        val out = ArrayList<Screen>()
        rich.forEachIndexed { i, t ->
            val text: CharSequence = if (t.isBlank()) "No text found on this page." else t
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, body.paint, maxOf(1, w))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(body.textSize * SPACE, 1f).setIncludePad(true).build()
            var line = 0
            while (line < layout.lineCount) {
                val top = layout.getLineTop(line)
                var end = line
                while (end + 1 < layout.lineCount && layout.getLineBottom(end + 1) - top <= h) end++
                out += Screen(i, text.subSequence(layout.getLineStart(line), layout.getLineEnd(end)).trim { it == '\n' || it == ' ' })
                line = end + 1
                while (line < layout.lineCount && text.subSequence(layout.getLineStart(line), layout.getLineEnd(line)).isBlank()) line++   // no screen starts with a gap
            }
        }
        screens = out
    }

    private fun show() {
        val s = screens.getOrNull(at) ?: return
        val src = pages[s.source]
        val n = draft.pages.indexOfFirst { it.id == src.id } + 1
        val part = screens.count { it.source == s.source }
        val k = screens.subList(0, at + 1).count { it.source == s.source }
        sourceLine.text = "Page $n of ${draft.pages.size}" + if (part > 1) ", part $k of $part" else ""
        body.text = s.text
        pager.visibility = View.VISIBLE
        pager.set(
            ActionRow.Action("Previous", enabled = at > 0) { at--; show() },
            ActionRow.Action("Next", enabled = at < screens.size - 1) { at++; show() },
        )
        val all = texts.mapIndexed { i, t -> if (pages.size > 1) "Page ${draft.pages.indexOfFirst { it.id == pages[i].id } + 1}\n\n$t" else t }.joinToString("\n\n").trim()
        val any = texts.any { it.isNotBlank() }
        actions.set(
            ActionRow.Action("Copy all", filled = true, enabled = any) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Scan text", all))
            },
            ActionRow.Action("Share all", enabled = any) {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, all), null))
            },
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (asPage && (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_UP)) {
            val to = pageAt + if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) 1 else -1
            if (to in pages.indices) { pageAt = to; showPage() }; return true
        }
        if (!reading && keyCode == KeyEvent.KEYCODE_PAGE_DOWN && at < screens.size - 1) { at++; show(); return true }
        if (!reading && keyCode == KeyEvent.KEYCODE_PAGE_UP && at > 0) { at--; show(); return true }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Activity back")
    override fun onBackPressed() { stop(); @Suppress("DEPRECATION") super.onBackPressed() }

    override fun onDestroy() { stop(); super.onDestroy() }

    companion object {
        const val DRAFT = "draft"; const val PAGE = "page"
        /** Space between lines, times the type size: added, not multiplied, so a picture's line gets no more of it than a line of words. */
        private const val SPACE = 0.28f
    }
}

/** The page's picture fitted to its place; a tap brings the spot under the finger close, a drag moves it (drawn once, at the lift), a tap goes back. */
private class SheetView(ctx: android.content.Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private var close = false; private var cx = 0f; private var cy = 0f   // the page point in the middle, close up
    private var downX = 0f; private var downY = 0f
    private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    init { contentDescription = "Page"; isClickable = true }

    fun set(b: Bitmap?) { bmp = b; close = false; invalidate() }

    private fun fit(b: Bitmap) = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
    private fun near(b: Bitmap) = maxOf(1f, width * 2.2f / b.width)

    override fun onDraw(c: android.graphics.Canvas) {
        val b = bmp ?: return
        val s = if (close) near(b) else fit(b)
        val x = if (close && b.width * s > width) (width / 2f - cx * s).coerceIn(width - b.width * s, 0f) else (width - b.width * s) / 2
        val y = if (close && b.height * s > height) (height / 2f - cy * s).coerceIn(height - b.height * s, 0f) else (height - b.height * s) / 2
        c.translate(x, y); c.scale(s, s); c.drawBitmap(b, 0f, 0f, paint)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        val b = bmp ?: return true
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            android.view.MotionEvent.ACTION_UP -> {
                val dx = e.x - downX; val dy = e.y - downY
                val tap = dx * dx + dy * dy < 24f * 24f
                if (close && !tap) {
                    val s = near(b); val hw = width / 2f / s; val hh = height / 2f / s
                    cx = (cx - dx / s).coerceIn(minOf(hw, b.width / 2f), maxOf(b.width - hw, b.width / 2f)); cy = (cy - dy / s).coerceIn(minOf(hh, b.height / 2f), maxOf(b.height - hh, b.height / 2f)); invalidate()
                } else if (tap) {
                    if (!close) { val s = fit(b); val sn = near(b); val hw = width / 2f / sn; val hh = height / 2f / sn
                        cx = ((e.x - (width - b.width * s) / 2) / s).coerceIn(minOf(hw, b.width / 2f), maxOf(b.width - hw, b.width / 2f)); cy = ((e.y - (height - b.height * s) / 2) / s).coerceIn(minOf(hh, b.height / 2f), maxOf(b.height - hh, b.height / 2f)) }
                    close = !close; performClick(); invalidate()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

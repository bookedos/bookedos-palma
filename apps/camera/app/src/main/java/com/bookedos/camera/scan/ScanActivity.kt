// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.camera.CameraActivity
import com.bookedos.camera.core.Look
import com.bookedos.camera.core.Paper
import com.bookedos.camera.core.PaperDetector
import com.bookedos.camera.core.Quad
import com.bookedos.ui.ActionRow
import com.bookedos.ui.HeaderView
import com.bookedos.ui.PagedListView
import com.bookedos.ui.Palette
import com.bookedos.ui.Rows
import com.bookedos.ui.Sheet
import com.bookedos.ui.SheetHost
import com.bookedos.ui.Ui
import java.util.concurrent.Executors

/**
 * Pages (redesign plan 2026-11-30, section 4): the scan's pages as they will be saved, two to a row and paged, each
 * with its number and, when the paper was not found, Check crop. The Output row sets look and paper; a tap on a page
 * opens it. Add page, Read scan and Export at the foot; Export first leads to a page that needs a check.
 */
class ScanActivity : Activity() {
    private lateinit var draft: Draft
    private lateinit var host: SheetHost
    private lateinit var header: HeaderView
    private lateinit var output: LinearLayout
    private lateinit var list: PagedListView<List<Draft.Page>>
    private lateinit var actions: ActionRow
    /** Grid pictures by key, bounded (a long scan paged through never holds them all). */
    private val thumbs = object : android.util.LruCache<String, Bitmap>(16 * 1024 * 1024) { override fun sizeOf(k: String, b: Bitmap) = b.allocationByteCount }
    private val pending = HashSet<String>()
    /** Grid pictures being made, so a tile drawn twice queues its picture once. */
    private val making = HashMap<String, MutableList<ImageView>>()
    /** Pictures made and not yet shown: they go on the glass together, not one tile at a time. */
    private val arrived = ArrayList<Pair<ImageView, Bitmap>>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val showArrived = Runnable { for ((v, b) in arrived) v.setImageBitmap(b); arrived.clear() }
    private val work = Executors.newSingleThreadExecutor()
    private var jobSheet: Sheet? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        draft = Draft.load(this, intent.getStringExtra(DRAFT) ?: return finish()) ?: return finish()
        host = SheetHost(this)
        val root = Ui.vertical(this).apply { setBackgroundColor(Palette.PAPER) }
        header = HeaderView(this).apply { setNavigation("Back to the camera") { finish() } }
        root.addView(header)
        output = Ui.vertical(this)
        root.addView(output, Ui.matchWrap())
        root.addView(Ui.hairline(this))
        list = PagedListView<List<Draft.Page>>(this, 250f) { row, i -> tileRow(row, i) }.apply { hideSinglePage = true }
        root.addView(list, Ui.fill())
        actions = ActionRow(this)
        root.addView(actions)
        host.setContent(root)
        Ui.insetForSystemBars(host)
        setContentView(host)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        val d = Draft.load(this, draft.id) ?: return finish()
        draft = d; refresh()
        // an export still running (or ended while this screen was away) is shown again
        Job.current?.takeIf { it.draftId == draft.id && jobSheet == null }?.let { showJob(it) }
    }

    private fun refresh() {
        val n = draft.pages.size
        header.setTitle("${draft.title} · $n ${if (n == 1) "page" else "pages"}")
        header.clearActions()
        header.addText("More") { menu() }
        output.removeAllViews()
        output.addView(Rows.row(this, "Output", right = Ui.text(this, "${lookName(draft.look)} · ${paperName(draft.paper)}", Ui.BODY_SP, 500)) { outputSheet() })
        list.setItems(draft.pages.chunked(2))
        val first = draft.pages.indexOfFirst { it.needsCheck }
        val preparing = draft.pages.any { it.preparing }
        actions.set(
            ActionRow.Action("Add page") { addPage() },
            ActionRow.Action("Read scan", enabled = n > 0 && !preparing) { read() },
            when {
                preparing -> ActionRow.Action("Preparing", filled = true, enabled = false) { }
                first >= 0 -> ActionRow.Action(if (draft.pages[first].broken) "Check page" else "Check crop", filled = true) { list.showIndex(first / 2); openPage(draft.pages[first]) }
                else -> ActionRow.Action("Export", filled = true, enabled = n > 0) { exportSheet() }
            },
        )
        // pages nobody has looked at yet (shot in a stack) are found now, one at a time
        for (p in draft.pages) if (p.preparing && pending.add(p.id)) work.execute { detect(p.id) }
    }

    private fun lookName(l: Look) = when (l) { Look.GRAY -> "Gray"; Look.TEXT -> "B&W"; Look.ORIGINAL -> "Original" }
    private fun paperName(p: Paper) = when (p) { Paper.LETTER -> "Letter"; Paper.A4 -> "A4"; Paper.RECEIPT -> "Receipt"; Paper.FREE -> "Photo size" }

    private fun detect(pageId: String) {
        val d = draft
        val p = d.pages.firstOrNull { it.id == pageId } ?: return
        val photo = runCatching { PageWork.photo(d, p, 4) }.getOrNull()
        if (photo == null) {
            // a photo that can't be read is marked, never left Preparing for good
            Draft.update(d) { fresh -> fresh.pages.firstOrNull { it.id == pageId }?.let { fresh.setBroken(it) } }
        } else {
            val q = PaperDetector.detect(photo)?.quad?.scaled(4.0)
            Draft.update(d) { fresh -> fresh.pages.firstOrNull { it.id == pageId }?.let { fresh.setDetected(it, q, Quad.full(photo.w * 4, photo.h * 4)) } }
        }
        runOnUiThread { pending.remove(pageId); if (!isDestroyed) Draft.load(this, draft.id)?.let { draft = it; refresh() } }
    }

    private fun key(p: Draft.Page) = "${p.id}.${p.rev}.${draft.look}.${draft.paper}.${p.turns}"

    private fun tileRow(row: List<Draft.Page>, rowIndex: Int): View = Ui.horizontal(this).apply {
        setPadding(Ui.dp(this@ScanActivity, 14f), Ui.dp(this@ScanActivity, 8f), Ui.dp(this@ScanActivity, 14f), 0)
        row.forEachIndexed { j, p -> addView(tile(p, rowIndex * 2 + j), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (j == 1) leftMargin = Ui.dp(this@ScanActivity, 12f) }) }
        if (row.size == 1) addView(View(this@ScanActivity), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = Ui.dp(this@ScanActivity, 12f) })
    }

    private fun tile(p: Draft.Page, i: Int): View = Ui.vertical(this).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true; isFocusable = true
        val state = when { p.broken -> "Can't open"; p.corners == null -> "Preparing"; p.needsCheck -> "Check crop"; else -> "" }
        contentDescription = "Page ${i + 1}" + if (state.isNotEmpty()) ", $state" else ""
        setOnClickListener { openPage(p) }
        val img = ImageView(this@ScanActivity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(4, 4, 4, 4)
            background = Ui.rounded(this@ScanActivity, Palette.PAPER, if (p.needsCheck) Palette.INK else Palette.HAIRLINE, 4f, if (p.needsCheck) 3f else 1.5f)
        }
        addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(Ui.text(this@ScanActivity, if (state.isEmpty()) "${i + 1}" else "${i + 1} · $state", Ui.BODY_SP, if (p.needsCheck) 700 else 500).apply {
            gravity = Gravity.CENTER; setPadding(0, Ui.dp(this@ScanActivity, 4f), 0, Ui.dp(this@ScanActivity, 4f))
        })
        if (p.corners != null) thumb(p, img)
    }

    private fun thumb(p: Draft.Page, into: ImageView) {
        val k = key(p)
        thumbs[k]?.let { into.setImageBitmap(it); return }
        making[k]?.let { it += into; return }
        making[k] = mutableListOf(into)
        val d = draft
        work.execute {
            val b = runCatching { PageWork.thumb(d, p) }.getOrNull()
            runOnUiThread {
                val views = making.remove(k).orEmpty()
                if (b == null || isDestroyed) return@runOnUiThread
                thumbs.put(k, b)
                for (v in views) arrived += v to b
                // the screen's pictures go out together once the last one queued is made (or after a short wait)
                main.removeCallbacks(showArrived)
                if (making.isEmpty()) showArrived.run() else main.postDelayed(showArrived, 600)
            }
        }
    }

    private fun openPage(p: Draft.Page) {
        startActivity(Intent(this, PageActivity::class.java).putExtra(PageActivity.DRAFT, draft.id).putExtra(PageActivity.PAGE, p.id))
    }

    /** Back to the finder for this scan, whichever screen opened this one. */
    private fun addPage() {
        startActivity(Intent(this, CameraActivity::class.java).setAction(CameraActivity.ACTION_SCAN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun outputSheet() {
        val sheet = Sheet(this, "Output") { host.close() }
        fun chips(label: String, items: List<Pair<String, Boolean>>, pick: (Int) -> Unit) {
            sheet.body.addView(Ui.text(this, label, Ui.BODY_SP, 700).apply { setPadding(Ui.dp(this@ScanActivity, Ui.MARGIN_DP), Ui.dp(this@ScanActivity, 16f), 0, Ui.dp(this@ScanActivity, 8f)) })
            val row = Ui.horizontal(this).apply { setPadding(Ui.dp(this@ScanActivity, Ui.MARGIN_DP), 0, Ui.dp(this@ScanActivity, Ui.MARGIN_DP), 0) }
            items.forEachIndexed { i, (l, on) -> row.addView(Ui.button(this, l, filled = on, heightDp = 48f) { pick(i) }.apply { if (i > 0) (layoutParams as LinearLayout.LayoutParams).leftMargin = Ui.dp(this@ScanActivity, 10f) }) }
            sheet.body.addView(row, Ui.matchWrap())
        }
        val looks = listOf(Look.GRAY, Look.TEXT, Look.ORIGINAL); val papers = listOf(Paper.LETTER, Paper.A4, Paper.RECEIPT)
        lateinit var build: () -> Unit
        build = {
            sheet.body.removeAllViews()
            chips("Look", looks.map { lookName(it) to (draft.look == it) }) { i -> setOutput(looks[i], draft.paper); build() }
            chips("Paper", papers.map { paperName(it) to (draft.paper == it) }) { i -> setOutput(draft.look, papers[i]); build() }
        }
        build()
        sheet.onClosed = { refresh() }
        host.open(sheet)
    }

    private fun setOutput(look: Look, paper: Paper) {
        val d0 = draft
        work.execute { Draft.update(d0) { d -> d.look = look; d.paper = paper; d.save() } }
        draft.look = look; draft.paper = paper
    }

    private fun menu() {
        val sheet = Sheet(this, draft.title) { host.close() }
        val n = draft.pages.size
        val label = if (draft.exported) "Finish scan" else "Discard scan"
        sheet.body.addView(Rows.row(this, label) {
            host.close()
            val msg = "Its $n ${if (n == 1) "page is" else "pages are"} deleted." + if (draft.exported) " Saved files stay." else ""
            host.confirm("$label?", msg, label.substringBefore(" ")) { finishScan() }
        })
        sheet.body.addView(Ui.hairline(this))
        host.open(sheet)
    }

    /** Ends the scan: no longer the one in progress, its files deleted off the main thread. */
    private fun finishScan() {
        val d = draft
        Draft.clearActive(this, d)
        work.execute { Draft.delete(d) }
        finish()
    }

    /** The scan is saved and done with: a new one starts in the camera. */
    private fun newScan() {
        finishScan()
        startActivity(Intent(this, CameraActivity::class.java).setAction(CameraActivity.ACTION_SCAN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    // export

    private fun exportSheet() {
        if (Job.current?.ended == false) return
        val sheet = Sheet(this, "Export") { host.close() }
        val pad = Ui.dp(this, Ui.MARGIN_DP)
        sheet.body.addView(Ui.text(this, "File name", Ui.SMALL_SP, 500).apply { setPadding(pad, Ui.dp(this@ScanActivity, 16f), pad, Ui.dp(this@ScanActivity, 6f)) })
        val name = EditText(this).apply {
            setText(draft.title); isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            textSize = Ui.BODY_SP; setTextColor(Palette.INK); background = Ui.rounded(this@ScanActivity, Palette.PAPER, Palette.INK, 8f)
            setPadding(Ui.dp(this@ScanActivity, 12f), Ui.dp(this@ScanActivity, 10f), Ui.dp(this@ScanActivity, 12f), Ui.dp(this@ScanActivity, 10f))
        }
        sheet.body.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = pad; rightMargin = pad })
        val n = draft.pages.size
        sheet.body.addView(Ui.text(this, "Documents/Scans · $n ${if (n == 1) "page" else "pages"} · ${lookName(draft.look)} · ${paperName(draft.paper)}", Ui.SMALL_SP).apply { setPadding(pad, Ui.dp(this@ScanActivity, 8f), pad, Ui.dp(this@ScanActivity, 12f)) })
        sheet.body.addView(Ui.hairline(this))
        var chosen = PageWork.Format.PDF
        val marks = ArrayList<Pair<PageWork.Format, TextView>>()
        lateinit var mark: () -> Unit
        for ((f, label, sub) in listOf(Triple(PageWork.Format.PDF, "PDF", "Searchable pages"), Triple(PageWork.Format.EPUB, "EPUB", "Text that reflows, with the pages"), Triple(PageWork.Format.TEXT, "Text", "Plain text"))) {
            val m = Ui.text(this, "", 22f, 700)
            marks += f to m
            sheet.body.addView(Rows.row(this, label, sub, m) { chosen = f; mark() })
            sheet.body.addView(Ui.hairline(this))
        }
        mark = {
            for ((f, m) in marks) { m.text = if (f == chosen) "●" else "○"; (m.parent as? View)?.isSelected = f == chosen }
            sheet.footer("Save ${fmtName(chosen)}") {
                val base = name.text.toString().trim().ifEmpty { draft.title }
                if (base != draft.title) { Draft.update(draft) { d -> d.title = base; d.save() }; draft.title = base }
                host.close(); export(chosen, base)
            }
        }
        mark()
        host.open(sheet)
    }

    private fun fmtName(f: PageWork.Format) = when (f) { PageWork.Format.PDF -> "PDF"; PageWork.Format.EPUB -> "EPUB"; PageWork.Format.TEXT -> "Text" }

    private fun export(f: PageWork.Format, name: String) {
        val job = Job(draft.id, "Saving ${fmtName(f)}", "$name.${f.ext}")
        val d = draft; val ctx = applicationContext
        job.start { j -> PageWork.export(ctx, d, f, name, { j.cancelled }) { s, done, total -> j.report(s, done, total) } }
        showJob(job)
    }

    /** The job's progress, then its end: the receipt, nothing after a cancel, or what went wrong. */
    private fun showJob(job: Job) {
        val sheet = Sheet(this, job.title, scrolls = false) { job.cancel() }
        val pad = Ui.dp(this, Ui.MARGIN_DP)
        val title = Ui.text(this, job.name, 20f, 700).apply { setPadding(pad, Ui.dp(this@ScanActivity, 20f), pad, Ui.dp(this@ScanActivity, 6f)) }
        val stage = Ui.text(this, job.stage, Ui.BODY_SP).apply { setPadding(pad, 0, pad, Ui.dp(this@ScanActivity, 14f)) }
        val steps = Steps(this)
        sheet.body.addView(title); sheet.body.addView(stage)
        sheet.body.addView(steps, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 14f)).apply { leftMargin = pad; rightMargin = pad })
        sheet.body.addView(View(this), Ui.fill())
        val foot = ActionRow(this)
        sheet.body.addView(foot)
        foot.set(ActionRow.Action("Cancel") { job.cancel() })
        jobSheet = sheet
        host.open(sheet)
        // each report changes only what changed: the stage line and the boxes, the Cancel row only when it turns off
        var footState = true
        job.listener = { j ->
            if (stage.text != j.stage) stage.text = j.stage
            val t = maxOf(1, j.total); if (steps.total != t) steps.total = t; if (steps.done != j.done) steps.done = j.done
            val can = !j.cancelled && !j.finishing
            if (can != footState) { footState = can; foot.set(ActionRow.Action(if (j.cancelled) "Cancelling" else "Cancel", enabled = can) { j.cancel() }) }
            if (j.ended) { Job.seen(j); j.listener = null; ended(j) }
        }
    }

    private fun ended(j: Job) {
        if (jobSheet != null) { jobSheet = null; host.closeAll() }
        val err = j.error
        when {
            err is PageWork.Cancelled -> { }
            err != null -> host.confirm("Export failed", err.message ?: err.javaClass.simpleName, "OK") { }
            else -> {
                Draft.update(draft) { d -> d.exported = true; d.save() }; draft.exported = true
                receipt(j.result as PageWork.Saved, PageWork.Format.values().first { j.name.endsWith(".${it.ext}") })
            }
        }
    }

    /** Saved: the real file name and folder; Another format, then Done, Share, Open. Done keeps the scan. */
    private fun receipt(saved: PageWork.Saved, f: PageWork.Format) {
        val sheet = Sheet(this, "Saved", scrolls = false) { host.close() }
        val pad = Ui.dp(this, Ui.MARGIN_DP)
        val n = draft.pages.size
        sheet.body.addView(Ui.text(this, saved.name, 20f, 700).apply { setPadding(pad, Ui.dp(this@ScanActivity, 20f), pad, Ui.dp(this@ScanActivity, 6f)) })
        sheet.body.addView(Ui.text(this, "Documents/Scans · $n ${if (n == 1) "page" else "pages"}", Ui.BODY_SP).apply { setPadding(pad, 0, pad, Ui.dp(this@ScanActivity, 10f)) })
        val problem = Ui.text(this, "", Ui.BODY_SP, 700).apply { setPadding(pad, 0, pad, 0); visibility = View.GONE }
        sheet.body.addView(problem)
        sheet.body.addView(View(this), Ui.fill())
        // Done keeps the scan (another format, a page to fix); New scan ends it and starts the next document
        val more = ActionRow(this); more.set(ActionRow.Action("Another format") { host.close(); exportSheet() }, ActionRow.Action("New scan") { host.close(); newScan() })
        sheet.body.addView(more)
        val foot = ActionRow(this)
        foot.set(
            ActionRow.Action("Done") { host.close() },
            ActionRow.Action("Share") {
                runCatching { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(f.mime).putExtra(Intent.EXTRA_STREAM, saved.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)) }
                    .onFailure { problem.text = "Nothing here can share it"; problem.visibility = View.VISIBLE }
            },
            ActionRow.Action("Open", filled = true) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(saved.uri, f.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                    .onFailure { problem.text = "No app here opens ${fmtName(f)} files"; problem.visibility = View.VISIBLE }
            },
        )
        sheet.body.addView(foot)
        host.open(sheet)
    }

    private fun read() { startActivity(Intent(this, TextActivity::class.java).putExtra(TextActivity.DRAFT, draft.id)) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = (!host.isOpen && list.onPageKey(keyCode)) || super.onKeyDown(keyCode, event)

    @Deprecated("Activity back")
    override fun onBackPressed() {
        val j = Job.current
        if (jobSheet != null && j != null && !j.ended) { j.cancel(); return }   // Back while saving means Cancel
        if (!host.onBack()) @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onPause() { super.onPause(); Job.current?.listener = null; if (jobSheet != null) { jobSheet = null; host.closeAll() } }

    override fun onDestroy() { main.removeCallbacks(showArrived); work.shutdown(); super.onDestroy() }

    companion object { const val DRAFT = "draft" }
}

// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.bookedos.camera.CameraActivity
import com.bookedos.camera.core.Gray
import com.bookedos.camera.core.Look
import com.bookedos.camera.core.Looks
import com.bookedos.camera.core.PaperDetector
import com.bookedos.camera.core.Pt
import com.bookedos.camera.core.Quad
import com.bookedos.ui.ActionRow
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Palette
import com.bookedos.ui.Rows
import com.bookedos.ui.Sheet
import com.bookedos.ui.SheetHost
import com.bookedos.ui.Ui
import java.io.File
import kotlin.concurrent.thread

/**
 * One page (redesign plan 2026-11-30, section 5): the corrected page as it will be saved, in the scan's look, with
 * Rotate, Edges (the four corners on the photo), Detail (a tap shows the page at full size there), Retake and Keep.
 * Every change is made on a working copy; nothing is written until Keep. A retake is held beside the page and replaces
 * it only on Keep. A page whose paper was not found opens in Edges, saying so. The working copy survives the screen
 * being made again (review 2026-12-02); a photo that can't be read offers Retake and Remove.
 */
class PageActivity : Activity() {
    private enum class Mode { PROOF, EDGES, DETAIL }

    private lateinit var draft: Draft
    private lateinit var page: Draft.Page
    private lateinit var host: SheetHost
    private lateinit var header: HeaderView
    private lateinit var proof: ImageView
    private lateinit var editor: CornerEditView
    private lateinit var note: TextView
    /** The line above the buttons in Edges: why it opened there, or why a drag was undone. */
    private lateinit var edgesHint: TextView
    private var broken = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** "Preparing" shows only when the page takes a moment (a quick render goes straight on, one paint). */
    private val showPreparing = Runnable { if (busy && mode == Mode.PROOF) { note.text = "Preparing"; note.visibility = View.VISIBLE } }
    private lateinit var actions: ActionRow
    private lateinit var actions2: ActionRow
    private var mode = Mode.PROOF
    private var isNew = false; private var isRetake = false
    private lateinit var photoFile: File
    // the working copy
    private var q: Quad? = null; private var turns = 0; private var found: Boolean? = null
    private var dirty = false
    private var edgesFrom: Quad? = null
    private var detected: Quad? = null
    private var fullW = 0; private var fullH = 0
    // the rendered page: Gray before turns (keyed by the corners it was made from), and what is on screen
    private var base: Gray? = null; private var baseFor: Quad? = null
    private var colour: Bitmap? = null; private var colourFor: Pair<Quad?, Int>? = null
    private var shown: Bitmap? = null
    private var renderSeq = 0
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        draft = Draft.load(this, intent.getStringExtra(DRAFT) ?: return finish()) ?: return finish()
        page = draft.pages.firstOrNull { it.id == intent.getStringExtra(PAGE) } ?: return finish()
        isNew = intent.getBooleanExtra(NEW, false); isRetake = intent.getBooleanExtra(RETAKE, false)
        photoFile = if (isRetake && page.staged(draft).exists()) page.staged(draft) else page.original(draft).also { isRetake = false }
        if (!isRetake) draft.dropRetake(page)   // a retake left by a process that died is never used silently
        q = if (isRetake) null else page.corners; turns = if (isRetake) 0 else page.turns; found = if (isRetake) null else page.found
        // the working copy as it was when the screen was made again (memory, a configuration change)
        savedInstanceState?.let { b ->
            b.getDoubleArray("q")?.let { a -> q = Quad(Pt(a[0], a[1]), Pt(a[2], a[3]), Pt(a[4], a[5]), Pt(a[6], a[7])) }
            turns = b.getInt("turns", turns); dirty = b.getBoolean("dirty")
            found = if (b.containsKey("found")) b.getBoolean("found") else found
            restoreEdges = b.getDoubleArray("edges")
        }
        host = SheetHost(this)
        val root = Ui.vertical(this).apply { setBackgroundColor(Palette.PAPER) }
        header = HeaderView(this).apply { setNavigation("Back") { @Suppress("DEPRECATION") onBackPressed() } }
        root.addView(header)
        val body = FrameLayout(this)
        proof = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Page" }
        editor = CornerEditView(this) { rejected ->
            edgesHint.text = if (rejected) "Corners can't cross, so that one went back." else edgesText()
            refresh()
        }.apply { visibility = View.GONE }
        note = Ui.text(this, "", Ui.BODY_SP).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        body.addView(proof); body.addView(editor); body.addView(note)
        proof.setOnTouchListener { v, e -> if (e.action == MotionEvent.ACTION_UP) { v.performClick(); tapProof(e.x, e.y) }; true }
        root.addView(body, Ui.fill())
        val m = Ui.dp(this, Ui.MARGIN_DP)
        edgesHint = Ui.text(this, "", Ui.BODY_SP, 500).apply { setPadding(m, Ui.dp(this@PageActivity, 6f), m, Ui.dp(this@PageActivity, 4f)); visibility = View.GONE }
        root.addView(edgesHint)
        actions2 = ActionRow(this); actions = ActionRow(this)
        root.addView(actions2); root.addView(actions)
        host.setContent(root)
        Ui.insetForSystemBars(host)
        setContentView(host)
        refresh()
        load()
    }

    private fun title(): String {
        val n = draft.pages.indexOfFirst { it.id == page.id } + 1
        return when (mode) { Mode.EDGES -> "Edges, page $n"; Mode.DETAIL -> "Page $n, full size"; Mode.PROOF -> "Page $n of ${draft.pages.size}" }
    }

    private fun edgesText() = if (found == false) "Paper edges not found. Drag each corner to the page's corner." else "Drag a corner to move it."

    private fun refresh() {
        header.setTitle(title())
        header.clearActions()
        if (broken) {
            note.text = "This photo can't be opened."; note.visibility = View.VISIBLE
            proof.visibility = View.GONE; editor.visibility = View.GONE; edgesHint.visibility = View.GONE
            actions2.set()
            actions.set(ActionRow.Action("Remove page") { removePage() }, ActionRow.Action("Retake", filled = true) { retake() })
            return
        }
        if (mode == Mode.PROOF && !isNew && !isRetake) header.addText("More") { menu() }
        proof.visibility = if (mode == Mode.EDGES) View.GONE else View.VISIBLE
        if (mode == Mode.EDGES) note.visibility = View.GONE
        editor.visibility = if (mode == Mode.EDGES) View.VISIBLE else View.GONE
        edgesHint.visibility = if (mode == Mode.EDGES) View.VISIBLE else View.GONE
        when (mode) {
            Mode.EDGES -> {
                actions2.set(
                    ActionRow.Action("Reset", enabled = detected != null) { editor.corners = detected; changed() },
                    ActionRow.Action("Full frame") { editor.corners = Quad.full(fullW, fullH); changed() },
                )
                actions.set(ActionRow.Action("Cancel") { leaveEdges(false) }, ActionRow.Action("Apply", filled = true, enabled = editor.corners?.isConvex() == true) { leaveEdges(true) })
            }
            Mode.DETAIL -> { actions2.set(); actions.set(ActionRow.Action("Fit page", filled = true) { mode = Mode.PROOF; showProof() }) }
            Mode.PROOF -> {
                actions2.set(
                    ActionRow.Action("Rotate", enabled = !busy && q != null) { turns = (turns + 1) % 4; dirty = true; showProof() },
                    ActionRow.Action("Edges", enabled = q != null) { openEdges() },
                    ActionRow.Action("Retake") { retake() },
                )
                val keep = when { isNew || isRetake -> "Keep page"; dirty || !page.kept -> "Save"; else -> "Done" }
                actions.set(ActionRow.Action(keep, filled = true, enabled = q != null && !busy) { keep() })
            }
        }
    }

    private fun changed() = refresh()

    private var restoreEdges: DoubleArray? = null

    private fun load() = thread {
        val ok = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(photoFile.path, bounds)
            val deg = when (ExifInterface(photoFile.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { ExifInterface.ORIENTATION_ROTATE_90 -> 90; ExifInterface.ORIENTATION_ROTATE_180 -> 180; ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0 }
            check(bounds.outWidth > 0 && bounds.outHeight > 0) { "photo unreadable" }
            fullW = if (deg % 180 == 0) bounds.outWidth else bounds.outHeight; fullH = if (deg % 180 == 0) bounds.outHeight else bounds.outWidth
            val small = PhotoDecode.gray(photoFile, 4)
            detected = PaperDetector.detect(small)?.quad?.scaled(4.0)
            var bmp = BitmapFactory.decodeFile(photoFile.path, BitmapFactory.Options().apply { inSampleSize = 4 }) ?: error("photo unreadable")
            if (deg != 0) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true)
            bmp
        }
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val bmp = ok.getOrNull()
            if (bmp == null) {
                broken = true
                if (!isRetake) thread { Draft.update(draft) { d -> d.pages.firstOrNull { it.id == page.id }?.let { d.setBroken(it) } } }
                refresh(); return@runOnUiThread
            }
            editor.photoScale = fullW.toDouble() / bmp.width; editor.picture = bmp
            if (q == null) { found = detected != null; q = detected ?: Quad.full(fullW, fullH) }
            val edges = restoreEdges; restoreEdges = null
            when {
                edges != null -> { openEdges(); editor.corners = Quad(Pt(edges[0], edges[1]), Pt(edges[2], edges[3]), Pt(edges[4], edges[5]), Pt(edges[6], edges[7])); refresh() }
                found == false && !page.kept || (isRetake && detected == null) -> openEdges()
                else -> showProof()
            }
        }
    }

    /** The page in the scan's look, fitted to the screen; made off the main thread, a stale result dropped. */
    private fun showProof() {
        proof.scaleType = ImageView.ScaleType.FIT_CENTER
        refresh()
        val qq = q ?: return; val t = turns; val seq = ++renderSeq
        busy = true; refresh()
        main.removeCallbacks(showPreparing); main.postDelayed(showPreparing, 300)
        val w = proof.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = proof.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        thread {
            val bmp = runCatching { if (draft.look == Look.ORIGINAL) colourPage(qq, t) else PageWork.bitmap(lookOf(grayBase(qq).rotate(t)), maxOf(w, h)) }.getOrNull()
            runOnUiThread {
                if (seq != renderSeq || isDestroyed) return@runOnUiThread
                busy = false; main.removeCallbacks(showPreparing)
                if (mode == Mode.PROOF) { setShown(bmp); note.visibility = if (bmp == null) View.VISIBLE else View.GONE; if (bmp == null) note.text = "This page can't be shown" }
                refresh()
            }
        }
    }

    private fun lookOf(g: Gray): Gray = if (draft.look == Look.TEXT) Looks.text(g) else g

    @Synchronized private fun grayBase(qq: Quad): Gray {
        base?.takeIf { baseFor == qq }?.let { return it }
        base = null
        val g = PageWork.render(PhotoDecode.gray(photoFile), qq, draft.paper, 0)
        base = g; baseFor = qq; return g
    }

    @Synchronized private fun colourPage(qq: Quad, t: Int): Bitmap {
        colour?.takeIf { colourFor == qq to t }?.let { return it }
        // never over 2200 px a side (a page that is no Letter or A4 keeps its photographed size, up to 3300)
        val (fw, fh) = PhotoDecode.size(photoFile)
        val sz = PageWork.capped(com.bookedos.camera.core.Straighten.outputSize(qq, draft.paper, fw, fh, 200), 2200)
        val (w, h) = sz.w to sz.h
        val b = PageWork.colourBitmap(photoFile, qq, t, w, h, 2)
        colour = b; colourFor = qq to t; return b
    }

    private fun setShown(b: Bitmap?) { proof.setImageBitmap(b); shown = b }

    /** Detail: the page at full size around the tapped point; a tap there goes back to the whole page. */
    private fun tapProof(x: Float, y: Float) {
        if (busy) return
        if (mode == Mode.DETAIL) { mode = Mode.PROOF; showProof(); return }
        val qq = q ?: return; val b = shown ?: return
        // where the tap falls on the fitted page, as a fraction of it
        val s = minOf(proof.width.toFloat() / b.width, proof.height.toFloat() / b.height)
        val ox = (proof.width - b.width * s) / 2; val oy = (proof.height - b.height * s) / 2
        val fx = ((x - ox) / (b.width * s)).coerceIn(0f, 1f); val fy = ((y - oy) / (b.height * s)).coerceIn(0f, 1f)
        val vw = proof.width; val vh = proof.height; val t = turns
        mode = Mode.DETAIL; refresh(); busy = true; val seq = ++renderSeq
        thread {
            val crop = runCatching {
                if (draft.look == Look.ORIGINAL) {
                    val c = colourPage(qq, t)
                    val l = ((fx * c.width) - vw / 2).toInt().coerceIn(0, maxOf(0, c.width - vw)); val tp = ((fy * c.height) - vh / 2).toInt().coerceIn(0, maxOf(0, c.height - vh))
                    Bitmap.createBitmap(c, l, tp, minOf(vw, c.width), minOf(vh, c.height))
                } else {
                    val g = lookOf(grayBase(qq).rotate(t))
                    val cw = minOf(vw, g.w); val ch = minOf(vh, g.h)
                    val l = ((fx * g.w) - cw / 2).toInt().coerceIn(0, g.w - cw); val tp = ((fy * g.h) - ch / 2).toInt().coerceIn(0, g.h - ch)
                    val px = IntArray(cw * ch)
                    for (yy in 0 until ch) for (xx in 0 until cw) { val v = g.px[(tp + yy) * g.w + l + xx].toInt() and 0xFF; px[yy * cw + xx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
                    Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
                }
            }.getOrNull()
            runOnUiThread {
                if (seq != renderSeq || isDestroyed) return@runOnUiThread
                busy = false
                if (crop != null) { proof.scaleType = ImageView.ScaleType.CENTER; setShown(crop) } else mode = Mode.PROOF
                refresh()
            }
        }
    }

    private fun openEdges() {
        edgesFrom = q; editor.corners = q; mode = Mode.EDGES; proof.scaleType = ImageView.ScaleType.FIT_CENTER
        edgesHint.text = edgesText(); refresh()
        // the editor shows the photo upright as taken; the page's turns apply after
    }

    private fun leaveEdges(apply: Boolean) {
        if (apply) {
            val c = editor.corners
            if (c == null || !c.isConvex()) { edgesHint.text = "Corners can't cross, so that one went back."; return }   // stays in Edges
            if (c != q) { q = c; dirty = true; found = found ?: false }; if (c == detected) found = true
        }
        else q = edgesFrom ?: q
        mode = Mode.PROOF; proof.scaleType = ImageView.ScaleType.FIT_CENTER; showProof()
    }

    private fun retake() {
        if (isRetake) draft.dropRetake(page)
        startActivity(Intent(this, CameraActivity::class.java).setAction(CameraActivity.ACTION_SCAN)
            .putExtra(CameraActivity.RETAKE_DRAFT, draft.id).putExtra(CameraActivity.RETAKE_PAGE, page.id))
        finish()
    }

    private fun keep() {
        val qq = q ?: return; val t = turns; val f = found
        busy = true; refresh()
        thread {
            val ok = runCatching {
                Draft.update(draft) { d ->
                    val p = d.pages.firstOrNull { it.id == page.id } ?: return@update
                    if (isRetake) d.acceptRetake(p, qq, t, f)
                    else if (dirty || !p.kept || p.corners != qq) d.setCorners(p, qq, t, f, kept = true)
                }
            }.isSuccess
            runOnUiThread { busy = false; if (ok) { setResult(RESULT_OK); finish() } else { refresh(); host.confirm("The page wasn't saved", "", "OK") { } } }
        }
    }

    /** The page's other actions. */
    private fun menu() {
        val sheet = Sheet(this, title()) { host.close() }
        val i = draft.pages.indexOfFirst { it.id == page.id }
        fun row(label: String, enabled: Boolean, go: () -> Unit) {
            sheet.body.addView(Rows.row(this, label, onClick = if (enabled) ({ host.close(); go() }) else null).apply { alpha = if (enabled) 1f else 0.45f })
            sheet.body.addView(Ui.hairline(this))
        }
        row("Move earlier", i > 0) { move(-1) }
        row("Move later", i < draft.pages.size - 1) { move(1) }
        row("Read page", true) { startActivity(Intent(this, TextActivity::class.java).putExtra(TextActivity.DRAFT, draft.id).putExtra(TextActivity.PAGE, page.id)) }
        row("Remove page", true) { removePage() }
        host.open(sheet)
    }

    private fun removePage() {
        val i = draft.pages.indexOfFirst { it.id == page.id }
        host.confirm("Remove page ${i + 1}?", "", "Remove") {
            thread { Draft.update(draft) { d -> d.pages.firstOrNull { it.id == page.id }?.let { d.remove(it) } } }
            finish()
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        q?.let { out.putDoubleArray("q", it.points.flatMap { p -> listOf(p.x, p.y) }.toDoubleArray()) }
        out.putInt("turns", turns); out.putBoolean("dirty", dirty); found?.let { out.putBoolean("found", it) }
        if (mode == Mode.EDGES) editor.corners?.let { out.putDoubleArray("edges", it.points.flatMap { p -> listOf(p.x, p.y) }.toDoubleArray()) }
    }

    override fun onDestroy() { main.removeCallbacks(showPreparing); super.onDestroy() }

    private fun move(by: Int) {
        Draft.update(draft) { d -> d.pages.firstOrNull { it.id == page.id }?.let { d.move(it, by) } }
        Draft.load(this, draft.id)?.let { d -> draft = d; d.pages.firstOrNull { it.id == page.id }?.let { page = it } }
        refresh()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (host.onBack()) return
        when {
            mode == Mode.EDGES -> leaveEdges(false)
            mode == Mode.DETAIL -> { mode = Mode.PROOF; proof.scaleType = ImageView.ScaleType.FIT_CENTER; showProof() }
            isRetake -> host.confirm("Discard the retake?", "The page stays as it was.", "Discard") { draft.dropRetake(page); finish() }
            isNew -> host.confirm("Remove this page?", "", "Remove") { Draft.update(draft) { d -> d.pages.firstOrNull { it.id == page.id }?.let { d.remove(it) } }; finish() }
            dirty -> host.confirm("Discard changes?", "", "Discard") { finish() }
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    companion object {
        const val DRAFT = "draft"; const val PAGE = "page"; const val NEW = "new"; const val RETAKE = "retake"
    }
}

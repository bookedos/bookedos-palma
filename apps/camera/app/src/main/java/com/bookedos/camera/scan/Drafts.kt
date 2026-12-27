// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.content.Context
import com.bookedos.camera.core.Look
import com.bookedos.camera.core.Paper
import com.bookedos.camera.core.Pt
import com.bookedos.camera.core.Quad
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * A scan in progress (agreed plan 2026-11-29, section 3): one private folder per scan holding each page's original
 * photo under a stable page id, its accepted corners, quarter turns and revision, and a manifest that is replaced
 * atomically (written to a temporary file, then renamed) only after the files it names are complete. An OCR result is
 * stored with the revision it was made from and is ignored once the page has changed.
 *
 * Every read and change of the manifest holds one process lock (review 2026-12-02): a read never deletes a file another
 * thread is about to rename. Unfinished ".part" files are cleared only at a cold start ([clearStale]), never by a read.
 */
class Draft private constructor(val dir: File, val id: String) {
    /**
     * [found]: null while the paper has not been looked for yet (Preparing), true when the detector found it, false when
     * it fell back to the whole photo (Check crop). [kept]: the user accepted the page in its proof.
     */
    class Page(val id: String, var rev: Int, var corners: Quad?, var turns: Int, var found: Boolean? = null, var kept: Boolean = false,
               /** The photo's file name: a retake gets a new name, so the manifest switches photos in one atomic write. */
               var photo: String = "$id.jpg", var broken: Boolean = false) {
        fun original(d: Draft) = File(d.dir, photo)
        /** A retake waiting for Keep; the accepted photo stays until then. */
        fun staged(d: Draft) = File(d.dir, "$id.retake.jpg")
        /** OCR is of the page at its paper size, so a change of paper reads it again. */
        fun ocrFile(d: Draft) = File(d.dir, "$id.r$rev${PageWork.MADE}.${d.paper.name.lowercase()}.ocr.json")
        /** Needs the user: the paper was not found and the page was not accepted as it is, or its photo can't be read. */
        val needsCheck get() = broken || (found == false && !kept)
        /** Not looked at yet (the grid says Preparing). */
        val preparing get() = corners == null && !broken
    }

    var title: String = ""
    var look: Look = Look.GRAY
    var paper: Paper = Paper.LETTER
    val pages = ArrayList<Page>()
    var created: Long = System.currentTimeMillis()
    /** A file was saved from this scan (it then offers Finish scan instead of Discard scan). */
    var exported = false

    /** A new page from [jpeg]; the photo file is complete before the manifest names it. */
    fun addPage(jpeg: ByteArray): Page {
        val p = Page(UUID.randomUUID().toString().substring(0, 8), 1, null, 0)
        val tmp = File(dir, "${p.id}.jpg.part"); tmp.writeBytes(jpeg); check(tmp.renameTo(p.original(this)))
        pages += p; save(); return p
    }

    /** A retake is written beside the page; the page itself is untouched until [acceptRetake]. */
    fun stageRetake(p: Page, jpeg: ByteArray) {
        val tmp = File(dir, "${p.id}.retake.part"); tmp.writeBytes(jpeg); check(tmp.renameTo(p.staged(this)))
    }

    /**
     * The staged retake becomes the page (same place and id), with the corners and turns accepted with it. The retake is
     * renamed to a new photo name first and the manifest then names it with the new revision, in one write; only after
     * that is the old photo deleted. Whatever fails, the manifest names one photo with the crop, revision and OCR made
     * for it.
     */
    fun acceptRetake(p: Page, q: Quad?, turns: Int, found: Boolean?) {
        val old = p.original(this)
        val name = "${p.id}.v${p.rev + 1}.jpg"
        check(p.staged(this).renameTo(File(dir, name))) { "retake not swapped" }
        val was = listOf(p.photo, p.corners, p.turns, p.found, p.kept, p.rev, p.broken)
        p.photo = name; p.corners = q; p.turns = ((turns % 4) + 4) % 4; p.found = found; p.kept = true; p.rev++; p.broken = false
        try { save() } catch (e: Exception) {
            @Suppress("UNCHECKED_CAST")
            run { p.photo = was[0] as String; p.corners = was[1] as Quad?; p.turns = was[2] as Int; p.found = was[3] as Boolean?; p.kept = was[4] as Boolean; p.rev = was[5] as Int; p.broken = was[6] as Boolean }
            throw e
        }
        if (old.name != name) old.delete()
    }

    /** The page's photo can't be read: the grid says so and offers Retake or Remove. */
    fun setBroken(p: Page) { if (!p.broken) { p.broken = true; save() } }

    fun dropRetake(p: Page) { p.staged(this).delete() }

    /** The accepted crop of a page (from its proof): a new revision, so every picture and OCR result is made again. */
    fun setCorners(p: Page, q: Quad?, turns: Int, found: Boolean? = p.found, kept: Boolean = true) {
        p.corners = q; p.turns = ((turns % 4) + 4) % 4; p.found = found; p.kept = kept; p.rev++; save()
    }

    /** The detector's result for a page nobody has touched yet; same revision (nothing made from it yet). */
    fun setDetected(p: Page, q: Quad?, full: Quad) {
        if (p.corners != null || p.kept) return
        p.found = q != null; p.corners = q ?: full; save()
    }

    fun remove(p: Page) { pages.remove(p); save(); dir.listFiles { f -> f.name.startsWith(p.id) }?.forEach { it.delete() } }

    fun move(p: Page, by: Int) {
        val i = pages.indexOf(p); val j = (i + by).coerceIn(0, pages.size - 1)
        if (i < 0 || i == j) return
        pages.removeAt(i); pages.add(j, p); save()
    }

    fun delete() { dir.deleteRecursively() }

    fun save() {
        val o = JSONObject().put("id", id).put("title", title).put("look", look.name).put("paper", paper.name).put("created", created).put("exported", exported)
        o.put("pages", JSONArray().apply {
            for (p in pages) put(JSONObject().put("id", p.id).put("rev", p.rev).put("turns", p.turns).put("kept", p.kept).put("photo", p.photo).put("broken", p.broken).apply {
                p.found?.let { put("found", it) }
                p.corners?.let { q -> put("corners", JSONArray(q.points.flatMap { listOf(it.x, it.y) })) }
            })
        })
        val tmp = File(dir, "scan.json.part"); tmp.writeText(o.toString())
        check(tmp.renameTo(File(dir, "scan.json"))) { "manifest not written" }
    }

    companion object {
        private fun root(ctx: Context) = File(ctx.filesDir, "scans").apply { mkdirs() }

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("scans", Context.MODE_PRIVATE)

        /** A new scan, named from a counter that only goes up ("Scan 0042"), never from the clock; it becomes the active one. */
        fun create(ctx: Context): Draft {
            val id = UUID.randomUUID().toString()
            val n = prefs(ctx).getInt("counter", 0) + 1
            synchronized(LOCK) { prefs(ctx).edit().putInt("counter", n).putString("active", id).apply() }
            return Draft(File(root(ctx), id).apply { mkdirs() }, id).also { it.title = "Scan %04d".format(n); synchronized(LOCK) { it.save() } }
        }

        /**
         * The scan in progress, across cold starts: the remembered one, else the newest left on disk (an older install
         * kept no pointer). Null when there is none.
         */
        fun active(ctx: Context): Draft? {
            prefs(ctx).getString("active", null)?.let { id -> load(ctx, id)?.let { return it } }
            return all(ctx).firstOrNull()?.also { prefs(ctx).edit().putString("active", it.id).apply() }
        }

        /** Ends [d] as the scan in progress (Finish or Discard); its files are deleted by the caller. */
        fun clearActive(ctx: Context, d: Draft) { if (prefs(ctx).getString("active", null) == d.id) prefs(ctx).edit().remove("active").apply() }

        fun load(ctx: Context, id: String): Draft? = synchronized(LOCK) {
            load(File(root(ctx), id), id)?.also { d ->
                // a scan from before scans had numbers gets the next one
                if (d.title.isBlank()) {
                    val n = prefs(ctx).getInt("counter", 0) + 1
                    prefs(ctx).edit().putInt("counter", n).apply()
                    d.title = "Scan %04d".format(n); d.save()
                }
            }
        }

        /** [update] for a scan already in hand. */
        fun <T> update(d: Draft, block: (Draft) -> T): T? = synchronized(LOCK) { load(d.dir, d.id)?.let(block) }

        /**
         * Unfinished files left by a process that died mid-write, cleared at the camera's cold start (never by a read, which
         * could delete a file another thread is about to rename). Only files older than a minute are touched.
         */
        fun clearStale(ctx: Context) = synchronized(LOCK) {
            val old = System.currentTimeMillis() - 60_000
            root(ctx).listFiles()?.forEach { dir -> dir.listFiles { x -> x.name.contains(".part") && x.lastModified() < old }?.forEach { it.delete() } }
        }

        private fun load(dir: File, id: String): Draft? {
            val f = File(dir, "scan.json")
            if (!f.exists()) return null
            val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return null
            return Draft(dir, id).apply {
                title = o.optString("title"); look = runCatching { Look.valueOf(o.optString("look")) }.getOrDefault(Look.GRAY)
                paper = runCatching { Paper.valueOf(o.optString("paper")) }.getOrDefault(Paper.LETTER); created = o.optLong("created"); exported = o.optBoolean("exported")
                val arr = o.getJSONArray("pages")
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    val c = p.optJSONArray("corners")?.let { a -> Quad(Pt(a.getDouble(0), a.getDouble(1)), Pt(a.getDouble(2), a.getDouble(3)), Pt(a.getDouble(4), a.getDouble(5)), Pt(a.getDouble(6), a.getDouble(7))) }
                    // older scans have no "found": a page with corners counts as found and accepted
                    val found = if (p.has("found")) p.getBoolean("found") else if (c != null) true else null
                    val pid = p.getString("id")
                    val page = Page(pid, p.getInt("rev"), c, p.optInt("turns"), found, p.optBoolean("kept", c != null), p.optString("photo", "$pid.jpg"), p.optBoolean("broken"))
                    if (page.original(this).exists()) pages += page   // a page whose photo never completed is dropped
                }
            }
        }

        private val LOCK = Any()

        /**
         * A change to scan [id] made on the manifest as it is on disk now, never on a copy an activity loaded earlier
         * (the camera's detector and the pages screen can both change one scan). Returns [block]'s result, or null when
         * the scan is gone.
         */
        fun <T> update(ctx: Context, id: String, block: (Draft) -> T): T? = synchronized(LOCK) { load(ctx, id)?.let(block) }

        /** Every unfinished scan, newest first. */
        fun all(ctx: Context): List<Draft> = root(ctx).listFiles()?.mapNotNull { load(ctx, it.name) }?.sortedByDescending { it.created }.orEmpty()

        /** Deletes [d]'s folder (Finish or Discard), off the main thread for a long scan. */
        fun delete(d: Draft) = synchronized(LOCK) { d.delete() }
    }
}

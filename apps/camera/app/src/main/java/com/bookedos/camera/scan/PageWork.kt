// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.bookedos.camera.core.Box
import com.bookedos.camera.core.EpubWriter
import com.bookedos.camera.core.ExportPage
import com.bookedos.camera.core.Gray
import com.bookedos.camera.core.Look
import com.bookedos.camera.core.Looks
import com.bookedos.camera.core.OcrBlock
import com.bookedos.camera.core.OcrLine
import com.bookedos.camera.core.OcrPage
import com.bookedos.camera.core.OcrPara
import com.bookedos.camera.core.OcrWord
import com.bookedos.camera.core.PageLayout
import com.bookedos.camera.core.PaperDetector
import com.bookedos.camera.core.Quad
import com.bookedos.camera.core.Straighten
import com.bookedos.camera.core.TextWriter
import com.googlecode.leptonica.android.JpegIO
import com.googlecode.leptonica.android.ReadFile
import com.googlecode.leptonica.android.Scale
import com.googlecode.leptonica.android.WriteFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The scan steps for one page and the exports (agreed plan sections 3 and 4). Everything is keyed by the page's
 * revision, so a result made from an older crop is never used for a newer one.
 */
object PageWork {
    /** In the names of the pictures and OCR results kept for a page: changed when the clean-up changes, so a scan begun in an older version is made again. */
    const val MADE = ".c3"

    /** The page's photo upright, as luminance. */
    fun photo(d: Draft, p: Draft.Page, sample: Int = 1): Gray = PhotoDecode.gray(p.original(d), sample)

    /** The paper's corners in the full-size upright photo, found once (null when nothing credible was found). */
    fun detect(d: Draft, p: Draft.Page): Quad? {
        val small = photo(d, p, 4)
        return PaperDetector.detect(small)?.quad?.scaled(4.0)
    }

    /** The corrected Gray page (straightened, turned, lighting flattened): what OCR reads and every look starts from. */
    fun grayPage(d: Draft, p: Draft.Page): Gray {
        val ph = photo(d, p)
        // a page nobody has looked at yet is found now, from the photo already in hand
        val q = p.corners ?: run {
            val found = PaperDetector.detect(ph)?.quad
            val full = Quad.full(ph.w, ph.h)
            Draft.update(d) { fresh -> fresh.pages.firstOrNull { it.id == p.id }?.let { fresh.setDetected(it, found, full) } }
            p.found = found != null; p.corners = found ?: full
            p.corners!!
        }
        return render(ph, q, d.paper, p.turns)
    }

    /** [photo] cut along [q], flattened to [paper], lighting evened out, turned: the Gray look of a page. */
    fun render(photo: Gray, q: Quad, paper: com.bookedos.camera.core.Paper, turns: Int, ppi: Int = Straighten.PPI): Gray {
        val flat = Straighten.warp(photo, q, Straighten.outputSize(q, paper, photo.w, photo.h, ppi))
        return Looks.gray(if (turns % 4 == 0) flat else flat.rotate(turns % 4))
    }

    /** A Gray plane as an opaque bitmap no longer than [longSide]. */
    fun bitmap(g: Gray, longSide: Int = Int.MAX_VALUE): android.graphics.Bitmap {
        val s = if (maxOf(g.w, g.h) > longSide) g.downscale(longSide) else g
        val px = IntArray(s.w * s.h) { val v = s.px[it].toInt() and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        return android.graphics.Bitmap.createBitmap(px, s.w, s.h, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** [s] scaled down so neither side is over [longSide] (a page that is no Letter or A4 keeps its photographed size,
     *  which can be 3300 px: a thumbnail of that would be 31 MB). */
    fun capped(s: Straighten.Size, longSide: Int): Straighten.Size {
        val f = longSide.toDouble() / maxOf(s.w, s.h)
        return if (f >= 1.0) s else Straighten.Size(maxOf(1, (s.w * f).toInt()), maxOf(1, (s.h * f).toInt()), s.ppi)
    }

    /**
     * A page's small picture for the pages grid, in the scan's look and paper, cached per revision, look and paper
     * (a change of any of them draws it again). At most [THUMB] px on either side, whatever the page's shape.
     */
    fun thumb(d: Draft, p: Draft.Page): android.graphics.Bitmap? {
        val q = p.corners ?: return null
        val f = File(d.dir, "${p.id}.r${p.rev}$MADE.${d.look.name.lowercase()}.${d.paper.name.lowercase()}.thumb.png")
        if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.path)?.let { return it }
        val bmp = if (d.look == Look.ORIGINAL) {
            val (pw, ph) = PhotoDecode.size(p.original(d))
            val sz = capped(Straighten.outputSize(q, d.paper, pw, ph, 40), THUMB)   // the page before its turns
            colourBitmap(p.original(d), q, p.turns, sz.w, sz.h, 8)
        } else {
            val small = q.scaled(0.25)
            val ph = photo(d, p, 4)
            // cleaned at about 100 to the inch and only then made small: at the small size a shadow is as steep as an edge
            val flat = Straighten.warp(ph, small, Straighten.outputSize(small, d.paper, ph.w, ph.h, 100))
            val g = Looks.gray(if (p.turns % 4 == 0) flat else flat.rotate(p.turns % 4))
            bitmap(if (d.look == Look.TEXT) Looks.text(g) else g, THUMB)
        }
        runCatching { val tmp = File(d.dir, "${f.name}.part"); tmp.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; tmp.renameTo(f) }
        return bmp
    }

    /** The page picture for the draft's look, kept per revision, look and paper: JPEG for Gray, PNG for Text (0/255). */
    private fun pictureFile(d: Draft, p: Draft.Page) = File(d.dir, "${p.id}.r${p.rev}$MADE.${d.look.name.lowercase()}.${d.paper.name.lowercase()}.${if (d.look == Look.TEXT) "png" else "jpg"}")

    /** That picture when it has been made already, without rendering anything. */
    fun picture(d: Draft, p: Draft.Page): File? = pictureFile(d, p).takeIf { it.exists() }

    fun picture(d: Draft, p: Draft.Page, gray: Gray): File {
        val f = pictureFile(d, p); val ext = f.extension
        if (f.exists()) return f
        if (d.look == Look.ORIGINAL) { colour(d, p, gray.w, gray.h, f); return f }
        val src = if (d.look == Look.TEXT) Looks.text(gray) else gray
        val pix = ReadFile.readBytes8(src.px, src.w, src.h)
        try {
            // Leptonica picks the file format from the name, so the partial file keeps the real extension
            val tmp = File(d.dir, "${f.nameWithoutExtension}.part.$ext").apply { delete() }
            if (d.look == Look.TEXT) check(WriteFile.writeImpliedFormat(pix, tmp)) { "page picture not written" }
            else tmp.writeBytes(JpegIO.compressToJpeg(pix, 85, false))
            check(tmp.renameTo(f))
        } finally { pix.recycle() }
        return f
    }

    /**
     * The Original look: the colour photo straightened by the platform's perspective matrix, at 200 ppi (the colour
     * picture is decoded at half size, 2304 x 1728, never at 16 MP), with the page's quarter turns, as JPEG.
     */
    private fun colour(d: Draft, p: Draft.Page, grayW: Int, grayH: Int, out: File) {
        // the page before its turns is grayW x grayH at 300 ppi when unturned; 200 ppi is two thirds of that
        val (pw, ph) = if (p.turns % 2 == 0) grayW to grayH else grayH to grayW
        val turned = colourBitmap(p.original(d), p.corners, p.turns, pw * 2 / 3, ph * 2 / 3, 2)
        val tmp = File(d.dir, "${out.nameWithoutExtension}.part.jpg")
        tmp.outputStream().use { turned.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
        turned.recycle()
        check(tmp.renameTo(out))
    }

    /**
     * The colour photo [file] (decoded at 1/[sample] size, upright) cut along [q] (full-size coordinates; null is the
     * whole photo) onto a [w] x [h] page by the platform's perspective matrix, then given its quarter [turns].
     */
    fun colourBitmap(file: File, q: Quad?, turns: Int, w: Int, h: Int, sample: Int): android.graphics.Bitmap {
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        var src = android.graphics.BitmapFactory.decodeFile(file.path, opts) ?: error("photo unreadable")
        val exif = android.media.ExifInterface(file.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
        val deg = when (exif) { android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90; android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180; android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0 }
        if (deg != 0) { val r = android.graphics.Bitmap.createBitmap(src, 0, 0, src.width, src.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true); src.recycle(); src = r }
        val qs = (q ?: Quad.full(src.width * sample, src.height * sample)).scaled(1.0 / sample)
        val m = android.graphics.Matrix()
        val from = qs.points.flatMap { listOf(it.x.toFloat(), it.y.toFloat()) }.toFloatArray()
        val to = floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat())
        check(m.setPolyToPoly(from, 0, to, 0, 4)) { "corners unusable" }
        val pageBmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(pageBmp).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(src, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)) }
        src.recycle()
        return if (turns % 4 == 0) pageBmp else android.graphics.Bitmap.createBitmap(pageBmp, 0, 0, w, h, android.graphics.Matrix().apply { postRotate(90f * (turns % 4)) }, true).also { pageBmp.recycle() }
    }

    fun blank(gray: Gray) = Looks.isBlank(Looks.text(gray))

    /** The page's OCR result already made for this revision and paper, without rendering anything; null when there is none. */
    fun cachedOcr(d: Draft, p: Draft.Page): OcrPage? = load(p.ocrFile(d))

    /** OCR for one page through [ocr], cached per revision. */
    fun ocr(d: Draft, p: Draft.Page, gray: Gray, ocr: Ocr): OcrPage {
        load(p.ocrFile(d))?.let { return it }
        val page = if (blank(gray)) OcrPage(gray.w, gray.h, emptyList()) else ocr.read(gray, Straighten.PPI)
        store(p.ocrFile(d), page)
        return page
    }

    /**
     * How the page looked: its words in their sizes, weight and places, with its pictures (PageLayout). Read from the Gray
     * plane; the pictures are cut from the page in the scan's look.
     */
    fun layout(o: OcrPage, gray: Gray): PageLayout = PageLayout.of(o, gray)

    /** The parts of [picture] (a page's picture file, [pageW] wide in the layout's pixels) that [boxes] name, no wider than [wide]. */
    fun cut(picture: File, pageW: Int, boxes: List<Box>, wide: Int): List<android.graphics.Bitmap> {
        if (boxes.isEmpty()) return emptyList()
        @Suppress("DEPRECATION") val r = android.graphics.BitmapRegionDecoder.newInstance(picture.path, false) ?: error("page picture unreadable")
        try {
            val f = r.width.toDouble() / pageW   // the Original look is kept at 200 ppi, the others at the page's 300
            return boxes.map { b ->
                val l = (b.l * f).toInt().coerceIn(0, r.width - 1); val t = (b.t * f).toInt().coerceIn(0, r.height - 1)
                val rect = android.graphics.Rect(l, t, ((b.l + b.w) * f).toInt().coerceIn(l + 1, r.width), ((b.t + b.h) * f).toInt().coerceIn(t + 1, r.height))
                val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = maxOf(1, Integer.highestOneBit(maxOf(1, rect.width() / wide))) }
                r.decodeRegion(rect, o)
            }
        } finally { r.recycle() }
    }

    enum class Format(val ext: String, val mime: String) { PDF("pdf", "application/pdf"), EPUB("epub", "application/epub+zip"), TEXT("txt", "text/plain") }

    /** Thrown inside an export when it is cancelled; nothing is published. */
    class Cancelled : RuntimeException("cancelled")

    /** A published export: where it is and the name it really got. */
    class Saved(val uri: Uri, val name: String)

    /**
     * The whole draft as [format], named [name], published to Documents/Scans. [stage] is told what is happening and
     * how many pages are done; [cancelled] is asked before each page and before the final copy, after which the export
     * can no longer be stopped. A failure or a cancel removes the unfinished file and keeps the draft.
     */
    fun export(ctx: Context, d: Draft, format: Format, name: String, cancelled: () -> Boolean, stage: (String, Int, Int) -> Unit): Saved {
        val pages = d.pages.toList()   // the revision list frozen for this export
        val revs = pages.map { it.rev }
        val n = pages.size
        fun check(i: Int) { if (cancelled()) throw Cancelled(); stage("Reading page ${i + 1} of $n", i, n) }
        stage("Preparing", 0, n)
        // a name of its own: a second camera screen's start-up cleanup never takes a running export's file
        val tmp = File(ctx.cacheDir, "export.${java.util.UUID.randomUUID()}.${format.ext}").apply { delete() }
        try {
            Ocr(ctx).use { ocr ->
                when (format) {
                    Format.PDF -> {
                        // one recognition pass gives both the PDF and the cached OCR result of each page
                        // one page plane at a time: made when the PDF needs it, dropped when the next one is made
                        var held: Pair<Int, Gray>? = null
                        fun gray(i: Int): Gray = held?.takeIf { it.first == i }?.second ?: run { check(i); grayPage(d, pages[i]) }.also { held = i to it }
                        ocr.pdf(tmp, name, n, Straighten.PPI, { i -> gray(i) to picture(d, pages[i], gray(i)) }, { blank(gray(it)) }) { i, page ->
                            if (pages[i].rev == revs[i]) store(pages[i].ocrFile(d), page)
                            stage("Reading page ${i + 1} of $n", i + 1, n)
                        }
                    }
                    else -> {
                        val export = pages.mapIndexed { i, p ->
                            check(i)
                            // Text needs no pictures: a page already read is not even rendered again
                            val cached = if (format == Format.TEXT) cachedOcr(d, p) else null
                            val g = if (cached == null) grayPage(d, p) else null
                            val o = cached ?: ocr(d, p, g!!, ocr)
                            stage("Reading page ${i + 1} of $n", i + 1, n)
                            if (format == Format.TEXT) ExportPage(o, ByteArray(0), "image/jpeg")
                            else {
                                val plane = g ?: grayPage(d, p); val look = layout(o, plane)
                                val cuts = cut(picture(d, p, plane), plane.w, look.items.filterIsInstance<PageLayout.Picture>().map { it.box }, 1240).map { b ->
                                    java.io.ByteArrayOutputStream().also { out -> b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out); b.recycle() }.toByteArray() }
                                ExportPage(o, readerPicture(d, p, plane), "image/jpeg", look, cuts)
                            }
                        }
                        if (cancelled()) throw Cancelled()
                        stage("Writing", n, n)
                        tmp.outputStream().use { out ->
                            if (format == Format.EPUB) EpubWriter.write(name, iso(System.currentTimeMillis()), d.id, export, out) else TextWriter.write(export, out)
                        }
                    }
                }
            }
            if (cancelled()) throw Cancelled()
            stage("Finishing", n, n)
            return publish(ctx, tmp, name, format)
        } finally { tmp.delete() }
    }

    /**
     * A smaller picture for the EPUB (about 1240 px wide): enough for a reader's screen, a tenth of the bytes. In the
     * scan's look, as the proof and the PDF show it: B&W is the one-bit page, Original the colour photo.
     */
    private fun readerPicture(d: Draft, p: Draft.Page, gray: Gray): ByteArray {
        if (d.look == Look.ORIGINAL) {
            val w = minOf(1240, gray.w); val h = maxOf(1, gray.h * w / gray.w)
            // [gray] is the page after its turns; colourBitmap wants the size before them and turns it itself
            val b = colourBitmap(p.original(d), p.corners, p.turns, if (p.turns % 2 == 0) w else h, if (p.turns % 2 == 0) h else w, 2)
            return java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, it); b.recycle() }.toByteArray()
        }
        val src = if (d.look == Look.TEXT) Looks.text(gray) else gray
        val pix = ReadFile.readBytes8(src.px, src.w, src.h)
        try {
            val f = 1240f / gray.w
            val small = if (f < 1f) Scale.scale(pix, f) else pix
            try { return JpegIO.compressToJpeg(small, 75, false) } finally { if (small !== pix) small.recycle() }
        } finally { pix.recycle() }
    }

    /** [file] copied to Documents/Scans as [base].ext; a name already there is never overwritten ("Scan 0042 (2)"). */
    private fun publish(ctx: Context, file: File, base: String, f: Format): Saved {
        val cr = ctx.contentResolver
        val vol = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val clean = base.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifEmpty { "Scan" }
        fun taken(n: String) = runCatching {
            cr.query(vol, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf("Documents/Scans/", n), null)?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
        var name = "$clean.${f.ext}"; var k = 2
        while (taken(name)) name = "$clean ($k).${f.ext}".also { k++ }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, f.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Scans"); put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(vol, values) ?: error("$name could not be created")
        try {
            cr.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
            check(cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1) { "$name could not be finished" }
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        // the name MediaStore really gave it (it adds a number itself when another app's file has the name)
        val real = runCatching { cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull() ?: name
        return Saved(uri, real)
    }

    /**
     * Rows this app left pending (a photo or an export cut off by the process dying mid-copy) are removed at the next
     * start; a finished file is never pending. The export's own temporary file in the cache goes too.
     */
    fun cleanPending(ctx: Context) {
        Draft.clearStale(ctx)
        // an export running in this process owns its pending row and its cache file: nothing is cleaned under it
        if (Job.current?.ended == false) return
        val cr = ctx.contentResolver
        val args = android.os.Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(ctx.packageName))
        }
        for (vol in listOf(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))) {
            runCatching {
                cr.query(vol, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c ->
                    while (c.moveToNext()) cr.delete(android.content.ContentUris.withAppendedId(vol, c.getLong(0)), null, null)
                }
            }
        }
        ctx.cacheDir.listFiles { f -> f.name.startsWith("export.") }?.forEach { it.delete() }
    }

    const val THUMB = 420

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    private fun store(f: File, page: OcrPage) {
        val o = JSONObject().put("w", page.width).put("h", page.height).put("blocks", JSONArray().apply {
            for (b in page.blocks) put(JSONArray().apply { for (pa in b.paras) put(JSONArray().apply { for (l in pa.lines) put(JSONArray().apply {
                for (w in l.words) put(JSONArray().put(w.text).put(w.box.l).put(w.box.t).put(w.box.w).put(w.box.h).put(w.conf)) }) }) })
        })
        val tmp = File(f.path + ".part"); tmp.writeText(o.toString()); tmp.renameTo(f)
    }

    private fun load(f: File): OcrPage? {
        if (!f.exists()) return null
        return runCatching {
            val o = JSONObject(f.readText()); val bs = o.getJSONArray("blocks")
            OcrPage(o.getInt("w"), o.getInt("h"), (0 until bs.length()).map { bi -> val ps = bs.getJSONArray(bi)
                OcrBlock((0 until ps.length()).map { pi -> val ls = ps.getJSONArray(pi)
                    OcrPara((0 until ls.length()).map { li -> val ws = ls.getJSONArray(li)
                        OcrLine((0 until ws.length()).map { wi -> val w = ws.getJSONArray(wi)
                            OcrWord(w.getString(0), Box(w.getInt(1), w.getInt(2), w.getInt(3), w.getInt(4)), w.getDouble(5)) }) }) }) })
        }.getOrNull()
    }
}

// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.app.Activity
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import com.bookedos.camera.core.EpubWriter
import com.bookedos.camera.core.ExportPage
import com.bookedos.camera.core.Gray
import com.bookedos.camera.core.Looks
import com.bookedos.camera.core.OcrPage
import com.bookedos.camera.core.PaperDetector
import com.bookedos.camera.core.Paper
import com.bookedos.camera.core.Quad
import com.bookedos.camera.core.Straighten
import com.bookedos.camera.core.TextWriter
import com.googlecode.leptonica.android.JpegIO
import com.googlecode.leptonica.android.ReadFile
import java.io.File
import kotlin.concurrent.thread

/**
 * The agreed plan's M1 on the Palma: every photo in the app's bench folder (test pages only) goes through the whole scan
 * path, timed step by step, and comes out as one PDF, one EPUB and one text file beside a report. Started from adb:
 * `am start -n com.bookedos.camera/.scan.BenchActivity`. It writes only inside the app's own external files folder.
 */
class BenchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { textSize = 18f; setPadding(32, 64, 32, 32); text = "Bench running" }
        setContentView(status)
        val dir = File(getExternalFilesDir(null), "bench")
        if (intent.getBooleanExtra("draft", false)) {
            // the test photos as a scan draft, to walk the scan screens without a page in front of the camera
            val d = Draft.create(this)
            dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name }?.take(intent.getIntExtra("pages", 3))?.forEach { d.addPage(it.readBytes()) }
            startActivity(android.content.Intent(this, ScanActivity::class.java).putExtra(ScanActivity.DRAFT, d.id)); finish(); return
        }
        thread(name = "bench") {
            val msg = try { run(dir) } catch (t: Throwable) { Log.e(TAG, "bench failed", t); "failed: $t" }
            File(dir, "done.txt").writeText(msg + "\n")
            runOnUiThread { status.text = msg }
        }
    }

    private fun run(dir: File): String {
        val photos = dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name }.orEmpty()
        require(photos.isNotEmpty()) { "no .jpg in $dir" }
        val out = File(dir, "out").apply { deleteRecursively(); mkdirs() }
        val report = StringBuilder("photo\tdecode_ms\tdetect_ms\twarp_ms\tgray_ms\ttext_ms\tjpeg_ms\tfound\tblank\tpss_mb\n")
        val blanks = ArrayList<Boolean>()
        var peak = 0L
        fun pss(): Long = Debug.getPss() / 1024
        val pages = ArrayList<Pair<Gray, File>>()
        for (p in photos) {
            var t = SystemClock.elapsedRealtime()
            fun lap(): Long { val n = SystemClock.elapsedRealtime(); val d = n - t; t = n; return d }
            val photo = PhotoDecode.gray(p); val dec = lap()
            val found = PaperDetector.detect(photo); val det = lap()
            val quad = found?.quad ?: Quad.full(photo.w, photo.h)
            val paper = if (p.name.contains("RECEIPT")) Paper.RECEIPT else if (p.name.contains("A4")) Paper.A4 else Paper.LETTER
            val flat = Straighten.warp(photo, quad, Straighten.outputSize(quad, paper, photo.w, photo.h)); val warp = lap()
            val gray = Looks.gray(flat); val gr = lap()
            val blank = Looks.inkFraction(Looks.text(gray)) < Looks.BLANK_INK; val tx = lap(); blanks += blank
            val pic = File(out, p.name.removeSuffix(".jpg") + "-page.jpg")
            val pix = ReadFile.readBytes8(gray.px, gray.w, gray.h)
            pic.writeBytes(JpegIO.compressToJpeg(pix, 85, false)); pix.recycle()
            val jp = lap()
            peak = maxOf(peak, pss())
            report.append("${p.name}\t$dec\t$det\t$warp\t$gr\t$tx\t$jp\t${found != null}\t$blank\t${pss()}\n")
            pages += gray to pic
        }
        val ocrPages = arrayOfNulls<OcrPage>(pages.size)
        val ocrMs = LongArray(pages.size)
        val t0 = SystemClock.elapsedRealtime()
        var last = t0
        Ocr(this).use { ocr ->
            val loaded = SystemClock.elapsedRealtime(); report.append("ocr_load_ms\t${loaded - t0}\n"); last = loaded
            ocr.pdf(File(out, "scan.pdf"), "Bench scan", pages, Straighten.PPI, { blanks[it] }) { i, page ->
                val n = SystemClock.elapsedRealtime(); ocrMs[i] = n - last; last = n
                ocrPages[i] = page; peak = maxOf(peak, pss())
            }
        }
        val pdfMs = SystemClock.elapsedRealtime() - t0
        photos.forEachIndexed { i, p ->
            report.append("ocr\t${p.name}\t${ocrMs[i]}\t${ocrPages[i]?.words?.size ?: 0}\t${"%.1f".format(ocrPages[i]?.meanConf() ?: 0.0)}\n")
            File(out, p.name.removeSuffix(".jpg") + ".txt").writeText(ocrPages[i]?.paragraphs()?.joinToString("\n\n").orEmpty() + "\n")
        }
        val export = pages.indices.map { ExportPage(ocrPages[it]!!, pages[it].second.readBytes(), "image/jpeg") }
        var t = SystemClock.elapsedRealtime()
        File(out, "scan.epub").outputStream().use { EpubWriter.write("Bench scan", "2026-11-29T00:00:00Z", "00000000-0000-4000-8000-0000000000b1", export, it) }
        val epubMs = SystemClock.elapsedRealtime() - t; t = SystemClock.elapsedRealtime()
        File(out, "scan.txt").outputStream().use { TextWriter.write(export, it) }
        val txtMs = SystemClock.elapsedRealtime() - t
        report.append("pdf_total_ms\t$pdfMs\nepub_ms\t$epubMs\ntxt_ms\t$txtMs\npeak_pss_mb\t$peak\n")
        File(out, "report.tsv").writeText(report.toString())
        return "done: ${photos.size} pages, PDF ${pdfMs} ms, peak ${peak} MB"
    }

    private companion object { const val TAG = "CameraBench" }
}

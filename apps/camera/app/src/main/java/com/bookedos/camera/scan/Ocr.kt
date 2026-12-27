// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.content.Context
import com.bookedos.camera.core.Box
import com.bookedos.camera.core.Gray
import com.bookedos.camera.core.OcrBlock
import com.bookedos.camera.core.OcrLine
import com.bookedos.camera.core.OcrPage
import com.bookedos.camera.core.OcrPara
import com.bookedos.camera.core.OcrWord
import com.googlecode.leptonica.android.ReadFile
import com.googlecode.tesseract.android.TessBaseAPI
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_BLOCK
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_PARA
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
import com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_WORD
import com.googlecode.tesseract.android.TessPdfRenderer
import java.io.File

/**
 * Tesseract 5 on the device (agreed plan 2026-11-29, section 4): English fast LSTM model, automatic page segmentation,
 * the page given as the 8-bit Gray plane at its real resolution. One instance is used from one thread at a time; it
 * keeps the model loaded between pages (about 4 MB). [close] frees the native side.
 */
class Ocr(context: Context) : AutoCloseable {
    private val dataDir: File = File(context.noBackupFilesDir, "ocr")
    private val api = TessBaseAPI()

    init {
        val tess = File(dataDir, "tessdata").apply { mkdirs() }
        for (name in listOf("eng.traineddata", "pdf.ttf")) {
            val f = File(tess, name)
            val len = context.assets.openFd("tessdata/$name").use { it.length }
            if (!f.exists() || f.length() != len) {
                val tmp = File(tess, "$name.part")
                context.assets.open("tessdata/$name").use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                check(tmp.renameTo(f)) { "could not place $name" }
            }
        }
        check(api.init(dataDir.path, "eng", TessBaseAPI.OEM_LSTM_ONLY)) { "Tesseract did not start" }
        api.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
    }

    /** What is written on [page] (a corrected Gray page at [ppi]). */
    fun read(page: Gray, ppi: Int): OcrPage {
        // the resolution first: Tesseract reads it when the image is set, and without it guesses 70 ppi and lays the page
        // out wrongly (a two-column page came back split mid-sentence)
        api.setVariable("user_defined_dpi", ppi.toString())
        api.setImage(page.px, page.w, page.h, 1, page.w)
        api.getUTF8Text()   // runs recognition; the iterator below reads its result
        return collect(page.w, page.h)
    }

    /**
     * A searchable PDF of [pages] at [out]: each page's own picture file (PNG or JPEG of the look being exported) with
     * Tesseract's invisible Unicode text over it, recognised from the Gray plane; the OCR result of each page is handed
     * to [onPage] so EPUB and text can be written from the same pass.
     */
    fun pdf(out: File, title: String, pages: List<Pair<Gray, File>>, ppi: Int, blank: (Int) -> Boolean = { false }, onPage: (Int, OcrPage) -> Unit) =
        pdf(out, title, pages.size, ppi, { pages[it] }, blank, onPage)

    /** As above, each page made only when it is added ([page] returns its Gray plane and picture), so a long scan never
     *  holds more than one page plane at a time. */
    fun pdf(out: File, title: String, count: Int, ppi: Int, page: (Int) -> Pair<Gray, File>, blank: (Int) -> Boolean, onPage: (Int, OcrPage) -> Unit) {
        val base = out.path.removeSuffix(".pdf")
        val renderer = TessPdfRenderer(api, base)
        try {
            check(api.beginDocument(renderer, title)) { "PDF could not be started" }
            for (i in 0 until count) { val (gray, picture) = page(i)
                // a blank page is still added with its picture, but Tesseract is given plain white to read (it reads paper
                // grain as words and spends seconds on it)
                val src = if (blank(i)) ByteArray(gray.px.size) { 255.toByte() } else gray.px
                val pix = ReadFile.readBytes8(src, gray.w, gray.h) ?: error("page ${i + 1} could not be handed to Tesseract")
                try {
                    api.setVariable("user_defined_dpi", ppi.toString())
                    check(api.addPageToDocument(pix, picture.path, renderer)) { "page ${i + 1} could not be added" }
                    onPage(i, collect(gray.w, gray.h))
                } finally { pix.recycle() }
            }
            check(api.endDocument(renderer)) { "PDF could not be finished" }
        } finally { renderer.recycle() }
    }

    private fun collect(w: Int, h: Int): OcrPage {
        val it = api.resultIterator ?: return OcrPage(w, h, emptyList())
        val blocks = ArrayList<OcrBlock>(); var paras = ArrayList<OcrPara>(); var lines = ArrayList<OcrLine>(); var words = ArrayList<OcrWord>()
        try {
            it.begin()
            do {
                if (it.isAtBeginningOf(RIL_BLOCK) && (words.isNotEmpty() || lines.isNotEmpty() || paras.isNotEmpty())) {
                    if (words.isNotEmpty()) { lines.add(OcrLine(words)); words = ArrayList() }
                    if (lines.isNotEmpty()) { paras.add(OcrPara(lines)); lines = ArrayList() }
                    if (paras.isNotEmpty()) { blocks.add(OcrBlock(paras)); paras = ArrayList() }
                } else if (it.isAtBeginningOf(RIL_PARA) && (words.isNotEmpty() || lines.isNotEmpty())) {
                    if (words.isNotEmpty()) { lines.add(OcrLine(words)); words = ArrayList() }
                    if (lines.isNotEmpty()) { paras.add(OcrPara(lines)); lines = ArrayList() }
                } else if (it.isAtBeginningOf(RIL_TEXTLINE) && words.isNotEmpty()) {
                    lines.add(OcrLine(words)); words = ArrayList()
                }
                val text = it.getUTF8Text(RIL_WORD)?.trim().orEmpty()
                val b = it.getBoundingBox(RIL_WORD)   // left, top, right, bottom
                // a "letter" a few pixels high (the page is 300 to the inch) is a speck of paper
                val speck = b[3] - b[1] < 9 && text.any { c -> c.isLetterOrDigit() }
                if (text.isNotEmpty() && !speck) {
                    words.add(OcrWord(text, Box(b[0], b[1], b[2] - b[0], b[3] - b[1]), it.confidence(RIL_WORD).toDouble()))
                }
            } while (it.next(RIL_WORD))
        } finally { it.delete() }
        if (words.isNotEmpty()) lines.add(OcrLine(words))
        if (lines.isNotEmpty()) paras.add(OcrPara(lines))
        if (paras.isNotEmpty()) blocks.add(OcrBlock(paras))
        return OcrPage(w, h, blocks)
    }

    override fun close() { api.recycle() }
}

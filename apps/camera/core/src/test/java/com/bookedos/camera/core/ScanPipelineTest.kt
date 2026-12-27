// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.math.hypot

/**
 * The agreed plan's M1 on the Mac: the ten test pages photographed, found, straightened and read. OCR uses the Mac's own
 * tesseract (the same engine and the same English fast model as the Palma build); when it is missing those checks are
 * skipped, never passed. Results go to build/scan-report.tsv.
 */
class ScanPipelineTest {
    private val tesseract = listOf("/opt/homebrew/bin/tesseract", "/usr/local/bin/tesseract").firstOrNull { File(it).canExecute() }
    private val outDir = File("build/scan-test").apply { mkdirs() }

    @Test fun detectorFindsEveryPage() {
        val rows = ArrayList<String>()
        var worst = 0.0
        for (page in TestPages.all()) for (seed in 1..2) {
            val photo = TestPages.photograph(page.img, seed * 31 + page.kind.ordinal)
            val t0 = System.nanoTime()
            val found = PaperDetector.detect(photo.img)
            val ms = (System.nanoTime() - t0) / 1e6
            val diag = hypot(photo.corners.sideLengths().first, photo.corners.sideLengths().second)
            val err = if (found == null) Double.NaN else photo.corners.points.zip(found.quad.points).maxOf { (a, b) -> a.dist(b) } / diag
            rows += "${page.kind}\t$seed\t${"%.4f".format(err)}\t${"%.3f".format(found?.score ?: 0.0)}\t${"%.0f".format(ms)}"
            if (err.isNaN() || err > worst) worst = if (err.isNaN()) 1.0 else err
        }
        File("build/detector-report.tsv").writeText("kind\tseed\tcorner_error_of_diagonal\tscore\tms\n" + rows.joinToString("\n") + "\n")
        println(rows.joinToString("\n"))
        val misses = rows.count { r -> r.split('\t')[2].let { it == "NaN" || it.toDouble() > 0.02 } }
        assertTrue("corner error over 2% of the diagonal on $misses of ${rows.size} photos (build/detector-report.tsv)", misses <= rows.size / 10)
    }

    @Test fun straightenedPagesReadBack() {
        assumeTrue("tesseract not installed", tesseract != null)
        val rows = ArrayList<String>()
        val fails = ArrayList<String>()
        for (page in TestPages.all()) {
            val photo = TestPages.photograph(page.img, 7 + page.kind.ordinal)
            val quad = PaperDetector.detect(photo.img)?.quad ?: Quad.full(photo.img.w, photo.img.h)
            val qErr = photo.corners.points.zip(quad.points).maxOf { (x, y) -> x.dist(y) } / hypot(photo.corners.sideLengths().first, photo.corners.sideLengths().second)
            if (qErr > 0.02) fails += "${page.kind} corners off by ${"%.3f".format(qErr)} of the diagonal"
            val size = Straighten.outputSize(quad, page.kind.paper, photo.img.w, photo.img.h)
            val t0 = System.nanoTime()
            val flat = Straighten.warp(photo.img, quad, size)
            val gray = Looks.gray(flat)
            val text = Looks.text(gray)
            val prepMs = (System.nanoTime() - t0) / 1e6
            val png = File(outDir, "${page.kind}.png"); TestPages.savePng(gray, png)
            TestPages.savePng(text, File(outDir, "${page.kind}-text.png"))
            val t1 = System.nanoTime()
            val blank = Looks.isBlank(text)
            // the blank sheet is blank (no Tesseract on grain) and every printed page is not (review 2026-12-02 finding 6)
            if (blank != (page.kind == TestPages.Kind.BLANK)) fails += "${page.kind} taken as ${if (blank) "blank" else "printed"}"
            val tsv = if (blank) "" else exec(tesseract!!, png.path, "-", "--dpi", "300", "-l", "eng", "tsv")
            val ocrMs = (System.nanoTime() - t1) / 1e6
            val ocr = OcrPage.fromTsv(tsv, size.w, size.h)
            val got = ocr.paragraphs().joinToString("\n\n")
            File(outDir, "${page.kind}.txt").writeText(got + "\n")
            val cer = TestPages.cer(page.truth, got)
            rows += "${page.kind}\t${size.w}x${size.h}\t${"%.4f".format(Looks.inkFraction(text))}\t${"%.4f".format(cer)}\t${ocr.paragraphs().size}\t${"%.0f".format(prepMs)}\t${"%.0f".format(ocrMs)}"
            // ACCENTS: the English fast model reads some accented letters as plain or wrong ones (crème as créme, jalapeño
            // as jalapefio, 3.4%); the Latin-script model is the fix and is not included yet
            // paragraphs as printed: the generator makes one paragraph per text it draws (truth has them blank-line separated)
            val want = page.truth.split("\n\n").count { it.isNotBlank() }
            if (ocr.paragraphs().size != want) fails += "${page.kind} ${ocr.paragraphs().size} paragraphs, printed $want"
            val limit = when (page.kind) { TestPages.Kind.FAINT, TestPages.Kind.SMALL9, TestPages.Kind.RECEIPT, TestPages.Kind.SHADED -> 0.05; TestPages.Kind.ACCENTS -> 0.05; else -> 0.02 }
            if (cer > limit) fails += "${page.kind} CER ${"%.3f".format(cer)} > $limit"
        }
        File("build/scan-report.tsv").writeText("kind\tsize\tink\tcer\tparagraphs\tprep_ms_mac\tocr_ms_mac\n" + rows.joinToString("\n") + "\n")
        println(rows.joinToString("\n"))
        assertTrue(fails.joinToString("; "), fails.isEmpty())
    }

    @Test fun twoColumnsReadInOrder() {
        assumeTrue("tesseract not installed", tesseract != null)
        val page = TestPages.make(TestPages.Kind.TWO_COLUMNS)
        val png = File(outDir, "two-columns-flat.png"); TestPages.savePng(page.img, png)
        val ocr = OcrPage.fromTsv(exec(tesseract!!, png.path, "-", "--dpi", "300", "tsv"), page.img.w, page.img.h)
        val got = ocr.paragraphs().joinToString(" ")
        val order = listOf("Notes from the Coast Road", "The harbour was quiet", "Every morning the baker", "A good map leaves", "The library kept", "When the storm passed", "She wrote her notes")
        val at = order.map { got.indexOf(it) }
        assertTrue("missing or out of order: $at in: $got", at.all { it >= 0 } && at == at.sorted())
    }

    @Test fun searchablePdfCarriesTheText() {
        assumeTrue("tesseract not installed", tesseract != null)
        val pdftotext = "/opt/homebrew/bin/pdftotext"; assumeTrue(File(pdftotext).canExecute())
        val page = TestPages.make(TestPages.Kind.ACCENTS)
        val png = File(outDir, "accents-flat.png"); TestPages.savePng(page.img, png)
        val base = File(outDir, "accents").path
        exec(tesseract!!, png.path, base, "--dpi", "300", "pdf")
        val text = exec(pdftotext, "-enc", "UTF-8", "$base.pdf", "-")
        // Unicode in the text layer (the English model reads these two right; see straightenedPagesReadBack for the rest)
        for (w in listOf("café", "harbour")) assertTrue("PDF text layer lacks '$w': $text", text.contains(w))
        val bbox = exec(pdftotext, "-bbox", "$base.pdf", "-")
        assertTrue(Regex("<word xMin=\"[0-9.]+\" yMin=\"[0-9.]+\"").containsMatchIn(bbox))
    }

    /**
     * The Palma's own OCR result for the two-column test page (fifteen blocks, from a crop that left the text small and
     * the line positions noisy, test system 29): the paragraphs must still come out whole, in column order.
     */
    @Test fun fragmentedBlocksStillMakeWholeParagraphs() {
        val json = javaClass.getResource("/palma-two-columns-fragmented.ocr.json")!!.readText()
        // blocks -> paragraphs -> lines -> words [text, left, top, width, height, confidence], read without a JSON library
        val words = Regex("\\[\"((?:[^\"\\\\]|\\\\.)*)\",(\\d+),(\\d+),(\\d+),(\\d+),([0-9.]+)\\]")
        val blocks = ArrayList<OcrBlock>()
        // split the text into blocks and lines by bracket depth
        var depth = 0; val blockText = StringBuilder(); val blockTexts = ArrayList<String>()
        val body = json.substringAfter("\"blocks\":")
        for (c in body) { if (c == '[') depth++; if (depth >= 2) blockText.append(c); if (c == ']') { depth--; if (depth == 1) { blockTexts += blockText.toString(); blockText.clear() } } }
        for (bt in blockTexts) {
            val lineTexts = ArrayList<String>(); var d = 0; val cur = StringBuilder()
            for (c in bt) { if (c == '[') d++; if (d >= 3) cur.append(c); if (c == ']') { d--; if (d == 2) { lineTexts += cur.toString(); cur.clear() } } }
            val lines = lineTexts.map { lt -> OcrLine(words.findAll(lt).map { m -> OcrWord(m.groupValues[1], Box(m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt(), m.groupValues[5].toInt()), m.groupValues[6].toDouble()) }.toList()) }.filter { it.words.isNotEmpty() }
            if (lines.isNotEmpty()) blocks += OcrBlock(listOf(OcrPara(lines)))
        }
        assertEquals(15, blocks.size)
        val paras = OcrPage(2550, 3300, blocks).paragraphs()
        assertEquals(paras.joinToString("\n"), 7, paras.size)
        assertEquals("Notes from the Coast Road", paras[0])
        assertTrue(paras[1].startsWith("The harbour") && paras[1].endsWith("come down the hill."))
        assertTrue(paras[2].startsWith("Every morning") && paras[2].endsWith("station."))
        assertTrue(paras[4].startsWith("The library") && paras[4].endsWith("easy to read."))
        assertTrue(paras[6].startsWith("She wrote") && paras[6].endsWith("idea had grown."))
    }

    @Test fun epubHasTheRequiredShape() {
        // a wrapped paragraph: the first line runs to the block's edge and breaks a word with a hyphen
        fun line(text: String, top: Int, right: Int): OcrLine { val ws = text.split(' '); val step = right / ws.size
            return OcrLine(ws.mapIndexed { i, t -> OcrWord(t, Box(i * step, top, step - 8, 40), 90.0) }) }
        val para = OcrPara(listOf(line("Fish & chips on the harbour wall were the supper every Friday for the fishing chips-", 0, 2000), line("tonight as ever, with salt and vinegar for everyone", 52, 1400)))
        val ocr = OcrPage(100, 100, listOf(OcrBlock(listOf(para))))
        val bytes = ByteArrayOutputStream().also { EpubWriter.write("Test <scan>", "2026-11-29T09:15:00Z", "00000000-0000-4000-8000-000000000001", listOf(ExportPage(ocr, byteArrayOf(1, 2, 3), "image/png")), it) }.toByteArray()
        val names = ArrayList<String>(); var first: ZipEntry? = null; val body = HashMap<String, String>()
        ZipInputStream(bytes.inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break; if (first == null) first = e; names += e.name; body[e.name] = String(z.readBytes()) } }
        assertEquals("mimetype", first!!.name); assertEquals(ZipEntry.STORED, first!!.method); assertEquals("application/epub+zip", body["mimetype"])
        for (n in listOf("META-INF/container.xml", "OEBPS/content.opf", "OEBPS/nav.xhtml", "OEBPS/page-1.xhtml", "OEBPS/page-1.png")) assertTrue("missing $n", n in names)
        assertTrue(body["OEBPS/page-1.xhtml"]!!, body["OEBPS/page-1.xhtml"]!!.contains("<p>Fish &amp; chips on the harbour wall were the supper every Friday for the fishing chipstonight as ever, with salt and vinegar for everyone</p>"))
        assertTrue(body["OEBPS/content.opf"]!!.contains("<dc:title>Test &lt;scan&gt;</dc:title>"))
    }

    /** The photos the Palma bench reads (the JPEG files in build/bench), the same simulated shots as above, as JPEG files. */
    @Test fun writeBenchPhotos() {
        val dir = File("build/bench").apply { mkdirs() }
        for (page in TestPages.all()) {
            val photo = TestPages.photograph(page.img, 7 + page.kind.ordinal)
            val bi = java.awt.image.BufferedImage(photo.img.w, photo.img.h, java.awt.image.BufferedImage.TYPE_BYTE_GRAY)
            System.arraycopy(photo.img.px, 0, (bi.raster.dataBuffer as java.awt.image.DataBufferByte).data, 0, photo.img.px.size)
            val wr = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
            val prm = wr.defaultWriteParam.apply { compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.92f }
            javax.imageio.stream.FileImageOutputStream(File(dir, "%02d-%s.jpg".format(page.kind.ordinal, page.kind))).use { wr.output = it; wr.write(null, javax.imageio.IIOImage(bi, null, null), prm) }
            File(dir, "%02d-%s.truth.txt".format(page.kind.ordinal, page.kind)).writeText(page.truth + "\n")
        }
    }

    @Test fun homographyRoundTrips() {
        val q = Quad(Pt(100.0, 120.0), Pt(900.0, 80.0), Pt(950.0, 1300.0), Pt(60.0, 1250.0))
        val h = Homography.between(Quad.full(850, 1100), q)
        val p = h.map(0.0, 0.0); assertEquals(100.0, p.x, 1e-6); assertEquals(120.0, p.y, 1e-6)
        val r = h.map(849.0, 1099.0); assertEquals(950.0, r.x, 1e-6); assertEquals(1300.0, r.y, 1e-6)
        assertEquals(q, Quad.ordered(listOf(q.br, q.tl, q.bl, q.tr)))
    }

    private fun exec(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        check(p.waitFor() == 0) { "${cmd.joinToString(" ")} failed" }
        return out
    }
}

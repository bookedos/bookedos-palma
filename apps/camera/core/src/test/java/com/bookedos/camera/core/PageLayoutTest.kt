// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/** The page's look rebuilt: sizes, weight, alignment, indents and pictures, from a page drawn here with its true word boxes. */
class PageLayoutTest {
    private class Sheet(val w: Int = 2550, val h: Int = 3300) {
        val bi = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val g = bi.createGraphics().apply { setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON); color = Color.WHITE; fillRect(0, 0, w, h) }
        val blocks = ArrayList<OcrBlock>()
        fun font(pt: Int, bold: Boolean = false) = Font("Serif", if (bold) Font.BOLD else Font.PLAIN, pt * 300 / 72)
        /** One line at baseline [y]; words in *stars* are bold. */
        fun line(s: String, f: Font, x: Int, y: Int): OcrLine {
            g.color = Color.BLACK; var at = x; val out = ArrayList<OcrWord>()
            for (raw in s.split(' ')) {
                val bold = raw.startsWith("*"); val t = raw.trim('*'); g.font = if (bold) f.deriveFont(Font.BOLD) else f
                val b = g.font.createGlyphVector(g.fontRenderContext, t).getPixelBounds(g.fontRenderContext, at.toFloat(), y.toFloat())
                g.drawString(t, at, y); out += OcrWord(t, Box(b.x, b.y, b.width, b.height), 95.0)
                at += g.fontMetrics.stringWidth("$t ")
            }
            return OcrLine(out)
        }
        fun width(s: String, f: Font): Int { g.font = f; return g.fontMetrics.stringWidth(s) }
        fun block(vararg l: OcrLine) { blocks += OcrBlock(listOf(OcrPara(l.toList()))) }
        fun page() = OcrPage(w, h, blocks)
        fun gray() = Gray(w, h, (bi.raster.dataBuffer as java.awt.image.DataBufferByte).data.copyOf())
        fun layout() = PageLayout.of(page(), gray())
    }

    private val body = listOf(
        "The harbour was quiet in the early hours, and the boats rocked gently",
        "against their ropes while the gulls waited on the wall for the first of",
        "the fishing crews to come down the hill with their lamps and their nets",
        "and the *day's* *first* *orders* folded in their coats, as they always had.")

    @Test fun headingBodyAndPicture() {
        val s = Sheet(); val head = s.font(20, true); val f = s.font(12)
        val t = "Notes from the Coast Road"
        s.block(s.line(t, head, (s.w - s.width(t, head)) / 2, 400))
        s.block(*body.mapIndexed { i, l -> s.line(l, f, 300, 620 + i * 70) }.toTypedArray())
        for (y in 0 until 12) for (x in 0 until 12) if ((x * 7 + y * 5 + x * y) % 3 != 0) s.g.fillRect(900 + x * 50, 1050 + y * 50, 50, 50)   // a code
        s.block(*body.mapIndexed { i, l -> s.line(l, f, 300, 1900 + i * 70) }.toTypedArray())
        val items = s.layout().items
        assertEquals(4, items.size)
        val h = items[0] as PageLayout.Text; val p = items[1] as PageLayout.Text; val pic = items[2] as PageLayout.Picture
        assertEquals(PageLayout.Align.CENTER, h.align); assertTrue("size ${h.size}", h.size in 1.5..1.85); assertTrue(h.spans.all { it.bold })
        assertEquals(1.0, p.size, 0.0); assertEquals(PageLayout.Align.LEFT, p.align); assertEquals(0.0, p.indent, 0.0)
        assertEquals("day's first orders", p.spans.single { it.bold }.text)
        assertTrue("${pic.box}", pic.box.l in 850..900 && pic.box.w in 600..720 && pic.box.t in 1000..1050)
        assertTrue(items[3] is PageLayout.Text)
    }

    @Test fun indentsRightAlignedAndTable() {
        val s = Sheet(); val f = s.font(12)
        s.block(*body.mapIndexed { i, l -> s.line(l, f, if (i == 0) 420 else 300, 400 + i * 70) }.toTypedArray())
        val r = "Mill Street, 4 May"
        s.block(s.line(r, f, 300 + s.g.fontMetrics.let { body.mapIndexed { i, l -> s.width(l.replace("*", ""), f) + if (i == 0) 120 else 0 }.max() } - s.width(r, f), 900))
        s.block(*listOf("Bread" to "3.50", "Milk" to "2.25", "Apples" to "4.10").mapIndexed { i, (a, b) ->
            OcrLine(s.line(a, f, 300, 1100 + i * 70).words + s.line(b, f, 1300, 1100 + i * 70).words) }.toTypedArray())
        val items = s.layout().items
        val p = items[0] as PageLayout.Text
        assertTrue("first ${p.first}", p.first in 2.0..2.8); assertEquals(0.0, p.indent, 0.0)
        assertEquals(PageLayout.Align.RIGHT, (items[1] as PageLayout.Text).align)
        assertEquals("Bread 3.50 Milk 2.25 Apples 4.10", (items[2] as PageLayout.Picture).alt); assertEquals(3, items.size)
    }

    @Test fun cornerShadowIsNoPicture() {
        val s = Sheet(); val f = s.font(12)
        s.g.color = Color(70, 70, 70); s.g.fillPolygon(intArrayOf(1700, 2550, 2550), intArrayOf(0, 0, 700), 3)
        s.block(*body.mapIndexed { i, l -> s.line(l, f, 300, 1200 + i * 70) }.toTypedArray())
        assertTrue(s.layout().items.all { it is PageLayout.Text })
    }

    /** Every test page's plain prose stays plain: no picture, one size, nothing bold. */
    @Test fun plainTextKeepsItsWords() {
        val s = Sheet(); val f = s.font(11)
        s.block(*(body + body.map { it.replace("*", "") }).mapIndexed { i, l -> s.line(l.replace("*", ""), f, 300, 400 + i * 60) }.toTypedArray())
        val items = s.layout().items.map { it as PageLayout.Text }
        assertTrue(items.all { it.size == 1.0 && it.spans.none { sp -> sp.bold } })
        assertEquals(s.page().paragraphs().joinToString(" "), items.joinToString(" ") { it.text })
    }

    /** A real page, when one is given: -Dpage=<jpg> with its OCR in -Docr=<json>; prints what was rebuilt. */
    @Test fun realPage() {
        val jpg = System.getenv("PAGE_JPG") ?: return; val tsv = System.getenv("PAGE_TSV") ?: return
        val bi = javax.imageio.ImageIO.read(java.io.File(jpg)); val g = Gray(bi.width, bi.height)
        for (y in 0 until g.h) for (x in 0 until g.w) g[x, y] = bi.raster.getSample(x, y, 0)
        val t0 = System.nanoTime(); val l = PageLayout.of(OcrPage.fromTsv(java.io.File(tsv).readText(), g.w, g.h), g)
        println("layout ${(System.nanoTime() - t0) / 1_000_000} ms")
        for (i in l.items) println(when (i) { is PageLayout.Picture -> "PICTURE ${i.box} [${i.alt.take(60)}]"
            is PageLayout.Text -> "x${i.size} ${i.align} in ${i.indent}/${i.first} gap ${i.gap}: " + i.spans.joinToString("") { if (it.bold) "**${it.text}** " else it.text + " " } })
        System.getenv("PAGE_EPUB")?.let { out ->
            val pics = l.items.filterIsInstance<PageLayout.Picture>().map { p ->
                val o = java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(bi.getSubimage(p.box.l, p.box.t, minOf(p.box.w, bi.width - p.box.l), minOf(p.box.h, bi.height - p.box.t)), "jpg", o); o.toByteArray() }
            java.io.File(out).outputStream().use { EpubWriter.write("Layout test", "2026-12-26T12:00:00Z", "00000000-0000-4000-8000-000000000036", listOf(ExportPage(OcrPage.fromTsv(java.io.File(tsv).readText(), g.w, g.h), java.io.File(jpg).readBytes(), "image/jpeg", l, pics)), it) }
        }
    }

    /** The EPUB carries the layout: a heading, a centred bold line, an indent, the picture in its place, all of it well formed. */
    @Test fun epubKeepsTheLook() {
        fun t(s: String, size: Double = 1.0, bold: Boolean = false, align: PageLayout.Align = PageLayout.Align.LEFT, first: Double = 0.0) = PageLayout.Text(listOf(PageLayout.Span(s, bold)), size, align, 0.0, first, 0.0)
        val look = PageLayout(listOf(t("Big & <bold>", 1.7, true, PageLayout.Align.CENTER), PageLayout.Picture(Box(100, 300, 500, 200), "a \"map\""), t("Body text.", first = 1.5), t("Note", bold = true)))
        val o = java.io.ByteArrayOutputStream()
        EpubWriter.write("T", "2026-12-26T12:00:00Z", "00000000-0000-4000-8000-000000000001", listOf(ExportPage(OcrPage(1000, 1400, emptyList()), byteArrayOf(1), "image/jpeg", look, listOf(byteArrayOf(7, 8)))), o)
        val files = HashMap<String, ByteArray>()
        java.util.zip.ZipInputStream(o.toByteArray().inputStream()).use { z -> while (true) { val e = z.nextEntry ?: break; files[e.name] = z.readBytes() } }
        val page = String(files["OEBPS/page-1.xhtml"]!!)
        for (f in files.keys.filter { it.endsWith("html") || it.endsWith("opf") }) javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }.newDocumentBuilder().parse(files[f]!!.inputStream())
        val order = listOf("<h3 style=\"font-size: 1.70em; text-align: center; font-weight: bold\">Big &amp; &lt;bold&gt;</h3>", "<img src=\"page-1-1.jpg\"", "width: 50%", "<p style=\"text-indent: 1.50em\">Body text.</p>", "<p><b>Note</b></p>").map { page.indexOf(it) }
        assertTrue("$order in $page", order.all { it >= 0 } && order == order.sorted())
        assertTrue(files["OEBPS/page-1-1.jpg"]!!.contentEquals(byteArrayOf(7, 8)))
        assertTrue(String(files.entries.first { it.key.endsWith("opf") }.value).contains("page-1-1.jpg"))
    }
}

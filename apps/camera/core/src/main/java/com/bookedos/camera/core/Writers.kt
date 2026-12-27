// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One page of an export: what OCR read, and the corrected page picture (PNG or JPEG bytes) shown after the text. */
class ExportPage(val ocr: OcrPage, val image: ByteArray, val imageMime: String, val layout: PageLayout? = null, val pictures: List<ByteArray> = emptyList())

/** Plain UTF-8 text: paragraphs separated by a blank line, a form feed between pages (agreed plan section 4). */
object TextWriter {
    fun write(pages: List<ExportPage>, out: OutputStream) {
        val s = pages.joinToString("\n\u000C\n") { it.ocr.paragraphs().joinToString("\n\n") }
        out.write((s + "\n").toByteArray(Charsets.UTF_8))
    }
}

/**
 * A reflowable EPUB 3: one chapter per page, its paragraphs in reading order in the sizes, weight and alignment they had on
 * the paper with its pictures where they stood (PageLayout; plain paragraphs without one), then that page's picture, so a diagram on
 * a well-read page is never lost (review finding 7). No fonts are embedded: the reader's own are used.
 */
object EpubWriter {
    fun write(title: String, dateIso: String, id: String, pages: List<ExportPage>, out: OutputStream) {
        val zip = ZipOutputStream(out)
        // the mimetype entry first and stored, as EPUB's container rules require
        val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        zip.putNextEntry(ZipEntry("mimetype").apply { method = ZipEntry.STORED; size = mime.size.toLong(); compressedSize = mime.size.toLong(); crc = CRC32().apply { update(mime) }.value })
        zip.write(mime); zip.closeEntry()
        fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
        put("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>
""")
        val manifest = StringBuilder(); val spine = StringBuilder(); val nav = StringBuilder()
        pages.forEachIndexed { i, p ->
            val n = i + 1
            val ext = if (p.imageMime == "image/png") "png" else "jpg"
            val img = "page-$n.$ext"
            zip.putNextEntry(ZipEntry("OEBPS/$img")); zip.write(p.image); zip.closeEntry()
            var k = 0
            val paras = p.layout?.items?.joinToString("\n") { item ->
                when (item) {
                    is PageLayout.Text -> "    ${para(item)}"
                    is PageLayout.Picture -> {
                        val file = "page-$n-${++k}.jpg"
                        zip.putNextEntry(ZipEntry("OEBPS/$file")); zip.write(p.pictures[k - 1]); zip.closeEntry()
                        manifest.append("    <item id=\"i$n-$k\" href=\"$file\" media-type=\"image/jpeg\"/>\n")
                        val wide = (item.box.w * 100 / p.ocr.width.coerceAtLeast(1)).coerceIn(10, 100)
                        "    <div class=\"pic\"><img src=\"$file\" alt=\"${esc(item.alt)}\" style=\"width: $wide%\"/></div>"
                    }
                }
            } ?: p.ocr.paragraphs().joinToString("\n") { "    <p>${esc(it)}</p>" }
            put("OEBPS/page-$n.xhtml", """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="en" xml:lang="en">
  <head><title>Page $n</title><link rel="stylesheet" type="text/css" href="style.css"/></head>
  <body>
    <section epub:type="chapter" id="page-$n">
    <h2>Page $n</h2>
$paras
    <figure><img src="$img" alt="Page $n as scanned"/></figure>
    </section>
  </body>
</html>
""")
            manifest.append("    <item id=\"p$n\" href=\"page-$n.xhtml\" media-type=\"application/xhtml+xml\"/>\n")
            manifest.append("    <item id=\"i$n\" href=\"$img\" media-type=\"${p.imageMime}\"/>\n")
            spine.append("    <itemref idref=\"p$n\"/>\n")
            nav.append("      <li><a href=\"page-$n.xhtml\">Page $n</a></li>\n")
        }
        put("OEBPS/style.css", "p { margin: 0 0 0.6em 0; } .pic { margin: 0.8em 0; text-align: center; } figure { margin: 1em 0; } img { max-width: 100%; } h2 { font-size: 1em; }\n")
        put("OEBPS/nav.xhtml", """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="en" xml:lang="en">
  <head><title>${esc(title)}</title></head>
  <body>
    <nav epub:type="toc" id="toc"><h1>${esc(title)}</h1>
    <ol>
$nav    </ol></nav>
  </body>
</html>
""")
        put("OEBPS/content.opf", """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid" xml:lang="en">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="uid">urn:uuid:${esc(id)}</dc:identifier>
    <dc:title>${esc(title)}</dc:title>
    <dc:language>en</dc:language>
    <dc:date>${esc(dateIso.substring(0, 10))}</dc:date>
    <meta property="dcterms:modified">${esc(dateIso)}</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="css" href="style.css" media-type="text/css"/>
$manifest  </manifest>
  <spine>
$spine  </spine>
</package>
""")
        zip.finish()
    }

    /** A paragraph as it stood on the page; one plain line set well larger than the page's type is a heading. */
    private fun para(t: PageLayout.Text): String {
        fun n(v: Double) = java.lang.String.format(java.util.Locale.US, "%.2f", v)
        val css = ArrayList<String>()
        if (t.size != 1.0) css += "font-size: ${n(t.size)}em"
        if (t.align != PageLayout.Align.LEFT) css += "text-align: ${t.align.name.lowercase()}"
        if (t.indent > 0) css += "margin-left: ${n(t.indent)}em"
        if (t.first != 0.0) css += "text-indent: ${n(t.first)}em"
        if (t.gap > 0) css += "margin-top: ${n(t.gap)}em"
        val head = t.size >= 1.3 && t.text.length < 90
        val tag = if (!head) "p" else if (t.size >= 1.6) "h3" else "h4"
        if (head) css += "font-weight: " + if (t.spans.any { it.bold }) "bold" else "normal"
        val words = t.spans.joinToString(" ") { if (it.bold && !head) "<b>${esc(it.text)}</b>" else esc(it.text) }
        return "<$tag" + (if (css.isEmpty()) "" else " style=\"${css.joinToString("; ")}\"") + ">$words</$tag>"
    }

    fun esc(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) when (c) {
            '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;"); '"' -> sb.append("&quot;")
            else -> if (c.code < 0x20 && c != '\t' && c != '\n') Unit else sb.append(c)   // control characters are not allowed in XML
        }
        return sb.toString()
    }
}

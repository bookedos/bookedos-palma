// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The scan test set (agreed plan section 5): ten pages drawn at 300 ppi with known text, and a photo simulator that
 * puts a page into a 16 MP picture the way the Palma would take it (perspective, a dark table, light falling off to one
 * side, a little blur and sensor noise). Every text here was written for these tests.
 */
object TestPages {
    enum class Kind(val paper: Paper) {
        PROSE12(Paper.LETTER), PROSE10(Paper.LETTER), TWO_COLUMNS(Paper.LETTER), RECEIPT(Paper.RECEIPT), ACCENTS(Paper.LETTER),
        FAINT(Paper.LETTER), BLANK(Paper.LETTER), SHADED(Paper.LETTER), SMALL9(Paper.LETTER), A4_LIST(Paper.A4)
    }

    class Page(val kind: Kind, val img: Gray, val truth: String)

    private val PROSE = listOf(
        "The harbour was quiet in the early hours, and the boats rocked gently against their ropes while the gulls waited on the wall for the first of the fishing crews to come down the hill.",
        "Every morning the baker opened the shutters at six, swept the step, and set out a tray of warm rolls for the people who walked past on their way to the station.",
        "A good map leaves things out. It shows the roads you will drive and the rivers you must cross, and it trusts you to see the rest with your own eyes when you arrive.",
        "The library kept its old ledgers in a cabinet by the window, where the afternoon light fell across the spines and made the faded gold lettering easy to read.",
        "When the storm passed, the neighbours came out to clear the branches from the lane, and by evening the only sign of it was a row of neat piles beside the fences.",
        "She wrote her notes in pencil so that she could change her mind, and her notebooks were full of small corrections that told the story of how each idea had grown.",
    )
    private const val ACCENT_TEXT = "Our café on the corner serves crème brûlée and a fine jalapeño soup. The naïve visitor from Zürich ordered a smörgåsbord, then asked the garçon for the façade's history and a piñata for the fiesta."

    fun all(): List<Page> = Kind.values().map { make(it) }

    fun make(kind: Kind): Page {
        val ppi = 300
        val (wIn, hIn) = when (kind.paper) { Paper.RECEIPT -> 3.15 to 8.0; Paper.A4 -> 8.27 to 11.69; else -> 8.5 to 11.0 }
        val w = (wIn * ppi).roundToInt(); val h = (hIn * ppi).roundToInt()
        val bi = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val g = bi.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color.WHITE; g.fillRect(0, 0, w, h)
        val truth = StringBuilder()
        val margin = ppi // one inch
        fun para(text: String, font: Font, x0: Int, x1: Int, yStart: Int, ink: Color = Color.BLACK): Int {
            g.font = font; g.color = ink
            val fm = g.fontMetrics; var y = yStart + fm.ascent
            val words = text.split(' '); var line = StringBuilder()
            val lines = ArrayList<String>()
            for (wd in words) {
                val t = if (line.isEmpty()) wd else "$line $wd"
                if (fm.stringWidth(t) > x1 - x0 && line.isNotEmpty()) { lines += line.toString(); line = StringBuilder(wd) } else { line = StringBuilder(t) }
            }
            if (line.isNotEmpty()) lines += line.toString()
            for (l in lines) { g.drawString(l, x0, y); y += (fm.height * 1.25).roundToInt() }
            if (truth.isNotEmpty()) truth.append("\n\n")
            truth.append(text)
            return y - fm.ascent + fm.height / 2
        }
        val serif12 = Font("Serif", Font.PLAIN, 12 * ppi / 72)
        when (kind) {
            Kind.PROSE12 -> { var y = margin; for (p in PROSE.take(5)) y = para(p, serif12, margin, w - margin, y) }
            Kind.PROSE10 -> { var y = margin; val f = Font("SansSerif", Font.PLAIN, 10 * ppi / 72); for (p in PROSE) y = para(p, f, margin, w - margin, y) }
            Kind.SMALL9 -> { var y = margin; val f = Font("Serif", Font.PLAIN, 9 * ppi / 72); for (p in PROSE + PROSE.take(2)) y = para(p, f, margin, w - margin, y) }
            Kind.ACCENTS -> { var y = margin; y = para(ACCENT_TEXT, serif12, margin, w - margin, y); para(PROSE[0], serif12, margin, w - margin, y) }
            Kind.FAINT -> { var y = margin; val ink = Color(150, 150, 150); for (p in PROSE.take(3)) y = para(p, serif12, margin, w - margin, y, ink) }
            Kind.BLANK -> {}
            Kind.SHADED -> {
                var y = margin; y = para(PROSE[1], serif12, margin, w - margin, y)
                g.color = Color(200, 200, 200); g.fillRect(margin, y + 40, w - 2 * margin, 700)
                g.color = Color(90, 90, 90); g.fillOval(margin + 300, y + 140, 500, 500)
                para(PROSE[2], serif12, margin, w - margin, y + 820)
            }
            Kind.TWO_COLUMNS -> {
                val head = Font("Serif", Font.BOLD, 20 * ppi / 72)
                var y = para("Notes from the Coast Road", head, margin, w - margin, margin)
                val gap = ppi / 3; val mid = w / 2
                val f = Font("Serif", Font.PLAIN, 11 * ppi / 72)
                var yl = y; for (p in PROSE.take(3)) yl = para(p, f, margin, mid - gap / 2, yl)
                var yr = y; for (p in PROSE.drop(3)) yr = para(p, f, mid + gap / 2, w - margin, yr)
            }
            Kind.RECEIPT -> {
                val f = Font("Monospaced", Font.PLAIN, 10 * ppi / 72); val m = ppi / 5
                var y = ppi / 3
                for (l in listOf("HARBOUR GROCERY", "12 Mill Street", "Bread 3.50", "Milk 2.25", "Apples 4.10", "Coffee 9.80", "Total 19.65", "Thank you")) y = para(l, f, m, w - m, y)
            }
            Kind.A4_LIST -> {
                var y = margin; val head = Font("SansSerif", Font.BOLD, 16 * ppi / 72); val f = Font("SansSerif", Font.PLAIN, 12 * ppi / 72)
                y = para("Packing list for the weekend", head, margin, w - margin, y)
                for (l in listOf("Two warm jumpers and a rain coat", "Walking boots and thick socks", "A flask, a torch and spare batteries", "The map of the northern hills")) y = para(l, f, margin, w - margin, y)
            }
        }
        g.dispose()
        val px = (bi.raster.dataBuffer as java.awt.image.DataBufferByte).data
        return Page(kind, Gray(w, h, px.copyOf()), truth.toString())
    }

    class Photo(val img: Gray, val corners: Quad)

    /** [page] photographed into a 3456 x 4608 upright picture (the Palma's 4608 x 3456 held upright). */
    fun photograph(page: Gray, seed: Int, fill: Double = 0.78, pw: Int = 3456, ph: Int = 4608): Photo {
        val rnd = Random(seed)
        val aspect = page.w.toDouble() / page.h
        var hh = ph * fill; var ww = hh * aspect
        if (ww > pw * fill) { ww = pw * fill; hh = ww / aspect }
        val cx = pw / 2.0 + rnd.nextDouble(-0.05, 0.05) * pw; val cy = ph / 2.0 + rnd.nextDouble(-0.05, 0.05) * ph
        fun j() = rnd.nextDouble(-0.07, 0.07) * hh
        val corners = Quad(Pt(cx - ww / 2 + j(), cy - hh / 2 + j()), Pt(cx + ww / 2 + j(), cy - hh / 2 + j()), Pt(cx + ww / 2 + j(), cy + hh / 2 + j()), Pt(cx - ww / 2 + j(), cy + hh / 2 + j()))
        val toPage = Homography.between(corners, Quad.full(page.w, page.h))
        val out = Gray(pw, ph)
        val lightDir = rnd.nextDouble(0.0, 2 * Math.PI)
        val lx = kotlin.math.cos(lightDir); val ly = kotlin.math.sin(lightDir)
        for (y in 0 until ph) for (x in 0 until pw) {
            val p = toPage.map(x.toDouble(), y.toDouble())
            val inside = p.x >= 0 && p.y >= 0 && p.x <= page.w - 1 && p.y <= page.h - 1
            val base = if (inside) page.sample(p.x, p.y) * 0.92 + 8 else 55.0 + 25 * kotlin.math.sin(y / 37.0 + x / 211.0)   // a dark table with grain
            val light = 0.78 + 0.22 * ((((x - pw / 2.0) * lx + (y - ph / 2.0) * ly) / (pw / 2.0)).coerceIn(-1.0, 1.0) + 1) / 2
            out.px[y * pw + x] = Gray.clamp255((base * light + rnd.nextDouble(-6.0, 6.0)).roundToInt()).toByte()
        }
        return Photo(out.boxBlur(1), corners)
    }

    fun savePng(g: Gray, f: File) {
        val bi = BufferedImage(g.w, g.h, BufferedImage.TYPE_BYTE_GRAY)
        System.arraycopy(g.px, 0, (bi.raster.dataBuffer as java.awt.image.DataBufferByte).data, 0, g.px.size)
        ImageIO.write(bi, "png", f)
    }

    /** Character error rate: edit distance over the truth's length, after folding all whitespace to single spaces. */
    fun cer(truth: String, got: String): Double {
        val a = truth.replace(Regex("\\s+"), " ").trim(); val b = got.replace(Regex("\\s+"), " ").trim()
        if (a.isEmpty()) return if (b.isEmpty()) 0.0 else 1.0
        var prev = IntArray(b.length + 1) { it }; var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length].toDouble() / max(1, a.length)
    }
}

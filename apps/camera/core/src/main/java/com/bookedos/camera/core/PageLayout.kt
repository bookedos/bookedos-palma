// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a scanned page looked like, rebuilt from the words' boxes and the page picture (2026-12-26: "it's just extracting
 * the text and not retaining what it looked like at all"): each paragraph with its type size, bold words, alignment and
 * indents, and the page's pictures (a photo, a diagram, a code, a table) cut out where they stood. The Read screen and
 * the EPUB are both made from this; the plain text export and the PDF are not.
 */
class PageLayout(val items: List<Item>) {
    enum class Align { LEFT, CENTER, RIGHT }

    sealed class Item
    class Span(val text: String, val bold: Boolean)
    /** [size]: times the page's body type. [indent], [first] (negative: hanging) and [gap] (extra space above) in ems. */
    class Text(val spans: List<Span>, val size: Double, val align: Align, val indent: Double, val first: Double, val gap: Double) : Item() {
        val text get() = spans.joinToString(" ") { it.text }
    }
    /** A part of the page kept as a picture; [alt] is what was read inside it. */
    class Picture(val box: Box, val alt: String) : Item()

    companion object {
        private const val GOOD_CONF = 55.0
        private const val POOR_CONF = 62.0

        fun of(page: OcrPage, gray: Gray): PageLayout {
            require(page.width == gray.w && page.height == gray.h) { "words and picture are of different pages" }
            val pics = ArrayList(pictures(page, gray))
            fun inside(b: Box, w: OcrWord): Boolean { val cx = w.box.l + w.box.w / 2; val cy = w.box.t + w.box.h / 2; return cx in b.l..(b.l + b.w) && cy in b.t..(b.t + b.h) }
            fun without(p: OcrPage, boxes: List<Box>) = p.copy(blocks = p.blocks.map { b -> OcrBlock(b.paras.map { pa -> OcrPara(pa.lines.map { l -> OcrLine(l.words.filter { w -> boxes.none { inside(it, w) } }) }.filter { it.words.isNotEmpty() }) }.filter { it.lines.isNotEmpty() }) }.filter { it.paras.isNotEmpty() })
            pics += tables(without(page, pics), page.width)
            pics += unread(without(page, pics))
            val rest = without(page, pics)
            val body = median(rest.words.flatMap { w -> em(w)?.let { e -> List(min(20, w.text.length)) { e } }.orEmpty() }) ?: (page.width / 60.0)
            val strokes = HashMap<OcrWord, Double>()
            for (w in rest.words) if (w.text.count { it.isLetterOrDigit() } >= 2) stroke(gray, w.box)?.let { strokes[w] = it / (em(w) ?: body) }
            val usual = median(strokes.values.toList()) ?: 0.0

            val texts = ArrayList<Pair<Text, Box>>()
            val cols = rest.columns()
            val pageL = rest.words.minOfOrNull { it.box.l } ?: 0; val pageR = rest.words.maxOfOrNull { it.box.l + it.box.w } ?: page.width
            for (col in cols) {
                val boxes = col.map { bounds(it.words) }
                // a heading or a caption on its own is placed against the whole text area, a column against itself
                val own = col.size >= 4
                val cl = if (own) boxes.minOf { it.l } else pageL; val cr = if (own) boxes.maxOf { it.l + it.w } else pageR
                var prevBottom = -1
                for (g in rest.groups(col).flatMap { bySize(it, body) }) {
                    val bs = g.map { bounds(it.words) }; val b = bounds(g.flatMap { it.words })
                    val e = median(g.flatMap { l -> l.words.mapNotNull { em(it) } }) ?: body
                    val size = (e / body).let { if (it in 0.88..1.14) 1.0 else ((it * 20).roundToInt() / 20.0).coerceIn(0.75, 2.2) }
                    val width = max(1, cr - cl)
                    val centred = bs.all { (abs((it.l + it.w / 2.0) - (cl + cr) / 2.0) < page.width * 0.025 || (!own && abs((it.l + it.w / 2.0) - page.width / 2.0) < page.width * 0.015)) && it.l - cl > width * 0.06 }
                    val right = !centred && bs.all { cr - (it.l + it.w) < page.width * 0.015 && it.l - cl > width * 0.35 }
                    val align = if (centred) Align.CENTER else if (right) Align.RIGHT else Align.LEFT
                    var indent = 0.0; var first = 0.0
                    if (align == Align.LEFT) {
                        val restL = if (bs.size > 1) bs.drop(1).minOf { it.l } else bs[0].l
                        indent = ems(restL - cl, e, 1.0, 8.0)
                        if (bs.size > 1) first = (bs[0].l - restL).let { d -> if (d >= 0) ems(d, e, 0.8, 4.0) else 0.0 - ems(-d, e, 0.8, 4.0) }
                    }
                    val gap = if (prevBottom >= 0 && pics.none { it.t < b.t && it.t + it.h > prevBottom } && b.t - prevBottom > e * 1.1) ems(b.t - prevBottom, e, 0.5, 2.0) else 0.0
                    prevBottom = b.t + b.h
                    texts += Text(spans(g, strokes, usual), size, align, indent, first, gap) to b
                }
            }
            // each picture before the first text that starts under its middle in the same part of the page
            val out = ArrayList<Item>(texts.map { it.first })
            for (p in pics.sortedByDescending { it.t }) {
                val i = texts.indexOfFirst { (_, b) -> b.t > p.t + p.h / 2 && b.l < p.l + p.w && b.l + b.w > p.l }
                val at = if (i < 0) out.size else out.indexOf(texts[i].first)
                out.add(at, Picture(p, page.words.filter { inside(p, it) && it.conf >= GOOD_CONF }.joinToString(" ") { it.text }))
            }
            return PageLayout(out)
        }

        private fun ems(px: Int, e: Double, least: Double, most: Double): Double { val v = px / e; return if (v < least) 0.0 else (min(v, most) * 10).roundToInt() / 10.0 }

        internal fun median(v: List<Double>): Double? = if (v.isEmpty()) null else v.sorted()[v.size / 2]

        internal fun bounds(ws: List<OcrWord>): Box {
            val l = ws.minOf { it.box.l }; val t = ws.minOf { it.box.t }
            return Box(l, t, ws.maxOf { it.box.l + it.box.w } - l, ws.maxOf { it.box.t + it.box.h } - t)
        }

        /** The type size a word was set in, from its box and which of its letters rise or hang; null when it cannot say. */
        internal fun em(w: OcrWord): Double? {
            val t = w.text.filter { it.isLetterOrDigit() }
            if (t.length < 2 || w.conf < 30) return null
            val tall = t.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt" }
            val hangs = t.any { it in "gjpqy" }
            val share = (if (tall) 0.70 else 0.49) + (if (hangs) 0.21 else 0.0)
            return w.box.h / share
        }

        /** The usual width of the strokes in [b] (the median horizontal run of ink), in pixels. */
        private fun stroke(g: Gray, b: Box): Double? {
            val hist = IntArray(65); var n = 0
            for (y in max(0, b.t) until min(g.h, b.t + b.h)) {
                var run = 0
                for (x in max(0, b.l)..min(g.w - 1, b.l + b.w)) {
                    if (g[x, y] < 128) run++ else { if (run > 0) { hist[min(64, run)]++; n++ }; run = 0 }
                }
                if (run > 0) { hist[min(64, run)]++; n++ }
            }
            if (n < 8) return null
            // the median to a fraction of a pixel: at body size a stroke is only 4 to 7 px
            var acc = 0
            for (i in 1..64) { if (acc + hist[i] >= n / 2.0) return i - 0.5 + (n / 2.0 - acc) / hist[i]; acc += hist[i] }
            return null
        }

        /** Neighbouring lines of one paragraph that are plainly set in different sizes are different paragraphs. */
        private fun bySize(lines: List<OcrLine>, body: Double): List<List<OcrLine>> {
            val out = ArrayList<MutableList<OcrLine>>(); var last = 0.0
            for (l in lines) {
                val e = median(l.words.mapNotNull { em(it) }) ?: last.takeIf { it > 0 } ?: body
                if (out.isEmpty() || max(e, last) / min(e, last) > 1.25) out += mutableListOf(l) else out.last() += l
                last = e
            }
            return out
        }

        private fun spans(lines: List<OcrLine>, strokes: Map<OcrWord, Double>, usual: Double): List<Span> {
            // per line, the words' weight; a lone heavy word must be plainly heavy, a run of them less so
            val words = lines.flatMap { it.words }
            val r = words.map { strokes[it]?.let { s -> if (usual > 0) s / usual else 1.0 } }
            val mid = median(r.filterNotNull()) ?: 1.0
            val all = mid > 1.28
            val bold = BooleanArray(words.size) { all }
            if (!all) for (i in words.indices) {
                val v = r[i] ?: continue
                val near = listOfNotNull(r.getOrNull(i - 1), r.getOrNull(i + 1)).maxOrNull() ?: 0.0
                bold[i] = v > 1.5 || (v > 1.32 && near > 1.32)
            }
            // lines joined as the plain text joins them, so a word broken at a line's end is whole again
            val out = ArrayList<Span>(); val cur = StringBuilder(); var b = false; var i = 0
            fun end() { if (cur.isNotBlank()) out += Span(cur.toString().trim(), b); cur.setLength(0) }
            for ((li, l) in lines.withIndex()) for ((wi, w) in l.words.withIndex()) {
                val joins = li > 0 && wi == 0 && cur.length >= 2 && cur.last() == '-' && cur[cur.length - 2].isLetter() && w.text.first().isLowerCase()
                if (joins) { cur.setLength(cur.length - 1); cur.append(w.text) }
                else { if (bold[i] != b) { end(); b = bold[i] }; if (cur.isNotEmpty()) cur.append(' '); cur.append(w.text) }
                i++
            }
            end()
            return out
        }

        /**
         * Lines the reading made little of (another alphabet, handwriting), as pictures of the lines, running ones together:
         * how they looked says more than what was guessed. A page that is mostly like that is left as it was read.
         */
        private fun unread(p: OcrPage): List<Box> {
            fun poor(l: OcrLine): Boolean { val n = l.words.sumOf { it.text.length }; return n >= 4 && l.words.sumOf { it.conf * it.text.length } / n < POOR_CONF }
            val out = ArrayList<Box>()
            for (col in p.columns()) {
                var run = ArrayList<OcrLine>()
                fun end() { if (run.isNotEmpty()) { val b = bounds(run.flatMap { it.words }); out += grow(b, max(6, b.h / run.size / 5), p.width, p.height) }; run = ArrayList() }
                for (l in col) if (poor(l)) run += l else end()
                end()
            }
            return out
        }

        /** Rows set in columns (two or more running, with a wide gap inside each): kept as a picture, since text that reflows would mix them. */
        private fun tables(p: OcrPage, pageW: Int): List<Box> {
            val out = ArrayList<Box>()
            for (col in p.columns()) {
                var run = ArrayList<OcrLine>()
                fun end() { if (run.size >= 2) out += grow(bounds(run.flatMap { it.words }), 12, p.width, p.height); run = ArrayList() }
                for (l in col) {
                    val ws = l.words.sortedBy { it.box.l }
                    val h = ws.map { it.box.h }.sorted()[ws.size / 2]
                    val gap = ws.zipWithNext { a, b -> b.box.l - (a.box.l + a.box.w) }.maxOrNull() ?: 0
                    if (gap > max(h * 3, pageW / 40)) run += l else end()
                }
                end()
            }
            return out
        }

        private fun grow(b: Box, by: Int, w: Int, h: Int): Box { val l = max(0, b.l - by); val t = max(0, b.t - by); return Box(l, t, min(w, b.l + b.w + by) - l, min(h, b.t + b.h + by) - t) }

        /**
         * The parts of the page with ink that is not writing: cells of the page darker than paper and not under a word that
         * was read well, gathered into pieces. Dark that runs in from the page's edge (the shadow of a curled corner, the
         * table beyond it) is no picture, nor is a rule or a thin frame.
         */
        fun pictures(page: OcrPage, g: Gray): List<Box> {
            val c = max(6, g.w / 170); val cw = (g.w + c - 1) / c; val ch = (g.h + c - 1) / c
            val ink = BooleanArray(cw * ch); val mean = IntArray(cw * ch)
            for (cy in 0 until ch) for (cx in 0 until cw) {
                var dark = 0; var grey = 0; var n = 0; var sum = 0
                var y = cy * c
                while (y < min(g.h, (cy + 1) * c)) { var x = cx * c; while (x < min(g.w, (cx + 1) * c)) { val v = g[x, y]; if (v < 110) dark++; if (v < 205) grey++; sum += v; n++; x += 2 }; y += 2 }
                ink[cy * cw + cx] = dark > n * 0.10 || grey > n * 0.5
                mean[cy * cw + cx] = sum / max(1, n)
            }
            // under a word: read well, or the size of the page's other words (writing in another alphabet is still writing;
            // what was "read" in a picture is seldom that size)
            val usual = median(page.words.filter { it.conf >= GOOD_CONF }.map { it.box.h.toDouble() }) ?: 0.0
            for (w in page.words) if (w.text.any { it.isLetterOrDigit() } && (w.conf >= GOOD_CONF || (w.text.length >= 2 && w.box.h in (usual * 0.6).toInt()..(usual * 1.6).toInt()))) {
                val m = w.box.h / 4
                for (cy in max(0, (w.box.t - m) / c)..min(ch - 1, (w.box.t + w.box.h + m) / c)) for (cx in max(0, (w.box.l - m) / c)..min(cw - 1, (w.box.l + w.box.w + m) / c)) ink[cy * cw + cx] = false
            }
            // dark that comes in from the edge, as far as it shades off smoothly (a code or a photo it reaches starts abruptly)
            val stack = ArrayDeque<Int>()
            fun drop(i: Int, from: Int = i) { if (ink[i] && abs(mean[i] - mean[from]) < 28) { ink[i] = false; stack.addLast(i) } }
            for (e in 0..1) { for (cx in 0 until cw) { drop(e * cw + cx); drop((ch - 1 - e) * cw + cx) }; for (cy in 0 until ch) { drop(cy * cw + e); drop(cy * cw + cw - 1 - e) } }
            while (stack.isNotEmpty()) { val i = stack.removeLast(); val x = i % cw; val y = i / cw
                for (dy in -1..1) for (dx in -1..1) if (x + dx in 0 until cw && y + dy in 0 until ch) drop((y + dy) * cw + x + dx, i) }
            // pieces: ink within two cells of other ink is one thing
            val seen = BooleanArray(cw * ch); val out = ArrayList<Box>()
            for (s in ink.indices) if (ink[s] && !seen[s]) {
                var l = cw; var t = ch; var r = 0; var b = 0; var n = 0
                seen[s] = true; stack.addLast(s)
                while (stack.isNotEmpty()) { val i = stack.removeLast(); val x = i % cw; val y = i / cw
                    n++; l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
                    for (dy in -2..2) for (dx in -2..2) if (x + dx in 0 until cw && y + dy in 0 until ch) { val j = (y + dy) * cw + x + dx; if (ink[j] && !seen[j]) { seen[j] = true; stack.addLast(j) } } }
                val bw = r - l + 1; val bh = b - t + 1
                if (bw >= cw * 0.07 && bh >= ch * 0.03 && n >= bw * bh * 0.14 && bw * bh >= cw * ch * 0.008) out += grow(Box(l * c, t * c, bw * c, bh * c), c, g.w, g.h)
            }
            // pieces that overlap are one picture
            var i = 0
            while (i < out.size) {
                val j = (i + 1 until out.size).firstOrNull { k -> val a = out[i]; val b = out[k]; a.l < b.l + b.w && b.l < a.l + a.w && a.t < b.t + b.h && b.t < a.t + a.h }
                if (j == null) { i++; continue }
                val a = out[i]; val b = out.removeAt(j); val x = min(a.l, b.l); val y = min(a.t, b.t)
                out[i] = Box(x, y, max(a.l + a.w, b.l + b.w) - x, max(a.t + a.h, b.t + b.h) - y); i = 0
            }
            // nearly the whole page, with plenty read on it: a tinted page, not a picture
            return out.filterNot { it.w.toLong() * it.h > g.w.toLong() * g.h * 6 / 10 && page.words.count { w -> w.conf >= GOOD_CONF } > 40 }
        }
    }
}

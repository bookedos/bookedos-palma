// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

/**
 * What OCR found on one corrected page, in Tesseract's reading order (blocks, paragraphs, lines, words), with boxes in
 * the corrected page's pixels (agreed plan section 4). Exports read only this, so PDF, EPUB and text agree.
 */
data class Box(val l: Int, val t: Int, val w: Int, val h: Int)
data class OcrWord(val text: String, val box: Box, val conf: Double)
data class OcrLine(val words: List<OcrWord>) { val text get() = words.joinToString(" ") { it.text } }
data class OcrPara(val lines: List<OcrLine>)
data class OcrBlock(val paras: List<OcrPara>)

data class OcrPage(val width: Int, val height: Int, val blocks: List<OcrBlock>) {
    val words get() = blocks.flatMap { b -> b.paras.flatMap { p -> p.lines.flatMap { it.words } } }

    /**
     * Paragraph texts in reading order: lines joined with spaces, a word broken by a hyphen at a line end joined up.
     * Tesseract's own paragraph grouping is unreliable (on the Palma it split a column's paragraphs mid-sentence), so
     * within each block the paragraphs are rebuilt from the lines' geometry: a new paragraph starts after a gap clearly
     * larger than the block's usual line spacing, or after a line that stops well short of the block's right edge (or a
     * little short and ends a sentence), or at a line indented from the block's left edge. A block of short lines (a
     * list, a receipt) keeps one entry per line.
     */
    fun paragraphs(): List<String> = columns().flatMap { reflow(it) }.filter { it.isNotBlank() }

    /**
     * Tesseract's blocks joined back into columns: it can cut one column into many small blocks (on the Palma a
     * two-column page came back as fifteen), and a paragraph split across two blocks must still be one paragraph. A block
     * continues the previous one when its left edge lines up with it and it starts within a few lines below it.
     */
    internal fun columns(): List<List<OcrLine>> {
        val out = ArrayList<MutableList<OcrLine>>()
        var lastLeft = Int.MIN_VALUE; var lastBottom = Int.MIN_VALUE; var lastH = 1
        for (b in blocks) {
            val lines = b.paras.flatMap { it.lines }.filter { it.words.isNotEmpty() }
            if (lines.isEmpty()) continue
            val left = lines.minOf { l -> l.words.minOf { it.box.l } }
            val top = lines.first().words.minOf { it.box.t }
            val h = lines.map { l -> l.words.maxOf { it.box.h } }.sorted()[lines.size / 2].coerceAtLeast(1)
            val joins = out.isNotEmpty() && kotlin.math.abs(left - lastLeft) <= maxOf(h, lastH) * 1.5 && top >= lastBottom - lastH && top - lastBottom <= maxOf(h, lastH) * 3
            if (joins) out.last().addAll(lines) else out.add(lines.toMutableList())
            lastLeft = left; lastBottom = lines.last().words.maxOf { it.box.t + it.box.h }; lastH = h
        }
        return out
    }

    private fun reflow(lines: List<OcrLine>): List<String> = groups(lines).map { g -> joinLines(g.map { it.text }) }

    /** The lines of each paragraph of a column (see [paragraphs]). */
    internal fun groups(lines: List<OcrLine>): List<List<OcrLine>> {
        if (lines.isEmpty()) return emptyList()
        fun box(l: OcrLine): Box { val ws = l.words; val x0 = ws.minOf { it.box.l }; val y0 = ws.minOf { it.box.t }
            return Box(x0, y0, ws.maxOf { it.box.l + it.box.w } - x0, ws.maxOf { it.box.t + it.box.h } - y0) }
        val boxes = lines.map { box(it) }
        val left = boxes.minOf { it.l }; val right = boxes.maxOf { it.l + it.w }; val width = (right - left).coerceAtLeast(1)
        val heights = boxes.map { it.h }.sorted(); val lineH = heights[heights.size / 2].coerceAtLeast(1)
        // each line placed by its baseline: the median bottom of its words (most words have no descender), steady where
        // tops are not (a line of short letters reads lower; on the Palma a paragraph's last word sat 1.43 lines down)
        val base = lines.map { l -> l.words.map { it.box.t + it.box.h }.sorted()[l.words.size / 2] }
        val pitches = base.zipWithNext { a, c -> c - a }.filter { it > 0 }.sorted()
        val pitch = if (pitches.isEmpty()) lineH * 1.3 else pitches[pitches.size / 3].toDouble()   // the usual spacing (lower third: paragraph gaps are the long ones)
        // a list or a receipt (short lines throughout): every line is its own entry
        val chars = lines.map { it.text.length }.sorted()
        if (chars[chars.size / 2] < 40) return lines.map { listOf(it) }
        val out = ArrayList<List<OcrLine>>(); var cur = ArrayList<OcrLine>()
        for (i in lines.indices) {
            if (i > 0) {
                val prev = boxes[i - 1]; val b = boxes[i]
                val gap = base[i] - base[i - 1]
                val prevText = lines[i - 1].text.trimEnd()
                // a wrapped line runs nearly to the edge; a paragraph's last line usually stops short
                val short = prev.l + prev.w < left + width * 0.7 || (prev.l + prev.w < left + width * 0.85 && prevText.isNotEmpty() && prevText.last() in ".!?:")
                // a small indent counts where the line steps in from the one above it (a page photographed askew drifts, line by line)
                val indented = b.l > left + lineH * 1.2 || (b.l - prev.l > lineH * 0.5 && prev.l < left + lineH * 0.35)
                if (gap > pitch * 1.3 || short || indented) { out += cur; cur = ArrayList() }
            }
            cur += lines[i]
        }
        out += cur
        return out
    }

    /** The mean word confidence (0..100), or 0 for a page with no words. */
    fun meanConf(): Double = words.map { it.conf }.average().takeIf { !it.isNaN() } ?: 0.0

    companion object {
        fun joinLines(lines: List<String>): String {
            val sb = StringBuilder()
            for (raw in lines) {
                val l = raw.trim(); if (l.isEmpty()) continue
                if (sb.isEmpty()) { sb.append(l); continue }
                val last = sb.last()
                if (last == '-' && sb.length >= 2 && sb[sb.length - 2].isLetter() && l.first().isLowerCase()) sb.setLength(sb.length - 1)
                else sb.append(' ')
                sb.append(l)
            }
            return sb.toString()
        }

        /**
         * Tesseract's TSV output (level, page, block, par, line, word, left, top, width, height, conf, text). Rows come in
         * reading order; numbering restarts per parent, so a change of any parent number starts a new parent.
         */
        fun fromTsv(tsv: String, width: Int, height: Int): OcrPage {
            val blocks = ArrayList<OcrBlock>()
            var paras = ArrayList<OcrPara>(); var lines = ArrayList<OcrLine>(); var words = ArrayList<OcrWord>()
            var cb = -1; var cp = -1; var cl = -1
            fun endLine() { if (words.isNotEmpty()) { lines.add(OcrLine(words)); words = ArrayList() } }
            fun endPara() { endLine(); if (lines.isNotEmpty()) { paras.add(OcrPara(lines)); lines = ArrayList() } }
            fun endBlock() { endPara(); if (paras.isNotEmpty()) { blocks.add(OcrBlock(paras)); paras = ArrayList() } }
            for (row in tsv.lineSequence()) {
                val f = row.split('\t')
                if (f.size < 12 || f[0] != "5") continue
                val b = f[2].toIntOrNull() ?: continue; val p = f[3].toInt(); val l = f[4].toInt()
                val text = f.subList(11, f.size).joinToString("\t").trim()
                if (text.isEmpty()) continue
                if (b != cb) { endBlock(); cb = b; cp = p; cl = l }
                else if (p != cp) { endPara(); cp = p; cl = l }
                else if (l != cl) { endLine(); cl = l }
                words.add(OcrWord(text, Box(f[6].toInt(), f[7].toInt(), f[8].toInt(), f[9].toInt()), f[10].toDoubleOrNull() ?: 0.0))
            }
            endBlock()
            return OcrPage(width, height, blocks)
        }
    }
}

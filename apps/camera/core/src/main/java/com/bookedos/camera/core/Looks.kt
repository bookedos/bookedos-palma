// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How a scanned page looks in the exports (agreed plan section 3). OCR always reads [GRAY]. */
enum class Look { GRAY, TEXT, ORIGINAL }

/**
 * The page clean-ups. [gray] makes the page look scanned: the light on the paper is divided out (a lamp to one side, the
 * shadow of a hand or a screen), the paper goes to white with whatever shows through from its other side, the print goes
 * to black, and the edges of the sheets below it are removed. A photo or a grey panel printed on the page keeps its
 * greys. [text] adds a local threshold (Sauvola) on top of that for one-bit pages.
 */
object Looks {
    /** What the bare paper would read in each cell of [cell] x [cell] pixels, and which cells belong to a printed
     *  picture or to something lying over a corner of the page. */
    private class Sheet(val cell: Int, val w: Int, val h: Int, val level: FloatArray, val picture: BooleanArray, val covered: BooleanArray)

    /** The bright end (top tenth) of each cell: paper, even in a cell that is mostly print. */
    private fun bright(g: Gray, cell: Int, cw: Int, ch: Int): FloatArray {
        val out = FloatArray(cw * ch); val hist = IntArray(256)
        for (cy in 0 until ch) for (cx in 0 until cw) {
            hist.fill(0); var n = 0
            for (y in cy * cell until min(g.h, (cy + 1) * cell)) { val row = y * g.w
                for (x in cx * cell until min(g.w, (cx + 1) * cell)) { hist[g.px[row + x].toInt() and 0xFF]++; n++ } }
            var acc = 0; var v = 255
            for (i in 255 downTo 0) { acc += hist[i]; if (acc * 10 >= n) { v = i; break } }
            out[cy * cw + cx] = v.toFloat()
        }
        return out
    }

    private fun terms(x: Double, y: Double) = doubleArrayOf(1.0, x, y, x * x, x * y, y * y, x * x * x, x * x * y, x * y * y, y * y * y)

    /** The page's main light as a cubic surface over -1..1 both ways, refitted without the cells well below it. */
    private fun mainLight(g: Gray): DoubleArray {
        val cell = max(8, min(g.w, g.h) / 60)
        val cw = (g.w + cell - 1) / cell; val ch = (g.h + cell - 1) / cell
        val vals = bright(g, cell, cw, ch); val use = BooleanArray(cw * ch) { true }
        var coef = DoubleArray(10).also { it[0] = 255.0 }
        repeat(4) { round ->
            val ata = Array(10) { DoubleArray(11) }
            for (cy in 0 until ch) for (cx in 0 until cw) {
                val i = cy * cw + cx; if (!use[i]) continue
                val t = terms((cx + 0.5) / cw * 2 - 1, (cy + 0.5) / ch * 2 - 1)
                for (a in 0 until 10) { for (b in 0 until 10) ata[a][b] += t[a] * t[b]; ata[a][10] += t[a] * vals[i] }
            }
            coef = solve(ata) ?: return@repeat
            if (round < 3) for (cy in 0 until ch) for (cx in 0 until cw) {
                val t = terms((cx + 0.5) / cw * 2 - 1, (cy + 0.5) / ch * 2 - 1)
                use[cy * cw + cx] = vals[cy * cw + cx] >= (0 until 10).sumOf { coef[it] * t[it] } * 0.92
            }
        }
        return coef
    }

    /**
     * The paper's own brightness, cell by cell. It starts from the cells that sit on the page's main light and spreads to
     * every neighbour that is at most [STEP] darker: a shadow fades over many cells (0.03 inch each), so it is followed all
     * the way down, while the edge of a printed panel, a photo or a solid letter falls in one, so those are left out and
     * their paper is filled in from around them.
     */
    private fun paper(g: Gray): Sheet {
        val cell = max(2, min(g.w, g.h) / 320)
        val cw = (g.w + cell - 1) / cell; val ch = (g.h + cell - 1) / cell
        val raw = bright(g, cell, cw, ch); val v = FloatArray(cw * ch)
        // the brightest of the 3 x 3 cells around: the narrow gaps inside words count as the paper beside them
        for (y in 0 until ch) for (x in 0 until cw) {
            var m = 0f
            for (yy in max(0, y - 1)..min(ch - 1, y + 1)) for (xx in max(0, x - 1)..min(cw - 1, x + 1)) m = max(m, raw[yy * cw + xx])
            v[y * cw + x] = m
        }
        val coef = mainLight(g)
        val isPaper = BooleanArray(cw * ch); val floor = FloatArray(cw * ch); val queue = IntArray(cw * ch); var end = 0
        for (y in 0 until ch) for (x in 0 until cw) {
            val t = terms((x + 0.5) / cw * 2 - 1, (y + 0.5) / ch * 2 - 1); var fit = 0.0
            for (k in 0 until 10) fit += coef[k] * t[k]
            floor[y * cw + x] = (fit * DEEPEST).toFloat()
            if (v[y * cw + x] >= fit * 0.92) { isPaper[y * cw + x] = true; queue[end++] = y * cw + x }
        }
        var at = 0
        while (at < end) {
            val i = queue[at++]; val x = i % cw; val y = i / cw
            fun reach(j: Int) { if (!isPaper[j] && v[j] >= v[i] * (1 - STEP) && v[j] >= floor[j]) { isPaper[j] = true; queue[end++] = j } }
            if (x > 0) reach(i - 1); if (x < cw - 1) reach(i + 1); if (y > 0) reach(i - cw); if (y < ch - 1) reach(i + cw)
        }
        val picture = BooleanArray(cw * ch); val covered = BooleanArray(cw * ch)
        areas(isPaper, v, floor, cw, ch, picture, covered)
        return Sheet(cell, cw, ch, smooth(fill(v, isPaper, cw, ch), cw, ch), picture, covered)
    }
    private const val STEP = 0.08f
    /** The deepest shadow followed, as a share of the main light; darker than this is a thing, not a shadow. */
    private const val DEEPEST = 0.3

    /** [v] with the cells that are not [known] filled from the known ones around them, near ones first (averages over ever larger cells). */
    private fun fill(v: FloatArray, known: BooleanArray, w: Int, h: Int): FloatArray {
        val sum = FloatArray(w * h) { if (known[it]) v[it] else 0f }; val n = FloatArray(w * h) { if (known[it]) 1f else 0f }
        fun down(s: FloatArray, c: FloatArray, w: Int, h: Int): FloatArray {
            val out = FloatArray(w * h)
            if (w == 1 && h == 1) { out[0] = if (c[0] > 0) s[0] / c[0] else 255f; return out }
            val w2 = (w + 1) / 2; val h2 = (h + 1) / 2; val s2 = FloatArray(w2 * h2); val c2 = FloatArray(w2 * h2)
            for (y in 0 until h) for (x in 0 until w) { val j = (y / 2) * w2 + x / 2; s2[j] += s[y * w + x]; c2[j] += c[y * w + x] }
            for (j in s2.indices) if (c2[j] > 0) { s2[j] /= c2[j]; c2[j] = 1f }
            val up = down(s2, c2, w2, h2)
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                out[i] = if (c[i] > 0) s[i] / c[i] else {
                    val fx = ((x + 0.5f) / 2 - 0.5f).coerceIn(0f, w2 - 1f); val fy = ((y + 0.5f) / 2 - 0.5f).coerceIn(0f, h2 - 1f)
                    val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(x0 + 1, w2 - 1); val y1 = min(y0 + 1, h2 - 1); val ax = fx - x0; val ay = fy - y0
                    (up[y0 * w2 + x0] * (1 - ax) + up[y0 * w2 + x1] * ax) * (1 - ay) + (up[y1 * w2 + x0] * (1 - ax) + up[y1 * w2 + x1] * ax) * ay
                }
            }
            return out
        }
        return down(sum, n, w, h)
    }

    private fun smooth(v: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) { s += v[yy * w + xx]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }

    /**
     * The areas that are not paper. One at least [PICTURE] of the page's width both ways is a printed [picture] (a photo, a
     * panel). A dark one over exactly one corner of the page and under [COVER] of it is something lying there or the table
     * past a bent corner: [covered], which comes out as bare paper. Both are marked a cell or two wider than they are.
     */
    private fun areas(isPaper: BooleanArray, v: FloatArray, floor: FloatArray, w: Int, h: Int, picture: BooleanArray, covered: BooleanArray) {
        val seen = BooleanArray(w * h); val q = IntArray(w * h); val least = max(3, (w * PICTURE).toInt())
        for (s in seen.indices) {
            if (seen[s] || isPaper[s]) continue
            var a = 0; var b = 0; q[b++] = s; seen[s] = true
            var x0 = w; var x1 = 0; var y0 = h; var y1 = 0; var dark = 0; var corners = 0
            while (a < b) {
                val i = q[a++]; val x = i % w; val y = i / w
                x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
                if (v[i] < floor[i] * 1.5f) dark++
                if ((x == 0 || x == w - 1) && (y == 0 || y == h - 1)) corners++
                fun go(j: Int) { if (!seen[j] && !isPaper[j]) { seen[j] = true; q[b++] = j } }
                if (x > 0) go(i - 1); if (x < w - 1) go(i + 1); if (y > 0) go(i - w); if (y < h - 1) go(i + w)
            }
            val over = corners == 1 && dark * 2 > b && b < w * h * COVER
            if (!over && (x1 - x0 + 1 < least || y1 - y0 + 1 < least)) continue
            val out = if (over) covered else picture; val r = if (over) 3 else 1
            for (k in 0 until b) { val x = q[k] % w; val y = q[k] / w
                for (yy in max(0, y - r)..min(h - 1, y + r)) for (xx in max(0, x - r)..min(w - 1, x + r)) out[yy * w + xx] = true }
        }
    }
    private const val COVER = 0.06
    private const val PICTURE = 0.06

    private fun solve(a: Array<DoubleArray>): DoubleArray? {
        val n = a.size
        for (c in 0 until n) {
            val p = (c until n).maxBy { kotlin.math.abs(a[it][c]) }
            if (kotlin.math.abs(a[p][c]) < 1e-9) return null
            val t = a[c]; a[c] = a[p]; a[p] = t
            for (r in 0 until n) if (r != c) { val f = a[r][c] / a[c][c]; if (f != 0.0) for (k in c..n) a[r][k] -= f * a[c][k] }
        }
        return DoubleArray(n) { a[it][n] / a[it][it] }
    }

    /**
     * The page's edge made clean: a [EDGE] band all round goes to white except for print that runs into it from inside the
     * page. A corner placed a hair outside the sheet, or a stack of sheets under it, leaves lines along the edge there.
     */
    fun clearEdge(g: Gray): Gray {
        val w = g.w; val h = g.h; val px = g.px; val m = max(2, (w * EDGE).toInt()); val rim = max(1, m / 3)
        if (w <= 2 * m + 2 || h <= 2 * m + 2) return g
        fun band(x: Int, y: Int) = x < m || y < m || x >= w - m || y >= h - m
        fun dark(i: Int) = (px[i].toInt() and 0xFF) < 200
        val keep = java.util.BitSet(w * h); var stack = IntArray(1024); var n = 0
        fun push(x: Int, y: Int) {
            if (x < rim || y < rim || x >= w - rim || y >= h - rim || !band(x, y)) return
            val i = y * w + x; if (keep[i] || !dark(i)) return
            keep.set(i); if (n == stack.size) stack = stack.copyOf(n * 2); stack[n++] = i
        }
        for (x in m until w - m) { if (dark(m * w + x)) push(x, m - 1); if (dark((h - m - 1) * w + x)) push(x, h - m) }
        for (y in m until h - m) { if (dark(y * w + m)) push(m - 1, y); if (dark(y * w + w - m - 1)) push(w - m, y) }
        while (n > 0) { val i = stack[--n]; val x = i % w; val y = i / w; push(x - 1, y); push(x + 1, y); push(x, y - 1); push(x, y + 1) }
        for (y in 0 until h) { val row = y * w
            if (y < m || y >= h - m) { for (x in 0 until w) if (!keep[row + x]) px[row + x] = -1 }
            else { for (x in 0 until m) if (!keep[row + x]) px[row + x] = -1; for (x in w - m until w) if (!keep[row + x]) px[row + x] = -1 }
        }
        return g
    }
    private const val EDGE = 0.015

    fun gray(g: Gray): Gray {
        val p = paper(g); val w = g.w; val h = g.h; val flat = Gray(w, h)
        // the share of the paper's light each pixel sends back, 255 = bare paper; the cells' levels bilinear between centres
        val xi = IntArray(w); val xa = FloatArray(w)
        for (x in 0 until w) { val f = ((x + 0.5f) / p.cell - 0.5f).coerceIn(0f, p.w - 1f); xi[x] = min(f.toInt(), max(0, p.w - 2)); xa[x] = f - xi[x] }
        val right = if (p.w > 1) 1 else 0; val line = FloatArray(p.w)
        val hist = IntArray(256)
        for (y in 0 until h) {
            val f = ((y + 0.5f) / p.cell - 0.5f).coerceIn(0f, p.h - 1f); val y0 = f.toInt(); val y1 = min(y0 + 1, p.h - 1); val ay = f - y0
            for (c in 0 until p.w) line[c] = p.level[y0 * p.w + c] * (1 - ay) + p.level[y1 * p.w + c] * ay
            val row = y * w
            for (x in 0 until w) {
                val i = xi[x]; val b = line[i] + (line[i + right] - line[i]) * xa[x]
                val v = ((g.px[row + x].toInt() and 0xFF) * 255f / max(1f, b) + 0.5f).toInt()
                val c = if (v > 255) 255 else v
                flat.px[row + x] = c.toByte(); hist[c]++
            }
        }
        // the darkest print to black, never from a narrower span than 128 levels (on a nearly blank page that would turn
        // grain into speckle); paper and what shows through it to white; a printed picture keeps its light greys
        val lo = min(percentile(hist, w * h, 0.005), WHITE - 128)
        val ink = tone(lo, WHITE, 1.35); val pic = tone(min(lo, 100), 244, 1.0)
        for (y in 0 until h) { val row = y * w; val cr = min(y / p.cell, p.h - 1) * p.w
            for (x in 0 until w) { val i = row + x; val c = cr + min(x / p.cell, p.w - 1)
                flat.px[i] = if (p.covered[c]) -1 else (if (p.picture[c]) pic else ink)[flat.px[i].toInt() and 0xFF] } }
        return clearEdge(flat)
    }
    /** Bare paper reads 255 here; print on the other side of a thin sheet shows through at about 225 to 245. */
    private const val WHITE = 218

    private fun tone(lo: Int, hi: Int, gamma: Double) = ByteArray(256) { v -> (Math.pow(((v - lo).toDouble() / (hi - lo)).coerceIn(0.0, 1.0), gamma) * 255).roundToInt().toByte() }

    /**
     * One-bit page (0 or 255) from a [gray] page: Sauvola (k = 0.34) over a window about 1/40 of the page width. The
     * window's mean and spread come from 8 x 8 block sums, box-summed over the window and interpolated between block
     * centres, so the cost is a few small arrays instead of two full-size 64-bit integral images (135 MB at Letter).
     * Truly dark stays black whatever its neighbourhood (Sauvola alone hollows a solid shape into a ring).
     */
    fun text(grayPage: Gray, k: Double = 0.34): Gray {
        val w = grayPage.w; val h = grayPage.h; val px = grayPage.px
        val bs = 8; val bw = (w + bs - 1) / bs; val bh = (h + bs - 1) / bs
        val s1 = LongArray(bw * bh); val s2 = LongArray(bw * bh); val cnt = IntArray(bw * bh)
        for (y in 0 until h) { val by = y / bs; val row = y * w
            for (x in 0 until w) { val v = (px[row + x].toInt() and 0xFF).toLong(); val b = by * bw + x / bs; s1[b] += v; s2[b] += v * v; cnt[b]++ } }
        val rb = max(1, w / 80 / bs)   // window radius in blocks
        // threshold per block from the (2 rb + 1)^2 blocks around it
        val thr = FloatArray(bw * bh)
        for (by in 0 until bh) for (bx in 0 until bw) {
            var a = 0L; var q = 0L; var n = 0L
            for (yy in max(0, by - rb)..min(bh - 1, by + rb)) for (xx in max(0, bx - rb)..min(bw - 1, bx + rb)) { val b = yy * bw + xx; a += s1[b]; q += s2[b]; n += cnt[b] }
            val mean = a.toDouble() / n; val sd = sqrt(max(0.0, q.toDouble() / n - mean * mean))
            thr[by * bw + bx] = (mean * (1 + k * (sd / 128.0 - 1))).toFloat()
        }
        val out = Gray(w, h)
        for (y in 0 until h) {
            val fy = ((y + 0.5) / bs - 0.5).coerceIn(0.0, (bh - 1).toDouble()); val y0 = fy.toInt(); val y1 = min(y0 + 1, bh - 1); val ay = (fy - y0).toFloat()
            for (x in 0 until w) {
                val fx = ((x + 0.5) / bs - 0.5).coerceIn(0.0, (bw - 1).toDouble()); val x0 = fx.toInt(); val x1 = min(x0 + 1, bw - 1); val ax = (fx - x0).toFloat()
                val t = (thr[y0 * bw + x0] * (1 - ax) + thr[y0 * bw + x1] * ax) * (1 - ay) + (thr[y1 * bw + x0] * (1 - ax) + thr[y1 * bw + x1] * ax) * ay
                val v = px[y * w + x].toInt() and 0xFF
                out.px[y * w + x] = if (v >= DARK && v > t) 255.toByte() else 0
            }
        }
        return out
    }

    /** The share of a one-bit [text] page that is ink. Under [BLANK_INK] the page is blank: OCR is skipped (Tesseract
     *  reads paper grain as words and spends seconds doing it). */
    fun inkFraction(textPage: Gray): Double {
        // a 3% margin is left out: a corner placed a pixel or two outside the sheet leaves a dark rim of table
        val mx = textPage.w * 3 / 100; val my = textPage.h * 3 / 100
        var n = 0; var all = 0
        for (y in my until textPage.h - my) { val row = y * textPage.w; for (x in mx until textPage.w - mx) { all++; if (textPage.px[row + x].toInt() == 0) n++ } }
        return if (all == 0) 0.0 else n.toDouble() / all
    }
    const val BLANK_INK = 0.002

    /**
     * No print on a one-bit [textPage]: fewer than [BLANK_MARKS] 4 x 4 blocks dense with ink. A printed character makes
     * a dozen such blocks, so one short number or a word near the edge is not blank; paper grain and dust (scattered
     * single pixels) never fill a block. Only a 1% rim is left out (a corner placed just outside the sheet), so print
     * near the edge still counts. Tesseract is skipped on a blank page (it reads grain as words and spends seconds on it).
     */
    fun isBlank(textPage: Gray): Boolean {
        val w = textPage.w; val h = textPage.h; val px = textPage.px
        val mx = w / 100; val my = h / 100
        var marks = 0
        var by = my
        while (by + 4 <= h - my) {
            var bx = mx
            while (bx + 4 <= w - mx) {
                var n = 0
                for (y in by until by + 4) { val row = y * w; for (x in bx until bx + 4) if (px[row + x].toInt() == 0) n++ }
                if (n >= 6 && ++marks >= BLANK_MARKS) return false
                bx += 4
            }
            by += 4
        }
        return true
    }
    const val BLANK_MARKS = 24
    private const val DARK = 96

    private fun percentile(hist: IntArray, n: Int, p: Double): Int {
        val target = (n * p).toLong(); var acc = 0L
        for (i in 0..255) { acc += hist[i]; if (acc > target) return i }
        return 255
    }
}

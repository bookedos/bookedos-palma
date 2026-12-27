// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds a sheet of paper in a photo, once, after the shot (agreed plan 2026-11-29, section 3).
 *
 * On an upright luminance copy about [WORK] px long: a light blur, Sobel gradients, the strongest edge pixels, a Hough
 * transform, and the strongest lines with SEVERAL offsets kept per direction (the top and bottom edges of a page share
 * a direction, so keeping one line per direction would throw one away). Lines are paired into near-parallel pairs, two
 * pairs that cross make a quadrilateral, and each convex one is scored by how much of its four sides runs along real
 * edges whose gradient faces across the side. There is no minimum area beyond a sanity floor, so a narrow receipt can
 * win. Weak evidence returns null and the editor starts its handles at the whole frame.
 */
object PaperDetector {
    const val WORK = 1000
    private const val THETA_BINS = 180
    private const val MAX_LINES = 14
    @JvmStatic var debug = false

    data class Result(val quad: Quad, val score: Double)

    /** The page in [img]'s own pixel coordinates, or null when nothing credible was found. */
    fun detect(img: Gray): Result? {
        val small = img.downscale(WORK)
        val f = img.w.toDouble() / small.w
        val r = detectWork(small) ?: return null
        return Result(r.quad.scaled(f), r.score)
    }

    private class Line(val theta: Double, val rho: Double, val votes: Int) {
        val nx = cos(theta); val ny = sin(theta)
    }

    private fun detectWork(g: Gray): Result? {
        val w = g.w; val h = g.h
        val b = g.boxBlur(1).boxBlur(1)
        val gx = FloatArray(w * h); val gy = FloatArray(w * h); val mag = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val sx = (b[x + 1, y - 1] + 2 * b[x + 1, y] + b[x + 1, y + 1]) - (b[x - 1, y - 1] + 2 * b[x - 1, y] + b[x - 1, y + 1])
            val sy = (b[x - 1, y + 1] + 2 * b[x, y + 1] + b[x + 1, y + 1]) - (b[x - 1, y - 1] + 2 * b[x, y - 1] + b[x + 1, y - 1])
            gx[i] = sx.toFloat(); gy[i] = sy.toFloat(); mag[i] = hypot(sx.toDouble(), sy.toDouble()).toFloat()
        }
        // edge pixels: local maxima across the gradient, above the 90th percentile of magnitude (and an absolute floor)
        val sorted = mag.copyOf().also { it.sort() }
        val thr = max(sorted[(sorted.size * 0.90).toInt()], 40f)
        val edge = BooleanArray(w * h)
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x; val m = mag[i]
            if (m < thr) continue
            val dx = (gx[i] / m).roundToInt(); val dy = (gy[i] / m).roundToInt()
            if (m >= mag[i + dy * w + dx] && m >= mag[i - dy * w - dx]) edge[i] = true
        }
        // Hough over theta in [0, pi), rho in [-diag, diag]; each edge pixel votes only near its own gradient direction
        val diag = hypot(w.toDouble(), h.toDouble()); val rhoBins = (2 * diag).toInt() + 1
        val acc = IntArray(THETA_BINS * rhoBins)
        val cosT = DoubleArray(THETA_BINS) { cos(it * PI / THETA_BINS) }; val sinT = DoubleArray(THETA_BINS) { sin(it * PI / THETA_BINS) }
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (!edge[i]) continue
            var t0 = atan2(gy[i].toDouble(), gx[i].toDouble()); if (t0 < 0) t0 += PI; if (t0 >= PI) t0 -= PI
            val c = (t0 / PI * THETA_BINS).toInt()
            for (d in -6..6) {
                val t = ((c + d) % THETA_BINS + THETA_BINS) % THETA_BINS
                val rho = x * cosT[t] + y * sinT[t]
                acc[t * rhoBins + (rho + diag).roundToInt()]++
            }
        }
        // the strongest peaks, suppressing neighbours within 4 degrees and 2% of the diagonal (wrapping theta)
        val lines = ArrayList<Line>()
        val used = BooleanArray(acc.size)
        val order = acc.indices.filter { acc[it] >= 20 }.sortedByDescending { acc[it] }
        val rhoWin = max(3, (diag * 0.02).toInt())
        for (idx in order) {
            if (lines.size >= MAX_LINES) break
            if (used[idx]) continue
            val t = idx / rhoBins; val rb = idx % rhoBins
            lines += Line(t * PI / THETA_BINS, rb - diag, acc[idx])
            for (dt in -4..4) for (dr in -rhoWin..rhoWin) {
                var tt = t + dt; var rr = rb + dr
                if (tt < 0) { tt += THETA_BINS; rr = rhoBins - 1 - rr } else if (tt >= THETA_BINS) { tt -= THETA_BINS; rr = rhoBins - 1 - rr }
                if (rr in 0 until rhoBins) used[tt * rhoBins + rr] = true
            }
        }
        if (lines.size < 4) return null
        // each line refitted to its own edge pixels (total least squares): the Hough bins are a degree wide, and a
        // degree over a page edge is several pixels at its ends
        for (k in lines.indices) lines[k] = refine(lines[k], edge, gx, gy, mag, w, h)
        if (debug) lines.forEach { println("line theta %.1f rho %.0f votes %d".format(Math.toDegrees(it.theta), it.rho, it.votes)) }
        // near-parallel pairs with a real gap between them
        data class Pair2(val a: Line, val b: Line, val angle: Double)
        val pairs = ArrayList<Pair2>()
        for (i in lines.indices) for (j in i + 1 until lines.size) {
            val a = lines[i]; val bb = lines[j]
            val dTheta = angDiff(a.theta, bb.theta)
            if (dTheta > PI * 35 / 180) continue
            val gap = abs(midpointOffset(a, bb, w, h))
            if (gap < 0.08 * min(w, h)) continue
            pairs += Pair2(a, bb, meanAngle(a.theta, bb.theta))
        }
        val cands = ArrayList<Result>()
        for (i in pairs.indices) for (j in i + 1 until pairs.size) {
            val p = pairs[i]; val q = pairs[j]
            if (angDiff(p.angle, q.angle) < PI * 40 / 180) continue
            val c = listOf(cross(p.a, q.a), cross(p.a, q.b), cross(p.b, q.a), cross(p.b, q.b))
            if (c.any { it == null }) continue
            val pts = c.map { it!! }
            val margin = 0.03 * max(w, h)
            if (pts.any { it.x < -margin || it.y < -margin || it.x > w - 1 + margin || it.y > h - 1 + margin }) continue
            val quad = Quad.ordered(pts)
            if (!quad.isConvex()) continue
            val area = quad.area() / (w.toDouble() * h)
            if (area < 0.04) continue
            if (!sane(quad)) continue
            val support = quad.points.indices.map { k -> sideSupport(quad.points[k], quad.points[(k + 1) % 4], edge, gx, gy, mag, w, h) }
            // every side has to be seen: the weakest side counts most; a larger page wins ties
            val s = support.minOrNull()!! * 0.6 + support.average() * 0.4 + 0.05 * sqrt(area)
            if (s >= 0.30) cands += Result(quad, s)
        }
        // the sheet is the OUTERMOST credible quadrilateral: a picture, a table or a boxed figure printed on the page
        // has four strong sides too, so among those scoring at least 80% of the best, the largest one wins
        val top = cands.maxOfOrNull { it.score } ?: return null
        if (debug) cands.sortedByDescending { it.score }.take(8).forEach { println("cand %.3f area %.0f %s".format(it.score, it.quad.area(), it.quad)) }
        return cands.filter { it.score >= 0.8 * top }.maxByOrNull { it.quad.area() }
    }

    /** Corner angles between 45 and 135 degrees and opposite sides within a factor of 3: a photographed rectangle. */
    private fun sane(q: Quad): Boolean {
        val p = q.points
        for (i in 0 until 4) {
            val a = p[(i + 3) % 4] - p[i]; val b = p[(i + 1) % 4] - p[i]
            val cosA = (a.x * b.x + a.y * b.y) / (hypot(a.x, a.y) * hypot(b.x, b.y))
            if (abs(cosA) > cos(PI / 4)) return false
        }
        val s = listOf(p[0].dist(p[1]), p[1].dist(p[2]), p[2].dist(p[3]), p[3].dist(p[0]))
        return max(s[0], s[2]) / min(s[0], s[2]) < 3 && max(s[1], s[3]) / min(s[1], s[3]) < 3
    }

    /** The share of points along a side that lie on an edge pixel (within 2 px) whose gradient points across the side. */
    private fun sideSupport(a: Pt, b: Pt, edge: BooleanArray, gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, h: Int): Double {
        val len = a.dist(b); val n = max(8, (len / 2).toInt())
        val nx = -(b.y - a.y) / len; val ny = (b.x - a.x) / len
        var hit = 0; var total = 0
        for (k in 1 until n) {
            val t = k.toDouble() / n
            val x = a.x + (b.x - a.x) * t; val y = a.y + (b.y - a.y) * t
            if (x < 2 || y < 2 || x > w - 3 || y > h - 3) continue
            total++
            search@ for (o in -2..2) {
                val px = (x + nx * o).roundToInt(); val py = (y + ny * o).roundToInt()
                val i = py * w + px
                if (!edge[i]) continue
                val c = abs(gx[i] * nx + gy[i] * ny) / mag[i]
                if (c > 0.8) { hit++; break@search }
            }
        }
        return if (total < n / 2) 0.0 else hit.toDouble() / total
    }

    private fun refine(l: Line, edge: BooleanArray, gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, h: Int): Line {
        var cur = l
        repeat(2) {
            var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (!edge[i]) continue
                if (abs(x * cur.nx + y * cur.ny - cur.rho) > 3.0) continue
                if (abs(gx[i] * cur.nx + gy[i] * cur.ny) / mag[i] < 0.9) continue
                n++; sx += x; sy += y; sxx += x.toDouble() * x; syy += y.toDouble() * y; sxy += x.toDouble() * y
            }
            if (n < 20) return cur
            val mx = sx / n; val my = sy / n
            val cxx = sxx / n - mx * mx; val cyy = syy / n - my * my; val cxy = sxy / n - mx * my
            // the normal is the eigenvector of the smaller eigenvalue of the scatter matrix
            val t = 0.5 * atan2(2 * cxy, cxx - cyy) + PI / 2
            var theta = t; var nx = cos(theta); var ny = sin(theta)
            if (nx * cur.nx + ny * cur.ny < 0) { theta += PI; nx = -nx; ny = -ny }
            cur = Line(theta, mx * nx + my * ny, cur.votes)
        }
        return cur
    }

    private fun cross(a: Line, b: Line): Pt? {
        val det = a.nx * b.ny - a.ny * b.nx
        if (abs(det) < 1e-6) return null
        return Pt((a.rho * b.ny - b.rho * a.ny) / det, (a.nx * b.rho - b.nx * a.rho) / det)
    }

    /** Signed distance between two near-parallel lines, measured at the image centre. */
    private fun midpointOffset(a: Line, b: Line, w: Int, h: Int): Double {
        val cx = w / 2.0; val cy = h / 2.0
        val da = cx * a.nx + cy * a.ny - a.rho
        var db = cx * b.nx + cy * b.ny - b.rho
        if (a.nx * b.nx + a.ny * b.ny < 0) db = -db
        return da - db
    }

    private fun angDiff(a: Double, b: Double): Double { val d = abs(a - b) % PI; return min(d, PI - d) }
    private fun meanAngle(a: Double, b: Double): Double {
        var bb = b; if (abs(a - bb) > PI / 2) bb += if (bb < a) PI else -PI
        var m = (a + bb) / 2; if (m < 0) m += PI; if (m >= PI) m -= PI
        return m
    }
}

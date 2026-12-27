// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.abs
import kotlin.math.hypot

data class Pt(val x: Double, val y: Double) {
    operator fun minus(o: Pt) = Pt(x - o.x, y - o.y)
    operator fun plus(o: Pt) = Pt(x + o.x, y + o.y)
    operator fun times(f: Double) = Pt(x * f, y * f)
    fun dist(o: Pt) = hypot(x - o.x, y - o.y)
}

/**
 * Four page corners in picture pixels, in the order top-left, top-right, bottom-right, bottom-left as the page reads.
 * [ordered] puts any four points of a convex quadrilateral into that order.
 */
data class Quad(val tl: Pt, val tr: Pt, val br: Pt, val bl: Pt) {
    val points get() = listOf(tl, tr, br, bl)

    fun scaled(f: Double) = Quad(tl * f, tr * f, br * f, bl * f)

    /** Twice the signed area is positive for this clockwise (y down) order. */
    fun area(): Double {
        val p = points; var s = 0.0
        for (i in 0 until 4) { val a = p[i]; val b = p[(i + 1) % 4]; s += a.x * b.y - b.x * a.y }
        return abs(s) / 2
    }

    /** No crossed sides and every corner turning the same way. */
    fun isConvex(): Boolean {
        val p = points; var sign = 0
        for (i in 0 until 4) {
            val a = p[i]; val b = p[(i + 1) % 4]; val c = p[(i + 2) % 4]
            val z = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (abs(z) < 1e-9) return false
            val s = if (z > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    /** The page's width and height as photographed (the mean of opposite sides), for its aspect. */
    fun sideLengths(): Pair<Double, Double> = Pair((tl.dist(tr) + bl.dist(br)) / 2, (tl.dist(bl) + tr.dist(br)) / 2)

    companion object {
        fun ordered(pts: List<Pt>): Quad {
            require(pts.size == 4)
            val c = Pt(pts.sumOf { it.x } / 4, pts.sumOf { it.y } / 4)
            val byAngle = pts.sortedBy { kotlin.math.atan2(it.y - c.y, it.x - c.x) }   // clockwise in y-down from -pi
            // start at the corner with the smallest x + y (top-left)
            val start = byAngle.indices.minBy { byAngle[it].x + byAngle[it].y }
            val r = List(4) { byAngle[(start + it) % 4] }
            return Quad(r[0], r[1], r[2], r[3])
        }

        fun full(w: Int, h: Int) = Quad(Pt(0.0, 0.0), Pt(w - 1.0, 0.0), Pt(w - 1.0, h - 1.0), Pt(0.0, h - 1.0))
    }
}

/** A plane-to-plane perspective map: (x, y) -> (u, v). */
class Homography(val m: DoubleArray) {
    fun map(x: Double, y: Double): Pt {
        val d = m[6] * x + m[7] * y + 1.0
        return Pt((m[0] * x + m[1] * y + m[2]) / d, (m[3] * x + m[4] * y + m[5]) / d)
    }

    companion object {
        /** The map taking [from]'s corners onto [to]'s, solved from the four correspondences. */
        fun between(from: Quad, to: Quad): Homography {
            val a = Array(8) { DoubleArray(9) }
            val src = from.points; val dst = to.points
            for (i in 0 until 4) {
                val (x, y) = src[i]; val (u, v) = dst[i]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            return Homography(solve(a))
        }

        private fun solve(a: Array<DoubleArray>): DoubleArray {
            val n = 8
            for (c in 0 until n) {
                val p = (c until n).maxBy { abs(a[it][c]) }
                require(abs(a[p][c]) > 1e-12) { "degenerate corners" }
                val t = a[c]; a[c] = a[p]; a[p] = t
                for (r in 0 until n) if (r != c) {
                    val f = a[r][c] / a[c][c]
                    if (f != 0.0) for (k in c..n) a[r][k] -= f * a[c][k]
                }
            }
            return DoubleArray(n) { a[it][n] / a[it][it] }
        }
    }
}

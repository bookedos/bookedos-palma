// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Paper sizes in inches (imperial first: Letter is the default). [RECEIPT] is a width with any length. */
enum class Paper(val wIn: Double, val hIn: Double) {
    LETTER(8.5, 11.0), A4(8.27, 11.69), RECEIPT(3.15, 0.0), FREE(0.0, 0.0);
}

/**
 * The corrected page: the photographed quadrilateral mapped onto an upright rectangle (agreed plan section 3).
 *
 * The output size comes from the paper: Letter at 300 ppi is 2550 x 3300. When the sheet's own proportions ([trueAspect],
 * the tilt taken out) are more than 12% away from the chosen paper it is not that paper (a leaflet, a receipt, a card) and
 * keeps its own shape and photographed size instead of being stretched. Sampling is bilinear, from the destination back
 * into the photo, so every output pixel is computed once.
 */
object Straighten {
    const val PPI = 300

    data class Size(val w: Int, val h: Int, val ppi: Int)

    /**
     * The sheet's real width over height, from its corners in a [pw] x [ph] photo. A tilted sheet is foreshortened by up to
     * about a fifth; with the camera's focal length known (0.605 of the photo's diagonal: the Palma's 3.51 mm lens over its 5.8 mm sensor) the
     * corners give back the sides' true directions and lengths.
     */
    fun trueAspect(quad: Quad, pw: Int, ph: Int): Double {
        val f = 0.605 * kotlin.math.hypot(pw.toDouble(), ph.toDouble()); val c = Pt(pw / 2.0, ph / 2.0)
        val q = Quad(quad.tl - c, quad.tr - c, quad.br - c, quad.bl - c)
        val m = Homography.between(Quad(Pt(0.0, 0.0), Pt(1.0, 0.0), Pt(1.0, 1.0), Pt(0.0, 1.0)), q).m
        fun len(a: Double, b: Double, d: Double) = kotlin.math.sqrt((a * a + b * b) / (f * f) + d * d)
        return len(m[0], m[3], m[6]) / len(m[1], m[4], m[7])
    }

    /** The straightened page's size for [quad] in a [pw] x [ph] photo. */
    fun outputSize(quad: Quad, paper: Paper, pw: Int, ph: Int, ppi: Int = PPI): Size {
        val aspect = trueAspect(quad, pw, ph)
        // the photographed size with the true shape: the longer side as seen, the other from it
        val (mw, mh) = quad.sideLengths(); val sh = max(mh, mw / aspect); val sw = sh * aspect
        if (paper == Paper.LETTER || paper == Paper.A4) {
            val pa = paper.wIn / paper.hIn
            if (abs(aspect / pa - 1) <= 0.12) return Size((paper.wIn * ppi).roundToInt(), (paper.hIn * ppi).roundToInt(), ppi)
            // not this paper at all (a receipt, a card): its own photographed size, never stretched up to the paper's
            // width (a receipt enlarged to Letter width read 3.50 as 3.59)
        }
        if (paper == Paper.RECEIPT) {
            val w = (paper.wIn * ppi).roundToInt()
            return Size(w, max(1, (w / aspect).roundToInt()), ppi)
        }
        // FREE: the photographed size, capped at 3300 px on the long side
        val f = minOf(1.0, 3300.0 / max(sw, sh))
        return Size(max(1, (sw * f).roundToInt()), max(1, (sh * f).roundToInt()), ppi)
    }

    /** [src] cut along [quad] and flattened to [size]. Rows can be produced in parts with [rows] for low memory. */
    fun warp(src: Gray, quad: Quad, size: Size, rows: IntRange = 0 until size.h): Gray {
        val dst = Quad.full(size.w, size.h)
        val hm = Homography.between(dst, quad)
        val out = Gray(size.w, rows.last - rows.first + 1)
        // the map's numerators and denominator are linear in x along a row, so each pixel costs three additions and two
        // divisions; no objects are made per pixel (on the device's runtime they are not optimised away)
        val m = hm.m; val sw = src.w; val sh = src.h; val spx = src.px
        val maxX = (sw - 1).toDouble(); val maxY = (sh - 1).toDouble()
        for (y in rows) {
            val oy = (y - rows.first) * size.w
            var nu = m[1] * y + m[2]; var nv = m[4] * y + m[5]; var d = m[7] * y + 1.0
            for (x in 0 until size.w) {
                var fx = nu / d; var fy = nv / d
                if (fx < 0) fx = 0.0 else if (fx > maxX) fx = maxX
                if (fy < 0) fy = 0.0 else if (fy > maxY) fy = maxY
                val x0 = fx.toInt(); val y0 = fy.toInt()
                val x1 = if (x0 + 1 < sw) x0 + 1 else x0; val y1 = if (y0 + 1 < sh) y0 + 1 else y0
                val ax = fx - x0; val ay = fy - y0
                val r0 = y0 * sw; val r1 = y1 * sw
                val top = (spx[r0 + x0].toInt() and 0xFF) * (1 - ax) + (spx[r0 + x1].toInt() and 0xFF) * ax
                val bot = (spx[r1 + x0].toInt() and 0xFF) * (1 - ax) + (spx[r1 + x1].toInt() and 0xFF) * ax
                out.px[oy + x] = (top * (1 - ay) + bot * ay + 0.5).toInt().toByte()
                nu += m[0]; nv += m[3]; d += m[6]
            }
        }
        return out
    }
}

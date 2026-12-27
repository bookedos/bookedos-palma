// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** A photographed page must come out looking scanned (2026-12-26: a shadow, print showing through and a stretched leaflet did not). */
class CleanPageTest {
    private val w = 1700; private val h = 2200
    private fun Gray.box(x0: Int, y0: Int, x1: Int, y1: Int, v: Int) { for (y in y0 until y1) for (x in x0 until x1) this[x, y] = v }
    private fun Gray.mean(x0: Int, y0: Int, x1: Int, y1: Int): Double { var s = 0L; for (y in y0 until y1) for (x in x0 until x1) s += this[x, y]; return s.toDouble() / ((x1 - x0) * (y1 - y0)) }

    /** White paper with a grey panel, print, show-through, a soft shadow over the right, a dark thing on a corner and a line along the left edge. */
    private fun shot(): Gray {
        val g = Gray(w, h); g.px.fill(255.toByte())
        g.box(200, 1500, 900, 1900, 190)                                             // the panel
        for (k in 0 until 20) g.box(200, 300 + k * 50, 1500, 306 + k * 50, 40)       // print
        for (k in 0 until 20) g.box(200, 325 + k * 50, 1500, 331 + k * 50, 232)      // the other side showing through
        for (y in 0 until h) for (x in 0 until w) {
            val shade = 1 - 0.55 * ((x - 1000) / 400.0).coerceIn(0.0, 1.0)
            g[x, y] = (g[x, y] * 0.8 * shade).toInt()
        }
        for (y in 0 until 150) for (x in w - 150 + y until w) g[x, y] = 12
        g.box(8, 100, 12, 2100, 60)
        return g
    }

    @Test fun paperIsWhiteAndPrintIsBlack() {
        val c = Looks.gray(shot())
        assertTrue("shadow left", c.mean(1450, 1400, 1650, 2100) > 253)
        assertTrue("show-through left", c.mean(300, 326, 1400, 330) > 250)
        assertTrue("print faded", c.mean(300, 301, 1400, 305) < 25)
        assertTrue("dark corner left", c.mean(w - 140, 0, w, 100) > 250)
        assertTrue("edge line left", c.mean(0, 100, 20, 2100) > 253)
        val panel = c.mean(300, 1550, 800, 1850)
        assertTrue("panel lost its grey: $panel", panel in 120.0..225.0)
    }

    /** The pages grid cleans a quarter-size page: the shadow and the dark corner must go there too. */
    @Test fun smallPagesComeOutCleanToo() {
        val c = Looks.gray(shot().downscale(h / 3)); val k = c.w.toDouble() / w
        fun mean(x0: Int, y0: Int, x1: Int, y1: Int) = c.mean((x0 * k).toInt(), (y0 * k).toInt(), (x1 * k).toInt(), (y1 * k).toInt())
        assertTrue("shadow left", mean(1450, 1400, 1650, 2100) > 253)
        assertTrue("dark corner left", mean(w - 140, 0, w, 100) > 250)
        val panel = mean(300, 1550, 800, 1850); assertTrue("panel lost its grey: $panel", panel in 120.0..225.0)
    }

    /** A leaflet keeps its shape on the Letter setting; a tilted Letter sheet is still Letter. Corners come from a real tilt. */
    @Test fun shapeIsTheSheetsOwn() {
        val pw = 3456; val ph = 4608; val f = 0.605 * Math.hypot(pw.toDouble(), ph.toDouble())
        fun seen(wIn: Double, hIn: Double, tilt: Double): Quad {
            val t = Math.toRadians(tilt); val far = 13.0
            fun p(x: Double, y: Double): Pt { val z = far + y * Math.sin(t); return Pt(pw / 2 + f * x / z, ph / 2 + f * y * Math.cos(t) / z) }
            return Quad(p(-wIn / 2, -hIn / 2), p(wIn / 2, -hIn / 2), p(wIn / 2, hIn / 2), p(-wIn / 2, hIn / 2))
        }
        for (tilt in listOf(0.0, 15.0, 30.0)) {
            val leaflet = Straighten.outputSize(seen(3.7, 7.0, tilt), Paper.LETTER, pw, ph)
            assertTrue("$tilt: $leaflet", abs(leaflet.w.toDouble() / leaflet.h - 3.7 / 7.0) < 0.01)
            assertEquals(Straighten.Size(2550, 3300, 300), Straighten.outputSize(seen(8.5, 11.0, tilt), Paper.LETTER, pw, ph))
        }
    }
}

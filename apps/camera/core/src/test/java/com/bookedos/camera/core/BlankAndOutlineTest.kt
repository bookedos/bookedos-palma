// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review 2026-12-02 findings 6 and 11: blank pages, and the finder picture the scan outline looks at. */
class BlankAndOutlineTest {
    /** A one-bit Letter page at 300 ppi (255 paper, 0 ink) with [specks] single dark pixels of grain. */
    private fun page(specks: Int, seed: Int = 1): Gray {
        val g = Gray(2550, 3300); g.px.fill(255.toByte())
        val r = Random(seed)
        repeat(specks) { g.px[r.nextInt(g.px.size)] = 0 }
        return g
    }

    /** A printed character stand-in: two 4 px strokes 30 px tall, like a digit at 10 pt. */
    private fun char(g: Gray, x: Int, y: Int) {
        for (yy in y until y + 30) for (xx in 0 until 4) { g.px[yy * g.w + x + xx] = 0; g.px[yy * g.w + x + 12 + xx] = 0 }
        for (xx in x until x + 16) for (yy in 0 until 4) g.px[(y + yy) * g.w + xx] = 0
    }

    @Test fun grainAloneIsBlank() = assertTrue(Looks.isBlank(page(20_000)))

    @Test fun aShortNumberIsNotBlank() {
        val g = page(5_000)
        for (i in 0 until 5) char(g, 1200 + i * 22, 1600)
        // under the old ink share (0.2%) this page counted as blank and was never read
        assertTrue(Looks.inkFraction(g) < Looks.BLANK_INK)
        assertFalse(Looks.isBlank(g))
    }

    @Test fun aNumberNearTheEdgeIsNotBlank() {
        val g = page(5_000)
        for (i in 0 until 4) char(g, 40 + i * 22, 3300 - 80)   // inside the old 3% margin (76 px), outside the 1% rim
        assertFalse(Looks.isBlank(g))
    }

    @Test fun finderLumaIsTheFinderPictureAtAStep() {
        val w = 1280; val h = 960
        val y = ByteArray(w * h) { i -> ((i % w) * 255 / w).toByte() }
        val d = FinderDither(824, 1098)
        d.render(y, w, 1, 0, 0, w, h, 90, ByteArray(824 * 1098))
        val g = d.luma(y, 4); assertNotNull(g); g!!
        assertEquals(206, g.w); assertEquals(274, g.h)
        // turned 90 degrees: the sensor's left-to-right ramp runs top to bottom on the screen
        assertTrue(g[100, 10] < g[100, 260])
    }

    /**
     * The finder outline looks at the finder picture itself (824 x 1098): the photographed test pages are found there
     * too, with corners within 4% of the page's diagonal (the outline only has to show where the page is). Measured
     * 2026-12-02: 19 of 20 here, but only 13 of 20 at a quarter of that size, so the outline is never looked for smaller.
     */
    @Test fun pagesAreFoundAtFinderSize() {
        var found = 0; var total = 0
        for (page in TestPages.all()) for (seed in 1..2) {
            val photo = TestPages.photograph(page.img, seed * 17 + page.kind.ordinal)
            val small = photo.img.downscale(1098)
            val f = photo.img.w.toDouble() / small.w
            val q = PaperDetector.detect(small)?.quad?.scaled(f)
            val diag = kotlin.math.hypot(photo.corners.sideLengths().first, photo.corners.sideLengths().second)
            total++
            println("outline ${page.kind} $seed: " + (if (q == null) "none" else "%.3f".format(photo.corners.points.zip(q.points).maxOf { (a, b) -> a.dist(b) } / diag)))
            if (q != null && photo.corners.points.zip(q.points).maxOf { (a, b) -> a.dist(b) } / diag <= 0.04) found++
        }
        println("finder-size outline: $found of $total pages")
        assertTrue("finder-size outline found $found of $total", found >= total * 9 / 10)
    }
}

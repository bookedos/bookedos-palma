// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FinderDitherTest {
    /** A 1280 x 960 sensor picture whose left half is black and right half white, landscape, sensor turned 90. */
    private fun halves(): ByteArray = ByteArray(1280 * 960) { i -> if (i % 1280 < 640) 0 else 255.toByte() }

    @Test fun rotationPutsTheSensorsLeftAtTheTop() {
        // with the sensor mounted at 90 degrees, the sensor's left edge is the top of the upright picture
        val d = FinderDither(96, 128); val out = ByteArray(96 * 128)
        d.render(halves(), 1280, 1, 0, 0, 1280, 960, 90, out)
        val topInk = (0 until 96).count { out[2 * 96 + it] == 255.toByte() }
        val bottomInk = (0 until 96).count { out[125 * 96 + it] == 255.toByte() }
        assertEquals(96, topInk); assertEquals(0, bottomInk)
    }

    @Test fun aStillNoisyGreyBarelyFlickers() {
        // ISO-like noise of +-6 levels on mid grey: under 1% of pixels change between frames (the 11-20 gate)
        val d = FinderDither(412, 550); val out = ByteArray(412 * 550); val before = ByteArray(out.size)
        val rnd = Random(3)
        var changed = 0L; var total = 0L
        repeat(10) { f ->
            val src = ByteArray(1280 * 960) { (128 + rnd.nextInt(-6, 7)).toByte() }
            d.render(src, 1280, 1, 0, 0, 1280, 960, 90, out)
            if (f > 0) { for (i in out.indices) if (out[i] != before[i]) changed++; total += out.size }
            System.arraycopy(out, 0, before, 0, out.size)
        }
        assertTrue("changed ${100.0 * changed / total}% per frame", changed.toDouble() / total < 0.01)
    }

    @Test fun greyLevelsKeepTheirShare() {
        val d = FinderDither(64, 64); val out = ByteArray(64 * 64)
        for ((level, inkShare) in listOf(0 to 1.0, 255 to 0.0)) {
            d.render(ByteArray(1280 * 960) { level.toByte() }, 1280, 1, 0, 0, 1280, 960, 0, out)
            assertEquals(inkShare, out.count { it == 255.toByte() } / 4096.0, 0.001)
        }
        d.render(ByteArray(1280 * 960) { 128.toByte() }, 1280, 1, 0, 0, 1280, 960, 0, out)
        val mid = out.count { it == 255.toByte() } / 4096.0
        assertTrue("mid grey ink share $mid", mid in 0.3..0.7)
    }

    @Test fun tapMapsBackToTheSensor() {
        val d = FinderDither(824, 1099)
        // the top-centre of the upright finder is the sensor's left-centre when mounted at 90
        val p = d.toSensor(412.0, 0.0, 1280, 960, 90)
        assertEquals(0.0, p.x, 0.02); assertEquals(0.5, p.y, 0.02)
    }

    @Test fun movingGreysKeepShadesHoldAgainstNoiseAndLeaveNothingBehind() {
        val d = FinderDither(4, 4); d.grey = true; d.moving = true; val out = ByteArray(16)
        fun ink(v: Int): Int { d.render(ByteArray(16) { v.toByte() }, 4, 1, 0, 0, 4, 4, 0, out); return out[0].toInt() and 0xFF }
        assertEquals(0, ink(240)); assertEquals(255, ink(5))          // light grey is paper, near black is ink
        val mid = ink(120); assertTrue(mid in 90..170)                 // a shade, not black or white
        assertEquals(mid, ink(123)); assertEquals(mid, ink(117))       // sensor noise changes nothing
        assertTrue(ink(150) < mid - FinderDither.GREY_BAND)            // a real change does
        assertEquals(255, ink(0)); assertEquals(0, ink(255))
    }
}

// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import com.bookedos.camera.core.SteadyWatch.Say
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.random.Random

/** The finder's still or moving, on a photographed test page seen through a window that shakes, pans or stays. */
class SteadyWatchTest {
    private val photo = TestPages.photograph(TestPages.make(TestPages.Kind.PROSE12).img, 3).img.downscale(1536)   // 1152 x 1536
    private val w = 1280 - 320; private val h = 720
    private val dither = FinderDither(540, 720)
    private val rnd = Random(5)

    /** The frame seen at ([ox], [oy]) with the sensor's noise and [light] added, as the camera gives it. */
    private fun frame(ox: Int, oy: Int, light: Int = 0): ByteArray {
        val fw = 960; val fh = 1280; val out = ByteArray(fw * fh)
        for (y in 0 until fh) for (x in 0 until fw) out[y * fw + x] = Gray.clamp255(photo[(ox + x).coerceIn(0, photo.w - 1), (oy + y).coerceIn(0, photo.h - 1)] + light + rnd.nextInt(-6, 7)).toByte()
        return out
    }
    private fun grid(ox: Int, oy: Int, light: Int = 0): SteadyWatch.Grid {
        val f = frame(ox, oy, light); dither.render(f, 960, 1, 0, 0, 960, 1280, 0, ByteArray(540 * 720)); return dither.grid(f)!!
    }

    @Test fun shakingHandsHoldAPanDoesNot() {
        val s = SteadyWatch(); var t = 0L; val said = ArrayList<Say>()
        // a pan: 14 px a frame at 12 frames a second (a slow one)
        for (i in 0 until 14) { said += s.feed(grid(i * 14, 100), t); t += 80 }
        assertTrue("$said", said.all { it == Say.MOVING })
        // then a hand holding it: 4 px of shake, the exposure creeping
        said.clear()
        for (i in 0 until 24) { said += s.feed(grid(182 + (4 * sin(i * 0.9)).toInt(), 100 + (3 * sin(i * 1.7)).toInt(), i / 3), t); t += 80 }
        assertEquals("$said", 1, said.count { it == Say.HOLD }); assertTrue("$said", said.indexOf(Say.HOLD) in 12..16)
        assertTrue("$said", said.drop(said.indexOf(Say.HOLD) + 1).none { it == Say.MOVING })
        // and moving on is seen within a few frames
        said.clear()
        for (i in 1..8) { said += s.feed(grid(182 - i * 14, 100), t); t += 80 }
        assertTrue("$said", said.indexOf(Say.MOVING) in 0..6)
    }

    @Test fun focusArrivingIsShown() {
        val s = SteadyWatch(); val g = grid(100, 100); val soft = SteadyWatch.Grid(g.cells, g.sharp * 0.4f); var t = 0L
        val said = ArrayList<Say>()
        for (i in 0 until 16) { said += s.feed(soft, t); t += 80 }
        assertTrue(Say.HOLD in said); said.clear()
        for (i in 0 until 18) { said += s.feed(g, t); t += 80 }
        assertEquals("$said", 1, said.count { it == Say.AGAIN })
    }
}

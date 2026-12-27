// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Tells the finder when the camera is held still (2026-12-26). The fast two-tone waveform leaves a little of every frame
 * behind, and only a slow clean takes it away; the moment someone stops to frame a page is when that clean can run. So: a
 * coarse grid of the picture's brightness, compared over time. Hand shake moves the grid very little; a pan, or a page put
 * down, moves it a lot. Exposure drifting is taken out, and the differences are relative to the scene's own contrast.
 */
class SteadyWatch {
    enum class Say { MOVING, HOLD, HELD, AGAIN }

    /** The picture as [Grid] cells of mean brightness, with how sharp it is (focus still arriving counts as movement). */
    class Grid(val cells: FloatArray, val sharp: Float)

    var held = false; private set
    private var ref: Grid? = null; private var refAt = 0L
    private var still: Grid? = null
    private var off = 0

    fun reset() { held = false; ref = null; still = null; off = 0 }

    /**
     * One frame at [now] ms. MOVING: show it. HOLD: it has just become still, show this one clean and stop. HELD: still,
     * show nothing. AGAIN: still, but no longer quite what is shown (a slow drift, focus arrived): show this one, gently.
     */
    fun feed(g: Grid, now: Long): Say {
        val r = ref
        if (r == null || r.cells.size != g.cells.size || apart(r, g) > ENTER || blur(r, g) > FOCUS) { ref = g; refAt = now }
        val calm = now - refAt >= STEADY_MS
        if (!held) {
            if (!calm) return Say.MOVING
            held = true; still = g; off = 0
            return Say.HOLD
        }
        val s = still!!; val d = apart(s, g)
        off = if (d > LEAVE) off + 1 else 0
        if (off >= 2) { held = false; ref = g; refAt = now; return Say.MOVING }
        if (off == 0 && calm && (d > ENTER || blur(s, g) > FOCUS)) { still = g; refAt = now; return Say.AGAIN }
        return Say.HELD
    }

    companion object {
        const val STEADY_MS = 1000L
        /** Mean change of a cell over the scene's contrast: under [ENTER] is a hand holding still, over [LEAVE] a new view. */
        const val ENTER = 0.07f
        const val LEAVE = 0.16f
        const val FOCUS = 0.25f

        fun apart(a: Grid, b: Grid): Float {
            val n = a.cells.size; var ma = 0f; var mb = 0f
            for (i in 0 until n) { ma += a.cells[i]; mb += b.cells[i] }
            ma /= n; mb /= n
            var d = 0f; var v = 0f
            for (i in 0 until n) { d += abs((a.cells[i] - ma) - (b.cells[i] - mb)); val x = a.cells[i] - ma; v += x * x }
            return d / n / max(12f, sqrt(v / n))
        }

        fun blur(a: Grid, b: Grid): Float = abs(a.sharp - b.sharp) / max(1.5f, max(a.sharp, b.sharp))
    }
}

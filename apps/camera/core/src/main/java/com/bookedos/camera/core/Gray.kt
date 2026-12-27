// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * An 8-bit luminance plane, row-major, no padding. Every scan step works on these instead of 32-bit colour bitmaps: a
 * Letter page at 300 ppi is 8.4 MB here and 33.7 MB as ARGB, and the photo itself is never held as one ARGB bitmap.
 */
class Gray(val w: Int, val h: Int, val px: ByteArray = ByteArray(w * h)) {
    init { require(w > 0 && h > 0 && px.size == w * h) { "plane ${w}x$h with ${px.size} bytes" } }

    operator fun get(x: Int, y: Int): Int = px[y * w + x].toInt() and 0xFF
    operator fun set(x: Int, y: Int, v: Int) { px[y * w + x] = clamp255(v).toByte() }

    /** The value at a real position, bilinear; outside the plane the nearest edge pixel. */
    fun sample(fx: Double, fy: Double): Int {
        val x = fx.coerceIn(0.0, (w - 1).toDouble()); val y = fy.coerceIn(0.0, (h - 1).toDouble())
        val x0 = x.toInt(); val y0 = y.toInt(); val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val ax = x - x0; val ay = y - y0
        val top = this[x0, y0] * (1 - ax) + this[x1, y0] * ax
        val bot = this[x0, y1] * (1 - ax) + this[x1, y1] * ax
        return (top * (1 - ay) + bot * ay).roundToInt()
    }

    /** Area-averaged copy no longer than [longSide] on its long edge (this plane itself when it is already short enough). */
    fun downscale(longSide: Int): Gray {
        val f = max(w, h).toDouble() / longSide
        if (f <= 1.0) return this
        val nw = max(1, (w / f).roundToInt()); val nh = max(1, (h / f).roundToInt())
        val out = Gray(nw, nh)
        for (y in 0 until nh) {
            val sy0 = (y * h / nh); val sy1 = max(sy0 + 1, (y + 1) * h / nh)
            for (x in 0 until nw) {
                val sx0 = (x * w / nw); val sx1 = max(sx0 + 1, (x + 1) * w / nw)
                var sum = 0L
                for (sy in sy0 until sy1) { val row = sy * w; for (sx in sx0 until sx1) sum += px[row + sx].toInt() and 0xFF }
                out.px[y * nw + x] = (sum / ((sy1 - sy0) * (sx1 - sx0))).toInt().toByte()
            }
        }
        return out
    }

    /** Box blur of radius [r] (separable, two passes), the same size. */
    fun boxBlur(r: Int): Gray {
        if (r <= 0) return Gray(w, h, px.copyOf())
        val tmp = IntArray(w * h); val out = Gray(w, h); val n = 2 * r + 1
        for (y in 0 until h) {
            var s = 0; val row = y * w
            for (i in -r..r) s += this[i.coerceIn(0, w - 1), y]
            for (x in 0 until w) {
                tmp[row + x] = s
                s += this[min(x + r + 1, w - 1), y] - this[max(x - r, 0), y]
            }
        }
        for (x in 0 until w) {
            var s = 0
            for (i in -r..r) s += tmp[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out.px[y * w + x] = (s / (n * n)).toByte()
                s += tmp[min(y + r + 1, h - 1) * w + x] - tmp[max(y - r, 0) * w + x]
            }
        }
        return out
    }

    /** A quarter turn clockwise ([turns] = 1), half (2) or anticlockwise (3). */
    fun rotate(turns: Int): Gray {
        val t = ((turns % 4) + 4) % 4
        if (t == 0) return Gray(w, h, px.copyOf())
        val out = if (t == 2) Gray(w, h) else Gray(h, w)
        for (y in 0 until h) for (x in 0 until w) {
            val v = px[y * w + x]
            when (t) {
                1 -> out.px[x * h + (h - 1 - y)] = v
                2 -> out.px[(h - 1 - y) * w + (w - 1 - x)] = v
                else -> out.px[(w - 1 - x) * h + y] = v
            }
        }
        return out
    }

    companion object {
        fun clamp255(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

        /** Luminance (BT.601 weights) from packed ARGB pixels. */
        fun fromArgb(w: Int, h: Int, argb: IntArray): Gray {
            val g = Gray(w, h)
            for (i in 0 until w * h) {
                val c = argb[i]
                g.px[i] = ((((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8).toByte()
            }
            return g
        }
    }
}

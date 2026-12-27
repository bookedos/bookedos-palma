// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The live finder for the e-ink glass (the 11-20 plan section 4, kept by the 2026-11-29 plan): the camera's luminance
 * plane turned upright, sampled down to the finder box, put through a fixed tone curve, and dithered to pure black and
 * white with a threshold map anchored to the screen, so a still scene gives the same pixels every frame. A deadband
 * keeps a pixel's last value while its tone is within [band] of its threshold, so sensor noise does not make the glass
 * shimmer. No per-frame auto levels: the finder shows the real exposure.
 *
 * [render] writes one byte per finder pixel: 255 = ink (black), 0 = paper. The map from finder pixels to source bytes
 * is built once per geometry, so a frame is one table lookup, one tone lookup and one compare per pixel.
 */
class FinderDither(val outW: Int, val outH: Int, private val band: Int = 5) {   // 10 until 2026-12-26: a moving edge left pixels of the last frame behind
    /** Greys instead of the ordered dither, for a daemon that sends the finder in the panel's own dithering (2026-12-02). */
    @Volatile var grey = false
    /** The greys of a moving finder: the contrast a video gets (light grey is paper), and the deadband against sensor noise. */
    @Volatile var moving = false
    /** Test: every pixel read this many source bytes further on, round the end (a pan without moving the camera). */
    @Volatile var shift = 0; private set
    fun slide(to: Int, n: Int) { shift = to; slid = if (to == 0) IntArray(0) else IntArray(map.size) { (map[it] + to) % n } }
    private var map = IntArray(0)
    private var key = ""
    private val prev = ByteArray(outW * outH)
    private val shown = IntArray(outW * outH)
    private val lively = IntArray(256) { v -> (1.25 * 255 * (v / 255.0).pow(0.85) - 38.75).roundToInt().coerceIn(0, 255) }   // slope 1.25, white from 235: the daemon's look for pictures
    private val thr = IntArray(outW * outH)
    private val tone = IntArray(256) { v -> (255 * (v / 255.0).pow(0.85)).roundToInt() }   // a little lift in the shadows

    init {
        // 8 x 8 Bayer matrix, anchored at the finder's own top-left (fixed on screen)
        val b = intArrayOf(0, 32, 8, 40, 2, 34, 10, 42, 48, 16, 56, 24, 50, 18, 58, 26, 12, 44, 4, 36, 14, 46, 6, 38, 60, 28, 52, 20, 62, 30, 54, 22,
            3, 35, 11, 43, 1, 33, 9, 41, 51, 19, 59, 27, 49, 17, 57, 25, 15, 47, 7, 39, 13, 45, 5, 37, 63, 31, 55, 23, 61, 29, 53, 21)
        for (y in 0 until outH) for (x in 0 until outW) thr[y * outW + x] = (b[(y and 7) * 8 + (x and 7)] * 4 + 2)
    }

    private var slid = IntArray(0)

    /** Makes the pixel map for this geometry; false when it had to be made (the first frame, or a turn). */
    fun ready(rowStride: Int, pixelStride: Int, cropL: Int, cropT: Int, cropW: Int, cropH: Int, rotation: Int): Boolean {
        val k = "$rowStride/$pixelStride/$cropL/$cropT/$cropW/$cropH/$rotation"
        if (k == key) return true
        build(rowStride, pixelStride, cropL, cropT, cropW, cropH, rotation); key = k; prev.fill(0)
        return false
    }

    /**
     * The source plane: [rowStride] bytes per row, [pixelStride] bytes per pixel, the usable picture [cropW] x [cropH] at
     * ([cropL], [cropT]); [rotation] clockwise degrees (0, 90, 180, 270) that turn the picture upright on the screen.
     * The picture is scaled to fill the finder (cropping the longer side, centred).
     */
    fun render(y: ByteArray, rowStride: Int, pixelStride: Int, cropL: Int, cropT: Int, cropW: Int, cropH: Int, rotation: Int, out: ByteArray) {
        ready(rowStride, pixelStride, cropL, cropT, cropW, cropH, rotation)
        val m = if (shift != 0 && slid.size == map.size) slid else map; val t = thr; val p = prev; val tn = tone; val bnd = band
        if (grey) {   // the panel dithers (the Palma's video path, flag 0x2000): hand it the tone as ink, 0 paper .. 255 black
            if (!moving) { for (i in 0 until outW * outH) out[i] = (255 - tn[y[m[i]].toInt() and 0xFF]).toByte(); return }
            val s = shown; val lv = lively
            for (i in 0 until outW * outH) {
                val v = lv[y[m[i]].toInt() and 0xFF]; val d = v - s[i]
                if (d > GREY_BAND || d < -GREY_BAND || v == 0 || v == 255) s[i] = v
                out[i] = (255 - s[i]).toByte()
            }
            return
        }
        for (i in 0 until outW * outH) {
            val v = tn[y[m[i]].toInt() and 0xFF]
            val th = t[i]
            // near black and near white the deadband would hold a stale pixel against a threshold it can never cross
            val ink: Byte = if (v < th - bnd || v <= bnd) 255.toByte() else if (v > th + bnd || v >= 255 - bnd) 0 else p[i]
            p[i] = ink; out[i] = ink
        }
    }

    companion object { const val GREY_BAND = 8 }

    private fun build(rowStride: Int, pixelStride: Int, cropL: Int, cropT: Int, cropW: Int, cropH: Int, rotation: Int) {
        // the upright picture's size
        val upW = if (rotation % 180 == 0) cropW else cropH; val upH = if (rotation % 180 == 0) cropH else cropW
        val scale = max(outW.toDouble() / upW, outH.toDouble() / upH)   // fill, crop the rest
        val offX = (upW * scale - outW) / 2; val offY = (upH * scale - outH) / 2
        val mm = IntArray(outW * outH)
        for (oy in 0 until outH) for (ox in 0 until outW) {
            val ux = min(upW - 1, ((ox + 0.5 + offX) / scale).toInt()); val uy = min(upH - 1, ((oy + 0.5 + offY) / scale).toInt())
            val sx: Int; val sy: Int
            when (rotation) {   // upright (ux, uy) back to the sensor picture
                90 -> { sx = uy; sy = cropH - 1 - ux }
                180 -> { sx = cropW - 1 - ux; sy = cropH - 1 - uy }
                270 -> { sx = cropW - 1 - uy; sy = ux }
                else -> { sx = ux; sy = uy }
            }
            mm[oy * outW + ox] = (cropT + sy) * rowStride + (cropL + sx) * pixelStride
        }
        map = mm
    }

    /**
     * The last frame given to [render], upright and as the finder shows it, at one pixel in [step] each way (the scan
     * outline looks for the paper in it, so a corner it finds is a finder position times [step]). Null before the first
     * frame.
     */
    fun luma(y: ByteArray, step: Int): Gray? {
        val m = map
        if (m.size != outW * outH) return null
        val w = outW / step; val h = outH / step
        val g = Gray(w, h)
        for (oy in 0 until h) { val row = oy * step * outW; for (ox in 0 until w) g.px[oy * w + ox] = y[m[row + ox * step]] }
        return g
    }

    /** The last frame given to [render] as SteadyWatch's grid: 18 cells across, each the mean of a few dozen pixels. */
    fun grid(y: ByteArray): SteadyWatch.Grid? {
        val m = if (shift != 0 && slid.size == map.size) slid else map
        if (m.size != outW * outH) return null
        val cols = 18; val rows = max(1, outH * cols / outW)
        val sum = IntArray(cols * rows); val n = IntArray(cols * rows); var edge = 0L; var e = 0
        var oy = 2
        while (oy < outH) {
            val cy = oy * rows / outH; val row = oy * outW; var ox = 2
            while (ox < outW - 2) {
                val v = y[m[row + ox]].toInt() and 0xFF; val c = cy * cols + ox * cols / outW
                sum[c] += v; n[c]++
                edge += kotlin.math.abs(v - (y[m[row + ox + 2]].toInt() and 0xFF)); e++
                ox += 6
            }
            oy += 6
        }
        return SteadyWatch.Grid(FloatArray(cols * rows) { if (n[it] == 0) 0f else sum[it].toFloat() / n[it] }, edge.toFloat() / max(1, e))
    }

    /** Where a finder pixel falls in the sensor picture's crop, 0..1 each way: for tap-to-focus. */
    fun toSensor(fx: Double, fy: Double, cropW: Int, cropH: Int, rotation: Int): Pt {
        val upW = if (rotation % 180 == 0) cropW else cropH; val upH = if (rotation % 180 == 0) cropH else cropW
        val scale = max(outW.toDouble() / upW, outH.toDouble() / upH)
        val ux = (fx + (upW * scale - outW) / 2) / scale / upW; val uy = (fy + (upH * scale - outH) / 2) / scale / upH
        return when (rotation) {
            90 -> Pt(uy, 1 - ux); 180 -> Pt(1 - ux, 1 - uy); 270 -> Pt(1 - uy, ux); else -> Pt(ux, uy)
        }
    }
}

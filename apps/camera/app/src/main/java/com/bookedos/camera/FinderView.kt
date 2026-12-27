// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.bookedos.camera.core.FinderDither
import com.bookedos.camera.core.Gray
import com.bookedos.camera.core.Quad
import com.bookedos.camera.core.SteadyWatch
import java.nio.ByteBuffer

/**
 * The live finder: the camera's luminance dithered to black and white (FinderDither) and drawn as black ink on white
 * paper from an 8-bit alpha bitmap (0.9 MB a frame instead of 3.6 MB of colour). At most [MAX_FPS] frames are
 * published a second, the newest only; a frame that arrives while the last is still being drawn is dropped. The focus
 * box and, in Scan, the outline of the page found in the picture are drawn into the same picture, so the glass gets one
 * change per frame.
 *
 * While it moves the glass is driven in its fast two-tone waveform, which leaves a trace of every frame. Held still
 * (SteadyWatch), the frames stop and the picture is drawn once in greys and painted clean ([onHold]); it moves again as
 * soon as the view does (2026-12-26).
 */
class FinderView(ctx: Context, private val onTap: (Double, Double) -> Unit) : View(ctx) {
    private var dither: FinderDither? = null
    private var bmp: Bitmap? = null
    private var buf = ByteArray(0)
    private val ink = Paint().apply { color = Color.BLACK }
    private var lastPublish = 0L
    @Volatile private var drawing = false
    private var focusX = -1f; private var focusY = -1f
    var frozen = false
        set(v) { val was = field; field = v; if (v) { synchronized(this) { steady.reset(); held = false } } else if (was) fresh = true; if (v) invalidate() }   // let go: the next frame draws, with its clean
    var message: String? = null
        set(v) { if (field != v) { field = v; if (!fresh || v != null) invalidate() } }
    /** Scan: the page's outline in finder pixels (null: none found), and the line under the picture that says so. */
    var outline: Quad? = null
        set(v) { if (field != v) { val shown = (field == null) != (v == null); field = v; if (!held) invalidate() else if (shown) onHold(false) } }
    var hint: String? = null
        set(v) { if (field != v) { field = v; redraw() } }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 14f; strokeJoin = Paint.Join.ROUND }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 6f; strokeJoin = Paint.Join.ROUND }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 34f; textAlign = Paint.Align.CENTER }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 44f; textAlign = Paint.Align.CENTER }
    private val box = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val boxPaper = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 8f }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (w <= 0 || h <= 0) return
        synchronized(this) {
            dither = FinderDither(w, h); fresh = true; buf = ByteArray(w * h)
            bmp?.recycle(); bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        }
    }

    /**
     * A moving finder goes out in greys and the display makes them, as it does a video's: our own dots danced (2026-12-27).
     * The first picture, after a still one or on opening, is dots, painted once in the quality waveform ([onStart]), and so are
     * the frames for [DOTS_MS] after it: the fast drive starts from clean black and white, it cannot clear greys. Test switch: am start ... --ez finder_grey true|false.
     */
    @Volatile var grey = true
    @Volatile private var fresh = true
    private var dotsUntil = 0L
    private var waitUntil = 0L
    /** The first picture of a moving finder is ready: ask for it to be painted properly, then [invalidate]. No frame follows until it has landed. Always with the flash: without it the still picture stayed as a ghost under everything that moved after (2026-12-27). Any thread. */
    var onStart: () -> Unit = {}
    /** Nothing moves in it now: held still, paused, or waiting for its first frame. */
    val still: Boolean get() = held || frozen || fresh
    /** Paused or stopped, and running again: nothing is drawn until the first frame, which takes the message away with it. */
    fun restart() { synchronized(this) { frozen = false; message = null } }

    private val steady = SteadyWatch()
    /** Still: no frame is drawn until the view moves. */
    @Volatile private var held = false
    /** The still picture is ready to be drawn: ask for it to be painted, clean or gently, then [invalidate]. Any thread. */
    var onHold: (clean: Boolean) -> Unit = {}
    /** Test switch: the picture slides this many source rows a frame for 4 s and rests for 4 s, as someone framing does (am start ... --ei finder_pan 6). */
    var pan = 0
        set(v) { field = v; synchronized(this) { dither?.slide(0, 1) } }
    /** Test: a picture shown in place of the camera's while [pan] is on (its own size, as the sensor gives it). */
    @Volatile var testFrame: ByteArray? = null
    @Volatile var holds = 0; private set

    /** From the camera thread: a new luminance frame. */
    fun offer(frame: ByteArray, stride: Int, w: Int, h: Int, rotation: Int) {
        val test = testFrame?.takeIf { pan != 0 && it.size == w * h }
        val y = test ?: frame; val rowStride = if (test != null) w else stride
        val now = SystemClock.uptimeMillis()
        if (frozen || drawing || now < waitUntil || now - lastPublish < 1000 / maxFps - 6) return   // 6 ms: a frame that comes a little early is not one too many
        synchronized(this) {
            val d = dither ?: return; val b = bmp ?: return
            if (!d.ready(rowStride, 1, 0, 0, w, h, rotation)) steady.reset()
            if (pan != 0 && now / 4000 % 2 == 0L) d.slide((d.shift + pan * rowStride) % (rowStride * h), rowStride * h)
            val say = d.grid(y)?.let { steady.feed(it, now) } ?: SteadyWatch.Say.MOVING
            val start = fresh || (held && say == SteadyWatch.Say.MOVING)
            if (start) {   // also when the very first frame already counts as still: it is drawn as a start, the hold comes after
                fresh = false; held = false; steady.reset()
                waitUntil = now + CLEAN_MS; dotsUntil = waitUntil + DOTS_MS
                d.grey = false; d.moving = true
                d.render(y, rowStride, 1, 0, 0, w, h, rotation, buf); b.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
                lastPublish = now; onStart(); return
            }
            held = say != SteadyWatch.Say.MOVING
            if (say == SteadyWatch.Say.HELD) return
            d.grey = held || (grey && now >= dotsUntil); d.moving = !held   // still: in greys, whole again
            d.render(y, rowStride, 1, 0, 0, w, h, rotation, buf)
            b.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
            if (held) { if (say == SteadyWatch.Say.HOLD) holds++; lastPublish = now; onHold(say == SteadyWatch.Say.HOLD); return }
        }
        lastPublish = now; drawing = true
        postInvalidate()
    }

    fun toSensor(x: Float, y: Float, w: Int, h: Int, rotation: Int) = dither?.toSensor(x.toDouble(), y.toDouble(), w, h, rotation)

    /** The last frame upright as shown, at one pixel in [step] (for the scan outline); call right after [offer]. */
    fun luma(y: ByteArray, step: Int): Gray? = synchronized(this) { dither?.luma(y, step) }

    fun clearFocusBox() { if (focusX >= 0) { focusX = -1f; redraw() } }

    /** Something over the picture changed: with the next frame, or, held still, asked for in greys. */
    private fun redraw() { if (held) onHold(false) else invalidate() }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        synchronized(this) { bmp?.let { c.drawBitmap(it, 0f, 0f, ink) } }
        if (focusX >= 0) {
            val r = width * 0.08f
            c.drawRect(focusX - r, focusY - r, focusX + r, focusY + r, boxPaper)
            c.drawRect(focusX - r, focusY - r, focusX + r, focusY + r, box)
        }
        outline?.let { q ->
            val p = android.graphics.Path().apply {
                moveTo(q.tl.x.toFloat(), q.tl.y.toFloat()); lineTo(q.tr.x.toFloat(), q.tr.y.toFloat())
                lineTo(q.br.x.toFloat(), q.br.y.toFloat()); lineTo(q.bl.x.toFloat(), q.bl.y.toFloat()); close()
            }
            c.drawPath(p, halo); c.drawPath(p, edge)
        }
        hint?.let { h ->
            val tw = hintText.measureText(h); val pad = 18f; val bottom = height - 16f
            c.drawRect(width / 2f - tw / 2 - pad, bottom - 52f, width / 2f + tw / 2 + pad, bottom, Paint().apply { color = Color.WHITE })
            c.drawRect(width / 2f - tw / 2 - pad, bottom - 52f, width / 2f + tw / 2 + pad, bottom, box)
            c.drawText(h, width / 2f, bottom - 15f, hintText)
        }
        message?.let { m ->
            val pad = 24f; val tw = text.measureText(m)
            c.drawRect(width / 2f - tw / 2 - pad, height / 2f - 60f, width / 2f + tw / 2 + pad, height / 2f + 30f, Paint().apply { color = Color.WHITE })
            c.drawRect(width / 2f - tw / 2 - pad, height / 2f - 60f, width / 2f + tw / 2 + pad, height / 2f + 30f, box)
            c.drawText(m, width / 2f, height / 2f, text)
        }
        drawing = false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            focusX = e.x; focusY = e.y; redraw()
            onTap(e.x.toDouble(), e.y.toDouble()); performClick()
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    /** Pictures a second at most (test switch: am start ... --ei finder_fps 15). */
    @Volatile var maxFps = MAX_FPS

    companion object { const val DOTS_MS = 200L; const val CLEAN_MS = 700L; const val MAX_FPS = 30 }   // the camera's own rate (2026-12-02: was 8; 15 until 2026-12-27, when the display began to follow the picture by itself)
}

// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import com.bookedos.camera.core.Pt
import com.bookedos.camera.core.Quad
import kotlin.math.hypot

/**
 * The photo fitted to the view with the page's four corners as large handles (agreed plan section 3). [corners] are in
 * the photo's own pixels (the picture shown may be a reduced copy; [photoScale] maps one to the other). A finger moves
 * the nearest handle; the outline is redrawn as it goes and the screen settles to its greys when the finger lifts.
 * A corner let go across the opposite side (an outline that crosses itself) goes back to where it was, and
 * [onChanged] is told so ([rejected] true): the screen says why instead of silently keeping the old crop.
 */
class CornerEditView(ctx: Context, private val onChanged: (rejected: Boolean) -> Unit) : View(ctx) {
    var picture: Bitmap? = null; set(v) { field = v; layoutPicture(); invalidate() }
    var photoScale = 1.0
    var corners: Quad? = null; set(v) { field = v; invalidate() }
    private val toView = Matrix(); private var s = 1f; private var ox = 0f; private var oy = 0f
    private var dragging = -1
    private var before: Quad? = null
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3 * d }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 7 * d }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3 * d }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutPicture()

    private fun layoutPicture() {
        val b = picture ?: return
        if (width == 0) return
        val m = 34 * d   // room for a whole handle and a finger beyond the photo's edge
        s = minOf((width - 2 * m) / b.width, (height - 2 * m) / b.height)
        ox = (width - b.width * s) / 2; oy = (height - b.height * s) / 2
        toView.setScale(s, s); toView.postTranslate(ox, oy)
    }

    private fun view(p: Pt) = Pt(p.x / photoScale * s + ox, p.y / photoScale * s + oy)
    private fun photo(x: Float, y: Float): Pt {
        val b = picture!!
        val px = ((x - ox) / s).coerceIn(0f, b.width - 1f); val py = ((y - oy) / s).coerceIn(0f, b.height - 1f)
        return Pt(px * photoScale, py * photoScale)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        val b = picture ?: return
        c.drawBitmap(b, toView, Paint(Paint.FILTER_BITMAP_FLAG))
        val q = corners ?: return
        val pts = q.points.map { view(it) }
        val path = Path().apply { moveTo(pts[0].x.toFloat(), pts[0].y.toFloat()); for (i in 1..3) lineTo(pts[i].x.toFloat(), pts[i].y.toFloat()); close() }
        c.drawPath(path, halo); c.drawPath(path, line)
        val r = 14 * d
        for (p in pts) { c.drawCircle(p.x.toFloat(), p.y.toFloat(), r, handleFill); c.drawCircle(p.x.toFloat(), p.y.toFloat(), r, handleRing) }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val q = corners ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pts = q.points.map { view(it) }
                val i = pts.indices.minBy { hypot(pts[it].x - e.x, pts[it].y - e.y) }
                dragging = if (hypot(pts[i].x - e.x, pts[i].y - e.y) < 48 * d) i else -1
                before = q
                return dragging >= 0
            }
            MotionEvent.ACTION_MOVE -> if (dragging >= 0) {
                val p = q.points.toMutableList(); p[dragging] = photo(e.x, e.y)
                corners = Quad(p[0], p[1], p[2], p[3])
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging >= 0) {
                dragging = -1
                val bad = corners?.isConvex() != true
                if (bad) corners = before
                onChanged(bad)
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

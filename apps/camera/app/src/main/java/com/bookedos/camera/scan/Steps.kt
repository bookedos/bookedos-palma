// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import com.bookedos.ui.Palette

/**
 * Progress as one box per page, filled as each page is done: it changes once a page, never in a sweep, which suits the
 * glass. More than 20 pages share boxes.
 */
class Steps(ctx: Context) : View(ctx) {
    var total = 1; set(v) { field = maxOf(1, v); invalidate() }
    var done = 0; set(v) { field = v; invalidate() }
    private val d = resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK; style = Paint.Style.STROKE; strokeWidth = 1.5f * d }

    override fun onDraw(c: Canvas) {
        val boxes = minOf(total, 20); val filled = done * boxes / total
        val gap = 4 * d; val w = (width - gap * (boxes - 1)) / boxes; val h = height.toFloat()
        for (i in 0 until boxes) {
            val x = i * (w + gap)
            if (i < filled) c.drawRect(x, 0f, x + w, h, ink) else c.drawRect(x + line.strokeWidth / 2, line.strokeWidth / 2, x + w - line.strokeWidth / 2, h - line.strokeWidth / 2, line)
        }
    }
}

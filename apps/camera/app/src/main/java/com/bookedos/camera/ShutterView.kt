// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import com.bookedos.ui.Palette

/** The shutter: an outlined ring with a solid centre, the Booked look (ink on paper, no greys). */
class ShutterView(ctx: Context) : View(ctx) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    init { isClickable = true; isFocusable = true }
    override fun onDraw(c: Canvas) {
        val r = minOf(width, height) / 2f
        ring.color = Palette.INK; ring.strokeWidth = r * 0.09f; dot.color = Palette.INK
        c.drawCircle(width / 2f, height / 2f, r - ring.strokeWidth, ring)
        c.drawCircle(width / 2f, height / 2f, r * (if (isPressed) 0.62f else 0.72f), dot)
    }
    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
}

// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Palette
import com.bookedos.ui.Rows
import com.bookedos.ui.Ui

/**
 * The camera's settings, a screen of its own (review 2026-12-02): over the finder they were painted in the finder's
 * fast two-tone mode; here they get the normal greys, and leaving the finder for them cleans its residue.
 */
class CameraSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        val prefs = Prefs(this)
        val root = Ui.vertical(this).apply { setBackgroundColor(Palette.PAPER) }
        Ui.insetForSystemBars(root)
        root.addView(HeaderView(this).apply { setTitle("Camera settings"); setNavigation("Back") { finish() } })
        fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val state = Ui.text(this, "", 16f, 500).apply { gravity = Gravity.CENTER; minWidth = Ui.dp(this@CameraSettingsActivity, 64f); minHeight = Ui.dp(this@CameraSettingsActivity, 36f) }
            fun show() {
                val on = get(); state.text = if (on) "On" else "Off"
                state.background = Ui.rounded(this, if (on) Palette.INK else Palette.PAPER, if (on) null else Palette.INK, 10f)
                state.setTextColor(if (on) Palette.PAPER else Palette.INK)
            }
            show()
            root.addView(Rows.row(this, label, right = state) { set(!get()); show() })
            root.addView(Ui.hairline(this))
        }
        toggle("Volume keys take pictures", { prefs.volumeKeys }) { prefs.volumeKeys = it }
        toggle("Check each page", { prefs.checkEachPage }) { prefs.checkEachPage = it }
        setContentView(root)
    }
}

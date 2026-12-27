// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.content.Context

/** The camera's few remembered choices. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("camera", Context.MODE_PRIVATE)
    /** The last mode chosen by hand: a later launch opens in it. */
    var scanMode: Boolean get() = p.getBoolean("scan", false); set(v) { p.edit().putBoolean("scan", v).apply() }
    var volumeKeys: Boolean get() = p.getBoolean("volume_keys", true); set(v) { p.edit().putBoolean("volume_keys", v).apply() }
    var checkEachPage: Boolean get() = p.getBoolean("check_each", true); set(v) { p.edit().putBoolean("check_each", v).apply() }
}

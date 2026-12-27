// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread

/**
 * One long piece of work (an export, a reading) owned by the process, not by a screen: a screen that is made again
 * finds it running and shows it again. Progress and the end reach whichever screen is listening, on the main thread.
 */
class Job(val draftId: String, val title: String, val name: String) {
    @Volatile var stage = "Preparing"; private set
    @Volatile var done = 0; private set
    @Volatile var total = 0; private set
    @Volatile var cancelled = false; private set
    /** Past the point where it can be stopped (the final copy). */
    @Volatile var finishing = false; private set
    @Volatile var result: Any? = null; private set
    @Volatile var error: Throwable? = null; private set
    @Volatile var ended = false; private set
    var listener: ((Job) -> Unit)? = null
        set(v) { field = v; if (v != null) main.post { v(this) } }

    fun cancel() { if (!finishing && !ended) { cancelled = true; stage = "Cancelling"; tell() } }

    fun report(s: String, d: Int, t: Int) { stage = s; done = d; total = t; if (s == "Finishing") finishing = true; tell() }

    private fun tell() = main.post { listener?.invoke(this) }

    fun start(work: (Job) -> Any) {
        current = this
        thread(name = "job") {
            try { result = work(this) } catch (t: Throwable) { error = t }
            ended = true
            main.post { listener?.invoke(this) }
        }
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        /** The job running (or ended and not yet seen by a screen). */
        @Volatile var current: Job? = null
        fun seen(j: Job) { if (current === j && j.ended) current = null }
    }
}

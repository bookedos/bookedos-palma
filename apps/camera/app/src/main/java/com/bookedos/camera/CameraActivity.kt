// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.hardware.display.DisplayManager
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.camera.core.PaperDetector
import com.bookedos.camera.core.Quad
import com.bookedos.camera.scan.Draft
import com.bookedos.camera.scan.PageActivity
import com.bookedos.camera.scan.PageWork
import com.bookedos.camera.scan.ScanActivity
import com.bookedos.ui.DaemonRegion
import com.bookedos.ui.Icon
import com.bookedos.ui.Palette
import com.bookedos.ui.SheetHost
import com.bookedos.ui.Ui
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Camera: Photo and Scan on one finder (redesign plan 2026-11-30, section 2). The finder fills the width; under it,
 * within reach of the thumb, the mode switch and the shutter row. Photo saves the full-size colour JPEG to DCIM/Camera;
 * Scan adds each shot to the scan in progress and, with "Check each page" on, opens its proof. Mode, destination and
 * page are fixed when the shutter fires. The finder pauses after 45 s without a touch (the shutter becomes Resume) and
 * the camera closes after 2 minutes.
 *
 * Refresh (review 2026-12-02): the display daemon paints this whole screen in the finder's fast two-tone mode, so
 * everything here that is not the moving picture (the controls, Paused, a message) is asked for once more in greys
 * after it changes (DaemonRegion); Settings is a screen of its own, outside the finder's mode.
 */
class CameraActivity : Activity(), CameraEngine.Listener {
    private lateinit var engine: CameraEngine
    private lateinit var prefs: Prefs
    private lateinit var host: SheetHost
    private lateinit var finder: FinderView
    private lateinit var flashButton: TextView
    private lateinit var topBar: LinearLayout   // flash and settings: repainted in greys with the deck (finder review finding 7)
    private lateinit var modeRow: LinearLayout
    private lateinit var flashRow: LinearLayout
    private lateinit var photoTab: TextView
    private lateinit var scanTab: TextView
    private lateinit var left: FrameLayout
    private lateinit var right: FrameLayout
    private lateinit var shutter: ShutterView
    private lateinit var resume: View
    private val main = Handler(Looper.getMainLooper())
    /** Draft changes and detection, one at a time, off the camera and main threads. */
    private val work = Executors.newSingleThreadExecutor()
    private var scanMode = false
    private var draft: Draft? = null
    private var deviceAngle = 0
    private var open = false
    private var paused = false
    private var frameW = 1280; private var frameH = 960
    private lateinit var orientation: OrientationEventListener
    private var lastPhoto: Uri? = null
    private var lastThumb: Bitmap? = null
    private var retakeDraft: String? = null; private var retakePage: String? = null
    private var status = ""

    /**
     * What a shot is for, fixed at shutter-down: a later mode switch never changes where it goes. [id] is the engine's
     * capture id: a picture that arrives for any other capture (one given up on after the timeout) is dropped, never
     * filed as this one. A scan shot with no [draftId] starts a new scan when its picture arrives.
     */
    private class Shot(val id: Int, val kind: Kind, val draftId: String?, val pageId: String?) { enum class Kind { PHOTO, SCAN, RETAKE } }
    @Volatile private var shot: Shot? = null
    private lateinit var region: DaemonRegion
    /** Scan: looking for the page in the finder, one frame at a time, at most every [OUTLINE_MS]. */
    private val outlineWork = Executors.newSingleThreadExecutor()
    @Volatile private var outlineBusy = false
    private var outlineAt = 0L
    private var outlineMisses = 0
    private var outlineRuns = 0

    private val freezeIdle = Runnable { if (open) { engine.pause(); pause() } }
    private val closeIdle = Runnable { idleClosed = true; engine.close() }
    /** The camera was closed for idle (not by leaving the screen): its close report shows Paused. */
    @Volatile private var idleClosed = false
    private val shotTimeout = Runnable { if (shot != null) { shot = null; finder.frozen = false; flash("The picture failed"); refreshChrome() } }
    private val clearMessage = Runnable { if (!paused) { finder.message = null; settleFinder() } }
    /** A tapped focus point holds for a few seconds, then the camera goes back to focusing on its own. */
    private val focusRelease = Runnable { if (::engine.isInitialized) { engine.focusAuto(); finder.clearFocusBox() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        prefs = Prefs(this)
        engine = CameraEngine(this, this)
        // a retake from a page proof: this instance takes one shot for that page and closes
        retakeDraft = intent?.getStringExtra(RETAKE_DRAFT); retakePage = intent?.getStringExtra(RETAKE_PAGE)
        scanMode = when {
            retakePage != null -> true
            savedInstanceState != null -> savedInstanceState.getBoolean("scan")
            intent?.action == ACTION_SCAN -> true
            else -> prefs.scanMode
        }
        host = SheetHost(this)
        host.setContent(build())
        Ui.insetForSystemBars(host)
        setContentView(host)
        region = DaemonRegion(this) { hasWindowFocus() }.also { it.attach() }
        greyFinder(intent)
        if (savedInstanceState == null) work.execute { PageWork.cleanPending(this) }
        turn = display?.rotation ?: 0
        getSystemService(DisplayManager::class.java).registerDisplayListener(turned, main)
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(a: Int) { if (a != ORIENTATION_UNKNOWN) deviceAngle = ((a + 45) / 90 * 90) % 360 }
        }
    }

    /* Test switch for the panel-dithered finder (2026-12-02, with the daemon's live_dither): kept until the trial picks one */
    private fun greyFinder(i: Intent?) {
        val p = getSharedPreferences("finder", MODE_PRIVATE)
        if (i?.hasExtra("finder_grey") == true) p.edit().putBoolean("grey", i.getBooleanExtra("finder_grey", false)).apply()
        finder.grey = p.getBoolean("grey", true)
        finder.pan = i?.getIntExtra("finder_pan", 0) ?: 0
        i?.getIntExtra("finder_fps", 0)?.let { if (it in 5..30) finder.maxFps = it }
        if (finder.pan != 0) finder.testFrame = runCatching { java.io.File(getExternalFilesDir(null), "bench/finder.raw").readBytes() }.onFailure { android.util.Log.w("BookedCamera", "finder test page: $it") }.getOrNull()
        i?.getStringExtra("finder_label")?.let { l -> main.postDelayed({ finder.hint = l }, 800); main.postDelayed({ if (finder.hint == l) finder.hint = null }, 5000) }   // trial label, after onResume's redraw
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        greyFinder(intent)
        if (intent.action == ACTION_SCAN && retakePage == null) { scanMode = true; loadDraft(); refreshChrome() }
    }

    /** How the screen is turned, 0..3, and the clockwise degrees that put the sensor's picture upright on it. */
    @Volatile private var turn = 0
    private fun upright() = (engine.sensorOrientation - turn * 90 + 360) % 360
    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { turn = display?.rotation ?: 0 }
    }
    private var wide = false

    /** Turned on its side: the finder at the full height on the left, every control in a column beside it. */
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        turn = display?.rotation ?: 0
        if ((c.orientation == Configuration.ORIENTATION_LANDSCAPE) == wide) return
        val old = finder
        host.setContent(build())
        finder.grey = old.grey; finder.maxFps = old.maxFps; finder.testFrame = old.testFrame; finder.pan = old.pan
        finder.message = old.message; finder.frozen = old.frozen
        refreshChrome()
        main.removeCallbacks(nameFinder); main.postDelayed(nameFinder, 150)
    }

    private fun build(): View {
        wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = (if (wide) Ui.horizontal(this) else Ui.vertical(this)).apply { setBackgroundColor(Palette.PAPER) }
        val side = if (wide) Ui.vertical(this) else root
        // top: flash, settings (set and forget)
        val top = Ui.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpText(this@CameraActivity, Ui.HEADER_DP))
            setPadding(Ui.dp(this@CameraActivity, 12f), 0, Ui.dp(this@CameraActivity, 4f), 0)
        }
        flashButton = chip("Flash off") { toggleFlashRow() }
        top.addView(flashButton)
        top.addView(View(this), Ui.weighted())
        top.addView(Ui.iconButton(this, Icon.SETTINGS, "Settings") { startActivity(Intent(this, CameraSettingsActivity::class.java)) })
        if (!wide) root.addView(top)
        topBar = top
        // the finder: 4:3, the full width (or the full height, on its side)
        finder = FinderView(this) { x, y -> tapFocus(x, y) }
        finder.onHold = { clean -> main.post { stillFinder(clean) } }
        finder.onStart = { main.post { startFinder() } }
        val finderBox = FrameLayout(this)
        finderBox.addView(finder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (wide) {
            root.addView(finderBox, LinearLayout.LayoutParams(0, 0).apply { gravity = Gravity.CENTER_VERTICAL })
            root.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)); side.addView(top)
        } else root.addView(finderBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { weight = 0f })
        finderBox.viewTreeObserver.addOnGlobalLayoutListener {
            if (wide) {   // 4:3 at the full height, or what the controls leave
                val fw = minOf(root.height * 4 / 3, root.width - Ui.dp(this, SIDE_DP)); val fh = fw * 3 / 4
                val lp = finderBox.layoutParams as LinearLayout.LayoutParams
                if (fw > 0 && (lp.width != fw || lp.height != fh)) { lp.width = fw; lp.height = fh; finderBox.layoutParams = lp }
                return@addOnGlobalLayoutListener
            }
            // 3:4 at the full width, or what is left when large type makes the controls taller
            val w = root.width; val room = root.height - top.height - deck.minimumHeight
            val want = minOf(w * 4 / 3, room)
            val lp = finderBox.layoutParams as LinearLayout.LayoutParams
            if (w > 0 && want > 0 && lp.height != want) { lp.height = want; finderBox.layoutParams = lp }
        }
        // the deck under the finder: the mode switch (or the flash choices), then Photos or the page status, the shutter, Pages
        deck = Ui.vertical(this).apply { gravity = Gravity.CENTER_HORIZONTAL; minimumHeight = Ui.dpText(this@CameraActivity, 130f) }
        modeRow = Ui.horizontal(this).apply { gravity = Gravity.CENTER; setPadding(0, Ui.dp(this@CameraActivity, 8f), 0, 0) }
        photoTab = chip("Photo") { setScan(false) }; scanTab = chip("Scan") { setScan(true) }
        photoTab.minWidth = Ui.dp(this, 96f); scanTab.minWidth = Ui.dp(this, 96f)
        modeRow.addView(photoTab); modeRow.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 8f), 1)); modeRow.addView(scanTab)
        flashRow = Ui.horizontal(this).apply { gravity = Gravity.CENTER; setPadding(Ui.dp(this@CameraActivity, 16f), Ui.dp(this@CameraActivity, 8f), Ui.dp(this@CameraActivity, 16f), 0); visibility = View.GONE }
        for ((label, f) in listOf("Off" to CameraEngine.Flash.OFF, "Auto" to CameraEngine.Flash.AUTO, "On" to CameraEngine.Flash.ON, "Light" to CameraEngine.Flash.TORCH)) {
            flashRow.addView(chip(label) { engine.setFlash(f); main.postDelayed({ flashRow.visibility = View.GONE; refreshChrome() }, 50) }.apply {
                if (wide) { minWidth = 0; setPadding(0, 0, 0, 0) }
                tag = f; layoutParams = LinearLayout.LayoutParams(0, Ui.dpText(this@CameraActivity, 44f), 1f).apply { leftMargin = Ui.dp(this@CameraActivity, 4f); rightMargin = Ui.dp(this@CameraActivity, 4f) }
            })
        }
        deck.addView(modeRow, Ui.matchWrap()); deck.addView(flashRow, Ui.matchWrap())
        val bottom = Ui.horizontal(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(this@CameraActivity, 16f), 0, Ui.dp(this@CameraActivity, 16f), 0) }
        left = FrameLayout(this); right = FrameLayout(this)
        if (!wide) bottom.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val centre = FrameLayout(this)
        shutter = ShutterView(this).apply { contentDescription = "Take picture"; setOnClickListener { shoot() } }
        centre.addView(shutter, FrameLayout.LayoutParams(Ui.dp(this, 76f), Ui.dp(this, 76f), Gravity.CENTER))
        resume = Ui.button(this, "Resume", filled = true) { wake() }.apply { visibility = View.GONE }
        centre.addView(resume, FrameLayout.LayoutParams(Ui.dp(this, 120f), Ui.dpText(this, 52f), Gravity.CENTER))
        if (wide) {   // the shutter in the middle of the column, what stands beside it under it
            deck.addView(centre, LinearLayout.LayoutParams(Ui.dp(this, 124f), 0, 1f))
            bottom.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            bottom.addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            deck.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpText(this, 84f)))
            side.addView(deck, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            return root
        }
        bottom.addView(centre, LinearLayout.LayoutParams(Ui.dp(this, 124f), Ui.dp(this, 84f)))
        bottom.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        deck.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(deck, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }
    private lateinit var deck: LinearLayout

    private fun chip(label: String, onClick: () -> Unit): TextView = Ui.text(this, label, 16f, 500).apply {
        gravity = Gravity.CENTER; minWidth = Ui.dp(this@CameraActivity, 72f); minHeight = Ui.dpText(this@CameraActivity, 44f)
        setPadding(Ui.dp(this@CameraActivity, 14f), 0, Ui.dp(this@CameraActivity, 14f), 0)
        isClickable = true; isFocusable = true; contentDescription = label
        setOnClickListener { touched(); onClick() }
    }

    private fun mark(v: TextView, chosen: Boolean) {
        v.background = Ui.rounded(this, if (chosen) Palette.INK else Palette.PAPER, if (chosen) null else Palette.INK, 10f)
        v.setTextColor(if (chosen) Palette.PAPER else Palette.INK); v.isSelected = chosen
    }

    private fun flashLabel(f: CameraEngine.Flash) = when (f) { CameraEngine.Flash.OFF -> "Off"; CameraEngine.Flash.AUTO -> "Auto"; CameraEngine.Flash.ON -> "On"; CameraEngine.Flash.TORCH -> "Light" }

    private fun refreshChrome() {
        val retake = retakePage != null
        mark(photoTab, !scanMode); mark(scanTab, scanMode)
        // the flash choices take the mode switch's place; a retake keeps the space empty
        modeRow.visibility = when { flashRow.visibility == View.VISIBLE -> View.GONE; retake -> View.INVISIBLE; else -> View.VISIBLE }
        flashButton.text = "Flash " + flashLabel(engine.flash).lowercase()
        if (shownFlashLabel.isNotEmpty() && shownFlashLabel != flashButton.text) settleTop()
        shownFlashLabel = flashButton.text.toString()
        mark(flashButton, engine.flash != CameraEngine.Flash.OFF)
        for (i in 0 until flashRow.childCount) (flashRow.getChildAt(i) as TextView).let { mark(it, it.tag == engine.flash) }
        shutter.visibility = if (paused) View.GONE else View.VISIBLE
        resume.visibility = if (paused) View.VISIBLE else View.GONE
        left.removeAllViews(); right.removeAllViews()
        settleDeck()
        if (!scanMode || paused) { finder.outline = null; finder.hint = null }
        if (!scanMode) {
            left.addView(photosSlot(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
            return
        }
        val n = draft?.pages?.size ?: 0
        val line = when {
            retake -> "Retake"
            status.isNotEmpty() -> status
            n == 0 -> "First page"
            else -> "Page ${n + 1}"
        }
        left.addView(Ui.text(this, line, Ui.BODY_SP, 500).apply { maxLines = 2 }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL))
        if (!retake && n > 0) {
            right.addView(Ui.button(this, "Pages ($n)", filled = true) { touched(); openPages() }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dpText(this, 52f), Gravity.END or Gravity.CENTER_VERTICAL))
        }
    }

    /** Photos: the newest photo with its name under it, or the word alone when there is none yet. */
    private fun photosSlot(): View {
        val b = lastThumb
        if (b == null) return Ui.button(this, "Photos") { touched(); openPhotos() }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dpText(this@CameraActivity, 52f)) }
        return Ui.vertical(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL; isClickable = true; isFocusable = true; contentDescription = "Photos"
            setOnClickListener { touched(); openPhotos() }
            addView(ImageView(this@CameraActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(b)
                background = Ui.rounded(this@CameraActivity, Palette.PAPER, Palette.INK, 8f); setPadding(3, 3, 3, 3)
            }, LinearLayout.LayoutParams(Ui.dp(this@CameraActivity, 56f), Ui.dp(this@CameraActivity, 56f)))
            addView(Ui.text(this@CameraActivity, "Photos", 14f, 500))
        }
    }

    private fun setScan(on: Boolean) {
        if (shot != null || on == scanMode) return   // never while a shot is being saved
        scanMode = on; prefs.scanMode = on; status = ""; outlineMisses = 0
        if (on) loadDraft() else loadThumb()
        refreshChrome()
    }

    /** The scan in progress (or the retake's scan), read off the main thread. */
    private fun loadDraft() {
        val retakeId = retakeDraft
        work.execute {
            val d = if (retakePage != null) retakeId?.let { Draft.load(this, it) } else Draft.active(this)
            main.post { if (!isDestroyed) { draft = d; if (d?.pages.isNullOrEmpty()) status = ""; refreshChrome() } }
        }
    }

    /**
     * The controls above and under the finder, asked for once more in greys a moment after they change: this screen is in the
     * finder's two-tone mode, which leaves a photo thumbnail as a smudge and a changed button with a trace of the old one.
     */
    private val settleDeckNow = Runnable { if (::deck.isInitialized) region.region(deck) }
    /* The top bar on its own, and only when the Flash label changed: asked for with the deck, the daemon joins the two
       boxes into one across the live finder (seen in its send trace, 2026-12-02). */
    private val settleTopNow = Runnable { if (::topBar.isInitialized) region.region(topBar) }
    private var shownFlashLabel = ""
    private fun settleTop() { main.removeCallbacks(settleTopNow); main.postDelayed(settleTopNow, SETTLE_MS + 700) }
    private fun settleDeck() { main.removeCallbacks(settleDeckNow); main.postDelayed(settleDeckNow, SETTLE_MS) }
    private val settleFinderNow = Runnable { region.region(finder) }
    /** The finder when it stops moving (Paused, an error, a message gone): its last two-tone picture in greys. */
    private fun settleFinder() { main.removeCallbacks(settleFinderNow); main.postDelayed(settleFinderNow, SETTLE_MS) }

    /**
     * The finder held still: its box is asked for first (the daemon then leaves it alone until the new picture is in), and
     * the picture drawn a moment later, once the last moving frame is through. [clean]: with the flash that takes away what
     * the moving frames left; without it for a small change to a picture that is already clean.
     */
    private fun stillFinder(clean: Boolean) {
        if (paused || shot != null || finder.frozen) return
        region.liveBox(finder, DaemonRegion.LIVE_STILL)
        // still again at once (the camera opened on a table): the glass was just cleaned, no second flash
        val soft = android.os.SystemClock.uptimeMillis() - startedAt < 2500
        if (clean && !soft) region.clean(finder) else if (clean) region.wave(finder, WAVE_GC16) else region.region(finder)
        main.postDelayed({ finder.invalidate() }, 40)
    }

    private var startedAt = 0L
    /** The first picture of a moving finder over what the glass holds: its box named, the pass asked for, then the picture. */
    private fun startFinder() {
        startedAt = android.os.SystemClock.uptimeMillis()
        region.liveBox(finder, DaemonRegion.LIVE_MOVES)
        region.clean(finder)
        main.postDelayed({ finder.invalidate() }, 40)
    }

    private fun toggleFlashRow() {
        flashRow.visibility = if (flashRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        refreshChrome()
    }

    private fun tapFocus(x: Double, y: Double) {
        if (wake()) return
        touched()
        if (flashRow.visibility == View.VISIBLE) { flashRow.visibility = View.GONE; refreshChrome() }
        finder.toSensor(x.toFloat(), y.toFloat(), frameW, frameH, upright())?.let { engine.focusAt(it.x, it.y) }
        main.removeCallbacks(focusRelease); main.postDelayed(focusRelease, FOCUS_HOLD_MS)
    }

    private fun pause() { paused = true; finder.frozen = true; finder.message = "Paused"; nameNow(); refreshChrome(); settleFinder() }

    /** True when the touch only woke a paused or closed finder; that press never takes a picture. */
    private fun wake(): Boolean {
        if (!paused && !finder.frozen && open) return false
        if (shot != null) return true   // frozen for a shot being saved
        paused = false; finder.clearFocusBox()   // "Paused" goes with the first frame, in one clean
        // the shutter comes back with the first fresh frame
        waitingFrame = true
        if (open) engine.resume() else { idleClosed = false; if (!startCamera()) return true }
        touched(); refreshChrome(); return true
    }
    @Volatile private var waitingFrame = false

    private fun touched() {
        main.removeCallbacks(freezeIdle); main.removeCallbacks(closeIdle)
        main.postDelayed(freezeIdle, 45_000); main.postDelayed(closeIdle, 120_000)
    }

    private fun shoot() {
        if (wake() || shot != null || !open || host.isOpen) return
        touched()
        val kind = when { retakePage != null -> Shot.Kind.RETAKE; scanMode -> Shot.Kind.SCAN; else -> Shot.Kind.PHOTO }
        val d = when (kind) {
            Shot.Kind.PHOTO -> null
            Shot.Kind.RETAKE -> retakeDraft
            Shot.Kind.SCAN -> draft?.id   // none yet: the picture starts a new scan when it arrives (no disk work here)
        }
        finder.frozen = true   // the last finder picture stays through the still request
        val id = engine.capture((engine.sensorOrientation + deviceAngle) % 360)
        shot = Shot(id, kind, d, retakePage)
        if (kind != Shot.Kind.PHOTO) { status = "Saving page"; refreshChrome() }
        main.postDelayed(shotTimeout, 8000)
    }

    override fun onFrame(y: ByteArray, rowStride: Int, w: Int, h: Int) {
        frameW = w; frameH = h
        if (waitingFrame) { waitingFrame = false; main.post { if (shot == null) { finder.restart(); refreshChrome() } } }
        finder.offer(y, rowStride, w, h, upright())
        lookForPage(y)
    }

    /**
     * Scan: the paper looked for in the finder picture about twice a second and drawn as an outline over it, so it is
     * plain before the shutter what will be kept. One miss is ignored (an outline that blinks on and off would repaint
     * the glass for nothing); the hint changes only when the state does.
     */
    private fun lookForPage(y: ByteArray) {
        if (!scanMode || paused || shot != null || outlineBusy || finder.frozen) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - outlineAt < OUTLINE_MS) return
        val g = finder.luma(y, OUTLINE_STEP) ?: return
        outlineAt = now; outlineBusy = true
        outlineWork.execute {
            val t0 = android.os.SystemClock.uptimeMillis()
            val q = runCatching { PaperDetector.detect(g)?.quad?.scaled(OUTLINE_STEP.toDouble()) }.getOrNull()
            if (++outlineRuns % 20 == 1) android.util.Log.i("BookedCamera", "outline look ${android.os.SystemClock.uptimeMillis() - t0} ms, ${if (q != null) "page" else "none"}")
            main.post {
                outlineBusy = false
                if (!scanMode || paused || shot != null) return@post
                if (q != null) { outlineMisses = 0; finder.outline = q; finder.hint = "Page found" }
                else if (++outlineMisses >= 2) { finder.outline = null; finder.hint = "Fit the page in view" }
            }
        }
    }

    override fun onJpeg(id: Int, bytes: ByteArray?) {
        val s = shot?.takeIf { it.id == id } ?: return   // a late picture for a shot already given up on
        main.removeCallbacks(shotTimeout)
        if (bytes == null) { main.post { if (shot === s) { shot = null; finder.frozen = false; status = ""; flash("The picture failed"); refreshChrome() } }; return }
        when (s.kind) {
            Shot.Kind.PHOTO -> {
                val uri = savePhoto(bytes)
                val bmp = if (uri != null) runCatching { contentResolver.loadThumbnail(uri, android.util.Size(160, 160), null) }.getOrNull() else null
                main.post {
                    shot = null; finder.frozen = false
                    if (uri == null) flash("Photo wasn't saved") else { lastPhoto = uri; if (bmp != null) lastThumb = bmp }
                    refreshChrome()
                }
            }
            Shot.Kind.RETAKE -> work.execute {
                val ok = Draft.update(this, s.draftId!!) { d -> d.pages.firstOrNull { it.id == s.pageId }?.let { d.stageRetake(it, bytes); true } } == true
                main.post {
                    shot = null
                    if (ok) startActivity(Intent(this, PageActivity::class.java).putExtra(PageActivity.DRAFT, s.draftId).putExtra(PageActivity.PAGE, s.pageId).putExtra(PageActivity.RETAKE, true))
                    finish()
                }
            }
            Shot.Kind.SCAN -> work.execute {
                val draftId = s.draftId ?: runCatching { (Draft.active(this) ?: Draft.create(this)).id }.getOrNull()
                val page = draftId?.let { id -> runCatching { Draft.update(this, id) { d -> d.addPage(bytes) } }.getOrNull() }
                val d = draftId?.let { Draft.load(this, it) }
                main.post {
                    shot = null; finder.frozen = false; draft = d
                    if (page == null || d == null) { status = ""; flash("Page wasn't saved"); refreshChrome(); return@post }
                    val n = d.pages.indexOfFirst { it.id == page.id } + 1
                    if (prefs.checkEachPage) {
                        status = ""
                        startActivity(Intent(this, PageActivity::class.java).putExtra(PageActivity.DRAFT, d.id).putExtra(PageActivity.PAGE, page.id).putExtra(PageActivity.NEW, true))
                    } else {
                        // a page of the scan in progress, not a file yet: Pages and Export make the file
                        status = "Page $n added"
                        flash("Page $n added")
                        work.execute { detect(d.id, page.id) }
                    }
                    refreshChrome()
                }
            }
        }
    }

    /** The paper on a page shot in a stack, found in the background; the page is marked Check crop when it is not. */
    private fun detect(draftId: String, pageId: String) {
        val d = Draft.load(this, draftId) ?: return
        val p = d.pages.firstOrNull { it.id == pageId } ?: return
        val photo = runCatching { PageWork.photo(d, p, 4) }.getOrNull()
            ?: return run { Draft.update(this, draftId) { fresh -> fresh.pages.firstOrNull { it.id == pageId }?.let { fresh.setBroken(it) } } }
        val q = PaperDetector.detect(photo)?.quad?.scaled(4.0)
        val full = Quad.full(photo.w * 4, photo.h * 4)
        Draft.update(this, draftId) { fresh -> fresh.pages.firstOrNull { it.id == pageId }?.let { fresh.setDetected(it, q, full) } }
    }

    /** A short message over the finder, gone after 3 s. */
    private fun flash(msg: String) { finder.message = msg; main.removeCallbacks(clearMessage); main.postDelayed(clearMessage, 3000); settleFinder() }

    override fun onState(open: Boolean, error: String?) = main.post {
        this.open = open
        // the screen stays on while the finder is live (as any camera); once the camera closes for idle the system's
        // own timeout applies again
        if (open) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (error != null) { finder.frozen = true; finder.message = error; settleFinder() }
        else if (!open && idleClosed && !isFinishing) pause()
    }.let { }

    /** The photo published to DCIM/Camera; null unless the file is complete and visible. */
    private fun savePhoto(bytes: ByteArray): Uri? {
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera"); put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = contentResolver
        val uri = runCatching { cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }.getOrNull() ?: return null
        return try {
            cr.openOutputStream(uri)!!.use { it.write(bytes) }
            check(cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
            uri
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; null }
    }

    private fun openPhotos() { startActivity(Intent(this, PhotosActivity::class.java).apply { lastPhoto?.let { data = it } }) }

    private fun openPages() { draft?.let { startActivity(Intent(this, ScanActivity::class.java).putExtra(ScanActivity.DRAFT, it.id)) } }

    /** The newest photo in DCIM/Camera for the Photos slot (it may have been deleted in Photos, or taken earlier). */
    private fun loadThumb() = work.execute {
        val u = PhotosActivity.cameraPhotos(this).firstOrNull()
        val bmp = u?.let { runCatching { contentResolver.loadThumbnail(it, android.util.Size(160, 160), null) }.getOrNull() }
        main.post { lastPhoto = u; lastThumb = bmp; refreshChrome() }
    }

    // the side keys take the picture: one shot per press, the volume panel never shows
    private fun shutterKey(keyCode: Int) = (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && prefs.volumeKeys && !host.isOpen

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (shutterKey(keyCode)) { if (event.repeatCount == 0) shoot(); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = if (shutterKey(keyCode)) true else super.onKeyUp(keyCode, event)

    override fun onResume() {
        super.onResume()
        if (scanMode) loadDraft() else loadThumb()
        refreshChrome()
        idleClosed = false
        orientation.enable(); paused = false; finder.message = null; finder.outline = null; finder.hint = null; outlineMisses = 0
        if (startCamera()) { waitingFrame = true; touched() }
        refreshChrome()
        main.removeCallbacks(nameFinder); main.postDelayed(nameFinder, 300)
    }

    /* The finder named to the display daemon as the live box (finder review, plan step 2): the daemon paints it
       whole in the fast waveform and the controls in greys. Again every 3 s, since the daemon forgets it when this
       screen leaves the front or the daemon restarts. */
    private fun nameNow() = region.liveBox(finder, if (finder.still) DaemonRegion.LIVE_STILL else DaemonRegion.LIVE_MOVES)
    private val nameFinder: Runnable = Runnable { nameNow(); main.postDelayed(nameFinder, 3000) }

    /** Opens the camera when access is granted; otherwise asks (or says it is off). Every open goes through here. */
    private fun startCamera(): Boolean {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { engine.open(); return true }
        if (!asked) { asked = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) }
        else { finder.frozen = true; finder.message = "Camera access is off"; settleFinder() }
        return false
    }
    private var asked = false

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) { waitingFrame = true; engine.open(); touched() }
        else { finder.frozen = true; finder.message = "Camera access is off"; settleFinder() }
    }

    override fun onPause() {
        super.onPause()
        orientation.disable(); main.removeCallbacks(freezeIdle); main.removeCallbacks(closeIdle); main.removeCallbacks(focusRelease); main.removeCallbacks(nameFinder)
        engine.close()   // the light goes off with the session; a tapped focus point goes with it
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (host.onBack()) return
        if (flashRow.visibility == View.VISIBLE) { flashRow.visibility = View.GONE; refreshChrome(); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putBoolean("scan", scanMode) }

    override fun onDestroy() { getSystemService(DisplayManager::class.java).unregisterDisplayListener(turned); engine.release(); work.shutdown(); outlineWork.shutdown(); super.onDestroy() }

    companion object {
        private const val SETTLE_MS = 350L
        private const val WAVE_GC16 = 2
        /** The least the controls get beside the finder, on its side. */
        private const val SIDE_DP = 280f
        private const val FOCUS_HOLD_MS = 6000L
        private const val OUTLINE_MS = 500L
        /** The outline is looked for in the finder picture at its own size: at a quarter of it, the detector found 13 of
         *  20 test pages instead of 19 (BlankAndOutlineTest). */
        private const val OUTLINE_STEP = 1
        const val ACTION_SCAN = "com.bookedos.camera.SCAN"
        const val RETAKE_DRAFT = "retake_draft"; const val RETAKE_PAGE = "retake_page"
    }
}

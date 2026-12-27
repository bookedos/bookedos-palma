// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.bookedos.ui.ActionRow
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Icon
import com.bookedos.ui.Palette
import com.bookedos.ui.SheetHost
import com.bookedos.ui.Ui
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * The photos taken with the camera (DCIM/Camera), newest first, one at a time: tap the right or left side of the
 * picture (or swipe) for the next or previous one; double tap shows it at full size there (drag to look around, double
 * tap again for the whole picture); Share; Delete under More. The system has no other picture viewer, so this one also
 * opens pictures from other apps (Files). Each picture is decoded at about the screen's size, the right way up.
 */
class PhotosActivity : Activity() {
    private lateinit var host: SheetHost
    private lateinit var header: HeaderView
    private lateinit var picture: ImageView
    private lateinit var empty: TextView
    private lateinit var actions: ActionRow
    private var photos: List<Uri> = emptyList()
    private var index = 0
    private var shown: Bitmap? = null
    /** The photo whose picture is on the screen now: Share and Delete act on it, never on one still loading. */
    private var shownUri: Uri? = null
    private var loadSeq = 0
    /** Opened on a picture from another app (Files): that picture alone, no paging, no delete. */
    private var external = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        host = SheetHost(this)
        val root = Ui.vertical(this).apply { setBackgroundColor(Palette.PAPER) }
        Ui.insetForSystemBars(host)
        header = HeaderView(this).apply { setTitle("Photos"); setNavigation("Back") { finish() } }
        root.addView(header)
        val body = FrameLayout(this)
        picture = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Photo" }
        empty = Ui.text(this, "No photos yet", Ui.BODY_SP).apply { gravity = Gravity.CENTER }
        body.addView(picture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        body.addView(empty, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { if (zoom == null) step(if (e.x > body.width / 2f) 1 else -1); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { if (zoom == null) zoomAt(e.x, e.y) else { zoom = null; show() }; return true }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (zoom != null) return false
                val dx = e2.x - (e1?.x ?: e2.x)
                if (abs(dx) > abs(e2.y - (e1?.y ?: e2.y)) && abs(dx) > Ui.dp(this@PhotosActivity, 40f)) { step(if (dx < 0) 1 else -1); return true }
                return false
            }
        })
        var downX = 0f; var downY = 0f
        body.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
                MotionEvent.ACTION_UP -> {
                    v.performClick()
                    // at full size a drag moves the view once, when the finger lifts (no sweep on the glass)
                    val z = zoom
                    if (z != null && abs(e.x - downX) + abs(e.y - downY) > Ui.dp(this, 24f)) { zoom = Pair(z.first - (e.x - downX).toInt(), z.second - (e.y - downY).toInt()); decodeZoom() }
                }
            }
            gestures.onTouchEvent(e)
        }
        root.addView(body, Ui.fill())
        actions = ActionRow(this)
        root.addView(actions)
        host.setContent(root)
        setContentView(host)
        val start = intent?.data
        thread {
            val own = cameraPhotos(this)
            external = start != null && !own.contains(start)
            val list = if (external) listOf(start!!) else own
            runOnUiThread { photos = list; index = start?.let { list.indexOf(it) }?.takeIf { it >= 0 } ?: 0; show() }
        }
    }

    /** Full size: the centre of the view, in the upright photo's pixels; null when the whole photo is shown. */
    private var zoom: Pair<Int, Int>? = null

    private fun zoomAt(x: Float, y: Float) {
        val b = shown ?: return
        val s = minOf(picture.width.toFloat() / b.width, picture.height.toFloat() / b.height)
        val ox = (picture.width - b.width * s) / 2; val oy = (picture.height - b.height * s) / 2
        val fx = ((x - ox) / (b.width * s)).coerceIn(0f, 1f); val fy = ((y - oy) / (b.height * s)).coerceIn(0f, 1f)
        val u = shownUri ?: return
        thread {
            val (uw, uh) = runCatching { upright(u).let { (w, h, _) -> w to h } }.getOrNull() ?: return@thread
            runOnUiThread { zoom = Pair((fx * uw).toInt(), (fy * uh).toInt()); decodeZoom() }
        }
    }

    /** Width, height (upright) and the EXIF turn of [u]. */
    private fun upright(u: Uri): Triple<Int, Int, Int> {
        val deg = contentResolver.openInputStream(u)?.use { when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90; android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180; android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270; else -> 0 } } ?: 0
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
        return if (deg % 180 == 0) Triple(o.outWidth, o.outHeight, deg) else Triple(o.outHeight, o.outWidth, deg)
    }

    /** The view-sized piece of the photo around [zoom], decoded alone (never the whole 16 MP picture). */
    private fun decodeZoom() {
        val z = zoom ?: return; val u = shownUri ?: return
        val vw = picture.width; val vh = picture.height; val seq = ++loadSeq
        header.setTitle("Full size")
        thread {
            val bmp = runCatching {
                val (uw, uh, deg) = upright(u)
                val w = minOf(vw, uw); val h = minOf(vh, uh)
                val l = (z.first - w / 2).coerceIn(0, uw - w); val t = (z.second - h / 2).coerceIn(0, uh - h)
                val r = l + w; val b = t + h
                val rw = if (deg % 180 == 0) uw else uh; val rh = if (deg % 180 == 0) uh else uw
                val raw = when (deg) {
                    90 -> android.graphics.Rect(t, rh - r, b, rh - l)
                    180 -> android.graphics.Rect(rw - r, rh - b, rw - l, rh - t)
                    270 -> android.graphics.Rect(rw - b, l, rw - t, r)
                    else -> android.graphics.Rect(l, t, r, b)
                }
                val piece = contentResolver.openInputStream(u)!!.use { android.graphics.BitmapRegionDecoder.newInstance(it)!!.let { d -> try { d.decodeRegion(raw, null) } finally { d.recycle() } } }
                if (deg == 0) piece else Bitmap.createBitmap(piece, 0, 0, piece.width, piece.height, android.graphics.Matrix().apply { postRotate(deg.toFloat()) }, true).also { piece.recycle() }
            }.getOrNull()
            runOnUiThread {
                if (seq != loadSeq || isDestroyed) { bmp?.recycle(); return@runOnUiThread }
                if (bmp == null) { zoom = null; show(); return@runOnUiThread }
                picture.scaleType = ImageView.ScaleType.CENTER
                val old = shown; shown = bmp; picture.setImageBitmap(bmp); old?.recycle()
                actions.set(ActionRow.Action("Whole photo", filled = true) { zoom = null; show() })
            }
        }
    }

    private fun step(d: Int) {
        val n = index + d
        if (n in photos.indices && n != index) { index = n; show() }
    }

    private fun show() {
        val has = photos.isNotEmpty()
        empty.visibility = if (has) android.view.View.GONE else android.view.View.VISIBLE
        zoom = null; picture.scaleType = ImageView.ScaleType.FIT_CENTER
        header.setTitle(if (!has) "Photos" else if (external) "Photo" else "${index + 1} of ${photos.size}")
        if (!has) {
            header.clearActions()
            actions.set(ActionRow.Action("Take photo", filled = true) { startActivity(Intent(this, CameraActivity::class.java)); finish() })
            picture.setImageDrawable(null); shown?.recycle(); shown = null; shownUri = null; return
        }
        val uri = photos[index]; val seq = ++loadSeq
        // Share and More wait for this photo's picture: until then the one on the screen is the last one
        actionsFor(uri)
        val w = picture.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = picture.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        thread {
            val bmp = runCatching { decode(uri, w, h) }.getOrNull()
            runOnUiThread {
                if (seq != loadSeq || isDestroyed) { bmp?.recycle(); return@runOnUiThread }
                val old = shown; shown = bmp; shownUri = if (bmp != null) uri else null
                picture.setImageBitmap(bmp); old?.recycle()
                if (bmp == null) { empty.text = "This photo can't be opened"; empty.visibility = android.view.View.VISIBLE; actions.set(ActionRow.Action("Back") { finish() }) }
                else { empty.text = "No photos yet"; actionsFor(uri) }
            }
        }
    }

    /** Decoded at the largest power-of-two step that still covers [w] x [h]; ImageDecoder turns it the right way up. */
    private fun decode(uri: Uri, w: Int, h: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
        var s = 1
        while (info.size.width / (s * 2) >= w && info.size.height / (s * 2) >= h) s *= 2
        d.setTargetSampleSize(s); d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    /** The buttons for [uri]: Share and More are on only once its picture is the one on the screen. */
    private fun actionsFor(uri: Uri) {
        val ready = shownUri == uri
        header.clearActions()
        if (!external && ready) header.addText("More") { more() }
        if (external) actions.set(ActionRow.Action("Share", filled = true, enabled = ready) { share() })
        else actions.set(
            ActionRow.Action("Previous", enabled = index > 0) { step(-1) },
            ActionRow.Action("Next", enabled = index < photos.size - 1) { step(1) },
            ActionRow.Action("Share", filled = true, enabled = ready) { share() },
        )
    }

    private fun share() {
        val u = shownUri ?: return
        val type = runCatching { contentResolver.getType(u) }.getOrNull() ?: "image/*"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }

    private fun more() {
        val u = shownUri ?: return
        val sheet = com.bookedos.ui.Sheet(this, "Photo ${index + 1} of ${photos.size}") { host.close() }
        sheet.body.addView(com.bookedos.ui.Rows.row(this, "Delete photo") { host.close(); askDelete(u) })
        sheet.body.addView(Ui.hairline(this))
        host.open(sheet)
    }

    /** Names the photo by its place and file name, and deletes exactly [u] (the one that was on the screen). */
    private fun askDelete(u: Uri) {
        val name = runCatching { contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull()
        val n = photos.indexOf(u) + 1
        host.confirm("Delete photo $n?", name ?: "", "Delete") { delete(u) }
    }

    private fun delete(u: Uri) {
        try {
            contentResolver.delete(u, null, null); removed(u)
        } catch (e: SecurityException) {
            // a photo this app did not take (another camera, a copy): the system asks the owner of the storage
            val sender = (e as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
                ?: MediaStore.createDeleteRequest(contentResolver, listOf(u)).intentSender
            pendingDelete = u
            startIntentSenderForResult(sender, REQ_DELETE, null, 0, 0, 0)
        }
    }

    private var pendingDelete: Uri? = null

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val u = pendingDelete; pendingDelete = null
        if (requestCode == REQ_DELETE && resultCode == RESULT_OK && u != null) {
            runCatching { contentResolver.delete(u, null, null) }
            removed(u)
        }
    }

    private fun removed(u: Uri) {
        photos = photos - u
        if (index >= photos.size) index = (photos.size - 1).coerceAtLeast(0)
        show()
    }

    @Deprecated("Back")
    override fun onBackPressed() { if (!host.onBack()) @Suppress("DEPRECATION") super.onBackPressed() }

    /** Turned: the same photo, fitted to the new shape. */
    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); zoom = null; picture.post { if (!isDestroyed) show() } }

    override fun onDestroy() { super.onDestroy(); picture.setImageDrawable(null); shown?.recycle(); shown = null }

    companion object {
        private const val REQ_DELETE = 7

        /** The camera's photos (DCIM/Camera), newest first. The app's own photos need no storage permission. */
        fun cameraPhotos(ctx: Context): List<Uri> {
            val base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val out = ArrayList<Uri>()
            runCatching {
                ctx.contentResolver.query(base, arrayOf(MediaStore.Images.Media._ID),
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.IS_PENDING} = 0", arrayOf("DCIM/Camera/%"),
                    "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC")?.use { c ->
                    while (c.moveToNext()) out += ContentUris.withAppendedId(base, c.getLong(0))
                }
            }
            return out
        }
    }
}

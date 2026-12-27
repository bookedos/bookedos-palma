// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.concurrent.Executor

/**
 * Camera2 on the Palma's one back camera (the 11-20 plan section 3, kept by the 2026-11-29 plan): a repeating
 * 1280 x 960 YUV stream for the finder and a full-size JPEG reader used only on the shutter, one serial thread for all
 * camera work. Only the luminance plane of each finder frame is copied out (the newest frame, at most one waiting);
 * every Image is closed on every path.
 */
class CameraEngine(private val ctx: Context, private val listener: Listener) {
    interface Listener {
        /** A finder frame: [y] luminance, [rowStride] bytes a row, [w] x [h]; valid only during the call. */
        fun onFrame(y: ByteArray, rowStride: Int, w: Int, h: Int)
        /** The picture for capture [id] (as [capture] returned it); a capture that failed reports null bytes. */
        fun onJpeg(id: Int, bytes: ByteArray?)
        fun onState(open: Boolean, error: String?)
    }

    enum class Flash { OFF, AUTO, ON, TORCH }

    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val exec = Executor { handler.post(it) }
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var finder: ImageReader? = null
    private var still: ImageReader? = null
    private var yCopy = ByteArray(0)
    private var activeArray = Rect()
    var sensorOrientation = 90; private set
    var flash = Flash.OFF; private set
    private var fps = Range(15, 15)
    private var afRegion: MeteringRectangle? = null
    @Volatile private var busyFrame = false
    /**
     * Raised by every [close]: an open or a session callback that arrives for an earlier generation (the screen was left
     * while the camera was still opening) closes what it got instead of starting the finder on a closed screen.
     */
    private var gen = 0
    /** The generation an open is under way for (-1: none). An open for an earlier generation never blocks a new one:
     *  a pause and resume while the camera was still opening must open it again, not wait for a callback that closes. */
    private var openingGen = -1
    /** Captures sent and not yet answered, oldest first: each JPEG belongs to the oldest (they complete in order). */
    private val inFlight = ArrayDeque<Int>()
    private var nextId = 0

    val finderSize = Size(1280, 960)
    var stillSize = Size(4608, 3456); private set

    /** Opens the back camera and starts the finder; [onState] reports the result. */
    @SuppressLint("MissingPermission")
    fun open() = handler.post {
        val g = gen
        if (device != null || openingGen == g) return@post
        try {
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: return@post listener.onState(false, "No camera")
            val ch = manager.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4640, 3480)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            // sizes slower than 20 frames a second (the full 4608 x 3456 runs at 10) are listed apart, as high resolution
            val jpegs = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() + map?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            stillSize = jpegs.filter { it.width * 3 == it.height * 4 }.maxByOrNull { it.width * it.height } ?: jpegs.maxByOrNull { it.width * it.height } ?: stillSize
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            // up to 30 in good light, down to 10 in the dark, so a dim page is not underexposed (2026-12-27; 15 and no more before)
            fps = ranges.filter { it.upper == 30 }.minByOrNull { it.lower } ?: ranges.maxByOrNull { it.upper } ?: fps
            openingGen = g
            manager.openCamera(id, exec, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (openingGen == g) openingGen = -1
                    if (g != gen) { d.close(); return }   // closed while it was opening
                    device = d; startSession(g)
                }
                override fun onDisconnected(d: CameraDevice) { if (openingGen == g) openingGen = -1; d.close(); if (device === d) { teardown(); if (g == gen) listener.onState(false, "The camera was taken by another app") } }
                override fun onError(d: CameraDevice, error: Int) { if (openingGen == g) openingGen = -1; d.close(); if (device === d || device == null) { teardown(); if (g == gen) listener.onState(false, "The camera could not start ($error)") } }
            })
        } catch (e: Exception) { if (openingGen == g) openingGen = -1; Log.e(TAG, "open", e); listener.onState(false, "The camera could not start") }
    }

    private fun startSession(g: Int) {
        val d = device ?: return
        val f = ImageReader.newInstance(finderSize.width, finderSize.height, ImageFormat.YUV_420_888, 3)
        f.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return@setOnImageAvailableListener
            try {
                if (!busyFrame) {
                    busyFrame = true
                    val plane = img.planes[0]; val buf = plane.buffer
                    if (yCopy.size < buf.remaining()) yCopy = ByteArray(buf.remaining())
                    val n = buf.remaining(); buf.get(yCopy, 0, n)
                    try { listener.onFrame(yCopy, plane.rowStride, img.width, img.height) } finally { busyFrame = false }
                }
            } finally { img.close() }
        }, handler)
        val s = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2)
        s.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bytes = try { val b = img.planes[0].buffer; ByteArray(b.remaining()).also { b.get(it) } } finally { img.close() }
            val id = inFlight.removeFirstOrNull() ?: return@setOnImageAvailableListener
            listener.onJpeg(id, bytes)
        }, handler)
        finder = f; still = s
        val outs = listOf(OutputConfiguration(f.surface), OutputConfiguration(s.surface))
        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, exec, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(cs: CameraCaptureSession) {
                if (g != gen) { cs.close(); return }
                session = cs; repeat(); listener.onState(true, null)
            }
            // a failed session releases the camera too, so the next open starts clean instead of finding a device and stopping
            override fun onConfigureFailed(cs: CameraCaptureSession) { cs.close(); if (g == gen) { teardown(); listener.onState(false, "The camera could not start a session") } }
        }))
    }

    private fun base(template: Int): CaptureRequest.Builder? {
        val d = device ?: return null
        return d.createCaptureRequest(template).apply {
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            set(CaptureRequest.CONTROL_AE_MODE, when (flash) { Flash.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH; Flash.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH; else -> CaptureRequest.CONTROL_AE_MODE_ON })
            set(CaptureRequest.FLASH_MODE, if (flash == Flash.TORCH) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            afRegion?.let { r -> set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(r)); set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(r)) }
        }
    }

    private fun repeat() {
        val cs = session ?: return; val f = finder ?: return
        val b = base(CameraDevice.TEMPLATE_PREVIEW) ?: return
        b.addTarget(f.surface)
        b.set(CaptureRequest.CONTROL_AF_MODE, if (afRegion != null) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        try { cs.setRepeatingRequest(b.build(), null, handler) } catch (e: Exception) { Log.w(TAG, "repeat", e) }
    }

    fun setFlash(f: Flash) = handler.post { flash = f; repeat() }

    /** Focus and meter at a point given as 0..1 of the finder picture's crop (sensor orientation). */
    fun focusAt(nx: Double, ny: Double) = handler.post {
        val cs = session ?: return@post; val f = finder ?: return@post
        val w = activeArray.width(); val h = activeArray.height()
        val half = (minOf(w, h) * 0.05).toInt()
        val cx = activeArray.left + (nx.coerceIn(0.0, 1.0) * w).toInt(); val cy = activeArray.top + (ny.coerceIn(0.0, 1.0) * h).toInt()
        afRegion = MeteringRectangle(Rect((cx - half).coerceAtLeast(activeArray.left), (cy - half).coerceAtLeast(activeArray.top),
            (cx + half).coerceAtMost(activeArray.right - 1), (cy + half).coerceAtMost(activeArray.bottom - 1)), MeteringRectangle.METERING_WEIGHT_MAX - 1)
        try {
            cs.stopRepeating()
            val b = base(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
            b.addTarget(f.surface)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            cs.capture(b.build(), null, handler)
            repeat()
        } catch (e: Exception) { Log.w(TAG, "focus", e) }
    }

    /** Back to continuous focus over the whole picture. */
    fun focusAuto() = handler.post { afRegion = null; repeat() }

    /**
     * One full-size JPEG at [jpegOrientation] degrees; with flash, the AE precapture runs first (bounded: a HAL that
     * skips PRECAPTURE still shoots after 1.2 s). Returns the capture's id; the bytes arrive in [Listener.onJpeg] with
     * it (null bytes when the capture failed or the camera closed first).
     */
    fun capture(jpegOrientation: Int, quality: Int = 95): Int {
        val id = ++nextId
        handler.post { captureNow(id, jpegOrientation, quality) }
        return id
    }

    private fun captureNow(id: Int, jpegOrientation: Int, quality: Int) {
        val cs = session; val s = still; val f = finder
        if (cs == null || s == null || f == null) { listener.onJpeg(id, null); return }
        fun shoot() {
            val b = base(CameraDevice.TEMPLATE_STILL_CAPTURE) ?: return listener.onJpeg(id, null)
            b.addTarget(s.surface)
            b.set(CaptureRequest.CONTROL_AF_MODE, if (afRegion != null) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            b.set(CaptureRequest.JPEG_QUALITY, quality.toByte())
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
            try {
                inFlight.addLast(id)
                cs.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(c: CameraCaptureSession, r: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        if (inFlight.remove(id)) listener.onJpeg(id, null)
                    }
                }, handler)
            } catch (e: Exception) { Log.w(TAG, "capture", e); inFlight.remove(id); listener.onJpeg(id, null) }
        }
        if (flash != Flash.AUTO && flash != Flash.ON) { shoot(); return }
        try {
            val b = base(CameraDevice.TEMPLATE_PREVIEW) ?: return shoot()
            b.addTarget(f.surface)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            var done = false
            val deadline = Runnable { if (!done) { done = true; shoot() } }
            handler.postDelayed(deadline, 1200)
            cs.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(c: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    val ae = res.get(CaptureResult.CONTROL_AE_STATE)
                    if (!done && (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)) {
                        done = true; handler.removeCallbacks(deadline); shoot()
                    }
                }
            }, handler)
        } catch (e: Exception) { Log.w(TAG, "precapture", e); shoot() }
    }

    /** Stops the repeating finder (warm idle) without closing. */
    fun pause() = handler.post { try { session?.stopRepeating() } catch (_: Exception) {} }
    fun resume() = handler.post { repeat() }

    /** Closes everything; the torch goes off with the session. A tapped focus point goes too (the next open starts
     *  in continuous focus); an open still under way is closed when it arrives. */
    fun close() = handler.post {
        gen++
        teardown()
        listener.onState(false, null)
    }

    private fun teardown() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        device?.close(); device = null
        finder?.close(); finder = null
        still?.close(); still = null
        afRegion = null
        // a capture still in flight never arrives now
        while (inFlight.isNotEmpty()) listener.onJpeg(inFlight.removeFirst(), null)
    }

    fun release() { close(); thread.quitSafely() }

    private companion object { const val TAG = "CameraEngine" }
}

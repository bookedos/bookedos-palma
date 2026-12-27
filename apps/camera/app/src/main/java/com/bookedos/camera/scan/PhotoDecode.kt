// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.camera.scan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.media.ExifInterface
import com.bookedos.camera.core.Gray
import java.io.File

/**
 * A photo file to an upright Gray plane without ever holding the 16 MP picture as one colour bitmap (agreed plan
 * section 3): it is decoded in strips of [STRIP] rows, each strip turned to luminance and dropped, then the plane is
 * turned upright by the file's EXIF orientation.
 */
object PhotoDecode {
    private const val STRIP = 512

    /** [file]'s width and height held upright, without decoding it. */
    fun size(file: File): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(file.path, o)
        val side = ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        return if (side == ExifInterface.ORIENTATION_ROTATE_90 || side == ExifInterface.ORIENTATION_ROTATE_270) o.outHeight to o.outWidth else o.outWidth to o.outHeight
    }

    fun gray(file: File, sample: Int = 1): Gray {
        val dec = BitmapRegionDecoder.newInstance(file.path) ?: error("not a picture: $file")
        try {
            val w = dec.width / sample; val h = dec.height / sample
            val out = Gray(w, h)
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inSampleSize = sample }
            var row = IntArray(0)
            var y0 = 0
            while (y0 < dec.height) {
                val y1 = minOf(dec.height, y0 + STRIP * sample)
                val bmp = dec.decodeRegion(Rect(0, y0, dec.width, y1), opts)
                val bw = minOf(bmp.width, w); val bh = bmp.height; val oy = y0 / sample
                if (row.size < bmp.width) row = IntArray(bmp.width)
                for (y in 0 until bh) {
                    if (oy + y >= h) break
                    bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
                    val base = (oy + y) * w
                    for (x in 0 until bw) {
                        val c = row[x]
                        out.px[base + x] = ((((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8).toByte()
                    }
                }
                bmp.recycle()
                y0 = y1
            }
            val turns = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 1; ExifInterface.ORIENTATION_ROTATE_180 -> 2; ExifInterface.ORIENTATION_ROTATE_270 -> 3; else -> 0
            }
            return if (turns == 0) out else out.rotate(turns)
        } finally { dec.recycle() }
    }
}

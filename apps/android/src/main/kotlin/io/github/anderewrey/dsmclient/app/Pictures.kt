// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Images from elsewhere, of any kind and size. */
object Pictures {
    private const val SIDE = 1200
    private const val MOST_BYTES = 30_000_000

    /** At most [side] pixels, and more than half of it for a larger image. Null if it is not an image. */
    fun decode(bytes: ByteArray, side: Int = 1024): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        var part = 1
        while (maxOf(size.outWidth, size.outHeight) / part > side) part *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = part })
    }

    /** What the players get, whatever the image was: a JPEG of a reasonable size. */
    fun jpeg(bytes: ByteArray): ByteArray {
        val whole = decode(bytes, 2 * SIDE) ?: throw IOException("not an image")
        val most = maxOf(whole.width, whole.height)
        val fit = if (most <= SIDE) whole else Bitmap.createScaledBitmap(whole, (whole.width * SIDE / most).coerceAtLeast(1), (whole.height * SIDE / most).coerceAtLeast(1), true)
        return ByteArrayOutputStream().also { fit.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
    }

    /** Another app may give anything. */
    fun read(from: InputStream): ByteArray {
        val all = ByteArrayOutputStream()
        val part = ByteArray(64 * 1024)
        while (true) {
            val count = from.read(part)
            if (count < 0) return all.toByteArray()
            all.write(part, 0, count)
            if (all.size() > MOST_BYTES) throw IOException("too large")
        }
    }
}

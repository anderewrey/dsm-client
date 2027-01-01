// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * How much of some songs is on the phone: of one, or of all those of a folder, an album, an artist. Worked out from the songs each
 * time, so that a song of two groups tells the same in both.
 */
data class OnPhone(
    val songs: Int,
    val whole: Int,
    /** Still to be preloaded. */
    val waiting: Int,
    /** Bytes here, of the whole songs or of parts. */
    val bytes: Long,
    /** Bytes still to download to have them all. */
    val missing: Long,
    /** One of them is being downloaded now. */
    val running: Boolean = false,
    /** The bytes of [missing] that nobody asked for yet. */
    val toAsk: Long = missing,
) {
    val full get() = songs > 0 && whole == songs
    val empty get() = bytes == 0L

    /** From 0 to 1, and 1 only when all is here. */
    val part get() = if (full) 1f else if (empty) 0f else (bytes.toFloat() / (bytes + missing).coerceAtLeast(1)).coerceIn(0.05f, 0.95f)

    companion object {
        fun of(songs: Collection<NasItem>, cache: SongCache, list: PreloadList?, running: String? = null): OnPhone {
            var whole = 0
            var waiting = 0
            var bytes = 0L
            var missing = 0L
            var toAsk = 0L
            for (song in songs) {
                val here = cache.media.bytesOf(song)
                bytes += here
                if (cache.media.hasWhole(song)) {
                    whole++
                    continue
                }
                val lacks = ((song.size ?: 0) - here).coerceAtLeast(0)
                missing += lacks
                if (list != null && song.key in list) waiting++ else toAsk += lacks
            }
            return OnPhone(songs.size, whole, waiting, bytes, missing, running != null && songs.any { it.key == running }, toAsk)
        }
    }
}

/**
 * Shows an [OnPhone], the same for a song and for a group: an arrow when nothing is here, in a ring filled in proportion when a part
 * is, a disc with a check when all is. Dots around the arrow while it waits, a square in the ring while it comes. Told by the shape
 * first, not by the color. Never an empty ring: it looks like a box to check.
 */
@SuppressLint("ViewConstructor")
class RingView(context: Context, private val color: Int, private val faint: Int, private val onDisc: Int) : View(context) {
    /** Null when it is not known. */
    var state: OnPhone? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val unit = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val dots = DashPathEffect(floatArrayOf(0.1f, (2 * Math.PI * RADIUS / 14).toFloat() * unit), 0f)

    override fun onMeasure(width: Int, height: Int) = setMeasuredDimension((SIZE * unit).toInt(), (SIZE * unit).toInt())

    override fun onDraw(canvas: Canvas) {
        val state = state ?: return
        val x = width / 2f
        val y = height / 2f
        val radius = RADIUS * unit
        if (state.full) {
            fill.color = color
            canvas.drawCircle(x, y, radius + line.strokeWidth / 2, fill)
            stroke(onDisc, 2f)
            shape(canvas, x - 5 * unit, y, x - 1.5f * unit, y + 3.5f * unit, x + 5 * unit, y - 3.5f * unit)
            return
        }
        if (state.empty && !state.running) {
            stroke(if (state.waiting > 0) color else faint, 2f)
            if (state.waiting > 0) {
                line.pathEffect = dots
                canvas.drawCircle(x, y, radius, line)
                line.pathEffect = null
                arrow(canvas, x, y)
            } else {
                canvas.drawLine(x, y - 9 * unit, x, y + 4 * unit, line)
                shape(canvas, x - 5.5f * unit, y - 1.5f * unit, x, y + 4 * unit, x + 5.5f * unit, y - 1.5f * unit)
                canvas.drawLine(x - 7 * unit, y + 9 * unit, x + 7 * unit, y + 9 * unit, line)
            }
            return
        }
        stroke(faint, 2f)
        line.alpha = 90
        canvas.drawCircle(x, y, radius, line)
        stroke(color, 3.5f)
        canvas.drawArc(x - radius, y - radius, x + radius, y + radius, -90f, 360 * state.part, false, line)
        if (state.running) {
            fill.color = color
            canvas.drawRect(x - 3.5f * unit, y - 3.5f * unit, x + 3.5f * unit, y + 3.5f * unit, fill)
        } else {
            stroke(color, 2f)
            arrow(canvas, x, y)
        }
    }

    private fun arrow(canvas: Canvas, x: Float, y: Float) {
        canvas.drawLine(x, y - 5 * unit, x, y + 5 * unit, line)
        shape(canvas, x - 4 * unit, y + 1 * unit, x, y + 5 * unit, x + 4 * unit, y + 1 * unit)
    }

    private fun stroke(color: Int, width: Float) {
        line.color = color
        line.strokeWidth = width * unit
    }

    private fun shape(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        path.rewind()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        canvas.drawPath(path, line)
    }

    private companion object {
        /** What a finger needs. */
        const val SIZE = 48
        const val RADIUS = 11
    }
}

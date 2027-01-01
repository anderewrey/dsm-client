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
        fun of(songs: Collection<NasItem>, cache: SongCache, list: PreloadList?, running: Set<String> = emptySet()): OnPhone {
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
            return OnPhone(songs.size, whole, waiting, bytes, missing, songs.any { it.key in running }, toAsk)
        }
    }
}

/**
 * Shows an [OnPhone], the same for a song and for a group: a cloud when nothing is here, a ring filled in proportion when a part is, an
 * arrow in a disc when all is. A ring of dots while it waits, a square in the ring while it comes. Told by the shape first, not by the
 * color. Never a check: it looks like a selection.
 */
@SuppressLint("ViewConstructor")
class RingView(
    context: Context,
    private val color: Int,
    private val faint: Int,
    private val ground: Int,
    /** Small, on a ground of its own, to be read over any cover. */
    private val onCover: Boolean = false,
) : View(context) {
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
    private val dots = DashPathEffect(floatArrayOf(0.1f, (2 * Math.PI * RADIUS / if (onCover) 8 else 14).toFloat()), 0f)
    private val thick = if (onCover) 1.3f else 1f

    override fun onMeasure(width: Int, height: Int) = (if (onCover) SMALL else SIZE).let { setMeasuredDimension((it * unit).toInt(), (it * unit).toInt()) }

    /** In units of the large mark, from its middle. */
    override fun onDraw(canvas: Canvas) {
        val state = state ?: return
        canvas.translate(width / 2f, height / 2f)
        if (onCover) {
            fill.color = ground
            canvas.drawCircle(0f, 0f, width / 2f, fill)
        }
        val scale = if (onCover) unit * (SMALL - 6) / 26 else unit
        canvas.scale(scale, scale)
        when {
            state.full -> {
                fill.color = color
                canvas.drawCircle(0f, 0f, RADIUS + 1, fill)
                stroke(ground, 2.4f)
                canvas.drawPath(ARROW, line)
            }
            state.empty && !state.running && state.waiting == 0 -> {
                stroke(faint, 2f)
                canvas.drawPath(CLOUD, line)
            }
            state.empty && !state.running -> {
                stroke(color, 2f)
                line.pathEffect = dots
                canvas.drawCircle(0f, 0f, RADIUS, line)
                line.pathEffect = null
            }
            else -> {
                stroke(faint, 2f)
                line.alpha = 90
                canvas.drawCircle(0f, 0f, RADIUS, line)
                stroke(color, 3.5f)
                canvas.drawArc(-RADIUS, -RADIUS, RADIUS, RADIUS, -90f, 360 * state.part, false, line)
                if (state.running) {
                    fill.color = color
                    canvas.drawRect(-3.5f, -3.5f, 3.5f, 3.5f, fill)
                }
            }
        }
    }

    private fun stroke(color: Int, width: Float) {
        line.color = color
        line.strokeWidth = width * thick
    }

    private companion object {
        /** With the room around it that a row needs. */
        const val SIZE = 48
        const val SMALL = 24
        const val RADIUS = 11f
        val ARROW = Path().apply {
            moveTo(0f, -6f)
            lineTo(0f, 6f)
            moveTo(-5.2f, 0.9f)
            lineTo(0f, 6.1f)
            lineTo(5.2f, 0.9f)
        }
        val CLOUD = Path().apply {
            moveTo(-5.5f, 8f)
            lineTo(6.5f, 8f)
            cubicTo(9.1f, 8f, 11.2f, 6f, 11.4f, 3.5f)
            cubicTo(11.6f, 0.9f, 9.9f, -1.4f, 7.4f, -1.9f)
            cubicTo(6.6f, -5.1f, 3.9f, -7.5f, 0.6f, -7.7f)
            cubicTo(-2.6f, -8f, -5.7f, -6.1f, -7f, -3.1f)
            cubicTo(-9.6f, -2.2f, -11.2f, 0.4f, -10.8f, 3.1f)
            cubicTo(-10.5f, 5.8f, -8.2f, 7.9f, -5.5f, 8f)
            close()
        }
    }
}

// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.View

/** What is on the phone and what would come, in one bar, with a line where the cleanup begins. The text around it says the same. */
@SuppressLint("ViewConstructor")
class GaugeView(context: Context, private val above: Above, private val label: String, private val color: Int, private val ink: Int) : View(context) {
    private val unit = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics) }
    private val line = paint.fontSpacing

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(width: Int, height: Int) = setMeasuredDimension(MeasureSpec.getSize(width), (line + 30 * unit).toInt())

    override fun onDraw(canvas: Canvas) {
        val most = maxOf(above.total, above.threshold) * 1.1f
        fun at(bytes: Long) = width * (bytes / most)
        val top = line + 8 * unit
        val bottom = top + 16 * unit
        fun bar(from: Long, to: Long, color: Int, alpha: Int) {
            paint.color = color
            paint.alpha = alpha
            canvas.drawRect(at(from), top, at(to), bottom, paint)
        }
        bar(0, most.toLong(), ink, 0x1C)
        bar(0, above.used, color, 0xFF)
        bar(above.used, above.total, color, 0x80)
        paint.color = ink
        val mark = at(above.threshold)
        canvas.drawRect(mark - unit, top - 5 * unit, mark + unit, bottom + 5 * unit, paint)
        val wide = paint.measureText(label)
        canvas.drawText(label, (mark - wide).coerceIn(0f, maxOf(0f, width - wide)), line - paint.descent(), paint)
    }
}

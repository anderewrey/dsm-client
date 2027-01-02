// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

// What the views written in code have in common.

fun Context.themed(attribute: Int): Int = obtainStyledAttributes(intArrayOf(attribute)).run { getColor(0, 0).also { recycle() } }

fun Context.tint(alpha: Int) = themed(android.R.attr.colorAccent) and 0xFFFFFF or (alpha shl 24)

fun Context.dp(size: Int) = (size * resources.displayMetrics.density).toInt()

fun View.dp(size: Int) = context.dp(size)

fun View.getString(id: Int, vararg with: Any?): String = resources.getString(id, *with)

/** Else it takes no room. */
var View.shown: Boolean
    get() = visibility == View.VISIBLE
    set(value) { visibility = if (value) View.VISIBLE else View.GONE }

/** [first] for the choice that most users want. */
fun Context.choice(text: String, first: Boolean, work: () -> Unit) = Button(this).apply {
    this.text = text
    isAllCaps = false
    textSize = 16f
    if (first) {
        backgroundTintList = ColorStateList.valueOf(themed(android.R.attr.colorAccent))
        setTextColor(themed(android.R.attr.colorBackground))
    }
    setOnClickListener { work() }
}

fun Context.text(text: String, size: Float, strong: Boolean = false) = TextView(this).apply {
    this.text = text
    textSize = size
    if (strong) { typeface = Typeface.DEFAULT_BOLD; setTextColor(themed(android.R.attr.textColorPrimary)) }
}

/** A page of Explore with a view of its own. */
abstract class ExplorePage(context: Context) : LinearLayout(context) {
    /** Every second or so, while it shows. */
    open fun tick() = Unit

    /** The user left it for good. */
    open fun leave() = Unit
}

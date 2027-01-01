// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.content.res.Configuration
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import android.text.format.Formatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The app is in English only: what Android writes for it too, whatever the language of the phone. */
object English {
    fun size(context: Context, bytes: Long): String {
        val english = Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        return Formatter.formatShortFileSize(context.createConfigurationContext(english), bytes)
    }

    fun ago(at: Long, now: Long = System.currentTimeMillis()): String {
        val minutes = (now - at) / 60_000
        val (count, unit) = when {
            minutes < 1 -> return "just now"
            minutes < 60 -> minutes to RelativeUnit.MINUTES
            minutes < 24 * 60 -> minutes / 60 to RelativeUnit.HOURS
            else -> minutes / (24 * 60) to RelativeUnit.DAYS
        }
        return RelativeDateTimeFormatter.getInstance(Locale.ENGLISH).format(count.toDouble(), Direction.LAST, unit)
    }

    fun clock(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(Date(at))

    fun day(at: Long): String = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH).format(Date(at))

    fun date(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date(at))
}

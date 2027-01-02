// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context
import android.content.res.Configuration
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

    fun clock(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ENGLISH).format(Date(at))

    fun day(at: Long): String = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH).format(Date(at))

    fun date(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH).format(Date(at))
}

// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.Context

/** What the user typed last to log in. The password is not kept here: dsm-client gives it to [KeystoreSecretStore]. */
class Login(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("login", Context.MODE_PRIVATE)

    val nas get() = prefs.getString("nas", null).orEmpty()
    val account get() = prefs.getString("account", null).orEmpty()

    fun keep(nas: String, account: String) = prefs.edit().putString("nas", nas).putString("account", account).apply()
}

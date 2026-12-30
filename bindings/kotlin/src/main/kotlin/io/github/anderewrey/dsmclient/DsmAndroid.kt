// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient

import android.content.Context

/**
 * Android initialization of dsm-client. Call [init] once, before any network call
 * (for example in `Application.onCreate`).
 *
 * Certificate trust is decided by Android's own trust manager; the Rust side reaches it
 * through the JVM and needs an application [Context] for that.
 */
object DsmAndroid {
    init {
        System.loadLibrary("dsm_ffi")
    }

    @JvmStatic
    external fun init(context: Context)
}

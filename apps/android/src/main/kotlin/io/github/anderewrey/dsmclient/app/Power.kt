// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.PowerManager

/** What the battery settings of the phone let this app do with the screen off. */
object Power {
    /** The user, or the phone for them, forbade it to work in the background: only they can change it. */
    fun restricted(context: Context) = context.getSystemService(ActivityManager::class.java).isBackgroundRestricted

    /** For the log. The bucket is Android's: 10 active, 20 in use, 30 often, 40 rarely, 45 restricted. */
    fun describe(context: Context): String {
        val power = context.getSystemService(PowerManager::class.java)
        return listOfNotNull(
            if (power.isInteractive) "screen on" else "screen off",
            "phone asleep".takeIf { power.isDeviceIdleMode },
            "battery saver".takeIf { power.isPowerSaveMode },
            "background restricted".takeIf { restricted(context) },
            "battery not optimised".takeIf { power.isIgnoringBatteryOptimizations(context.packageName) },
            "bucket ${context.getSystemService(UsageStatsManager::class.java).appStandbyBucket}",
        ).joinToString(", ")
    }
}

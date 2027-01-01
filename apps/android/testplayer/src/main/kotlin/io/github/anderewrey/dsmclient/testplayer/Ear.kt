// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.testplayer

import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

/**
 * Hears what comes out of the phone, whichever app plays: Android's Visualizer on the output itself, made to draw waves. The log
 * has a line "Ear" at each change: the tone heard, as `mock-nas` numbers them, or silence.
 */
object Ear {
    @Volatile private var turn = 0

    /** Returns after [seconds], or when asked again: whoever asked holds this app awake meanwhile. */
    fun hear(seconds: Long) {
        val mine = ++turn
        // The phone has one for everybody: not before the other has let it go.
        synchronized(this) { listen(mine, seconds) }
    }

    private fun listen(mine: Int, seconds: Long) {
        val ear = Visualizer(0)
        try {
            ear.captureSize = Visualizer.getCaptureSizeRange()[1]
            ear.measurementMode = Visualizer.MEASUREMENT_MODE_PEAK_RMS
            check(ear.setEnabled(true) == Visualizer.SUCCESS)
            Log.i("Ear", "listens at ${ear.samplingRate / 1000} Hz")
            val wave = ByteArray(ear.captureSize)
            val level = Visualizer.MeasurementPeakRms()
            val end = SystemClock.elapsedRealtime() + seconds * 1000
            var before = ""
            var told = ""
            while (turn == mine && SystemClock.elapsedRealtime() < end) {
                ear.getMeasurementPeakRms(level)
                ear.getWaveForm(wave)
                val tone = if (level.mRms < -6000) 0 else tone(wave, ear.samplingRate / 1000.0)
                val now = if (tone == 0) "silence" else "tone $tone"
                // Twice the same: a wave may hold the end of one tone and the start of the next.
                if (now == before && now != told) {
                    Log.i("Ear", "$now (${level.mRms / 100} dB)")
                    told = now
                }
                before = now
                SystemClock.sleep(40)
            }
        } finally {
            ear.release()
            Log.i("Ear", "stops")
        }
    }

    /** From the time between the first and the last rise through the middle. */
    private fun tone(wave: ByteArray, rate: Double): Int {
        val rises = (1 until wave.size).mapNotNull {
            val (a, b) = Pair((wave[it - 1].toInt() and 0xff) - 128, (wave[it].toInt() and 0xff) - 128)
            if (a < 0 && b >= 0) it - b.toDouble() / (b - a) else null
        }
        return if (rises.size < 2) 0 else ((rises.size - 1) * rate / (rises.last() - rises.first()) / 153.125).roundToInt()
    }
}

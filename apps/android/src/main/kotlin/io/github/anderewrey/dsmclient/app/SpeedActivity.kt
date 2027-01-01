// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.concurrent.thread

/** Chooses what [SpeedTest] measures, and shows its results as they come. They go to the log too. */
class SpeedActivity : Activity() {
    private var test: SpeedTest? = null
    private var metered = false
    private val atOnce = linkedMapOf<Int, CheckBox>()
    private val requests = linkedMapOf<Long, CheckBox>() // 0 for the whole song.
    private val lengths = linkedMapOf<Int, RadioButton>()
    private val results by lazy { findViewById<TextView>(R.id.results) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        setContentView(R.layout.speed)
        for (count in listOf(1, 2, 4, 6, 8)) atOnce[count] = CheckBox(this).also { add(it, R.id.at_once, "$count", false) }
        for (bytes in listOf(128 * KB, 512 * KB, 1024 * KB, 4096 * KB, 0L)) {
            requests[bytes] = CheckBox(this).also { add(it, if (bytes in 1..1024 * KB) R.id.request else R.id.request_more, nameOf(bytes), false) }
        }
        for (seconds in listOf(3, 6, 15)) {
            // A RadioGroup tells its buttons apart by their ids.
            lengths[seconds] = RadioButton(this).also { it.id = View.generateViewId(); add(it, R.id.length, getString(R.string.speed_seconds, seconds), false) }
        }
        findViewById<RadioGroup>(R.id.length).check(lengths.getValue(6).id)
        findViewById<View>(R.id.start).setOnClickListener { test?.stop() ?: measure() }
        findViewById<View>(R.id.copy).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("speed", results.text))
        }
        choose()
    }

    override fun onStart() {
        super.onStart()
        if (test == null && metered == SharedNas.unmetered(this)) choose()
    }

    /** What answers most for the network of now: on mobile data, each step is small, and one song at a time is what playing needs. */
    private fun choose() {
        metered = !SharedNas.unmetered(this)
        for ((count, box) in atOnce) box.isChecked = count == 1 || !metered && count <= 6
        for ((bytes, box) in requests) box.isChecked = if (metered) bytes > 0 else bytes == 1024 * KB || bytes == 4096 * KB
        showCost()
    }

    override fun onStop() {
        super.onStop()
        // Android may slow down an app that is not on the screen: the figures would mean nothing.
        test?.stop()
    }

    private fun add(button: CompoundButton, row: Int, text: String, checked: Boolean) {
        button.text = text
        button.textSize = 12f
        button.isChecked = checked
        button.setOnCheckedChangeListener { _, _ -> showCost() }
        val size = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        findViewById<LinearLayout>(row).addView(button, if (button is RadioButton) RadioGroup.LayoutParams(size.width, size.height, 1f) else size)
    }

    private fun nameOf(bytes: Long) = when {
        bytes == 0L -> getString(R.string.speed_whole)
        bytes < 1024 * KB -> getString(R.string.speed_kb, bytes / KB)
        else -> getString(R.string.speed_mb, bytes / KB / 1024)
    }

    private fun steps(): List<SpeedTest.Step> = SpeedTest.steps(
        atOnce.filterValues { it.isChecked }.keys.toList(), requests.filterValues { it.isChecked }.keys.toList(),
    )

    private fun seconds() = lengths.entries.find { it.value.isChecked }?.key ?: 6

    /** A step that gets more than that ends sooner. */
    private fun bytes() = if (metered) METERED_BYTES else seconds() * BYTES_PER_SECOND

    private fun showCost() {
        val steps = steps().size
        findViewById<View>(R.id.start).isEnabled = steps > 0 || test != null
        findViewById<TextView>(R.id.cost).text = if (steps == 0) getString(R.string.speed_choose)
        else getString(R.string.speed_cost, steps, steps * seconds(), English.size(this, steps * bytes()))
    }

    private fun measure() {
        val app = applicationContext
        if (NasLibrary.sync != null || PreloadJob.running != null) return results.setText(R.string.speed_busy)
        if (metered == SharedNas.unmetered(app)) {
            choose()
            return results.setText(R.string.speed_changed)
        }
        val files = NasLibrary.catalog(app)?.files.orEmpty()
        // Short songs would measure the start of each download more than its speed.
        val songs = files.filter { (it.size ?: 0) >= LONG }.ifEmpty { files }.shuffled().map(NasItem::key)
        if (songs.isEmpty()) return results.setText(R.string.report_no_list)
        val steps = steps()
        val seconds = seconds()
        val test = SpeedTest(
            SharedNas.http, songs, AppLog::add, stepMs = seconds * 1000L, stepBytes = bytes(), find = { SharedNas.answers(app) },
        ) { runBlocking { SharedNas.open(app) }.streamUrl(it) }
        this.test = test
        results.text = ""
        findViewById<Button>(R.id.start).setText(R.string.speed_stop)
        findViewById<View>(R.id.legend).visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread(name = "nas-speed-test") {
            val start = SystemClock.elapsedRealtime()
            try {
                // After a change of network, only a call finds the NAS again: the URLs of the songs still have the old address.
                if (!SharedNas.answers(app)) throw IOException("no answer")
                val route = SharedNas.client?.route()
                tell("NAS by $route, ${network(app)}")
                tell(SpeedTest.HEADER)
                test.run(steps) { tell(it.row) }
                tell(network(app))
                val last = SharedNas.client?.route()
                if (last != route) tell("NAS by $last at the end: the network changed, measure again")
                if (SharedNas.readAt > start) tell(getString(R.string.speed_player))
            } catch (e: Exception) {
                // The kind only: a message can quote the URL, which carries the session.
                tell(getString(R.string.report_failed, e::class.simpleName))
            }
            runOnUiThread {
                this.test = null
                findViewById<Button>(R.id.start).setText(R.string.speed_start)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                showCost()
            }
        }
    }

    /** On the screen and in the log. */
    private fun tell(line: String) {
        AppLog.add("speed: $line")
        runOnUiThread { results.append(line + "\n") }
    }

    /** The speed of the link is the most the Wi-Fi could give, not what it gives. */
    private fun network(context: Context): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val now = manager.getNetworkCapabilities(manager.activeNetwork)
        val metered = if (SharedNas.unmetered(context)) "unmetered" else "metered"
        val wifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) now?.transportInfo as? WifiInfo else null
        if (wifi == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "$metered network"
        return "$metered Wi-Fi, link ${wifi.rxLinkSpeedMbps} Mbit/s, ${wifi.frequency} MHz, ${wifi.rssi} dBm"
    }

    private companion object {
        const val KB = 1024L
        const val LONG = 3_000_000L

        const val BYTES_PER_SECOND = 10_000_000L
        const val METERED_BYTES = 8_000_000L
    }
}
